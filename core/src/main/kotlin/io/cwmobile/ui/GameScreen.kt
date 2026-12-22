package io.cwmobile.ui

import io.cwmobile.Perf

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.InputAdapter
import com.badlogic.gdx.InputMultiplexer
import com.badlogic.gdx.ScreenAdapter
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.actions.Actions
import com.badlogic.gdx.scenes.scene2d.ui.Image
import com.badlogic.gdx.scenes.scene2d.ui.Label
import com.badlogic.gdx.scenes.scene2d.ui.ScrollPane
import com.badlogic.gdx.scenes.scene2d.ui.Table
import com.badlogic.gdx.scenes.scene2d.ui.TextButton
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener
import com.badlogic.gdx.scenes.scene2d.utils.ClickListener
import com.badlogic.gdx.utils.viewport.ScreenViewport
import io.cwmobile.CwMobileGame
import io.cwmobile.game.CountryInfo
import io.cwmobile.game.GameSession
import io.cwmobile.gui.GuiLibrary
import io.cwmobile.gui.GuiSettings
import io.cwmobile.gui.GuiView
import io.cwmobile.gui.LocContext
import io.cwmobile.gui.TopBar
import io.cwmobile.map.MapMode
import io.cwmobile.map.PickResult
import io.cwmobile.i18n.Settings
import java.util.Locale

/** Reusable date + political power + speed controls bound to a session. */
class ClockBar(private val kit: UiKit, private val session: GameSession) {
    val table = Table()
    private val dateLabel = kit.label("")
    private val ppLabel = kit.label("")
    private val speedButtons = ArrayList<TextButton>()

    init {
        table.touchable = Touchable.enabled
        table.add(dateLabel).minWidth(105f * kit.s).padRight(8f * kit.s)
        table.add(ppLabel).minWidth(80f * kit.s).padRight(8f * kit.s)
        for (i in 0..5) {
            val b = kit.button(if (i == 0) "||" else i.toString(), toggle = true) { setSpeed(i) }
            speedButtons.add(b)
            kit.cellMin(table.add(b), 44f).padRight(3f * kit.s)
        }
        update()
    }

    fun setSpeed(i: Int) {
        if (i > 0) session.resumeSpeed = i
        session.speed = i
        update()
    }

    fun togglePause() = setSpeed(if (session.speed == 0) session.resumeSpeed else 0)

    fun update() {
        dateLabel.setText(GameSession.formatDate(session.date))
        ppLabel.setText(String.format(Locale.US, "PP %.1f", session.politicalPower))
        speedButtons.forEachIndexed { i, b -> b.isChecked = (i == session.speed) }
    }
}

/** Main game screen: map + top bar (date, PP, speed) + side panel for state/country info. */
class GameScreen(private val app: CwMobileGame, private val session: GameSession) : ScreenAdapter() {
    private val kit = app.kit
    private val data = session.data
    private val model = app.model!!
    private val map = app.mapViewOrCreate()

    // parse the panel data off the GL thread so the first open of tech / decisions does not hitch
    init { Thread({ try { data.techs; data.decisions } catch (_: Throwable) {} }, "cw-prefetch").also { it.isDaemon = true }.start() }
    private val stageBatch = io.cwmobile.gfx.CachingBatch()
    private val stage = Stage(ScreenViewport(), stageBatch)
    private val stageLayer = io.cwmobile.gfx.LayerCache(stageBatch, "stage")
    private val clock = ClockBar(kit, session)
    private val ip = InfoPanel(kit)
    private val focusLabel = kit.label("", "small")
    private val toast = kit.label("")
    private val modeButtons = HashMap<MapMode, TextButton>()
    private var unitsBtnRef: TextButton? = null
    private val unitBar = Table()
    private val leftCol = Table()
    private val armyList = Table()
    private val armyStatus = kit.label("", "small")
    private var armyListOpen = false
    private var armyUiKey = ""
    private var armyStatusText = ""
    private var armyStatusAt = 0f
    private var unitPanel: io.cwmobile.gui.UnitPanel? = null
    /** Navy and Air panels and their debug script (null while the unit layer does not exist). */
    private var navAir: NavalAirUi? = null
    private var navAirDebug: NavalAirDebug? = null
    private val combatPanel: CombatPanel = CombatPanel(kit, data, { tag -> flagTexture(tag) }, { closeCombat() }, { path -> app.assets.textures.texOrNull(path) })
    private fun closeCombat() { combatPanel.close() }
    /** Calls to arms, faction invitations and pact proposals for the player. */
    private val offerDialog: OfferDialog = OfferDialog(kit, data, { tag -> flagTexture(tag) }) { o, accept -> answerOffer(o, accept) }
    /** Speed to go back to when the peace conference window or an offer closes (0 = it was paused already). */
    private var peaceSpeed = 0
    private var offerSpeed = 0
    private var peaceSeen = 0
    private val warLabel = kit.label("", "default").also {
        it.color.set(1f, 0.55f, 0.5f, 1f); it.touchable = Touchable.disabled
        // a dark plate so the red text reads over any map colour and the counters
        it.style = com.badlogic.gdx.scenes.scene2d.ui.Label.LabelStyle(it.style).also { st -> st.background = kit.tint(com.badlogic.gdx.graphics.Color(0f, 0f, 0f, 0.72f)) }
    }
    private var warLabelText = ""
    /** Declared before anything that can open a window during construction (the first-run guide pauses through it). */
    private val gate = PauseGate()
    private var debugWarDone = false
    private var debugBattleShown = false
    private class BottomCell(val cell: com.badlogic.gdx.scenes.scene2d.ui.Cell<*>, val button: TextButton, val minW: Float, val padRight: Float)
    private val bottomCells = ArrayList<BottomCell>()
    private var bottomBar: Table? = null
    private var bottomFitW = -1f

    /** Scale the bottom bar buttons (font, minimum width, padding) down when the screen is too narrow for them at full size. */
    private fun fitBottomBar() {
        val bar = bottomBar ?: return
        if (stage.width == bottomFitW) return
        bottomFitW = stage.width
        val s = kit.s
        val baseFont = kit.fontNormal.data.scaleX
        // width the buttons need at full size: explicit minimum widths, the text itself, plus the bar and button padding
        var need = 16f * s + 40f * s // bar padding and a little room for the focus text
        for (c in bottomCells) {
            c.button.label.setFontScale(baseFont)
            c.button.invalidateHierarchy()
            need += Math.max(c.minW * s, c.button.prefWidth) + c.padRight * s
        }
        val f = (stage.width / need).coerceIn(0.5f, 1f)
        Gdx.app.log("CwMobile", "bottom bar: need=${need.toInt()} have=${stage.width.toInt()} scale=$f")
        for (c in bottomCells) {
            c.button.label.setFontScale(baseFont * f)
            c.button.padLeft(10f * s * f); c.button.padRight(10f * s * f)
            c.cell.minWidth(c.minW * s * f).padRight(c.padRight * s * f)
            c.button.invalidateHierarchy()
        }
        bar.invalidateHierarchy()
    }

    private var panelKind = 0 // 0 none, 1 state, 2 country
    private var panelTag: String? = null
    private val infoCache = HashMap<String, CountryInfo>()

    // GUI interpreted from interface/topbar.gui; the code-built bar below is the fallback when it is unavailable
    private val gui = GuiView(
        app.assets, app.formatter(),
        LocContext(data, session.date).also { it.scopes["Root"] = session.playerTag; it.fx = session.fx }, kit.fontNormal,
    )
    init { gui.ctx.rulingProvider = { t -> session.fx.dip.ruling(t) } }
    private var topBar: TopBar? = null
    /** The alert icons under the top bar (null when interface/alerts.gui is missing). */
    private var alerts: AlertController? = null
    private var unassignedCursor = 0
    private val mapTips = io.cwmobile.gui.MapTips(data, model, session, { map.units?.economy }, { map.units?.world })
    private var logButton: TextButton? = null
    private var logUnreadShown = -1
    /** Debug extra cw.flow: runs once the unit world, the economy and the navy exist (so the ledger has numbers). */
    private var flowDebug: String? = null
    private var flowDebugWait = 0
    private var hostileCursor = 0
    private var guiLib: GuiLibrary? = null
    private var eventPopup: io.cwmobile.gui.EventPopup? = null
    /** Debug: answer live events by themselves and log their text (launch extra `autoevents`). */
    private val autoEvents = System.getProperty("cw.autoevents") != null
    private var lastAutoFocus = 0L
    /** Speed the clock had when a live event paused it; restored once the last event window is answered (the PC leaves it paused). */
    private var eventPausedSpeed = 0
    private var browser: Table? = null
    private var politicsView: io.cwmobile.gui.PoliticsView? = null
    private var stateView: io.cwmobile.gui.StateView? = null
    private var topCell: com.badlogic.gdx.scenes.scene2d.ui.Cell<Table>? = null
    private var topSpacer = -1f
    private var menuPanel: Table? = null
    private val settingsWin: SettingsWindow = SettingsWindow(kit, stage, SettingsWindow.Env(
        setLanguage = { l -> app.changeLanguage(l) { app.reopenSettings = true; app.showGame(session) } },
        gameTextFolder = { data.language },
        installHasLanguage = { l -> app.dataRoot.file("localisation/${l.gameFolder}").isDirectory },
        onScaleChanged = { gui.resize(Gdx.graphics.width, Gdx.graphics.height) },
        showGuide = { guideWin.open() },
    ))
    private val guideWin = GuideWindow(kit, stage)
    private fun modalInsets(): FloatArray {
        val top = if (topSpacer > 0f) topSpacer / (Gdx.graphics.height / stage.height) else 52f * kit.s
        val bottom = bottomBar?.height ?: 0f
        return floatArrayOf(top, bottom)
    }
    init { settingsWin.insets = { modalInsets() }; guideWin.insets = { modalInsets() } }
    /** Save browser, message log, ledger and game-end windows (the game-flow track). */
    private val flowUi: FlowUi = FlowUi(kit, stage, app, session, model, { map.units }, FlowUi.Env(
        flagTexture = { tag -> flagTexture(tag) },
        toast = { m -> toast(m) },
        insets = { modalInsets() },
        modalOpened = { gate.menuOpened(session.speed)?.let { clock.setSpeed(it) }; eventPopup?.hidden = true },
        modalClosed = { eventPopup?.hidden = false; gate.menuClosed(session.speed)?.let { clock.setSpeed(it) } },
        applyInPlace = { sv -> applySave(sv, "") },
        openPanel = { id -> openPanel(id) },
        toMenu = { toMenu() },
    ))
    private val autosave = io.cwmobile.game.AutosavePolicy()
    /** Any modal window of the stage is up: the interpreted gui and the map must not see touches then. */
    private fun modalUp(): Boolean = settingsWin.isOpen || guideWin.isOpen || menuPanel != null || flowUi.anyOpen
    private val pausedTitle = kit.label("PAUSED", "title")
    private val pausedHint = kit.label("  press play (space) to continue", "small")
    private var pausedText = ""
    /** Big "PAUSED" banner on the map while the clock is stopped. */
    private val pausedBanner = Table().also { t ->
        t.touchable = Touchable.disabled
        t.background = kit.tint(kit.panel)
        t.pad(6f * kit.s, 22f * kit.s, 6f * kit.s, 22f * kit.s)
        t.add(pausedTitle).row()
        t.add(pausedHint).left()
    }
    private val panels = LinkedHashMap<String, io.cwmobile.gui.GuiPanel>()
    private var openPanelId: String? = null

