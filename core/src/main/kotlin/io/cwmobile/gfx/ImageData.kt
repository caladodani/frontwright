package io.cwmobile.gfx

import com.badlogic.gdx.graphics.Pixmap
import java.nio.ByteBuffer

/** Decoded image: tightly packed RGBA8888, row 0 is the TOP row. */
class ImageData(val width: Int, val height: Int, val rgba: ByteArray) {
    init {
        require(rgba.size >= width * height * 4) { "pixel buffer too small" }
    }

    val byteSize: Int get() = width * height * 4

    /** Packed 0xRRGGBBAA. */
    fun pixel(x: Int, y: Int): Int {
        val i = (y * width + x) * 4
        return (rgba[i].toInt() and 0xFF shl 24) or (rgba[i + 1].toInt() and 0xFF shl 16) or
            (rgba[i + 2].toInt() and 0xFF shl 8) or (rgba[i + 3].toInt() and 0xFF)
    }

    /** Copy to a new RGBA8888 Pixmap (caller disposes). */
    fun toPixmap(): Pixmap {
        val pm = Pixmap(width, height, Pixmap.Format.RGBA8888)
        val buf: ByteBuffer = pm.pixels
        buf.clear()
        buf.put(rgba, 0, width * height * 4)
        buf.position(0)
        return pm
    }
}

/** Thrown for malformed or unsupported image data. */
class ImageFormatException(msg: String) : Exception(msg)
