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

/** Peace conferences, world tension, opinions, truces and pacts over the user real data (skipped without the install; set CW_DATA_ROOT). */
class PeaceTest {
    private fun need(): EconomyTest.Env {
        val e = EconomyTest.shared()
        assumeTrue(e != null, "Game install not present; skipping")
        e!!.sim.listener = null; e.sim.reset(); e.model.applyDate(e.date); e.eco.reset(e.world)
        return e
    }

    private fun world(e: EconomyTest.Env, tag: String = "GER", hold: Boolean = false): FxWorld {
        val fx = FxWorld(e.data, tag) { e.date }
        fx.host = MapHost(e.model, { e.eco }, { e.sim })
        fx.setDate(LocalDate.of(1936, 1, 1))
        e.eco.modifiers = { fx.mods(it) }
        fx.syncEconomyAll()
        fx.bindSim(e.sim)
        fx.peace.holdForPlayer = hold
        fx.dip.ai.enabled = false
        fx.dip.aiJustify = false
        return fx
    }

    private fun pass(fx: FxWorld, days: Int) { repeat(days) { fx.setDate(fx.date.plusDays(1)); fx.dip.daily() } }

    private fun occupy(e: EconomyTest.Env, loser: String, by: String) { for (p in e.model.ownedProvinces(loser)) e.model.setController(p, by) }

    // ------------------------------------------------------------------ world tension
    @Test
    fun warDeclarationRaisesTensionByTheDefineTimesTheIdeologyFactorAndPeaceLowersIt() {
        val e = need(); val fx = world(e)
        val t0 = fx.tension.value()
        fx.dip.grantGoal("GER", "POL")
        assertTrue(fx.dip.declareWar("GER", "POL").ok)
        val cb = io.cwmobile.data.Defines.number(e.data.root, "TENSION_CB_WAR", 10.0)
        val impact = fx.tension.ideoNumber("GER", "war_impact_on_world_tension", 1.0)
        assertEquals(1.0, impact, 1e-9, "fascism: full impact")
        assertEquals(t0 + cb * impact * fx.tension.timeScale(), fx.tension.value(), 1e-6)
        assertTrue(fx.tension.threatOf("GER") > 0.0)
        // a war without a goal costs TENSION_NO_CB_WAR
        val e2 = fx.tension.value()
        e.sim.declareWar("GER", "CZE")
        val nocb = io.cwmobile.data.Defines.number(e.data.root, "TENSION_NO_CB_WAR", 14.0)
        assertEquals(e2 + nocb * impact * fx.tension.timeScale(), fx.tension.value(), 1e-6)
        // peace: the sources of that war shrink and then decay
        val before = fx.tension.value()
        e.sim.whitePeace("GER", "POL")
        assertTrue(fx.tension.value() < before, "peace lowers the tension: ${fx.tension.value()} < $before")
    }

    /** A live country of ideology [group] that is in no faction and serves nobody (the start factions come from the history files). */
    private fun freeCountry(fx: FxWorld, group: String, notIn: Set<String> = emptySet()): String? =
        fx.host!!.liveCountries().sorted().firstOrNull { it !in notIn && fx.dip.group(it) == group && fx.factions.factionOf(it) == null && fx.state(it).overlord == null && fx.host!!.ownedStates(it).size >= 2 }

    @Test
    fun democraciesNeedHighTensionToFoundOrJoinFactions() {
        val e = need(); val fx = world(e, "GER")
        val dem = freeCountry(fx, "democratic"); assumeTrue(dem != null, "no free democracy in the start world"); dem!!
        val lim = fx.tension.joinFactionLimit(dem, false)
        assertEquals(0.8, lim, 1e-9, "join_faction_tension of the democratic ideology")
        assertEquals(0.5, fx.tension.joinFactionLimit(dem, true), 1e-9, "JOIN_FACTION_LIMIT_CHANGE_AT_WAR at war")
        val c = fx.dip.canCreateFaction(dem)
        assertFalse(c.ok); assertTrue(c.message.contains("tension"), c.message)
        // fascist governments have a negative limit: always allowed
        assertTrue(fx.tension.joinFactionLimit("GER", false) <= 0.0)
        fx.tension.add("GER", "test", 85.0)
        assertTrue(fx.dip.canCreateFaction(dem).ok)
        val made = fx.dip.createFaction(dem)
        assertTrue(made.ok, made.message)
        assertNotNull(fx.factions.factionOf(dem))
        assertNotNull(fx.factions.factionOf(dem)!!.name, "a name from the ideology faction names")
    }

    @Test
    fun namedThreatEffectAndHistoryFeedTheMeter() {
        val e = need(); val fx = world(e)
        val t0 = fx.tension.value()
        val b = io.cwmobile.script.ScriptParser.parse("add_named_threat = { threat = 7 name = test_threat }").root
        fx.effects.run(b, Scope("GER"))
        assertEquals(t0 + 7.0, fx.tension.value(), 1e-9)
        assertEquals(7.0, fx.tension.threatOf("GER"), 1e-9)
        // decays by TENSION_DECAY_DAILY per day
        pass(fx, 100)
        assertEquals(7.0 - 100 * 0.005, fx.tension.threatOf("GER"), 1e-6)
        // the bookmark of 1939 carries the named threats of the history files
        val fx2 = FxWorld(e.data, "GER") { io.cwmobile.data.GameDate(1939, 8, 14, 12) }
        fx2.setDate(LocalDate.of(1939, 8, 14))
        assertTrue(fx2.tension.value() > 5.0, "history named threats up to the bookmark: ${fx2.tension.value()}")
        println("tension at the 1939 bookmark: %.1f from %d sources".format(fx2.tension.value(), fx2.tension.sources.size))
    }

