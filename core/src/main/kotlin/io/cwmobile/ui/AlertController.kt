package io.cwmobile.ui

import io.cwmobile.Perf
import io.cwmobile.flow.Alert
import io.cwmobile.flow.AlertAction
import io.cwmobile.flow.AlertCategory
import io.cwmobile.flow.AlertCollector
import io.cwmobile.flow.AlertRules
import io.cwmobile.game.GameSession
import io.cwmobile.gui.AlertsBar

/**
 * Keeps the alert bar current: every [EVERY_DAYS] game days (and after a load, a country change or when a window closes) it reads the
 * facts from the game ([AlertCollector]), runs the rules ([AlertRules]) and gives the result to the bar. Paused games do not recompute.
 */
class AlertController(
    private val session: GameSession,
    private val collector: AlertCollector,
    private val bar: AlertsBar,
    /** Run an action of a tapped alert (the screen knows how to open panels and move the map). */
    private val act: (Alert, AlertAction) -> Unit,
    /** Changes when the economy or the war simulation become available (the first evaluation runs before they exist). */
    private val readiness: () -> Int = { 0 },
) {
    private val categories = AlertRules.loadCategories(session.data.root)
    private var lastKey = Long.MIN_VALUE
    private var dirty = true
    /** Alerts of the last evaluation. */
    var current: List<Alert> = emptyList(); private set

    /** Number of available decisions and of those about to time out (the top bar's decision badges show them). */
    val decisionsAvailable: Int get() = current.firstOrNull { it.id == io.cwmobile.flow.AlertId.DECISIONS }?.count ?: 0
    val decisionsTimeout: Int get() = current.firstOrNull { it.id == io.cwmobile.flow.AlertId.DECISION_TIMEOUT }?.count ?: 0

    /** Recompute at the next [tick] (something the alerts read has changed). */
    fun invalidate() { dirty = true }

    private var pending = false
    private var lastCollectNanos = 0L
    private var readyKey = -1

    /** Hide the icons while a window or a full-screen panel covers the map (the gui layer would draw them over the stage windows). */
    fun setVisible(v: Boolean) = bar.setVisible(v)

    fun tick() {
        bar.place()
        val rk = readiness()
        if (rk != readyKey) { readyKey = rk; dirty = true }
        val key = session.date.toEpochDay() / EVERY_DAYS
        val now = System.nanoTime()
        // at speed 5 a game day is 0.1 s: the scan of every visible decision would run all the time, so a timed refresh also waits for real time
        if (!pending && (dirty || (key != lastKey && now - lastCollectNanos >= MIN_REAL_NANOS))) {
            dirty = false; lastKey = key; lastCollectNanos = now
            val t0 = System.nanoTime()
            collector.collect()
            Perf.slow("alerts.collect", t0)
            pending = true
        }
        if (pending) {
            val t0 = System.nanoTime()
            val f = collector.advanceDecisions(SLICE_NANOS) ?: run { Perf.slow("alerts.slice", t0); return }
            pending = false
            current = AlertRules.evaluate(f, categories)
            bar.update(current)
            Perf.slow("alerts", t0)
        }
    }

    init { bar.onTap = { a -> act(a, a.id.action) } }

    val unassigned: List<Int> get() = collector.unassigned
    val hostile: List<Int> get() = collector.hostileProvinces
    val hasHigh: Boolean get() = current.any { it.category == AlertCategory.HIGH }

    companion object {
        const val EVERY_DAYS = 2L
        /** A refresh caused only by the passing of days waits at least this long in real time (1.5 s). */
        const val MIN_REAL_NANOS = 1_500_000_000L
        /** The decision scan may use this much of a frame. */
        const val SLICE_NANOS = 3_000_000L
    }
}
