package io.cwmobile.gfx

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.graphics.glutils.FrameBuffer
import com.badlogic.gdx.math.Affine2
import com.badlogic.gdx.math.Matrix4

/**
 * A SpriteBatch that can "record" a pass: in record mode nothing is drawn, every draw call only folds its arguments (texture,
 * geometry, colour, transform) into a running signature and grows a bounding box in screen pixels. [LayerCache] uses that to
 * tell whether a user interface layer looks exactly like the one drawn last frame.
 */
class CachingBatch(size: Int = 2000) : SpriteBatch(size) {
    var recording = false
    var signature = 0L
        private set
    private var minX = 0f; private var minY = 0f; private var maxX = 0f; private var maxY = 0f
    private val comb = Matrix4()
    private var combDirty = true

    fun resetRecord() { signature = 1469598103934665603L; minX = Float.MAX_VALUE; minY = Float.MAX_VALUE; maxX = -Float.MAX_VALUE; maxY = -Float.MAX_VALUE; combDirty = true }

    /** Bounding box of everything recorded, in screen pixels (y up), or null when nothing was drawn. */
    fun bounds(): FloatArray? = if (minX > maxX) null else floatArrayOf(minX, minY, maxX, maxY)

    private fun mix(v: Int) { signature = (signature xor v.toLong()) * 1099511628211L }
    private fun mix(f: Float) = mix(java.lang.Float.floatToRawIntBits(f))

    override fun setProjectionMatrix(projection: Matrix4) {
        super.setProjectionMatrix(projection); combDirty = true
        if (recording) { val v = projection.`val`; mix(v[Matrix4.M00]); mix(v[Matrix4.M11]); mix(v[Matrix4.M03]); mix(v[Matrix4.M13]); mix(Gdx.graphics.width); mix(Gdx.graphics.height) }
    }
    override fun setTransformMatrix(transform: Matrix4) { super.setTransformMatrix(transform); combDirty = true }

    /** Fold a world-space rectangle into the bounding box (through transform and projection to pixels). */
    private fun box(x0: Float, y0: Float, x1: Float, y1: Float) {
        if (combDirty) { comb.set(projectionMatrix).mul(transformMatrix); combDirty = false }
        val v = comb.`val`
        val w = Gdx.graphics.width * 0.5f; val h = Gdx.graphics.height * 0.5f
        for (i in 0 until 4) {
            val x = if (i and 1 == 0) x0 else x1
            val y = if (i and 2 == 0) y0 else y1
            val cw = v[Matrix4.M30] * x + v[Matrix4.M31] * y + v[Matrix4.M33]
            val inv = if (cw != 0f) 1f / cw else 1f
            val px = ((v[Matrix4.M00] * x + v[Matrix4.M01] * y + v[Matrix4.M03]) * inv + 1f) * w
            val py = ((v[Matrix4.M10] * x + v[Matrix4.M11] * y + v[Matrix4.M13]) * inv + 1f) * h
            if (px < minX) minX = px; if (px > maxX) maxX = px
            if (py < minY) minY = py; if (py > maxY) maxY = py
        }
    }

    private fun rec(t: Texture, x: Float, y: Float, w: Float, h: Float, a: Float, b: Float, c: Float, d: Float) {
        mix(t.textureObjectHandle); mix(x); mix(y); mix(w); mix(h); mix(a); mix(b); mix(c); mix(d); mix(packedColor)
        val tm = transformMatrix.`val`
        mix(tm[Matrix4.M00]); mix(tm[Matrix4.M03]); mix(tm[Matrix4.M13])
        box(x, y, x + w, y + h)
    }

    override fun draw(texture: Texture, spriteVertices: FloatArray, offset: Int, count: Int) {
        if (!recording) { super.draw(texture, spriteVertices, offset, count); return }
        mix(texture.textureObjectHandle)
        val tm = transformMatrix.`val`
        mix(tm[Matrix4.M00]); mix(tm[Matrix4.M03]); mix(tm[Matrix4.M13])
        var i = offset
        val end = offset + count
        var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
        while (i + 1 < end) {
            val x = spriteVertices[i]; val y = spriteVertices[i + 1]
            mix(x); mix(y); mix(spriteVertices[i + 2]); mix(spriteVertices[i + 3]); mix(spriteVertices[i + 4])
            if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y
            i += 5
        }
        if (x0 <= x1) box(x0, y0, x1, y1)
    }

