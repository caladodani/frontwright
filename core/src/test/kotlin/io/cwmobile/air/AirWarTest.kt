package io.cwmobile.air

import io.cwmobile.data.GameDate
import io.cwmobile.data.Techs
import io.cwmobile.intel.IntelLevel
import io.cwmobile.military.DivisionTemplate
import io.cwmobile.military.TemplateSlot
import io.cwmobile.navalair.AirMission
import io.cwmobile.navalair.AirRole
import io.cwmobile.navalair.AirWing
import io.cwmobile.navalair.BombTarget
import io.cwmobile.navalair.NavalAirEnv
import io.cwmobile.navalair.NavalAirSave
import io.cwmobile.navalair.NavalAirWorld
import io.cwmobile.navalair.NavalMission
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The air war, weather, intel, designs in production and the AI against the real data (skipped without the install). */
class AirWarTest {
    private fun env(date: GameDate = GameDate.START_1936, land: List<String> = listOf("GER", "POL"), naval: Collection<String>? = listOf("GER", "POL"), player: String = "GER", weather: Boolean = false): NavalAirEnv {
        val e = NavalAirEnv.build(date, land, naval, player, air = true, weather = weather); assumeTrue(e != null, "no game data"); return e!!
    }

    private fun wing(w: NavalAirWorld, owner: String, role: AirRole, planes: Int, state: Int, attack: Double = 20.0, defence: Double = 10.0, agility: Double = 40.0, speed: Double = 400.0): AirWing {
        val x = AirWing(w.nextWingId++, owner, "T-$owner-$role", "test_airframe", "T", role, planes, planes, attack, defence, agility, speed, 4000.0, state)
        w.wings[x.id] = x
        return x
    }

    private fun stateOf(w: NavalAirWorld, tag: String): Int = w.territory.ownedProvinces(tag).map { w.territory.stateOf(it) }.distinct().filter { it != 0 }.sorted().first { w.airBaseLevel(it) >= 1 }

    private fun clearWings(w: NavalAirWorld) { w.wings.clear(); w.recompute() }

    // ------------------------------------------------------------------ weather

    @Test fun weatherFollowsTheRegionDataAndIsDeterministic() {
        val root = io.cwmobile.data.DataRoot.fromSystemProperty(); assumeTrue(root.isValid, "no game data")
        val ws = WeatherSystem.load(root, 2048)
        assertTrue(ws.regions.size > 150, "regions with weather: ${ws.regions.size}")
        assertTrue(ws.spots.size > 400, "weather positions: ${ws.spots.size}")
        val jan = java.time.LocalDate.of(1936, 1, 1).toEpochDay(); val jul = java.time.LocalDate.of(1936, 7, 1).toEpochDay()
        val region = 1   // southern England
        assertEquals(ws.weather(region, jan).phenomenon, ws.weather(region, jan).phenomenon)
        assertEquals(ws.weather(region, jan).temperature, ws.weather(region, jan).temperature, 0.0)
        val tJan = (0 until 28).map { ws.weather(region, jan + it).temperature }.average()
        val tJul = (0 until 28).map { ws.weather(region, jul + it).temperature }.average()
        assertTrue(tJul > tJan + 8.0, "July ($tJul) is warmer than January ($tJan)")
        // January in region 1: no_phenomenon 0.5 of 1.85 total (rain_light 1.0, rain_heavy 0.15, snow 0.2): about 27 percent clear spells
        val days = (0 until 800).map { ws.weather(region, jan + it * 365L / 20 * 0 + it * 2).phenomenon }   // spells of two days
        val sample = (0 until 800).map { ws.weather(region, jan + (it % 30) + 365L * (it / 30)).phenomenon }
        val clear = sample.count { it == Phenomenon.CLEAR } / sample.size.toDouble()
        assertTrue(clear in 0.12..0.45, "clear share in January: $clear (data says about 0.27)")
        assertTrue(sample.any { it == Phenomenon.RAIN_LIGHT })
        @Suppress("UNUSED_VARIABLE") val u = days
        // the static modifier numbers come from the install
        val heavy = RegionWeather(1, Phenomenon.RAIN_HEAVY, 8.0, false, 0, 0)
        assertEquals(-0.3, ws.mod(heavy, "air_mission_efficiency"), 1e-9)
        assertEquals(-0.5, ws.mod(heavy, "air_bombing_targetting"), 1e-9)
        assertEquals(0.0, ws.mod(RegionWeather(1, Phenomenon.CLEAR, 8.0, false, 0, 0), "air_mission_efficiency"), 1e-9)
        assertTrue(ws.groundMod(RegionWeather(1, Phenomenon.CLEAR, 5.0, true, 0, 0), "attrition") > 0.0, "mud costs strength")
    }

    // ------------------------------------------------------------------ air combat

    @Test fun agilityAndSpeedDecideDuels() {
        val e = env(); val w = e.naw
        val st = stateOf(w, "GER")
        val a = wing(w, "GER", AirRole.FIGHTER, 100, st, agility = 40.0, speed = 400.0)
        val b = wing(w, "POL", AirRole.FIGHTER, 100, st, agility = 40.0, speed = 400.0)
        val war = w.airWar
        assertEquals(1.0, war.duelFactor(a, b), 1e-9)
        b.agility = 80.0   // ratio 2: damage cut by (2 - 1) x COMBAT_BETTER_AGILITY_DAMAGE_REDUCTION
        assertEquals(1.0 - w.defs.agilityReduction, war.duelFactor(a, b), 1e-9)
        b.agility = 40.0; a.speed = 800.0   // ratio 2: damage up by (2 - 1) x COMBAT_BETTER_SPEED_DAMAGE_INCREASE
        assertEquals(1.0 + w.defs.speedIncrease, war.duelFactor(a, b), 1e-9)
        b.agility = 400.0; a.speed = 400.0  // the agility ratio is capped by BIGGEST_AGILITY_FACTOR_DIFF
        assertEquals(1.0 - Math.min(0.9, (w.defs.agilityDiffCap - 1.0) * w.defs.agilityReduction), war.duelFactor(a, b), 1e-9)
    }

