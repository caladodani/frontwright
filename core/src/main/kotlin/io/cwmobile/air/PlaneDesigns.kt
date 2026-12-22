package io.cwmobile.air

import com.badlogic.gdx.utils.Json
import com.badlogic.gdx.utils.JsonReader
import com.badlogic.gdx.utils.JsonWriter
import io.cwmobile.data.CountryHistory
import io.cwmobile.data.DataRoot
import io.cwmobile.data.EquipmentDef
import io.cwmobile.data.GameDate
import io.cwmobile.navalair.AirRole
import io.cwmobile.script.Block

/**
 * One aircraft design of a country: an airframe with a module in each slot, under a name. Its [id] is the equipment id production lines and the
 * stockpile use (`pd:<TAG>:<airframe>:<name>`), so planes of different designs are different equipment, like the PC's variants.
 */
class PlaneDesign(
    val id: String, val owner: String, val name: String, val airframe: String, val modules: Map<String, String>,
    /** From the country's history (`create_equipment_variant`) rather than made in the designer. */
    val premade: Boolean, val icon: String? = null,
    /** Date the history gives it to the country (the dated block); designs made in the game have day 0. */
    val availableFrom: GameDate? = null,
    val obsoleteAtStart: Boolean = false,
) {
    var obsolete: Boolean = obsoleteAtStart
}

/**
 * The aircraft designs of all countries (premade ones are read from `history/countries` on demand, new ones come from the designer or the AI).
 * Premade designs appear on the date of their history block (checked against [today]); designs made in the game are kept for the save.
 *
 * Rules, from the data and SIMPLIFIED where noted:
 *  - a design needs the airframe's technology and each module's technology (`enable_equipment_modules`) researched by its country ([researchedOf]);
 *  - the slot, category and count limits of the airframe are enforced ([PlaneDefs.validate]); the PC's military industrial organisation / design
 *    team, experience cost and the name-collision rules are not modelled;
 *  - the production cost and resources of a design are its `build_cost_ic` and the airframe's `resources` (the PC adds module resources);
 *  - the AI designs with [autoDesign], a greedy slot fill scored by the role's key stats (this engine's heuristic, not the PC AI).
 */
class PlaneDesigns(val defs: PlaneDefs, private val root: DataRoot) {
    private val created = LinkedHashMap<String, PlaneDesign>()
    private val premade = java.util.concurrent.ConcurrentHashMap<String, List<PlaneDesign>>()
    private val byId = java.util.concurrent.ConcurrentHashMap<String, PlaneDesign>()
    private val idx by lazy { CountryHistory.index(root) }
    var today: () -> GameDate = { GameDate.START_1936 }
    var researchedOf: (String) -> Set<String> = { emptySet() }
    /** Bumped when a design is made, removed or marked obsolete (panels refresh). */
    var version = 0
        private set

    fun idFor(owner: String, airframe: String, name: String) = "pd:$owner:$airframe:${name.replace(':', '-')}"

    private fun collect(b: Block, owner: String, date: GameDate?, out: MutableList<PlaneDesign>) {
        for (n in b.entries) {
            val k = n.key ?: continue
            val bl = n.block ?: continue
            if (k == "create_equipment_variant") {
                val name = bl.string("name") ?: continue
                val type = bl.string("type") ?: continue
                if (!defs.isAirframe(type)) continue
                val mods = LinkedHashMap<String, String>()
                bl.block("modules")?.keyed()?.forEach { m -> m.scalar?.text?.let { mods[m.key!!] = it } }
                if (out.none { it.name == name && it.airframe == type }) {
                    out.add(PlaneDesign(idFor(owner, type, name), owner, name, type, mods, true, bl.string("icon"), date, bl.bool("obsolete") == true))
                }
            } else {
                val d = GameDate.parse(k)
                if (d != null) collect(bl, owner, d, out)
                else if (k == "if" || k == "else" || k == "else_if") collect(bl, owner, date, out)
            }
        }
    }

    /** Read the premade designs of [tags] (off the render thread: every country parses its history file the first time its designs are asked for). */
    fun preload(tags: Collection<String>) { for (t in tags) try { premadeOf(t) } catch (_: Throwable) { } }

