package io.cwmobile.fx

import io.cwmobile.economy.EconomyTest
import io.cwmobile.game.SaveData
import io.cwmobile.script.ScriptParser
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The effect and trigger interpreter against hand-built scripts and the user's real focuses, events and decisions (skipped without the install). */
class FxTest {
    private fun env(): EconomyTest.Env? {
        val e = EconomyTest.shared() ?: return null
        e.sim.listener = null; e.sim.reset(); e.model.applyDate(e.date); e.eco.reset(e.world)
        return e
    }

    private fun world(e: EconomyTest.Env, tag: String = "GER"): FxWorld {
        val fx = FxWorld(e.data, tag) { e.date }
        fx.host = MapHost(e.model, { e.eco }, { e.sim })
        fx.setDate(LocalDate.of(1936, 1, 1))
        e.eco.modifiers = { fx.mods(it) }
        fx.syncEconomyAll()
        return fx
    }

    private fun script(text: String) = ScriptParser.parse(text).root

    private fun need(): EconomyTest.Env { val e = env(); assumeTrue(e != null, "Game install not present; skipping"); return e!! }

    @Test
    fun politicalPowerStabilityAndFlags() {
        val e = need(); val fx = world(e)
        val pp0 = fx.state("GER").pp; val st0 = fx.stability("GER")
        fx.effects.run(script("add_political_power = 50 add_stability = 0.1 add_war_support = -0.05 set_country_flag = my_flag set_global_flag = g"), Scope("GER"))
        assertEquals(pp0 + 50, fx.state("GER").pp, 1e-9)
        assertEquals(st0 + 0.1, fx.stability("GER"), 1e-9)
        assertTrue(fx.hasFlag("GER", "my_flag")); assertTrue("g" in fx.globalFlags)
        assertEquals(io.cwmobile.game.Tri.TRUE, fx.conditions.eval(script("has_country_flag = my_flag has_global_flag = g NOT = { has_country_flag = other }"), Scope("GER")))
        assertEquals(io.cwmobile.game.Tri.FALSE, fx.conditions.eval(script("has_country_flag = my_flag"), Scope("FRA")))
    }

    @Test
    fun ifElseLimitScopesAndRandomList() {
        val e = need(); val fx = world(e)
        fx.effects.run(script("""
            if = { limit = { tag = GER } set_country_flag = was_ger }
            if = { limit = { tag = FRA } set_country_flag = was_fra } else = { set_country_flag = not_fra }
            FRA = { set_country_flag = fra_flag ROOT = { set_country_flag = back_in_root } }
            random_list = { 100 = { set_country_flag = lucky } 0 = { set_country_flag = never } }
        """), Scope("GER"))
        assertTrue(fx.hasFlag("GER", "was_ger")); assertTrue(!fx.hasFlag("GER", "was_fra")); assertTrue(fx.hasFlag("GER", "not_fra"))
        assertTrue(fx.hasFlag("FRA", "fra_flag")); assertTrue(fx.hasFlag("GER", "back_in_root")); assertTrue(fx.hasFlag("GER", "lucky")); assertTrue(!fx.hasFlag("GER", "never"))
        val owned = fx.host!!.ownedStates("GER")
        assertTrue(owned.size > 10)
        fx.effects.run(script("every_owned_state = { limit = { is_owned_by = GER } set_state_flag = seen }"), Scope("GER"))
        assertTrue(owned.all { fx.stateFlags[it]?.contains("seen") == true })
        fx.effects.run(script("random_owned_state = { set_state_flag = lone }"), Scope("GER"))
        assertEquals(1, fx.stateFlags.values.count { "lone" in it })
    }

    @Test
    fun unsupportedEffectsAreCountedNotFatal() {
        val e = need(); val fx = world(e)
        fx.effects.run(script("totally_made_up_effect = 5 totally_made_up_effect = { a = b } add_political_power = 1 custom_effect_tooltip = x add_ai_strategy = { type = x }"), Scope("GER"))
        assertEquals(2, fx.unsupportedEffects["totally_made_up_effect"])
        assertEquals(null, fx.ignoredEffects["add_ai_strategy"])
        assertTrue(fx.state("GER").pp >= 1.0)
        assertEquals(io.cwmobile.game.Tri.UNKNOWN, fx.conditions.eval(script("some_made_up_trigger = yes"), Scope("GER")))
        assertEquals(1, fx.unsupportedTriggers["some_made_up_trigger"])
    }

