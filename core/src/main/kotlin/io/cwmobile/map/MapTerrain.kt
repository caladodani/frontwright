package io.cwmobile.map

import com.badlogic.gdx.graphics.Pixmap
import io.cwmobile.data.DataRoot
import io.cwmobile.gfx.DdsFile
import java.io.File

/**
 * CPU-side terrain bake, read from the user's install at runtime (never stored in the repo or APK):
 *  - map/terrain/colormap_rgb_cityemissivemask_a.dds : albedo colour (RGB). Its alpha (city mask) is replaced by the shade.
 *  - map/heightmap.bmp : turned into a simple hill-shade term stored in alpha (0.5 + shade - 0.5 .. see shader).
 *  - map/terrain/colormap_water_*.dds : water colour (separate pixmap).
 * Both pixmaps are in image orientation (row 0 = top) at colormap resolution (2816x1024 on the stock map).
 */
class TerrainBake(val land: Pixmap, val water: Pixmap?, val detail: DetailBake? = null)

/**
 * Close-zoom detail data (all read from the user's install at runtime):
 *  - [idx]: LuminanceAlpha at map resolution. L = atlas tile (0..15) chosen from terrain.bmp through the
 *    `color = { n } texture = t` table of common/terrain/00_terrain.txt (255 = water, no detail). A = 255 on rivers.bmp river pixels.
 *  - [normal]: world_normal.bmp (RGB, colormap resolution).
 *  - [atlas]: map/terrain/atlas0.dds (4x4 tiles of 512 texels, DXT5 with mips).
 */
class DetailBake(val idx: Pixmap, val normal: Pixmap?, val atlas: DdsFile)

object MapTerrain {
    private fun log(m: String) = com.badlogic.gdx.Gdx.app?.log("CwMobile", m)

    fun bake(root: DataRoot, maxWater: Int = 1): TerrainBake? {
        val colorFile = firstExisting(root, "map/terrain/colormap_rgb_cityemissivemask_a.dds") ?: return null
        val t0 = System.currentTimeMillis()
        val dds = DdsFile.parse(colorFile.readBytes())
        val img = dds.decode(0)
        val w = img.width
        val h = img.height
        val rgba = img.rgba
        // hill shade from the heightmap, averaged down to colormap resolution
        val shade = ByteArray(w * h) { 127 }
        val hmFile = root.file("map/heightmap.bmp")
        if (hmFile.isFile) try { hillShade(hmFile, w, h, shade) } catch (t: Throwable) { log("heightmap failed: $t") }
        val pm = Pixmap(w, h, Pixmap.Format.RGBA8888)
        val buf = pm.pixels
        buf.position(0)
        for (i in 0 until w * h) rgba[i * 4 + 3] = shade[i]
        buf.put(rgba, 0, w * h * 4)
        buf.position(0)

        var water: Pixmap? = null
        val wf = firstExisting(root, "map/terrain/colormap_water_1.dds", "map/terrain/colormap_water_0.dds")
        if (wf != null) try {
            val wi = DdsFile.parse(wf.readBytes()).decode(0)
            water = Pixmap(wi.width, wi.height, Pixmap.Format.RGBA8888)
            water.pixels.position(0); water.pixels.put(wi.rgba, 0, wi.width * wi.height * 4); water.pixels.position(0)
        } catch (t: Throwable) { log("water colormap failed: $t") }
        log("terrain bake ${w}x$h in ${System.currentTimeMillis() - t0} ms water=${water?.width}x${water?.height}")
        val detail = try { bakeDetail(root) } catch (t: Throwable) { log("detail bake failed: $t"); null }
        return TerrainBake(pm, water, detail)
    }

    /** terrain.bmp palette index -> atlas tile, parsed from common/terrain/00_terrain.txt. */
    private fun tileTable(root: DataRoot): IntArray {
        val t = IntArray(256) { 0 }
        val f = root.file("common/terrain/00_terrain.txt")
        if (f.isFile) {
            val re = Regex("""color\s*=\s*\{\s*(\d+)\s*\}\s*texture\s*=\s*(\d+)""")
            for (m in re.findAll(f.readText())) {
                val c = m.groupValues[1].toInt(); val tex = m.groupValues[2].toInt()
                if (c in 0..255) t[c] = if (tex in 0..15) tex else 255
            }
        }
        t[14] = 255; t[15] = 255 // lakes and ocean have no land detail
        return t
    }

