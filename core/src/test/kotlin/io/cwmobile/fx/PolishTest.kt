package io.cwmobile.fx

import io.cwmobile.data.GameDate
import io.cwmobile.economy.EconomyTest
import io.cwmobile.game.SaveData
import io.cwmobile.game.Tri
import io.cwmobile.map.CounterPick
import io.cwmobile.map.ViewClamp
import io.cwmobile.script.ScriptParser
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Polish pass: NOT as NOR, unknown triggers, pending live events in saves, ai_will_do modifiers, factions, view and tap rules. */
class PolishTest {
    private fun env(): EconomyTest.Env? {
        val e = EconomyTest.shared() ?: return null
        e.sim.listener = null; e.sim.reset(); e.model.applyDate(e.date); e.eco.reset(e.world)
        return e
    }
    private fun need(): EconomyTest.Env { val e = env(); assumeTrue(e != null, "Game install not present; skipping"); return e!! }
    private fun world(e: EconomyTest.Env, tag: String = "GER"): FxWorld {
        val fx = FxWorld(e.data, tag) { e.date }
        fx.host = MapHost(e.model, { e.eco }, { e.sim })
        fx.setDate(LocalDate.of(1936, 1, 1))
        return fx
    }
    @org.junit.jupiter.api.AfterEach
    fun cleanShared() { EconomyTest.shared()?.let { it.eco.modifiers = { emptyMap() }; it.sim.listener = null; it.sim.reset(); it.eco.reset(it.world) } }

    private fun script(text: String) = ScriptParser.parse(text).root
    private fun focus(body: String) = io.cwmobile.data.Focus("t", 0, 0, null, emptyList(), emptyList(), 10.0, null, script(body))

    @Test
    fun notWithSeveralChildrenIsNor() {
        val e = need(); val fx = world(e)
        val c = fx.conditions
        assertEquals(Tri.FALSE, c.eval(script("NOT = { tag = GER tag = FRA }"), Scope("GER")), "one child true -> NOT is false")
        assertEquals(Tri.TRUE, c.eval(script("NOT = { tag = FRA tag = ENG }"), Scope("GER")))
        assertEquals(Tri.FALSE, c.eval(script("NOT = { tag = FRA tag = GER }"), Scope("GER")), "a NAND would say true here")
        assertEquals(Tri.TRUE, c.eval(script("NAND = { tag = GER tag = FRA }"), Scope("GER")))
    }

    @Test
    fun unknownTriggersAreFalseButLenientCanSeeUnknown() {
        val e = need(); val fx = world(e)
        val c = fx.conditions
        assertEquals(Tri.UNKNOWN, c.eval(script("some_trigger_nobody_wrote = yes"), Scope("GER")))
        assertEquals(Tri.UNKNOWN, c.eval(script("NOT = { some_trigger_nobody_wrote = yes }"), Scope("GER")), "NOT of unknown must not become true")
        assertEquals(Tri.UNKNOWN, c.evalLenient(script("some_trigger_nobody_wrote = yes"), Scope("GER")))
        assertTrue((fx.unsupportedTriggers["some_trigger_nobody_wrote"] ?: 0) >= 1)
    }

    @Test
    fun pendingLiveEventsSurviveASave() {
        val e = need(); val fx = world(e)
        fx.popups.add(LiveEvent("germany.1", "GER", null))
        fx.pendingProvider = { listOf(LiveEvent("germany.2", "GER", "FRA")) }
        val back = SaveData.fromJson(SaveData("GER", null, 1936, 1, 1, 0.0, emptyList(), null, 0, 3, fx = fx.toSave()).toJson())!!
        assertEquals(listOf("germany.2", "germany.1"), back.fx!!.pending.map { it.id })
        val fx2 = world(e)
        fx2.restore(back.fx)
        assertEquals(listOf("germany.2", "germany.1"), fx2.popups.map { it.id })
        assertEquals("FRA", fx2.popups.first().from)
    }

    @Test
    fun aiWillDoModifiersApplyFactorAndAdd() {
        val e = need(); val fx = world(e)
        fun w(body: String) = fx.aiWeight(focus(if (body.isEmpty()) "" else "ai_will_do = { $body }"), "GER")
        assertEquals(1.0, w(""), 1e-9)
        assertEquals(10.0, w("base = 10"), 1e-9)
        assertEquals(5.0, w("base = 10 modifier = { factor = 0.5 tag = GER }"), 1e-9)
        assertEquals(10.0, w("base = 10 modifier = { factor = 0.5 tag = FRA }"), 1e-9, "false modifier skipped")
        assertEquals(30.0, w("base = 10 modifier = { add = 20 tag = GER } modifier = { factor = 0 tag = FRA }"), 1e-9)
        assertEquals(0.0, w("factor = 0"), 1e-9)
    }

    @Test
    fun factionOpsAndHelpers() {
        val f = Factions()
        f.create("GER", "Axis"); assertTrue(f.add("GER", "ITA")); assertTrue(f.add("GER", "HUN"))
        assertFalse(f.add("SOV", "MON"), "no faction led by SOV yet")
        assertTrue(f.isLeader("GER")); assertTrue(f.sameFaction("ITA", "HUN")); assertFalse(f.sameFaction("ITA", "FRA"))
        f.setOverlord("SLO", "GER")
        val subjects = { t: String -> f.overlords.filterValues { it == t }.keys }
        assertEquals(setOf("GER", "HUN", "SLO"), f.defensiveHelpers("ITA", { f.overlords[it] }, subjects), "faction mates and their puppets help; the defender itself is not listed")
        assertTrue("GER" in f.defensiveHelpers("SLO", { f.overlords[it] }, subjects), "a puppet's war brings its overlord")
        val c = f.copy(); c.remove("HUN"); assertTrue(f.factionOf("HUN") != null, "a copy is independent")
        f.remove("GER"); assertEquals("ITA", f.factionOf("HUN")!!.leader)
    }

