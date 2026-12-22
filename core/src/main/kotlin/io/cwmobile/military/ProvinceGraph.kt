package io.cwmobile.military

import io.cwmobile.data.DataRoot
import io.cwmobile.data.ProvinceDef
import io.cwmobile.map.ProvinceMap
import io.cwmobile.map.ProvinceMapCache
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.PriorityQueue

/** Pixel position on the map, top-down image coordinates (same space as MapView world units). */
class MapPoint(val x: Float, val y: Float, val rotation: Float = 0f)

/**
 * Per-province stack positions from map/unitstacks.txt (`province;slot;x;height;y;rotation;offset`, y measured from
 * the BOTTOM of the map, hence the flip). What the slots are is inferred from the data, not documented by the file:
 *  - slots 0..8: the 1st..9th unit standing in the province (slot 0 sits at the province's chosen centre),
 *  - slots 9 and 10: two points left and right of slot 0 (the attacker/defender arrow ends in combat),
 *  - 11..18: extra stack spots (present on sea provinces and most land ones), 19/20 land only, 21+ duplicate 0..8 and 11..18.
 * Only slots 0..10 are kept; the engine uses 0..8 for a stack and falls back to the pixel centroid.
 */
class UnitStackPositions private constructor(internal val data: FloatArray, private val provinces: Int, private val mapHeight: Int) {
    fun has(province: Int): Boolean = province in 0 until provinces && !data[idx(province, 0)].isNaN()

    fun slot(province: Int, slot: Int): MapPoint? {
        if (province !in 0 until provinces || slot !in 0 until SLOTS) return null
        val i = idx(province, slot)
        if (data[i].isNaN()) return null
        return MapPoint(data[i], data[i + 1], data[i + 2])
    }

    private fun idx(p: Int, s: Int) = (p * SLOTS + s) * 3

    companion object {
        const val SLOTS = 11

        /**
         * [load] with an on-disk cache in [cacheDir] (null: none). The key is the data file's size and modification time plus
         * the province count and map height, so a changed or different data install rebuilds it.
         */
        fun loadCached(file: File, provinces: Int, mapHeight: Int, cacheDir: File?): UnitStackPositions {
            if (cacheDir == null || !file.isFile) return load(file, provinces, mapHeight)
            val key = file.length() * 31 + file.lastModified() * 17 + provinces * 7 + mapHeight
            val cf = File(cacheDir, "unitstacks_v1.bin")
            try {
                if (cf.isFile) DataInputStream(cf.inputStream().buffered(1 shl 16)).use { i ->
                    if (i.readInt() == 0x43575553 && i.readLong() == key && i.readInt() == provinces && i.readInt() == mapHeight) {
                        val d = FloatArray(provinces * SLOTS * 3)
                        val buf = java.nio.ByteBuffer.allocate(d.size * 4)
                        i.readFully(buf.array())
                        buf.asFloatBuffer().get(d)
                        return UnitStackPositions(d, provinces, mapHeight)
                    }
                }
            } catch (_: Exception) { /* rebuild */ }
            val r = load(file, provinces, mapHeight)
            try {
                cacheDir.mkdirs()
                val tmp = File(cacheDir, cf.name + ".tmp")
                DataOutputStream(tmp.outputStream().buffered(1 shl 16)).use { o ->
                    o.writeInt(0x43575553); o.writeLong(key); o.writeInt(provinces); o.writeInt(mapHeight)
                    val buf = java.nio.ByteBuffer.allocate(r.data.size * 4); buf.asFloatBuffer().put(r.data); o.write(buf.array())
                }
                if (cf.exists()) cf.delete()
                tmp.renameTo(cf)
            } catch (_: IOException) { /* best effort */ }
            return r
        }

        fun load(file: File, provinces: Int, mapHeight: Int): UnitStackPositions {
            val d = FloatArray(provinces * SLOTS * 3) { Float.NaN }
            if (file.isFile) file.useLines(Charsets.ISO_8859_1) { lines ->
                for (line in lines) {
                    // only slots 0..10 are kept; check the cheap fields first so the ~13 x provinces other rows cost almost nothing
                    val c1 = line.indexOf(';'); if (c1 < 1) continue
                    val c2 = line.indexOf(';', c1 + 1); if (c2 < 0) continue
                    val slot = line.substring(c1 + 1, c2).trim().toIntOrNull() ?: continue
                    if (slot !in 0 until SLOTS) continue
                    val p = line.split(';')
                    if (p.size < 6) continue
                    val id = p[0].trim().toIntOrNull() ?: continue
                    if (id !in 0 until provinces) continue
                    val x = p[2].toFloatOrNull() ?: continue
                    val yBottom = p[4].toFloatOrNull() ?: continue
                    val i = (id * SLOTS + slot) * 3
                    d[i] = x; d[i + 1] = mapHeight - yBottom; d[i + 2] = p[5].toFloatOrNull() ?: 0f
                }
            }
            return UnitStackPositions(d, provinces, mapHeight)
        }
    }
}

