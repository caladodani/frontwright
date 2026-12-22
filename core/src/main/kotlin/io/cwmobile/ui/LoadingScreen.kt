package io.cwmobile.ui

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.ScreenAdapter
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Label
import com.badlogic.gdx.scenes.scene2d.ui.ProgressBar
import com.badlogic.gdx.scenes.scene2d.ui.Table
import com.badlogic.gdx.utils.Align
import com.badlogic.gdx.utils.viewport.ScreenViewport
import io.cwmobile.CwMobileGame
import io.cwmobile.data.GameData
import io.cwmobile.map.MapModel
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Data check + loading screen with a progress bar. */
class LoadingScreen(private val app: CwMobileGame) : ScreenAdapter() {
    private val kit = app.kit
    private val stage = Stage(ScreenViewport())
    private val status = kit.label("")
    private val bar = ProgressBar(0f, 1f, 0.001f, false, kit.skin)
    private val detail = kit.label("", "small")
    private var retry: com.badlogic.gdx.scenes.scene2d.ui.TextButton? = null

    @Volatile private var progress = 0f
    @Volatile private var statusText = "Checking game data..."
    private val error = AtomicReference<String?>(null)
    private val done = AtomicBoolean(false)

    init {
        val t = Table()
        t.setFillParent(true)
        t.add(kit.label("Frontwright", "title")).padBottom(24f * kit.s).row()
        t.add(bar).width(420f * kit.s).padBottom(12f * kit.s).row()
        t.add(status).row()
        detail.wrap = true
        detail.setAlignment(Align.center)
        t.add(detail).padTop(12f * kit.s).width(760f * kit.s)
        stage.addActor(t)

        val root = app.dataRoot
        if (!root.isValid) {
            error.set("Game data not found")
            val path = root.dir?.absolutePath ?: "<unset>"
            val sb = StringBuilder()
            sb.append("Looked in:\n$path\n\nMissing: ${root.missingDirs().joinToString()}\n\n")
            sb.append("Connect the device with USB debugging on and push your own game files from a PC.\n")
            sb.append("Run scripts/push_data.ps1 (Windows) or scripts/push_data.sh with your install path, or by hand:\n")
            for (d in listOf("common", "history", "map", "localisation/english")) {
                val parent = d.substringBeforeLast('/', "")
                val dst = if (parent.isEmpty()) path else "$path/$parent"
                sb.append("adb shell mkdir -p $dst\n")
                sb.append("adb push \"<install>/$d\" $dst/\n")
            }
            sb.append("\nThen press Retry. (Optional for graphics: run the push script without --base-only.)")
            detail.setText(kit.safe(sb.toString()))
            detail.setAlignment(Align.left)
            retry = kit.button("Retry") { app.screen = LoadingScreen(app) }
            t.row()
            t.add(retry).padTop(16f * kit.s)
        } else {
            Thread({ load() }, "data-loader").apply { isDaemon = true }.start()
        }
    }

    private fun load() {
        try {
            val t0 = System.nanoTime()
            val d = GameData(app.dataRoot, io.cwmobile.i18n.Settings.language.gameFolder)
            val steps = listOf<Pair<String, () -> Unit>>(
                "Reading country tags" to { d.tags },
                "Reading country definitions" to { d.countries },
                "Reading states" to { d.states },
                "Reading provinces" to { d.provinces },
                "Reading localisation" to { d.localisation },
                "Reading ideologies and bookmarks" to { d.ideologies; d.bookmarks; d.historyTags() },
                "Reading national focus trees" to { d.focusTrees },
                "Building province map" to { app.model = MapModel.load(d, app.cacheDir) },
            )
            steps.forEachIndexed { i, (label, fn) ->
                statusText = "$label..."
                progress = i / steps.size.toFloat()
                fn()
            }
            progress = 1f
            statusText = "Ready"
            app.data = d
            Gdx.app.log("CwMobile", "Data loaded in ${(System.nanoTime() - t0) / 1_000_000} ms")
            System.getProperty("cw.milcheck")?.let { milCheck(d, it) }
            done.set(true)
        } catch (t: Throwable) {
            Gdx.app.error("CwMobile", "Load failed", t)
            error.set("Load failed: $t")
        }
    }

    /** Debug (cw.milcheck=GER,FRA or "all"): build the military world off-thread and log timings and counts. */
    private fun milCheck(d: GameData, tags: String) {
        val model = app.model ?: return
        Thread({
            try {
                val t0 = System.nanoTime()
                val graph = io.cwmobile.military.ProvinceGraph.build(d.root, d.provinces, model.provinceMap, app.cacheDir,
                    d.states.values.filter { it.impassable }.flatMap { it.provinces }.toSet())
                val t1 = System.nanoTime()
                val list = if (tags == "all") null else tags.split(',')
                val world = io.cwmobile.military.MilitaryWorld.create(d.root, graph, io.cwmobile.data.GameDate.START_1936, list)
                val t2 = System.nanoTime()
                val inf = world.oob("GER")?.template("Infanterie-Division")?.let { world.statsOf(it) }
                val path = graph.findLandPath(6521, 11506)
                Gdx.app.log("CwMobile", "milcheck graph ${(t1 - t0) / 1_000_000} ms, world ${(t2 - t1) / 1_000_000} ms, " +
                    "${world.divisions.size} divisions, ${world.invalidLocations.size} invalid, straits ${graph.straitEdges}, " +
                    "Berlin->Paris ${path?.size} provinces, GER inf ${inf?.maxStrength}hp w${inf?.combatWidth}")
            } catch (t: Throwable) {
                Gdx.app.error("CwMobile", "milcheck failed", t)
            }
        }, "milcheck").also { it.isDaemon = true }.start()
    }

    override fun show() {
        Gdx.input.setCatchKey(com.badlogic.gdx.Input.Keys.BACK, true)
        Gdx.input.inputProcessor = com.badlogic.gdx.InputMultiplexer(
            object : com.badlogic.gdx.InputAdapter() {
                override fun keyDown(keycode: Int): Boolean {
                    if (keycode == com.badlogic.gdx.Input.Keys.BACK || keycode == com.badlogic.gdx.Input.Keys.ESCAPE) {
                        Gdx.app.exit(); return true
                    }
                    return false
                }
            },
            stage,
        )
    }

    override fun resize(width: Int, height: Int) {
        stage.viewport.update(width, height, true)
    }

    override fun render(delta: Float) {
        Gdx.gl.glClearColor(kit.bg.r, kit.bg.g, kit.bg.b, 1f)
        Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT)
        val err = error.get()
        if (err != null) {
            status.style = Label.LabelStyle(status.style.font, Color(0.95f, 0.55f, 0.5f, 1f))
            status.setText(kit.safe(err))
        } else {
            status.setText(statusText)
            bar.value = progress
        }
        if (done.compareAndSet(true, false)) {
            app.screen = createFrontend(app)
            return
        }
        stage.act(delta)
        stage.draw()
    }

    override fun hide() {
        stage.dispose()
    }
}
