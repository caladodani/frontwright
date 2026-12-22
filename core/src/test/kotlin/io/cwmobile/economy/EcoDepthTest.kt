package io.cwmobile.economy

import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameDate
import io.cwmobile.map.ProvinceMapCache
import io.cwmobile.military.ProvinceGraph
import io.cwmobile.military.RailNet
import io.cwmobile.military.SupplyDefines
import io.cwmobile.military.SupplySystem
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Trade, occupation, building damage, lend-lease and construction depth against the real data (skipped without the install). */
class EcoDepthTest {
    companion object {
        var cached: EconomyTest.Env? = null
        var graph: ProvinceGraph? = null
        fun shared(): EconomyTest.Env? {
            if (cached == null) {
                val e = EconomyTest.build(listOf("GER", "CZE", "POL", "FRA", "ROM", "SWE", "SOV", "USA", "ENG", "ITA", "AUS", "HUN")) ?: return null
                e.eco.territory = e.model
                e.eco.wars = e.sim.wars
                e.eco.controlStamp = { e.model.controlVersion }
                val root = DataRoot.fromSystemProperty()
                val map = ProvinceMapCache.loadOrBuild(root, e.data.provinces, null)
                val blocked = e.data.states.values.filter { it.impassable }.flatMap { it.provinces }.toSet()
                graph = ProvinceGraph.build(root, e.data.provinces, map, null, blocked)
                cached = e
            }
            return cached
        }
    }

    private fun fresh(): EconomyTest.Env? {
        val e = shared() ?: return null
        e.sim.reset(); e.model.applyDate(e.date); e.eco.reset(e.world)
        e.eco.convoys = { 0.0 }; e.eco.landAdjacentHook = { _, _ -> false }
        e.eco.lawTrigger = { _, _, _ -> true }
        e.eco.stability = { 0.5 }
        e.eco.modifiers = { emptyMap() }
        e.eco.sameFactionHook = { _, _ -> false }; e.eco.ideologyHook = { null }
        e.eco.trade.lastAiDay = 1_000_000  // the monthly AI trade is switched on by the tests that want it
        e.eco.lend.lastAiDay = 1_000_000
        return e
    }

    private fun need(): EconomyTest.Env { val e = fresh(); assumeTrue(e != null, "Game install not present; skipping"); return e!! }

    private var dayNo = 0
    private fun step(e: EconomyTest.Env, days: Int) {
        repeat(days) {
            dayNo++
            e.eco.dailyTick(GameDate(1936, 1 + (dayNo / 28) % 12, 1 + dayNo % 28, 12))
        }
    }

    /** The biggest Polish state with industry and infrastructure, to occupy. */
    private fun polishState(e: EconomyTest.Env): Int = e.data.states.values.filter {
        e.model.stateOwner[it.id] == "POL" && e.eco.level(it.id, "industrial_complex") + e.eco.level(it.id, "arms_factory") > 0 && e.eco.level(it.id, "infrastructure") > 0
    }.maxByOrNull { it.manpower }!!.id

    private fun occupy(e: EconomyTest.Env, state: Int, by: String) {
        val owner = e.model.stateOwner[state]!!
        if (!e.sim.wars.atWar(by, owner)) e.sim.wars.declare(by, owner, 0)
        for (p in e.model.provincesOfState(state)) e.model.setController(p, by)
    }

    private fun release(e: EconomyTest.Env, state: Int) { for (p in e.model.provincesOfState(state)) e.model.setController(p, null) }

    // ------------------------------------------------------------------ data

    @Test
    fun rulesAndFilesComeFromTheInstall() {
        val e = need()
        val r = e.eco.rules
        assertEquals(35.0, r.resistanceTargetBase, 1e-9)
        assertEquals(0.075, r.complianceGrowthBase, 1e-9)
        assertEquals(0.15, r.infraResourceBonus, 1e-9)
        assertEquals(100.0, r.sabotageDamage, 1e-9)
        assertEquals(7, e.eco.trade.resources.size)
        assertEquals(0.125, e.eco.trade.info("steel")!!.cic, 1e-9)
        assertEquals(0.1, e.eco.trade.info("oil")!!.convoys, 1e-9)
        assertEquals("military_governor_occupation", e.eco.occupation.defaultLaw)
        assertTrue(e.eco.occupation.laws.size >= 15)
        assertEquals(listOf(25.0, 50.0, 75.0), e.eco.occupation.thresholds.filter { it.resistance && !it.core }.map { it.threshold }.sorted())
        assertTrue(e.eco.occupation.thresholds.any { it.id == "compliance_40" && it.mods["local_factories"] == 0.1 })
        val law = e.eco.occupation.lawById["martial_law_occupation"]!!
        assertEquals(-0.6, law.state["resistance_target"]!!, 1e-9)
    }

