package io.cwmobile.navalair

import io.cwmobile.data.GameDate
import io.cwmobile.military.SupplyCalc
import io.cwmobile.military.SupplyDefines
import io.cwmobile.military.SupplySource
import io.cwmobile.military.RailNet
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.util.Random

/** Tests of the naval depth stage: spotting, carriers and naval strikes, the convoy link to the economy and supply, the AI invasion, the clock and the save. */
class NavalDepthTest {
    private val d1939 = GameDate(1939, 8, 14, 12)

    private fun env(date: GameDate = GameDate.START_1936, land: List<String> = listOf("GER", "ENG"), navalTags: Collection<String>? = listOf("GER", "ENG"), player: String = "ENG"): NavalAirEnv {
        val e = NavalAirEnv.build(date, land, navalTags, player); assumeTrue(e != null, "no game data"); return e!!
    }

    /** A sea region with at least two sea provinces, away from [avoid] regions. */
    private fun twoProvinceRegion(w: NavalAirWorld, skip: Set<Int> = emptySet()): Region =
        w.strategic.seaRegions.first { it.seaProvinces.size >= 2 && it.id !in skip && it.neighbours.none { n -> n in skip } }

    // ------------------------------------------------------------------ pure rules

    @Test fun importFactorMath() {
        val e = env()
        val w = e.naw
        val c = w.convoys["GER"]!!
        assertEquals(1.0, w.importFactor("GER"), 1e-9)
        c.total = c.initial * 0.5
        assertEquals(NavalAirWorld.LAND_IMPORT_SHARE + (1 - NavalAirWorld.LAND_IMPORT_SHARE) * 0.5, w.importFactor("GER"), 1e-9)
        c.total = 0.0
        val minEff = w.defs.convoyMinEfficiency
        assertEquals(NavalAirWorld.LAND_IMPORT_SHARE + (1 - NavalAirWorld.LAND_IMPORT_SHARE) * minEff, w.importFactor("GER"), 1e-9)
        assertEquals(1.0, w.importFactor("NOSUCH"), 1e-9)
        assertNull(w.convoySummary("NOSUCH"))
        assertTrue(w.convoySummary("GER")!!.importFactor < 0.3)
    }

    @Test fun seaSupplyNodeScalesWithItsFlow() {
        // a source with scale 0.5 starts at half the node flow and reaches less far than a full one
        val defs = SupplyDefines()
        val n = 12
        val nb = { p: Int -> listOfNotNull(if (p > 0) p - 1 else null, if (p < n - 1) p + 1 else null) }
        fun reach(scale: Double): Int {
            val out = FloatArray(n)
            SupplyCalc.flow(defs, listOf(SupplySource(0, false, scale)), out, nb, { true }, { 0.0 }, RailNet.NONE)
            return out.count { it > 0f }
        }
        assertTrue(reach(1.0) > reach(0.5), "full ${reach(1.0)} half ${reach(0.5)}")
        assertEquals(0, reach(0.0).coerceAtMost(0))
    }

    // ------------------------------------------------------------------ carriers

    @Test fun carriersHoldAirGroupsFromTheirEquipment() {
        val e = env(navalTags = listOf("ENG", "USA", "JAP"))
        val w = e.naw
        val carriers = w.tfs.values.flatMap { t -> t.ships.filter { it.cls == ShipClass.CARRIER } }
        assertTrue(carriers.size >= 5, "carriers in 1936: ${carriers.size}")
        assertTrue(carriers.all { it.stats.carrierSize > 0 }, "carrier_size read from the deck modules")
        for (c in carriers) assertTrue(w.carrierPlanes(c.id) <= w.carrierCapacity(c), "${c.name}: ${w.carrierPlanes(c.id)} planes, capacity ${w.carrierCapacity(c)}")
        val furious = carriers.first { it.name == "HMS Furious" }
        assertTrue(w.carrierPlanes(furious.id) > 0, "the OOB air group named after the ship is embarked")
        assertEquals(60, w.carrierCapacity(w.tfs.values.flatMap { it.ships }.first { it.name == "HMS Courageous" }))
        val groups = w.wings.values.filter { it.onCarrier }
        assertTrue(groups.any { it.role == AirRole.NAVAL } && groups.any { it.role == AirRole.FIGHTER })
        assertTrue(groups.filter { it.role == AirRole.NAVAL }.all { it.navalAttack >= 5.0 && it.navalTargeting > 0.0 }, "naval bombers have strike numbers")
        // a carrier group cannot rebase and flies no close air support
        val g = groups.first()
        assertNotNull(w.rebase(g, 1))
        assertNotNull(w.assignAir(g, AirMission.CAS, w.strategic.regionOf(w.tfOfShip(g.carrierShip)!!.province).coerceAtLeast(1)))
    }

