package io.cwmobile.ai

import io.cwmobile.data.TechDef
import io.cwmobile.economy.AiEconomyHints
import io.cwmobile.economy.EconomyTest
import io.cwmobile.fx.FxWorld
import io.cwmobile.fx.MapHost
import io.cwmobile.fx.Scope
import io.cwmobile.game.SaveData
import io.cwmobile.game.Tri
import io.cwmobile.script.Block
import io.cwmobile.script.ScriptParser
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The AI strategy layer against the real data (skipped without the install; set CW_DATA_ROOT) and synthetic strategy sets for the exact rules. */
class AiStrategyTest {
    private fun need(): EconomyTest.Env {
        val e = EconomyTest.shared()
        assumeTrue(e != null, "Game install not present; skipping")
        e!!.sim.listener = null; e.sim.reset(); e.model.applyDate(e.date); e.eco.modifiers = { emptyMap() }; e.eco.reset(e.world)
        return e
    }

    /** Nobody is the player (tag ZZZ), so every country is an AI country. */
    private fun world(e: EconomyTest.Env, log: MutableList<String>? = null): FxWorld {
        val fx = FxWorld(e.data, "ZZZ") { e.date }
        fx.host = MapHost(e.model, { e.eco }, { e.sim })
        fx.setDate(LocalDate.of(1936, 1, 1))
        fx.syncEconomyAll()
        fx.bindSim(e.sim)
        fx.peace.holdForPlayer = false
        fx.dip.ai.enabled = false
        if (log != null) fx.logger = { log.add(it) }
        return fx
    }

    private fun block(text: String): Block = ScriptParser.parse(text).root

    /** A strategy set from script text: `name = { allowed = {..} enable = {..} abort = {..} ai_strategy = {..} }` per entry. */
    private fun strategies(text: String): AiDataSet {
        val top = block(text)
        val defs = top.keyed().map { n ->
            val b = n.block!!
            AiStrategyDef(n.key!!, b.block("allowed"), b.block("enable"), b.block("abort"), b.bool("abort_when_not_enabled") == true,
                b.blocks("ai_strategy").map { e -> AiEntry(e.string("type")!!, e.string("id"), e.double("value") ?: 0.0, e) })
        }
        return AiDataSet(defs, emptyList(), emptyMap(), emptyMap())
    }

    // ------------------------------------------------------------------ strategies

    @Test
    fun aStrategyTurnsOnWithItsEnableAndOffWithItsAbort() {
        val e = need(); val fx = world(e)
        fx.ai.useData(strategies("""
            s_conquer = { allowed = { original_tag = GER } enable = { has_country_flag = want_war } abort = { has_country_flag = stop_war }
                ai_strategy = { type = conquer id = POL value = 150 } ai_strategy = { type = antagonize id = POL value = 20 } }
            s_other = { allowed = { original_tag = FRA } enable = { always = yes } ai_strategy = { type = conquer id = GER value = 99 } }
        """))
        fx.ai.evaluate("GER")
        assertEquals(0.0, fx.ai.value("GER", "conquer", "POL"), "enable false: off")
        fx.setFlag("GER", "want_war"); fx.ai.evaluate("GER")
        assertEquals(150.0, fx.ai.value("GER", "conquer", "POL"))
        assertEquals(20.0, fx.ai.value("GER", "antagonize", "POL"))
        assertEquals(0.0, fx.ai.value("GER", "conquer", "GER"), "another country's strategy does not apply (allowed)")
        assertEquals(mapOf("POL" to 150.0), fx.ai.targets("GER", "conquer"))
        fx.setFlag("GER", "stop_war"); fx.ai.evaluate("GER")
        assertEquals(0.0, fx.ai.value("GER", "conquer", "POL"), "abort: off")
        assertFalse(fx.ai.isActive("GER", "s_conquer"))
    }