    @Test
    fun infrastructureRaisesResourcesByTheDefine() {
        val e = need()
        step(e, 1)
        var expected = 0.0; var plain = 0.0
        for (s in e.data.states.values) if (e.model.stateOwner[s.id] == "SWE") {
            val v = s.resources["steel"] ?: continue
            expected += v * (1.0 + 0.15 * e.eco.level(s.id, "infrastructure")); plain += v
        }
        val got = e.eco.eco("SWE")!!.resources["steel"]!!
        assertEquals(expected, got, 1e-6)
        assertTrue(got > plain)
        // damaged infrastructure counts less
        val st = e.data.states.values.first { e.model.stateOwner[it.id] == "SWE" && (it.resources["steel"] ?: 0.0) > 0 && e.eco.level(it.id, "infrastructure") >= 2 }
        e.eco.damage.add(st.id, "infrastructure", 1.0)
        step(e, 1)
        assertEquals(got - 0.15 * st.resources["steel"]!!, e.eco.eco("SWE")!!.resources["steel"]!!, 1e-6)
    }

    // ------------------------------------------------------------------ trade

    @Test
    fun importsCoverTheDeficitAndPayInCivilianFactories() {
        val e = need()
        e.eco.convoys = { 100.0 }
        step(e, 2)
        val rom = e.eco.eco("ROM")!!
        assertTrue((rom.deficit["tungsten"] ?: 0.0) > 0.0, "Romania has no tungsten: ${rom.deficit}")
        val before = rom.lines.filter { (e.eco.defs.equipment[it.equipment]?.resources?.containsKey("tungsten") == true) }.minOf { it.resourceFactor }
        assertTrue(before < 1.0)
        val need = rom.deficit["tungsten"]!! + 1.0
        val res = e.eco.trade.request("ROM", "SWE", "tungsten", need)
        assertNotNull(res.deal, res.message)
        step(e, 1)
        val rom2 = e.eco.eco("ROM")!!; val swe = e.eco.eco("SWE")!!
        assertEquals(need, rom2.imports["tungsten"]!!, 1e-6)
        assertEquals(need, swe.exports["tungsten"]!!, 1e-6)
        assertEquals(need * 0.125, rom2.tradePaid, 1e-6)
        assertEquals(need * 0.125 * EcoRules.EXPORT_FACTORY_SHARE, swe.tradeGained, 1e-6)
        assertNull(rom2.deficit["tungsten"])
        val after = rom2.lines.filter { (e.eco.defs.equipment[it.equipment]?.resources?.containsKey("tungsten") == true) }.minOf { it.resourceFactor }
        assertTrue(after > before, "$before -> $after")
    }

    @Test
    fun missingResourcesCostEfficiencyAndImportsRestoreGrowth() {
        val e = need()
        e.eco.convoys = { 100.0 }
        step(e, 1)
        fun eff() = e.eco.eco("ROM")!!.lines.filter { it.factories > 0 }.sumOf { it.efficiency }
        val start = eff()
        step(e, 40)
        val without = eff()
        // same days with imports of everything the lines miss
        e.sim.reset(); e.model.applyDate(e.date); e.eco.reset(e.world)
        step(e, 1)
        for (r in e.eco.eco("ROM")!!.deficit.keys.toList()) e.eco.trade.request("ROM", "SWE", r, e.eco.eco("ROM")!!.deficit[r]!! + 0.5)
        e.eco.trade.request("ROM", "USA", "steel", 10.0)
        step(e, 40)
        val with = eff()
        assertTrue(without <= start + 1e-6, "efficiency must not grow while resources are missing: $start -> $without")
        assertTrue(with > without, "imports restore efficiency growth: $without vs $with")
    }

    @Test
    fun sellerOffersOnlyItsSpareTimesMinExport() {
        val e = need()
        e.eco.convoys = { 100.0 }
        step(e, 1)
        val swe = e.eco.eco("SWE")!!
        val spare = Math.max(0.0, swe.resources["steel"]!! - (swe.resourceUse["steel"] ?: 0.0)) * e.eco.trade.minExport("SWE")
        assertEquals(spare, e.eco.trade.available("SWE", "steel"), 1e-6)
        val r = e.eco.trade.request("FRA", "SWE", "steel", spare * 10)
        // limited by the buyer's free factories as well: whatever it got is at most the spare and the factories it can pay
        assertNotNull(r.deal)
        assertTrue(r.deal!!.amount <= spare + 1e-6)
        assertTrue(r.deal!!.amount * 0.125 <= e.eco.eco("FRA")!!.civFree + 1e-6)
    }