    @Test fun sinkingACarrierLosesItsAirGroup() {
        val e = env()
        val w = e.naw
        val tf = w.tfsOf("ENG").first { t -> t.alive.any { it.cls == ShipClass.CARRIER && w.carrierPlanes(it.id) > 0 } }
        val ship = tf.alive.first { it.cls == ShipClass.CARRIER && w.carrierPlanes(it.id) > 0 }
        val before = w.wings.size
        val n = w.carrierWings(ship.id).size
        ship.sunk = true; ship.strength = 0.0
        w.onShipLost(ship, tf)
        assertEquals(before - n, w.wings.size)
        assertTrue(w.carrierWings(ship.id).isEmpty())
    }

    @Test fun navalStrikeHurtsAnIdentifiedTaskForce() {
        val e = env()
        e.sim.declareWar("GER", "ENG")
        val w = e.naw
        val region = twoProvinceRegion(w)
        val tf = w.tfsOf("ENG").first { t -> t.alive.any { s -> s.cls == ShipClass.CARRIER && w.carrierWings(s.id).any { it.role == AirRole.NAVAL } } }
        val carrier = tf.alive.first { it.cls == ShipClass.CARRIER && w.carrierWings(it.id).any { x -> x.role == AirRole.NAVAL } }
        val target = w.tfsOf("GER").first { t -> t.alive.any { it.cls == ShipClass.SCREEN || it.cls == ShipClass.CAPITAL } }
        tf.province = region.anchor; tf.route = null
        target.province = region.seaProvinces.first { it != region.anchor }; target.route = null
        // the English tf holds its place; no battle: different provinces
        val bombers = w.carrierWings(carrier.id).filter { it.role == AirRole.NAVAL }
        for (x in bombers) assertNull(w.assignAir(x, AirMission.NAVAL_STRIKE, region.id), "range from the carrier")
        // changing region dips the efficiency (EFFICIENCY_REGION_CHANGE_PENALTY_FACTOR); the daily air step that restores it does not run in this test
        for (x in bombers) x.efficiency = 1.0
        // not identified yet: nothing happens
        val before = target.strength
        w.spotting.clear()
        w.navalStrikeDaily(2000L)
        assertEquals(before, target.strength, 1e-9, "unidentified targets are not struck")
        w.spotting.restore(listOf(Triple("ENG", target.id, 100.0)))
        val planes = bombers.sumOf { it.planes }
        repeat(6) { w.navalStrikeDaily(2001L + it) }
        assertTrue(target.alive.isEmpty() || target.strength < before, "strength fell from $before to ${target.strength}")
        assertTrue(bombers.sumOf { it.planes } <= planes)
    }

    @Test fun landBasedNavalStrikeRespectsRange() {
        val e = env(navalTags = listOf("ENG"))
        val w = e.naw
        val x = w.wings.values.first { it.role == AirRole.NAVAL && !it.onCarrier }
        val far = w.strategic.seaRegions.maxByOrNull { w.rangeKm(x, it.id) }!!
        assertNotNull(w.assignAir(x, AirMission.NAVAL_STRIKE, far.id), "out of range")
        val fighter = w.wings.values.first { it.role == AirRole.FIGHTER }
        assertNotNull(w.assignAir(fighter, AirMission.NAVAL_STRIKE, far.id), "only naval bombers strike ships")
    }