    private fun bakeDetail(root: DataRoot): DetailBake? {
        val atlasFile = firstExisting(root, "map/terrain/atlas0.dds") ?: return null
        val terrainFile = root.file("map/terrain.bmp").takeIf { it.isFile } ?: return null
        val t0 = System.currentTimeMillis()
        val table = tileTable(root)
        var w = 0; var h = 0
        var pm: Pixmap? = null
        var buf: java.nio.ByteBuffer? = null
        var row = ByteArray(0)
        BmpReader.read(terrainFile, onHeader = { i ->
            w = i.width; h = i.height
            pm = Pixmap(w, h, Pixmap.Format.LuminanceAlpha)
            buf = pm!!.pixels; buf!!.position(0)
            row = ByteArray(w * 2)
        }, rawIndices = true) { _, ix ->
            for (x in 0 until w) { row[x * 2] = table[ix[x] and 0xFF].toByte(); row[x * 2 + 1] = 0 }
            buf!!.put(row)
        }
        val idx = pm ?: return null
        // rivers: any palette index below 254 is a river pixel (0..2 source/join/split markers, 3..11 flow); 254 = land, 255 = water
        val rf = root.file("map/rivers.bmp")
        if (rf.isFile) try {
            val b = idx.pixels
            BmpReader.read(rf, rawIndices = true) { y, ix ->
                if (y < h) { val o = y * w * 2; for (x in 0 until minOf(w, ix.size)) if (ix[x] < 254) b.put(o + x * 2 + 1, -1) }
            }
        } catch (t: Throwable) { log("rivers failed: $t") }
        idx.pixels.position(0)
        var normal: Pixmap? = null
        val nf = root.file("map/world_normal.bmp")
        if (nf.isFile) try {
            var nb: java.nio.ByteBuffer? = null
            var nrow = ByteArray(0)
            var nw = 0
            BmpReader.read(nf, onHeader = { i ->
                nw = i.width
                normal = Pixmap(i.width, i.height, Pixmap.Format.RGB888); nb = normal!!.pixels; nb!!.position(0)
                nrow = ByteArray(i.width * 3)
            }) { _, rgb ->
                for (x in 0 until nw) { val c = rgb[x]; nrow[x * 3] = (c shr 16).toByte(); nrow[x * 3 + 1] = (c shr 8).toByte(); nrow[x * 3 + 2] = c.toByte() }
                nb!!.put(nrow)
            }
            nb?.position(0)
        } catch (t: Throwable) { log("world_normal failed: $t"); normal = null }
        val atlas = DdsFile.parse(atlasFile.readBytes())
        log("detail bake ${w}x$h in ${System.currentTimeMillis() - t0} ms atlas=${atlas.width}x${atlas.height} levels=${atlas.levelCount} normal=${normal?.width}x${normal?.height}")
        return DetailBake(idx, normal, atlas)
    }

    private fun firstExisting(root: DataRoot, vararg rel: String): File? =
        rel.map { root.file(it) }.firstOrNull { it.isFile }

    /** shade byte: 127 = flat, brighter = lit slope (light from the north west). */
    private fun hillShade(f: File, w: Int, h: Int, out: ByteArray) {
        var sums = IntArray(0)
        var sx = 1; var sy = 1
        BmpReader.read(f, onHeader = { i ->
            sx = maxOf(1, i.width / w); sy = maxOf(1, i.height / h)
            sums = IntArray(w * h)
        }) { y, rgb ->
            val ty = y / sy
            if (ty < h) {
                val base = ty * w
                for (x in 0 until minOf(rgb.size, w * sx)) sums[base + x / sx] += rgb[x] and 0xFF
            }
        }
        val div = sx * sy
        val hm = FloatArray(w * h) { sums[it].toFloat() / div }
        for (y in 0 until h) for (x in 0 until w) {
            val xl = if (x > 0) x - 1 else x; val xr = if (x < w - 1) x + 1 else x
            val yu = if (y > 0) y - 1 else y; val yd = if (y < h - 1) y + 1 else y
            val dx = hm[y * w + xr] - hm[y * w + xl]
            val dy = hm[yd * w + x] - hm[yu * w + x]
            // heights rising to the right/down face the north-west light
            val s = ((dx + dy) * 0.022f).coerceIn(-0.5f, 0.5f)
            out[y * w + x] = ((0.5f + s) * 255f).toInt().coerceIn(0, 255).toByte()
        }
    }
}
