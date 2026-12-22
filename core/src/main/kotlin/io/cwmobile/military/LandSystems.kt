package io.cwmobile.military

import io.cwmobile.data.CountryStart
import io.cwmobile.data.TechMod
import io.cwmobile.script.Block
import java.util.Random

/**
 * The equipment variants a division is made of: for each equipment archetype a set of variant ids with relative weights (summing to 1).
 * A division starts with the newest variant its country could build; reinforcements bring newer variants in proportion to what they replace.
 */
class Loadout {
    val shares = LinkedHashMap<String, LinkedHashMap<String, Double>>()
    var version = 0

    fun single(arch: String, variant: String) { shares[arch] = linkedMapOf(variant to 1.0); version++ }

    /**
     * [added] (fraction of a full division's need) of [variant] arrived while [present] (fraction of the need) of the old equipment was
     * there: the mix becomes the weighted average.
     */
    fun add(arch: String, variant: String, added: Double, present: Double) {
        if (added <= 1e-12) return
        val m = shares.getOrPut(arch) { LinkedHashMap() }
        val p = Math.max(present, 0.0)
        val total = p + added
        for (k in m.keys.toList()) m[k] = (m[k] ?: 0.0) * p / total
        m[variant] = (m[variant] ?: 0.0) + added / total
        m.entries.removeAll { it.value < 1e-6 }
        version++
    }

    /** Move up to [amount] of the weight of variants that satisfy [older] to [to]; returns what was moved. */
    fun swap(arch: String, to: String, amount: Double, older: (String) -> Boolean): Double {
        val m = shares[arch] ?: return 0.0
        var left = amount
        var moved = 0.0
        for (k in m.keys.toList()) {
            if (k == to || !older(k)) continue
            val t = Math.min(m[k] ?: 0.0, left)
            if (t <= 0.0) continue
            m[k] = (m[k] ?: 0.0) - t; left -= t; moved += t
            if (left <= 1e-12) break
        }
        if (moved > 0.0) { m[to] = (m[to] ?: 0.0) + moved; m.entries.removeAll { it.value < 1e-6 }; version++ }
        return moved
    }

    /** Share of [arch] that is not [variant] (what an upgrade could still replace). */
    fun otherShare(arch: String, variant: String): Double = (shares[arch]?.entries?.sumOf { if (it.key != variant) it.value else 0.0 }) ?: 0.0

    fun copy(): Loadout { val l = Loadout(); for ((a, m) in shares) l.shares[a] = LinkedHashMap(m); return l }

    fun encode(): List<String> = shares.flatMap { (a, m) -> m.map { (v, w) -> "$a|$v|$w" } }

    companion object {
        fun decode(list: List<String>): Loadout {
            val l = Loadout()
            for (s in list) { val p = s.split('|'); if (p.size == 3) p[2].toDoubleOrNull()?.let { l.shares.getOrPut(p[0]) { LinkedHashMap() }[p[1]] = it } }
            return l
        }
    }
}

/** What a commander, the army's planning and a division's experience add to a division in battle (fractions: 0.1 = +10%). */
class CombatBonus(val attack: Double, val defence: Double, val level: Int, val commander: Commander?, val planning: Double = 0.0)

/** Everything the land force systems keep for one country. */
class LandCountry(val tag: String) {
    /** Bumped whenever something that changes the stats of the country's divisions changed (technology, doctrine, ideas). */
    var stamp = 1L
    /** Army experience: spent on templates and doctrines, earned in battle and by drilling. */
    var xp = 0.0
    val doctrine = DoctrineState()
    var unitMods: List<TechMod> = emptyList()
    var countryMods: Map<String, Double> = emptyMap()
    val modCache = HashMap<String, Map<String, Double>>()
    var signature = Long.MIN_VALUE
    /** XP gained from combat today (capped by `FIELD_EXPERIENCE_MAX_PER_DAY`). */
    var fieldToday = 0.0
    val commanders = LinkedHashMap<String, Commander>()
    var commandersLoaded = false
    var nextCheck = 0
    /** Templates the player (or the AI) created or changed, by name; deleted original templates. Saved. */
    val customTemplates = LinkedHashSet<String>()
    val deletedTemplates = LinkedHashSet<String>()
    /** Total army experience earned and spent (for the panels). */
    var earned = 0.0
    var spent = 0.0
    /** The tactic the country prefers (heavier weight in the pick), or null. */
    var preferredTactic: String? = null
    /** Equipment (units) destroyed in battle and sent back to the stockpile, since the game began. */
    var equipLost = 0.0
    var equipReturned = 0.0
    /** The AI's chosen template for new divisions (name) and the day of its next redesign. */
    var aiTemplate: String? = null
    var aiNext = 0
}

/**
 * The deep land army systems of one game: equipment variants and technology effects on division stats, division experience,
 * land doctrines, commanders and the division designer. It sits on a [MilitaryWorld] (which asks it for division stats) and reads
 * the country's technologies and ideas through providers the app sets. Every number comes from the user's own data; the places
 * where this engine invents a number or simplifies are marked SIMPLIFIED / ENGINE in the comments and listed in the README.
 */
class LandSystems(val world: MilitaryWorld, val defs: LandDefs, val doctrines: DoctrineDefs, val commanders: CommanderDefs, val ld: LandDefines) {
    // ------------------------------------------------------------------ providers
    /** Researched technologies of a country (the economy). */
    var researchedOf: (String) -> Set<String> = { emptySet() }
    /** Numeric modifiers of the ideas, decisions and dynamic modifiers of a country (the script world). */
    var ideaMods: (String) -> Map<String, Double> = { emptyMap() }
    /** Country start data for the history (`recruit_character`, doctrines). */
    var startOf: (String) -> CountryStart? = { null }
    /** Evaluates a `visible` trigger for a country (the script world); true when unknown. */
    var triggerOk: (String, Block?) -> Boolean = { _, _ -> true }
    /** The army book (armies hold their commander); set by the war simulation. */
    var book: () -> ArmyBook? = { null }
    var onNews: ((String, String) -> Unit)? = null
    var logger: ((String) -> Unit)? = null
    /** True while a division stands still out of battle in its own land (the war simulation); drilling, upgrades and mastery use it. */
    var idleOf: (Division) -> Boolean = { true }
    /** The economy's stockpile (equipment upgrades) and the upgrade share per day. */
    var logistics: () -> Logistics? = { null }
    var upgradePerDay: () -> Double = { 0.0 }

