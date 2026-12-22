package io.cwmobile.gui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/** The widened touch areas of small buttons (48 dp minimum target) on the pure node tree. */
class TouchTest {
    private fun button(name: String, x: Float, y: Float, w: Float, h: Float, parent: GuiNode): ButtonNode =
        ButtonNode(name).also { it.ax = x; it.ay = y; it.aw = w; it.ah = h; it.onClick = {}; parent.add(it) }

    private fun root(): ContainerNode = ContainerNode("container", "root").also { it.ax = 0f; it.ay = 0f; it.aw = 400f; it.ah = 200f; it.background = "bg" }

    @Test
    fun smallButtonGetsAWiderTouchArea() {
        val r = root()
        val b = button("small", 100f, 100f, 20f, 20f, r)
        // the button is 20 gui units wide, the minimum target 50: a touch 12 units left of its edge still hits
        assertSame(b, Touch.slopHit(r, 100f - 12f, 110f, 50f))
        assertSame(b, Touch.slopHit(r, 120f + 12f, 110f, 50f))
        assertNull(Touch.slopHit(r, 100f - 20f, 110f, 50f), "outside the widened box")
    }

    @Test
    fun nearestCentreWinsBetweenNeighbours() {
        val r = root()
        val a = button("a", 100f, 100f, 20f, 20f, r)
        val b = button("b", 126f, 100f, 20f, 20f, r)
        assertSame(a, Touch.slopHit(r, 118f, 110f, 50f))
        assertSame(b, Touch.slopHit(r, 128f, 110f, 50f))
    }

    @Test
    fun largeButtonsKeepTheirOwnSize() {
        val r = root()
        val big = button("big", 100f, 100f, 80f, 60f, r)
        assertSame(big, Touch.slopHit(r, 140f, 130f, 50f))
        assertNull(Touch.slopHit(r, 95f, 130f, 50f), "a button that is big enough is not widened")
    }

    @Test
    fun hiddenAndClippedButtonsAreDead() {
        val r = root()
        val hidden = button("hidden", 100f, 100f, 20f, 20f, r).also { it.visible = false }
        assertNull(Touch.slopHit(r, 110f, 110f, 50f))
        // a button scrolled out of its clipping list cannot be reached through the widened area
        val list = ListNode("listbox", "list").also { it.ax = 0f; it.ay = 0f; it.aw = 100f; it.ah = 50f; r.add(it) }
        val row = button("row", 10f, 60f, 20f, 20f, list)
        assertNull(Touch.slopHit(r, 20f, 70f, 50f), "touch below the list box: the row is clipped away")
        assertEquals(false, hidden.visible); assertEquals(20f, row.aw)
    }

    @Test
    fun iconsWithATooltipCountToo() {
        val r = root()
        val icon = IconNode("manpower_icon").also { it.ax = 50f; it.ay = 10f; it.aw = 16f; it.ah = 16f; it.tooltip = "TOPBAR_X"; r.add(it) }
        assertSame(icon, Touch.slopHit(r, 40f, 18f, 50f))
        val plain = IconNode("decor").also { it.ax = 300f; it.ay = 10f; it.aw = 16f; it.ah = 16f; r.add(it) }
        assertNull(Touch.slopHit(r, 308f, 18f, 50f), "an icon with no action and no tooltip takes no touches")
        assertEquals(16f, plain.aw)
    }

    @Test
    fun densityScalesTheMinimum() {
        val old = Touch.density
        try {
            Touch.density = 3f
            assertEquals(144f, Touch.minTargetPx)
            Touch.density = 1f
            assertEquals(48f, Touch.minTargetPx)
        } finally { Touch.density = old }
    }

    @Test
    fun dragGoesToTheListThatCanScroll() {
        val r = root()
        val outer = ListNode("listbox", "outer").also { it.ax = 0f; it.ay = 0f; it.aw = 200f; it.ah = 100f; it.contentSize = 400f; r.add(it) }
        val inner = ListNode("listbox", "inner").also { it.ax = 0f; it.ay = 0f; it.aw = 200f; it.ah = 50f; it.contentSize = 30f; outer.add(it) }
        val b = button("b", 10f, 10f, 20f, 20f, inner)
        assertSame(outer, Touch.scrollerOf(b), "the inner list fits its box: the drag scrolls the outer one")
        val grid = GridNode("grid").also { it.ax = 0f; it.ay = 0f; it.aw = 100f; it.ah = 40f; it.scrollable = true; it.contentH = 90f; r.add(it) }
        val gb = button("gb", 5f, 5f, 20f, 20f, grid)
        assertSame(grid, Touch.scrollerOf(gb))
        grid.contentH = 20f
        assertSame(grid, Touch.scrollerOf(gb), "nothing can scroll: the nearest scroller still swallows the drag")
    }
}
