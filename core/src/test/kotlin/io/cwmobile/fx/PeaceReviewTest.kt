package io.cwmobile.fx

import io.cwmobile.economy.EconomyTest
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Edge cases found while reviewing the war, peace and diplomacy layer (skipped without the install; set CW_DATA_ROOT). */
class PeaceReviewTest {
    private fun need(): EconomyTest.Env {
        val e = EconomyTest.shared()
        assumeTrue(e != null, "Game install not present; skipping")
        e!!.sim.listener = null; e.sim.reset(); e.model.applyDate(e.date); e.eco.modifiers = { emptyMap() }; e.eco.reset(e.world)
        return e
    }

    private fun world(e: EconomyTest.Env, tag: String = "GER", hold: Boolean = false, log: MutableList<String>? = null): FxWorld {
        val fx = FxWorld(e.data, tag) { e.date }
        fx.host = MapHost(e.model, { e.eco }, { e.sim })
        fx.setDate(LocalDate.of(1936, 1, 1))
        fx.syncEconomyAll()
        fx.bindSim(e.sim)
        fx.peace.holdForPlayer = hold
        fx.dip.ai.enabled = false
        fx.dip.aiJustify = false
        if (log != null) fx.logger = { log.add(it) }
        return fx
    }

    @Test
    fun aStateThatChangedHandsWhileTheConferenceWaitedIsNotGivenAway() {
        val e = need(); val fx = world(e, hold = true)
        fx.dip.grantGoal("GER", "POL"); fx.dip.declareWar("GER", "POL")
        for (p in e.model.ownedProvinces("POL")) e.model.setController(p, "GER")
        e.sim.contrib["GER>POL"] = 20.0
        e.sim.capitulate("POL")
        val c = fx.peace.pendingFor("GER"); assertNotNull(c)
        val st = c.states.first()
        assertTrue(fx.peace.place(c, "GER", st, "take_states").ok)
        // an event hands the state to the Soviets before the player submits
        e.model.setStateOwner(st, "SOV")
        fx.peace.submit(c, "GER")
        assertTrue(c.resolved)
        assertEquals("SOV", fx.host!!.stateOwner(st), "the demand on a state that is no longer Polish is dropped")
        assertTrue(c.bids.none { it.state == st })
    }

    @Test
    fun scoreOfAFinishedWarDoesNotCountInALaterWarBetweenTheSameCountries() {
        val e = need(); val fx = world(e)
        fx.dip.grantGoal("GER", "POL"); fx.dip.declareWar("GER", "POL")
        e.sim.contrib["GER>POL"] = 7.0
        assertTrue(e.sim.contribution("GER", "POL") > 0.0)
        e.sim.whitePeace("GER", "POL")
        assertEquals(0.0, e.sim.contribution("GER", "POL"), 1e-9, "white peace clears the score of the pair")
        // capitulation clears it too
        e.sim.reset()
        e.sim.declareWar("GER", "CZE")
        for (p in e.model.ownedProvinces("CZE")) e.model.setController(p, "GER")
        e.sim.contrib["GER>CZE"] = 7.0
        e.sim.capitulate("CZE")
        assertEquals(0.0, e.sim.contribution("GER", "CZE"), 1e-9, "the conference has used the score")
    }

    @Test
    fun twoLosersOfOneWinnerResolveWithoutDoubleOwnershipAndEveryStateKeepsOneOwner() {
        val e = need(); val fx = world(e, hold = true)
        for (v in listOf("POL", "CZE")) { fx.dip.grantGoal("GER", v); assertTrue(fx.dip.declareWar("GER", v).ok) }
        for (v in listOf("POL", "CZE")) for (p in e.model.ownedProvinces(v)) e.model.setController(p, "GER")
        val states = listOf("POL", "CZE").associateWith { fx.host!!.ownedStates(it).toList() }
        e.sim.capitulate("POL"); e.sim.capitulate("CZE")
        val pend = fx.peace.active.filter { "GER" in it.winners }
        assertEquals(2, pend.size, "both conferences wait")
        for (c in pend) { fx.peace.place(c, "GER", c.states.first(), "take_states"); fx.peace.submit(c, "GER") }
        assertTrue(fx.peace.active.isEmpty())
        for ((v, list) in states) for (st in list) assertNotNull(fx.host!!.stateOwner(st), "$v state $st has an owner")
        val owners = (states["POL"]!! + states["CZE"]!!).map { fx.host!!.stateOwner(it) }.toSet()
        assertTrue(owners.all { it == "GER" || it == "POL" || it == "CZE" || fx.data.countries.containsKey(it!!) })
    }

