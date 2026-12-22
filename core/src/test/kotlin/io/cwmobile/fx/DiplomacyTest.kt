package io.cwmobile.fx

import io.cwmobile.economy.EconomyTest
import io.cwmobile.game.SaveData
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Diplomacy and politics rules over the user's real data (skipped without the install; set CW_DATA_ROOT). */
class DiplomacyTest {
    private fun need(): EconomyTest.Env {
        val e = EconomyTest.shared()
        assumeTrue(e != null, "Game install not present; skipping")
        e!!.sim.listener = null; e.sim.reset(); e.model.applyDate(e.date); e.eco.reset(e.world)
        return e
    }

    private fun world(e: EconomyTest.Env, tag: String = "GER"): FxWorld {
        val fx = FxWorld(e.data, tag) { e.date }
        fx.host = MapHost(e.model, { e.eco }, { e.sim })
        fx.setDate(LocalDate.of(1936, 1, 1))
        e.eco.modifiers = { fx.mods(it) }
        fx.syncEconomyAll()
        fx.bindSim(e.sim)
        fx.peace.holdForPlayer = false
        fx.dip.ai.enabled = false
        fx.dip.aiJustify = false
        return fx
    }

    private fun pass(fx: FxWorld, days: Int) { repeat(days) { fx.setDate(fx.date.plusDays(1)); fx.dip.daily() } }

    @Test
    fun justifyTakesDaysAndPoliticalPowerThenWarCanBeDeclared() {
        val e = need(); val fx = world(e)
        fx.state("GER").pp = 100.0
        val no = fx.dip.canDeclare("GER", "POL")
        assertFalse(no.ok); assertTrue(no.message.contains("war goal"))
        val c = fx.dip.startJustify("GER", "POL")
        assertTrue(c.ok, c.message)
        assertTrue(c.days >= 10, "days ${c.days}")
        assertTrue(c.cost > 0.0)
        // the days come from the wargoal type of the real data: (200 + 50) / 8 = 32 unless an idea shortens it
        assertTrue(fx.dip.goalTypes.containsKey("take_state"))
        assertFalse(fx.dip.startJustify("GER", "POL").ok, "no second justification")
        val pp0 = fx.state("GER").pp
        pass(fx, c.days - 1)
        assertFalse(fx.dip.hasWargoal("GER", "POL"))
        assertEquals(pp0 - c.cost * (c.days - 1), fx.state("GER").pp, 1e-6)
        pass(fx, 1)
        assertTrue(fx.dip.hasWargoal("GER", "POL"))
        assertFalse(fx.dip.isJustifying("GER", "POL"))
        val d = fx.dip.declareWar("GER", "POL")
        assertTrue(d.ok, d.message)
        assertTrue(e.sim.wars.atWar("GER", "POL"))
        assertFalse(fx.dip.hasWargoal("GER", "POL"), "the goal is used up")
    }

    @Test
    fun justificationPausesWithoutPoliticalPower() {
        val e = need(); val fx = world(e)
        fx.state("GER").pp = 0.0
        assertFalse(fx.dip.startJustify("GER", "POL").ok)
        fx.state("GER").pp = 1.0
        val c = fx.dip.startJustify("GER", "POL"); assertTrue(c.ok)
        fx.state("GER").pp = 0.0
        pass(fx, 3)
        assertEquals(0, fx.dip.justification("GER", "POL")!!.done)
    }

    @Test
    fun declaringWithoutGoalOnlyWhileAlreadyAtWar() {
        val e = need(); val fx = world(e)
        assertFalse(fx.dip.canDeclare("GER", "CZE").ok)
        fx.dip.grantGoal("GER", "POL")
        assertTrue(fx.dip.declareWar("GER", "POL").ok)
        val c = fx.dip.canDeclare("GER", "CZE")
        assertTrue(c.ok, c.message)
        assertFalse(fx.dip.declareWar("GER", "POL").ok, "already at war")
    }

    @Test
    fun ideologyRulesFromTheGameFilesLimitDemocracies() {
        val e = need(); val fx = world(e)
        fx.state("FRA").pp = 100.0
        // FRA is democratic: it may only justify against a threat, and never against its own ideology group
        assertEquals("democratic", fx.dip.group("FRA"))
        assertFalse(fx.dip.rule("FRA", "can_declare_war_on_same_ideology", true))
        assertTrue(fx.dip.rule("GER", "can_declare_war_on_same_ideology", true))
        val ge = fx.dip.canJustify("FRA", "GER")
        assertFalse(ge.ok, "GER is no threat yet"); assertTrue(ge.message.contains("threat"))
        fx.dip.grantGoal("GER", "POL")
        assertTrue(fx.dip.isThreat("GER"))
        assertTrue(fx.dip.canJustify("FRA", "GER").ok)
        val same = fx.dip.group("BEL")
        if (same == "democratic") assertFalse(fx.dip.canJustify("FRA", "BEL").ok)
    }

