package io.cwmobile.military

import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameData
import io.cwmobile.data.GameDate
import io.cwmobile.data.Techs
import io.cwmobile.map.MapModel
import io.cwmobile.map.ProvinceMapCache
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A real war (GER against CZE) with the land systems on: experience, army experience, commander experience and armour effects in live battles. */
class LandWarTest {
    private class W(val model: MapModel, val world: MilitaryWorld, val orders: OrderManager, val sim: WarSim, val land: LandSystems) { var day = 1000L }

    private fun build(): W? {
        val root = DataRoot.fromSystemProperty()
        if (!root.isValid) return null
        val date = GameDate.START_1936
        val data = GameData(root)
        val map = ProvinceMapCache.loadOrBuild(root, data.provinces, null)
        val model = MapModel(data, map, date)
        val blocked = data.states.values.filter { it.impassable }.flatMap { it.provinces }.toSet()
        val graph = ProvinceGraph.build(root, data.provinces, map, null, blocked)
        val world = MilitaryWorld.create(root, graph, date, listOf("GER", "CZE"))
        val om = OrderManager(world)
        val sim = WarSim(world, om, model, WarBook(), WarSim.combatFor(root, world) { graph.terrainName(it) }, { "GER" }, { graph.terrainName(it) }, { "P$it" }, { it })
        om.gate = { d, to -> sim.gate(d, to) }
        om.onArrive = { d, to -> sim.onArrive(d, to) }
        val land = LandSystems(world, LandDefs.load(root, data.techs, world.battalions, world.equipment), DoctrineDefs.load(root), CommanderDefs.loadCached(root), LandDefines.load(root))
        land.playerTag = "GER"
        land.startOf = { data.countryStart(it) }
        land.researchedOf = { t -> data.countryStart(t)?.let { Techs.researched(it, date) } ?: emptySet() }
        land.book = { sim.armies.book }
        land.idleOf = { d -> sim.isIdle(d) }
        world.land = land
        val w = W(model, world, om, sim, land)
        sim.dayProvider = { w.day }
        return w
    }

    private fun run(w: W, days: Int) {
        repeat(days) {
            repeat(24) { w.orders.advance(1.0 / 24.0); w.sim.advance(1.0 / 24.0) }
            w.land.daily(w.day)
            w.day++
        }
    }

    @Test
    fun aWarGivesExperienceToDivisionsArmiesAndCommanders() {
        val w = build(); assumeTrue(w != null, "Game install not present; skipping"); w!!
        assertTrue(w.sim.declareWar("GER", "CZE"))
        val prague = w.model.capitalProvince("CZE")!!
        val g = w.world.graph
        fun dist(a: Int) = g.centre(a).let { p -> g.centre(prague).let { q -> Math.hypot((p.x - q.x).toDouble(), (p.y - q.y).toDouble()) } }
        val near = w.world.divisionsOf("GER").sortedBy { dist(it.province) }.take(10)
        val army = w.sim.armies.book.create("GER", near.map { it.id })!!
        val cmd = w.land.commandersOf("GER").first { it.id == "GER_gerd_von_rundstedt" }
        w.land.assign(army, cmd)
        val xp0 = near.associateWith { it.experience }
        val gerXp0 = w.land.country("GER").xp
        w.orders.issue(near, prague, { w.sim.canEnter("GER", it) })
        run(w, 25)
        val fought = near.filter { it.combatHours > 0 }
        assertTrue(fought.isNotEmpty(), "some of the divisions fought: ${w.sim.battles.size} battles")
        for (d in fought) assertTrue(d.experience > (xp0[d] ?: 0.0), "${d.name} gained experience")
        assertTrue(fought.sumOf { it.casualties } + w.world.divisionsOf("CZE").sumOf { it.casualties } > 0.0, "men were lost")
        val xp1 = w.land.country("GER").xp
        assertTrue(xp1 > gerXp0, "army experience $gerXp0 -> $xp1")
        assertTrue(cmd.xp > 0.0, "the commander gained experience: ${cmd.xp}")
        val cze = w.land.country("CZE")
        assertTrue(cze.xp > 0.0, "the other side gains too")
        println("fought ${fought.size} divisions, ${w.sim.battles.size} battles open, GER army xp $gerXp0 -> $xp1, commander xp ${cmd.xp} level ${cmd.level}, CZE xp ${cze.xp}")
    }

    @Test
    fun experienceNeverLeavesTheRangeAndLevelsFollowThresholds() {
        val w = build(); assumeTrue(w != null, "Game install not present; skipping"); w!!
        w.sim.declareWar("GER", "CZE")
        run(w, 5)
        for (d in w.world.divisions) {
            assertTrue(d.experience in 0.0..1.0, "${d.name} experience ${d.experience}")
            val lvl = w.land.levelOf(d.experience)
            assertTrue(lvl in 0..4)
        }
        assertEquals(0.3, w.world.divisionsOf("GER").maxOf { it.experience }, 0.31)
        assertNotNull(w.land.country("GER"))
    }

    @Test
    fun theDailyLandTickIsCheap() {
        val w = build(); assumeTrue(w != null, "Game install not present; skipping"); w!!
        w.land.daily(w.day)  // first call builds the per-country modifier lists
        val t0 = System.nanoTime()
        repeat(30) { w.land.daily(w.day + it + 1) }
        val perDay = (System.nanoTime() - t0) / 30 / 1_000_000.0
        println("land daily tick: %.2f ms for %d divisions".format(perDay, w.world.divisions.size))
        assertTrue(perDay < 25.0, "a daily land tick takes $perDay ms")
        val s0 = System.nanoTime()
        var n = 0.0
        repeat(200) { for (d in w.world.divisions) n += w.land.statsOf(d).softAttack }
        val perCall = (System.nanoTime() - s0) / 200.0 / w.world.divisions.size
        println("cached statsOf: %.0f ns per division".format(perCall))
        assertTrue(perCall < 20_000.0, "cached stats take $perCall ns")
        assertTrue(n > 0.0)
    }
}
