package io.cwmobile.navalair

import io.cwmobile.military.Battle
import io.cwmobile.military.Division
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/** The navy and air layer feeding land battles: CAS wings hit the enemy front, air superiority shows in the battle report (real data, skipped without the install). */
class LandAirSupportTest {
    private fun env(): NavalAirEnv { val e = NavalAirEnv.build(io.cwmobile.data.GameDate(1939, 8, 14, 12)); assumeTrue(e != null, "no game data"); return e!! }

    private fun battleAt(e: NavalAirEnv, province: Int): Battle {
        val b = Battle(1, province, 99L)
        val ger = e.world.divisions.filter { it.owner == "GER" && !it.removed }.take(4)
        val pol = e.world.divisions.filter { it.owner == "POL" && !it.removed }.take(4)
        for (d in ger) { b.attackers.add(d); b.origin[d.id] = d.province }
        b.defenders.addAll(pol)
        return b
    }

    private fun reset(l: List<Division>) { for (d in l) { d.strength = 1.0; d.organisation = 1.0 } }

    @Test fun casWingsOnStationHitTheEnemyFrontAndShowInTheReport() {
        val e = env()
        e.sim.declareWar("GER", "POL")
        val w = e.naw
        val province = e.model.capitalProvince("POL")!!
        val region = w.strategic.regionOf(province)
        val cas = w.wingsOf("GER").filter { it.role == AirRole.CAS || it.role == AirRole.TACTICAL }
        assertTrue(cas.isNotEmpty(), "Germany has CAS or tactical wings in 1939")
        val b = battleAt(e, province)
        val all = b.attackers + b.defenders
        val c = e.sim.combat
        // without air support
        for (x in w.wings.values) x.mission = AirMission.NONE
        w.recompute()
        assertTrue(c.casOf(b, 0) == null, "no wings on station, no strike")
        var plain = 0.0
        reset(all); repeat(8) { plain += c.hour(b).defenderOrgLost }
        assertTrue(b.airA == null || b.airA!!.engaged == 0.0)
        // with the German CAS wings on station over the region
        reset(all); b.hours = 0; b.frontA.clear(); b.frontD.clear()
        val assigned = cas.count { x -> w.assignAir(x, AirMission.CAS, region) == null }
        assertTrue(assigned > 0, "at least one wing could be given the mission")
        w.recompute()
        val strike = c.casOf(b, 0)
        assertNotNull(strike)
        assertTrue(strike!!.planes > 0.0 && strike.attack > 0.0, "planes ${strike.planes} attack ${strike.attack}")
        assertTrue(c.casOf(b, 1) == null, "the Poles have none there")
        val bonus = w.casAttackBonus(province, "GER", 40.0)
        assertTrue(bonus > 0.0 && bonus <= w.defs.airSupportBase, "the flat AIR_SUPPORT_BASE bonus is there too: $bonus")
        var withCas = 0.0
        repeat(8) { withCas += c.hour(b).defenderOrgLost }
        val rep = b.airA
        assertNotNull(rep)
        println("CAS: planes ${rep!!.casPlanes} engaged ${rep.engaged} superiority ${rep.superiority}; defender org lost ${plain} -> ${withCas}")
        assertTrue(rep.casPlanes > 0.0 && rep.engaged > 0.0)
        assertTrue(rep.engaged <= c.defs.airPlanesPerWidth * b.frontD.sumOf { e.world.statsOf(it).combatWidth.toDouble() } + 1e-9, "at most 3 planes per point of enemy width")
        assertTrue(withCas > plain, "CAS makes the attack hurt more: $plain -> $withCas")
    }

    @Test fun airSuperioritySlowsAndWeakensTheSideThatLostTheSky() {
        val e = env()
        e.sim.declareWar("GER", "POL")
        val w = e.naw
        val province = e.model.capitalProvince("POL")!!
        val region = w.strategic.regionOf(province)
        for (x in w.wings.values) x.mission = AirMission.NONE
        for (x in w.wingsOf("GER").filter { it.role == AirRole.FIGHTER }) w.assignAir(x, AirMission.AIR_SUPERIORITY, region)
        w.recompute()
        val b = battleAt(e, province)
        val c = e.sim.combat
        val s = c.superiorityOf(b, 0)
        assertTrue(s > 0.0, "Germany holds the sky: $s")
        assertEquals(-s, c.superiorityOf(b, 1), 1e-9)
        assertTrue(c.airDefenceMod(b, 1) < 0.0, "the Poles defend worse")
        assertEquals(0.0, c.airDefenceMod(b, 0), 1e-12)
        for (d in b.defenders) c.refillFront(b, 1, null)
        for (d in b.attackers) c.refillFront(b, 0, null)
        c.hour(b)
        assertNotNull(b.airA); assertNotNull(b.airD)
        assertTrue(b.airA!!.superiority > 0.0 && b.airD!!.superiority < 0.0)
    }
}