/** Border pixel counts between provinces plus per-province pixel centroids, derived once from provinces.bmp. */
class PixelAdjacency(
    val provinceCount: Int,
    /** Packed edges `(a shl 32) or b` with a < b, sorted. */
    val pairs: LongArray,
    val borderLength: IntArray,
    val pixelCount: IntArray,
    val centroidX: FloatArray,
    val centroidY: FloatArray,
) {
    companion object {
        private const val MAGIC = 0x43574A41 // "CWJA"
        private const val VERSION = 1

        /** 4-neighbour pixel adjacency (right and down). The map does not wrap, so edges of the image are not joined. */
        fun compute(map: ProvinceMap, provinceCount: Int): PixelAdjacency {
            val w = map.width; val h = map.height; val ids = map.ids
            val sx = DoubleArray(provinceCount); val sy = DoubleArray(provinceCount); val cnt = IntArray(provinceCount)
            var buf = LongArray(1 shl 20); var n = 0
            fun add(a: Int, b: Int) {
                if (n == buf.size) buf = buf.copyOf(n * 2)
                buf[n++] = if (a < b) (a.toLong() shl 32) or b.toLong() else (b.toLong() shl 32) or a.toLong()
            }
            for (y in 0 until h) {
                val row = y * w
                var lastPair = -1L
                for (x in 0 until w) {
                    val a = ids[row + x].toInt() and 0xFFFF
                    if (a < provinceCount) { cnt[a]++; sx[a] += x + 0.5; sy[a] += y + 0.5 }
                    if (a == 0) continue
                    if (x + 1 < w) {
                        val b = ids[row + x + 1].toInt() and 0xFFFF
                        if (b != a && b != 0) add(a, b)
                    }
                    if (y + 1 < h) {
                        val b = ids[row + w + x].toInt() and 0xFFFF
                        if (b != a && b != 0) add(a, b)
                    }
                }
            }
            val sorted = buf.copyOf(n); sorted.sort()
            val pairs = LongArray(n); val len = IntArray(n); var m = 0
            var i = 0
            while (i < n) {
                var j = i
                while (j < n && sorted[j] == sorted[i]) j++
                pairs[m] = sorted[i]; len[m] = j - i; m++; i = j
            }
            return PixelAdjacency(
                provinceCount, pairs.copyOf(m), len.copyOf(m), cnt,
                FloatArray(provinceCount) { if (cnt[it] > 0) (sx[it] / cnt[it]).toFloat() else 0f },
                FloatArray(provinceCount) { if (cnt[it] > 0) (sy[it] / cnt[it]).toFloat() else 0f },
            )
        }

        fun cacheFile(dir: File) = File(dir, "province_adjacency_v$VERSION.bin")

        fun write(file: File, key: Long, a: PixelAdjacency) {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            DataOutputStream(tmp.outputStream().buffered(1 shl 16)).use { o ->
                o.writeInt(MAGIC); o.writeInt(VERSION); o.writeLong(key)
                o.writeInt(a.provinceCount); o.writeInt(a.pairs.size)
                for (i in a.pairs.indices) { o.writeLong(a.pairs[i]); o.writeInt(a.borderLength[i]) }
                for (i in 0 until a.provinceCount) { o.writeInt(a.pixelCount[i]); o.writeFloat(a.centroidX[i]); o.writeFloat(a.centroidY[i]) }
            }
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) throw IOException("Cannot move cache into place: $file")
        }

        fun read(file: File, key: Long): PixelAdjacency? {
            if (!file.isFile) return null
            return try {
                DataInputStream(file.inputStream().buffered(1 shl 16)).use { i ->
                    if (i.readInt() != MAGIC || i.readInt() != VERSION || i.readLong() != key) return null
                    val pc = i.readInt(); val e = i.readInt()
                    val pairs = LongArray(e); val len = IntArray(e)
                    for (k in 0 until e) { pairs[k] = i.readLong(); len[k] = i.readInt() }
                    val cnt = IntArray(pc); val cx = FloatArray(pc); val cy = FloatArray(pc)
                    for (k in 0 until pc) { cnt[k] = i.readInt(); cx[k] = i.readFloat(); cy[k] = i.readFloat() }
                    PixelAdjacency(pc, pairs, len, cnt, cx, cy)
                }
            } catch (e: Exception) {
                null
            }
        }

        /** Cached on disk next to the province index cache (same invalidation key). [cacheDir] null disables caching. */
        fun loadOrCompute(root: DataRoot, map: ProvinceMap, provinceCount: Int, cacheDir: File?): PixelAdjacency {
            val key = ProvinceMapCache.key(root.file("map/provinces.bmp"), root.file("map/definition.csv")) * 31 + provinceCount
            if (cacheDir != null) read(cacheFile(cacheDir), key)?.let { return it }
            val a = compute(map, provinceCount)
            if (cacheDir != null) try { write(cacheFile(cacheDir), key, a) } catch (_: IOException) { /* best effort */ }
            return a
        }
    }
}

