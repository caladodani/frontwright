package io.cwmobile.navalair

import io.cwmobile.data.CountryHistory
import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameDate
import io.cwmobile.script.Block

/**
 * Ship and aircraft stats from the user's own `common/units/equipment` files, resolved at runtime.
 *
 * Resolution (SIMPLIFIED, not the PC's full equipment pipeline):
 *  - hull / airframe values come from the archetype block, then the `parent` chain, then the equipment's own numbers (as for land equipment);
 *  - the modules of a `create_equipment_variant` in the owner's `history/countries` file (found by `version_name`) are added:
 *    `final = (hull + sum(add_stats)) * (1 + sum(multiply_stats))`, `add_average_stats` are averaged over the modules that give them;
 *  - a ship or plane whose variant is not found gets the hull's `default_modules`;
 *  - no technology, upgrades (the upgrades folder), experience, doctrines or equipment conversion are applied.
 */
class ModuleDef(
    val id: String, val category: String?, val add: Map<String, Double>, val mult: Map<String, Double>, val avg: Map<String, Double>,
    /** Plane modules: `add_equipment_type` (the roles a plane with this module gets), `allow_mission_type` and the per-mission stat sets (see io.cwmobile.air). */
    val addTypes: Set<String> = emptySet(), val allowMissions: Set<String> = emptySet(), val missionStats: List<MissionStatSet> = emptyList(),
    val parent: String? = null, val abbreviation: String? = null, val guiCategory: String? = null,
    /** `forbid_equipment_type_exact_match_for_category`: module category -> plane type; a plane of exactly that type cannot carry modules of the category. */
    val forbidExact: Map<String, String> = emptyMap(),
)

/** `mission_type_stats` of a module: the stats it adds only to planes flying one of the [limit] missions. */
class MissionStatSet(val limit: Set<String>, val add: Map<String, Double>, val mult: Map<String, Double>, val avg: Map<String, Double>)

/** One `module_slots` entry of an airframe or hull: the module categories it accepts and whether it must be filled. */
class ModuleSlot(val name: String, val required: Boolean, val categories: Set<String>)

/** `module_count_limit`: at most [max] modules of id [module] / category [category] on one design. */
class ModuleCountLimit(val module: String?, val category: String?, val max: Int)

class Variant(val name: String, val type: String, val modules: Map<String, String>)

