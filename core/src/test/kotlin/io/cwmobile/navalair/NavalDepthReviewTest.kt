package io.cwmobile.navalair

import io.cwmobile.data.GameDate
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/** Review of the naval depth stage: invariants over long multi-country wars at both start dates, save in the middle of an invasion, odd save text. */
class NavalDepthReviewTest {

    private fun env(date: GameDate, land: List<String>, navalTags: Collection<String>?, player: String): NavalAirEnv {
        val e = NavalAirEnv.build(date, land, navalTags, player); assumeTrue(e != null, "no game data"); return e!!
    }

    private fun checkInvariants(w: NavalAirWorld, what: String) {
        for ((tag, c) in w.convoys) {
            assertTrue(c.total >= -1e-9 && c.total <= c.initial + 1e-6, "$what: convoys of $tag ${c.total}/${c.initial}")
            assertTrue(w.importFactor(tag) in 0.0..1.0, "$what: import factor of $tag")
        }
        for (x in w.wings.values) {
            assertTrue(x.planes in 0..x.maxPlanes, "$what: ${x.name} ${x.planes}/${x.maxPlanes}")
            if (x.onCarrier) assertNotNull(w.carrierOf(x), "$what: wing ${x.name} on a carrier that is gone")
        }
        for (t in w.tfs.values) {
            assertTrue(t.alive.isNotEmpty(), "$what: empty task force ${t.name} kept")
            for (s in t.ships) assertTrue(s.strength in 0.0..s.stats.maxStrength + 1e-6, "$what: ${s.name} strength ${s.strength}")
            assertTrue(t.org in -1e-9..1.0 + 1e-9, "$what: org ${t.org}")
        }
        for (c in w.tfs.values.flatMap { it.alive }.filter { it.cls == ShipClass.CARRIER })
            assertTrue(w.carrierPlanes(c.id) <= w.carrierCapacity(c), "$what: ${c.name} over capacity")
        for ((_, l) in w.spotting.toList().groupBy { it.first }) for (x in l) assertTrue(x.third in 0.0..100.0, "$what: spot ${x.third}")
        for (inv in w.invasions.values) {
            if (inv.escortFleet >= 0 && (inv.phase == Invasion.Phase.PREPARING || inv.phase == Invasion.Phase.SAILING)) {
                val t = w.tfs[inv.escortFleet]
                if (t != null) assertEquals(inv.id, t.invasionId, "$what: escort bound to the invasion")
            }
        }
    }

    private fun bigWar(date: GameDate) {
        val land = listOf("GER", "ENG", "FRA", "ITA", "POL", "SOV", "JAP", "USA")
        val e = env(date, land, null, "GER")
        e.sim.declareWar("GER", "ENG"); e.sim.declareWar("GER", "FRA"); e.sim.declareWar("ITA", "ENG"); e.sim.declareWar("GER", "POL")
        e.sim.declareWar("JAP", "USA")
        val w = e.naw
        w.hourOfDay = { 0 }; w.alignClock()
        var worst = 0L; var worstDaily = 0L
        for (day in 1..45) {
            repeat(24) {
                e.orders.advance(1.0 / 24.0); e.sim.advance(1.0 / 24.0)
                val runs = w.dailyRuns
                val t0 = System.nanoTime()
                w.advance(1.0 / 24.0)
                val dt = System.nanoTime() - t0
                if (w.dailyRuns != runs) worstDaily = Math.max(worstDaily, dt) else worst = Math.max(worst, dt)
            }
            e.day++
            checkInvariants(w, "${date.year} day $day")
            if (day == 20) {
                // save in the middle of the war, load into a fresh world of the same setup, both continue and stay valid
                val json = NavalAirSave.toJson(w)
                val e2 = env(date, land, null, "GER")
                e2.sim.declareWar("GER", "ENG"); e2.sim.declareWar("GER", "FRA"); e2.sim.declareWar("ITA", "ENG"); e2.sim.declareWar("GER", "POL"); e2.sim.declareWar("JAP", "USA")
                assertTrue(NavalAirSave.restore(e2.naw, json))
                assertEquals(json, NavalAirSave.toJson(e2.naw), "round trip ${date.year}")
                e2.naw.hourOfDay = { 0 }
                e2.day = e.day
                for (d in 1..10) { e2.run(1); checkInvariants(e2.naw, "${date.year} loaded day $d") }
            }
        }
        run {
            repeat(50) { w.spotting.update(2.0) }
            val t0 = System.nanoTime(); repeat(200) { w.spotting.update(2.0) }
            println("SPOTBENCH ${date.year} ${(System.nanoTime() - t0) / 200_000} us per update, tfs ${w.tfs.size}")
            val t1 = System.nanoTime(); repeat(200) { w.hour() }
            println("HOURBENCH ${date.year} ${(System.nanoTime() - t1) / 200_000} us per hour")
        }
        println("PROFSUM " + w.profSum.entries.sortedByDescending { it.value }.joinToString { "${it.key}=${it.value / 1_000_000}/${w.profCount[it.key]}" })
        println("PROF " + w.profMax.entries.sortedByDescending { it.value }.joinToString { "${it.key}=${it.value / 1_000_000}" })
        println("REVIEW ${date.year} worst hourly step ${worst / 1_000_000} ms, worst step with the daily one ${worstDaily / 1_000_000} ms, tfs ${w.tfs.size}, wings ${w.wings.size}, invasions ${w.invasions.size}, convoys ${w.convoys.values.sumOf { it.sunk }.toInt()} sunk")
    }