    private fun premadeOf(owner: String): List<PlaneDesign> = premade.getOrPut(owner) {
        val f = idx[owner] ?: return@getOrPut emptyList()
        val text = try { f.readText(Charsets.UTF_8) } catch (_: Exception) { return@getOrPut emptyList() }
        if (!text.contains("create_equipment_variant")) return@getOrPut emptyList()
        val out = ArrayList<PlaneDesign>()
        try { collect(root.parse(f).root, owner, null, out) } catch (_: Throwable) { }
        for (d in out) byId[d.id] = d
        out
    }

    /** All designs of [owner] that exist today: premade ones whose date has come, then the ones made in the game. */
    fun of(owner: String): List<PlaneDesign> {
        val now = today()
        val out = ArrayList<PlaneDesign>()
        for (d in premadeOf(owner)) if (d.availableFrom == null || d.availableFrom <= now) out.add(d)
        for (d in created.values) if (d.owner == owner) out.add(d)
        return out
    }

    /** Design by equipment id (premade designs of its owner are read on first use). */
    fun get(id: String): PlaneDesign? {
        created[id]?.let { return it }
        byId[id]?.let { return it }
        if (!id.startsWith("pd:")) return null
        val owner = id.split(':').getOrNull(1) ?: return null
        premadeOf(owner)
        return byId[id]
    }

    private class Memo(val key: Int, val stats: PlaneStatSet) { var def: EquipmentDef? = null }
    private val memo = java.util.IdentityHashMap<PlaneDesign, Memo>()
    private fun memoOf(d: PlaneDesign): Memo = synchronized(memo) {
        val key = d.airframe.hashCode() * 31 + d.modules.hashCode()
        val m = memo[d]
        if (m != null && m.key == key) m else Memo(key, defs.compute(d.airframe, fitWithDefaults(d.airframe, d.modules))).also { memo[d] = it }
    }

    /** Computed once per design and module set (production and the stockpile ask for it for every division every hour). */
    fun statsOf(d: PlaneDesign): PlaneStatSet = memoOf(d).stats

    /** [modules] with the airframe's default modules for the slots it does not name. */
    fun fitWithDefaults(airframe: String, modules: Map<String, String>): Map<String, String> {
        val af = defs.airframe(airframe) ?: return modules
        val m = LinkedHashMap<String, String>()
        for (s in af.slots) m[s.name] = modules[s.name] ?: af.defaults[s.name] ?: "empty"
        return m
    }

    /** True when the design can be built by its owner today: its airframe is researched. */
    fun buildable(d: PlaneDesign): Boolean = !d.obsolete && defs.airframeUnlocked(d.airframe, researchedOf(d.owner))

    /** The designs of [owner] it may produce. Designs of the history are offered once their airframe is researched. */
    fun buildableOf(owner: String): List<PlaneDesign> = of(owner).filter { buildable(it) }

    /** The `EquipmentDef` production and the stockpile use for [d]. */
    fun equipmentDef(d: PlaneDesign): EquipmentDef {
        val m = memoOf(d)
        m.def?.let { return it }
        val st = m.stats
        val af = defs.airframe(d.airframe)
        return EquipmentDef(
            d.id, af?.archetype ?: d.airframe, null, af?.year ?: 1936, st.cost.coerceAtLeast(1.0), st.resources, false, true,
            st.types.firstOrNull(), "interface_category_air",
        ).also { m.def = it }
    }

    fun equipmentDef(id: String): EquipmentDef? = get(id)?.let { equipmentDef(it) }

    // ------------------------------------------------------------------ making designs

    class Made(val design: PlaneDesign?, val error: String?)

    /** Make a new design for [owner]. [modules] names a module (or `empty`) per slot. Returns the design or an error text. */
    fun create(owner: String, name: String, airframe: String, modules: Map<String, String>): Made {
        val nm = name.trim()
        if (nm.isEmpty()) return Made(null, "Give the design a name")
        val fit = fitWithDefaults(airframe, modules)
        defs.check(airframe, fit, researchedOf(owner))?.let { return Made(null, it) }
        val id = idFor(owner, airframe, nm)
        if (get(id) != null) return Made(null, "A design with that name exists")
        val d = PlaneDesign(id, owner, nm, airframe, fit.filterValues { it != "empty" }, false)
        created[id] = d
        byId[id] = d
        version++
        return Made(d, null)
    }

    fun remove(id: String): Boolean {
        val d = created.remove(id) ?: return false
        byId.remove(id)
        version++
        return d != null
    }