    init {
        val s = kit.s
        // only once per session: the screen is re-created after the focus tree, and that must not undo occupation and annexations
        if (model.appliedFor !== session) { model.applyDate(session.gameDate()); model.appliedFor = session }
        map.refresh()
        map.resize(Gdx.graphics.width, Gdx.graphics.height)
        map.onPick = { r -> showPick(r) }
        map.onLongPressMap = { x, y, r ->
            val tip = mapTips.tip(r)
            if (tip != null && !modalUp()) { val sc = gui.ctx.scale.coerceAtLeast(0.01f); gui.showTipAt(tip, x / sc - 20f, y / sc - 24f, 40f, 48f) }
        }
        map.units?.start(session.playerTag, session.scenarioGameDate(), force = app.rebuildUnitsOnce.also { app.rebuildUnitsOnce = false })
        map.units?.let { u ->
            if (!session.militaryAttached) { u.restoreState(session.pendingMilitary); session.militaryAttached = true }
            u.onMessage = { msg -> toast(msg) }
            u.onSelectionChanged = { syncUnitBar(); if (u.hasSelection) closePanel() }
            u.onBattleTap = { b -> u.sim?.let { combatPanel.show(b, it, stage.width, stage.height) } }
            u.dayProvider = { session.date.toEpochDay() }
            // the game clock counts whole days (the date has no hour): the navy layer's daily step follows the date change
            u.hourProvider = { 0 }
            // fog of war: the player, its faction, its overlord (and the overlord's faction) and every subject of those are seen everywhere
            u.friendlyProvider = {
                val fx = session.fx; val me = session.playerTag
                val out = HashSet<String>(); out.add(me); out.addAll(fx.factions.membersOf(me))
                fx.state(me).overlord?.let { o -> out.add(o); out.addAll(fx.factions.membersOf(o)) }
                val subjects = (fx.allStates().map { it.tag } + fx.factions.overlords.keys).filter { fx.state(it).overlord in out }
                out.addAll(subjects)
                out
            }
            u.ruling = { t -> session.fx.dip.ruling(t) }
            u.rulingStamp = { session.fx.dip.politicsVersion }
            session.onTime = { days -> u.advance(days) }
            session.onDayBegin = { u.economyDayBegin(session.gameDate()) }
            session.onDayStep = { budget -> u.economyDayStep(budget) }
            session.onDay = { if (map.mode == MapMode.SUPERIORITY) { val t0 = System.nanoTime(); map.refresh(); io.cwmobile.Perf.slow("air.shade", t0) } }
            session.militaryProvider = { u.saveState() }
        }
        map.units?.let { u ->
            val na = NavalAirUi(kit, data, u.navalAir, { map.units }, session.playerTag, { m -> toast(m) }, { mode -> map.setMode(mode); syncModes() })
            navAir = na
            na.onKindChanged = { navAirBtns() }
            na.openPanel = { id -> openPanel(id) }
            u.navalAir.onShadeChanged = { val t0 = System.nanoTime(); map.refresh(); io.cwmobile.Perf.slow("air.shade", t0) }
            na.maxHeight = { Math.max(120f * kit.s, stage.height - 56f * kit.s - bottomBarHeight() - 70f * kit.s) }
            u.navalAir.playerTag = session.playerTag
            u.navalAir.onMessage = { m -> toast(m) }
            System.getProperty("cw.navscript")?.let { sc ->
                navAirDebug = NavalAirDebug(sc, u, na, session, { n -> clock.setSpeed(n) }, { map }, { m -> toast(m) }, { save() }, { load() }) { syncModes() }
            }
        }
        System.getProperty("cw.units")?.let { u -> map.units?.filter = io.cwmobile.map.UnitLayer.Filter.values().firstOrNull { it.name.equals(u, true) } ?: map.units!!.filter }
        session.onEvent = { msg -> toast(msg) }
        // scripted world: effects, events and decisions reach the map, economy and war simulation through this host
        session.fx.host = io.cwmobile.fx.MapHost(model, { map.units?.economy }, { map.units?.sim }, { map.units?.land })
        session.fx.logger = { msg -> Gdx.app.log("CwMobile", msg) }
        session.fx.onNews = { msg -> toast(msg) }
        startFxPreload()

        val root = Table()
        root.setFillParent(true)

        // top bar
        val top = Table()
        top.touchable = Touchable.enabled
        top.background = kit.tint(kit.panel)
        top.pad(4f * s, 8f * s, 4f * s, 8f * s)
        kit.cellMin(top.add(kit.button("Menu") { toggleMenu() }), 56f).padRight(4f * s)
        kit.cellMin(top.add(kit.button("Save") { flowUi.openSave() }), 48f).padRight(4f * s)
        kit.cellMin(top.add(kit.button("Load") { flowUi.openLoad() }), 48f).padRight(8f * s)
        top.add(clock.table)
        top.add().expandX()
        topCell = root.add(top).growX()
        topCell!!.row()

        // body: map shows through; panel on the right, unit order buttons on the left while divisions are selected
        val body = Table()
        unitBar.touchable = Touchable.childrenOnly
        unitBar.isVisible = false
        armyList.touchable = Touchable.childrenOnly
        armyList.background = kit.tint(com.badlogic.gdx.graphics.Color(0f, 0f, 0f, 0.55f))
        armyList.pad(4f * s)
        armyList.isVisible = false
        armyStatus.touchable = Touchable.disabled
        armyStatus.style = com.badlogic.gdx.scenes.scene2d.ui.Label.LabelStyle(armyStatus.style).also { st -> st.background = kit.tint(com.badlogic.gdx.graphics.Color(0f, 0f, 0f, 0.65f)) }
        armyStatus.isVisible = false
        leftCol.touchable = Touchable.childrenOnly
        navAir?.let { leftCol.add(it.table).left().width(Math.min(560f * s, stage.width * 0.55f)).padBottom(4f * s).row() }
        leftCol.add(armyList).left().padBottom(4f * s).row()
        leftCol.add(armyStatus).left().padBottom(4f * s).row()
        leftCol.add(unitBar).left()
        body.add(leftCol).left().bottom().padLeft(8f * s).padBottom(8f * s)
        body.add().grow()
        ip.attach(body)
        root.add(body).grow().row()

        // bottom bar
        val bottom = Table()
        bottom.touchable = Touchable.enabled
        bottom.background = kit.tint(kit.panel)
        bottom.pad(4f * s, 8f * s, 4f * s, 8f * s)
        bottomBar = bottom
        for (m in MapMode.values()) {
            val b = kit.button(m.label, toggle = true) { map.setMode(m); syncModes() }
            modeButtons[m] = b
            bottomCells.add(BottomCell(kit.cellMin(bottom.add(b), 90f).padRight(6f * s), b, 90f, 6f))
        }
        val unitsBtn = kit.button(map.units?.filter?.label ?: "Units") { map.units?.let { u -> unitsBtnRef?.setText(kit.safe(u.cycleFilter().label)) } }
        unitsBtnRef = unitsBtn
        bottomCells.add(BottomCell(kit.cellMin(bottom.add(unitsBtn), 100f).padRight(6f * s), unitsBtn, 100f, 6f))
        navAir?.let { na ->
            val navyBtn = kit.button("Navy", toggle = true) { na.toggle(NavalAirUi.Kind.NAVY); navAirBtns() }
            val airBtn = kit.button("Air", toggle = true) { na.toggle(NavalAirUi.Kind.AIR); navAirBtns() }
            navyButton = navyBtn; airButton = airBtn
            bottomCells.add(BottomCell(kit.cellMin(bottom.add(navyBtn), 70f).padRight(6f * s), navyBtn, 70f, 6f))
            bottomCells.add(BottomCell(kit.cellMin(bottom.add(airBtn), 70f).padRight(6f * s), airBtn, 70f, 6f))
        }
        focusLabel.setEllipsis(true)
        bottom.add(focusLabel).growX().minWidth(0f).padLeft(8f * s).padRight(8f * s)
        val ledgerBtn = kit.button("Ledger") { flowUi.openLedger() }
        bottomCells.add(BottomCell(kit.cellMin(bottom.add(ledgerBtn), 70f).padRight(6f * s), ledgerBtn, 70f, 6f))
        val logBtn = kit.button("Log") { flowUi.openLog() }
        logButton = logBtn
        bottomCells.add(BottomCell(kit.cellMin(bottom.add(logBtn), 56f).padRight(6f * s), logBtn, 56f, 6f))
        val myBtn = kit.button("My country") { showCountry(session.playerTag) }
        bottomCells.add(BottomCell(kit.cellMin(bottom.add(myBtn), 110f).padRight(6f * s), myBtn, 110f, 6f))
        val focusBtn = kit.button("Focus tree") { openFocus() }
        bottomCells.add(BottomCell(kit.cellMin(bottom.add(focusBtn), 110f), focusBtn, 110f, 0f))
        root.add(bottom).growX()
        stage.addActor(root)
        tryGuiTopBar(top)

        toast.touchable = Touchable.disabled
        toast.color.a = 0f
        stage.addActor(combatPanel.table)
        stage.addActor(offerDialog.table)
        stage.addActor(warLabel)
        stage.addActor(toast)
        syncModes()
        applyDebugOptions()
        System.getProperty("cw.flow")?.let { c -> if (app.takeDebugOnce("flow")) flowDebug = c }
        if (app.reopenSettings) { app.reopenSettings = false; openSettings() }
        else if (!Settings.hintsSeen && !debugLaunch() && app.takeDebugOnce("guide")) openGuide()
        else if (System.getProperty("cw.settings") != null && app.takeDebugOnce("gsettings")) openSettings()
    }

    /** True when the app was started with debug extras (country, bookmark, war, scripts, speed): the first-run guide stays away then. */
    private fun debugLaunch(): Boolean = listOf("cw.country", "cw.bookmark", "cw.war", "cw.armyscript", "cw.ecoscript", "cw.fxscript", "cw.navscript", "cw.speed", "cw.moveto", "cw.panel").any { System.getProperty(it) != null }

    // ---------- GUI top bar ----------

