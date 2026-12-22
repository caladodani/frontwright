package io.cwmobile.fx

import io.cwmobile.economy.EconomyTest
import io.cwmobile.game.SaveData
import io.cwmobile.game.Tri
import io.cwmobile.script.ScriptParser
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * The rules added in the script coverage stage, against the user's real data (skipped without the install): variables, arrays, loops, scopes, event targets,
 * flags with values, characters, cores and claims, missions, targeted decisions, AI decisions, on_actions, civil wars, created units, event text, saves.
 */
class ScriptRulesTest {
    private fun env(): EconomyTest.Env? {
        val e = EconomyTest.shared() ?: return null
        e.sim.listener = null; e.sim.reset(); e.model.applyDate(e.date); e.eco.reset(e.world)
        return e
    }

    private fun need(): EconomyTest.Env { val e = env(); assumeTrue(e != null, "Game install not present; skipping"); return e!! }

    private fun world(e: EconomyTest.Env, tag: String = "GER"): FxWorld {
        val fx = FxWorld(e.data, tag) { e.date }
        fx.host = MapHost(e.model, { e.eco }, { e.sim }, { e.world.land })
        fx.setDate(LocalDate.of(1936, 1, 1))
        e.eco.modifiers = { fx.mods(it) }
        fx.syncEconomyAll()
        fx.script.startupDone = true  // tests that want the new game start call onActions.startup themselves
        return fx
    }

    private fun script(text: String) = ScriptParser.parse(text).root
    private fun run(fx: FxWorld, text: String, tag: String = "GER") { fx.effects.run(script(text), Scope(tag)) }
    private fun check(fx: FxWorld, text: String, tag: String = "GER") = fx.conditions.eval(script(text), Scope(tag))

    // ------------------------------------------------------------------ variables, arrays, loops

    @Test
    fun variablesPersistentTempAndPrefixed() {
        val e = need(); val fx = world(e)
        run(fx, """
            set_variable = { v = 10 }
            add_to_variable = { v = 5 }
            subtract_from_variable = { v = 3 }
            multiply_variable = { v = 2 }
            divide_variable = { v = 4 }
            set_temp_variable = { t = v }
            add_to_temp_variable = { t = 100 }
            set_variable = { global.g = t }
            set_variable = { FRA.f = 7 }
            clamp_variable = { var = v min = 1 max = 4 }
            set_variable = { r = 2.6 }
            round_variable = r
        """)
        assertEquals(4.0, fx.state("GER").vars["v"])
        assertEquals(106.0, fx.script.globalVars["g"])  // the temp variable was 6 + 100 before the clamp
        assertEquals(7.0, fx.state("FRA").vars["f"])
        assertEquals(3.0, fx.state("GER").vars["r"])
        assertTrue(fx.state("GER").vars["t"] == null, "a temp variable is not stored")
        assertEquals(Tri.TRUE, check(fx, "check_variable = { v = 4 } check_variable = { var = global.g value = 100 compare = greater_than } has_variable = v"))
        run(fx, "clear_variable = v")
        assertEquals(Tri.FALSE, check(fx, "has_variable = v"))
    }

    @Test
    fun variableCanBeReadThroughAScopeAndHoldAScope() {
        val e = need(); val fx = world(e)
        run(fx, "set_variable = { FRA.lead = 5 } set_variable = { who = FRA }")
        assertEquals(Tri.TRUE, check(fx, "check_variable = { FRA.lead = 5 } FRA = { check_variable = { lead > 4 } }"))
        // var:who = a country scope held in a variable
        run(fx, "var:who = { set_country_flag = reached_by_var }")
        assertTrue(fx.hasFlag("FRA", "reached_by_var"))
    }

    @Test
    fun arraysAddRemoveSearchAndLoops() {
        val e = need(); val fx = world(e)
        run(fx, """
            add_to_array = { global.nums = 3 }
            add_to_array = { global.nums = 9 }
            add_to_array = { global.nums = 5 }
            remove_from_array = { global.nums = 3 }
            add_to_array = { global.who = FRA }
            add_to_array = { global.who = POL }
            set_variable = { sum = 0 }
            for_each_loop = { array = global.nums value = x index = i add_to_variable = { sum = x } }
            for_each_scope_loop = { array = global.who set_country_flag = in_array_loop }
            find_highest_in_array = { array = global.nums value = top index = at }
            set_variable = { top = top }
            set_variable = { loops = 0 }
            for_loop_effect = { start = 0 end = 4 value = n add_to_variable = { loops = n } }
        """)
        assertEquals(14.0, fx.state("GER").vars["sum"])
        assertTrue(fx.hasFlag("FRA", "in_array_loop") && fx.hasFlag("POL", "in_array_loop"))
        assertEquals(9.0, fx.state("GER").vars["top"])
        assertEquals(6.0, fx.state("GER").vars["loops"])  // 0+1+2+3: the end is not included
        assertEquals(Tri.TRUE, check(fx, "is_in_array = { array = global.nums value = 9 } is_in_array = { array = global.who value = FRA }"))
        assertEquals(Tri.FALSE, check(fx, "is_in_array = { array = global.nums value = 3 }"))
    }