    @Test fun worldWar1936() = bigWar(GameDate.START_1936)

    @Test fun worldWar1939() = bigWar(GameDate(1939, 8, 14, 12))

    @Test fun saveInTheMiddleOfASailingInvasionKeepsTheEscort() {
        val land = listOf("GER", "POL")
        val e = env(GameDate.START_1936, land, listOf("GER", "POL"), "GER")
        e.sim.declareWar("GER", "POL")
        val w = e.naw
        w.tfs.values.removeAll { it.owner == "POL" }
        w.recompute()
        val target = w.ports.first { w.territory.controller(it) == "POL" && w.graph.isLand(it) }
        val port = w.ports.first { w.territory.controller(it) == "GER" && w.canDock("GER", it) && w.seaPath("GER", w.graph.coastalSeas(it).first(), w.graph.coastalSeas(target).first()) != null }
        val divs = e.world.divisions.filter { it.owner == "GER" && !it.removed }.take(2)
        for (d in divs) e.world.move(d, port)
        w.prepDaysOverride = 2.0
        val inv = w.planInvasion("GER", divs.map { it.id }, port, target).invasion!!
        val escort = w.tfsOf("GER").first { it.alive.any { s -> s.cls == ShipClass.SCREEN } }
        escort.province = port; escort.route = null
        assertNull(w.escortInvasion(escort, inv))
        var guard = 0
        while (inv.phase == Invasion.Phase.PREPARING && guard++ < 20) e.run(1)
        assertTrue(inv.phase == Invasion.Phase.SAILING || inv.phase == Invasion.Phase.LANDING, "launched: ${inv.phase}")
        // the day after launch the fleet is still at sea unless the crossing is very short; the save works in any phase
        if (inv.phase == Invasion.Phase.SAILING) { w.hour(); w.hour() }
        val json = NavalAirSave.toJson(w)
        val e2 = env(GameDate.START_1936, land, listOf("GER", "POL"), "GER")
        e2.sim.declareWar("GER", "POL")
        assertTrue(NavalAirSave.restore(e2.naw, json))
        assertEquals(json, NavalAirSave.toJson(e2.naw))
        val inv2 = e2.naw.invasions[inv.id]!!
        assertEquals(inv.phase, inv2.phase)
        if (inv.phase == Invasion.Phase.SAILING) assertNotNull(e2.naw.escortTf(inv2), "the escort is still bound after the load")
        assertEquals(inv.leg, inv2.leg)
        // the loaded world sails on without a crash
        for (i in 0 until 60) e2.naw.hour()
        checkInvariants(e2.naw, "after load")
    }

    @Test fun oddSaveTextNeverBreaksTheWorld() {
        val e = env(GameDate.START_1936, listOf("GER", "ENG"), listOf("GER", "ENG"), "ENG")
        val w = e.naw
        val before = NavalAirSave.toJson(w)
        // wrong shapes in the new sections: the restore may refuse, but the world must stay usable
        val texts = listOf(
            """{"v":1,"clock":[1],"spot":[1,2]}""",
            """{"v":1,"clock":["x","y","z"],"spot":["ENG",99999,500.0,"GER",-4,-20.0]}""",
            """{"v":1,"clock":[1e9,-5,9223372036854775807],"spot":[]}""",
            """{"v":1,"wings":[{"id":99999,"planes":5}],"tfs":[]}""",
            """{"v":1,"invasions":[{"id":1,"owner":"ENG","port":1,"target":2,"seaStart":3,"seaLanding":4,"phase":"SAILING","escort":777,"route":[1,2,3],"divs":[],"regions":[]}]}""",
            "not json", "", "[]", "{}",
        )
        for (t in texts) {
            NavalAirSave.restore(w, t)
            w.hourOfDay = { 0 }
            for (i in 0 until 30) w.hour()
            e.run(2)
            for (x in w.spotting.toList()) assertTrue(x.third in 0.0..100.0, "spot range after '$t'")
        }
        assertNotNull(before)
    }

    @Test fun shipsOfOneNavyAreOnlyAliveOncePerCarrierGroup() {
        val e = env(GameDate.START_1936, listOf("GER", "ENG"), listOf("ENG", "USA", "JAP"), "ENG")
        val w = e.naw
        val seen = HashSet<Int>()
        for (x in w.wings.values) if (x.onCarrier) {
            val tf = w.carrierOf(x)
            assertNotNull(tf)
            assertEquals(x.owner, tf!!.owner, "${x.name} is embarked on a ship of its own country")
        }
        for (t in w.tfs.values) for (s in t.ships) assertTrue(seen.add(s.id), "ship id ${s.id} unique")
    }
}
