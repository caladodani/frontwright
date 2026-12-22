package io.cwmobile.flow

import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameData
import io.cwmobile.game.GameSession
import io.cwmobile.game.SaveData
import io.cwmobile.game.SwitchCountry
import io.cwmobile.gui.IdeaTip
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The game-flow state on a real session (needs the game install; skipped without it). */
class FlowSessionTest {
    private val root = DataRoot.fromSystemProperty()
    private val data by lazy { GameData(root) }
    private fun need() = assumeTrue(root.isValid, "Game install not present; skipping")

    @Test fun sessionKeepsLogHistoryWarsEndFlagsAndPlayTimeAcrossSaveAndLoad() {
        need()
        val s = GameSession(data, "GER", null, LocalDate.of(1936, 1, 1))
        s.flow.log.add(100, "Battle for Warsaw won by the attacker")
        s.flow.history.offer(LedgerSample(100, 30, 1_000_000, 35, 28, 10, 24, 12.0, 55, false))
        s.flow.end.defeatContinued = true
        s.playSeconds = 3725.0
        val back = SaveData.fromJson(s.toSave().toJson())!!
        assertEquals(3725L, back.playSeconds)
        val s2 = GameSession(data, "GER", null, LocalDate.of(1936, 1, 1))
        s2.restore(back)
        assertEquals(3725.0, s2.playSeconds)
        assertEquals("Battle for Warsaw won by the attacker", s2.flow.log.entries.single().text)
        assertEquals(30, s2.flow.history.samples.single().divisions)
        assertTrue(s2.flow.end.defeatContinued)
        // a save from before the flow state existed restores to an empty log and keeps the player's fields
        val old = SaveData.fromJson("""{"version":1,"tag":"GER","year":1936,"month":3,"day":9,"politicalPower":12.5,"completed":[]}""")!!
        val s3 = GameSession(data, "GER", null, LocalDate.of(1936, 1, 1))
        s3.flow.log.add(1, "stale")
        s3.restore(old)
        assertTrue(s3.flow.log.entries.isEmpty()); assertEquals(0.0, s3.playSeconds)
    }

    @Test fun switchingToAnotherCountryGivesThatCountryItsOwnPlayerFields() {
        need()
        val s = GameSession(data, "GER", null, LocalDate.of(1936, 1, 1))
        s.fx.state("POL"); s.fx.state("GER")  // both countries' script state exists
        s.fx.addPp("POL", 77.0)
        s.flow.log.add(5, "kept line")
        val sw = SwitchCountry.relabel(s.toSave(), "POL", s.fx.state("POL").pp)  // the live pp: an AI country that changed in no other way is not in the save
        val p = GameSession(data, "POL", null, LocalDate.of(1936, 1, 1))
        p.restore(sw)
        assertEquals("POL", p.playerTag)
        assertEquals(s.fx.state("POL").pp, p.politicalPower, 1e-6)
        assertEquals("kept line", p.flow.log.entries.single().text)
        assertTrue(p.fx.state("GER").exists)
    }

    @Test fun alertCollectorReadsARealSessionWithoutTheUnitWorld() {
        need()
        val s = GameSession(data, "GER", null, LocalDate.of(1936, 1, 1))
        val c = AlertCollector(s, { null }, { null })
        val f = c.collect()
        assertTrue(f.hasFocusTree && f.focusAvailable && !f.focusActive)
        var done: AlertFacts? = null
        var guard = 0
        while (done == null && guard++ < 10_000) done = c.advanceDecisions(2_000_000L)
        assertTrue(done === f)
        val ids = AlertRules.evaluate(f).map { it.id }
        assertTrue(AlertId.NO_FOCUS in ids)
        // with a focus running the alert is gone
        val first = s.layout!!.nodes.first { s.focusStatus(it) == io.cwmobile.game.FocusStatus.AVAILABLE }
        assertTrue(s.startFocus(first.id))
        val f2 = c.collect()
        while (c.advanceDecisions(2_000_000L) == null) { }
        assertTrue(AlertId.NO_FOCUS !in AlertRules.evaluate(f2).map { it.id })
    }

    @Test fun ideaTipsUseTheGamesOwnNamesAndColourByEffect() {
        need()
        assertEquals("+50%", IdeaTip.valueText("ideology_drift_defense", 0.5))
        assertEquals("+0.50", IdeaTip.valueText("political_power_gain", 0.5))
        assertTrue(IdeaTip.lowerIsBetter("training_time_factor") && IdeaTip.lowerIsBetter("production_cost_max") && !IdeaTip.lowerIsBetter("stability_factor"))
        // German national spirit at the 1936 start: a description line and at least one modifier line from the user's own ideas
        val spirit = io.cwmobile.data.Politics.ideasOf(data, "GER", io.cwmobile.data.GameDate.START_1936).first { data.ideas[it]?.category == "country" }
        val tip = IdeaTip.of(data, spirit)
        assertTrue(tip.startsWith("§Y"), tip)
        assertTrue(tip.contains("§G") || tip.contains("§R"), tip)
        assertEquals("Political Power Gain", IdeaTip.nameOf(data, "political_power_factor"))
    }
}
