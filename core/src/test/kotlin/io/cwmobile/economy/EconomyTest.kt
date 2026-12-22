package io.cwmobile.economy

import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameData
import io.cwmobile.data.GameDate
import io.cwmobile.map.MapModel
import io.cwmobile.map.ProvinceMapCache
import io.cwmobile.military.MilitaryWorld
import io.cwmobile.military.OrderManager
import io.cwmobile.military.ProvinceGraph
import io.cwmobile.military.WarBook
import io.cwmobile.military.WarSim
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Economy rules against the real data (skipped without the install) and against the hand-computed formulas. */
class EconomyTest {
    class Env(val data: GameData, val model: MapModel, val world: MilitaryWorld, val orders: OrderManager, val sim: WarSim, val eco: EconomySim, val date: GameDate)

    companion object {
        var cached: Env? = null
        fun build(tags: List<String> = listOf("GER", "CZE", "POL", "FRA"), date: GameDate = GameDate.START_1936): Env? {
            val root = DataRoot.fromSystemProperty()
            if (!root.isValid) return null
            val data = GameData(root)
            val map = ProvinceMapCache.loadOrBuild(root, data.provinces, null)
            val model = MapModel(data, map, date)
            val blocked = data.states.values.filter { it.impassable }.flatMap { it.provinces }.toSet()
            val graph = ProvinceGraph.build(root, data.provinces, map, null, blocked)
            val world = MilitaryWorld.create(root, graph, date, tags)
            val om = OrderManager(world)
            val sim = WarSim(world, om, model, WarBook(), WarSim.combatFor(root, world) { graph.terrainName(it) }, { "GER" }, { graph.terrainName(it) }, { "P$it" }, { it })
            om.gate = { d, to -> sim.gate(d, to) }
            om.onArrive = { d, to -> sim.onArrive(d, to) }
            val defs = EconomyDefs(data)
            val eco = EconomySim(data, defs, { model.stateOwner }, { model.ownerVersion }, date)
            eco.playerTag = "GER"
            eco.loadStarts(tags)
            eco.canDeploy = { tag, p -> model.controller(p) == tag && graph.isLand(p) }
            eco.homeProvince = { tag -> model.capitalProvince(tag) }
            eco.reset(world)
            sim.logistics = eco
            return Env(data, model, world, om, sim, eco, date)
        }
        /** The shared world; a script world of another test may have installed its modifiers in the economy, so they are taken off here. */
        fun shared(): Env? { if (cached == null) cached = build(); cached?.eco?.modifiers = { emptyMap() }; return cached }
    }

    private fun fresh(): Env? {
        val e = shared() ?: return null
        e.sim.listener = null  // a script world of another test may have bound itself
        e.sim.reset(); e.model.applyDate(e.date); e.eco.reset(e.world)
        return e
    }

    private var dayNo = 0
    private fun step(e: Env, days: Int) {
        repeat(days) {
            dayNo++
            e.eco.dailyTick(GameDate(1936, 1 + (dayNo / 28) % 12, 1 + dayNo % 28, 12))
            repeat(24) { e.orders.advance(1.0 / 24.0); e.sim.advance(1.0 / 24.0) }
        }
    }

    @Test
    fun definesAreReadFromTheInstall() {
        val e = fresh(); assumeTrue(e != null, "Game install not present; skipping"); e!!
        val d = e.eco.defs
        assertEquals(4.5, d.milFactorySpeed, 1e-9)
        assertEquals(10.0, d.startEfficiency, 1e-9)
        assertEquals(50.0, d.maxEfficiency, 1e-9)
        assertEquals(15, d.maxCivFactoriesPerProject)
        assertEquals(110.0, d.baseTechCost, 1e-9)
        assertTrue(d.conscriptionLaws["extensive_conscription"]!! > d.conscriptionLaws["limited_conscription"]!!)
        assertEquals(0.025, d.conscriptionLaws["limited_conscription"]!!, 1e-9)
    }