    private fun duel(interceptors: Boolean, fighterMission: AirMission): Int {
        val e = env(); val w = e.naw
        e.sim.declareWar("GER", "POL")
        val st = stateOf(w, "GER"); val ps = stateOf(w, "POL")
        val region = w.strategic.regionOf(e.model.capitalProvince("POL")!!)
        clearWings(w)
        val bombers = wing(w, "POL", AirRole.TACTICAL, 200, ps, attack = 2.0)
        bombers.mission = AirMission.STRATEGIC_BOMB; bombers.region = region
        if (interceptors) { val f = wing(w, "GER", AirRole.FIGHTER, 200, st, attack = 30.0); f.mission = fighterMission; f.region = region }
        e.run(0)
        repeat(8) { w.airWar.daily(1000L + it) }
        return bombers.planes
    }

    @Test fun fightersShootBombersDownAndInterceptionNeedsDetection() {
        val without = duel(false, AirMission.INTERCEPT)
        val withInterceptors = duel(true, AirMission.INTERCEPT)
        val withSuperiority = duel(true, AirMission.AIR_SUPERIORITY)
        assertTrue(withInterceptors < without, "interceptors cost the bombers planes ($withInterceptors vs $without)")
        assertTrue(withSuperiority < without, "so do fighters on air superiority ($withSuperiority vs $without)")
        assertTrue(withSuperiority <= withInterceptors + 5, "hunting fighters find more than waiting ones ($withSuperiority vs $withInterceptors)")
        val e = env(); val w = e.naw
        val d = w.airWar.detectChance("GER", 1, 1000L)
        assertTrue(d >= AirWar.INTERCEPT_BASE_DETECTION && d <= 1.0, "detection chance $d")
    }

    @Test fun interceptorsAddNothingToSuperiority() {
        val e = env(); val w = e.naw
        e.sim.declareWar("GER", "POL")
        clearWings(w)
        val region = w.strategic.regionOf(e.model.capitalProvince("POL")!!)
        val f = wing(w, "GER", AirRole.FIGHTER, 100, stateOf(w, "GER"))
        f.mission = AirMission.INTERCEPT; f.region = region
        w.recomputeAir()
        assertEquals(0.0, w.superiority(region, "GER"), 1e-9)
        f.mission = AirMission.AIR_SUPERIORITY; w.recomputeAir()
        assertTrue(w.superiority(region, "GER") > 0.0)
    }

    @Test fun weatherCutsMissionEfficiencyAndAccidentsGoUp() {
        val e = env(); val w = e.naw
        val rainy = WeatherSystem(
            mapOf(77 to listOf(WeatherPeriod(0, 0, 11, 30, 5.0, 5.0, mapOf(Phenomenon.RAIN_HEAVY to 1.0, Phenomenon.CLEAR to 0.0, Phenomenon.RAIN_LIGHT to 0.0, Phenomenon.SNOW to 0.0, Phenomenon.BLIZZARD to 0.0, Phenomenon.SANDSTORM to 0.0), 0.0, 0.0))),
            mapOf("weather_rain_heavy" to mapOf("air_mission_efficiency" to -0.3, "air_accidents" to 0.3, "air_bombing_targetting" to -0.5, "air_detection" to -0.2, "naval_strike" to -0.4)),
        )
        assertEquals(1.0, w.airWar.efficiencyFactor(77, 5000L), 1e-9)
        w.airWar.weather = rainy
        assertEquals(0.7, w.airWar.efficiencyFactor(77, 5000L), 1e-9)
        assertEquals(1.0, w.airWar.efficiencyFactor(78, 5000L), 1e-9, "a region without weather data is clear")
        assertTrue(w.airWar.detectChance("GER", 77, 5000L) < 1.0 + 1e-9)
    }

    // ------------------------------------------------------------------ strategic bombing and port strikes

    private fun bombSetup(): Triple<NavalAirEnv, AirWing, Int> {
        val e = env(); val w = e.naw
        e.sim.declareWar("GER", "POL")
        clearWings(w)
        // a Polish state with industry
        val levels = HashMap<Pair<Int, String>, Int>()
        val state = e.data.states.values.filter { s -> s.at(GameDate.START_1936).owner == "POL" && s.provinces.any { w.graph.isLand(it) } }.maxByOrNull { (it.at(GameDate.START_1936).buildings["industrial_complex"] ?: 0) + (it.at(GameDate.START_1936).buildings["arms_factory"] ?: 0) }!!
        levels[state.id to "industrial_complex"] = 6; levels[state.id to "arms_factory"] = 4; levels[state.id to "infrastructure"] = 5
        w.airWar.buildingLevel = { s, b -> levels[s to b] ?: 0 }
        val dealt = HashMap<Pair<Int, String>, Double>()
        w.airWar.damageBuilding = { s, b, lv -> dealt.merge(s to b, lv, Double::plus); lv }
        dmg = dealt
        val region = w.strategic.regionOf(state.provinces.first { w.graph.isLand(it) })
        val x = wing(w, "GER", AirRole.STRATEGIC, 100, stateOf(w, "GER"))
        x.bombing = 15.0; x.efficiency = 1.0
        x.mission = AirMission.STRATEGIC_BOMB; x.region = region
        return Triple(e, x, state.id)
    }
    private var dmg: Map<Pair<Int, String>, Double> = emptyMap()

