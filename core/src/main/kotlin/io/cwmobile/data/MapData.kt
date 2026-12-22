package io.cwmobile.data

import io.cwmobile.script.Block
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/** Run [fn] over [items] on a small thread pool, preserving order. Used to cut load time on multi-core phones. */
internal fun <T, R> parallelMap(items: List<T>, threads: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 8), fn: (T) -> R): List<R> {
    if (threads <= 1 || items.size < 8) return items.map(fn)
    val pool = Executors.newFixedThreadPool(threads)
    try {
        return pool.invokeAll(items.map { item -> Callable { fn(item) } }).map { it.get() }
    } finally {
        pool.shutdown()
    }
}

/** One row of map/definition.csv. */
data class ProvinceDef(
    val id: Int,
    val r: Int,
    val g: Int,
    val b: Int,
    val type: String,
    val coastal: Boolean,
    val terrain: String,
    val continent: Int,
) {
    val isLand: Boolean = type == "land"
    val isSea: Boolean = type == "sea"
    val isLake: Boolean = type == "lake"
    val rgb: Int get() = (r shl 16) or (g shl 8) or b
}

object Provinces {
    /** map/definition.csv: `id;r;g;b;type;coastal;terrain;continent`. Index == province id. */
    fun load(root: DataRoot): List<ProvinceDef> {
        val f = root.file("map/definition.csv")
        if (!f.isFile) return emptyList()
        val out = ArrayList<ProvinceDef>(14000)
        f.useLines(Charsets.ISO_8859_1) { lines ->
            for (raw in lines) {
                val line = raw.trim().removePrefix("﻿")
                if (line.isEmpty() || line[0] == '#') continue
                val p = line.split(';')
                if (p.size < 8) continue
                val id = p[0].toIntOrNull() ?: continue
                out.add(
                    ProvinceDef(
                        id, p[1].toIntOrNull() ?: 0, p[2].toIntOrNull() ?: 0, p[3].toIntOrNull() ?: 0,
                        p[4], p[5] == "true", p[6], p[7].trim().toIntOrNull() ?: 0,
                    ),
                )
            }
        }
        return out
    }
}

data class StrategicRegion(val id: Int, val name: String?, val provinces: List<Int>)

object StrategicRegions {
    fun load(root: DataRoot): List<StrategicRegion> =
        root.listFiles("map/strategicregions", "txt").mapNotNull { f ->
            val b = root.parse(f).root.block("strategic_region") ?: return@mapNotNull null
            val id = b.int("id") ?: return@mapNotNull null
            StrategicRegion(id, b.string("name"), b.block("provinces")?.intItems() ?: emptyList())
        }
}