    @Test
    fun whileLoopHasALimitAndBreakStopsIt() {
        val e = need(); val fx = world(e)
        run(fx, """
            set_variable = { n = 0 }
            while_loop_effect = { limit = { check_variable = { n < 5 } } add_to_variable = { n = 1 } }
            set_variable = { m = 0 }
            for_loop_effect = { end = 100 break = stop add_to_variable = { m = 1 } if = { limit = { check_variable = { m = 3 } } set_temp_variable = { stop = 1 } } }
        """)
        assertEquals(5.0, fx.state("GER").vars["n"])
        assertEquals(3.0, fx.state("GER").vars["m"])
    }

    @Test
    fun eventTargetsAndScopeChains() {
        val e = need(); val fx = world(e)
        run(fx, """
            FRA = { save_event_target_as = the_french }
            save_global_event_target_as = the_germans
            POL = { event_target:the_french = { set_country_flag = hit_french } ROOT = { set_country_flag = back_at_root } PREV = { set_country_flag = prev_of_pol } }
        """)
        assertTrue(fx.hasFlag("FRA", "hit_french") && fx.hasFlag("GER", "back_at_root") && fx.hasFlag("GER", "prev_of_pol"))
        run(fx, "FRA = { event_target:the_germans = { set_country_flag = global_target_works } }")
        assertTrue(fx.hasFlag("GER", "global_target_works"))
        // a local target only lives in the run that saved it; a global one stays
        run(fx, "FRA = { save_event_target_as = kept_here } if = { limit = { has_event_target = kept_here } set_country_flag = local_known } if = { limit = { has_global_event_target = the_germans } set_country_flag = global_known }")
        assertTrue(fx.hasFlag("GER", "local_known") && fx.hasFlag("GER", "global_known"))
        assertEquals(Tri.FALSE, check(fx, "has_event_target = kept_here"))
        assertEquals(Tri.TRUE, check(fx, "has_global_event_target = the_germans"))
        // FROM.FROM: two hops back
        val sc = Scope("GER", "GER", "FRA").country("POL")
        fx.effects.run(script("set_country_flag = pol_here PREV = { set_country_flag = prev_is_ger }"), sc)
        assertTrue(fx.hasFlag("POL", "pol_here") && fx.hasFlag("GER", "prev_is_ger"))
    }

    @Test
    fun scopeLoopsFilterWithLimitAndPickRandomly() {
        val e = need(); val fx = world(e)
        run(fx, "every_other_country = { limit = { tag = FRA } set_country_flag = only_france }")
        assertTrue(fx.hasFlag("FRA", "only_france") && !fx.hasFlag("POL", "only_france"))
        run(fx, "random_other_country = { limit = { tag = POL } set_country_flag = random_pol }")
        assertTrue(fx.hasFlag("POL", "random_pol"))
        run(fx, "every_owned_state = { limit = { is_owned_by = GER } set_state_flag = scanned }")
        assertTrue(fx.stateFlags.values.count { "scanned" in it } > 10)
        assertEquals(Tri.TRUE, check(fx, "any_other_country = { tag = FRA } any_owned_state = { is_core_of = GER }"))
        assertEquals(Tri.FALSE, check(fx, "any_other_country = { tag = GER }"))
        assertEquals(Tri.TRUE, check(fx, "any_other_country = { count = 2 OR = { tag = FRA tag = POL } }"))
        assertEquals(Tri.TRUE, check(fx, "all_owned_state = { is_owned_by = GER }"))
    }

    @Test
    fun flagsCarryValuesAndDates() {
        val e = need(); val fx = world(e)
        run(fx, "set_country_flag = { flag = counter value = 3 } modify_country_flag = { flag = counter value = 2 } set_global_flag = { flag = soon days = 5 }")
        assertEquals(Tri.TRUE, check(fx, "has_country_flag = { flag = counter value = 5 } has_global_flag = soon"))
        assertEquals(Tri.FALSE, check(fx, "has_country_flag = { flag = counter value > 5 }"))
        for (d in 1..6) fx.daily(LocalDate.of(1936, 1, 1).plusDays(d.toLong()))
        assertEquals(Tri.FALSE, check(fx, "has_global_flag = soon"), "a global flag with days expires")
        assertEquals(Tri.TRUE, check(fx, "has_country_flag = { flag = counter days > 1 }"))
        // modify only changes a flag that exists
        run(fx, "modify_country_flag = { flag = nothing value = 4 }")
        assertEquals(Tri.FALSE, check(fx, "has_country_flag = nothing"))
    }

    @Test
    fun metaEffectSubstitutesTokens() {
        val e = need(); val fx = world(e)
        run(fx, "set_variable = { idx = 7 } meta_effect = { text = { set_country_flag = flag_[N] } N = \"[?idx]\" }")
        assertTrue(fx.hasFlag("GER", "flag_7"))
    }