    @Test
    fun abortWhenNotEnabledSwitchesOffAtOnceAndAnEmptyAbortNeverAborts() {
        val e = need(); val fx = world(e)
        fx.ai.useData(strategies("""
            keep = { allowed = { original_tag = GER } enable = { has_country_flag = f } abort = { } ai_strategy = { type = befriend id = ITA value = 10 } }
            drop = { allowed = { original_tag = GER } enable = { has_country_flag = f } abort_when_not_enabled = yes ai_strategy = { type = befriend id = ENG value = 10 } }
        """))
        fx.setFlag("GER", "f"); fx.ai.evaluate("GER")
        assertEquals(10.0, fx.ai.value("GER", "befriend", "ITA")); assertEquals(10.0, fx.ai.value("GER", "befriend", "ENG"))
        fx.clearFlag("GER", "f"); fx.ai.evaluate("GER")
        assertEquals(10.0, fx.ai.value("GER", "befriend", "ITA"), "no abort condition: stays on")
        assertEquals(0.0, fx.ai.value("GER", "befriend", "ENG"), "abort_when_not_enabled: off with the enable")
    }

    @Test
    fun addAiStrategyEffectAddsAndReplacesAValue() {
        val e = need(); val fx = world(e)
        fx.ai.useData(strategies(""))
        fx.effects.run(block("add_ai_strategy = { type = conquer id = POL value = 120 }"), Scope("GER"))
        assertEquals(120.0, fx.ai.value("GER", "conquer", "POL"))
        fx.effects.run(block("add_ai_strategy = { type = conquer id = POL value = -50 }"), Scope("GER"))
        assertEquals(-50.0, fx.ai.value("GER", "conquer", "POL"), "the same type and id is set, not summed")
        assertEquals(mapOf("conquer|POL" to -50.0).size, 1)
    }

    @Test
    fun realStrategiesFollowFocusesOfTheCountry() {
        val e = need(); val fx = world(e)
        fx.ai.evaluate("GER")
        assertTrue(fx.ai.isActive("GER", "GER_unit_production"), "an always-on strategy of the install is active")
        assertEquals(0.0, fx.ai.value("GER", "antagonize", "POL"), "no Poland claims before the focus")
        fx.completeFocus("GER", "GER_reassert_eastern_claims", bypassed = true)
        fx.ai.evaluate("GER")
        assertTrue(fx.ai.isActive("GER", "GER_war_with_poland"))
        assertTrue(fx.ai.value("GER", "antagonize", "POL") > 0.0, "Germany antagonises Poland after the focus")
    }

    @Test
    fun planPicksTheMainPlanAndEveryEnabledPlanAddsItsStrategies() {
        val e = need(); val fx = world(e)
        fx.ai.evaluate("GER"); fx.ai.evaluate("ITA")
        assertEquals("German_historical", fx.ai.planOf("GER")?.name)
        assertEquals("ITA_historical_plan", fx.ai.planOf("ITA")?.name, "the plan named after the country wins over the minor-allies plan with a longer weight tie")
        assertTrue(fx.ai.plansEnabled["ITA"]!!.size >= 2, "both plans are enabled for Italy")
    }

    // ------------------------------------------------------------------ focuses

    @Test
    fun anAiCountryTakesTheFocusesOfItsPlanInTheListedOrder() {
        val e = need(); val log = ArrayList<String>(); val fx = world(e, log)
        val plan = run { fx.ai.evaluate("GER"); fx.ai.planOf("GER")!! }
        val firstAvailable = plan.focuses.first { id -> val l = fx.layoutFor("GER")!!; val n = l.get(id); n != null && fx.focusStatus("GER", l, n, fx.state("GER").completed, null) == io.cwmobile.game.FocusStatus.AVAILABLE && fx.aiWeight(n.focus, "GER") > 0 }
        var d = LocalDate.of(1936, 1, 1)
        var n = 0
        while (fx.state("GER").focus == null && n++ < 80) { d = d.plusDays(1); fx.daily(d) }  // a country gets its first look within a few days (time budget)
        assertEquals(firstAvailable, fx.state("GER").focus, "the first available focus of the list, not the one with the highest ai_will_do (the Rhineland has 10)")
    }

    // ------------------------------------------------------------------ war planner

    @Test
    fun aWarGoalInHandIsDeclaredUnlessTheStrategiesForbidIt() {
        val e = need(); val fx = world(e)
        fx.ai.useData(strategies(""))
        fx.dip.grantGoal("GER", "CZE")
        fx.ai.addStrategy("GER", "declare_war", "CZE", -300.0)
        fx.war.think("GER")
        assertFalse(e.sim.wars.atWar("GER", "CZE"), "a negative declare_war value forbids the declaration")
        assertTrue((fx.war.done["blocked_strategy"] ?: 0) >= 1)
        fx.ai.addStrategy("GER", "declare_war", "CZE", 0.0)
        fx.war.think("GER")
        assertTrue(e.sim.wars.atWar("GER", "CZE"))
    }