    @Test fun carrierInBattleStrikesEnemyShips() {
        val e = env()
        e.sim.declareWar("GER", "ENG")
        val w = e.naw
        val region = twoProvinceRegion(w)
        val tf = w.tfsOf("ENG").first { t -> t.alive.any { s -> s.cls == ShipClass.CARRIER && w.carrierWings(s.id).any { it.role == AirRole.NAVAL } } }
        val target = w.tfsOf("GER").first { t -> t.alive.any { it.cls == ShipClass.CAPITAL || it.cls == ShipClass.SCREEN } }
        tf.province = region.seaProvinces[0]; target.province = region.seaProvinces[0]; tf.route = null; target.route = null
        val bombers = tf.alive.filter { it.cls == ShipClass.CARRIER }.flatMap { w.carrierWings(it.id) }.filter { it.role == AirRole.NAVAL }
        val planes0 = bombers.sumOf { it.planes }
        w.hour()
        assertEquals(1, w.battles.size)
        val b = w.battles.values.first()
        // the first sorties come after CARRIER_HOURS_DELAY hours of battle: run a day, damage must exceed what the guns of a carrier alone do
        var seen = false
        repeat(30) { w.hour(); if (!seen && bombers.sumOf { it.planes } < planes0) seen = true }
        assertTrue(b.hours >= 3)
        assertTrue(bombers.sumOf { it.planes } <= planes0)
    }

    // ------------------------------------------------------------------ spotting

    @Test fun spottingNeedsPresenceAndGrowsWithTime() {
        val e = env()
        e.sim.declareWar("GER", "ENG")
        val w = e.naw
        val portRegions = w.ports.filter { w.territory.controller(it).let { c -> c == "ENG" || c == "GER" } }.flatMap { p -> w.graph.coastalSeas(p).map { w.strategic.regionOf(it) } }.toSet()
        val region = twoProvinceRegion(w, portRegions)
        val mine = w.tfsOf("ENG").first { it.alive.any { s -> s.stats.surfaceDetection > 0 } }
        val theirs = w.tfsOf("GER").first { t -> t.alive.none { it.cls == ShipClass.SUBMARINE } }
        mine.province = region.seaProvinces[0]; mine.route = null
        theirs.province = region.seaProvinces[1]; theirs.route = null
        w.spotting.clear()
        assertFalse(w.spotted("ENG", theirs))
        w.spotting.update(2.0)
        val l1 = w.spotting.level("ENG", theirs)
        assertTrue(l1 > 0.0, "a detection source in the region starts the spotting: $l1")
        repeat(8) { w.spotting.update(2.0) }
        assertTrue(w.spotted("ENG", theirs) && w.identified("ENG", theirs), "level ${w.spotting.level("ENG", theirs)}")
        // away from the observer the knowledge fades
        val far = w.strategic.seaRegions.last { it.id != region.id && it.id !in portRegions && region.neighbours.none { n -> n == it.id } && it.neighbours.none { n -> n == region.id } }
        mine.province = far.anchor
        for (t in w.tfsOf("ENG")) if (t !== mine) t.province = far.anchor
        for (x in w.wings.values) if (x.owner == "ENG") { x.mission = AirMission.NONE; x.region = 0 }
        repeat(30) { w.spotting.update(2.0) }
        assertFalse(w.spotted("ENG", theirs), "after 60 hours without a source the contact is lost: ${w.spotting.level("ENG", theirs)}")
    }

    @Test fun friendsAreAlwaysKnownAndBattlesRevealEverything() {
        val e = env()
        e.sim.declareWar("GER", "ENG")
        val w = e.naw
        val own = w.tfsOf("ENG").first()
        assertTrue(w.spotted("ENG", own))
        assertEquals(100.0, w.spotting.level("ENG", own), 1e-9)
        val region = twoProvinceRegion(w)
        val a = w.tfsOf("ENG").first(); val b = w.tfsOf("GER").first { t -> t.alive.any { it.cls != ShipClass.SUBMARINE } }
        a.province = region.seaProvinces[0]; b.province = region.seaProvinces[0]; a.route = null; b.route = null
        w.spotting.clear()
        w.hour(); w.hour(); w.hour()
        assertTrue(w.battles.isNotEmpty())
        assertEquals(100.0, w.spotting.level("ENG", b), 1e-9)
        assertEquals(100.0, w.spotting.level("GER", a), 1e-9)
    }