    @Test
    fun germanyStartsWithItsHistoryLinesSlotsAndPool() {
        val e = fresh(); assumeTrue(e != null, "Game install not present; skipping"); e!!
        val ger = e.eco.eco("GER")
        assertNotNull(ger)
        assertTrue(ger.lines.any { it.equipment == "infantry_equipment_1" && it.factories == 10 }, "history line")
        assertTrue(ger.mil > 0 && ger.used() <= ger.mil, "mil ${ger.mil} used ${ger.used()}")
        assertEquals(4, ger.slots.size)
        assertEquals(0.025, ger.conscription, 1e-9)
        assertTrue(ger.manpower > 100_000, "pool ${ger.manpower}")
        println("GER: civ ${ger.civ} mil ${ger.mil} consumer ${ger.consumerFactories} pop ${ger.population} pool ${ger.manpower.toInt()} lines ${ger.lines.map { it.equipment + "x" + it.factories }}")
    }

    @Test
    fun productionFillsTheStockpileAtTheRateOfTheFormula() {
        val e = fresh(); assumeTrue(e != null, "Game install not present; skipping"); e!!
        val ger = e.eco.eco("GER")!!
        val line = ger.lines.first { it.equipment == "infantry_equipment_1" }
        val cost = e.eco.defs.equipment["infantry_equipment_1"]!!.buildCostIc
        val p0 = line.progress
        val before = ger.stockOf("infantry_equipment_1")
        // the line starts at efficiency 50 (the cap), so IC per day is constant: factories x speed x 0.5 x resource factor
        step(e, 20)
        val made = ger.stockOf("infantry_equipment_1") - before + line.progress - p0
        val expected = 20 * line.factories * 4.5 * 0.5 / cost * line.resourceFactor
        println("infantry eq made $made expected $expected cost $cost rf ${line.resourceFactor} stock ${ger.stockOf("infantry_equipment_1")}")
        assertEquals(expected, made, expected * 0.02 + 1.0)
        assertTrue(ger.stockOf("infantry_equipment_1") > before)
    }

    @Test
    fun newLinesStartLowAndGrowTowardTheCap() {
        val e = fresh(); assumeTrue(e != null, "Game install not present; skipping"); e!!
        val ger = e.eco.eco("GER")!!
        val first = ger.lines.first()
        e.eco.changeFactories("GER", first.id, -3)
        val l = e.eco.addLine("GER", "support_equipment_1", 2)
        assertNotNull(l)
        assertEquals(e.eco.defs.startEfficiency, l.efficiency, 1e-9)
        step(e, 5)
        assertTrue(l.efficiency > 10.0 && l.efficiency < 50.0, "eff ${l.efficiency}")
        val e5 = l.efficiency
        step(e, 60)
        assertTrue(l.efficiency > e5 && l.efficiency <= 50.0 + 1e-9)
        // adding factories blends the efficiency toward the start value
        val f0 = l.factories
        val old = l.efficiency
        e.eco.changeFactories("GER", first.id, -1)
        e.eco.changeFactories("GER", l.id, 1)
        assertEquals((old * f0 + 10.0) / (f0 + 1), l.efficiency, 1e-9)
    }

    @Test
    fun researchProgressesAndCompletingUnlocksTheTechnology() {
        val e = fresh(); assumeTrue(e != null, "Game install not present; skipping"); e!!
        val ger = e.eco.eco("GER")!!
        val cheapest = e.data.techs.values.filter { e.eco.canResearch("GER", it.id) && it.startYear <= 1936 }.minByOrNull { it.cost }
        assertNotNull(cheapest)
        val slot = e.eco.startResearch("GER", cheapest.id)
        assertTrue(slot >= 0)
        assertEquals(-1, e.eco.startResearch("GER", cheapest.id), "already under way")
        val cost = e.eco.techCost(cheapest.id)
        assertEquals(cheapest.cost * 110.0, cost, 1e-6)
        step(e, 10)
        assertEquals(10.0, ger.slots[slot].progress, 1e-9)
        step(e, Math.ceil(cost).toInt() - 10 + 1)
        assertTrue(cheapest.id in ger.researched)
        assertEquals(null, ger.slots[slot].tech)
        println("researched ${cheapest.id} cost $cost unlocks ${cheapest.equipments}")
    }