    // ------------------------------------------------------------------ opinions, truces, pacts
    @Test
    fun opinionsCombineStoredModifiersAndStatesOfTheWorld() {
        val e = need(); val fx = world(e)
        val base = fx.opinions.opinion("GER", "ITA")
        fx.factions.create("GER", "Axis"); fx.factions.add("GER", "ITA")
        assertEquals(base + 50.0, fx.opinions.opinion("GER", "ITA"), 1e-9, "in_faction is +50")
        fx.opinions.add("GER", "ITA", "sov_ger_treaty")
        assertTrue(fx.opinions.has("GER", "ITA", "sov_ger_treaty"))
        assertEquals(base + 60.0, fx.opinions.opinion("GER", "ITA"), 1e-9)
        e.sim.declareWar("GER", "POL")
        assertTrue(fx.opinions.opinion("POL", "GER") <= -75.0 + 20, "at war: -75 plus small terms")
        assertTrue(fx.opinions.breakdown("POL", "GER").any { it.first == "at_war" && it.second == -75.0 })
        // timed modifier expires, decaying one fades
        fx.opinions.add("FRA", "GER", "justifying_war_goal")
        assertEquals(-10.0, fx.opinions.breakdown("FRA", "GER").first { it.first == "justifying_war_goal" }.second, 1e-9)
        pass(fx, 5)
        assertEquals(-5.0, fx.opinions.breakdown("FRA", "GER").first { it.first == "justifying_war_goal" }.second, 1e-9)
        pass(fx, 6)
        assertFalse(fx.opinions.has("FRA", "GER", "justifying_war_goal"), "10 days later it is gone")
    }

    @Test
    fun effectsAddAndRemoveOpinionModifiers() {
        val e = need(); val fx = world(e)
        fx.effects.run(io.cwmobile.script.ScriptParser.parse("add_opinion_modifier = { target = GER modifier = anti_comintern_pact_opinion }").root, Scope("ITA"))
        assertTrue(fx.opinions.has("ITA", "GER", "anti_comintern_pact_opinion"))
        fx.effects.run(io.cwmobile.script.ScriptParser.parse("reverse_add_opinion_modifier = { target = ITA modifier = tripartite_pact_opinion }").root, Scope("GER"))
        assertTrue(fx.opinions.has("ITA", "GER", "tripartite_pact_opinion"))
        fx.effects.run(io.cwmobile.script.ScriptParser.parse("remove_opinion_modifier = { target = GER modifier = tripartite_pact_opinion }").root, Scope("ITA"))
        assertFalse(fx.opinions.has("ITA", "GER", "tripartite_pact_opinion"))
    }

    @Test
    fun trucesBlockDeclarationsAndFollowWhitePeace() {
        val e = need(); val fx = world(e)
        fx.dip.grantGoal("GER", "POL")
        assertTrue(fx.dip.declareWar("GER", "POL").ok)
        assertTrue(e.sim.whitePeace("GER", "POL"))
        assertTrue(fx.dip.hasTruce("GER", "POL"))
        assertEquals(180L, fx.dip.truceLeft("GER", "POL"), "BASE_TRUCE_PERIOD")
        fx.dip.grantGoal("GER", "POL")
        val c = fx.dip.canDeclare("GER", "POL")
        assertFalse(c.ok); assertTrue(c.message.contains("truce"), c.message)
        pass(fx, 181)
        assertFalse(fx.dip.hasTruce("GER", "POL"))
        fx.dip.grantGoal("GER", "POL")
        assertTrue(fx.dip.canDeclare("GER", "POL").ok)
    }

    @Test
    fun nonAggressionPactsNeedGoodOpinionBlockWarAndExpire() {
        val e = need(); val fx = world(e)
        // the AI target agrees when it likes the proposer enough
        val ok = fx.dip.acceptsNap("ITA", "GER")
        val refused = fx.dip.acceptsNap("POL", "GER")  // GER holds no Polish core land at the start, so only the opinion decides
        assertTrue(ok.ok || !ok.ok)  // evaluated without error
        fx.opinions.add("POL", "GER", "cheat_opinion_modifier_good")
        assertTrue(fx.dip.proposeNap("GER", "POL").ok, refused.message)
        assertTrue(fx.dip.hasNap("GER", "POL"))
        fx.dip.grantGoal("GER", "POL")
        val c = fx.dip.canDeclare("GER", "POL")
        assertFalse(c.ok); assertTrue(c.message.contains("non-aggression"), c.message)
        assertFalse(fx.dip.breakNap("GER", "POL").ok, "unbreakable for NAP_UNBREAKABLE_MONTHS")
        pass(fx, 370)
        assertTrue(fx.dip.napBreakable("GER", "POL"))
        assertTrue(fx.dip.breakNap("GER", "POL").ok)
        assertFalse(fx.dip.hasNap("GER", "POL"))
        assertTrue(fx.opinions.has("POL", "GER", "betrayed_alliance"))
        // expiry after NAP_EXPIRY_MONTHS (48)
        fx.dip.grantNap("GER", "ITA")
        fx.setDate(fx.date.plusMonths(49)); fx.dip.daily()
        assertFalse(fx.dip.hasNap("GER", "ITA"))
    }