/** A state from history/states, with the base `history` block flattened and dated overrides retained. */
class StateDef(
    val id: Int,
    val name: String?,
    val provinces: List<Int>,
    val manpower: Int,
    val category: String?,
    val owner: String?,
    val controller: String?,
    val cores: List<String>,
    /** State-level buildings at the base date (infrastructure, arms_factory, ...). */
    val buildings: Map<String, Int>,
    /** province id -> victory points. */
    val victoryPoints: Map<Int, Int>,
    val resources: Map<String, Double>,
    val impassable: Boolean,
    val file: String,
    private val dated: List<Pair<GameDate, Block>>,
    /** Province-level buildings at the base date: province -> (bunker, coastal_bunker, naval_base... -> level). */
    val provinceBuildings: Map<Int, Map<String, Int>> = emptyMap(),
    /** `add_claim_by` of the base history block. */
    val claims: List<String> = emptyList(),
) {
    /** State of ownership/cores/buildings at [date], applying dated history blocks in order. */
    fun at(date: GameDate): StateSnapshot {
        var o = owner
        var c = controller
        val cs = LinkedHashSet(cores)
        val cl = LinkedHashSet(claims)
        val bs = LinkedHashMap(buildings)
        val vp = LinkedHashMap(victoryPoints)
        val pb = LinkedHashMap<Int, MutableMap<String, Int>>()
        for ((p, m) in provinceBuildings) pb[p] = LinkedHashMap(m)
        for ((d, b) in dated) {
            if (d > date) break
            b.string("owner")?.let { o = it }
            b.string("controller")?.let { c = it }
            b.strings("add_core_of").forEach { cs.add(it) }
            b.strings("remove_core_of").forEach { cs.remove(it) }
            b.strings("add_claim_by").forEach { cl.add(it) }
            b.strings("remove_claim_by").forEach { cl.remove(it) }
            b.block("buildings")?.let { readBuildings(it, bs); readProvinceBuildings(it, pb) }
            for (v in b.blocks("victory_points")) readVp(v, vp)
        }
        return StateSnapshot(o, c ?: o, cs.toList(), bs, vp, pb, cl.toList())
    }

    companion object {
        internal fun readBuildings(b: Block, into: MutableMap<String, Int>) {
            for (n in b.entries) {
                val k = n.key ?: continue
                val v = n.scalar?.asInt() ?: continue // province-level building blocks are skipped
                into[k] = v
            }
        }

        /** Province blocks inside a `buildings` block (`1234 = { bunker = 2 }`) into [into]: later values replace earlier ones. */
        internal fun readProvinceBuildings(b: Block, into: MutableMap<Int, MutableMap<String, Int>>) {
            for (n in b.entries) {
                val p = n.key?.toIntOrNull() ?: continue
                val pb = n.block ?: continue
                for (e in pb.entries) {
                    val k = e.key ?: continue
                    val v = e.scalar?.asInt() ?: continue
                    into.getOrPut(p) { LinkedHashMap() }[k] = v
                }
            }
        }

        internal fun readVp(b: Block, into: MutableMap<Int, Int>) {
            val v = b.items().mapNotNull { it.toIntOrNull() }
            if (v.size >= 2) into[v[0]] = v[1]
        }

        fun parse(file: File, root: DataRoot): StateDef? {
            val st = root.parse(file).root.block("state") ?: return null
            val id = st.int("id") ?: return null
            val h = st.block("history")
            val bs = LinkedHashMap<String, Int>()
            h?.block("buildings")?.let { readBuildings(it, bs) }
            val pbs = LinkedHashMap<Int, MutableMap<String, Int>>()
            h?.block("buildings")?.let { readProvinceBuildings(it, pbs) }
            val vp = LinkedHashMap<Int, Int>()
            h?.blocks("victory_points")?.forEach { readVp(it, vp) }
            val res = LinkedHashMap<String, Double>()
            st.block("resources")?.keyed()?.forEach { n -> n.scalar?.asDouble()?.let { res[n.key!!] = it } }
            return StateDef(
                id = id,
                name = st.string("name"),
                provinces = st.block("provinces")?.intItems() ?: emptyList(),
                manpower = st.int("manpower") ?: 0,
                category = st.string("state_category"),
                owner = h?.string("owner"),
                controller = h?.string("controller"),
                cores = h?.strings("add_core_of") ?: emptyList(),
                buildings = bs,
                victoryPoints = vp,
                resources = res,
                impassable = st.bool("impassable") ?: false,
                file = file.name,
                dated = h?.dated() ?: emptyList(),
                provinceBuildings = pbs,
                claims = h?.strings("add_claim_by") ?: emptyList(),
            )
        }
    }
}

class StateSnapshot(
    val owner: String?,
    val controller: String?,
    val cores: List<String>,
    val buildings: Map<String, Int>,
    val victoryPoints: Map<Int, Int>,
    /** Province-level buildings (bunker = land fort level, coastal_bunker, naval_base). */
    val provinceBuildings: Map<Int, Map<String, Int>> = emptyMap(),
    val claims: List<String> = emptyList(),
)

object States {
    fun load(root: DataRoot): Map<Int, StateDef> {
        val files = root.listFiles("history/states", "txt")
        val list = parallelMap(files) { StateDef.parse(it, root) }
        val out = LinkedHashMap<Int, StateDef>()
        for (s in list) if (s != null) out[s.id] = s
        return out
    }
}
