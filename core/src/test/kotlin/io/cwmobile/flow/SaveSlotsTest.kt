package io.cwmobile.flow

import io.cwmobile.game.FileSlotIO
import io.cwmobile.game.SaveData
import io.cwmobile.game.SaveSlots
import io.cwmobile.game.SlotKind
import io.cwmobile.game.SwitchCountry
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SaveSlotsTest {
    private fun tmp(): File = Files.createTempDirectory("cwslots").toFile().also { it.deleteOnExit() }
    private fun save(tag: String = "GER", month: Int = 3, day: Int = 1, savedAt: Long = 1000L, play: Long = 600L, flow: FlowSave? = null) =
        SaveData(tag, "1936", 1936, month, day, 12.5, listOf("a"), null, 0, 3, savedAt = savedAt, playSeconds = play, flow = flow)

    @Test fun manualRoundTripKeepsFlowState() {
        val st = FlowState()
        st.log.add(100, "Battle for Warsaw won by the attacker")
        st.log.add(100, "Battle for Warsaw won by the attacker")  // repeated line counts up
        st.history.offer(LedgerSample(100, 40, 1_000_000, 10, 5, 2, 12, 321.5, 7, true))
        st.wars.records.add(WarRecord(3, 90, -1, linkedSetOf("GER"), linkedSetOf("POL"), "running"))
        st.end.defeatShown = true
        val slots = SaveSlots(FileSlotIO(tmp()))
        val m = slots.saveManual("Before the war", save(flow = st.toSave()))
        assertEquals(SlotKind.MANUAL, m.kind); assertEquals("GER", m.tag); assertEquals(600L, m.playSeconds)
        val back = slots.load(m.id).save!!
        val st2 = FlowState(); st2.restore(back.flow)
        assertEquals(1, st2.log.entries.size); assertEquals(2, st2.log.entries[0].count); assertEquals(MsgKind.WAR, st2.log.entries[0].kind)
        assertEquals(321.5, st2.history.samples[0].casualties); assertTrue(st2.history.samples[0].atWar)
        assertEquals(linkedSetOf("POL"), st2.wars.records[0].defenders); assertTrue(st2.wars.records[0].running)
        assertTrue(st2.end.defeatShown); assertFalse(st2.end.victoryShown)
        assertEquals(600L, back.playSeconds)
    }

    @Test fun listIsNewestFirstAndSameNameReplaces() {
        val slots = SaveSlots(FileSlotIO(tmp()))
        slots.saveManual("One", save(savedAt = 10))
        slots.saveManual("Two", save(savedAt = 30))
        slots.quickSave(save(savedAt = 20))
        assertEquals(listOf("Two", "Quick save", "One"), slots.list().map { it.name })
        slots.saveManual("one", save(month = 6, savedAt = 40))  // same name (case-insensitive): replaced, no third manual slot
        assertEquals(3, slots.list().size)
        assertEquals(6, slots.list().first().month)
        // a different name that makes the same file id gets its own slot
        slots.saveManual("One!", save(savedAt = 50))
        assertEquals(4, slots.list().size)
    }

    @Test fun autosaveRotationKeepsTheNewestN() {
        val io = FileSlotIO(tmp())
        val slots = SaveSlots(io, autoKeep = 3)
        for (i in 1..5) slots.autoSave(save(day = i, savedAt = i * 100L))
        val autos = slots.list().filter { it.kind == SlotKind.AUTO }
        assertEquals(listOf("auto_1", "auto_2", "auto_3"), autos.map { it.id }.sorted())
        assertEquals(5, slots.load("auto_1").save!!.day)
        assertEquals(4, slots.load("auto_2").save!!.day)
        assertEquals(3, slots.load("auto_3").save!!.day)
        assertNull(slots.load("auto_4").save)
        // lowering the count drops the surplus files
        slots.autoKeep = 2
        slots.autoSave(save(day = 6, savedAt = 600))
        assertEquals(listOf("auto_1", "auto_2"), slots.list().filter { it.kind == SlotKind.AUTO }.map { it.id }.sorted())
        assertEquals(5, slots.load("auto_2").save!!.day)
    }

    @Test fun deleteRemovesDataAndMeta() {
        val dir = tmp()
        val slots = SaveSlots(FileSlotIO(dir))
        val m = slots.saveManual("Gone", save())
        assertTrue(File(dir, m.id + ".json").isFile && File(dir, m.id + ".meta").isFile)
        slots.delete(m.id)
        assertTrue(slots.list().isEmpty())
        assertFalse(File(dir, m.id + ".json").exists()); assertFalse(File(dir, m.id + ".meta").exists())
    }

    @Test fun atomicWriteLeavesNoTemporaryFile() {
        val dir = tmp()
        SaveSlots(FileSlotIO(dir)).saveManual("A", save())
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".tmp") })
    }

    @Test fun saveWithoutSidecarIsReadOnceAndGetsOne() {
        val dir = tmp()
        File(dir, "manual_old-game.json").writeText(save("FRA", month = 9, savedAt = 77).toJson())
        val slots = SaveSlots(FileSlotIO(dir))
        val m = slots.list().single()
        assertEquals("FRA", m.tag); assertEquals(9, m.month); assertEquals("Old game", m.name); assertTrue(m.ok)
        assertTrue(File(dir, "manual_old-game.meta").isFile)
    }

    @Test fun damagedFileIsListedAsDamagedAndRefusesToLoad() {
        val dir = tmp()
        File(dir, "manual_bad.json").writeText("{\"tag\":\"GER\",\"year\":19")  // cut off mid-write
        val slots = SaveSlots(FileSlotIO(dir))
        slots.saveManual("Good", save(savedAt = 5))
        val list = slots.list()
        assertEquals(2, list.size)
        assertFalse(list.first { it.id == "manual_bad" }.ok)
        assertEquals("Good", slots.latest()!!.name)  // Continue skips the damaged one
        val r = slots.load("manual_bad")
        assertNull(r.save); assertNotNull(r.error)
        slots.delete("manual_bad")
        assertEquals(1, slots.list().size)
    }

    @Test fun damagedSectionIsDroppedAndTheRestLoads() {
        val json = save().toJson().trimEnd().removeSuffix("}") + ",\"military\":{\"orders\":[{\"id\":1,\"path\":[1,\"q\"]}]}}"
        val rep = SaveData.fromJsonReport(json)!!
        assertEquals("GER", rep.first.tag)
        assertNull(rep.first.military)
        assertTrue("military" in rep.second)
        // the version 1 file of the first build still loads
        val old = SaveData.fromJson("""{"version":1,"tag":"GER","year":1936,"month":3,"day":9,"politicalPower":12.5,"completed":["a"]}""")!!
        assertNull(old.flow); assertEquals(0L, old.playSeconds); assertEquals(1, old.version)
        // a save from a newer build with unknown fields loads too
        assertEquals("POL", SaveData.fromJson("""{"version":9,"tag":"POL","year":1939,"month":1,"day":1,"future":{"a":[1,2]}}""")!!.tag)
        // not a save at all
        assertNull(SaveData.fromJson("nonsense"))
        assertNull(SaveData.fromJson("""{"hello":1}"""))
    }

    @Test fun damagedFlowEntryLosesOnlyItself() {
        val json = save().toJson().trimEnd().removeSuffix("}") + ",\"flow\":{\"log\":[{\"d\":5,\"k\":\"war\",\"t\":\"ok line\"},{\"d\":\"bad\"}],\"history\":[{\"x\":1}]}}"
        val sv = SaveData.fromJson(json)!!
        val st = FlowState(); st.restore(sv.flow)
        assertEquals("ok line", st.log.entries.single().text)
    }

    @Test fun legacySingleFilesAreTakenOverOnce() {
        val oldDir = tmp(); val newDir = tmp()
        val legacy = FileSlotIO(oldDir)
        legacy.write("cwmobile_save", "json", save("ITA", savedAt = 5).toJson())
        legacy.write("cwmobile_autosave", "json", save("ITA", month = 7, savedAt = 9).toJson())
        val slots = SaveSlots(FileSlotIO(newDir))
        slots.importLegacy(legacy, "cwmobile_save", "cwmobile_autosave")
        assertEquals(2, slots.list().size)
        assertTrue(legacy.ids().isEmpty())
        slots.importLegacy(legacy, "cwmobile_save", "cwmobile_autosave")  // nothing left to import
        assertEquals(2, slots.list().size)
        assertEquals(7, slots.latest()!!.month)
    }

    @Test fun switchingCountryTakesThePlayerFieldsOfTheNewCountry() {
        val fx = io.cwmobile.fx.FxCountrySave("POL", 33.0, 0.0, 0.0, true, emptyList(), emptyList(), emptyList(), listOf("POL_a", "POL_b"), "POL_c", 12, emptyList(), null, emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        val fxs = io.cwmobile.fx.FxSave(listOf(fx), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        val flow = FlowState().also { it.end.defeatShown = true; it.history.offer(LedgerSample(1, 1, 1, 1, 1, 1, 1, 0.0, 0, false)); it.log.add(5, "hello") }.toSave()
        val sv = save(flow = flow).copy(fx = fxs)
        val sw = SwitchCountry.relabel(sv, "POL")
        assertEquals("POL", sw.tag); assertEquals(33.0, sw.politicalPower); assertEquals(listOf("POL_a", "POL_b"), sw.completed)
        assertEquals("POL_c", sw.currentFocus); assertEquals(12, sw.focusDays)
        val st = FlowState(); st.restore(sw.flow)
        assertFalse(st.end.defeatShown); assertTrue(st.history.samples.isEmpty()); assertEquals(1, st.log.entries.size)
        // a country the script world has no state for yet starts clean
        val none = SwitchCountry.relabel(sv, "ZZZ")
        assertEquals(0.0, none.politicalPower); assertTrue(none.completed.isEmpty()); assertNull(none.currentFocus)
    }
}