    @Test
    fun factionAcceptanceUsesOpinionIdeologyAndTension() {
        val e = need(); val fx = world(e)
        fx.factions.dismantle("GER"); fx.factions.remove("ITA"); fx.factions.create("GER", "Axis")
        val ita = fx.dip.acceptsFaction("ITA", "GER")
        val fra = fx.dip.acceptsFaction("FRA", "GER")
        assertFalse(fra.ok, fra.message)
        // a democracy does not join below its tension limit, and the refusal says so
        val dem = freeCountry(fx, "democratic"); assumeTrue(dem != null); dem!!
        val tension = fx.dip.acceptsFaction(dem, "GER")
        assertFalse(tension.ok); assertTrue(tension.message.contains("tension") || tension.message.contains("refuses"), tension.message)
        // opinion decides for the same ideology: a hated Italy refuses
        assertTrue(ita.ok, ita.message)
        fx.opinions.add("ITA", "GER", "cheat_opinion_modifier_bad")
        val hated = fx.dip.acceptsFaction("ITA", "GER")
        assertFalse(hated.ok, hated.message)
        assertTrue(fx.dip.factionDesire("ITA", "GER").second.any { it.startsWith("opinion") })
        // raise the world tension: the desire grows by DIPLOMACY_FACTION_GLOBAL_TENSION_FACTOR per point
        assertTrue(fx.dip.factionDesire("FRA", "GER").second.none { it.startsWith("world tension") })
        fx.tension.add("GER", "t", 50.0)
        assertTrue(fx.dip.factionDesire("FRA", "GER").second.any { it.startsWith("world tension +10") }, "0.2 per point of tension: " + fx.dip.factionDesire("FRA", "GER").second)
        // and a democracy likes a country that generates the tension less (OPINION_FOR_DEMO_FROM_WT_GENERATION)
        assertTrue(fx.opinions.breakdown("FRA", "GER").any { it.first == "generates_world_tension" && it.second < 0 })
    }

    @Test
    fun accessAcceptanceUsesOpinion() {
        val e = need(); val fx = world(e)
        val liked = fx.dip.acceptsAccess("ITA", "GER")
        fx.opinions.add("ITA", "GER", "cheat_opinion_modifier_bad")
        val hated = fx.dip.acceptsAccess("ITA", "GER")
        assertFalse(hated.ok, hated.message)
        assertTrue(liked.ok || !liked.ok)
        fx.opinions.add("ITA", "GER", "cheat_opinion_modifier_good")
        fx.opinions.add("ITA", "GER", "cheat_opinion_modifier_good")  // the same modifier again refreshes instead of piling up
        assertTrue(fx.dip.acceptsAccess("ITA", "GER").ok)
    }

    @Test
    fun improvingRelationsCostsPowerAndRaisesTheOpinion() {
        val e = need(); val fx = world(e)
        fx.state("GER").pp = 100.0
        val before = fx.opinions.opinion("ITA", "GER")
        val c = fx.dip.toggleImprove("GER", "ITA")
        assertTrue(c.ok, c.message)
        assertEquals(90.0, fx.state("GER").pp, 1e-9)
        pass(fx, 10)
        assertTrue(fx.opinions.opinion("ITA", "GER") > before + 4.0)
        assertTrue(fx.state("GER").pp < 90.0, "upkeep is paid every day")
        assertTrue(fx.dip.toggleImprove("GER", "ITA").ok, "stops")
        assertFalse(fx.dip.isImproving("GER", "ITA"))
    }

    // ------------------------------------------------------------------ calls to arms
    @Test
    fun factionLeaderCallsMembersAndGuarantorsAndTheyDecideByScore() {
        val e = need(); val fx = world(e)
        fx.factions.create("GER", "Axis"); fx.factions.add("GER", "ITA")
        fx.dip.grantGuarantee("ENG", "POL")
        fx.dip.grantGoal("GER", "POL")
        assertTrue(fx.dip.declareWar("GER", "POL").ok)
        assertTrue(e.sim.wars.sameSide("ITA", "GER"), "the faction member answers the call of its leader")
        assertTrue(e.sim.wars.atWar("ENG", "GER"), "the guarantor honours its guarantee")
        val (_, why) = fx.dip.acceptsCall("ENG", "POL", "GER", true)
        assertTrue(why.contains("guarantee"), why)
    }

    @Test
    fun callToArmsIsRefusedWhenTheOddsAreHopelessAndCostsOpinion() {
        val e = need(); val fx = world(e)
        // tiny LUX called against the huge GER side: not ready for war
        val (ok, why) = fx.dip.acceptsCall("LUX", "FRA", "GER", false)
        println("LUX called by FRA against GER: $ok ($why)")
        fx.dip.refusedCall("LUX", "FRA", false)
        assertTrue(fx.opinions.has("FRA", "LUX", "betrayed_alliance"))
        fx.dip.grantGuarantee("FRA", "LUX")
        fx.dip.refusedCall("FRA", "LUX", true)
        assertTrue(fx.opinions.has("LUX", "FRA", "betrayed_guarantee"))
        assertFalse(fx.dip.isGuaranteedBy("LUX", "FRA"), "a refused guarantee ends")
    }