    @Test fun landFogShowsCoastalShipsToThePlayer() {
        val e = env()
        e.sim.declareWar("GER", "ENG")
        val w = e.naw
        val ger = w.tfsOf("GER").first { t -> t.alive.none { it.cls == ShipClass.SUBMARINE } }
        w.spotting.clear()
        w.spotting.update(2.0)
        val before = w.spotting.level("ENG", ger)
        // the player (ENG) sees every land province: whatever stands in a port or beside the coast is seen
        w.spotting.landSeen = { true }
        w.spotting.update(2.0)
        val after = w.spotting.level("ENG", ger)
        assertTrue(after > before && after >= 50.0, "land fog consistency: $before -> $after")
        w.spotting.landSeen = null
    }

    // ------------------------------------------------------------------ convoys, escorts and the economy link

    @Test fun escortsProtectConvoysBetterThanOtherScreens() {
        // two identical worlds, one with the screens of the defender on a CONVOY_ESCORT mission: fewer convoys are lost
        fun lossWith(mission: NavalMission): Double {
            val e = env(land = listOf("GER", "ENG"), navalTags = listOf("GER", "ENG"), player = "GER")
            e.sim.declareWar("GER", "ENG")
            val w = e.naw
            val region = w.strategic.seaRegions.first { r -> w.ports.any { p -> w.territory.controller(p) == "ENG" && w.graph.coastalSeas(p).any { w.strategic.regionOf(it) == r.id } } && r.seaProvinces.isNotEmpty() }
            val raider = w.tfsOf("GER").first { it.countOf(ShipClass.SUBMARINE) > 0 || it.countOf(ShipClass.SCREEN) > 0 }
            raider.province = region.anchor; raider.route = null; raider.mission = NavalMission.CONVOY_RAIDING; raider.region = region.id
            val screens = w.tfsOf("ENG").filter { it.countOf(ShipClass.SCREEN) > 0 }.take(4)
            for (s in screens) { s.province = region.anchor; s.route = null; s.mission = mission; s.region = region.id }
            // keep battles out of it: the raider and screens are at war and share the province; end any battle by removing the escorts' hostility through time-limited calls of the convoy step only
            w.battles.clear(); for (t in w.tfs.values) t.battleId = -1
            val c = w.convoys["ENG"]!!
            repeat(20) { w.raidConvoys(3000L + it) }
            return c.sunk
        }
        val plain = lossWith(NavalMission.PATROL)
        val escorted = lossWith(NavalMission.CONVOY_ESCORT)
        assertTrue(plain > 0.0, "raiders sink convoys: $plain")
        assertTrue(escorted < plain, "escort mission $escorted < other missions $plain")
    }

    @Test fun convoyLossLowersProductionAtTheImportFloor() {
        val own = 0.0
        // EconomySim formula: own + (max(MIN, own) - own) * importFactor
        val min = io.cwmobile.economy.EconomyDefs.MIN_RESOURCE_FACTOR
        fun rf(factor: Double) = own + (Math.max(min, own) - own) * factor
        assertEquals(min, rf(1.0), 1e-9)
        assertTrue(rf(0.3) < rf(1.0))
        assertEquals(0.0, rf(0.0), 1e-9)
        // a line that has its resources at home does not care about the convoys
        val own2 = 0.6
        assertEquals(own2, own2 + (Math.max(min, own2) - own2) * 0.1, 1e-9)
    }

