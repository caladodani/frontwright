package io.cwmobile.military

import io.cwmobile.data.DataRoot
import io.cwmobile.script.Block

/** A battalion/company type read from common/units files, with every number the stat calculation needs. */
class BattalionDef(
    val id: String,
    val group: String?,
    val isSupport: Boolean,
    val affectsSpeed: Boolean,
    val combatWidth: Double,
    val manpower: Double,
    val maxStrength: Double,
    val maxOrganisation: Double,
    /** `maximum_speed` of the sub-unit; <= 2 is a fractional speed bonus, larger is an absolute km/h. */
    val maximumSpeed: Double?,
    val supplyConsumption: Double,
    val trainingTime: Double,
    /** `need = { equipment_archetype = amount }`. */
    val need: Map<String, Int>,
    /** Multipliers the sub-unit applies on top of its equipment (e.g. `soft_attack = -0.5` for support companies). */
    val mods: Map<String, Double>,
    /** `priority`: the highest one in a division picks the icon shown on its map counter. */
    val priority: Int = 0,
    /** `categories = { category_light_infantry ... }`: what technology and doctrine modifiers (`category_*` blocks) match. */
    val categories: Set<String> = emptySet(),
    /** `default_morale`-free flat stats the doctrine and tech modifiers can add to (see [LandStatCalc]); the unit's own `entrenchment`, `suppression`, `recon` are not modelled. */
    val abbreviation: String? = null,
    /** `allowed_battalion_groups`: the groups of regiment columns a regimental support company may be attached to. */
    val allowedGroups: Set<String> = emptySet(),
    /** Per terrain (`forest = { attack = -0.1 defence = 0.1 }`, also `river`): (attack, defence) fractions the battalion gets there. Only entries with a non-zero value. */
    val terrainMods: Map<String, Pair<Double, Double>> = emptyMap(),
)

/** Numeric stats of one equipment variant, with archetype and parent values resolved. */
class EquipmentStats(val id: String, val archetype: String?, val year: Int, val values: Map<String, Double>) {
    operator fun get(k: String): Double = values[k] ?: 0.0
}

/** Movement and combat numbers of a terrain category from common/terrain. */
class TerrainDef(
    val id: String,
    val movementCost: Double,
    val isWater: Boolean,
    val combatWidth: Int?,
    /** `units = { movement = x }` (fraction), 0 when absent. */
    val movementModifier: Double,
    /** `units = { attack = x }` (fraction), 0 when absent. */
    val attackModifier: Double,
    /** `supply_flow_penalty_factor`: extra supply flow lost entering a province of this terrain (0 when absent). */
    val supplyPenalty: Double = 0.0,
)

/** What the template summary shows. See [LandStatCalc] for how each number is derived and where it is approximate. */
data class TemplateStats(
    val name: String,
    val battalions: Int,
    val supportCompanies: Int,
    val manpower: Int,
    val maxStrength: Double,
    val maxOrganisation: Double,
    val combatWidth: Int,
    val speedKmh: Double,
    val softAttack: Double,
    val hardAttack: Double,
    val apAttack: Double,
    val airAttack: Double,
    val defense: Double,
    val breakthrough: Double,
    val armor: Double,
    val hardness: Double,
    val supplyUse: Double,
    val unknownUnits: List<String>,
    /** Division piercing: `ARMOR_VS_AVERAGE` of the best battalion's `ap_attack` plus the rest from the average (same for [armor]). */
    val piercing: Double = 0.0,
    /** Equipment cost of a full division in factory output (IC): units needed x the `build_cost_ic` of the variant they use. */
    val icCost: Double = 0.0,
    /** Days to train it: the longest `training_time` of its battalions. */
    val trainingDays: Double = 0.0,
    /** Equipment archetype -> units a full division needs. */
    val equipNeed: Map<String, Int> = emptyMap(),
    /** Number of battalion columns and rows used (regiment grid), for the designer limits. */
    val columns: Int = 0,
)

object UnitDefs {
    private val STAT_KEYS = listOf("soft_attack", "hard_attack", "ap_attack", "air_attack", "defense", "breakthrough", "armor_value", "entrenchment", "suppression")