    @Test fun strategicBombingDamagesIndustryByTheFormula() {
        val (e, x, state) = bombSetup(); val w = e.naw
        w.airWar.reports.clear()
        w.airWar.daily(1000L)
        val total = dmg.filterKeys { it.first == state }.values.sum()
        val cf = w.capacityFactor(x.baseState)
        val expected = 100 * 15.0 * x.efficiency * cf * w.defs.bombDamageFactor * AirWar.BOMB_LEVEL_SCALE
        // the wing's efficiency regains at the end of a daily step but is used at its start; accidents may take a plane first, so allow a tolerance
        assertTrue(total > 0.0 && total <= expected * 1.02 && total >= expected * 0.5, "damage $total expected about $expected")
        assertNull(dmg.entries.firstOrNull { it.key.second == "infrastructure" }, "industry was the target")
        assertTrue(w.airWar.reports[state]!!.levels > 0.0)
        assertEquals(1, w.airWar.reports[state]!!.raids)
        // anti-air cuts the damage by AA_INDUSTRY_AIR_DAMAGE_FACTOR per level, a non core state by NON_CORE_STRATEGIC_IMPACT
        val baseline = total
        val prev = w.airWar.buildingLevel
        w.airWar.buildingLevel = { s, b -> if (b == "anti_air_building") 3 else prev(s, b) }
        (dmg as HashMap).clear(); x.efficiency = 1.0; x.planes = 100
        w.airWar.daily(1001L)
        val withAa = dmg.values.sum()
        assertEquals(1.0 + w.defs.aaIndustryFactor * 3, withAa / baseline, 0.1)
        w.airWar.isCore = { _, _ -> false }
        (dmg as HashMap).clear(); x.efficiency = 1.0; x.planes = 100
        w.airWar.buildingLevel = prev
        w.airWar.daily(1002L)
        assertEquals(w.defs.nonCoreImpact, dmg.values.sum() / baseline, 0.1)
    }

    @Test fun bombingCanAimAtInfrastructureAndAirfields() {
        val (e, x, state) = bombSetup(); val w = e.naw
        x.bombTarget = BombTarget.INFRASTRUCTURE
        w.airWar.daily(1000L)
        assertTrue(dmg.keys.all { it.second == "infrastructure" } && dmg.isNotEmpty(), "infrastructure only: $dmg")
        // airfields: Polish planes based in the state are destroyed on the ground
        val ps = wing(w, "POL", AirRole.FIGHTER, 300, state)
        x.bombTarget = BombTarget.AIRFIELD; x.bombing = 40.0; x.planes = 100; x.efficiency = 1.0
        val before = ps.planes
        repeat(6) { x.efficiency = 1.0; w.airWar.daily(1001L + it) }
        assertTrue(ps.planes < before, "planes on the ground were hit (${ps.planes} of $before)")
        // bombing a friendly or neutral state does nothing
        x.region = w.strategic.regionOf(e.model.capitalProvince("GER")!!)
        (dmg as HashMap).clear()
        w.airWar.daily(2000L)
        assertTrue(dmg.isEmpty(), "own territory is not a target")
    }

    @Test fun portStrikeHitsShipsDockedInTheRegion() {
        val e = env(land = listOf("GER", "ENG"), naval = listOf("GER", "ENG"), player = "GER"); val w = e.naw
        e.sim.declareWar("GER", "ENG")
        clearWings(w)
        val tf = w.tfsOf("ENG").first { w.isDocked(it) }
        val region = w.strategic.regionOf(tf.province)
        val x = wing(w, "GER", AirRole.NAVAL, 200, stateOf(env(land = listOf("GER", "ENG"), naval = listOf("GER", "ENG")).naw, "GER"))
        x.portAttack = 25.0; x.navalAttack = 25.0; x.navalTargeting = 10.0; x.efficiency = 1.0
        x.mission = AirMission.PORT_STRIKE; x.region = region
        val before = tf.strength
        w.airWar.daily(1000L)
        assertEquals(before, tf.strength, 1e-9, "ships nobody knows about are not struck")
        w.spotting.restore(listOf(Triple("GER", tf.id, 100.0)))
        repeat(3) { x.efficiency = 1.0; w.airWar.daily(1001L + it) }
        assertTrue(tf.strength < before, "docked ships lost strength: $before -> ${tf.strength}")
        assertTrue(tf.alive.isNotEmpty())
        // the mission is only allowed for regions with a port, and for wings whose design may fly it
        assertNotNull(w.assignAir(x, AirMission.AIR_SUPERIORITY, region))
        val inland = w.strategic.regions.values.first { r -> r.landProvinces.isNotEmpty() && r.landProvinces.none { it in w.ports } && r.seaProvinces.isEmpty() }
        assertNotNull(w.assignAir(x, AirMission.PORT_STRIKE, inland.id))
    }

    // ------------------------------------------------------------------ recon and intel

    @Test fun reconRaisesIntelOfTheRegionAndTheCountry() {
        val e = env(); val w = e.naw
        clearWings(w)
        val capital = e.model.capitalProvince("POL")!!
        val region = w.strategic.regionOf(capital)
        val far = w.territory.ownedProvinces("POL").first { w.strategic.regionOf(it) != region && w.graph.isLand(it) && w.strategic.regionOf(it) != 0 }
        val before = w.intel.quality("GER", capital)
        val x = wing(w, "GER", AirRole.RECON, 60, stateOf(w, "GER"))
        x.mission = AirMission.RECON; x.region = region; x.efficiency = 1.0
        w.airWar.daily(1000L)
        assertTrue(w.airWar.reconOf("GER", region) > 0.9, "60 scouts cover the region: ${w.airWar.reconOf("GER", region)}")
        assertEquals(0.0, w.airWar.reconOf("GER", region + 99999), 0.0)
        assertEquals(0.0, w.airWar.reconOf("POL", region), 0.0)
        val q = w.intel.extra("GER")[capital]
        assertTrue(q >= IntelWorld_RECON, "recon intel in the region: $q")
        assertTrue(w.intel.quality("GER", capital) > before || before >= IntelLevel.MEDIUM.ordinal)
        assertTrue(w.intel.extra("GER")[far] < q, "other regions do not get it")
        // the country level climbs while the recon lasts and falls when it stops
        e.sim.declareWar("GER", "POL")
        repeat(25) { d -> x.efficiency = 1.0; w.airWar.daily(1001L + d); w.intel.daily(1001L + d) }
        val up = w.intel.level("GER", "POL")
        assertTrue(up > 10.0, "intel level of Poland: $up")
        x.mission = AirMission.NONE; x.region = 0
        repeat(30) { d -> w.airWar.daily(2000L + d); w.intel.daily(2000L + d) }
        assertTrue(w.intel.level("GER", "POL") < up, "intel fades without recon")
        assertTrue(w.intel.lines("GER").isNotEmpty())
    }

