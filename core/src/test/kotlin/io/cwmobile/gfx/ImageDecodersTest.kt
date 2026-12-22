package io.cwmobile.gfx

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Decoder tests use bytes generated here, never game files. */
class ImageDecodersTest {

    private fun ddsHeader(w: Int, h: Int, mips: Int, pfFlags: Int, fourCC: String?, bits: Int, r: Int, g: Int, b: Int, a: Int): ByteBuffer {
        val bb = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0, 0x20534444); bb.putInt(4, 124)
        bb.putInt(8, 0x1007); bb.putInt(12, h); bb.putInt(16, w); bb.putInt(28, mips)
        bb.putInt(76, 32); bb.putInt(80, pfFlags)
        if (fourCC != null) bb.putInt(84, DdsFile.fourCC(fourCC))
        bb.putInt(88, bits); bb.putInt(92, r); bb.putInt(96, g); bb.putInt(100, b); bb.putInt(104, a)
        return bb
    }

    private fun cat(vararg parts: ByteArray): ByteArray {
        val o = ByteArrayOutputStream(); parts.forEach { o.write(it) }; return o.toByteArray()
    }

    private fun rgb565(r: Int, g: Int, b: Int) = ((r shr 3) shl 11) or ((g shr 2) shl 5) or (b shr 3)
    private fun le16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())

    private fun dxtColorBlock(c0: Int, c1: Int, indices: Int): ByteArray =
        le16(c0) + le16(c1) + byteArrayOf(indices.toByte(), (indices shr 8).toByte(), (indices shr 16).toByte(), (indices shr 24).toByte())

    @Test
    fun dxt1SolidAndGradient() {
        val red = rgb565(255, 0, 0)
        val blue = rgb565(0, 0, 255)
        // 4x4: row0 = idx 0 (red), row1 = idx 1 (blue), row2 = idx 2 (2/3 red + 1/3 blue), row3 = idx 3
        var bits = 0
        for (row in 0 until 4) for (col in 0 until 4) bits = bits or (row shl (2 * (row * 4 + col)))
        val hdr = ddsHeader(4, 4, 1, 0x4, "DXT1", 0, 0, 0, 0, 0).array()
        val dds = DdsFile.parse(cat(hdr, dxtColorBlock(red, blue, bits)))
        assertEquals(BlockFormat.DXT1, dds.block)
        val img = dds.decode()
        // c0 > c1 so four-colour mode
        assertEquals(0xFF0000FF.toInt(), img.pixel(0, 0))
        assertEquals(0x0000FFFF, img.pixel(0, 1))
        val third = img.pixel(0, 2)
        assertTrue(kotlin.math.abs(170 - (third ushr 24 and 0xFF)) <= 2)
        assertTrue(kotlin.math.abs(85 - (third ushr 8 and 0xFF)) <= 2)
    }

    @Test
    fun dxt1ThreeColourModeHasTransparentIndex3() {
        val c = rgb565(0, 255, 0)
        val hdr = ddsHeader(4, 4, 1, 0x4, "DXT1", 0, 0, 0, 0, 0).array()
        val dds = DdsFile.parse(cat(hdr, dxtColorBlock(c, c, 0xFFFFFFFF.toInt())))
        assertEquals(0, dds.decode().pixel(1, 1) and 0xFF)
    }

    @Test
    fun dxt5Alpha() {
        val c = rgb565(255, 255, 255)
        // alpha0=200 alpha1=0 -> 8-value mode, all indices 0 -> 200 ; first pixel index 1 -> alpha1 = 0
        val alphaBlock = byteArrayOf(200.toByte(), 0, 1, 0, 0, 0, 0, 0)
        val hdr = ddsHeader(4, 4, 1, 0x4, "DXT5", 0, 0, 0, 0, 0).array()
        val img = DdsFile.parse(cat(hdr, alphaBlock, dxtColorBlock(c, c, 0))).decode()
        assertEquals(0, img.pixel(0, 0) and 0xFF)
        assertEquals(200, img.pixel(1, 0) and 0xFF)
        assertEquals(255, img.pixel(3, 3) ushr 24 and 0xFF)
    }

    @Test
    fun dxt3ExplicitAlphaAndNonMultipleOfFourSize() {
        val c = rgb565(0, 0, 0)
        val alphaBlock = ByteArray(8) { 0x8F.toByte() } // low nibble F=255, high nibble 8=136
        val hdr = ddsHeader(3, 2, 1, 0x4, "DXT3", 0, 0, 0, 0, 0).array()
        val img = DdsFile.parse(cat(hdr, alphaBlock, dxtColorBlock(c, c, 0))).decode()
        assertEquals(3, img.width); assertEquals(2, img.height)
        assertEquals(255, img.pixel(0, 0) and 0xFF)
        assertEquals(136, img.pixel(1, 0) and 0xFF)
    }

    @Test
    fun uncompressedA8R8G8B8() {
        val hdr = ddsHeader(2, 1, 1, 0x41, null, 32, 0xFF0000, 0xFF00, 0xFF, 0xFF000000.toInt()).array()
        // pixel0 BGRA = (3,2,1,4) -> r=1 g=2 b=3 a=4
        val px = byteArrayOf(3, 2, 1, 4, 30, 20, 10, 40)
        val img = DdsFile.parse(cat(hdr, px)).decode()
        assertEquals(0x01020304, img.pixel(0, 0))
        assertEquals(0x0A141E28, img.pixel(1, 0))
    }

    @Test
    fun uncompressedX8R8G8B8IsOpaque() {
        val hdr = ddsHeader(1, 1, 1, 0x40, null, 32, 0xFF0000, 0xFF00, 0xFF, 0).array()
        val img = DdsFile.parse(cat(hdr, byteArrayOf(3, 2, 1, 0))).decode()
        assertEquals(0x010203FF, img.pixel(0, 0))
    }

    @Test
    fun uncompressedR8G8B8() {
        val hdr = ddsHeader(2, 1, 1, 0x40, null, 24, 0xFF0000, 0xFF00, 0xFF, 0).array()
        val img = DdsFile.parse(cat(hdr, byteArrayOf(3, 2, 1, 6, 5, 4))).decode()
        assertEquals(0x010203FF, img.pixel(0, 0))
        assertEquals(0x040506FF, img.pixel(1, 0))
    }

    @Test
    fun sixteenBitA4R4G4B4() {
        val hdr = ddsHeader(1, 1, 1, 0x41, null, 16, 0x0F00, 0x00F0, 0x000F, 0xF000).array()
        val img = DdsFile.parse(cat(hdr, le16(0x8F04))).decode()  // a=8 r=F g=0 b=4
        assertEquals(0xFF0044 shl 8 or 0x88, img.pixel(0, 0))
    }

    @Test
    fun luminanceAndAlphaOnly() {
        val lum = ddsHeader(2, 1, 1, 0x20000, null, 8, 0xFF, 0, 0, 0).array()
        val l = DdsFile.parse(cat(lum, byteArrayOf(10, 200.toByte()))).decode()
        assertEquals(0x0A0A0AFF, l.pixel(0, 0))
        assertEquals(0xC8C8C8FF.toInt(), l.pixel(1, 0))
        val al = ddsHeader(1, 1, 1, 0x2, null, 8, 0, 0, 0, 0xFF).array()
        assertEquals(0xFFFFFF40.toInt(), DdsFile.parse(cat(al, byteArrayOf(0x40))).decode().pixel(0, 0))
    }

    @Test
    fun mipmapsAreLocatedAndDecodable() {
        // 4x4 DXT1 with 3 levels: 8 bytes (4x4), 8 bytes (2x2), 8 bytes (1x1)
        val a = rgb565(255, 0, 0); val b = rgb565(0, 255, 0); val c = rgb565(0, 0, 255)
        val hdr = ddsHeader(4, 4, 3, 0x4, "DXT1", 0, 0, 0, 0, 0).array()
        val dds = DdsFile.parse(cat(hdr, dxtColorBlock(a, a, 0), dxtColorBlock(b, b, 0), dxtColorBlock(c, c, 0)))
        assertEquals(3, dds.levelCount)
        assertEquals(2, dds.levelWidth(1)); assertEquals(1, dds.levelHeight(2))
        assertEquals(0xFF0000FF.toInt(), dds.decode(0).pixel(0, 0))
        assertEquals(0x00FF00FF, dds.decode(1).pixel(1, 1))
        assertEquals(0x0000FFFF, dds.decode(2).pixel(0, 0))
        assertEquals(24, dds.compressedBytes())
        assertEquals(8, dds.levelBuffer(2).remaining())
    }

    @Test
    fun truncatedMipChainIsClamped() {
        val hdr = ddsHeader(4, 4, 3, 0x4, "DXT1", 0, 0, 0, 0, 0).array()
        val dds = DdsFile.parse(cat(hdr, ByteArray(8)))
        assertEquals(1, dds.levelCount)
    }

    @Test
    fun garbageIsRejected() {
        assertFailsWith<ImageFormatException> { DdsFile.parse(ByteArray(200)) }
        assertFailsWith<ImageFormatException> { TgaDecoder.decode(ByteArray(5)) }
    }

    // ---------------- TGA ----------------

    private fun tgaHeader(type: Int, w: Int, h: Int, bpp: Int, desc: Int): ByteArray {
        val b = ByteArray(18)
        b[2] = type.toByte()
        b[12] = w.toByte(); b[13] = (w shr 8).toByte(); b[14] = h.toByte(); b[15] = (h shr 8).toByte()
        b[16] = bpp.toByte(); b[17] = desc.toByte()
        return b
    }

    @Test
    fun tga32BottomUp() {
        // default origin is bottom-left: first stored row is the bottom row
        val px = byteArrayOf(
            // bottom row: BGRA
            0, 0, 255.toByte(), 255.toByte(),   // red
            0, 255.toByte(), 0, 255.toByte(),   // green
            // top row
            255.toByte(), 0, 0, 128.toByte(),   // blue, a=128
            0, 0, 0, 0,
        )
        val img = TgaDecoder.decode(cat(tgaHeader(2, 2, 2, 32, 8), px))
        assertEquals(0x0000FF80, img.pixel(0, 0))
        assertEquals(0xFF0000FF.toInt(), img.pixel(0, 1))
        assertEquals(0x00FF00FF, img.pixel(1, 1))
    }

    @Test
    fun tga24TopDown() {
        val px = byteArrayOf(0, 0, 255.toByte(), 0, 255.toByte(), 0)
        val img = TgaDecoder.decode(cat(tgaHeader(2, 2, 1, 24, 0x20), px))
        assertEquals(0xFF0000FF.toInt(), img.pixel(0, 0))
        assertEquals(0x00FF00FF, img.pixel(1, 0))
    }

    @Test
    fun tgaRightToLeft() {
        val px = byteArrayOf(0, 0, 255.toByte(), 0, 255.toByte(), 0)
        val img = TgaDecoder.decode(cat(tgaHeader(2, 2, 1, 24, 0x30), px))
        assertEquals(0xFF0000FF.toInt(), img.pixel(1, 0))
    }

    @Test
    fun tgaRle24() {
        // 4x1 top-down: run of 3 red, raw packet of 1 blue
        val data = byteArrayOf(
            (0x80 or 2).toByte(), 0, 0, 255.toByte(),
            0, 255.toByte(), 0, 0,
        )
        val img = TgaDecoder.decode(cat(tgaHeader(10, 4, 1, 24, 0x20), data))
        for (x in 0..2) assertEquals(0xFF0000FF.toInt(), img.pixel(x, 0))
        assertEquals(0x0000FFFF, img.pixel(3, 0))
    }

    @Test
    fun tgaRle32Alpha() {
        val data = byteArrayOf((0x80 or 1).toByte(), 1, 2, 3, 4)
        val img = TgaDecoder.decode(cat(tgaHeader(10, 2, 1, 32, 0x28), data))
        assertEquals(0x03020104, img.pixel(0, 0))
        assertEquals(0x03020104, img.pixel(1, 0))
    }

    @Test
    fun tgaGrey() {
        val img = TgaDecoder.decode(cat(tgaHeader(3, 1, 1, 8, 0x20), byteArrayOf(77)))
        assertEquals(0x4D4D4DFF, img.pixel(0, 0))
        assertNotNull(img.toPixmapSizeCheck())
    }

    private fun ImageData.toPixmapSizeCheck(): Int? = if (byteSize == width * height * 4) byteSize else null

    @Test
    fun imageDataSizeGuard() {
        assertTrue(runCatching { ImageData(2, 2, ByteArray(3)) }.isFailure)
    }
}