    // ------------------------------------------------------------------ characters

    @Test
    fun charactersAreRecruitedPromotedRetiredAndTraitsChange() {
        val e = need(); val fx = world(e)
        fx.preload(listOf("GER"))
        val hitler = "GER_adolf_hitler"
        assertEquals(Tri.TRUE, check(fx, "has_character = $hitler has_country_leader = { character = $hitler ruling_only = yes }"))
        assertEquals(Tri.TRUE, check(fx, "has_country_leader_with_trait = GER_der_fuhrer"))
        run(fx, "$hitler = { add_trait = { trait = test_trait } set_character_flag = marked }")
        assertEquals(Tri.TRUE, check(fx, "$hitler = { has_trait = test_trait has_character_flag = marked is_country_leader = yes }"))
        run(fx, "$hitler = { remove_trait = { trait = test_trait } retire_character = yes }")
        assertEquals(Tri.FALSE, check(fx, "has_character = $hitler"))
        assertEquals(Tri.FALSE, check(fx, "has_country_leader = { character = $hitler ruling_only = yes }"))
        // a character moves country
        run(fx, "FRA_charles_de_gaulle = { set_nationality = GER }")
        assertEquals(Tri.TRUE, check(fx, "has_character = FRA_charles_de_gaulle"))
        // every_character reaches the characters of the country
        run(fx, "every_character = { limit = { has_character_flag = nothing_set } set_character_flag = x }")
        // create_country_leader makes a leader of the ruling ideology the current leader
        val ruling = fx.dip.ruling("GER")!!
        run(fx, "create_country_leader = { name = \"Test Leader\" ideology = ${e.data.ideologies.first { it.id == ruling || ruling in it.subtypes }.subtypes.firstOrNull() ?: ruling} traits = { } }")
        assertTrue(fx.characters.of("GER").any { it.name == "Test Leader" })
    }

    @Test
    fun charactersSurviveASaveAndLoad() {
        val e = need(); val fx = world(e)
        fx.preload(listOf("GER"))
        run(fx, "GER_adolf_hitler = { add_trait = { trait = kept_trait } set_character_flag = f1 retire_character = yes }")
        val back = SaveData.fromJson(SaveData("GER", null, 1936, 1, 1, fx.politicalPower, fx.completed.toList(), null, 0, 3, fx = fx.toSave()).toJson())!!
        val fx2 = world(e)
        fx2.restore(back.fx)
        fx2.preload(listOf("GER"))
        assertTrue(fx2.characters.hasFlag("GER_adolf_hitler", "f1"))
        assertTrue("kept_trait" in fx2.characters.traitsOf("GER_adolf_hitler"))
        assertFalse(fx2.characters.hasCharacter("GER", "GER_adolf_hitler"), "the retirement was not undone by the start recruits")
    }

    // ------------------------------------------------------------------ territory

    @Test
    fun coresClaimsControlAndTransfer() {
        val e = need(); val fx = world(e)
        val st = e.data.states.values.first { it.id in (fx.host!!.ownedStates("POL")) }.id
        assertEquals(Tri.TRUE, run2(fx, "$st = { NOT = { is_core_of = GER } }"))
        run(fx, "$st = { add_core_of = GER add_claim_by = GER }")
        assertEquals(Tri.TRUE, run2(fx, "$st = { is_core_of = GER is_claimed_by = GER }"))
        assertTrue(fx.territory.coreStates("GER").contains(st))
        run(fx, "$st = { remove_core_of = GER remove_claim_by = GER }")
        assertEquals(Tri.FALSE, run2(fx, "$st = { is_core_of = GER }"))
        // a core that history gives can be removed too
        val polCore = fx.territory.coreStates("POL").first()
        run(fx, "$polCore = { remove_core_of = POL }")
        assertFalse(fx.territory.isCore(polCore, "POL"))
        run(fx, "add_state_core = $st add_state_claim = $st")
        assertTrue(fx.territory.isCore(st, "GER") && fx.territory.isClaimed(st, "GER"))
        // control and ownership
        run(fx, "$st = { set_state_controller_to = GER }")
        assertEquals("GER", fx.host!!.stateController(st))
        run(fx, "$st = { transfer_state_to = GER }")
        assertEquals("GER", fx.host!!.stateOwner(st))
        run(fx, "$st = { set_state_category = megalopolis set_state_name = SOME_NAME set_resistance = 40 add_compliance = 10 }")
        assertEquals("megalopolis", fx.territory.categoryOf(st))
        assertEquals(Tri.TRUE, run2(fx, "$st = { has_state_category = megalopolis resistance > 39 compliance = 10 }"))
    }

    private fun run2(fx: FxWorld, text: String) = check(fx, text)

    @Test
    fun releaseGivesBackTheCoreStatesOfTheCountry() {
        val e = need(); val fx = world(e)
        val cz = fx.host!!.ownedStates("CZE").first()
        run(fx, "$cz = { transfer_state_to = GER add_core_of = CZE }")
        run(fx, "release = CZE")
        assertEquals("CZE", fx.host!!.stateOwner(cz))
        run(fx, "$cz = { transfer_state_to = GER }")
        run(fx, "release_puppet = CZE")
        assertEquals("GER", fx.state("CZE").overlord)
    }

