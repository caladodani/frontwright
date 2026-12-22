package io.cwmobile.air

import io.cwmobile.navalair.AirRole
import io.cwmobile.navalair.EquipmentCatalog
import io.cwmobile.navalair.ModuleDef
import io.cwmobile.script.Block

/**
 * Aircraft designs resolved from the user's own `common/units/equipment` (airframes), `common/units/equipment/modules/00_plane_modules.txt`
 * and the `create_equipment_variant` blocks of the country histories, at runtime.
 *
 * What is taken from the game's data (not invented here):
 *  - the airframe hull numbers (archetype -> parent -> own block), its `module_slots` (slot name, required, allowed module categories),
 *    `module_count_limit`s and `default_modules`;
 *  - each module's `add_stats`, `multiply_stats`, `add_average_stats`, `add_equipment_type` (the roles a plane gets), `allow_mission_type` and
 *    its `mission_type_stats` (stats that only count when the wing flies one of the listed missions: a bomb bay adds `air_ground_attack` for
 *    CAS, `air_bombing` for strategic bombing and `naval_strike_attack` for port strikes);
 *  - `THRUST_WEIGHT_AGILITY_FACTOR` (NAir): agility rises by that factor per point of engine `thrust` above the total `weight`;
 *  - `USE_SINGLE_NAVAL_ARMAMENT_CATEGORY` (NAir): for naval strikes only the armament module category with the greatest `naval_strike_attack` counts;
 *  - the technology that unlocks a module (`enable_equipment_modules`) and an airframe (`enable_equipments`).
 *
 * SIMPLIFIED (not the PC rule): the final stat of a mission is `(hull + sum(add_stats)) * (1 + sum(multiply_stats))`, `add_average_stats` are averaged
 * over the modules that give them, all `multiply_stats` add up; the type of a plane is the union of the `add_equipment_type` of its weapon modules (or
 * the module of the slot named by the airframe's `type_override`); module parents (upgrade chains), `forbid_equipment_type_exact_match_for_category`,
 * design teams / military industrial organisations, experience cost of modules and refit costs are not evaluated; `weight` has no effect other than
 * through the agility rule above (the PC also uses it for the speed model, which the data does not spell out).
 */
class PlaneStatSet(
    val airframe: String,
    val modules: Map<String, String>,
    /** Stats with no mission selected (hull + every module's plain stats). */
    val base: Map<String, Double>,
    /** Stats per game mission token ([PlaneDefs.MISSIONS]) for the missions the design may fly. */
    val byMission: Map<String, Map<String, Double>>,
    val types: Set<String>,
    val role: AirRole,
    val allowed: Set<String>,
    val resources: Map<String, Int>,
    val errors: List<String>,
) {
    fun forMission(token: String): Map<String, Double> = byMission[token] ?: base
    fun can(token: String): Boolean = token in allowed
    val cost: Double get() = base["build_cost_ic"] ?: 0.0
    val ok: Boolean get() = errors.isEmpty()

    /** The mission the wing is built for, whose stats the panels show. */
    val primaryMission: String get() = PlaneDefs.primaryMission(role)
    val primary: Map<String, Double> get() = forMission(primaryMission)
}

/** An airframe a country can build planes on: a numbered variant of an airframe archetype (`small_plane_airframe_1`). */
class AirframeDef(
    val id: String, val archetype: String, val year: Int, val slots: List<io.cwmobile.navalair.ModuleSlot>,
    val defaults: Map<String, String>, val limits: List<io.cwmobile.navalair.ModuleCountLimit>, val carrier: Boolean,
    /** Slot name whose weapon decides the plane type (`type_override`), or null. */
    val typeOverride: String?, val defaultType: String?,
)

