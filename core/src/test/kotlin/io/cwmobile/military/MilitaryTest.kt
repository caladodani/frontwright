package io.cwmobile.military

import io.cwmobile.data.CountryHistory
import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameData
import io.cwmobile.data.GameDate
import io.cwmobile.map.ProvinceMapCache
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Tests on the user's real data (CW_DATA_ROOT / -Pcw.dataRoot); each skips when it is absent. */
class MilitaryTest {

    private class Fixture(val data: GameData, val graph: ProvinceGraph, val world: MilitaryWorld, val height: Int)

    companion object {
        private val root = DataRoot.fromSystemProperty()
        private val fixture: Fixture? by lazy {
            if (!root.isValid) null else {
                val data = GameData(root)
                val map = ProvinceMapCache.loadOrBuild(root, data.provinces, null)
                val blocked = data.states.values.filter { it.impassable }.flatMap { it.provinces }.toSet()
                val graph = ProvinceGraph.build(root, data.provinces, map, null, blocked)
                val world = MilitaryWorld.create(root, graph, GameDate.START_1936, listOf("GER", "FRA", "SOV"))
                Fixture(data, graph, world, map.height)
            }
        }
    }

    private fun fx(): Fixture {
        assumeTrue(root.isValid, "Game install not present; skipping")
        return fixture!!
    }

    @Test
    fun germany1936HasItsDivisionsAndTemplates() {
        val f = fx()
        val ger = f.world.divisionsOf("GER")
        assertEquals(30, ger.size, "GER 1936 division count")
        val oob = assertNotNull(f.world.oob("GER"))
        assertEquals("GER_1936_nsb", oob.landFiles.single())
        assertNotNull(oob.template("Infanterie-Division"))
        assertNotNull(oob.template("Panzer-Division"))
        assertTrue(oob.fleets.isNotEmpty(), "naval OOB recorded")
        assertTrue(oob.airBases.isNotEmpty(), "air OOB recorded")
        assertTrue(ger.any { it.officer != null })
    }

    @Test
    fun oobSelectionFollowsBookmarkDate() {
        val f = fx()
        assertEquals("GER_1936_nsb", OobLoader.refs(root, "GER", GameDate.START_1936).land)
        assertEquals("GER_1939_nsb", OobLoader.refs(root, "GER", GameDate(1939, 8, 14)).land)
        // without the DLC the plain files are chosen
        assertEquals("GER_1936", OobLoader.refs(root, "GER", GameDate.START_1936) { false }.land)
        val o39 = OobLoader.load(root, "GER", GameDate(1939, 8, 14))
        assertNotNull(o39)
        assertTrue(o39.divisions.size > 30, "1939 Germany fields more divisions")
        assertTrue(f.world.divisionsOf("GER").isNotEmpty())
    }

    @Test
    fun allStartingDivisionsStandOnValidLandProvinces() {
        val f = fx()
        assertTrue(f.world.divisions.size > 100)
        assertTrue(f.world.invalidLocations.isEmpty(), "invalid: " + f.world.invalidLocations.take(5))
    }

    @Test
    fun templateStatsAreSane() {
        val f = fx()
        val inf = f.world.statsOf(f.world.oob("GER")!!.template("Infanterie-Division")!!)
        assertEquals(9, inf.battalions)
        assertEquals(2, inf.supportCompanies)
        assertTrue(inf.unknownUnits.isEmpty(), "unknown: ${inf.unknownUnits}")
        assertEquals(18, inf.combatWidth)
        assertTrue(inf.maxStrength > 200, "hp ${inf.maxStrength}")
        assertEquals(4.0, inf.speedKmh, 0.01)
        assertTrue(inf.softAttack > 0 && inf.defense > 0 && inf.breakthrough > 0)
        val pz = f.world.statsOf(f.world.oob("GER")!!.template("Panzer-Division")!!)
        assertTrue(pz.speedKmh > inf.speedKmh, "armoured division is faster")
        assertTrue(pz.armor > 0)
        println("INF: $inf\nPZ: $pz")
    }

    @Test
    fun unitStackPositionsMatchTheirProvince() {
        val f = fx()
        val map = ProvinceMapCache.loadOrBuild(root, f.data.provinces, null)
        var ok = 0; var total = 0
        for (d in f.data.provinces) {
            if (!d.isLand) continue
            val p = f.graph.stacks?.slot(d.id, 0) ?: continue
            total++
            val x = p.x.toInt().coerceIn(0, map.width - 1); val y = p.y.toInt().coerceIn(0, map.height - 1)
            if (map.at(x, y) == d.id) ok++
        }
        assertTrue(total > 5000)
        assertTrue(ok.toDouble() / total > 0.9, "only $ok of $total stack centres lie inside their province")
    }

