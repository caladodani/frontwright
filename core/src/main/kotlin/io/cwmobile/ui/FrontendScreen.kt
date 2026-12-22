package io.cwmobile.ui

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.InputAdapter
import com.badlogic.gdx.InputMultiplexer
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Table
import com.badlogic.gdx.utils.viewport.ScreenViewport
import com.badlogic.gdx.Screen
import com.badlogic.gdx.ScreenAdapter
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import io.cwmobile.CwMobileGame
import io.cwmobile.data.Bookmark
import io.cwmobile.data.GameDate
import io.cwmobile.game.CountryInfo
import io.cwmobile.data.Politics
import io.cwmobile.gui.*
import io.cwmobile.i18n.Settings

/** Frontend entry point: the game-file driven screens when the .gui files exist, the code-built selection screen otherwise. */
fun createFrontend(app: CwMobileGame): Screen {
    val r = app.dataRoot
    val ok = r.dir != null && r.file("interface/frontendmainview.gui").isFile && r.file("interface/frontendgamesetupview.gui").isFile
    return if (ok) FrontendScreen(app) else SelectScreen(app)
}

/**
 * Main menu, scenario (bookmark) selection and country selection interpreted from interface/frontendmainview.gui and
 * interface/frontendgamesetupview.gui over a loading-screen background from gfx/loadingscreens.
 */
class FrontendScreen(private val app: CwMobileGame) : ScreenAdapter() {
    private enum class Page { MENU, BOOKMARK, COUNTRY }

    private val data = app.data!!
    private val loc = data.localisation
    private val assets = app.assets
    private val gui = GuiView(assets, app.formatter(), LocContext(data, null), app.kit.fontNormal)
    private val lib = GuiLibrary(app.dataRoot, app.formatter(), gui.ctx.locCtx)
    private val bg = SpriteBatch()
    private var page = Page.MENU
    private var current: GuiNode? = null
    private var bookmark: Bookmark? = data.bookmarks.firstOrNull { it.isDefault } ?: data.bookmarks.firstOrNull()
    private var selected: String? = bookmark?.defaultCountry
    private val bgIndex = (System.currentTimeMillis() / 1000 % 9).toInt() + 1
    private var countryWin: GuiNode? = null
    private val cards = HashMap<String, ButtonNode>()

    init {
        lib.loadFile("interface/frontendmainview.gui")
        lib.loadFile("interface/frontendgamesetupview.gui")
        // debug: cw.bookmark=<year> picks the scenario whose start year matches (e.g. 1939) before cw.country is applied
        System.getProperty("cw.bookmark")?.toIntOrNull()?.let { y -> data.bookmarks.firstOrNull { it.date?.year == y }?.let { bookmark = it; selected = it.defaultCountry } }
        System.getProperty("cw.country")?.takeIf { app.takeDebugOnce("frontend") }?.let { tag ->
            selected = tag
            if (System.getProperty("cw.screen") !in setOf("select", "menu", "bookmark", "country")) {
                Gdx.app.postRunnable { startNew() }
                return@let
            }
        }
        val dbgScreen = if (app.takeDebugOnce("frontendScreen")) System.getProperty("cw.screen") else null
        if (dbgScreen == "gallery") Gdx.app.postRunnable { app.screen = AssetGalleryScreen(app) }
        if (app.reopenSettings) { app.reopenSettings = false; Gdx.app.postRunnable { openSettings() } }
        else if (System.getProperty("cw.settings") != null && app.takeDebugOnce("settings")) Gdx.app.postRunnable { openSettings() }
        when (dbgScreen) {
            "bookmark" -> show(Page.BOOKMARK)
            "country", "select" -> show(Page.COUNTRY)
            else -> show(Page.MENU)
        }
    }

    private fun show(p: Page) {
        current?.let { gui.remove(it) }
        page = p
        current = when (p) {
            Page.MENU -> buildMenu()
            Page.BOOKMARK -> buildBookmarks()
            Page.COUNTRY -> buildCountries()
        }
        current?.let { gui.add(it) }
    }

    // ------------------------------------------------------------------ main menu