    @Test
    fun constructionAddsAFactoryLevelAfterCostOverSpeedDays() {
        val e = fresh(); assumeTrue(e != null, "Game install not present; skipping"); e!!
        val ger = e.eco.eco("GER")!!
        val a = e.eco.aggOf("GER")!!
        val st = a.states.firstOrNull { e.eco.freeSlots(ger, it) > 0 }
        assertNotNull(st)
        val before = e.eco.level(st, "industrial_complex")
        val j = e.eco.startBuild("GER", st, "industrial_complex")
        assertNotNull(j)
        val perDay = Math.min(ger.civFree, 15) * 5.0
        val days = Math.ceil(j.cost / perDay).toInt()
        step(e, days - 2)
        assertEquals(before, e.eco.level(st, "industrial_complex"))
        step(e, 4)
        assertEquals(before + 1, e.eco.level(st, "industrial_complex"))
        assertTrue(ger.builds.isEmpty())
        println("built civ factory: $days days at $perDay IC/day, GER civ now ${ger.civ}")
    }

    @Test
    fun recruitingTrainsThenDeploysAndTakesEquipmentAndManpower() {
        val e = fresh(); assumeTrue(e != null, "Game install not present; skipping"); e!!
        val ger = e.eco.eco("GER")!!
        step(e, 40) // let the stockpile fill
        val tpl = e.eco.templates("GER").first { e.world.needsOf(it).containsKey("infantry_equipment") }
        val cap = e.model.capitalProvince("GER")!!
        val pool0 = ger.manpower
        val mp = e.world.statsOf(tpl).manpower.toDouble()
        val n0 = e.world.divisionsOf("GER").size
        val j = e.eco.recruit("GER", tpl.name, cap)
        assertNotNull(j, e.eco.lastError)
        assertEquals(pool0 - mp, ger.manpower, 1.0)
        assertEquals(e.world.trainingDaysOf(tpl), j.total, 1e-9)
        val stock0 = ger.stockOf("infantry_equipment_1")
        step(e, Math.ceil(j.total).toInt() - 5)
        assertEquals(n0, e.world.divisionsOf("GER").size, "still training")
        step(e, 200)
        assertTrue(e.world.divisionsOf("GER").size >= n0 + 1, "deployed")
        val d = e.world.divisionsOf("GER").first { it.created }
        println("deployed ${d.name} strength ${d.strength} at ${d.province}; inf eq ${ger.stockOf("infantry_equipment_1")} (was $stock0)")
        assertTrue(d.strength >= EconomyDefs.MIN_DEPLOY_FILL)
        assertEquals(1.0, d.fullStrength, 1e-9)
    }

    @Test
    fun replenishmentTakesEquipmentFromTheStockpileAndStopsWithoutIt() {
        val e = fresh(); assumeTrue(e != null, "Game install not present; skipping"); e!!
        val ger = e.eco.eco("GER")!!
        step(e, 30)
        val d = e.world.divisionsOf("GER").first { e.world.needsOf(it.template).containsKey("infantry_equipment") && it.strength >= 0.99 }
        e.sim.declareWar("GER", "CZE") // keeps the hourly loop running
        d.strength = 0.3
        val inf0 = ger.stockOf("infantry_equipment_1")
        step(e, 9)
        println("division ${d.strength}; inf eq ${ger.stockOf("infantry_equipment_1")} (was $inf0)")
        assertTrue(d.strength > 0.3 + 0.05, "strength ${d.strength}")
        // now empty the stockpile and stop the lines: nothing more arrives
        d.strength = 0.3
        ger.stock.clear()
        ger.lines.forEach { it.factories = 0 }
        step(e, 6)
        assertEquals(0.3, d.strength, 1e-9)
        assertEquals("infantry_equipment", ger.shortage)
    }

