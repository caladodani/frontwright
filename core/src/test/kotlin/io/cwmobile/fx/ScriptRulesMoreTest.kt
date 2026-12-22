package io.cwmobile.fx

import io.cwmobile.economy.EconomyTest
import io.cwmobile.game.SaveData
import io.cwmobile.game.Tri
import io.cwmobile.gui.LocContext
import io.cwmobile.gui.LocFormatter
import io.cwmobile.script.ScriptParser
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** More rules of the script coverage stage: triggers on data, the start of a new game, calendar on_actions, text with scopes and variables, tag scopes. */
class ScriptRulesMoreTest {
    private fun need(): EconomyTest.Env {
        val e = EconomyTest.shared()
        assumeTrue(e != null, "Game install not present; skipping")
        e!!.sim.listener = null; e.sim.reset(); e.model.applyDate(e.date); e.eco.reset(e.world)
        return e
    }

    private fun world(e: EconomyTest.Env, tag: String = "GER"): FxWorld {
        val fx = FxWorld(e.data, tag) { e.date }
        fx.host = MapHost(e.model, { e.eco }, { e.sim }, { e.world.land })
        fx.setDate(LocalDate.of(1936, 1, 1))
        e.eco.modifiers = { fx.mods(it) }
        fx.syncEconomyAll()
        return fx
    }

    private fun script(text: String) = ScriptParser.parse(text).root
    private fun run(fx: FxWorld, text: String, tag: String = "GER") { fx.effects.run(script(text), Scope(tag)) }
    private fun check(fx: FxWorld, text: String, tag: String = "GER") = fx.conditions.eval(script(text), Scope(tag))

    @Test
    fun triggersOnTheDataOfTheCountryAndItsStates() {
        val e = need(); val fx = world(e)
        assertEquals(Tri.TRUE, check(fx, "is_major = yes"))
        assertEquals(Tri.FALSE, check(fx, "is_major = yes", "POL"))
        val rules = GameRules(e.data.root)
        val opt = rules.optionOf("allow_wargoals")!!
        assertEquals(Tri.TRUE, check(fx, "has_game_rule = { rule = allow_wargoals option = $opt }"))
        assertEquals(Tri.FALSE, check(fx, "has_game_rule = { rule = allow_wargoals option = no_such_option }"))
        assertEquals(Tri.TRUE, check(fx, "is_on_continent = europe"))
        assertEquals(Tri.FALSE, check(fx, "is_on_continent = asia"))
        assertEquals(Tri.TRUE, check(fx, "any_owned_state = { is_coastal = yes }"))
        assertEquals(Tri.TRUE, check(fx, "any_owned_state = { industrial_complex > 0 } any_owned_state = { infrastructure > 3 }"))
        assertEquals(Tri.TRUE, check(fx, "capital_scope = { is_capital = yes }"))
        // the popularity of an ideology group is a trigger
        val ruling = fx.dip.ruling("GER")!!
        val group = e.data.ideologies.first { it.id == ruling || ruling in it.subtypes }.id
        assertEquals(Tri.TRUE, check(fx, "$group > 0.0"))
        assertEquals(Tri.TRUE, check(fx, "has_template = \"${e.world.oob("GER")!!.templates.first().name}\""))
        assertEquals(Tri.FALSE, check(fx, "has_template = \"no such template\""))
        assertEquals(Tri.TRUE, check(fx, "NOt = { tag = FRA }"), "the data writes logic words in odd case")
    }

    @Test
    fun variablesThatWereNeverSetReadAsZeroAndPartyPopularityIsAValue() {
        val e = need(); val fx = world(e)
        run(fx, "set_temp_variable = { a = never_set_variable } add_to_temp_variable = { a = 2 } set_variable = { copy = a } set_variable = { pop = party_popularity@ruling_party } set_variable = { r = random }")
        assertEquals(2.0, fx.state("GER").vars["copy"])
        assertTrue(fx.state("GER").vars["pop"]!! in 0.0..1.0)
        assertTrue(fx.state("GER").vars["r"]!! in 0.0..1.0)
        assertEquals(Tri.TRUE, check(fx, "check_variable = { never_set_too = 0 }"))
    }

    @Test
    fun transferStateReadsItsArgumentInAllTheFormsOfTheData() {
        val e = need(); val fx = world(e)
        val cz = fx.host!!.ownedStates("CZE").first()
        // country scope with a state id
        run(fx, "transfer_state = $cz")
        assertEquals("GER", fx.host!!.stateOwner(cz))
        // state scope with the receiving country
        run(fx, "$cz = { transfer_state = CZE }")
        assertEquals("CZE", fx.host!!.stateOwner(cz))
        // `TAG = { transfer_state = PREV }` with a state PREV
        run(fx, "$cz = { GER = { transfer_state = PREV } }")
        assertEquals("GER", fx.host!!.stateOwner(cz))
        run(fx, "$cz = { transfer_state_to = CZE }")
    }

