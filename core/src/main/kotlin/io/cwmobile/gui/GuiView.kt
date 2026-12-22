package io.cwmobile.gui

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.InputAdapter
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import io.cwmobile.gfx.GfxAssets

/**
 * Touch sizing shared by the interpreted gui and the code-built widgets. [density] is the screen density (1 = 160 dpi; `-Dcw.density=3`
 * pretends a phone on the desktop); [MIN_TARGET_DP] is the 48 dp minimum touch target. The PC gui draws many buttons smaller than that,
 * so [GuiView] widens the touch area of small buttons and icons instead of redrawing them (see `GuiView.slopHit`).
 */
object Touch {
    const val MIN_TARGET_DP = 48f
    var density: Float = 1f
        set(v) { field = v.coerceIn(0.75f, 6f) }

    /**
     * The container a drag that started on [n] should scroll: the nearest ancestor that really has more content than box. A list that fits
     * its box (or a grid that is not scrollable) is skipped so the drag reaches the longer list behind it instead of dying there. When
     * none can scroll, the nearest scroller is returned anyway (the drag is then swallowed, not passed to the map).
     */
    fun scrollerOf(n: GuiNode?): GuiNode? {
        var c = n
        var first: GuiNode? = null
        while (c != null) {
            val can = when (c) {
                is ListNode -> c.contentSize > (if (c.horizontal) c.aw else c.ah) + 0.5f
                is ScrollContainerNode -> c.contentW > c.aw + 0.5f || c.contentH > c.ah + 0.5f
                is GridNode -> if (c.scrollable) c.contentH > c.ah + 0.5f else null
                else -> null
            }
            if (can != null) { if (first == null) first = c; if (can) return c }
            c = c.parent
        }
        return first
    }

    fun init() {
        density = System.getProperty("cw.density")?.toFloatOrNull() ?: (try { com.badlogic.gdx.Gdx.graphics.density } catch (_: Throwable) { 1f })
    }

    fun dp(v: Float) = v * density
    /** Smallest touch edge in screen pixels. */
    val minTargetPx: Float get() = dp(MIN_TARGET_DP)

    /**
     * The button or icon (of [root]) whose touch area, widened to [minGui] gui units on each edge, contains the point, nearest centre first.
     * Nodes inside a clipping container only count when the point is inside that container's box (a scrolled-away row stays dead).
     */
    fun slopHit(root: GuiNode, px: Float, py: Float, minGui: Float): GuiNode? {
        var best: GuiNode? = null
        var bestD = Float.MAX_VALUE
        fun visit(n: GuiNode, clipped: Boolean) {
            if (!n.visible) return
            if (n.clipping && !n.contains(px, py)) return
            if (n is IconNode && n.hittable && n.aw > 0f && n.ah > 0f && (n.onClick != null || n.tooltip != null || n.tooltipProvider != null)) {
                val cx = n.ax + n.aw / 2f; val cy = n.ay + n.ah / 2f
                val hw = Math.max(n.aw, minGui) / 2f; val hh = Math.max(n.ah, minGui) / 2f
                if (Math.abs(px - cx) <= hw && Math.abs(py - cy) <= hh) {
                    val d = (px - cx) * (px - cx) + (py - cy) * (py - cy)
                    if (d < bestD) { bestD = d; best = n }
                }
            }
            for (c in n.children) visit(c, clipped || n.clipping)
        }
        visit(root, false)
        return best
    }
}

/**
 * Global GUI scale. The PC UI is laid out for ~1080p; on a phone the visible height is [DESIGN_HEIGHT] gui units
 * multiplied by a user factor (settings screen / `cw.uiScale` system property / saved preference).
 */
object GuiSettings {
    const val DESIGN_HEIGHT = 720f
    const val MIN = 0.5f
    const val MAX = 2.5f

    /** User multiplier on top of the automatic scale (1 = default). */
    var factor: Float = 1f
        set(v) { field = v.coerceIn(MIN, MAX) }

    /** Pause the clock while a full-screen panel is open (the PC game does this on several screens). */
    var autoPause: Boolean = true

    /** Loads every setting (language, scale, auto-pause, autosave...) from [io.cwmobile.i18n.Settings]. */
    fun load() = io.cwmobile.i18n.Settings.load()

