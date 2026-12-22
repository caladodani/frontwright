package io.cwmobile.navalair

import io.cwmobile.data.DataRoot

/**
 * Numbers from the lua files in common/defines for the navy and air layer, read at runtime from the user's install. Keys are looked up by
 * namespace (`NNavy`, `NAir`, `NMilitary`, `NCountry`) and name; the second argument is the fallback used when the file or key is
 * missing (the value shipped with the data this was written against). Only single-number entries (`KEY = 1.5,`) are read; list entries
 * such as `MISSION_FUEL_COSTS` are not.
 */
class NavalAirDefines(private val v: Map<String, Double> = emptyMap()) {
    fun d(ns: String, key: String, def: Double): Double = v["$ns.$key"] ?: def
    val size: Int get() = v.size

    // --- NNavy: combat
    val hitChance by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "COMBAT_BASE_HIT_CHANCE", 0.1) }
    val minHitChance by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "COMBAT_MIN_HIT_CHANCE", 0.005) }
    val evasionToHit by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "COMBAT_EVASION_TO_HIT_CHANCE", 0.007) }
    val evasionTorpedoMult by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "COMBAT_EVASION_TO_HIT_CHANCE_TORPEDO_MULT", 10.0) }
    val damageRandomness by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "COMBAT_DAMAGE_RANDOMNESS", 0.5) }
    val torpedoCritChance by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "COMBAT_TORPEDO_CRITICAL_CHANCE", 0.1) }
    val torpedoCritMult by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "COMBAT_TORPEDO_CRITICAL_DAMAGE_MULT", 2.0) }
    val damageToStr by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "COMBAT_DAMAGE_TO_STR_FACTOR", 0.6) }
    val damageToOrg by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "COMBAT_DAMAGE_TO_ORG_FACTOR", 1.0) }
    val minDuration by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "COMBAT_MIN_DURATION", 8.0).toInt() }
    val retreatChance by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "COMBAT_RETREAT_DECISION_CHANCE", 0.2) }
    val capitalRetreatMult by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "CAPITAL_SHIP_COMBAT_RETREAT_MULT", 0.5) }
    val capitalActivate by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "CAPITAL_ONLY_COMBAT_ACTIVATE_TIME", 6.0).toInt() }
    val allActivate by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "ALL_SHIPS_ACTIVATE_TIME", 8.0).toInt() }
    val repairLow by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "REPAIR_AND_RETURN_PRIO_MEDIUM", 0.65) }
    // --- NNavy: dominance, convoys, invasions
    val dominanceControl by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "DOMINANCE_CONTROLLED_THRESHOLD_RATIO", 0.60) }
    val airBaseDominance by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "AIR_BASE_DOMINANCE_FACTOR", 0.02) }
    val convoyAttackBase by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "CONVOY_ATTACK_BASE_FACTOR", 0.15) }
    val convoyRegainDays by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "CONVOY_EFFICIENCY_REGAIN_AFTER_DAYS", 7.0) }
    val convoyRegainSpeed by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "CONVOY_EFFICIENCY_REGAIN_BASE_SPEED", 0.04) }
    val convoyMinEfficiency by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "CONVOY_EFFICIENCY_MIN_VALUE", 0.05) }
    val convoyLossModifier by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "CONVOY_EFFICIENCY_LOSS_MODIFIER", 1.25) }
    val invasionPrepareDays by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "NAVAL_INVASION_PREPARE_DAYS", 60.0) }
    val invasionDivisionCap by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "BASE_NAVAL_INVASION_DIVISION_CAP", 4.0).toInt() }
    val invasionPlanCap by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "NAVAL_INVASION_PLAN_CAP", 1.0).toInt() }
    val transferSpeed by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "NAVAL_TRANSFER_BASE_SPEED", 6.0) }
    val landingSpeedBase by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "AMPHIBIOUS_INVADE_SPEED_BASE", 0.5) }
    val landingCost by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "AMPHIBIOUS_INVADE_MOVEMENT_COST", 24.0) }
    val landingPenalty by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "AMPHIBIOUS_LANDING_PENALTY", -0.5) }
    val manpowerLossSunk by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "MANPOWER_LOSS_RATIO_ON_SUNK", 0.5) }
    val dailyManpowerGain by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "DAILY_MANPOWER_GAIN_RATIO", 0.05) }
    // --- NAir
    val airCapacityMult by lazy(LazyThreadSafetyMode.NONE) { d("NBuildings", "AIRBASE_CAPACITY_MULT", 200.0) }
    val superiorityPixelScale by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "AIR_REGION_SUPERIORITY_PIXEL_SCALE", 0.04) }
    val airDamageScale by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "COMBAT_DAMAGE_SCALE", 1.0) }
    val airDamageStatsMult by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "COMBAT_DAMAGE_STATS_MULTILPIER", 0.2) }
    val airAccidentChance by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "ACCIDENT_CHANCE_BASE", 0.1) }
    val airCapacityPenalty by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "CAPACITY_PENALTY", 2.0) }
    val airSpeedMult by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "AIR_WING_FLIGHT_SPEED_MULT", 0.02) }
    val airWingMaxSize by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "AIR_WING_MAX_SIZE", 1000.0).toInt() }
    val casDiceStr by lazy(LazyThreadSafetyMode.NONE) { d("NMilitary", "LAND_AIR_COMBAT_STR_DICE_SIZE", 2.0).toInt().coerceAtLeast(1) }
    val casDiceOrg by lazy(LazyThreadSafetyMode.NONE) { d("NMilitary", "LAND_AIR_COMBAT_ORG_DICE_SIZE", 5.0).toInt().coerceAtLeast(1) }
    val casDamageStr by lazy(LazyThreadSafetyMode.NONE) { d("NMilitary", "LAND_AIR_COMBAT_STR_DAMAGE_MODIFIER", 0.035) }
    val casDamageOrg by lazy(LazyThreadSafetyMode.NONE) { d("NMilitary", "LAND_AIR_COMBAT_ORG_DAMAGE_MODIFIER", 0.035) }
    val casPlanesPerWidth by lazy(LazyThreadSafetyMode.NONE) { d("NMilitary", "LAND_AIR_COMBAT_MAX_PLANES_PER_ENEMY_WIDTH", 3.0) }
    // --- carriers and naval strikes (NAir)
    val carrierSizeIncrement by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "CARRIER_SIZE_STAT_INCREMENT", 10.0) }
    val carrierDefendShare by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "CARRIER_PERCENTAGE_DEFEND", 0.35) }
    val carrierSortieHours by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "CARRIER_HOURS_DELAY_AFTER_EACH_COMBAT", 3.0).toInt().coerceAtLeast(1) }
    val sortieDelayHours by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "HOURS_DELAY_AFTER_EACH_COMBAT", 4.0) }
    val strikeTargeting by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "NAVAL_STRIKE_TARGETTING_TO_AMOUNT", 0.3) }
    val strikeDamageStr by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "NAVAL_STRIKE_DAMAGE_TO_STR", 1.0) }
    val strikeDamageOrg by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "NAVAL_STRIKE_DAMAGE_TO_ORG", 1.5) }
    val strikeCarrierMult by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "NAVAL_STRIKE_CARRIER_MULTIPLIER", 12.0) }
    // --- spotting (NNavy)
    val baseSpotting by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "BASE_SPOTTING", 1.0) }
    val spottingFromNavy by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "BASE_SPOTTING_FROM_NAVY", 10.0) }
    val navySpotterFactor by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "NAVY_SPOTTER_DETECTION_FACTOR", 0.1) }
    val spottingFromAir by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "BASE_SPOTTING_FROM_AIR", 20.0) }
    val airSpotterFactor by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "AIR_SPOTTER_DETECTION_FACTOR", 0.025) }
    val airSpotterWingSize by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "AIR_SPOTTER_NORMALIZED_AIRWING_SIZE", 100.0) }
    val spottedLow by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "SPOTTING_MISSION_DETECTION_THRESHOLD_LOW", 10.0) }
    val spottedMedium by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "SPOTTING_MISSION_DETECTION_THRESHOLD_MEDIUM", 70.0) }
    val spottingDropHours by lazy(LazyThreadSafetyMode.NONE) { d("NMilitary", "SPOTTING_QUALITY_DROP_HOURS", 4.0) }
    // --- convoys and supply (NCountry)
    val supplyConvoyFactor by lazy(LazyThreadSafetyMode.NONE) { d("NCountry", "SUPPLY_CONVOY_FACTOR", 0.25) }
    // --- NMilitary: what air superiority does to land units
    val enemySuperiorityDefence by lazy(LazyThreadSafetyMode.NONE) { d("NMilitary", "ENEMY_AIR_SUPERIORITY_IMPACT", -0.35) }
    val enemySuperioritySpeed by lazy(LazyThreadSafetyMode.NONE) { d("NMilitary", "ENEMY_AIR_SUPERIORITY_SPEED_IMPACT", -0.3) }
    val airSupportBase by lazy(LazyThreadSafetyMode.NONE) { d("NMilitary", "AIR_SUPPORT_BASE", 0.25) }

    // --- air depth (NAir): detection, bombing, air combat modifiers, efficiency, paradrops
    val detectOccupation by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "DETECT_CHANCE_FROM_OCCUPATION", 0.10) }
    val detectRadars by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "DETECT_CHANCE_FROM_RADARS", 0.5) }
    val detectAircrafts by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "DETECT_CHANCE_FROM_AIRCRAFTS", 0.8) }
    val detectAircraftCount by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "DETECT_CHANCE_FROM_AIRCRAFTS_EFFECTIVE_COUNT", 3000.0) }
    val bombDamageFactor by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "AIR_WING_BOMB_DAMAGE_FACTOR", 2.0) }
    val aaIndustryFactor by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "AA_INDUSTRY_AIR_DAMAGE_FACTOR", -0.12) }
    val nonCoreImpact by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "NON_CORE_STRATEGIC_IMPACT", 0.5) }
    val agilityReduction by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "COMBAT_BETTER_AGILITY_DAMAGE_REDUCTION", 0.45) }
    val agilityDiffCap by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "BIGGEST_AGILITY_FACTOR_DIFF", 4.0) }
    val speedIncrease by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "COMBAT_BETTER_SPEED_DAMAGE_INCREASE", 0.65) }
    val speedDiffCap by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "BIGGEST_SPEED_FACTOR_DIFF", 3.5) }
    val regionChangePenalty by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "EFFICIENCY_REGION_CHANGE_PENALTY_FACTOR", 0.9) }
    val interceptionScale by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "INTERCEPTION_DAMAGE_SCALE", 0.3) }
    val portStrikeDamage by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "PORT_STRIKE_DAMAGE_FACTOR", 1.0) }
    val paradropMinPlanes by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "MIN_PLANE_COUNT_PARADROP", 50.0).toInt() }
    val unitWeightInPlanes by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "BASE_UNIT_WEIGHT_IN_TRANSPORT_PLANES", 45.0) }
    val airInvasionDays by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "AIR_INVASION_PREPARE_DAYS", 7.0) }
    val accidentReliability by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "ACCIDENT_CHANCE_RELIABILITY_MULT", 2.0) }
    val accidentBalance by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "ACCIDENT_CHANCE_BALANCE_MULT", 0.10) }
    val reliabilityWeather by lazy(LazyThreadSafetyMode.NONE) { d("NMilitary", "RELIABILITY_WEATHER", 3.0) }
    val hitPlaneChance by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "BASE_STRATEGIC_BOMBING_HIT_PLANE_CHANCE", 0.5) }
    val hitPlaneDamage by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "BASE_STRATEGIC_BOMBING_HIT_PLANE_DAMAGE_FACTOR", 0.2) }
    val reconLandSpot by lazy(LazyThreadSafetyMode.NONE) { d("NAir", "RECON_LAND_SPOT_CHANCE", 0.02) }
    fun efficiencyGain(role: String) = d("NAir", "EFFICIENCY_REGION_CHANGE_DAILY_GAIN_$role", 1.0)
    // --- radar and intel (NBuildings, NNavy, NCountry)
    val radarRangeBase by lazy(LazyThreadSafetyMode.NONE) { d("NBuildings", "RADAR_RANGE_BASE", 20.0) }
    val radarRangeMin by lazy(LazyThreadSafetyMode.NONE) { d("NBuildings", "RADAR_RANGE_MIN", 20.0) }
    val radarRangeMax by lazy(LazyThreadSafetyMode.NONE) { d("NBuildings", "RADAR_RANGE_MAX", 200.0) }
    val radarIntelEffect by lazy(LazyThreadSafetyMode.NONE) { d("NBuildings", "RADAR_INTEL_EFFECT", 40.0) }
    val spottingFromRadar by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "BASE_SPOTTING_FROM_RADAR", 5.0) }
    val intelFromAlliance by lazy(LazyThreadSafetyMode.NONE) { d("NCountry", "INTEL_FROM_ALLIANCE_FACTOR", 0.3) }
    val intelLowRange by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "INTEL_LEVEL_LOW_HALF_RANGE_PERCENTAGE", 10.0) }
    val intelMediumRange by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "INTEL_LEVEL_MEDIUM_HALF_RANGE_PERCENTAGE", 5.0) }
    val intelLowMin by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "INTEL_LEVEL_LOW_HALF_RANGE_MIN_SHIPS", 3.0) }
    val intelMediumMin by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "INTEL_LEVEL_MEDIUM_HALF_RANGE_MIN_SHIPS", 1.0) }
    val intelLowStrength by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "INTEL_LEVEL_LOW_STRENGTH_ESTIMATE_HALF_RANGE_PERCENTAGE", 20.0) }
    val intelMediumStrength by lazy(LazyThreadSafetyMode.NONE) { d("NNavy", "INTEL_LEVEL_MEDIUM_STRENGTH_ESTIMATE_HALF_RANGE_PERCENTAGE", 10.0) }

    companion object {
        private val KEY = Regex("""^\s*([A-Z][A-Z0-9_]*)\s*=\s*(-?[0-9]*\.?[0-9]+)\s*,?""")
        private val NS = Regex("""^(N[A-Za-z]+)\s*=\s*\{""")

        fun parse(lines: Iterable<String>, into: MutableMap<String, Double> = HashMap()): NavalAirDefines {
            var ns = ""
            for (line in lines) {
                NS.find(line)?.let { ns = it.groupValues[1] }
                if (ns.isEmpty()) continue
                KEY.find(line)?.let { m -> m.groupValues[2].toDoubleOrNull()?.let { into["$ns.${m.groupValues[1]}"] = it } }
            }
            return NavalAirDefines(into)
        }

        fun load(root: DataRoot): NavalAirDefines {
            val all = HashMap<String, Double>()
            for (f in root.listFiles("common/defines", "lua")) {
                try { parse(f.readLines(), all) } catch (_: Exception) { /* keep the defaults */ }
            }
            return NavalAirDefines(all)
        }
    }
}