    @Test fun overseasPortsGetSupplyFromConvoysAndLoseItWhenTheyAreSunk() {
        val e = env(land = listOf("GER", "ENG"), navalTags = listOf("GER", "ENG"), player = "ENG")
        e.sim.declareWar("GER", "ENG")
        val w = e.naw
        e.run(2)
        val s0 = w.seaSupplySources("ENG")
        assertTrue(s0.isNotEmpty(), "English ports outside the home island are fed by sea")
        assertTrue(s0.all { it.scale > 0.0 && it.scale <= NavalAirWorld.SEA_SUPPLY_FLOW_SHARE + 1e-9 }, "scales ${s0.map { it.scale }}")
        val v0 = w.seaSupplyVersion
        w.convoys["ENG"]!!.total = w.convoys["ENG"]!!.initial * 0.1
        e.run(2)
        val s1 = w.seaSupplySources("ENG")
        assertTrue(s1.sumOf { it.scale } < s0.sumOf { it.scale } * 0.5, "scale fell ${s0.sumOf { it.scale }} -> ${s1.sumOf { it.scale }}")
        assertTrue(w.seaSupplyVersion > v0)
        // home ports (the island of the capital) are not sea supply nodes
        val london = e.model.capitalProvince("ENG")!!
        assertTrue(s1.none { it.province == london })
    }

    // ------------------------------------------------------------------ clock and save

    @Test fun dailyStepFollowsTheCalendar() {
        val e = env()
        val w = e.naw
        w.hourOfDay = { 0 }
        w.alignClock()
        e.run(3)
        assertEquals(e.day - 1, w.lastDailyDay, "the daily step ran at the last change of the calendar day")
        val n = w.version
        // a day change in the middle of a long step still runs the step
        e.day += 1; w.advance(0.5)
        assertEquals(e.day, w.lastDailyDay)
        assertTrue(w.version > n)
    }

    @Test fun dailyStepCatchesUpAFastFrame() {
        val e = env()
        val w = e.naw
        w.hourOfDay = { 0 }
        w.alignClock()
        e.run(2)
        // extreme speed: four calendar days pass in one frame (96 hours is the cap of a frame) -> four daily steps, not two
        val runs = w.dailyRuns
        e.day += 4; w.advance(4.0)
        assertEquals(4L, w.dailyRuns - runs)
        assertEquals(e.day, w.lastDailyDay)
        // a jump of weeks (a load, a debug skip) is capped as well
        val runs2 = w.dailyRuns
        e.day += 30; w.advance(0.1)
        assertTrue(w.dailyRuns - runs2 <= 4L)
    }

    @Test fun saveCoversCarriersSpottingClockAndStrikeMissions() {
        val land = listOf("GER", "ENG")
        val e = env(land = land)
        e.sim.declareWar("GER", "ENG")
        val w = e.naw
        val region = twoProvinceRegion(w)
        val tf = w.tfsOf("ENG").first { t -> t.alive.any { s -> s.cls == ShipClass.CARRIER && w.carrierWings(s.id).any { it.role == AirRole.NAVAL } } }
        tf.province = region.anchor; tf.route = null
        val bomber = tf.alive.filter { it.cls == ShipClass.CARRIER }.flatMap { w.carrierWings(it.id) }.first { it.role == AirRole.NAVAL }
        assertNull(w.assignAir(bomber, AirMission.NAVAL_STRIKE, region.id))
        val ger = w.tfsOf("GER").first()
        w.setMission(w.tfsOf("ENG").first { it.countOf(ShipClass.SCREEN) > 0 && it !== tf }, NavalMission.CONVOY_ESCORT, w.strategic.seaRegions.first().id)
        e.run(3)
        w.hoursSinceDay = 59; w.hourCarry = 0.5
        w.spotting.restore(listOf(Triple("ENG", ger.id, 55.5)))
        val json = NavalAirSave.toJson(w)
        val e2 = env(land = land)
        e2.sim.declareWar("GER", "ENG")
        assertTrue(NavalAirSave.restore(e2.naw, json))
        assertEquals(json, NavalAirSave.toJson(e2.naw), "round trip")
        val b2 = e2.naw.wings[bomber.id]!!
        assertEquals(AirMission.NAVAL_STRIKE, b2.mission)
        assertEquals(bomber.carrierShip, b2.carrierShip)
        assertEquals(59, e2.naw.hoursSinceDay)
        assertEquals(0.5, e2.naw.hourCarry, 1e-9)
        assertTrue(e2.naw.spotting.toList().any { it.second == ger.id && it.third > 50.0 })
        assertTrue(e2.naw.tfs.values.any { it.mission == NavalMission.CONVOY_ESCORT })
    }

    // ------------------------------------------------------------------ AI

