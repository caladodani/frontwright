package io.cwmobile.map

import com.badlogic.gdx.graphics.Camera
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.math.Matrix4
import io.cwmobile.gfx.FontRegistry
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Country and state names drawn over the map with the game's own bitmap fonts. Country names are laid out along the
 * principal axis of the country's main landmass (straight, rotated text), sized by area; state names show at close zoom.
 * Geometry comes from one pass over the province index (per-province centroid and pixel count) on a worker thread.
 */
class MapLabels(private val model: MapModel, private val fonts: () -> FontRegistry?) {

    private class Stats(val cx: FloatArray, val cy: FloatArray, val n: IntArray)

    private class Label(
        val text: String, val cx: Float, val cy: Float, val angle: Float, val len: Float, val area: Float, val dark: Boolean,
    ) { var w1 = 0f; var fontKey = "" }

    private val stats = AtomicReference<Stats?>(null)
    private var countries: List<Label> = emptyList()
    private var states: List<Label> = emptyList()
    private var dirty = true
    private val layout = GlyphLayout()
    private val widths = HashMap<String, Float>()
    private val m4 = Matrix4()
    private val col = Color()

    init {
        Thread({
            val pm = model.provinceMap
            val np = model.provinces.size
            val sx = DoubleArray(np); val sy = DoubleArray(np); val n = IntArray(np)
            val w = pm.width
            for (y in 0 until pm.height) {
                val base = y * w
                for (x in 0 until w) {
                    val id = pm.ids[base + x].toInt() and 0xFFFF
                    if (id < np) { sx[id] += x.toDouble(); sy[id] += y.toDouble(); n[id]++ }
                }
            }
            stats.set(Stats(FloatArray(np) { if (n[it] > 0) (sx[it] / n[it]).toFloat() else 0f },
                FloatArray(np) { if (n[it] > 0) (sy[it] / n[it]).toFloat() else 0f }, n))
        }, "cw-map-labels").also { it.isDaemon = true }.start()
    }

    /** Image position (y down) of a province's centroid, or null until the geometry pass has finished. */
    fun provincePoint(id: Int): Pair<Float, Float>? {
        val s = stats.get() ?: return null
        if (id !in s.n.indices || s.n[id] == 0) return null
        return s.cx[id] to s.cy[id]
    }

    /** Ownership changed: recompute label geometry on next draw. */
    fun invalidate() { dirty = true }

    private fun rebuild(s: Stats) {
        dirty = false
        val loc = model.data.localisation
        val byOwner = HashMap<String, ArrayList<Int>>()
        for (p in model.provinces) {
            val id = p.id
            if (id == 0 || !p.isLand || s.n[id] == 0) continue
            val o = model.ownerOfProvince(id) ?: continue
            byOwner.getOrPut(o) { ArrayList() }.add(id)
        }
        val cl = ArrayList<Label>()
        for ((tag, ids) in byOwner) {
            var total = 0f
            for (i in ids) total += s.n[i]
            var cx: Float; var cy: Float
            val capState = model.data.countryStart(tag)?.capital
            val capProvs = capState?.let { st -> model.data.states[st]?.provinces?.filter { it in ids } }
            if (!capProvs.isNullOrEmpty()) {
                var a = 0f; var mx = 0f; var my = 0f
                for (i in capProvs) { a += s.n[i]; mx += s.cx[i] * s.n[i]; my += s.cy[i] * s.n[i] }
                cx = mx / a; cy = my / a
            } else {
                val seed = ids.maxByOrNull { s.n[it] } ?: continue
                cx = s.cx[seed]; cy = s.cy[seed]
            }
            var radius = 0.7f * sqrt(total)
            var sel: List<Int> = ids
            for (iter in 0 until 5) {
                val rr = radius * radius
                val ccx = cx; val ccy = cy
                sel = ids.filter { i -> val dx = s.cx[i] - ccx; val dy = s.cy[i] - ccy; dx * dx + dy * dy <= rr }
                if (sel.isEmpty()) sel = listOf(ids.maxByOrNull { s.n[it] } ?: continue)
                var a = 0f; var mx = 0f; var my = 0f
                for (i in sel) { a += s.n[i]; mx += s.cx[i] * s.n[i]; my += s.cy[i] * s.n[i] }
                cx = mx / a; cy = my / a
                radius = 1.3f * sqrt(a)
            }
            var area = 0f
            for (i in sel) area += s.n[i]
            var cxx = 0f; var cyy = 0f; var cxy = 0f
            for (i in sel) {
                val w = s.n[i].toFloat(); val dx = s.cx[i] - cx; val dy = s.cy[i] - cy
                // add the province's own spread (a disc of the same area) so tiny countries stay round
                val own = w / (4f * Math.PI.toFloat())
                cxx += w * (dx * dx + own); cyy += w * (dy * dy + own); cxy += w * dx * dy
            }
            cxx /= area; cyy /= area; cxy /= area
            val tr = cxx + cyy
            val det = sqrt(max(0f, (cxx - cyy) * (cxx - cyy) / 4f + cxy * cxy))
            val l1 = tr / 2f + det
            val l2 = max(1f, tr / 2f - det)
            var ang = 0.5f * atan2(2f * cxy, cxx - cyy) // image coords, y down
            if (sqrt(l1 / l2) < 1.25f) ang = 0f
            var wa = -ang // world, y up
            if (abs(wa) > 0.9f) wa = 0.9f * Math.signum(wa)
            val len = 4f * sqrt(l1) * 0.85f
            val c = model.countryColor(tag)
            val lum = if (c == null) 0.5f else (0.299f * c.r + 0.587f * c.g + 0.114f * c.b) / 255f
            cl.add(Label(model.data.countryName(tag).uppercase(), cx, model.height - 1 - cy, wa, len, area, lum > 0.45f))
        }
        cl.sortByDescending { it.area }
        countries = cl

        val sl = ArrayList<Label>()
        for (st in model.data.states.values) {
            var a = 0f; var mx = 0f; var my = 0f
            for (p in st.provinces) if (p < s.n.size && s.n[p] > 0) { a += s.n[p]; mx += s.cx[p] * s.n[p]; my += s.cy[p] * s.n[p] }
            if (a <= 0f) continue
            val key = st.name ?: "STATE_${st.id}"
            sl.add(Label(loc.display(key, key), mx / a, model.height - 1 - my / a, 0f, 1.5f * sqrt(a), a, true))
        }
        sl.sortByDescending { it.area }
        states = sl
    }