    @Test
    fun saveAndRestoreKeepsTheWholeEconomy() {
        val e = fresh(); assumeTrue(e != null, "Game install not present; skipping"); e!!
        val ger = e.eco.eco("GER")!!
        val cheapest = e.data.techs.values.filter { e.eco.canResearch("GER", it.id) }.minByOrNull { it.cost }!!
        e.eco.startResearch("GER", cheapest.id)
        val st = e.eco.aggOf("GER")!!.states.first { e.eco.freeSlots(ger, it) > 0 }
        e.eco.startBuild("GER", st, "arms_factory")
        step(e, 45)
        val json = io.cwmobile.game.SaveData("GER", null, 1936, 3, 1, 0.0, emptyList(), null, 0, 1, military = io.cwmobile.military.MilitarySave(emptyMap(), emptyList(), null, e.eco.toSave())).toJson()
        val back = io.cwmobile.game.SaveData.fromJson(json)!!.military!!.economy!!
        val stock = HashMap(ger.stock); val pool = ger.manpower; val prog = ger.slots.first { it.tech != null }.progress
        val lines = ger.lines.map { Triple(it.equipment, it.factories, it.efficiency) }
        e.eco.reset(e.world)
        assertTrue(e.eco.eco("GER")!!.manpower != pool)
        e.eco.restore(back)
        val g2 = e.eco.eco("GER")!!
        assertEquals(pool, g2.manpower, 1e-6)
        assertEquals(prog, g2.slots.first { it.tech == cheapest.id }.progress, 1e-9)
        for ((k, v) in stock) assertEquals(v, g2.stockOf(k), 1e-6, k)
        assertEquals(lines, g2.lines.map { Triple(it.equipment, it.factories, it.efficiency) })
        assertEquals(1, g2.builds.size)
    }

    @Test
    fun aiCountriesRunTheSameEconomy() {
        val e = fresh(); assumeTrue(e != null, "Game install not present; skipping"); e!!
        val cze = e.eco.eco("CZE")!!
        val used0 = cze.used()
        step(e, 70)
        println("CZE after 70 days: lines ${cze.lines.map { it.equipment + "x" + it.factories }} research ${cze.slots.map { it.tech }} builds ${cze.builds.size} stock ${cze.stock.filter { it.value > 1 }.mapValues { it.value.toInt() }} pool ${cze.manpower.toInt()}")
        assertTrue(cze.used() >= used0)
        assertTrue(cze.used() == cze.mil || cze.mil == 0 || cze.lines.size >= EconomyAi.MAX_LINES, "AI uses its factories (${cze.used()} of ${cze.mil})")
        assertTrue(cze.slots.any { it.tech != null }, "AI research")
        assertTrue(cze.stock.values.sum() > 0.0, "AI stockpile")
        println("eco tick: ${e.eco.tickNanos / 1e6 / e.eco.ticks} ms avg, ${e.eco.maxTickNanos / 1e6} ms max over ${e.eco.ticks} days, ${e.eco.countries.size} countries")
    }

    @Test
    fun warWithEconomyShowsWhyTheAiDoesOrDoesNotAttack() {
        val e = fresh(); assumeTrue(e != null, "Game install not present; skipping"); e!!
        val log = ArrayList<String>()
        e.sim.logger = { log.add(it) }
        step(e, 20)
        e.sim.declareWar("GER", "CZE")
        step(e, 60)
        e.sim.logger = null
        val ai = e.sim.ai.stats
        println("AI stats: $ai")
        log.filter { it.startsWith("ai:") || it.contains("capitulated") }.forEach { println("log: $it") }
        val ger = e.eco.eco("GER")!!
        println("GER reinforcements took ${ger.drawnEquipment.toInt()} equipment, ${ger.drawnManpower.toInt()} men; CZE pool ${e.eco.eco("CZE")?.manpower?.toInt()}")
        assertTrue(ai.thinks > 0)
    }

