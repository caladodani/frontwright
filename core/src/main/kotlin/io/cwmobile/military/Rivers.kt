package io.cwmobile.military

import io.cwmobile.data.DataRoot
import io.cwmobile.map.BmpReader
import io.cwmobile.map.ProvinceMap
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/**
 * Rivers between neighbouring provinces, read from the user's `map/rivers.bmp` (palette index below 254 is a river pixel; the game's
 * `RIVER_SMALL_STOP_INDEX` / `RIVER_LARGE_STOP_INDEX` defines split small (index up to 6) from large (7 to 11) rivers).
 *
 * SIMPLIFIED, not the PC rule: a pair of land provinces counts as separated by a river when at least [MIN_PIXELS] river pixels lie next to
 * a pixel of the other province (a river that runs along the border), small or large by the larger kind with that many pixels. The PC decides
 * the crossing from the river on the border of the attack direction; a river that merely passes through the border counts here only when
 * it touches enough border pixels.
 */
class RiverCrossings(private val kinds: HashMap<Long, Byte>) {
    /** 0 = no river between [a] and [b], 1 = small river, 2 = large river. */
    fun kind(a: Int, b: Int): Int = (kinds[key(a, b)] ?: 0).toInt()
    val size: Int get() = kinds.size
    fun large(): Int = kinds.values.count { it.toInt() == 2 }

    companion object {
        const val MIN_PIXELS = 5
        private const val MAGIC = 0x43575256
        val NONE = RiverCrossings(HashMap())
        fun key(a: Int, b: Int): Long = if (a < b) (a.toLong() shl 32) or b.toLong() else (b.toLong() shl 32) or a.toLong()

        fun compute(root: DataRoot, map: ProvinceMap, smallStop: Int = 6): RiverCrossings {
            val f = root.file("map/rivers.bmp")
            if (!f.isFile) return NONE
            val w = map.width; val h = map.height
            val pos = ArrayList<Int>(150_000); val big = ArrayList<Boolean>(150_000)
            try {
                BmpReader.read(f, rawIndices = true) { y, ix ->
                    if (y < h) for (x in 0 until minOf(w, ix.size)) { val v = ix[x] and 0xFF; if (v < 254) { pos.add(y * w + x); big.add(v > smallStop) } }
                }
            } catch (_: Throwable) { return NONE }
            val small = HashMap<Long, Int>(); val large = HashMap<Long, Int>()
            val ids = map.ids
            for (i in pos.indices) {
                val p = pos[i]; val a = ids[p].toInt() and 0xFFFF
                val x = p % w; val y = p / w
                fun look(q: Int) {
                    val b = ids[q].toInt() and 0xFFFF
                    if (b == a) return
                    val k = key(a, b)
                    if (big[i]) large.merge(k, 1, Int::plus) else small.merge(k, 1, Int::plus)
                }
                if (x > 0) look(p - 1)
                if (x < w - 1) look(p + 1)
                if (y > 0) look(p - w)
                if (y < h - 1) look(p + w)
            }
            val out = HashMap<Long, Byte>()
            for ((k, n) in large) if (n >= MIN_PIXELS) out[k] = 2
            for ((k, n) in small) if (n + (large[k] ?: 0) >= MIN_PIXELS && !out.containsKey(k)) out[k] = 1
            return RiverCrossings(out)
        }

        /** [compute] with an on-disk cache in [cacheDir] (null: none), keyed by the size and time of rivers.bmp. */
        fun loadOrCompute(root: DataRoot, map: ProvinceMap, cacheDir: File?): RiverCrossings {
            val f = root.file("map/rivers.bmp")
            if (cacheDir == null || !f.isFile) return compute(root, map)
            val key = f.length() * 31 + f.lastModified() * 17 + map.width * 7L + map.height
            val cf = File(cacheDir, "river_crossings_v1.bin")
            try {
                if (cf.isFile) DataInputStream(cf.inputStream().buffered(1 shl 16)).use { i ->
                    if (i.readInt() == MAGIC && i.readLong() == key) {
                        val n = i.readInt(); val m = HashMap<Long, Byte>(n * 2)
                        repeat(n) { val k = i.readLong(); m[k] = i.readByte() }
                        return RiverCrossings(m)
                    }
                }
            } catch (_: Exception) { /* recompute */ }
            val r = compute(root, map)
            try {
                cacheDir.mkdirs()
                val tmp = File(cacheDir, cf.name + ".tmp")
                DataOutputStream(tmp.outputStream().buffered(1 shl 16)).use { o ->
                    o.writeInt(MAGIC); o.writeLong(key); o.writeInt(r.kinds.size)
                    for ((k, v) in r.kinds) { o.writeLong(k); o.writeByte(v.toInt()) }
                }
                if (cf.exists()) cf.delete()
                tmp.renameTo(cf)
            } catch (_: Exception) { /* best effort */ }
            return r
        }
    }
}