    @Test
    fun guaranteeCostsScaleAndGuarantorJoinsTheDefensiveWar() {
        val e = need(); val fx = world(e)
        fx.state("ENG").pp = 200.0
        val c1 = fx.dip.guarantee("ENG", "POL")
        assertTrue(c1.ok, c1.message)
        assertEquals(15.0, c1.cost, 1e-9)
        assertEquals(185.0, fx.state("ENG").pp, 1e-9)
        assertEquals(30.0, fx.dip.guaranteeCost("ENG"), 1e-9)
        assertFalse(fx.dip.guarantee("ENG", "POL").ok, "twice")
        assertFalse(fx.dip.guarantee("ENG", "ENG").ok)
        fx.dip.grantGoal("GER", "POL")
        assertTrue(fx.dip.declareWar("GER", "POL").ok)
        assertTrue(e.sim.wars.atWar("ENG", "GER"), "the guarantor joins the war on the side of Poland")
        assertTrue(e.sim.wars.sameSide("ENG", "POL"))
        // the war ends the guarantee of someone who attacks the guaranteed country, and the pair never guarantees while at war
        assertFalse(fx.dip.canGuarantee("GER", "ENG").ok)
    }

    @Test
    fun guaranteeOfAnotherIdeologyNeedsTheRule() {
        val e = need(); val fx = world(e)
        fx.state("GER").pp = 100.0
        assertEquals("fascism", fx.dip.group("GER"))
        val other = if (fx.dip.group("POL") != "fascism") "POL" else "CZE"
        val c = fx.dip.canGuarantee("GER", other)
        assertFalse(c.ok); assertTrue(c.message.contains("ideology"))
    }

    @Test
    fun invitationAndAskToJoinFollowTheSimplifiedRule() {
        val e = need(); val fx = world(e)
        fx.factions.create("GER", "Axis")
        assertTrue(fx.dip.invite("GER", "ITA").ok == (fx.dip.group("ITA") == "fascism"))
        val dem = fx.dip.invite("GER", "FRA")
        assertFalse(dem.ok, dem.message)
        assertFalse(fx.dip.invite("ENG", "ITA").ok, "ENG leads no faction")
        // asking to join: a country of the leader's ideology gets in
        val fascist = listOf("SPR", "SPA", "ITA", "HUN", "ROM").firstOrNull { fx.dip.group(it) == "fascism" && fx.factions.factionOf(it) == null }
        if (fascist != null) assertTrue(fx.dip.askToJoin(fascist, "GER").ok)
        assertFalse(fx.dip.askToJoin("FRA", "GER").ok)
    }

    @Test
    fun militaryAccessLetsDivisionsEnterAndEndsWithWar() {
        val e = need(); val fx = world(e)
        val g = e.world.graph
        val province = e.sim.territory.ownedProvinces("ITA").firstOrNull { g.canEnter(it) }
        assumeTrue(province != null, "no Italian land province")
        // before: no access
        assertFalse(e.sim.canEnter("GER", province!!))
        val r = fx.dip.requestAccess("GER", "ITA")
        assertEquals(fx.dip.group("GER") == fx.dip.group("ITA"), r.ok, r.message)
        if (r.ok) {
            assertTrue(fx.dip.hasAccess("GER", "ITA")); assertFalse(fx.dip.hasAccess("ITA", "GER"))
            assertTrue(e.sim.canEnter("GER", province))
            fx.dip.revokeAccess("ITA", "GER")
            assertFalse(e.sim.canEnter("GER", province))
        }
        // factions share access
        fx.factions.create("GER", null); fx.factions.add("GER", "ITA")
        assertTrue(fx.dip.hasAccess("GER", "ITA") && fx.dip.hasAccess("ITA", "GER"))
        assertTrue(e.sim.canEnter("GER", province))
    }