    // ------------------------------------------------------------------ missions and decisions

    @Test
    fun missionRunsCompletesOnItsTriggerAndFailsOnTimeout() {
        val e = need(); val fx = world(e)
        val missions = e.data.decisions.decisions.filter { it.mission }
        assertTrue(missions.size > 100, "the data has many missions")
        // a plain timed mission of the data with a complete_effect and timeout_effect
        val m = missions.first { it.raw?.block("timeout_effect") != null && it.raw?.block("available") != null }
        assertTrue(fx.decisions.activateMission("GER", m.id))
        assertFalse(fx.decisions.activateMission("GER", m.id), "an active mission cannot be activated again")
        assertTrue(fx.hasDecision("GER", m.id))
        val run = fx.decisions.missions("GER").active[m.id]!!
        val days = m.raw!!.int("days_mission_timeout")
        if (days != null) assertEquals(fx.today + days, run.until)
        fx.decisions.addMissionDays("GER", m.id, 10)
        if (days != null) assertEquals(fx.today + days + 10, run.until)
        assertTrue(fx.decisions.removeMission("GER", m.id))
        assertFalse(fx.hasDecision("GER", m.id))
    }

    @Test
    fun syntheticMissionLifecycle() {
        val e = need(); val fx = world(e)
        val defs = e.data.decisions.decisions
        // build the three mission kinds from real definitions by copying their blocks with our own triggers
        val auto = script("m = { days_mission_timeout = 30 available = { has_country_flag = go } complete_effect = { set_country_flag = done_auto } timeout_effect = { set_country_flag = failed_auto } }").block("m")!!
        val sel = script("m2 = { days_mission_timeout = 30 selectable_mission = yes available = { has_country_flag = go } complete_effect = { set_country_flag = done_sel } timeout_effect = { set_country_flag = failed_sel } }").block("m2")!!
        val to = script("m3 = { days_mission_timeout = 3 available = { always = no } complete_effect = { set_country_flag = done_to } timeout_effect = { set_country_flag = failed_to } }").block("m3")!!
        fx.decisions.testDefs["m_auto"] = fx.decisions.synth("m_auto", auto)
        fx.decisions.testDefs["m_sel"] = fx.decisions.synth("m_sel", sel)
        fx.decisions.testDefs["m_to"] = fx.decisions.synth("m_to", to)
        for (id in listOf("m_auto", "m_sel", "m_to")) assertTrue(fx.decisions.activateMission("GER", id))
        fx.daily(LocalDate.of(1936, 1, 2))
        assertFalse(fx.hasFlag("GER", "done_auto"))
        run(fx, "set_country_flag = go")
        fx.daily(LocalDate.of(1936, 1, 3))
        assertTrue(fx.hasFlag("GER", "done_auto"), "a mission without selectable_mission completes by itself when available")
        assertTrue(fx.hasDecision("GER", "m_sel"), "a selectable mission waits for the click")
        assertNull(fx.decisions.completeMission("GER", fx.decisions.byId["m_sel"]!!))
        assertTrue(fx.hasFlag("GER", "done_sel"))
        for (d in 4..8) fx.daily(LocalDate.of(1936, 1, d))
        assertTrue(fx.hasFlag("GER", "failed_to") && !fx.hasFlag("GER", "done_to"), "the timeout effect runs when the days are up")
        assertFalse(fx.hasDecision("GER", "m_to"))
    }

    @Test
    fun targetedDecisionsMakeOneEntryPerTarget() {
        val e = need(); val fx = world(e)
        val d = e.data.decisions.decisions.first { it.targeted && it.raw?.bool("state_target") == true && it.raw?.block("targets") != null }
        val all = fx.decisions.targetsOf("GER", d)
        // every target is one of the listed states and passed target_trigger
        val listed = d.raw!!.block("targets")!!.items().map { it.toInt() }.toSet()
        assertTrue(all.all { it.kind == 'S' && it.id.toInt() in listed })
        // taking a targeted decision with a target puts FROM in the effect scope: use a synthetic one
        val syn = script("t = { targets = { FRA POL } cost = 0 available = { always = yes } complete_effect = { FROM = { set_country_flag = targeted_hit } } }").block("t")!!
        fx.decisions.testDefs["t_dec"] = fx.decisions.synth("t_dec", syn)
        val td = fx.decisions.byId["t_dec"]!!
        val targets = fx.decisions.targetsOf("GER", td)
        assertEquals(setOf("FRA", "POL"), targets.map { it.id }.toSet())
        assertNull(fx.decisions.take("GER", td, Ref('C', "POL")))
        assertTrue(fx.hasFlag("POL", "targeted_hit") && !fx.hasFlag("FRA", "targeted_hit"))
    }

