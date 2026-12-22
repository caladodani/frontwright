package io.cwmobile

import com.badlogic.gdx.Game
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.badlogic.gdx.utils.ScreenUtils
import io.cwmobile.data.Bookmark
import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameData
import io.cwmobile.game.GameSession
import io.cwmobile.gfx.GfxAssets
import io.cwmobile.gui.GuiSettings
import io.cwmobile.gui.LocContext
import io.cwmobile.gui.LocFormatter
import io.cwmobile.game.SaveData
import io.cwmobile.i18n.Settings
import io.cwmobile.map.MapModel
import io.cwmobile.map.MapView
import io.cwmobile.ui.GameScreen
import io.cwmobile.ui.LoadingScreen
import io.cwmobile.ui.UiKit
import java.io.File

/**
 * Root ApplicationListener shared by all platforms. Owns the loaded data, the map view and the UI kit
 * and switches between screens: loading -> country select -> game <-> focus tree.
 *
 * Debug system properties: cw.screenshot (png path; written after cw.screenshotFrames frames of the first
 * non-loading screen, then exits), cw.country (skip selection), cw.screen (game|focus), cw.mode, cw.zoom,
 * cw.centerX/cw.centerY, cw.pickX/cw.pickY (map pixel to open the state panel), cw.panel (country),
 * cw.autoFocus (start the first available focus), cw.speed.
 */
