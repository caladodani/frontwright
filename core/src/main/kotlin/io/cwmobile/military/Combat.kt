package io.cwmobile.military

import io.cwmobile.data.DataRoot
import java.util.Random

/**
 * Land combat numbers read from `NMilitary` in the user's the common/defines lua files (names are the game's own, defaults are the
 * values shipped with the data this was written against, used when the file is missing or a key is absent).
 */
class CombatDefines(private val v: Map<String, Double> = emptyMap()) {
    private fun d(k: String, def: Double) = v[k] ?: def

    /** `LAND_COMBAT_STR_DICE_SIZE`: a hit rolls 1..this for strength damage. */
    val strDice: Int by lazy(LazyThreadSafetyMode.NONE) { d("LAND_COMBAT_STR_DICE_SIZE", 2.0).toInt().coerceAtLeast(1) }
    /** `LAND_COMBAT_ORG_DICE_SIZE`: a hit rolls 1..this for organisation damage. */
    val orgDice: Int by lazy(LazyThreadSafetyMode.NONE) { d("LAND_COMBAT_ORG_DICE_SIZE", 4.0).toInt().coerceAtLeast(1) }
    val strDamage: Double by lazy(LazyThreadSafetyMode.NONE) { d("LAND_COMBAT_STR_DAMAGE_MODIFIER", 0.060) }
    val orgDamage: Double by lazy(LazyThreadSafetyMode.NONE) { d("LAND_COMBAT_ORG_DAMAGE_MODIFIER", 0.053) }
    /** `BASE_CHANCE_TO_AVOID_HIT` (percent): chance a defender with defence left avoids an incoming attack. */
    val avoidWithDefence: Double by lazy(LazyThreadSafetyMode.NONE) { d("BASE_CHANCE_TO_AVOID_HIT", 90.0) / 100.0 }
    /** `CHANCE_TO_AVOID_HIT_AT_NO_DEF` (percent). */
    val avoidNoDefence: Double by lazy(LazyThreadSafetyMode.NONE) { d("CHANCE_TO_AVOID_HIT_AT_NO_DEF", 60.0) / 100.0 }
    /** `COMBAT_MINIMUM_TIME` in hours: a battle cannot end earlier. */
    val minHours: Int by lazy(LazyThreadSafetyMode.NONE) { d("COMBAT_MINIMUM_TIME", 4.0).toInt() }
    val stackingStart: Int by lazy(LazyThreadSafetyMode.NONE) { d("COMBAT_STACKING_START", 5.0).toInt() }
    val stackingPenalty: Double by lazy(LazyThreadSafetyMode.NONE) { d("COMBAT_STACKING_PENALTY", -0.02) }
    val riverPenalty: Double by lazy(LazyThreadSafetyMode.NONE) { d("RIVER_CROSSING_PENALTY", -0.3) }
    val riverPenaltyLarge: Double by lazy(LazyThreadSafetyMode.NONE) { d("RIVER_CROSSING_PENALTY_LARGE", -0.6) }
    /** Org regained per hour is cut/boosted by these (`FASTER_ORG_REGAIN_*`, `SLOWER_ORG_REGAIN_*`). */
    val fasterRegainLevel: Double by lazy(LazyThreadSafetyMode.NONE) { d("FASTER_ORG_REGAIN_LEVEL", 0.25) }
    val fasterRegainMult: Double by lazy(LazyThreadSafetyMode.NONE) { d("FASTER_ORG_REGAIN_MULT", 1.0) }
    val slowerRegainLevel: Double by lazy(LazyThreadSafetyMode.NONE) { d("SLOWER_ORG_REGAIN_LEVEL", 0.80) }
    val slowerRegainMult: Double by lazy(LazyThreadSafetyMode.NONE) { d("SLOWER_ORG_REGAIN_MULT", -0.5) }
    /** `ORG_LOSS_FACTOR_ON_CONQUER`: share of max organisation lost by a division that takes a province. */
    val conquerOrgLoss: Double by lazy(LazyThreadSafetyMode.NONE) { d("ORG_LOSS_FACTOR_ON_CONQUER", 0.2) }

    /** `REINFORCEMENT_MANPOWER_CHUNK`: share of a template's manpower delivered in one reinforcement chunk. */
    val reinforceChunk: Double by lazy(LazyThreadSafetyMode.NONE) { d("REINFORCEMENT_MANPOWER_CHUNK", 0.1).coerceIn(0.005, 1.0) }
    /** `BASE_CONDITIONAL_PEACE_MONTHS` (a war must last this long before a surrender is possible) in days: the AI's stalemate time. */
    val stalemateDays: Int get() = (d("BASE_CONDITIONAL_PEACE_MONTHS", 3.0) * 30).toInt()

    /** `BASE_SURRENDER_LIMIT` (NCountry): share of a country's victory point worth the enemy must hold before it surrenders. */
    val surrenderLimit: Double by lazy(LazyThreadSafetyMode.NONE) { d("BASE_SURRENDER_LIMIT", 0.8).coerceIn(0.2, 1.0) }
    /** `DAYS_OF_WAR_BEFORE_SURRENDER`: a war must be this old before anyone can capitulate in it. */
    val daysBeforeSurrender: Int by lazy(LazyThreadSafetyMode.NONE) { d("DAYS_OF_WAR_BEFORE_SURRENDER", 7.0).toInt() }

