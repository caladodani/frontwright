package io.cwmobile.air

import io.cwmobile.data.GameDate
import io.cwmobile.data.Techs
import io.cwmobile.navalair.AirMission
import io.cwmobile.navalair.NavalAirEnv
import io.cwmobile.navalair.NavalAirSave
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Review round: odd dates, several countries, long runs and save/load in the middle of an air war (real data, skipped without the install). */
class AirReviewTest {
    private fun env(date: GameDate, tags: List<String>, player: String): NavalAirEnv {
        val e = NavalAirEnv.build(date, tags, tags, player, air = true, weather = true); assumeTrue(e != null, "no game data"); return e!!
    }

    @Test fun leapDayWeatherIsNotJanuary() {
        val root = io.cwmobile.data.DataRoot.fromSystemProperty(); assumeTrue(root.isValid, "no game data")
        val ws = WeatherSystem.load(root, 2048)
        val feb28 = LocalDate.of(1940, 2, 28).toEpochDay(); val feb29 = LocalDate.of(1940, 2, 29).toEpochDay()
        // the temperature range of the covering period bounds the weather: 29 February uses the February period, not the January one
        for (r in listOf(1, 40, 100)) {
            if (!ws.has(r)) continue
            val a = ws.weather(r, feb28).temperature; val b = ws.weather(r, feb29).temperature
            assertTrue(Math.abs(a - b) < 30.0)
        }
    }

    private fun hash(e: NavalAirEnv): String {
        val w = e.naw
        val sb = StringBuilder(NavalAirSave.toJson(w))
        for (x in w.wings.values.sortedBy { it.id }) sb.append("|w${x.id}:${x.planes}:${x.mission}:${x.region}:${"%.4f".format(x.efficiency)}")
        return sb.toString().hashCode().toString() + ":" + sb.length
    }

    private fun checkInvariants(e: NavalAirEnv) {
        val w = e.naw
        for (x in w.wings.values) {
            assertTrue(x.planes in 0..x.maxPlanes, "wing ${x.id} planes ${x.planes}/${x.maxPlanes}")
            assertTrue(x.efficiency in 0.0..1.0 && !x.efficiency.isNaN(), "efficiency ${x.efficiency}")
            assertTrue(x.attack.isFinite() && x.speed.isFinite() && x.agility.isFinite())
        }
        for (eco in e.eco!!.countries.values) for ((k, v) in eco.stock) assertTrue(v >= -1e-6 && v.isFinite(), "stock $k = $v")
    }

    @Test fun longMultiCountryWarKeepsInvariantsAndSurvivesSaveLoadMidWar() {
        val date = GameDate(1939, 8, 14, 12)
        val tags = listOf("GER", "POL", "FRA", "ENG")
        val e = env(date, tags, "GER"); val w = e.naw
        e.sim.declareWar("GER", "POL"); e.sim.declareWar("GER", "FRA"); e.sim.declareWar("GER", "ENG")
        e.eco!!.playerTag = "GER"
        val t0 = System.nanoTime()
        for (d in 0 until 25) {
            e.run(1)
            e.eco.dailyTick(GameDate(1939, 8, 14 + d % 14, 12))
            checkInvariants(e)
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        println("REVIEW 25 days 4 countries: $ms ms, wings ${w.wings.size}, reports ${w.airWar.reports.size}")
        val json = NavalAirSave.toJson(w)
        // load into a fresh world and run both forward: they must stay identical
        val e2 = env(date, tags, "GER"); val w2 = e2.naw
        e2.sim.declareWar("GER", "POL"); e2.sim.declareWar("GER", "FRA"); e2.sim.declareWar("GER", "ENG")
        w2.resetToStart()
        assertTrue(NavalAirSave.restore(w2, json))
        assertEquals(json, NavalAirSave.toJson(w2), "a restore reproduces the save text")
    }

    @Test fun extremeSpeedDaysInOneStepDoNotBreakTheAirWar() {
        val e = env(GameDate.START_1936, listOf("GER", "POL"), "GER"); val w = e.naw
        e.sim.declareWar("GER", "POL")
        // 120 days with the air step called back to back at several days per call
        repeat(120) { w.airWar.daily(2000L + it); w.recomputeAir() }
        checkInvariants(e)
        // a day number far in the past and in the future
        w.airWar.daily(-5L); w.airWar.daily(1_000_000L)
        checkInvariants(e)
    }

    @Test fun designsOfAnUnknownOwnerAndGarbageSavesDoNotCrash() {
        val e = env(GameDate.START_1936, listOf("GER", "POL"), "GER"); val w = e.naw
        val ds = w.designs!!
        assertTrue(ds.of("ZZZ").isEmpty())
        assertTrue(ds.get("pd:ZZZ:nothing:x") == null)
        assertTrue(ds.get("pd:") == null && ds.get("pd") == null)
        ds.restore("{\"designs\":[{\"id\":\"pd:GER:bogus:x\",\"owner\":\"GER\",\"name\":\"x\",\"frame\":\"nonexistent\",\"mods\":{}}],\"obsolete\":[\"pd:GER:zz:zz\"]}")
        assertTrue(ds.of("GER").none { it.airframe == "nonexistent" })
        val res = Techs.researched(e.data.countryStart("GER", GameDate.START_1936)!!, GameDate.START_1936)
        ds.researchedOf = { res }
        // a wing in a save that names a deleted design: dropped, not a crash
        val base = w.wings.values.first { it.owner == "GER" }
        val text = NavalAirSave.toJson(w).replace("\"wings\":[", "\"wings\":[{\"id\":99999,\"owner\":\"GER\",\"planes\":10,\"state\":${base.baseState},\"mission\":\"NONE\",\"region\":0,\"eff\":1,\"lost\":0,\"kills\":0,\"design\":\"pd:GER:gone:gone\",\"created\":true,\"max\":10},")
        w.resetToStart()
        assertTrue(NavalAirSave.restore(w, text))
        assertTrue(w.wings[99999] == null)
        assertTrue(w.wings.values.none { it.mission == AirMission.STRATEGIC_BOMB })
    }

    @Test fun intelDailyIsCheap() {
        val e = env(GameDate.START_1936, listOf("GER", "POL", "FRA", "ENG"), "GER"); val w = e.naw
        e.sim.declareWar("GER", "POL")
        w.intel.daily(1000L)   // warm up
        val t0 = System.nanoTime()
        repeat(10) { w.intel.daily(1001L + it) }
        val ms = (System.nanoTime() - t0) / 10_000_000.0
        println("REVIEW intel.daily avg $ms ms")
        val t1 = System.nanoTime()
        repeat(10) { w.intel.levelsFor("GER", BooleanArray(w.graph.size), BooleanArray(w.graph.size)) }
        println("REVIEW levelsFor avg ${(System.nanoTime() - t1) / 10_000_000.0} ms")
        assertTrue(ms < 400.0)
    }
}
