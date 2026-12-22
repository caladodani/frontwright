package io.cwmobile.ui

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.InputAdapter
import com.badlogic.gdx.InputMultiplexer
import com.badlogic.gdx.ScreenAdapter
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.input.GestureDetector
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.math.Vector3
import com.badlogic.gdx.utils.Align
import io.cwmobile.CwMobileGame
import io.cwmobile.game.FocusEdge
import io.cwmobile.game.FocusNode
import io.cwmobile.game.FocusStatus
import io.cwmobile.game.FocusText
import io.cwmobile.game.GameSession
import io.cwmobile.gui.*
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow

/**
 * National focus tree built from interface/nationalfocusview.gui. The tree itself is drawn in a pannable, pinch-zoomable
 * world (units = gui units) using the game's own focus frames, goal icons and link tiles; the chrome (title, close
 * button, detail window, top bar) is interpreted from the .gui file.
 */
class FocusScreen(private val app: CwMobileGame, private val session: GameSession) : ScreenAdapter() {
    private val data = session.data
    private val loc = data.localisation
    private val layoutModel = session.layout
    private val assets = app.assets
    private val gui = GuiView(assets, app.formatter(), LocContext(data, session.date).also { it.scopes["Root"] = session.playerTag }, app.kit.fontNormal)
    private val lib = GuiLibrary(app.dataRoot, app.formatter(), gui.ctx.locCtx)
    private val wb = SpriteBatch()
    private val screenCam = OrthographicCamera()
    private val cam = OrthographicCamera()
    private val glyphs = GlyphLayout()
    private val linkFrameOverride: Int? = System.getProperty("cw.linkFrame")?.toIntOrNull()
    private val nameLayouts = HashMap<String, NameLayout>()
    private val tmp = Vector3()
    private var topBar: TopBar? = null
    private var chrome: GuiNode? = null
    private var detail: GuiNode? = null
    private var selected: FocusNode? = null
    private var viewW = 1
    private var viewH = 1

    // world metrics in gui units (y grows down)
    private val spacingX = 96f
    private val spacingY = 130f
    private val itemW = 165f

    private fun cx(n: FocusNode) = n.gx * spacingX
    private fun top(n: FocusNode) = n.gy * spacingY
    private val focusNames = io.cwmobile.game.FocusNames(data, app.formatter() ?: LocFormatter(loc))
    private val nameCache = HashMap<String, String>()
    private val nameMarkupCache = HashMap<String, String>()

    /** Plain focus name with scripted localisation resolved for the player's government (cached; the id when nothing resolves). */
    private fun nameOf(id: String): String = nameCache.getOrPut(id) {
        val f = layoutModel?.get(id)?.focus
        if (f == null) loc.display(id, id).ifBlank { id } else focusNames.name(f, session.playerTag, session.date) { session.completed }
    }

    private fun descOf(f: io.cwmobile.data.Focus): String =
        focusNames.descMarkup(f, session.playerTag, session.date) { session.completed }

    private class NameLayout(val g: GlyphLayout, val scale: Float)

    init {
        gui.ctx.locCtx.date = session.date
        try {
            if (lib.loadFile("interface/nationalfocusview.gui")) {
                chrome = lib.build("nationalfocusview")?.also { c ->
                    (c as? ContainerNode)?.background = null
                    c.hideAll("find_view", "filter_container", "filter_grid_main_container", "shortcut_grid_container", "toggle_shortcuts", "zoom_slider_container")
                    c.find("tree")?.let { (it as? ContainerNode)?.background = null; it.clearItems() }
                    c.setText("national_focus_title", "§H" + loc.display("NATIONAL_FOCUS_TITLE", "National Focus") + "§!")
                    c.button("close_button")?.onClick = { back() }
                    gui.add(c)
                }
                detail = lib.build("national_focus_detail_view")?.also { d ->
                    d.dockRight(10f, 84f)
                    d.visible = false
                    d.button("close")?.onClick = { select(null) }
                    gui.add(d)
                }
            }
            lib.loadFile("interface/topbar.gui")
            val tb = TopBar(gui, lib, session, app.model!!, TopBar.Actions(
                menu = { back() }, country = { back() }, focus = { }, onUnavailable = { },
            ), { app.mapView?.units?.economy }, { app.mapView?.units?.let { it.economy == null && it.world == null } ?: false })
            if (tb.available) topBar = tb
        } catch (t: Throwable) {
            Gdx.app.error("CwMobile", "Focus gui failed", t)
        }
        if (layoutModel != null) {
            if (System.getProperty("cw.autoFocus") == "true" && session.currentFocus == null) {
                layoutModel.nodes.firstOrNull { session.focusStatus(it) == FocusStatus.AVAILABLE }?.let { session.startFocus(it.id) }
            }
            System.getProperty("cw.focusSelect")?.let { id -> layoutModel[id]?.let { select(it) } }
        }
    }

