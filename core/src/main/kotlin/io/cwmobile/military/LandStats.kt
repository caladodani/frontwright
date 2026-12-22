package io.cwmobile.military

import io.cwmobile.data.TechMod

/**
 * What the stat calculation needs to know about one country at one moment: which equipment variant each archetype resolves to
 * (the newest unlocked one, or the mix a division actually carries), and the modifiers from technologies, doctrines and ideas.
 */
class LandContext(
    /** Archetype -> stats of the equipment a battalion of that need is built from; null = none (the need adds nothing). */
    val variantOf: (String) -> EquipmentStats?,
    /** Scoped unit modifiers (sub-unit id or `category_*` scope) of technologies and doctrines. */
    val unitMods: List<TechMod> = emptyList(),
    /** Unscoped country modifiers (`army_attack_factor`, `army_org_factor`, ...) from ideas, technologies and doctrines. */
    val country: Map<String, Double> = emptyMap(),
    /** `ARMOR_VS_AVERAGE` of NMilitary. */
    val armorVsAverage: Double = 0.4,
    private val perUnit: HashMap<String, Map<String, Double>> = HashMap(),
) {
    /** Sum of the scoped modifiers that apply to battalion [def], by modifier key. */
    fun modsFor(def: BattalionDef): Map<String, Double> = perUnit.getOrPut(def.id) {
        if (unitMods.isEmpty()) return@getOrPut emptyMap()
        val m = HashMap<String, Double>()
        for (t in unitMods) if (t.scope == def.id || t.scope in def.categories) m.merge(t.key, t.value, Double::plus)
        m
    }
}

/**
 * Template stats from the user's `common/units` data, with the equipment, technology, doctrine and idea modifiers of a [LandContext].
 * APPROXIMATIONS (this is not the PC tooltip's exact math, and the PC numbers will not match):
 *  - A battalion's attack/defence/breakthrough/armour/piercing is the sum over its `need` archetypes of the stat of the variant in the
 *    context, times `1 + the sub-unit's own modifier + the matching technology/doctrine modifiers` for that stat (scope = battalion id or one of
 *    its `categories`). Equipment is assumed 100% filled; strength loss is applied in combat, not here.
 *  - Soft/hard attack, defence, breakthrough, manpower, strength (HP) and combat width are summed over every battalion and support company.
 *  - `max_organisation` and `max_strength` modifiers of techs and doctrines are flat additions to the battalion (as in the game's files,
 *    where they are written `max_organisation = 5`); attack, defence, breakthrough, armour and speed modifiers are fractions.
 *  - Organisation is the plain average over battalions and companies that have organisation (the PC weights differently).
 *  - Armour and piercing: [LandContext.armorVsAverage] (the game's `ARMOR_VS_AVERAGE`) of the best battalion value plus the rest of the
 *    average of the front-line battalion values (infantry counts as 0 armour). Hardness is the manpower-weighted average of battalion hardness.
 *  - Speed is the slowest battalion that affects speed (vehicle equipment speed if the battalion needs any, else 4 km/h, then the sub-unit speed bonus),
 *    times the country's `army_speed_factor`.
 *  - Country modifiers applied: `army_attack_factor` (soft and hard attack), `army_defence_factor` (defence), `army_org_factor` (max organisation),
 *    `army_strength_factor` (HP), `army_speed_factor`, `supply_consumption_factor`, `army_armor_attack_factor` (armour battalions' attack), `army_infantry_attack_factor`.
 *    The `*_core_*` and `*_against_major_*` factors, dig-in, planning and weather are not applied.
 */
class LandStatCalc(private val battalions: Map<String, BattalionDef>) {

    private fun eqSum(def: BattalionDef, key: String, c: LandContext): Double {
        var base = 0.0
        for ((arch, _) in def.need) base += c.variantOf(arch)?.get(key) ?: 0.0
        return base
    }

    private fun stat(def: BattalionDef, key: String, c: LandContext, extraFactor: Double = 0.0): Double =
        eqSum(def, key, c) * (1.0 + (def.mods[key] ?: 0.0) + (c.modsFor(def)[key] ?: 0.0) + extraFactor)

    fun battalionSpeed(def: BattalionDef, c: LandContext): Double {
        var vehicle = 0.0
        for ((arch, _) in def.need) {
            if (arch == "infantry_equipment" || arch == "support_equipment") continue
            vehicle = maxOf(vehicle, c.variantOf(arch)?.get("maximum_speed") ?: 0.0)
        }
        var s = if (vehicle > 0) vehicle else 4.0
        val ms = def.maximumSpeed
        if (ms != null) s = if (ms <= 2.0) s * (1.0 + ms) else ms
        return s * (1.0 + (c.modsFor(def)["maximum_speed"] ?: 0.0))
    }