    // ---- combat depth: tactics, forts, dig-in, reinforcement, air, equipment
    /** `TACTIC_SWAP_FREQUENCEY`: hours between the tactic picks of a battle. */
    val tacticSwapHours: Int by lazy(LazyThreadSafetyMode.NONE) { d("TACTIC_SWAP_FREQUENCEY", 12.0).toInt().coerceAtLeast(1) }
    /** `INITIATIVE_PICK_COUNTER_ADVANTAGE_FACTOR`: chance per level of skill advantage to pick a counter tactic. */
    val counterAdvantage: Double by lazy(LazyThreadSafetyMode.NONE) { d("INITIATIVE_PICK_COUNTER_ADVANTAGE_FACTOR", 0.35) }
    /** `COUNTRY_PREFERRED_TACTIC_WEIGHT_FACTOR`. */
    val preferredTacticWeight: Double by lazy(LazyThreadSafetyMode.NONE) { d("COUNTRY_PREFERRED_TACTIC_WEIGHT_FACTOR", 0.25) }
    /** `BASE_FORT_PENALTY` (negative): attack penalty of the attackers per land fort level of the province. */
    val fortPenalty: Double by lazy(LazyThreadSafetyMode.NONE) { d("BASE_FORT_PENALTY", -0.15) }
    /** `DIG_IN_FACTOR` per dug-in level, `UNIT_DIGIN_CAP` levels at most, `UNIT_DIGIN_SPEED` levels a day. */
    val digInFactor: Double by lazy(LazyThreadSafetyMode.NONE) { d("DIG_IN_FACTOR", 0.02) }
    val digInCap: Double by lazy(LazyThreadSafetyMode.NONE) { d("UNIT_DIGIN_CAP", 5.0) }
    val digInSpeed: Double by lazy(LazyThreadSafetyMode.NONE) { d("UNIT_DIGIN_SPEED", 1.0) }
    /** `REINFORCE_CHANCE` per hour for a reserve division to enter a free slot of the front, plus `SPEED_REINFORCEMENT_BONUS` per 100 percent of speed above infantry (up to 200 percent). */
    val reinforceChance: Double by lazy(LazyThreadSafetyMode.NONE) { d("REINFORCE_CHANCE", 0.02) }
    val speedReinforceBonus: Double by lazy(LazyThreadSafetyMode.NONE) { d("SPEED_REINFORCEMENT_BONUS", 0.01) }
    /** `MULTIPLE_COMBATS_PENALTY` (negative) and `FLANKED_PROVINCES_COUNT`. */
    val multipleCombatsPenalty: Double by lazy(LazyThreadSafetyMode.NONE) { d("MULTIPLE_COMBATS_PENALTY", -0.5) }
    val flankedProvinces: Int by lazy(LazyThreadSafetyMode.NONE) { d("FLANKED_PROVINCES_COUNT", 3.0).toInt().coerceAtLeast(2) }
    /** Air-to-ground dice and damage (`LAND_AIR_COMBAT_*`) and the CAS cap per enemy width. */
    val airStrDice: Int by lazy(LazyThreadSafetyMode.NONE) { d("LAND_AIR_COMBAT_STR_DICE_SIZE", 2.0).toInt().coerceAtLeast(1) }
    val airOrgDice: Int by lazy(LazyThreadSafetyMode.NONE) { d("LAND_AIR_COMBAT_ORG_DICE_SIZE", 5.0).toInt().coerceAtLeast(1) }
    val airStrDamage: Double by lazy(LazyThreadSafetyMode.NONE) { d("LAND_AIR_COMBAT_STR_DAMAGE_MODIFIER", 0.035) }
    val airOrgDamage: Double by lazy(LazyThreadSafetyMode.NONE) { d("LAND_AIR_COMBAT_ORG_DAMAGE_MODIFIER", 0.035) }
    val airPlanesPerWidth: Double by lazy(LazyThreadSafetyMode.NONE) { d("LAND_AIR_COMBAT_MAX_PLANES_PER_ENEMY_WIDTH", 3.0) }
    /** `EQUIPMENT_COMBAT_LOSS_FACTOR`: share of the equipment that belongs to lost strength and is destroyed; the rest returns to the stockpile. */
    val equipmentLossFactor: Double by lazy(LazyThreadSafetyMode.NONE) { d("EQUIPMENT_COMBAT_LOSS_FACTOR", 0.70).coerceIn(0.0, 1.0) }
    /** `FIELD_MARSHAL_ARMY_BONUS_RATIO`: share of a field marshal's bonuses its armies get. */
    val fieldMarshalRatio: Double by lazy(LazyThreadSafetyMode.NONE) { d("FIELD_MARSHAL_ARMY_BONUS_RATIO", 0.5) }
    /** `FIELD_MARSHAL_ARMIES_CAP` armies per army group. */
    val fieldMarshalArmiesCap: Int by lazy(LazyThreadSafetyMode.NONE) { d("FIELD_MARSHAL_ARMIES_CAP", 5.0).toInt() }
    /** `ENCIRCLED_PENALTY`. */
    val encircledPenalty: Double by lazy(LazyThreadSafetyMode.NONE) { d("ENCIRCLED_PENALTY", -0.3) }

    fun raw(): Map<String, Double> = v

    companion object {
        private val KEY = Regex("""^\s*([A-Z][A-Z0-9_]*)\s*=\s*(-?[0-9]*\.?[0-9]+)\s*,?""")
        private val NS = Regex("""^(N[A-Za-z]+)\s*=\s*\{""")

        /** Numbers inside the `NMilitary = { ... }` table of the given lua [lines] (one `KEY = number,` per line). */
        fun parse(lines: Iterable<String>): CombatDefines {
            val out = HashMap<String, Double>()
            var ns = ""
            for (line in lines) {
                NS.find(line)?.let { ns = it.groupValues[1]; return@let }
                if (ns != "NMilitary" && ns != "NCountry" && ns != "NDiplomacy" && ns != "NSupply") continue  // NCountry: reinforcement chunk, NDiplomacy: conditional peace months, NSupply: supply flow
                KEY.find(line)?.let { m -> m.groupValues[2].toDoubleOrNull()?.let { out[m.groupValues[1]] = it } }
            }
            return CombatDefines(out)
        }

        fun load(root: DataRoot): CombatDefines {
            val all = HashMap<String, Double>()
            for (f in root.listFiles("common/defines", "lua")) {
                try { all.putAll(parse(f.readLines()).raw()) } catch (_: Exception) { /* keep going with defaults */ }
            }
            return CombatDefines(all)
        }
    }
}