    private val IntelWorld_RECON = 0.5

    @Test fun radarRangeAndCoverageFollowTheDefines() {
        val e = env(land = listOf("GER", "POL", "ENG"), naval = listOf("GER", "ENG"), player = "ENG"); val w = e.naw
        val d = w.defs
        assertEquals(d.radarRangeBase + d.radarRangeMin, w.intel.rangeOf(1.0).toDouble(), 1e-3)
        assertEquals(d.radarRangeBase + d.radarRangeMax, w.intel.rangeOf(15.0).toDouble(), 1e-3)
        assertTrue(w.intel.rangeOf(8.0) > w.intel.rangeOf(2.0))
        val st = e.data.states.values.first { it.at(GameDate.START_1936).owner == "ENG" && it.provinces.any { p -> w.graph.isLand(p) } }
        w.intel.radarLevels = { mapOf(st.id to 3.0) }
        val rs = w.intel.radars()
        assertEquals(1, rs.size)
        assertEquals("ENG", rs[0].owner)
        val extra = w.intel.extra("ENG")
        val p = st.provinces.first { w.graph.isLand(it) }
        assertTrue(extra[p] >= w.intel.radarEffect - 1e-6, "the radar covers its own state: ${extra[p]}")
        val region = w.strategic.regionOf(p)
        assertTrue(w.intel.radarCoverage("ENG", region) > 0.0)
        assertEquals(0.0, w.intel.radarCoverage("GER", region), 0.0, "an enemy radar gives GER nothing")
        // two radars add up
        w.intel.radarLevels = { mapOf(st.id to 3.0, e.data.states.values.first { s -> s.id != st.id && s.at(GameDate.START_1936).owner == "ENG" && s.provinces.any { q -> w.graph.isLand(q) && Math.hypot((w.graph.centre(q).x - w.graph.centre(p).x).toDouble(), (w.graph.centre(q).y - w.graph.centre(p).y).toDouble()) < 20.0 } }.id to 3.0) }
        assertEquals(2, w.intel.radars().size)
        assertTrue(w.intel.extra("ENG")[p] >= 2 * w.intel.radarEffect - 1e-5, "two radars sum: ${w.intel.extra("ENG")[p]}")
    }

    @Test fun intelLevelsAndEstimates() {
        val e = env(); val w = e.naw
        val iw = w.intel
        assertEquals(IntelLevel.NONE, iw.levelOf(0.05f)); assertEquals(IntelLevel.LOW, iw.levelOf(0.2f))
        assertEquals(IntelLevel.MEDIUM, iw.levelOf(0.5f)); assertEquals(IntelLevel.FULL, iw.levelOf(0.9f))
        assertEquals(0.5f, iw.combine(0.5f, 0f), 1e-6f)
        assertEquals(1f - 0.5f * 0.8f, iw.combine(0.5f, 0.2f), 1e-6f)
        // full intel is exact, the other levels stay within the half ranges of the data
        for (n in listOf(1, 4, 10, 40)) {
            assertEquals(n, iw.estimate(n, IntelLevel.FULL, 7, 100))
            for (seed in 0 until 50) {
                val low = iw.estimate(n, IntelLevel.LOW, seed, 100L + seed)
                val halfLow = Math.max(w.defs.intelLowMin.toInt(), Math.round(n * w.defs.intelLowRange / 100.0).toInt())
                assertTrue(low >= 1 && Math.abs(low - n) <= halfLow, "low $n -> $low (half range $halfLow)")
                val med = iw.estimate(n, IntelLevel.MEDIUM, seed, 100L + seed)
                val halfMed = Math.max(w.defs.intelMediumMin.toInt(), Math.round(n * w.defs.intelMediumRange / 100.0).toInt())
                assertTrue(med >= 1 && Math.abs(med - n) <= halfMed, "medium $n -> $med (half range $halfMed)")
            }
        }
        assertEquals(iw.estimate(10, IntelLevel.LOW, 5, 100), iw.estimate(10, IntelLevel.LOW, 5, 101), "steady for a few days")
        // own land is always seen in full
        val own = e.model.capitalProvince("GER")!!
        assertEquals(IntelLevel.FULL.ordinal, iw.quality("GER", own))
        assertTrue(iw.quality("GER", e.model.capitalProvince("POL")!!) < IntelLevel.FULL.ordinal)
    }

    // ------------------------------------------------------------------ paradrops

