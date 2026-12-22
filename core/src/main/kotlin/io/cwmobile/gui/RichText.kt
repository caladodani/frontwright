package io.cwmobile.gui

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.GlyphLayout

/** One drawable piece of a laid-out line: either [text] or an inline [icon]. Colour is 0xRRGGBBAA. */
class RichRun(val text: String?, val icon: String?, val color: Int, val x: Float, val width: Float) {
    /** Glyph layout of [text] in [color], built on first draw and reused for every later frame. */
    var glyphs: GlyphLayout? = null
}

class RichLine(val runs: List<RichRun>, val width: Float)

/**
 * Markup text laid out with a game bitmap font. Understands colour codes (section sign + one-character key into
 * [colors], `<sign>!` pops the previous colour), pound-sign inline icons (name optionally followed by |frame), newlines
 * and word wrapping. Layout is in font units (the caller scales the batch).
 */
class RichLayout(
    markup: String,
    val font: BitmapFont,
    baseColor: Int,
    colors: Map<Char, Int>,
    maxWidth: Float,
    iconSize: (String) -> Float?,
) {
    val lines = ArrayList<RichLine>()
    var width = 0f
        private set
    var height = 0f
        private set
    val lineHeight: Float = font.data.lineHeight

    init {
        build(io.cwmobile.i18n.Tr.auto(markup), baseColor, colors, maxWidth, iconSize)
    }

    private class Tok(val text: String?, val icon: String?, val color: Int, val w: Float, val newline: Boolean = false, val space: Boolean = false)

    private fun build(markup: String, base: Int, colors: Map<Char, Int>, maxWidth: Float, iconSize: (String) -> Float?) {
        val toks = ArrayList<Tok>()
        val stack = ArrayList<Int>()
        var cur = base
        val gl = GlyphLayout()
        fun measure(s: String): Float { gl.setText(font, s); return gl.width }
        val spaceW = font.data.spaceXadvance
        val word = StringBuilder()
        fun flushWord() {
            if (word.isNotEmpty()) { val s = word.toString(); toks.add(Tok(s, null, cur, measure(s))); word.setLength(0) }
        }
        var i = 0
        val n = markup.length
        while (i < n) {
            val c = markup[i]
            when {
                c == '§' && i + 1 < n -> {
                    flushWord()
                    val k = markup[i + 1]
                    if (k == '!') {
                        cur = if (stack.isEmpty()) base else stack.removeAt(stack.size - 1)
                    } else {
                        val col = colors[k]
                        if (col != null) { stack.add(cur); cur = (col shl 8) or 0xFF }
                    }
                    i += 2
                }
                c == '£' -> {
                    flushWord()
                    var e = i + 1
                    while (e < n && (markup[e].isLetterOrDigit() || markup[e] == '_' || markup[e] == '|' || markup[e] == '@')) e++
                    val name = markup.substring(i + 1, e)
                    val sz = if (name.isEmpty()) null else iconSize(name)
                    if (sz != null) toks.add(Tok(null, name, cur, sz))
                    i = e
                    if (i < n && markup[i] == ' ' && sz != null) i++
                }
                c == '\n' -> { flushWord(); toks.add(Tok(null, null, cur, 0f, newline = true)); i++ }
                c == '\r' -> i++
                c == ' ' -> { flushWord(); toks.add(Tok(" ", null, cur, spaceW, space = true)); i++ }
                else -> { word.append(c); i++ }
            }
        }
        flushWord()

        var runs = ArrayList<RichRun>()
        var x = 0f
        fun endLine() {
            while (runs.isNotEmpty() && runs.last().text == " ") { x -= runs.last().width; runs.removeAt(runs.size - 1) }
            lines.add(RichLine(runs, x))
            if (x > width) width = x
            runs = ArrayList(); x = 0f
        }
        for (t in toks) {
            if (t.newline) { endLine(); continue }
            if (t.space) {
                if (runs.isEmpty()) continue
                runs.add(RichRun(" ", null, t.color, x, t.w)); x += t.w
                continue
            }
            if (maxWidth > 0 && x + t.w > maxWidth + 0.01f && runs.isNotEmpty()) endLine()
            runs.add(RichRun(t.text, t.icon, t.color, x, t.w)); x += t.w
        }
        if (runs.isNotEmpty() || lines.isEmpty()) endLine()
        height = lines.size * lineHeight
    }

    /**
     * Draw with the top-left of the block at (x, yTop) in y-up coordinates. [align] 0 left, 1 centre, 2 right inside [boxW].
     * [icon] draws an inline icon: (name, x, yBottom, size).
     */
    fun draw(batch: Batch, x: Float, yTop: Float, boxW: Float, align: Int, alpha: Float, icon: (String, Float, Float, Float) -> Unit) {
        var y = yTop
        val old = tmpOld.set(font.color)
        val tint = tmpTint.set(1f, 1f, 1f, alpha)
        for (ln in lines) {
            val off = when (align) { 1 -> (boxW - ln.width) / 2f; 2 -> boxW - ln.width; else -> 0f }
            for (r in ln.runs) {
                if (r.text != null && r.text != " ") {
                    var g = r.glyphs
                    if (g == null) {
                        g = GlyphLayout(font, r.text, Color(r.color), 0f, com.badlogic.gdx.utils.Align.left, false)
                        r.glyphs = g
                    }
                    font.color = tint
                    font.draw(batch, g, x + off + r.x, y)
                } else if (r.icon != null) {
                    icon(r.icon, x + off + r.x, y - lineHeight, r.width)
                }
            }
            y -= lineHeight
        }
        font.color = old
    }

    private companion object {
        val tmpOld = Color()
        val tmpTint = Color()
    }
}