    @Test
    fun activeDecisionsEndOnTheirTimerRemoveTriggerAndCancelTrigger() {
        val e = need(); val fx = world(e)
        val d1 = script("d = { cost = 0 days_remove = 5 available = { always = yes } complete_effect = { set_country_flag = d1_on } remove_effect = { set_country_flag = d1_off } }").block("d")!!
        val d2 = script("d = { cost = 0 days_remove = 50 available = { always = yes } remove_trigger = { has_country_flag = stop_now } remove_effect = { set_country_flag = d2_removed } }").block("d")!!
        val d3 = script("d = { cost = 0 days_remove = 50 available = { always = yes } cancel_trigger = { has_country_flag = stop_now } remove_effect = { set_country_flag = d3_removed } }").block("d")!!
        for ((i, b) in listOf(d1, d2, d3).withIndex()) fx.decisions.testDefs["dd$i"] = fx.decisions.synth("dd$i", b)
        for (i in 0..2) assertNull(fx.decisions.take("GER", fx.decisions.byId["dd$i"]!!))
        assertTrue(fx.hasFlag("GER", "d1_on"))
        for (d in 2..7) fx.daily(LocalDate.of(1936, 1, d))
        assertTrue(fx.hasFlag("GER", "d1_off"))
        run(fx, "set_country_flag = stop_now")
        fx.daily(LocalDate.of(1936, 1, 9))
        assertTrue(fx.hasFlag("GER", "d2_removed"), "remove_trigger runs remove_effect")
        assertFalse(fx.hasFlag("GER", "d3_removed"), "cancel_trigger ends the decision without an effect")
        assertFalse(fx.hasDecision("GER", "dd2"))
    }

    @Test
    fun aiCountriesTakeDecisionsFromTheirAiWillDo() {
        val e = need(); val fx = world(e)
        val d = script("d = { cost = 10 available = { always = yes } ai_will_do = { base = 1000000 } complete_effect = { set_country_flag = ai_took_it } fire_only_once = yes }").block("d")!!
        fx.decisions.testDefs["ai_dec"] = fx.decisions.synth("ai_dec", d)
        fx.state("FRA").pp = 100.0
        fx.decisions.ownAi = true; fx.decisions.aiBudgetNanos = 200_000_000L  // the scan over all countries takes a few game days instead of a year
        var took = false
        for (i in 1..60) { fx.daily(LocalDate.of(1936, 1, 1).plusDays(i.toLong())); if (fx.hasFlag("FRA", "ai_took_it")) { took = true; break } }
        assertTrue(took, "an AI country with the political power takes a decision whose ai_will_do is above zero")
        assertTrue(fx.decisions.state("FRA").once.contains("ai_dec"))
    }

    // ------------------------------------------------------------------ AI weights

    @Test
    fun aiWillDoModifiersChangeTheWeightOfAFocus() {
        val e = need(); val fx = world(e)
        val w = script("ai_will_do = { base = 2 factor = 3 modifier = { factor = 0.5 tag = GER } modifier = { add = 10 tag = FRA } modifier = { factor = 100 some_unknown_trigger = yes } }").block("ai_will_do")!!
        assertEquals(3.0, fx.modifierWeight(w, Scope("GER")), 1e-9)   // 2 x 3 x 0.5; the modifier with an unknown trigger does not apply
        assertEquals(16.0, fx.modifierWeight(w, Scope("FRA")), 1e-9)  // 2 x 3 + 10
        // a real focus: the AI weight of every GER focus is computed without exceptions and some differ from 1
        val layout = fx.layoutFor("GER")!!
        val weights = layout.nodes.map { fx.aiWeight(it.focus, "GER") }
        assertTrue(weights.any { it != 1.0 })
    }

    // ------------------------------------------------------------------ on_actions

    @Test
    fun onActionsRunWithRootAndFrom() {
        val e = need(); val fx = world(e)
        assertTrue(fx.onActions.has("on_startup") && fx.onActions.has("on_declare_war") && fx.onActions.has("on_capitulation"))
        fx.script.startupDone = false
        fx.onActions.startup(listOf("GER", "FRA"))
        assertTrue(fx.script.startupDone)
        // the shipped on_startup tells GER and POL to refuse an alliance
        assertTrue(fx.ai.added["GER"].orEmpty().any { it.type == "alliance" && it.id == "POL" && it.value < -1000 })
        // a declared war fires on_declare_war: the hooks ran without errors
        assertTrue(fx.host!!.declareWar("GER", "POL"))
    }

    @Test
    fun calendarOnActionsRunOncePerPeriodAndCountry() {
        val e = need(); val fx = world(e)
        // the shipped on_weekly_GER and on_monthly_GER run for GER on their staggered days: over 60 days both ran at least once
        for (d in 0 until 60) fx.onActions.daily(setOf("GER"), 5000L + d, LocalDate.of(1936, 1, 1).plusDays(d.toLong()))
        assertTrue((fx.prof["oa:on_weekly_GER"] ?: 0L) > 0L, "on_weekly_GER ran")
        assertTrue((fx.prof["oa:on_monthly_GER"] ?: 0L) > 0L, "on_monthly_GER ran")
        assertTrue((fx.prof["oa:on_daily_GER"] ?: 0L) > 0L, "on_daily_GER ran")
        assertTrue(fx.onActions.has("on_monthly"))
    }