    fun compute(t: DivisionTemplate, c: LandContext): TemplateStats {
        val cm = c.country
        var manpower = 0.0; var hp = 0.0; var width = 0.0
        var org = 0.0; var orgN = 0
        var soft = 0.0; var hard = 0.0; var air = 0.0; var def = 0.0; var bt = 0.0
        var hardW = 0.0; var hardM = 0.0
        val armors = ArrayList<Double>(); val pierces = ArrayList<Double>()
        var speed = Double.MAX_VALUE; var supply = 0.0; var cost = 0.0; var days = 0.0
        var combat = 0; var support = 0
        val need = HashMap<String, Int>()
        val unknown = ArrayList<String>()
        // regimental support companies count like the divisional ones: their equipment, manpower and stats add to the division (their combat width is 0 in the unit files)
        for (s in t.regiments + t.regimentalSupport + t.support) {
            val d = battalions[s.unit]
            if (d == null) { unknown.add(s.unit); continue }
            if (d.isSupport) support++ else combat++
            val mods = c.modsFor(d)
            manpower += d.manpower; hp += d.maxStrength + (mods["max_strength"] ?: 0.0); width += d.combatWidth; days = maxOf(days, d.trainingTime)
            supply += Math.max(MIN_SUPPLY, d.supplyConsumption + (mods["supply_consumption"] ?: 0.0))
            val o = d.maxOrganisation + (mods["max_organisation"] ?: 0.0)
            if (o > 0) { org += o; orgN++ }
            val armoured = "category_all_armor" in d.categories || "category_tanks" in d.categories
            val atk = (cm["army_attack_factor"] ?: 0.0) + (if (armoured) cm["army_armor_attack_factor"] ?: 0.0 else 0.0) + (if ("category_all_infantry" in d.categories) cm["army_infantry_attack_factor"] ?: 0.0 else 0.0)
            soft += stat(d, "soft_attack", c, atk); hard += stat(d, "hard_attack", c, atk); air += stat(d, "air_attack", c)
            def += stat(d, "defense", c, cm["army_defence_factor"] ?: 0.0); bt += stat(d, "breakthrough", c)
            for ((arch, n) in d.need) {
                need.merge(arch, n, Int::plus)
                cost += n * (c.variantOf(arch)?.get("build_cost_ic") ?: 0.0)
            }
            if (!d.isSupport) { armors.add(stat(d, "armor_value", c)); pierces.add(stat(d, "ap_attack", c)) }
            val h = (d.need.keys.maxOfOrNull { a -> c.variantOf(a)?.get("hardness") ?: 0.0 } ?: 0.0)
            hardW += d.manpower; hardM += d.manpower * h
            if (d.affectsSpeed) speed = minOf(speed, battalionSpeed(d, c))
        }
        fun blend(l: List<Double>): Double = if (l.isEmpty()) 0.0 else c.armorVsAverage * l.max() + (1.0 - c.armorVsAverage) * l.average()
        val orgMult = 1.0 + (cm["army_org_factor"] ?: 0.0)
        val cols = (t.regiments.maxOfOrNull { it.x } ?: -1) + 1
        val pierce = blend(pierces)
        return TemplateStats(
            t.name, combat, support, manpower.toInt(), hp * (1.0 + (cm["army_strength_factor"] ?: 0.0)), (if (orgN > 0) org / orgN else 0.0) * orgMult, width.toInt(),
            (if (speed == Double.MAX_VALUE) 0.0 else speed) * (1.0 + (cm["army_speed_factor"] ?: 0.0)), soft, hard, pierce, air, def, bt,
            blend(armors), if (hardW > 0) hardM / hardW else 0.0, supply * (1.0 + (cm["supply_consumption_factor"] ?: 0.0)), unknown,
            piercing = pierce, icCost = cost, trainingDays = Math.max(1.0, days), equipNeed = need, columns = cols,
        )
    }

    companion object { const val MIN_SUPPLY = 0.05 }
}

/**
 * Template stats with no country context: the newest equipment variant of the start year, no technologies, doctrines or ideas. Kept for tests
 * and for the places that only need manpower and width; division stats in the game come from [LandSystems] when it exists.
 */
class TemplateStatCalculator(
    private val battalions: Map<String, BattalionDef>,
    private val equipment: Map<String, EquipmentStats>,
    private val year: Int = 1936,
) {
    private val best = HashMap<String, EquipmentStats?>()
    private val calc = LandStatCalc(battalions)
    private val ctx = LandContext({ bestEquipment(it) })

    /** Newest variant of [archetype] available in [year]; ties go to the later id. */
    fun bestEquipment(archetype: String): EquipmentStats? = best.getOrPut(archetype) {
        equipment.values.filter { it.archetype == archetype && it.year <= year }
            .maxWithOrNull(compareBy<EquipmentStats>({ it.year }, { it.id.length }, { it.id }))
            ?: equipment[archetype]
    }

    fun battalionSpeed(def: BattalionDef): Double = calc.battalionSpeed(def, ctx)

    fun compute(t: DivisionTemplate): TemplateStats = calc.compute(t, ctx)
}