    @Test
    fun ideasChangeModifiersAndLawsReplaceEachOther() {
        val e = need(); val fx = world(e)
        val factoryIdea = e.data.ideas.values.first { !it.law && it.modifier?.double("industrial_capacity_factory") != null && it.category == "country" && it.id.startsWith("GER_") && it.id !in fx.state("GER").ideas }
        val before = fx.mod("GER", "industrial_capacity_factory")
        fx.effects.run(script("add_ideas = ${factoryIdea.id}"), Scope("GER"))
        assertEquals(before + factoryIdea.modifier!!.double("industrial_capacity_factory")!!, fx.mod("GER", "industrial_capacity_factory"), 1e-9)
        fx.effects.run(script("remove_ideas = ${factoryIdea.id}"), Scope("GER"))
        assertEquals(before, fx.mod("GER", "industrial_capacity_factory"), 1e-9)
        fx.effects.run(script("add_ideas = civilian_economy"), Scope("GER"))
        assertTrue("civilian_economy" in fx.state("GER").ideas)
        assertEquals(0.35, e.eco.eco("GER")!!.consumerShare, 1e-9)
        fx.effects.run(script("add_ideas = war_economy"), Scope("GER"))
        assertTrue("civilian_economy" !in fx.state("GER").ideas && "war_economy" in fx.state("GER").ideas)
        assertTrue(e.eco.eco("GER")!!.consumerShare < 0.35)
    }

    @Test
    fun factoryOutputModifierSpeedsUpProduction() {
        val e = need()
        val eco = e.eco.eco("GER")!!
        val line = eco.lines.first()
        e.eco.modifiers = { emptyMap() }
        e.eco.dailyTick(io.cwmobile.data.GameDate(1936, 1, 2, 12))
        val base = line.perDay
        e.eco.modifiers = { mapOf("industrial_capacity_factory" to 0.5) }
        e.eco.dailyTick(io.cwmobile.data.GameDate(1936, 1, 3, 12))
        assertTrue(line.perDay > base * 1.45 && line.perDay < base * 1.6, "per day ${line.perDay} vs $base")
        e.eco.modifiers = { emptyMap() }
    }

    @Test
    fun constructionEffectsAndExtraSlots() {
        val e = need(); val fx = world(e)
        val state = fx.host!!.ownedStates("GER").first { e.eco.freeSlots(e.eco.eco("GER")!!, it) >= 2 }
        val lvl0 = e.eco.level(state, "industrial_complex")
        fx.effects.run(script("$state = { add_building_construction = { type = industrial_complex level = 1 instant_build = yes } }"), Scope("GER"))
        assertEquals(lvl0 + 1, e.eco.level(state, "industrial_complex"))
        val slots0 = e.eco.slotsOf(state)
        fx.effects.run(script("$state = { add_extra_state_shared_building_slots = 2 }"), Scope("GER"))
        assertEquals(slots0 + 2, e.eco.slotsOf(state))
        val q0 = e.eco.eco("GER")!!.builds.size
        fx.effects.run(script("$state = { add_building_construction = { type = arms_factory level = 1 } }"), Scope("GER"))
        assertEquals(q0 + 1, e.eco.eco("GER")!!.builds.size)
        val slots = e.eco.eco("GER")!!.slots.size; val mp = e.eco.eco("GER")!!.manpower
        fx.effects.run(script("add_research_slot = 1 add_manpower = 1000 add_tech_bonus = { name = x bonus = 0.5 uses = 1 category = infantry_weapons }"), Scope("GER"))
        assertEquals(slots + 1, e.eco.eco("GER")!!.slots.size); assertEquals(mp + 1000, e.eco.eco("GER")!!.manpower, 1e-6)
        assertEquals(1, fx.state("GER").techBonuses.size)
    }