    private fun measure(f: BitmapFont, key: String, text: String): Float = widths.getOrPut("$key|$text") {
        val old = f.data.scaleX
        f.data.setScale(1f)
        layout.setText(f, text)
        f.data.setScale(old)
        layout.width
    }

    private class Box(val x0: Float, val y0: Float, val x1: Float, val y1: Float)

    /** One label laid out for the cached view: where and how big (world units), with the font tier and fade already chosen. */
    private class Placed(val text: String, val font: BitmapFont, val cx: Float, val cy: Float, val angle: Float, val scale: Float, val wpx: Float, val hpx: Float, val fade: Float, val dark: Boolean)

    private val placedList = ArrayList<Placed>()
    private var cacheZoom = 0f
    private var cacheMode: MapMode? = null
    private var cacheKMin = 0
    private var cacheKMax = -1
    private var cacheX0 = 0f; private var cacheX1 = 0f; private var cacheY0 = 0f; private var cacheY1 = 0f
    private var cacheFonts: FontRegistry? = null
    /** Number of layouts computed so far (debug/perf counter). */
    var layouts = 0
        private set
    private var layoutDirty = true

    private fun layoutLabels(cam: Camera, zoom: Float, mode: MapMode, reg: FontRegistry,
                             tiers: List<Triple<String, BitmapFont, Float>>, kMin: Int, kMax: Int) {
        layouts++
        io.cwmobile.Perf.begin(io.cwmobile.Perf.LABEL_LAYOUT)
        placedList.clear()
        val worldW = model.width.toFloat()
        // the layout covers 1.6 times the view so small pans reuse it
        val halfW = cam.viewportWidth * zoom / 2f * 1.6f
        val halfH = cam.viewportHeight * zoom / 2f * 1.6f
        cacheX0 = cam.position.x - halfW; cacheX1 = cam.position.x + halfW
        cacheY0 = cam.position.y - halfH; cacheY1 = cam.position.y + halfH
        val placed = ArrayList<Box>()

        fun emit(l: Label, ox: Float, targetPx: Float, minPx: Float, maxPx: Float, alphaMul: Float) {
            val cx = l.cx + ox
            if (cx + l.len < cacheX0 || cx - l.len > cacheX1 || l.cy + l.len < cacheY0 || l.cy - l.len > cacheY1) return
            val tier = tiers.firstOrNull { it.third >= targetPx * 0.9f } ?: tiers.last()
            val f = tier.second
            val lineH = f.data.lineHeight
            if (l.w1 == 0f || l.fontKey != tier.first) { l.w1 = measure(f, tier.first, l.text); l.fontKey = tier.first }
            var scale = targetPx * zoom / lineH
            if (l.w1 * scale > l.len) scale = l.len / l.w1
            val screenH = scale * lineH / zoom
            if (screenH < minPx) return
            if (screenH > maxPx) scale = maxPx * zoom / lineH
            val wpx = l.w1 * scale
            val hpx = lineH * scale
            val ca = abs(cos(l.angle)); val sa = abs(sin(l.angle))
            val bw = (wpx * ca + hpx * sa) / 2f
            val bh = (wpx * sa + hpx * ca) / 2f
            val x0 = cx - bw; val x1 = cx + bw; val y0 = l.cy - bh; val y1 = l.cy + bh
            for (p in placed) if (x0 < p.x1 && x1 > p.x0 && y0 < p.y1 && y1 > p.y0) return
            placed.add(Box(x0, y0, x1, y1))
            val fade = ((screenH - minPx) / 6f).coerceIn(0f, 1f) * alphaMul
            if (fade <= 0.01f) return
            placedList.add(Placed(l.text, f, cx, l.cy, l.angle, scale, wpx, hpx, fade, l.dark))
        }

        // country names have priority in the overlap test; they fade out as state names fade in
        val countryAlpha = if (mode == MapMode.TERRAIN) 0.6f else 1f
        val cFade = ((zoom - 0.3f) / 0.25f).coerceIn(0f, 1f) * countryAlpha
        val sFade = ((0.65f - zoom) / 0.2f).coerceIn(0f, 1f)
        for (k in kMin..kMax) {
            val ox = k * worldW
            if (cFade > 0f) for (l in countries) emit(l, ox, 38f, 12f, 120f, cFade)
        }
        // state names grow as the camera closes in, so they stay readable on high-dpi phones at unit-level zoom
        val sGrow = (0.35f / zoom).coerceIn(1f, 3.5f)
        if (sFade > 0f) for (k in kMin..kMax) {
            val ox = k * worldW
            for (l in states) emit(l, ox, 20f * sGrow, 9f, 40f * sGrow, sFade)
        }
        cacheZoom = zoom; cacheMode = mode; cacheKMin = kMin; cacheKMax = kMax; cacheFonts = reg
        layoutDirty = false
        io.cwmobile.Perf.end(io.cwmobile.Perf.LABEL_LAYOUT)
    }