    private fun buildMenu(): GuiNode? {
        val w = lib.build("mainmenu_single_player") ?: return fallbackMenu()
        w.hideAll("sp_tutorial_button", "sp_back_button", "sp_continue_flag_left", "sp_continue_flag_left_overlay", "sp_continue_flag_right", "sp_continue_flag_right_overlay")
        val save = app.readSave()
        w.button("sp_continue_button")?.apply {
            enabled = save != null
            onClick = { continueSaved() }
            if (save != null) tooltipProvider = { data.countryName(save.tag) }
        }
        w.button("sp_new_button")?.onClick = { show(Page.BOOKMARK) }
        w.button("sp_load_button")?.apply { enabled = save != null; onClick = { openLoad() } }
        // engine buttons reuse the menu button sprite: Options (language, scale, autosave...) and the debug gallery
        val opt = ButtonNode("options_button").apply {
            sprite = "GFX_main_lobby_button"; font = "hoi_24header"; textMarkup = loc.display("OPTIONS", "Options")
            x = 16f; y = 138f; onClick = { openSettings() }
        }
        w.add(opt)
        val dbg = ButtonNode("gallery_button").apply {
            sprite = "GFX_main_lobby_button"; font = "hoi_18mbs"; textMarkup = "Asset gallery (debug)"
            x = 16f; y = 178f; onClick = { app.screen = AssetGalleryScreen(app) }
        }
        if (System.getProperty("cw.gallery") != null) w.add(dbg)
        w.hDim = Dim(if (System.getProperty("cw.gallery") != null) 250f else 210f, false)
        return w
    }

    /** The typewriter fonts are dark (they are used on paper in the event window); on these dark panels use a light tint. */
    private fun light(w: GuiNode, vararg names: String) {
        for (n in names) (w.find(n) as? TextNode)?.colorOverride = 0xE6DFC8FF.toInt()
    }

    private fun fallbackMenu(): GuiNode? = null

    // ------------------------------------------------------------------ scenario selection

    private fun buildBookmarks(): GuiNode? {
        val w = lib.build("gamesetup_scenario_window") ?: return null
        val grid = w.find("bookmarks_grid") as? GridNode
        val entries = ArrayList<Pair<Bookmark, GuiNode>>()
        fun refresh() {
            val b = bookmark
            w.setText("bookmark_title", b?.name?.let { loc.display(it) } ?: "")
            w.setText("bookmark_desc", b?.desc?.let { app.formatter()?.key(it, gui.ctx.locCtx) ?: loc.display(it) } ?: "")
            (w.find("bookmark_desc") as? TextNode)?.apply { maxW = 520f; fixedSize = true; wDim = Dim(520f, false) }
            for ((bk, e) in entries) e.alpha = if (bk === b) 1f else 0.65f
        }
        grid?.apply { slotW = 260f; slotH = 211f }
        for (b in data.bookmarks) {
            val e = lib.build("bookmark_entry") ?: continue
            e.icon("icon")?.apply { sprite = b.picture?.takeIf { gui.ctx.assets.db.sprite(it) != null } ?: sprite }
            val d = b.date
            e.setText("date", if (d != null) java.time.LocalDate.of(d.year, d.month, d.day).let { LocFormatter.formatDate(it) } else "")
            e.onClick = { bookmark = b; selected = b.defaultCountry ?: selected; refresh() }
            e.find("icon")?.let { it.alwaysTransparent = true }
            entries.add(b to e)
            grid?.add(e)
        }
        refresh()
        w.button("back_button")?.onClick = { show(Page.MENU) }
        w.button("select_button")?.onClick = { show(Page.COUNTRY) }
        return w
    }

    // ------------------------------------------------------------------ country selection

    private fun portrait(tag: String, date: GameDate, party: String?): String? {
        if (!assets.ready) return null
        val pic = try { Politics.leaderPortrait(data, tag, date, party) } catch (_: Throwable) { null }
        return pic?.takeIf { assets.db.sprite(it) != null }
    }

