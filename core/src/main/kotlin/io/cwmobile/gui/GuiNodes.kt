package io.cwmobile.gui

import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.scenes.scene2d.utils.ScissorStack

/** Orientation / origo anchor as fractions of the box. */
enum class Anchor(val fx: Float, val fy: Float) {
    UPPER_LEFT(0f, 0f), UPPER_RIGHT(1f, 0f), LOWER_LEFT(0f, 1f), LOWER_RIGHT(1f, 1f),
    CENTER(0.5f, 0.5f), CENTER_UP(0.5f, 0f), CENTER_DOWN(0.5f, 1f), LEFT(0f, 0.5f), RIGHT(1f, 0.5f);

    companion object {
        fun parse(s: String?, default: Anchor = UPPER_LEFT): Anchor {
            if (s == null) return default
            return when (s.trim().lowercase()) {
                "upper_left", "left_up" -> UPPER_LEFT
                "upper_right", "right_up" -> UPPER_RIGHT
                "lower_left", "left_down" -> LOWER_LEFT
                "lower_right", "right_down" -> LOWER_RIGHT
                "center", "centre" -> CENTER
                "center_up", "centre_up", "upper_center", "up" -> CENTER_UP
                "center_down", "centre_down", "lower_center", "down" -> CENTER_DOWN
                "left", "center_left" -> LEFT
                "right", "center_right" -> RIGHT
                else -> default
            }
        }
    }
}

/** A size component: absolute gui units or a percentage of the parent. Negative absolute = parent minus value. */
class Dim(val v: Float, val pct: Boolean) {
    fun resolve(parent: Float): Float = when {
        pct -> parent * v / 100f
        v < 0f -> parent + v
        else -> v
    }

    companion object {
        fun parse(s: String?): Dim? {
            if (s == null) return null
            val t = s.trim()
            return if (t.endsWith("%")) t.trimEnd('%').toFloatOrNull()?.let { Dim(it, true) } else t.toFloatOrNull()?.let { Dim(it, false) }
        }
    }
}

/** Base of the widget tree built from interface .gui files. Layout and draw happen in one top-down pass per frame. */
open class GuiNode(val type: String, val name: String) {
    var parent: GuiNode? = null
    val children = ArrayList<GuiNode>()

    var x = 0f
    var y = 0f
    var orient = Anchor.UPPER_LEFT
    var origo = Anchor.UPPER_LEFT
    var wDim: Dim? = null
    var hDim: Dim? = null
    var visible = true
    var clipping = false
    /** Optional node whose bottom edge limits the top of this node's clip box (scroll content must not draw over a tab row). */
    var clipBelow: GuiNode? = null
    var alwaysTransparent = false
    var alpha = 1f

    /** Localisation key or markup shown on long-press. */
    var tooltip: String? = null
    var tooltipProvider: (() -> String?)? = null
    var shortcut: String? = null

    // absolute rect (gui units, y down) computed by the last layout pass
    var ax = 0f
    var ay = 0f
    var aw = 0f
    var ah = 0f

    open val hittable: Boolean get() = false
    var onClick: (() -> Unit)? = null

    fun add(c: GuiNode): GuiNode { c.parent = this; children.add(c); return c }

    fun find(n: String): GuiNode? {
        if (name.equals(n, true)) return this
        for (c in children) c.find(n)?.let { return it }
        return null
    }

    fun findAll(n: String, out: MutableList<GuiNode> = ArrayList()): List<GuiNode> {
        if (name.equals(n, true)) out.add(this)
        for (c in children) c.findAll(n, out)
        return out
    }

    fun walk(f: (GuiNode) -> Unit) { f(this); for (c in children) c.walk(f) }

    /** Natural size used when the .gui gives none (sprite size, text size...). Null = not known (yet). */
    open fun intrinsic(ctx: GuiContext): Pair<Float, Float>? = null

    /** Containers without size fill their parent so right/bottom anchored children still work. */
    protected open val fillsParentWithoutSize: Boolean get() = false

