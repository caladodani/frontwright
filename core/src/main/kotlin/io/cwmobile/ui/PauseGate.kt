package io.cwmobile.ui

/**
 * Who paused the clock: the in-game menu and the panels share one stored resume speed, and the clock only resumes when both
 * are closed. Every call returns the speed to set on the clock, or null for no change.
 */
class PauseGate {
    var menuOpen = false; private set
    var panelOpen = false; private set
    /** Speed to restore when everything is closed (0 = nothing stored). */
    var stash = 0; private set

    fun menuOpened(speed: Int): Int? { menuOpen = true; return pause(speed, true) }
    fun panelOpened(speed: Int, autoPause: Boolean): Int? { panelOpen = true; return pause(speed, autoPause) }
    fun menuClosed(speed: Int): Int? { menuOpen = false; return release(speed) }
    fun panelClosed(speed: Int): Int? { panelOpen = false; return release(speed) }
    /** A loaded game starts paused: forget the old speed. */
    fun dropStash() { stash = 0 }

    private fun pause(speed: Int, enabled: Boolean): Int? {
        if (!enabled || speed <= 0 || stash > 0) return null
        stash = speed
        return 0
    }

    private fun release(speed: Int): Int? {
        if (menuOpen || panelOpen) return null
        val s = stash; stash = 0
        // only resume if the player did not change the speed themselves meanwhile
        return if (s > 0 && speed == 0) s else null
    }
}