    @Test
    fun minExportOfTheTradeLawScalesTheOffer() {
        val e = need()
        step(e, 1)
        val a = e.eco.trade.available("SWE", "steel")
        e.eco.modifiers = { if (it == "SWE") mapOf("min_export" to 0.8) else emptyMap() }
        val b = e.eco.trade.available("SWE", "steel")
        assertTrue(b > a, "$a -> $b")
        val swe = e.eco.eco("SWE")!!
        assertEquals(Math.max(0.0, swe.resources["steel"]!! - (swe.resourceUse["steel"] ?: 0.0)) * 0.8, b, 1e-6)
        e.eco.modifiers = { emptyMap() }
    }

    @Test
    fun seaTradeNeedsConvoysLandTradeDoesNot() {
        val e = need()
        step(e, 1)
        e.eco.convoys = { 0.0 }
        val d = e.eco.trade.request("ROM", "SWE", "tungsten", 2.0).deal!!
        step(e, 1)
        assertEquals(0.0, d.delivered, 1e-9)
        assertEquals("convoys", d.limit)
        e.eco.convoys = { 0.1 }  // 0.1 convoys carry 1 unit at 0.1 convoys each
        step(e, 1)
        assertEquals(1.0, d.delivered, 1e-6)
        assertEquals(0.1, e.eco.eco("ROM")!!.convoysNeeded, 1e-6)
        e.eco.landAdjacentHook = { _, _ -> true }
        e.eco.convoys = { 0.0 }
        step(e, 1)
        assertEquals(2.0, d.delivered, 1e-6)
        assertEquals(0.0, e.eco.eco("ROM")!!.convoysNeeded, 1e-9)
    }

    @Test
    fun warEndsDealsAndBlocksNewOnes() {
        val e = need()
        e.eco.convoys = { 100.0 }
        step(e, 1)
        val d = e.eco.trade.request("ROM", "SWE", "tungsten", 2.0).deal!!
        assertTrue(d in e.eco.trade.deals)
        e.sim.wars.declare("ROM", "SWE", 0)
        step(e, 1)
        assertTrue(e.eco.trade.deals.isEmpty())
        assertEquals(-100.0, e.eco.trade.opinion("SWE", "ROM"), 1e-9)
        assertEquals("at war", e.eco.trade.request("ROM", "SWE", "tungsten", 1.0).message)
    }

    @Test
    fun tradeOpinionUsesFactionIdeologyAndTheTradeLawFactor() {
        val e = need()
        step(e, 1)
        assertEquals(0.0, e.eco.trade.opinion("SWE", "ROM"), 1e-9)
        e.eco.sameFactionHook = { a, b -> setOf(a, b) == setOf("SWE", "ROM") }
        assertEquals(30.0, e.eco.trade.opinion("SWE", "ROM"), 1e-9)
        e.eco.modifiers = { mapOf("faction_trade_opinion_factor" to 0.5) }
        assertEquals(45.0, e.eco.trade.opinion("SWE", "ROM"), 1e-9)
        e.eco.modifiers = { emptyMap() }
        e.eco.sameFactionHook = { _, _ -> false }
        e.eco.ideologyHook = { if (it == "SWE") "democratic" else "fascism" }
        val low = e.eco.trade.opinion("SWE", "ROM")
        assertTrue(low < 0.0, "$low")
        e.eco.ideologyHook = { null }
    }

    @Test
    fun aiCountriesImportWhatTheirLinesMiss() {
        val e = need()
        e.eco.convoys = { 100.0 }
        e.eco.trade.lastAiDay = -100
        step(e, 40)
        val rom = e.eco.eco("ROM")!!
        assertTrue(e.eco.trade.importsOf("ROM").isNotEmpty(), "the AI asked for tungsten: ${e.eco.trade.deals.size} deals in all")
        assertTrue((rom.imports["tungsten"] ?: 0.0) > 0.0)
        // it never spends more than its budget share of the free factories
        assertTrue(e.eco.trade.committed("ROM") <= rom.civFree * TradeBook.AI_TRADE_SHARE + 1.0)
    }

    // ------------------------------------------------------------------ lend-lease

