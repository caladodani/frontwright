package io.cwmobile.military

import io.cwmobile.data.DataRoot
import io.cwmobile.data.TechDef
import io.cwmobile.script.Block

/** One equipment module of common/units/equipment/modules (tank guns, turrets, engines, armour, suspension...). */
class ModuleDef(
    val id: String,
    val category: String,
    /** `add_stats`: summed onto the chassis. */
    val add: Map<String, Double>,
    /** `multiply_stats`: summed, then the chassis + module total is multiplied by `1 + sum`. */
    val mult: Map<String, Double>,
    val parent: String?,
    /** True for modules a plain tank may not use: self-propelled gun / flame / AA modules (`allow_equipment_type`) and country-specific modules. */
    val restricted: Boolean,
)

/** The module slots of a chassis archetype (`module_slots` of e.g. `light_tank_chassis`). */
class ChassisDef(val id: String, val slots: List<Slot>, val defaults: Map<String, String>) {
    class Slot(val name: String, val required: Boolean, val categories: Set<String>)
}

/**
 * Static data a land force needs beyond the unit stats: tank modules and which technology unlocks which equipment, module and
 * battalion. Loaded once from the user's `common/units/equipment/modules`, `common/units/equipment` and `common/technologies`.
 */
class LandDefs(val battalions: Map<String, BattalionDef>, val equipment: Map<String, EquipmentStats>, val modules: Map<String, ModuleDef>, val chassis: Map<String, ChassisDef>, val techs: Map<String, TechDef>) {

    /** Technology ids that unlock an equipment id / a module id / a battalion id. */
    val equipmentTechs: Map<String, List<String>>
    val moduleTechs: Map<String, List<String>>
    val subunitTechs: Map<String, List<String>>

    /** Variant ids per archetype, newest first (by `year`, then id). */
    val variantsByArchetype: Map<String, List<EquipmentStats>>

    init {
        val et = HashMap<String, MutableList<String>>(); val mt = HashMap<String, MutableList<String>>(); val st = HashMap<String, MutableList<String>>()
        for (t in techs.values) {
            for (e in t.equipments) et.getOrPut(e) { ArrayList() }.add(t.id)
            for (m in t.enableModules) mt.getOrPut(m) { ArrayList() }.add(t.id)
            for (s in t.subunits) st.getOrPut(s) { ArrayList() }.add(t.id)
        }
        equipmentTechs = et; moduleTechs = mt; subunitTechs = st
        val v = HashMap<String, MutableList<EquipmentStats>>()
        for (e in equipment.values) { val a = e.archetype ?: continue; v.getOrPut(a) { ArrayList() }.add(e) }
        for (l in v.values) l.sortWith(compareByDescending<EquipmentStats> { it.year }.thenByDescending { it.id })
        variantsByArchetype = v
    }

    /** True when equipment [id] is unlocked by at least one technology in [researched]. */
    fun equipmentUnlocked(id: String, researched: Set<String>): Boolean = equipmentTechs[id]?.any { it in researched } == true

    /** A module is available when a researched technology unlocks it, or when no technology unlocks it at all (the base modules). */
    fun moduleUnlocked(id: String, researched: Set<String>): Boolean {
        val t = moduleTechs[id] ?: return true
        return t.any { it in researched }
    }

    /** A battalion is available when a researched technology enables it or none does (e.g. the starting `infantry` is enabled by `infantry_weapons`). */
    fun subunitUnlocked(id: String, researched: Set<String>): Boolean {
        val t = subunitTechs[id] ?: return false
        return t.any { it in researched }
    }

    /**
     * The newest variant of [archetype] that a country with [researched] technologies can build. When the country has researched the
     * technology of none of the variants (a country with no start technologies in the data) the newest variant of the start year is used.
     */
    fun bestVariant(archetype: String, researched: Set<String>, fallbackYear: Int): EquipmentStats? {
        val l = variantsByArchetype[archetype] ?: return equipment[archetype]
        l.firstOrNull { equipmentUnlocked(it.id, researched) }?.let { return it }
        return l.firstOrNull { it.year <= fallbackYear } ?: l.lastOrNull()
    }

    /** Variants of [archetype] that [researched] unlocks, newest first. */
    fun unlockedVariants(archetype: String, researched: Set<String>): List<EquipmentStats> =
        variantsByArchetype[archetype]?.filter { equipmentUnlocked(it.id, researched) } ?: emptyList()

    /** True when [archetype] is a module-built vehicle (a tank chassis): its attack and armour come from modules. */
    fun isModular(archetype: String) = chassis.containsKey(archetype)

    private val designCache = HashMap<String, EquipmentStats>()

    /**
     * Stats of [variantId] with an automatic module design for a country with [researched] technologies. SIMPLIFICATION: the PC lets the
     * player design tank variants; here every required slot gets the unlocked module of its categories with the best score
     * (see [moduleScore]) and the optional special slots stay empty. Variants without modules (infantry, artillery, trucks) return their own stats.
     */
    fun designed(variantId: String, researched: Set<String>): EquipmentStats? {
        // the automatic design only changes when the technologies do (the set of a country grows in place): one result per country set and size
        synchronized(designByTech) {
            val m = designByTech.getOrPut(researched) { DesignMemo(researched.size) }
            if (m.size != researched.size) { m.size = researched.size; m.byVariant.clear() }
            m.byVariant[variantId]?.let { return it.value }
            val r = designedUncached(variantId, researched)
            m.byVariant[variantId] = Box(r)
            return r
        }
    }

