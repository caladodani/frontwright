package io.cwmobile.ui

import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.scenes.scene2d.Stage
import io.cwmobile.CwMobileGame
import io.cwmobile.Perf
import io.cwmobile.flow.CountryRow
import io.cwmobile.flow.EndFacts
import io.cwmobile.flow.GameEndRules
import io.cwmobile.flow.LedgerCalc
import io.cwmobile.flow.MilitaryDetails
import io.cwmobile.flow.Outcome
import io.cwmobile.game.GameSession
import io.cwmobile.game.SaveData
import io.cwmobile.game.SlotMeta
import io.cwmobile.game.SwitchCountry
import io.cwmobile.i18n.Tr
import io.cwmobile.map.MapModel
import io.cwmobile.map.UnitLayer
import java.time.LocalDate
import java.util.Locale

/**
 * The windows of the game-flow track on the game screen: the save and load browser, the message log, the ledger and the game-end
 * screens, plus the daily bookkeeping behind them (message log, war history, monthly ledger sample, game-end check). Each window is a
 * [ModalWindow] on the screen's stage; the screen asks [anyOpen] for its input routing and pauses the clock through
 * [Env.modalOpened] / [Env.modalClosed].
 */
class FlowUi(
    private val kit: UiKit,
    private val stage: Stage,
    private val app: CwMobileGame,
    private val session: GameSession,
    private val model: MapModel,
    private val units: () -> UnitLayer?,
    private val env: Env,
) {
    class Env(
        val flagTexture: (String) -> Texture?,
        val toast: (String) -> Unit,
        /** (top, bottom) stage units the windows keep free. */
        val insets: () -> FloatArray,
        val modalOpened: () -> Unit,
        val modalClosed: () -> Unit,
        /** Load [SaveData] of the running player's country into the running game. */
        val applyInPlace: (SaveData) -> Unit,
        val openPanel: (String) -> Unit,
        val toMenu: () -> Unit,
    )

    private val data = session.data
    private val flow get() = session.flow

    val saveWin: SaveBrowser = SaveBrowser(kit, stage, { app.slots }, { data.countryName(it) }, env.flagTexture,
        { data.countryName(session.playerTag) + " " + Tr.date(session.date) },
        { name, over -> app.saveNamed(name, session, over) },
        { m -> loadSlot(m) })

    val logWin = LogWindow(kit, stage, { flow.log }, { env.openPanel(it) })

    private val ledgerWin = LedgerWindow(kit, stage, LedgerEnv(
        data, { session.playerTag }, { session.date }, { rows() }, { detail() }, { flow.history.samples }, { flow.wars },
        { units()?.economy }, { session.fx.peace.history + session.fx.peace.active }, env.flagTexture,
        { r -> names(r.attackers) to names(r.defenders) },
    ))

    private val endWin = EndWindow(kit, stage, { data.countryName(session.playerTag) }, { summary() }, { env.flagTexture(session.playerTag) },
        { chooser.show() }, { endKeepGoing() }, { env.toMenu() })

    private val chooser = CountryChooser(kit, stage, { successors() }, { data.countryName(it) }, env.flagTexture) { tag -> switchTo(tag) }

    private val windows: List<ModalWindow> get() = listOf(chooser, endWin, saveWin, logWin, ledgerWin)

    init {
        for (w in windows) {
            w.insets = env.insets
            val prev = w.onClosed
            w.onClosed = { prev?.invoke(); if (!anyOpen) env.modalClosed() }
        }
    }

    val anyOpen: Boolean get() = windows.any { it.isOpen }

    fun fit() { for (w in windows) if (w.isOpen) w.fit() }

    /** Close the topmost window; true when one was open (Back). The game-end window cannot be dismissed with Back (it asks for a choice). */
    fun closeTop(): Boolean {
        val w = windows.firstOrNull { it.isOpen } ?: return false
        if (w === endWin) return true
        w.close()
        return true
    }

    private fun opened(w: ModalWindow) { if (!w.isOpen && !anyOpen) env.modalOpened() }

    fun openSave() { opened(saveWin); saveWin.show(SaveBrowser.Mode.SAVE) }
    fun openLoad() { opened(saveWin); saveWin.show(SaveBrowser.Mode.LOAD) }
    fun openLog() { opened(logWin); logWin.show() }
    fun openLedger(tab: LedgerWindow.Tab = LedgerWindow.Tab.MILITARY) { units()?.takeIf { !it.restoring }?.sim?.let { flow.wars.poll(it.wars, session.date.toEpochDay()) }; opened(ledgerWin); ledgerWin.show(tab) }

    /** Unread lines of the message log (the log button shows them). */
    val unread: Int get() = flow.log.unread

    /** Record a toast / news line in the message log. */
    fun log(msg: String) { flow.log.add(session.date.toEpochDay(), msg) }

    fun quickSave() { env.toast(if (app.quickSave(session)) "Quick saved" else "Quick save failed") }

    fun quickLoad() {
        val m = app.slots.list().firstOrNull { it.id == "quick_1" && it.ok } ?: return env.toast("No quick save yet")
        loadSlot(m)?.let { env.toast(it) }
    }

    /** Load a slot from the browser or the quick-load key: this game's country loads in place, another country opens a new game screen. */
    private fun loadSlot(m: SlotMeta): String? {
        val r = app.slots.load(m.id)
        val sv = r.save ?: return r.error ?: "The save cannot be loaded."
        if (r.damaged.isNotEmpty()) env.toast(Tr.fmt("Loaded without the damaged parts: {}", r.damaged.joinToString(", ")))
        // the same country and the same scenario loads in place; another country or another scenario date needs a new game screen (and a unit world built for it)
        if (sv.tag == session.playerTag && (sv.scenarioDate == null || sv.scenarioDate == session.scenarioDate.toString())) {
            saveWin.close()
            env.applyInPlace(sv)
            return null
        }
        return app.openSave(sv)
    }

    // ------------------------------------------------------------------ ledger data

    private fun rows(): List<CountryRow> {
        val u = units()
        return LedgerCalc.collect(u?.world, u?.economy, model, model.stateOwner, u?.sim?.wars)
    }

    private fun detail() = units().let { u -> MilitaryDetails.of(session.playerTag, u?.world, u?.economy, u?.land) { id -> u?.sim?.battleOf(u.world?.divisions?.firstOrNull { it.id == id } ?: return@of false) != null } }

    private fun names(tags: Collection<String>): List<String> = tags.take(3).map { data.countryName(it) } + (if (tags.size > 3) listOf("+" + (tags.size - 3)) else emptyList())

    // ------------------------------------------------------------------ daily bookkeeping and the game end

    private var lastDay = Long.MIN_VALUE
    /** `NGame.END_DATE`, read from the defines files on a worker thread (reading them on the render thread cost a frame); the end check waits for it. */
    @Volatile private var endDate: LocalDate? = null
    @Volatile private var endDateRead = false
    init { Thread({ try { endDate = GameEndRules.endDate(data.root) } finally { endDateRead = true } }, "cw-end-date").also { it.isDaemon = true }.start() }

    /** Call every frame (cheap): once per game day it polls the wars, takes the monthly sample and checks the game-end rules. */
    fun tick() {
        val u = units()
        // a save is being applied: the simulation still holds the replaced game for a frame (its wars would close the loaded game's war records)
        if (u == null || u.restoring) return
        val sm = u.sim ?: return
        // the end rules are checked twice a second: a capitulation can happen while the clock is stopped by an event window
        if (++frame % 30 == 0 && !anyOpen) { val t1 = System.nanoTime(); checkEnd(sm); Perf.slow("flow.end", t1) }
        val day = session.date.toEpochDay()
        if (day == lastDay) return
        lastDay = day
        val t0 = System.nanoTime()
        flow.wars.poll(sm.wars, day)
        val last = flow.history.samples.lastOrNull()
        if (last == null || day - last.epochDay >= io.cwmobile.flow.LedgerHistory.MIN_GAP_DAYS || day < last.epochDay) {
            rows().firstOrNull { it.tag == session.playerTag }?.let { flow.history.offer(LedgerCalc.sample(day, it)) }
        }
        Perf.slow("flow.daily", t0)
    }

    private var frame = 0

    /** The tags that count as the player's friends: faction, overlord and its faction, every subject of those (the same set the fog of war uses). */
    private fun friends(): Set<String> {
        val fx = session.fx; val me = session.playerTag
        val out = HashSet<String>(); out.add(me); out.addAll(fx.factions.membersOf(me))
        fx.state(me).overlord?.let { o -> out.add(o); out.addAll(fx.factions.membersOf(o)) }
        val subjects = (fx.allStates().map { it.tag } + fx.factions.overlords.keys).filter { fx.state(it).overlord in out }
        out.addAll(subjects)
        return out
    }

    private fun endFacts(sm: io.cwmobile.military.WarSim): EndFacts {
        val me = session.playerTag
        val cap = sm.wars.capitulated
        val owners = HashSet<String>()
        for (o in model.stateOwner.values) if (o != null) owners.add(o)
        owners.remove(me); owners.removeAll(cap)
        val fr = friends()
        return EndFacts(
            session.date, endDate, me in cap, model.ownedProvinces(me).size,
            session.fx.peace.active.any { it.loser == me && !it.resolved },
            owners.size, owners.count { it in fr }, session.date.toEpochDay() - session.scenarioDate.toEpochDay(),
        )
    }

    private fun checkEnd(sm: io.cwmobile.military.WarSim) {
        if (!endDateRead) return
        val ef = endFacts(sm)
        val o = GameEndRules.check(ef, flow.end)
        if (System.getProperty("cw.flowlog") != null) com.badlogic.gdx.Gdx.app.log("CwMobile", "end check: cap=${ef.playerCapitulated} owned=${ef.playerOwnedProvinces} conf=${ef.conferenceOpen} others=${ef.independentOthers}/${ef.friendlyOthers} -> $o")
        if (o == Outcome.NONE) return
        GameEndRules.markShown(o, flow.end)
        opened(endWin)
        endWin.show(o)
    }

    /** The lines of the game-end summary. */
    private fun summary(): List<Pair<String, String>> {
        val me = session.playerTag
        val r = rows().firstOrNull { it.tag == me }
        val h = flow.wars
        val mine = h.records.filter { it.involves(me) }
        val out = ArrayList<Pair<String, String>>()
        out.add("Date" to Tr.date(session.date))
        out.add("Played" to io.cwmobile.game.SaveSlots.playTime(session.playSeconds.toLong()))
        out.add("States owned" to (r?.states ?: 0).toString())
        out.add("Factories (civ/mil/dock)" to "${r?.civ ?: 0}/${r?.mil ?: 0}/${r?.dock ?: 0}")
        out.add("Divisions" to (r?.divisions ?: 0).toString())
        out.add("Wars fought" to mine.size.toString())
        out.add("Won / lost / white peace" to "${mine.count { h.outcomeFor(it, me) == "won" }} / ${mine.count { h.outcomeFor(it, me) == "lost" }} / ${mine.count { h.outcomeFor(it, me) == "white peace" }}")
        out.add("Men lost in battle" to String.format(Locale.US, "%,.0f", r?.casualties ?: 0.0))
        return out
    }

    private fun successors(): List<CountryRow> {
        val sm = units()?.sim
        return GameEndRules.successors(rows(), sm?.wars?.capitulated ?: emptySet(), session.playerTag, friends())
    }

    private fun endKeepGoing() {
        if (endWin.outcome == Outcome.CAPITULATED || endWin.outcome == Outcome.ANNEXED) flow.end.defeatContinued = true
    }

    /** Continue the same world as [tag]: the running state is re-labelled and opened as a new game screen. */
    private fun switchTo(tag: String) {
        val sv = SwitchCountry.relabel(session.toSave().copy(savedAt = System.currentTimeMillis()), tag, session.fx.state(tag).pp)
        val err = app.openSave(sv)
        if (err != null) env.toast(err)
    }

    // ------------------------------------------------------------------ debug

    /** Debug extra `-Pcw.flow=NAME[,NAME]` (desktop QA): opens a window or prepares state for a screenshot. */
    fun debug(cmd: String) {
        for (c in cmd.split(',')) if (c.startsWith("switch:")) switchTo(c.substringAfter(':')) else when (c) {
            "saves" -> { app.saveNamed("Before the war", session); app.writeAutosave(session); app.writeAutosave(session); app.quickSave(session); openLoad() }
            "savemode" -> openSave()
            "load" -> openLoad()
            "log" -> {
                for (m in listOf("Battle for Warsaw begins", "Poland has capitulated to Germany", "Focus completed: Rhineland", "Construction finished: Industrial Complex in Berlin", "Quick saved", "Germany joined the faction Axis"))
                    flow.log.add(session.date.toEpochDay() - (3 + m.length % 5), m)
                openLog()
            }
            "ledger" -> openLedger(LedgerWindow.Tab.MILITARY)
            "ledger-prod" -> openLedger(LedgerWindow.Tab.PRODUCTION)
            "ledger-loss" -> openLedger(LedgerWindow.Tab.LOSSES)
            "ledger-wars" -> openLedger(LedgerWindow.Tab.WARS)
            "ledger-hist" -> {
                // a fake two-year monthly history of the player's country for the graph
                val r = rows().firstOrNull { it.tag == session.playerTag }
                if (r != null) for (i in 0 until 24) flow.history.samples.add(io.cwmobile.flow.LedgerSample(session.date.toEpochDay() - (24 - i) * 30L, r.divisions - 24 + i * 2, r.manpower, r.civ + i / 3, r.mil + i / 4, r.dock, r.states + i / 6, r.casualties + i * 250.0, r.techs + i, i > 12))
                openLedger(LedgerWindow.Tab.HISTORY)
            }
            "end-defeat" -> { opened(endWin); endWin.show(Outcome.CAPITULATED) }
            "end-victory" -> { opened(endWin); endWin.show(Outcome.END_DATE) }
            "end-conquest" -> { opened(endWin); endWin.show(Outcome.WORLD_CONQUEST) }
            "capitulate" -> units()?.sim?.capitulate(session.playerTag)
            "chooser" -> { opened(chooser); chooser.show() }
        }
        System.getProperty("cw.flowscroll")?.toFloatOrNull()?.let { p -> for (w in windows) if (w.isOpen) w.debugScroll(p) }
    }
}
