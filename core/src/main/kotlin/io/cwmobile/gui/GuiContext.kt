package io.cwmobile.gui

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import io.cwmobile.gfx.GfxAssets

/**
 * Shared state while laying out and drawing a GUI tree. Coordinates in the tree are "gui units" (the game's 1080p style
 * pixels, y down); [guiH] is the visible height in those units. Drawing converts to the batch's y-up space.
 */
class GuiContext(
    val assets: GfxAssets,
    val batch: Batch,
    val formatter: LocFormatter?,
    val locCtx: LocContext,
    /** Used when a font name is unknown or its files are missing. */
    val fallbackFont: BitmapFont?,
) {
    var guiW = 1920f
    var guiH = 1080f
    var scale = 1f
    var time = 0f
    /** Current clip box in gui units (y down) while drawing inside clipping nodes; clipDepth 0 = none. */
    var clipL = 0f
    var clipT = 0f
    var clipR = 0f
    var clipB = 0f
    var clipDepth = 0
    var camera: com.badlogic.gdx.graphics.OrthographicCamera? = null

    private var whiteTex: Texture? = null
    private val tmpColor = Color()
    private val ideoCache = HashMap<String, String>()

    /** Ruling-party ideology of a country at the 1936 start, used to pick TAG_ideology flag files. */
    /** The live ruling party of a country (elections, coups); when null the start ideology below is used. Set by the game screen. */
    var rulingProvider: ((String) -> String?)? = null

    private fun ideologyFor(tag: String): String? {
        rulingProvider?.invoke(tag)?.let { return it }
        ideoCache[tag]?.let { return it.ifEmpty { null } }
        val v = try { locCtx.data?.countryStart(tag)?.rulingParty } catch (e: Exception) { null }
        ideoCache[tag] = v ?: ""
        return v
    }

    private fun white(): Texture = whiteTex ?: run {
        val pm = Pixmap(2, 2, Pixmap.Format.RGBA8888)
        pm.setColor(Color.WHITE); pm.fill()
        Texture(pm).also { pm.dispose(); whiteTex = it }
    }

    fun dispose() { whiteTex?.dispose(); whiteTex = null }

    // ------------------------------------------------------------------ fonts and colours

    fun font(name: String?): BitmapFont? {
        if (name != null && assets.ready) assets.fonts.font(name)?.let { return it }
        return fallbackFont
    }

    /** Default colour (RGBA) of the named font. */
    fun fontColor(name: String?): Int {
        if (name == null || !assets.ready) return -1
        return assets.db.font(name)?.color ?: -1
    }

    fun colorsFor(fontName: String?): Map<Char, Int> {
        val g = assets.db.textColors
        val f = fontName?.let { assets.db.font(it)?.textColors }
        if (f == null || f.isEmpty()) return g
        return cacheColors.getOrPut(fontName.lowercase()) { HashMap(g).also { it.putAll(f) } }
    }

    private val cacheColors = HashMap<String, Map<Char, Int>>()

    // ------------------------------------------------------------------ drawing helpers (top-left y-down input)

    fun toUpY(top: Float, h: Float): Float = guiH - top - h

    fun setColor(r: Float, g: Float, b: Float, a: Float) = batch.setColor(r, g, b, a)
    fun resetColor(alpha: Float = 1f) = batch.setColor(1f, 1f, 1f, alpha)

    fun fillRect(x: Float, top: Float, w: Float, h: Float, rgba: Int, alpha: Float = 1f) {
        val c = tmpColor.set(rgba)
        batch.setColor(c.r, c.g, c.b, c.a * alpha)
        batch.draw(white(), x, toUpY(top, h), w, h)
        batch.setColor(1f, 1f, 1f, 1f)
    }

    /** Draw a sprite into a y-down box. Returns false when the sprite is unknown. */
    fun sprite(
        name: String, x: Float, top: Float, w: Float, h: Float, frame: Int = 0, progress: Float = 1f,
        flagTag: String? = null, ideology: String? = null, alpha: Float = 1f, tint: Int? = null,
    ): Boolean {
        if (!assets.ready) return false
        if (tint != null) { val c = tmpColor.set(tint shl 8 or 0xFF); batch.setColor(c.r, c.g, c.b, alpha) } else batch.setColor(1f, 1f, 1f, alpha)
        val ok = assets.sprites.draw(batch, name, x, toUpY(top, h), w, h, frame, 1f, progress, flagTag, ideology ?: flagTag?.let { ideologyFor(it) })
        batch.setColor(1f, 1f, 1f, 1f)
        return ok
    }

    fun spriteFrames(name: String): Int = assets.db.sprite(name)?.frames ?: 1

    fun naturalSize(name: String): Pair<Float, Float>? {
        if (!assets.ready) return null
        return assets.sprites.naturalSize(name)
    }

    // ------------------------------------------------------------------ inline text icons

    /** Width an inline icon `name` takes in a line of [lineH] height, or null when no sprite is known for it. */
    fun iconWidth(name: String, lineH: Float): Float? {
        if (!assets.ready) return null
        val n = name.substringBefore('|')
        if (n.startsWith("flag")) return lineH * 1.5f
        val key = iconSprite(n) ?: return null
        val d = assets.db.sprite(key) ?: return null
        val sz = assets.sprites.naturalSize(d)
        val side = lineH
        return if (sz == null) side else side * (sz.first / sz.second).coerceIn(0.5f, 3f)
    }

    private fun iconSprite(n: String): String? {
        if (assets.db.sprite("GFX_$n") != null) return "GFX_$n"
        if (assets.db.sprite(n) != null) return n
        return null
    }

    /** Draw an inline icon at (x, yUpBottom) with the given width; flag tokens use `flag|TAG`. */
    fun drawInlineIcon(name: String, x: Float, yUpBottom: Float, w: Float, lineH: Float) {
        if (!assets.ready) return
        val frame = name.substringAfter('|', "").toIntOrNull()
        val n = name.substringBefore('|')
        if (n == "flag") {
            val tag = name.substringAfter('|', "")
            val path = assets.flags.path(tag, null, io.cwmobile.gfx.FlagSize.MEDIUM) ?: return
            batch.setColor(1f, 1f, 1f, 1f)
            batch.draw(assets.textures.tex(path), x, yUpBottom, w, lineH)
            return
        }
        val key = iconSprite(n) ?: return
        val f = frame ?: 0
        batch.setColor(1f, 1f, 1f, 1f)
        assets.sprites.draw(batch, key, x, yUpBottom, w, lineH, if (f > 0) f - 1 else 0)
    }
}