/** What a side has in the air over a battle: superiority of its side over the region (-1..1), the CAS planes it has there, and how many take part. */
class AirReport(val superiority: Double, val casPlanes: Double, val engaged: Double = 0.0, val fighters: Double = 0.0)

/** Close air support available to a side in a battle: planes on station (already scaled by wing efficiency) and their mean `air_attack`. */
class AirStrike(val planes: Double, val attack: Double)

/** One land battle for the province [province]: the attackers come from other provinces, the defenders stand in it. */
class Battle(val id: Int, val province: Int, val seed: Long) {
    val attackers = ArrayList<Division>()
    val defenders = ArrayList<Division>()
    /** Province each attacker came from (it stays standing there while it fights). */
    val origin = HashMap<Int, Int>()
    var hours = 0
    var finished = false
    var attackerWon = false
    /** Owner of an attacker that was called off (its order was cancelled); no side is beaten by that. */
    var withdrawnOwner: String? = null
    /** True once an attacker broke or was destroyed in this battle (a real defeat). */
    var attackerBeaten = false
    /** Last computed estimate of the attacker's chance to win (0..1), for the map icon and panel. */
    var attackerWinChance = 0.5

    // ---- front lines (the divisions that fight; the rest of a side is its reserve)
    val frontA = ArrayList<Division>()
    val frontD = ArrayList<Division>()
    fun frontOf(side: Int): ArrayList<Division> = if (side == 0) frontA else frontD

    // ---- tactics (see [TacticSystem])
    /** Current phase (`close_combat`, ... or "" for the standard phase). */
    var phase = ""
    var tacticA: TacticPick? = null
    var tacticD: TacticPick? = null
    /** Battle hour of the next tactic pick. */
    var nextSwap = 0
    /** Combat width fraction added by the tactics (`combat_width`), damage multipliers and organisation damage modifiers per side. */
    var widthMod = 0.0
    var damageA = 1.0; var damageD = 1.0
    var orgModA = 0.0; var orgModD = 0.0

    // ---- last hour's situation, for the battle window
    var width = 0
    var fort = 0
    /** Largest river crossing among the attackers (0 none, 1 small, 2 large). */
    var river = 0
    var flanked = false
    var digInAvg = 0.0
    var airA: AirReport? = null
    var airD: AirReport? = null

    fun side(d: Division): Int = if (attackers.contains(d)) 0 else if (defenders.contains(d)) 1 else -1
    fun alive(list: List<Division>): List<Division> = list.filter { !it.removed && it.organisation > 0.0 && it.strength > 0.0 }
    fun tacticOf(side: Int): TacticPick? = if (side == 0) tacticA else tacticD
    override fun toString() = "Battle#$id(prov=$province ${attackers.size} v ${defenders.size}, ${hours}h)"
}

/** What one battle hour did: divisions pushed out of the battle (org gone) and destroyed ones (strength gone). */
class HourResult {
    /** Divisions that stood in the front line this hour, and the men each country lost (for experience). */
    val fought = ArrayList<Division>()
    val casualties = HashMap<String, Double>()
    val broken = ArrayList<Division>()
    val destroyed = ArrayList<Division>()
    var attackerOrgLost = 0.0; var defenderOrgLost = 0.0
    var attackerStrLost = 0.0; var defenderStrLost = 0.0
}