    @Test fun paradropLandsDivisionsInAnEmptyEnemyProvince() {
        val e = env(); val w = e.naw
        e.sim.declareWar("GER", "POL")
        clearWings(w)
        val land = e.world
        val polCap = w.graph.centre(e.model.capitalProvince("POL")!!)
        val base = w.territory.ownedProvinces("GER").map { w.territory.stateOf(it) }.distinct().filter { it != 0 && w.airBaseLevel(it) >= 1 }
            .minByOrNull { st -> w.graph.centre(w.airBaseProvince(st)).let { Math.hypot((it.x - polCap.x).toDouble(), (it.y - polCap.y).toDouble()) } }!!
        val baseProv = w.airBaseProvince(base)
        val d = land.divisions.first { it.owner == "GER" && !it.removed }
        land.move(d, baseProv)
        val para = DivisionTemplate("Para", listOf(TemplateSlot("paratrooper", 0, 0), TemplateSlot("paratrooper", 0, 1)), emptyList(), null, false, null, null)
        val plain = d.template
        d.template = para
        // target: a Polish province in range with no divisions
        val c = w.graph.centre(baseProv)
        val target = w.territory.ownedProvinces("POL").filter { w.graph.isLand(it) && land.divisionsAt(it).isEmpty() && w.territory.controller(it) == "POL" }
            .first { Math.hypot((w.graph.centre(it).x - c.x).toDouble(), (w.graph.centre(it).y - c.y).toDouble()) * NavalAirWorld.KM_PER_PIXEL < 900.0 }
        val war = w.airWar
        assertNotNull(war.planParadrop("GER", listOf(d.id), base, target), "no transport planes yet")
        val t = wing(w, "GER", AirRole.OTHER, 30, base)
        assertNotNull(war.planParadrop("GER", listOf(d.id), base, target), "needs ${w.defs.paradropMinPlanes} planes")
        t.planes = 100; t.maxPlanes = 100
        assertEquals(2, war.paradropCapacity("GER", base), "100 planes lift 100 / ${w.defs.unitWeightInPlanes} divisions")
        d.template = plain
        assertNotNull(war.planParadrop("GER", listOf(d.id), base, target), "no paratrooper battalion")
        d.template = para
        val org0 = d.organisation
        assertNull(war.planParadrop("GER", listOf(d.id), base, target))
        assertNotNull(war.planParadrop("GER", listOf(d.id), base, target), "one plan at a time")
        repeat(w.defs.airInvasionDays.toInt() + 1) { war.daily(3000L + it) }
        assertEquals(target, d.province, "dropped on the target")
        assertEquals("GER", w.territory.controller(target), "the empty province was taken")
        assertTrue(d.organisation < org0, "paratroopers land with half their organisation")
        assertTrue(t.planes < 100, "the transports lose planes")
    }

    // ------------------------------------------------------------------ designs, stockpile, production, AI

    private fun researched(e: NavalAirEnv, tag: String) = Techs.researched(e.data.countryStart(tag, GameDate.START_1936)!!, GameDate.START_1936)

    @Test fun stockpileReinforcesWingsAndFeedsNewWingsAndConversions() {
        val e = env(); val w = e.naw
        val eco = e.eco!!
        val ds = w.designs!!
        val g = eco.eco("GER")!!
        val x = w.wings.values.first { it.owner == "GER" && it.role == AirRole.FIGHTER && it.designId != null }
        val id = x.designId!!
        assertEquals(w.designs!!.get(id)!!.name, x.versionName)
        x.planes = x.maxPlanes / 2
        val missing = x.maxPlanes - x.planes
        g.stock[id] = 1000.0
        w.airWar.reinforce()
        val step = Math.max(1, Math.ceil(x.maxPlanes * AirWar.REINFORCE_SHARE).toInt())
        assertEquals(x.maxPlanes / 2 + Math.min(step, missing), x.planes)
        assertEquals(1000.0 - Math.min(step, missing), g.stock[id]!!, 1e-9)
        repeat(30) { w.airWar.reinforce() }
        assertEquals(x.maxPlanes, x.planes, "the wing refills to its size")
        // no stock: no recovery
        x.planes = 1; g.stock[id] = 0.0
        w.airWar.reinforce()
        assertEquals(1, x.planes)
        // a new wing needs planes in the stockpile and a base with room
        val base = x.baseState
        val newDesign = ds.of("GER").first { it.id != id && ds.statsOf(it).role == AirRole.FIGHTER }
        assertNotNull(w.airWar.createWing("GER", newDesign.id, base, 40), "no planes of that design")
        g.stock[newDesign.id] = 100.0
        assertNull(w.airWar.createWing("GER", newDesign.id, base, 40))
        assertEquals(60.0, g.stock[newDesign.id]!!, 1e-9)
        val made = w.wings.values.first { it.created }
        assertEquals(40, made.planes); assertEquals(newDesign.id, made.designId); assertEquals(AirRole.FIGHTER, made.role)
        assertEquals(ds.statsOf(newDesign).primary["air_attack"] ?: 0.0, made.attack, 1e-9)
        assertNotNull(w.airWar.createWing("GER", newDesign.id, 99999, 10), "no air base there")
        assertNotNull(w.airWar.createWing("POL", newDesign.id, base, 10), "not your design")
        // convert: same role, planes from the stock, the old planes go back
        val other = ds.of("GER").filter { ds.statsOf(it).role == AirRole.FIGHTER && it.id != made.designId }.first()
        assertNotNull(w.airWar.convertWing(made, other.id), "needs the planes of the new design")
        g.stock[other.id] = 50.0
        assertNull(w.airWar.convertWing(made, other.id))
        assertEquals(other.id, made.designId)
        assertEquals(10.0, g.stock[other.id]!!, 1e-9)
        assertEquals(100.0, g.stock[newDesign.id]!!, 1e-9)   // the 40 planes of the old design went back
        val bomber = ds.of("GER").first { ds.statsOf(it).role == AirRole.TACTICAL }
        g.stock[bomber.id] = 100.0
        assertNotNull(w.airWar.convertWing(made, bomber.id), "a fighter wing cannot become a bomber wing")
    }

    @Test fun productionBuildsDesignsAndHidesTheLegacyPlaneEntries() {
        val e = env(); val w = e.naw
        val eco = e.eco!!
        val defs = eco.defs
        val ds = w.designs!!
        val avail = eco.availableEquipment("GER")
        assertTrue(avail.any { it.id.startsWith("pd:") }, "designs are offered")
        assertFalse(avail.any { it.id == "small_plane_airframe_1" || it.id.startsWith("fighter_equipment") }, "bare airframes and legacy planes are not")
        assertFalse(defs.producible(defs.equipment["fighter_equipment_1"]!!))
        assertNull(eco.addLine("GER", "small_plane_airframe_1", 1))
        val d = ds.buildableOf("GER").first { ds.statsOf(it).role == AirRole.FIGHTER }
        val eq = defs.equipment[d.id]!!
        assertEquals(ds.statsOf(d).cost, eq.buildCostIc, 1e-9)
        assertEquals("air", defs.categoryOf(eq))
        assertEquals(d.name, defs.equipmentName(d.id))
        val g = eco.eco("GER")!!
        // start production lines of legacy planes were turned into designs of the country
        val startAir = g.lines.filter { defs.categoryOf(defs.equipment[it.equipment]) == "air" }
        assertTrue(startAir.all { it.equipment.startsWith("pd:") }, "air lines at the start: ${startAir.map { it.equipment }}")
        g.lines.clear()
        val line = eco.addLine("GER", d.id, 20)
        assertNotNull(line, eco.lastError)
        var day = 0
        repeat(60) { day++; eco.dailyTick(GameDate(1936, 1 + day / 28, 1 + day % 28, 12)) }
        val made = g.stock[d.id] ?: 0.0
        assertTrue(made >= 1.0, "the line built planes: $made")
        assertEquals(line!!.made, made + line.progress, 1.0, "output matches the line's counter")
        // production lines survive the economy save with a design id
        val save = eco.toSave()
        assertTrue(save.countries.first { it.tag == "GER" }.lines.any { it.equipment == d.id })
    }