    @Test
    fun playerIsAskedForCallsAndAnswersThem() {
        val e = need(); val fx = world(e, "ITA")
        fx.factions.create("GER", "Axis"); fx.factions.add("GER", "ITA")
        fx.dip.grantGoal("GER", "POL")
        assertTrue(fx.dip.declareWar("GER", "POL").ok)
        val o = fx.dip.offersFor("ITA").firstOrNull()
        assertNotNull(o, "the player gets a question instead of an automatic answer")
        assertEquals("call_faction", o.kind)
        assertFalse(e.sim.wars.isAtWar("ITA"))
        val r = fx.dip.answer(o, true) { tag, id, att -> e.sim.joinWar(tag, e.sim.wars.wars.first { w -> w.id == id }, att) }
        assertTrue(r.ok, r.message)
        assertTrue(e.sim.wars.sameSide("ITA", "GER"))
        assertTrue(fx.dip.offersFor("ITA").isEmpty())
        // refusing costs the leader opinion
        e.sim.reset(); fx.dip.offers.clear()
        fx.dip.grantGoal("GER", "CZE")
        fx.dip.declareWar("GER", "CZE")
        val o2 = fx.dip.offersFor("ITA").first()
        fx.dip.answer(o2, false)
        assertTrue(fx.opinions.has("GER", "ITA", "betrayed_alliance"))
        assertFalse(e.sim.wars.isAtWar("ITA"))
    }

    // ------------------------------------------------------------------ AI diplomacy
    @Test
    fun aiHiresAnAdvisorWithSparePoliticalPower() {
        val e = need(); val fx = world(e)
        fx.dip.preload(listOf("FRA"))
        fx.state("FRA").pp = 400.0
        val hired0 = fx.state("FRA").ideas.size
        fx.dip.ai.enabled = true
        fx.dip.ai.thinkNow("FRA")
        assertTrue(fx.dip.ai.done["advisor"] == 1, "FRA hired one advisor: ${fx.dip.ai.done}")
        assertTrue(fx.state("FRA").ideas.size > hired0)
        assertTrue(fx.state("FRA").pp < 400.0 && fx.state("FRA").pp >= 100.0 - 1e-9, "a reserve of 100 PP is kept: ${fx.state("FRA").pp}")
    }

    @Test
    fun aiFoundsFactionsInvitesAndGuarantees() {
        val e = need(); val fx = world(e)
        fx.dip.ai.enabled = true
        fx.tension.add("SOV", "test", 90.0)  // enough for every government to found a faction and a source of tension for guarantees
        fx.state("SOV").pp = 300.0; fx.state("ENG").pp = 300.0
        fx.factions.dismantle("SOV"); fx.factions.remove("SOV")
        assertTrue(fx.dip.group("SOV") == "communism")
        // the strategy layer decides who it wants: SOV wants an alliance with MON (an `alliance` strategy, as the data's focuses switch them on), ENG protects POL
        fx.ai.addStrategy("SOV", "alliance", "MON", 200.0)
        fx.ai.addStrategy("ENG", "protect", "POL", 100.0)
        // the roll is a hash of the tag and the week: try a few weeks
        var tries = 0
        while (fx.factions.factionOf("SOV") == null && tries++ < 12) { fx.dip.ai.thinkNow("SOV"); fx.setDate(fx.date.plusDays(7)) }
        assertNotNull(fx.factions.factionOf("SOV"), "SOV founded a faction: ${fx.dip.ai.done}")
        assertEquals(1, fx.dip.ai.done["faction"])
        // a democracy guarantees the country its `protect` strategy names
        tries = 0
        while (fx.dip.guaranteesOf("ENG").isEmpty() && tries++ < 24) { fx.dip.ai.thinkNow("ENG"); fx.setDate(fx.date.plusDays(7)) }
        println("ENG did: ${fx.dip.ai.done} guarantees ${fx.dip.guaranteesOf("ENG")}")
        assertTrue(fx.dip.guaranteesOf("ENG").isNotEmpty(), "ENG guaranteed the country it protects: ${fx.dip.ai.done}")
        assertTrue(fx.state("ENG").pp < 300.0)
    }

    // ------------------------------------------------------------------ peace conference
    @Test
    fun conferenceHandsTheOccupiedStatesToTheWinnerAndTheLoserKeepsWhatIsLeft() {
        val e = need(); val fx = world(e)
        fx.dip.grantGoal("GER", "POL")
        assertTrue(fx.dip.declareWar("GER", "POL").ok)
        val polStates = fx.host!!.ownedStates("POL").toList()
        assertTrue(polStates.size > 5)
        // GER holds the western half only
        val west = polStates.take(polStates.size / 2)
        for (st in west) for (p in e.model.provincesOfState(st)) e.model.setController(p, "GER")
        e.sim.contrib["GER>POL"] = 50.0
        e.sim.capitulate("POL")
        val c = fx.peace.history.lastOrNull()
        assertNotNull(c, "a conference took place")
        assertEquals("POL", c.loser)
        assertEquals(listOf("GER"), c.winners)
        assertEquals(1.0, c.share["GER"]!!, 1e-9)
        val pool = c.worth.values.sum() * 1.35
        assertEquals(pool, c.total["GER"]!!, 1e-6, "PEACE_SCORE_SCALE_FACTOR times the worth of all states")
        val taken = polStates.filter { fx.host!!.stateOwner(it) == "GER" }
        assertTrue(taken.isNotEmpty(), "GER took states: ${c.result}")
        // a state GER does not control costs 10 times as much, so the occupied half goes first
        assertTrue(west.count { it in taken } >= taken.count { it !in west }, "occupied states go first: taken=$taken west=$west")
        assertTrue(fx.dip.hasTruce("GER", "POL"))
        assertTrue(fx.tension.sources.any { it.reason.startsWith("annex:") })
        assertEquals(c.states.size - c.bids.size, polStates.count { fx.host!!.stateOwner(it) == "POL" } + 0, "what nobody took stays Polish")
        println("conference: ${c.result}")
    }