    private val calc = LandStatCalc(world.battalions)
    val countries = HashMap<String, LandCountry>()
    /** Bumped on any change the panels should redraw for (experience spent, template saved, doctrine picked, commander assigned). */
    var version = 0
    /** Bumped when the player's doctrine mastery grew (the doctrine window redraws on it; other windows must not rebuild every day). */
    var masteryVersion = 0

    fun country(tag: String): LandCountry = countries.getOrPut(tag) { newCountry(tag) }

    private fun newCountry(tag: String): LandCountry {
        val lc = LandCountry(tag)
        val st = startOf(tag)
        if (st != null) {
            val sd = StartDoctrines.of(st, world.date, doctrines)
            lc.doctrine.grand = sd.grand
            for ((sub, mastery) in sd.subs) {
                val s = doctrines.subs[sub] ?: continue
                val g = sd.grand?.let { doctrines.grand[it] }
                val track = s.tracks.firstOrNull { (g == null || it in g.tracks) && it !in lc.doctrine.picks } ?: continue
                lc.doctrine.picks[track] = DoctrinePick(sub, mastery)
            }
        }
        lc.xp = if (tag == playerTag) START_PLAYER_XP else 0.0
        lc.nextCheck = (tag.hashCode() and 0x7fffffff) % 10  // the commander and AI checks of the countries are spread over ten days
        return lc
    }

    /** The country the human plays (it starts with [START_PLAYER_XP] army experience: an ENGINE value, the history files give none). */
    var playerTag: String = ""

    // ------------------------------------------------------------------ modifiers and equipment

    /** Rebuild the modifier lists of [lc] if technologies, doctrine or ideas changed; bumps its stamp. Returns true when it changed. */
    fun refresh(lc: LandCountry): Boolean {
        val researched = researchedOf(lc.tag)
        val ideas = ideaMods(lc.tag)
        val sig = researched.size * 1_000_003L + lc.doctrine.version * 7919L + ideas.hashCode().toLong() * 31L + lc.doctrine.picks.hashCode()
        if (sig == lc.signature) return false
        lc.signature = sig
        val unit = ArrayList<TechMod>(); val cm = HashMap<String, Double>()
        fun take(m: TechMod) { if (m.scope.isEmpty()) cm.merge(m.key, m.value, Double::plus) else unit.add(m) }
        for (id in researched) defs.techs[id]?.mods?.forEach { take(it) }
        for (m in lc.doctrine.mods(doctrines)) take(m)
        for ((k, v) in ideas) cm.merge(k, v, Double::plus)
        lc.unitMods = unit; lc.countryMods = cm; lc.modCache.clear()
        lc.stamp++
        if (lc.tag == playerTag) version++
        return true
    }

    /** The country's modifiers and what it can build, as a context for the stat calculation. [lo] is the division's equipment mix (null = the best the country can build). */
    private fun contextFor(lc: LandCountry, lo: Loadout?): LandContext {
        val researched = researchedOf(lc.tag)
        val memo = HashMap<String, EquipmentStats?>()  // one stat calculation asks for the same archetype once per battalion and stat
        return LandContext({ arch -> if (memo.containsKey(arch)) memo[arch] else mixed(lo, arch, researched).also { memo[arch] = it } }, lc.unitMods, lc.countryMods, ld.armorVsAverage, lc.modCache)
    }

    private fun best(arch: String, researched: Set<String>): EquipmentStats? {
        val v = defs.bestVariant(arch, researched, world.date.year) ?: return null
        return defs.designed(v.id, researched) ?: v
    }

    private fun mixed(lo: Loadout?, arch: String, researched: Set<String>): EquipmentStats? {
        val m = lo?.shares?.get(arch)
        if (m == null || m.isEmpty()) return best(arch, researched)
        if (m.size == 1) { val id = m.keys.first(); return defs.designed(id, researched) ?: defs.equipment[id] }
        val total = m.values.sum().coerceAtLeast(1e-9)
        val acc = HashMap<String, Double>()
        for ((id, w) in m) { val e = defs.designed(id, researched) ?: defs.equipment[id] ?: continue; for ((k, v) in e.values) acc.merge(k, v * w / total, Double::plus) }
        return EquipmentStats(m.keys.first() + "+", arch, 0, acc)
    }

    /** Variant id of [arch] a new division of [tag] gets (the newest its technologies unlock). */
    fun bestVariantId(tag: String, arch: String): String? = defs.bestVariant(arch, researchedOf(tag), world.date.year)?.id

    /** The loadout a division starts with: forced OOB variants where given, else the newest buildable variants. */
    fun initialLoadout(d: Division): Loadout {
        val lo = Loadout()
        for (arch in world.needsOf(d.template).keys) {
            val forced = d.forcedVariants.firstOrNull { fv -> defs.equipment[fv.equipment]?.archetype == arch || fv.equipment == arch }
            val id = forced?.equipment ?: bestVariantId(d.owner, arch) ?: continue
            lo.single(arch, id)
        }
        return lo
    }

    fun loadoutOf(d: Division): Loadout = d.loadout ?: initialLoadout(d).also { d.loadout = it }

    /**
     * Division stats: the template with the equipment mix the division is made of, the technologies, doctrine and idea modifiers of its country.
     * Cached on the division until any of those change.
     */
    fun statsOf(d: Division): TemplateStats {
        val lc = country(d.owner)
        if (lc.signature == Long.MIN_VALUE) refresh(lc)
        val lo = loadoutOf(d)
        // stamp changes with technologies, doctrine and ideas; the loadout and template are compared by identity, its version by number
        val key = lc.stamp * 1_000_003L + lo.version
        d.statsCache?.let { if (d.statsKey == key && d.statsLoadout === lo && d.statsTemplate === d.template) return it }
        val s = calc.compute(d.template, contextFor(lc, lo))
        d.statsCache = s; d.statsKey = key; d.statsLoadout = lo; d.statsTemplate = d.template
        return s
    }

