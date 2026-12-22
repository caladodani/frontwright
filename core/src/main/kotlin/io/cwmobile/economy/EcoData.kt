package io.cwmobile.economy

import io.cwmobile.data.DataRoot
import io.cwmobile.data.Defines
import io.cwmobile.script.Block
import io.cwmobile.script.Scalar

/** A strategic resource of `common/resources`: `cic` civilian factories and `convoys` per unit traded. */
class ResourceInfo(val id: String, val iconFrame: Int, val cic: Double, val convoys: Double)

/** One occupation law of `common/occupation_laws`. Modifier keys are the raw script keys (`resistance_target`, `compliance_gain`, ...). */
class OccLaw(
    val id: String, val icon: Int, val default: Boolean, val starting: Boolean,
    val state: Map<String, Double>, val suppressed: Map<String, Double>,
    val visible: Block?, val available: Block?, val gui: Int,
)

/** One threshold modifier of `common/resistance_compliance_modifiers`; `kind` is the file `type` (state_resistance_modifier ...). */
class ThresholdMod(val id: String, val kind: String, val threshold: Double, val margin: Double, val mods: Map<String, Double>, val iconFrame: Int) {
    val resistance get() = kind.contains("resistance")
    val core get() = kind.startsWith("core")
}

private fun numbers(b: Block?): Map<String, Double> {
    if (b == null) return emptyMap()
    val m = LinkedHashMap<String, Double>()
    for (n in b.entries) { val k = n.key ?: continue; val d = (n.value as? Scalar)?.asDouble() ?: continue; m.merge(k, d, Double::plus) }
    return m
}

/** Loads the resource, occupation law and threshold-modifier files (all from the user's install). */
object EcoData {
    fun resources(root: DataRoot): List<ResourceInfo> {
        val out = ArrayList<ResourceInfo>()
        for (f in root.listFiles("common/resources", "txt")) {
            val top = try { root.parse(f).root.block("resources") } catch (_: Throwable) { null } ?: continue
            for (n in top.keyed()) {
                val b = n.block ?: continue
                out.add(ResourceInfo(n.key!!, b.int("icon_frame") ?: 1, b.double("cic") ?: 0.125, b.double("convoys") ?: 0.1))
            }
        }
        return out.sortedBy { it.iconFrame }
    }

    fun occupationLaws(root: DataRoot): List<OccLaw> {
        val out = ArrayList<OccLaw>()
        for (f in root.listFiles("common/occupation_laws", "txt")) {
            val top = try { root.parse(f).root } catch (_: Throwable) { continue }
            for (n in top.keyed()) {
                val b = n.block ?: continue
                if (n.key == null || b.block("state_modifier") == null) continue
                out.add(OccLaw(n.key!!, b.int("icon") ?: 1, b.bool("default_law") ?: false, b.bool("starting_law") ?: false,
                    numbers(b.block("state_modifier")), numbers(b.block("suppressed_state_modifier")), b.block("visible"), b.block("available"), b.int("gui_order") ?: 0))
            }
        }
        return out
    }

    fun thresholds(root: DataRoot): List<ThresholdMod> {
        val out = ArrayList<ThresholdMod>()
        for (f in root.listFiles("common/resistance_compliance_modifiers", "txt")) {
            val top = try { root.parse(f).root } catch (_: Throwable) { continue }
            for (n in top.keyed()) {
                val b = n.block ?: continue
                val kind = b.string("type") ?: continue
                val th = b.double("threshold") ?: continue
                val frame = b.string("icon")?.substringAfterLast(':')?.toIntOrNull() ?: 1
                out.add(ThresholdMod(n.key!!, kind, th, b.double("margin") ?: 0.0, numbers(b.block("state_modifier")), frame))
            }
        }
        return out
    }
}

/** The `NResistance`, `NMarket`, `NProduction` and building numbers of the occupation, trade and construction depth rules. */
class EcoRules(private val root: DataRoot) {
    private fun n(name: String, d: Double) = Defines.number(root, name, d)