    @Test
    fun advisorsAreHiredForPoliticalPowerAndTheirTraitsApply() {
        val e = need(); val fx = world(e)
        fx.state("GER").pp = 1000.0
        val pool = fx.dip.advisorPool("GER")
        assertTrue(pool.isNotEmpty(), "GER has advisors in the real files")
        val withMod = pool.firstOrNull { v ->
            v.available && v.advisor.slot == "political_advisor" && v.advisor.traits.isNotEmpty() &&
                run { val m = HashMap<String, Double>(); fx.dip.advisorsOf("GER"); io.cwmobile.data.Advisors.numericModifiers(io.cwmobile.data.Advisors.traits(e.data.root)[v.advisor.traits[0]], m); m.isNotEmpty() }
        }
        assertNotNull(withMod, "an available political advisor with a modifying trait")
        val before = HashMap(fx.mods("GER"))
        val pp0 = fx.state("GER").pp
        val h = fx.dip.hire("GER", withMod!!.advisor.id)
        assertTrue(h.ok, h.message)
        assertEquals(pp0 - withMod.cost, fx.state("GER").pp, 1e-9)
        val after = fx.mods("GER")
        val m = HashMap<String, Double>(); io.cwmobile.data.Advisors.numericModifiers(io.cwmobile.data.Advisors.traits(e.data.root)[withMod.advisor.traits[0]], m)
        val key = m.keys.first { it != "sprite" }
        assertEquals((before[key] ?: 0.0) + m[key]!!, after[key] ?: 0.0, 1e-9)
        assertTrue(fx.dip.isHired("GER", withMod.advisor))
        assertFalse(fx.dip.hire("GER", withMod.advisor.id).ok, "twice")
        assertTrue(fx.dip.dismiss("GER", withMod.advisor.id).ok)
        assertEquals(before[key] ?: 0.0, fx.mods("GER")[key] ?: 0.0, 1e-9)
    }

    @Test
    fun advisorSlotsAreLimitedAndPriceNeedsPower() {
        val e = need(); val fx = world(e)
        fx.state("GER").pp = 1000.0
        val avail = fx.dip.advisorPool("GER").filter { it.available && it.advisor.slot == "political_advisor" }
        assumeTrue(avail.size >= 2, "need two political advisors")
        assertTrue(fx.dip.hire("GER", avail[0].advisor.id).ok)
        // the 1936 pool has fewer hireable political advisors than slots (the inner circle is `visible = { always = no }`): the other slots are filled
        // directly with advisors that cannot be hired now
        val cap = fx.dip.slotCapacity("political_advisor")
        val fillers = fx.dip.advisorsOf("GER").filter { a -> a.slot == "political_advisor" && avail.none { it.advisor.id == a.id } }.take(cap - 1)
        assumeTrue(fillers.size == cap - 1, "need advisors to fill the slots")
        fx.state("GER").ideas.addAll(fillers.map { it.id })
        val extra = fx.dip.hire("GER", avail[1].advisor.id)
        assertFalse(extra.ok); assertTrue(extra.message.contains("slot"))
        fx.state("GER").pp = 0.0
        val military = fx.dip.advisorPool("GER").firstOrNull { it.advisor.slot != "political_advisor" && !it.hired && it.reason.contains("power") }
        if (military != null) assertFalse(fx.dip.hire("GER", military.advisor.id).ok)
    }

    @Test
    fun popularityDriftsFromModifiersAndStaysAtHundred() {
        val e = need(); val fx = world(e)
        fx.dip.preload(listOf("GER"))
        val idea = e.data.ideas.values.filter { (it.modifier?.double("fascism_drift") ?: 0.0) >= 0.2 }.firstOrNull()
        assumeTrue(idea != null)
        val before = fx.dip.polity("GER")!!.pops["fascism"]!!
        val drift0 = fx.dip.driftOf("GER", "fascism")
        fx.state("GER").ideas.add(idea!!.id); fx.state("GER").modsDirty = true
        val d = fx.dip.driftOf("GER", "fascism")
        assertEquals(drift0 + idea.modifier!!.double("fascism_drift")!!, d, 1e-9)
        pass(fx, 30)
        val p = fx.dip.polity("GER")!!
        assertTrue(p.pops["fascism"]!! > before + 3.0, "fascism ${p.pops["fascism"]} was $before")
        assertEquals(100.0, p.pops.values.sum(), 1e-6)
    }

    @Test
    fun effectsChangePopularityAndRulingParty() {
        val e = need(); val fx = world(e)
        fx.dip.preload(listOf("FRA"))
        val before = fx.dip.polity("FRA")!!.pops["communism"] ?: 0.0
        fx.effects.run(io.cwmobile.script.ScriptParser.parse("add_popularity = { ideology = communism popularity = 0.1 }").root, Scope("FRA"))
        assertTrue((fx.dip.polity("FRA")!!.pops["communism"] ?: 0.0) > before + 5.0)
        fx.effects.run(io.cwmobile.script.ScriptParser.parse("set_politics = { ruling_party = communism }").root, Scope("FRA"))
        assertEquals("communism", fx.dip.ruling("FRA"))
        assertEquals(io.cwmobile.game.Tri.TRUE, fx.conditions.eval(io.cwmobile.script.ScriptParser.parse("has_government = communism").root, Scope("FRA")))
    }

