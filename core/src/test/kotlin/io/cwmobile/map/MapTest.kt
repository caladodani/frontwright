package io.cwmobile.map

import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameData
import io.cwmobile.data.ProvinceDef
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MapTest {

    private val root = DataRoot.fromSystemProperty()

    /** Build a BMP in memory. [pixels] are 0xRRGGBB, row 0 = top row of the picture. */
    private fun makeBmp(w: Int, h: Int, pixels: IntArray, bpp: Int = 24, topDown: Boolean = false): ByteArray {
        val stride = ((w * bpp + 31) / 32) * 4
        val palette = if (bpp == 8) 256 * 4 else 0
        val dataOffset = 14 + 40 + palette
        val bb = ByteBuffer.allocate(dataOffset + stride * h).order(ByteOrder.LITTLE_ENDIAN)
        bb.put('B'.code.toByte()).put('M'.code.toByte()).putInt(bb.capacity()).putInt(0).putInt(dataOffset)
        bb.putInt(40).putInt(w).putInt(if (topDown) -h else h).putShort(1).putShort(bpp.toShort())
        bb.putInt(0).putInt(stride * h).putInt(2835).putInt(2835).putInt(if (bpp == 8) 256 else 0).putInt(0)
        if (bpp == 8) for (i in 0 until 256) bb.put(i.toByte()).put((i / 2).toByte()).put((255 - i).toByte()).put(0) // B,G,R,0
        for (i in 0 until h) {
            val y = if (topDown) i else h - 1 - i
            val rowStart = bb.position()
            for (x in 0 until w) {
                val c = pixels[y * w + x]
                when (bpp) {
                    24 -> bb.put(c.toByte()).put((c shr 8).toByte()).put((c shr 16).toByte())
                    32 -> bb.put(c.toByte()).put((c shr 8).toByte()).put((c shr 16).toByte()).put(-1)
                    else -> bb.put(c.toByte())
                }
            }
            while (bb.position() - rowStart < stride) bb.put(0)
        }
        return bb.array()
    }

    @Test
    fun bmp24BottomUpWithPadding() {
        // width 3 forces 3 bytes of row padding
        val px = intArrayOf(
            0xFF0000, 0x00FF00, 0x0000FF,
            0x010203, 0x040506, 0x070809,
        )
        val img = BmpReader.readAll(makeBmp(3, 2, px).inputStream())
        assertEquals(3, img.width); assertEquals(2, img.height)
        assertTrue(px.contentEquals(img.rgb))
    }

    @Test
    fun bmpTopDownAnd32bit() {
        val px = intArrayOf(0x112233, 0x445566, 0x778899, 0xAABBCC)
        for (bpp in listOf(24, 32)) {
            val img = BmpReader.readAll(makeBmp(2, 2, px, bpp, topDown = true).inputStream())
            assertTrue(px.contentEquals(img.rgb), "bpp $bpp")
        }
    }

    @Test
    fun bmp8bitPalette() {
        val px = intArrayOf(0, 1, 2, 255)
        val img = BmpReader.readAll(makeBmp(4, 1, px, 8).inputStream())
        // palette entry i: R = 255-i, G = i/2, B = i
        assertEquals(intArrayOf((255 shl 16) or 0, (254 shl 16) or 1, (253 shl 16) or (1 shl 8) or 2, (0 shl 16) or (127 shl 8) or 255).toList(), img.rgb.toList())
    }

    @Test
    fun bmpRejectsGarbage() {
        val ex = runCatching { BmpReader.readAll(ByteArray(100).inputStream()) }.exceptionOrNull()
        assertNotNull(ex)
    }

    private fun def(id: Int, rgb: Int, type: String = "land") =
        ProvinceDef(id, rgb shr 16 and 255, rgb shr 8 and 255, rgb and 255, type, false, "plains", 1)

    @Test
    fun colorLookupAndIndexBuild() {
        val defs = listOf(def(0, 0x000000), def(1, 0xE6_51_77), def(2, 0x00_00_37), def(3, 0x00_00_CD, "sea"))
        val lookup = ProvinceColorLookup(defs)
        assertEquals(1, lookup.idFor(230, 81, 119))
        assertEquals(2, lookup.idFor(0x000037))
        assertEquals(3, lookup.idFor(0, 0, 205))
        assertEquals(0, lookup.idFor(9, 9, 9), "unknown colour maps to 0")

        // duplicate colour: first definition wins
        assertEquals(1, ProvinceColorLookup(listOf(def(1, 0x123456), def(2, 0x123456))).idFor(0x123456))

        val px = intArrayOf(
            0xE65177, 0xE65177, 0x000037,
            0x0000CD, 0x0000CD, 0x0A0B0C,
        )
        val pm = ProvinceMap.build(makeBmp(3, 2, px), lookup)
        assertEquals(3, pm.width); assertEquals(2, pm.height)
        assertEquals(1, pm.at(0, 0)); assertEquals(2, pm.at(2, 0))
        assertEquals(3, pm.at(1, 1)); assertEquals(0, pm.at(2, 1))
        assertEquals(1, pm.unknownPixels)
        assertEquals(2, pm.atWrapped(-1, -5)) // wraps x to 2, clamps y to 0
    }

    @Test
    fun cacheRoundTrip(@TempDir dir: File) {
        val ids = ShortArray(7 * 5) { (it * 3000).toShort() } // exercises ids above 32767 (unsigned)
        val pm = ProvinceMap(7, 5, ids, 4)
        val f = ProvinceMapCache.cacheFile(dir)
        ProvinceMapCache.write(f, 42L, pm)
        val back = assertNotNull(ProvinceMapCache.read(f, 42L))
        assertEquals(7, back.width); assertEquals(5, back.height); assertEquals(4, back.unknownPixels)
        assertTrue(ids.contentEquals(back.ids))
        assertEquals(34 * 3000 and 0xFFFF, back.at(6, 4))
        assertNull(ProvinceMapCache.read(f, 43L), "stale key rejects cache")
        f.writeBytes(f.readBytes().copyOf(20))
        assertNull(ProvinceMapCache.read(f, 42L), "truncated cache rejected")
    }

    // ---------- real data (skipped without the install) ----------

    @Test
    fun realProvincesBmp(@TempDir cache: File) {
        assumeTrue(root.isValid, "Game install not present; skipping")
        val data = GameData(root)
        val t0 = System.nanoTime()
        val pm = ProvinceMapCache.loadOrBuild(root, data.provinces, cache)
        val cold = (System.nanoTime() - t0) / 1_000_000
        assertEquals(5632, pm.width); assertEquals(2048, pm.height)
        assertEquals(0, pm.unknownPixels, "every pixel colour should be in definition.csv")
        val seen = BooleanArray(data.provinces.size)
        for (v in pm.ids) seen[v.toInt() and 0xFFFF] = true
        val missing = (1 until seen.size).count { !seen[it] }
        assertTrue(missing < 50, "provinces with no pixels: $missing")

        val t1 = System.nanoTime()
        val again = ProvinceMapCache.loadOrBuild(root, data.provinces, cache)
        val warm = (System.nanoTime() - t1) / 1_000_000
        println("provinces.bmp decode cold=${cold}ms cache=${warm}ms")
        assertTrue(pm.ids.contentEquals(again.ids))
        assertTrue(ProvinceMapCache.cacheFile(cache).isFile)

        // Picking: every pixel of state 64's provinces resolves to owner GER and state 64.
        val model = MapModel(data, pm)
        val s64 = data.states.getValue(64)
        val target = s64.provinces.toSet()
        var found: PickResult? = null
        loop@ for (y in 0 until pm.height) for (x in 0 until pm.width) {
            if (pm.at(x, y) in target) { found = model.pick(x, y); break@loop }
        }
        assertNotNull(found)
        assertEquals(64, found.stateId)
        assertEquals("GER", found.owner)
        assertTrue(found.province!!.isLand)
    }

    @Test
    fun modeTablesColorOwners() {
        assumeTrue(root.isValid, "Game install not present; skipping")
        val data = GameData(root)
        val model = MapModel(data, ProvinceMap(1, 1, ShortArray(1)))
        val ger = data.states.getValue(64).provinces.first()
        val pol = MapModes.build(MapMode.POLITICAL, model)
        val c = data.countries.getValue("GER").color
        assertEquals(MapModes.pack(c.r, c.g, c.b), pol.colors[ger])
        val st = MapModes.build(MapMode.STATES, model)
        assertEquals(64, st.groups[ger])
        val sea = data.provinces.first { it.isSea }.id
        assertEquals(MapModes.GROUP_SEA, pol.groups[sea])
        assertTrue(MapModes.build(MapMode.TERRAIN, model).colors[ger] != 0)
    }
}