    private fun tryGuiTopBar(top: Table) {
        try {
            val lib = GuiLibrary(app.dataRoot, app.formatter(), gui.ctx.locCtx)
            guiLib = lib
            try {
                stateView = io.cwmobile.gui.StateView(gui, lib, data, model, session, { closePanel() }, { showCountry(it) }).takeIf { it.available }?.also { sv -> sv.economy = { map.units?.economy } }
            } catch (t: Throwable) { Gdx.app.error("CwMobile", "State view failed", t) }
            try {
                eventPopup = io.cwmobile.gui.EventPopup(gui, lib, data, { session.playerTag }, { toast(it) }).takeIf { it.ok }?.also { ep -> ep.fx = session.fx; session.fx.pendingProvider = { ep.pendingLive() }; ep.onLiveShown = { if (session.speed > 0) eventPausedSpeed = session.speed; clock.setSpeed(0) }; ep.onIdle = { if (eventPausedSpeed > 0 && session.speed == 0) clock.setSpeed(eventPausedSpeed); eventPausedSpeed = 0 } }
            } catch (t: Throwable) { Gdx.app.error("CwMobile", "Event popup failed", t) }
            try {
                politicsView = io.cwmobile.gui.PoliticsView(gui, lib, data, session) { closePanel() }.takeIf { it.available }?.also { it.toast = { m -> toast(m) }; it.openPanel = { id -> closePanel(); openPanel(id) }; it.occupied = { map.units?.economy?.occupation?.occupiedBy(session.playerTag)?.size ?: 0 } }
            } catch (t: Throwable) { Gdx.app.error("CwMobile", "Politics view failed", t) }
            registerPanels(lib)
            try {
                map.units?.let { u -> unitPanel = io.cwmobile.gui.UnitPanel(gui, lib, u).takeIf { it.available } }
            } catch (t: Throwable) { Gdx.app.error("CwMobile", "Unit panel failed", t) }
            if (!lib.loadFile("interface/topbar.gui")) return
            val tb = TopBar(gui, lib, session, model, TopBar.Actions(
                menu = { if (openPanelId != null) closePanels(); toggleMenu() },
                country = { showCountry(session.playerTag) },
                focus = { openFocus() },
                openPanel = { openPanel(it) },
                onUnavailable = { toast("$it: not available yet") },
                help = { openGuide() },
            ), { map.units?.economy }, { map.units?.let { it.economy == null && it.world == null } ?: false }, { map.units?.land },
                { map.units?.navalAir?.world?.convoySummary(session.playerTag) },
                { alerts?.let { intArrayOf(it.decisionsAvailable, it.decisionsTimeout) } ?: IntArray(2) })
            if (!tb.available) return
            topBar = tb
            try {
                val ab = io.cwmobile.gui.AlertsBar(gui, lib, data)
                if (ab.available) alerts = AlertController(session, io.cwmobile.flow.AlertCollector(session, { map.units?.economy }, { map.units?.sim }), ab, { a, act -> runAlertAction(a, act) }, { (if (map.units?.economy != null) 1 else 0) + (if (map.units?.sim != null) 2 else 0) })
            } catch (t: Throwable) { Gdx.app.error("CwMobile", "Alert bar failed", t) }
            top.clearChildren()
            top.background = null
            top.touchable = Touchable.disabled
            topSpacer = 0f
        } catch (t: Throwable) {
            Gdx.app.error("CwMobile", "GUI top bar failed, using fallback bar", t)
            topBar = null
        }
    }

    private fun registerPanels(lib: GuiLibrary) {
        val env = io.cwmobile.gui.PanelEnv(gui, lib, data, session, model, { toast(it) }, { closePanels() }, { showCountry(it) }, { map.units?.sim }, { map.units?.economy }, { map.units?.land }, { id -> openPanel(id) }, { map.units?.navalAir?.world })
        panels.putAll(io.cwmobile.gui.FeaturePanels.create(env))
    }

    fun openPanel(id: String) {
        val p = panels[id] ?: return toast("$id: not available")
        if (openPanelId == id) { closePanels(); return }
        (p as? io.cwmobile.gui.DiplomacyPanel)?.target = null
        closePanels()
        closePanel()
        if (p.show()) { openPanelId = id; autoPauseOn(); topBar?.raise() } else toast("$id: interface file missing")
    }

    /** What a tap on an alert icon does (the rule that made the alert names the action). */
    private fun runAlertAction(a: io.cwmobile.flow.Alert, act: io.cwmobile.flow.AlertAction) {
        when (act) {
            is io.cwmobile.flow.AlertAction.OpenPanel -> if (act.panel == "politics") showCountry(session.playerTag) else openPanel(act.panel)
            io.cwmobile.flow.AlertAction.OpenFocus -> openFocus()
            io.cwmobile.flow.AlertAction.SelectDivision -> {
                val u = map.units ?: return
                val w = u.world ?: return
                val ids = alertCollectorIds()
                if (ids.isEmpty()) return toast("No unassigned divisions")
                unassignedCursor = (unassignedCursor + 1) % ids.size
                val d = w.divisions.firstOrNull { it.id == ids[unassignedCursor] } ?: return
                closePanels(); closePanel()
                u.selectProvince(d.province, d.owner)
                map.centerOnProvince(d.province, 0.5f)
            }
            io.cwmobile.flow.AlertAction.SelectHostile -> {
                val ps = alertHostile()
                if (ps.isEmpty()) return
                hostileCursor = (hostileCursor + 1) % ps.size
                closePanels(); closePanel()
                map.centerOnProvince(ps[hostileCursor], 0.5f)
            }
        }
    }

    /** One alert update; a failure (odd data in a decision or law script) switches the alerts off instead of ending the frame loop. */
    private fun alertsTick() {
        try { alerts?.tick() } catch (t: Throwable) { Gdx.app.error("CwMobile", "Alerts failed, switched off", t); alerts?.setVisible(false); alerts = null }
    }

    private fun alertCollectorIds(): List<Int> = alerts?.unassigned ?: emptyList()
    private fun alertHostile(): List<Int> = alerts?.hostile ?: emptyList()

    fun closePanels() {
        alerts?.invalidate()
        openPanelId?.let { panels[it]?.hide() }
        openPanelId = null
        autoPauseOff()
    }

    /** Resume speed while a panel (not the menu) holds the pause; 0 otherwise. */
    private val resumeSpeed get() = if (!gate.menuOpen && gate.panelOpen) gate.stash else 0

    private fun autoPauseOn() { gate.panelOpened(session.speed, GuiSettings.autoPause)?.let { clock.setSpeed(it) } }
    private fun autoPauseOff() { gate.panelClosed(session.speed)?.let { clock.setSpeed(it) } }

    private fun toggleMenu() {
        val m = menuPanel
        if (m != null) {
            m.remove(); menuPanel = null; eventPopup?.hidden = false
            gate.menuClosed(session.speed)?.let { clock.setSpeed(it) }
            return
        }
        gate.menuOpened(session.speed)?.let { clock.setSpeed(it) }
        eventPopup?.hidden = true
        val s = kit.s
        val t = Table()
        t.background = kit.tint(kit.panel)
        t.pad(12f * s)
        t.add(kit.label("Menu", "title")).colspan(2).padBottom(8f * s).row()
        var col = 0
        fun row(label: String, a: () -> Unit) {
            kit.cellMin(t.add(kit.button(label) { a() }).growX().padBottom(6f * s).padRight(if (col == 0) 6f * s else 0f), 170f)
            if (col == 1) t.row()
            col = 1 - col
        }
        row("Resume") { toggleMenu() }
        row("Save game") { toggleMenu(); flowUi.openSave() }
        row("Load game") { toggleMenu(); flowUi.openLoad() }
        row("Ledger") { toggleMenu(); flowUi.openLedger() }
        row("Message log" + (if (flowUi.unread > 0) " (${flowUi.unread})" else "")) { toggleMenu(); flowUi.openLog() }
        row("Quick save (F5)") { save(); toggleMenu() }
        row("Quick load (F9)") { toggleMenu(); load() }
        row("Focus tree") { toggleMenu(); openFocus() }
        row("Settings") { toggleMenu(); openSettings() }
        row("Quick guide") { toggleMenu(); openGuide() }
        row("Event browser") { toggleMenu(); openEventBrowser() }
        row("Start events") { toggleMenu(); fireStartEvents() }
        row("Exit to main menu") { toggleMenu(); toMenu() }
        if (col == 1) t.row()
        t.pack()
        t.setPosition((stage.width - t.width) / 2f, (stage.height - t.height) / 2f)
        stage.addActor(t)
        menuPanel = t
    }

    private fun openSettings() {
        if (settingsWin.isOpen) return
        gate.menuOpened(session.speed)?.let { clock.setSpeed(it) }
        eventPopup?.hidden = true
        settingsWin.onClosed = { eventPopup?.hidden = false; gate.menuClosed(session.speed)?.let { clock.setSpeed(it) } }
        settingsWin.open()
    }

    private fun openGuide() {
        if (guideWin.isOpen) return
        gate.menuOpened(session.speed)?.let { clock.setSpeed(it) }
        eventPopup?.hidden = true
        guideWin.onClosed = { Settings.hintsSeen = true; Settings.save(); eventPopup?.hidden = false; gate.menuClosed(session.speed)?.let { clock.setSpeed(it) } }
        guideWin.open()
    }

    // ---------- events ----------

    private fun fireStartEvents() {
        val ep = eventPopup ?: return toast("Event window not available")
        Thread({
            val ids = try { io.cwmobile.data.Events.startEvents(data.root, data, session.playerTag, session.gameDate()).filter { data.events[it]?.hidden != true } } catch (t: Throwable) { emptyList() }
            Gdx.app.postRunnable {
                if (ids.isEmpty()) toast("No start-date events for ${session.playerTag}") else { toast("${ids.size} start events"); ep.enqueue(ids) }
            }
        }, "cw-events").start()
    }

    private fun closeBrowser() {
        stage.unfocusAll()
        Gdx.input.setOnscreenKeyboardVisible(false)
        browser?.remove(); browser = null
    }