    /** Stats of [t] for country [tag] as if built now from the best equipment (the designer's numbers). */
    fun templateStats(tag: String, t: DivisionTemplate): TemplateStats {
        val lc = country(tag)
        if (lc.signature == Long.MIN_VALUE) refresh(lc)
        return calc.compute(t, contextFor(lc, null))
    }

    /** Equipment variant (stats) the designer shows for [arch]: what a division built now would use. */
    fun variantNow(tag: String, arch: String): EquipmentStats? = best(arch, researchedOf(tag))

    // ------------------------------------------------------------------ experience and combat bonuses

    /** Experience level 0..4 of a division (`UNIT_EXP_LEVELS`). */
    fun levelOf(experience: Double): Int { var n = 0; for (t in ld.expLevels) if (experience + 1e-9 >= t) n++; return n }

    fun levelName(level: Int): String = LEVEL_NAMES.getOrElse(level) { "Level $level" }

    /** The commander leading [d]'s army, if any, that is visible and not over the cap of divisions. */
    fun commanderOf(d: Division): Commander? {
        val b = book() ?: return null
        val a = b.armyOf(d.id) ?: return null
        val id = a.leader ?: return null
        val c = countries[d.owner]?.commanders?.get(id) ?: return null
        return if (c.visible) c else null
    }

    /** Effective skill of a commander: its own points plus the points of its traits (those the data lists). */
    fun skill(c: Commander, which: Int): Int {
        var s = when (which) { 0 -> c.attack; 1 -> c.defense; 2 -> c.planning; else -> c.logistics }
        for (t in c.def.traits) { val tr = commanders.traits[t] ?: continue; s += when (which) { 0 -> tr.attack; 1 -> tr.defense; 2 -> tr.planning; else -> tr.logistics } }
        return s
    }

    /** Attack modifier of a commander (`offence` of its attack skill) and defence modifier (`defence` of its defence skill), scaled down for an army above the divisions cap. */
    fun leaderMods(c: Commander, army: Army?): Pair<Double, Double> {
        val cap = if (c.role == "field_marshal") ld.fieldMarshalCap else ld.corpsCommanderCap
        val over = if (army == null || cap <= 0 || army.divisions.size <= cap) 1.0 else cap.toDouble() / army.divisions.size
        return commanders.skills.offence(c.role, skill(c, 0)) * over to commanders.skills.defence(c.role, skill(c, 1)) * over
    }

    /**
     * The extra attack and defence a division gets from its experience level, its commander and the field marshal of its army group. SIMPLIFIED: the level bonus is
     * [LEVEL_BONUS] per level (ENGINE value). The field marshal skill modifiers reach the division at `FIELD_MARSHAL_ARMY_BONUS_RATIO` (the game value) when its army
     * is among the first `FIELD_MARSHAL_ARMIES_CAP` of the group. Trait modifiers `army_infantry/armor/artillery_attack/defence_factor` of the commander (and the marshal
     * at the ratio) count by the share of the division regiments of that kind.
     */
    fun bonusOf(d: Division, attacking: Boolean = false): CombatBonus {
        val level = levelOf(d.experience)
        var att = level * LEVEL_BONUS; var def = level * LEVEL_BONUS
        val army = book()?.armyOf(d.id)
        val c = commanderOf(d)
        if (c != null) { val (a, df) = leaderMods(c, army); att += a; def += df }
        val fm = fieldMarshalOf(d)
        if (fm != null) { val (a, df) = leaderMods(fm, null); att += a * ld.fieldMarshalRatio; def += df * ld.fieldMarshalRatio }
        if (c != null || fm != null) {
            val sh = shares(d)
            att += sh[0] * leaderMod(d, "army_infantry_attack_factor") + sh[1] * leaderMod(d, "army_armor_attack_factor") + sh[2] * leaderMod(d, "army_artillery_attack_factor")
            def += sh[0] * leaderMod(d, "army_infantry_defence_factor") + sh[1] * leaderMod(d, "army_armor_defence_factor")
        }
        // planning (the game's PLANNING_* defines): the attackers of an army that has been preparing its offensive hit harder
        val plan = army?.planning ?: 0.0
        if (attacking) att += plan
        return CombatBonus(att, def, level, c, plan)
    }

    // ------------------------------------------------------------------ combat depth: field marshals, traits, tactics, dig-in, equipment

    /** The visible field marshal of the army group the army of [d] is in, if that army is within the marshal cap of armies. */
    fun fieldMarshalOf(d: Division): Commander? {
        val b = book() ?: return null
        val a = b.armyOf(d.id) ?: return null
        val g = b.groupOf(a.id) ?: return null
        val c = g.leader?.let { countries[d.owner]?.commanders?.get(it) } ?: return null
        if (!c.visible) return null
        return if (g.armies.indexOf(a.id) < groupCap(c)) c else null
    }

    /** Armies a field marshal commands effectively: `FIELD_MARSHAL_ARMIES_CAP` plus the `max_army_group_size` of its traits. */
    fun groupCap(c: Commander): Int = ld.fieldMarshalArmiesCap + traitMod(c, "max_army_group_size").toInt()

    /** Sum of the modifier [key] over the traits of [c] (the `modifier` blocks of `common/unit_leader` traits). */
    fun traitMod(c: Commander, key: String): Double {
        var s = 0.0
        for (t in c.def.traits) s += commanders.traits[t]?.mods?.get(key) ?: 0.0
        return s
    }