    open fun layout(ctx: GuiContext, px: Float, py: Float, pw: Float, ph: Float) {
        val intr = if (wDim == null || hDim == null) intrinsic(ctx) else null
        // 100% of a window that starts at x>0 means "to the parent's edge" (the right-anchored buttons rely on it)
        val offX = if (orient.fx == 0f && x > 0f) x else 0f
        val offY = if (orient.fy == 0f && y > 0f) y else 0f
        val w = wDim?.resolve(pw - if (wDim!!.pct) offX else 0f) ?: intr?.first ?: if (fillsParentWithoutSize) pw else 0f
        val h = hDim?.resolve(ph - if (hDim!!.pct) offY else 0f) ?: intr?.second ?: if (fillsParentWithoutSize) ph else 0f
        aw = w; ah = h
        ax = px + orient.fx * pw + x - origo.fx * w
        ay = py + orient.fy * ph + y - origo.fy * h
        layoutChildren(ctx)
    }

    protected open fun layoutChildren(ctx: GuiContext) {
        for (c in children) c.layout(ctx, ax, ay, aw, ah)
    }

    open fun drawSelf(ctx: GuiContext) {}

    fun draw(ctx: GuiContext) {
        if (!visible) return
        // inside a clipping box (lists, scroll containers) skip nodes that are entirely outside it
        if (ctx.clipDepth > 0 && aw > 0f && ah > 0f &&
            (ax >= ctx.clipR || ax + aw <= ctx.clipL || ay >= ctx.clipB || ay + ah <= ctx.clipT)) return
        drawSelf(ctx)
        if (children.isEmpty()) return
        val cTop = clipBelow?.let { maxOf(ay, it.ay + it.ah) } ?: ay
        val clipped = clipping && aw > 0f && ah > 0f && cTop < ay + ah
        var sl = 0f; var st = 0f; var sr = 0f; var sb = 0f
        if (clipped) {
            sl = ctx.clipL; st = ctx.clipT; sr = ctx.clipR; sb = ctx.clipB
            if (ctx.clipDepth == 0) { ctx.clipL = ax; ctx.clipT = cTop; ctx.clipR = ax + aw; ctx.clipB = ay + ah }
            else { ctx.clipL = maxOf(sl, ax); ctx.clipT = maxOf(st, cTop); ctx.clipR = minOf(sr, ax + aw); ctx.clipB = minOf(sb, ay + ah) }
            ctx.clipDepth++
            pushClip(ctx, cTop)
        }
        drawChildren(ctx)
        if (clipped) {
            popClip(ctx)
            ctx.clipDepth--
            ctx.clipL = sl; ctx.clipT = st; ctx.clipR = sr; ctx.clipB = sb
        }
    }

    protected open fun drawChildren(ctx: GuiContext) {
        for (c in children) c.draw(ctx)
    }

    private fun pushClip(ctx: GuiContext, top: Float) {
        ctx.batch.flush()
        val r = Rectangle(ax, ctx.toUpY(top, ay + ah - top), aw, ay + ah - top)
        val out = Rectangle()
        val cam = ctx.camera ?: return
        ScissorStack.calculateScissors(cam, ctx.batch.transformMatrix, r, out)
        if (ScissorStack.pushScissors(out)) clipPushed = true else clipPushed = false
    }

    private var clipPushed = false

    private fun popClip(ctx: GuiContext) {
        ctx.batch.flush()
        if (clipPushed) ScissorStack.popScissors()
    }

    /** Topmost hittable node under the point (gui units), or null. */
    open fun hit(px: Float, py: Float): GuiNode? {
        if (!visible) return null
        val inside = px >= ax && px < ax + aw && py >= ay && py < ay + ah
        if (clipping && !inside) return null
        for (i in children.indices.reversed()) children[i].hit(px, py)?.let { return it }
        return if (inside && hittable) this else null
    }

    /** Only meaningful on a root: draw this window at this fraction of the normal gui size (1 = normal). */
    var rootScale = 1f

    /** Root only: keep this window on screen (shrunk to fit and moved below the top bar, see [GuiView.fitWindow]). */
    var fitWindow = false
    /** Set by [GuiView.capFullHeight]: the height of this window was 100% of the screen and is now "screen minus the top bar". */
    var capFull = false
    /** The [rootScale] the panel asked for; the fit never makes the window bigger than this (negative = not read yet). */
    var baseScale = -1f

    fun contains(px: Float, py: Float) = px >= ax && px < ax + aw && py >= ay && py < ay + ah
}