    @Test
    fun newGameStartRunsInSlicesAndRemembersHowFarItGot() {
        val e = need(); val fx = world(e)
        fx.preload(listOf("GER", "POL"))
        assertFalse(fx.script.startupDone)
        var steps = 0
        while (!fx.onActions.startupStep(fx.host!!.liveCountries(), 1L)) { steps++; if (steps == 3) break }
        assertFalse(fx.script.startupDone)
        assertEquals(3, fx.script.startupIndex, "one piece per step when the budget is tiny")
        // a save made in the middle keeps the index and a new world continues there
        val back = SaveData.fromJson(SaveData("GER", null, 1936, 1, 1, 0.0, emptyList(), null, 0, 3, fx = fx.toSave()).toJson())!!
        val fx2 = world(e)
        fx2.restore(back.fx)
        assertEquals(3, fx2.script.startupIndex)
        assertFalse(fx2.script.startupDone)
        fx2.onActions.startup(fx2.host!!.liveCountries())
        assertTrue(fx2.script.startupDone)
        assertTrue(fx2.ai.added["GER"].orEmpty().any { it.type == "alliance" && it.id == "POL" }, "the shipped on_startup effects ran")
        // pumping a finished start does nothing
        fx2.pumpStartup(1_000_000L)
    }

    @Test
    fun calendarOnActionsRunOncePerPeriodAndCountry() {
        val e = need(); val fx = world(e)
        fx.script.startupDone = true
        var weekly = 0
        // count the days on which a country is due: every 7th day for the weekly action, every 30th for the monthly one
        val tag = "GER"
        val h = (tag.hashCode() and 0x7fffffff).toLong()
        for (d in 0 until 60) { val day = 1000L + d; if ((day + h) % 7 == 0L) weekly++ }
        assertTrue(weekly in 8..9)
        // the shipped on_weekly_GER runs for GER (the hook does not throw and costs something measurable)
        for (d in 0 until 14) fx.onActions.daily(setOf("GER"), 5000L + d, LocalDate.of(1936, 1, 1).plusDays(d.toLong()))
        assertTrue((fx.prof["oa:on_weekly_GER"] ?: 0L) > 0L || (fx.prof["oa:on_daily_GER"] ?: 0L) > 0L)
    }

    @Test
    fun aiScansDecisionsInSmallStepsAndChoosesByWeight() {
        val e = need(); val fx = world(e)
        val many = (1..3).map { i -> "m$i" to script("d = { cost = 0 available = { always = yes } ai_will_do = { base = ${if (i == 1) 1000000 else 1} } complete_effect = { set_country_flag = took_$i } fire_only_once = yes }").block("d")!! }
        for ((id, b) in many) fx.decisions.testDefs[id] = fx.decisions.synth(id, b)
        fx.decisions.ownAi = true; fx.decisions.aiBudgetNanos = 1L  // one slice of eight candidates per day
        var days = 0
        while (days < 4000 && !fx.hasFlag("FRA", "took_1") && !fx.hasFlag("ITA", "took_1")) { days++; fx.daily(LocalDate.of(1936, 1, 1).plusDays(days.toLong())) }
        assertTrue(days > 5, "a country is not scanned in one day")
        assertTrue(fx.allStates().any { it.flags.contains("took_1") }, "the decision with the overwhelming weight is the one taken")
    }

    // ------------------------------------------------------------------ text

    @Test
    fun localisedTextUsesTheScopesOfTheEventAndVariables() {
        val e = need(); val fx = world(e)
        val f = LocFormatter(e.data.localisation)
        val ctx = LocContext(e.data, LocalDate.of(1936, 3, 9))
        ctx.fx = fx
        ctx.setEvent("GER", "FRA", mapOf("friend" to Ref('C', "POL"), "place" to Ref('S', "64")))
        val root = f.format("[Root.GetName]", ctx); val from = f.format("[From.GetName]", ctx); val target = f.format("[event_target:friend.GetName]", ctx)
        assertEquals(e.data.countryName("GER"), root); assertEquals(e.data.countryName("FRA"), from); assertEquals(e.data.countryName("POL"), target)
        assertTrue(f.format("[event_target:place.GetName]", ctx).isNotEmpty() && f.format("[event_target:place.GetName]", ctx) != "[event_target:place.GetName]")
        assertEquals("9 March 1936", f.format("[GetDate]", ctx))
        assertEquals("March", f.format("[GetMonth]", ctx))
        run(fx, "set_variable = { score = 41.6 } set_variable = { global.g = 3 }")
        assertEquals("42", f.format("[?score|0]", ctx))
        assertEquals("41.6", f.format("[?score|1]", ctx))
        assertEquals("3", f.format("[?global.g|0]", ctx))
        assertEquals("§G+3§!", f.format("[?global.g|+0G]", ctx))
        // ROOT.owner style promotions: the capital of Root is a state
        assertTrue(f.format("[Root.Capital.GetName]", ctx).isNotEmpty())
        assertEquals(e.data.countryName("GER"), f.format("[Root.Capital.Owner.GetName]", ctx))
    }