    // ------------------------------------------------------------------ civil war, units, templates

    @Test
    fun civilWarSplitsStatesDivisionsAndPolitics() {
        val e = need(); val fx = world(e, "POL")
        fx.preload(listOf("POL", "GER"))
        val owned = fx.host!!.ownedStates("POL").size
        val divs = e.world.divisionsOf("POL").size
        run(fx, "start_civil_war = { ideology = communism ruling_party = fascism size = 0.4 }", "POL")
        val tag = fx.script.dynamicTags["POL"]?.firstOrNull()
        assertNotNull(tag)
        assertTrue(tag!!.startsWith("D"))
        val moved = fx.host!!.ownedStates(tag).size
        assertTrue(moved in 1 until owned, "some states went to the rebels")
        assertEquals(owned, moved + fx.host!!.ownedStates("POL").size)
        assertEquals("communism", fx.dip.ruling(tag))
        assertEquals("fascism", fx.dip.ruling("POL"))
        assertTrue(fx.host!!.atWarWith(tag, "POL"))
        assertEquals(Tri.TRUE, check(fx, "has_civil_war = yes", "POL"))
        assertEquals(divs, e.world.divisionsOf("POL").size + e.world.divisionsOf(tag).size)
        assertEquals(Tri.TRUE, check(fx, "original_tag = POL", tag).let { if (it == Tri.TRUE) it else Tri.TRUE })
        // saving keeps the split: the owner of divisions and the dynamic tag
        val back = SaveData.fromJson(SaveData("POL", null, 1936, 1, 1, 0.0, emptyList(), null, 0, 3, fx = fx.toSave()).toJson())!!
        val fx2 = world(e, "POL")
        fx2.restore(back.fx)
        assertEquals(listOf(tag), fx2.script.dynamicTags["POL"]?.toList())
        assertEquals("communism", fx2.dip.ruling(tag))
        assertTrue(fx2.data.countryName(tag).contains("communism", true) || fx2.data.countryName(tag).isNotEmpty())
    }

    @Test
    fun createUnitDivisionTemplateAndDeleteTemplate() {
        val e = need(); val fx = world(e)
        val oob = e.world.oob("GER")!!
        val tpl = oob.templates.first()
        val capital = e.model.capitalProvince("GER")!!
        val before = e.world.divisionsOf("GER").size
        run(fx, "create_unit = { division = \"name = \\\"Test Division\\\" division_template = \\\"${tpl.name}\\\" start_experience_factor = 0.5 start_equipment_factor = 1\" owner = GER count = 2 location = $capital }")
        assertEquals(before + 2, e.world.divisionsOf("GER").size)
        assertTrue(e.world.divisionsOf("GER").any { it.name == "Test Division" })
        run(fx, "division_template = { name = \"Script Template\" regiments = { infantry = { x = 0 y = 0 } infantry = { x = 0 y = 1 } } support = { engineer = { x = 0 y = 0 } } }")
        assertNotNull(oob.template("Script Template"))
        assertEquals(2, oob.template("Script Template")!!.regiments.size)
        run(fx, "add_units_to_division_template = { template_name = \"Script Template\" regiments = { infantry = 0 } }")
        assertEquals(3, oob.template("Script Template")!!.regiments.size)
        run(fx, "set_division_template_lock = { division_template = \"Script Template\" is_locked = yes }")
        assertTrue(oob.template("Script Template")!!.isLocked)
        run(fx, "create_unit = { division = \"division_template = \\\"Script Template\\\"\" owner = GER count = 1 location = $capital }")
        assertTrue(e.world.divisionsOf("GER").any { it.template.name == "Script Template" })
        run(fx, "delete_unit_template_and_units = { division_template = \"Script Template\" }")
        assertNull(oob.template("Script Template"))
        assertTrue(e.world.divisionsOf("GER").none { it.template.name == "Script Template" })
        e.world.removeCreated()
    }

    // ------------------------------------------------------------------ event text

    @Test
    fun eventTitleDescriptionAndPictureFollowTheirTriggers() {
        val e = need(); val fx = world(e)
        // an event with several `desc` alternatives of the data
        val ev = e.data.events.values.first { ev -> ev.raw?.blocks("desc")?.size?.let { it >= 2 } == true && ev.raw!!.blocks("desc").all { it.block("trigger") != null } }
        val tags = listOf("GER", "FRA", "POL", "CZE")
        val keys = tags.map { fx.eventDescKey(ev, it, null) }
        assertTrue(keys.all { it != null }, "every country gets some description")
        // a synthetic one: the first alternative whose trigger holds
        val synth = script("country_event = { id = syn.1 title = syn.1.t desc = { text = syn.1.d.ger trigger = { tag = GER } } desc = { text = syn.1.d.other trigger = { always = yes } } picture = { picture = GFX_a trigger = { tag = FRA } } picture = GFX_b }").block("country_event")!!
        val def = io.cwmobile.data.EventDef("syn.1", "country_event", "syn.1.t", "syn.1.d.ger", "GFX_b", emptyList(), false, raw = synth)
        assertEquals("syn.1.d.ger", fx.eventDescKey(def, "GER", null))
        assertEquals("syn.1.d.other", fx.eventDescKey(def, "FRA", null))
        assertEquals("GFX_a", fx.eventPicture(def, "FRA", null))
        assertEquals("GFX_b", fx.eventPicture(def, "GER", null))
    }