    private fun openEventBrowser() {
        val ep = eventPopup ?: return toast("Event window not available")
        browser?.remove()
        val s = kit.s
        val t = Table()
        t.background = kit.tint(kit.panel)
        t.pad(10f * s)
        val field = com.badlogic.gdx.scenes.scene2d.ui.TextField("", kit.skin)
        field.messageText = "event id or title (e.g. germany.4)"
        val list = Table()
        list.top().left()
        val sp = ScrollPane(list)
        val status = kit.label("Loading events...", "small")
        fun refill() {
            list.clearChildren()
            val q = field.text.trim().lowercase()
            val evs = try { data.events } catch (_: Throwable) { return }
            var n = 0
            for (e in evs.values) {
                if (e.hidden && q.isEmpty()) continue
                val title = e.title?.let { data.localisation.display(it, it) } ?: ""
                if (q.isNotEmpty() && !e.id.lowercase().contains(q) && !title.lowercase().contains(q)) continue
                list.add(kit.button(kit.safe(e.id + "  " + title.take(40))) { closeBrowser(); ep.open(e.id) }).growX().padBottom(4f * s).row()
                if (++n >= 40) break
            }
            status.setText("${evs.size} events, showing $n")
        }
        field.setTextFieldListener { _, c ->
            if (c.code == 10 || c.code == 13) { stage.unfocusAll(); Gdx.input.setOnscreenKeyboardVisible(false) }  // Enter on the keyboard = done: reveal the whole list
            refill()
        }
        t.add(kit.label("Event browser", "title")).left().padBottom(6f * s).row()
        t.add(field).growX().height(44f * s).padBottom(6f * s).row()
        t.add(status).left().row()
        t.add(sp).grow().padTop(6f * s).row()
        t.add(kit.button("Close") { closeBrowser() }).padTop(6f * s)
        t.setSize(stage.width * 0.6f, stage.height * 0.8f)
        t.setPosition((stage.width - t.width) / 2f, (stage.height - t.height) / 2f)
        stage.addActor(t)
        browser = t
        Thread({ try { data.events } catch (_: Throwable) {}; Gdx.app.postRunnable { refill() } }, "cw-events-load").start()
    }

    // ---------- navigation ----------

    /** Back / Esc: close the topmost thing; with nothing open show the in-game menu (leaving needs "Exit to main menu"). */
    private var lastBackMs = 0L

    private fun onBack() {
        // the platform can deliver one Back press twice (key down on two threads); act once
        val now = System.currentTimeMillis()
        if (now - lastBackMs < 300) return
        lastBackMs = now
        Gdx.app.log("CwMobile", "back: menu=${menuPanel != null} browser=${browser != null} event=${eventPopup?.isOpen} panel=$openPanelId kind=$panelKind")
        when {
            flowUi.anyOpen -> flowUi.closeTop()
            guideWin.isOpen -> guideWin.close()
            settingsWin.isOpen -> settingsWin.close()
            menuPanel != null -> toggleMenu()
            browser != null -> closeBrowser()
            eventPopup?.isOpen == true -> if (eventPopup?.isLive == true) toast("Choose an option first") else eventPopup?.close()
            openPanelId != null -> closePanels()
            map.units?.navalAir?.cmd.let { it != null && it != io.cwmobile.map.NavalAirLayer.Cmd.NONE } -> map.units?.navalAir?.let { it.cmd = io.cwmobile.map.NavalAirLayer.Cmd.NONE; it.bump() }
            navAir?.isOpen() == true -> { navAir?.close(); navAirBtns() }
            map.units?.hasSelection == true -> map.units?.let { u -> if (!u.cancelOrders()) u.clearSelection() }
            panelKind != 0 -> closePanel()
            else -> toggleMenu()
        }
    }

    private fun toMenu() {
        app.writeSave(session)
        session.speed = 0
        Gdx.app.postRunnable { app.screen = createFrontend(app) }
    }

    private fun openFocus() {
        Gdx.app.postRunnable { app.screen = FocusScreen(app, session) }
    }

    /** Quick save (F5, Menu): the "Quick save" slot. */
    private fun save() { flowUi.quickSave() }

    /** Quick load (F9, Menu): the "Quick save" slot, in place. */
    private fun load() { flowUi.quickLoad() }

    private fun applySave(sv: io.cwmobile.game.SaveData?, missing: String) {
        if (sv == null || sv.tag != session.playerTag) {
            toast(if (sv == null) missing else "Saved game is for another country (use the Load browser)")
            return
        }
        session.restore(sv)
        gate.dropStash() // a loaded game starts paused; closing the menu must not resume the old speed
        // restoring wiped the country states of the script world: load the ones the save did not carry again (else AI countries would stand still)
        eventPopup?.clearAll()
        session.fxPreloadStarted.set(false)
        startFxPreload()
        map.units?.restoreState(session.pendingMilitary)
        model.applyDate(session.gameDate())
        map.refresh()
        clock.update()
        alerts?.invalidate()
        autosave.reset(session.date.toEpochDay())
        toast(io.cwmobile.i18n.Tr.fmt("Game loaded - paused (press play, speed {} saved)", session.resumeSpeed))
    }

    /** Called every frame: write the autosave when the interval of the settings has passed in game time. */
    private fun checkAutosave() {
        if (!autosave.due(Settings.autosave, session.date.toEpochDay())) return
        if (app.writeAutosave(session)) toast("Autosaved") else toast("Autosave failed")
    }

    private fun toast(msg: String) {
        Gdx.app.postRunnable {
            flowUi.log(msg)
            toast.setText(kit.safe(msg))
            toast.pack()
            toast.setPosition((stage.width - toast.width) / 2f, stage.height - 120f * kit.s)
            toast.clearActions()
            toast.color.a = 1f
            toast.addAction(Actions.sequence(Actions.delay(2.5f), Actions.fadeOut(0.6f)))
            toast.toFront()
        }
    }

    /** Rebuild the unit bar and the army list when the selection, the armies or their plans changed (called from the selection callback and every frame). */
    private fun syncUnitBar() { armyUiKey = ""; syncArmyUi(0f) }

    private fun armySupplyPct(a: io.cwmobile.military.Army, u: io.cwmobile.map.UnitLayer): Int {
        val w = u.world ?: return 100
        val ds = a.divisions.mapNotNull { id -> u.orderManager?.division(id) }.filter { !it.removed }
        if (ds.isEmpty()) return 100
        return Math.round(ds.sumOf { it.supplyLevel } / ds.size * 100.0).toInt()
    }

    /** Name of the commander leading [a] (the officers window assigns him), or null. */
    private fun leaderName(a: io.cwmobile.military.Army, u: io.cwmobile.map.UnitLayer): String? {
        val id = a.leader ?: return null
        val c = u.land?.country(a.owner)?.commanders?.get(id) ?: return null
        return data.localisation.display(c.def.nameKey, c.def.nameKey.substringAfter('_').replace('_', ' '))
    }

    private fun syncArmyUi(delta: Float) {
        val u = map.units
        val sm = u?.sim
        if (u == null || sm == null) { unitBar.isVisible = false; return }
        val armies = u.playerArmies()
        val sel = u.selectedArmy()
        val key = buildString {
            append(navAir?.canInvade(u) == true).append('|')
            append(u.selectedArmyId).append('|').append(u.hasSelection).append('|').append(armyListOpen).append('|').append(sm.armies.book.version).append('|').append(sm.wars.enemiesOf(session.playerTag).size)
            for (a in armies) append('|').append(a.id).append(a.mode.ordinal).append(a.enemy ?: "-").append(a.divisions.size).append(a.objective).append(a.leader ?: "").append(sm.armies.book.groupOf(a.id)?.id ?: 0)
            for (g in u.playerGroups()) append('|').append('G').append(g.id).append(g.armies.size).append(g.leader ?: "")
        }
        val s = kit.s
        if (key != armyUiKey) {
            armyUiKey = key
            unitBar.clearChildren()
            unitBar.isVisible = true
            fun btn(label: String, checked: Boolean = false, toggle: Boolean = false, act: () -> Unit) {
                val b = kit.button(label, toggle = toggle || checked) { act() }
                if (toggle || checked) b.isChecked = checked
                unitBar.add(b).padRight(6f * s)
            }
            btn("Armies (${armies.size})", armyListOpen, true) { armyListOpen = !armyListOpen }
            if (sel != null) {
                btn("Defend", sel.mode == io.cwmobile.military.ArmyMode.DEFEND, true) { u.armyPlan(io.cwmobile.military.ArmyMode.DEFEND) }
                btn("Offensive", sel.mode == io.cwmobile.military.ArmyMode.ATTACK, true) { u.armyPlan(io.cwmobile.military.ArmyMode.ATTACK) }
                btn("Hold", sel.mode == io.cwmobile.military.ArmyMode.IDLE, true) { u.armyPlan(io.cwmobile.military.ArmyMode.IDLE) }
                btn("Vs: " + (sel.enemy?.let { data.countryName(it) } ?: "all")) { u.armyCycleEnemy() }
                btn(if (sm.armies.book.groupOf(sel.id) != null) "Leave group" else "Army group") { u.armyGroupToggle() }
                btn("Commander") { openPanel("officers") }
                btn("Disband") { u.disbandArmy() }
                btn("Deselect") { u.clearSelection() }
            } else if (u.hasSelection) {
                btn("Create army") { u.createArmy() }
                btn("Cancel order") { u.cancelOrders() }
                btn("Select stack") { u.selectWholeStack() }
                if (navAir?.canInvade(u) == true) btn("Invade by sea") { navAir?.startInvasion(u) }
                btn("Deselect") { u.clearSelection() }
            }
            armyList.clearChildren()
            armyList.isVisible = armyListOpen
            if (armyListOpen) {
                if (armies.isEmpty()) armyList.add(kit.label("No armies: select divisions, then Create army", "small")).left().row()
                for (a in armies.take(8)) {
                    val txt = "${a.name}   ${a.divisions.size} div   ${a.mode.label}" + (a.enemy?.let { " vs ${data.countryName(it)}" } ?: if (a.mode != io.cwmobile.military.ArmyMode.IDLE) " vs all" else "") + "   supply ${armySupplyPct(a, u)}%" + (leaderName(a, u)?.let { "   $it" } ?: "") + (sm.armies.book.groupOf(a.id)?.let { "   [${it.name}]" } ?: "")
                    val b = kit.button(kit.safe(txt), toggle = true) { u.selectArmy(a.id) }
                    b.isChecked = a.id == u.selectedArmyId
                    armyList.add(b).left().growX().padBottom(3f * s).row()
                }
            }
            if (armyListOpen) for (g in u.playerGroups().take(4)) {
                val fm = g.leader?.let { id -> u.land?.country(g.owner)?.commanders?.get(id) }?.let { c -> data.localisation.display(c.def.nameKey, c.def.nameKey.substringAfter('_').replace('_', ' ')) }
                armyList.add(kit.label(kit.safe("${g.name}: ${g.armies.size} armies, field marshal ${fm ?: "none"}"), "small")).left().padBottom(2f * s).row()
            }
            armyList.pack()
        }
        // status line of the selected army, refreshed twice a second
        armyStatusAt -= delta
        if (armyStatusAt <= 0f || key != armyUiKey) {
            armyStatusAt = 0.5f
            val t = if (sel == null) "" else "${sel.name}: ${sel.mode.label.lowercase()}" + (if (sel.status.isNotEmpty()) " - ${sel.status}" else "") + "   supply ${armySupplyPct(sel, u)}%" + (leaderName(sel, u)?.let { "   $it" } ?: "") + (if (sel.mode == io.cwmobile.military.ArmyMode.ATTACK && sel.objective > 0) "   objective ${u.provinceName(sel.objective)}" else "")
            if (t != armyStatusText) { armyStatusText = t; armyStatus.setText(kit.safe("  $t  ")); armyStatus.pack() }
            armyStatus.isVisible = t.isNotEmpty()
        }
    }