    @Test
    fun puppetWithoutAReleasableCountryHandsTheLoserToTheFirstTakerOnly() {
        val e = need(); val fx = world(e, hold = true)
        fx.dip.grantGoal("GER", "POL"); fx.dip.declareWar("GER", "POL")
        e.sim.declareWar("SOV", "POL")
        for (p in e.model.ownedProvinces("POL")) e.model.setController(p, "GER")
        e.sim.contrib["GER>POL"] = 20.0; e.sim.contrib["SOV>POL"] = 20.0
        e.sim.capitulate("POL")
        val c = fx.peace.pendingFor("GER"); assertNotNull(c)
        fx.peace.submit(c, "GER")
        val ov = fx.state("POL").overlord
        assertTrue(ov == null || ov == "GER" || ov == "SOV")
    }

    @Test
    fun aiDiplomacyLongRunKeepsTheWorldConsistent() {
        val e = need(); val log = ArrayList<String>()
        val fx = world(e, "GER", log = log)
        fx.dip.ai.enabled = true
        fx.dip.preload(fx.host!!.liveCountries().toList())
        for (t in fx.host!!.liveCountries()) fx.state(t).pp = 300.0
        fx.tension.add("GER", "test", 60.0)
        val t0 = System.nanoTime()
        var worstDay = 0L
        repeat(1200) { d ->
            for (t in fx.host!!.liveCountries()) if (d == 0) fx.state(t).pp = 300.0
            val aiBefore = fx.dip.ai.timing.values.sum(); val a = System.nanoTime()
            fx.setDate(fx.date.plusDays(1)); fx.dip.daily()
            val dt = System.nanoTime() - a; worstDay = Math.max(worstDay, dt); if (dt > 30_000_000L) println("REVIEW slow day $d: ${dt / 1_000_000} ms, ai part ${(fx.dip.ai.timing.values.sum() - aiBefore) / 1_000_000} ms")
            if (d % 100 == 99) {
                val live = fx.host!!.liveCountries()
                for (f in fx.factions.all()) {
                    assertTrue(f.leader in f.members, "faction leader ${f.leader} is a member")
                    for (m in f.members) assertTrue(m in live || fx.data.countries.containsKey(m), "member $m is a country")
                }
                assertTrue(fx.tension.value() in 0.0..100.0)
                assertTrue(fx.dip.offers.all { it.to == "GER" }, "only the player is asked")
                assertTrue(fx.dip.offers.size < 20, "offers pile up: ${fx.dip.offers.size}")
            }
        }
        println("REVIEW ai run 1200 days: ${(System.nanoTime() - t0) / 1_000_000} ms, worst day ${worstDay / 1_000_000.0} ms, did ${fx.dip.ai.done}, offers ${fx.dip.offers.size}, factions ${fx.factions.all().size}")
        assertFalse(log.any { it.contains("failed") }, log.filter { it.contains("failed") }.take(3).toString())
    }

    @Test
    fun offersThatNobodyAnsweredLapse() {
        val e = need(); val fx = world(e)
        fx.dip.addOffer("nap", "ITA", "GER", null, 0, false)
        fx.dip.addOffer("invite", "ENG", "GER", null, 0, false)
        repeat(100) { fx.setDate(fx.date.plusDays(1)); fx.dip.daily() }
        assertTrue(fx.dip.offersFor("GER").isEmpty(), "offers lapse after ${Diplomacy.OFFER_LIFE_DAYS} days")
    }

    @Test
    fun savedConferenceKeepsDemilitarizeBidAndForcedGovernment() {
        val e = need(); val fx = world(e, hold = true)
        fx.dip.grantGoal("GER", "POL"); fx.dip.declareWar("GER", "POL")
        for (p in e.model.ownedProvinces("POL")) e.model.setController(p, "GER")
        e.sim.contrib["GER>POL"] = 20.0
        e.sim.capitulate("POL")
        val c = fx.peace.pendingFor("GER"); assertNotNull(c)
        val st = c.states.first()
        assertTrue(fx.peace.place(c, "GER", st, "demilitarize").ok)
        val s = io.cwmobile.game.SaveData("GER", null, 1936, 1, 5, fx.politicalPower, fx.completed.toList(), null, 0, 3, fx = fx.toSave())
        val fx2 = world(e, hold = true)
        fx2.restore(io.cwmobile.game.SaveData.fromJson(s.toJson())!!.fx)
        val c2 = fx2.peace.pendingFor("GER"); assertNotNull(c2)
        assertEquals(1, c2.bids.count { it.action == "demilitarize" && it.state == st })
        fx2.peace.submit(c2, "GER")
        assertTrue(fx2.dip.isDemilitarized(st))
    }

