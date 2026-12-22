package io.cwmobile.fx

import io.cwmobile.economy.EconomyTest
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Economy, trade and mobilisation laws against the user's real `common/ideas` (skipped without the install). */
class LawsTest {
    private fun env(): EconomyTest.Env? {
        val e = EconomyTest.shared() ?: return null
        e.sim.reset(); e.model.applyDate(e.date); e.eco.reset(e.world)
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

    private fun need(): EconomyTest.Env { val e = env(); assumeTrue(e != null, "Game install not present; skipping"); return e!! }

    @Test
    fun theThreeLawCategoriesAreFoundInTheIdeas() {
        val e = need(); val fx = world(e)
        for (c in fx.laws.categories) assertTrue(fx.laws.ideasOf(c).size >= 4, "category $c has ${fx.laws.ideasOf(c).size} laws")
        assertEquals("civilian_economy", fx.laws.default("economy"))
        assertNotNull(fx.laws.default("mobilization_laws"))
        assertNotNull(fx.laws.default("trade_laws"))
    }

    @Test
    fun switchingALawCostsPoliticalPowerAndReplacesTheOldOne() {
        val e = need(); val fx = world(e)
        fx.state("GER").pp = 0.0
        val opts = fx.laws.options("GER", "economy")
        val target = opts.first { !it.current && it.cost > 0 && it.available }
        val msg = fx.laws.change("GER", target.id)
        assertEquals("Needs ${target.cost} political power.", msg)  // not enough political power: nothing changes
        assertTrue(fx.laws.current("GER", "economy") != target.id)
        fx.state("GER").pp = target.cost + 10.0
        val before = fx.state("GER").pp
        assertNull(fx.laws.change("GER", target.id))
        assertEquals(before - target.cost, fx.state("GER").pp, 1e-9)
        assertEquals(target.id, fx.laws.current("GER", "economy"))
        assertEquals(1, fx.state("GER").ideas.count { fx.data.ideas[it]?.let { d -> d.law && d.category == "economy" } == true })
        assertEquals("already in force", fx.laws.change("GER", target.id))
    }

    @Test
    fun consumerGoodsAndConscriptionFollowTheLawsIntoTheEconomy() {
        val e = need(); val fx = world(e)
        val eco = e.eco.eco("GER")!!
        val lawsEco = fx.laws.options("GER", "economy").filter { !it.current && it.available }
        val war = lawsEco.maxByOrNull { -(e.data.ideas[it.id]?.modifier?.double("consumer_goods_expected_value") ?: 1.0) }!!
        val consumerBefore = eco.consumerShare
        val oldValue = fx.laws.options("GER", "economy").firstOrNull { it.current }?.let { e.data.ideas[it.id]?.modifier?.double("consumer_goods_expected_value") }
        fx.state("GER").pp = 1000.0
        assertNull(fx.laws.change("GER", war.id))
        val lawShare = e.data.ideas[war.id]!!.modifier!!.double("consumer_goods_expected_value")!!
        assertEquals(fx.lawValues("GER").second, eco.consumerShare, 1e-9)
        assertTrue(eco.consumerShare in 0.0..1.0, "consumer share $consumerBefore -> ${eco.consumerShare} (law $lawShare)")
        // the share followed the law's own number: it moved toward the new law's value,
        if (oldValue != null && Math.abs(oldValue - lawShare) > 1e-9)
            assertTrue(Math.signum(eco.consumerShare - consumerBefore) == Math.signum(lawShare - oldValue), "share did not follow the law: $consumerBefore -> ${eco.consumerShare} (law $oldValue -> $lawShare)")
        // a mobilisation law changes the conscription share
        val mob = fx.laws.options("GER", "mobilization_laws").filter { !it.current && it.available && e.data.ideas[it.id]?.modifier?.double("conscription") != null }.maxByOrNull { e.data.ideas[it.id]!!.modifier!!.double("conscription")!! }!!
        assertNull(fx.laws.change("GER", mob.id))
        assertEquals(e.data.ideas[mob.id]!!.modifier!!.double("conscription")!!, eco.conscription, 1e-9)
    }

    @Test
    fun tradeLawSetsTheShareOfTheSpareThatCanBeSold() {
        val e = need(); val fx = world(e)
        val free = fx.laws.ideasOf("trade_laws").first { it.modifier?.double("min_export") == 0.8 }
        fx.state("GER").pp = 1000.0
        if (free.id != fx.laws.current("GER", "trade_laws")) assertNull(fx.laws.change("GER", free.id), "free trade not open to GER here")
        assertEquals(0.8, e.eco.trade.minExport("GER"), 1e-9)
        val closed = fx.laws.ideasOf("trade_laws").minByOrNull { it.modifier?.double("min_export") ?: 1.0 }!!
        val min = closed.modifier!!.double("min_export")!!
        assertTrue(min < 0.5)
    }

    @Test
    fun lawsThatScriptsOnlyCanGiveAreNotOffered() {
        val e = need(); val fx = world(e)
        val ids = fx.laws.options("GER", "economy").map { it.id }
        assertTrue("undisturbed_isolation" !in ids && "isolation" !in ids, "`allowed = { always = no }` laws are for scripts: $ids")
        assertTrue("civilian_economy" in ids)
    }

    @Test
    fun theAiSwitchesToWarLawsWhileAtWar() {
        val e = need(); val fx = world(e, "GER")
        fx.state("FRA").pp = 1000.0
        fx.state("FRA").wsAdd = 1.0
        val before = fx.laws.current("FRA", "mobilization_laws")
        e.sim.wars.declare("FRA", "ITA", 0)
        fx.laws.aiMonthly("FRA")
        val after = fx.laws.current("FRA", "mobilization_laws") ?: fx.laws.default("mobilization_laws")
        val w = { id: String? -> id?.let { e.data.ideas[it]?.modifier?.double("conscription") } ?: 0.0 }
        assertTrue(w(after) >= w(before ?: fx.laws.default("mobilization_laws")), "$before -> $after")
    }
}