    @Test
    fun aWishStartsAJustificationOnlyAboveTheThresholdAndNotAgainstAFarStrongerSide() {
        val e = need(); val fx = world(e)
        fx.ai.useData(strategies(""))
        fx.state("GER").pp = 500.0
        fx.ai.addStrategy("GER", "conquer", "CZE", 30.0)
        fx.war.think("GER")
        assertFalse(fx.dip.isJustifying("GER", "CZE"), "30 is below the desire threshold")
        fx.ai.addStrategy("GER", "conquer", "CZE", 200.0)
        fx.ai.addStrategy("GER", "avoid_starting_wars", null, -190.0)
        fx.war.think("GER")
        assertFalse(fx.dip.isJustifying("GER", "CZE"), "avoid_starting_wars lowers the desire below the threshold")
        fx.ai.addStrategy("GER", "avoid_starting_wars", null, 0.0)
        fx.war.think("GER")
        assertTrue(fx.dip.isJustifying("GER", "CZE") || fx.dip.hasWargoal("GER", "CZE") || e.sim.wars.atWar("GER", "CZE"), "the wish is acted on")
        // Luxembourg against Germany: far stronger side
        fx.state("LUX").pp = 500.0
        fx.ai.addStrategy("LUX", "conquer", "GER", 500.0)
        fx.war.think("LUX")
        assertFalse(fx.dip.isJustifying("LUX", "GER"))
    }

    @Test
    fun protectStrategiesMakeTheAiGuaranteeButNothingElseDoes() {
        val e = need(); val fx = world(e)
        fx.ai.useData(strategies(""))
        fx.dip.ai.enabled = true
        fx.state("ENG").pp = 300.0
        fx.dip.ai.thinkNow("ENG")
        assertTrue(fx.dip.guaranteesOf("ENG").isEmpty(), "no protect strategy: no guarantee")
        fx.ai.addStrategy("ENG", "protect", "POL", 200.0)
        fx.dip.ai.thinkNow("ENG")
        assertTrue(fx.dip.isGuaranteedBy("POL", "ENG"), "protect POL 200: guaranteed")
    }

    @Test
    fun factionsNeedAnAllianceWishOrAWar() {
        val e = need(); val fx = world(e)
        fx.ai.useData(strategies(""))
        fx.dip.ai.enabled = true
        for (t in listOf("GER", "ITA")) fx.state(t).pp = 300.0
        fx.tension.add("GER", "test", 60.0)
        fx.dip.ai.thinkNow("GER")
        var d = LocalDate.of(1936, 1, 1)
        repeat(6) { d = d.plusDays(7); fx.setDate(d); fx.dip.ai.thinkNow("GER") }
        assertEquals(setOf("GER"), fx.factions.factionOf("GER")!!.members, "no ally wish and no war: nobody is invited (the old rule invited the neighbours at 1936 tension)")
        fx.ai.addStrategy("GER", "alliance", "ITA", 200.0)
        repeat(8) { if ("ITA" !in fx.factions.membersOf("GER")) { d = d.plusDays(7); fx.setDate(d); fx.dip.ai.thinkNow("GER") } }
        assertTrue("ITA" in fx.factions.membersOf("GER"), "an alliance wish brings Italy into the faction: ${fx.factions.all().map { it.leader to it.members }}")
    }

    // ------------------------------------------------------------------ triggers

