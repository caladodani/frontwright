package io.cwmobile.game

import io.cwmobile.data.GameData
import io.cwmobile.data.GameDate
import io.cwmobile.military.MilitarySave
import java.time.LocalDate

/** Mutable state of a running game: date, speed, player country, political power and focus progress. */
class GameSession(
    val data: GameData,
    val playerTag: String,
    val bookmarkId: String?,
    startDate: LocalDate,
) {
    var date: LocalDate = startDate
        private set

    /** 0 = paused, 1..5 = increasing speed. */
    var speed: Int = 0

    /** Speed the play button resumes to: 3 by default, the saved speed after a load (the PC also loads paused). */
    var resumeSpeed: Int = 3
    /** Scripted world: country flags, ideas, completed focuses, effects, events, decisions. Political power lives in it. */
    val fx = io.cwmobile.fx.FxWorld(data, playerTag) { scenarioGameDate() }
    init { fx.setDate(startDate) }
    /** Set once the country states of [fx] are being loaded in the background. */
    val fxPreloadStarted = java.util.concurrent.atomic.AtomicBoolean(false)
    var politicalPower: Double
        get() = fx.politicalPower
        set(v) { fx.politicalPower = v }
    /** Focuses completed by the player (the script world's set for the player country). */
    val completed: LinkedHashSet<String> get() = fx.completed
    var currentFocus: String? = null
        private set
    var focusDays: Int = 0
        private set

    /** The focus tree layout of the player's country: the tree its history gives, or the one `load_focus_tree` switched it to. */
    val layout: FocusLayout? get() = fx.layoutFor(playerTag)

    private var carry = 0.0

    /** Message log, ledger history, war history and game-end flags (the game-flow track); saved with the game. */
    val flow = io.cwmobile.flow.FlowState()

    /** Real seconds the game screen has been open for this game (the save browser shows it as play time). */
    var playSeconds: Double = 0.0

    /** Listener for notable events (focus completed...). */
    var onEvent: ((String) -> Unit)? = null

    /** Called every frame the clock runs with the (fractional) number of game days that passed, for smooth unit movement; returns the days the world covered (less when over budget). */
    var onTime: ((Double) -> Double)? = null

    /** Called once at the end of every game day, after the economy part (the map refreshes here). */
    var onDay: (() -> Unit)? = null

    /** Called when the economy part of a day starts, and then with the time left until it reports nothing more to do (the economy runs in slices). */
    var onDayBegin: (() -> Unit)? = null
    var onDayStep: ((Long) -> Boolean)? = null

    /** Supplies the military state for [toSave]; set by the game screen. */
    var militaryProvider: (() -> MilitarySave?)? = null

    /** Military state read from a save, applied by the game screen once the unit world exists. */
    var pendingMilitary: MilitarySave? = null

    /** True once the game screen has handed [pendingMilitary] to the unit layer (so reopening the screen does not revert moves). */
    var militaryAttached = false

    /** Date the scenario began (the bookmark date; the date the session opened when the bookmark is unknown). The unit world is built for it. */
    var scenarioDate: LocalDate = bookmarkId?.let { id -> data.bookmarks.firstOrNull { it.id == id }?.date }?.let { dateOf(it) } ?: startDate
        private set

    fun scenarioGameDate(): GameDate = GameDate(scenarioDate.year, scenarioDate.monthValue, scenarioDate.dayOfMonth, 12)

    fun gameDate(): GameDate = GameDate(date.year, date.monthValue, date.dayOfMonth, 12)

    /** Which part of the current day is still to run: 0 none, 1 the script world, 2 the economy and the unit world, 3 the end of the day. */
    private var dayPhase = 0
    private var ecoBegun = false

    /** Advance real time; returns the number of days that passed. */
    fun update(deltaSeconds: Float): Int {
        if (speed <= 0) { if (dayPhase != 0) finishDay(); return 0 }
        // never owe more than MAX_OWED_DAYS: when the days of the script world and the economy lag that far behind, the time stops here too (the game slows down)
        val dd = Math.min(deltaSeconds.coerceAtMost(MAX_FRAME_SECONDS) * DAYS_PER_SECOND[speed.coerceIn(1, 5)], Math.max(0.0, MAX_OWED_DAYS - carry))
        val tt = System.nanoTime(); val covered = onTime?.invoke(dd) ?: dd; io.cwmobile.Perf.slow("onTime", tt)
        carry += covered
        var days = 0
        val t0 = System.nanoTime()
        // The parts of a day (focus and date, the script world in parts, the economy in parts) run one after the other and stop for this frame once DAY_BUDGET_NANOS
        // is used, so a day with a heavy part does not stack the next one on top of it in the same frame (an engine limit, not a game rule). At least one part runs
        // every frame, so the game goes slower than the nominal speed when the parts cost more than the frames allow, instead of the frame rate falling.
        while (days < 30) {
            if (dayPhase == 0) {
                if (carry < 1.0) break
                carry -= 1.0
                startDay()
                fx.dailyBegin(date)
                dayPhase = 1
            }
            val left = Math.max(1L, DAY_BUDGET_NANOS - (System.nanoTime() - t0))
            if (runDayPart(left)) days++
            if (System.nanoTime() - t0 > DAY_BUDGET_NANOS) break
        }
        if (days >= 30) carry = 0.0
        return days
    }

    /** Run a part of the day in progress for at most about [budget] ns; true when the day is over. */
    private fun runDayPart(budget: Long): Boolean {
        when (dayPhase) {
            1 -> { val t1 = System.nanoTime(); val more = fx.dailyStep(budget); io.cwmobile.Perf.slow("fx.daily", t1); if (!more) { dayPhase = 2; ecoBegun = false } }
            2 -> {
                val t2 = System.nanoTime()
                if (!ecoBegun) { ecoBegun = true; onDayBegin?.invoke() }
                val more = onDayStep?.invoke(budget) ?: false
                io.cwmobile.Perf.slow("eco.step", t2)
                if (!more) dayPhase = 3
            }
            3 -> { val t3 = System.nanoTime(); onDay?.invoke(); io.cwmobile.Perf.slow("onDay", t3); dayPhase = 0; return true }
        }
        return false
    }

    /** Date and focus progress of a new day. */
    private fun startDay() {
        date = date.plusDays(1)
        val cur = currentFocus
        if (cur != null) {
            focusDays++
            val node = layout?.get(cur)
            if (node == null) {
                currentFocus = null; focusDays = 0
            } else if (focusDays >= layout!!.daysFor(node.focus)) {
                currentFocus = null
                focusDays = 0
                fx.completeFocus(playerTag, cur)
                onEvent?.invoke("Focus completed: ${data.localisation.display(cur)}")
            }
        }
    }

    /** Run what is left of the day in progress (a pause or a save must not leave it half done). */
    private fun finishDay() {
        while (dayPhase != 0) runDayPart(Long.MAX_VALUE)
    }

    fun advanceDay() {
        finishDay()
        startDay()
        fx.dailyBegin(date)
        dayPhase = 1
        finishDay()
    }

    fun focusStatus(f: FocusNode): FocusStatus {
        val l = layout ?: return FocusStatus.LOCKED
        return fx.focusStatus(playerTag, l, f, completed, currentFocus)
    }

    /** Start researching [id]. Replaces any focus in progress (progress is lost, as in the real game). */
    fun startFocus(id: String): Boolean {
        val l = layout ?: return false
        val n = l[id] ?: return false
        if (focusStatus(n) != FocusStatus.AVAILABLE) return false
        currentFocus = id
        focusDays = 0
        return true
    }

    fun cancelFocus() {
        currentFocus = null
        focusDays = 0
    }

    fun toSave(): SaveData {
        finishDay()  // a day cut short by the frame budget has its date but not yet its work: a save must not keep half a day
        return buildSave()
    }

    private inline fun <T> timed(name: String, f: () -> T): T { val t = System.nanoTime(); try { return f() } finally { io.cwmobile.Perf.slow(name, t) } }

    private fun buildSave(): SaveData = SaveData(
        tag = playerTag, bookmarkId = bookmarkId,
        year = date.year, month = date.monthValue, day = date.dayOfMonth,
        politicalPower = politicalPower, completed = completed.toList(),
        currentFocus = currentFocus, focusDays = focusDays, speed = if (speed > 0) speed else resumeSpeed,
        military = timed("save.military") { militaryProvider?.invoke() ?: pendingMilitary },
        scenarioDate = scenarioDate.toString(),
        fx = timed("save.fx") { fx.toSave() },
        playSeconds = playSeconds.toLong(), flow = timed("save.flow") { flow.toSave() },
    )

    fun restore(s: SaveData) {
        ecoBegun = false
        dayPhase = 0  // the unfinished day of the world that is replaced belongs to no one now
        // old saves have no scenario date: keep the one derived from the bookmark
        s.scenarioDate?.let { d -> try { scenarioDate = LocalDate.parse(d) } catch (e: Exception) { } }
        date = LocalDate.of(s.year, s.month, s.day)
        fx.setDate(date)
        fx.restore(s.fx)
        // saves from before effects existed carry only the player's political power and completed focuses
        if (s.fx == null) { politicalPower = s.politicalPower; completed.clear(); completed.addAll(s.completed) }
        else { politicalPower = s.politicalPower; completed.addAll(s.completed) }
        currentFocus = s.currentFocus?.takeIf { layout?.get(it) != null }
        focusDays = if (currentFocus != null) s.focusDays else 0
        speed = 0
        resumeSpeed = s.speed.coerceIn(1, 5)
        pendingMilitary = s.military
        militaryAttached = false
        playSeconds = s.playSeconds.toDouble()
        flow.restore(s.flow)
    }

    companion object {
        /** Display default only; the real gain comes from [io.cwmobile.fx.FxWorld.ppGain]. */
        const val PP_PER_DAY = 2.0

        /** Game days per real second for speeds 1..5. */
        val DAYS_PER_SECOND = doubleArrayOf(0.0, 0.5, 1.0, 2.0, 4.0, 10.0)
        /** Time the parts of the days of one frame may use together before the rest waits for the next frame (ns). */
        const val DAY_BUDGET_NANOS = 2_500_000L
        /** The longest frame the game clock counts (s): a slower frame does not advance the game by more, so a heavy world slows the game and not the frame rate. */
        const val MAX_FRAME_SECONDS = 0.05f
        const val MAX_OWED_DAYS = 1.5

        fun dateOf(d: GameDate?): LocalDate = d?.let { LocalDate.of(it.year, it.month.coerceIn(1, 12), it.day.coerceAtLeast(1)) } ?: LocalDate.of(1936, 1, 1)

        private val MONTHS = arrayOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
        fun formatDate(d: LocalDate): String = io.cwmobile.i18n.Tr.date(d)
    }
}
