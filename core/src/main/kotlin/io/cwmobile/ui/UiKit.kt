package io.cwmobile.ui

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.ui.Label
import com.badlogic.gdx.scenes.scene2d.ui.ProgressBar
import com.badlogic.gdx.scenes.scene2d.ui.ScrollPane
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.scenes.scene2d.ui.TextButton
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener
import com.badlogic.gdx.scenes.scene2d.utils.Drawable
import com.badlogic.gdx.utils.Disposable
import java.text.Normalizer

/** Code-built UI toolkit: fonts, a Skin made of tinted 1x1 pixels, and small widget helpers. No image assets. */
class UiKit(height: Int) : Disposable {
    /** Pixels per logical UI unit; 1 unit is roughly 1 px on a 480 px tall window. */
    val s: Float = (height / 480f).coerceIn(1f, 4f)

    /** Screen density (1 = 160 dpi, see [io.cwmobile.gui.Touch]). */
    val density: Float get() = io.cwmobile.gui.Touch.density

    /** [v] density-independent pixels in screen pixels. */
    fun dp(v: Float): Float = v * density

    /** Smallest touch target edge in pixels: 48 dp, never less than the old 44 units. */
    val touchMin: Float get() = Math.max(BUTTON_MIN * s, io.cwmobile.gui.Touch.minTargetPx)

    private val white: Texture
    val fontNormal: BitmapFont
    val fontSmall: BitmapFont
    val fontTitle: BitmapFont
    val skin = Skin()

    val bg = Color(0.07f, 0.09f, 0.12f, 1f)
    val panel = Color(0.12f, 0.15f, 0.20f, 0.96f)
    val panelLight = Color(0.19f, 0.23f, 0.30f, 1f)
    val accent = Color(0.27f, 0.47f, 0.72f, 1f)
    val gold = Color(0.92f, 0.80f, 0.45f, 1f)
    val dim = Color(0.62f, 0.67f, 0.74f, 1f)

    init {
        val pm = Pixmap(2, 2, Pixmap.Format.RGBA8888)
        pm.setColor(Color.WHITE)
        pm.fill()
        white = Texture(pm)
        pm.dispose()
        fontNormal = makeFont(1.15f)
        fontSmall = makeFont(0.95f)
        fontTitle = makeFont(1.9f)
        skin.add("white", TextureRegion(white))

        skin.add("default", Label.LabelStyle(fontNormal, Color.WHITE), Label.LabelStyle::class.java)
        skin.add("small", Label.LabelStyle(fontSmall, dim), Label.LabelStyle::class.java)
        skin.add("title", Label.LabelStyle(fontTitle, gold), Label.LabelStyle::class.java)

        val tb = TextButton.TextButtonStyle()
        tb.font = fontNormal
        tb.fontColor = Color.WHITE
        tb.disabledFontColor = Color(0.5f, 0.5f, 0.5f, 1f)
        tb.up = tint(panelLight)
        tb.down = tint(accent)
        tb.over = tint(Color(0.25f, 0.30f, 0.39f, 1f))
        tb.checked = tint(accent)
        tb.checkedOver = tint(Color(0.32f, 0.52f, 0.78f, 1f))
        skin.add("default", tb, TextButton.TextButtonStyle::class.java)

        val sp = ScrollPane.ScrollPaneStyle()
        sp.vScrollKnob = (tint(Color(0.55f, 0.6f, 0.7f, 0.85f)) as BaseDrawable).also { it.minWidth = 7f * s }
        sp.hScrollKnob = (tint(Color(0.55f, 0.6f, 0.7f, 0.85f)) as BaseDrawable).also { it.minHeight = 7f * s }
        skin.add("default", sp, ScrollPane.ScrollPaneStyle::class.java)

        val tf = TextField.TextFieldStyle()
        tf.font = fontNormal
        tf.fontColor = Color.WHITE
        tf.messageFont = fontNormal
        tf.messageFontColor = Color(0.5f, 0.55f, 0.62f, 1f)
        tf.cursor = (tint(Color.WHITE) as BaseDrawable).also { it.minWidth = 2f * s }
        tf.selection = tint(Color(0.3f, 0.5f, 0.8f, 0.6f))
        tf.background = (tint(Color(0.04f, 0.05f, 0.07f, 1f)) as BaseDrawable).also {
            it.leftWidth = 8f * s; it.rightWidth = 8f * s
        }
        skin.add("default", tf, TextField.TextFieldStyle::class.java)

        val pb = ProgressBar.ProgressBarStyle()
        pb.background = (tint(Color(0.04f, 0.05f, 0.07f, 1f)) as BaseDrawable).also { it.minHeight = 18f * s; it.minWidth = 10f }
        pb.knobBefore = (tint(accent) as BaseDrawable).also { it.minHeight = 18f * s; it.minWidth = 0f }
        skin.add("default-horizontal", pb, ProgressBar.ProgressBarStyle::class.java)
    }

