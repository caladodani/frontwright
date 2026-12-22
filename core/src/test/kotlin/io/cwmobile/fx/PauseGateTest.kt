package io.cwmobile.fx

import io.cwmobile.ui.PauseGate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PauseGateTest {
    @Test fun panelOpenedWhileMenuOpenKeepsClockPausedUntilBothClose() {
        val g = PauseGate()
        assertEquals(0, g.menuOpened(3))          // menu pauses, stores 3
        assertNull(g.panelOpened(0, true))         // clock already paused, nothing new
        assertNull(g.panelClosed(0))               // menu still open: stay paused
        assertEquals(3, g.menuClosed(0))           // now resume
    }
    @Test fun menuOpenedOverPanelResumesOnlyAfterPanelCloses() {
        val g = PauseGate()
        assertEquals(0, g.panelOpened(2, true))
        assertNull(g.menuOpened(0))
        assertNull(g.panelClosed(0))
        assertEquals(2, g.menuClosed(0))
    }
    @Test fun menuClosesFirstWithPanelOpenStaysPaused() {
        val g = PauseGate()
        assertEquals(0, g.menuOpened(1))
        g.panelOpened(0, true)
        assertNull(g.menuClosed(0))
        assertEquals(1, g.panelClosed(0))
    }
    @Test fun playerSpeedChangeAndAutoPauseOff() {
        val g = PauseGate()
        assertEquals(0, g.panelOpened(4, true))
        assertNull(g.panelClosed(2))               // player already set a speed
        assertNull(PauseGate().panelOpened(4, false))
        val h = PauseGate(); h.menuOpened(2); h.dropStash(); assertNull(h.menuClosed(0))
    }
}