class EquipmentCatalog private constructor(
    private val blocks: Map<String, Block>,
    val modules: Map<String, ModuleDef>,
    /** `duplicate_archetypes` variants (small_plane_cas_airframe_1 ...) borrow the numbers of the equipment they duplicate (small_plane_airframe_1). */
    private val alias: Map<String, String> = emptyMap(),
    private val typeOverride: Map<String, String> = emptyMap(),
    /** Ids of the modules defined in the plane module files (the module files of tanks and ships share the catalog). */
    val planeModules: Set<String> = emptySet(),
) {
    private val statCache = HashMap<String, Map<String, Double>>()
    private val textCache = HashMap<String, Map<String, String>>()

    fun has(id: String) = id in blocks || id in alias

    /** Ids of all equipment blocks (archetypes, variants and the aliases of duplicated archetypes). */
    fun ids(): Set<String> = blocks.keys + alias.keys

    /** Own block of [id] (after the alias of a duplicated archetype), or null. */
    fun blockOf(id: String): Block? = blocks[real(id)]

    /** The archetype of [id] (own `archetype` key along the chain); an id without one is its own. */
    fun archetypeOf(id: String): String {
        if (id in alias && id !in blocks) return id.replace(Regex("_[0-9]+$"), "")
        return blocks[id]?.string("archetype") ?: id
    }


    /** Resolved block chain of [id], base first (archetype, parents, own block). */
    fun chainOf(id: String): List<Block> { val ch = ArrayList<Block>(); chain(real(id), ch); return ch }

    /** `module_slots` of [id]: the nearest block along the chain that lists them (`module_slots = inherit` takes the next one up). */
    fun slots(id: String): List<ModuleSlot> {
        for (b in chainOf(id).asReversed()) {
            val ms = b.block("module_slots") ?: continue
            return ms.keyed().mapNotNull { n ->
                val sb = n.block ?: return@mapNotNull null
                ModuleSlot(n.key!!, sb.bool("required") == true, sb.block("allowed_module_categories")?.items()?.toSet() ?: emptySet())
            }
        }
        return emptyList()
    }

    /** `module_count_limit` blocks of [id] (the nearest chain block that has any). */
    fun countLimits(id: String): List<ModuleCountLimit> {
        for (b in chainOf(id).asReversed()) {
            val l = b.blocks("module_count_limit")
            if (l.isEmpty()) continue
            return l.mapNotNull { x ->
                val max = x.nodes("count").firstOrNull()?.let { n -> n.scalar?.asInt()?.let { v -> if (n.op == io.cwmobile.script.Op.LT) v - 1 else v } } ?: return@mapNotNull null
                ModuleCountLimit(x.string("module"), x.string("category"), max)
            }
        }
        return emptyList()
    }

    private fun real(id: String): String = alias[id] ?: id

    private fun chain(id: String, out: MutableList<Block>, depth: Int = 0) {
        val b = blocks[id] ?: return
        if (depth > 8) return
        b.string("archetype")?.takeIf { it != id }?.let { chain(it, out, depth + 1) }
        b.string("parent")?.takeIf { it != id }?.let { chain(it, out, depth + 1) }
        out.add(b)
    }

    /** Numeric top-level values of [id] with archetype and parent values resolved (own values win). */
    fun hullStats(id: String): Map<String, Double> = statCache.getOrPut(id) {
        val ch = ArrayList<Block>(); chain(real(id), ch)
        val m = LinkedHashMap<String, Double>()
        for (b in ch) for (n in b.entries) { val k = n.key ?: continue; n.scalar?.asDouble()?.let { m[k] = it } }
        m
    }

    /** Text values (type, alias, interface_category...) with the same inheritance. */
    fun hullText(id: String): Map<String, String> = textCache.getOrPut(id) {
        val ch = ArrayList<Block>(); chain(real(id), ch)
        val m = LinkedHashMap<String, String>()
        for (b in ch) for (n in b.entries) { val k = n.key ?: continue; val s = n.scalar ?: continue; if (s.asDouble() == null) m[k] = s.text }
        typeOverride[id]?.let { m["type"] = it }
        m
    }

    fun typeOf(id: String): String? = hullText(id)["type"]

    /** `default_modules` slot -> module along the archetype chain. */
    fun defaultModules(id: String): Map<String, String> {
        val ch = ArrayList<Block>(); chain(real(id), ch)
        val m = LinkedHashMap<String, String>()
        for (b in ch) b.block("default_modules")?.keyed()?.forEach { n -> n.scalar?.text?.let { m[n.key!!] = it } }
        return m
    }

    /** Final numeric stats for equipment [id] fitted with [moduleSet] (slot -> module id). */
    fun stats(id: String, moduleSet: Map<String, String>): Map<String, Double> {
        val base = hullStats(id)
        val add = HashMap<String, Double>(); val mul = HashMap<String, Double>()
        val avgSum = HashMap<String, Double>(); val avgN = HashMap<String, Int>()
        for ((_, mid) in moduleSet) {
            val md = modules[mid] ?: continue
            for ((k, v) in md.add) add.merge(k, v, Double::plus)
            for ((k, v) in md.mult) mul.merge(k, v, Double::plus)
            for ((k, v) in md.avg) { avgSum.merge(k, v, Double::plus); avgN.merge(k, 1, Int::plus) }
        }
        for ((k, s) in avgSum) add.merge(k, s / avgN[k]!!, Double::plus)
        val out = LinkedHashMap<String, Double>(base)
        for (k in add.keys + mul.keys) out[k] = ((base[k] ?: 0.0) + (add[k] ?: 0.0)) * (1.0 + (mul[k] ?: 0.0))
        return out
    }

    companion object {
        private fun numbers(b: Block?): Map<String, Double> {
            val m = LinkedHashMap<String, Double>()
            b?.keyed()?.forEach { n -> n.scalar?.asDouble()?.let { m[n.key!!] = it } }
            return m
        }

        /** A scalar or a `{ a b c }` list as a set of names. */
        private fun names(v: io.cwmobile.script.Value?): Set<String> = when (v) {
            is io.cwmobile.script.Scalar -> setOf(v.text)
            is Block -> v.items().toSet()
            else -> emptySet()
        }

        fun load(root: DataRoot): EquipmentCatalog {
            val blocks = LinkedHashMap<String, Block>()
            val files = root.listFiles("common/units/equipment", "txt")
            for (f in files) {
                val top = try { root.parse(f).root.block("equipments") } catch (_: Throwable) { null } ?: continue
                for (n in top.keyed()) n.block?.let { blocks[n.key!!] = it }
            }
            val mods = LinkedHashMap<String, ModuleDef>()
            val planeIds = HashSet<String>()
            for (f in root.listFiles("common/units/equipment/modules", "txt")) {
                val top = try { root.parse(f).root.block("equipment_modules") } catch (_: Throwable) { null } ?: continue
                for (n in top.keyed()) {
                    val b = n.block ?: continue
                    if (f.name.contains("plane")) planeIds.add(n.key!!)
                    val ms = b.blocks("mission_type_stats").map { m -> MissionStatSet(names(m.first("limit")), numbers(m.block("add_stats")), numbers(m.block("multiply_stats")), numbers(m.block("add_average_stats"))) }
                    mods[n.key!!] = ModuleDef(
                        n.key!!, b.string("category"), numbers(b.block("add_stats")), numbers(b.block("multiply_stats")), numbers(b.block("add_average_stats")),
                        names(b.first("add_equipment_type")), names(b.first("allow_mission_type")), ms, b.string("parent"), b.string("abbreviation"), b.string("gui_category"),
                        b.block("forbid_equipment_type_exact_match_for_category")?.keyed()?.mapNotNull { f -> f.scalar?.text?.let { v -> f.key!! to v } }?.toMap() ?: emptyMap(),
                    )
                }
            }
            val alias = HashMap<String, String>(); val tov = HashMap<String, String>()
            for (f in files) {
                val dup = try { root.parse(f).root.block("duplicate_archetypes") } catch (_: Throwable) { null } ?: continue
                for (n in dup.keyed()) {
                    val b = n.block ?: continue
                    val base = b.string("archetype") ?: continue
                    val type = b.string("type")
                    // every numbered variant of the duplicated archetype (small_plane_airframe_0 ... _5) has a twin (small_plane_cas_airframe_0 ... _5);
                    // the files only name some of them in variant_name, the PC duplicates all of them
                    val dup = n.key!!
                    if (type != null) tov[dup] = type
                    for (id in blocks.keys.toList()) {
                        if (!id.startsWith(base + "_")) continue
                        if (blocks[id]?.string("archetype") != base) continue
                        val k = dup + id.removePrefix(base)
                        if (k !in blocks) { alias[k] = id; if (type != null) tov[k] = type }
                    }
                    if (base in blocks && dup !in blocks) alias[dup] = base
                }
            }
            return EquipmentCatalog(blocks, mods, alias, tov, planeIds)
        }

        /** Test constructor. */
        fun of(blocks: Map<String, Block>, modules: Map<String, ModuleDef>, planeModules: Set<String> = emptySet()) = EquipmentCatalog(blocks, modules, emptyMap(), emptyMap(), planeModules)
    }
}

