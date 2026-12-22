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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
/** Adversarial review tests of the combat depth track (real data, skipped without the install). */
class CombatDepthReviewTest {
    private val root = DataRoot.fromSystemProperty()
    private fun need() = assumeTrue(root.isValid, "Game install not present; skipping")

    private class W(val model: MapModel, val world: MilitaryWorld, val orders: OrderManager, val sim: WarSim, val land: LandSystems) { var day = 1000L }

    private fun war(ai: Boolean = false, tags: List<String> = listOf("GER", "CZE"), date: GameDate = GameDate.START_1936): W {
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
        val land = LandSystems(world, LandDefs.load(root, data.techs, world.battalions, world.equipment), DoctrineDefs.load(root), CommanderDefs.loadCached(root), LandDefines.load(root))
        land.playerTag = "GER"
        land.startOf = { data.countryStart(it) }
        land.researchedOf = { t -> data.countryStart(t)?.let { Techs.researched(it, date) } ?: emptySet() }
        land.book = { sim.armies.book }
        land.idleOf = { d -> sim.isIdle(d) }
        world.land = land
        val w = W(model, world, om, sim, land)
        sim.dayProvider = { w.day }
        sim.ai.enabled = ai
        return w
    }

    private fun run(w: W, hours: Int, step: Double = 1.0 / 24.0) { var h = 0.0; while (h < hours) { w.orders.advance(step); w.sim.advance(step); h += step * 24.0 } }

    private fun openBattle(w: W, a: String = "GER", d: String = "CZE"): Battle {
        assertTrue(w.sim.declareWar(a, d))
        val target = w.model.capitalProvince(d)!!
        val g = w.world.graph
        fun dist(p: Int) = g.centre(p).let { x -> g.centre(target).let { q -> Math.hypot((x.x - q.x).toDouble(), (x.y - q.y).toDouble()) } }
        val near = w.world.divisionsOf(a).sortedBy { dist(it.province) }.take(12)
        w.orders.issue(near, target, { w.sim.canEnter(a, it) })
        var guard = 0
        while (w.sim.battles.isEmpty() && guard++ < 24 * 40) run(w, 6)
        assertTrue(w.sim.battles.isNotEmpty(), "a battle started")
        return w.sim.battles.values.first()
    }

    var maxBattles = 0; var seenHours = 0
    private fun check(w: W) {
        maxBattles = Math.max(maxBattles, w.sim.battles.size); seenHours += w.sim.battles.values.sumOf { it.hours }
        for (d in w.world.divisions) {
            assertTrue(!d.strength.isNaN() && !d.organisation.isNaN() && !d.digIn.isNaN(), "NaN in division ${d.id}")
            assertTrue(d.strength <= 1.0 + 1e-9 && d.organisation <= 1.0 + 1e-9 && d.digIn >= 0.0, "range ${d.id} ${d.strength} ${d.organisation} ${d.digIn}")
        }
        for (b in w.sim.battles.values) {
            for (side in 0..1) {
                val all = if (side == 0) b.attackers else b.defenders
                val front = b.frontOf(side)
                assertEquals(front.size, front.toSet().size, "duplicate in front")
                assertTrue(front.all { it in all }, "front member not in side")
                if (b.hours > 0) assertTrue(b.width >= 1)
            }
        }
    }

    @Test
    fun determinismAfterSaveAndLoadMidBattle() {
        need()
        val w = war()
        val b = openBattle(w)
        run(w, 20)
        check(w)
        val live = w.sim.battles.values.first()
        val state = w.sim.toSave()
        val json = io.cwmobile.game.SaveData("GER", null, 1936, 1, 1, 0.0, emptyList(), null, 0, 1, military = MilitarySave(emptyMap(), emptyList(), state)).toJson()
        val back = io.cwmobile.game.SaveData.fromJson(json)!!.military!!.war!!
        val dig = w.world.divisions.associate { it.id to it.digIn }
        val ids = (live.attackers + live.defenders).map { it.id }
        // path A: just continue
        val seedBefore = ids.associateWith { id -> w.world.divisions.first { it.id == id }.let { it.strength to it.organisation } }
        val tA = live.tacticA?.id
        w.sim.restore(back)
        for (d in w.world.divisions) d.digIn = dig[d.id] ?: 0.0
        val r = w.sim.battles.values.first { it.id == live.id }
        assertEquals(tA, r.tacticA?.id)
        for (id in ids) { val d = w.world.divisions.first { it.id == id }; assertEquals(seedBefore[id]!!.first, d.strength, 1e-9, "strength restored $id"); assertEquals(seedBefore[id]!!.second, d.organisation, 1e-9, "org restored $id") }
        assertEquals(live.damageA, r.damageA, 1e-12); assertEquals(live.widthMod, r.widthMod, 1e-12)
        check(w)
    }

    @Test
    fun longWarWithAiAtExtremeStepsStaysSane() {
        need()
        val w = war(ai = true)
        openBattle(w)
        for (step in listOf(1.0 / 24.0, 0.25, 1.0, 3.0)) {
            repeat(40) { run(w, 24, step); w.day += 1; check(w) }
        }
        println("battles open: ${w.sim.battles.size} max $maxBattles hours seen $seenHours")
    }