    @Test
    fun aBorderScanThatRunsOutOfBudgetCarriesOnInTheNextSlices() {
        val e = fresh(); assumeTrue(e != null, "Game install not present; skipping"); e!!
        e.sim.ai.budgetNanos = 1L
        e.sim.declareWar("GER", "CZE")
        step(e, 3)
        assertTrue(e.sim.ai.stats.cutShort > 0, "the scan was cut short at least once")
        assertEquals(0, e.sim.ai.stats.attacks, "no orders while the scan is unfinished")
        e.sim.ai.budgetNanos = io.cwmobile.military.CountryAi.ORDER_BUDGET_NANOS
        step(e, 5)
        assertTrue(e.sim.ai.stats.thinks > 3)
        e.sim.ai.budgetNanos = io.cwmobile.military.CountryAi.ORDER_BUDGET_NANOS
    }

    @Test
    fun oldSavesWithoutAnEconomyStillLoad() {
        val json = """{"version":1,"tag":"GER","bookmark":null,"year":1936,"month":3,"day":1,"politicalPower":10.0,"completed":[],"currentFocus":null,"focusDays":0,"speed":3,"military":{"moved":[],"orders":[]}}"""
        val s = io.cwmobile.game.SaveData.fromJson(json)
        assertNotNull(s)
        assertEquals(null, s.military!!.economy)
        val e = fresh(); assumeTrue(e != null, "Game install not present; skipping"); e!!
        e.eco.restore(s.military!!.economy)  // a null economy save leaves the scenario start untouched
        assertTrue(e.eco.eco("GER")!!.lines.isNotEmpty())
    }

    @Test
    fun trainedDivisionsComeBackAfterALoadWithTheirStrength() {
        val e = fresh(); assumeTrue(e != null, "Game install not present; skipping"); e!!
        step(e, 40)
        val tpl = e.eco.templates("GER").first { e.world.needsOf(it).containsKey("infantry_equipment") }
        e.eco.recruit("GER", tpl.name, e.model.capitalProvince("GER")!!)
        step(e, Math.ceil(e.world.trainingDaysOf(tpl)).toInt() + 3)
        val d = e.world.divisions.first { it.created }
        d.strength = 0.77
        val warSave = e.sim.toSave()
        val save = e.eco.toSave()
        e.sim.reset(); e.eco.reset(e.world)
        assertTrue(e.world.divisions.none { it.created }, "a reset drops trained divisions")
        e.eco.restore(save)
        e.sim.restore(warSave)
        val back = e.world.divisions.first { it.created }
        assertEquals(d.id, back.id)
        assertEquals(0.77, back.strength, 1e-9)
        assertEquals(d.province, back.province)
    }

    @Test
    fun aPartlyEquippedTrainedDivisionKeepsItsStrengthAcrossALoadAndAFullOneToo() {
        val e = fresh(); assumeTrue(e != null, "Game install not present; skipping"); e!!
        val tpl = e.eco.templates("GER").first()
        val prov = e.model.capitalProvince("GER")!!
        val part = e.world.spawnNew("GER", tpl, prov, 0.4)
        val full = e.world.spawnNew("GER", tpl, prov, 0.4); full.strength = 1.0
        val warSave = e.sim.toSave(); val save = e.eco.toSave()
        e.sim.reset(); e.eco.reset(e.world)
        e.eco.restore(save); e.sim.restore(warSave)
        assertEquals(0.4, e.world.divisions.first { it.id == part.id }.strength, 1e-9)
        assertEquals(1.0, e.world.divisions.first { it.id == full.id }.strength, 1e-9)
    }

    @Test
    fun factoryCountsAreCurrentRightAfterALoadWithoutATick() {
        val e = fresh(); assumeTrue(e != null, "Game install not present; skipping"); e!!
        step(e, 5)
        val g = e.eco.eco("GER")!!
        val st = e.eco.aggOf("GER")!!.states.first { e.eco.freeSlots(g, it) > 0 }
        e.eco.startBuild("GER", st, "arms_factory")!!
        val before = g.mil
        step(e, 400)
        val milNow = g.mil
        val save = e.eco.toSave()
        e.eco.reset(e.world)
        assertEquals(before, e.eco.eco("GER")!!.mil)
        e.eco.restore(save)
        assertEquals(milNow, e.eco.eco("GER")!!.mil)
    }
}
