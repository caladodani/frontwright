package io.cwmobile.map

import io.cwmobile.data.DataRoot
import io.cwmobile.data.ProvinceDef
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

/** Open-addressing RGB -> province id table built from definition.csv. First row for a colour wins. */
class ProvinceColorLookup(provinces: List<ProvinceDef>) {
    private val cap: Int
    private val keys: IntArray
    private val vals: IntArray

    init {
        var c = 16
        while (c < provinces.size * 3) c = c shl 1
        cap = c
        keys = IntArray(c) { -1 }
        vals = IntArray(c)
        for (p in provinces) {
            val key = p.rgb and 0xFFFFFF
            var i = hash(key)
            while (keys[i] != -1 && keys[i] != key) i = (i + 1) and (cap - 1)
            if (keys[i] == -1) { keys[i] = key; vals[i] = p.id }
        }
    }

    private fun hash(k: Int): Int = ((k * -1640531535) ushr 7) and (cap - 1)

    /** Province id for a 0xRRGGBB colour, or [UNKNOWN] (0) when the colour is not defined. */
    fun idFor(rgb: Int): Int {
        val key = rgb and 0xFFFFFF
        var i = hash(key)
        while (true) {
            val k = keys[i]
            if (k == -1) return UNKNOWN
            if (k == key) return vals[i]
            i = (i + 1) and (cap - 1)
        }
    }

    fun idFor(r: Int, g: Int, b: Int): Int = idFor((r shl 16) or (g shl 8) or b)

    companion object { const val UNKNOWN = 0 }
}

/** Province index of every map pixel (top-down rows). Ids are unsigned 16 bit. */
class ProvinceMap(val width: Int, val height: Int, val ids: ShortArray, val unknownPixels: Int = 0) {
    init { require(ids.size == width * height) { "ids size mismatch" } }

    fun at(x: Int, y: Int): Int = ids[y * width + x].toInt() and 0xFFFF

    /** Lookup with horizontal wrap and vertical clamp; safe for any coordinates. */
    fun atWrapped(x: Int, y: Int): Int =
        at(Math.floorMod(x, width), y.coerceIn(0, height - 1))

    companion object {
        /** Decode provinces.bmp-style data from [input] using [lookup]. */
        fun build(input: java.io.InputStream, lookup: ProvinceColorLookup): ProvinceMap {
            var ids = ShortArray(0)
            var unknown = 0
            val info = BmpReader.read(input, onHeader = { ids = ShortArray(it.width * it.height) }) { y, rgb ->
                val w = rgb.size
                var lastRgb = -1
                var lastId = 0
                val base = y * w
                for (x in 0 until w) {
                    val c = rgb[x]
                    if (c != lastRgb) { lastRgb = c; lastId = lookup.idFor(c) }
                    if (lastId == 0) unknown++
                    ids[base + x] = lastId.toShort()
                }
            }
            return ProvinceMap(info.width, info.height, ids, unknown)
        }

        fun build(bmp: File, lookup: ProvinceColorLookup): ProvinceMap = bmp.inputStream().use { build(it, lookup) }

        fun build(bytes: ByteArray, lookup: ProvinceColorLookup): ProvinceMap = build(bytes.inputStream(), lookup)
    }
}

/**
 * On-disk cache of the decoded province index (deflated little-endian shorts) so later startups skip
 * decoding the 34 MB BMP. Invalidated when provinces.bmp or definition.csv change size/mtime.
 */
object ProvinceMapCache {
    private const val MAGIC = 0x43574D50 // "CWMP"
    private const val VERSION = 1

    fun key(bmp: File, def: File): Long {
        var h = 1125899906842597L
        for (v in longArrayOf(bmp.length(), bmp.lastModified(), def.length(), def.lastModified(), VERSION.toLong())) {
            h = 31 * h + v
        }
        return h
    }

    fun cacheFile(cacheDir: File): File = File(cacheDir, "province_index_v$VERSION.bin")

    fun write(file: File, key: Long, map: ProvinceMap) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        DataOutputStream(tmp.outputStream().buffered(1 shl 16)).use { header ->
            header.writeInt(MAGIC); header.writeInt(VERSION); header.writeLong(key)
            header.writeInt(map.width); header.writeInt(map.height); header.writeInt(map.unknownPixels)
            header.flush()
            val def = Deflater(Deflater.BEST_SPEED)
            val out = DeflaterOutputStream(header, def, 1 shl 16)
            val buf = ByteBuffer.allocate(map.width * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (y in 0 until map.height) {
                buf.clear()
                buf.asShortBuffer().put(map.ids, y * map.width, map.width)
                out.write(buf.array(), 0, map.width * 2)
            }
            out.finish()
            def.end()
        }
        if (file.exists()) file.delete()
        if (!tmp.renameTo(file)) throw IOException("Cannot move cache into place: $file")
    }

    /** Returns the cached map when present and matching [key], else null. */
    fun read(file: File, key: Long): ProvinceMap? {
        if (!file.isFile) return null
        return try {
            DataInputStream(file.inputStream().buffered(1 shl 16)).use { din ->
                if (din.readInt() != MAGIC || din.readInt() != VERSION || din.readLong() != key) return null
                val w = din.readInt(); val h = din.readInt(); val unknown = din.readInt()
                if (w <= 0 || h <= 0) return null
                val ids = ShortArray(w * h)
                val inf = InflaterInputStream(din)
                val row = ByteArray(w * 2)
                val bb = ByteBuffer.wrap(row).order(ByteOrder.LITTLE_ENDIAN)
                for (y in 0 until h) {
                    DataInputStream(inf).readFully(row)
                    bb.clear()
                    bb.asShortBuffer().get(ids, y * w, w)
                }
                ProvinceMap(w, h, ids, unknown)
            }
        } catch (e: Exception) {
            null // corrupt or truncated cache: caller rebuilds
        }
    }

    /** Load from cache or decode map/provinces.bmp (and refresh the cache). [cacheDir] null disables caching. */
    fun loadOrBuild(root: DataRoot, provinces: List<ProvinceDef>, cacheDir: File?): ProvinceMap {
        val bmp = root.file("map/provinces.bmp")
        val def = root.file("map/definition.csv")
        val key = key(bmp, def)
        if (cacheDir != null) read(cacheFile(cacheDir), key)?.let { return it }
        val map = ProvinceMap.build(bmp, ProvinceColorLookup(provinces))
        if (cacheDir != null) {
            try { write(cacheFile(cacheDir), key, map) } catch (_: IOException) { /* cache is best effort */ }
        }
        return map
    }
}