/**
 * Hourly land combat resolution built from the numbers in `NMilitary`, `common/combat_tactics.txt`, `common/terrain`, `common/units` and the division
 * stats. SIMPLIFICATIONS, not the PC rules:
 *  - Front line: each side puts divisions on the front in order until the combat width is used (the terrain `combat_width` of `common/terrain`
 *    times `1 + the tactics' combat_width`; one division always fits). Divisions that do not fit are the reserve. A free slot of the front (a
 *    division broke) is taken by a reserve division that fits with the chance `REINFORCE_CHANCE` per hour plus `SPEED_REINFORCEMENT_BONUS` per 100
 *    percent of speed above infantry (up to 200 percent); a side with an empty front fills it at once. The PC also adds flanking width.
 *  - Attacks: each front division makes `attack` attacks per hour, `attack = soft*(1-h) + hard*h` against a random enemy
 *    front division with hardness `h`, times (1 + terrain attack modifier of the contested province (attacker only) + stacking
 *    penalty beyond `COMBAT_STACKING_START` divisions on its side + the fort penalty `BASE_FORT_PENALTY` per land fort level (attackers only) + the
 *    river crossing penalty of its origin province (`RIVER_CROSSING_PENALTY[_LARGE]`, attackers only) + the attack/defence modifier of its battalion types in this
 *    terrain (the `forest = { attack = ... }` blocks of `common/units`, averaged over the regiments) + `DIG_IN_FACTOR` per dug-in level (defenders only)),
 *    times (1 + the division's experience level bonus + its commander's `offence`). The PC rolls its attack/defence differently.
 *  - Tactics: each side's damage is multiplied by `1 + the picked tactics' attacker/defender values`, see [TacticSystem].
 *  - Armour and piercing (the game's `PIERCING_THRESHOLDS` / `PIERCING_THRESHOLD_DAMAGE_VALUES` and `LAND_COMBAT_*_ARMOR_ON_SOFT_DICE_SIZE`):
 *    a hit's damage is multiplied by the damage value of the first threshold that the attacker's piercing / the target's armour reaches
 *    (1.00, 0.80, 0.65, 0.50); an attacker whose armour is above the target's piercing rolls bigger damage dice. The deflection defines are
 *    not used (the thresholds already cut the damage of weak shots).
 *  - Defence: a division starts every hour with a pool of `defense` points (times 1 + its experience level bonus + its commander's `defence` + the
 *    unit-terrain defence modifier + dig-in; defenders attacked from `FLANKED_PROVINCES_COUNT` provinces get `MULTIPLE_COMBATS_PENALTY` on it). Each incoming attack costs `1 + breakthrough/attack` of
 *    the attacker's ratio from the pool. While the pool lasts the attack is avoided with `BASE_CHANCE_TO_AVOID_HIT`, afterwards with
 *    `CHANCE_TO_AVOID_HIT_AT_NO_DEF`. (The define names are the game's; using breakthrough as pool erosion is this engine's reading.)
 *  - A hit deals `1..LAND_COMBAT_STR_DICE_SIZE` x `LAND_COMBAT_STR_DAMAGE_MODIFIER` strength and `1..LAND_COMBAT_ORG_DICE_SIZE` x
 *    `LAND_COMBAT_ORG_DAMAGE_MODIFIER` organisation, in absolute points of the target's max strength / max organisation.
 *  - Close air support: the CAS planes on station make hits on the enemy front each hour (at most `LAND_AIR_COMBAT_MAX_PLANES_PER_ENEMY_WIDTH` planes per point of
 *    enemy front width, fewer under enemy air superiority), `plane air_attack x AIR_HITS_PER_ATTACK_POINT` hits per plane (an ENGINE number), with the
 *    `LAND_AIR_COMBAT_*` dice and damage. The flat `AIR_SUPPORT_BASE` attack bonus of the navy and air layer still applies.
 *  - A division at 0 organisation leaves the battle (the caller retreats it), at 0 strength it is destroyed. A battle lasts at least
 *    `COMBAT_MINIMUM_TIME` hours and ends when a side has nothing left.
 *  - Experience: every division in the front line gains `UNIT_EXPERIENCE_PER_COMBAT_HOUR`, the country gains army experience from the men lost
 *    and the commander of its army gains leader experience ([LandSystems.onCombatHour]).
 *  - Equipment: strength a division loses takes equipment with it (see [onLoss]).
 *  - No night, no encirclement, no retreat pursuit.
 */