enum class EdgeKind {
    /** Two land provinces whose pixels touch. */
    LAND,
    /** Land to land across water listed in adjacencies.csv as type `sea` (a strait, e.g. between islands). */
    STRAIT,
    /** Land province touching a sea/lake province. */
    COAST,
    /** Water province touching water province. */
    SEA,
    /** Water to water through a land province (adjacencies.csv `sea` row between two sea provinces: Suez, Kiel, Panama). */
    CANAL,
}

class ProvinceEdge(val to: Int, val kind: EdgeKind, val borderPixels: Int, val through: Int = -1)

/** One data row of map/adjacencies.csv. */
class AdjacencyRow(val from: Int, val to: Int, val type: String, val through: Int, val rule: String?, val comment: String?)

/**
 * Province graph for the military simulation.
 *
 * Land adjacency is derived from provinces.bmp pixel neighbours (4-neighbourhood, no wrap), then adjusted by
 * map/adjacencies.csv: `impassable` rows cut the pixel edge between the two provinces, `sea` rows add a [EdgeKind.STRAIT]
 * (land-land) or [EdgeKind.CANAL] (water-water) edge. Adjacency rules (Suez/Kiel/Panama contested/enemy/friend permissions)
 * are NOT evaluated. Land/sea/lake comes from definition.csv, terrain per province from definition.csv, movement cost from
 * common/terrain `movement_cost`. Positions: unitstacks.txt slot 0 when present, else the pixel centroid.
 */