    fun setObsolete(id: String, on: Boolean) { get(id)?.let { it.obsolete = on; version++ } }

    /** Names the designer proposes: "Fighter 1", "Fighter 2"... */
    fun freeName(owner: String, base: String): String {
        var i = 1
        while (true) { val n = "$base $i"; if (of(owner).none { it.name == n }) return n; i++ }
    }

    // ------------------------------------------------------------------ AI design

    /**
     * Fills the slots of [airframe] greedily with the modules [owner] has researched, scoring the stats of the mission [role] flies: fighters want
     * attack, agility and speed; bombers bombing or strike numbers, defence and range; scouts the recon camera and range. SIMPLIFIED heuristic.
     */
    fun autoDesign(owner: String, airframe: String, role: AirRole): Map<String, String> {
        val af = defs.airframe(airframe) ?: return emptyMap()
        val res = researchedOf(owner)
        // the result only depends on which modules the technologies unlock: countries with the same modules share it
        val key = airframe + "|" + role + "|" + af.slots.joinToString(";") { s -> defs.modulesFor(s).filter { defs.moduleUnlocked(it.id, res) }.joinToString(",") { it.id } }
        synchronized(autoCache) { autoCache[key]?.let { return it } }
        val out = autoDesignUncached(af, airframe, role, res)
        synchronized(autoCache) { autoCache[key] = out }
        return out
    }

    private val autoCache = HashMap<String, Map<String, String>>()

    private fun autoDesignUncached(af: AirframeDef, airframe: String, role: AirRole, res: Set<String>): Map<String, String> {
        val fit = LinkedHashMap<String, String>()
        for (s in af.slots) fit[s.name] = af.defaults[s.name] ?: "empty"
        fun score(m: Map<String, String>): Double = scoreOf(defs.compute(airframe, m), role)
        repeat(2) {
            for (slot in af.slots) {
                val cands = ArrayList<String>(); cands.add("empty")
                for (m in defs.modulesFor(slot)) if (defs.moduleUnlocked(m.id, res)) cands.add(m.id)
                var best = fit[slot.name] ?: "empty"; var bestScore = -1e18
                for (c in cands) {
                    if (c == "empty" && slot.required) continue
                    val t = LinkedHashMap(fit); t[slot.name] = c
                    val sc = score(t)
                    if (sc > bestScore + 1e-9) { bestScore = sc; best = c }
                }
                fit[slot.name] = best
            }
        }
        return fit.filterValues { it != "empty" }
    }

    /** How good a design is for [role] (heuristic used by the AI and the designer's Auto button): the key stats of the role's own mission. */
    fun scoreOf(set: PlaneStatSet, role: AirRole): Double {
        if (set.errors.isNotEmpty()) return -1e9
        val st = set.forMission(PlaneDefs.primaryMission(role).let { mt -> if (set.can(mt)) mt else set.allowed.firstOrNull { it != "training" } ?: mt })
        val a = st["air_attack"] ?: 0.0; val ag = st["air_agility"] ?: 0.0; val sp = st["maximum_speed"] ?: 0.0
        val df = st["air_defence"] ?: 0.0; val rg = st["air_range"] ?: 0.0
        val roleOk = if (set.role == role || role == AirRole.OTHER) 0.0 else -500.0
        val cost = set.base["build_cost_ic"] ?: 0.0
        return roleOk + when (role) {
            AirRole.FIGHTER -> a * 3.0 + ag * 0.8 + sp * 0.12 + df * 0.2 + rg * 0.01
            AirRole.CAS -> (st["air_ground_attack"] ?: 0.0) * 4.0 + ag * 0.3 + df * 0.3 + sp * 0.05 + rg * 0.01
            AirRole.TACTICAL -> (st["air_ground_attack"] ?: 0.0) * 3.0 + (st["air_bombing"] ?: 0.0) * 2.0 + df * 0.5 + rg * 0.03 + sp * 0.05
            AirRole.NAVAL -> (st["naval_strike_attack"] ?: 0.0) * 4.0 + (st["naval_strike_targetting"] ?: 0.0) * 1.5 + df * 0.3 + rg * 0.03
            AirRole.STRATEGIC -> (st["air_bombing"] ?: 0.0) * 4.0 + df * 0.6 + rg * 0.04 + sp * 0.05
            AirRole.RECON -> rg * 0.05 + sp * 0.1 + ag * 0.2 + (st["surface_detection"] ?: 0.0)
            AirRole.OTHER -> 0.0
        } - cost * 0.15
    }