/** containerWindowType / windowType: a group with an optional background sprite. */
open class ContainerNode(type: String, name: String) : GuiNode(type, name) {
    var background: String? = null
    var backgroundFrame = 0
    override val fillsParentWithoutSize: Boolean get() = true
    override val hittable: Boolean get() = background != null && !alwaysTransparent

    override fun drawSelf(ctx: GuiContext) {
        val bg = background ?: return
        if (aw > 0f && ah > 0f) ctx.sprite(bg, ax, ay, aw, ah, backgroundFrame, alpha = alpha)
    }
}

/** Static image. [flagTag] is used by masked-shield sprites (flag in a shield). */
open class IconNode(name: String) : GuiNode("icon", name) {
    var sprite: String? = null
    var frame = 0
    var scale = 1f
    /** Progress 0..1 for progress-bar sprites; when null the .gui `frame` value is read as a percentage. */
    var progress: Float? = null
    var rawFrame = 0
    var flagTag: String? = null
    var ideology: String? = null
    var rotation = 0f
    /** 0xRRGGBB multiplied over the sprite, or null. */
    var tint: Int? = null
    override val hittable: Boolean get() = !alwaysTransparent && (onClick != null || tooltip != null || tooltipProvider != null)

    override fun intrinsic(ctx: GuiContext): Pair<Float, Float>? {
        val s = sprite ?: return null
        val d = ctx.assets.takeIf { it.ready }?.db?.sprite(s) ?: return null
        val n = ctx.naturalSize(s) ?: return null
        return if (d.kind == io.cwmobile.gfx.SpriteKind.CORNERED_TILE) n else (n.first * scale to n.second * scale)
    }

    override fun drawSelf(ctx: GuiContext) {
        val s = sprite ?: return
        if (aw <= 0f || ah <= 0f) return
        val p = progress ?: (rawFrame.coerceIn(0, 100) / 100f).let { if (rawFrame <= 0) 1f else it }
        ctx.sprite(s, ax, ay, aw, ah, frame, p, flagTag, ideology, alpha, tint)
    }
}

/** buttonType: sprite with frames for normal / pressed (and checked), optional caption. */
open class ButtonNode(name: String) : IconNode(name) {
    var text: String? = null
    var font: String? = null
    var enabled = true
    var pressed = false
    var checked = false
    var checkbox = false
    /** When set, forces the drawn frame (e.g. for selected speed steps). */
    var frameOverride: Int? = null
    var textMarkup: String? = null
    override val hittable: Boolean get() = enabled && visible

    override fun drawSelf(ctx: GuiContext) {
        val s = sprite
        if (s != null && aw > 0f && ah > 0f) {
            val n = ctx.spriteFrames(s)
            val f = frameOverride ?: if (checkbox) {
                if (checked) (if (n > 2 && pressed) 3 else 1) else (if (n > 2 && pressed) 2 else 0)
            } else if (!enabled && n > 3) 3 else if (pressed && n > 1) (if (n > 2) 2 else 1) else 0
            ctx.sprite(s, ax, ay, aw, ah, f.coerceIn(0, maxOf(0, n - 1)), progress ?: 1f, flagTag, ideology, alpha, tint)
        }
        val t = textMarkup
        if (!t.isNullOrEmpty()) {
            val f = ctx.font(font) ?: return
            var lay = capLayout
            if (lay == null || capFontObj !== f || capMarkup != t || capFontName != font) {
                lay = RichLayout(t, f, ctx.fontColor(font), ctx.colorsFor(font), 0f) { n -> ctx.iconWidth(n, f.data.lineHeight) }
                capLayout = lay; capFontObj = f; capMarkup = t; capFontName = font
            }
            val top = ay + (ah - lay.height) / 2f
            TextNode.drawLayout(ctx, lay, ax, top, aw, 1, alpha, f.data.lineHeight)
        }
    }

    private var capLayout: RichLayout? = null
    private var capFontObj: Any? = null
    private var capMarkup: String? = null
    private var capFontName: String? = null
}

/** instantTextBoxType / textBoxType / editBoxType: markup text in a box. */
open class TextNode(name: String) : GuiNode("text", name) {
    var font: String? = null
    var markup: String = ""
    /** 0 left, 1 centre, 2 right */
    var align = 0
    /** 0 top, 1 centre, 2 bottom */
    var valign = 0
    var maxW = 0f
    var maxH = 0f
    var fixedSize = false
    /** instantTextBoxType labels grow instead of wrapping unless fixedsize; textBoxType wraps. */
    var wrap = true
    var borderX = 0f
    var borderY = 0f
    var backgroundSprite: String? = null
    var colorOverride: Int? = null

