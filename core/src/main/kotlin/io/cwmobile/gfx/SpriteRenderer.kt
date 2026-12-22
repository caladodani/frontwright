package io.cwmobile.gfx

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.utils.Disposable

/**
 * Draws sprites defined in the interface folder .gfx files with textures streamed through the [TextureManager].
 * Coordinates are libGDX style (y up, origin bottom-left). Every draw call re-requests its texture, which is what
 * keeps it alive in the LRU. Calls return false when the sprite is unknown so callers can fall back to code-built UI.
 */
class SpriteRenderer(
    val db: GfxDatabase,
    val textures: TextureManager,
    val flags: FlagProvider,
) : Disposable {
    private var white: Texture? = null

    private fun whiteTex(): Texture = white ?: run {
        val pm = Pixmap(2, 2, Pixmap.Format.RGBA8888)
        pm.setColor(Color.WHITE); pm.fill()
        Texture(pm).also { pm.dispose(); white = it }
    }

    // ------------------------------------------------------------------ queries

    /** Size in texture pixels of one frame (or the explicit size for cornered tiles / progress bars). */
    fun naturalSize(name: String): Pair<Float, Float>? {
        val d = db.sprite(name) ?: return null
        return naturalSize(d)
    }

    fun naturalSize(d: SpriteDef): Pair<Float, Float>? {
        if (d.kind == SpriteKind.CORNERED_TILE && d.sizeX > 0) return d.sizeX.toFloat() to d.sizeY.toFloat()
        if (d.kind == SpriteKind.PROGRESS_BAR && d.sizeX > 0) return d.sizeX.toFloat() to d.sizeY.toFloat()
        val tp = d.texture ?: return null
        textures.texOrNull(tp) ?: return null
        val s = textures.size(tp) ?: return null
        return s.first.toFloat() / d.frames to s.second.toFloat()
    }

    /** Animation frame for a frameAnimatedSpriteType at [timeSeconds] (0 for single-frame sprites). */
    fun frameAt(d: SpriteDef, timeSeconds: Float): Int {
        if (d.frames <= 1 || d.fps <= 0f) return 0
        val f = (timeSeconds * d.fps).toInt()
        return if (d.looping) f % d.frames else minOf(f, d.frames - 1)
    }

    // ------------------------------------------------------------------ drawing

    /**
     * Draw sprite [name] into the box x,y,w,h. w/h <= 0 use the natural size. Dispatches on the sprite kind.
     * [scale] only applies to cornered tiles (border thickness multiplier).
     */
    fun draw(
        batch: Batch, name: String, x: Float, y: Float, w: Float = 0f, h: Float = 0f,
        frame: Int = 0, scale: Float = 1f, progress: Float = 1f, flagTag: String? = null, ideology: String? = null,
    ): Boolean {
        val d = db.sprite(name) ?: return false
        return draw(batch, d, x, y, w, h, frame, scale, progress, flagTag, ideology)
    }

    fun draw(
        batch: Batch, d: SpriteDef, x: Float, y: Float, w: Float = 0f, h: Float = 0f,
        frame: Int = 0, scale: Float = 1f, progress: Float = 1f, flagTag: String? = null, ideology: String? = null,
    ): Boolean = when (d.kind) {
        SpriteKind.CORNERED_TILE -> drawCornered(batch, d, x, y, if (w > 0) w else d.sizeX * scale, if (h > 0) h else d.sizeY * scale, scale)
        SpriteKind.PROGRESS_BAR -> drawProgress(batch, d, x, y, if (w > 0) w else d.sizeX.toFloat(), if (h > 0) h else d.sizeY.toFloat(), progress)
        SpriteKind.MASKED_SHIELD -> drawShield(batch, d, flagTag ?: "", ideology, x, y, w, h)
        else -> drawFrame(batch, d, x, y, w, h, frame)
    }

    private fun drawFrame(batch: Batch, d: SpriteDef, x: Float, y: Float, w0: Float, h0: Float, frame: Int): Boolean {
        val tp = d.texture ?: return false
        val t = textures.tex(tp)
        val sz = textures.size(tp)
        val n = d.frames
        val f = frame.coerceIn(0, n - 1)
        val u = f.toFloat() / n
        val u2 = (f + 1f) / n
        val w = if (w0 > 0) w0 else if (sz != null) sz.first.toFloat() / n else 32f
        val h = if (h0 > 0) h0 else if (sz != null) sz.second.toFloat() else 32f
        if (sz == null && textures.state(tp) == TexState.LOADING) return true
        batch.draw(t, x, y, w, h, u, 1f, u2, 0f) // pixmap row 0 is the image top: v=1 is the bottom edge of the quad
        return true
    }

    private fun drawProgress(batch: Batch, d: SpriteDef, x: Float, y: Float, w: Float, h: Float, p0: Float): Boolean {
        val p = p0.coerceIn(0f, 1f)
        val full = d.texture
        val empty = d.texture2
        val c = batch.color.cpy()
        if (full == null && empty == null) {
            // colour only progress bar
            batch.setColor(Color(d.color2 ?: 0x303030FF).mul(c))
            batch.draw(whiteTex(), x, y, w, h)
            batch.setColor(Color(d.color ?: 0x00FF00FF).mul(c))
            if (d.horizontal) batch.draw(whiteTex(), x, y, w * p, h) else batch.draw(whiteTex(), x, y, w, h * p)
            batch.color = c
            return true
        }
        if (empty != null) batch.draw(textures.tex(empty), x, y, w, h)
        if (full != null && p > 0f) {
            val t = textures.tex(full)
            if (d.horizontal) batch.draw(t, x, y, w * p, h, 0f, 1f, p, 0f)
            else batch.draw(t, x, y, w, h * p, 0f, 1f, 1f, 1f - p)
        }
        return true
    }

    /** Draw a sub-rectangle of a texture given in source pixels (origin top-left) of a texture of logical size tw x th. */
    private fun quad(
        batch: Batch, t: Texture, tw: Float, th: Float,
        dx: Float, dy: Float, dw: Float, dh: Float, sx: Float, sy: Float, sw: Float, sh: Float,
    ) {
        if (dw <= 0f || dh <= 0f || sw <= 0f || sh <= 0f) return
        batch.draw(t, dx, dy, dw, dh, sx / tw, (sy + sh) / th, (sx + sw) / tw, sy / th)
    }

    /** 9-slice. Corner/border thickness is borderSize * scale; the centre stretches or tiles (tilingCenter). */
    fun drawCornered(batch: Batch, d: SpriteDef, x: Float, y: Float, w: Float, h: Float, scale: Float): Boolean {
        val tp = d.texture ?: return false
        val sz = textures.size(tp)
        val t = textures.tex(tp)
        if (sz == null) {
            if (textures.state(tp) == TexState.LOADING) return true
            batch.draw(t, x, y, w, h); return true   // missing: checker fills the box
        }
        val tw = sz.first.toFloat()
        val th = sz.second.toFloat()
        val bx = d.borderX.toFloat().coerceAtMost(tw / 2f)
        val by = d.borderY.toFloat().coerceAtMost(th / 2f)
        // destination borders, shrunk when the box is smaller than both borders
        var dbx = bx * scale
        var dby = by * scale
        if (dbx * 2 > w) dbx = w / 2f
        if (dby * 2 > h) dby = h / 2f
        val cw = w - 2 * dbx
        val ch = h - 2 * dby
        val sCw = tw - 2 * bx
        val sCh = th - 2 * by
        val top = y + h - dby
        // corners
        quad(batch, t, tw, th, x, top, dbx, dby, 0f, 0f, bx, by)
        quad(batch, t, tw, th, x + w - dbx, top, dbx, dby, tw - bx, 0f, bx, by)
        quad(batch, t, tw, th, x, y, dbx, dby, 0f, th - by, bx, by)
        quad(batch, t, tw, th, x + w - dbx, y, dbx, dby, tw - bx, th - by, bx, by)
        // edges
        quad(batch, t, tw, th, x + dbx, top, cw, dby, bx, 0f, sCw, by)
        quad(batch, t, tw, th, x + dbx, y, cw, dby, bx, th - by, sCw, by)
        quad(batch, t, tw, th, x, y + dby, dbx, ch, 0f, by, bx, sCh)
        quad(batch, t, tw, th, x + w - dbx, y + dby, dbx, ch, tw - bx, by, bx, sCh)
        // centre
        if (cw > 0 && ch > 0 && sCw > 0 && sCh > 0) {
            if (!d.tilingCenter) {
                quad(batch, t, tw, th, x + dbx, y + dby, cw, ch, bx, by, sCw, sCh)
            } else {
                val stepX = sCw * scale
                val stepY = sCh * scale
                var oy = 0f
                while (oy < ch - 0.001f) {
                    val hh = minOf(stepY, ch - oy)
                    var ox = 0f
                    while (ox < cw - 0.001f) {
                        val ww = minOf(stepX, cw - ox)
                        // tile anchored at the top-left of the centre area
                        quad(batch, t, tw, th, x + dbx + ox, y + dby + ch - oy - hh, ww, hh, bx, by, ww / scale, hh / scale)
                        ox += stepX
                    }
                    oy += stepY
                }
            }
        }
        return true
    }

    // ------------------------------------------------------------------ masked shield (flag in a mask)

    private fun drawShield(batch: Batch, d: SpriteDef, tag: String, ideology: String?, x: Float, y: Float, w0: Float, h0: Float): Boolean {
        val flagPath = flags.path(tag, ideology, FlagSize.LARGE)
        val key = "composite:shield:${d.name}:${flagPath ?: "none"}"
        textures.composite(key) { buildShield(d, flagPath) }
        val sz = textures.size(key)
        val t = textures.texOrNull(key)
        if (t == null) {
            if (textures.state(key) == TexState.MISSING) return false
            return true
        }
        val w = if (w0 > 0) w0 else sz?.first?.toFloat() ?: 32f
        val h = if (h0 > 0) h0 else sz?.second?.toFloat() ?: 32f
        batch.draw(t, x, y, w, h)
        return true
    }

    private fun buildShield(d: SpriteDef, flagPath: String?): Pixmap? {
        val overlay = d.texture?.let { textures.readImage(it) }
        val mask = d.texture2?.let { textures.readImage(it) }
        if (overlay == null && mask == null) return null
        val flag = flagPath?.let { textures.readImage(it) }
        val ow = maxOf(overlay?.width ?: 0, mask?.width ?: 0)
        val oh = maxOf(overlay?.height ?: 0, mask?.height ?: 0)
        // mask semantics: when its RGB is entirely black the alpha channel is the mask, else luminance * alpha
        var maskIsAlpha = true
        if (mask != null) {
            for (i in 0 until mask.width * mask.height) {
                if (mask.rgba[i * 4].toInt() != 0 || mask.rgba[i * 4 + 1].toInt() != 0 || mask.rgba[i * 4 + 2].toInt() != 0) { maskIsAlpha = false; break }
            }
        }
        val out = ByteArray(ow * oh * 4)
        val f = FloatArray(4)
        val m = FloatArray(4)
        val o = FloatArray(4)
        for (py in 0 until oh) for (px in 0 until ow) {
            val u = (px + 0.5f) / ow
            val v = (py + 0.5f) / oh
            var maskV = 1f
            if (mask != null) {
                sample(mask, u, v, m)
                maskV = if (maskIsAlpha) m[3] else m[0] * m[3]
            }
            if (flag != null) sample(flag, u, v, f) else { f[0] = 0.5f; f[1] = 0.5f; f[2] = 0.5f; f[3] = 1f }
            var r = f[0]; var g = f[1]; var b = f[2]; var a = f[3] * maskV
            if (overlay != null) {
                sample(overlay, u, v, o)
                val oa = o[3]
                val na = oa + a * (1 - oa)
                if (na > 0f) {
                    r = (o[0] * oa + r * a * (1 - oa)) / na
                    g = (o[1] * oa + g * a * (1 - oa)) / na
                    b = (o[2] * oa + b * a * (1 - oa)) / na
                }
                a = na
            }
            val i = (py * ow + px) * 4
            out[i] = (r * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
            out[i + 1] = (g * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
            out[i + 2] = (b * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
            out[i + 3] = (a * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
        }
        return ImageData(ow, oh, out).toPixmap()
    }

    /** Bilinear sample, u/v in 0..1, output r,g,b,a in 0..1 (straight alpha). */
    private fun sample(img: ImageData, u: Float, v: Float, out: FloatArray) {
        val fx = (u * img.width - 0.5f).coerceIn(0f, img.width - 1f)
        val fy = (v * img.height - 0.5f).coerceIn(0f, img.height - 1f)
        val x0 = fx.toInt(); val y0 = fy.toInt()
        val x1 = minOf(x0 + 1, img.width - 1); val y1 = minOf(y0 + 1, img.height - 1)
        val tx = fx - x0; val ty = fy - y0
        for (c in 0 until 4) {
            val a = (img.rgba[(y0 * img.width + x0) * 4 + c].toInt() and 0xFF)
            val b = (img.rgba[(y0 * img.width + x1) * 4 + c].toInt() and 0xFF)
            val cc = (img.rgba[(y1 * img.width + x0) * 4 + c].toInt() and 0xFF)
            val dd = (img.rgba[(y1 * img.width + x1) * 4 + c].toInt() and 0xFF)
            out[c] = ((a * (1 - tx) + b * tx) * (1 - ty) + (cc * (1 - tx) + dd * tx) * ty) / 255f
        }
    }

    override fun dispose() {
        white?.dispose(); white = null
    }
}