    @Test
    fun lendLeaseMovesEquipmentAfterTheTransitTime() {
        val e = need()
        step(e, 1)
        val ger = e.eco.eco("GER")!!; val hun = e.eco.eco("HUN")!!
        val eq = ger.stock.entries.maxByOrNull { it.value }!!.key
        val g0 = ger.stock[eq]!!; val h0 = hun.stock[eq] ?: 0.0
        assertTrue(g0 >= 30.0, "stock $g0")
        val amt = Math.floor(g0 / 3.0)
        e.eco.convoys = { 0.0 }
        val err = e.eco.lend.send("GER", "HUN", eq, amt)
        assertTrue(err != null && err.startsWith("not enough convoys"), "$err")
        e.eco.landAdjacentHook = { _, _ -> true }
        assertNull(e.eco.lend.send("GER", "HUN", eq, amt))
        assertEquals(g0 - amt, ger.stock[eq]!!, 1e-9)
        step(e, 2)
        assertEquals(1, e.eco.lend.ships.size)  // still on the way after two days (production may add to the stock meanwhile, so the stock is only compared at the end)
        step(e, 1)
        assertTrue(e.eco.lend.ships.isEmpty())
        assertTrue(hun.stock[eq]!! >= h0 + amt - 1e-9)
        assertEquals(amt, e.eco.lend.received["HUN"]!!, 1e-9)
        val have = ger.stock[eq]!!
        assertEquals("only ${have.toInt()} in the stockpile", e.eco.lend.send("GER", "HUN", eq, have + 5.0))
    }

    @Test
    fun lendLeaseBySeaHoldsConvoysAndWarReturnsTheCargo() {
        val e = need()
        step(e, 1)
        val ger = e.eco.eco("GER")!!
        val eq = ger.stock.entries.maxByOrNull { it.value }!!.key
        e.eco.convoys = { 10.0 }
        val g0 = ger.stock[eq]!!
        val amt = Math.floor(g0 / 3.0)
        assertNull(e.eco.lend.send("GER", "ITA", eq, amt))
        assertEquals(amt * EcoRules.LEND_CONVOYS_PER_UNIT, e.eco.lend.convoysInUse("GER"), 1e-9)
        assertEquals(EcoRules.SHIP_DAYS_SEA, e.eco.lend.ships[0].left, 1e-9)
        e.sim.wars.declare("GER", "ITA", 0)
        step(e, EcoRules.SHIP_DAYS_SEA.toInt() + 1)
        assertTrue(ger.stock[eq]!! >= g0 - 1e-9)  // the cargo came back (production added more meanwhile)
        assertEquals(0.0, e.eco.lend.given["GER"]!!, 1e-9)
        assertNull(e.eco.lend.received["ITA"])
        assertTrue(e.eco.lend.ships.isEmpty())
        assertEquals("at war", e.eco.lend.send("GER", "ITA", eq, 1.0))
    }

    // ------------------------------------------------------------------ occupation

    @Test
    fun occupiedStateMovesItsOutputToTheOccupier() {
        val e = need()
        step(e, 1)
        val st = polishState(e)
        val pol = e.eco.aggOf("POL")!!; val ger = e.eco.aggOf("GER")!!
        val popP = pol.pop; val popG = ger.pop; val milP = pol.mil; val civP = pol.civ
        val s = e.data.states[st]!!
        occupy(e, st, "GER")
        step(e, 1)
        val o = e.eco.occupation.stateOf(st)
        assertNotNull(o); o!!
        assertEquals("GER", o.occupier); assertEquals("POL", o.occupied)
        assertEquals(1.0, o.resistance, 0.5)
        assertEquals(popP - s.manpower, e.eco.aggOf("POL")!!.pop, 1.0)
        assertEquals(popG, e.eco.aggOf("GER")!!.pop, popG * 0.001)  // no compliance yet: no manpower
        assertTrue(e.eco.aggOf("POL")!!.mil + e.eco.aggOf("POL")!!.civ < milP + civP)
        // the occupier gets half of the factories before law and compliance
        val extraCiv = e.eco.aggOf("GER")!!.civD - ger.civD
        assertEquals(e.eco.effLevel(st, "industrial_complex") * EcoRules.OCCUPIED_BASE_YIELD * (1.0 + o.mod("local_factories")), extraCiv, 1e-9)
        // retaking the state ends the occupation and gives the owner everything back
        release(e, st)
        step(e, 1)
        assertNull(e.eco.occupation.stateOf(st))
        assertEquals(popP, e.eco.aggOf("POL")!!.pop, 1.0)
    }