    /** Trait modifier [key] for a division: its army commander traits plus the field marshal traits at `FIELD_MARSHAL_ARMY_BONUS_RATIO`. */
    fun leaderMod(d: Division, key: String): Double {
        var s = 0.0
        commanderOf(d)?.let { s += traitMod(it, key) }
        fieldMarshalOf(d)?.let { s += traitMod(it, key) * ld.fieldMarshalRatio }
        return s
    }

    private fun countryMod(tag: String, key: String): Double = country(tag).countryMods[key] ?: 0.0
    private val shareCache = HashMap<DivisionTemplate, DoubleArray>()

    /** Share of a division regiments that are infantry, armour and artillery (by the battalion categories). */
    fun shares(d: Division): DoubleArray = shareCache.getOrPut(d.template) {
        val regs = d.template.regiments
        val out = DoubleArray(3)
        if (regs.isNotEmpty()) {
            for (s in regs) {
                val cat = world.battalions[s.unit]?.categories ?: continue
                if ("category_all_infantry" in cat) out[0]++
                if ("category_armor" in cat) out[1]++
                if ("category_artillery" in cat) out[2]++
            }
            for (i in 0..2) out[i] /= regs.size
        }
        out
    }

    /** Tactics the doctrines of a country enable (`enable_tactic`); the always-active ones need no enabling. */
    fun enabledTactics(tag: String): Set<String> = country(tag).doctrine.tactics(doctrines)

    /** Chance modifier for reserves to enter the front: the `land_reinforce_rate` of the country modifiers and the leader traits. */
    fun reinforceFactor(d: Division): Double = countryMod(d.owner, "land_reinforce_rate") + leaderMod(d, "land_reinforce_rate")

    /** Dig-in: most levels a division can reach (`UNIT_DIGIN_CAP` + `max_dig_in`, times `max_dig_in_factor`) and levels it gains a day (`UNIT_DIGIN_SPEED` times `dig_in_speed_factor`). */
    fun digCap(d: Division): Double =
        (ld.digInCap + countryMod(d.owner, "max_dig_in") + leaderMod(d, "max_dig_in")) * Math.max(0.0, 1.0 + countryMod(d.owner, "max_dig_in_factor") + leaderMod(d, "max_dig_in_factor"))
    fun digSpeed(d: Division): Double = ld.digInSpeed * Math.max(0.0, 1.0 + countryMod(d.owner, "dig_in_speed_factor") + leaderMod(d, "dig_in_speed_factor"))

    /** Supply consumption factor of a division (negative = less): the logistics skill table of its commander plus the field marshal at the ratio, and the traits `supply_consumption_factor`. */
    fun supplyFactor(d: Division): Double {
        var s = 0.0
        commanderOf(d)?.let { s += commanders.skills.supply(it.role, skill(it, 3)) + traitMod(it, "supply_consumption_factor") }
        fieldMarshalOf(d)?.let { s += (commanders.skills.supply(it.role, skill(it, 3)) + traitMod(it, "supply_consumption_factor")) * ld.fieldMarshalRatio }
        return s
    }

    /**
     * A division lost [lost] (fraction of its full strength) in battle: the equipment that belongs to it goes with it. `EQUIPMENT_COMBAT_LOSS_FACTOR` of it is
     * destroyed, the rest goes back to the stockpile (of the variants the division was using). Reinforcement draws the replacement from the stockpile again.
     */
    fun combatLoss(d: Division, lost: Double) {
        if (lost <= 0.0) return
        val lc = country(d.owner)
        val needs = world.needsOf(d.template)
        val lo = loadoutOf(d)
        val keep = 1.0 - ld.equipmentLossFactor
        val lg = logistics()
        for ((arch, n) in needs) {
            val units = n * lost
            if (units <= 0.0) continue
            lc.equipLost += units * ld.equipmentLossFactor
            val back = units * keep
            if (back <= 0.0 || lg == null) continue
            val m = lo.shares[arch]
            val tot = m?.values?.sum() ?: 0.0
            if (m == null || tot <= 1e-9) bestVariantId(d.owner, arch)?.let { lg.returnEquipment(d.owner, it, back) }
            else for ((v, w) in m) lg.returnEquipment(d.owner, v, back * w / tot)
            lc.equipReturned += back
        }
    }

    /** The tactic definitions (set by the app so the AI can pick a preferred tactic). */
    var tacticDefs: TacticDefs? = null

    /**
     * Once a day: an army on the offensive gains `PLANNING_GAIN` x (1 + the commander's `planning_speed`) up to `PLANNING_MAX` + the commander's `max_planning`;
     * any other army loses `PLANNING_DECAY`. SIMPLIFIED: no battle plans with orders of their own, no loss when the player gives orders by hand, no HQ distance.
     */
    fun planningDaily() {
        val b = book() ?: return
        for (a in b.armies.values) {
            val c = a.leader?.let { countries[a.owner]?.commanders?.get(it) }?.takeIf { it.visible }
            val fm = b.groupOf(a.id)?.leader?.let { countries[a.owner]?.commanders?.get(it) }?.takeIf { it.visible }
            if (a.mode == ArmyMode.ATTACK) {
                val speed = 1.0 + (c?.let { commanders.skills.planningSpeed(it.role, skill(it, 2)) + traitMod(it, "planning_speed") } ?: 0.0) +
                    (fm?.let { (commanders.skills.planningSpeed(it.role, skill(it, 2)) + traitMod(it, "planning_speed")) * ld.fieldMarshalRatio } ?: 0.0)
                val cap = ld.planningMax + (c?.let { commanders.skills.maxPlanning(it.role, skill(it, 2)) } ?: 0.0)
                a.planning = Math.min(cap, a.planning + ld.planningGain * speed)
            } else a.planning = Math.max(0.0, a.planning - ld.planningDecay)
        }
    }

    // ------------------------------------------------------------------ reinforcements and upgrades