class CwMobileGame(
    val dataRoot: DataRoot,
    val cacheDir: File? = null,
) : Game() {

    lateinit var kit: UiKit
        private set
    lateinit var assets: GfxAssets
        private set
    var data: GameData? = null
    var model: MapModel? = null
    var mapView: MapView? = null
    var session: GameSession? = null
    private var formatterRef: LocFormatter? = null

    /** Loc formatter for the loaded data (colour codes, nested keys, scripted functions). */
    fun formatter(): LocFormatter? {
        formatterRef?.let { return it }
        val d = data ?: return null
        return LocFormatter(d.localisation).also { f ->
            formatterRef = f
            val ctx = LocContext(d, session?.date)
            d.localisation.scriptResolver = { expr ->
                ctx.date = session?.date
                session?.let { ctx.scopes["Root"] = it.playerTag; ctx.fx = it.fx }
                LocFormatter.plain(f.evalScript(expr, ctx))
            }
        }
    }

    /** Set when the next game screen must rebuild the unit world (a game of another country was loaded into the running app). */
    var rebuildUnitsOnce = false

    /** Set when a language change re-creates the screen: the new screen opens the settings window again. */
    var reopenSettings = false

    private var framesInUi = 0
    private val debugTaken = HashSet<String>()

    /** True exactly once per process for each [key]: debug launch extras (cw.country, cw.panel, cw.zoom...) apply to the first start only, so Back and Main menu behave normally afterwards. */
    fun takeDebugOnce(key: String): Boolean = debugTaken.add(key)

    override fun create() {
        io.cwmobile.gui.Touch.init()
        if (System.getProperty("cw.sample") != null) Sampler.start(Thread.currentThread())
        if (System.getProperty("cw.perfacc") != null) Perf.acc = java.util.concurrent.ConcurrentHashMap()
        kit = UiKit(Gdx.graphics.height)
        GuiSettings.load()
        assets = GfxAssets(dataRoot, forceCpuDecode = System.getProperty("cw.cpuDecode") != null)
        Gdx.app.log(TAG, "Data root: $dataRoot (valid=${dataRoot.isValid})")
        setScreen(LoadingScreen(this))
    }

    fun mapViewOrCreate(): MapView {
        mapView?.let { return it }
        val v = MapView(model!!, true) { if (assets.ready) assets.fonts else null }
        v.units = io.cwmobile.map.UnitLayer(model!!, { if (assets.ready) assets else null }, cacheDir)
        mapView = v
        return v
    }

    // ---------- save / load ----------

    /** The save slots (manual, auto, quick, session) in the `saves` folder of the app's private storage. */
    val slots: io.cwmobile.game.SaveSlots by lazy {
        val sl = io.cwmobile.game.SaveSlots(io.cwmobile.game.FileSlotIO(Gdx.files.local("saves").file()), Settings.autosaveKeep)
        // the two single files older builds wrote become slots once
        try { sl.importLegacy(LegacyFiles(), "cwmobile_save", "cwmobile_autosave") } catch (e: Exception) { Gdx.app.error(TAG, "Legacy save import failed", e) }
        sl
    }

    /** Read/delete access to the single save files of builds from before the slots (they sat beside the preferences). */
    private class LegacyFiles : io.cwmobile.game.SlotIO {
        override fun ids() = emptyList<String>()
        override fun read(id: String, ext: String): String? = try { Gdx.files.local("$id.$ext").takeIf { it.exists() }?.readString("UTF-8") } catch (_: Exception) { null }
        override fun write(id: String, ext: String, text: String) {}
        override fun delete(id: String, ext: String) { try { Gdx.files.local("$id.$ext").delete() } catch (_: Exception) { } }
        override fun move(from: String, to: String, ext: String) {}
        override fun size(id: String, ext: String) = 0L
    }

    /** The newest readable slot (what Continue opens); null when there is none. */
    fun readSave(): SaveData? = slots.latest()?.let { slots.load(it.id).save }

    fun hasSave(): Boolean = slots.latest() != null

    private fun stamp(s: GameSession): SaveData = s.toSave().copy(savedAt = System.currentTimeMillis())

    /** The save made when the game is left or paused by the platform (the "Last session" slot). */
    fun writeSave(s: GameSession): Boolean = try {
        synchronized(slots) { slots.sessionSave(stamp(s)) }; true
    } catch (e: Exception) {
        Gdx.app.error(TAG, "Save failed", e); false
    }

    /** A save under a name the player chose; [overwrite] is the id of the slot it replaces. */
    fun saveNamed(name: String, s: GameSession, overwrite: String? = null): Boolean = try {
        synchronized(slots) { slots.saveManual(name, stamp(s), overwrite) }; true
    } catch (e: Exception) {
        Gdx.app.error(TAG, "Save failed", e); false
    }

    fun quickSave(s: GameSession): Boolean = try {
        synchronized(slots) { slots.quickSave(stamp(s)) }; true
    } catch (e: Exception) {
        Gdx.app.error(TAG, "Quick save failed", e); false
    }

    /**
     * The rolling autosave (Settings > Autosave, [Settings.autosaveKeep] files). The snapshot of the game is taken here, on the calling (render) thread;
     * serialising it to text and writing the files happens on a worker thread so the frame does not stop for it. Returns false only when the snapshot failed.
     */
    fun writeAutosave(s: GameSession): Boolean {
        val t0 = System.nanoTime()
        val snapshot = try { stamp(s) } catch (e: Exception) { Gdx.app.error(TAG, "Autosave failed", e); return false } finally { Perf.slow("autosave.snapshot", t0) }
        val keep = Settings.autosaveKeep
        autosaveIo.execute {
            val t1 = System.nanoTime()
            try {
                synchronized(slots) { slots.autoKeep = keep; slots.autoSave(snapshot) }
                Gdx.app.log(TAG, "autosave written in %.0f ms (snapshot %.0f ms on the render thread)".format((System.nanoTime() - t1) / 1e6, (t1 - t0) / 1e6))
            } catch (e: Throwable) { Gdx.app.error(TAG, "Autosave failed", e) }
        }
        return true
    }

    private val autosaveIo = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "cw-autosave").also { it.isDaemon = true; it.priority = Thread.MIN_PRIORITY } }

    /**
     * Switch the language of the game text and the engine strings. The game text of the new language is read off the render
     * thread, then caches built from the old text are dropped and [done] runs on the render thread (it re-creates the screen).
     */
    fun changeLanguage(lang: io.cwmobile.i18n.Language, done: () -> Unit) {
        io.cwmobile.i18n.Settings.language = lang
        io.cwmobile.i18n.Settings.save()
        val d = data
        if (d == null || d.language == lang.gameFolder) { Gdx.app.postRunnable { formatterRef = null; done() }; return }
        Thread({
            val t0 = System.nanoTime()
            try { d.reloadLocalisation(lang.gameFolder) } catch (t: Throwable) { Gdx.app.error(TAG, "Language load failed", t) }
            Gdx.app.log(TAG, "language ${lang.gameFolder} loaded in ${(System.nanoTime() - t0) / 1_000_000} ms, ${d.localisation.size} texts (${d.localisation.fallbackSize} from the English fallback)")
            Gdx.app.postRunnable { formatterRef = null; mapView?.onLanguageChanged(); done() }
        }, "cw-language").also { it.isDaemon = true }.start()
    }

    fun newSession(tag: String, bookmark: Bookmark?): GameSession {
        val s = GameSession(data!!, tag, bookmark?.id, GameSession.dateOf(bookmark?.date))
        session = s
        rebuildUnitsOnce = mapView != null  // an earlier game's unit world is bound to that game's player
        return s
    }

    /** Restore a saved game; null when the save cannot be applied to the loaded data. */
    fun sessionFromSave(sv: SaveData): GameSession? {
        val d: GameData = data ?: return null
        if (sv.tag !in d.countries) return null
        val s = GameSession(d, sv.tag, sv.bookmarkId, java.time.LocalDate.of(sv.year, sv.month, sv.day))
        s.restore(sv)
        session = s
        return s
    }

    /**
     * Start the game of a loaded save: a new session and game screen (also for another country than the running one). Returns a message
     * for the player when the save cannot be used with this install, null when the game screen is on its way.
     */
    fun openSave(sv: SaveData): String? {
        val d: GameData = data ?: return "Game data is not loaded yet."
        if (sv.tag !in d.countries) return io.cwmobile.i18n.Tr.fmt("This save is for {}, which this game install does not have.", sv.tag)
        val s = sessionFromSave(sv) ?: return "The save cannot be used with this install."
        // a unit world built for an earlier game is bound to that game's player: build a fresh one
        rebuildUnitsOnce = mapView != null
        Gdx.app.postRunnable { showGame(s) }
        return null
    }

    fun showGame(s: GameSession) {
        setScreen(GameScreen(this, s))
    }

    // ---------- debug screenshot ----------

    private var pfN = 0
    private var pfDt = 0f
    private var pfMax = 0f
    private var pfCpu = 0L
    private var pfCpuMax = 0L

    /** Per-frame timing: logs wall frame time and CPU time spent in render() every 120 frames, tagged with the screen name. */
    // ---- debug pinch hook (cw.hook): feeds two synthetic pointers through the real input chain, because adb cannot do multitouch ----
    private var hookFrame = -1
    private var hookArgs = FloatArray(5)
    private fun hookStep() {
        val ip = Gdx.input.inputProcessor ?: return
        if (hookFrame < 0) {
            if (Gdx.graphics.frameId % 20L != 0L) return
            val f = dataRoot.dir?.parentFile?.let { java.io.File(it, "hook.cmd") } ?: return
            if (!f.exists()) return
            val v = f.readText().trim().split(Regex("[ ,]+")).mapNotNull { it.toFloatOrNull() }
            f.delete()
            if (v.size < 4) return
            hookArgs = FloatArray(5) { v.getOrElse(it) { 20f } }
            hookFrame = 0
            Gdx.app.log(TAG, "hook pinch start ${hookArgs.toList()}")
        }
        val cx = hookArgs[0]; val cy = hookArgs[1]; val d0 = hookArgs[2]; val d1 = hookArgs[3]
        val n = hookArgs[4].toInt()
        val h = { i: Int -> (d0 + (d1 - d0) * i / n) / 2f }
        when {
            hookFrame == 0 -> { ip.touchDown((cx - h(0)).toInt(), cy.toInt(), 0, 0); ip.touchDown((cx + h(0)).toInt(), cy.toInt(), 1, 0) }
            hookFrame <= n -> { val x = h(hookFrame); ip.touchDragged((cx - x).toInt(), cy.toInt(), 0); ip.touchDragged((cx + x).toInt(), cy.toInt(), 1) }
            else -> { val x = h(n); ip.touchUp((cx - x).toInt(), cy.toInt(), 0, 0); ip.touchUp((cx + x).toInt(), cy.toInt(), 1, 0); hookFrame = -2; Gdx.app.log(TAG, "hook pinch done") }
        }
        hookFrame++
    }

    /** Debug extra `-Pcw.taps="X,Y@FRAME;X,Y@FRAME"` (desktop QA): a tap at screen pixel X,Y (origin top left) when the game screen has shown FRAME frames; `hold` after the coordinates (`X,Y,hold@FRAME`) makes it a long press. */
    private class DebugTap(val x: Int, val y: Int, val at: Int, val hold: Int)
    private val debugTaps: List<DebugTap> by lazy {
        System.getProperty("cw.taps")?.split(';')?.mapNotNull { t ->
            val at = t.split('@'); val xy = at[0].split(',')
            // "X,Y@FRAME" taps for 3 frames; "X,Y,N@FRAME" holds the finger down for N frames (a long press needs about 70 at 60 fps)
            if (at.size == 2 && xy.size >= 2) DebugTap(xy[0].trim().toInt(), xy[1].trim().toInt(), at[1].trim().toInt(), xy.getOrNull(2)?.trim()?.toIntOrNull() ?: 3) else null
        } ?: emptyList()
    }
    private var tapFrames = 0
    private fun tapStep() {
        if (screen is LoadingScreen || Gdx.input.inputProcessor == null) return
        tapFrames++
        val ip = Gdx.input.inputProcessor
        for (t in debugTaps) {
            if (tapFrames == t.at) { Gdx.app.log(TAG, "tap down ${t.x},${t.y}"); ip.touchDown(t.x, t.y, 0, 0) }
            if (tapFrames == t.at + t.hold) { Gdx.app.log(TAG, "tap up ${t.x},${t.y}"); ip.touchUp(t.x, t.y, 0, 0) }
        }
    }

    private var accN = 0
    private var prof: com.badlogic.gdx.graphics.profiling.GLProfiler? = null
    private var profCalls = 0; private var profBind = 0; private var profVerts = 0

    override fun render() {
        val t0 = System.nanoTime()
        assets.update()
        if (System.getProperty("cw.hook") != null) hookStep()
        if (System.getProperty("cw.taps") != null) tapStep()
        if (prof == null && System.getProperty("cw.glprof") != null) prof = com.badlogic.gdx.graphics.profiling.GLProfiler(Gdx.graphics).also { it.enable() }
        super.render()
        prof?.let { pr -> profCalls += pr.drawCalls; profBind += pr.textureBindings; profVerts += pr.vertexCount.total.toInt(); pr.reset() }
        val cpu = System.nanoTime() - t0
        val dt = Gdx.graphics.deltaTime
        pfN++; pfDt += dt; pfCpu += cpu
        if (dt > pfMax) pfMax = dt
        if (cpu > pfCpuMax) pfCpuMax = cpu
        if (pfN >= 120) {
            Gdx.app.log(TAG, "frame[%s] avg=%.1f ms max=%.1f ms (%.0f fps) cpu avg=%.2f ms max=%.2f ms".format(
                screen?.javaClass?.simpleName ?: "-", pfDt / pfN * 1000f, pfMax * 1000f, pfN / pfDt, pfCpu / pfN / 1e6f, pfCpuMax / 1e6f))
            Perf.flush(pfN)
            Perf.acc?.let { m -> if (++accN % 4 == 0) { Gdx.app.log(TAG, "acc:" + m.entries.sortedByDescending { it.value[0] }.take(40).joinToString("") { " ${it.key}=${it.value[0] / 1_000_000}ms/${it.value[2]}/max${it.value[1] / 1_000_000}" }); m.clear() } }
            (screen as? io.cwmobile.ui.GameScreen)?.let { Gdx.app.log(TAG, it.cacheStats()) }
            if (System.getProperty("cw.memlog") != null) { System.gc(); Gdx.app.log(TAG, "memlog: javaHeap=%d MB nativeHeap=%d MB".format(Gdx.app.javaHeap / 1048576, Gdx.app.nativeHeap / 1048576)) }
            if (prof != null) { Gdx.app.log(TAG, "glprof: drawCalls=%.1f textureBindings=%.1f vertices=%.0f per frame".format(profCalls.toFloat() / pfN, profBind.toFloat() / pfN, profVerts.toFloat() / pfN)); profCalls = 0; profBind = 0; profVerts = 0 }
            if (assets.ready) Gdx.app.log(TAG, assets.textures.stats())
            pfN = 0; pfDt = 0f; pfMax = 0f; pfCpu = 0; pfCpuMax = 0
        }
        val path = System.getProperty("cw.screenshot") ?: return
        if (screen is LoadingScreen) return
        framesInUi++
        if (framesInUi == (System.getProperty("cw.screenshotFrames")?.toIntOrNull() ?: 12)) {
            @Suppress("DEPRECATION")
            val pm = ScreenUtils.getFrameBufferPixmap(0, 0, Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
            val flipped = Pixmap(pm.width, pm.height, pm.format)
            for (y in 0 until pm.height) flipped.drawPixmap(pm, 0, y, 0, pm.height - 1 - y, pm.width, 1)
            PixmapIO.writePNG(FileHandle(File(path)), flipped)
            flipped.dispose(); pm.dispose()
            Gdx.app.exit()
        }
    }

    override fun resume() {
        super.resume()
        io.cwmobile.gfx.LayerCache.epoch++
        if (assets.ready) assets.textures.contextLost()
        mapView?.onResume()
    }

    override fun pause() {
        super.pause()
        val s = session
        if (s != null && screen is GameScreen) writeSave(s)
    }

    override fun dispose() {
        val s = session
        if (s != null && screen is GameScreen) writeSave(s)
        screen?.hide()
        mapView?.dispose()
        kit.dispose()
        assets.dispose()
    }

    companion object {
        const val TITLE = "Frontwright"
        private const val TAG = "CwMobile"
    }
}