    override fun draw(texture: Texture, x: Float, y: Float, width: Float, height: Float, u: Float, v: Float, u2: Float, v2: Float) {
        if (!recording) super.draw(texture, x, y, width, height, u, v, u2, v2) else rec(texture, x, y, width, height, u, v, u2, v2)
    }

    override fun draw(texture: Texture, x: Float, y: Float, width: Float, height: Float) {
        if (!recording) super.draw(texture, x, y, width, height) else rec(texture, x, y, width, height, 0f, 0f, 1f, 1f)
    }

    override fun draw(texture: Texture, x: Float, y: Float) {
        if (!recording) super.draw(texture, x, y) else rec(texture, x, y, texture.width.toFloat(), texture.height.toFloat(), 0f, 0f, 2f, 2f)
    }

    override fun draw(texture: Texture, x: Float, y: Float, srcX: Int, srcY: Int, srcWidth: Int, srcHeight: Int) {
        if (!recording) super.draw(texture, x, y, srcX, srcY, srcWidth, srcHeight)
        else rec(texture, x, y, srcWidth.toFloat(), srcHeight.toFloat(), srcX.toFloat(), srcY.toFloat(), 3f, 3f)
    }

    override fun draw(texture: Texture, x: Float, y: Float, width: Float, height: Float, srcX: Int, srcY: Int, srcWidth: Int, srcHeight: Int, flipX: Boolean, flipY: Boolean) {
        if (!recording) super.draw(texture, x, y, width, height, srcX, srcY, srcWidth, srcHeight, flipX, flipY)
        else { rec(texture, x, y, width, height, srcX.toFloat(), srcY.toFloat(), srcWidth.toFloat(), srcHeight.toFloat()); mix(if (flipX) 1 else 0); mix(if (flipY) 1 else 0) }
    }

    override fun draw(texture: Texture, x: Float, y: Float, originX: Float, originY: Float, width: Float, height: Float, scaleX: Float, scaleY: Float, rotation: Float, srcX: Int, srcY: Int, srcWidth: Int, srcHeight: Int, flipX: Boolean, flipY: Boolean) {
        if (!recording) super.draw(texture, x, y, originX, originY, width, height, scaleX, scaleY, rotation, srcX, srcY, srcWidth, srcHeight, flipX, flipY)
        else {
            rec(texture, x, y, width * scaleX, height * scaleY, srcX.toFloat(), srcY.toFloat(), srcWidth.toFloat(), srcHeight.toFloat())
            mix(rotation); mix(originX); mix(originY); mix(if (flipX) 1 else 0); mix(if (flipY) 1 else 0)
            // rotation can move corners outside the plain rectangle
            if (rotation != 0f) box(x - width - height, y - width - height, x + 2 * (width + height), y + 2 * (width + height))
        }
    }

    private fun recRegion(r: TextureRegion, x: Float, y: Float, w: Float, h: Float) = rec(r.texture, x, y, w, h, r.u, r.v, r.u2, r.v2)

    override fun draw(region: TextureRegion, x: Float, y: Float) {
        if (!recording) super.draw(region, x, y) else recRegion(region, x, y, region.regionWidth.toFloat(), region.regionHeight.toFloat())
    }

    override fun draw(region: TextureRegion, x: Float, y: Float, width: Float, height: Float) {
        if (!recording) super.draw(region, x, y, width, height) else recRegion(region, x, y, width, height)
    }

    override fun draw(region: TextureRegion, x: Float, y: Float, originX: Float, originY: Float, width: Float, height: Float, scaleX: Float, scaleY: Float, rotation: Float) {
        if (!recording) super.draw(region, x, y, originX, originY, width, height, scaleX, scaleY, rotation)
        else { recRegion(region, x, y, width * scaleX, height * scaleY); mix(rotation); if (rotation != 0f) box(x - width - height, y - width - height, x + 2 * (width + height), y + 2 * (width + height)) }
    }

    override fun draw(region: TextureRegion, x: Float, y: Float, originX: Float, originY: Float, width: Float, height: Float, scaleX: Float, scaleY: Float, rotation: Float, clockwise: Boolean) {
        if (!recording) super.draw(region, x, y, originX, originY, width, height, scaleX, scaleY, rotation, clockwise)
        else { recRegion(region, x, y, width * scaleX, height * scaleY); mix(rotation); mix(if (clockwise) 1 else 0); if (rotation != 0f) box(x - width - height, y - width - height, x + 2 * (width + height), y + 2 * (width + height)) }
    }