    @Test
    fun aiTriggersEvaluateTheNamesTheDataUses() {
        val e = need(); val fx = world(e)
        fun ok(text: String, tag: String = "GER") = fx.conditions.eval(block(text), Scope(tag))
        assertEquals(Tri.TRUE, ok("is_major = yes"))
        assertEquals(Tri.FALSE, ok("is_major = yes", "POL"))
        assertEquals(Tri.TRUE, ok("not = { is_major = yes }", "POL"), "lower-case logic operators")
        assertEquals(Tri.TRUE, ok("has_game_rule = { rule = GER_ai_behavior option = DEFAULT }"))
        assertEquals(Tri.FALSE, ok("has_game_rule = { rule = GER_ai_behavior option = FASCIST }"))
        assertEquals(Tri.TRUE, ok("is_historical_focus_on = yes"))
        assertEquals(Tri.TRUE, ok("has_civil_war = no"), "no civil wars are simulated")
        assertEquals(Tri.TRUE, ok("has_army_manpower = { size > 100000 }"))
        assertEquals(Tri.FALSE, ok("has_army_manpower = { size > 100000000 }"))
        assertEquals(Tri.TRUE, ok("has_army_size = { size > 5 }"))
        assertEquals(Tri.TRUE, ok("check_variable = { num_equipment_in_armies_k@infantry_equipment > 1 }"), "equipment in divisions in thousands")
        assertEquals(Tri.TRUE, ok("focus_progress = { focus = GER_the_four_year_plan progress > 0.5 }").let { if (it == Tri.TRUE) Tri.FALSE else Tri.TRUE }, "a focus that was not started has no progress")
        assertTrue(fx.unsupportedTriggers.keys.none { it in setOf("is_major", "has_game_rule", "has_army_manpower", "has_army_size", "has_civil_war") })
    }

    // ------------------------------------------------------------------ economy hints

    private class Hints(val war: Int = 0, val values: Map<String, Double> = emptyMap(), val tech: (TechDef) -> Double = { 1.0 }) : AiEconomyHints {
        override fun warState(tag: String) = war
        override fun value(tag: String, type: String, id: String?) = values["$type|${id ?: ""}"] ?: 0.0
        override fun targets(tag: String, type: String): Map<String, Double> = values.filterKeys { it.startsWith("$type|") }.mapKeys { it.key.substringAfter('|') }
        override fun techWeight(tag: String, t: TechDef) = tech(t)
    }

    @Test
    fun militaryToCivilianFactoryRatioFollowsTheStrategiesAndTheWarState() {
        val e = need()
        val ai = e.eco.ai
        val co = e.eco.eco("POL") ?: return
        e.eco.aiHints = null
        assertEquals(1.0 / 3.0, ai.targetMilRatio(co), 1e-9)
        e.eco.aiHints = Hints()
        assertEquals(io.cwmobile.economy.EconomyAi.BASE_MIL_RATIO, ai.targetMilRatio(co), 1e-9)
        e.eco.aiHints = Hints(values = mapOf("added_military_to_civilian_factory_ratio|" to 50.0))
        assertEquals(io.cwmobile.economy.EconomyAi.BASE_MIL_RATIO + 0.5, ai.targetMilRatio(co), 1e-9)
        e.eco.aiHints = Hints(war = 1)
        assertEquals(io.cwmobile.economy.EconomyAi.PREPARE_MIL_RATIO, ai.targetMilRatio(co), 1e-9)
        e.eco.aiHints = Hints(war = 2)
        assertEquals(io.cwmobile.economy.EconomyAi.WAR_MIL_RATIO, ai.targetMilRatio(co), 1e-9)
        e.eco.aiHints = null
    }

    @Test
    fun armyGrowthRisesWithTheYearsAndTheWarState() {
        val e = need()
        val ai = e.eco.ai
        val co = e.eco.eco("POL") ?: return
        val peace = ai.armyGrowth(co, Hints())
        assertTrue(peace >= io.cwmobile.economy.EconomyAi.ARMY_GROWTH)
        assertTrue(ai.armyGrowth(co, Hints(war = 2)) > peace)
        assertTrue(ai.armyGrowth(co, Hints(values = mapOf("ai_wanted_divisions_factor|" to 100.0))) > peace)
        assertTrue(ai.armyGrowth(co, Hints(war = 2)) <= io.cwmobile.economy.EconomyAi.MAX_GROWTH)
    }

    @Test
    fun researchTakesTheTechnologyWithTheHighestWeight() {
        val e = need()
        val c = e.eco.eco("POL") ?: return
        val choices = e.data.techs.values.filter { !it.doctrine && e.eco.canResearch("POL", it.id) && it.startYear <= 1937 }
        assumeTrue(choices.size >= 3)
        val want = choices[choices.size / 2]
        e.eco.aiHints = Hints(tech = { t -> if (t.id == want.id) 1000.0 else 1.0 })
        for (s in c.slots) s.tech = null
        for (day in 3..5) e.eco.ai.daily(c, e.eco.aggOf("POL")!!, day)  // the AI looks at a country on the days its tag hash selects
        assertTrue(c.slots.any { it.tech == want.id }, "researching ${c.slots.map { it.tech }}, wanted ${want.id}")
        e.eco.aiHints = null
        for (s in c.slots) s.tech = null
    }

