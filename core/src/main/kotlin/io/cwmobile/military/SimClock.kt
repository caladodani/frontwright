package io.cwmobile.military

/**
 * The clock behind the engine's wall-time budgets (army planning per hour, AI slices and thinks, template search, the frame budget of [WarSim.advance]).
 * On a device it is simply System.nanoTime. A test freezes it, so no budget ever runs out and the outcome of a simulation no longer depends on how
 * busy the machine is; the work per budget is then bounded by its counters (orders, paths, steps per hour), which are deterministic.
 */
object SimClock {
    @Volatile var frozen = false
    fun nanoTime(): Long = if (frozen) 0L else System.nanoTime()
    /** True when a budget of [budgetNanos] started at [t0] (System.nanoTime) has run out; never while frozen (the timings themselves stay real). */
    fun over(t0: Long, budgetNanos: Long): Boolean = !frozen && System.nanoTime() - t0 > budgetNanos
}
