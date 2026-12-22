package io.cwmobile

import com.badlogic.gdx.Gdx

/**
 * Cheap named timing scopes. Wrap a section in begin/end; [flush] (called by the app every 120 frames) logs the
 * per-frame average of every scope under the CwMobile tag as `perf: name=ms ...` and resets the counters.
 */
object Perf {
    private val names = ArrayList<String>()
    private val totals = LongArray(32)
    private val starts = LongArray(32)
    private val calls = IntArray(32)
    var enabled = true

    fun id(name: String): Int { names.indexOf(name).let { if (it >= 0) return it }; names.add(name); return names.size - 1 }

    fun begin(id: Int) { if (enabled) starts[id] = System.nanoTime() }
    fun end(id: Int) { if (enabled) { totals[id] += System.nanoTime() - starts[id]; calls[id]++ } }

    inline fun <T> scope(id: Int, f: () -> T): T { begin(id); try { return f() } finally { end(id) } }

    /** Logs "slow: name N ms" when a section that runs on the render thread took longer than [SLOW_MS] (profiling of hitches). */
    @JvmStatic fun slow(name: String, startNanos: Long) {
        val dt = System.nanoTime() - startNanos
        acc?.let { m -> val a = m.getOrPut(name) { LongArray(3) }; a[0] += dt; if (dt > a[1]) a[1] = dt; a[2]++ }
        val ms = dt / 1_000_000L
        if (ms >= SLOW_MS && Gdx.app != null) Gdx.app.log("CwMobile", "slow: $name $ms ms")
    }
    const val SLOW_MS = 15L

    /** When set (headless simulations and tests), every [slow] section adds to name -> [total ns, worst ns, calls]. */
    @JvmField @Volatile var acc: java.util.concurrent.ConcurrentHashMap<String, LongArray>? = null

    fun flush(frames: Int) {
        if (!enabled || names.isEmpty()) return
        val sb = StringBuilder("perf:")
        for (i in names.indices) {
            sb.append(' ').append(names[i]).append('=').append("%.2f".format(totals[i] / frames / 1e6f))
            if (calls[i] > 0) sb.append("(n").append(calls[i]).append(')')
            totals[i] = 0; calls[i] = 0
        }
        Gdx.app.log("CwMobile", sb.toString())
    }

    val GUI_LAYOUT = id("guiLayout")
    val GUI_DRAW = id("guiDraw")
    val MAP = id("map")
    val STAGE = id("stage")
    val TOPBAR = id("topbarUpdate")
    val ALERTS = id("alerts")
    val FOCUS_TREE = id("focusTree")
    val PANEL_TICK = id("panelTick")
    val SESSION = id("session")
    val MAP_SCENE = id("mapScene")
    val MAP_BLIT = id("mapBlit")
    val MAP_LABELS = id("mapLabels")
    val MAP_UNITS = id("mapUnits")
    val LABEL_LAYOUT = id("labelLayout")
}