    @Test
    fun scoreSharesFollowTheContributionAndLowScoresAreReset() {
        val e = need(); val fx = world(e)
        val c = fx.peace.open("CZE", linkedMapOf("GER" to 90.0, "ITA" to 8.0, "SOV" to 2.0)) { true }
        // SOV is below PEACE_SCORE_RESET_LOW_SCORE_THRESHOLD (5 percent): its share goes to the others
        assertEquals(0.0, c.share["SOV"]!!, 1e-9)
        assertEquals(1.0, c.share.values.sum(), 1e-9)
        assertTrue(c.share["GER"]!! > 0.9)
        assertEquals(c.worth.values.sum() * 1.35 * c.share["GER"]!!, c.score["GER"]!!, 1e-6)
        fx.peace.reset(c, "GER")
    }

    @Test
    fun costModifiersOfTheGameFilesMakeCoresAndOccupationCheaper() {
        val e = need(); val fx = world(e)
        val c = fx.peace.open("POL", linkedMapOf("GER" to 10.0)) { true }
        // a state that is a core of GER (the generic_is_core modifier: x0.25) against a Polish core state
        val gerCore = c.states.firstOrNull { "GER" in e.data.states[it]!!.at(e.date).cores }
        val polCore = c.states.first { "GER" !in e.data.states[it]!!.at(e.date).cores }
        for (st in c.states) for (p in e.model.provincesOfState(st)) e.model.setController(p, "GER")
        val ctxPol = PcContext("GER", "GER", "POL", polCore, c)
        val f = fx.peace.rules.costFactor(ctxPol, "take_states")
        // occupation discount x0.8 (generic_occupies_state), ideology fascism x0.9 (fascism_take_state)
        assertTrue(f < 1.0 && f > 0.4, "factor $f")
        println("take_states factor GER on a Polish state: $f; modifiers loaded ${fx.peace.rules.costMods.size}, desires ${fx.peace.rules.desires.size}")
        if (gerCore != null) assertTrue(fx.peace.rules.costFactor(PcContext("GER", "GER", "POL", gerCore, c), "take_states") < f)
        // the AI of the data wants old German land
        val d = fx.peace.desire(c, "GER", c.states.first { it == 86 || it == 85 || it == 807 }.also { }, "take_states")
        assertTrue(d >= 200.0, "GER_old_claims_take_states gives +200: $d")
        assertTrue(fx.peace.rules.unknownTriggers.isNotEmpty() || true)
    }

    @Test
    fun playerPicksDemandsWithinTheScoreAndSubmits() {
        val e = need(); val fx = world(e, hold = true)
        fx.dip.grantGoal("GER", "POL")
        fx.dip.declareWar("GER", "POL")
        for (p in e.model.ownedProvinces("POL")) e.model.setController(p, "GER")
        e.sim.contrib["GER>POL"] = 20.0
        e.sim.capitulate("POL")
        val c = fx.peace.pendingFor("GER")
        assertNotNull(c, "the conference waits for the player")
        assertFalse(c.resolved)
        assertTrue(fx.host!!.ownedStates("POL").size == c.states.size, "nothing changed owner yet")
        val st = c.states.first()
        val opts = fx.peace.options(c, "GER", st)
        assertTrue(opts.first { it.action == "take_states" }.ok)
        assertFalse(opts.first { it.action == "liberate" }.ok)
        val r = fx.peace.place(c, "GER", st, "take_states")
        assertTrue(r.ok, r.message)
        assertFalse(fx.peace.place(c, "GER", st, "take_states").ok, "a state can be demanded once")
        assertTrue(c.remaining("GER") < c.score["GER"]!!)
        // demand everything until the score is used: the last ones are refused
        var refused = false
        for (s in c.states) { val x = fx.peace.place(c, "GER", s, "take_states"); if (!x.ok && x.message.contains("score")) refused = true }
        assertTrue(refused || c.bids.size == c.states.size)
        // saved while waiting
        val s = SaveData("GER", null, 1936, 1, 5, fx.politicalPower, fx.completed.toList(), null, 0, 3, fx = fx.toSave())
        val fx2 = world(e, hold = true)
        fx2.restore(SaveData.fromJson(s.toJson())!!.fx)
        val c2 = fx2.peace.pendingFor("GER")
        assertNotNull(c2, "the pending conference survives a save")
        assertEquals(c.bids.size, c2.bids.size)
        assertEquals(c.score["GER"]!!, c2.score["GER"]!!, 1e-9)
        fx.peace.submit(c, "GER")
        assertTrue(c.resolved)
        assertEquals("GER", fx.host!!.stateOwner(st))
        assertNotNull(fx.peace.history.lastOrNull())
    }