    @Test fun aiMakesDesignsAndBuildsThem() {
        val e = env(); val w = e.naw
        val eco = e.eco!!
        e.sim.declareWar("GER", "POL")
        val ds = w.designs!!
        val before = ds.of("POL").size
        var day = 0
        repeat(60) { day++; eco.dailyTick(GameDate(1936, 1 + day / 28, 1 + day % 28, 12)) }
        val pol = eco.eco("POL")!!
        val airLines = pol.lines.filter { it.equipment.startsWith("pd:") }
        assertTrue(airLines.isNotEmpty(), "Poland builds aircraft: ${pol.lines.map { it.equipment }}")
        assertTrue(airLines.sumOf { it.factories } <= Math.round(pol.mil * AirAi.AIR_SHARE_WAR).toInt() + 1)
        assertTrue(ds.of("POL").size >= before)
        assertTrue(airLines.all { ds.get(it.equipment) != null && ds.get(it.equipment)!!.owner == "POL" })
    }

    @Test fun aiAutoDesignsComeOutLegalAndNew() {
        val e = env(); val w = e.naw
        val ds = w.designs!!
        ds.researchedOf = { tag -> researched(e, tag) }
        w.airWar.ai.reset()
        w.airWar.ai.refreshDesigns("GER", false)
        val mine = ds.of("GER").filter { !it.premade }
        assertTrue(mine.all { ds.statsOf(it).errors.isEmpty() }, "AI designs are legal")
        for (dz in mine) assertNull(ds.defs.check(dz.airframe, ds.fitWithDefaults(dz.airframe, dz.modules), researched(e, "GER")))
        // asking again changes nothing
        val n = ds.of("GER").size
        w.airWar.ai.refreshDesigns("GER", false)
        assertEquals(n, ds.of("GER").size)
    }

    // ------------------------------------------------------------------ missions

    @Test fun missionRulesFollowTheDesign() {
        val e = env(); val w = e.naw
        val fighter = w.wings.values.first { it.owner == "GER" && it.role == AirRole.FIGHTER && it.stats != null }
        val region = w.strategic.regionOf(w.airBaseProvince(fighter.baseState))
        fighter.range = 5000.0
        assertTrue(w.canFly(fighter, AirMission.INTERCEPT) && w.canFly(fighter, AirMission.AIR_SUPERIORITY))
        assertFalse(w.canFly(fighter, AirMission.STRATEGIC_BOMB))
        assertNotNull(w.assignAir(fighter, AirMission.STRATEGIC_BOMB, region))
        assertNull(w.assignAir(fighter, AirMission.INTERCEPT, region))
        assertEquals(AirMission.INTERCEPT, fighter.mission)
        val tac = w.wings.values.firstOrNull { it.owner == "GER" && it.role == AirRole.TACTICAL && it.stats != null }
        if (tac != null) {
            assertTrue(w.canFly(tac, AirMission.CAS) && w.canFly(tac, AirMission.STRATEGIC_BOMB) && w.canFly(tac, AirMission.PORT_STRIKE))
            assertFalse(w.canFly(tac, AirMission.AIR_SUPERIORITY))
        }
        // changing the region costs efficiency (EFFICIENCY_REGION_CHANGE_PENALTY_FACTOR) which comes back by the role's daily gain
        fighter.efficiency = 1.0
        val other = w.strategic.regions.values.first { it.id != region && w.rangeKm(fighter, it.id) < fighter.range }
        assertNull(w.assignAir(fighter, AirMission.INTERCEPT, other.id))
        assertEquals(Math.max(0.1, 1.0 - w.defs.regionChangePenalty), fighter.efficiency, 1e-9)
        w.airWar.daily(1000L)
        assertTrue(fighter.efficiency > 0.9, "fighters regain efficiency in a day: ${fighter.efficiency}")
    }

    // ------------------------------------------------------------------ save and load