    fun setText(m: String) { markup = m }

    private var cache: RichLayout? = null
    private var kFont: String? = null
    private var kMaxW = 0f
    private var kBorderX = 0f
    private var kColor: Int? = null
    private var kMarkup: String? = null
    private var kFontObj: Any? = null

    override fun intrinsic(ctx: GuiContext): Pair<Float, Float>? {
        val lay = layoutFor(ctx) ?: return null
        val w = if (maxW > 0f) maxW else lay.width + borderX * 2
        val h = if (maxH > 0f) maxH else lay.height + borderY * 2
        return w to h
    }

    fun layoutFor(ctx: GuiContext): RichLayout? {
        val f = ctx.font(font) ?: return null
        val c = cache
        if (c != null && kFontObj === f && kFont == font && kMaxW == maxW && kBorderX == borderX && kColor == colorOverride && kMarkup == markup) return c
        val base = colorOverride ?: ctx.fontColor(font)
        val lay = RichLayout(markup, f, base, ctx.colorsFor(font), if (maxW > 0f && (wrap || fixedSize)) maxW - borderX * 2 else 0f) { n -> ctx.iconWidth(n, f.data.lineHeight) }
        cache = lay; kFontObj = f; kFont = font; kMaxW = maxW; kBorderX = borderX; kColor = colorOverride; kMarkup = markup
        return lay
    }

    override fun drawSelf(ctx: GuiContext) {
        backgroundSprite?.let { if (aw > 0 && ah > 0) ctx.sprite(it, ax, ay, aw, ah, alpha = alpha) }
        if (markup.isEmpty()) return
        val lay = layoutFor(ctx) ?: return
        val f = lay.font
        val textH = lay.height
        val top = when (valign) { 1 -> ay + (ah - textH) / 2f; 2 -> ay + ah - textH - borderY; else -> ay + borderY }
        val boxW = aw - borderX * 2
        // single-line text wider than its .gui box is shrunk to fit (the game scales such labels instead of overflowing)
        if (boxW > 4f && lay.lines.size == 1 && lay.width > boxW + 0.5f) {
            val s = (boxW / lay.width).coerceAtLeast(0.55f)
            val px = when (align) { 1 -> ax + borderX + boxW / 2f; 2 -> ax + borderX + boxW; else -> ax + borderX }
            val py = ctx.guiH - top - lay.lineHeight / 2f
            val b = ctx.batch
            b.flush()
            val saved = tmpSaved.set(b.transformMatrix)
            b.transformMatrix = tmpM.idt().translate(px, py, 0f).scale(s, s, 1f).translate(-px, -py, 0f).mulLeft(saved)
            drawLayout(ctx, lay, ax + borderX, top, boxW, align, alpha, f.data.lineHeight)
            b.flush()
            b.transformMatrix = saved
            return
        }
        drawLayout(ctx, lay, ax + borderX, top, boxW, align, alpha, f.data.lineHeight)
    }

    companion object {
        private val tmpSaved = com.badlogic.gdx.math.Matrix4()
        private val tmpM = com.badlogic.gdx.math.Matrix4()

        fun drawLayout(ctx: GuiContext, lay: RichLayout, x: Float, top: Float, boxW: Float, align: Int, alpha: Float, lineH: Float) {
            lay.draw(ctx.batch, x, ctx.guiH - top, boxW, align, alpha) { n, ix, iy, iw -> ctx.drawInlineIcon(n, ix, iy, iw, lineH) }
        }

        /** One-off helper for captions: draw [markup] aligned inside a box. */
        fun drawText(ctx: GuiContext, markup: String, font: String?, x: Float, y: Float, w: Float, h: Float, align: Int, valign: Int, pad: Float, alpha: Float) {
            val f = ctx.font(font) ?: return
            val lay = RichLayout(markup, f, ctx.fontColor(font), ctx.colorsFor(font), 0f) { n -> ctx.iconWidth(n, f.data.lineHeight) }
            val top = when (valign) { 1 -> y + (h - lay.height) / 2f; 2 -> y + h - lay.height - pad; else -> y + pad }
            drawLayout(ctx, lay, x + pad, top, w - pad * 2, align, alpha, f.data.lineHeight)
        }
    }
}