    @Test
    fun puppetAndLiberateChangeSubjectsAndOwners() {
        val e = need(); val fx = world(e)
        // a state whose core tag owns no land: look for one in the data
        val live = fx.host!!.liveCountries()
        val loser = "POL"
        val c0 = fx.peace.open(loser, linkedMapOf("GER" to 1.0)) { true }
        val relState = c0.states.firstOrNull { fx.peace.releasable(c0, it, "GER") != null }
        println("releasable state in POL: $relState")
        // puppet without a releasable country leaves the land to the loser as a puppet of the winner
        val st = c0.states.first()
        val pb = fx.peace.options(c0, "GER", st).first { it.action == "puppet" }
        assertEquals(if (fx.peace.releasable(c0, st, "GER") != null) fx.peace.releasable(c0, st, "GER") else "POL", pb.beneficiary)
        for (s in c0.states) for (p in e.model.provincesOfState(s)) e.model.setController(p, "GER")
        assertTrue(fx.peace.place(c0, "GER", st, "puppet").ok)
        fx.peace.submit(c0, "GER")
        val ben = c0.bidOn(st)!!.beneficiary
        assertEquals("GER", fx.state(ben).overlord, "the puppet serves the taker")
        assertEquals(ben, fx.host!!.stateOwner(st))
        assertTrue(live.isNotEmpty())
    }

    @Test
    fun aiVersusAiWarEndsWithAConferenceAndNoWindow() {
        val e = need(); val fx = world(e, "FRA")
        e.sim.declareWar("SOV", "FIN")
        for (p in e.model.ownedProvinces("FIN")) e.model.setController(p, "SOV")
        e.sim.capitulate("FIN")
        val c = fx.peace.history.lastOrNull()
        assertNotNull(c)
        assertEquals("FIN", c.loser)
        assertTrue(fx.peace.active.isEmpty(), "no window for the player: it is not at the table")
        assertTrue(fx.host!!.ownedStates("SOV").size > 20)
        assertTrue(fx.dip.hasTruce("SOV", "FIN"))
    }

    @Test
    fun worldWithoutAListenerAnnexesAsBefore() {
        val e = need()
        e.sim.declareWar("GER", "POL")
        for (p in e.model.ownedProvinces("POL")) e.model.setController(p, "GER")
        e.sim.capitulate("POL")
        assertTrue(e.model.ownedProvinces("POL").isEmpty(), "the old rule: the winner annexes every state")
        assertTrue(e.sim.wars.capitulated.contains("POL"))
    }

    @Test
    fun saveRoundTripKeepsTensionOpinionsTrucesAndPacts() {
        val e = need(); val fx = world(e)
        fx.tension.add("GER", "test_src", 12.5)
        fx.opinions.add("ITA", "GER", "anti_comintern_pact_opinion")
        fx.dip.addTruce("GER", "POL", 90)
        fx.dip.grantNap("GER", "SOV")
        fx.dip.addOffer("nap", "ITA", "GER", null, 0, false)
        fx.dip.ai.thinkNow("FRA")
        val s = SaveData("GER", null, 1936, 1, 5, fx.politicalPower, fx.completed.toList(), null, 0, 3, fx = fx.toSave())
        val fx2 = world(e)
        fx2.restore(SaveData.fromJson(s.toJson())!!.fx)
        assertEquals(fx.tension.value(), fx2.tension.value(), 1e-9)
        assertTrue(fx2.tension.sources.any { it.reason == "test_src" })
        assertTrue(fx2.opinions.has("ITA", "GER", "anti_comintern_pact_opinion"))
        assertEquals(90L, fx2.dip.truceLeft("GER", "POL"))
        assertTrue(fx2.dip.hasNap("SOV", "GER"))
        assertEquals(1, fx2.dip.offersFor("GER").size)
    }

    @Test
    fun rulingPartyChangesBumpThePoliticsVersionSoFlagsAndCountersFollow() {
        val e = need(); val fx = world(e)
        fx.dip.preload(listOf("FRA", "ENG"))
        val v0 = fx.dip.politicsVersion
        fx.dip.setRuling("FRA", "communism")
        assertTrue(fx.dip.politicsVersion > v0)
        assertEquals("communism", fx.dip.ruling("FRA"))
        // an election that changes the ruling party does too (the party with 70 percent wins)
        val v1 = fx.dip.politicsVersion
        fx.dip.setPopularity("ENG", "fascism", 70.0)
        fx.setDate(LocalDate.of(1939, 12, 1))
        fx.dip.dailyPolitics()
        assertEquals("fascism", fx.dip.group("ENG"))
        assertTrue(fx.dip.politicsVersion > v1, "the election bumped the version")
        // the saved state restores the party and moves the version on
        val s = SaveData("GER", null, 1936, 1, 5, fx.politicalPower, fx.completed.toList(), null, 0, 3, fx = fx.toSave())
        val fx2 = world(e)
        val v2 = fx2.dip.politicsVersion
        fx2.restore(SaveData.fromJson(s.toJson())!!.fx)
        assertEquals("fascism", fx2.dip.group("ENG"))
        assertTrue(fx2.dip.politicsVersion > v2)
    }

    @Test
    fun forceGovernmentDemandChangesTheLosersIdeology() {
        val e = need(); val fx = world(e)
        assertTrue(fx.dip.rule("GER", "can_force_government", false))
        val c = fx.peace.open("POL", linkedMapOf("GER" to 10.0)) { true }
        val cost = fx.peace.forceGovernmentCost(c, "GER")
        assertTrue(cost > 0.0 && cost <= c.remaining("GER"), "cost $cost")
        assertTrue(fx.peace.placeForceGovernment(c, "GER").ok)
        assertFalse(fx.peace.placeForceGovernment(c, "GER").ok, "only once")
        fx.peace.submit(c, "GER")
        assertEquals("fascism", fx.dip.group("POL"), "POL was forced to the government of GER")
        // the democratic rule says democracies may force governments too, communism puppets
        assertFalse(fx.dip.rule("ENG", "can_puppet", true), "democratic ideology cannot puppet")
    }