/** `create_equipment_variant` blocks of country histories, by owner and version name. Variants are looked up lazily per country. */
class VariantBook(private val root: DataRoot, private val date: GameDate) {
    private val byOwner = HashMap<String, Map<String, List<Variant>>>()
    private val idx by lazy { CountryHistory.index(root) }

    private fun collect(b: Block, out: MutableMap<String, MutableList<Variant>>) {
        for (n in b.entries) {
            val k = n.key ?: continue
            val bl = n.block ?: continue
            if (k == "create_equipment_variant") {
                val name = bl.string("name") ?: continue
                val type = bl.string("type") ?: continue
                val mods = LinkedHashMap<String, String>()
                bl.block("modules")?.keyed()?.forEach { m -> m.scalar?.text?.let { mods[m.key!!] = it } }
                val list = out.getOrPut(name) { ArrayList() }
                if (list.none { it.type == type }) list.add(Variant(name, type, mods))
            } else {
                val d = GameDate.parse(k)
                if (d != null && d > date) continue
                collect(bl, out)
            }
        }
    }

    fun of(owner: String): Map<String, List<Variant>> = byOwner.getOrPut(owner) {
        val f = idx[owner] ?: return@getOrPut emptyMap()
        val text = try { f.readText(Charsets.UTF_8) } catch (_: Exception) { return@getOrPut emptyMap() }
        if (!text.contains("create_equipment_variant")) return@getOrPut emptyMap()
        val out = LinkedHashMap<String, MutableList<Variant>>()
        try { collect(root.parse(f).root, out) } catch (_: Throwable) { }
        out
    }

    /** The variant called [name] of [owner] for equipment [type] (a name can exist twice: a legacy and a module based design). */
    fun find(owner: String, name: String?, type: String): Variant? = if (name == null) null else of(owner)[name]?.firstOrNull { it.type == type }
}

/** Resolves the stat map of one OOB ship or plane entry. */
class EquipmentResolver(val catalog: EquipmentCatalog, val variants: VariantBook, val planes: io.cwmobile.air.PlaneDefs? = null) {
    private val cache = HashMap<String, Map<String, Double>>()

    /** Stats for equipment [type] with the variant called [versionName] of [owner] (hull defaults when it is unknown). */
    fun stats(type: String, owner: String, versionName: String?): Map<String, Double> = cache.getOrPut("$type|$owner|$versionName") {
        val v = variants.find(owner, versionName, type)
        catalog.stats(type, v?.modules ?: catalog.defaultModules(type))
    }
}