    /**
     * A division got reinforcements: [drawn] maps archetype -> variant -> units taken, [needs] is the template's equipment need (units for a full division),
     * [strengthBefore] is the strength before the gain. The loadout shifts towards the variants that arrived.
     */
    fun reinforced(d: Division, strengthBefore: Double, drawn: Map<String, Map<String, Double>>, needs: Map<String, Int>) {
        val lo = loadoutOf(d)
        for ((arch, byVariant) in drawn) {
            val need = (needs[arch] ?: 0).toDouble()
            if (need <= 0.0) continue
            for ((variant, units) in byVariant) lo.add(arch, variant, units / need, strengthBefore)
        }
    }

    /**
     * A division trained in game came out: its loadout is what was taken from the stockpile ([taken]: archetype -> variant -> units), and it deploys with the
     * experience its training days gave, up to `DEPLOY_TRAINING_MAX_LEVEL` (`UNIT_EXPERIENCE_PER_TRAINING_DAY`).
     */
    fun deployed(d: Division, taken: Map<String, Map<String, Double>>) {
        val lo = Loadout()
        for ((arch, m) in taken) {
            val tot = m.values.sum()
            if (tot <= 1e-9) continue
            for ((v, u) in m) if (u > 0.0) lo.shares.getOrPut(arch) { LinkedHashMap() }[v] = u / tot
        }
        for (arch in world.needsOf(d.template).keys) if (!lo.shares.containsKey(arch)) bestVariantId(d.owner, arch)?.let { lo.shares[arch] = linkedMapOf(it to 1.0) }
        lo.version++
        d.loadout = lo
        val days = world.trainingDaysOf(d.template)
        d.experience = Math.min(ld.expLevels.getOrElse(ld.deployTrainingMaxLevel - 1) { 0.1 }, days * ld.expPerTrainingDay)
        version++
    }

    /**
     * Equipment upgrade, ENGINE rule (the PC upgrades through the production and upgrade screens): an idle division in supply swaps one reinforcement chunk of its
     * oldest equipment variant for the newest variant the stockpile has, per archetype, when that one is newer.
     */
    fun upgradeStep(d: Division, lg: Logistics, chunk: Double): Boolean {
        val lo = d.loadout ?: return false
        // most divisions already have the newest equipment: look without allocating before doing the work
        var behind = false
        for ((arch, m) in lo.shares) { val newest = defs.variantsByArchetype[arch]?.firstOrNull() ?: continue; if (m.size != 1 || m.keys.first() != newest.id) { behind = true; break } }
        if (!behind) return false
        val needs = world.needsOf(d.template)
        var any = false
        for ((arch, m) in lo.shares.toList()) {
            val need = (needs[arch] ?: continue).toDouble() * d.strength
            if (need <= 0.0) continue
            val oldest = m.entries.filter { it.value > 1e-3 }.minWithOrNull(compareBy({ defs.equipment[it.key]?.year ?: 0 }, { it.key }))?.key ?: continue
            val newest = defs.variantsByArchetype[arch]?.firstOrNull() ?: continue
            if (oldest == newest.id) continue
            val want = Math.min(chunk, m[oldest] ?: 0.0) * need
            val got = lg.upgrade(d.owner, arch, want, oldest) ?: continue
            lo.swap(arch, got.first, got.second / need, { it == oldest })
            any = true
        }
        return any
    }

    // ------------------------------------------------------------------ army experience

    fun addXp(tag: String, amount: Double) {
        val lc = country(tag)
        val before = lc.xp
        lc.xp = (lc.xp + amount).coerceIn(0.0, ld.maxArmyExperience)
        if (amount > 0) lc.earned += lc.xp - before
        // the panels redraw on `version`: only for the player's country and only when the whole number they show changed (a daily drill trickle must not rebuild open windows)
        if (tag == playerTag && Math.floor(before) != Math.floor(lc.xp)) version++
    }

    fun spendXp(tag: String, amount: Double): Boolean {
        val lc = country(tag)
        if (lc.xp + 1e-9 < amount) return false
        lc.xp -= amount; lc.spent += amount; version++
        return true
    }

    // ------------------------------------------------------------------ combat hooks (called by WarSim)

    /** One battle hour passed. [fought] are the divisions that fought (front line), [casualties] the men lost per country this hour. */
    fun onCombatHour(fought: Collection<Division>, casualties: Map<String, Double>) {
        if (fought.isEmpty()) return
        val total = casualties.values.sum()
        val owners = HashSet<String>()
        val perArmy = HashMap<Int, Int>()
        val b = book()
        for (d in fought) {
            d.combatHours++
            d.experience = Math.min(1.0, d.experience + ld.expPerCombatHour * expGainFactor(d.owner))
            owners.add(d.owner)
            b?.armyOf(d.id)?.let { perArmy.merge(it.id, 1, Int::plus) }
        }
        // FIELD_EXPERIENCE_SCALE per man lost (both sides), at most FIELD_EXPERIENCE_MAX_PER_DAY a day per country
        for (o in owners) {
            val lc = country(o)
            val gain = Math.min(total * ld.fieldExpScale, Math.max(0.0, ld.fieldExpMaxPerDay - lc.fieldToday))
            if (gain > 0.0) { lc.fieldToday += gain; addXp(o, gain) }
        }
        if (b != null) for ((aid, n) in perArmy) {
            val army = b.armies[aid] ?: continue
            val id = army.leader ?: continue
            val c = countries[army.owner]?.commanders?.get(id) ?: continue
            giveCommanderXp(c, n * ld.leaderXpPerUnit * ld.leaderXpScale)
            // the field marshal of the army group gets FIELD_MARSHAL_XP_RATIO of it
            b.groupOf(army.id)?.leader?.let { countries[army.owner]?.commanders?.get(it) }?.let { fm -> giveCommanderXp(fm, n * ld.leaderXpPerUnit * ld.leaderXpScale * ld.fieldMarshalXpRatio) }
        }
    }

    private fun expGainFactor(tag: String): Double = (1.0 + (country(tag).countryMods["experience_gain_army_factor"] ?: 0.0)).coerceAtLeast(0.0)