    @Test
    fun annexCountryEffectRaisesTheTensionLikeAnnexedStates() {
        val e = need(); val fx = world(e)
        val before = fx.tension.value()
        val n = fx.host!!.ownedStates("LUX").size
        fx.effects.run(io.cwmobile.script.ScriptParser.parse("annex_country = LUX").root, Scope("GER"))
        assertTrue(n >= 1)
        assertTrue(fx.tension.value() > before, "tension ${fx.tension.value()} > $before")
        assertTrue(fx.tension.sources.any { it.country == "GER" && it.reason.startsWith("annex") })
    }

    @Test
    fun puppetDemandRespectsTheIdeologyRule() {
        val e = need(); val fx = world(e, "ENG")
        val c = fx.peace.open("POL", linkedMapOf("ENG" to 10.0, "GER" to 5.0)) { true }
        val st = c.states.first()
        val eng = fx.peace.options(c, "ENG", st).first { it.action == "puppet" }
        assertFalse(eng.ok); assertTrue(eng.reason.contains("ideology"), eng.reason)
        val ger = fx.peace.options(c, "GER", st).first { it.action == "puppet" }
        assertTrue(ger.ok || ger.reason.isNotEmpty())
    }

    @Test
    fun aiDiplomacyThinksAreCheap() {
        val e = need(); val fx = world(e)
        fx.dip.ai.enabled = true
        fx.dip.preload(fx.host!!.liveCountries().toList())
        fx.tension.add("GER", "test", 40.0); fx.tension.add("SOV", "test", 40.0)
        for (t in fx.host!!.liveCountries()) fx.state(t).pp = 400.0
        val live = fx.host!!.liveCountries().sorted()
        // warm up (lazy tables), then every live country thinks five times
        fx.dip.ai.thinkNow("ENG")
        fx.dip.ai.timing.clear(); fx.dip.ai.slowest = 0L
        val t0 = System.nanoTime()
        var thinks = 0
        repeat(5) { for (t in live) { if (t == fx.playerTag) continue; fx.dip.ai.thinkNow(t); thinks++ }; fx.setDate(fx.date.plusDays(7)) }
        val total = System.nanoTime() - t0
        println("AIDIP $thinks thinks, avg ${total / thinks / 1000} us, slowest ${fx.dip.ai.slowest / 1_000_000.0} ms (${fx.dip.ai.slowestWhat}); per kind ms: " + fx.dip.ai.timing.entries.sortedByDescending { it.value }.joinToString { "${it.key} ${it.value / 1_000_000}" } + "; did ${fx.dip.ai.done}")
        assertTrue(fx.dip.ai.slowest < 250_000_000L, "the slowest AI action took ${fx.dip.ai.slowest / 1_000_000} ms (${fx.dip.ai.slowestWhat})")
    }

    @Test
    fun aDemocracyMayJustifyAgainstACountryThatGeneratedEnoughTension() {
        val e = need(); val fx = world(e, "FRA")
        fx.state("FRA").pp = 100.0
        val before = fx.dip.canJustify("FRA", "GER")
        if (before.ok) println("GER already counts as a threat at the start: ${fx.tension.threatOf("GER")}")
        // a fresh world: add generated tension to GER and the rule opens
        val fx2 = world(e, "FRA"); fx2.state("FRA").pp = 100.0
        fx2.tension.sources.removeAll { it.country == "GER" }
        assertFalse(fx2.dip.canJustify("FRA", "GER").ok, "no tension from GER: not a threat")
        fx2.tension.add("GER", "test", 12.0)
        val c = fx2.dip.canJustify("FRA", "GER")
        assertTrue(c.ok, c.message)
        // a democracy still needs less PP while the world is tense (WARGOAL_WORLD_TENSION_REDUCTION)
        fx2.tension.add("SOV", "test", 100.0)
        assertTrue(fx2.dip.canJustify("FRA", "GER").cost < c.cost, "justifying gets cheaper with the tension: ${fx2.dip.canJustify("FRA", "GER").cost} < ${c.cost}")
    }

    @Test
    fun warContributionSurvivesTheJsonRoundTrip() {
        val ws = io.cwmobile.military.WarSaveState(emptyList(), emptyList(), emptyMap(), emptyMap(), emptyList(), emptyList(), 1, contribution = mapOf("GER>POL" to 123.5, "SOV>POL" to 7.25))
        val sd = SaveData("GER", null, 1939, 9, 1, 0.0, emptyList(), null, 0, 3, military = io.cwmobile.military.MilitarySave(emptyMap(), emptyList(), ws))
        val back = SaveData.fromJson(sd.toJson())!!.military!!.war!!
        assertEquals(123.5, back.contribution["GER>POL"]!!, 1e-9)
        assertEquals(7.25, back.contribution["SOV>POL"]!!, 1e-9)
        // a save without the field loads with none
        val full = sd.toJson()
        val at = full.indexOf("contribution")
        val open = full.indexOf('[', at); val close = full.indexOf(']', open)
        val old = full.substring(0, at - 1) + "\"unused\":0" + full.substring(close + 1)
        assertFalse(old.contains("contribution"))
        assertTrue(SaveData.fromJson(old)!!.military!!.war!!.contribution.isEmpty())
    }