class ProvinceGraph(
    val defs: List<ProvinceDef>,
    val terrain: Map<String, TerrainDef>,
    adjacency: PixelAdjacency,
    adjacencies: List<AdjacencyRow>,
    val stacks: UnitStackPositions?,
    /** Land provinces that may not be entered (e.g. provinces of `impassable = yes` states). */
    val blocked: Set<Int> = emptySet(),
) {
    val size: Int = (defs.maxOfOrNull { it.id } ?: 0) + 1
    private val byId: Array<ProvinceDef?> = arrayOfNulls<ProvinceDef>(size).also { a -> defs.forEach { a[it.id] = it } }
    /** Land provinces that may be entered (a flat table: canEnter is asked millions of times by the route search and the fronts). */
    private val enterArr = BooleanArray(size).also { a -> for (p in defs) if (p.isLand && p.id !in blocked && p.id < a.size) a[p.id] = true }
    private val centroidX = adjacency.centroidX
    private val centroidY = adjacency.centroidY
    private val edges: Array<MutableList<ProvinceEdge>> = Array(size) { ArrayList(6) }
    val impassableCuts: Int
    val straitEdges: Int
    val canalEdges: Int

    /** Cost of a step in "pixel x terrain cost" units: the cheapest land terrain gives the A* lower bound. */
    private val minLandCost: Double

    init {
        val cuts = HashSet<Long>()
        fun key(a: Int, b: Int) = if (a < b) (a.toLong() shl 32) or b.toLong() else (b.toLong() shl 32) or a.toLong()
        var nCuts = 0
        for (r in adjacencies) if (r.type == "impassable") { if (cuts.add(key(r.from, r.to))) nCuts++ }
        impassableCuts = nCuts
        for (i in adjacency.pairs.indices) {
            val a = (adjacency.pairs[i] ushr 32).toInt(); val b = (adjacency.pairs[i] and 0xFFFFFFFFL).toInt()
            if (a >= size || b >= size) continue
            val da = byId[a] ?: continue; val db = byId[b] ?: continue
            if (cuts.contains(adjacency.pairs[i])) continue
            val kind = when {
                da.isLand && db.isLand -> EdgeKind.LAND
                da.isLand || db.isLand -> EdgeKind.COAST
                else -> EdgeKind.SEA
            }
            edges[a].add(ProvinceEdge(b, kind, adjacency.borderLength[i]))
            edges[b].add(ProvinceEdge(a, kind, adjacency.borderLength[i]))
        }
        var nStrait = 0; var nCanal = 0
        for (r in adjacencies) {
            if (r.type != "sea") continue
            val da = byId.getOrNull(r.from) ?: continue; val db = byId.getOrNull(r.to) ?: continue
            val kind = when {
                da.isLand && db.isLand -> { nStrait++; EdgeKind.STRAIT }
                !da.isLand && !db.isLand -> { nCanal++; EdgeKind.CANAL }
                else -> continue
            }
            edges[r.from].add(ProvinceEdge(r.to, kind, 0, r.through))
            edges[r.to].add(ProvinceEdge(r.from, kind, 0, r.through))
        }
        straitEdges = nStrait; canalEdges = nCanal
        minLandCost = terrain.values.filter { !it.isWater && it.movementCost > 0 }.minOfOrNull { it.movementCost }?.coerceAtMost(1.0) ?: 1.0
    }

    /** Rivers between neighbouring provinces (see [RiverCrossings]); empty until the builder fills it. */
    @Volatile var rivers: RiverCrossings = RiverCrossings.NONE
    /** 0 = no river between [a] and [b], 1 = small, 2 = large. */
    fun riverBetween(a: Int, b: Int): Int = rivers.kind(a, b)

    fun def(id: Int): ProvinceDef? = byId.getOrNull(id)
    fun isLand(id: Int): Boolean = byId.getOrNull(id)?.isLand == true
    fun isSea(id: Int): Boolean = byId.getOrNull(id)?.isSea == true
    fun isLake(id: Int): Boolean = byId.getOrNull(id)?.isLake == true
    fun terrainName(id: Int): String? = byId.getOrNull(id)?.terrain
    fun terrainOf(id: Int): TerrainDef? = terrainName(id)?.let { terrain[it] }

    /** Terrain movement cost of entering [id] (1.0 when unknown). */
    fun movementCost(id: Int): Double = terrainOf(id)?.movementCost ?: 1.0

    fun edges(id: Int): List<ProvinceEdge> = edges.getOrNull(id) ?: emptyList()

    private val landNb = arrayOfNulls<List<Int>>(size)
    fun landNeighbours(id: Int, includeStraits: Boolean = false): List<Int> {
        if (includeStraits) return computeNeighbours(id, true)
        if (id < 0 || id >= landNb.size) return emptyList()
        return landNb[id] ?: computeNeighbours(id, false).also { landNb[id] = it }  // a benign race: both threads compute the same list
    }

    private fun computeNeighbours(id: Int, includeStraits: Boolean): List<Int> =
        edges(id).filter { (it.kind == EdgeKind.LAND || (includeStraits && it.kind == EdgeKind.STRAIT)) && it.to !in blocked }.map { it.to }

    fun coastalSeas(id: Int): List<Int> = edges(id).filter { it.kind == EdgeKind.COAST && isSea(it.to) }.map { it.to }

    /** Province centre in top-down map pixels: unitstacks slot 0, else the pixel centroid. */
    fun centre(id: Int): MapPoint {
        stacks?.slot(id, 0)?.let { return it }
        return MapPoint(centroidX.getOrElse(id) { 0f }, centroidY.getOrElse(id) { 0f })
    }

    fun pixelCentroid(id: Int): MapPoint = MapPoint(centroidX.getOrElse(id) { 0f }, centroidY.getOrElse(id) { 0f })

    /** Where the [index]th (0-based) unit of a stack stands: unitstacks slot 0..8, else spread around the centre. */
    fun stackPosition(id: Int, index: Int): MapPoint {
        if (index in 0..8) stacks?.slot(id, index)?.let { return it }
        val c = centre(id)
        val a = index * 2.399963 // golden angle spread for the fallback
        val r = 4f + 3f * kotlin.math.sqrt(index.toFloat())
        return MapPoint(c.x + (kotlin.math.cos(a) * r).toFloat(), c.y + (kotlin.math.sin(a) * r).toFloat())
    }

    private fun dist(a: Int, b: Int): Double {
        val p = centre(a); val q = centre(b)
        return Math.hypot((p.x - q.x).toDouble(), (p.y - q.y).toDouble())
    }

    /**
     * Cost of one land step: centre distance times the destination's terrain movement cost, plus [STRAIT_PENALTY]
     * pixels for a strait crossing. SIMPLIFICATION: the game moves by supply/speed/terrain over time; this is just a
     * graph weight for path choice and rough travel time, not the PC rule.
     */
    fun stepCost(from: Int, edge: ProvinceEdge): Double =
        dist(from, edge.to) * movementCost(edge.to) + if (edge.kind == EdgeKind.STRAIT) STRAIT_PENALTY else 0.0

    fun canEnter(id: Int): Boolean = id >= 0 && id < enterArr.size && enterArr[id]

    /**
     * A* land path from [from] to [to] (both included), or null. Only land provinces; [allowStraits] lets the path use
     * `sea` adjacencies between land provinces (ferry-like crossings). Impassable adjacencies are never used.
     * [allow] (when given) restricts which provinces may be entered, e.g. own territory only.
     */
    fun findLandPath(from: Int, to: Int, allowStraits: Boolean = false, allow: ((Int) -> Boolean)? = null): List<Int>? {
        if (!canEnter(from) || !canEnter(to)) return null
        if (from == to) return listOf(from)
        val t0 = System.nanoTime()
        val f = fast
        val sc = scratch.get().also { it.ensure(size) }
        val gen = sc.nextGen()
        val g = sc.g; val gGen = sc.gGen; val closed = sc.closed; val prev = sc.prev
        val heap = sc.heap
        heap.clear()
        g[from] = 0.0; gGen[from] = gen
        heap.push(f.h(from, to), from)
        var expanded = 0
        var found = false
        while (heap.size > 0) {
            val cur = heap.pop()
            if (cur == to) { found = true; break }
            if (closed[cur] == gen) continue
            closed[cur] = gen
            expanded++
            val gc = g[cur]
            var e = f.start[cur]
            val end = f.start[cur + 1]
            while (e < end) {
                val nb = f.to[e]
                val kind = f.kind[e]
                e++
                if (kind != 0.toByte() && !(allowStraits && kind == 1.toByte())) continue
                if (!f.enter[nb] || closed[nb] == gen) continue
                if (allow != null && !allow(nb)) continue
                val ng = gc + f.cost[e - 1]
                if (gGen[nb] != gen || ng < g[nb]) {
                    g[nb] = ng; gGen[nb] = gen; prev[nb] = cur
                    heap.push(ng + f.h(nb, to), nb)
                }
            }
        }
        val dtS = System.nanoTime() - t0
        searches++; searchNanos += dtS; searchExpanded += expanded
        if (dtS > searchWorstNanos) { searchWorstNanos = dtS; searchWorstExpanded = expanded; searchWorstFrom = from; searchWorstTo = to }
        if (!found) { failedSearches++; return null }
        val path = ArrayList<Int>(); var c = to
        path.add(c)
        while (c != from) { c = prev[c]; path.add(c) }
        path.reverse(); return path
    }

    /** Build the flat edge tables of the route search now (about 120 ms; call from a worker thread so the first order does not pay for it). */
    fun warm() { fast }

    /** Counters of the path searches (for the performance log). */
    var searches = 0L; var failedSearches = 0L; var searchNanos = 0L; var searchExpanded = 0L
    var searchWorstNanos = 0L; var searchWorstExpanded = 0; var searchWorstFrom = 0; var searchWorstTo = 0

    /** Flat copy of the land and strait edges with their step cost (computed once), so a search touches no hash maps and allocates nothing. */
    private class Fast(val start: IntArray, val to: IntArray, val kind: ByteArray, val cost: DoubleArray, val enter: BooleanArray, val cx: FloatArray, val cy: FloatArray, val minCost: Double) {
        fun h(a: Int, b: Int): Double = Math.hypot((cx[a] - cx[b]).toDouble(), (cy[a] - cy[b]).toDouble()) * minCost
    }

    private val fast: Fast by lazy {
        val n = size
        val cx = FloatArray(n); val cy = FloatArray(n); val enter = BooleanArray(n)
        for (i in 0 until n) { val c = centre(i); cx[i] = c.x; cy[i] = c.y; enter[i] = canEnter(i) }
        val start = IntArray(n + 1)
        var m = 0
        for (i in 0 until n) { start[i] = m; for (e in edges[i]) if (e.kind == EdgeKind.LAND || e.kind == EdgeKind.STRAIT) m++ }
        start[n] = m
        val to = IntArray(m); val kind = ByteArray(m); val cost = DoubleArray(m)
        var k = 0
        for (i in 0 until n) for (e in edges[i]) if (e.kind == EdgeKind.LAND || e.kind == EdgeKind.STRAIT) {
            to[k] = e.to; kind[k] = if (e.kind == EdgeKind.LAND) 0 else 1; cost[k] = stepCost(i, e); k++
        }
        Fast(start, to, kind, cost, enter, cx, cy, minLandCost)
    }

    /** Binary min-heap of (priority, node) with primitive arrays; duplicates are allowed (a node is skipped when it is popped again). */
    private class MinHeap {
        var pri = DoubleArray(256); var node = IntArray(256); var size = 0
        fun clear() { size = 0 }
        fun push(p: Double, n: Int) {
            if (size == pri.size) { pri = pri.copyOf(size * 2); node = node.copyOf(size * 2) }
            var i = size++
            while (i > 0) {
                val par = (i - 1) shr 1
                if (pri[par] <= p) break
                pri[i] = pri[par]; node[i] = node[par]; i = par
            }
            pri[i] = p; node[i] = n
        }
        fun pop(): Int {
            val top = node[0]
            size--
            if (size > 0) {
                val p = pri[size]; val n = node[size]
                var i = 0
                while (true) {
                    var c = 2 * i + 1
                    if (c >= size) break
                    if (c + 1 < size && pri[c + 1] < pri[c]) c++
                    if (pri[c] >= p) break
                    pri[i] = pri[c]; node[i] = node[c]; i = c
                }
                pri[i] = p; node[i] = n
            }
            return top
        }
    }

    private class Scratch {
        var g = DoubleArray(0); var gGen = IntArray(0); var closed = IntArray(0); var prev = IntArray(0)
        val heap = MinHeap()
        private var gen = 0
        fun ensure(n: Int) { if (g.size < n) { g = DoubleArray(n); gGen = IntArray(n); closed = IntArray(n); prev = IntArray(n); gen = 0 } }
        fun nextGen(): Int { if (++gen == Int.MAX_VALUE) { java.util.Arrays.fill(gGen, 0); java.util.Arrays.fill(closed, 0); gen = 1 }; return gen }
    }

    private val scratch = ThreadLocal.withInitial { Scratch() }

    /** Total [stepCost] along a path from [findLandPath]. */
    fun pathCost(path: List<Int>, allowStraits: Boolean = true): Double {
        var c = 0.0
        for (i in 0 until path.size - 1) {
            val e = edges[path[i]].filter { it.to == path[i + 1] }.minByOrNull { stepCost(path[i], it) } ?: continue
            c += stepCost(path[i], e)
        }
        return c
    }

    /** Land provinces reachable from [from] without straits (connected component size). */
    fun landComponent(from: Int, allowStraits: Boolean = false): Set<Int> {
        if (!canEnter(from)) return emptySet()
        val seen = HashSet<Int>(); val stack = ArrayDeque<Int>()
        seen.add(from); stack.add(from)
        while (stack.isNotEmpty()) {
            val c = stack.removeLast()
            for (e in edges[c]) {
                if (e.kind != EdgeKind.LAND && !(allowStraits && e.kind == EdgeKind.STRAIT)) continue
                if (canEnter(e.to) && seen.add(e.to)) stack.add(e.to)
            }
        }
        return seen
    }

    companion object {
        /** Extra pixel-equivalents added to a strait crossing step. */
        const val STRAIT_PENALTY = 60.0

        fun loadAdjacencies(root: DataRoot): List<AdjacencyRow> {
            val f = root.file("map/adjacencies.csv")
            if (!f.isFile) return emptyList()
            val out = ArrayList<AdjacencyRow>()
            f.useLines(Charsets.ISO_8859_1) { lines ->
                for (raw in lines) {
                    val line = raw.trim().removePrefix("﻿")
                    if (line.isEmpty() || line[0] == '#') continue
                    val p = line.split(';')
                    if (p.size < 4) continue
                    val a = p[0].toIntOrNull() ?: continue
                    val b = p[1].toIntOrNull() ?: continue
                    if (a < 0 || b < 0) continue // the "-1;-1;..." terminator row
                    out.add(AdjacencyRow(a, b, p[2].trim(), p[3].toIntOrNull() ?: -1, p.getOrNull(8)?.ifBlank { null }, p.getOrNull(9)?.ifBlank { null }))
                }
            }
            return out
        }

        /** Build from the game files. [map] is the decoded provinces.bmp (see ProvinceMapCache); [cacheDir] caches the pixel adjacency. */
        fun build(root: DataRoot, defs: List<ProvinceDef>, map: ProvinceMap, cacheDir: File? = null, blocked: Set<Int> = emptySet()): ProvinceGraph {
            val n = (defs.maxOfOrNull { it.id } ?: 0) + 1
            val t0 = System.nanoTime()
            val adj = PixelAdjacency.loadOrCompute(root, map, n, cacheDir)
            val t1 = System.nanoTime()
            val stacks = UnitStackPositions.loadCached(root.file("map/unitstacks.txt"), n, map.height, cacheDir)
            MilitaryWorld.timing?.invoke("graph: adjacency ${(t1 - t0) / 1_000_000} ms, unitstacks ${(System.nanoTime() - t1) / 1_000_000} ms")
            val g = ProvinceGraph(defs, UnitDefs.loadTerrain(root), adj, loadAdjacencies(root), stacks, blocked)
            val t2 = System.nanoTime()
            g.rivers = try { RiverCrossings.loadOrCompute(root, map, cacheDir) } catch (_: Throwable) { RiverCrossings.NONE }
            MilitaryWorld.timing?.invoke("graph: rivers ${(System.nanoTime() - t2) / 1_000_000} ms (${g.rivers.size} river borders)")
            return g
        }
    }
}