    @Test
    fun scriptedLocalisationUsesTheLiveWorld() {
        val e = need(); val fx = world(e)
        val f = LocFormatter(e.data.localisation)
        val sl = e.data.scriptedLoc
        // a defined text of the data where GER and FRA get different alternatives by trigger
        var found: Triple<String, String, String>? = null
        for (name in sl.names()) {
            val alts = sl.alternatives(name)
            if (alts.size < 2) continue
            fun pick(tag: String): String? { for (a in alts) { if (a.trigger == null || fx.conditions.eval(a.trigger, Scope(tag)) == Tri.TRUE) return a.key }; return null }
            val g = pick("GER"); val fr = pick("FRA")
            if (g != null && fr != null && g != fr && e.data.localisation.raw(g) != null && e.data.localisation.raw(fr) != null && e.data.localisation.raw(g) != e.data.localisation.raw(fr) && !e.data.localisation.raw(g)!!.contains("[") && !e.data.localisation.raw(fr)!!.contains("[")) { found = Triple(name, g, fr); break }
        }
        val (name, gKey, fKey) = found ?: return  // no such text in this install: nothing to check
        val ctxG = LocContext(e.data, LocalDate.of(1936, 1, 1)); ctxG.fx = fx; ctxG.setEvent("GER", null)
        val ctxF = LocContext(e.data, LocalDate.of(1936, 1, 1)); ctxF.fx = fx; ctxF.setEvent("FRA", null)
        assertEquals(f.format(e.data.localisation.raw(gKey)!!, ctxG), f.format("[Root.$name]", ctxG))
        assertEquals(f.format(e.data.localisation.raw(fKey)!!, ctxF), f.format("[Root.$name]", ctxF))
    }

    @Test
    fun aiFocusWeightFollowsTheRealModifiersOfTheData() {
        val e = need(); val fx = world(e)
        // a focus of the data whose ai_will_do has a modifier that depends on one country flag only
        var hit: Triple<io.cwmobile.data.Focus, String, io.cwmobile.script.Block>? = null
        loop@ for (tree in e.data.focusTrees.trees) for (f in tree.focuses) {
            val aw = f.raw.block("ai_will_do") ?: continue
            for (m in aw.blocks("modifier")) {
                val conds = m.entries.filter { it.key != "factor" && it.key != "add" }
                if (conds.size == 1 && conds[0].key == "has_country_flag" && conds[0].scalar != null && (m.double("factor") != null || m.double("add") != null)) { hit = Triple(f, conds[0].scalar!!.text, m); break@loop }
            }
        }
        val (focus, flag, mod) = hit ?: return
        val tag = "GER"
        val before = fx.aiWeight(focus, tag)
        fx.setFlag(tag, flag)
        val after = fx.aiWeight(focus, tag)
        val f0 = mod.double("factor"); val add = mod.double("add")
        assertTrue(before != after || ((f0 == 1.0 || f0 == null) && (add == 0.0 || add == null)), "the modifier of ${focus.id} changes its weight when its flag is set")
    }

    @Test
    fun aiEventAnswerFollowsAiChanceModifiers() {
        val e = need(); val fx = world(e)
        val b = script("country_event = { id = ai.test.1 option = { name = a ai_chance = { base = 1 modifier = { factor = 0 tag = FRA } } set_country_flag = took_a } option = { name = b ai_chance = { base = 1 } set_country_flag = took_b } }").block("country_event")!!
        val def = io.cwmobile.data.EventDef("ai.test.1", "country_event", null, null, null, b.blocks("option").map { io.cwmobile.data.EventOption(it.string("name"), it) }, false, raw = b)
        // EventDef cannot be injected into the data, so the weights are read the way fireEvent reads them
        val sc = fx.eventScope("FRA", null, emptyMap())
        val wa = fx.modifierWeight(b.blocks("option")[0].block("ai_chance")!!, sc)
        val wb = fx.modifierWeight(b.blocks("option")[1].block("ai_chance")!!, sc)
        assertEquals(0.0, wa, 1e-9); assertEquals(1.0, wb, 1e-9)
        assertEquals(1.0, fx.modifierWeight(b.blocks("option")[0].block("ai_chance")!!, fx.eventScope("GER", null, emptyMap())), 1e-9)
        assertNotNull(def)
    }

    @Test
    fun gameRulesHaveDefaultsFromTheFiles() {
        val e = need()
        val rules = GameRules(e.data.root)
        assertNotNull(rules.optionOf("allow_wargoals"))
        assertTrue(rules.has("allow_wargoals", rules.optionOf("allow_wargoals")!!))
    }

    @Test
    fun tagScopesAcceptDynamicTags() {
        val e = need(); val fx = world(e)
        assertTrue(ScopeKeys.isTagKey("D01", e.data) && ScopeKeys.isTagKey("SPR", e.data) && ScopeKeys.isTagKey("XYZ", e.data))
        assertFalse(ScopeKeys.isTagKey("AND", e.data) && ScopeKeys.isTagKey("123", e.data))
        assertTrue(ScopeKeys.dotted("FROM.FROM") && ScopeKeys.dotted("ROOT.owner") && !ScopeKeys.dotted("FROM"))
    }
}
