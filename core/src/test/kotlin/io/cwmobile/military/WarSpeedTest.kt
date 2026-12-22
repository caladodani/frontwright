package io.cwmobile.military

import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameData
import io.cwmobile.data.GameDate
import io.cwmobile.map.MapModel
import io.cwmobile.map.ProvinceMapCache
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.util.PriorityQueue
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The rules that keep the war simulation fast: country stamps, the route search, front slices, the frame budget and the supply blocks. */
class WarSpeedTest {
    private class W(val data: GameData, val model: MapModel, val world: MilitaryWorld, val orders: OrderManager, val sim: WarSim) { var day = 1000L }

    private fun build(date: GameDate = GameDate(1939, 8, 25), tags: List<String>? = listOf("GER", "POL", "FRA", "SOV")): W? {
        val root = DataRoot.fromSystemProperty()
        if (!root.isValid) return null
        val data = GameData(root)
        val map = ProvinceMapCache.loadOrBuild(root, data.provinces, null)
        val model = MapModel(data, map, date)
        val blocked = data.states.values.filter { it.impassable }.flatMap { it.provinces }.toSet()
        val graph = ProvinceGraph.build(root, data.provinces, map, null, blocked)
        val world = MilitaryWorld.create(root, graph, date, tags)
        val om = OrderManager(world)
        val sim = WarSim(world, om, model, WarBook(), WarSim.combatFor(root, world) { graph.terrainName(it) }, { "NONE" }, { graph.terrainName(it) }, { "P$it" }, { it })
        om.gate = { d, to -> sim.gate(d, to) }
        om.onArrive = { d, to -> sim.onArrive(d, to) }
        val w = W(data, model, world, om, sim)
        sim.dayProvider = { w.day }
        return w
    }

    @Test
    fun countryStampsMoveOnlyForCountriesThatTheChangeTouches() {
        val w = build(); assumeTrue(w != null, "Game install not present; skipping"); w!!
        val sim = w.sim
        assertTrue(sim.declareWar("GER", "POL"))
        val polProv = w.model.ownedProvinces("POL").first { w.world.graph.canEnter(it) && w.world.graph.landNeighbours(it).any { n -> w.model.controller(n) == "POL" } }
        val gerBefore = sim.stampOf("GER"); val polBefore = sim.stampOf("POL"); val sovBefore = sim.stampOf("SOV"); val fraBefore = sim.stampOf("FRA")
        // a German division walks into the Polish province: control changes
        val d = w.world.divisionsOf("GER").first()
        w.world.move(d, w.world.graph.landNeighbours(polProv).first { w.model.controller(it) == "POL" || true })
        sim.onArrive(d, polProv)
        assertEquals("GER", w.model.controller(polProv))
        assertNotEquals(gerBefore, sim.stampOf("GER"), "the new controller")
        assertNotEquals(polBefore, sim.stampOf("POL"), "the old controller")
        assertEquals(sovBefore, sim.stampOf("SOV"), "a country far from it does not notice")
        assertEquals(fraBefore, sim.stampOf("FRA"))
        // a war changes everything at once
        val g2 = sim.stampOf("FRA")
        sim.declareWar("SOV", "FRA")
        assertNotEquals(g2, sim.stampOf("FRA"))
    }

    @Test
    fun frameBudgetKeepsAnAdvanceShortAndReportsTheDaysItCovered() {
        val w = build(); assumeTrue(w != null, "Game install not present; skipping"); w!!
        val sim = w.sim
        sim.declareWar("GER", "POL")
        // no budget: the whole day is done
        val full = sim.advance(1.0)
        assertEquals(1.0, full, 1e-9)
        assertEquals(0.0, sim.backlogHours, 1e-9)
        // a budget of one nanosecond: one hour per call, the rest is owed
        sim.frameBudgetNanos = 1L
        val covered = sim.advance(1.0)
        assertTrue(covered < 0.5, "covered $covered of the day")
        assertTrue(sim.backlogHours > 10.0, "backlog ${sim.backlogHours}")
        // the backlog is capped, so the war cannot fall more than a day behind
        repeat(10) { sim.advance(1.0) }
        assertTrue(sim.backlogHours <= WarSim.MAX_BACKLOG_HOURS + 1e-9, "capped at ${sim.backlogHours}")
        // without a budget the calls catch up
        sim.frameBudgetNanos = 0L
        sim.advance(0.0001)
        assertEquals(0.0, sim.backlogHours, 1.0)
    }