    @Test
    fun warAndAnnexEffectsHookIntoTheWarSimulation() {
        val e = need(); val fx = world(e)
        fx.effects.run(script("declare_war_on = { target = POL type = annex_everything }"), Scope("GER"))
        assertTrue(e.sim.wars.atWar("GER", "POL"))
        assertEquals(io.cwmobile.game.Tri.TRUE, fx.conditions.eval(script("has_war_with = POL has_war = yes"), Scope("GER")))
        fx.effects.run(script("create_wargoal = { type = annex_everything target = FRA }"), Scope("GER"))
        assertEquals(io.cwmobile.game.Tri.TRUE, fx.conditions.eval(script("has_wargoal_against = FRA"), Scope("GER")))
        val czStates = fx.host!!.ownedStates("CZE")
        assertTrue(czStates.isNotEmpty())
        fx.effects.run(script("annex_country = { target = CZE transfer_troops = yes }"), Scope("GER"))
        assertTrue(fx.host!!.ownedStates("CZE").isEmpty())
        assertTrue(czStates.all { fx.host!!.stateOwner(it) == "GER" })
        assertEquals(io.cwmobile.game.Tri.FALSE, fx.conditions.eval(script("exists = CZE"), Scope("GER")))
        fx.effects.run(script("puppet = POL"), Scope("GER"))
        assertEquals(io.cwmobile.game.Tri.TRUE, fx.conditions.eval(script("is_subject_of = GER"), Scope("POL")))
        assertEquals(io.cwmobile.game.Tri.TRUE, fx.conditions.eval(script("is_puppet = yes"), Scope("POL")))
    }

    @Test
    fun completingTheEconomicGrowthFocusRunsItsReward() {
        val e = need(); val fx = world(e)
        val layout = assertNotNull(fx.layoutFor("GER"))
        val node = assertNotNull(layout["GER_prioritize_economic_growth"])
        val stab0 = fx.stability("GER")
        val civ0 = e.eco.eco("GER")!!.civ
        fx.completeFocus("GER", node.id)
        assertTrue(node.id in fx.completed)
        assertTrue("civilian_economy" in fx.state("GER").ideas, "idea from add_ideas")
        assertEquals(stab0 - 0.1, fx.stability("GER"), 1e-6)
        e.eco.dailyTick(io.cwmobile.data.GameDate(1936, 1, 2, 12))
        assertTrue(e.eco.eco("GER")!!.civ >= civ0, "civilian factories ${e.eco.eco("GER")!!.civ} vs $civ0")
        assertTrue(fx.executed >= 3)
    }

    @Test
    fun availableTriggerGatesFocuses() {
        val e = need(); val fx = world(e)
        val layout = fx.layoutFor("GER")!!
        val a = layout["GER_prioritize_economic_growth"]!!
        assertEquals(io.cwmobile.game.FocusStatus.AVAILABLE, fx.focusStatus("GER", layout, a, fx.completed, null))
        fx.effects.run(script("add_dynamic_modifier = { modifier = GER_economy_of_conquest_modifier }"), Scope("GER"))
        assertEquals(io.cwmobile.game.FocusStatus.LOCKED, fx.focusStatus("GER", layout, a, fx.completed, null))
        fx.effects.run(script("remove_dynamic_modifier = { modifier = GER_economy_of_conquest_modifier }"), Scope("GER"))
        assertEquals(io.cwmobile.game.FocusStatus.AVAILABLE, fx.focusStatus("GER", layout, a, fx.completed, null))
    }

    @Test
    fun aFiredEventShowsAWindowAndItsOptionRunsEffects() {
        val e = need(); val fx = world(e, "DEN")
        val ev = e.data.events.values.first { it.id == "denmark_political_events.4" }
        val idx = ev.options.indexOfFirst { it.raw?.has("add_political_power") == true }
        assertTrue(idx >= 0)
        val pp0 = fx.state("DEN").pp
        assertTrue(fx.fireEvent(ev.id, "DEN", null))
        assertEquals(1, fx.popups.size)
        val live = fx.popups.removeFirst()
        fx.chooseOption(live, idx)
        val expected = ev.options[idx].raw!!.double("add_political_power") ?: 0.0
        assertTrue(expected != 0.0)
        assertEquals(pp0 + expected, fx.state("DEN").pp, 1e-6)
    }

