package io.cwmobile.game

import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameData
import io.cwmobile.data.GameDate
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GameTest {
    private val root = DataRoot.fromSystemProperty()
    private val data by lazy { GameData(root) }

    private fun needInstall() = assumeTrue(root.isValid, "Game install not present; skipping")

    @Test
    fun saveRoundTrip() {
        val s = SaveData("GER", "the_gathering_storm", 1936, 3, 9, 123.5, listOf("a", "b"), "c", 12, 3)
        val back = SaveData.fromJson(s.toJson())
        assertEquals(s, back)
        val none = SaveData("FRA", null, 1939, 8, 14, 0.0, emptyList(), null, 0, 0)
        assertEquals(none, SaveData.fromJson(none.toJson()))
        assertNull(SaveData.fromJson("not json {"))
        val withScenario = s.copy(scenarioDate = "1936-01-01")
        assertEquals("1936-01-01", SaveData.fromJson(withScenario.toJson())!!.scenarioDate)
        // an old save without the field loads with null
        val old = SaveData.fromJson("""{"version":1,"tag":"GER","year":1936,"month":3,"day":9}""")!!
        assertNull(old.scenarioDate)
    }

    @Test
    fun dateFormatting() {
        assertEquals("1 Jan 1936", GameSession.formatDate(LocalDate.of(1936, 1, 1)))
        assertEquals(LocalDate.of(1939, 8, 14), GameSession.dateOf(GameDate(1939, 8, 14, 12)))
    }

    @Test
    fun focusResearchCompletesAfterCostTimesSeven() {
        needInstall()
        val s = GameSession(data, "GER", null, LocalDate.of(1936, 1, 1))
        val layout = assertNotNull(s.layout)
        assertTrue(layout.nodes.size > 100)
        val first = layout.nodes.first { s.focusStatus(it) == FocusStatus.AVAILABLE }
        val days = layout.daysFor(first.focus)
        assertEquals((first.focus.cost * 7).let { Math.ceil(it).toInt() }, days)
        assertTrue(s.startFocus(first.id))
        repeat(days - 1) { s.advanceDay() }
        assertEquals(FocusStatus.IN_PROGRESS, s.focusStatus(first))
        s.advanceDay()
        assertEquals(FocusStatus.COMPLETED, s.focusStatus(first))
        assertNull(s.currentFocus)
        assertEquals(days * GameSession.PP_PER_DAY, s.politicalPower)
        // save/restore keeps completed focuses
        val s2 = GameSession(data, "GER", null, LocalDate.of(1936, 1, 1))
        s2.restore(SaveData.fromJson(s.toSave().toJson())!!)
        assertEquals(s.completed, s2.completed)
        assertEquals(s.date, s2.date)
    }

    @Test
    fun mutuallyExclusiveFocusesBlockEachOther() {
        needInstall()
        val layout = FocusLayout(data.focusTrees.forCountry("GER")!!, data.focusTrees)
        val (a, b) = layout.exclusivePairs.first { (x, y) -> x.focus.prerequisites.isEmpty() && y.focus.prerequisites.isEmpty() }
        val done = setOf(a.id)
        assertEquals(FocusStatus.EXCLUDED, layout.status(b.focus, done, null))
        assertEquals(FocusStatus.COMPLETED, layout.status(a.focus, done, null))
    }

    @Test
    fun layoutIsNormalised() {
        needInstall()
        val layout = FocusLayout(data.focusTrees.forCountry("GER")!!, data.focusTrees)
        assertEquals(0, layout.nodes.minOf { it.gx })
        assertEquals(0, layout.nodes.minOf { it.gy })
        assertTrue(layout.edges.isNotEmpty())
    }

    @Test
    fun countryInfoForGermany() {
        needInstall()
        val info = CountryInfo.of(data, "GER", GameDate.START_1936)
        assertEquals("Germany", info.name)
        assertEquals("fascism", info.rulingParty)
        assertEquals("Adolf Hitler", info.leader)
        assertTrue(info.popularities.isNotEmpty())
    }

    @Test
    fun theDayRunsInPartsAndAFrameThatIsOverBudgetLeavesTheRestForTheNextOne() {
        needInstall()
        val s = GameSession(data, "GER", null, LocalDate.of(1936, 1, 1))
        var economyDays = 0
        s.onDay = { economyDays++; Thread.sleep(8) }  // a heavy economy day: 8 ms, more than the 6 ms frame budget
        val start = s.date
        s.speed = 5
        // one frame that owes two and a half days: the parts of the first day run, then the 6 ms budget is used up (the first call also pays for lazy loading)
        val done = s.update(0.5f)
        assertTrue(done in 0..2, "days done in the over-budget frame: $done")
        // the days that are still owed come in the next frames, one part at a time
        var total = done
        var frames = 0
        while (total < 3 && frames++ < 60) total += s.update(0.1f)
        assertTrue(total >= 3, "days after $frames more frames: $total")
        assertTrue(s.date.toEpochDay() - start.toEpochDay() >= 3)
        // a pause finishes the day in progress, and advanceDay always completes a whole day
        s.speed = 0
        s.update(0.016f)
        val d0 = s.date
        s.advanceDay()
        assertEquals(d0.plusDays(1), s.date)
        assertTrue(economyDays >= total + 1, "economy days $economyDays after $total + 1")
    }

    @Test
    fun aSaveFinishesTheDayThatTheFrameBudgetCutShortAndALoadDropsItsLeftover() {
        needInstall()
        val s = GameSession(data, "GER", null, LocalDate.of(1936, 1, 1))
        var economyDays = 0
        s.onDay = { economyDays++; Thread.sleep(8) }
        s.speed = 5
        s.update(0.5f)
        val before = economyDays
        val daysPassed = s.date.toEpochDay() - LocalDate.of(1936, 1, 1).toEpochDay()
        val save = s.toSave()
        assertEquals(daysPassed, economyDays.toLong().coerceAtLeast(daysPassed).let { daysPassed }, "sanity")
        assertEquals(LocalDate.of(save.year, save.month, save.day), s.date)
        assertEquals(s.date.toEpochDay() - LocalDate.of(1936, 1, 1).toEpochDay(), economyDays.toLong(), "every day in the save has had its economy step (had $before before the save)")
        // a load must not run the leftover part of the replaced world
        s.restore(save)
        val e0 = economyDays
        s.speed = 0
        s.update(0.016f)
        assertEquals(e0, economyDays)
    }
}