    private fun makeFont(scale: Float): BitmapFont {
        val f = BitmapFont()
        f.data.setScale(scale * s)
        f.setUseIntegerPositions(false)
        f.regions.forEach { it.texture.setFilter(Texture.TextureFilter.Linear, Texture.TextureFilter.Linear) }
        return f
    }

    fun tint(c: Color): Drawable = skin.newDrawable("white", c)

    fun tintRgb(rgb: Int): Drawable = tint(Color((rgb shr 16 and 0xFF) / 255f, (rgb shr 8 and 0xFF) / 255f, (rgb and 0xFF) / 255f, 1f))

    /** Text restricted to glyphs the built-in font can draw (accents are stripped, others become '?'). */
    /** True when the font really has [c]: BitmapFontData.hasGlyph answers true for everything when the font defines a missing glyph. */
    private fun has(data: com.badlogic.gdx.graphics.g2d.BitmapFont.BitmapFontData, c: Char): Boolean = data.getGlyph(c).let { it != null && it !== data.missingGlyph }

    fun safe(text0: String): String {
        val text = io.cwmobile.i18n.Tr.auto(text0)  // engine strings in the chosen language; game text passes through unchanged
        val data = fontNormal.data
        var ok = true
        for (c in text) if (c != '\n' && !has(data, c)) { ok = false; break }
        if (ok) return text
        val sb = StringBuilder(text.length)
        for (c0 in text) {
            val c = if (!has(data, c0) && c0 != '\n') (io.cwmobile.gfx.baseLetter(c0) ?: c0) else c0
            if (c != c0 && has(data, c)) { sb.append(c); continue }
            for (c in Normalizer.normalize(c0.toString(), Normalizer.Form.NFD)) {
            if (c == '\n' || has(data, c)) sb.append(c)
            else if (Character.getType(c) != Character.NON_SPACING_MARK.toInt()) sb.append('?')
            }
        }
        return sb.toString()
    }

    fun label(text: String, style: String = "default", wrap: Boolean = false): Label {
        val l = Label(safe(text), skin, style)
        l.wrap = wrap
        return l
    }

    /** Touch-friendly button; minimum height is 44 units. */
    fun button(text: String, minWidth: Float = 0f, toggle: Boolean = false, onClick: () -> Unit): TextButton {
        val b = TextButton(safe(text), skin)
        b.pad(6f * s, 10f * s, 6f * s, 10f * s)
        b.label.setAlignment(com.badlogic.gdx.utils.Align.center)
        b.setProgrammaticChangeEvents(false)
        b.addListener(object : ChangeListener() {
            override fun changed(event: ChangeEvent?, actor: Actor?) {
                if (!toggle) b.isChecked = false
                onClick()
            }
        })
        return b
    }

    /** Add [b] to a table cell with the standard minimum hit size. */
    fun cellMin(cell: com.badlogic.gdx.scenes.scene2d.ui.Cell<*>, w: Float = 0f): com.badlogic.gdx.scenes.scene2d.ui.Cell<*> =
        cell.minHeight(touchMin).also { if (w > 0f) it.minWidth(w * s) }

    override fun dispose() {
        fontNormal.dispose(); fontSmall.dispose(); fontTitle.dispose()
        skin.dispose()
        white.dispose()
    }

    companion object {
        const val BUTTON_MIN = 44f
    }
}