    @Test
    fun lawsScaleTheResistanceTargetByTheirModifiers() {
        val e = need()
        step(e, 1)
        val st = polishState(e)
        occupy(e, st, "GER")
        step(e, 1)
        val o = e.eco.occupation.stateOf(st)!!
        o.compliance = 0.0
        val occ = e.eco.occupation
        val none = occ.resistanceTarget(o, emptyMap())
        val martial = occ.resistanceTarget(o, occ.lawById["martial_law_occupation"]!!.state)
        val nogar = occ.resistanceTarget(o, occ.lawById["no_garrison"]!!.state)
        assertEquals(none * 0.4, martial, 1e-6)
        assertEquals(none * 1.4, nogar, 1e-6)
        assertTrue(none in 20.0..60.0, "base target $none")
        // compliance lowers it by 0.5 per percent
        o.compliance = 20.0
        assertEquals(none - 10.0, occ.resistanceTarget(o, emptyMap()), 1e-6)
        // peace lowers it by 10
        val atWar = occ.resistanceTarget(o, emptyMap())
        e.sim.wars.wars.clear()
        assertEquals(atWar - 10.0, occ.resistanceTarget(o, emptyMap()), 1e-6)
    }

    @Test
    fun garrisonComesFromThePoolAndGoesBackWhenTheStateIsFree() {
        val e = need()
        step(e, 1)
        val st = polishState(e)
        val pool0 = e.eco.eco("GER")!!.manpower
        occupy(e, st, "GER")
        step(e, 8)
        val o = e.eco.occupation.stateOf(st)!!
        assertTrue(o.required >= 7.5 * EcoRules.MEN_PER_SUPPRESSION_POINT, "required ${o.required}")
        assertEquals(o.required, o.garrison, 1.0)
        val pool = e.eco.eco("GER")!!.manpower
        assertTrue(pool < pool0 - o.garrison * 0.9, "the pool paid for the garrison: $pool0 -> $pool")
        assertEquals(1.0, o.efficiency, 1e-9)
        assertEquals(0.75, e.eco.occupation.efficiency(o.required * 0.5, o.required), 1e-9)  // half the men: 1 - 0.5^2
        val g = o.garrison
        release(e, st)
        step(e, 1)
        assertTrue(e.eco.eco("GER")!!.manpower > pool + g * 0.9)
    }

    @Test
    fun withoutAGarrisonResistanceRisesSabotagesAndHurtsThePlayerOfTheState() {
        val e = need()
        step(e, 1)
        val st = polishState(e)
        occupy(e, st, "GER")
        step(e, 1)
        assertTrue(e.eco.occupation.setLaw("GER", "POL", "no_garrison"))
        val ic0 = e.eco.level(st, "industrial_complex"); val inf0 = e.eco.level(st, "infrastructure")
        step(e, 360)
        val o = e.eco.occupation.stateOf(st)!!
        assertEquals(0.0, o.required, 1e-9)
        assertTrue(o.resistance > 25.0, "resistance ${o.resistance}")
        assertTrue(o.resistance <= o.targetFree + 1e-6)
        assertTrue(o.attacks > 0)
        assertTrue("resistance_25" in o.active)
        // sabotage: levels are damaged (or already repaired by the occupier's factories), never beyond the levels there are
        for ((b, d) in e.eco.damage.inState(st)) assertTrue(d <= e.eco.level(st, b) + 1e-9)
        assertTrue(o.penetrated > 0, "attacks ${o.attacks} penetrated ${o.penetrated}")
        assertEquals(ic0, e.eco.level(st, "industrial_complex"))
        assertEquals(inf0, e.eco.level(st, "infrastructure"))
    }

    @Test
    fun thresholdModifiersTurnOnWithHysteresisAndReachSupply() {
        val e = need()
        step(e, 1)
        val st = polishState(e)
        occupy(e, st, "GER")
        step(e, 1)
        val o = e.eco.occupation.stateOf(st)!!
        o.resistance = 80.0
        e.eco.occupation.setLaw("GER", "POL", "no_garrison")
        step(e, 1)
        assertTrue("resistance_50" in o.active && "resistance_75" in o.active, "${o.active}")
        assertEquals(-0.5, o.mod("local_supplies_for_controller"), 1e-9)
        val prov = e.model.provincesOfState(st).first()
        assertEquals(0.5, e.eco.supplyFactor(prov), 1e-9)
        // margin: still on at threshold - margin + a bit, off below
        o.resistance = 74.0
        e.eco.occupation.daily(1)
        assertTrue("resistance_75" in o.active)
        o.resistance = 60.0
        o.compliance = 0.0
        val before = HashSet(o.active)
        e.eco.occupation.daily(2)
        assertTrue("resistance_75" !in o.active && "resistance_50" in before)
        // compliance 40 gives the occupier local factories and resources (core modifier of the pair)
        o.compliance = 45.0
        e.eco.occupation.daily(3)
        assertEquals(0.1, o.mod("local_resources"), 1e-9)
        assertTrue(e.eco.occupation.activeMods(o).any { it.id == "compliance_40" })
    }