class LandCombat(
    val defs: CombatDefines,
    private val statsOf: (Division) -> TemplateStats,
    /** Terrain combat width of the contested province (units of division `combatWidth`). */
    val widthOf: (Int) -> Int,
    /** Terrain `units.attack` of the province (negative number such as -0.3). */
    private val attackModOf: (Int) -> Double,
) {
    /** The land systems (experience, commanders, armour numbers); null: no bonuses and no armour effects. */
    var landOf: () -> LandSystems? = { null }
    /** Armour and piercing numbers of the user's defines. */
    var ld: LandDefines = LandDefines()

    private fun bonus(d: Division, attacking: Boolean = false): CombatBonus? = landOf()?.bonusOf(d, attacking)

    /** Damage multiplier of a hit by [att] on [tgt] from `PIERCING_THRESHOLDS` (1.0 when the target has no armour). */
    fun pierceFactor(att: TemplateStats, tgt: TemplateStats): Double {
        if (tgt.armor <= 0.0 || landOf() == null) return 1.0
        val ratio = att.piercing / tgt.armor
        val th = ld.piercingThresholds; val dm = ld.piercingDamage
        for (i in th.indices) if (ratio + 1e-9 >= th[i]) return dm.getOrElse(i) { 1.0 }
        return dm.lastOrNull() ?: 1.0
    }

    /** True when [att]'s armour is above [tgt]'s piercing: its hits roll bigger dice (`LAND_COMBAT_*_ARMOR_ON_SOFT_DICE_SIZE`). */
    fun outclasses(att: TemplateStats, tgt: TemplateStats): Boolean = landOf() != null && att.armor > 0.0 && att.armor > tgt.piercing

    /** Share of its supply a division lacks (0 = supplied), and the supply numbers; set by [WarSim] when supply is simulated. */
    var lackOf: (Division) -> Double = { 0.0 }
    var supplyDefs: SupplyDefines? = null

    /**
     * Hooks of the navy and air layer (io.cwmobile.navalair), all zero when it is not running: an attack bonus for a side from close air
     * support, a defence modifier for a side whose enemy holds air superiority (a negative number), and a per-division attack modifier
     * (the amphibious landing penalty). [side] is 0 for the attackers and 1 for the defenders.
     */
    var airAttackBonus: (Battle, Int) -> Double = { _, _ -> 0.0 }
    var airDefenceMod: (Battle, Int) -> Double = { _, _ -> 0.0 }
    var divisionAttackMod: (Division) -> Double = { 0.0 }
    /** Close air support and air superiority a side has over a battle (null: no air layer). */
    var casOf: (Battle, Int) -> AirStrike? = { _, _ -> null }
    var superiorityOf: (Battle, Int) -> Double = { _, _ -> 0.0 }

    // ---- combat depth hooks (all neutral by default)
    /** Tactics; null: no tactics. */
    var tactics: TacticSystem? = null
    var battalions: Map<String, BattalionDef> = emptyMap()
    /** Terrain category of a province (for the unit terrain modifiers and the tactic triggers). */
    var terrainNameOf: (Int) -> String? = { null }
    /** Land fort level of a province (bunkers). */
    var fortOf: (Int) -> Int = { 0 }
    /** River between two neighbouring provinces: 0 none, 1 small, 2 large. */
    var riverOf: (Int, Int) -> Int = { _, _ -> 0 }
    /** Dug-in levels (0..cap) of a division. */
    var digOf: (Division) -> Double = { 0.0 }
    /** Victory points of a province (a tactic trigger). */
    var vpOf: (Int) -> Int = { 0 }
    /** A division lost [Double] of its maximum strength (fraction 0..1) in battle: the equipment goes with it. */
    var onLoss: (Division, Double) -> Unit = { _, _ -> }

    /** Divisions that fit in the front line of [side] (order kept, always at least one when any exist). */
    fun frontLine(side: List<Division>, width: Int): List<Division> {
        val out = ArrayList<Division>()
        var used = 0
        for (d in side) {
            if (d.removed || d.organisation <= 0.0 || d.strength <= 0.0) continue
            val w = statsOf(d).combatWidth.coerceAtLeast(1)
            if (out.isNotEmpty() && used + w > width) continue
            out.add(d); used += w
        }
        return out
    }

    /** Width of the battle after the tactics' `combat_width` (never below 1). */
    fun effectiveWidth(battle: Battle): Int = Math.max(1, Math.round(widthOf(battle.province) * (1.0 + battle.widthMod)).toInt())

    private fun widthUsed(l: List<Division>) = l.sumOf { statsOf(it).combatWidth.coerceAtLeast(1) }

    /** Chance per hour that reserve division [d] takes a free slot (see the class comment). */
    fun reinforceChance(d: Division): Double {
        val sp = statsOf(d).speedKmh
        val bonus = defs.speedReinforceBonus * ((sp / INFANTRY_SPEED) - 1.0).coerceIn(0.0, 2.0)
        val land = landOf()?.reinforceFactor(d) ?: 0.0
        return ((defs.reinforceChance + bonus) * Math.max(0.0, 1.0 + land)).coerceIn(0.0, 1.0)
    }

    /** Bring the front of [side] up to date: drop divisions that left, fill free width from the reserve. */
    fun refillFront(battle: Battle, side: Int, rng: Random?) {
        val all = if (side == 0) battle.attackers else battle.defenders
        val front = battle.frontOf(side)
        front.removeAll { it.removed || it.organisation <= 0.0 || it.strength <= 0.0 || !all.contains(it) }
        val w = effectiveWidth(battle)
        if (front.isEmpty()) { front.addAll(frontLine(all, w)); return }
        var used = widthUsed(front)
        for (d in all) {
            if (d.removed || d.organisation <= 0.0 || d.strength <= 0.0 || front.contains(d)) continue
            val dw = statsOf(d).combatWidth.coerceAtLeast(1)
            if (used + dw > w) continue
            if (rng == null || rng.nextDouble() < reinforceChance(d)) { front.add(d); used += dw }
        }
    }

    /** Divisions of [side] that are in the battle but not on its front. */
    fun reserves(battle: Battle, side: Int): List<Division> {
        val front = battle.frontOf(side)
        return battle.alive(if (side == 0) battle.attackers else battle.defenders).filter { it !in front }
    }

    /** Number of attacks [att] makes per hour against a target of [hardness], before randomness. */
    fun attacksPerHour(att: TemplateStats, hardness: Double, multiplier: Double): Double {
        val h = hardness.coerceIn(0.0, 1.0)
        return (att.softAttack * (1.0 - h) + att.hardAttack * h) * multiplier.coerceAtLeast(0.0)
    }

    /** Attack multiplier of [side] (0 attackers, 1 defenders) in a battle: terrain (attackers only), forts (attackers only), air and stacking. */
    fun attackMultiplier(battle: Battle, side: Int): Double {
        var m = 1.0
        if (side == 0) { m += attackModOf(battle.province); m += defs.fortPenalty * fortOf(battle.province) }
        m += airAttackBonus(battle, side)
        val n = (if (side == 0) battle.attackers else battle.defenders).count { !it.removed }
        if (n > defs.stackingStart) m += (n - defs.stackingStart) * defs.stackingPenalty
        return m
    }

    // ---------------------------------------------------------------- per-division terrain, river, dig-in

    private val terrainCache = HashMap<DivisionTemplate, HashMap<String, DoubleArray>>()

    /** (attack, defence) modifier of a division's battalions in [terrain]: the `common/units` terrain blocks averaged over the regiments (and `river` when crossing). */
    fun unitTerrain(d: Division, terrain: String?): DoubleArray {
        if (terrain == null || battalions.isEmpty()) return ZERO2
        return terrainCache.getOrPut(d.template) { HashMap() }.getOrPut(terrain) {
            val regs = d.template.regiments
            if (regs.isEmpty()) return@getOrPut ZERO2
            var a = 0.0; var df = 0.0
            for (s in regs) { val m = battalions[s.unit]?.terrainMods?.get(terrain); if (m != null) { a += m.first; df += m.second } }
            doubleArrayOf(a / regs.size, df / regs.size)
        }
    }

    /** River crossing penalty (negative) the attacker [d] suffers entering [battle]'s province from its origin. */
    fun riverPenalty(battle: Battle, d: Division): Double {
        val o = battle.origin[d.id] ?: return 0.0
        return when (riverOf(o, battle.province)) { 2 -> defs.riverPenaltyLarge; 1 -> defs.riverPenalty; else -> 0.0 }
    }

    /**
     * Additive attack modifier of one division on top of [attackMultiplier]: the river crossing of an attacker, its battalions' terrain attack modifier,
     * and the dig-in bonus of a defender. (Also the river's `river` block of the units applies to a crossing attacker.)
     */
    fun divisionExtra(battle: Battle, d: Division, side: Int, terrain: String?): Double {
        var x = unitTerrain(d, terrain)[0]
        if (side == 0) {
            val rp = riverPenalty(battle, d)
            if (rp != 0.0) { x += rp; x += unitTerrain(d, "river")[0] }
        } else x += defs.digInFactor * digOf(d)
        return x
    }

    /** Additive defence modifier of one division: its battalions' terrain defence modifier, dig-in (defenders) and the flanking penalty. */
    fun divisionDefenceExtra(battle: Battle, d: Division, side: Int, terrain: String?): Double {
        var x = unitTerrain(d, terrain)[1]
        if (side == 1) {
            x += defs.digInFactor * digOf(d)
            val origins = battle.attackers.filter { !it.removed }.map { battle.origin[it.id] ?: it.province }.toSet().size
            if (origins >= 2) x += defs.multipleCombatsPenalty * Math.min(1.0, (origins - 1.0) / (defs.flankedProvinces - 1.0))
        } else if (riverPenalty(battle, d) != 0.0) x += unitTerrain(d, "river")[1]
        return x
    }

    /** Chance (0..1) that one attack hits a defender whose defence pool is [poolLeft]. */
    fun hitChance(poolLeft: Double): Double = 1.0 - (if (poolLeft > 0.0) defs.avoidWithDefence else defs.avoidNoDefence)

    /** Pool points one attack of [att] uses up (`1 + breakthrough/attack`). */
    fun poolCost(att: TemplateStats, attacksPerHour: Double): Double = 1.0 + att.breakthrough / Math.max(1.0, attacksPerHour)

    /** Strength (HP) of damage for a die roll [roll] (1..strDice). */
    fun strDamage(roll: Int): Double = roll * defs.strDamage
    fun orgDamage(roll: Int): Double = roll * defs.orgDamage

    /** Expected per-hour damage the [from] side's front does to [to]'s: pair of (org points, strength points). Used for the win estimate. */
    fun expectedDamage(battle: Battle, from: List<Division>, to: List<Division>, side: Int): Pair<Double, Double> {
        if (from.isEmpty() || to.isEmpty()) return 0.0 to 0.0
        val mult = attackMultiplier(battle, side)
        val terrain = terrainNameOf(battle.province)
        var hits = 0.0
        val hardness = to.map { statsOf(it).hardness }.average()
        val targetDef = to.sumOf { statsOf(it).defense * Math.max(0.0, 1.0 + (bonus(it)?.defence ?: 0.0) + divisionDefenceExtra(battle, it, 1 - side, terrain)) } / to.size
        for (a in from) {
            val st = statsOf(a)
            val n = attacksPerHour(st, hardness, Math.max(0.0, mult + divisionExtra(battle, a, side, terrain)) * (1.0 + (bonus(a, side == 0)?.attack ?: 0.0)))
            // pool of the average target is shared by its share of the incoming attacks
            val perTarget = n / to.size
            val cost = poolCost(st, n)
            val withPool = Math.min(perTarget, targetDef / cost)
            hits += to.size * (withPool * hitChance(1.0) + (perTarget - withPool) * hitChance(0.0))
        }
        var avgOrg = 0.0; var avgStr = 0.0
        for (a in from) for (t in to) {
            val sa = statsOf(a); val stt = statsOf(t)
            val f = pierceFactor(sa, stt)
            val big = if (outclasses(sa, stt)) 1 else 0
            avgOrg += f * (1 + defs.orgDice + big * ld.armorOnSoftOrgDice) / 2.0 * defs.orgDamage
            avgStr += f * (1 + defs.strDice + big * ld.armorOnSoftStrDice) / 2.0 * defs.strDamage
        }
        val pairs = (from.size * to.size).toDouble()
        val dm = if (side == 0) battle.damageA else battle.damageD
        val om = 1.0 + (if (side == 0) battle.orgModA else battle.orgModD)
        return hits * avgOrg / pairs * dm * Math.max(0.0, om) to hits * avgStr / pairs * dm
    }

    /**
     * Estimate of the attacker's chance to win (UI only, not a PC number): time the attackers need to wear the defenders' organisation
     * down versus time the defenders need, as `x^2 / (1 + x^2)` with `x = defenderTimeToBreak / attackerTimeToBreak`.
     */
    fun winChance(battle: Battle): Double {
        val widthN = effectiveWidth(battle)
        val fa = if (battle.frontA.isNotEmpty()) battle.frontA.filter { !it.removed && it.strength > 0.0 && it.organisation > 0.0 } else frontLine(battle.attackers, widthN)
        val fd = if (battle.frontD.isNotEmpty()) battle.frontD.filter { !it.removed && it.strength > 0.0 && it.organisation > 0.0 } else frontLine(battle.defenders, widthN)
        if (fd.isEmpty()) return 1.0
        if (fa.isEmpty()) return 0.0
        val dmgOnDef = expectedDamage(battle, fa, fd, 0).first
        val dmgOnAtt = expectedDamage(battle, fd, fa, 1).first
        fun orgPoints(l: List<Division>) = l.sumOf { it.organisation * statsOf(it).maxOrganisation.coerceAtLeast(1.0) }
        val tBreakDef = orgPoints(battle.alive(battle.defenders)) / Math.max(1e-6, dmgOnDef)
        val tBreakAtt = orgPoints(battle.alive(battle.attackers)) / Math.max(1e-6, dmgOnAtt)
        val x = tBreakDef.let { td -> if (td <= 0.0) 1e6 else tBreakAtt / td }
        // x > 1: the attackers last longer than it takes to break the defenders
        return x * x / (1.0 + x * x)
    }

    // ---------------------------------------------------------------- tactics

    private fun commanderOf(front: List<Division>): Commander? {
        val l = landOf() ?: return null
        var best: Commander? = null
        for (d in front) { val c = l.commanderOf(d) ?: continue; if (best == null || c.level > best.level) best = c }
        return best
    }

    private fun artilleryRatio(front: List<Division>): Double {
        var art = 0; var all = 0
        for (d in front) for (s in d.template.regiments + d.template.support + d.template.regimentalSupport) {
            val def = battalions[s.unit] ?: continue
            all++
            if ("category_artillery" in def.categories) art++
        }
        return if (all == 0) 0.0 else art.toDouble() / all
    }

    /** The trigger scope of one side of a battle (see [TacticCtx]). */
    fun contextFor(battle: Battle, side: Int, advantage: Int, ownSkill: Int): TacticCtx {
        val front = battle.frontOf(side)
        val c = commanderOf(front)
        val tag = front.firstOrNull()?.owner ?: ""
        val traits = c?.def?.traits?.toSet() ?: emptySet()
        val units = HashSet<String>()
        for (d in front) for (s in d.template.allSlots) units.add(s.unit)
        val w = effectiveWidth(battle)
        val minW = front.minOfOrNull { statsOf(it).combatWidth.coerceAtLeast(1) } ?: 1
        val land = landOf()
        return TacticCtx(
            side == 0, battle.phase, ownSkill, advantage, traits,
            if (front.isEmpty()) 0.0 else front.sumOf { statsOf(it).hardness } / front.size,
            widthUsed(front) + minW > w, reserves(battle, side).isNotEmpty(), artilleryRatio(front),
            terrainNameOf(battle.province), battle.river > 0, tag, land?.enabledTactics(tag) ?: emptySet(), vpOf(battle.province), units,
        )
    }

    /** Pick the tactics of both sides and apply their effects. */
    fun swapTactics(battle: Battle, rng: Random) {
        val ts = tactics ?: return
        val skillA = commanderOf(battle.frontA)?.level ?: 0
        val skillD = commanderOf(battle.frontD)?.level ?: 0
        val ca = contextFor(battle, 0, skillA - skillD, skillA)
        val cd = contextFor(battle, 1, skillD - skillA, skillD)
        val (pa, pd) = ts.pick(ca, cd, skillA - skillD, rng)
        battle.tacticA = pa; battle.tacticD = pd
        val e = ts.effects(pa, pd)
        battle.damageA = e.attDamage; battle.damageD = e.defDamage
        battle.widthMod = e.width; battle.orgModA = e.attOrg; battle.orgModD = e.defOrg
        e.phase?.let { battle.phase = it }
        battle.nextSwap = battle.hours + defs.tacticSwapHours
    }

    // ---------------------------------------------------------------- the hour

    /** Resolve one hour of [battle] (deterministic for the battle seed and elapsed hours). Mutates division strength/organisation. */
    fun hour(battle: Battle): HourResult {
        val res = HourResult()
        val rng = TacticSystem.rng(battle.seed * 7919L + battle.hours)
        // situation of the province
        battle.fort = fortOf(battle.province)
        var river = 0
        for (a in battle.attackers) { val o = battle.origin[a.id] ?: continue; if (!a.removed) river = Math.max(river, riverOf(o, battle.province)) }
        battle.river = river
        battle.flanked = battle.attackers.filter { !it.removed }.map { battle.origin[it.id] ?: it.province }.toSet().size >= defs.flankedProvinces
        refillFront(battle, 0, if (battle.hours == 0) null else rng)
        refillFront(battle, 1, if (battle.hours == 0) null else rng)
        if (tactics != null && battle.hours >= battle.nextSwap) swapTactics(battle, rng)
        battle.width = effectiveWidth(battle)
        val fa = battle.frontA.toList()
        val fd = battle.frontD.toList()
        val terrain = terrainNameOf(battle.province)
        val strHit = HashMap<Division, Double>()
        val orgHit = HashMap<Division, Double>()
        battle.digInAvg = if (fd.isEmpty()) 0.0 else fd.sumOf { digOf(it) } / fd.size
        if (fa.isNotEmpty() && fd.isNotEmpty()) {
            val pools = arrayOf(HashMap<Division, Double>(), HashMap<Division, Double>())  // pool of the targets of side 0's attacks is pools[0]
            for (side in 0..1) {
                val from = if (side == 0) fa else fd
                val to = if (side == 0) fd else fa
                val mult = attackMultiplier(battle, side)
                val dmgMult = if (side == 0) battle.damageA else battle.damageD
                val orgMult = Math.max(0.0, 1.0 + (if (side == 0) battle.orgModA else battle.orgModD))
                val pool = pools[side]
                val sd = supplyDefs
                for (t in to) pool[t] = statsOf(t).defense * Math.max(0.0, 1.0 + airDefenceMod(battle, 1 - side)) * Math.max(0.0, 1.0 + (bonus(t)?.defence ?: 0.0) + divisionDefenceExtra(battle, t, 1 - side, terrain)) * (if (sd == null) 1.0 else 1.0 + (if (side == 0) sd.combatDefDef else sd.combatAttDef) * lackOf(t))
                for (a in from) {
                    val st = statsOf(a)
                    // each attack picks its target when it is made; the hardness used for the count is the average of the front
                    val avgHard = to.sumOf { statsOf(it).hardness } / to.size
                    val n = attacksPerHour(st, avgHard, Math.max(0.0, mult + divisionExtra(battle, a, side, terrain)) * (1.0 + (bonus(a, side == 0)?.attack ?: 0.0)) * Math.max(0.0, 1.0 + divisionAttackMod(a)) * (if (sd == null) 1.0 else 1.0 + (if (side == 0) sd.combatAttAtt else sd.combatDefAtt) * lackOf(a)))
                    var attacks = n.toInt() + (if (rng.nextDouble() < n - n.toInt()) 1 else 0)
                    val cost = poolCost(st, n)
                    while (attacks-- > 0) {
                        val t = to[rng.nextInt(to.size)]
                        val left = pool[t] ?: 0.0
                        val hit = rng.nextDouble() < hitChance(left)
                        pool[t] = left - cost
                        if (hit) {
                            val stt = statsOf(t)
                            val f = pierceFactor(st, stt) * dmgMult
                            val big = outclasses(st, stt)
                            strHit[t] = (strHit[t] ?: 0.0) + strDamage(1 + rng.nextInt(defs.strDice + if (big) ld.armorOnSoftStrDice else 0)) * f
                            orgHit[t] = (orgHit[t] ?: 0.0) + orgDamage(1 + rng.nextInt(defs.orgDice + if (big) ld.armorOnSoftOrgDice else 0)) * f * orgMult
                        }
                    }
                }
            }
            // close air support: planes on station hit the enemy front
            for (side in 0..1) {
                val to = if (side == 0) fd else fa
                val rep = airReport(battle, side, to)
                if (side == 0) battle.airA = rep else battle.airD = rep
                if (rep.engaged <= 0.0) continue
                val strike = casOf(battle, side) ?: continue
                val airAttacks = rep.engaged * strike.attack * AIR_HITS_PER_ATTACK_POINT
                var k = airAttacks.toInt() + (if (rng.nextDouble() < airAttacks - airAttacks.toInt()) 1 else 0)
                val pool = pools[side]
                while (k-- > 0) {
                    val t = to[rng.nextInt(to.size)]
                    if (rng.nextDouble() >= hitChance(pool[t] ?: 0.0)) continue
                    strHit[t] = (strHit[t] ?: 0.0) + (1 + rng.nextInt(defs.airStrDice)) * defs.airStrDamage
                    orgHit[t] = (orgHit[t] ?: 0.0) + (1 + rng.nextInt(defs.airOrgDice)) * defs.airOrgDamage
                }
            }
        }
        for ((d, dmg) in orgHit) {
            val st = statsOf(d)
            val lost = Math.min(d.organisation, dmg / st.maxOrganisation.coerceAtLeast(1.0))
            d.organisation -= lost
            if (battle.attackers.contains(d)) res.attackerOrgLost += lost else res.defenderOrgLost += lost
        }
        for ((d, dmg) in strHit) {
            val st = statsOf(d)
            val lost = Math.min(d.strength, dmg / st.maxStrength.coerceAtLeast(1.0))
            d.strength -= lost
            d.casualties += lost * st.manpower
            res.casualties.merge(d.owner, lost * st.manpower, Double::plus)
            if (battle.attackers.contains(d)) res.attackerStrLost += lost else res.defenderStrLost += lost
            if (lost > 0.0) onLoss(d, lost)
        }
        res.fought.addAll(fa); res.fought.addAll(fd)
        battle.hours++
        for (d in battle.attackers + battle.defenders) {
            if (d.removed) continue
            if (d.strength <= 1e-9) { d.strength = 0.0; res.destroyed.add(d) }
            else if (d.organisation <= 1e-9) { d.organisation = 0.0; res.broken.add(d) }
        }
        battle.attackerWinChance = winChance(battle)
        return res
    }

    /** Air situation of [side]: its superiority, the CAS planes it has and those that can take part against [enemyFront] (planes per enemy width, fewer under enemy superiority). */
    fun airReport(battle: Battle, side: Int, enemyFront: List<Division>): AirReport {
        val strike = casOf(battle, side)
        val sup = superiorityOf(battle, side)
        if (strike == null || strike.planes <= 0.0) return AirReport(sup, 0.0)
        val cap = defs.airPlanesPerWidth * enemyFront.sumOf { statsOf(it).combatWidth.coerceAtLeast(1) }
        val engaged = Math.min(strike.planes, cap) * (1.0 + Math.min(0.0, sup)).coerceIn(0.1, 1.0)
        return AirReport(sup, strike.planes, engaged)
    }

    /** True when the battle may end now: past the minimum time and a side has no division left that can fight. */
    fun isOver(battle: Battle): Boolean {
        if (battle.hours < defs.minHours) return false
        return battle.alive(battle.attackers).isEmpty() || battle.alive(battle.defenders).isEmpty()
    }

    /** Organisation a division regains in one idle hour (fraction of its max). Base recovery is this engine's own 1.25 % of max per hour; the game's boost/cut levels scale it. */
    fun orgRegainPerHour(d: Division): Double {
        var r = BASE_ORG_REGAIN
        if (d.organisation < defs.fasterRegainLevel) r *= 1.0 + defs.fasterRegainMult
        else if (d.organisation > defs.slowerRegainLevel) r *= 1.0 + defs.slowerRegainMult
        return r
    }

    companion object {
        /** Not a game value (the PC derives org regain from many modifiers): a tuning constant. */
        const val BASE_ORG_REGAIN = 0.0125
        /** ENGINE tuning: close air support hits per plane per hour for each point of `air_attack`. */
        const val AIR_HITS_PER_ATTACK_POINT = 0.06
        /** Infantry speed in km/h used for the speed part of the reinforce chance. */
        const val INFANTRY_SPEED = 4.0
        private val ZERO2 = doubleArrayOf(0.0, 0.0)
    }
}