    @Test
    fun routeSearchFindsPathsOfTheSameCostAsADijkstraReference() {
        val w = build(tags = listOf("GER")); assumeTrue(w != null, "Game install not present; skipping"); w!!
        val g = w.world.graph
        val land = (0 until g.size).filter { g.canEnter(it) }
        val rnd = java.util.Random(7)
        fun reference(from: Int, to: Int, allow: (Int) -> Boolean): Double? {
            val best = HashMap<Int, Double>(); val q = PriorityQueue<Pair<Double, Int>>(compareBy { it.first })
            best[from] = 0.0; q.add(0.0 to from)
            while (q.isNotEmpty()) {
                val (c, p) = q.poll()
                if (c > (best[p] ?: Double.MAX_VALUE)) continue
                if (p == to) return c
                for (e in g.edges(p)) {
                    if (e.kind != EdgeKind.LAND) continue
                    if (!g.canEnter(e.to) || !(e.to == from || allow(e.to))) continue
                    val nc = c + g.stepCost(p, e)
                    if (nc < (best[e.to] ?: Double.MAX_VALUE)) { best[e.to] = nc; q.add(nc to e.to) }
                }
            }
            return null
        }
        var checked = 0
        // Germany only: paths inside the German-controlled land, and paths over any land
        val own = { p: Int -> w.model.controller(p) == "GER" }
        repeat(60) {
            val a = land[rnd.nextInt(land.size)]; val b = land[rnd.nextInt(land.size)]
            for (allow in listOf<((Int) -> Boolean)?>(null, own)) {
                val ref = reference(a, b, allow ?: { true })
                val got = g.findLandPath(a, b, false, allow?.let { f -> { p: Int -> p == a || f(p) } })
                if (ref == null) assertEquals(null, got, "no route $a to $b") else {
                    assertTrue(got != null, "route $a to $b exists")
                    assertEquals(a, got!!.first()); assertEquals(b, got.last())
                    assertEquals(ref, g.pathCost(got, false), 1e-6, "same cost $a to $b")
                    checked++
                }
            }
        }
        assertTrue(checked > 20, "checked $checked routes")
    }

    @Test
    fun slicedFrontEqualsTheDirectComputationAndKeepsTheOldOneMeanwhile() {
        val w = build(); assumeTrue(w != null, "Game install not present; skipping"); w!!
        val sim = w.sim
        sim.declareWar("GER", "POL")
        val ctl = sim.armies
        val direct = Fronts.compute(w.model.ownedProvinces("GER").filter { w.model.controller(it) == "GER" } + w.model.occupiedBy("GER"), { w.model.controller(it) }, { w.world.graph.landNeighbours(it) }, setOf("POL")) { w.world.graph.canEnter(it) }
        val sync = ctl.frontOf("GER", setOf("POL"))
        assertEquals(direct.front.toList(), sync.front.toList())
        assertEquals(direct.targets.keys, sync.targets.keys)
        // a captured province: within the minimum age the old front is still used, after a sync request the new one
        val target = sync.targets.values.first().first()
        sim.onArrive(w.world.divisionsOf("GER").first().also { w.world.move(it, sync.front.first()) }, target)
        val stale = ctl.frontSlice("GER", setOf("POL"))
        assertTrue(stale != null)
        val fresh = ctl.frontOf("GER", setOf("POL"))
        assertEquals("GER", w.model.controller(target))
        assertTrue(fresh.targets.values.none { target in it.toList() }, "the captured province is no longer a target")
        assertTrue(target in fresh.front || w.world.graph.landNeighbours(target).none { w.model.controller(it) == "POL" }, "it is on the front when Polish land lies behind it")
    }

    @Test
    fun supplyBlocksGiveEveryDivisionExactlyOneStepADay() {
        val w = build(tags = listOf("GER", "POL")); assumeTrue(w != null, "Game install not present; skipping"); w!!
        val sim = w.sim
        val root = DataRoot.fromSystemProperty()
        sim.supply = SupplySystem(w.world.graph, w.model, SupplyDefines.load(root), RailNet.load(root), sim.wars, { "GER" }, { t -> sim.stampOf(t) })
        sim.ai.enabled = false
        sim.declareWar("GER", "POL")
        val divs = w.world.divisionsOf("GER")
        val grace = sim.supply!!.defs.graceHours
        for (d in divs) d.supplyStock = 0.0
        // 24 hours: one full day of the block schedule
        repeat(24) { sim.tickHour() }
        // a fully supplied division refills its stock by 24 hours a day; several steps would give 48 or more (capped by the grace)
        val fed = divs.filter { it.supplyLevel >= 0.99 }
        assertTrue(fed.isNotEmpty())
        for (d in fed) assertEquals(Math.min(grace, 24.0), d.supplyStock, 1e-6, "one step a day for ${d.name}")
    }

    @Test
    fun theLoserOfAConferenceCountryDoesNotKeepOldFrontCaches() {
        // after a peace the stamps of every country move (settlePeace bumps all), so cached fronts and own-land labels are rebuilt
        val w = build(); assumeTrue(w != null, "Game install not present; skipping"); w!!
        val before = w.sim.stampOf("SOV")
        w.sim.settlePeace("POL", listOf("GER"), emptyMap())
        assertNotEquals(before, w.sim.stampOf("SOV"))
    }
}
