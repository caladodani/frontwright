package io.cwmobile.map

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream

/** Header facts of a decoded BMP. */
class BmpInfo(val width: Int, val height: Int, val bitsPerPixel: Int, val topDown: Boolean)

/** Fully decoded image: [rgb] holds 0xRRGGBB per pixel, row 0 = top row. */
class BmpImage(val width: Int, val height: Int, val rgb: IntArray) {
    fun at(x: Int, y: Int): Int = rgb[y * width + x]
}

/**
 * Minimal streaming BMP decoder (uncompressed 8/24/32 bpp, BITMAPINFOHEADER or larger).
 * Rows are delivered one at a time so a 5632x2048 file never needs a full RGB copy in memory.
 * Written from scratch so the engine does not depend on Pixmap/platform image decoders for huge files.
 */
object BmpReader {

    /** Decode [input] (with [rawIndices], 8 bpp files deliver palette indices instead of colours), calling [sink] once per row with the top-down row index and 0xRRGGBB pixels (array reused). */
    fun read(input: InputStream, onHeader: (BmpInfo) -> Unit = {}, rawIndices: Boolean = false, sink: (y: Int, rgb: IntArray) -> Unit): BmpInfo {
        val din = DataInputStream(if (input is BufferedInputStream) input else BufferedInputStream(input, 1 shl 16))
        val fileHeader = ByteArray(14)
        din.readFully(fileHeader)
        if (fileHeader[0] != 'B'.code.toByte() || fileHeader[1] != 'M'.code.toByte()) throw IOException("Not a BMP file")
        val dataOffset = le32(fileHeader, 10)

        val sizeBytes = ByteArray(4)
        din.readFully(sizeBytes)
        val dibSize = le32(sizeBytes, 0)
        if (dibSize < 40) throw IOException("Unsupported BMP header size $dibSize")
        val dib = ByteArray(dibSize)
        System.arraycopy(sizeBytes, 0, dib, 0, 4)
        din.readFully(dib, 4, dibSize - 4)

        val width = le32(dib, 4)
        val rawHeight = le32(dib, 8)
        val bpp = le16(dib, 14)
        val compression = le32(dib, 16)
        val colorsUsed = le32(dib, 32)
        if (width <= 0 || rawHeight == 0) throw IOException("Bad BMP dimensions ${width}x$rawHeight")
        if (compression != 0 && compression != 3) throw IOException("Compressed BMP not supported ($compression)")
        if (bpp != 8 && bpp != 24 && bpp != 32) throw IOException("Unsupported BMP depth $bpp")
        val topDown = rawHeight < 0
        val height = if (topDown) -rawHeight else rawHeight

        var consumed = 14L + dibSize
        var palette: IntArray? = null
        if (bpp == 8) {
            val n = if (colorsUsed > 0) colorsUsed else 256
            val pb = ByteArray(n * 4)
            // With BITMAPINFOHEADER+bitfields the palette still follows the header; read what the offset allows.
            din.readFully(pb)
            consumed += pb.size
            palette = IntArray(n) { i -> (pb[i * 4 + 2].toInt() and 0xFF shl 16) or (pb[i * 4 + 1].toInt() and 0xFF shl 8) or (pb[i * 4].toInt() and 0xFF) }
        }
        var toSkip = dataOffset - consumed
        while (toSkip > 0) {
            val s = din.skip(toSkip)
            if (s <= 0) { if (din.read() < 0) throw EOFException(); toSkip-- } else toSkip -= s
        }

        val stride = ((width.toLong() * bpp + 31) / 32 * 4).toInt()
        val info = BmpInfo(width, height, bpp, topDown)
        onHeader(info)
        val raw = ByteArray(stride)
        val row = IntArray(width)
        for (i in 0 until height) {
            din.readFully(raw)
            when (bpp) {
                24 -> {
                    var p = 0
                    for (x in 0 until width) {
                        row[x] = (raw[p + 2].toInt() and 0xFF shl 16) or (raw[p + 1].toInt() and 0xFF shl 8) or (raw[p].toInt() and 0xFF)
                        p += 3
                    }
                }
                32 -> {
                    var p = 0
                    for (x in 0 until width) {
                        row[x] = (raw[p + 2].toInt() and 0xFF shl 16) or (raw[p + 1].toInt() and 0xFF shl 8) or (raw[p].toInt() and 0xFF)
                        p += 4
                    }
                }
                else -> {
                    val pal = palette!!
                    for (x in 0 until width) {
                        val idx = raw[x].toInt() and 0xFF
                        row[x] = if (rawIndices) idx else if (idx < pal.size) pal[idx] else 0
                    }
                }
            }
            sink(if (topDown) i else height - 1 - i, row)
        }
        return info
    }

    fun read(file: File, onHeader: (BmpInfo) -> Unit = {}, rawIndices: Boolean = false, sink: (y: Int, rgb: IntArray) -> Unit): BmpInfo =
        file.inputStream().use { read(it, onHeader, rawIndices, sink) }

    /** Convenience for small files and tests: decode everything into one array. */
    fun readAll(input: InputStream): BmpImage {
        val rows = ArrayList<Pair<Int, IntArray>>()
        val info = read(input) { y, rgb -> rows.add(y to rgb.copyOf()) }
        val arr = IntArray(info.width * info.height)
        for ((y, r) in rows) System.arraycopy(r, 0, arr, y * info.width, info.width)
        return BmpImage(info.width, info.height, arr)
    }

    fun readAll(file: File): BmpImage = file.inputStream().use { readAll(it) }

    private fun le16(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or (b[o + 1].toInt() and 0xFF shl 8)
    private fun le32(b: ByteArray, o: Int) =
        (b[o].toInt() and 0xFF) or (b[o + 1].toInt() and 0xFF shl 8) or (b[o + 2].toInt() and 0xFF shl 16) or (b[o + 3].toInt() and 0xFF shl 24)
}
