package io.cwmobile.flow

import io.cwmobile.data.DataRoot
import java.io.File
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class GameEndRulesTest {
    private val d = LocalDate.of(1940, 1, 1)
    private fun facts(
        date: LocalDate = d, end: LocalDate? = LocalDate.of(1949, 1, 1), cap: Boolean = false, owned: Int = 100, conf: Boolean = false,
        others: Int = 30, friends: Int = 3, days: Long = 1000,
    ) = EndFacts(date, end, cap, owned, conf, others, friends, days)

    @Test fun nothingHappensInANormalGame() {
        assertEquals(Outcome.NONE, GameEndRules.check(facts(), EndState()))
    }

    @Test fun capitulationShowsDefeatOnlyWhenNoConferenceCanGiveTheLandBack() {
        val st = EndState()
        assertEquals(Outcome.NONE, GameEndRules.check(facts(cap = true, conf = true), st))  // the conference may still return the land
        assertEquals(Outcome.CAPITULATED, GameEndRules.check(facts(cap = true), st))
        GameEndRules.markShown(Outcome.CAPITULATED, st)
        assertEquals(Outcome.NONE, GameEndRules.check(facts(cap = true), st))  // shown once
    }

    @Test fun keepWatchingSilencesTheDefeatAndOwningNothingIsAnnexation() {
        val st = EndState().also { it.defeatContinued = true }
        assertEquals(Outcome.NONE, GameEndRules.check(facts(cap = true), st))
        assertEquals(Outcome.ANNEXED, GameEndRules.check(facts(cap = true, owned = 0), EndState()))
        // a brand new game that has not loaded its land yet is never annexed
        assertEquals(Outcome.NONE, GameEndRules.check(facts(owned = 0, days = 0), EndState()))
    }

    @Test fun endDateAndWorldConquest() {
        val st = EndState()
        assertEquals(Outcome.END_DATE, GameEndRules.check(facts(date = LocalDate.of(1949, 1, 1)), st))
        GameEndRules.markShown(Outcome.END_DATE, st)
        assertEquals(Outcome.NONE, GameEndRules.check(facts(date = LocalDate.of(1950, 1, 1)), st))
        assertEquals(Outcome.NONE, GameEndRules.check(facts(date = LocalDate.of(1949, 1, 1), end = null), EndState()))
        // every independent country is a friend: conquest, but not in the first month and not while others are free
        assertEquals(Outcome.WORLD_CONQUEST, GameEndRules.check(facts(others = 5, friends = 5), EndState()))
        assertEquals(Outcome.NONE, GameEndRules.check(facts(others = 5, friends = 5, days = 10), EndState()))
        assertEquals(Outcome.NONE, GameEndRules.check(facts(others = 5, friends = 4), EndState()))
        assertEquals(Outcome.WORLD_CONQUEST, GameEndRules.check(facts(others = 0, friends = 0), EndState()))
        // a capitulated player does not win; the defeat comes first
        assertEquals(Outcome.CAPITULATED, GameEndRules.check(facts(cap = true, others = 0, friends = 0, date = LocalDate.of(1950, 1, 1)), EndState()))
    }

    @Test fun endDateComesFromTheGamesOwnDefines() {
        val root = DataRoot(System.getenv("CW_DATA_ROOT")?.let { File(it) } ?: return)
        if (!root.isValid) return
        assertEquals(LocalDate.of(1949, 1, 1), GameEndRules.endDate(root))
    }

    @Test fun successorsExcludeTheCapitulatedAndPutFriendsFirst() {
        fun row(t: String, states: Int, civ: Int) = CountryRow(t, 10, 0, 1.0, 0.0, 0, civ, 0, 0, states, 0, false)
        val rows = listOf(row("GER", 24, 35), row("FRA", 30, 40), row("ITA", 20, 20), row("POL", 0, 10), row("ENG", 50, 90), row("SOV", 90, 60))
        val out = GameEndRules.successors(rows, setOf("SOV"), "GER", setOf("ITA"))
        assertEquals(listOf("ITA", "ENG", "FRA"), out.map { it.tag })  // friends first, then by industry; GER (lost), POL (no land) and SOV (capitulated) are out
    }
}

class LedgerCalcTest {
    private fun row(t: String, div: Int = 0, civ: Int = 0, cas: Double = 0.0) = CountryRow(t, div, 0, 0.5, cas, 0, civ, 0, 0, 1, 0, false)

    @Test fun topKeepsThePlayerInTheListWithItsRank() {
        val rows = (1..20).map { row("C$it", div = 100 - it) } + row("ME", div = 50)
        val (top, rank) = LedgerCalc.top(rows, RankBy.DIVISIONS, 5, "ME")
        assertEquals(5, top.size); assertTrue(top.any { it.tag == "ME" })
        assertEquals(1 + rows.count { it.divisions > 50 }, rank)
        assertEquals("C1", top[0].tag)
        val (top2, rank2) = LedgerCalc.top(rows, RankBy.DIVISIONS, 25, "ME")
        assertEquals(21, top2.size); assertEquals(rank, rank2)
    }

    @Test fun zeroValuesAreNotRankedUnlessItIsThePlayer() {
        val rows = listOf(row("A", cas = 5.0), row("B"), row("ME"))
        val (top, rank) = LedgerCalc.top(rows, RankBy.CASUALTIES, 10, "ME")
        assertEquals(listOf("A", "ME"), top.map { it.tag }); assertEquals(2, rank)
    }

    @Test fun collectOfNothingIsEmptyAndSamplesCopyTheRow() {
        assertTrue(LedgerCalc.collect(null, null, null, emptyMap(), null).isEmpty())
        val s = LedgerCalc.sample(77, CountryRow("GER", 30, 2, 0.9, 120.0, 5000, 35, 28, 10, 24, 55, true))
        assertEquals(77L, s.epochDay); assertEquals(30, s.divisions); assertEquals(73, s.civ + s.mil + s.dock); assertTrue(s.atWar); assertEquals(120.0, s.casualties)
    }

    @Test fun collectCountsStatesPerOwnerFromTheMap() {
        val rows = LedgerCalc.collect(null, null, null, mapOf(1 to "GER", 2 to "GER", 3 to "FRA", 4 to null), null).associateBy { it.tag }
        assertEquals(2, rows["GER"]!!.states); assertEquals(1, rows["FRA"]!!.states)
        assertNotNull(rows["GER"]); assertFalse(rows.containsKey("null"))
    }
}