    // ---- NResistance
    val initialResistance = n("INITIAL_STATE_RESISTANCE", 1.0)
    val initialCompliance = n("INITIAL_STATE_COMPLIANCE", 0.0)
    val complianceOnControllerChange = n("COMPLIANCE_FACTOR_ON_STATE_CONTROLLER_CHANGE", -0.5)
    val resistanceTargetBase = n("RESISTANCE_TARGET_BASE", 35.0)
    val targetHasClaim = n("RESISTANCE_TARGET_MODIFIER_HAS_CLAIM", -5.0)
    val targetPerStabilityLoss = n("RESISTANCE_TARGET_MODIFIER_PER_STABILITY_LOSS", 0.2)
    val targetPerCompliance = n("RESISTANCE_TARGET_MODIFIER_PER_COMPLIANCE", -0.5)
    val targetAtPeace = n("RESISTANCE_TARGET_MODIFIER_IS_AT_PEACE", -10.0)
    val targetCapitulated = n("RESISTANCE_TARGET_MODIFIER_OCCUPIED_CAPITULATED", 10.0)
    val targetPopLow = n("RESISTANCE_TARGET_MODIFIER_POP_LOW", -20.0)
    val targetPopVeryLow = n("RESISTANCE_TARGET_MODIFIER_POP_VERY_LOW", -50.0)
    val popLowCutoff = n("RESISTANCE_POP_LOW_CUTOFF", 10000.0)
    val popVeryLowCutoff = n("RESISTANCE_POP_VERY_LOW_CUTOFF", 1000.0)
    val decayBase = n("RESISTANCE_DECAY_BASE", 0.1)
    val decayMin = n("RESISTANCE_DECAY_MIN", 0.01)
    val decayMax = n("RESISTANCE_DECAY_MAX", 100.0)
    val decayHasClaim = n("RESISTANCE_DECAY_MODIFIER_HAS_CLAIM", 25.0)
    val growthBase = n("RESISTANCE_GROWTH_BASE", 0.2)
    val growthMin = n("RESISTANCE_GROWTH_MIN", 0.01)
    val growthMax = n("RESISTANCE_GROWTH_MAX", 100.0)
    val complianceGrowthBase = n("COMPLIANCE_GROWTH_BASE", 0.075)
    val complianceAtPeace = n("COMPLIANCE_GROWTH_IS_AT_PEACE", 10.0)
    val complianceHasClaim = n("COMPLIANCE_GROWTH_HAS_CLAIM", 5.0)
    val complianceDecayAtMax = n("COMPLIANCE_DECAY_AT_MAX_COMPLIANCE", -0.083)
    val activityChanceAtMax = n("RESISTANCE_ACTIVITY_CHANCE_AT_MAX_RESISTANCE", 0.312)
    val minPenetrate = n("RESISTANCE_ACTIVITY_MIN_GARRISON_PENETRATE_CHANCE", 0.02)
    val reenableTarget = n("RESISTANCE_TARGET_TO_REENABLE_RESISTANCE", 10.0)
    val noComplianceFloor = n("RESISTANCE_TARGET_MIN_CAP_FOR_NON_COMPLIANCE", 10.0)
    val garrisonReinforce = n("GARRISON_MANPOWER_REINFORCEMENT_SPEED", 2000.0)
    val garrisonPowManpower = n("GARRISON_STR_POW_MANPOWER", 2.0)
    val suppressionPerPoint = n("SUPPRESSION_NEEDED_BY_RESISTANCE_POINT", 0.75)
    val suppressionLow = n("SUPPRESSION_NEEDED_LOWER_CAP", 10.0)
    val suppressionHigh = n("SUPPRESSION_NEEDED_UPPER_CAP", 50.0)
    val garrisonLostByAttack = n("GARRISON_MANPOWER_LOST_BY_ATTACK", 0.016)
    val minDamageToGarrison = n("MIN_DAMAGE_TO_GARRISONS_MODIFIER", 0.1)
    val sabotageDamage = n("SABOTAGE_FACTORY_DAMAGE", 100.0)
    val lostStateComplianceDecay = n("STATE_COMPLIANCE_DECAY_FOR_LOST_STATES", 0.05)

    // ---- buildings and construction
    val infraResourceBonus = n("INFRASTRUCTURE_RESOURCE_BONUS", 0.15)
    val infraCostEffect = n("INFRA_MAX_CONSTRUCTION_COST_EFFECT", 1.0)
    val factoryRepair = n("BASE_FACTORY_REPAIR", 1.0)
    val factoryRepairFactor = n("BASE_FACTORY_REPAIR_FACTOR", 2.0)
    val repairRatio = n("INITIAL_ALLOWED_FACTORY_RATIO_FOR_REPAIRS", 1.0)
    val maxSharedSlots = n("MAX_SHARED_SLOTS", 25.0).toInt()
    val maxBuildingLevels = n("MAX_BUILDING_LEVELS", 15.0).toInt()

    // ---- market / production
    val icToCic = n("IC_TO_CIC_FACTOR", 2.0)
    val lackPenalty = n("PRODUCTION_RESOURCE_LACK_PENALTY", -0.05)

    companion object {
        /** Engine numbers that are NOT game values (documented in the README). */
        /** Share of an occupied state's resources and factories its occupier gets before the law and compliance modifiers. */
        const val OCCUPIED_BASE_YIELD = 0.5
        /** Men of garrison per suppression point (the game computes this from the garrison template; this engine uses one flat number). */
        const val MEN_PER_SUPPRESSION_POINT = 400.0
        /** Share of the factories an importer pays that the exporter keeps as traded factories. */
        const val EXPORT_FACTORY_SHARE = 0.5
        /** Cost reduction of a shared building per level of working infrastructure, times `INFRA_MAX_CONSTRUCTION_COST_EFFECT`. */
        const val INFRA_COST_PER_LEVEL = 0.1
        /** Supply: the flow penalty of a province changes by this much per infrastructure level away from [INFRA_NEUTRAL]. */
        const val INFRA_SUPPLY_PER_LEVEL = io.cwmobile.military.EcoRulesSupply.INFRA_SUPPLY_PER_LEVEL
        const val INFRA_NEUTRAL = io.cwmobile.military.EcoRulesSupply.INFRA_NEUTRAL
        /** Days a lend-lease shipment takes: by land to a neighbour, or by sea. */
        const val SHIP_DAYS_LAND = 3.0
        const val SHIP_DAYS_SEA = 18.0
        /** Convoys a lend-lease equipment unit weighs (the game has per-equipment weights; this engine uses 0.04 for all). */
        const val LEND_CONVOYS_PER_UNIT = 0.04
    }
}