    @Test
    fun fireOnlyOnceAndScheduledEvents() {
        val e = need(); val fx = world(e)
        val once = e.data.events.values.first { it.fireOnlyOnce && !it.hidden && it.type == "country_event" && it.raw?.block("trigger") == null && it.options.isNotEmpty() }
        assertTrue(fx.fireEvent(once.id, "GER", null))
        assertTrue(!fx.fireEvent(once.id, "GER", null), "fire_only_once")
        val other = e.data.events.values.first { !it.fireOnlyOnce && !it.hidden && it.type == "country_event" && it.raw?.block("trigger") == null && it.options.isNotEmpty() && it.id != once.id }
        fx.effects.run(script("country_event = { id = ${other.id} days = 3 }"), Scope("GER"))
        assertEquals(1, fx.scheduled.size)
        val n0 = fx.popups.size
        fx.daily(LocalDate.of(1936, 1, 2)); fx.daily(LocalDate.of(1936, 1, 3))
        assertEquals(n0, fx.popups.size)
        fx.daily(LocalDate.of(1936, 1, 4)); fx.daily(LocalDate.of(1936, 1, 5))
        assertEquals(n0 + 1, fx.popups.size)
    }

    @Test
    fun aDecisionCostsPoliticalPowerAndRunsItsEffect() {
        val e = need(); val fx = world(e)
        val d = fx.decisionById["GER_send_wehrbauern_to_the_rks"]!!
        assertEquals(FxWorld.Avail.NO_TRIGGER, fx.decisionAvailability(d))
        val d2 = fx.decisionById["improved_worker_conditions"]!!
        assertTrue(fx.decisionVisible(d2))
        assertEquals(FxWorld.Avail.NO_PP, fx.decisionAvailability(d2))
        assertNotNull(fx.takeDecision(d2))
        fx.addPp("GER", 500.0)
        val pp = fx.state("GER").pp
        assertNull(fx.takeDecision(d2))
        assertEquals(pp - d2.cost, fx.state("GER").pp, 1e-9)
        assertEquals(FxWorld.Avail.ACTIVE, fx.decisionAvailability(d2))
        assertNotNull(fx.takeDecision(d2), "cannot be taken twice")
        assertTrue(d2.id in fx.active)
        for (i in 1..181) fx.daily(LocalDate.of(1936, 1, 1).plusDays(i.toLong()))
        assertTrue(d2.id !in fx.active, "timer ended")
        assertTrue(fx.executed > 0)
    }

    @Test
    fun aiCountryCompletesFocusesInItsTree() {
        val e = need(); val fx = world(e)
        val cs = fx.state("SWE")
        for (i in 1..400) fx.daily(LocalDate.of(1936, 1, 1).plusDays(i.toLong()))
        println("AI SWE completed=${cs.completed.size} current=${cs.focus}")
        assertTrue(cs.completed.isNotEmpty() || cs.focus != null, "AI picked a focus")
    }

    @Test
    fun dailyCostWithEveryCountry() {
        val e = need(); val fx = world(e)
        fx.preload(e.model.stateOwner.values.filterNotNull().toSet())
        while (!fx.script.startupDone) fx.pumpStartup(5_000_000L)  // the game screen does this slice by slice
        fx.prof.clear()
        fx.daily(LocalDate.of(1936, 1, 1).plusDays(1L))
        println("FXCOST first day parts (us): " + fx.prof.entries.sortedByDescending { it.value }.take(8).joinToString { "${it.key}=${it.value / 1000}" })
        fx.prof.clear()
        var worst = 0L; var total = 0L; var worstDay = 0
        for (i in 1..300) { val t0 = System.nanoTime(); fx.daily(LocalDate.of(1936, 1, 1).plusDays(i.toLong())); val dt = System.nanoTime() - t0; total += dt; if (dt > worst) { worst = dt; worstDay = i } }
        println("FXCOST worstDay=$worstDay bypassed=${fx.bypassed} countries=${fx.allStates().size} avg=${total / 300 / 1000} us worst=${worst / 1000} us completed=${fx.allStates().sumOf { it.completed.size }}")
        println("FXCOST parts (us per day): " + fx.prof.entries.sortedByDescending { it.value }.take(14).joinToString { "${it.key}=${it.value / 300 / 1000}" })
        println("FXCOST top unsupported triggers: " + fx.unsupportedTriggers.entries.sortedByDescending { it.value }.take(12).joinToString { "${it.key}:${it.value}" })
        println("FXCOST top unsupported effects: " + fx.unsupportedEffects.entries.sortedByDescending { it.value }.take(12).joinToString { "${it.key}:${it.value}" })
    }

