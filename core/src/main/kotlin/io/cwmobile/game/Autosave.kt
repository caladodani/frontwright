package io.cwmobile.game

import io.cwmobile.i18n.AutosaveInterval

/**
 * Decides when the game saves by itself. The interval counts in-game days (the clock runs at different speeds, so game time
 * is what the player experiences as "every three months"); this is an engine choice, not a PC rule. Pure logic, no I/O.
 */
class AutosavePolicy {
    private var last: Long = Long.MIN_VALUE

    /** Forget the last autosave (a game was started or loaded: the next interval counts from [epochDay]). */
    fun reset(epochDay: Long) { last = epochDay }

    /** True when an autosave is due on [epochDay]; marks it as taken. The first call only starts the count. */
    fun due(interval: AutosaveInterval, epochDay: Long): Boolean {
        if (interval == AutosaveInterval.OFF) { last = epochDay; return false }
        if (last == Long.MIN_VALUE || epochDay < last) { last = epochDay; return false }
        if (epochDay - last < interval.days) return false
        last = epochDay
        return true
    }
}