    @Test
    fun capturedStatesKeepAtLeastTheRulesWhenAnnexed() {
        val e = need()
        step(e, 1)
        val st = polishState(e)
        occupy(e, st, "GER")
        step(e, 3)
        // the war ends in annexation: the occupier now owns the state but has no core on it, so the occupation stays
        e.model.setStateOwner(st, "GER")
        step(e, 1)
        val o = e.eco.occupation.stateOf(st)
        assertNotNull(o); o!!
        assertTrue(o.owned); assertEquals("POL", o.occupied)
        // the owner gets full output share (no base cut) but the manpower still follows compliance
        assertEquals(0.0, o.manpowerShare, 0.2)
    }

    @Test
    fun aiOccupierPicksALawAndPlayerChoiceIsKept() {
        val e = need()
        step(e, 1)
        val st = polishState(e)
        occupy(e, st, "FRA")  // FRA is an AI country
        step(e, 2)
        e.eco.occupation.stateOf(st)!!.resistance = 60.0
        e.eco.occupation.aiChooseLaws(30, "GER")
        val picked = e.eco.occupation.lawOf("FRA", "POL")
        assertTrue(picked != "missing_garrison_scaled_effect")
        // the player's own choice is never overwritten by the AI step
        e.eco.occupation.setLaw("GER", "POL", "forced_labor_occupation")
        e.eco.occupation.aiChooseLaws(60, "GER")
        assertEquals("forced_labor_occupation", e.eco.occupation.lawOf("GER", "POL"))
        assertTrue(e.eco.occupation.setLaw("FRA", "POL", "harsh_quotas_occupation"))
        assertTrue(!e.eco.occupation.setLaw("FRA", "POL", "nonsense"))
    }

    // ------------------------------------------------------------------ buildings, repair and construction depth

    @Test
    fun damagedBuildingsDoNotWorkAndGetRepairedByCivilianFactories() {
        val e = need()
        step(e, 1)
        val st = e.data.states.values.first { e.model.stateOwner[it.id] == "GER" && e.eco.level(it.id, "industrial_complex") >= 2 }.id
        val civ0 = e.eco.aggOf("GER")!!.civD
        assertEquals(1.0, e.eco.damage.add(st, "industrial_complex", 1.0), 1e-9)
        step(e, 1)
        assertEquals(civ0 - e.eco.damage.of(st, "industrial_complex"), e.eco.aggOf("GER")!!.civD, 1e-9)
        assertTrue(e.eco.damage.of(st, "industrial_complex") < 1.0 && e.eco.damage.of(st, "industrial_complex") > 0.0)
        assertTrue(e.eco.eco("GER")!!.repairFactories > 0)
        // 15 factories x 2 percent each per day repair a level in a few days
        step(e, 6)
        assertEquals(0.0, e.eco.damage.of(st, "industrial_complex"), 1e-9)
        assertEquals(civ0, e.eco.aggOf("GER")!!.civD, 1e-9)
        // damage never exceeds the levels that exist
        assertEquals(e.eco.level(st, "industrial_complex").toDouble(), e.eco.damage.add(st, "industrial_complex", 50.0), 1e-9)
    }

    @Test
    fun repairSpeedModifiersAndTheFactoryPoolMatter() {
        val e = need()
        step(e, 1)
        val st = e.data.states.values.first { e.model.stateOwner[it.id] == "GER" && e.eco.level(it.id, "industrial_complex") >= 2 }.id
        e.eco.damage.add(st, "industrial_complex", 1.0)
        e.eco.modifiers = { mapOf("repair_speed_industrial_complex_factor" to 1.0) }
        step(e, 1)
        val left = e.eco.damage.of(st, "industrial_complex")
        val perFactory = 1.0 * 2.0 / 100.0
        assertEquals(1.0 - 15 * perFactory * 2.0, left, 1e-6)
        e.eco.modifiers = { emptyMap() }
    }