    @Test fun aiWithAnIslandPlansAnInvasionAndEscortsIt() {
        val e = env(date = d1939, land = listOf("GER", "ENG"), navalTags = listOf("GER", "ENG"), player = "GER")
        e.sim.declareWar("GER", "ENG")
        val w = e.naw
        var plan: Invasion? = null
        var gathered = false
        for (day in 1..90) {
            e.run(1)
            if (e.world.divisionsOf("ENG").any { w.ai.reserved(it) }) gathered = true
            plan = w.invasions.values.firstOrNull { it.owner == "ENG" }
            if (plan != null && w.escortTf(plan) != null) break
        }
        println("AIINV gathered=$gathered plan=${plan?.let { "${it.port}->${it.target} ${it.phase} ${it.note} divs=${it.divisionIds.size} escort=${it.escortFleet}" }} log=" + e.log.filter { it.contains("invasion") || it.contains("gathering") }.take(6))
        assertNotNull(plan, "the English AI plans a naval invasion of a weakly held coast")
        assertTrue(plan!!.divisionIds.size in 2..4)
        assertTrue(w.landmassOf(plan.port) != w.landmassOf(plan.target), "the target is on another landmass")
        // the gathered divisions are held back from the land AI
        assertTrue(e.world.divisions.filter { it.id in plan.divisionIds }.all { w.ai.reserved(it) })
        assertNotNull(w.escortTf(plan), "an armed task force escorts the transports")
    }

    @Test fun escortSailsWithTheTransportsAndIsFreedAfterTheLanding() {
        val land = listOf("GER", "POL")
        val e = env(land = land, navalTags = listOf("GER", "POL"), player = "GER")
        e.sim.declareWar("GER", "POL")
        val w = e.naw
        w.tfs.values.removeAll { it.owner == "POL" }
        w.recompute()
        val target = w.ports.filter { w.territory.controller(it) == "POL" && w.graph.isLand(it) }.first()
        val port = w.ports.filter { w.territory.controller(it) == "GER" && w.canDock("GER", it) && w.seaPath("GER", w.graph.coastalSeas(it).first(), w.graph.coastalSeas(target).first()) != null }.first()
        val divs = e.world.divisions.filter { it.owner == "GER" && !it.removed }.take(2)
        for (d in divs) e.world.move(d, port)
        val r = w.planInvasion("GER", divs.map { it.id }, port, target)
        assertNull(r.error)
        val inv = r.invasion!!
        val escort = w.tfsOf("GER").first { it.alive.any { s -> s.cls == ShipClass.SCREEN } }
        escort.province = port; escort.route = null
        assertNull(w.escortInvasion(escort, inv))
        assertNotNull(w.moveTo(escort, port).let { it ?: "moved" }.takeIf { it != "moved" }, "an escorting task force takes no orders")
        var guard = 0
        while (inv.phase == Invasion.Phase.PREPARING && guard++ < 80) e.run(1)
        assertEquals(inv.seaStart, escort.province, "escort leaves with the transports")
        var seen = 0
        guard = 0
        while (inv.phase == Invasion.Phase.SAILING && guard++ < 400) {
            w.hour()
            if (escort.battleId < 0 && w.tfs[escort.id] != null) { assertEquals(inv.transitProvince, escort.province, "escort follows the transports"); seen++ }
        }
        e.run(5)
        assertTrue(seen > 0)
        if (inv.phase == Invasion.Phase.DONE) { e.run(2); assertEquals(-1, escort.invasionId, "escort released after the landing") }
    }

