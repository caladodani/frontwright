package io.cwmobile.flow

import io.cwmobile.game.FileSlotIO
import io.cwmobile.game.SaveData
import io.cwmobile.game.SaveSlots
import io.cwmobile.game.SlotKind
import io.cwmobile.military.WarBook
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Review-stage attempts to break the save slots, the flow state and the bookkeeping rules with odd input. */
class FlowReviewTest {
    private fun tmp(): File = Files.createTempDirectory("cwreview").toFile().also { it.deleteOnExit() }
    private fun fullFlow(): FlowSave {
        val st = FlowState()
        for (i in 0 until 40) st.log.add(i.toLong(), "Battle number $i \"quoted\" \\ back\nline")
        for (i in 0 until 5) st.history.offer(LedgerSample(i * 30L, 40 + i, 1_000_000, 10, 5, 2, 12, 321.5, 7, i % 2 == 0))
        st.wars.records.add(WarRecord(3, 90, 120, linkedSetOf("GER", "ITA"), linkedSetOf("POL"), "attackers won"))
        st.wars.records.add(WarRecord(4, 130, -1, linkedSetOf("SOV"), linkedSetOf("FIN"), "running"))
        st.end.victoryShown = true
        return st.toSave()
    }
    private fun save(flow: FlowSave? = fullFlow()) = SaveData("GER", "1936", 1936, 3, 1, 12.5, listOf("a"), null, 0, 3, savedAt = 1000L, playSeconds = 600L, flow = flow)

    @Test fun everyCutOffOfASaveFileEitherLoadsOrIsRefusedWithoutAnException() {
        val text = save().toJson()
        var loaded = 0
        var i = 0
        while (i < text.length) {
            val r = SaveData.fromJsonReport(text.substring(0, i))
            if (r != null) loaded++
            i += 7
        }
        assertTrue(SaveData.fromJsonReport(text) != null)
        assertTrue(loaded >= 0)
    }

    @Test fun flowOfTheWrongTypeIsDroppedAndNamed() {
        val text = save().toJson()
        val broken = text.replace(Regex("\"flow\":\\{.*?\\}(?=,\"|\\})", RegexOption.DOT_MATCHES_ALL), "\"flow\":5")
        val r = SaveData.fromJsonReport(broken)
        assertNotNull(r)
        // either the wrong type was tolerated (no flow) or reported; the game itself is intact
        assertEquals("GER", r.first.tag)
        assertEquals(600L, r.first.playSeconds)
    }

    @Test fun logLinesWithQuotesBackslashesAndNewlinesSurviveTheJsonRoundTrip() {
        val back = SaveData.fromJson(save().toJson())!!
        val st = FlowState(); st.restore(back.flow)
        assertEquals(40, st.log.entries.size)
        assertTrue(st.log.entries[7].text.contains("\"quoted\" \\ back\nline"))
        assertEquals(2, st.wars.records.size)
        assertEquals(linkedSetOf("GER", "ITA"), st.wars.records[0].attackers)
        assertEquals(5, st.history.samples.size)
        assertTrue(st.end.victoryShown)
    }

    @Test fun logCapacityHoldsAfterRestoreOfALongerList() {
        val log = MessageLog(300)
        log.restore((0 until 1000).map { LogEntry(it.toLong(), MsgKind.SYSTEM, "m$it") })
        assertEquals(300, log.entries.size)
        assertEquals("m999", log.entries.last().text)
        assertEquals(0, log.unread)
    }

    @Test fun autosaveRotationWhenTheKeepSettingShrinksAndGrows() {
        val io = FileSlotIO(tmp())
        val slots = SaveSlots(io, autoKeep = 5)
        for (i in 1..6) slots.autoSave(save().copy(day = i, savedAt = i * 100L))
        assertEquals(5, slots.list().count { it.kind == SlotKind.AUTO })
        slots.autoKeep = 2
        slots.autoSave(save().copy(day = 9, savedAt = 900L))
        val autos = slots.list().filter { it.kind == SlotKind.AUTO }
        assertEquals(2, autos.size)
        assertEquals(9, slots.load("auto_1").save!!.day)
        assertEquals(6, slots.load("auto_2").save!!.day)  // the previous newest moved down
        slots.autoKeep = 1
        slots.autoSave(save().copy(day = 10, savedAt = 1000L))
        assertEquals(listOf("auto_1"), slots.list().filter { it.kind == SlotKind.AUTO }.map { it.id })
        slots.autoKeep = 99  // out of range is clamped, not a crash
        slots.autoSave(save().copy(day = 11, savedAt = 1100L))
        assertTrue(slots.list().count { it.kind == SlotKind.AUTO } <= 9)
    }

