package io.cwmobile.gfx

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Block-compressed formats we can upload directly (S3TC). */
enum class BlockFormat(val blockBytes: Int, val glInternal: Int) {
    DXT1(8, 0x83F1),   // GL_COMPRESSED_RGBA_S3TC_DXT1_EXT
    DXT3(16, 0x83F2),
    DXT5(16, 0x83F3),
}

/**
 * Parsed DDS container. Holds the raw file bytes and the layout of every mip level.
 * Supports DXT1/3/5 (also via DX10 header BC1/2/3), uncompressed RGB(A)/XRGB at 8/16/24/32 bit with arbitrary masks,
 * luminance and alpha-only.
 */
class DdsFile private constructor(
    val width: Int,
    val height: Int,
    val block: BlockFormat?,
    private val data: ByteArray,
    private val levelOffsets: IntArray,
    private val levelSizes: IntArray,
    private val bytesPerPixel: Int,
    private val rMask: Int, private val gMask: Int, private val bMask: Int, private val aMask: Int,
    private val luminance: Boolean,
    private val alphaOnly: Boolean,
) {
    val levelCount: Int get() = levelOffsets.size
    val isCompressed: Boolean get() = block != null

    fun levelWidth(level: Int) = maxOf(1, width shr level)
    fun levelHeight(level: Int) = maxOf(1, height shr level)
    fun levelSize(level: Int) = levelSizes[level]
    fun levelOffset(level: Int) = levelOffsets[level]
    fun rawData(): ByteArray = data

    /** Direct buffer with the compressed bytes of [level] (for glCompressedTexImage2D). */
    fun levelBuffer(level: Int): ByteBuffer {
        val bb = ByteBuffer.allocateDirect(levelSizes[level]).order(ByteOrder.nativeOrder())
        bb.put(data, levelOffsets[level], levelSizes[level]); bb.position(0)
        return bb
    }

    /** GPU bytes when uploaded compressed, from [fromLevel] down. */
    fun compressedBytes(fromLevel: Int = 0): Int = (fromLevel until levelCount).sumOf { levelSizes[it] }

    /** Decode a level to RGBA8888 on the CPU. */
    fun decode(level: Int = 0): ImageData {
        val w = levelWidth(level)
        val h = levelHeight(level)
        val off = levelOffsets[level]
        return if (block != null) decodeBlocks(w, h, off) else decodeRaw(w, h, off)
    }

    // ---------------- raw ----------------

    private fun decodeRaw(w: Int, h: Int, off: Int): ImageData {
        val out = ByteArray(w * h * 4)
        val bpp = bytesPerPixel
        var s = off
        var d = 0
        val rs = shiftOf(rMask); val gs = shiftOf(gMask); val bs = shiftOf(bMask); val asft = shiftOf(aMask)
        val rm = maxOf(1, rMask ushr rs); val gm = maxOf(1, gMask ushr gs); val bm = maxOf(1, bMask ushr bs); val am = maxOf(1, aMask ushr asft)
        for (i in 0 until w * h) {
            var v = 0
            for (k in 0 until bpp) v = v or ((data[s + k].toInt() and 0xFF) shl (8 * k))
            s += bpp
            if (alphaOnly) {
                out[d] = -1; out[d + 1] = -1; out[d + 2] = -1
                out[d + 3] = scale((v and aMask) ushr asft, am).toByte()
            } else if (luminance) {
                val l = scale((v and rMask) ushr rs, rm).toByte()
                out[d] = l; out[d + 1] = l; out[d + 2] = l
                out[d + 3] = if (aMask != 0) scale((v and aMask) ushr asft, am).toByte() else -1
            } else {
                out[d] = scale((v and rMask) ushr rs, rm).toByte()
                out[d + 1] = scale((v and gMask) ushr gs, gm).toByte()
                out[d + 2] = scale((v and bMask) ushr bs, bm).toByte()
                out[d + 3] = if (aMask != 0) scale((v and aMask) ushr asft, am).toByte() else -1
            }
            d += 4
        }
        return ImageData(w, h, out)
    }

    private fun shiftOf(mask: Int) = if (mask == 0) 0 else Integer.numberOfTrailingZeros(mask)
    private fun scale(v: Int, max: Int): Int = if (max == 255) v else (v * 255 + max / 2) / max

    // ---------------- DXT ----------------

    private fun decodeBlocks(w: Int, h: Int, off: Int): ImageData {
        val out = ByteArray(w * h * 4)
        val bw = (w + 3) / 4
        val bh = (h + 3) / 4
        val bb = block!!
        var s = off
        val alpha = IntArray(16)
        val pal = IntArray(12)
        val ap = IntArray(8)
        for (by in 0 until bh) for (bx in 0 until bw) {
            var colorOff = s
            when (bb) {
                BlockFormat.DXT1 -> {}
                BlockFormat.DXT3 -> {
                    for (i in 0 until 8) {
                        val v = data[s + i].toInt() and 0xFF
                        alpha[i * 2] = (v and 15) * 17
                        alpha[i * 2 + 1] = (v shr 4) * 17
                    }
                    colorOff = s + 8
                }
                BlockFormat.DXT5 -> {
                    val a0 = data[s].toInt() and 0xFF
                    val a1 = data[s + 1].toInt() and 0xFF
                    ap[0] = a0; ap[1] = a1
                    if (a0 > a1) {
                        for (i in 1..6) ap[i + 1] = ((7 - i) * a0 + i * a1) / 7
                    } else {
                        for (i in 1..4) ap[i + 1] = ((5 - i) * a0 + i * a1) / 5
                        ap[6] = 0; ap[7] = 255
                    }
                    var bits = 0L
                    for (i in 0 until 6) bits = bits or ((data[s + 2 + i].toLong() and 0xFF) shl (8 * i))
                    for (i in 0 until 16) alpha[i] = ap[((bits shr (3 * i)) and 7).toInt()]
                    colorOff = s + 8
                }
            }
            val c0 = (data[colorOff].toInt() and 0xFF) or (data[colorOff + 1].toInt() and 0xFF shl 8)
            val c1 = (data[colorOff + 2].toInt() and 0xFF) or (data[colorOff + 3].toInt() and 0xFF shl 8)
            val r0 = ((c0 shr 11) and 31).let { (it shl 3) or (it shr 2) }
            val g0 = ((c0 shr 5) and 63).let { (it shl 2) or (it shr 4) }
            val b0 = (c0 and 31).let { (it shl 3) or (it shr 2) }
            val r1 = ((c1 shr 11) and 31).let { (it shl 3) or (it shr 2) }
            val g1 = ((c1 shr 5) and 63).let { (it shl 2) or (it shr 4) }
            val b1 = (c1 and 31).let { (it shl 3) or (it shr 2) }
            pal[0] = r0; pal[1] = g0; pal[2] = b0
            pal[3] = r1; pal[4] = g1; pal[5] = b1
            val transparent3 = bb == BlockFormat.DXT1 && c0 <= c1
            if (!transparent3) {
                pal[6] = (2 * r0 + r1) / 3; pal[7] = (2 * g0 + g1) / 3; pal[8] = (2 * b0 + b1) / 3
                pal[9] = (r0 + 2 * r1) / 3; pal[10] = (g0 + 2 * g1) / 3; pal[11] = (b0 + 2 * b1) / 3
            } else {
                pal[6] = (r0 + r1) / 2; pal[7] = (g0 + g1) / 2; pal[8] = (b0 + b1) / 2
                pal[9] = 0; pal[10] = 0; pal[11] = 0
            }
            val idxBits = (data[colorOff + 4].toInt() and 0xFF) or (data[colorOff + 5].toInt() and 0xFF shl 8) or
                (data[colorOff + 6].toInt() and 0xFF shl 16) or (data[colorOff + 7].toInt() and 0xFF shl 24)
            for (py in 0 until 4) for (px in 0 until 4) {
                val x = bx * 4 + px
                val y = by * 4 + py
                if (x >= w || y >= h) continue
                val i = py * 4 + px
                val ci = (idxBits ushr (2 * i)) and 3
                val d = (y * w + x) * 4
                out[d] = pal[ci * 3].toByte(); out[d + 1] = pal[ci * 3 + 1].toByte(); out[d + 2] = pal[ci * 3 + 2].toByte()
                out[d + 3] = when (bb) {
                    BlockFormat.DXT1 -> if (transparent3 && ci == 3) 0 else -1
                    else -> alpha[i].toByte()
                }
            }
            s += bb.blockBytes
        }
        return ImageData(w, h, out)
    }

    companion object {
        private const val DDPF_ALPHAPIXELS = 0x1
        private const val DDPF_ALPHA = 0x2
        private const val DDPF_FOURCC = 0x4
        private const val DDPF_RGB = 0x40
        private const val DDPF_LUMINANCE = 0x20000

        fun fourCC(s: String) = s[0].code or (s[1].code shl 8) or (s[2].code shl 16) or (s[3].code shl 24)

        fun parse(bytes: ByteArray): DdsFile {
            if (bytes.size < 128) throw ImageFormatException("DDS too short")
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if (bb.getInt(0) != 0x20534444) throw ImageFormatException("not a DDS file")
            val height = bb.getInt(12)
            val width = bb.getInt(16)
            var mips = bb.getInt(28)
            if (mips < 1) mips = 1
            if (width <= 0 || height <= 0 || width > 16384 || height > 16384) throw ImageFormatException("DDS bad size")
            val pfFlags = bb.getInt(80)
            val cc = bb.getInt(84)
            val bits = bb.getInt(88)
            val rm = bb.getInt(92); val gm = bb.getInt(96); val bm = bb.getInt(100); val am = bb.getInt(104)
            var dataStart = 128
            var block: BlockFormat? = null
            if (pfFlags and DDPF_FOURCC != 0) {
                block = when (cc) {
                    fourCC("DXT1") -> BlockFormat.DXT1
                    fourCC("DXT3") -> BlockFormat.DXT3
                    fourCC("DXT5") -> BlockFormat.DXT5
                    fourCC("DX10") -> {
                        if (bytes.size < 148) throw ImageFormatException("DDS DX10 header truncated")
                        dataStart = 148
                        when (bb.getInt(128)) {
                            70, 71, 72 -> BlockFormat.DXT1
                            73, 74, 75 -> BlockFormat.DXT3
                            76, 77, 78 -> BlockFormat.DXT5
                            else -> throw ImageFormatException("DX10 format ${bb.getInt(128)} unsupported")
                        }
                    }
                    else -> throw ImageFormatException("DDS fourCC 0x${Integer.toHexString(cc)} unsupported")
                }
            }
            var bpp = 0
            var lum = false
            var alphaOnly = false
            val rMask = rm; val gMask = gm; val bMask = bm; var aMask = am
            var rOut = rMask
            if (block == null) {
                bpp = bits / 8
                if (bpp < 1 || bpp > 4) throw ImageFormatException("DDS $bits bpp unsupported")
                when {
                    pfFlags and DDPF_LUMINANCE != 0 -> {
                        lum = true
                        if (rOut == 0) rOut = if (bits >= 32) -1 else (1 shl bits) - 1
                    }
                    pfFlags and DDPF_ALPHA != 0 && pfFlags and DDPF_RGB == 0 -> {
                        alphaOnly = true
                        if (aMask == 0) aMask = if (bits >= 32) -1 else (1 shl bits) - 1
                    }
                    pfFlags and DDPF_RGB != 0 -> if (pfFlags and DDPF_ALPHAPIXELS == 0) aMask = 0
                    else -> throw ImageFormatException("DDS pixel format flags 0x${Integer.toHexString(pfFlags)} unsupported")
                }
            }
            val offsets = IntArray(mips)
            val sizes = IntArray(mips)
            var pos = dataStart
            var count = 0
            for (l in 0 until mips) {
                val w = maxOf(1, width shr l)
                val h = maxOf(1, height shr l)
                val size = if (block != null) ((w + 3) / 4) * ((h + 3) / 4) * block.blockBytes else w * h * bpp
                if (pos + size > bytes.size) break
                offsets[l] = pos; sizes[l] = size
                pos += size; count++
            }
            if (count == 0) throw ImageFormatException("DDS truncated")
            return DdsFile(
                width, height, block, bytes,
                offsets.copyOf(count), sizes.copyOf(count), bpp, rOut, gMask, bMask, aMask, lum, alphaOnly,
            )
        }
    }
}