    private fun back() { Gdx.app.postRunnable { app.showGame(session) } }

    // ---------- selection / detail window ----------

    private fun sprite(ok: String?, vararg alt: String): String? = (listOfNotNull(ok) + alt).firstOrNull { assets.db.sprite(it) != null }

    private fun select(n: FocusNode?) {
        selected = n
        val d = detail ?: return
        if (n == null) { d.visible = false; return }
        val l = layoutModel ?: return
        val f = n.focus
        val st = session.focusStatus(n)
        d.visible = true
        d.setText("name", "§H" + nameOf(f.id) + "§!")
        d.icon("symbol")?.sprite = sprite(f.icon, "GFX_goal_unknown")
        d.setText("desc", descOf(f))
        (d.find("desc") as? TextNode)?.let { it.fixedSize = true }
        d.setText("reward", FocusText.reward(data, f))
        (d.find("reward") as? TextNode)?.let { it.fixedSize = true }
        val pre = if (f.prerequisites.isEmpty()) "" else f.prerequisites.joinToString("\n") { g -> g.joinToString("  or  ") { loc.display(it, it) } }
        var preText = if (pre.isEmpty()) "" else "§Y" + loc.display("FOCUS_PREREQUISITES", "Requires") + "§!\n" + pre
        val ex = l.exclusiveWith(f.id)
        if (ex.isNotEmpty()) preText += "\n§RExcludes§! " + ex.joinToString { loc.display(it, it) }
        d.setText("prerequisites", preText)
        (d.find("prerequisites") as? TextNode)?.let { it.fixedSize = true }
        val days = l.daysFor(f)
        d.setText("status", when (st) {
            FocusStatus.COMPLETED -> "Completed"
            FocusStatus.IN_PROGRESS -> "${session.focusDays}/$days days"
            FocusStatus.AVAILABLE -> "$days days"
            FocusStatus.LOCKED -> "Locked"
            FocusStatus.EXCLUDED -> "Excluded"
        })
        d.icon("research_progressbar")?.progress = if (st == FocusStatus.IN_PROGRESS) (session.focusDays.toFloat() / days).coerceIn(0f, 1f) else if (st == FocusStatus.COMPLETED) 1f else 0f
        d.button("start")?.apply {
            visible = st == FocusStatus.AVAILABLE || st == FocusStatus.IN_PROGRESS
            textMarkup = if (st == FocusStatus.IN_PROGRESS) "Cancel" else if (session.currentFocus != null) "Switch" else loc.display("START_FOCUS", "Start")
            onClick = {
                if (st == FocusStatus.IN_PROGRESS) session.cancelFocus() else session.startFocus(f.id)
                select(n)
            }
        }
    }

    private fun tooltipFor(n: FocusNode): String {
        val f = n.focus
        val sb = StringBuilder("§Y").append(nameOf(f.id)).append("§!\n")
        loc.raw(f.id + "_desc")?.let { sb.append(app.formatter()?.format(it, gui.ctx.locCtx) ?: loc.clean(it)).append('\n') }
        val r = FocusText.reward(data, f)
        if (r.isNotEmpty()) sb.append("\n§H").append(loc.display("FOCUS_REWARD", "Completion reward")).append("§!\n").append(r)
        return sb.toString()
    }

    // ---------- camera / input ----------

    private fun nodeAt(sx: Float, sy: Float): FocusNode? {
        val l = layoutModel ?: return null
        val w = cam.unproject(tmp.set(sx, sy, 0f))
        val wy = -w.y // y down
        for (n in l.nodes) {
            if (abs(w.x - cx(n)) <= 70f && wy >= top(n) - 25f && wy <= top(n) + 100f) return n
        }
        return null
    }

    private fun resetCamera() {
        val l = layoutModel ?: return
        val topRows = l.nodes.filter { it.gy <= 2 }.map { cx(it) }.sorted()
        val x = if (topRows.isEmpty()) 0f else topRows[topRows.size / 2]
        cam.zoom = 1f
        cam.position.set(x, -(cam.viewportHeight / 2f) + 135f, 0f)
        clamp()
    }