    @Test
    fun infrastructureLowersTheCostOfSharedBuildings() {
        val e = need()
        step(e, 1)
        val d = e.data.buildingDefs.buildings["industrial_complex"]!!
        val rich = e.data.states.values.filter { e.model.stateOwner[it.id] == "GER" && e.eco.freeSlots(e.eco.eco("GER")!!, it.id) > 0 }.maxByOrNull { e.eco.infraOfState(it.id) }!!
        val poor = e.data.states.values.filter { e.model.stateOwner[it.id] == "GER" && e.eco.freeSlots(e.eco.eco("GER")!!, it.id) > 0 }.minByOrNull { e.eco.infraOfState(it.id) }!!
        assertTrue(e.eco.infraOfState(rich.id) > e.eco.infraOfState(poor.id))
        assertTrue(e.eco.buildCost(d, rich.id) < e.eco.buildCost(d, poor.id))
        assertEquals(d.baseCost * (1.0 - 0.1 * e.eco.infraOfState(rich.id)), e.eco.buildCost(d, rich.id), 1e-6)
        val job = e.eco.startBuild("GER", rich.id, "industrial_complex")
        assertNotNull(job)
        assertEquals(e.eco.buildCost(d, rich.id), job!!.cost, 1e-6)
        // province buildings are not shared buildings: full price
        assertEquals(e.data.buildingDefs.buildings["bunker"]!!.baseCost, e.eco.buildCost(e.data.buildingDefs.buildings["bunker"]!!, rich.id), 1e-9)
        // damaged infrastructure takes the discount away
        e.eco.damage.add(rich.id, "infrastructure", 1.0)
        assertTrue(e.eco.buildCost(d, rich.id) > d.baseCost * (1.0 - 0.1 * e.eco.level(rich.id, "infrastructure")) - 1e-6)
    }

    @Test
    fun tradedFactoriesAndPaidFactoriesChangeTheConstructionPool() {
        val e = need()
        e.eco.convoys = { 100.0 }
        step(e, 1)
        val ger = e.eco.eco("GER")!!
        val st = e.data.states.values.first { e.model.stateOwner[it.id] == "GER" && e.eco.freeSlots(ger, it.id) > 0 }.id
        for (i in 0 until 3) e.eco.startBuild("GER", st, "industrial_complex")?.let { }
        step(e, 1)
        val used0 = ger.civUsed
        assertTrue(used0 > 0)
        // GER sells steel: the factories it keeps from the deal join the construction pool
        e.eco.trade.request("FRA", "GER", "steel", 40.0)
        step(e, 1)
        assertTrue(ger.tradeGained > 0.0)
        val pool = Math.max(0, ger.civ - ger.consumerFactories) - Math.ceil(ger.tradePaid).toInt() - ger.repairFactories + Math.floor(ger.tradeGained).toInt()
        assertTrue(ger.builds.sumOf { it.factories } <= pool)
        assertTrue(ger.civUsed <= pool)
    }

    @Test
    fun infrastructureAndResistanceShapeTheSupplyFlow() {
        val e = need()
        val g = graph!!
        val root = DataRoot.fromSystemProperty()
        val sp = SupplySystem(g, e.model, SupplyDefines.load(root), RailNet.load(root), e.sim.wars, { "GER" }, { 1 })
        val total = { sp.flowOf("GER").sumOf { it.toDouble() } }
        val plain = total()
        sp.infra = { 0.0 }; sp.salt = { 1 }
        val low = total()
        sp.infra = { 5.0 }; sp.salt = { 2 }
        val high = total()
        assertTrue(low < plain && plain < high + 1e-6 && low < high, "low $low plain $plain high $high")
        sp.infra = { 3.0 }; sp.salt = { 3 }
        assertEquals(plain, total(), plain * 1e-6)  // level 3 is neutral
        sp.localSupply = { 0.5 }; sp.salt = { 4 }
        assertEquals(plain * 0.5, total(), plain * 0.01)
    }

    // ------------------------------------------------------------------ save and load