    @Test
    fun electionsFollowPopularityAndAreSuspendedInWar() {
        val e = need(); val fx = world(e)
        fx.dip.preload(listOf("ENG"))
        val p = fx.dip.polity("ENG")!!
        assertTrue(p.elections, "ENG history allows elections")
        assertEquals("democratic", p.ruling)
        fx.dip.setPopularity("ENG", "fascism", 70.0)
        // last election 1935-11-14 + 48 months: not due on 1936-01-01
        pass(fx, 5)
        assertEquals("democratic", p.ruling)
        fx.setDate(LocalDate.of(1939, 12, 1))
        fx.dip.grantGoal("ENG", "GER"); e.sim.declareWar("ENG", "GER")
        fx.dip.dailyPolitics()
        assertEquals("democratic", p.ruling, "no election during a war")
        e.sim.reset(); e.model.applyDate(e.date)
        fx.dip.dailyPolitics()
        assertEquals("fascism", p.ruling)
        assertEquals("fascism", fx.dip.group("ENG"))
    }

    @Test
    fun diplomacyAndPoliticsSurviveSaveAndLoad() {
        val e = need(); val fx = world(e)
        fx.state("GER").pp = 500.0; fx.state("ENG").pp = 500.0
        fx.dip.preload(listOf("FRA"))
        assertTrue(fx.dip.startJustify("GER", "POL").ok)
        pass(fx, 4)
        assertTrue(fx.dip.guarantee("ENG", "POL").ok)
        fx.dip.grantGoal("GER", "CZE")
        fx.dip.access.add("ITA" to "GER")
        fx.dip.addPopularity("FRA", "communism", 7.0)
        fx.dip.setRuling("FRA", "communism")
        val s = SaveData("GER", null, 1936, 1, 5, fx.politicalPower, fx.completed.toList(), null, 0, 3, fx = fx.toSave())
        val back = SaveData.fromJson(s.toJson())!!
        val fx2 = world(e)
        fx2.restore(back.fx)
        assertEquals(fx.dip.justification("GER", "POL")!!.done, fx2.dip.justification("GER", "POL")!!.done)
        assertEquals(fx.dip.justification("GER", "POL")!!.days, fx2.dip.justification("GER", "POL")!!.days)
        assertTrue(fx2.dip.isGuaranteedBy("POL", "ENG"))
        assertTrue(fx2.dip.hasWargoal("GER", "CZE"))
        assertEquals(fx.dip.goalExpiry("GER", "CZE"), fx2.dip.goalExpiry("GER", "CZE"))
        assertTrue(("ITA" to "GER") in fx2.dip.access)
        assertEquals("communism", fx2.dip.ruling("FRA"))
        assertEquals(fx.dip.polity("FRA")!!.pops["communism"]!!, fx2.dip.polity("FRA")!!.pops["communism"]!!, 1e-9)
        // an old save without the field loads with empty state
        fx2.restore(null); fx2.dip.deserialize(null)
        assertTrue(fx2.dip.guarantees.isEmpty())
    }

    @Test
    fun aiDeclaresWithItsWargoalOnTheMonthlyCheck() {
        val e = need(); val fx = world(e)
        fx.dip.grantGoal("SOV", "FIN")
        fx.dip.aiMonthly()
        assertTrue(e.sim.wars.atWar("SOV", "FIN"))
    }

    @Test
    fun aiDoesNotDeclareOnAFarStrongerSide() {
        val e = need(); val fx = world(e)
        fx.dip.grantGoal("LUX", "GER")
        fx.dip.aiMonthly()
        assertTrue(!e.sim.wars.atWar("LUX", "GER"))
    }

    @Test
    fun boostingLoadsTheTargetPoliticsSoItDrifts() {
        val e = need(); val fx = world(e)
        fx.state("GER").pp = 500.0
        val before = fx.dip.polity("FRA")!!.pops.toMap()
        assertTrue(fx.dip.toggleBoost("GER", "FRA").ok)
        pass(fx, 10)
        val after = fx.dip.polity("FRA")!!.pops
        val g = fx.dip.group("GER")!!
        assertTrue((after[g] ?: 0.0) > (before[g] ?: 0.0))
    }
}