    private fun buildCountries(): GuiNode? {
        val w = lib.build("gamesetup_interesting_countries_window") ?: return null
        countryWin = w
        cards.clear()
        val b = bookmark
        val date = b?.date ?: GameDate.START_1936
        w.hideAll("filters", "more_countries", "minor_portrait_overlay")
        val majors = b?.countries?.filter { !it.minor && it.tag in data.countries && it.tag != "---" }?.distinctBy { it.tag } ?: emptyList()
        val minors = b?.countries?.filter { it.minor && it.tag in data.countries && it.tag != "---" }?.distinctBy { it.tag } ?: emptyList()
        val used = HashSet<String>().also { s -> majors.forEach { s.add(it.tag) }; minors.forEach { s.add(it.tag) } }
        val others = data.historyTags().filter { it in data.countries && it !in used }.sortedBy { data.countryName(it).lowercase() }

        fun cardOf(e: GuiNode, tag: String) {
            val btn = e.button("country")
            btn?.onClick = { select(tag) }
            btn?.let { cards[tag] = it }
            e.setText("country_name", data.countryName(tag))
        }

        (w.find("countries") ?: w).find("countries_grid")?.let { g ->
            for (m in majors) {
                val e = lib.build("country_entry") ?: continue
                cardOf(e, m.tag)
                e.icon("country_flag")?.apply { flagTag = m.tag; ideology = m.ideology }
                e.button("country_leader")?.apply {
                    val party = m.ideology
                    portrait(m.tag, date, party)?.let { sprite = it }
                    onClick = { select(m.tag) }
                }
                e.hideAll("new_content")
                g.add(e)
            }
        }
        w.find("countries_medium")?.find("countries_grid")?.let { g ->
            for (m in minors) {
                val e = lib.build("country_entry_medium") ?: continue
                cardOf(e, m.tag)
                e.icon("country_flag")?.apply { flagTag = m.tag; ideology = m.ideology }
                e.hideAll("new_content")
                e.button("country")?.tooltipProvider = { data.countryName(m.tag) }
                g.add(e)
            }
        }
        (w.find("countries_mini")?.find("countries_grid") as? GridNode)?.let { g ->
            g.scrollable = true
            for (t in others) {
                val e = lib.build("country_entry_mini") ?: continue
                cardOf(e, t)
                e.icon("country_flag")?.flagTag = t
                e.hideAll("new_content")
                e.button("country")?.tooltipProvider = { data.countryName(t) + " ($t)" }
                g.add(e)
            }
        }
        // The PC shows the minor countries in a medium row and the rest in the "more countries" drop-down. Both would sit on
        // top of each other here, so they share the space and a button toggles between them.
        val mediumWin = w.find("countries_medium")
        val miniWin = w.find("countries_mini")
        var showMini = minors.isEmpty()
        fun applyMini() { mediumWin?.visible = !showMini; miniWin?.visible = showMini }
        applyMini()
        if (minors.isNotEmpty()) {
            val tg = ButtonNode("more_toggle").apply {
                sprite = "GFX_button_148x34"; font = "hoi_18mbs"; x = 1050f; y = 322f; wDim = Dim(148f, false); hDim = Dim(34f, false)
                textMarkup = "All countries"
            }
            tg.onClick = { showMini = !showMini; tg.textMarkup = if (showMini) "Minor countries" else "All countries"; applyMini() }
            w.add(tg)
        }
        w.button("back_button")?.onClick = { show(Page.BOOKMARK) }
        w.button("select_button")?.onClick = { startNew() }
        select(selected ?: majors.firstOrNull()?.tag)
        return w
    }