    override fun draw(region: TextureRegion, width: Float, height: Float, transform: Affine2) {
        if (!recording) super.draw(region, width, height, transform)
        else {
            recRegion(region, 0f, 0f, width, height)
            mix(transform.m00); mix(transform.m01); mix(transform.m02); mix(transform.m10); mix(transform.m11); mix(transform.m12)
            val s = width + height
            box(transform.m02 - s * 2, transform.m12 - s * 2, transform.m02 + s * 2, transform.m12 + s * 2)
        }
    }
}

/**
 * Draws a user interface layer through a [CachingBatch] and keeps the result in a framebuffer: each frame the layer is first
 * "recorded" (cheap, no GL draws) and when its signature equals last frame's the cached picture is blitted instead of
 * re-issuing the layer's many small draw calls. A changed layer is re-drawn into the framebuffer (straight alpha is kept
 * through separate blend factors) and then blitted. Only the layer's bounding box is blitted.
 *
 * Why: the per-draw-call cost is high on weak or emulated GPUs, and most interface frames are identical to the last one,
 * for example while only the map is panned.
 */
class LayerCache(private val batch: CachingBatch, private val name: String) {
    private var fb: FrameBuffer? = null
    private var lastSig = 0L
    private var valid = false
    private var seenEpoch = epoch
    private var lastBounds: FloatArray? = null
    private val proj = Matrix4()
    var enabled = System.getProperty("cw.nocache") == null
    var hits = 0
        private set
    var misses = 0
        private set

    /** Forget the cached picture (screen size change, GL context loss). */
    fun invalidate() { valid = false }

    fun dispose() { fb?.dispose(); fb = null; valid = false }

    /** [draw] must issue the whole layer through [batch] (including begin/end) and be free of side effects. */
    fun render(draw: () -> Unit) {
        if (!enabled) { draw(); return }
        // after a resume the framebuffer contents may be gone (GL context lost): draw again once
        if (seenEpoch != epoch) { seenEpoch = epoch; valid = false }
        val w = Gdx.graphics.width; val h = Gdx.graphics.height
        batch.recording = true; batch.resetRecord()
        try { draw() } finally { batch.recording = false }
        val sig = batch.signature
        val b = batch.bounds()
        if (b == null) { valid = false; lastBounds = null; return }
        var f = fb
        if (f == null || f.width != w || f.height != h) {
            f?.dispose()
            f = FrameBuffer(Pixmap.Format.RGBA8888, w, h, false).also { it.colorBufferTexture.setFilter(Texture.TextureFilter.Nearest, Texture.TextureFilter.Nearest) }
            fb = f; valid = false
        }
        if (!valid || sig != lastSig) {
            misses++
            f.begin()
            Gdx.gl.glClearColor(0f, 0f, 0f, 0f); Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT)
            batch.setBlendFunctionSeparate(GL20.GL_SRC_ALPHA, GL20.GL_ONE_MINUS_SRC_ALPHA, GL20.GL_ONE, GL20.GL_ONE_MINUS_SRC_ALPHA)
            draw()
            batch.setBlendFunction(GL20.GL_SRC_ALPHA, GL20.GL_ONE_MINUS_SRC_ALPHA)
            f.end()
            lastSig = sig; valid = true
        } else hits++
        // blit the layer's bounding box (with a margin for filtering and scaled text) over what is on screen
        val m = 4f
        val x0 = (minOf(b[0], b[2]) - m).coerceIn(0f, w.toFloat()); val y0 = (b[1] - m).coerceIn(0f, h.toFloat())
        val x1 = (b[2] + m).coerceIn(0f, w.toFloat()); val y1 = (b[3] + m).coerceIn(0f, h.toFloat())
        if (x1 <= x0 || y1 <= y0) return
        proj.setToOrtho2D(0f, 0f, w.toFloat(), h.toFloat())
        batch.setProjectionMatrix(proj)
        batch.setTransformMatrix(IDENTITY)
        batch.setColor(Color.WHITE)
        batch.setBlendFunction(GL20.GL_ONE, GL20.GL_ONE_MINUS_SRC_ALPHA)
        batch.begin()
        val tex = f.colorBufferTexture
        // framebuffer texture rows run bottom-up, so v grows with y
        batch.draw(tex, x0, y0, x1 - x0, y1 - y0, x0 / w, y0 / h, x1 / w, y1 / h)
        batch.end()
        batch.setBlendFunction(GL20.GL_SRC_ALPHA, GL20.GL_ONE_MINUS_SRC_ALPHA)
    }

    companion object {
        private val IDENTITY = Matrix4()
        /** Bumped by the app on every resume; every cache then redraws its picture once. */
        @Volatile var epoch = 0
    }
}