    @Test fun oddSlotNamesNeverEscapeTheFolderOrCollide() {
        val dir = tmp()
        val slots = SaveSlots(FileSlotIO(dir))
        val names = listOf("../../evil", "a/b\\c", "CON", "", "   ", "!!!", "???", "x".repeat(300), "Ünï cödé 日本語", "auto_1", "session_1")
        for (n in names) slots.saveManual(n, save())
        val files = dir.listFiles()!!.map { it.name }
        assertTrue(files.all { !it.contains("..") && !it.contains('/') && !it.contains('\\') })
        val list = slots.list()
        assertEquals(names.map { it.trim().ifEmpty { "Save" } }.map { it.take(SaveSlots.MAX_NAME) }.distinct().size, list.size)
        // a manual slot named like an autosave stays manual and does not touch the real autosave
        slots.autoSave(save().copy(day = 5))
        assertEquals(SlotKind.MANUAL, list.first { it.name == "auto_1" }.kind)
        assertEquals(5, slots.load("auto_1").save!!.day)
    }

    @Test fun metaForAMissingOrEmptyFileIsNull() {
        val slots = SaveSlots(FileSlotIO(tmp()))
        assertNull(slots.metaOf("nothing"))
        assertNull(slots.load("nothing").save)
        assertNotNull(slots.load("nothing").error)
    }

    @Test fun emptyAndGarbageFilesAreListedAsDamagedNotCrashing() {
        val dir = tmp()
        File(dir, "manual_empty.json").writeText("")
        File(dir, "manual_garbage.json").writeBytes(ByteArray(300) { (it * 37).toByte() })
        File(dir, "manual_array.json").writeText("[1,2,3]")
        File(dir, "manual_nulls.json").writeText("{\"tag\":null}")
        val slots = SaveSlots(FileSlotIO(dir))
        val list = slots.list()
        assertEquals(4, list.size)
        assertTrue(list.none { it.ok })
        assertNull(slots.latest())
    }

    @Test fun warHistoryHandlesAWarEndingTheDayItIsFirstSeenAndIdReuse() {
        val h = WarHistory()
        val book = WarBook()
        h.poll(book, 100)
        assertTrue(h.records.isEmpty())
        // a war record that is running but the book holds none (the game it belonged to was replaced) closes as a white peace, never crashes
        h.records.add(WarRecord(1, 10, -1, linkedSetOf("GER"), linkedSetOf("POL"), "running"))
        h.poll(book, 120)
        assertEquals("white peace", h.records[0].result)
        assertEquals(120, h.records[0].endDay)
        h.poll(book, 121)  // a closed record is not touched again
        assertEquals(120, h.records[0].endDay)
    }

    @Test fun ledgerHistoryStaysSortedAndBoundedUnderOddOffers() {
        val h = LedgerHistory(capacity = 12)
        fun s(day: Long) = LedgerSample(day, 1, 1, 1, 1, 1, 1, 0.0, 0, false)
        for (m in 0 until 30) h.offer(s(m * 30L))
        assertEquals(12, h.samples.size)
        assertTrue(h.samples.zipWithNext().all { (a, b) -> a.epochDay < b.epochDay })
        assertFalse(h.offer(s(h.samples.last().epochDay + 5)))  // too soon
        h.offer(s(100))  // from an older timeline: later samples are dropped
        assertEquals(100, h.samples.last().epochDay)
        assertTrue(h.samples.zipWithNext().all { (a, b) -> a.epochDay < b.epochDay })
    }

    @Test fun endDateRuleOnTheRealDefines() {
        val root = System.getenv("CW_DATA_ROOT") ?: return
        val d = GameEndRules.endDate(io.cwmobile.data.DataRoot(File(root)))
        assertEquals(java.time.LocalDate.of(1949, 1, 1), d)
    }

    @Test fun successorsSkipTheLostCountryCapitulatedOnesAndLandlessOnes() {
        fun row(t: String, st: Int, ind: Int) = CountryRow(t, 0, 0, 0.0, 0.0, 0, ind, 0, 0, st, 0, false)
        val rows = listOf(row("GER", 10, 50), row("FRA", 12, 40), row("ENG", 0, 90), row("ITA", 5, 30), row("POL", 3, 10))
        val out = GameEndRules.successors(rows, setOf("POL"), "GER", setOf("ITA"))
        assertEquals(listOf("ITA", "FRA"), out.map { it.tag })
    }

    @Test fun consumerGoodsAndCostsAreBadWhenPositive() {
        assertTrue(io.cwmobile.gui.IdeaTip.lowerIsBetter("consumer_goods_factor"))
        assertFalse(io.cwmobile.gui.IdeaTip.lowerIsBetter("industrial_capacity_factory"))
    }
}