    private fun select(tag: String?) {
        selected = tag
        val w = countryWin ?: return
        for ((t, btn) in cards) btn.frameOverride = if (t == tag) 1 else null
        if (tag == null || tag !in data.countries) return
        val date = bookmark?.date ?: GameDate.START_1936
        val info = CountryInfo.of(data, tag, date)
        val bc = bookmark?.countries?.firstOrNull { it.tag == tag }
        w.setText("nation_title", "§H" + info.name + "§!")
        w.setText("leader", info.leader ?: "-")
        val group = data.ideologies.firstOrNull { info.rulingParty != null && info.rulingParty in it.subtypes }?.id ?: info.rulingParty
        w.setText("ideology", group?.let { loc.display(it) } ?: "-")
        w.setText("government", info.rulingPartyName ?: "-")
        w.setText("elections", info.popularities.firstOrNull()?.let { "${loc.display(it.first)} ${it.second}%" } ?: "-")
        w.setText("party", info.rulingPartyName ?: "-")
        w.setText("history", bc?.historyKey?.let { app.formatter()?.key(it, gui.ctx.locCtx) } ?: "")
        (w.find("history") as? TextNode)?.apply { maxW = 380f; maxH = 200f; fixedSize = true; wDim = Dim(380f, false); hDim = Dim(200f, false) }
        w.icon("minor_country_leader")?.apply { portrait(tag, date, info.rulingParty)?.let { sprite = it } }
        // the first focuses of the country's tree (no prerequisites), in the box under the spirits
        (w.find("focus_grid") as? GridNode)?.let { g ->
            g.clearItems()
            val tree = try { data.focusTrees.forCountry(tag) } catch (_: Throwable) { null }
            val starters = tree?.focuses?.filter { f -> f.prerequisites.isEmpty() }?.sortedBy { tree.position(it).first }?.take(3) ?: emptyList()
            for (f in starters) {
                val e = lib.build("focus_entry") ?: continue
                e.icon("icon")?.apply {
                    val cand = listOfNotNull(f.icon, f.icon?.let { "GFX_$it" }).firstOrNull { gui.ctx.assets.db.sprite(it) != null }
                    sprite = cand ?: "GFX_goal_unknown"
                    tooltipProvider = { "�Y" + loc.display(f.id) + "�!" }
                }
                g.add(e)
            }
        }
        // national spirits as idea icons
        (w.find("ideas_grid") as? GridNode)?.let { g ->
            g.clearItems()
            val ideas = try { Politics.ideasOf(data, tag, date).mapNotNull { data.ideas[it] }.filter { it.category == "country" && !it.hidden } } catch (_: Throwable) { emptyList() }
            for (idea in ideas.take(3)) {
                val e = lib.build("spirit_idea_entry") ?: continue
                e.icon("icon")?.apply {
                    val cand = listOf("GFX_idea_${idea.picture}", "GFX_idea_${idea.id}").firstOrNull { gui.ctx.assets.db.sprite(it) != null }
                    sprite = cand ?: "GFX_idea_unknown"
                    tooltipProvider = { "§Y" + loc.display(idea.id) + "§!" }
                }
                g.add(e)
            }
        }
    }

    private fun startNew() {
        val tag = selected ?: return
        val b = bookmark
        Gdx.app.postRunnable { app.showGame(app.newSession(tag, b)) }
    }

    private fun continueSaved() {
        val sv = app.readSave() ?: return
        app.openSave(sv)
    }

    private var loadWin: SaveBrowser? = null

    /** Load button of the main menu: the save browser over the menu. */
    private fun openLoad() {
        val w = loadWin ?: SaveBrowser(app.kit, quitStage, { app.slots }, { data.countryName(it) }, { tag -> flagTex(tag) }, { "" }, { _, _ -> false }) { m ->
            val r = app.slots.load(m.id)
            val sv = r.save
            if (sv == null) r.error ?: "The save cannot be loaded." else app.openSave(sv)
        }.also { loadWin = it }
        w.show(SaveBrowser.Mode.LOAD)
    }

    private fun flagTex(tag: String): com.badlogic.gdx.graphics.Texture? {
        val a = app.assets
        val path = a.flags.path(tag, data.countryStart(tag)?.rulingParty, io.cwmobile.gfx.FlagSize.MEDIUM) ?: return null
        return a.textures.texOrNull(path)
    }

    // ------------------------------------------------------------------ screen plumbing

    // ---- page-back navigation: country select -> scenario -> main menu -> "quit?" dialog ----
    private var lastBackMs = 0L
    private var quitDialog: Table? = null
    private val quitStage by lazy { Stage(ScreenViewport()) }

    private fun modalUp() = quitDialog != null || settingsWin?.isOpen == true || loadWin?.isOpen == true

    private fun onBack() {
        val now = System.currentTimeMillis()
        if (now - lastBackMs < 300) return // the platform can deliver one Back press twice
        lastBackMs = now
        if (quitDialog != null) { closeQuit(); return }
        if (settingsWin?.isOpen == true) { settingsWin?.close(); return }
        if (loadWin?.isOpen == true) { loadWin?.close(); return }
        when (page) {
            Page.COUNTRY -> show(Page.BOOKMARK)
            Page.BOOKMARK -> show(Page.MENU)
            Page.MENU -> openQuit()
        }
    }

    private var settingsWin: SettingsWindow? = null