/** gridBoxType: children are placed in slots of [slotW] x [slotH], [maxPerRow] per row. Add slots with [add]. */
class GridNode(name: String) : GuiNode("grid", name) {
    var slotW = 0f
    var slotH = 0f
    var maxPerRow = 1
    var format = Anchor.UPPER_LEFT
    var spacing = 0f
    override val fillsParentWithoutSize: Boolean get() = false
    /** When true the grid clips to its box and scrolls vertically by dragging. */
    var scrollable = false
        set(v) { field = v; clipping = v }
    var scroll = 0f
    var contentH = 0f
    override val hittable: Boolean get() = scrollable

    fun scrollBy(d: Float) { scroll = (scroll + d).coerceIn(0f, maxOf(0f, contentH - ah)) }

    override fun layoutChildren(ctx: GuiContext) {
        var i = 0
        for (c in children) {
            if (!c.visible) continue
            val col = i % maxPerRow
            val row = i / maxPerRow
            c.layout(ctx, ax + col * (slotW + spacing), ay + row * (slotH + spacing) - scroll, slotW, slotH)
            i++
        }
        contentH = ((i + maxPerRow - 1) / maxPerRow) * (slotH + spacing)
    }
}

/**
 * listboxType / smoothListboxType / overlappingElementsBoxType: children stacked vertically (or horizontally for
 * overlapping boxes), clipped to the box, scrolled by dragging.
 */
class ListNode(type: String, name: String) : GuiNode(type, name) {
    var spacing = 0f
    var horizontal = false
    var scroll = 0f
    var contentSize = 0f
    override val hittable: Boolean get() = true

    init { clipping = true }

    override fun layoutChildren(ctx: GuiContext) {
        layoutOnce(ctx)
        // a kept scroll value may now exceed a shorter content (list rebuilt with fewer rows): clamp and lay out again
        val max = maxOf(0f, contentSize - (if (horizontal) aw else ah))
        if (scroll > max || scroll < 0f) { scroll = scroll.coerceIn(0f, max); layoutOnce(ctx) }
    }

    private fun layoutOnce(ctx: GuiContext) {
        var off = -scroll
        for (c in children) {
            if (!c.visible) continue
            if (horizontal) {
                c.layout(ctx, ax + off, ay, c.wDim?.resolve(aw) ?: 0f, ah)
                off += c.aw + spacing
            } else {
                c.layout(ctx, ax, ay + off, aw, 0f)
                off += c.ah + spacing
            }
        }
        contentSize = off + scroll
    }

    fun scrollBy(d: Float) {
        val view = if (horizontal) aw else ah
        scroll = (scroll + d).coerceIn(0f, maxOf(0f, contentSize - view))
    }
}

/** scrollbarType / extendedScrollbarType: parsed so lookups succeed; drawing is left to the owning list. */
class ScrollbarNode(type: String, name: String) : GuiNode(type, name) {
    var slider: String? = null
    var track: String? = null
}

/** positionType: named point, used by code to attach things; not drawn. */
class PositionNode(name: String) : GuiNode("position", name)

/** A window with `drag_scroll`: clips its children and pans them in both axes when dragged (tech tree folders). */
class ScrollContainerNode(type: String, name: String) : ContainerNode(type, name) {
    var sx = 0f
    var sy = 0f
    var contentW = 0f
    var contentH = 0f
    override val hittable: Boolean get() = true

    init { clipping = true }

    override fun layoutChildren(ctx: GuiContext) {
        for (c in children) c.layout(ctx, ax - sx, ay - sy, aw, ah)
        var mw = 0f; var mh = 0f
        for (c in children) { mw = maxOf(mw, c.ax + c.aw - (ax - sx)); mh = maxOf(mh, c.ay + c.ah - (ay - sy)) }
        contentW = mw; contentH = mh
    }

    fun scrollBy(dx: Float, dy: Float) {
        sx = (sx + dx).coerceIn(0f, maxOf(0f, contentW - aw))
        sy = (sy + dy).coerceIn(0f, maxOf(0f, contentH - ah))
    }
}