    private fun syncModes() {
        for ((m, b) in modeButtons) b.isChecked = (m == map.mode)
        map.units?.navalAir?.airSeaMode = map.mode == MapMode.SUPERIORITY
    }

    /** Height of the bottom bar plus a margin (the navy panel must stay above it). */
    private fun bottomBarHeight(): Float = (bottomBar?.height ?: 0f) + 8f * kit.s

    private var navyButton: TextButton? = null
    private var airButton: TextButton? = null
    private fun navAirBtns() {
        val k = navAir?.kind
        navyButton?.isChecked = k == NavalAirUi.Kind.NAVY
        airButton?.isChecked = k == NavalAirUi.Kind.AIR
    }

    // ---------- panels ----------

    fun closePanel() {
        panelKind = 0
        ip.close()
        stateView?.hide()
        politicsView?.hide()
        politicsView?.hide()
        map.selectedProvince = 0
    }

    private fun showPick(r: PickResult) {
        // the deployment panel takes the tapped province as the place new divisions appear
        if (openPanelId == "deployment") {
            val dp = panels["deployment"] as? io.cwmobile.gui.DeploymentPanel
            if (dp != null && r.provinceId != 0) {
                if (model.controller(r.provinceId) == session.playerTag && r.province?.isLand == true) { dp.target = r.provinceId; map.selectedProvince = r.provinceId; toast("New divisions deploy in province ${r.provinceId}") } else toast("Choose a land province you control")
                return
            }
        }
        // the construction panel takes the tapped state as its location
        if (openPanelId == "construction") {
            val cp = panels["construction"] as? io.cwmobile.gui.ConstructionPanel
            if (cp != null && r.stateId != 0) {
                if (r.owner == session.playerTag) { cp.target = r.stateId; map.selectedProvince = r.provinceId } else toast("Choose one of your own states")
                return
            }
        }
        // a tap on the sea or on nothing dismisses the side panel (it must not stay over the map)
        if (r.provinceId == 0 || r.stateId == 0) { if (panelKind != 0) closePanel(); return }
        showState(r)
    }

    fun showState(r: PickResult) {
        val loc = data.localisation
        panelKind = 1
        val st0 = data.states[r.stateId]
        val sv = stateView
        if (sv != null && st0 != null) {
            ip.close()
            politicsView?.hide()
            sv.show(st0, r.province)
            return
        }
        stateView?.hide()
        ip.begin(stage.width)
        val st = data.states[r.stateId]
        if (st == null) {
            ip.header("Province ${r.provinceId}", null) { closePanel() }
            ip.row("Type", r.province?.type ?: "?")
            ip.row("Terrain", loc.display(r.province?.terrain ?: "", r.province?.terrain ?: "?"))
            return
        }
        val snap = st.at(session.gameDate())
        val owner = model.stateOwner[st.id] ?: snap.owner
        val title = loc.display(st.name ?: "STATE_${st.id}", "State ${st.id}")
        ip.header(title, model.countryColor(owner)?.packed) { closePanel() }
        ip.row("Owner", owner?.let { data.countryName(it) + " ($it)" } ?: "None")
        if (snap.controller != null && snap.controller != owner) ip.row("Controller", data.countryName(snap.controller) + " (${snap.controller})")
        if (owner != null) ip.button("Open " + data.countryName(owner)) { showCountry(owner) }
        ip.row("Cores", if (snap.cores.isEmpty()) "None" else snap.cores.joinToString(", ") { data.countryName(it) })
        ip.row("Manpower", String.format(Locale.US, "%,d", st.manpower))
        ip.row("Category", st.category?.let { loc.display(it, it) } ?: "-")
        ip.row("Provinces", st.provinces.size.toString())
        ip.row("Buildings", if (snap.buildings.isEmpty()) "None" else snap.buildings.entries.joinToString("\n") { "${loc.display(it.key, it.key)}: ${it.value}" })
        if (snap.victoryPoints.isNotEmpty()) {
            ip.row("Victory points", snap.victoryPoints.entries.joinToString("\n") { "${loc.display("VICTORY_POINTS_${it.key}", "Province ${it.key}")}: ${it.value}" })
        }
        if (st.resources.isNotEmpty()) {
            ip.row("Resources", st.resources.entries.joinToString(", ") { "${loc.display(it.key, it.key)} ${it.value.toInt()}" })
        }
        ip.row("State ID", st.id.toString())
        ip.row("Province", "${r.provinceId} (${loc.display(r.province?.terrain ?: "", r.province?.terrain ?: "?")})")
    }

    fun showCountry(tag: String) {
        val dp = panels["diplomacy"] as? io.cwmobile.gui.DiplomacyPanel
        if (dp != null && tag != session.playerTag) {
            closePanels(); closePanel(); panelKind = 2; panelTag = tag
            if (dp.showFor(tag)) { openPanelId = "diplomacy"; autoPauseOn(); return }
        }
        val pv = politicsView
        if (pv != null) {
            ip.close(); stateView?.hide(); panelKind = 2; panelTag = tag
            pv.show(tag)
            return
        }
        val info = infoCache.getOrPut(tag) { CountryInfo.of(data, tag, session.gameDate()) }
        panelKind = 2
        panelTag = tag
        ip.begin(stage.width)
        ip.header(info.name, data.countries[tag]?.color?.packed) { closePanel() }
        ip.row("Tag", tag + if (tag == session.playerTag) "  (you)" else "")
        ip.row("Ruling party", info.rulingPartyName ?: "unknown")
        ip.row("Leader", info.leader ?: "unknown")
        info.stability?.let { ip.row("Stability", "${(it * 100).toInt()}%") }
        info.warSupport?.let { ip.row("War support", "${(it * 100).toInt()}%") }
        info.capitalState?.let { ip.row("Capital", data.localisation.display(data.states[it]?.name ?: "STATE_$it", "State $it")) }
        if (tag == session.playerTag) {
            ip.row("Political power", String.format(Locale.US, "%.1f (%+.2f/day)", session.politicalPower, session.fx.ppGain(session.playerTag)))
            ip.row("Focuses done", session.completed.size.toString())
        }
        ip.text("Ideology popularity", "small")
        ip.add(PopularityBars.build(kit, data, info, ip.contentW))
    }

    // ---------- loop ----------

    override fun show() {
        val keys = object : InputAdapter() {
            override fun keyDown(keycode: Int): Boolean {
                when (keycode) {
                    Input.Keys.SPACE -> clock.togglePause()
                    in Input.Keys.NUM_1..Input.Keys.NUM_5 -> clock.setSpeed(keycode - Input.Keys.NUM_1 + 1)
                    Input.Keys.F -> openFocus()
                    Input.Keys.F5 -> save()
                    Input.Keys.F9 -> load()
                    Input.Keys.ESCAPE, Input.Keys.BACK -> Gdx.app.postRunnable { onBack() }  // Android 13+ predictive back calls this on the UI thread; GL work needs the render thread
                    else -> return false
                }
                return true
            }
        }
        Gdx.input.setCatchKey(Input.Keys.BACK, true)
        gui.textFocus = { stage.keyboardFocus is com.badlogic.gdx.scenes.scene2d.ui.TextField }
        // while a window of the stage is up (menu, settings, guide) it gets every touch: the gui and the map behind must not react
        val modal = object : InputAdapter() {
            override fun touchDown(x: Int, y: Int, p: Int, b: Int): Boolean { if (!modalUp()) return false; stage.touchDown(x, y, p, b); return true }
            override fun touchUp(x: Int, y: Int, p: Int, b: Int): Boolean { if (!modalUp()) return false; stage.touchUp(x, y, p, b); return true }
            override fun touchDragged(x: Int, y: Int, p: Int): Boolean { if (!modalUp()) return false; stage.touchDragged(x, y, p); return true }
            override fun scrolled(ax: Float, ay: Float): Boolean { if (!modalUp()) return false; stage.scrolled(ax, ay); return true }
        }
        Gdx.input.inputProcessor = InputMultiplexer(modal, gui, stage, keys, map.inputProcessor())
    }

    override fun resize(width: Int, height: Int) {
        stage.viewport.update(width, height, true)
        settingsWin.fit(); guideWin.fit(); flowUi.fit()
        bottomFitW = -1f
        gui.resize(width, height)
        map.resize(width, height)
        ip.resize(width.toFloat())
    }