    @Test
    fun berlinToParisByLand() {
        val f = fx()
        fun capitalProvince(tag: String): Int {
            val st = f.data.countryStart(tag)!!.capital!!
            return f.data.states[st]!!.victoryPoints.maxByOrNull { it.value }!!.key
        }
        val berlin = capitalProvince("GER"); val paris = capitalProvince("FRA")
        assertTrue(f.graph.isLand(berlin) && f.graph.isLand(paris))
        val path = assertNotNull(f.graph.findLandPath(berlin, paris), "no land path Berlin->Paris")
        assertEquals(berlin, path.first()); assertEquals(paris, path.last())
        for (i in 0 until path.size - 1) assertTrue(f.graph.landNeighbours(path[i]).contains(path[i + 1]))
        println("Berlin $berlin -> Paris $paris: ${path.size} provinces, cost ${f.graph.pathCost(path).toInt()}")
    }

    @Test
    fun islandNeedsAnAdjacency() {
        val f = fx()
        // Sicily (4159) and Calabria (9990) are linked only by a `sea` row in map/adjacencies.csv.
        assertTrue(f.graph.isLand(4159) && f.graph.isLand(9990))
        assertNull(f.graph.findLandPath(4159, 9990, allowStraits = false), "Sicily must not reach the mainland on foot")
        val viaStrait = f.graph.findLandPath(4159, 9990, allowStraits = true)
        assertNotNull(viaStrait)
        assertEquals(listOf(4159, 9990), viaStrait)
        // Sardinia <-> Corsica
        assertNull(f.graph.findLandPath(6891, 3838, false))
        assertNotNull(f.graph.findLandPath(6891, 3838, true))
    }

    @Test
    fun impassableAdjacencyCutsPixelNeighbours() {
        val f = fx()
        assertTrue(f.graph.impassableCuts > 50)
        // 10825 / 1991 are a Himalayas row: no direct land edge even if pixels touch
        assertTrue(1991 !in f.graph.landNeighbours(10825))
        assertTrue(f.graph.straitEdges > 50 && f.graph.canalEdges >= 3)
    }

    @Test
    fun terrainMovementCostsComeFromCommonTerrain() {
        val f = fx()
        assertEquals(2.0, f.graph.terrain["mountain"]!!.movementCost, 0.001)
        assertEquals(1.0, f.graph.terrain["plains"]!!.movementCost, 0.001)
        assertTrue(f.graph.terrain["ocean"]!!.isWater)
    }

    @Test
    fun divisionNamesResolve() {
        val f = fx()
        val names = f.world.divisionsOf("GER").map { it.name }
        assertTrue(names.none { it.isBlank() })
        println(names.take(8)); assertTrue(names.none { "%d" in it })
    }

    @Test
    fun divisionWalksAlongAPathAndArrives() {
        val f = fx()
        val d = f.world.divisionsOf("GER").first()
        val target = f.graph.landNeighbours(d.province).first { f.graph.canEnter(it) }
        val start = d.province
        val om = OrderManager(f.world)
        assertEquals(1, om.issue(listOf(d), target, { true }))
        assertTrue(om.isMoving(d.id))
        om.advance(0.01)
        assertEquals(start, d.province, "still in the first province early on")
        val eta = om.etaDays(om.orders[d.id]!!)
        assertTrue(eta > 0.0)
        val arrived = om.advance(eta + 1.0)
        assertEquals(target, d.province)
        assertTrue(arrived.contains(d) && !om.isMoving(d.id))
        // restore from a saved order mid-leg
        om.issue(listOf(d), start, { true })
        om.advance(0.02)
        val saved = om.toSaved()
        val om2 = OrderManager(f.world)
        om2.restore(saved)
        assertEquals(1, om2.orders.size)
        f.world.move(d, start) // leave the shared fixture as it was
    }

    @Test
    fun cancelStopsAtTheNearestProvinceAtAnyPointOfALeg() {
        val f = fx()
        val d = f.world.divisionsOf("GER").first()
        val start = d.province
        val target = f.graph.landNeighbours(start).first { f.graph.canEnter(it) }
        for (frac in listOf(0.2, 0.45, 0.7, 0.95)) {
            val om = OrderManager(f.world)
            om.issue(listOf(d), target, { true })
            val total = om.etaDays(om.orders[d.id]!!)
            om.advance(total * frac)
            assertEquals(start, d.province, "still listed in the start province mid-leg (frac $frac)")
            assertTrue(om.cancel(d.id))
            val o = om.orders[d.id]
            assertNotNull(o, "an order remains to finish the move to a province")
            val (a, b) = om.between(o, d)
            assertEquals(start, a)
            assertEquals(target, b)
            // the walk back (first half) or the rest of the leg (second half) never takes longer than the whole leg
            assertTrue(om.etaDays(o) <= total + 1e-6, "eta ${om.etaDays(o)} total $total frac $frac")
            // the remaining time is the distance to the NEAREST province: short for frac 0.2 (back) and 0.95 (forward)
            if (frac < 0.5) assertTrue(om.etaDays(o) < total * 0.5 + 1e-6) else assertTrue(om.etaDays(o) < total * 0.5 + 1e-6)
            om.advance(om.etaDays(o) + 0.01)
            assertTrue(!om.isMoving(d.id))
            val expected = if (frac < 0.5) start else target
            assertEquals(expected, d.province, "stopped at the nearest province (frac $frac)")
            f.world.move(d, start)
        }
        // cancel before any progress just removes the order; a restored reversed order is accepted
        val om = OrderManager(f.world)
        om.issue(listOf(d), target, { true })
        assertTrue(om.cancel(d.id)); assertTrue(!om.isMoving(d.id))
        om.issue(listOf(d), target, { true })
        om.advance(om.etaDays(om.orders[d.id]!!) * 0.2)
        om.cancel(d.id)
        val om2 = OrderManager(f.world); om2.restore(om.toSaved())
        assertEquals(1, om2.orders.size, "a reversed order survives a save")
        f.world.move(d, start)
    }

