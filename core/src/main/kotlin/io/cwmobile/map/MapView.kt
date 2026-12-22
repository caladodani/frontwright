package io.cwmobile.map

import com.badlogic.gdx.Gdx
import io.cwmobile.Perf
import com.badlogic.gdx.Input
import com.badlogic.gdx.InputAdapter
import com.badlogic.gdx.InputMultiplexer
import com.badlogic.gdx.InputProcessor
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.glutils.FrameBuffer
import com.badlogic.gdx.graphics.glutils.ShaderProgram
import com.badlogic.gdx.input.GestureDetector
import com.badlogic.gdx.math.Vector3
import com.badlogic.gdx.utils.Disposable
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * GPU map renderer + camera + input.
 *
 * The province index (id in R,G) is uploaded as a grid of tiles no larger than ~1.4k px, each padded by
 * [PAD] texels so the border shader can sample neighbours across tile seams. A 128x128 colour LUT and a
 * 128x128 group LUT (both indexed by province id) turn index -> colour in the fragment shader, so changing
 * map mode or ownership only rewrites those two small textures ([refresh]).
 *
 * World units are map pixels; world y is up, so image row r is at world y = height - 1 - r.
 * Must be created and used on the GL thread.
 */
class MapView(
    val model: MapModel,
    var wrapX: Boolean = true,
    private val fonts: () -> io.cwmobile.gfx.FontRegistry? = { null },
) : Disposable {

    private class Tile(val texture: Texture, val x0: Int, val y0: Int, val cw: Int, val ch: Int)

    val camera = OrthographicCamera()
    /** How the fragment shader can sample a texture at an explicit mip level (needed for the tiled detail atlas). */
    private val lodMode: Int = when {
        Gdx.gl30 != null && Gdx.app.type == com.badlogic.gdx.Application.ApplicationType.Android -> LOD_ES3
        Gdx.graphics.supportsExtension("GL_EXT_shader_texture_lod") && Gdx.app.type == com.badlogic.gdx.Application.ApplicationType.Android -> LOD_EXT
        Gdx.graphics.supportsExtension("GL_ARB_shader_texture_lod") -> LOD_ARB
        else -> LOD_NONE
    }
    private val batch = SpriteBatch(100, makeShader().also {
        check(it.isCompiled) { "Map shader failed: ${it.log}" }
    })

    private fun makeShader(): ShaderProgram {
        val es3 = lodMode == LOD_ES3
        val vp = if (es3) "#version 300 es\n#define attribute in\n#define varying out\n" else ""
        val fp = when (lodMode) {
            LOD_ES3 -> "#version 300 es\n#define varying in\n#define texture2D texture\n#define LOD(s,uv,l) textureLod(s,uv,l)\nout highp vec4 cwFragColor;\n"
            LOD_EXT -> "#extension GL_EXT_shader_texture_lod : enable\n#define LOD(s,uv,l) texture2DLodEXT(s,uv,l)\n"
            LOD_ARB -> "#extension GL_ARB_shader_texture_lod : enable\n#define LOD(s,uv,l) texture2DLod(s,uv,l)\n"
            else -> "#define LOD(s,uv,l) texture2D(s,uv)\n"
        }
        val frag = if (es3) FRAG.replace("gl_FragColor", "cwFragColor") else FRAG
        return ShaderProgram(vp + VERT, fp + frag)
    }
    private val tiles = ArrayList<Tile>()

    /** Largest texture side the GPU supports (GL_MAX_TEXTURE_SIZE). */
    val maxTextureSize: Int = run {
        val b = com.badlogic.gdx.utils.BufferUtils.newIntBuffer(16)
        Gdx.gl.glGetIntegerv(GL20.GL_MAX_TEXTURE_SIZE, b)
        b.get(0).let { v -> if (v <= 0) 2048 else v }
    }
    /** Core tile size, chosen so tile + padding fits the GPU limit. */
    private val tileW = min(TILE_W, maxTextureSize - 2 * PAD)
    private val tileH = min(TILE_H, maxTextureSize - 2 * PAD)
    private val PW = tileW + 2 * PAD
    private val PH = tileH + 2 * PAD
    private var checkLost = false
    private val colorPix = Pixmap(LUT, LUT, Pixmap.Format.RGBA8888)
    private val groupPix = Pixmap(LUT, LUT, Pixmap.Format.RGBA8888)
    private val colorTex = Texture(colorPix).also { nearest(it) }
    private val groupTex = Texture(groupPix).also { nearest(it) }
    private val subPix = Pixmap(LUT, LUT, Pixmap.Format.RGBA8888)
    private val subTex = Texture(subPix).also { nearest(it) }
    /** Occupier colour per province (alpha 255 = occupied); the shader stripes those provinces. */
    private val occPix = Pixmap(LUT, LUT, Pixmap.Format.RGBA8888)
    private val occTex = Texture(occPix).also { nearest(it) }
    private var baseTex: Texture? = null
    private var waterTex: Texture? = null
    // close-zoom detail (see MapTerrain.DetailBake)
    private var atlasTex: Texture? = null
    private var tidxTex: Texture? = null
    private var normTex: Texture? = null
    private var atlasTexels = 2048f
    private var atlasStartLevel = 0
    private val bakeResult = java.util.concurrent.atomic.AtomicReference<TerrainBake?>(null)
    @Volatile private var bakeDone = false
    private val labels = MapLabels(model, fonts)
    /** Division counters; set by the app once assets exist. */
    var units: UnitLayer? = null
    private val labelBatch by lazy { SpriteBatch(512) }
    private var lastTables: ModeTables? = null
    private var frameAcc = 0f
    private var frameCount = 0
    private var frameMax = 0f

    var mode: MapMode = MapMode.POLITICAL
        private set
    /** Highlighted province id (0 = none); the whole state containing it is highlighted. */
    var selectedProvince = 0
        set(v) {
            val old = field
            field = v
            if (old != v) { rewriteState(stateOf(old)); rewriteState(stateOf(v)) }
        }
    var onPick: ((PickResult) -> Unit)? = null
    /** A long press on the map where no unit counter is: (screen x, screen y, what is under the finger). Shows the province tooltip. */
    var onLongPressMap: ((Float, Float, PickResult) -> Unit)? = null

    private val W = model.width
    private val H = model.height
    private var viewW = 1
    private var viewH = 1
    private val tmp = Vector3()
    // world units are map pixels, so 0.035 means one map pixel covers ~28 screen pixels (close enough to manage units)
    private val minZoom = 0.035f

    init {
        require(model.provinces.size <= LUT * LUT) { "Too many provinces for LUT" }
        colorPix.blending = Pixmap.Blending.None
        groupPix.blending = Pixmap.Blending.None
        subPix.blending = Pixmap.Blending.None
        occPix.blending = Pixmap.Blending.None
        buildTiles()
        setMode(MapMode.POLITICAL)
        Thread({
            try { bakeResult.set(MapTerrain.bake(model.data.root)) } catch (t: Throwable) {
                Gdx.app.error("CwMobile", "terrain bake failed", t)
            }
            bakeDone = true
        }, "cw-terrain-bake").also { it.isDaemon = true }.start()
        camera.position.set(W * 0.52f, H * 0.62f, 0f)
        camera.zoom = 1f
    }

    // ---------- tiles ----------

    private fun nearest(t: Texture) {
        t.setFilter(Texture.TextureFilter.Nearest, Texture.TextureFilter.Nearest)
        t.setWrap(Texture.TextureWrap.ClampToEdge, Texture.TextureWrap.ClampToEdge)
    }

    private fun buildTiles() {
        val ids = model.provinceMap
        val cols = ceil(W / tileW.toFloat()).toInt()
        val rows = ceil(H / tileH.toFloat()).toInt()
        val row = ByteArray(PW * 2)
        for (ty in 0 until rows) for (tx in 0 until cols) {
            val x0 = tx * tileW
            val y0 = ty * tileH
            val cw = min(tileW, W - x0)
            val ch = min(tileH, H - y0)
            val pm = Pixmap(PW, PH, Pixmap.Format.LuminanceAlpha) // low id byte in luminance (r), high byte in alpha: half the memory of RGBA
            val buf = pm.pixels
            buf.position(0)
            for (py in 0 until PH) {
                val sy = (y0 - PAD + py).coerceIn(0, H - 1)
                var o = 0
                for (px in 0 until PW) {
                    val id = ids.at(Math.floorMod(x0 - PAD + px, W), sy)
                    row[o] = id.toByte()
                    row[o + 1] = (id shr 8).toByte()
                    o += 2
                }
                buf.put(row)
            }
            buf.position(0)
            // Unmanaged texture: libGDX will not try to reload it from the (disposed) pixmap after a
            // GL context loss; onResume()/render() rebuild the tiles from the in-memory index instead.
            val tex = Texture(com.badlogic.gdx.graphics.glutils.PixmapTextureData(pm, null, false, true, false))
            nearest(tex)
            tiles.add(Tile(tex, x0, y0, cw, ch))
        }
    }

    /** Call from the app's resume(): tiles are rebuilt if the GL context was lost while paused. */
    fun onResume() { checkLost = true; lastKey = null; fullValid = false; units?.onResume() }

    private fun restoreIfLost() {
        if (!checkLost) return
        checkLost = false
        val first = tiles.firstOrNull() ?: return
        if (Gdx.gl.glIsTexture(first.texture.textureObjectHandle)) return
        Gdx.app.log("CwMobile", "GL context lost; rebuilding map tiles")
        tiles.clear() // handles are already invalid; nothing to free
        buildTiles()
    }

    // ---------- modes ----------

    fun setMode(m: MapMode) {
        mode = m
        refresh()
    }

    private fun stateOf(prov: Int) = model.provinceState.getOrElse(prov) { 0 }

    private fun writeGroup(id: Int, t: ModeTables) {
        val x = id % LUT
        val y = id / LUT
        val g = t.groups[id]
        val kind = when (t.kinds[id]) { MapModes.KIND_SEA -> 255; MapModes.KIND_LAKE -> 128; else -> 0 }
        val hl = selectedProvince != 0 && stateOf(selectedProvince) != 0 && stateOf(id) == stateOf(selectedProvince)
        groupPix.drawPixel(x, y, ((g and 0xFF) shl 24) or (((g shr 8) and 0xFF) shl 16) or (kind shl 8) or (if (hl) 110 else 255))
        val sg = t.subs[id]
        subPix.drawPixel(x, y, ((sg and 0xFF) shl 24) or (((sg shr 8) and 0xFF) shl 16) or 0xFF)
    }

    private fun rewriteState(stateId: Int) {
        val t = lastTables ?: return
        if (stateId == 0) return
        val st = model.data.states[stateId] ?: return
        for (p in st.provinces) if (p in t.groups.indices) writeGroup(p, t)
        groupTex.draw(groupPix, 0, 0)
        version++
    }

    /** The game text changed language: rebuild the country and state names. */
    fun onLanguageChanged() { labels.invalidate() }

    /** Rebuild the colour/group lookup textures from the current model (call after ownership changes). */
    fun refresh() {
        val t = MapModes.build(mode, model)
        lastTables = t
        for (i in t.colors.indices) {
            val x = i % LUT
            val y = i / LUT
            colorPix.drawPixel(x, y, t.colors[i])
            writeGroup(i, t)
        }
        for (i in t.occ.indices) occPix.drawPixel(i % LUT, i / LUT, t.occ[i])
        colorTex.draw(colorPix, 0, 0)
        groupTex.draw(groupPix, 0, 0)
        subTex.draw(subPix, 0, 0)
        occTex.draw(occPix, 0, 0)
        if (labelOwnerVersion != model.ownerVersion) { labelOwnerVersion = model.ownerVersion; labels.invalidate() }
        version++
    }

    private var seenControl = 0
    private var labelOwnerVersion = -1

    /** Province control or state ownership changed (war): refresh the colour tables once, at most once per frame. */
    private fun flushControl() {
        val v = model.controlVersion
        if (v == seenControl) return
        seenControl = v
        model.dirtyControl.clear()
        if (mode == MapMode.POLITICAL || mode == MapMode.SUPPLY || mode == MapMode.SUPERIORITY) refresh() else if (labelOwnerVersion != model.ownerVersion) { labelOwnerVersion = model.ownerVersion; labels.invalidate() }
    }

    // ---------- camera ----------

    fun resize(w: Int, h: Int) {
        viewW = max(1, w); viewH = max(1, h)
        camera.viewportWidth = viewW.toFloat()
        camera.viewportHeight = viewH.toFloat()
        clampCamera()
    }

    /** Keep the view inside the map vertically: the black area above/below the map never shows (centred when the view is taller). */
    private fun clampY(y: Float, viewHeightWorld: Float, mapH: Float): Float = ViewClamp.y(y, viewHeightWorld, mapH)

    /** Zoomed out as far as the whole map height fits the screen (no black bands above and below). */
    private fun maxZoom() = H.toFloat() / viewH

    private fun clampCamera() {
        camera.zoom = camera.zoom.coerceIn(minZoom, maxZoom())
        if (wrapX) { val x = camera.position.x % W; camera.position.x = if (x < 0) x + W else x }
        else camera.position.x = camera.position.x.coerceIn(0f, W.toFloat())
        camera.position.y = clampY(camera.position.y, camera.zoom * viewH, H.toFloat())
        camera.update()
    }

    /** Pan by a screen-space delta in pixels. */
    fun panScreen(dx: Float, dy: Float) {
        camera.position.x -= dx * camera.zoom
        camera.position.y += dy * camera.zoom
        clampCamera()
    }

    /** Multiply zoom by [factor] (<1 zooms in), keeping the world point under (sx, sy) fixed. */
    fun zoomAt(factor: Float, sx: Float, sy: Float) {
        camera.update()
        val before = camera.unproject(tmp.set(sx, sy, 0f)).cpy()
        camera.zoom = (camera.zoom * factor).coerceIn(minZoom, maxZoom())
        camera.update()
        val after = camera.unproject(tmp.set(sx, sy, 0f))
        camera.position.add(before.x - after.x, before.y - after.y, 0f)
        clampCamera()
    }

    /** Screen (y down) -> image pixel coordinates (x may be outside [0,W) when wrapping). */
    fun screenToMap(sx: Float, sy: Float): Pair<Int, Int> {
        camera.update()
        val w = camera.unproject(tmp.set(sx, sy, 0f))
        return floor(w.x).toInt() to (H - 1 - floor(w.y).toInt())
    }

    fun pickAt(sx: Float, sy: Float): PickResult? {
        val (mx, my) = screenToMap(sx, sy)
        if (!wrapX && (mx < 0 || mx >= W)) return null
        return model.pick(mx, my)
    }

    /** Centre the camera on a map pixel. */
    fun centerOn(mapX: Float, mapY: Float, zoom: Float? = null) {
        camera.position.set(mapX, H - 1 - mapY, 0f)
        if (zoom != null) camera.zoom = zoom
        clampCamera()
    }

    // ---------- input ----------

    private val gestures = object : GestureDetector.GestureListener {
        private var startZoom = 1f
        private var lastInitial = -1f
        private var mid = Pair(0f, 0f)
        private var lastMid: Pair<Float, Float>? = null

        // drag-to-order: a drag that starts on a selected counter draws an arrow to the finger and orders a move on release
        private var dragCandidate = false
        private var dragging = false
        private var downX = 0f
        private var downY = 0f

        override fun touchDown(x: Float, y: Float, pointer: Int, button: Int): Boolean {
            lastMid = null; lastInitial = -1f
            if (pointer == 0) { downX = x; downY = y; dragging = false; dragCandidate = units?.let { it.filter != UnitLayer.Filter.OFF && it.hitSelected(x, y) } == true }
            else { dragCandidate = false; if (dragging) { dragging = false; units?.dragLine = null } }
            return false
        }
        override fun tap(x: Float, y: Float, count: Int, button: Int): Boolean {
            val u = units
            // fleets, transports and air bases first (and the pending naval/air orders, which apply to whatever province is tapped)
            if (u != null && u.navalAir.onTap(x, y, pickAt(x, y)?.provinceId ?: 0)) return true
            if (u != null && u.filter != UnitLayer.Filter.OFF) {
                u.hitBattle(x, y)?.let { b -> u.onBattleTap?.invoke(b); return true }
                val h = u.hit(x, y, precise = true)
                if (h != null) { u.tapCounter(h); return true }
                if (u.hasSelection) { u.tapMap(pickAt(x, y)?.provinceId ?: 0); return true }
            }
            val r = pickAt(x, y) ?: return false
            if (r.provinceId != 0) selectedProvince = r.provinceId
            onPick?.invoke(r)
            return true
        }
        override fun longPress(x: Float, y: Float): Boolean {
            val u = units
            val h = if (u != null && u.filter != UnitLayer.Filter.OFF) u.hit(x, y) else null
            if (u != null && h != null) { u.selectStackOf(h); return true }
            val cb = onLongPressMap ?: return false
            val r = pickAt(x, y) ?: return false
            cb(x, y, r)
            return true
        }
        override fun fling(vx: Float, vy: Float, button: Int) = false
        override fun pan(x: Float, y: Float, dx: Float, dy: Float): Boolean {
            if (dragCandidate) { dragging = true; units?.dragLine = floatArrayOf(downX, downY, x, y); return true }
            panScreen(dx, dy); return true
        }
        override fun panStop(x: Float, y: Float, pointer: Int, button: Int): Boolean {
            if (!dragging) return false
            dragging = false; dragCandidate = false
            val u = units ?: return true
            u.dragLine = null
            val p = pickAt(x, y)?.provinceId ?: 0
            if (p != 0) u.issueMove(p)
            return true
        }
        override fun zoom(initialDistance: Float, distance: Float): Boolean {
            if (initialDistance != lastInitial) { lastInitial = initialDistance; startZoom = camera.zoom }
            val target = (startZoom * initialDistance / distance).coerceIn(minZoom, maxZoom())
            zoomAt(target / camera.zoom, mid.first, mid.second)
            return true
        }
        override fun pinch(i1: com.badlogic.gdx.math.Vector2, i2: com.badlogic.gdx.math.Vector2, p1: com.badlogic.gdx.math.Vector2, p2: com.badlogic.gdx.math.Vector2): Boolean {
            val m = Pair((p1.x + p2.x) / 2f, (p1.y + p2.y) / 2f)
            lastMid?.let { panScreen(m.first - it.first, m.second - it.second) }
            lastMid = m
            mid = m
            return true
        }
        override fun pinchStop() { lastMid = null; lastInitial = -1f }
    }

    /** Input processor handling drag, pinch, tap-to-pick, mouse wheel and 1/2/3 mode keys. */
    fun inputProcessor(): InputProcessor {
        val keys = object : InputAdapter() {
            override fun scrolled(amountX: Float, amountY: Float): Boolean {
                zoomAt(1.2f.pow(amountY), Gdx.input.x.toFloat(), Gdx.input.y.toFloat())
                return true
            }
            override fun keyDown(keycode: Int): Boolean {
                when (keycode) {
                    Input.Keys.NUM_1 -> setMode(MapMode.POLITICAL)
                    Input.Keys.NUM_2 -> setMode(MapMode.STATES)
                    Input.Keys.NUM_3 -> setMode(MapMode.TERRAIN)
                    else -> return false
                }
                return true
            }
        }
        return InputMultiplexer(GestureDetector(8f, 0.4f, 1.1f, 0.15f, gestures), keys)
    }

    // ---------- drawing ----------

    private fun uploadBake() {
        if (baseTex != null || !bakeDone) return
        val b = bakeResult.getAndSet(null)
        bakeDone = false
        if (b == null) { Gdx.app.log("CwMobile", "no terrain textures; using flat colours"); return }
        fun mk(pm: Pixmap): Texture {
            val t = Texture(pm, Pixmap.Format.RGBA8888, true)
            t.setFilter(Texture.TextureFilter.MipMapLinearLinear, Texture.TextureFilter.Linear)
            // the world wraps in x: let bilinear/mip taps at u=0 and u=1 see the opposite edge (a faint seam line otherwise).
            // Repeat needs ES 3.0 for non power of two sizes; ES 2.0 keeps the clamp.
            t.setWrap(if (lodMode == LOD_ES3 && wrapX) Texture.TextureWrap.Repeat else Texture.TextureWrap.ClampToEdge, Texture.TextureWrap.ClampToEdge)
            pm.dispose()
            return t
        }
        version++
        baseTex = mk(b.land)
        waterTex = b.water?.let { mk(it) }
        b.detail?.let { uploadDetail(it) }
        Gdx.app.log("CwMobile", "terrain textures uploaded: base ${baseTex?.width}x${baseTex?.height} water=${waterTex?.width}x${waterTex?.height}")
    }

    private fun uploadDetail(d: DetailBake) {
        if (lodMode == LOD_NONE) { Gdx.app.log("CwMobile", "no explicit-LOD sampling; terrain detail disabled"); d.idx.dispose(); d.normal?.dispose(); return }
        val ti = Texture(d.idx)
        ti.setFilter(Texture.TextureFilter.Nearest, Texture.TextureFilter.Nearest)
        ti.setWrap(Texture.TextureWrap.Repeat, Texture.TextureWrap.ClampToEdge)
        d.idx.dispose()
        tidxTex = ti
        d.normal?.let { n ->
            val t = Texture(n)
            t.setFilter(Texture.TextureFilter.Linear, Texture.TextureFilter.Linear)
            t.setWrap(Texture.TextureWrap.Repeat, Texture.TextureWrap.ClampToEdge)
            n.dispose(); normTex = t
        }
        // S3TC GPU upload of the whole atlas where supported; otherwise decode the 1024 px mip on the CPU and generate mips
        val ext = Gdx.graphics.supportsExtension("GL_EXT_texture_compression_s3tc") ||
            (Gdx.graphics.supportsExtension("GL_EXT_texture_compression_dxt1") && Gdx.graphics.supportsExtension("GL_ANGLE_texture_compression_dxt5"))
        val s3 = ext && System.getProperty("cw.cpuDecode") == null && d.atlas.isCompressed
        val at: Texture
        if (s3) {
            at = Texture(io.cwmobile.gfx.CompressedTextureData(d.atlas, 0))
            at.setFilter(Texture.TextureFilter.MipMapLinearLinear, Texture.TextureFilter.Linear)
            atlasStartLevel = 0; atlasTexels = d.atlas.width.toFloat()
        } else {
            val lvl = if (d.atlas.levelCount > 1) 1 else 0
            val img = d.atlas.decode(lvl)
            val pm = Pixmap(img.width, img.height, Pixmap.Format.RGBA8888)
            pm.pixels.position(0); pm.pixels.put(img.rgba, 0, img.width * img.height * 4); pm.pixels.position(0)
            at = Texture(pm, Pixmap.Format.RGBA8888, true)
            at.setFilter(Texture.TextureFilter.MipMapLinearLinear, Texture.TextureFilter.Linear)
            pm.dispose()
            atlasStartLevel = lvl; atlasTexels = img.width.toFloat()
        }
        at.setWrap(Texture.TextureWrap.ClampToEdge, Texture.TextureWrap.ClampToEdge)
        atlasTex = at
        Gdx.app.log("CwMobile", "terrain detail uploaded: atlas ${atlasTexels.toInt()} s3tc=$s3 lodMode=$lodMode normal=${normTex != null}")
    }

    private var version = 0
    private var lastKey: FloatArray? = null
    private var fullValid = false
    private var bakeCount = 0
    private var lastBakeNs = 0L
    private var fbFull: FrameBuffer? = null
    private var fbHalf: FrameBuffer? = null

    private fun mkFbo(w: Int, h: Int): FrameBuffer =
        FrameBuffer(Pixmap.Format.RGBA8888, max(2, w), max(2, h), false).also {
            it.colorBufferTexture.setFilter(Texture.TextureFilter.Linear, Texture.TextureFilter.Linear)
        }

    private fun fboFull(): FrameBuffer {
        val f = fbFull
        if (f != null && f.width == viewW && f.height == viewH) return f
        f?.dispose(); fullValid = false
        return mkFbo(viewW, viewH).also { fbFull = it }
    }

    private fun fboHalf(): FrameBuffer {
        val f = fbHalf
        if (f != null && f.width == max(2, viewW / 2) && f.height == max(2, viewH / 2)) return f
        f?.dispose()
        return mkFbo(viewW / 2, viewH / 2).also { fbHalf = it }
    }

    private fun blit(f: FrameBuffer) {
        labelBatch.projectionMatrix = blitProj.setToOrtho2D(0f, 0f, viewW.toFloat(), viewH.toFloat())
        labelBatch.disableBlending()
        labelBatch.begin()
        labelBatch.draw(f.colorBufferTexture, 0f, 0f, viewW.toFloat(), viewH.toFloat(), 0, 0, f.width, f.height, false, true)
        labelBatch.end()
        labelBatch.enableBlending()
    }

    private val blitProj = com.badlogic.gdx.math.Matrix4()

    private fun drawScene() {
        val zoom = camera.zoom
        val halfW = camera.viewportWidth * zoom / 2f
        val kMin = if (wrapX) floor((camera.position.x - halfW) / W).toInt() else 0
        val kMax = if (wrapX) floor((camera.position.x + halfW) / W).toInt() else 0
        val halfH = camera.viewportHeight * zoom / 2f
        colorTex.bind(1)
        groupTex.bind(2)
        subTex.bind(3)
        occTex.bind(9)
        val bt = baseTex
        val wt = waterTex
        if (bt != null) bt.bind(4)
        if (wt != null) wt.bind(5)
        val at = atlasTex; val ti = tidxTex; val nt = normTex
        if (at != null && ti != null) { at.bind(6); ti.bind(7); nt?.bind(8) }
        Gdx.gl.glActiveTexture(GL20.GL_TEXTURE0)

        // look parameters per mode and zoom
        val political = mode == MapMode.POLITICAL
        val paper = smooth(0.75f, 1.45f, zoom)
        val terrainMix = if (political) 0.55f else 0f
        val shadeAmt = (if (political) 1f else 0.7f) * (1f - 0.7f * paper)
        val rA = (2.6f * zoom).coerceIn(1f, PAD - 0.5f)
        val rB = (1.1f * zoom).coerceIn(1f, 3f)

        batch.projectionMatrix = camera.combined
        batch.disableBlending()
        batch.begin()
        val sh = batch.shader
        sh.setUniformi("u_colors", 1)
        sh.setUniformi("u_groups", 2)
        sh.setUniformi("u_subs", 3)
        sh.setUniformi("u_occ", 9)
        sh.setUniformi("u_base", 4)
        sh.setUniformi("u_water", 5)
        sh.setUniformf("u_texel", 1f / PW, 1f / PH)
        sh.setUniformf("u_mapSize", W.toFloat(), H.toFloat())
        sh.setUniformf("u_rA", rA)
        sh.setUniformf("u_rB", rB)
        sh.setUniformf("u_rG", (4.5f * zoom).coerceIn(2f, PAD - 0.5f))
        // selection outline: about 5 screen pixels wide at any zoom (the world-space radius grows with zoom, limited by the tile padding)
        sh.setUniformf("u_rH", (5f * zoom).coerceIn(1.5f, PAD - 0.5f))
        sh.setUniformf("u_paper", paper)
        sh.setUniformf("u_terrainMix", if (bt != null) terrainMix else 0f)
        sh.setUniformf("u_shade", if (bt != null) shadeAmt else 0f)
        sh.setUniformf("u_hasBase", if (bt != null) 1f else 0f)
        sh.setUniformf("u_hasWater", if (wt != null) 1f else 0f)
        sh.setUniformf("u_provAlpha", 1f - smooth(0.35f, 0.9f, zoom))
        sh.setUniformf("u_stateAlpha", 1f - 0.75f * smooth(0.9f, 1.6f, zoom))
        // close zoom: a map pixel spans several screen pixels, so borders are drawn as smoothed sub-texel contours
        sh.setUniformf("u_close", if (zoom < CLOSE_ZOOM) 1f else 0f)
        sh.setUniformf("u_pxPerTexel", 1f / zoom)
        // the sea glow along coasts is sampled per texel and turns blocky when a texel spans many screen pixels
        sh.setUniformf("u_coastGlow", smooth(0.06f, 0.2f, zoom))
        val hasDetail = at != null && ti != null
        sh.setUniformi("u_atlas", 6)
        sh.setUniformi("u_tidx", 7)
        sh.setUniformi("u_norm", 8)
        sh.setUniformf("u_hasDetail", if (hasDetail) 1f else 0f)
        sh.setUniformf("u_hasNorm", if (nt != null) 1f else 0f)
        // detail fades in below zoom 0.7 (a 16 px tile is then about 23 screen px); rivers below 0.6
        sh.setUniformf("u_detail", 1f - smooth(0.25f, 0.7f, zoom))
        sh.setUniformf("u_river", 1f - smooth(0.3f, 0.6f, zoom))
        // game's sample_terrain: explicit mip = log2(texels per screen px) - 0.5 with 32 atlas texels per map pixel
        val lod = max(0f, (ln(32f * zoom) / ln(2f)) - 0.5f).coerceAtMost(6f)
        val lodEff = max(0f, lod - atlasStartLevel)
        sh.setUniformf("u_lod", lodEff)
        sh.setUniformf("u_mipTexels", atlasTexels / 2f.pow(lodEff))

        for (k in kMin..kMax) {
            val ox = k * W
            for (t in tiles) {
                val wx = t.x0 + ox
                val wy = H - (t.y0 + t.ch)
                if (wx > camera.position.x + halfW || wx + t.cw < camera.position.x - halfW) continue
                if (wy > camera.position.y + halfH || wy + t.ch < camera.position.y - halfH) continue
                val u = PAD / PW.toFloat()
                val u2 = (PAD + t.cw) / PW.toFloat()
                val vTop = PAD / PH.toFloat()
                val vBottom = (PAD + t.ch) / PH.toFloat()
                batch.draw(t.texture, wx.toFloat(), wy.toFloat(), t.cw.toFloat(), t.ch.toFloat(), u, vBottom, u2, vTop)
            }
        }
        batch.end()
    }

    private var pendingCenter = 0
    private var pendingZoom = 0.5f

    /** Centre the camera on a province as soon as its geometry is known. */
    fun centerOnProvince(id: Int, zoom: Float) { pendingCenter = id; pendingZoom = zoom }

    fun render() {
        restoreIfLost()
        flushControl()
        if (pendingCenter != 0) labels.provincePoint(pendingCenter)?.let { (x, y) -> centerOn(x, y, pendingZoom); pendingCenter = 0 }
        val t0 = System.nanoTime()
        uploadBake()
        if (Gdx.input.isKeyPressed(Input.Keys.LEFT)) panScreen(12f, 0f)
        if (Gdx.input.isKeyPressed(Input.Keys.RIGHT)) panScreen(-12f, 0f)
        if (Gdx.input.isKeyPressed(Input.Keys.UP)) panScreen(0f, 12f)
        if (Gdx.input.isKeyPressed(Input.Keys.DOWN)) panScreen(0f, -12f)
        camera.update()

        val zoom = camera.zoom
        val halfW = camera.viewportWidth * zoom / 2f
        val kMin = if (wrapX) floor((camera.position.x - halfW) / W).toInt() else 0
        val kMax = if (wrapX) floor((camera.position.x + halfW) / W).toInt() else 0
        val halfH = camera.viewportHeight * zoom / 2f

        // Cache the expensive shader pass: half-resolution while the view moves, full resolution once it settles.
        val cur = floatArrayOf(camera.position.x, camera.position.y, camera.zoom, viewW.toFloat(), viewH.toFloat(), version.toFloat(), mode.ordinal.toFloat())
        val moving = !cur.contentEquals(lastKey)
        var labelsDrawn = false
        if (moving) {
            lastKey = cur; fullValid = false; bakeCount = 0
            val f = fboHalf()
            Perf.begin(Perf.MAP_SCENE); f.begin(); drawScene(); f.end(); Perf.end(Perf.MAP_SCENE)
            Perf.begin(Perf.MAP_BLIT); blit(f); Perf.end(Perf.MAP_BLIT)
        } else {
            val f = fboFull()
            // a settled view bakes the labels into the cached picture, so a still map costs one blit per frame instead of re-drawing
            // every label; the bake repeats a few times in the first seconds because the font pages load asynchronously
            val now = System.nanoTime()
            val fontsOk = fonts() != null
            if (fullValid && fontsOk && bakeCount < 4 && now - lastBakeNs > 700_000_000L) fullValid = false
            if (!fullValid) {
                Perf.begin(Perf.MAP_SCENE); f.begin(); drawScene()
                Gdx.gl.glActiveTexture(GL20.GL_TEXTURE0)
                if (fontsOk) { Perf.begin(Perf.MAP_LABELS); labels.draw(labelBatch, camera, zoom, wrapX, mode); Perf.end(Perf.MAP_LABELS); labelsDrawn = true }
                f.end(); fullValid = true; lastBakeNs = now; if (fontsOk) bakeCount++
                Perf.end(Perf.MAP_SCENE)
            }
            Perf.begin(Perf.MAP_BLIT); blit(f); Perf.end(Perf.MAP_BLIT)
            labelsDrawn = true // baked into the picture (or fonts are not ready yet)
        }
        Gdx.gl.glActiveTexture(GL20.GL_TEXTURE0)
        Perf.begin(Perf.MAP_LABELS)
        if (!labelsDrawn && fonts() != null) labels.draw(labelBatch, camera, zoom, wrapX, mode)
        Perf.end(Perf.MAP_LABELS)
        Perf.begin(Perf.MAP_UNITS)
        units?.draw(labelBatch, camera, zoom, wrapX, fonts())
        units?.navalAir?.draw(labelBatch, camera, zoom, wrapX, fonts())
        Perf.end(Perf.MAP_UNITS)

        // frame time: report every 120 frames
        val dt = Gdx.graphics.deltaTime
        frameAcc += dt; frameCount++; if (dt > frameMax) frameMax = dt
        if (frameCount >= 120) {
            Gdx.app.log("CwMobile", "map frame avg=%.1f ms max=%.1f ms (%.0f fps) zoom=%.2f cpu=%.2f ms counters=%d".format(
                frameAcc / frameCount * 1000f, frameMax * 1000f, frameCount / frameAcc, zoom, (System.nanoTime() - t0) / 1e6f, units?.lastDrawn ?: 0))
            frameAcc = 0f; frameCount = 0; frameMax = 0f
        }
    }

    private fun smooth(a: Float, b: Float, x: Float): Float {
        val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    override fun dispose() {
        batch.shader.dispose()
        batch.dispose()
        tiles.forEach { it.texture.dispose() }
        colorTex.dispose(); groupTex.dispose(); subTex.dispose(); occTex.dispose()
        colorPix.dispose(); groupPix.dispose(); subPix.dispose(); occPix.dispose()
        baseTex?.dispose(); waterTex?.dispose(); atlasTex?.dispose(); tidxTex?.dispose(); normTex?.dispose()
        labelBatch.dispose()
        fbFull?.dispose(); fbHalf?.dispose()
    }

    companion object {
        const val LUT = 128
        private const val LOD_NONE = 0
        private const val LOD_ES3 = 1
        private const val LOD_EXT = 2
        private const val LOD_ARB = 3
        const val TILE_W = 1408
        const val TILE_H = 1024
        const val PAD = 6
        /** Below this zoom the shader switches to smoothed sub-texel borders (about 4 screen px per map pixel). */
        const val CLOSE_ZOOM = 0.25f

        private const val VERT = """
attribute vec4 a_position;
attribute vec4 a_color;
attribute vec2 a_texCoord0;
uniform mat4 u_projTrans;
varying vec2 v_texCoords;
varying vec2 v_world;
void main() {
    v_texCoords = a_texCoord0;
    v_world = a_position.xy;
    gl_Position = u_projTrans * a_position;
}
"""

        private const val FRAG = """
#ifdef GL_ES
precision highp float;
precision highp int;
#endif
varying vec2 v_texCoords;
varying vec2 v_world;
uniform sampler2D u_texture;
uniform sampler2D u_colors;
uniform sampler2D u_groups;
uniform sampler2D u_subs;
uniform sampler2D u_occ;
uniform sampler2D u_base;
uniform sampler2D u_water;
uniform vec2 u_texel;
uniform vec2 u_mapSize;
uniform float u_rA;
uniform float u_rB;
uniform float u_rG;
uniform float u_rH;
uniform float u_paper;
uniform float u_terrainMix;
uniform float u_shade;
uniform float u_hasBase;
uniform float u_hasWater;
uniform float u_provAlpha;
uniform float u_stateAlpha;
uniform float u_close;
uniform float u_pxPerTexel;
uniform float u_coastGlow;
uniform sampler2D u_atlas;
uniform sampler2D u_tidx;
uniform sampler2D u_norm;
uniform float u_hasDetail;
uniform float u_hasNorm;
uniform float u_detail;
uniform float u_river;
uniform float u_lod;
uniform float u_mipTexels;

// Same addressing as the game's sample_terrain (gfx/FX/standardfuncsgfx.fxh): 4x4 tiles per atlas, half-texel inset, explicit mip.
vec4 tileTex(float idx, vec2 rep) {
    float v = floor((idx + 0.5) / 4.0);
    float u = idx - v * 4.0;
    vec2 r = fract(rep);
    float tpt = u_mipTexels / 4.0;
    r *= (tpt - 1.0) / tpt;
    vec2 uv = (vec2(u, v) + r) / 4.0 + 0.5 / u_mipTexels;
    return LOD(u_atlas, uv, u_lod);
}

float segDist(vec2 p, vec2 a, vec2 b) {
    vec2 ab = b - a;
    float t = clamp(dot(p - a, ab) / dot(ab, ab), 0.0, 1.0);
    return length(p - a - ab * t);
}

float code(vec4 t) { return floor(t.r * 255.0 + 0.5) + floor(t.a * 255.0 + 0.5) * 256.0; }
vec2 lutUV(float id) { return vec2((mod(id, 128.0) + 0.5) / 128.0, (floor(id / 128.0) + 0.5) / 128.0); }
vec2 dir8(int i) {
    if (i == 0) return vec2(1.0, 0.0);
    if (i == 1) return vec2(-1.0, 0.0);
    if (i == 2) return vec2(0.0, 1.0);
    if (i == 3) return vec2(0.0, -1.0);
    if (i == 4) return vec2(0.7071, 0.7071);
    if (i == 5) return vec2(-0.7071, 0.7071);
    if (i == 6) return vec2(0.7071, -0.7071);
    return vec2(-0.7071, -0.7071);
}

// Bilinear weight of the corners that share the id of corner `s`.
float idWeight(float s, float a, float b, float c, float d, vec4 w) {
    return (a == s ? w.x : 0.0) + (b == s ? w.y : 0.0) + (c == s ? w.z : 0.0) + (d == s ? w.w : 0.0);
}

// 0 = none, 1 = province, 2 = state, 3 = country, 4 = coast (seen from land)
float borderKind(float idA, float idB) {
    if (idA == idB) return 0.0;
    vec4 ga = texture2D(u_groups, lutUV(idA));
    vec4 gb = texture2D(u_groups, lutUV(idB));
    bool wa = ga.b > 0.25;
    bool wb = gb.b > 0.25;
    if (wa && wb) return 0.0;
    if (wa != wb) return 4.0;
    if (code(ga) != code(gb)) return 3.0;
    if (code(texture2D(u_subs, lutUV(idA))) != code(texture2D(u_subs, lutUV(idB)))) return 2.0;
    return 1.0;
}

void main() {
    float id0 = code(texture2D(u_texture, v_texCoords));
    // close zoom: pick the owner of this fragment from the 4 surrounding texel centres so province edges
    // become smooth contours instead of texel staircases; idN is the strongest competing id across the edge
    float idN = id0;
    float edgePx = 1e4;
    if (u_close > 0.5) {
        vec2 p = v_texCoords / u_texel - 0.5;
        vec2 ip = floor(p);
        vec2 f = p - ip;
        vec2 base = (ip + 0.5) * u_texel;
        float ca = code(texture2D(u_texture, base));
        float cb = code(texture2D(u_texture, base + vec2(u_texel.x, 0.0)));
        float cc = code(texture2D(u_texture, base + vec2(0.0, u_texel.y)));
        float cd = code(texture2D(u_texture, base + u_texel));
        vec4 w = vec4((1.0 - f.x) * (1.0 - f.y), f.x * (1.0 - f.y), (1.0 - f.x) * f.y, f.x * f.y);
        float sa = idWeight(ca, ca, cb, cc, cd, w);
        float sb = idWeight(cb, ca, cb, cc, cd, w);
        float sc = idWeight(cc, ca, cb, cc, cd, w);
        float sd = idWeight(cd, ca, cb, cc, cd, w);
        float best = ca; float wBest = sa;
        if (sb > wBest) { best = cb; wBest = sb; }
        if (sc > wBest) { best = cc; wBest = sc; }
        if (sd > wBest) { best = cd; wBest = sd; }
        float wSecond = 0.0;
        if (ca != best && sa > wSecond) { idN = ca; wSecond = sa; }
        if (cb != best && sb > wSecond) { idN = cb; wSecond = sb; }
        if (cc != best && sc > wSecond) { idN = cc; wSecond = sc; }
        if (cd != best && sd > wSecond) { idN = cd; wSecond = sd; }
        id0 = best;
        if (wSecond <= 0.0) idN = best;
        // the weight difference changes by about 2 per texel across an edge
        edgePx = (wBest - wSecond) * 0.5 * u_pxPerTexel;
    }
    vec2 uv0 = lutUV(id0);
    vec3 lut = texture2D(u_colors, uv0).rgb;
    vec4 g0 = texture2D(u_groups, uv0);
    float grp0 = code(g0);
    float sub0 = code(texture2D(u_subs, uv0));
    bool water0 = g0.b > 0.25;
    bool hl0 = g0.a < 0.7;

    vec2 buv = vec2(fract(v_world.x / u_mapSize.x), 1.0 - v_world.y / u_mapSize.y);
    vec4 b = (u_hasBase > 0.5) ? texture2D(u_base, buv) : vec4(lut, 0.5);
    float hs = (b.a - 0.5) * 2.0;

    // ---- close-zoom detail and rivers ----
    vec3 detailLit = vec3(0.0);
    float detailOk = 0.0;
    float riverA = 0.0;
    if (u_hasDetail > 0.5 && !water0 && (u_detail > 0.002 || u_river > 0.002)) {
        vec2 p = buv * u_mapSize - 0.5;
        vec2 ip = floor(p);
        vec2 f = p - ip;
        vec2 st = 1.0 / u_mapSize;
        vec2 q = (ip + 0.5) * st;
        vec4 t00 = texture2D(u_tidx, q);
        vec4 t10 = texture2D(u_tidx, q + vec2(st.x, 0.0));
        vec4 t01 = texture2D(u_tidx, q + vec2(0.0, st.y));
        vec4 t11 = texture2D(u_tidx, q + st);
        if (u_detail > 0.002) {
            float i00 = floor(t00.r * 255.0 + 0.5);
            float i10 = floor(t10.r * 255.0 + 0.5);
            float i01 = floor(t01.r * 255.0 + 0.5);
            float i11 = floor(t11.r * 255.0 + 0.5);
            vec4 w = vec4((1.0 - f.x) * (1.0 - f.y), f.x * (1.0 - f.y), (1.0 - f.x) * f.y, f.x * f.y);
            w *= vec4(i00 < 200.0 ? 1.0 : 0.0, i10 < 200.0 ? 1.0 : 0.0, i01 < 200.0 ? 1.0 : 0.0, i11 < 200.0 ? 1.0 : 0.0);
            float ws = w.x + w.y + w.z + w.w;
            if (ws > 0.001) {
                // water corners get zero weight and borrow a land tile index so no extra tap is needed
                float ifb = i00 < 200.0 ? i00 : (i10 < 200.0 ? i10 : (i01 < 200.0 ? i01 : i11));
                if (i00 >= 200.0) i00 = ifb;
                if (i10 >= 200.0) i10 = ifb;
                if (i01 >= 200.0) i01 = ifb;
                if (i11 >= 200.0) i11 = ifb;
                // the game tiles every 16 map pixels (TERRAIN_TILE_FREQ 128 over 2048 px)
                vec2 rep = vec2(v_world.x, u_mapSize.y - v_world.y) / 16.0;
                vec4 c00 = tileTex(i00, rep);
                vec4 c10 = (i10 == i00) ? c00 : tileTex(i10, rep);
                vec4 c01 = (i01 == i00) ? c00 : ((i01 == i10) ? c10 : tileTex(i01, rep));
                vec4 c11 = (i11 == i00) ? c00 : ((i11 == i10) ? c10 : ((i11 == i01) ? c01 : tileTex(i11, rep)));
                vec3 dc = (c00.rgb * w.x + c10.rgb * w.y + c01.rgb * w.z + c11.rgb * w.w) / ws;
                // colormap overlay in gamma space, strength 0.75 (COLORMAP_OVERLAY_STRENGTH)
                vec3 ov = b.rgb;
                vec3 ovl = mix(1.0 - 2.0 * (1.0 - ov) * (1.0 - dc), 2.0 * ov * dc, step(ov, vec3(0.5)));
                dc = mix(dc, ovl, 0.75);
                float lightMul = 1.0;
                if (u_hasNorm > 0.5) {
                    vec3 nm = texture2D(u_norm, buv).rgb;
                    vec3 n = normalize(vec3((nm.r - 0.5) * 1.6, nm.b - 0.5, (nm.g - 0.5) * 1.6));
                    vec3 L = normalize(vec3(-0.45, 0.75, 0.5));
                    lightMul = (0.45 + 0.55 * max(dot(n, L), 0.0)) / 0.8625;
                }
                detailLit = dc * lightMul;
                detailOk = 1.0;
            }
        }
        if (u_river > 0.002) {
            bool r00 = t00.a > 0.5; bool r10 = t10.a > 0.5; bool r01 = t01.a > 0.5; bool r11 = t11.a > 0.5;
            if (r00 || r10 || r01 || r11) {
                // distance (in texels) to the polyline joining neighbouring river pixel centres, from the 4 surrounding texels
                float d = 1e3;
                vec2 c0 = vec2(0.0, 0.0); vec2 c1 = vec2(1.0, 0.0); vec2 c2 = vec2(0.0, 1.0); vec2 c3 = vec2(1.0, 1.0);
                if (r00) d = min(d, length(f - c0));
                if (r10) d = min(d, length(f - c1));
                if (r01) d = min(d, length(f - c2));
                if (r11) d = min(d, length(f - c3));
                if (r00 && r10) d = min(d, segDist(f, c0, c1));
                if (r00 && r01) d = min(d, segDist(f, c0, c2));
                if (r10 && r11) d = min(d, segDist(f, c1, c3));
                if (r01 && r11) d = min(d, segDist(f, c2, c3));
                if (r00 && r11 && !r10 && !r01) d = min(d, segDist(f, c0, c3));
                if (r10 && r01 && !r00 && !r11) d = min(d, segDist(f, c1, c2));
                float dpx = d * u_pxPerTexel;
                riverA = (1.0 - smoothstep(0.7, 1.9, dpx)) * u_river;
            }
        }
    }

    vec3 col;
    if (water0) {
        vec3 w = (u_hasWater > 0.5) ? texture2D(u_water, buv).rgb : lut;
        col = mix(lut, w * 0.9, 0.5 * u_hasWater);
        if (g0.b < 0.7) col = mix(col, lut, 0.5);
    } else {
        float sh = 1.0 + hs * 0.45 * u_shade;
        vec3 flatc = lut * (1.0 + hs * 0.35 * u_shade);
        vec3 terr = mix(b.rgb * sh, detailLit, detailOk * u_detail);
        float k = u_terrainMix * (1.0 - u_paper);
        col = mix(flatc, mix(terr, terr * (0.45 + 0.9 * lut), 0.75), k);
        col = mix(col, lut * (0.95 + 0.1 * hs * u_shade), u_paper * 0.85 * u_terrainMix);
        col = mix(col, vec3(0.17, 0.38, 0.66), riverA * 0.9);
    }

    // occupied provinces: diagonal stripes of the occupier's colour over the owner's (about 6 screen px per stripe)
    vec4 occ0 = texture2D(u_occ, uv0);
    if (occ0.a > 0.5 && !water0) {
        float t = fract((v_world.x + v_world.y) * u_pxPerTexel / 7.0);
        float stripe = smoothstep(0.40, 0.48, t) - smoothstep(0.90, 0.98, t);
        col = mix(col, occ0.rgb * (0.92 + 0.08 * hs), stripe * 0.85);
    }

    float countryB = 0.0;
    float hlEdge = 0.0;
    vec3 nbCol = lut;
    float coastB = 0.0;
    float stateB = 0.0;
    float provB = 0.0;
    if (u_close > 0.5) {
        // constant screen-pixel line widths, anti-aliased over ~1.5 px
        float kind = borderKind(id0, idN);
        if (kind == 3.0) {
            countryB = 1.0 - smoothstep(2.0, 3.5, edgePx);
            nbCol = texture2D(u_colors, lutUV(idN)).rgb;
        } else if (kind == 4.0 && !water0) {
            coastB = 1.0 - smoothstep(1.2, 2.6, edgePx);
        } else if (kind == 2.0) {
            stateB = 1.0 - smoothstep(0.8, 2.0, edgePx);
        } else if (kind == 1.0) {
            provB = 1.0 - smoothstep(0.3, 1.3, edgePx);
        }
        if (hl0 && !water0 && texture2D(u_groups, lutUV(idN)).a > 0.7) hlEdge = 1.0 - smoothstep(3.0, 4.5, edgePx);
    } else {
    for (int i = 0; i < 8; i++) {
        float n = code(texture2D(u_texture, v_texCoords + dir8(i) * u_texel * u_rA));
        if (n != id0) {
            vec2 uvn = lutUV(n);
            vec4 gn = texture2D(u_groups, uvn);
            bool waterN = gn.b > 0.25;
            float gc = code(gn);
            if (!water0 && !waterN && gc > grp0) {
                countryB = 1.0;
                nbCol = texture2D(u_colors, uvn).rgb;
            }
        }
    }
    if (hl0 && !water0) {
        for (int i = 0; i < 8; i++) {
            float n = code(texture2D(u_texture, v_texCoords + dir8(i) * u_texel * u_rH));
            if (texture2D(u_groups, lutUV(n)).a > 0.7) hlEdge = 1.0;
        }
    }
    for (int i = 0; i < 4; i++) {
        float n = code(texture2D(u_texture, v_texCoords + dir8(i) * u_texel * u_rB));
        if (n != id0) {
            vec2 uvn = lutUV(n);
            vec4 gn = texture2D(u_groups, uvn);
            bool waterN = gn.b > 0.25;
            if (waterN != water0) {
                if (!water0) coastB = 1.0;
            } else if (!water0) {
                if (code(texture2D(u_subs, uvn)) != sub0 && n > id0) stateB = 1.0;
                else if (n > id0) provB = 1.0;
            }
        }
    }
    }
    if (water0) {
        float land = 0.0;
        for (int i = 0; i < 8; i++) {
            float n = code(texture2D(u_texture, v_texCoords + dir8(i) * u_texel * u_rG));
            land += (texture2D(u_groups, lutUV(n)).b < 0.25) ? 1.0 : 0.0;
        }
        col = mix(col, col * 0.6 + vec3(0.18, 0.28, 0.3), clamp(land / 3.0, 0.0, 1.0) * 0.55 * (1.0 - u_paper * 0.4) * u_coastGlow);
        col *= 0.92;
    } else {
        col = mix(col, col * 0.78, provB * u_provAlpha * 0.6);
        col = mix(col, lut * 0.5, stateB * 0.8 * u_stateAlpha);
        col = mix(col, mix(lut, nbCol, 0.5) * 0.32, countryB * 0.9);
        col = mix(col, vec3(0.06, 0.05, 0.04), coastB * 0.85);
        if (hl0) col = mix(col, vec3(1.0, 0.96, 0.75), 0.3);
        col = mix(col, vec3(1.0, 0.85, 0.2), hlEdge);
    }
    gl_FragColor = vec4(col, 1.0);
}
"""
    }
}

/** Camera limits (pure, for tests). */
object ViewClamp {
    /** Vertical camera centre kept so the view stays inside the map; centred when the view is at least as tall as the map. */
    fun y(y: Float, viewHeightWorld: Float, mapH: Float): Float {
        val half = viewHeightWorld / 2f
        return if (half * 2f >= mapH) mapH / 2f else y.coerceIn(half, mapH - half)
    }
}