    /**
     * Draw labels for the current camera; [batch] must use the default shader and not be inside begin().
     * The layout (font tier, size, overlap removal) is cached: it is recomputed only when the zoom changed by more than about 5 percent,
     * the view left the area it was computed for, the mode or the font set changed, or [invalidate] was called (country ownership changed).
     */
    fun draw(batch: SpriteBatch, cam: Camera, zoom: Float, wrapX: Boolean, mode: MapMode) {
        val s = stats.get() ?: return
        if (dirty) { rebuild(s); layoutDirty = true }
        val reg = fonts() ?: return
        val tiers = tierCache?.takeIf { cacheFonts === reg } ?: listOf("hoi_16mbs" to 16f, "hoi_24header" to 24f, "hoi_36header" to 36f)
            .mapNotNull { (n, px) -> reg.font(n)?.let { Triple(n, it, px) } }.also { tierCache = it }
        if (tiers.isEmpty()) return
        val worldW = model.width.toFloat()
        val halfW = cam.viewportWidth * zoom / 2f
        val halfH = cam.viewportHeight * zoom / 2f
        val kMin = if (wrapX) Math.floor(((cam.position.x - halfW) / worldW).toDouble()).toInt() else 0
        val kMax = if (wrapX) Math.floor(((cam.position.x + halfW) / worldW).toDouble()).toInt() else 0
        val inside = cam.position.x - halfW >= cacheX0 && cam.position.x + halfW <= cacheX1 && cam.position.y - halfH >= cacheY0 && cam.position.y + halfH <= cacheY1
        if (layoutDirty || cacheMode != mode || cacheFonts !== reg || !inside || kMin < cacheKMin || kMax > cacheKMax ||
            abs(Math.log((zoom / cacheZoom).toDouble())) > 0.05) {
            tierCache = tiers
            layoutLabels(cam, zoom, mode, reg, tiers, kMin, kMax)
        }
        var rotated = false
        batch.projectionMatrix = cam.combined
        batch.begin()
        val x0 = cam.position.x - halfW; val x1 = cam.position.x + halfW
        val y0 = cam.position.y - halfH; val y1 = cam.position.y + halfH
        for (p in placedList) {
            val ext = max(p.wpx, p.hpx)
            if (p.cx + ext < x0 || p.cx - ext > x1 || p.cy + ext < y0 || p.cy - ext > y1) continue
            val f = p.font
            var px = 0f; var py = 0f
            if (p.angle == 0f) {
                if (rotated) { m4.idt(); batch.transformMatrix = m4; rotated = false }
                px = p.cx; py = p.cy
            } else {
                m4.setToTranslation(p.cx, p.cy, 0f).rotateRad(0f, 0f, 1f, p.angle)
                batch.transformMatrix = m4; rotated = true
            }
            f.data.setScale(p.scale)
            val old = f.usesIntegerPositions()
            f.setUseIntegerPositions(false)
            val fg = if (p.dark) 0.06f else 0.97f
            val sh = if (p.dark) 0.97f else 0.04f
            val o = p.hpx * 0.035f
            f.color = col.set(sh, sh, sh, 0.5f * p.fade); f.draw(batch, p.text, px - p.wpx / 2f + o, py + p.hpx / 2f - o)
            f.color = col.set(fg, fg, fg, 0.93f * p.fade); f.draw(batch, p.text, px - p.wpx / 2f, py + p.hpx / 2f)
            f.setUseIntegerPositions(old)
            f.data.setScale(1f)
            f.color = Color.WHITE
        }
        batch.end()
        m4.idt()
        batch.transformMatrix = m4
    }

    private var tierCache: List<Triple<String, BitmapFont, Float>>? = null
}