    @Test
    fun corruptOobCacheIsIgnoredNotFatal() {
        val dir = java.nio.file.Files.createTempDirectory("cwoobbad").toFile()
        try {
            val f = java.io.File(dir, "x.bin")
            val w = OrderOfBattle("AAA", listOf("a.txt"), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
            OobCache.write(f, 7L, listOf("AAA" to w, "BBB" to null))
            assertEquals(1, OobCache.read(f, 7L)!!.size)
            assertNull(OobCache.read(f, 8L))
            val bytes = f.readBytes()
            for (cut in listOf(0, 3, 10, bytes.size / 2, bytes.size - 1)) { f.writeBytes(bytes.copyOf(cut)); assertNull(OobCache.read(f, 7L), "truncated at $cut") }
            val big = bytes.copyOf(); big[16] = 0x7f; big[17] = 0x7f // absurd tag count
            f.writeBytes(big); assertNull(OobCache.read(f, 7L))
            assertNull(OobCache.read(java.io.File(dir, "missing.bin"), 7L))
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun preloadedOobCacheRoundTripsAndInvalidates() {
        val f = fx()
        val dir = java.nio.file.Files.createTempDirectory("cwoob").toFile()
        try {
            val a = MilitaryWorld.preload(root, GameDate.START_1936, null, dir, landOnly = true)
            val cache = java.io.File(dir, "oob_land_v1.bin")
            assertTrue(cache.isFile)
            val b = MilitaryWorld.preload(root, GameDate.START_1936, null, dir, landOnly = true)
            val da = a.oobs.sumOf { it.second?.divisions?.size ?: 0 }
            val db = b.oobs.sumOf { it.second?.divisions?.size ?: 0 }
            assertEquals(da, db); assertTrue(da > 700)
            val ga = a.oobs.first { it.first == "GER" }.second!!; val gb = b.oobs.first { it.first == "GER" }.second!!
            assertEquals(ga.templates.map { it.name }, gb.templates.map { it.name })
            assertEquals(ga.divisions.map { it.location }, gb.divisions.map { it.location })
            // another date has another key
            assertTrue(OobCache.fingerprint(root, GameDate.START_1936) != OobCache.fingerprint(root, GameDate(1939, 8, 14)))
            assertNull(OobCache.read(cache, 12345L))
            f.graph.size
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun unitStacksCacheRoundTripsAndInvalidates() {
        val dir = java.nio.file.Files.createTempDirectory("cwus").toFile()
        try {
            val f = java.io.File(dir, "unitstacks.txt")
            f.writeText(listOf("1;0;100.5;9.0;200.0;0.0;0", "1;1;110.0;9.0;210.0;0.5;0", "2;0;5.0;9.0;6.0;0.0;0", "2;11;1.0;9.0;1.0;0.0;0").joinToString(System.lineSeparator(), postfix = System.lineSeparator()))
            val cache = java.io.File(dir, "cache")
            val a = UnitStackPositions.loadCached(f, 4, 1000, cache)
            assertTrue(java.io.File(cache, "unitstacks_v1.bin").isFile)
            val b = UnitStackPositions.loadCached(f, 4, 1000, cache)
            for (slot in 0..2) assertEquals(a.slot(1, slot)?.x, b.slot(1, slot)?.x)
            assertEquals(100.5f, b.slot(1, 0)!!.x); assertEquals(800f, b.slot(1, 0)!!.y)
            assertNull(b.slot(2, 11), "slots above 10 are not kept")
            // a changed file (size) must not be served from the old cache
            f.appendText("3;0;7.0;9.0;8.0;0.0;0" + System.lineSeparator())
            val c = UnitStackPositions.loadCached(f, 4, 1000, cache)
            assertEquals(7.0f, c.slot(3, 0)!!.x)
        } finally { dir.deleteRecursively() }
    }
}