    fun save() = io.cwmobile.i18n.Settings.save()

    /** Screen pixels per gui unit for a window of [heightPx]. */
    fun scaleFor(heightPx: Int): Float = heightPx / DESIGN_HEIGHT * factor
}

/**
 * Owns the SpriteBatch, camera and root windows; draws them each frame and turns touches into button clicks, drags
 * into list scrolling and long-presses into tooltips. Use as an InputProcessor placed before the map.
 */
class GuiView(
    assets: GfxAssets,
    formatter: LocFormatter?,
    locCtx: LocContext,
    fallbackFont: BitmapFont?,
) : InputAdapter() {
    val batch = io.cwmobile.gfx.CachingBatch()
    private val layer = io.cwmobile.gfx.LayerCache(batch, "gui")
    val ctx = GuiContext(assets, batch, formatter, locCtx, fallbackFont)
    val camera = OrthographicCamera()
    val roots = ArrayList<GuiNode>()
    /** True while a text field has the keyboard: typed letters must not trigger GUI shortcuts. */
    var textFocus: () -> Boolean = { false }

    /** Called for a long-press when no node tooltip applies (or null). */
    var onLongPress: ((GuiNode) -> Unit)? = null

    private var pressed: GuiNode? = null
    private var downX = 0f
    private var downY = 0f
    private var lastY = 0f
    private var lastX = 0f
    private var downTime = 0f
    private var moved = false
    private var longFired = false
    private var tipMarkup: String? = null
    private var tipNode: GuiNode? = null
    private var tipUntil = 0f

    var width = 0
        private set
    var height = 0
        private set

    init { ctx.camera = camera }

    fun resize(w: Int, h: Int) {
        width = w; height = h
        val s = GuiSettings.scaleFor(h)
        ctx.scale = s
        ctx.guiW = w / s
        ctx.guiH = h / s
        camera.setToOrtho(false, ctx.guiW, ctx.guiH)
        camera.update()
    }

    fun add(n: GuiNode) { roots.add(n) }
    fun remove(n: GuiNode) { roots.remove(n) }

    fun find(name: String): GuiNode? { for (r in roots) r.find(name)?.let { return it }; return null }

    /** Bottom edge in screen pixels of a named node after the last frame (for placing other UI below it). */
    fun bottomPx(name: String): Float = find(name)?.let { (it.ay + it.ah) * ctx.scale } ?: 0f

    fun render(delta: Float) {
        if (!ctx.assets.ready) return
        if (width != Gdx.graphics.width || height != Gdx.graphics.height) resize(Gdx.graphics.width, Gdx.graphics.height)
        ctx.time += delta
        io.cwmobile.Perf.begin(io.cwmobile.Perf.GUI_LAYOUT)
        for (r in roots) {
            layoutRoot(r)
            if (r.fitWindow && r.visible && fitWindow(r)) layoutRoot(r)
        }
        io.cwmobile.Perf.end(io.cwmobile.Perf.GUI_LAYOUT)
        // long press -> tooltip
        val p = pressed
        if (p != null && !moved && !longFired && ctx.time - downTime > LONG_PRESS) {
            longFired = true
            showTooltip(p)
            onLongPress?.invoke(p)
        }
        io.cwmobile.Perf.begin(io.cwmobile.Perf.GUI_DRAW)
        // the layer is recorded first; when it looks like last frame's, the cached picture is blitted instead of redrawing
        layer.render { drawLayer() }
        io.cwmobile.Perf.end(io.cwmobile.Perf.GUI_DRAW)
    }

    private fun layoutRoot(r: GuiNode) {
        val rs = r.rootScale
        if (rs == 1f) r.layout(ctx, 0f, 0f, ctx.guiW, ctx.guiH)
        else {
            // a window shown smaller than the rest of the gui: lay it out in a virtual gui that is 1/rs the size (see drawLayer)
            val gw = ctx.guiW; val gh = ctx.guiH
            ctx.guiW = gw / rs; ctx.guiH = gh / rs
            r.layout(ctx, 0f, 0f, ctx.guiW, ctx.guiH)
            ctx.guiW = gw; ctx.guiH = gh
        }
    }

    /**
     * Keeps a window (a root with [GuiNode.fitWindow]) on the screen: the PC windows are laid out for 1080p and several are taller than a
     * 19.5:9 phone (the production window lost its title behind the top bar). The window is shrunk to the free height and width (never
     * bigger than the scale the panel asked for) and then moved down below the top bar, or up from the bottom edge. Returns true when
     * the root needs a second layout pass.
     */
    private fun fitWindow(r: GuiNode): Boolean {
        if (capFullHeight(r, r.rootScale)) return true
        val e = windowExtent(r) ?: return false
        if (e[2] <= 0f || e[3] <= 0f) return false
        if (r.baseScale < 0f) r.baseScale = r.rootScale
        val avail = ctx.guiH - FIT_TOP
        if (System.getProperty("cw.fitlog") != null) com.badlogic.gdx.Gdx.app.log("Fit", r.name + " ext=" + e.joinToString(",") + " rs=" + r.rootScale + " guiH=" + ctx.guiH)
        val want = minOf(r.baseScale, avail / e[3], (ctx.guiW - 4f) / e[2]).coerceAtLeast(FIT_MIN)
        var changed = false
        if (Math.abs(want - r.rootScale) > 0.004f) { r.rootScale = want; changed = true }
        val rs = r.rootScale
        val top = e[1] * rs
        val bottom = (e[1] + e[3]) * rs
        var shift = 0f
        if (bottom > ctx.guiH) shift = ctx.guiH - bottom
        if (top + shift < FIT_TOP) shift = FIT_TOP - top
        if (Math.abs(shift) > 0.5f && !changed) { r.y += shift / rs; changed = true }
        return changed
    }

    /**
     * The box (x, y, w, h in the root's own gui units) of the visible window inside [r]: a root with no size of its own fills the screen, so
     * the box is the union of the nodes that do have an explicit size.
     */
    private fun windowExtent(n: GuiNode): FloatArray? {
        if (!n.visible) return null
        if (n.wDim != null && n.hDim != null && n.aw > 0f && n.ah > 0f) return floatArrayOf(n.ax, n.ay, n.aw, n.ah)
        var out: FloatArray? = null
        for (c in n.children) {
            val e = windowExtent(c) ?: continue
            val o = out
            if (o == null) { out = e; continue }
            val x0 = minOf(o[0], e[0]); val y0 = minOf(o[1], e[1])
            val x1 = maxOf(o[0] + o[2], e[0] + e[2]); val y1 = maxOf(o[1] + o[3], e[1] + e[3])
            out = floatArrayOf(x0, y0, x1 - x0, y1 - y0)
        }
        return out
    }

    /**
     * A window whose height is 100% of the screen would end up under the top bar: its height becomes "parent minus the top bar" instead
     * (a negative absolute [Dim]), so the whole window shows below the bar and its bottom-anchored parts stay on screen.
     */
    private fun capFullHeight(n: GuiNode, rs: Float): Boolean {
        val h = n.hDim
        if (n.capFull || (h != null && h.pct && h.v >= 99.5f && n.wDim != null)) {
            val want = -FIT_TOP / rs
            if (n.capFull && h != null && Math.abs(h.v - want) < 0.01f) return false
            n.capFull = true; n.hDim = Dim(want, false)
            return true
        }
        var any = false
        for (c in n.children) if (c.visible && n.hDim == null && capFullHeight(c, rs)) any = true
        return any
    }

    private fun drawLayer() {
        batch.projectionMatrix = camera.combined
        batch.begin()
        for (r in roots) {
            val rs = r.rootScale
            if (rs == 1f || !r.visible) { r.draw(ctx); continue }
            val gw = ctx.guiW; val gh = ctx.guiH
            ctx.guiW = gw / rs; ctx.guiH = gh / rs
            scaledCam.setToOrtho(false, ctx.guiW, ctx.guiH); scaledCam.update()
            batch.projectionMatrix = scaledCam.combined
            ctx.camera = scaledCam  // clip rectangles (lists, grids) are computed with the camera the window is drawn with
            r.draw(ctx)
            ctx.camera = camera
            batch.projectionMatrix = camera.combined
            ctx.guiW = gw; ctx.guiH = gh
        }
        drawTooltip()
        batch.end()
    }

    val cacheHits: Int get() = layer.hits
    val cacheMisses: Int get() = layer.misses

    /** Show a tooltip box next to a gui-unit rectangle (for things that are not nodes, like world-space items). */
    fun showTipAt(markup: String, gx: Float, gy: Float, w: Float, h: Float) {
        tipMarkup = ctx.formatter?.format(markup, ctx.locCtx) ?: markup
        tipNode = GuiNode("tip", "tip").also { it.ax = gx; it.ay = gy; it.aw = w; it.ah = h }
        tipUntil = ctx.time + 6f
    }

    fun hideTip() { tipMarkup = null }

    private fun showTooltip(n: GuiNode) {
        val t = n.tooltipProvider?.invoke() ?: n.tooltip ?: return
        tipMarkup = ctx.formatter?.key(t, ctx.locCtx) ?: t
        var root: GuiNode = n
        while (root.parent != null) root = root.parent!!
        val rs = root.rootScale
        tipNode = if (rs == 1f) n else GuiNode("tip", "tip").also { it.ax = n.ax * rs; it.ay = n.ay * rs; it.aw = n.aw * rs; it.ah = n.ah * rs }
        tipUntil = ctx.time + 4f
    }

    private fun drawTooltip() {
        val m = tipMarkup ?: return
        val n = tipNode ?: return
        if (ctx.time > tipUntil && pressed == null) { tipMarkup = null; return }
        val f = ctx.font("hoi_16mbs") ?: return
        val lay = RichLayout(m, f, ctx.fontColor("hoi_16mbs"), ctx.colorsFor("hoi_16mbs"), 320f) { nm -> ctx.iconWidth(nm, f.data.lineHeight) }
        val styled = ctx.assets.ready && ctx.assets.db.sprite("console_background2") != null
        val pad = if (styled) 24f else 8f
        val bw = maxOf(lay.width + pad * 2, 100f)
        val bh = maxOf(lay.height + pad * 2, 100f)
        var bx = n.ax + n.aw / 2f - bw / 2f
        var by = n.ay + n.ah + 6f
        if (by + bh > ctx.guiH) by = n.ay - bh - 6f
        bx = bx.coerceIn(2f, maxOf(2f, ctx.guiW - bw - 2f))
        // the game's tooltip frame (common/console_background2 sprite); the code-drawn box is the fallback
        if (!(styled && ctx.sprite("console_background2", bx, by, bw, bh, alpha = 1f))) {
            ctx.fillRect(bx - 1.5f, by - 1.5f, bw + 3f, bh + 3f, 0xC8A050FF.toInt(), 0.9f)
            ctx.fillRect(bx, by, bw, bh, 0x101418FF, 0.96f)
        }
        TextNode.drawLayout(ctx, lay, bx + pad, by + pad, lay.width, 0, 1f, f.data.lineHeight)
    }

    // ------------------------------------------------------------------ input

    private val scaledCam = com.badlogic.gdx.graphics.OrthographicCamera()

    private fun topHit(gx: Float, gy: Float): GuiNode? {
        for (i in roots.indices.reversed()) {
            val r = roots[i]
            val rs = r.rootScale
            val exact = r.hit(gx / rs, gy / rs)
            // a small button or icon near the touch wins over the background of the window it sits on
            if (exact is IconNode) return exact
            Touch.slopHit(r, gx / rs, gy / rs, Touch.minTargetPx / (ctx.scale * rs))?.let { return it }
            if (exact != null) return exact
        }
        return null
    }

    /** [n]'s release test: its box widened to the minimum touch target. */
    private fun containsWide(n: GuiNode, gx: Float, gy: Float, rs: Float): Boolean {
        val minGui = Touch.minTargetPx / (ctx.scale * rs)
        val cx = n.ax + n.aw / 2f; val cy = n.ay + n.ah / 2f
        return Math.abs(gx - cx) <= Math.max(n.aw, minGui) / 2f && Math.abs(gy - cy) <= Math.max(n.ah, minGui) / 2f
    }

    /** True if the gui would take a touch at the screen pixel (so the map should not react). */
    fun wants(sx: Int, sy: Int): Boolean = topHit(sx / ctx.scale, sy / ctx.scale) != null

    override fun touchDown(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        if (pointer != 0) return false
        val gx = screenX / ctx.scale
        val gy = screenY / ctx.scale
        tipMarkup = null
        val h = topHit(gx, gy) ?: return false
        pressed = h
        downX = screenX.toFloat(); downY = screenY.toFloat(); lastX = downX; lastY = downY
        downTime = ctx.time
        moved = false; longFired = false
        if (h is ButtonNode) h.pressed = true
        return true
    }

    private fun scroller(n: GuiNode?): GuiNode? = Touch.scrollerOf(n)

    override fun touchDragged(screenX: Int, screenY: Int, pointer: Int): Boolean {
        val p = pressed ?: return false
        if (!moved && (Math.abs(screenX - downX) > SLOP * ctx.scale || Math.abs(screenY - downY) > SLOP * ctx.scale)) {
            moved = true
            if (p is ButtonNode) p.pressed = false
        }
        if (moved) {
            when (val sc = scroller(p)) {
                is ListNode -> sc.scrollBy(if (sc.horizontal) -(screenX - lastX) / ctx.scale / rootScaleOf(sc) else -(screenY - lastY) / ctx.scale / rootScaleOf(sc))
                is GridNode -> sc.scrollBy(-(screenY - lastY) / ctx.scale / rootScaleOf(sc))
                is ScrollContainerNode -> sc.scrollBy(-(screenX - lastX) / ctx.scale / rootScaleOf(sc), -(screenY - lastY) / ctx.scale / rootScaleOf(sc))
                else -> {}
            }
        }
        lastX = screenX.toFloat(); lastY = screenY.toFloat()
        return true
    }

    override fun touchUp(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        val p = pressed ?: return false
        pressed = null
        if (p is ButtonNode) p.pressed = false
        val rs = rootScaleOf(p)
        if (!moved && !longFired && (p.contains(screenX / ctx.scale / rs, screenY / ctx.scale / rs) || (p is IconNode && containsWide(p, screenX / ctx.scale / rs, screenY / ctx.scale / rs, rs)))) activate(p)
        return true
    }

    private fun rootScaleOf(n: GuiNode): Float { var r = n; while (r.parent != null) r = r.parent!!; return r.rootScale }

    private fun activate(n: GuiNode) {
        if (n is ButtonNode && n.checkbox) n.checked = !n.checked
        n.onClick?.invoke()
    }

    override fun scrolled(amountX: Float, amountY: Float): Boolean {
        val gx = Gdx.input.x / ctx.scale
        val gy = Gdx.input.y / ctx.scale
        val h = topHit(gx, gy)
        if (h is ListNode) { h.scrollBy(amountY * 30f); return true }
        if (h is GridNode) { h.scrollBy(amountY * 30f); return true }
        if (h is ScrollContainerNode) { h.scrollBy(amountX * 30f, amountY * 30f); return true }
        return false
    }

    override fun keyDown(keycode: Int): Boolean {
        // Escape/back belong to the screen (close panel, then main menu); hidden windows also declare ESCAPE shortcuts
        if (keycode == Input.Keys.ESCAPE || keycode == Input.Keys.BACK) return false
        if (textFocus()) return false
        val name = Input.Keys.toString(keycode)?.uppercase() ?: return false
        var handled = false
        for (r in roots.toList()) r.walk { n ->
            if (!handled && n.visible && n.onClick != null) {
                val sc = n.shortcut?.uppercase() ?: return@walk
                if (sc == name || (sc == "KP_PLUS" && keycode == Input.Keys.PLUS) || (sc == "KP_MINUS" && keycode == Input.Keys.MINUS)) {
                    if (n !is ButtonNode || n.enabled) { activate(n); handled = true }
                }
            }
        }
        return handled
    }

    fun dispose() { layer.dispose(); batch.dispose(); ctx.dispose() }

    companion object {
        /** Gui units kept free at the top of the screen for the top bar when a window is fitted, and the smallest fit scale. */
        const val FIT_TOP = 78f
        const val FIT_MIN = 0.45f
        const val LONG_PRESS = 0.45f
        const val SLOP = 10f
    }
}