    @Test
    fun historyScriptsAreCollected() {
        val ops = ArrayList<Factions.Companion.Op>()
        Factions.collect(script("""
            create_faction_from_template = faction_template_axis
            add_to_faction = GER
            if = { limit = { OR = { has_dlc = "A" has_dlc = "B" } } set_autonomy = { target = SLO autonomous_state = autonomy_puppet } }
            set_autonomy = { target = FOO autonomous_state = autonomy_free }
            GER = { add_to_faction = ITA }
        """), "GER", ops)
        val f = Factions.fromOps(ops)
        assertEquals(setOf("GER", "ITA"), f.membersOf("GER"))
        assertEquals(mapOf("SLO" to "GER"), f.overlords)
    }

    @Test
    fun realHistoryGivesTheMajorFactions() {
        val e = need()
        val f = Factions.fromHistory(e.data.root, GameDate.START_1936)
        assertTrue(f.isLeader("GER") && f.isLeader("ENG") && f.isLeader("SOV"), "Axis, Allies and Comintern exist at the 1936 start")
        assertTrue(f.sameFaction("ENG", "CAN") && f.sameFaction("SOV", "MON"))
        assertEquals("ENG", f.overlords["RAJ"] ?: f.overlords["MAL"], "British subjects")
        val fx = world(e)
        assertEquals(Tri.TRUE, fx.conditions.eval(script("is_in_faction = yes is_faction_leader = yes"), Scope("GER")))
        assertEquals(Tri.FALSE, fx.conditions.eval(script("is_in_faction_with = FRA"), Scope("SOV")))
        fx.effects.run(script("add_to_faction = SWE"), Scope("GER"))
        assertTrue(fx.factions.sameFaction("GER", "SWE"))
        assertTrue("GER" in fx.defensiveHelpers("SWE"))
        val back = SaveData.fromJson(SaveData("GER", null, 1936, 1, 1, 0.0, emptyList(), null, 0, 3, fx = fx.toSave()).toJson())!!
        val fx2 = world(e); fx2.restore(back.fx)
        assertTrue(fx2.factions.sameFaction("GER", "SWE"))
    }

    @Test
    fun counterPickPrefersTheProvinceInDenseClusters() {
        // two overlapping 40x30 counters, the second one on top
        val xs = floatArrayOf(100f, 110f); val ys = floatArrayOf(100f, 105f)
        assertEquals(1, CounterPick.choose(115f, 108f, xs, ys, 40f, 30f, false), "plain pick takes the topmost")
        assertEquals(-1, CounterPick.choose(115f, 108f, xs, ys, 40f, 30f, true), "overlap near an edge: province")
        assertEquals(1, CounterPick.choose(130f, 120f, xs, ys, 40f, 30f, true), "centre of the top counter")
        assertEquals(0, CounterPick.choose(102f, 101f, xs, ys, 40f, 30f, true), "only the lower counter here")
        assertEquals(0, CounterPick.choose(95f, 115f, xs, ys, 40f, 30f, true), "slightly outside a lone counter still hits it")
        assertEquals(-1, CounterPick.choose(400f, 400f, xs, ys, 40f, 30f, true))
    }

    @Test
    fun viewNeverShowsOutsideTheMapVertically() {
        assertEquals(1000f, ViewClamp.y(0f, 2000f, 2000f), "view as tall as the map: centred")
        assertEquals(1000f, ViewClamp.y(1900f, 2400f, 2000f), "taller view: centred")
        assertEquals(500f, ViewClamp.y(10f, 1000f, 2000f), "bottom edge of the view at the map edge")
        assertEquals(1500f, ViewClamp.y(1999f, 1000f, 2000f))
        assertEquals(800f, ViewClamp.y(800f, 1000f, 2000f))
    }

    @Test
    fun factionEdgeCases() {
        val f = Factions()
        f.create("GER", "Axis"); f.add("GER", "ITA"); f.add("GER", "JAP")
        f.remove("GER") // leader leaves: the next member leads
        assertEquals("ITA", f.factionOf("JAP")!!.leader)
        assertTrue(f.factionOf("GER") == null)
        f.remove("JAP") // one member left: the faction ends
        assertTrue(f.factionOf("ITA") == null && f.all().isEmpty())
        assertFalse(f.add("XXX", "YYY"), "adding to a country without a faction fails")
        f.remove("NOPE"); f.dismantle("NOPE") // unknown tags are harmless
        // a leader founding a second faction leaves the first
        f.create("ENG", null); f.add("ENG", "FRA"); f.create("FRA", "Allies2")
        assertEquals(1, f.all().count { "FRA" in it.members })
        // copy is independent
        val c = f.copy(); c.remove("FRA"); assertTrue(f.factionOf("FRA") != null)
        // load round trip
        val g = Factions(); g.load(f.all().map { Triple(it.name, it.leader, it.members.toList()) })
        assertEquals(f.all().map { it.leader to it.members.toList() }, g.all().map { it.leader to it.members.toList() })
    }
}
