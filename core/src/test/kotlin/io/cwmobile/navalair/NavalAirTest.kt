package io.cwmobile.navalair

import io.cwmobile.data.GameDate
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/** Real-data tests (skipped without CW_DATA_ROOT) plus synthetic checks of the parsers and the save text. */
class NavalAirTest {
    private val d1939 = GameDate(1939, 8, 14, 12)

    private fun env(date: GameDate = GameDate.START_1936, land: List<String> = listOf("GER", "POL"), navalTags: Collection<String>? = null, player: String = "GER"): NavalAirEnv {
        val e = NavalAirEnv.build(date, land, navalTags, player); assumeTrue(e != null, "no game data"); return e!!
    }

    @Test fun definesParseSyntheticText() {
        val d = NavalAirDefines.parse(listOf("NNavy = {", "  COMBAT_BASE_HIT_CHANCE = 0.25, -- c", "}", "NAir = {", "  COMBAT_BASE_HIT_CHANCE = 9,", "}"))
        assertEquals(0.25, d.d("NNavy", "COMBAT_BASE_HIT_CHANCE", 0.0), 1e-9)
        assertEquals(9.0, d.d("NAir", "COMBAT_BASE_HIT_CHANCE", 0.0), 1e-9)
        assertEquals(3.0, d.d("NNavy", "MISSING", 3.0), 1e-9)
        assertEquals(0, NavalAirDefines.parse(emptyList()).size)
        assertEquals(0.1, NavalAirDefines().hitChance, 1e-9)
    }