    private fun openSettings() {
        val w = settingsWin ?: SettingsWindow(app.kit, quitStage, SettingsWindow.Env(
            setLanguage = { l -> app.changeLanguage(l) { app.reopenSettings = true; app.screen = createFrontend(app) } },
            gameTextFolder = { data.language },
            installHasLanguage = { l -> app.dataRoot.file("localisation/${l.gameFolder}").isDirectory },
            onScaleChanged = { gui.resize(Gdx.graphics.width, Gdx.graphics.height) },
            showGuide = { Settings.hintsSeen = false; Settings.save() },
        )).also { settingsWin = it }
        w.open()
    }

    private fun closeQuit() { quitDialog?.remove(); quitDialog = null }

    private fun openQuit() {
        val kit = app.kit
        val s = kit.s
        val t = Table()
        t.background = kit.tint(kit.panel)
        t.pad(16f * s)
        t.add(kit.label("Quit Frontwright?", "title")).colspan(2).padBottom(12f * s).row()
        kit.cellMin(t.add(kit.button("Quit") { Gdx.app.exit() }), 150f).padRight(8f * s)
        kit.cellMin(t.add(kit.button("Cancel") { closeQuit() }), 150f)
        t.pack()
        t.setPosition((quitStage.width - t.width) / 2f, (quitStage.height - t.height) / 2f)
        quitStage.addActor(t)
        quitDialog = t
    }

    override fun show() {
        val keys = object : InputAdapter() {
            override fun keyDown(keycode: Int): Boolean {
                if (keycode != Input.Keys.BACK && keycode != Input.Keys.ESCAPE) return false
                Gdx.app.postRunnable { onBack() } // predictive back arrives on the UI thread; GL work needs the render thread
                return true
            }
        }
        // the quit dialog sits in front of the gui while it is open
        val dialogInput = object : InputAdapter() {
            override fun touchDown(x: Int, y: Int, p: Int, b: Int): Boolean { if (!modalUp()) return false; quitStage.touchDown(x, y, p, b); return true }
            override fun touchUp(x: Int, y: Int, p: Int, b: Int): Boolean { if (!modalUp()) return false; quitStage.touchUp(x, y, p, b); return true }
            override fun touchDragged(x: Int, y: Int, p: Int): Boolean { if (!modalUp()) return false; quitStage.touchDragged(x, y, p); return true }
            override fun scrolled(ax: Float, ay: Float): Boolean { if (!modalUp()) return false; quitStage.scrolled(ax, ay); return true }
        }
        Gdx.input.inputProcessor = InputMultiplexer(dialogInput, keys, gui)
        Gdx.input.setCatchKey(Input.Keys.BACK, true)
    }

    override fun resize(width: Int, height: Int) { gui.resize(width, height); quitStage.viewport.update(width, height, true); settingsWin?.fit(); loadWin?.fit() }

    override fun render(delta: Float) {
        Gdx.gl.glClearColor(0.04f, 0.05f, 0.07f, 1f)
        Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT)
        drawBackground()
        gui.render(delta)
        if (modalUp()) { quitStage.act(delta); quitStage.draw() }
    }

    /** Full-screen loading-screen art (cover fit), loaded lazily from gfx/loadingscreens. */
    private fun drawBackground() {
        if (!assets.ready) return
        val path = "gfx/loadingscreens/load_$bgIndex.dds"
        val tex = assets.textures.texOrNull(path) ?: return
        val sw = Gdx.graphics.width.toFloat()
        val sh = Gdx.graphics.height.toFloat()
        val tw = tex.width.toFloat()
        val th = tex.height.toFloat()
        val k = maxOf(sw / tw, sh / th)
        val w = tw * k
        val h = th * k
        bg.projectionMatrix.setToOrtho2D(0f, 0f, sw, sh)
        bg.begin()
        bg.setColor(0.75f, 0.75f, 0.75f, 1f)
        bg.draw(tex, (sw - w) / 2f, (sh - h) / 2f, w, h)
        bg.setColor(1f, 1f, 1f, 1f)
        bg.end()
    }

    override fun hide() {
        gui.dispose()
        bg.dispose()
        // the full-screen loading art is large and not needed in the game
        if (assets.ready) assets.textures.release("gfx/loadingscreens/")
        if (quitDialog != null) closeQuit()
    }
}