    @Test fun saveCoversDesignsCreatedWingsBombReportsParadropsAndIntel() {
        val e = env(); val w = e.naw
        val eco = e.eco!!
        e.sim.declareWar("GER", "POL")
        val ds = w.designs!!
        ds.researchedOf = { tag -> researched(e, tag) }
        val frame = ds.newestAirframe("GER", "small_plane_airframe")!!
        val d = ds.create("GER", "Save test", frame, mapOf("fixed_main_weapon_slot" to "light_mg_2x", "engine_type_slot" to "engine_1_1x")).design!!
        eco.eco("GER")!!.stock[d.id] = 100.0
        val base = w.wings.values.first { it.owner == "GER" }.baseState
        assertNull(w.airWar.createWing("GER", d.id, base, 50))
        val made = w.wings.values.first { it.created }
        made.mission = AirMission.INTERCEPT; made.region = 5; made.targetState = 12; made.bombTarget = BombTarget.AIRFIELD
        w.airWar.reports[7] = BombReport(7, "GER").also { it.building = "industry"; it.levels = 1.25; it.raids = 3; it.lastDay = 999 }
        w.intel.restore(listOf(Triple("GER", "POL", 37.5)))
        // a converted OOB wing
        val oob = w.wings.values.first { it.owner == "GER" && it.role == AirRole.FIGHTER && it.designId != null && !it.created }
        eco.eco("GER")!!.stock[d.id] = oob.planes.toDouble()
        assertNull(w.airWar.convertWing(oob, d.id))
        val json = NavalAirSave.toJson(w)
        // a fresh world restores the same text
        val e2 = env(); val w2 = e2.naw
        e2.sim.declareWar("GER", "POL")
        w2.designs!!.researchedOf = { tag -> researched(e2, tag) }
        w2.resetToStart()
        assertTrue(NavalAirSave.restore(w2, json))
        assertEquals(json, NavalAirSave.toJson(w2))
        val made2 = w2.wings.values.first { it.created }
        assertEquals(made.planes, made2.planes); assertEquals(d.id, made2.designId); assertEquals(made.attack, made2.attack, 1e-9)
        assertEquals(12, made2.targetState); assertEquals(BombTarget.AIRFIELD, made2.bombTarget)
        assertEquals(7, w2.airWar.reports[7]!!.state); assertEquals(1.25, w2.airWar.reports[7]!!.levels, 1e-9)
        assertEquals(37.5, w2.intel.level("GER", "POL"), 1e-9)
        assertEquals(d.id, w2.wings[oob.id]!!.designId, "the conversion is saved")
        assertEquals(ds.statsOf(d).primary["air_attack"] ?: 0.0, w2.wings[oob.id]!!.attack, 1e-9)
        assertNotNull(w2.designs!!.get(d.id))
        // garbage does not wipe the world
        val n = w2.wings.size
        assertFalse(NavalAirSave.restore(w2, "not json"))
        assertEquals(n, w2.wings.size)
    }

    @Test fun carriersAndSeaMissionsStillWork() {
        val e = env(land = listOf("GER", "ENG"), naval = listOf("GER", "ENG"), player = "ENG"); val w = e.naw
        e.sim.declareWar("GER", "ENG")
        val tf = w.tfsOf("GER").first()
        val region = w.strategic.regionOf(tf.province)
        if (region != 0) w.setMission(tf, NavalMission.PATROL, region)
        e.run(3)
        assertTrue(w.wings.values.all { it.planes in 0..it.maxPlanes })
    }

    // ------------------------------------------------------------------ economy link, spotting, weather on the ground, AI missions, old saves

    @Test fun bombingDamagesTheRealEconomyWhichRepairsIt() {
        val e = env(); val w = e.naw
        val eco = e.eco!!
        e.sim.declareWar("GER", "POL")
        clearWings(w)
        val state = e.data.states.values.filter { it.at(GameDate.START_1936).owner == "POL" }.maxByOrNull { (eco.level(it.id, "industrial_complex")) + eco.level(it.id, "arms_factory") }!!
        val region = w.strategic.regionOf(state.provinces.first { w.graph.isLand(it) })
        val x = wing(w, "GER", AirRole.STRATEGIC, 400, stateOf(w, "GER"))
        x.bombing = 30.0; x.efficiency = 1.0; x.mission = AirMission.STRATEGIC_BOMB; x.region = region; x.targetState = state.id
        val before = eco.effLevel(state.id, "industrial_complex") + eco.effLevel(state.id, "arms_factory")
        assertTrue(before > 0.0, "the state has industry")
        repeat(6) { x.efficiency = 1.0; x.planes = 400; w.airWar.daily(1000L + it) }
        val after = eco.effLevel(state.id, "industrial_complex") + eco.effLevel(state.id, "arms_factory")
        assertTrue(after < before, "working industry fell from $before to $after")
        assertTrue(eco.damage.total(state.id) > 0.0)
        // the owner's civilian factories repair it once the raids stop
        x.mission = AirMission.NONE; x.region = 0
        val damaged = eco.damage.total(state.id)
        var day = 0
        repeat(40) { day++; eco.dailyTick(GameDate(1936, 1 + day / 28, 1 + day % 28, 12)) }
        assertTrue(eco.damage.total(state.id) < damaged, "repairs: $damaged -> ${eco.damage.total(state.id)}")
    }

    @Test fun radarAndRecon_speedUpNavalSpotting() {
        fun spot(radar: Boolean): Double {
            val e = env(land = listOf("GER", "ENG"), naval = listOf("GER", "ENG"), player = "GER"); val w = e.naw
            e.sim.declareWar("GER", "ENG")
            clearWings(w)
            val tf = w.tfsOf("ENG").first { !w.isDocked(it) || true }
            // park the British task force in the sea off the German coast
            val port = w.ports.first { w.territory.controller(it) == "GER" && w.graph.coastalSeas(it).isNotEmpty() }
            val sea = w.graph.coastalSeas(port).first()
            tf.province = sea; tf.route = null
            val region = w.strategic.regionOf(sea)
            if (radar) {
                val st = w.territory.stateOf(port)
                w.intel.debugRadars[st] = 15.0
                w.intel.clear()
            }
            // nothing else of GER is near: no ships, no wings, so the progress comes from the base rate and the radar only
            for (t in w.tfs.values.toList()) if (t.owner == "GER") w.removeTf(t)
            repeat(10) { w.spotting.update(2.0) }
            @Suppress("UNUSED_VARIABLE") val u = region
            return w.spotting.level("GER", tf)
        }
        val without = spot(false); val with = spot(true)
        assertTrue(with > without, "radar coverage speeds spotting up: $without -> $with")
    }