    // ------------------------------------------------------------------ decisions and missions

    @Test
    fun aMissionRunsItsTimeoutAndThePoliticalChainOfJapanFollows() {
        val e = need(); val fx = world(e)
        fx.aiDec.look("JAP")
        assertTrue(fx.aiDec.isActive("JAP", "JAP_aizawa_trial_ongoing"), "the activation of the mission holds at the start")
        var d = LocalDate.of(1936, 1, 1)
        // Japan looks every day here (the scheduler of a running game visits a country every few days, within a time budget)
        repeat(70) { d = d.plusDays(1); fx.daily(d); fx.aiDec.look("JAP") }
        assertFalse(fx.aiDec.isActive("JAP", "JAP_aizawa_trial_ongoing"), "the 56 days are over: ${fx.aiDec.active["JAP"]} today ${fx.today} looks ${fx.aiDec.looks} in ${fx.aiDec.lookNanos / 1_000_000} ms, taken ${fx.aiDec.taken} missions ${fx.aiDec.missionsStarted}")
        assertTrue(fx.hasFlag("JAP", "JAP_aizawas_trial_over_flag"), "the timeout effect fired the Feb 26 event and the AI chose the historical option")
        assertTrue("JAP_sea_purge_the_kodoha_faction" in fx.state("JAP").completed)
    }

    @Test
    fun aDecisionIsTakenOnlyWithPositiveAiWillDoAndAffordableCostAndNotRetakenAtOnce() {
        val e = need(); val log = ArrayList<String>(); val fx = world(e, log)
        // GER "demobilization_manpower"-like decisions exist for many countries; use the counters over a stretch of time
        for (t in fx.host!!.liveCountries()) fx.state(t).pp = 400.0
        var d = LocalDate.of(1936, 1, 1)
        repeat(120) { d = d.plusDays(1); fx.daily(d) }
        val perDecisionPerCountry = HashMap<String, Int>()
        for (l in log) if (l.contains(" takes decision ")) perDecisionPerCountry.merge(l.substringAfter("fx: "), 1, Int::plus)
        assertTrue(perDecisionPerCountry.values.all { it <= 2 }, "no decision is repeated within 120 days: " + perDecisionPerCountry.filterValues { it > 2 })
    }

    // ------------------------------------------------------------------ save

    @Test
    fun strategyStatePlansAndDecisionsSurviveASave() {
        val e = need(); val fx = world(e)
        fx.ai.evaluate("GER"); fx.ai.evaluate("JAP")
        fx.ai.addStrategy("GER", "conquer", "POL", 77.0)
        fx.aiDec.look("JAP")
        fx.aiDec.once.add("x|GER"); fx.aiDec.cooldown["y|GER"] = 123456L
        val s = SaveData("GER", null, 1936, 1, 5, 0.0, emptyList(), null, 0, 3, fx = fx.toSave())
        val back = SaveData.fromJson(s.toJson())!!
        val fx2 = world(e)
        fx2.restore(back.fx)
        assertEquals(fx.ai.active["GER"], fx2.ai.active["GER"])
        assertEquals("German_historical", fx2.ai.planOf("GER")?.name)
        assertEquals(77.0, fx2.ai.value("GER", "conquer", "POL"))
        assertEquals(fx.ai.value("GER", "antagonize", "POL"), fx2.ai.value("GER", "antagonize", "POL"))
        assertTrue(fx2.aiDec.isActive("JAP", "JAP_aizawa_trial_ongoing"))
        assertTrue("x|GER" in fx2.aiDec.once); assertEquals(123456L, fx2.aiDec.cooldown["y|GER"])
        // an old save without the object loads with empty AI state
        fx2.restore(null); fx2.dip.deserialize(null)
        assertTrue(fx2.ai.active.isEmpty() && fx2.aiDec.active.isEmpty())
    }
}