    private class Box(val value: EquipmentStats?)
    private class DesignMemo(var size: Int) { val byVariant = HashMap<String, Box>() }
    private val designByTech = java.util.IdentityHashMap<Set<String>, DesignMemo>()

    private fun designedUncached(variantId: String, researched: Set<String>): EquipmentStats? {
        val base = equipment[variantId] ?: return null
        val arch = base.archetype ?: variantId
        val ch = chassis[arch] ?: return base
        val chosen = ArrayList<ModuleDef>()
        for (slot in ch.slots) {
            if (!slot.required) continue
            val cands = modules.values.filter { it.category in slot.categories && !it.restricted && moduleUnlocked(it.id, researched) }
            val best = cands.maxWithOrNull(compareBy<ModuleDef>({ moduleScore(it) }, { depth(it) }, { it.id })) ?: continue
            chosen.add(best)
        }
        val key = variantId + "|" + chosen.joinToString(",") { it.id }
        return designCache.getOrPut(key) {
            val v = LinkedHashMap(base.values)
            val mult = HashMap<String, Double>()
            for (m in chosen) {
                for ((k, x) in m.add) v[k] = (v[k] ?: 0.0) + x
                for ((k, x) in m.mult) mult[k] = (mult[k] ?: 0.0) + x
            }
            for ((k, x) in mult) v[k] = (v[k] ?: 0.0) * (1.0 + x)
            EquipmentStats(variantId, base.archetype, base.year, v)
        }
    }

    private fun depth(m: ModuleDef): Int { var d = 0; var p = m.parent; while (p != null && d < 10) { d++; p = modules[p]?.parent }; return d }

    /** How good a module is for the automatic design: its useful stats weighted, minus cost. A heuristic of this engine. */
    fun moduleScore(m: ModuleDef): Double {
        var s = 0.0
        for ((k, v) in m.add) s += v * when (k) {
            "soft_attack", "hard_attack", "defense", "breakthrough", "armor_value" -> 1.0
            "ap_attack" -> 0.2
            "maximum_speed" -> 3.0
            "reliability" -> 3.0
            "build_cost_ic" -> -0.5
            else -> 0.0
        }
        for ((k, v) in m.mult) s += v * when (k) { "maximum_speed" -> 4.0; "reliability" -> 3.0; "build_cost_ic" -> -2.0; else -> 1.0 }
        return s
    }

    companion object {
        private val EQ_STATS = listOf("soft_attack", "hard_attack", "ap_attack", "air_attack", "defense", "breakthrough", "armor_value", "hardness", "maximum_speed", "reliability", "build_cost_ic")

        private fun stats(b: Block?): Map<String, Double> {
            val out = LinkedHashMap<String, Double>()
            if (b != null) for (k in EQ_STATS) b.double(k)?.let { out[k] = it }
            return out
        }

        fun loadModules(root: DataRoot): Map<String, ModuleDef> {
            val out = LinkedHashMap<String, ModuleDef>()
            for (f in root.listFiles("common/units/equipment/modules", "txt")) {
                val top = try { root.parse(f).root.block("equipment_modules") } catch (_: Throwable) { null } ?: continue
                for (n in top.keyed()) {
                    val b = n.block ?: continue
                    val cat = b.string("category") ?: continue
                    val id = n.key!!
                    // country modules look like `NOR_tank_rikstanken_armor`
                    val countrySpecific = Regex("^[A-Z]{3}_").containsMatchIn(id)
                    out[id] = ModuleDef(id, cat, stats(b.block("add_stats")), stats(b.block("multiply_stats")), b.string("parent"),
                        countrySpecific || b.has("allow_equipment_type"))
                }
            }
            return out
        }

        fun loadChassis(root: DataRoot): Map<String, ChassisDef> {
            val out = LinkedHashMap<String, ChassisDef>()
            for (f in root.listFiles("common/units/equipment", "txt")) {
                val top = try { root.parse(f).root.block("equipments") } catch (_: Throwable) { null } ?: continue
                for (n in top.keyed()) {
                    val b = n.block ?: continue
                    val ms = b.block("module_slots") ?: continue
                    if (b.bool("is_archetype") != true) continue
                    val slots = ms.keyed().mapNotNull { s ->
                        val sb = s.block ?: return@mapNotNull null
                        ChassisDef.Slot(s.key!!, sb.bool("required") == true, sb.block("allowed_module_categories")?.items()?.toSet() ?: emptySet())
                    }
                    val defaults = b.block("default_modules")?.keyed()?.mapNotNull { d -> d.scalar?.text?.let { d.key!! to it } }?.toMap() ?: emptyMap()
                    out[n.key!!] = ChassisDef(n.key!!, slots, defaults)
                }
            }
            return out
        }

        private val cache = HashMap<String, LandDefs>()

        /** Load (once per data root) everything. [techs] is `GameData.techs`. */
        fun load(root: DataRoot, techs: Map<String, TechDef>, battalions: Map<String, BattalionDef>? = null, equipment: Map<String, EquipmentStats>? = null): LandDefs = synchronized(cache) {
            cache.getOrPut(root.toString()) {
                LandDefs(battalions ?: UnitDefs.loadBattalions(root), equipment ?: UnitDefs.loadEquipment(root), loadModules(root), loadChassis(root), techs)
            }
        }
    }
}
