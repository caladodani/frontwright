package io.cwmobile.gui

import io.cwmobile.data.DataRoot
import io.cwmobile.data.Localisation
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class GuiTest {
    private val loc = Localisation(mapOf(
        "A" to "Hello §Y\$B\$§!\nline2",
        "B" to "World [Root.GetName]",
        "GER" to "Germany",
    ))

    @Test fun formatsNestedKeysAndFunctions() {
        val f = LocFormatter(loc)
        val ctx = LocContext(null, LocDate, mutableMapOf("Root" to "GER"))
        val out = f.key("A", ctx)
        assertEquals("Hello §YWorld Germany§!\nline2", out)
        assertEquals("Hello World Germany\nline2", LocFormatter.plain(out))
    }

    @Test fun dateFunction() {
        val f = LocFormatter(loc)
        assertEquals("3 May 1936", f.format("[GetDate]", LocContext(null, LocDate)))
    }

    @Test fun parsesGuiWindow() {
        val dir = createTempDir()
        java.io.File(dir, "interface").mkdirs()
        java.io.File(dir, "interface/t.gui").writeText("""
            guiTypes = { containerWindowType = { name = "w" position = { x=1 y=2 } size = { width=100%% height=30 }
              iconType = { name = "i" spriteType = "S" Orientation = LOWER_RIGHT position = { x=-5 y=-6 } frame = 3 }
              instantTextBoxType = { name = "t" font = "f" text = "hi" format = right maxWidth = 40 maxHeight = 20 } } }
        """.trimIndent())
        val lib = GuiLibrary(DataRoot(dir), null, LocContext())
        assertTrue(lib.loadFile("interface/t.gui"))
        val w = assertNotNull(lib.build("w"))
        val icon = w.find("i") as IconNode
        assertEquals(Anchor.LOWER_RIGHT, icon.orient)
        assertEquals(-5f, icon.x)
        assertEquals(2, icon.frame)
        assertEquals(2, (w.find("t") as TextNode).align)
        assertTrue(w.wDim!!.pct)
        dir.deleteRecursively()
    }

    @Test fun peaceConferenceAndWorldTensionWindowsHaveTheNodesThePanelsBind() {
        val root = DataRoot.fromSystemProperty()
        org.junit.jupiter.api.Assumptions.assumeTrue(root.isValid, "Game install not present; skipping")
        val lib = GuiLibrary(root, null, LocContext())
        assertTrue(lib.loadFile("interface/peaceconferencewindow.gui"))
        val pc = assertNotNull(lib.build("peaceconference_full_window"))
        for (n in listOf("title", "done_button", "end_turn_button", "reset_button", "take_state_action", "liberate_action", "puppet_action", "force_government_action",
            "available_actions_list", "country_biddings_list", "current_player", "current_score", "tension", "peaceconference_right_window", "peaceconference_select_action_window"))
            assertNotNull(pc.find(n), "peace window node $n")
        for (n in listOf("aggregated_action_item", "available_action_item", "conference_bidding_entry")) assertNotNull(lib.build(n), "item window $n")
        val item = lib.build("available_action_item")!!
        for (n in listOf("country_flag", "score", "action_name")) assertNotNull(item.find(n), "available_action_item $n")
        assertTrue(lib.loadFile("interface/worldtensionwindowpopup.gui"))
        val wt = assertNotNull(lib.build("world_tension_popup"))
        for (n in listOf("window_name", "close_button", "sort_date_button", "sort_country_button", "sort_value_button", "show_wars_button", "list", "no_surces_info")) assertNotNull(wt.find(n), "tension window node $n")
        val e = assertNotNull(lib.build("world_tension_entry"))
        for (n in listOf("country_flag", "country_name", "date", "value", "reason")) assertNotNull(e.find(n), "tension entry $n")
        assertNotNull(lib.build("world_tension_war_entry"))
        assertTrue(lib.loadFile("interface/topbar.gui"))
        val tb = assertNotNull(lib.build("topbar"))
        for (n in listOf("threat_button", "threat_value", "threat_value_button")) assertNotNull(tb.find(n), "top bar node $n")
    }

    companion object { val LocDate: LocalDate = LocalDate.of(1936, 5, 3) }
}