    fun loadBattalions(root: DataRoot): Map<String, BattalionDef> {
        val out = LinkedHashMap<String, BattalionDef>()
        for (f in root.listFiles("common/units", "txt")) {
            val top = try { root.parse(f).root.block("sub_units") } catch (_: Throwable) { null } ?: continue
            for (n in top.keyed()) {
                val b = n.block ?: continue
                val mods = LinkedHashMap<String, Double>()
                for (k in STAT_KEYS) b.double(k)?.let { mods[k] = it }
                b.double("defence")?.let { mods["defense"] = it }
                val group = b.string("group")
                out[n.key!!] = BattalionDef(
                    id = n.key!!, group = group,
                    isSupport = group == "support" || b.block("categories")?.items()?.contains("category_support_battalions") == true,
                    affectsSpeed = b.bool("affects_speed") ?: true,
                    combatWidth = b.double("combat_width") ?: 0.0, manpower = b.double("manpower") ?: 0.0,
                    maxStrength = b.double("max_strength") ?: 0.0, maxOrganisation = b.double("max_organisation") ?: 0.0,
                    maximumSpeed = b.double("maximum_speed"), supplyConsumption = b.double("supply_consumption") ?: 0.0,
                    trainingTime = b.double("training_time") ?: 0.0,
                    need = b.block("need")?.keyed()?.mapNotNull { e -> e.scalar?.asInt()?.let { e.key!! to it } }?.toMap() ?: emptyMap(),
                    mods = mods, priority = b.double("priority")?.toInt() ?: 0,
                    categories = b.block("categories")?.items()?.toSet() ?: emptySet(), abbreviation = b.string("abbreviation"),
                    allowedGroups = b.block("allowed_battalion_groups")?.items()?.toSet() ?: emptySet(),
                    terrainMods = terrainModsOf(b),
                )
            }
        }
        return out
    }

    private val TERRAIN_KEYS = listOf("forest", "hills", "mountain", "plains", "urban", "jungle", "marsh", "desert", "river")

    private fun terrainModsOf(b: Block): Map<String, Pair<Double, Double>> {
        val out = LinkedHashMap<String, Pair<Double, Double>>()
        for (k in TERRAIN_KEYS) {
            val t = b.block(k) ?: continue
            val a = t.double("attack") ?: 0.0; val d = t.double("defence") ?: 0.0
            if (a != 0.0 || d != 0.0) out[k] = a to d
        }
        return out
    }

    private val EQ_KEYS = listOf(
        "soft_attack", "hard_attack", "ap_attack", "air_attack", "defense", "breakthrough", "armor_value", "hardness",
        "maximum_speed", "reliability", "build_cost_ic",
    )

    /** All equipment variants in common/units/equipment: archetype values, then the parent chain, then the variant's own values. */
    fun loadEquipment(root: DataRoot): Map<String, EquipmentStats> {
        val blocks = LinkedHashMap<String, Block>()
        for (f in root.listFiles("common/units/equipment", "txt")) {
            val top = try { root.parse(f).root.block("equipments") } catch (_: Throwable) { null } ?: continue
            for (n in top.keyed()) n.block?.let { blocks[n.key!!] = it }
        }
        fun collect(id: String, into: MutableMap<String, Double>, depth: Int) {
            val b = blocks[id] ?: return
            if (depth > 8) return
            b.string("archetype")?.takeIf { it != id }?.let { collect(it, into, depth + 1) }
            b.string("parent")?.takeIf { it != id }?.let { collect(it, into, depth + 1) }
            for (k in EQ_KEYS) b.double(k)?.let { into[k] = it }
        }
        val out = LinkedHashMap<String, EquipmentStats>()
        for ((id, b) in blocks) {
            val vals = LinkedHashMap<String, Double>()
            collect(id, vals, 0)
            out[id] = EquipmentStats(id, b.string("archetype"), b.int("year") ?: 1936, vals)
        }
        return out
    }

    /** common/terrain categories (movement_cost etc.); the `terrain = {}` map-index section is not needed here. */
    fun loadTerrain(root: DataRoot): Map<String, TerrainDef> {
        val out = LinkedHashMap<String, TerrainDef>()
        for (f in root.listFiles("common/terrain", "txt")) {
            val cats = try { root.parse(f).root.block("categories") } catch (_: Throwable) { null } ?: continue
            for (n in cats.keyed()) {
                val b = n.block ?: continue
                out[n.key!!] = TerrainDef(
                    n.key!!, b.double("movement_cost") ?: 1.0, b.bool("is_water") ?: false, b.int("combat_width"),
                    b.block("units")?.double("movement") ?: 0.0, b.block("units")?.double("attack") ?: 0.0,
                    b.double("supply_flow_penalty_factor") ?: 0.0,
                )
            }
        }
        return out
    }
}