    override fun render(delta: Float) {
        // a window that says it pauses the game must hold the clock even when something (a debug extra, a stale tap) set a speed after it opened
        if ((guideWin.isOpen || settingsWin.isOpen) && session.speed > 0) gate.menuOpened(session.speed)?.let { clock.setSpeed(it) }
        Perf.begin(Perf.SESSION); session.update(delta); Perf.end(Perf.SESSION)
        session.playSeconds += Math.min(delta, 0.5f)
        checkAutosave()
        clock.update()
        updateFocusLabel()
        updateWar(delta)
        syncArmyUi(delta)
        navAir?.update(delta)
        navAirDebug?.step(delta)
        stepDebugArmy(delta)
        updateFx()
        if (!debugEcoDone) applyDebugEconomy()
        fitBottomBar()
        unitPanel?.tick(delta)
        Gdx.gl.glClearColor(0.05f, 0.07f, 0.1f, 1f)
        Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT)
        // the research screen covers the whole map; do not pay for drawing it underneath
        if (openPanelId != "tech") { Perf.begin(Perf.MAP); map.render(); Perf.end(Perf.MAP) }
        Perf.begin(Perf.ALERTS); flowDebug?.let { c -> val u = map.units; if (u?.economy != null && u.sim != null && u.navalAir.world != null && ++flowDebugWait > 200) { flowDebug = null; flowUi.debug(c) } }
        logButton?.let { b -> val n = flowUi.unread; if (n != logUnreadShown) { logUnreadShown = n; b.setText(kit.safe(if (n > 0) "Log ($n)" else "Log")) } }
        alerts?.setVisible(!modalUp() && openPanelId == null); if (map.units?.restoring != true) alertsTick(); flowUi.tick(); Perf.end(Perf.ALERTS)
        Perf.begin(Perf.TOPBAR); topBar?.update(); Perf.end(Perf.TOPBAR)
        Perf.begin(Perf.PANEL_TICK); openPanelId?.let { panels[it]?.tick(delta) }; Perf.end(Perf.PANEL_TICK)
        stage.act(delta)
        val bar = topBar
        if (bar != null) {
            val h = gui.bottomPx("background")
            if (h > 0f && Math.abs(h - topSpacer) > 0.5f) {
                topSpacer = h
                topCell?.height(h / (Gdx.graphics.height / stage.height))
                (stage.root.children.first() as? com.badlogic.gdx.scenes.scene2d.ui.Table)?.invalidateHierarchy()
            }
        }
        // no PAUSED banner: the PC shows a stopped clock only in the clock widget (user request)
        pausedBanner.isVisible = false
        Perf.begin(Perf.STAGE); stageLayer.render { stage.draw() }; Perf.end(Perf.STAGE)
        gui.render(delta)
    }

    /** Flag texture for the combat panel (null until it has loaded). */
    private fun flagTexture(tag: String): com.badlogic.gdx.graphics.Texture? {
        val a = app.assets
        val ideo = session.fx.dip.ruling(tag) ?: data.countryStart(tag)?.rulingParty
        val path = a.flags.path(tag, ideo, io.cwmobile.gfx.FlagSize.MEDIUM) ?: return null
        return a.textures.texOrNull(path)
    }

    /** The first [max] names, then "+N" (an AT WAR line with a dozen enemies would run off a phone screen). */
    private fun shortList(names: List<String>, max: Int): String =
        if (names.size <= max) names.joinToString(", ") else names.take(max).joinToString(", ") + " +" + (names.size - max)

    /** "At war" line under the top bar, the combat panel refresh, and the debug war extras. */
    private fun updateWar(delta: Float) {
        val sim = map.units?.sim
        combatPanel.tick(delta, sim, stage.width, stage.height)
        var text = ""
        if (sim != null) {
            val enemies = sim.wars.enemiesOf(session.playerTag)
            if (enemies.isNotEmpty()) text = "AT WAR with " + shortList(enemies.map { data.countryName(it) }, 3) + (if (sim.battles.isNotEmpty()) "   Battles: ${sim.battles.size}" else "") + (if (sim.peaceOffers.isNotEmpty()) "   Peace offer: " + shortList(sim.peaceOffers.keys.map { data.countryName(it) }, 2) else "")
            // the unit layer sets its sim a moment before its world: the debug orders need both
            if (!debugWarDone && map.units?.world != null && map.units?.restoring != true) applyDebugWar(sim)
            // debug: -Dcw.openbattle=1 pauses and opens the battle window as soon as a battle exists
            if (!debugBattleShown && System.getProperty("cw.openbattle") != null && sim.battles.isNotEmpty() && sim.battles.values.first().hours >= 12) {
                debugBattleShown = true
                clock.setSpeed(0)
                combatPanel.show(sim.battles.values.first(), sim, stage.width, stage.height)
            }
        }
        if (text != warLabelText) {
            warLabelText = text
            warLabel.setText(kit.safe("  $text  "))
            warLabel.pack()
        }
        warLabel.isVisible = text.isNotEmpty()
        val topPx = if (topSpacer > 0f) topSpacer / (Gdx.graphics.height / stage.height) else 52f * kit.s
        var wx = (stage.width - warLabel.width) / 2f
        // the Navy / Air panel (left column, up to its width) must not cover the war line: the line moves to the right of an open panel
        navAir?.let { na -> if (na.isOpen()) wx = Math.max(wx, 8f * kit.s + na.table.width + 8f * kit.s) }
        if (wx + warLabel.width > stage.width) wx = Math.max(0f, stage.width - warLabel.width)
        warLabel.setPosition(wx, stage.height - topPx - warLabel.height - 4f * kit.s)
    }

    private var debugArmy: String? = null
    private var debugArmyStep = 0
    private var debugArmyRetries = 0
    private var debugArmyAt = 0f

    /**
     * Debug extra `--es armyscript "create:GER:30+front:POL+offensive+defend+hold+select:1+supplymode"` (separated by `+`), run one command per
     * second after the war extra. `create:TAG:N` makes an army of the N own divisions nearest the capital of the first enemy, `front:TAG|all` sets
     * the enemy, `offensive[:PROV]`, `defend`, `hold`, `list` opens the army list, `supplymode` switches the map to Supply.
     */
    private fun stepDebugArmy(delta: Float) {
        val script = debugArmy ?: return
        if (!debugWarDone) return
        val u = map.units ?: return
        if (u.restoring) return
        val sm = u.sim ?: return
        debugArmyAt -= delta
        if (debugArmyAt > 0f) return
        val cmds = script.split('+')
        if (debugArmyStep >= cmds.size) { debugArmy = null; return }
        debugArmyAt = 1.0f
        val p = cmds[debugArmyStep++].trim().split(':')
        val msg = when (p[0]) {
            "create" -> {
                val enemy = p.getOrNull(1) ?: sm.wars.enemiesOf(session.playerTag).firstOrNull() ?: ""
                val n = p.getOrNull(2)?.toIntOrNull() ?: 20
                val cp = model.capitalProvince(enemy) ?: 0
                val g = u.world?.graph
                val c = g?.centre(cp)
                val mine = u.world?.divisionsOf(session.playerTag)?.filter { !sm.armies.book.armies.values.any { a -> it.id in a.divisions } }
                    ?.sortedBy { d -> val q = g!!.centre(d.province); Math.hypot((q.x - c!!.x).toDouble(), (q.y - c.y).toDouble()) }?.take(n) ?: emptyList()
                u.select(mine.map { d -> u.world!!.divisions.indexOf(d) }.toIntArray())
                val made = if (mine.isEmpty()) null else u.createArmy()
                // the world or the war may not be ready yet on a slow device: try the same command again a second later
                if (made == null && debugArmyRetries++ < 60) { debugArmyStep--; "army: not ready, retry $debugArmyRetries" }
                else "army: " + (made?.let { "${it.name} ${it.divisions.size} divisions" } ?: "failed")
            }
            "front" -> { val a = u.selectedArmy(); if (a == null) "no army" else { a.enemy = p.getOrNull(1)?.takeIf { it != "all" }; u.armyPlan(io.cwmobile.military.ArmyMode.DEFEND); "front vs ${a.enemy ?: "all"}" } }
            "offensive" -> { u.armyPlan(io.cwmobile.military.ArmyMode.ATTACK, p.getOrNull(1)?.toIntOrNull() ?: -1); "offensive" }
            "objective" -> { val t = p.getOrNull(1) ?: ""; val cp = model.capitalProvince(t) ?: 0; u.armyPlan(io.cwmobile.military.ArmyMode.ATTACK, cp); "offensive towards capital of $t (province $cp)" }
            "defend" -> { u.armyPlan(io.cwmobile.military.ArmyMode.DEFEND); "defend" }
            "hold" -> { u.armyPlan(io.cwmobile.military.ArmyMode.IDLE); "hold" }
            "select" -> { u.selectArmy(p.getOrNull(1)?.toIntOrNull() ?: 1); "select" }
            "deselect" -> { u.clearSelection(); "deselect" }
            "list" -> { armyListOpen = true; armyUiKey = ""; "list" }
            "supplymode" -> { map.setMode(MapMode.SUPPLY); syncModes(); "supply mode" }
            "speed" -> { clock.setSpeed(p.getOrNull(1)?.toIntOrNull() ?: 1); "speed" }
            "save" -> { save(); "save" }
            "load" -> { load(); "load" }
            // QA helpers: mark the first N own divisions out of supply (until the next daily supply step), and show a toast with accents
            "oos" -> { val n = p.getOrNull(1)?.toIntOrNull() ?: 5; val l = u.world?.divisionsOf(session.playerTag)?.take(n) ?: emptyList(); l.forEach { d -> d.oosHours = 120.0; d.supplyLevel = 0.0 }; "oos on ${l.size} divisions" }
            "toast" -> { toast(p.drop(1).joinToString(":").replace('_', ' ')); "toast" }
            // land systems (desktop QA): unit:TEMPLATE selects the first own division whose template name contains the text, xp:N, exp:FRACTION (selected divisions),
            // commander:CHARACTER_ID (leads the selected army), doctrine:TRACK:SUB, grand:ID, panel:ID, level:N (a division's experience level)
            "unit" -> { val w = u.world; val d = w?.divisionsOf(session.playerTag)?.firstOrNull { it.template.name.contains(p.getOrNull(1) ?: "", true) }; if (d == null) "no such division" else { u.select(intArrayOf(w.divisions.indexOf(d))); "selected ${d.name}" } }
            "xp" -> { u.land?.addXp(session.playerTag, p.getOrNull(1)?.toDoubleOrNull() ?: 0.0); "army xp ${u.land?.country(session.playerTag)?.xp}" }
            "exp" -> { for (d in u.selectedDivisions()) d.experience = p.getOrNull(1)?.toDoubleOrNull() ?: 0.0; "experience set" }
            "commander" -> { val l = u.land; val a = u.selectedArmy(); val c = l?.commandersOf(session.playerTag)?.firstOrNull { it.id == p.getOrNull(1) }; if (l == null || a == null || c == null) "no army or commander" else { l.assign(a, c); "${c.id} leads ${a.name}" } }
            "doctrine" -> "doctrine: " + (u.land?.pickSub(session.playerTag, p.getOrNull(1) ?: "", p.getOrNull(2) ?: "") ?: "ok")
            "grand" -> "grand doctrine: " + (u.land?.pickGrand(session.playerTag, p.getOrNull(1) ?: "") ?: "ok")
            "panel" -> { openPanel(p.getOrNull(1) ?: "army"); "panel" }
            // army groups (desktop QA): group = the selected army joins or leaves a group, marshal[:ID] puts a field marshal (the best one without an id) over its group
            "group" -> { u.armyGroupToggle(); "group: " + (u.selectedArmy()?.let { sm.armies.book.groupOf(it.id)?.name } ?: "none") }
            "marshal" -> {
                val l = u.land; val a = u.selectedArmy(); val g = a?.let { sm.armies.book.groupOf(it.id) }
                val fms = l?.commandersOf(session.playerTag)?.filter { it.role == "field_marshal" } ?: emptyList()
                val c = p.getOrNull(1)?.let { id -> fms.firstOrNull { it.id == id } } ?: fms.maxByOrNull { l!!.score(it) }
                if (l == null || g == null || c == null) "no group or marshal" else (l.assignGroup(g, c) ?: "${c.id} commands ${g.name}")
            }
            "wait" -> { debugArmyAt = p.getOrNull(1)?.toFloatOrNull() ?: 3f; "wait" }
            else -> "unknown ${p[0]}"
        }
        Gdx.app.log("CwMobile", "armyscript: $msg")
    }

    private var debugEcoDone = System.getProperty("cw.ecoscript") == null
    private var debugFxDone = System.getProperty("cw.fxscript") == null
    private var boundEco: io.cwmobile.economy.EconomySim? = null

    /** Load the scripted state of every country and the script libraries off the render thread, once per session. */
    private fun startFxPreload() {
        if (!session.fxPreloadStarted.compareAndSet(false, true)) return
        session.fx.preloadPending = true
        val tags = model.stateOwner.values.filterNotNull().toSet()
        Thread({
            val t0 = System.nanoTime()
            try { session.fx.preload(tags) } catch (t: Throwable) { Gdx.app.error("CwMobile", "fx preload failed", t) }
            Gdx.app.log("CwMobile", "fx: ${session.fx.allStates().size} country states and the script libraries loaded in ${(System.nanoTime() - t0) / 1_000_000} ms")
        }, "cw-fx-preload").also { it.isDaemon = true }.start()
    }

    /** Per frame: connect a freshly built economy to the script world, hand live events to the window, run the debug script. */
    private var boundSim: io.cwmobile.military.WarSim? = null
    private fun bindSim(sm: io.cwmobile.military.WarSim) { if (boundSim !== sm) { boundSim = sm; session.fx.bindSim(sm) } }
    private var boundLand: io.cwmobile.military.LandSystems? = null

    private fun updateFx() {
        val fx = session.fx
        val eco = map.units?.economy
        if (eco != null && boundEco !== eco) {
            boundEco = eco
            eco.modifiers = { tag -> fx.mods(tag) }
            eco.techBoost = { tag, t -> fx.claimTechBoost(tag, t) }
            eco.onReset = { fx.syncEconomyAll() }
            eco.stability = { t -> fx.stability(t) }
            eco.lawTrigger = { tag, b, occupied -> try { fx.conditions.evalLenient(b, io.cwmobile.fx.Scope(tag, tag, occupied)) != io.cwmobile.game.Tri.FALSE } catch (_: Throwable) { true } }
            eco.sameFactionHook = { a, b -> fx.factions.sameFaction(a, b) }
            eco.ideologyHook = { t -> fx.dip.ruling(t)?.let { p -> data.ideologies.firstOrNull { it.id == p || p in it.subtypes }?.id } }
            eco.subjectHook = { sub, over -> fx.state(sub).overlord == over }
            val prevNews = eco.onOccupied
            eco.onOccupied = { st, occupier, occupied ->
                if (occupier == session.playerTag || occupied == session.playerTag) toast("${data.countryName(occupier)} occupies ${data.localisation.display(data.states[st]?.name ?: "STATE_$st", "State $st")}")
                prevNews?.invoke(st, occupier, occupied)
            }
            if (eco.ready) fx.syncEconomyAll()
        }
        map.units?.sim?.let { bindSim(it) }
        pollPeaceAndOffers()
        map.units?.land?.let { l ->
            if (boundLand !== l) {
                boundLand = l
                // ideas, decisions and dynamic modifiers reach the division stats, and `visible` triggers of commanders are evaluated by the script world
                l.ideaMods = { tag -> fx.mods(tag) }
                l.triggerOk = { tag, b -> try { fx.conditions.eval(b, io.cwmobile.fx.Scope(tag)) != io.cwmobile.game.Tri.FALSE } catch (_: Throwable) { true } }
            }
        }
        if (autoEvents && session.currentFocus == null && System.currentTimeMillis() - lastAutoFocus > 500) {
            // debug (launch extra `autoevents`): the player's country picks its focus like an AI country does, by the ai_will_do weight
            lastAutoFocus = System.currentTimeMillis()
            session.layout?.let { lay ->
                val best = lay.nodes.filter { session.focusStatus(it) == io.cwmobile.game.FocusStatus.AVAILABLE }.maxByOrNull { fx.aiWeight(it.focus, session.playerTag) }
                if (best != null && session.startFocus(best.id)) Gdx.app.log("CwMobile", "fx-focus ${session.playerTag} starts ${best.id}")
            }
        }
        if (eco != null && eco.ready && map.units?.sim != null && session.fxPreloadStarted.get()) { val ts = System.nanoTime(); fx.pumpStartup(2_000_000L); io.cwmobile.Perf.slow("fx.startup", ts) }
        val ep = eventPopup
        if (ep != null && fx.popups.isNotEmpty()) while (fx.popups.isNotEmpty()) {
            val ev = fx.popups.removeFirst()
            if (autoEvents) {
                // debug launch extra `autoevents`: the log shows the text of the event the window would show, then its first visible option is chosen and the game goes on
                Gdx.app.log("CwMobile", "fx-event " + try { ep.describe(ev) } catch (t: Throwable) { ev.id + " (text failed: $t)" })
                val opts = fx.visibleOptions(ev.id, ev.tag, ev.from)
                try { fx.chooseOption(ev, opts.firstOrNull() ?: 0) } catch (t: Throwable) { Gdx.app.error("CwMobile", "fx-event option failed for " + ev.id, t) }
            } else ep.fire(ev)
        }
        if (!debugFxDone && eco != null && eco.ready && map.units?.sim != null && !fx.preloading.get() && session.fxPreloadStarted.get()) applyDebugFx()
    }

    /** Opens the peace conference window for a conference the player sits at, shows the result of one that involved him, and asks the offers. */
    private fun pollPeaceAndOffers() {
        val fx = session.fx
        val me = session.playerTag
        val pp = panels["peace"] as? io.cwmobile.gui.PeaceConferencePanel
        if (pp != null) {
            val shownConf = if (openPanelId == "peace") pp.conf else null
            val pending = fx.peace.pendingFor(me)
            // the in-game menu is above everything the player may want to do while a conference waits: the window comes back when it closes
            if (pending != null && shownConf !== pending && !gate.menuOpen) showPeace(pp, pending)
            val hist = fx.peace.history
            if (hist.size > peaceSeen && !gate.menuOpen) {
                for (c in hist.subList(peaceSeen, hist.size)) if ((me == c.loser || me in c.winners) && shownConf !== c && pending == null) showPeace(pp, c)
                peaceSeen = hist.size
            } else if (hist.size < peaceSeen) peaceSeen = hist.size
        }
        // the bottom bar (map modes, focus button) would show through the gap between the Reset and Submit buttons of the conference window
        bottomBar?.isVisible = openPanelId != "peace"
        offerDialog.setCovered(modalUp())
        // offers wait while the conference window is open
        if (openPanelId != "peace") {
            val offers = if (fx.dip.offers.isEmpty()) emptyList() else fx.dip.offersFor(me)  // no list per frame while nothing waits
            if (offers.isNotEmpty() && autoEvents && !offerDialog.isOpen) {
                // debug launch extra `autoevents`: offers are accepted so that a long unattended run is not stopped by them
                Gdx.app.log("CwMobile", "fx-offer auto-accepted: ${offers.first().kind} ${offers.first().from}")
                answerOffer(offers.first(), true)
            } else if (offers.isNotEmpty() && !offerDialog.isOpen) {
                if (session.speed > 0) { offerSpeed = session.speed; clock.setSpeed(0) }
                offerDialog.show(offers.first(), offers.size - 1, stage.width, stage.height)
            } else if (offers.isEmpty() && offerDialog.isOpen) closeOffer()
            else if (offerDialog.isOpen && offerDialog.flagPending && offers.isNotEmpty()) offerDialog.show(offers.first(), offers.size - 1, stage.width, stage.height)
        }
    }

    private fun showPeace(pp: io.cwmobile.gui.PeaceConferencePanel, c: io.cwmobile.fx.Conference) {
        closePanels(); closePanel()
        map.units?.clearSelection()  // the army buttons would sit on top of the demand list
        pp.onDone = { closePeace(pp) }
        if (pp.open(c)) {
            openPanelId = "peace"
            if (session.speed > 0) { peaceSpeed = session.speed; clock.setSpeed(0) }
            topBar?.raise()
        } else if (!c.resolved) {
            // the window cannot be built (missing gui file): the conference would come back every frame and never end, so the staff decides for the player
            val me = session.playerTag
            session.fx.peace.aiBid(c, me); session.fx.peace.submit(c, me)
        }
    }

    private fun closePeace(pp: io.cwmobile.gui.PeaceConferencePanel) {
        pp.hide()
        if (openPanelId == "peace") openPanelId = null
        if (peaceSpeed > 0 && session.speed == 0) clock.setSpeed(peaceSpeed)
        peaceSpeed = 0
    }

    private fun closeOffer() {
        offerDialog.close()
        if (offerSpeed > 0 && session.speed == 0) clock.setSpeed(offerSpeed)
        offerSpeed = 0
    }

    private fun answerOffer(o: io.cwmobile.fx.Diplomacy.Offer, accept: Boolean) {
        val sim = map.units?.sim
        val r = session.fx.dip.answer(o, accept) { tag, warId, attackers ->
            val w = sim?.wars?.wars?.firstOrNull { it.id == warId }
            if (sim != null && w != null) sim.joinWar(tag, w, attackers)
        }
        toast(r.message)
        offerDialog.close()
        pollPeaceAndOffers()
        if (!offerDialog.isOpen) closeOffer()
    }

    /**
     * Debug extra `--es fxscript "pp:500;focus:GER_xxx;idea:civilian_economy;decision:id;event:id;war:POL;flag:name"` (separated by `;`) runs once, as
     * soon as the economy exists. `focus` completes the focus at once (reward included); `event` fires a live event window.
     */
    private fun applyDebugFx() {
        debugFxDone = true
        if (!app.takeDebugOnce("fxscript")) return
        val fx = session.fx
        val me = session.playerTag
        for (cmd in System.getProperty("cw.fxscript").split(Regex("[;+]"))) {
            val p = cmd.trim().split(':', limit = 2)
            val arg = p.getOrNull(1) ?: ""
            val msg: String = when (p[0]) {
                "pp" -> { fx.addPp(me, arg.toDoubleOrNull() ?: 0.0); "pp ${fx.politicalPower}" }
                "focus" -> { fx.completeFocus(me, arg); "focus $arg completed" }
                "idea" -> if (fx.addIdea(me, arg)) "idea $arg added" else "idea $arg not added"
                "decision" -> fx.decisionById[arg]?.let { d -> fx.takeDecision(d) ?: "decision $arg taken" } ?: "unknown decision $arg"
                "event" -> if (fx.fireEvent(arg, me, null)) "event $arg fired" else "event $arg did not fire"
                "mission" -> if (fx.decisions.activateMission(me, arg)) "mission $arg active" else "mission $arg not activated"
                "effect" -> { fx.effects.run(io.cwmobile.script.ScriptParser.parse(arg).root, io.cwmobile.fx.Scope(me)); "effect run" }
                "war" -> if (map.units?.sim?.declareWar(me, arg) == true) "war on $arg" else "war on $arg failed"
                "aiwar" -> { val ab = arg.split(':'); if (ab.size == 2 && map.units?.sim?.declareWar(ab[0], ab[1]) == true) "ai war ${ab[0]} on ${ab[1]}" else "ai war $arg failed" }
                "flag" -> { fx.setFlag(me, arg); "flag $arg" }
                "days" -> { repeat(arg.toIntOrNull() ?: 1) { session.advanceDay() }; "advanced ${arg} days to ${session.date}" }
                "diplo" -> { Gdx.app.postRunnable { showCountry(arg) }; "diplomacy panel $arg" }
                "politics" -> { Gdx.app.postRunnable { showCountry(session.playerTag) }; "politics panel" }
                "faction" -> { fx.factions.create(me, null); "faction created, leader $me" }
                "addfaction" -> { fx.factions.add(me, arg); "added $arg to the faction" }
                "goal" -> { fx.dip.grantGoal(me, arg); "war goal against $arg" }
                "guarantee" -> { val r = fx.dip.guarantee(me, arg); "guarantee $arg: ${r.message}" }
                "giveguarantee" -> { val ab = arg.split(':'); fx.dip.grantGuarantee(ab[0], ab[1]); "guarantee ${ab[0]} -> ${ab[1]}" }
                "justify" -> { val r = fx.dip.startJustify(me, arg); "justify $arg: ${r.message}" }
                "occupy" -> { val ab = arg.split(':'); val n = model.ownedProvinces(ab[1]).onEach { p -> model.setController(p, ab[0]) }.size; map.units?.sim?.let { sm -> sm.contrib["${ab[0]}>${ab[1]}"] = 60.0 }; "${ab[0]} occupies $n provinces of ${ab[1]}" }
                "capitulate" -> { map.units?.sim?.capitulate(arg); "capitulate $arg" }
                "tension" -> { fx.tension.add(me, "debug", arg.toDoubleOrNull() ?: 10.0); "tension ${fx.tension.value()}" }
                "ruling" -> { val ab = arg.split(':'); fx.dip.setRuling(ab[0], ab[1]); "ruling ${ab[0]} -> ${ab[1]}" }
                "opinion" -> { val ab = arg.split(':'); "opinion ${ab[0]} of ${ab[1]}: ${fx.opinions.opinion(ab[0], ab[1])} ${fx.opinions.breakdown(ab[0], ab[1])}" }
                "aidip" -> { fx.dip.ai.thinkNow(arg); "ai diplomacy thought for $arg: ${fx.dip.ai.done}" }
                "peaceplace" -> {
                    val ab = arg.split(':'); val c = fx.peace.pendingFor(me)
                    if (c == null) "no pending conference" else if (ab[1] == "all") {
                        var n = 0
                        for (st in c.states.sortedBy { fx.peace.cost(c, me, it, ab[0]) }) if (fx.peace.place(c, me, st, ab[0]).ok) n++
                        "placed $n demands (${ab[0]}), score left ${c.remaining(me)}"
                    } else "place ${ab[0]} ${ab[1]}: ${fx.peace.place(c, me, ab[1].toInt(), ab[0]).message}"
                }
                "peacesubmit" -> { fx.peace.pendingFor(me)?.let { fx.peace.submit(it, me); "submitted" } ?: "no pending conference" }
                "popularity" -> { val ab = arg.split(':'); fx.dip.addPopularity(me, ab[0], ab[1].toDouble()); "popularity ${ab[0]} +${ab[1]}" }
                else -> "unknown ${p[0]}"
            }
            Gdx.app.log("CwMobile", "fxscript: $msg")
        }
    }

    /**
     * Debug extra `-Dcw.ecoscript="line:infantry_equipment_1:3;build:industrial_complex;research:auto;recruit:Infanterie-Division"` (separated by `;`) runs
     * once, as soon as the economy exists, the same actions the panels offer to the player (QA without tapping through the panels).
     */
    private fun applyDebugEconomy() {
        val u = map.units ?: return
        val eco = u.economy ?: return
        val me = eco.eco(session.playerTag) ?: return
        if (!app.takeDebugOnce("ecoscript")) { debugEcoDone = true; return }
        debugEcoDone = true
        for (cmd in System.getProperty("cw.ecoscript").split(Regex("[;+]"))) {
            val p = cmd.trim().split(':')
            val msg: String = when (p[0]) {
                "line" -> eco.addLine(session.playerTag, p[1], p.getOrNull(2)?.toIntOrNull() ?: 1)?.let { "line ${p[1]} started" } ?: "line failed: ${eco.lastError}"
                "build" -> {
                    val st = eco.aggOf(session.playerTag)?.states?.firstOrNull { eco.freeSlots(me, it) > 0 }
                    if (st == null) "no state with a free slot" else eco.startBuild(session.playerTag, st, p[1])?.let { "build ${p[1]} in state $st" } ?: "build failed: ${eco.lastError}"
                }
                "research" -> {
                    val t = if (p.getOrNull(1) == "auto") data.techs.values.filter { eco.canResearch(session.playerTag, it.id) && it.folder.contains("infantry") }.minByOrNull { it.cost }?.id else p.getOrNull(1)
                    if (t == null) "no tech" else if (eco.startResearch(session.playerTag, t) >= 0) "research $t" else "research failed: ${eco.lastError}"
                }
                "recruit" -> {
                    val cap = map.units?.let { _ -> model.capitalProvince(session.playerTag) } ?: 0
                    val name = p.getOrNull(1)?.takeIf { it != "auto" } ?: eco.templates(session.playerTag).firstOrNull { eco.world?.needsOf(it)?.containsKey("infantry_equipment") == true }?.name ?: ""
                    eco.recruit(session.playerTag, name, cap)?.let { "recruit $name at $cap" } ?: "recruit failed: ${eco.lastError}"
                }
                // occupy:STATE (the player takes the state at once, declaring war on its owner), trade:SELLER:resource:amount, law:ID, lend:TAG:equipment:amount,
                // damage:STATE:building:levels, wait:DAYS (runs the economy days at once so resistance and compliance move), occlaw:OCCUPIED:LAW
                "occupy" -> {
                    val st = p[1].toInt(); val owner = model.stateOwner[st]
                    if (owner == null || owner == session.playerTag) "occupy: no foreign state $st" else {
                        u.sim?.declareWar(session.playerTag, owner)
                        for (pr in model.provincesOfState(st)) model.setController(pr, session.playerTag)
                        "occupying state $st of $owner"
                    }
                }
                "trade" -> eco.trade.request(session.playerTag, p[1], p[2], p[3].toDouble()).message
                "law" -> session.fx.laws.change(session.playerTag, p[1]) ?: "law ${p[1]} in force"
                "lend" -> eco.lend.send(session.playerTag, p[1], p[2], p[3].toDouble()) ?: "lend-lease sent"
                "damage" -> "damage ${eco.damage.add(p[1].toInt(), p[2], p[3].toDouble())}"
                "occlaw" -> if (eco.occupation.setLaw(session.playerTag, p[1], p[2])) "occupation law ${p[2]}" else "occupation law refused"
                "wait" -> { repeat(p.getOrNull(1)?.toIntOrNull() ?: 30) { eco.dailyTick(session.gameDate()) }; "ran ${p.getOrNull(1)} economy days" }
                "attack" -> model.capitalProvince(p[1])?.let { cp -> map.units?.debugOrder(cp, p.getOrNull(2)?.toIntOrNull() ?: 10); "attack order to the capital of ${p[1]} (province $cp)" } ?: "no capital"
                else -> "unknown ${p[0]}"
            }
            Gdx.app.log("CwMobile", "ecoscript: $msg")
        }
    }

    /** Debug extras: `-Dcw.war=CZE` declares war at the start; `-Dcw.moveto=PROV,N` orders the N nearest own divisions there. */
    private fun applyDebugWar(sim: io.cwmobile.military.WarSim) {
        debugWarDone = true
        bindSim(sim)
        if (!app.takeDebugOnce("war")) return
        System.getProperty("cw.war")?.let { t -> t.split(',').forEach { tag -> if (sim.declareWar(session.playerTag, tag.trim())) toast("War declared on $tag") } }
        debugArmy = System.getProperty("cw.armyscript")
        System.getProperty("cw.moveto")?.let { v ->
            // "PROV,N:PROV,N": each group takes the N nearest divisions that are not walking yet
            for (part in v.split(':')) { val p = part.split(','); map.units?.debugOrder(p[0].toInt(), p.getOrNull(1)?.toIntOrNull() ?: 4) }
        }
    }

    private fun updateFocusLabel() {
        val cur = session.currentFocus
        val l = session.layout
        if (cur == null || l == null) {
            focusLabel.setText(kit.safe("No focus")); return
        }
        val n = l[cur] ?: return
        focusLabel.setText(kit.safe("Focus: " + data.localisation.display(cur) + "  " + session.focusDays + "/" + l.daysFor(n.focus) + " days"))
    }

    fun cacheStats(): String = "layer cache: gui hits=${gui.cacheHits} misses=${gui.cacheMisses} stage hits=${stageLayer.hits} misses=${stageLayer.misses}"

    override fun pause() {
        app.writeSave(session)
    }

    override fun hide() {
        session.onEvent = null
        map.onPick = null
        map.onLongPressMap = null
        map.units?.let { it.onMessage = null; it.onSelectionChanged = null }
        session.onTime = null
        session.onDay = null; session.onDayBegin = null; session.onDayStep = null
        session.fx.onNews = null
        stageLayer.dispose()
        stage.dispose()
        stageBatch.dispose()
        gui.dispose()
    }

    private fun applyDebugOptions() {
        // debug launch extras only apply to the first game start, so Back / Main menu / New game behave normally afterwards
        if (!app.takeDebugOnce("game")) {
            data.countryStart(session.playerTag)?.capital?.let { st -> data.states[st]?.provinces?.firstOrNull()?.let { map.centerOnProvince(it, 0.45f) } }
            return
        }
        val p = System.getProperty("cw.mode")
        if (p != null) MapMode.values().firstOrNull { it.name.equals(p, true) }?.let { map.setMode(it); syncModes() }
        val cx = System.getProperty("cw.centerX")?.toFloatOrNull()
        val cy = System.getProperty("cw.centerY")?.toFloatOrNull()
        val z = System.getProperty("cw.zoom")?.toFloatOrNull()
        if (cx != null && cy != null) map.centerOn(cx, cy, z) else if (z != null) map.camera.zoom = z
        else data.countryStart(session.playerTag)?.capital?.let { st -> data.states[st]?.provinces?.firstOrNull()?.let { map.centerOnProvince(it, 0.45f) } }
        System.getProperty("cw.speed")?.toIntOrNull()?.let { clock.setSpeed(it) }
        val px = System.getProperty("cw.pickX")?.toIntOrNull()
        val py = System.getProperty("cw.pickY")?.toIntOrNull()
        if (px != null && py != null) model.pick(px, py)?.let { map.selectedProvince = it.provinceId; showState(it) }
        System.getProperty("cw.event")?.let { id -> Thread({ try { val n = data.events.size; Gdx.app.log("CwMobile", "events loaded: $n, popup=${eventPopup != null}") } catch (t: Throwable) { Gdx.app.error("CwMobile", "events load failed", t) }; Gdx.app.postRunnable { if (id == "start") fireStartEvents() else eventPopup?.open(id) } }).start() }
        if (System.getProperty("cw.panel") == "country") showCountry(session.playerTag)
        System.getProperty("cw.panel")?.takeIf { it != "country" }?.let { id -> Gdx.app.postRunnable { if (id.startsWith("diplo:")) showCountry(id.substring(6)) else if (id == "focus") openFocus() else openPanel(id) } }
        if (System.getProperty("cw.screen") == "focus") openFocus()
    }
}
