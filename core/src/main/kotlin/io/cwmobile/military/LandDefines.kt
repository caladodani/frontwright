package io.cwmobile.military

import io.cwmobile.data.DataRoot

/**
 * Numbers of the land war from the user's `common/defines` lua files: the `NMilitary` and `NDoctrines` tables (the same constant name can
 * exist in several tables with different values, so the table is part of the key) and the numeric lists (`UNIT_EXP_LEVELS`,
 * `PIERCING_THRESHOLDS`...). Defaults are the values of the install this was written against, used when a file or key is missing.
 */
class LandDefines(private val nums: Map<String, Double> = emptyMap(), private val lists: Map<String, List<Double>> = emptyMap()) {
    private fun n(table: String, k: String, d: Double) = nums["$table.$k"] ?: d
    private fun l(table: String, k: String, d: List<Double>) = lists["$table.$k"]?.takeIf { it.isNotEmpty() } ?: d

    /** Division experience needed to reach level 1, 2, 3, 4 (`UNIT_EXP_LEVELS`). */
    val expLevels: List<Double> by lazy(LazyThreadSafetyMode.NONE) { l("NMilitary", "UNIT_EXP_LEVELS", listOf(0.1, 0.3, 0.75, 0.9)) }
    val expPerCombatHour: Double by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "UNIT_EXPERIENCE_PER_COMBAT_HOUR", 0.0001) * n("NMilitary", "UNIT_EXPERIENCE_SCALE", 1.0) }
    val expPerTrainingDay: Double by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "UNIT_EXPERIENCE_PER_TRAINING_DAY", 0.0015) }
    /** Highest level idle training can bring a division to / a freshly trained division is deployed at. */
    val trainingMaxLevel: Int by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "TRAINING_MAX_LEVEL", 2.0).toInt() }
    val deployTrainingMaxLevel: Int by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "DEPLOY_TRAINING_MAX_LEVEL", 1.0).toInt() }
    /** Country army experience: `FIELD_EXPERIENCE_SCALE` per man lost in battle, at most `FIELD_EXPERIENCE_MAX_PER_DAY` a day, `TRAINING_MAX_DAILY_COUNTRY_EXP` from training. */
    val fieldExpScale: Double by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "FIELD_EXPERIENCE_SCALE", 0.0008) }
    val fieldExpMaxPerDay: Double by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "FIELD_EXPERIENCE_MAX_PER_DAY", 1.2) }
    val trainingMaxDailyExp: Double by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "TRAINING_MAX_DAILY_COUNTRY_EXP", 0.08) }
    val maxArmyExperience: Double by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "MAX_ARMY_EXPERIENCE", 500.0) }
    val templateChangeExpDrop: Double by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "BATALION_CHANGED_EXPERIENCE_DROP", 0.5) }
    val leaderXpPerUnit: Double by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "ARMY_LEADER_XP_GAIN_PER_UNIT_IN_COMBAT", 0.1) }
    val leaderXpScale: Double by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "LEADER_EXPERIENCE_SCALE", 1.0) }
    val corpsCommanderCap: Int by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "CORPS_COMMANDER_DIVISIONS_CAP", 24.0).toInt() }
    val fieldMarshalCap: Int by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "FIELD_MARSHAL_DIVISIONS_CAP", 24.0).toInt() }
    /** Planning: an army on the offensive gains `PLANNING_GAIN` a day up to `PLANNING_MAX` (+ the commander's `max_planning`), and loses `PLANNING_DECAY` a day otherwise. */
    val planningGain: Double by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "PLANNING_GAIN", 0.02) }
    val planningDecay: Double by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "PLANNING_DECAY", 0.01) }
    val planningMax: Double by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "PLANNING_MAX", 0.3) }
    val commanderLevelUpStats: Int by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "COMMANDER_LEVEL_UP_STAT_COUNT", 3.0).toInt() }
    val armorVsAverage: Double by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "ARMOR_VS_AVERAGE", 0.4) }
    val piercingThresholds: List<Double> by lazy(LazyThreadSafetyMode.NONE) { l("NMilitary", "PIERCING_THRESHOLDS", listOf(1.0, 0.75, 0.5, 0.0)) }
    val piercingDamage: List<Double> by lazy(LazyThreadSafetyMode.NONE) { l("NMilitary", "PIERCING_THRESHOLD_DAMAGE_VALUES", listOf(1.0, 0.8, 0.65, 0.5)) }
    val armorOnSoftStrDice: Int by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "LAND_COMBAT_STR_ARMOR_ON_SOFT_DICE_SIZE", 2.0).toInt() }
    val armorOnSoftOrgDice: Int by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "LAND_COMBAT_ORG_ARMOR_ON_SOFT_DICE_SIZE", 6.0).toInt() }
    // ---- combat depth (NMilitary)
    val digInCap: Double by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "UNIT_DIGIN_CAP", 5.0) }
    val digInSpeed: Double by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "UNIT_DIGIN_SPEED", 1.0) }
    val fieldMarshalRatio: Double by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "FIELD_MARSHAL_ARMY_BONUS_RATIO", 0.5) }
    val fieldMarshalArmiesCap: Int by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "FIELD_MARSHAL_ARMIES_CAP", 5.0).toInt() }
    val fieldMarshalXpRatio: Double by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "FIELD_MARSHAL_XP_RATIO", 0.3) }
    val equipmentLossFactor: Double by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "EQUIPMENT_COMBAT_LOSS_FACTOR", 0.7).coerceIn(0.0, 1.0) }
    val preferredTacticWeight: Double by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "COUNTRY_PREFERRED_TACTIC_WEIGHT_FACTOR", 0.25) }
    val preferredTacticChance: Double by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "AI_PREFERRED_TACTIC_WEEKLY_CHANGE_CHANCE", 0.05) }
    // ---- division designer (NMilitary)
    val maxBrigadeWidth: Int by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "MAX_DIVISION_BRIGADE_WIDTH", 5.0).toInt() }
    val maxBrigadeHeight: Int by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "MAX_DIVISION_BRIGADE_HEIGHT", 5.0).toInt() }
    val minBrigadeHeight: Int by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "MIN_DIVISION_BRIGADE_HEIGHT", 4.0).toInt() }
    val maxSupportWidth: Int by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "MAX_DIVISION_SUPPORT_WIDTH", 1.0).toInt() }
    val maxSupportHeight: Int by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "MAX_DIVISION_SUPPORT_HEIGHT", 5.0).toInt() }
    val maxRegSupportWidth: Int by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "MAX_REGIMENTAL_SUPPORT_WIDTH", 5.0).toInt() }
    val maxRegSupportHeight: Int by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "MAX_REGIMENTAL_SUPPORT_HEIGHT", 1.0).toInt() }
    val regSupportRequired: List<Double> by lazy(LazyThreadSafetyMode.NONE) { l("NMilitary", "REGIMENTAL_SUPPORT_REQUIRED_BATTALIONS", listOf(3.0)) }
    val columnCost: Double by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "BASE_DIVISION_BRIGADE_GROUP_COST", 20.0) }
    val columnChangeCost: Double by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "BASE_DIVISION_BRIGADE_CHANGE_COST", 5.0) }
    val supportSlotCost: Double by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "BASE_DIVISION_SUPPORT_SLOT_COST", 10.0) }
    val regSupportCostMult: Double by lazy(LazyThreadSafetyMode.NONE) { n("NMilitary", "REGIMENTAL_SUPPORT_SLOT_COST_MULTIPLIER", 0.5) }
    // ---- doctrines (NDoctrines)
    val rewardMastery: Double by lazy(LazyThreadSafetyMode.NONE) { n("NDoctrines", "DEFAULT_REWARD_MASTERY", 100.0) }
    val maxMonthlyMastery: Double by lazy(LazyThreadSafetyMode.NONE) { n("NDoctrines", "MAX_MONTHLY_MASTERY_GAIN", 40.0) }
    val trainingMasteryFactor: Double by lazy(LazyThreadSafetyMode.NONE) { n("NDoctrines", "TRAINING_MASTERY_GAIN_FACTOR", 0.1) }
    val masteryManpower: Double by lazy(LazyThreadSafetyMode.NONE) { n("NDoctrines", "BASE_MASTERY_GAIN_TARGET_MANPOWER", 100000.0) }

    companion object {
        private val NS = Regex("""^(N[A-Za-z]+)\s*=\s*\{""")
        private val NUM = Regex("""^\s*([A-Z][A-Z0-9_]*)\s*=\s*(-?[0-9]*\.?[0-9]+)\s*,?""")
        private val LIST = Regex("""^\s*([A-Z][A-Z0-9_]*)\s*=\s*\{(.*)$""")
        private val NUMBERS = Regex("""-?[0-9]*\.?[0-9]+""")
        private val TABLES = setOf("NMilitary", "NDoctrines")

        /** Parse the numbers and numeric lists of [lines] (one lua file) into [nums] / [lists] under `Table.NAME`. */
        fun parse(lines: List<String>, nums: MutableMap<String, Double>, lists: MutableMap<String, List<Double>>) {
            var ns = ""
            var i = 0
            while (i < lines.size) {
                val line = lines[i].substringBefore("--")
                NS.find(lines[i])?.let { ns = it.groupValues[1] }
                if (ns in TABLES) {
                    val lm = LIST.find(line)
                    if (lm != null) {
                        val sb = StringBuilder(lm.groupValues[2])
                        var depth = 1 + sb.count { it == '{' } - sb.count { it == '}' }
                        while (depth > 0 && i + 1 < lines.size) { i++; val ln = lines[i].substringBefore("--"); sb.append(' ').append(ln); depth += ln.count { it == '{' } - ln.count { it == '}' } }
                        val body = sb.toString().substringBeforeLast('}')
                        if (!body.contains('{') && !body.contains('=')) lists["$ns.${lm.groupValues[1]}"] = NUMBERS.findAll(body).mapNotNull { it.value.toDoubleOrNull() }.toList()
                    } else NUM.find(line)?.let { m -> m.groupValues[2].toDoubleOrNull()?.let { nums["$ns.${m.groupValues[1]}"] = it } }
                }
                i++
            }
        }

        private val cache = HashMap<String, LandDefines>()

        fun load(root: DataRoot): LandDefines = synchronized(cache) {
            cache.getOrPut(root.toString()) {
                val nums = HashMap<String, Double>(); val lists = HashMap<String, List<Double>>()
                for (f in root.listFiles("common/defines", "lua")) try { parse(f.readLines(), nums, lists) } catch (_: Exception) { }
                LandDefines(nums, lists)
            }
        }
    }
}