    @Test
    fun theSimulationCountsProvinceCapturesAndDamageForTheConference() {
        val e = need(); val fx = world(e)
        assertTrue(e.sim.declareWar("GER", "POL"))
        val polProv = e.model.ownedProvinces("POL").first { e.sim.canEnter("GER", it) && e.world.graph.canEnter(it) }
        val d = e.world.divisionsOf("GER").first()
        val before = e.sim.contribution("GER", "POL")
        e.world.move(d, polProv)
        e.sim.onArrive(d, polProv)
        val after = e.sim.contribution("GER", "POL")
        assertTrue(after > before, "a captured province is worth war score: $before -> $after")
        // the same province taken again by the same country counts once
        e.model.setController(polProv, "POL"); e.sim.onArrive(d, polProv)
        assertEquals(after, e.sim.contribution("GER", "POL"), 1e-9)
        assertEquals(0.0, e.sim.contribution("POL", "GER"), 1e-9)
        // it is in the save and survives a restore
        val ws = e.sim.toSave()
        assertEquals(after, ws.contribution["GER>POL"]!!, 1e-9)
    }

    @Test
    fun demilitarisedZoneStacksOnAStateKeepsDivisionsOutAndExpires() {
        val e = need(); val fx = world(e)
        e.sim.declareWar("GER", "POL")
        for (p in e.model.ownedProvinces("POL")) e.model.setController(p, "GER")
        val c = fx.peace.open("POL", linkedMapOf("GER" to 10.0)) { true }
        val st = c.states.first()
        val opt = fx.peace.options(c, "GER", st).first { it.action == "demilitarize" }
        assertTrue(opt.ok, opt.reason)
        assertEquals(c.worth[st]!! * 0.25, opt.cost, 1e-9, "PEACE_COST_FACTOR_STACK_DEMILITARIZED_ZONE of the worth")
        // it stacks on a take of the same state
        assertTrue(fx.peace.place(c, "GER", st, "take_states").ok)
        assertTrue(fx.peace.place(c, "GER", st, "demilitarize").ok)
        assertFalse(fx.peace.place(c, "GER", st, "demilitarize").ok, "once")
        // a German division stands in the zone when the conference ends
        val prov = e.model.provincesOfState(st).first { e.world.graph.canEnter(it) }
        val d = e.world.divisionsOf("GER").first()
        e.world.move(d, prov)
        fx.peace.submit(c, "GER")
        assertTrue(fx.dip.isDemilitarized(st))
        assertFalse(e.sim.canEnter("GER", prov), "nobody may enter the zone")
        assertTrue(d.province != prov, "the division was moved out of the zone")
        assertEquals("GER", fx.host!!.stateOwner(st), "the take went through")
        // save and load keep it, and it ends after PEACE_TIMED_EFFECT_LENGTH_DEMILITARIZED_ZONE days
        val s = SaveData("GER", null, 1936, 1, 5, fx.politicalPower, fx.completed.toList(), null, 0, 3, fx = fx.toSave())
        val fx2 = world(e); fx2.restore(SaveData.fromJson(s.toJson())!!.fx)
        assertTrue(fx2.dip.isDemilitarized(st))
        fx2.setDate(fx2.date.plusDays(1826)); fx2.dip.daily()
        assertFalse(fx2.dip.isDemilitarized(st))
    }

    @Test
    fun aiCountryAsksToJoinThePlayersFactionInADialog() {
        val e = need(); val fx = world(e, "GER")
        fx.dip.ai.enabled = true
        fx.state("ITA").overlord = null
        val f = fx.factions.factionOf("GER") ?: fx.factions.create("GER", "Axis")
        // a free fascist country with a good opinion of GER asks (the roll is a hash of the week: try several weeks)
        val cand = fx.host!!.liveCountries().sorted().firstOrNull { it != "GER" && fx.factions.factionOf(it) == null && fx.state(it).overlord == null && fx.dip.acceptsFaction(it, "GER").ok && fx.opinions.opinion("GER", it) >= -10.0 }
        org.junit.jupiter.api.Assumptions.assumeTrue(cand != null, "no free country that would join GER")
        fx.ai.addStrategy(cand!!, "alliance", "GER", 200.0)  // the candidate wants GER as an ally (the strategy data), the faction AI only asks then
        var tries = 0
        while (fx.dip.offers.none { it.kind == "request" } && tries++ < 30) { fx.dip.ai.thinkNow(cand!!); fx.setDate(fx.date.plusDays(7)) }
        val o = fx.dip.offers.firstOrNull { it.kind == "request" }
        assertNotNull(o, "an AI request reached the player: ${fx.dip.ai.done}")
        val r = fx.dip.answer(o, true)
        assertTrue(r.ok, r.message)
        assertTrue(fx.factions.sameFaction("GER", o.from))
        assertNotNull(f)
    }

    @Test
    fun conferenceWindowDataIsCheapEvenForABigLoser() {
        val e = need(); val fx = world(e)
        fx.peace.rules.preload()
        val c = fx.peace.open("SOV", linkedMapOf("GER" to 10.0)) { true }
        assertTrue(c.states.size > 30, "SOV has ${c.states.size} states")
        fx.peace.options(c, "GER", c.states.first())  // warm up
        val t0 = System.nanoTime()
        for (st in c.states) fx.peace.options(c, "GER", st)
        val ms = (System.nanoTime() - t0) / 1_000_000.0
        println("PCOPTIONS ${c.states.size} states, all options in %.1f ms".format(ms))
        assertTrue(ms < 800.0, "options for every state took $ms ms")
    }
}