    fun giveCommanderXp(c: Commander, amount: Double) {
        c.xp += amount
        while (true) {
            val need = commanders.skills.costOfLevel(c.role, c.level + 1)
            if (c.xp + 1e-9 < need || c.level >= commanders.skills.maxLevel) break
            c.level++
            val rng = Random(c.id.hashCode() * 31L + c.level)
            repeat(ld.commanderLevelUpStats) {
                when (rng.nextInt(4)) { 0 -> c.attack++; 1 -> c.defense++; 2 -> c.planning++; else -> c.logistics++ }
            }
            version++
            onNews?.invoke(c.def.tag, "${c.def.nameKey} reached level ${c.level}")
        }
    }

    /** A division lost [men] in battle. */
    fun casualty(d: Division, men: Double) { d.casualties += men }

    // ------------------------------------------------------------------ daily

    /** Once a game day (the economy's daily tick calls it). [idle] says whether a division stands still out of battle in its own land; [lg] (the economy) supplies equipment for upgrades. */
    fun daily(day: Long, idle: (Division) -> Boolean = idleOf, lg: Logistics? = logistics(), upgradePerDay: Double = upgradePerDay()) {
        val t0 = System.nanoTime()
        dailyWork(day, idle, lg, upgradePerDay)
        val dt = System.nanoTime() - t0
        tickNanos += dt; ticks++; if (dt > maxTickNanos) maxTickNanos = dt
        if (ticks % 30 == 0) logger?.invoke("land: daily tick ${String.format(java.util.Locale.US, "%.2f", tickNanos / 1e6 / ticks)} ms average, ${String.format(java.util.Locale.US, "%.2f", maxTickNanos / 1e6)} ms worst, ${world.divisions.size} divisions")
    }

    private var tickNanos = 0L; private var ticks = 0; private var maxTickNanos = 0L

    private fun dailyWork(day: Long, idle: (Division) -> Boolean, lg: Logistics?, upgradePerDay: Double) {
        planningDaily()
        val byOwner = HashMap<String, ArrayList<Division>>()
        for (d in world.divisions) if (!d.removed) byOwner.getOrPut(d.owner) { ArrayList() }.add(d)
        val trainCap = ld.expLevels.getOrElse(ld.trainingMaxLevel - 1) { 0.3 }
        for ((tag, list) in byOwner) {
            val lc = country(tag)
            lc.fieldToday = 0.0
            refresh(lc)
            // idle divisions drill: UNIT_EXPERIENCE_PER_TRAINING_DAY up to the level TRAINING_MAX_LEVEL
            var drilling = 0
            for (d in list) if (idle(d) && d.experience < trainCap) { d.experience = Math.min(trainCap, d.experience + ld.expPerTrainingDay); drilling++ }
            // SIMPLIFIED country experience from training: the PC counts divisions on training orders; here every idle division drills, scaled by their share up to the daily cap
            if (drilling > 0) addXp(tag, ld.trainingMaxDailyExp * Math.min(1.0, drilling / TRAINING_DIVISIONS_FOR_MAX))
            masteryDaily(lc, list, idle)
            if (lg != null && upgradePerDay > 0.0) for (d in list) if (idle(d)) upgradeStep(d, lg, upgradePerDay)
            if (day >= lc.nextCheck) { lc.nextCheck = (day + 10).toInt(); loadCommanders(lc); if (tag != playerTag) aiDaily(lc, day) }
        }
        // the AI template searches that are running get their few milliseconds
        if (templateAi.activeJobs().isNotEmpty()) {
            val t0 = System.nanoTime()
            try {
                for ((tag, r) in templateAi.workAll(TemplateAi.DAILY_BUDGET_NANOS))
                    logger?.invoke("ai template: $tag designed ${r.template.name} (+${(r.gain * 100).toInt()}%, ${r.steps.size} steps, ${r.evals} candidates, ${r.xp.toInt()} xp)")
            } catch (e: RuntimeException) { logger?.invoke("ai template failed: $e"); templateAi.clear() }
            io.cwmobile.Perf.slow("ai.redesign", t0)
        }
    }

    /** Doctrine mastery: each track gathers up to MAX_MONTHLY_MASTERY_GAIN a month from the manpower of the divisions in its categories. SIMPLIFIED (see README). */
    private val masteryPer = java.util.IdentityHashMap<DivisionTemplate, HashMap<String, Double>>()

    private fun masteryDaily(lc: LandCountry, divs: List<Division>, idle: (Division) -> Boolean) {
        if (lc.doctrine.picks.isEmpty()) return
        val counts = java.util.IdentityHashMap<DivisionTemplate, DoubleArray>()
        for (d in divs) counts.getOrPut(d.template) { DoubleArray(2) }[if (idle(d)) 0 else 1]++
        var changed = false; var unlocked = false
        for ((track, pick) in lc.doctrine.picks) {
            val sub = doctrines.subs[pick.sub] ?: continue
            if (lc.doctrine.trackDone(doctrines, track)) continue
            val tr = doctrines.tracks[track]
            val cats = if (sub.masteryCategories.isNotEmpty() || sub.masterySubUnits.isNotEmpty()) sub.masteryCategories else tr?.categories ?: emptySet()
            val subs = if (sub.masteryCategories.isNotEmpty() || sub.masterySubUnits.isNotEmpty()) sub.masterySubUnits else tr?.subUnits ?: emptySet()
            val mult = sub.masteryMultiplier ?: tr?.masteryMultiplier ?: 1.0
            // the manpower a template gives this track is the same for every division of it: count the divisions per template and idle state first
            var mp = 0.0
            val key = track + "|" + pick.sub
            for ((t, c) in counts) {
                val per = masteryPer.getOrPut(t) { HashMap() }.getOrPut(key) {
                    var m = 0.0
                    for (s in t.allSlots) { val def = world.battalions[s.unit] ?: continue; if (def.id in subs || def.categories.any { it in cats }) m += def.manpower }
                    m
                }
                mp += per * (c[0] * doctrines.trainingMasteryFactor + c[1])
            }
            val gain = doctrines.maxMonthlyMastery / 30.0 * Math.min(1.0, mp * mult / doctrines.baseMasteryManpower)
            if (gain > 0.0) {
                val before = lc.doctrine.unlocked(doctrines, track)
                pick.mastery += gain; changed = true
                // the modifiers (and with them every division's cached stats) only change when a reward or the track milestone unlocks
                if (lc.doctrine.unlocked(doctrines, track) != before) unlocked = true
            }
        }
        if (unlocked) lc.doctrine.version++
        if (changed && lc.tag == playerTag) masteryVersion++  // only the doctrine window shows the mastery bar
    }