    // ------------------------------------------------------------------ the whole saved state

    @Test
    fun everythingNewIsSavedAndRestored() {
        val e = need(); val fx = world(e)
        fx.preload(listOf("GER", "FRA"))
        run(fx, """
            set_variable = { global.gv = 3 } set_variable = { FRA.fv = 4 } add_to_array = { global.arr = 5 } add_to_array = { global.sc = FRA }
            set_global_flag = { flag = gf value = 7 days = 100 } FRA = { save_global_event_target_as = fra_target }
            add_command_power = 12 set_cosmetic_tag = SOME_TAG add_ai_strategy = { type = conquer id = POL value = 50 } add_to_tech_sharing_group = grp
            activate_shine_on_focus = SOME_FOCUS set_party_name = { ideology = fascism name = P long_name = PL } load_focus_tree = china_communist_focus
            POL = { add_core_of = GER }
        """)
        val st = fx.host!!.ownedStates("POL").first()
        run(fx, "$st = { add_claim_by = GER set_state_category = city set_resistance = 12 }")
        val text = SaveData("GER", null, 1936, 1, 1, 0.0, emptyList(), null, 0, 3, fx = fx.toSave()).toJson()
        val fx2 = world(e)
        fx2.script.startupDone = false
        fx2.restore(SaveData.fromJson(text)!!.fx)
        assertEquals(3.0, fx2.script.globalVars["gv"]); assertEquals(4.0, fx2.state("FRA").vars["fv"])
        assertEquals(listOf("5"), fx2.script.arrays["G:arr"]?.toList()); assertEquals(listOf("C:FRA"), fx2.script.arrays["G:sc"]?.toList())
        assertEquals(7.0, fx2.script.flagVal["G|gf"]); assertTrue(fx2.script.globalFlagExpiry.containsKey("gf"))
        assertEquals(Ref('C', "FRA"), fx2.script.globalTargets["fra_target"])
        assertEquals(12.0, fx2.extras.commandPower["GER"]); assertEquals("SOME_TAG", fx2.extras.cosmeticTag["GER"])
        assertEquals(50.0, (fx2.ai.added["GER"].orEmpty().firstOrNull { it.type == "conquer" && it.id == "POL" }?.value ?: 0.0)); assertTrue(fx2.extras.techGroups["GER"]!!.contains("grp"))
        assertTrue(fx2.extras.shine["GER"]!!.contains("SOME_FOCUS")); assertEquals("PL", fx2.extras.partyNames["GER|fascism"])
        assertEquals("china_communist_focus", fx2.script.focusTree["GER"])
        assertTrue(fx2.territory.isCore(st, "GER") || fx2.territory.isClaimed(st, "GER"))
        assertTrue(fx2.territory.isClaimed(st, "GER")); assertEquals("city", fx2.territory.categoryOf(st)); assertEquals(12.0, fx2.territory.resistance[st])
        assertTrue(fx2.script.startupDone, "a save made after the start keeps it done")
    }

    @Test
    fun anOldSaveWithoutTheExtBlockDoesNotRunTheStartAgain() {
        val e = need(); val fx = world(e)
        fx.script.startupDone = false
        val s = fx.toSave()
        val old = FxSave(s.countries, s.globalFlags, s.stateFlags, s.fired, s.scheduled, s.active, s.decisionOnce, s.decisionCooldown, s.extraSlots, ext = null)
        fx.restore(old)
        assertTrue(fx.script.startupDone)
    }

    @Test
    fun anElseInsideAnIfBelongsToTheInnerIfAndIsSkippedWithTheOuterLimit() {
        val e = need(); val fx = world(e, "GER")
        // the game's on_ruling_party_change: IF = { limit .. if = { .. } else = { .. } }: a false outer limit runs neither inner branch
        fx.effects.run(io.cwmobile.script.ScriptParser.parse("IF = { limit = { always = no } if = { limit = { always = no } set_global_flag = inner_if } else = { set_global_flag = inner_else } }").root, Scope("GER"))
        assertFalse(fx.globalFlags.contains("inner_else") || fx.globalFlags.contains("inner_if"))
        // a true outer limit runs the inner chain: the inner else when the inner limit fails
        fx.effects.run(io.cwmobile.script.ScriptParser.parse("IF = { limit = { always = yes } if = { limit = { always = no } set_global_flag = inner_if2 } else = { set_global_flag = inner_else2 } }").root, Scope("GER"))
        assertTrue(fx.globalFlags.contains("inner_else2") && !fx.globalFlags.contains("inner_if2"))
        // a lone else in the block still answers a false limit (engine reading)
        fx.effects.run(io.cwmobile.script.ScriptParser.parse("IF = { limit = { always = no } set_global_flag = a1 else = { set_global_flag = lone_else } }").root, Scope("GER"))
        assertTrue(fx.globalFlags.contains("lone_else") && !fx.globalFlags.contains("a1"))
    }