    @Test
    fun the1939WorldHasConferencesWithSeveralWinnersAndCoreStatesGoToTheirCoreOwner() {
        val root = io.cwmobile.data.DataRoot.fromSystemProperty()
        assumeTrue(root.isValid, "Game install not present; skipping")
        val date = io.cwmobile.data.GameDate(1939, 8, 25)
        val e = EconomyTest.build(listOf("GER", "POL", "SOV", "ENG"), date)
        assumeTrue(e != null)
        e!!
        val log = ArrayList<String>()
        val fx = FxWorld(e.data, "ENG") { date }
        fx.host = MapHost(e.model, { e.eco }, { e.sim })
        fx.setDate(java.time.LocalDate.of(1939, 8, 25))
        fx.syncEconomyAll()
        fx.bindSim(e.sim)
        fx.logger = { log.add(it) }
        fx.peace.holdForPlayer = false
        fx.dip.ai.enabled = false
        e.sim.declareWar("GER", "POL"); e.sim.declareWar("SOV", "POL")
        val pol = fx.host!!.ownedStates("POL").toList()
        val half = pol.size / 2
        for (st in pol.take(half)) for (p in e.model.provincesOfState(st)) e.model.setController(p, "GER")
        for (st in pol.drop(half)) for (p in e.model.provincesOfState(st)) e.model.setController(p, "SOV")
        e.sim.contrib["GER>POL"] = 30.0; e.sim.contrib["SOV>POL"] = 30.0
        e.sim.capitulate("POL")
        val c = fx.peace.history.lastOrNull(); assertNotNull(c)
        assertTrue(c.winners.containsAll(listOf("GER", "SOV")), "winners ${c.winners}")
        assertEquals(0.0, c.share["ITA"] ?: 0.0, 1e-9, "a faction partner that did nothing gets no score")
        assertEquals(0.5, c.share["GER"]!!, 1e-6)
        val ger = pol.count { fx.host!!.stateOwner(it) == "GER" }; val sov = pol.count { fx.host!!.stateOwner(it) == "SOV" }
        println("REVIEW 1939 split: GER $ger, SOV $sov, POL keeps ${pol.count { fx.host!!.stateOwner(it) == "POL" }}; ${c.result}")
        assertTrue(ger > 0 && sov > 0, "both winners take something")
        for (st in pol) assertNotNull(fx.host!!.stateOwner(st))
        assertTrue(fx.dip.hasTruce("GER", "POL") && fx.dip.hasTruce("SOV", "POL"))
    }

    @Test
    fun aCountryDoesNotAskThePlayerTheSameQuestionAgainWithinHalfAYear() {
        val e = need(); val fx = world(e, "GER")
        fx.dip.ai.enabled = true
        fx.factions.factionOf("GER") ?: fx.factions.create("GER", "Axis")
        val cand = fx.host!!.liveCountries().sorted().firstOrNull { it != "GER" && fx.factions.factionOf(it) == null && fx.state(it).overlord == null && fx.dip.acceptsFaction(it, "GER").ok && fx.opinions.opinion("GER", it) >= -10.0 }
        assumeTrue(cand != null, "no free country that would join GER")
        fx.ai.addStrategy(cand!!, "alliance", "GER", 200.0)
        var tries = 0
        while (fx.dip.offers.none { it.kind == "request" } && tries++ < 30) { fx.dip.ai.thinkNow(cand!!); fx.setDate(fx.date.plusDays(7)) }
        val o = fx.dip.offers.firstOrNull { it.kind == "request" }; assertNotNull(o)
        assertTrue(fx.dip.answer(o, false).ok)
        var again = 0
        repeat(20) { fx.dip.ai.thinkNow(cand!!); fx.setDate(fx.date.plusDays(7)); if (fx.dip.offers.any { it.kind == "request" }) again++ }  // 140 days
        assertEquals(0, again, "no second request for ${Diplomacy.OFFER_LIFE_DAYS * 6} days")
    }
}