    @Test
    fun everythingNewSurvivesASaveRoundTrip() {
        val e = need()
        e.eco.convoys = { 100.0 }
        step(e, 1)
        val st = polishState(e)
        occupy(e, st, "GER")
        step(e, 40)
        e.eco.occupation.setLaw("GER", "POL", "harsh_quotas_occupation")
        step(e, 2)
        e.eco.trade.request("ROM", "SWE", "tungsten", 2.0)
        e.eco.damage.add(st, "arms_factory", 0.5)
        val eq = e.eco.eco("GER")!!.stock.entries.maxByOrNull { it.value }!!.key
        e.eco.lend.send("GER", "ITA", eq, 10.0)
        val o = e.eco.occupation.stateOf(st)!!
        val save = e.eco.toSave()
        val text = save.ext
        assertNotNull(text)
        val back = EconExtCodec.read(text)!!
        assertEquals(1, back.occupation!!.states.size)
        assertEquals("harsh_quotas_occupation", back.occupation!!.laws.single().law)
        assertEquals(e.eco.trade.deals.size, back.trade!!.deals.size)
        assertEquals(e.eco.lend.ships.size, back.lend!!.shipments.size)
        assertTrue(back.damage!!.any { it.building == "arms_factory" })
        // the full path through the economy: reset to the start, restore, and the numbers are the same
        val res = o.resistance; val comp = o.compliance; val gar = o.garrison; val atk = o.attacks
        val dmg = e.eco.damage.total(st)
        val deals = e.eco.trade.deals.map { Triple(it.seller, it.buyer, it.amount) }
        val ships = e.eco.lend.ships.map { it.amount }
        e.eco.reset(e.world)
        assertTrue(e.eco.occupation.stateOf(st)!!.compliance < comp)  // a new game starts the occupation over
        assertEquals("military_governor_occupation", e.eco.occupation.lawOf("GER", "POL"))
        e.eco.restore(save)
        e.eco.refreshAgg()
        val o2 = e.eco.occupation.stateOf(st)!!
        assertEquals(res, o2.resistance, 1e-9); assertEquals(comp, o2.compliance, 1e-9); assertEquals(gar, o2.garrison, 1e-9); assertEquals(atk, o2.attacks)
        assertEquals(dmg, e.eco.damage.total(st), 1e-9)
        assertEquals(deals, e.eco.trade.deals.map { Triple(it.seller, it.buyer, it.amount) })
        assertEquals(ships, e.eco.lend.ships.map { it.amount })
        assertEquals("harsh_quotas_occupation", e.eco.occupation.lawOf("GER", "POL"))
        // it goes on running from the restored state
        step(e, 10)
        assertTrue(e.eco.occupation.stateOf(st)!!.compliance > comp)
    }

    @Test
    fun oldSavesWithoutTheNewStateStillLoad() {
        val e = need()
        step(e, 1)
        val save = e.eco.toSave()
        val old = io.cwmobile.economy.EconomySave(save.countries, save.stateBuildings, save.provinceBuildings, save.deployed, save.nextJobId, save.day, null)
        e.eco.reset(e.world)
        e.eco.restore(old)
        assertTrue(e.eco.trade.deals.isEmpty() && e.eco.occupation.states.isEmpty() && !e.eco.damage.any() && e.eco.lend.ships.isEmpty())
        step(e, 3)
    }

    @Test
    fun longRunWithOccupationAndTradeStaysFiniteAndInRange() {
        val e = need()
        e.eco.convoys = { 50.0 }
        e.eco.trade.lastAiDay = -100; e.eco.lend.lastAiDay = -100  // AI trade and lend-lease on
        step(e, 1)
        val st = polishState(e)
        occupy(e, st, "GER")
        e.eco.trade.request("ROM", "SWE", "tungsten", 3.0)
        step(e, 400)
        val o = e.eco.occupation.stateOf(st)!!
        for (v in listOf(o.resistance, o.compliance, o.garrison, o.required, o.efficiency, o.manpowerShare)) assertTrue(v.isFinite() && v >= 0.0, "value $v")
        assertTrue(o.resistance <= 100.0 && o.compliance <= 100.0 && o.efficiency in 0.0..1.0)
        for (c in e.eco.countries.values) assertTrue(c.manpower.isFinite() && c.manpower > -1.0, "${c.tag} manpower ${c.manpower}")
        for (d in e.eco.trade.deals) assertTrue(d.delivered.isFinite() && d.delivered >= 0.0 && d.delivered <= d.amount + 1e-6)
    }

    @Test
    fun savedOccupationOfUnknownStateOrCountryDoesNotCrash() {
        val e = need()
        step(e, 1)
        val bad = OccupationSave(
            listOf(OccSave(999999, "XXX", "YYY", false, 50.0, 10.0, 1000.0, false, listOf("no_such_modifier"), 3, 1)),
            listOf(OccLawSave("XXX", "YYY", "no_such_law")), listOf("XXX>YYY|no_such_core"))
        e.eco.occupation.restore(bad)
        step(e, 5)
        assertEquals("military_governor_occupation", e.eco.occupation.lawOf("XXX", "YYY"))
        e.eco.occupation.clear()
    }

    @Test
    fun savingMidOccupationBeforeTheWarStateIsBackKeepsTheOccupation() {
        val e = need()
        step(e, 1)
        val st = polishState(e)
        occupy(e, st, "GER")
        step(e, 20)
        val save = e.eco.toSave()
        val comp = e.eco.occupation.stateOf(st)!!.compliance
        e.eco.reset(e.world)
        e.eco.restore(save)
        // controllers are not restored yet (a new map model): refreshing must not drop the saved occupation
        for (p in e.model.provincesOfState(st)) e.model.setController(p, null)
        e.eco.occupation.refresh(e.model.controlVersion + 77)
        assertEquals(comp, e.eco.occupation.stateOf(st)!!.compliance, 1e-9)
    }
}