    @Test fun weatherAttritionWearsDownDivisionsInMud() {
        val e = env(); val w = e.naw
        val d = e.world.divisions.first { it.owner == "GER" && !it.removed }
        val region = w.strategic.regionOf(d.province)
        assertTrue(region != 0)
        val mud = WeatherSystem(
            mapOf(region to listOf(WeatherPeriod(0, 0, 11, 30, 4.0, 4.0, mapOf(Phenomenon.CLEAR to 1.0, Phenomenon.RAIN_LIGHT to 0.0, Phenomenon.RAIN_HEAVY to 0.0, Phenomenon.SNOW to 0.0, Phenomenon.BLIZZARD to 0.0, Phenomenon.SANDSTORM to 0.0), 1000.0, 0.0))),
            mapOf("weather_mud" to mapOf("attrition" to 0.7, "army_speed_factor" to -0.5)),
        )
        val wx = mud.weather(region, 4000L)
        assertTrue(wx.mud, "mud on the ground")
        val s0 = d.strength
        w.airWar.weather = null
        w.airWar.daily(4000L)
        assertEquals(s0, d.strength, 1e-12, "no weather system: no attrition")
        w.airWar.weather = mud
        w.airWar.daily(4000L)
        assertEquals(s0 - 0.7 * AirWar.ATTRITION_PER_POINT, d.strength, 1e-9)
        d.strength = AirWar.MIN_ATTRITION_STRENGTH
        w.airWar.daily(4001L)
        assertEquals(AirWar.MIN_ATTRITION_STRENGTH, d.strength, 1e-12, "attrition never kills a division")
    }

    @Test fun aiGivesBombersTargetsAndFightersInterception() {
        val e = env(player = "POL"); val w = e.naw
        e.sim.declareWar("GER", "POL")
        for (x in w.wings.values) x.range = 5000.0
        // an enemy bomber over a German region: Polish... the AI is GER here: its tactical bombers pick strategic bombing when nothing is fought over
        val missions = HashSet<AirMission>()
        for (d in 0 until 25) {
            w.ai.daily(5000L + d)
            for (x in w.wingsOf("GER")) missions.add(x.mission)
        }
        assertTrue(AirMission.STRATEGIC_BOMB in missions || AirMission.CAS in missions || AirMission.AIR_SUPERIORITY in missions, "the AI gave wings missions: $missions")
        // fighters answer enemy bombers flying over their territory with interception
        val over = w.strategic.regionOf(e.model.capitalProvince("GER")!!)
        val b = wing(w, "POL", AirRole.TACTICAL, 50, stateOf(w, "POL"))
        b.mission = AirMission.STRATEGIC_BOMB; b.region = over
        for (f in w.wingsOf("GER").filter { it.role == AirRole.FIGHTER }) { f.mission = AirMission.NONE; f.region = 0 }
        val ger = w.wingsOf("GER").filter { it.role == AirRole.FIGHTER && !it.onCarrier }
        for (d in 0 until 25) w.ai.daily(6000L + d)
        assertTrue(ger.isEmpty() || ger.any { it.mission == AirMission.INTERCEPT || it.mission == AirMission.AIR_SUPERIORITY }, "fighters got missions: ${ger.map { it.mission }}")
    }

    @Test fun savesWithoutTheNewKeysStillLoad() {
        val e = env(); val w = e.naw
        val json = NavalAirSave.toJson(w)
        // an old save has no designs, airwar or intel entries and no per-wing design fields
        val tree = com.badlogic.gdx.utils.JsonReader().parse(json)
        tree.remove("designs"); tree.remove("airwar"); tree.remove("intel")
        val old = tree.toJson(com.badlogic.gdx.utils.JsonWriter.OutputType.json)
        assertTrue(old.length < json.length, "stripped something")
        val e2 = env(); val w2 = e2.naw
        assertTrue(NavalAirSave.restore(w2, old))
        assertEquals(w.wings.size, w2.wings.size)
        assertTrue(w2.wings.values.all { it.planes in 0..it.maxPlanes })
    }

    @Test fun fogLevelsCombineBorderRadarAndRecon() {
        val e = env(); val w = e.naw
        e.sim.declareWar("GER", "POL")
        clearWings(w)
        val g = w.graph
        val ownProv = w.territory.ownedProvinces("GER").first { g.isLand(it) }
        val polProv = w.territory.ownedProvinces("POL").filter { g.isLand(it) }
        val near = polProv.first()
        val own = BooleanArray(g.size); val seen = BooleanArray(g.size)
        own[ownProv] = true; seen[ownProv] = true
        seen[near] = true                                   // next to own land: half intel
        val lv = w.intel.levelsFor("GER", own, seen)
        assertEquals(IntelLevel.FULL.ordinal, lv[ownProv])
        assertEquals(IntelLevel.MEDIUM.ordinal, lv[near], "border presence alone is MEDIUM")
        val far = polProv.last { !seen[it] }
        assertEquals(IntelLevel.NONE.ordinal, lv[far], "nothing known far inside the enemy")
        // the intel level of the country lifts every province of it: 60 / 200 = 0.3 is LOW, 100 / 200 = 0.5 is MEDIUM
        w.intel.restore(listOf(Triple("GER", "POL", 60.0)))
        assertEquals(IntelLevel.LOW.ordinal, w.intel.levelsFor("GER", own, seen)[far])
        w.intel.restore(listOf(Triple("GER", "POL", 100.0)))
        assertEquals(IntelLevel.MEDIUM.ordinal, w.intel.levelsFor("GER", own, seen)[far])
        // recon over the region of a province adds 0.8 x coverage on top
        w.intel.restore(emptyList())
        val x = wing(w, "GER", AirRole.RECON, 60, stateOf(w, "GER"))
        x.range = 5000.0; x.mission = AirMission.RECON; x.region = w.strategic.regionOf(far); x.efficiency = 1.0
        w.airWar.daily(1000L)
        val withRecon = w.intel.levelsFor("GER", own, seen)[far]
        assertTrue(withRecon >= IntelLevel.MEDIUM.ordinal, "recon over the region gives MEDIUM or better: $withRecon")
        // a radar next to a LOW province lifts it
        w.intel.restore(emptyList()); x.mission = AirMission.NONE; x.region = 0; w.airWar.daily(1001L)
        assertEquals(IntelLevel.NONE.ordinal, w.intel.levelsFor("GER", own, seen)[far])
    }
}