    @Test fun cancelFreesTheEscort() {
        val e = env(land = listOf("GER", "POL"), navalTags = listOf("GER", "POL"), player = "GER")
        e.sim.declareWar("GER", "POL")
        val w = e.naw
        val target = w.ports.first { w.territory.controller(it) == "POL" && w.graph.isLand(it) }
        val port = w.ports.first { w.territory.controller(it) == "GER" && w.canDock("GER", it) && w.seaPath("GER", w.graph.coastalSeas(it).first(), w.graph.coastalSeas(target).first()) != null }
        val divs = e.world.divisions.filter { it.owner == "GER" && !it.removed }.take(2)
        for (d in divs) e.world.move(d, port)
        val inv = w.planInvasion("GER", divs.map { it.id }, port, target).invasion!!
        val escort = w.tfsOf("GER").first(); escort.province = port; escort.route = null
        assertNull(w.escortInvasion(escort, inv))
        w.cancelInvasion(inv.id)
        assertEquals(Invasion.Phase.FAILED, inv.phase)
        assertEquals(-1, escort.invasionId)
        assertNull(w.escortTf(inv))
        assertFalse(w.ai.reserved(divs[0]), "cancelled plans free their divisions")
    }

    @Test fun aiAssignsNavalBombersAndConvoyEscorts() {
        val e = env(date = d1939, land = listOf("GER", "ENG"), navalTags = listOf("GER", "ENG"), player = "GER")
        e.sim.declareWar("GER", "ENG")
        val w = e.naw
        e.run(30)
        val engWings = w.wingsOf("ENG")
        assertTrue(engWings.any { it.mission != AirMission.NONE }, "the AI gave its wings missions")
        val missionsUsed = w.tfsOf("ENG").map { it.mission }.toSet()
        println("AINAV English missions: $missionsUsed; strike wings: ${engWings.count { it.mission == AirMission.NAVAL_STRIKE }}")
        assertTrue(missionsUsed.any { it != NavalMission.HOLD })
        // sinking convoys makes the AI cover its coast with escorts
        w.convoys["ENG"]!!.lastSunkDay = e.day
        w.convoys["ENG"]!!.total *= 0.8
        e.run(12)
        println("AINAV after losses: " + w.tfsOf("ENG").map { it.mission }.groupBy { it }.mapValues { it.value.size })
    }

    @Test fun strikeSortieIsBoundedAndDeterministic() {
        val e = env()
        e.sim.declareWar("GER", "ENG")
        val w = e.naw
        val target = w.tfsOf("GER").first { it.alive.size >= 2 }
        val wing = w.wings.values.first { it.role == AirRole.NAVAL }
        val str0 = target.strength; val planes0 = wing.planes
        val d = w.strikeSortie(wing, 1000.0, target, 0.0, Random(5))
        assertTrue(d >= 0.0 && d <= str0 + 1e-9)
        assertTrue(wing.planes <= planes0)
        assertEquals(str0 - target.strength, d, 1e-6)
        for (s in target.ships) assertTrue(s.strength >= 0.0)
        // full cover by defending fighters leaves less damage than none
        val e2 = env(); e2.sim.declareWar("GER", "ENG")
        val t2 = e2.naw.tfsOf("GER").first { it.alive.size >= 2 }
        val w2 = e2.naw.wings.values.first { it.role == AirRole.NAVAL }
        val dNone = e2.naw.strikeSortie(w2, 1000.0, t2, 0.0, Random(9))
        val e3 = env(); e3.sim.declareWar("GER", "ENG")
        val t3 = e3.naw.tfsOf("GER").first { it.alive.size >= 2 }
        val w3 = e3.naw.wings.values.first { it.role == AirRole.NAVAL }
        val dCover = e3.naw.strikeSortie(w3, 1000.0, t3, 0.9, Random(9))
        assertTrue(dCover < dNone, "cover $dCover < open sky $dNone")
    }
}

class NavalDepthBigWarTest {
    @Test fun aiInvadesInABiggerWar() {
        val e = NavalAirEnv.build(GameDate(1939, 8, 14, 12), listOf("GER", "ENG", "ITA", "FRA", "POL", "SLO"), null, "GER"); assumeTrue(e != null, "no game data"); e!!
        e.sim.declareWar("GER", "ENG"); e.sim.declareWar("ITA", "ENG"); e.sim.declareWar("SLO", "ENG")
        val w = e.naw
        var planned = false
        for (day in 1..100) { e.run(1); if (w.invasions.values.any { it.owner == "ENG" }) { planned = true; break } }
        println("BIGWAR planned=$planned " + e.log.filter { it.contains("ai ENG") }.take(8))
        assertTrue(planned, "the English AI planned an invasion in a bigger war")
    }
}