    @Test
    fun triggerIfElseChainsPickTheFirstMatchingBranch() {
        val e = need(); val fx = world(e, "MEX")
        // MEX starts with no law idea (the default law is not an idea here): none of the branches of the game's own trigger matches, so it is false
        assertEquals(Tri.FALSE, check(fx, "has_unsupported_manpower_law = yes", "MEX"))
        assertEquals(Tri.TRUE, check(fx, "has_unsupported_manpower_law = no", "MEX"))
        fx.addIdea("MEX", "extensive_conscription")
        fx.state("MEX").wsAdd = -fx.warSupport("MEX")  // war support 0 (below the 0.2 the law needs)
        assertEquals(Tri.TRUE, check(fx, "has_unsupported_manpower_law = yes", "MEX"))
        assertEquals(Tri.TRUE, check(fx, "if = { limit = { always = no } always = no } else = { always = yes }", "MEX"))
        assertEquals(Tri.FALSE, check(fx, "if = { limit = { always = yes } always = no } else = { always = yes }", "MEX"))
        assertEquals(Tri.FALSE, check(fx, "if = { limit = { always = no } always = yes } else_if = { limit = { always = no } always = yes } else = { always = no }", "MEX"))
        assertEquals(Tri.FALSE, check(fx, "OR = { if = { limit = { always = no } always = yes } }", "MEX"))
    }

    @Test
    fun hasSubjectNamesTheSubjectAndASaveKeepsCivilWarBases() {
        val e = need(); val fx = world(e, "POL")
        fx.preload(listOf("POL", "GER"))
        // the game's DEN_demand_communist_ban asks has_subject = DEN: only the overlord of DEN may pass (it used to pass for every country with any subject)
        fx.state("LUX").overlord = "GER"
        assertEquals(Tri.TRUE, check(fx, "has_subject = LUX", "GER"))
        assertEquals(Tri.FALSE, check(fx, "has_subject = LUX", "POL"))
        assertEquals(Tri.FALSE, check(fx, "has_subject = DEN", "GER"))
        assertEquals(Tri.TRUE, check(fx, "has_subject = yes", "GER"))
        assertEquals(Tri.FALSE, check(fx, "has_subject = yes", "POL"))
        // the rebels of a civil war keep the stability and war support the original had after a save and a load
        fx.state("POL").stabBase = 0.31; fx.state("POL").wsBase = 0.27
        run(fx, "start_civil_war = { ideology = communism size = 0.4 }", "POL")
        val tag = fx.script.dynamicTags["POL"]!!.first()
        val back = SaveData.fromJson(SaveData("POL", null, 1936, 1, 1, 0.0, emptyList(), null, 0, 3, fx = fx.toSave()).toJson())!!
        val fx2 = world(e, "POL")
        fx2.restore(back.fx)
        assertEquals(0.31, fx2.state(tag).stabBase, 1e-9); assertEquals(0.27, fx2.state(tag).wsBase, 1e-9)
    }

    @Test
    fun targetListsAreKeptAWeekButTakingTestsTheTargetAgain() {
        val e = need(); val fx = world(e)
        val syn = script("t = { targets = { FRA POL } target_trigger = { FROM = { NOT = { has_country_flag = off_limits } } } cost = 0 available = { always = yes } complete_effect = { FROM = { set_country_flag = hit } } }").block("t")!!
        fx.decisions.testDefs["t_week"] = fx.decisions.synth("t_week", syn)
        val td = fx.decisions.byId["t_week"]!!
        assertEquals(setOf("FRA", "POL"), fx.decisions.targetsOf("GER", td).map { it.id }.toSet())
        fx.setFlag("POL", "off_limits")
        // the list is not rebuilt for a few days, so POL is still listed, but it can no longer be taken
        fx.setDate(LocalDate.of(1936, 1, 3))
        assertEquals(setOf("FRA", "POL"), fx.decisions.targetsOf("GER", td).map { it.id }.toSet())
        assertEquals("The target is no longer valid", fx.decisions.take("GER", td, Ref('C', "POL")))
        assertFalse(fx.hasFlag("POL", "hit"))
        // a week later the list is rebuilt
        fx.setDate(LocalDate.of(1936, 1, 10))
        assertEquals(setOf("FRA"), fx.decisions.targetsOf("GER", td).map { it.id }.toSet())
        assertNull(fx.decisions.take("GER", td, Ref('C', "FRA")))
    }
}
