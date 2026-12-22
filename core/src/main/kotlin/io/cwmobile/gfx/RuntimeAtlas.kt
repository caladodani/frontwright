package io.cwmobile.gfx

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.glutils.FrameBuffer
import com.badlogic.gdx.math.Matrix4

/**
 * A texture atlas assembled in GPU memory at runtime: sub-images of the user's own textures (flags, counter frames,
 * NATO symbols, font glyphs) are copied into one framebuffer texture, so many different sprites can be drawn by a single
 * SpriteBatch run without texture switches, which keeps the draw order (z-order) of overlapping objects correct.
 * Nothing is ever written to disk or to the repo; the atlas lives and dies with the GL context.
 *
 * Regions use the batch.draw(texture, x, y, w, h, u, v, u2, v2) convention: (u, v) is sampled at the bottom-left of the
 * upright image and (u2, v2) at the top-right.
 */
class RuntimeAtlas(private val size: Int = 1024) {
    class Reg(val u: Float, val v: Float, val u2: Float, val v2: Float, val w: Int, val h: Int)

    private var fb: FrameBuffer? = null
    private var batch: SpriteBatch? = null
    private val regs = HashMap<String, Reg>()
    private var cx = 0
    private var cy = 0
    private var rowH = 0
    private val proj = Matrix4()
    var full = false
        private set

    val texture: Texture? get() = fb?.colorBufferTexture
    val count: Int get() = regs.size

    fun get(key: String): Reg? = regs[key]

    /**
     * Copy the part of [src] between (u, v) (bottom-left of the upright image) and (u2, v2) (top-right) into the atlas under
     * [key]. [w] x [h] is the size of that part in source pixels. Returns null when the atlas is full.
     */
    fun add(key: String, src: Texture, u: Float, v: Float, u2: Float, v2: Float, w: Int, h: Int): Reg? {
        regs[key]?.let { return it }
        if (full || w <= 0 || h <= 0) return null
        val pad = 2
        if (cx + w + pad > size) { cx = 0; cy += rowH + pad; rowH = 0 }
        if (cy + h + pad > size || w + pad > size) { full = true; Gdx.app.log("CwMobile", "runtime atlas full (${regs.size} regions)"); return null }
        val f = fb ?: FrameBuffer(Pixmap.Format.RGBA8888, size, size, false).also {
            it.colorBufferTexture.setFilter(Texture.TextureFilter.Linear, Texture.TextureFilter.Linear)
            it.colorBufferTexture.setWrap(Texture.TextureWrap.ClampToEdge, Texture.TextureWrap.ClampToEdge)
            fb = it
            it.begin(); Gdx.gl.glClearColor(0f, 0f, 0f, 0f); Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT); it.end()
        }
        val b = batch ?: SpriteBatch(8).also { batch = it }
        f.begin()
        proj.setToOrtho2D(0f, 0f, size.toFloat(), size.toFloat())
        b.projectionMatrix = proj
        b.disableBlending() // copy texels as they are (straight alpha), so drawing the atlas later blends like the original
        b.begin()
        b.draw(src, cx.toFloat(), cy.toFloat(), w.toFloat(), h.toFloat(), u, v, u2, v2)
        b.end()
        f.end()
        val inv = 1f / size
        val half = 0.5f * inv // stay half a texel inside the cell so neighbours do not bleed in
        val r = Reg((cx) * inv + half, (cy) * inv + half, (cx + w) * inv - half, (cy + h) * inv - half, w, h)
        regs[key] = r
        cx += w + pad
        if (h > rowH) rowH = h
        return r
    }

    /** Forget everything (GL context lost or screen torn down); regions are re-added on demand. */
    fun clear() {
        regs.clear(); cx = 0; cy = 0; rowH = 0; full = false
        fb?.dispose(); fb = null
    }

    fun dispose() {
        clear()
        batch?.dispose(); batch = null
    }
}
