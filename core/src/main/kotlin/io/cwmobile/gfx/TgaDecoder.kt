package io.cwmobile.gfx

/** Truevision TGA: uncompressed (2) and RLE (10) true colour 16/24/32 bit, 8-bit grey and palette; both orientations. */
object TgaDecoder {
    fun decode(b: ByteArray): ImageData {
        if (b.size < 18) throw ImageFormatException("TGA too short")
        val idLen = b[0].toInt() and 0xFF
        val cmapType = b[1].toInt() and 0xFF
        val type = b[2].toInt() and 0xFF
        val cmapLen = u16(b, 5)
        val cmapBits = b[7].toInt() and 0xFF
        val w = u16(b, 12)
        val h = u16(b, 14)
        val bpp = b[16].toInt() and 0xFF
        val desc = b[17].toInt() and 0xFF
        val topDown = desc and 0x20 != 0
        val rightToLeft = desc and 0x10 != 0
        if (w <= 0 || h <= 0) throw ImageFormatException("TGA bad size ${w}x$h")
        val rle = type >= 9
        val base = if (rle) type - 8 else type
        if (base != 1 && base != 2 && base != 3) throw ImageFormatException("TGA type $type unsupported")
        if (base == 2 && bpp != 24 && bpp != 32 && bpp != 16) throw ImageFormatException("TGA bpp $bpp unsupported")
        if (base == 3 && bpp != 8) throw ImageFormatException("TGA grey bpp $bpp unsupported")
        if (base == 1 && bpp != 8) throw ImageFormatException("TGA palette bpp $bpp unsupported")
        val bytesPer = (bpp + 7) / 8
        var pos = 18 + idLen
        var palette: ByteArray? = null
        if (cmapType == 1) {
            val entry = (cmapBits + 7) / 8
            if (pos + cmapLen * entry > b.size) throw ImageFormatException("TGA palette truncated")
            palette = b.copyOfRange(pos, pos + cmapLen * entry)
            pos += cmapLen * entry
        }
        val raw = ByteArray(w * h * bytesPer)
        if (!rle) {
            val n = maxOf(0, minOf(raw.size, b.size - pos))
            System.arraycopy(b, pos, raw, 0, n)
        } else {
            var o = 0
            while (o < raw.size && pos < b.size) {
                val hd = b[pos++].toInt() and 0xFF
                val cnt = (hd and 0x7F) + 1
                if (hd and 0x80 != 0) {
                    if (pos + bytesPer > b.size) break
                    for (i in 0 until cnt) {
                        if (o + bytesPer > raw.size) break
                        System.arraycopy(b, pos, raw, o, bytesPer); o += bytesPer
                    }
                    pos += bytesPer
                } else {
                    val n = minOf(cnt * bytesPer, raw.size - o, b.size - pos)
                    System.arraycopy(b, pos, raw, o, n); o += n; pos += n
                }
            }
        }
        val out = ByteArray(w * h * 4)
        val e = (cmapBits + 7) / 8
        for (y in 0 until h) {
            val dstY = if (topDown) y else h - 1 - y
            for (x in 0 until w) {
                val dstX = if (rightToLeft) w - 1 - x else x
                val s = (y * w + x) * bytesPer
                val d = (dstY * w + dstX) * 4
                when {
                    base == 3 -> { val l = raw[s]; out[d] = l; out[d + 1] = l; out[d + 2] = l; out[d + 3] = -1 }
                    base == 1 -> {
                        val p = palette ?: throw ImageFormatException("TGA missing palette")
                        val q = (raw[s].toInt() and 0xFF) * e
                        if (q + e <= p.size && e >= 3) {
                            out[d] = p[q + 2]; out[d + 1] = p[q + 1]; out[d + 2] = p[q]
                            out[d + 3] = if (e == 4) p[q + 3] else -1
                        }
                    }
                    bpp == 16 -> {
                        val v = (raw[s].toInt() and 0xFF) or (raw[s + 1].toInt() and 0xFF shl 8)
                        out[d] = c5(v shr 10); out[d + 1] = c5(v shr 5); out[d + 2] = c5(v)
                        out[d + 3] = if (v and 0x8000 != 0 || (desc and 0x0F) == 0) -1 else 0
                    }
                    else -> {
                        out[d] = raw[s + 2]; out[d + 1] = raw[s + 1]; out[d + 2] = raw[s]
                        out[d + 3] = if (bpp == 32) raw[s + 3] else -1
                    }
                }
            }
        }
        return ImageData(w, h, out)
    }

    private fun u16(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or (b[o + 1].toInt() and 0xFF shl 8)
    private fun c5(v: Int): Byte { val c = v and 31; return ((c shl 3) or (c shr 2)).toByte() }
}