    private fun clamp() {
        val l = layoutModel ?: return
        val minX = -itemW
        val maxX = l.maxX * spacingX + itemW
        val minY = -(l.maxY * spacingY + 160f)
        val maxY = 60f
        cam.position.x = cam.position.x.coerceIn(minX, max(minX, maxX))
        cam.position.y = cam.position.y.coerceIn(minY, max(minY, maxY))
    }

    private val gestures = object : GestureDetector.GestureListener {
        private var startZoom = 1f
        private var lastInitial = -1f
        override fun touchDown(x: Float, y: Float, pointer: Int, button: Int): Boolean { lastInitial = -1f; gui.hideTip(); return false }
        override fun tap(x: Float, y: Float, count: Int, button: Int): Boolean { select(nodeAt(x, y)); return true }
        override fun longPress(x: Float, y: Float): Boolean {
            val n = nodeAt(x, y) ?: return false
            val sc = gui.ctx.scale
            val w = cam.project(tmp.set(cx(n), -top(n), 0f))
            gui.showTipAt(tooltipFor(n), w.x / sc, (Gdx.graphics.height - w.y) / sc, 40f, 90f / cam.zoom)
            return true
        }
        override fun fling(vx: Float, vy: Float, button: Int) = false
        override fun pan(x: Float, y: Float, dx: Float, dy: Float): Boolean {
            val k = cam.zoom / gui.ctx.scale
            cam.position.add(-dx * k, dy * k, 0f)
            clamp()
            return true
        }
        override fun panStop(x: Float, y: Float, pointer: Int, button: Int) = false
        override fun zoom(initialDistance: Float, distance: Float): Boolean {
            if (initialDistance != lastInitial) { lastInitial = initialDistance; startZoom = cam.zoom }
            cam.zoom = (startZoom * initialDistance / distance).coerceIn(MIN_ZOOM, MAX_ZOOM)
            clamp()
            return true
        }
        override fun pinch(i1: Vector2, i2: Vector2, p1: Vector2, p2: Vector2) = false
        override fun pinchStop() { lastInitial = -1f }
    }

    override fun show() {
        val extra = object : InputAdapter() {
            override fun scrolled(amountX: Float, amountY: Float): Boolean {
                cam.zoom = (cam.zoom * 1.15f.pow(amountY)).coerceIn(MIN_ZOOM, MAX_ZOOM)
                clamp()
                return true
            }
            override fun keyDown(keycode: Int): Boolean {
                when (keycode) {
                    Input.Keys.ESCAPE, Input.Keys.BACK -> Gdx.app.postRunnable { if (selected != null) select(null) else back() }  // predictive back arrives on the UI thread
                    Input.Keys.SPACE -> session.speed = if (session.speed == 0) 3 else 0
                    else -> return false
                }
                return true
            }
        }
        Gdx.input.setCatchKey(Input.Keys.BACK, true)
        Gdx.input.inputProcessor = InputMultiplexer(gui, extra, GestureDetector(8f, 0.4f, 0.9f, 0.15f, gestures))
    }

    override fun resize(width: Int, height: Int) {
        val first = viewW == 1
        viewW = max(1, width)
        viewH = max(1, height)
        gui.resize(width, height)
        val s = gui.ctx.scale
        cam.viewportWidth = width / s
        cam.viewportHeight = height / s
        screenCam.setToOrtho(false, width / s, height / s)
        if (first) resetCamera()
    }

    // ---------- drawing ----------

    private var lastVersion = 0