class PlaneDefs(
    val catalog: EquipmentCatalog,
    /** Technology ids that unlock an equipment id / a module id. */
    private val equipmentTechs: Map<String, List<String>>,
    private val moduleTechs: Map<String, List<String>>,
    private val thrustAgility: Double,
) {
    /** Airframes by id, from the equipment files: every id with `module_slots` along its chain that is not an archetype. */
    val airframes: Map<String, AirframeDef>
    /** Plane modules by id. */
    val modules: Map<String, ModuleDef> = catalog.modules.filter { (id, _) -> id in catalog.planeModules }
    private val cache = HashMap<String, PlaneStatSet>()

    private val planeCats: Set<String> = modules.values.mapNotNull { it.category }.toSet()

    init {
        val out = LinkedHashMap<String, AirframeDef>()
        for (id in catalog.ids().sorted()) {
            val slots = catalog.slots(id)
            if (slots.isEmpty()) continue
            val b = catalog.blockOf(id) ?: continue
            if (b.bool("is_archetype") == true) continue
            val text = catalog.hullText(id)
            if (text["archetype"] == null && catalog.archetypeOf(id) == id) continue
            val arch = catalog.archetypeOf(id)
            if (!id.contains("_airframe") || slots.none { sl -> sl.categories.any { it in planeCats } }) continue
            val year = catalog.hullStats(id)["year"]?.toInt() ?: 1936
            out[id] = AirframeDef(id, arch, year, slots, catalog.defaultModules(id), catalog.countLimits(id), id.startsWith("cv_"), catalog.chainOf(id).lastOrNull { it.string("type_override") != null }?.string("type_override"), text["type"])
        }
        airframes = out
    }

    fun airframe(id: String): AirframeDef? = airframes[id]
    fun isAirframe(id: String) = id in airframes

    fun moduleUnlocked(id: String, researched: Set<String>): Boolean {
        val t = moduleTechs[id] ?: return true
        return t.any { it in researched }
    }

    fun airframeUnlocked(id: String, researched: Set<String>): Boolean {
        val t = equipmentTechs[id] ?: return false
        return t.any { it in researched }
    }

    /** Modules that fit [slot] of [frame] (any technology). */
    fun modulesFor(slot: io.cwmobile.navalair.ModuleSlot): List<ModuleDef> = synchronized(slotModules) {
        slotModules.getOrPut(slot) { modules.values.filter { it.category in slot.categories }.sortedWith(compareBy({ it.category }, { it.id })) }
    }
    private val slotModules = java.util.IdentityHashMap<io.cwmobile.navalair.ModuleSlot, List<ModuleDef>>()

    /** Number of the `_<n>` generation suffix of an airframe id (the tech generation), or -1. */
    fun generation(id: String): Int = Regex("_(\\d+)$").find(id)?.groupValues?.get(1)?.toIntOrNull() ?: -1

    /** Stats of [frame] fitted with [fit] (slot -> module id; "empty" and missing slots are empty). Cached. */
    fun compute(frame: String, fit: Map<String, String>): PlaneStatSet {
        val key = frame + "|" + fit.entries.sortedBy { it.key }.joinToString(",") { it.key + "=" + it.value }
        return cache.getOrPut(key) { calc(frame, fit) }
    }

    private fun calc(frame: String, fit: Map<String, String>): PlaneStatSet {
        val hull = catalog.hullStats(frame)
        val af = airframes[frame]
        val used = LinkedHashMap<String, ModuleDef>()   // slot -> module
        for ((slot, mid) in fit) { if (mid == "empty" || mid.isEmpty()) continue; modules[mid]?.let { used[slot] = it } }
        val errors = ArrayList<String>()
        // the types and the missions the design may fly
        val typeSlot = af?.typeOverride
        val typeMods = if (typeSlot != null && used[typeSlot] != null) listOf(used[typeSlot]!!) else used.values.toList()
        val types = LinkedHashSet<String>()
        for (m in typeMods) types.addAll(m.addTypes)
        if (types.isEmpty()) af?.defaultType?.let { types.add(it) }
        val allowed = LinkedHashSet<String>()
        catalog.chainOf(frame).forEach { b -> allowed.addAll(namesOf(b.first("allow_mission_type"))) }
        for (m in used.values) allowed.addAll(m.allowMissions)
        // missions only count when a module that gives the type allows them: a plane with no weapon only trains
        val role = roleOf(frame, types)
        if (role == AirRole.OTHER && types.none { it == "air_transport" }) { /* kamikaze / bare airframes stay OTHER */ }
        val byMission = LinkedHashMap<String, Map<String, Double>>()
        val base = stat(hull, used.values, null)
        for (mt in MISSIONS) if (mt in allowed) byMission[mt] = stat(hull, used.values, mt)
        if (af != null) validate(af, fit, errors)
        // a plane of exactly one type (a scout) may not carry the weapons the camera module forbids
        for (m in used.values) for ((cat, type) in m.forbidExact) if (types == setOf(type) && used.values.any { it.category == cat }) errors.add("a $type carries no $cat module")
        return PlaneStatSet(frame, fit.filterValues { it != "empty" }, base, byMission, types, role, allowed, resourcesOf(frame, used.values), errors)
    }

    private fun namesOf(v: io.cwmobile.script.Value?): Set<String> = when (v) {
        is io.cwmobile.script.Scalar -> setOf(v.text)
        is Block -> v.items().toSet()
        else -> emptySet()
    }

    private fun resourcesOf(frame: String, mods: Collection<ModuleDef>): Map<String, Int> {
        val out = LinkedHashMap<String, Int>()
        for (b in catalog.chainOf(frame)) b.block("resources")?.keyed()?.forEach { n -> n.scalar?.asInt()?.let { out[n.key!!] = it } }
        return out
    }

    /** Stats for [mission] (null = no mission): the formula in the class comment. */
    private fun stat(hull: Map<String, Double>, mods: Collection<ModuleDef>, mission: String?): Map<String, Double> {
        val add = HashMap<String, Double>(); val mul = HashMap<String, Double>()
        val avgSum = HashMap<String, Double>(); val avgN = HashMap<String, Int>()
        // single naval armament category: only the category with the greatest naval_strike_attack counts for the naval missions
        var navCat: String? = null
        if (mission == "naval_bomber" || mission == "port_strike") {
            val perCat = HashMap<String, Double>()
            for (m in mods) {
                val v = m.missionStats.filter { mission in it.limit }.sumOf { it.add["naval_strike_attack"] ?: 0.0 } + (m.add["naval_strike_attack"] ?: 0.0)
                if (v > 0.0 && m.category != null) perCat.merge(m.category, v) { a, b -> Math.max(a, b) }
            }
            navCat = perCat.maxByOrNull { it.value }?.key
        }
        fun navStat(k: String) = k == "naval_strike_attack" || k == "naval_strike_targetting"
        for (m in mods) {
            val skipNav = navCat != null && m.category != navCat
            for ((k, v) in m.add) add.merge(k, v, Double::plus)
            for ((k, v) in m.mult) mul.merge(k, v, Double::plus)
            for ((k, v) in m.avg) { avgSum.merge(k, v, Double::plus); avgN.merge(k, 1, Int::plus) }
            if (mission != null) for (ms in m.missionStats) {
                if (mission !in ms.limit) continue
                for ((k, v) in ms.add) if (!(skipNav && navStat(k))) add.merge(k, v, Double::plus)
                for ((k, v) in ms.mult) mul.merge(k, v, Double::plus)
                for ((k, v) in ms.avg) if (!(skipNav && navStat(k))) { avgSum.merge(k, v, Double::plus); avgN.merge(k, 1, Int::plus) }
            }
        }
        for ((k, s) in avgSum) add.merge(k, s / avgN[k]!!, Double::plus)
        val out = LinkedHashMap<String, Double>(hull)
        for (k in add.keys + mul.keys) out[k] = ((hull[k] ?: 0.0) + (add[k] ?: 0.0)) * (1.0 + (mul[k] ?: 0.0))
        val thrust = out["thrust"] ?: 0.0; val weight = out["weight"] ?: 0.0
        if (thrust > weight) out["air_agility"] = (out["air_agility"] ?: 0.0) + thrustAgility * (thrust - weight)
        out["air_agility"]?.let { if (it < 0.0) out["air_agility"] = 0.0 }
        return out
    }

    /** Role (see [AirRole]) from the types a design has. */
    fun roleOf(frame: String, types: Set<String>): AirRole = when {
        "strategic_bomber" in types -> AirRole.STRATEGIC
        "tactical_bomber" in types -> AirRole.TACTICAL
        "naval_bomber" in types || "maritime_patrol_plane" in types -> AirRole.NAVAL
        "cas" in types -> AirRole.CAS
        "fighter" in types || "heavy_fighter" in types || "interceptor" in types -> AirRole.FIGHTER
        "scout_plane" in types -> AirRole.RECON
        else -> AirRole.OTHER
    }

    /** Why [fit] is not a legal design of [af] (slot categories, required slots, count limits, unknown modules). */
    fun validate(af: AirframeDef, fit: Map<String, String>, errors: MutableList<String>) {
        val counts = HashMap<String, Int>(); val catCounts = HashMap<String, Int>()
        for (slot in af.slots) {
            val mid = fit[slot.name] ?: af.defaults[slot.name] ?: "empty"
            if (mid == "empty" || mid.isEmpty()) { if (slot.required) errors.add("${slot.name} needs a module"); continue }
            val m = modules[mid]
            if (m == null) { errors.add("unknown module $mid"); continue }
            if (m.category !in slot.categories) errors.add("$mid does not fit ${slot.name}")
            counts.merge(mid, 1, Int::plus); m.category?.let { catCounts.merge(it, 1, Int::plus) }
        }
        for (l in af.limits) {
            val n = if (l.module != null) counts[l.module] ?: 0 else catCounts[l.category ?: ""] ?: 0
            if (n > l.max) errors.add("at most ${l.max} of ${l.module ?: l.category}")
        }
    }

    /** Is [fit] fine and fully unlocked by [researched]? Returns an error text or null. */
    fun check(frame: String, fit: Map<String, String>, researched: Set<String>?): String? {
        val af = airframes[frame] ?: return "unknown airframe"
        val errs = ArrayList<String>()
        validate(af, fit, errs)
        errs.firstOrNull()?.let { return it }
        if (researched != null) for (mid in fit.values) if (mid != "empty" && mid.isNotEmpty() && !moduleUnlocked(mid, researched)) return "$mid is not researched"
        if (researched != null && !airframeUnlocked(frame, researched)) return "airframe not researched"
        return null
    }

    companion object {
        /** Game mission tokens in `allow_mission_type` / `mission_type_stats` limits. */
        val MISSIONS = listOf(
            "air_superiority", "interception", "cas", "attack_logistics", "strategic_bomber", "naval_bomber", "port_strike", "recon", "paradrop",
            "air_supply", "naval_patrol", "training", "naval_kamikaze", "naval_mines_planting", "naval_mines_sweeping",
        )

        fun primaryMission(role: AirRole): String = when (role) {
            AirRole.FIGHTER -> "air_superiority"
            AirRole.CAS -> "cas"
            AirRole.TACTICAL -> "cas"
            AirRole.NAVAL -> "naval_bomber"
            AirRole.STRATEGIC -> "strategic_bomber"
            AirRole.RECON -> "recon"
            AirRole.OTHER -> "paradrop"
        }

        fun load(root: io.cwmobile.data.DataRoot, techs: Map<String, io.cwmobile.data.TechDef>, catalog: EquipmentCatalog = EquipmentCatalog.load(root), defines: io.cwmobile.navalair.NavalAirDefines = io.cwmobile.navalair.NavalAirDefines.load(root)): PlaneDefs {
            val et = HashMap<String, MutableList<String>>(); val mt = HashMap<String, MutableList<String>>()
            for (t in techs.values) {
                for (e in t.equipments) et.getOrPut(e) { ArrayList() }.add(t.id)
                for (m in t.enableModules) mt.getOrPut(m) { ArrayList() }.add(t.id)
            }
            return PlaneDefs(catalog, et, mt, defines.d("NAir", "THRUST_WEIGHT_AGILITY_FACTOR", 0.5))
        }
    }
}