    // ------------------------------------------------------------------ doctrines

    /** Choose grand doctrine [id] for [tag]; costs the doctrine's xp (the history gives most countries theirs at the start). */
    fun pickGrand(tag: String, id: String): String? {
        val g = doctrines.grand[id] ?: return "Unknown doctrine"
        val lc = country(tag)
        if (lc.doctrine.grand == id) return "Already active"
        val cost = g.xpCost.toDouble()  // SIMPLIFIED: the first grand doctrine costs the same as a change
        if (lc.xp + 1e-9 < cost) return "Needs ${cost.toInt()} army experience"
        spendXp(tag, cost)
        lc.doctrine.grand = id
        // picks of tracks the new grand doctrine does not have are dropped
        lc.doctrine.picks.keys.removeAll { it !in g.tracks }
        lc.doctrine.version++
        refresh(lc)
        return null
    }

    /** Pick sub-doctrine [sub] for [track]; returns an error text or null. Replacing an active one costs the same and loses its mastery. */
    fun pickSub(tag: String, track: String, sub: String): String? {
        val lc = country(tag)
        lc.doctrine.whyNot(doctrines, track, sub, lc.xp)?.let { return it }
        val s = doctrines.subs[sub]!!
        spendXp(tag, s.xpCost.toDouble())
        lc.doctrine.picks[track] = DoctrinePick(sub, 0.0)
        lc.doctrine.version++
        refresh(lc)
        onNews?.invoke(tag, "Doctrine ${s.name ?: sub} activated")
        return null
    }

    /** Effect `set_grand_doctrine`: the grand doctrine is set without paying (the script gives it). */
    fun setGrand(tag: String, id: String): Boolean {
        val g = doctrines.grand[id] ?: return false
        val lc = country(tag)
        lc.doctrine.grand = id
        lc.doctrine.picks.keys.removeAll { it !in g.tracks }
        lc.doctrine.version++
        refresh(lc)
        return true
    }

    /** Effect `recruit_character`: a land commander joins the officer corps of [tag]. */
    fun recruit(tag: String, id: String): Boolean {
        val def = commanders.characters[id] ?: return false
        val lc = country(tag); loadCommanders(lc)
        if (lc.commanders.containsKey(id)) return true
        lc.commanders[id] = Commander(def).also { it.visible = triggerOk(tag, def.visible) }
        version++
        return true
    }

    /** Effect `retire_character`: the commander stops serving (it stays in the list but is not visible, so it cannot lead). */
    fun retire(tag: String, id: String) {
        val c = country(tag).commanders[id] ?: return
        c.visible = false
        version++
    }

    /** The AI that improves division templates (see [TemplateAi]). */
    val templateAi: TemplateAi by lazy { TemplateAi(this) }

    private fun aiDaily(lc: LandCountry, day: Long = 0L) {
        if (lc.doctrine.grand == null) {
            // ENGINE rule: a country the history gave no grand doctrine takes one as soon as it can pay: armour-heavy armies the mobile one, others by tag
            val divs = world.divisionsOf(lc.tag)
            val mobile = divs.count { d -> d.template.regiments.any { r -> world.battalions[r.unit]?.group.let { it == "armor" || it == "mobile" } } }
            val order = listOf("new_mobile_warfare", "superior_firepower", "grand_battleplan", "mass_assault").filter { it in doctrines.grand }
            val pick = if (divs.isNotEmpty() && mobile * 4 >= divs.size) order.firstOrNull() else order.drop(1).let { rest -> if (rest.isEmpty()) order.firstOrNull() else rest[(lc.tag.hashCode() and 0x7fffffff) % rest.size] }
            if (pick != null) pickGrand(lc.tag, pick)
        }
        val g = lc.doctrine.grand?.let { doctrines.grand[it] } ?: return
        for (track in g.tracks) {
            if (lc.doctrine.picks.containsKey(track)) continue
            val s = doctrines.subsOf(track).firstOrNull { lc.doctrine.whyNot(doctrines, track, it.id, lc.xp) == null } ?: continue
            pickSub(lc.tag, track, s.id)
        }
        autoAssign(lc.tag)
        // preferred tactic: a country without one picks one now and then (AI_PREFERRED_TACTIC_WEEKLY_CHANGE_CHANCE a week; this runs every ten days)
        if (lc.preferredTactic == null) {
            val td = tacticDefs
            if (td != null) {
                val rng = TacticSystem.rng(lc.tag.hashCode() * 31L + day)  // mixed seed: java.util.Random(seed) gives near-equal first draws for nearby seeds, so the 7 percent chance would be fixed per country
                if (rng.nextDouble() < ld.preferredTacticChance * 10.0 / 7.0) {
                    val en = enabledTactics(lc.tag)
                    val opts = td.tactics.values.filter { (it.active || it.id in en) && it.onlyShowFor == null && it.displayPhase == null && it.id != "tactic_basic_attack" && it.id != "tactic_basic_defend" }
                    opts.sortedBy { it.id }.let { if (it.isNotEmpty()) lc.preferredTactic = it[rng.nextInt(it.size)].id }
                }
            }
        }
        // template redesign: a country improves its main template with its technologies every REDESIGN_DAYS days
        if (day >= lc.aiNext) {
            lc.aiNext = (day + TemplateAi.REDESIGN_DAYS).toInt()
            // the search is a job that gets a few milliseconds a day (see [workAll] in dailyWork); countries without army experience to spend do not start one
            if (lc.xp >= TemplateAi.XP_RESERVE + 5.0) templateAi.start(lc.tag)
        }
    }