    @Test
    fun bypassProbe() {
        val e = need(); val fx = world(e)
        val layout = fx.layoutFor("SWE")!!
        val hits = layout.nodes.filter { n -> n.focus.raw.block("bypass")?.let { fx.conditions.eval(it, Scope("SWE")) == io.cwmobile.game.Tri.TRUE } == true }
        println("BYPASS SWE true: " + hits.take(8).joinToString { it.id + " " + it.focus.raw.block("bypass").toString() + it.focus.raw.block("bypass")!!.entries.joinToString { x -> x.toString().take(60) } })
    }

    @Test
    fun saveRoundTripKeepsTheScriptedState() {
        val e = need(); val fx = world(e)
        fx.effects.run(script("set_country_flag = f1 add_ideas = civilian_economy add_stability = 0.05 set_global_flag = gg add_dynamic_modifier = { modifier = GER_economy_of_conquest_modifier days = 30 } add_tech_bonus = { bonus = 0.25 uses = 2 category = industry }"), Scope("GER"))
        fx.completeFocus("GER", "GER_prioritize_economic_growth")
        fx.state("SWE").focus = "x"; fx.state("SWE").focusDays = 4
        val s = SaveData("GER", null, 1936, 1, 1, fx.politicalPower, fx.completed.toList(), null, 0, 3, fx = fx.toSave())
        val back = SaveData.fromJson(s.toJson())!!
        val fx2 = world(e)
        fx2.restore(back.fx)
        assertTrue(fx2.hasFlag("GER", "f1")); assertTrue("gg" in fx2.globalFlags)
        assertEquals(fx.state("GER").ideas, fx2.state("GER").ideas)
        assertEquals(fx.stability("GER"), fx2.stability("GER"), 1e-9)
        assertEquals(fx.completed, fx2.completed)
        assertEquals("x", fx2.state("SWE").focus)
        assertEquals(fx.state("GER").dynMods.keys, fx2.state("GER").dynMods.keys)
        assertEquals(1, fx2.state("GER").techBonuses.size)
        assertEquals(0.25, fx2.state("GER").techBonuses[0].bonus, 1e-9)
        val old = SaveData.fromJson("""{"version":1,"tag":"GER","year":1936,"month":3,"day":9,"politicalPower":12.5,"completed":["a"]}""")!!
        assertNull(old.fx)
    }

    @Test
    fun aiWorldDriftProbe() {
        val e = need(); val fx = world(e)
        fx.preload(e.model.stateOwner.values.filterNotNull().toSet())
        val log = ArrayList<String>()
        fx.logger = { log.add(it) }
        for (i in 1..730) fx.daily(LocalDate.of(1936, 1, 1).plusDays(i.toLong()))
        val wars = log.filter { it.contains("declares war") }
        println("DRIFT wars=${wars.size} ok=${wars.count { it.contains("war started") }} " + wars.take(15).joinToString(" | "))
        println("DRIFT live=${fx.host!!.liveCountries().size}")
    }

    @Test
    fun oddDatesInTriggersDoNotThrow() {
        val e = need(); val fx = world(e)
        assertEquals(io.cwmobile.game.Tri.FALSE, fx.conditions.eval(script("date > 1990.2.31"), Scope("GER")))
        assertEquals(io.cwmobile.game.Tri.TRUE, fx.conditions.eval(script("date < 1990.13.40"), Scope("GER")))
    }

    @Test
    fun restoreThenPreloadBringsBackEveryCountry() {
        val e = need(); val fx = world(e)
        val tags = e.model.stateOwner.values.filterNotNull().toSet()
        fx.preload(tags)
        val n = fx.allStates().size
        fx.restore(fx.toSave())
        assertTrue(fx.allStates().size < n, "restore leaves only the saved countries")
        fx.preload(tags)
        assertEquals(n, fx.allStates().size)
    }
}
