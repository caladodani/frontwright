package io.cwmobile.military

import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameData
import io.cwmobile.data.GameDate
import io.cwmobile.map.MapModel
import io.cwmobile.map.ProvinceMapCache
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

/**
 * Profile of the war simulation with many AI wars at once (the 1939 world: GER+ITA+SLO against POL+ENG+FRA, SOV against FIN and POL, JAP against CHI,
 * ITA against ALB). Prints the cost per game day and the profile lines of the simulation; the days default to 40 (set CW_PERF_DAYS for a longer run).
 * The assertions are loose (they only catch a collapse), the numbers are what counts.
 */
class WarPerfTest {
    private class W(val data: GameData, val model: MapModel, val world: MilitaryWorld, val orders: OrderManager, val sim: WarSim, val log: MutableList<String>) { var day = 1000L }

    private fun build(date: GameDate): W? {
        val root = DataRoot.fromSystemProperty()
        if (!root.isValid) return null
        val data = GameData(root)
        val map = ProvinceMapCache.loadOrBuild(root, data.provinces, null)
        val model = MapModel(data, map, date)
        val blocked = data.states.values.filter { it.impassable }.flatMap { it.provinces }.toSet()
        val graph = ProvinceGraph.build(root, data.provinces, map, null, blocked)
        graph.warm()
        val world = MilitaryWorld.create(root, graph, date, null)
        val om = OrderManager(world)
        val log = ArrayList<String>()
        val sim = WarSim(world, om, model, WarBook(), WarSim.combatFor(root, world) { graph.terrainName(it) }, { "NONE" }, { graph.terrainName(it) }, { "P$it" }, { it })
        sim.supply = SupplySystem(graph, model, SupplyDefines.load(root), RailNet.load(root), sim.wars, { "NONE" }, { t -> sim.stampOf(t) })
        om.gate = { d, to -> sim.gate(d, to) }
        om.onArrive = { d, to -> sim.onArrive(d, to) }
        sim.logger = { log.add(it) }
        val w = W(data, model, world, om, sim, log)
        sim.dayProvider = { w.day }
        return w
    }

    @Test
    fun manyAiWarsKeepTheHourlyStepShort() {
        val w = build(GameDate(1939, 8, 25)); assumeTrue(w != null, "Game install not present; skipping"); w!!
        val sim = w.sim
        fun war(a: String, d: String, aSide: List<String> = emptyList(), dSide: List<String> = emptyList()) {
            val ok = sim.declareWar(a, d)
            val war = sim.wars.wars.lastOrNull { it.attacker == a && it.defender == d }
            if (ok && war != null) { for (x in aSide) sim.joinWar(x, war, true); for (x in dSide) sim.joinWar(x, war, false) }
        }
        war("GER", "POL", listOf("ITA", "SLO"), listOf("ENG", "FRA"))
        war("SOV", "POL")
        war("SOV", "FIN")
        war("JAP", "CHI")
        war("ITA", "ALB")
        println("PERF wars: " + sim.wars.wars.joinToString { "${it.attacker}+${it.attackers.size - 1} v ${it.defender}+${it.defenders.size - 1}" } + "; divisions ${w.world.divisions.size}")
        val cpu = java.lang.management.ManagementFactory.getThreadMXBean()
        val days = System.getenv("CW_PERF_DAYS")?.toIntOrNull() ?: 40
        var worst = 0L; var total = 0L; var hours = 0
        val dayCost = ArrayList<Long>()
        for (day in 1..days) {
            var dayNs = 0L
            repeat(24) {
                val t = cpu.currentThreadCpuTime; w.orders.advance(1.0 / 24.0); sim.advance(1.0 / 24.0)
                val e = cpu.currentThreadCpuTime - t; total += e; dayNs += e; hours++; if (e > worst) worst = e
            }
            dayCost.add(dayNs); w.day++
        }
        val sorted = dayCost.sorted()
        println("PERF $days days: avg hour ${total / hours / 1_000_000.0} ms, worst hour ${worst / 1_000_000.0} ms, avg day ${total / days / 1_000_000.0} ms, worst day ${sorted.last() / 1_000_000.0} ms, p90 day ${sorted[(sorted.size * 0.9).toInt().coerceAtMost(sorted.size - 1)] / 1_000_000.0} ms")
        val gr = w.world.graph
        println("PERF paths: ${gr.searches} searches (${gr.failedSearches} failed), ${gr.searchNanos / 1_000_000} ms, ${gr.searchExpanded} nodes expanded, worst ${gr.searchWorstNanos / 1000} us with ${gr.searchWorstExpanded} nodes (${gr.searchWorstFrom} to ${gr.searchWorstTo})")
        val ac = sim.armies
        println("PERF army steps: ${ac.stepCount}, avg ${if (ac.stepCount > 0) ac.stepNanos / ac.stepCount / 1000 else 0} us, worst ${ac.stepWorst / 1_000_000.0} ms")
        println("PERF armies ${sim.armies.book.armies.size}, battles ${sim.battles.size}, wars ${sim.wars.wars.size}, capitulated ${sim.wars.capitulated}")
        w.log.filter { it.startsWith("armies: slow") }.take(12).forEach { println("PERFSLOW $it") }
        w.log.filter { it.startsWith("armies") || it.startsWith("ai time") }.takeLast(8).forEach { println("PERFLOG $it") }
        assertTrue(worst < 2_000_000_000L, "an hourly step took ${worst / 1_000_000} ms")
    }
}