    override fun render(delta: Float) {
        session.update(delta)
        val ver = session.completed.size * 100000 + (session.currentFocus?.hashCode() ?: 0) + session.focusDays
        if (ver != lastVersion) { lastVersion = ver; selected?.let { select(it) } }
        Gdx.gl.glClearColor(0.06f, 0.08f, 0.11f, 1f)
        Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT)
        topBar?.update()
        val l = layoutModel
        if (assets.ready && viewW > 1) {
            drawBackground()
            if (l != null) {
                cam.update()
                io.cwmobile.Perf.begin(io.cwmobile.Perf.FOCUS_TREE); drawTree(l); io.cwmobile.Perf.end(io.cwmobile.Perf.FOCUS_TREE)
            }
        }
        gui.render(delta)
        if (l == null && assets.ready) {
            val b = gui.ctx.batch
            b.projectionMatrix = gui.camera.combined
            b.begin()
            TextNode.drawText(gui.ctx, "No national focus tree for " + data.countryName(session.playerTag), "hoi_20b", 0f, 300f, gui.ctx.guiW, 40f, 1, 1, 0f, 1f)
            b.end()
        }
    }

    private fun drawBackground() {
        wb.projectionMatrix = screenCam.combined
        wb.begin()
        val w = gui.ctx.guiW
        val h = gui.ctx.guiH
        assets.sprites.draw(wb, "GFX_tiled_bg", 0f, 0f, w, h)
        assets.sprites.draw(wb, "GFX_tiled_focus_bg", 0f, 0f, w, h)
        wb.end()
    }

    private fun spr(name: String, x: Float, topDown: Float, w: Float = 0f, h: Float = 0f, frame: Int = 0): Boolean {
        val nat = if (w <= 0f || h <= 0f) assets.sprites.naturalSize(name) else null
        val ww = if (w > 0f) w else nat?.first ?: return false
        val hh = if (h > 0f) h else nat?.second ?: return false
        return assets.sprites.draw(wb, name, x, -(topDown + hh), ww, hh, frame)
    }

    private fun visible(x: Float, topD: Float): Boolean {
        val hw = cam.viewportWidth * cam.zoom / 2f + 200f
        val hh = cam.viewportHeight * cam.zoom / 2f + 200f
        return abs(x - cam.position.x) <= hw && abs(-topD - cam.position.y) <= hh
    }

    private fun linkTile(name: String, x: Float, topD: Float, frame: Int) { if ((onlyLink == null || onlyLink == name) && visible(x + 8f, topD + 8f)) spr(name, x, topD, 16f, 16f, frame) }

    private fun snap(v: Float) = Math.round(v / 16f) * 16f

    private fun drawEdge(e: FocusEdge, frame: Int) {
        val a = e.from
        val b = e.to
        val x0 = cx(a)
        val y0 = top(a) + 64f
        val x1 = cx(b)
        val y1 = top(b)
        if (b.gy <= a.gy) return
        val ymid = snap(y1 - 24f)
        var y = snap(y0)
        while (y < ymid) { linkTile("GFX_focus_link_up_down", x0 - 8f, y, frame); y += 16f }
        if (x1 == x0) {
            while (y < y1) { linkTile("GFX_focus_link_up_down", x1 - 8f, y, frame); y += 16f }
            return
        }
        val dir = if (x1 > x0) 1 else -1
        linkTile(if (dir > 0) "GFX_focus_link_up_right" else "GFX_focus_link_up_left", x0 - 8f, ymid, frame)
        var x = x0 + dir * 16f
        while ((x1 - x) * dir > 8f) { linkTile("GFX_focus_link_left_right", x - 8f, ymid, frame); x += dir * 16f }
        linkTile(if (dir > 0) "GFX_focus_link_down_left" else "GFX_focus_link_down_right", x1 - 8f, ymid, frame)
        y = ymid + 16f
        while (y < y1) { linkTile("GFX_focus_link_up_down", x1 - 8f, y, frame); y += 16f }
    }

    private val linkKinds = listOf("GFX_focus_link_up_down", "GFX_focus_link_left_right", "GFX_focus_link_up_right", "GFX_focus_link_up_left", "GFX_focus_link_down_left", "GFX_focus_link_down_right")
    private val visEdges = ArrayList<FocusEdge>()
    private val visNodes = ArrayList<io.cwmobile.game.FocusNode>()
    private val bgSizes = HashMap<String, Pair<Float, Float>>()
    private val iconCache = HashMap<String, String?>()
    private val lockedCol = Color(0.75f, 0.75f, 0.75f, 1f)

    /** Draws in passes (link kind by link kind, then plates, icons, overlays, text) so the sprite batch changes texture as rarely as possible. */
    private fun drawTree(l: io.cwmobile.game.FocusLayout) {
        Gdx.gl.glEnable(GL20.GL_BLEND)
        wb.projectionMatrix = cam.combined
        wb.begin()
        visEdges.clear(); visNodes.clear()
        for (e in l.edges) {
            if (!visible(cx(e.from), top(e.from)) && !visible(cx(e.to), top(e.to))) continue
            visEdges.add(e)
        }
        for (k in linkKinds) {
            onlyLink = k
            for (e in visEdges) drawEdge(e, linkFrameOverride ?: if (e.from.id in session.completed) 0 else 1)
        }
        onlyLink = null
        for ((a, b) in l.exclusivePairs) {
            if (!visible(cx(a), top(a)) && !visible(cx(b), top(b))) continue
            val mx = (cx(a) + cx(b)) / 2f
            spr("GFX_focus_link_exclusive", mx - 16f, top(a) + 24f, 0f, 0f, 0)
        }
        // focuses that share a grid cell (alternative branches): the later one wins, as when each node was painted over the previous
        val seen = HashSet<Long>()
        for (i in l.nodes.indices.reversed()) {
            val n = l.nodes[i]
            if (!visible(cx(n), top(n))) continue
            if (seen.add(cx(n).toLong() * 100000L + top(n).toLong())) visNodes.add(n)
        }
        visNodes.reverse()
        val blink = gui.ctx.time.toInt() % 3
        // plates
        for (st0 in FocusStatus.values()) {
            val bg = when (st0) {
                FocusStatus.COMPLETED -> "GFX_focus_completed"
                FocusStatus.IN_PROGRESS -> "GFX_focus_current"
                FocusStatus.AVAILABLE -> "GFX_focus_can_start"
                else -> "GFX_focus_unavailable"
            }
            val nat = sizeOf(bg, 155f to 60f)
            for (n in visNodes) {
                val st = session.focusStatus(n)
                if (st != st0) continue
                wb.setColor(1f, 1f, 1f, if (st == FocusStatus.EXCLUDED) 0.6f else 1f)
                spr(bg, cx(n) - nat.first / 2f, top(n) + 40f)
            }
        }
        wb.setColor(1f, 1f, 1f, 1f)
        // icons
        for (n in visNodes) {
            val icon = iconCache.getOrPut(n.focus.id) { sprite(n.focus.icon, "GFX_goal_unknown") } ?: continue
            val isz = sizeOf(icon, 85f to 85f)
            spr(icon, cx(n) - isz.first / 2f, top(n) - isz.second / 2f + 4f)
        }
        for (n in visNodes) {
            val st = session.focusStatus(n)
            if (st == FocusStatus.IN_PROGRESS) spr("GFX_ongoing_focus_goal", cx(n) - 66f, top(n) - 30f, 0f, 0f, blink)
            if (n === selected) spr("GFX_highlight_focus_goal", cx(n) - 66f, top(n) - 30f, 0f, 0f, blink)
        }
        // names
        val font = assets.fonts.font("hoi_16mbs")
        if (cam.zoom <= TEXT_ZOOM && font != null) {
            for (n in visNodes) {
                val st = session.focusStatus(n)
                val locked = st == FocusStatus.LOCKED || st == FocusStatus.EXCLUDED
                val nl = nameLayouts.getOrPut(if (locked) "L" + n.focus.id else n.focus.id) {
                    // wrap to two lines like the game; shrink the font until it fits (never below 60%)
                    val text = LocFormatter.plain(nameOf(n.focus.id))
                    val col = if (locked) Color(0.75f, 0.75f, 0.75f, 1f) else Color.WHITE
                    val g = GlyphLayout()
                    var sc = 1f
                    while (true) {
                        font.data.setScale(sc)
                        g.setText(font, text, col, 147f, Align.center, true)
                        if (g.runs.size <= 2 || sc <= 0.6f) break
                        sc -= 0.08f
                    }
                    font.data.setScale(1f)
                    NameLayout(g, sc)
                }
                val g = nl.g
                font.data.setScale(nl.scale)
                font.setColor(Color.WHITE)
                font.draw(wb, g, cx(n) - 73f, -(top(n) + (if (g.runs.size > 1) 54f else 58f)) - max(0f, (20f - g.height) / 2f))
                font.data.setScale(1f)
            }
        }
        wb.end()
    }

    private var onlyLink: String? = null

    /** Natural sprite size, cached once the texture has loaded (the fallback is never cached). */
    private fun sizeOf(name: String, fallback: Pair<Float, Float>): Pair<Float, Float> {
        bgSizes[name]?.let { return it }
        val s = assets.sprites.naturalSize(name) ?: return fallback
        bgSizes[name] = s
        return s
    }

    override fun hide() {
        gui.dispose()
        wb.dispose()
    }

    companion object {
        private const val MIN_ZOOM = 0.4f
        private const val MAX_ZOOM = 3f
        private const val TEXT_ZOOM = 1.9f
    }
}
