package io.cwmobile.data

import io.cwmobile.script.Block

/** One modifier of a technology or doctrine: [scope] is a sub-unit id or `category_*` name, or "" for a country-wide modifier. */
class TechMod(val scope: String, val key: String, val value: Double)

/** One technology from common/technologies. [x]/[y] are the folder grid position (y is the year axis in the game's UI). */
class TechDef(
    val id: String,
    val folder: String,
    val x: Int,
    val y: Int,
    val startYear: Int,
    val cost: Double,
    val leadsTo: List<String>,
    val dependencies: List<String>,
    val subTechs: List<String>,
    val categories: List<String>,
    val equipments: List<String>,
    val subunits: List<String>,
    val doctrine: Boolean,
    /** Buildings this technology unlocks (`enable_building`). */
    val enablesBuildings: List<String> = emptyList(),
    /** `enable_equipment_modules`: tank (and plane and ship) modules this technology unlocks. */
    val enableModules: List<String> = emptyList(),
    /** Unit stat modifiers of the technology: `category_x = { soft_attack = 0.05 }` / `infantry = { ... }` (scope = the key) and bare country modifiers (scope = ""). */
    val mods: List<TechMod> = emptyList(),
    /** The `ai_will_do` block of the technology (the weight the AI gives it), or null. */
    val aiWill: Block? = null,
    /** `ai_research_weights`: how much the AI research focuses (ai_focus_aggressive...) want this technology, by focus category (offensive, defensive, ...). */
    val aiResearchWeights: Map<String, Double> = emptyMap(),
) {
    /** Prerequisites through `path` (any one is enough); filled in after load. */
    var parents: List<String> = emptyList()
}

object Techs {
    fun load(root: DataRoot): Map<String, TechDef> {
        val out = LinkedHashMap<String, TechDef>()
        for (f in root.listFiles("common/technologies", "txt")) {
            val top = try { root.parse(f).root.block("technologies") } catch (_: Throwable) { null } ?: continue
            val consts = HashMap<String, Int>()
            for (n in top.keyed()) if (n.key!!.startsWith("@")) n.scalar?.asInt()?.let { consts[n.key!!] = it }
            fun num(sc: io.cwmobile.script.Scalar?): Int? = sc?.let { consts[it.text] ?: it.asInt() }
            for (n in top.keyed()) {
                if (n.key!!.startsWith("@")) continue
                val b = n.block ?: continue
                val id = n.key ?: continue
                val folder = b.block("folder") ?: continue
                val fname = folder.string("name") ?: continue
                val pos = folder.block("position")
                out[id] = TechDef(
                    id, fname, num(pos?.scalar("x")) ?: 0, num(pos?.scalar("y")) ?: 0, b.int("start_year") ?: 1936,
                    b.double("research_cost") ?: 1.0,
                    b.blocks("path").mapNotNull { it.string("leads_to_tech") },
                    b.block("dependencies")?.keyed()?.mapNotNull { if (it.value is io.cwmobile.script.Scalar) it.key else null } ?: emptyList(),
                    b.block("sub_technologies")?.items() ?: emptyList(),
                    b.block("categories")?.items() ?: emptyList(),
                    b.block("enable_equipments")?.items() ?: emptyList(),
                    b.block("enable_subunits")?.items() ?: emptyList(),
                    b.has("doctrine") && b.bool("doctrine") == true,
                    b.blocks("enable_building").mapNotNull { it.string("building") },
                    b.block("enable_equipment_modules")?.items() ?: emptyList(),
                    modsOf(b),
                    b.block("ai_will_do"),
                    b.block("ai_research_weights")?.keyed()?.mapNotNull { e -> e.scalar?.asDouble()?.let { e.key!! to it } }?.toMap() ?: emptyMap(),
                )
            }
        }
        val parents = HashMap<String, MutableList<String>>()
        for (t in out.values) for (c in t.leadsTo) parents.getOrPut(c) { ArrayList() }.add(t.id)
        for (t in out.values) t.parents = parents[t.id] ?: emptyList()
        return out
    }

    /** Keys of a technology block that are structure, not modifiers. */
    private val STRUCTURAL = setOf(
        "folder", "path", "categories", "allow", "ai_will_do", "dependencies", "enable_equipments", "enable_subunits", "enable_equipment_modules",
        "enable_building", "on_research_complete", "on_research_complete_limit", "xor", "sub_technologies", "allow_branch", "show_effect_as_desc",
        "special_project_specialization", "force_use_small_tech_layout", "show_equipment_icon", "is_special_project_tech", "doctrine", "research_cost",
        "start_year", "sub_tech_index", "enable_tactic", "enable_operation", "cost_by_level", "ai_research_weights", "tech_tree_hide",
    )

    /** Keys of a doctrine block that are structure, not modifiers. */
    val DOCTRINE_STRUCTURAL = STRUCTURAL + setOf(
        "track", "name", "description", "icon", "folder", "available", "visible", "xp_cost", "xp_type", "tracks", "milestones", "rewards", "reward_gfx",
        "mastery", "allow_in_multiple_tracks", "effect", "max_track_rows", "max_track_columns", "icon_frame", "background", "category",
    )

    /** The unit and country modifiers a technology / doctrine reward block carries (see [TechMod]); [skip] lists the structural keys. */
    fun modsOf(b: Block, skip: Set<String> = STRUCTURAL): List<TechMod> {
        val out = ArrayList<TechMod>()
        for (n in b.keyed()) {
            val k = n.key!!
            if (k in skip) continue
            val blk = n.block
            if (blk != null) {
                if (k == "modifiers") { for (m in blk.keyed()) m.scalar?.asDouble()?.let { out.add(TechMod("", m.key!!, it)) }; continue }
                for (m in blk.keyed()) m.scalar?.asDouble()?.let { out.add(TechMod(k, m.key!!, it)) }
            } else n.scalar?.asDouble()?.let { out.add(TechMod("", k, it)) }
        }
        return out
    }

    /**
     * Technologies a country starts with at [date]: `set_technology` at the top level and in dated blocks, including the `if`/`else` blocks whose
     * limit only tests DLC ownership (all DLCs are assumed owned, so the No Step Back tank chassis techs are chosen, not the legacy tank techs).
     * Other conditional blocks are ignored.
     */
    fun researched(start: CountryStart, date: GameDate): Set<String> {
        val out = HashSet<String>()
        fun add(b: Block) {
            b.block("set_technology")?.keyed()?.forEach { n -> if (n.scalar?.asInt() == 1) out.add(n.key!!) }
            for (n in b.entries) {
                if (!n.key.equals("if", true)) continue
                val ib = n.block ?: continue
                if (io.cwmobile.military.OobLoader.limitHolds(ib.block("limit")) { true }) {
                    add(Block(ib.entries.filter { !it.key.equals("else", true) && !it.key.equals("else_if", true) && it.key != "limit" }))
                } else ib.entries.firstOrNull { it.key.equals("else", true) }?.block?.let { add(it) }
            }
        }
        add(start.raw)
        for ((d, b) in start.raw.dated()) { if (d > date) break; add(b) }
        return out
    }
}