    // ------------------------------------------------------------------ commanders

    /** Recruit the characters of the country's history (once) and refresh which are visible. */
    fun loadCommanders(lc: LandCountry) {
        if (!lc.commandersLoaded) {
            lc.commandersLoaded = true
            val st = startOf(lc.tag)
            val ids = if (st != null) CommanderDefs.recruited(st, world.date) else emptyList()
            for (id in ids) { val def = commanders.characters[id] ?: continue; lc.commanders[id] = Commander(def) }
        }
        for (c in lc.commanders.values) c.visible = triggerOk(lc.tag, c.def.visible)
    }

    fun commandersOf(tag: String): List<Commander> { val lc = country(tag); loadCommanders(lc); return lc.commanders.values.filter { it.visible }.toList() }

    /** Put [c] in charge of [army] (taking it from any other army); null clears the army's commander. */
    fun assign(army: Army, c: Commander?) {
        val lc = country(army.owner)
        army.leader?.let { old -> lc.commanders[old]?.army = 0 }
        if (c != null) {
            b()?.armies?.get(c.army)?.let { if (it !== army) it.leader = null }
            c.army = army.id
            army.leader = c.id
        } else army.leader = null
        b()?.bump()
        version++
    }

    private fun b() = book()

    /** Put field marshal [c] in charge of army group [g] (taking him from any other group or army); null clears it. Returns an error text or null. */
    fun assignGroup(g: ArmyGroup, c: Commander?): String? {
        val lc = country(g.owner)
        if (c != null && c.role != "field_marshal") return "Only field marshals command army groups"
        g.leader?.let { old -> lc.commanders[old]?.group = 0 }
        if (c != null) {
            b()?.groups?.get(c.group)?.let { if (it !== g && it.leader == c.id) it.leader = null }
            b()?.armies?.get(c.army)?.let { if (it.leader == c.id) assign(it, null) }
            c.group = g.id
            g.leader = c.id
        } else g.leader = null
        b()?.bump()
        version++
        return null
    }

    /**
     * AI choice (the game's ARMY_LEADER_ASSIGN_* weights, simplified): free field marshals each take an army group of up to `FIELD_MARSHAL_ARMIES_CAP` armies (the armies
     * without a group, biggest first; the AI makes the groups itself); armies without a commander get the free corps commander with the best
     * `20 x attack + 10 x defence + 7 x logistics + 7 x planning + 50 x level`; a field marshal left over leads an army when no corps commander is left.
     */
    fun autoAssign(tag: String) {
        val bk = book() ?: return
        val lc = country(tag); loadCommanders(lc)
        fun leadsArmy(c: Commander) = bk.armies[c.army]?.let { it.owner == tag && it.leader == c.id } == true
        fun leadsGroup(c: Commander) = bk.groups[c.group]?.let { it.owner == tag && it.leader == c.id } == true
        val free = lc.commanders.values.filter { it.visible && !leadsArmy(it) && !leadsGroup(it) }.toMutableList()
        val armies = bk.of(tag).sortedByDescending { it.divisions.size }
        // groups whose marshal is gone get a new one, then the armies without a group are put in new groups
        for (g in bk.groupsOf(tag)) {
            if (g.leader != null && lc.commanders[g.leader!!]?.visible == true) continue
            val fm = free.filter { it.role == "field_marshal" }.maxByOrNull { score(it) } ?: break
            free.remove(fm); assignGroup(g, fm)
        }
        val ungrouped = armies.filter { bk.groupOf(it.id) == null }.toMutableList()
        while (ungrouped.isNotEmpty()) {
            val fm = free.filter { it.role == "field_marshal" }.maxByOrNull { score(it) } ?: break
            free.remove(fm)
            val take = ungrouped.take(groupCap(fm))
            ungrouped.removeAll(take.toSet())
            val g = bk.createGroup(tag, take.map { it.id }) ?: continue
            assignGroup(g, fm)
        }
        val corps = free.filter { it.role != "field_marshal" }.toMutableList()
        val marshals = free.filter { it.role == "field_marshal" }.toMutableList()
        for (a in armies) {
            if (a.leader != null) continue
            val pick = corps.maxByOrNull { score(it) } ?: marshals.maxByOrNull { score(it) } ?: break
            corps.remove(pick); marshals.remove(pick)
            assign(a, pick)
        }
    }

    fun score(c: Commander): Double = 20.0 * skill(c, 0) + 10.0 * skill(c, 1) + 7.0 * skill(c, 3) + 7.0 * skill(c, 2) + 50.0 * c.level + 5.0 * c.def.traits.size

    // ------------------------------------------------------------------ reset and save

    /** Build the modifier lists and the officer corps of every country that has divisions, so the first game day does not pay for it. */
    fun warmUp() {
        val tags = HashSet<String>()
        for (d in world.divisions) tags.add(d.owner)
        for (t in tags) { val lc = country(t); refresh(lc) }
        loadCommanders(country(playerTag))
    }

    /** Back to the start of a game: designer changes, experience, doctrines, commanders. */
    fun reset() {
        templateAi.clear()
        for (oob in world.allOobs()) oob.resetTemplates()
        for (d in world.divisions) {
            d.template = d.startTemplate
            d.experience = d.experienceFactor.coerceIn(0.0, 1.0); d.loadout = null; d.statsCache = null; d.statsKey = Long.MIN_VALUE
            d.casualties = 0.0; d.combatHours = 0
        }
        countries.clear()
        version++
    }

    companion object {
        const val START_PLAYER_XP = 100.0
        /** ENGINE value (the game's own level bonus is not in the data files): attack and defence per division experience level. */
        const val LEVEL_BONUS = 0.03
        /** Idle divisions needed for the full daily drill experience. */
        const val TRAINING_DIVISIONS_FOR_MAX = 20.0
        val LEVEL_NAMES = listOf("Green", "Trained", "Regular", "Seasoned", "Veterans")
    }
}