    @Test fun definesComeFromGameFiles() {
        val e = env(); val d = e.naw.defs
        assertTrue(d.size > 50, "defines loaded: ${d.size}")
        // every constant the layer reads must exist in the user's files (otherwise the fallback silently replaces the game number)
        val src = java.io.File("src/main/kotlin/io/cwmobile/navalair/Defines.kt").takeIf { it.isFile } ?: java.io.File("core/src/main/kotlin/io/cwmobile/navalair/Defines.kt")
        val keys = Regex("""d\("(\w+)", "(\w+)"""").findAll(src.readText()).map { it.groupValues[1] to it.groupValues[2] }.toList()
        assertTrue(keys.size > 30, "defines referenced: ${keys.size}")
        val missing = keys.filter { (ns, k) -> d.d(ns, k, Double.NaN).isNaN() }
        assertTrue(missing.isEmpty(), "defines not found in their namespace: $missing")
        assertEquals(60.0, d.invasionPrepareDays, 1e-9)
        assertEquals(4, d.invasionDivisionCap)
    }

    @Test fun shipsAndPlanesHaveSaneStats() {
        for (date in listOf(GameDate.START_1936, d1939)) {
            val e = env(date)
            val w = e.naw
            assertTrue(w.tfs.isNotEmpty() && w.wings.isNotEmpty(), "no OOB at $date")
            for (t in w.tfs.values) for (s in t.ships) {
                val st = s.stats
                assertTrue(st.maxStrength > 0 && st.speed > 0, "$date ${t.owner} ${s.name} ${s.hull}: str=${st.maxStrength} speed=${st.speed}")
                assertTrue(st.maxStrength.isFinite() && st.lg.isFinite() && st.hg.isFinite() && st.torpedo.isFinite())
            }
            for (x in w.wings.values) {
                assertTrue(x.planes > 0 && x.range > 0, "$date wing ${x.name}")
                assertTrue(x.attack.isFinite() && x.attack >= 0)
            }
            val ger = w.tfsOf("GER"); val eng = w.tfsOf("ENG")
            assertTrue(ger.isNotEmpty() && eng.isNotEmpty(), "GER and ENG navies at $date")
            assertTrue(ger.flatMap { it.alive }.any { it.stats.lg > 0 || it.stats.hg > 0 || it.stats.torpedo > 0 || it.stats.subAttack > 0 })
            assertTrue(ger.all { it.province != 0 })
        }
    }

    @Test fun seaBattleEndsAndSinksShips() {
        val e = env(land = listOf("GER", "ENG"), navalTags = listOf("GER", "ENG"), player = "ENG")
        val w = e.naw
        assertTrue(e.sim.declareWar("GER", "ENG"))
        val sea = w.strategic.seaRegions.first().anchor
        val a = w.tfsOf("GER").maxByOrNull { it.power }!!; val b = w.tfsOf("ENG").maxByOrNull { it.power }!!
        a.province = sea; b.province = sea; a.route = null; b.route = null
        val before = w.tfsOf("GER").sumOf { it.alive.size } + w.tfsOf("ENG").sumOf { it.alive.size }
        w.hour()
        assertEquals(1, w.battles.size, "contact starts a battle")
        e.run(40)
        val after = w.tfsOf("GER").sumOf { it.alive.size } + w.tfsOf("ENG").sumOf { it.alive.size }
        assertTrue(after < before || w.battles.isEmpty(), "ships were sunk or the battle ended")
        for (t in w.tfs.values) { assertTrue(t.org in 0.0..1.0); for (s in t.ships) assertTrue(s.strength in 0.0..s.stats.maxStrength + 1e-9) }
    }

    @Test fun peacefulFleetsDoNotFight() {
        val e = env(land = listOf("GER", "ENG"), navalTags = listOf("GER", "ENG"), player = "ENG")
        val w = e.naw
        val sea = w.strategic.seaRegions.first().anchor
        w.tfsOf("GER").first().province = sea; w.tfsOf("ENG").first().province = sea
        e.run(3)
        assertTrue(w.battles.isEmpty())
    }

    @Test fun saveRoundTripMidState() {
        val land = listOf("GER", "POL", "ENG")
        val e = env(land = land, player = "GER")
        e.sim.declareWar("GER", "POL"); e.sim.declareWar("GER", "ENG")
        val w = e.naw
        val tf = w.tfsOf("GER").first()
        val reg = w.strategic.seaRegions.first { it.anchor != tf.province }
        w.setMission(tf, NavalMission.PATROL, reg.id)
        val region = w.strategic.regionOf(e.model.capitalProvince("POL")!!)
        w.wingsOf("GER").filter { it.role == AirRole.FIGHTER }.forEach { w.assignAir(it, AirMission.AIR_SUPERIORITY, region) }
        e.run(12)
        val json = NavalAirSave.toJson(w)
        val e2 = env(land = land, player = "GER")
        e2.sim.declareWar("GER", "POL"); e2.sim.declareWar("GER", "ENG")
        assertTrue(NavalAirSave.restore(e2.naw, json))
        val again = NavalAirSave.toJson(e2.naw)
        if (json != again) { val i = json.indices.firstOrNull { it >= again.length || json[it] != again[it] } ?: 0; println("SAVEDIFF at $i: ${json.substring(maxOf(0, i - 80), minOf(json.length, i + 120))} ||| ${again.substring(maxOf(0, i - 80), minOf(again.length, i + 120))}") }
        assertEquals(json, again, "restore then save gives the same text")
    }

    @Test fun restoreSurvivesGarbage() {
        val e = env(navalTags = listOf("GER"))
        val w = e.naw
        assertFalse(NavalAirSave.restore(w, "not json"))
        assertFalse(NavalAirSave.restore(w, ""))
        NavalAirSave.restore(w, "{\"v\":1}")
        NavalAirSave.restore(env(navalTags = listOf("GER")).naw, "{\"tfs\":[{\"id\":1,\"route\":[5],\"leg\":9,\"mission\":\"NOPE\"}],\"invasions\":[{\"id\":1,\"route\":[1,2],\"phase\":\"X\"}]}")
    }

    @Test fun emptyWorldAdvances() {
        val e = env(navalTags = emptyList())
        e.naw.tfs.clear(); e.naw.wings.clear()
        e.naw.advance(5.0)
        assertEquals("{", NavalAirSave.toJson(e.naw).substring(0, 1))
    }

    @Test fun extremeSpeedStaysFinite() {
        val e = env(land = listOf("GER", "POL", "ENG"), player = "GER")
        e.sim.declareWar("GER", "POL")
        val w = e.naw
        val t0 = System.nanoTime()
        repeat(120) { w.advance(1.0) }
        w.advance(30.0)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(ms < 20_000, "navy+air for 150 days took $ms ms")
        for (t in w.tfs.values) { assertTrue(t.org.isFinite()); assertTrue(t.progress.isFinite()) }
        for (x in w.wings.values) assertTrue(x.planes in 0..x.maxPlanes)
    }

    @Test fun invasionRejectsBadPlans() {
        val e = env()
        val w = e.naw
        val port = w.ports.first { w.graph.isLand(it) }
        val owner = w.territory.controller(port)!!
        assertNotNull(w.planInvasion(owner, emptyList(), port, port).error)
        assertNotNull(w.planInvasion(owner, listOf(1, 2, 3, 4, 5), port, port).error)
    }

    @Test fun airSuperiorityAndCas() {
        val e = env()
        e.sim.declareWar("GER", "POL")
        val w = e.naw
        val region = w.strategic.regionOf(e.model.capitalProvince("POL")!!)
        for (x in w.wingsOf("GER") + w.wingsOf("POL")) {
            val m = when (x.role) { AirRole.FIGHTER -> AirMission.AIR_SUPERIORITY; AirRole.CAS, AirRole.TACTICAL -> AirMission.CAS; else -> continue }
            w.assignAir(x, m, region)
        }
        val polBefore = w.wingsOf("POL").sumOf { it.planes }
        e.run(15)
        val s = w.superiority(region, "GER")
        assertTrue(s in -1.0..1.0)
        assertEquals(-s, w.superiority(region, "POL"), 1e-9)
        for (x in w.wings.values) assertTrue(x.planes in 0..x.maxPlanes)
        assertTrue(w.wingsOf("POL").sumOf { it.planes } <= polBefore)
        val cap = e.model.capitalProvince("POL")!!
        assertTrue(w.superiorityDefenceMod(cap, "POL") <= 0.0)
        assertTrue(w.superiorityDefenceMod(cap, "GER") <= 0.0)
    }

    @Test fun wrongMissionsRejected() {
        val e = env()
        val w = e.naw
        val fighter = w.wings.values.firstOrNull { it.role == AirRole.FIGHTER } ?: return
        val region = w.strategic.regionOf(w.airBaseProvince(fighter.baseState))
        assertNotNull(w.assignAir(fighter, AirMission.CAS, region))
        assertNotNull(w.assignAir(fighter, AirMission.AIR_SUPERIORITY, 999999))
    }

    /** GER (port with a naval base) against a Polish coastal province: plan, prepare, sail, save mid-sail, load, land. */
    @Test fun invasionRunsAndSurvivesSaveLoad() {
        val land = listOf("GER", "POL")
        fun setup(): Triple<NavalAirEnv, Int, Int> {
            val e = env(land = land, player = "GER")
            e.sim.declareWar("GER", "POL")
            val w = e.naw
            w.tfs.values.removeAll { it.owner == "POL" }  // the Polish fleet would contest the sea (tested separately)
            w.recompute()
            val target = w.ports.filter { w.territory.controller(it) == "POL" && w.graph.isLand(it) }.first()
            val port = w.ports.filter { w.territory.controller(it) == "GER" && w.canDock("GER", it) && w.seaPath("GER", w.graph.coastalSeas(it).first(), w.graph.coastalSeas(target).first()) != null }.first()
            return Triple(e, port, target)
        }
        val (e, port, target) = setup()
        val w = e.naw
        val divs = e.world.divisions.filter { it.owner == "GER" && !it.removed }.take(2)
        for (d in divs) e.world.move(d, port)
        val r = w.planInvasion("GER", divs.map { it.id }, port, target)
        assertNull(r.error)
        assertNotNull(w.planInvasion("GER", divs.map { it.id }, port, target).error, "one plan at a time")
        val inv = r.invasion!!
        var guard = 0
        while (inv.phase == Invasion.Phase.PREPARING && guard++ < 80) e.run(1)
        assertTrue(inv.phase == Invasion.Phase.SAILING || inv.phase == Invasion.Phase.LANDING, "phase ${inv.phase} note ${inv.note}")
        if (inv.phase == Invasion.Phase.SAILING) {
            e.run(1)
            val json = NavalAirSave.toJson(w)
            val (e2, _, _) = setup()
            e2.sim.declareWar("GER", "POL")
            for (d in divs) e2.world.divisions.first { it.id == d.id }.let { x -> e2.world.move(x, e.world.divisions.first { it.id == d.id }.province) }
            assertTrue(NavalAirSave.restore(e2.naw, json))
            assertEquals(json, NavalAirSave.toJson(e2.naw))
            assertEquals(w.embarked, e2.naw.embarked)
        }
        e.run(60)
        assertTrue(inv.phase == Invasion.Phase.DONE || inv.phase == Invasion.Phase.FAILED, "ended: ${inv.phase}")
        if (inv.phase == Invasion.Phase.DONE) assertTrue(w.embarked.isEmpty())
    }

    @Test fun patrolMissionStaysAndFleetSails() {
        val e = env(land = listOf("GER", "POL"), player = "GER")
        e.sim.declareWar("GER", "POL")
        val w = e.naw
        val tf = w.tfsOf("GER").first { it.name.contains("Ostsee") }
        assertNull(w.setMission(tf, NavalMission.PATROL, 206))
        for (d in 1..30) {
            e.run(1)
            if (d % 5 == 0) println("PATROLDBG day $d mission=${tf.mission} prov=${tf.province} route=${tf.route?.size} battle=${tf.battleId} ret=${tf.retreating} docked=${w.isDocked(tf)}")
        }
        println("PATROLDBG warsawRegion=${w.strategic.regionOf(e.model.capitalProvince("POL")!!)}")
        assertEquals(NavalMission.PATROL, tf.mission)
        assertFalse(w.isDocked(tf))
    }
}