    /** The best design of [owner] for [role] that it can build: highest score among the ones on its newest airframe generation. */
    fun bestFor(owner: String, role: AirRole, carrier: Boolean = false): PlaneDesign? {
        val list = buildableOf(owner).filter { statsOf(it).role == role && (defs.airframe(it.airframe)?.carrier == true) == carrier }
        if (list.isEmpty()) return null
        val newest = list.maxOf { defs.airframe(it.airframe)?.year ?: 0 }
        return list.filter { (defs.airframe(it.airframe)?.year ?: 0) == newest }.maxByOrNull { scoreOf(statsOf(it), role) }
    }

    /** The design that replaces a legacy plane equipment of the old files in a start production line (same role, newest airframe the country has). */
    fun forLegacy(owner: String, legacy: EquipmentDef, researched: Set<String>): PlaneDesign? {
        val role = when (legacy.type) {
            "fighter", "interceptor" -> AirRole.FIGHTER; "cas" -> AirRole.CAS; "tactical_bomber" -> AirRole.TACTICAL
            "strategic_bomber" -> AirRole.STRATEGIC; "naval_bomber" -> AirRole.NAVAL; else -> return null
        }
        val carrier = legacy.id.startsWith("cv_")
        val list = of(owner).filter { !it.obsolete && defs.airframeUnlocked(it.airframe, researched) && statsOf(it).role == role }
        val pick = list.filter { (defs.airframe(it.airframe)?.carrier == true) == carrier }.ifEmpty { list }
        if (pick.isEmpty()) return null
        val newest = pick.maxOf { defs.airframe(it.airframe)?.year ?: 0 }
        return pick.filter { (defs.airframe(it.airframe)?.year ?: 0) == newest }.maxByOrNull { scoreOf(statsOf(it), role) }
    }

    /** The newest researched airframe of the family `<archetype>` (for example `small_plane_airframe`), or null. */
    fun newestAirframe(owner: String, archetype: String): String? {
        val res = researchedOf(owner)
        return defs.airframes.values.filter { it.archetype == archetype && defs.airframeUnlocked(it.id, res) }.maxByOrNull { it.year }?.id
    }

    // ------------------------------------------------------------------ save

    fun toJson(): String {
        val sw = java.io.StringWriter()
        val j = Json(JsonWriter.OutputType.json)
        j.setWriter(sw)
        j.writeObjectStart()
        j.writeArrayStart("designs")
        for (d in created.values) {
            j.writeObjectStart()
            j.writeValue("id", d.id); j.writeValue("owner", d.owner); j.writeValue("name", d.name); j.writeValue("frame", d.airframe); j.writeValue("obs", d.obsolete)
            j.writeObjectStart("mods"); for ((k, v) in d.modules) j.writeValue(k, v); j.writeObjectEnd()
            j.writeObjectEnd()
        }
        j.writeArrayEnd()
        j.writeArrayStart("obsolete")
        for (o in premade.values.flatten()) if (o.obsolete != o.obsoleteAtStart) j.writeValue(o.id)
        j.writeArrayEnd()
        j.writeObjectEnd()
        return sw.toString()
    }

    fun restore(text: String?) {
        created.clear()
        byId.clear()
        for (list in premade.values) for (d in list) { d.obsolete = d.obsoleteAtStart; byId[d.id] = d }
        if (text.isNullOrEmpty()) { version++; return }
        val r = try { JsonReader().parse(text) } catch (_: Exception) { null }
        if (r == null || !r.isObject) { version++; return }
        r.get("designs")?.forEach { o ->
            val mods = LinkedHashMap<String, String>()
            o.get("mods")?.forEach { m -> mods[m.name] = m.asString() }
            val d = PlaneDesign(o.getString("id"), o.getString("owner"), o.getString("name"), o.getString("frame"), mods, false)
            d.obsolete = o.getBoolean("obs", false)
            if (defs.isAirframe(d.airframe)) { created[d.id] = d; byId[d.id] = d }
        }
        r.get("obsolete")?.forEach { v -> get(v.asString())?.obsolete = true }
        version++
    }
}