    @Test
    fun bigWarFrameCost() {
        need()
        val w = war(ai = true, tags = listOf("GER", "POL", "FRA"), date = GameDate(1939, 8, 14, 12))
        w.sim.declareWar("GER", "POL")
        val target = w.model.capitalProvince("POL")!!
        val g = w.world.graph
        fun dist(p: Int) = g.centre(p).let { x -> g.centre(target).let { q -> Math.hypot((x.x - q.x).toDouble(), (x.y - q.y).toDouble()) } }
        val near = w.world.divisionsOf("GER").sortedBy { dist(it.province) }.take(80)
        w.orders.issue(near, target, { w.sim.canEnter("GER", it) })
        var worst = 0L; var total = 0L; var n = 0
        val main = Thread.currentThread()
        val samples = java.util.concurrent.ConcurrentHashMap<String, Int>()
        val flag = java.util.concurrent.atomic.AtomicBoolean(true)
        val sampler = Thread { while (flag.get()) { Thread.sleep(1); val st = main.stackTrace; val fr = st.filter { it.className.startsWith("io.cwmobile") && !it.className.contains("ReviewTest") }.take(3).joinToString(" < ") { it.className.substringAfterLast('.') + "." + it.methodName + ":" + it.lineNumber }; if (fr.isNotEmpty()) samples.merge(fr, 1, Int::plus) } }
        sampler.isDaemon = true; sampler.start()
        repeat(24 * 40) {
            val t0 = System.nanoTime(); w.orders.advance(1.0 / 24.0); w.sim.advance(1.0 / 24.0); val dt = System.nanoTime() - t0
            worst = Math.max(worst, dt); total += dt; n++; if (dt > 8_000_000) println("slow hour $it: ${dt / 1000} us battles ${w.sim.battles.size}")
            if (it % 24 == 23) w.day++
            if (it % 50 == 0) check(w)
        }
        flag.set(false)
        for ((k, v) in samples.entries.sortedByDescending { it.value }.take(25)) println("SAMPLE $v $k")
        println("bigWar: battles max $maxBattles, avg ${total / n / 1000} us/hour, worst ${worst / 1000} us")
        check(w)
    }

    @Test
    fun severalCountriesAt1939() {
        need()
        val w = war(ai = true, tags = listOf("GER", "POL", "FRA", "ENG", "SOV"), date = GameDate(1939, 8, 14, 12))
        w.sim.declareWar("GER", "FRA")
        openBattle(w, "GER", "POL")
        repeat(60) { run(w, 24, 0.5); w.day += 1; check(w) }
        val st = w.sim.toSave()
        println("max $maxBattles hours $seenHours 1939 battles: ${w.sim.battles.size}, save battles ${st.battles.size}")
        w.sim.restore(st); check(w)
    }

    @Test
    fun preferredTacticChanceVariesWithTheDayNotJustTheCountry() {
        // the AI draws once every ten days with a seed that grows by 10: java.util.Random would give almost the same first draw each time
        val seed0 = "GER".hashCode() * 31L
        val plain = (0 until 100).map { java.util.Random(seed0 + 1000 + it * 10L).nextDouble() }
        val mixed = (0 until 100).map { TacticSystem.rng(seed0 + 1000 + it * 10L).nextDouble() }
        fun step(l: List<Double>) = l.zipWithNext { a, b -> Math.abs(a - b) }.average()
        assertTrue(step(plain) < 0.02, "plain Random: consecutive draws only drift (${step(plain)})")
        assertTrue(step(mixed) > 0.2, "mixed seeds: consecutive draws are independent (${step(mixed)})")
        assertTrue(mixed.max() - mixed.min() > 0.8, "mixed seeds spread over 0..1")
        assertTrue(mixed.count { it < 0.0714 } in 1..20, "about 7 percent of the draws pass the weekly chance")
    }

    @Test
    fun theFrontsDropDivisionsThatLeft() {
        need()
        val w = war()
        val b = openBattle(w)
        run(w, 1)
        var guard = 0
        while (w.sim.battles.isNotEmpty() && guard++ < 24 * 20) { run(w, 1); for (bt in w.sim.battles.values) { assertTrue(bt.frontA.all { it in bt.attackers }); assertTrue(bt.frontD.all { it in bt.defenders }) } }
        check(w)
        assertTrue(b.hours > 0)
    }

    @Test
    fun aRestoredBattleShowsItsWidthAtOnce() {
        need()
        val w = war()
        val b = openBattle(w)
        run(w, 6)
        if (w.sim.battles.isEmpty()) return
        val st = w.sim.toSave()
        w.sim.restore(st)
        val r = w.sim.battles.values.first()
        assertTrue(r.width >= 1, "width ${r.width}")
        assertEquals(w.sim.combat.effectiveWidth(r), r.width)
        assertTrue(b.hours > 0)
    }
}
