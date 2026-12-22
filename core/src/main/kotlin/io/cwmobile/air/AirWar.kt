package io.cwmobile.air

import io.cwmobile.navalair.AirMission
import io.cwmobile.navalair.AirRole
import io.cwmobile.navalair.AirWing
import io.cwmobile.navalair.BombTarget
import io.cwmobile.navalair.NavalAirWorld
import io.cwmobile.navalair.strikeSortie
import java.util.Random

/** What strategic bombing did to one state (panels and the log). */
class BombReport(val state: Int, val by: String) {
    var building: String = ""
    var levels: Double = 0.0
    var planesLost: Int = 0
    var lastDay: Long = 0
    var raids: Int = 0
}

/**
 * The air war of the navy and air layer, one step a day (see [NavalAirWorld.airDaily]). SIMPLIFIED everywhere and none of it is the PC rule, but every
 * number that the game's `common/defines` (NAir, NMilitary, NBuildings) and equipment files provide is taken from there.
 *
 *  - Reinforcement: a wing whose design is in the stockpile takes up to [REINFORCE_SHARE] of its size a day from it ([stockTake]); wings of designs
 *    nobody builds never recover (the old layer never replenished at all).
 *  - Weather ([WeatherSystem]): the weather of the region on the day changes mission efficiency (`air_mission_efficiency`), accidents (`air_accidents`),
 *    bombing accuracy (`air_bombing_targetting`) and naval strikes (`naval_strike`).
 *  - Air combat per region: fighters on air superiority hunt every enemy wing there, fighters on interception only wings of other kinds (bombers, CAS,
 *    scouts) and only those they detect. Detection chance = `DETECT_CHANCE_FROM_OCCUPATION` x own share of the region + `DETECT_CHANCE_FROM_RADARS` x radar
 *    coverage + `DETECT_CHANCE_FROM_AIRCRAFTS` x own aircraft in the region over `DETECT_CHANCE_FROM_AIRCRAFTS_EFFECTIVE_COUNT`, plus [INTERCEPT_BASE_DETECTION]
 *    (this engine's constant: the data has no number for a wing that waits), times 1 + weather `air_detection`. Kills per day = planes x efficiency x
 *    [AIR_DAILY_LOSS] x the attacker's attack share, scaled by the agility and speed rules of NAir (`COMBAT_BETTER_AGILITY_DAMAGE_REDUCTION` with
 *    `BIGGEST_AGILITY_FACTOR_DIFF`, `COMBAT_BETTER_SPEED_DAMAGE_INCREASE` with `BIGGEST_SPEED_FACTOR_DIFF`), so the designs matter.
 *  - Strategic bombing: planes x design `air_bombing` (the strategic_bomber mission stats) x efficiency x `AIR_WING_BOMB_DAMAGE_FACTOR` x [BOMB_LEVEL_SCALE]
 *    (this engine's scale from bomb points to building levels) x (1 + `AA_INDUSTRY_AIR_DAMAGE_FACTOR` per level of the state's anti-air) x
 *    `NON_CORE_STRATEGIC_IMPACT` in states that are not core of their owner x (1 + weather targetting). The damage goes to the economy's building damage, which the
 *    owner repairs with civilian factories. Airfield raids destroy planes on the ground: bomb points x `BASE_STRATEGIC_BOMBING_HIT_PLANE_CHANCE` x
 *    `..._DAMAGE_FACTOR` x [AIRFIELD_SCALE].
 *  - Port strikes: bombers with a `port_strike` stat (bomb bays, torpedoes) hit the ships docked in the region's ports like a naval strike (three sorties a
 *    day, the target's anti-air shoots back) with the damage times `PORT_STRIKE_DAMAGE_FACTOR`.
 *  - Reconnaissance: scouts (and wings with a recon camera) give the owner recon coverage of the region, read by the intel layer and the naval spotting.
 *  - Paradrops: transport wings with at least `MIN_PLANE_COUNT_PARADROP` planes lift divisions with a paratrooper battalion, one per
 *    `BASE_UNIT_WEIGHT_IN_TRANSPORT_PLANES` planes, after `AIR_INVASION_PREPARE_DAYS` days into an enemy-held province without enemy divisions in range.
 *  - Not modelled: fuel, night, air supply, air experience and aces, fighter escorts as an order, kamikazes, mines, nukes, equipment on the ground at bases.
 */
class AirWar(private val w: NavalAirWorld) {
    var weather: WeatherSystem? = null
    /** Radar coverage of [owner]'s side over a region, 0..1 (set by the intel layer). */
    var radarCoverage: (String, Int) -> Double = { _, _ -> 0.0 }
    /** Planes of design [id] in the stockpile of the owner, take [n] of them (returns the number taken), put [n] back. */
    var stockOf: (String, String) -> Double = { _, _ -> 0.0 }
    var stockTake: (String, String, Double) -> Double = { _, _, _ -> 0.0 }
    var stockPut: (String, String, Double) -> Unit = { _, _, _ -> }
    /** Economy hooks for bombing: building level of a state, damage a building (levels), is the state a core of its owner. */
    var buildingLevel: (Int, String) -> Int = { _, _ -> 0 }
    var damageBuilding: (Int, String, Double) -> Double = { _, _, _ -> 0.0 }
    var isCore: (Int, String) -> Boolean = { _, _ -> true }
    var designs: PlaneDesigns? = null
    val ai = AirAi(w)

    val reports = LinkedHashMap<Int, BombReport>()
    /** Recon coverage today: viewer tag -> region -> 0..1 (rebuilt each day from the wings on a recon mission). */
    val recon = HashMap<String, HashMap<Int, Double>>()
    val paradrops = LinkedHashMap<Int, Paradrop>()
    var nextParadropId = 1
    /** Days with air activity for a quick check by the panels. */
    var version = 0
        private set

    // ------------------------------------------------------------------ weather helpers

    fun weatherOf(region: Int, day: Long): RegionWeather? = weather?.takeIf { it.has(region) }?.weather(region, day)
    fun wxMod(region: Int, day: Long, key: String): Double { val ws = weather ?: return 0.0; val wx = weatherOf(region, day) ?: return 0.0; return ws.mod(wx, key) }

    /** Today's air efficiency factor of the weather in [region] (1 = fine weather). */
    fun efficiencyFactor(region: Int, day: Long): Double = (1.0 + wxMod(region, day, "air_mission_efficiency")).coerceIn(0.05, 1.5)

    // ------------------------------------------------------------------ daily step

    fun daily(day: Long) {
        val t0 = System.nanoTime()
        step(day)
        io.cwmobile.Perf.slow("air.daily", t0)
    }

    private inline fun part(name: String, f: () -> Unit) { val t = System.nanoTime(); f(); io.cwmobile.Perf.slow(name, t) }

    private fun step(day: Long) {
        part("air.reinforce") { reinforce() }
        part("air.weather") { weatherAttrition(day) }
        part("air.combat") { combat(day) }
        part("air.bombing") { bombing(day) }
        part("air.ports") { portStrikes(day) }
        part("air.recon") { reconDaily(day) }
        part("air.para") { paradropsDaily(day) }
        part("air.ai") { ai.daily(day) }
        regain()
        version++
    }

    private fun roleKey(r: AirRole) = when (r) {
        AirRole.FIGHTER -> "FIGHTER"; AirRole.CAS -> "CAS"; AirRole.TACTICAL -> "TACTICAL_BOMBER"; AirRole.NAVAL -> "NAVAL_BOMBER"
        AirRole.STRATEGIC -> "STRATEGIC_BOMBER"; else -> "DEFAULT"
    }

    /** Efficiency comes back by the role's `EFFICIENCY_REGION_CHANGE_DAILY_GAIN_*` a day (fighters and CAS in a day, strategic bombers in two weeks). */
    private fun regain() {
        for (x in w.wings.values) if (x.efficiency < 1.0) x.efficiency = Math.min(1.0, x.efficiency + w.defs.efficiencyGain(roleKey(x.role)))
        for (x in w.wings.values) if (x.planes <= 0 && x.mission != AirMission.NONE) { x.mission = AirMission.NONE; x.region = 0 }
    }

    // ------------------------------------------------------------------ reinforcement, new wings, conversion

    fun reinforce() {
        for (x in w.wings.values) {
            val id = x.designId ?: continue
            if (x.planes >= x.maxPlanes) continue
            val want = Math.min(x.maxPlanes - x.planes, Math.max(1, Math.ceil(x.maxPlanes * REINFORCE_SHARE).toInt()))
            val got = stockTake(x.owner, id, want.toDouble()).toInt()
            if (got > 0) x.planes += got
        }
    }

    /** A design's wing id for an OOB wing (premade variant of the owner), or null. */
    fun designIdOf(x: AirWing): String? {
        val d = designs ?: return null
        val v = x.versionName ?: return null
        val id = d.idFor(x.owner, x.airframe, v)
        return if (d.get(id) != null) id else null
    }

    /** Make a new wing of [size] planes of design [designId] at the air base of [state] from the stockpile. Returns an error text or null. */
    fun createWing(owner: String, designId: String, state: Int, size: Int): String? {
        val ds = designs ?: return "No aircraft designs"
        val d = ds.get(designId) ?: return "Unknown design"
        if (d.owner != owner) return "Not your design"
        val st = ds.statsOf(d)
        if (st.role == AirRole.OTHER) return "That design is not a combat aircraft"
        if (size < 1) return "A wing needs planes"
        if (size > w.defs.airWingMaxSize) return "A wing holds at most ${w.defs.airWingMaxSize} planes"
        if (w.airBaseLevel(state) < 1) return "That state has no air base"
        val p = w.airBaseProvince(state)
        val c = w.territory.controller(p) ?: return "Not your state"
        if (!w.friendly(owner, c)) return "Not your state"
        if (w.basePlanes(state) + size > w.baseCapacity(state) * 2) return "Air base is full"
        if (stockOf(owner, designId) + 1e-6 < size) return "Only ${stockOf(owner, designId).toInt()} planes of this design in the stockpile"
        stockTake(owner, designId, size.toDouble())
        val x = AirWing(w.nextWingId++, owner, d.name, d.airframe, d.name, st.role, size, size, 0.0, 0.0, 0.0, 0.0, 400.0, state)
        x.applyStats(st)
        x.designId = designId; x.created = true
        x.efficiency = 0.3
        w.wings[x.id] = x
        w.bump()
        return null
    }

    /** Swap the design of [x] for [designId] of the same role: needs that many planes of the new design in the stockpile; the old planes go back into it. */
    fun convertWing(x: AirWing, designId: String): String? {
        val ds = designs ?: return "No aircraft designs"
        val d = ds.get(designId) ?: return "Unknown design"
        if (d.owner != x.owner) return "Not your design"
        if (x.onCarrier) return "Carrier groups cannot convert"
        val st = ds.statsOf(d)
        if (st.role != x.role) return "A ${x.role.label.lowercase()} wing needs a design of the same role"
        if (designId == x.designId) return "Already that design"
        if (x.planes <= 0) return "The wing has no planes"
        if (stockOf(x.owner, designId) + 1e-6 < x.planes) return "Needs ${x.planes} planes of the new design in the stockpile (have ${stockOf(x.owner, designId).toInt()})"
        stockTake(x.owner, designId, x.planes.toDouble())
        x.designId?.let { old -> stockPut(x.owner, old, x.planes.toDouble()) }
        x.airframe = d.airframe; x.versionName = d.name
        x.applyStats(st)
        x.designId = designId
        x.efficiency = Math.min(x.efficiency, 0.3)
        if (x.mission != AirMission.NONE && !w.canFly(x, x.mission)) { x.mission = AirMission.NONE; x.region = 0 }
        w.bump()
        return null
    }

    // ------------------------------------------------------------------ weather on the ground

    /** Strength a division loses a day per point of weather attrition (`attrition`, `winter_attrition`, `heat_attrition` of the static modifiers). Engine tuning. */
    private fun weatherAttrition(day: Long) {
        val ws = weather ?: return
        val land = w.world ?: return
        for (d in land.divisions) {
            if (d.removed) continue
            val region = w.strategic.regionOf(d.province)
            if (region == 0) continue
            val wx = ws.weather(region, day)
            val a = ws.groundMod(wx, "attrition") + ws.groundMod(wx, "winter_attrition") + ws.groundMod(wx, "heat_attrition")
            if (a > 0.0 && d.strength > MIN_ATTRITION_STRENGTH) d.strength = Math.max(MIN_ATTRITION_STRENGTH, d.strength - a * ATTRITION_PER_POINT)
        }
    }

    // ------------------------------------------------------------------ detection and combat

    /** Aircraft of [owner]'s side flying in [region] today. */
    private fun aircraftIn(owner: String, region: Int): Int =
        w.wings.values.filter { it.planes > 0 && it.region == region && it.mission != AirMission.NONE && w.friendly(owner, it.owner) }.sumOf { it.planes }

    /** Chance (0..1) that the side of [owner] detects an enemy mission in [region]: the NAir DETECT_CHANCE defines, see the class comment. */
    fun detectChance(owner: String, region: Int, day: Long): Double {
        val rg = w.strategic.region(region) ?: return 0.0
        val d = w.defs
        var mine = 0; var total = 0
        for (p in rg.landProvinces) { total++; val c = w.territory.controller(p); if (c != null && w.friendly(owner, c)) mine++ }
        val share = if (total == 0) 0.0 else mine.toDouble() / total
        val air = Math.min(1.0, aircraftIn(owner, region) / d.detectAircraftCount)
        val base = d.detectOccupation * share + d.detectRadars * radarCoverage(owner, region).coerceIn(0.0, 1.0) + d.detectAircrafts * air + INTERCEPT_BASE_DETECTION
        return (base * (1.0 + wxMod(region, day, "air_detection"))).coerceIn(0.0, 1.0)
    }

    /** Damage multiplier of attacker [a] against [b] from agility and speed (NAir COMBAT_BETTER_*). */
    fun duelFactor(a: AirWing, b: AirWing): Double {
        val d = w.defs
        var f = 1.0
        if (b.agility > a.agility && a.agility > 0.0) {
            val diff = Math.min(b.agility / a.agility, d.agilityDiffCap)
            f -= Math.min(0.9, (diff - 1.0) * d.agilityReduction)
        } else if (b.agility > 0.0 && a.agility > b.agility) f += 0.0
        if (a.speed > b.speed && b.speed > 0.0) {
            val diff = Math.min(a.speed / b.speed, d.speedDiffCap)
            f += (diff - 1.0) * d.speedIncrease
        }
        return f.coerceIn(0.1, 3.0)
    }

    private fun isFighter(x: AirWing) = x.mission == AirMission.AIR_SUPERIORITY || x.mission == AirMission.INTERCEPT

    private fun combat(day: Long) {
        val byRegion = w.wings.values.filter { it.planes > 0 && it.mission != AirMission.NONE && it.region != 0 }.groupBy { it.region }
        for ((region, ws) in byRegion) {
            val rng = Random(day * 1009L + region)
            val wxEff = efficiencyFactor(region, day)
            val acc = 1.0 + wxMod(region, day, "air_accidents")
            val owners = ws.map { it.owner }.toSet()
            if (owners.size > 1) {
                val losses = HashMap<AirWing, Double>()
                val detect = HashMap<String, Double>()
                for (a in ws) {
                    if (!isFighter(a)) continue
                    val victims = ws.filter { w.atWar(a.owner, it.owner) && it.planes > 0 }
                    if (victims.isEmpty()) continue
                    val det = if (a.mission == AirMission.AIR_SUPERIORITY) (1.0 * (1.0 + wxMod(region, day, "air_detection"))).coerceIn(0.0, 1.0) else detect.getOrPut(a.owner) { detectChance(a.owner, region, day) }
                    val weights = victims.map { b ->
                        when {
                            isFighter(b) -> if (a.mission == AirMission.INTERCEPT) 0.4 else 1.0
                            else -> 0.5
                        }
                    }
                    val wsum = weights.sum()
                    for ((i, b) in victims.withIndex()) {
                        val share = weights[i] / wsum
                        val ratio = a.attack / Math.max(1.0, a.attack + b.defence * 0.5 + b.agility * 0.1)
                        // bombers have escorts: friendly fighters on superiority over the region cut the losses of the others
                        val cover = if (isFighter(b)) 0.0 else Math.max(0.0, w.superiority(region, b.owner)) * 0.5
                        val kill = a.planes * a.efficiency * wxEff * AIR_DAILY_LOSS * ratio * w.defs.airDamageScale * share * det * duelFactor(a, b) * (1.0 - cover) * (0.7 + 0.6 * rng.nextDouble()) * VICTIM_SCALE
                        losses.merge(b, kill, Double::plus)
                    }
                }
                for ((b, kill) in losses) {
                    var n = Math.floor(kill).toInt()
                    if (rng.nextDouble() < kill - n) n++
                    n = Math.min(n, b.planes)
                    if (n > 0) {
                        b.planes -= n; b.lost += n
                        ws.filter { isFighter(it) && w.atWar(it.owner, b.owner) }.maxByOrNull { it.planes }?.let { it.kills += n }
                        w.logger?.invoke("air: ${b.name} (${b.owner}) lost $n planes over region $region")
                    }
                }
            }
            // accidents: ACCIDENT_CHANCE_BASE, higher with unreliable designs (ACCIDENT_CHANCE_RELIABILITY_MULT per missing point of reliability) and in bad weather
            for (x in ws) {
                val rel = 1.0 + Math.max(0.0, 1.0 - x.reliability) * w.defs.accidentReliability
                val chance = x.planes * w.defs.airAccidentChance / 100.0 * rel * acc * (if (x.onCarrier) 1.5 else 1.0)
                var n = Math.floor(chance).toInt(); if (rng.nextDouble() < chance - n) n++
                if (n > 0) { x.planes = Math.max(0, x.planes - n); x.lost += n }
            }
        }
    }

    // ------------------------------------------------------------------ strategic bombing

    private val industry = listOf("arms_factory", "industrial_complex", "dockyard")

    private fun statesOf(region: Int): List<Int> {
        val rg = w.strategic.region(region) ?: return emptyList()
        return rg.landProvinces.map { w.territory.stateOf(it) }.filter { it != 0 }.distinct()
    }

    private fun stateOwner(state: Int): String? {
        val p = w.territory.provincesOfState(state).firstOrNull() ?: return null
        return w.territory.owner(p)
    }

    private fun stateController(state: Int): String? {
        val p = w.territory.provincesOfState(state).firstOrNull() ?: return null
        return w.territory.controller(p)
    }

    /** The bombing targets [owner] may pick in [region]: states of countries it is at war with that are still held by the enemy. */
    fun bombableStates(owner: String, region: Int): List<Int> = statesOf(region).filter { s ->
        val c = stateController(s) ?: return@filter false
        w.atWar(owner, c) || (stateOwner(s)?.let { o -> w.atWar(owner, o) && !w.friendly(owner, c) } == true)
    }

    private fun industryValue(state: Int) = industry.sumOf { buildingLevel(state, it) } + buildingLevel(state, "infrastructure") * 0.2

    private fun bombing(day: Long) {
        val bombers = w.wings.values.filter { it.mission == AirMission.STRATEGIC_BOMB && it.planes > 0 && it.region != 0 }
        for (x in bombers) {
            val region = x.region
            val targets = bombableStates(x.owner, region)
            if (targets.isEmpty()) continue
            val state = if (x.targetState in targets) x.targetState else targets.maxByOrNull { industryValue(it) } ?: continue
            val rng = Random(day * 7907L + x.id * 13L)
            val wxAim = (1.0 + wxMod(region, day, "air_bombing_targetting")).coerceIn(0.0, 1.0)
            val eff = x.efficiency * w.capacityFactor(x.baseState) * efficiencyFactor(region, day) * wxAim
            val bombs = x.planes * x.bombing * eff * w.defs.bombDamageFactor
            if (bombs <= 0.0) continue
            val aa = buildingLevel(state, "anti_air_building")
            val aaCut = (1.0 + w.defs.aaIndustryFactor * aa).coerceIn(0.1, 1.0)
            val owner = stateOwner(state) ?: continue
            val core = if (isCore(state, owner)) 1.0 else w.defs.nonCoreImpact
            val levels = bombs * BOMB_LEVEL_SCALE * aaCut * core
            val rep = reports.getOrPut(state) { BombReport(state, x.owner) }
            when (x.bombTarget) {
                BombTarget.AIRFIELD -> {
                    val on = w.wingsInState(state).filter { w.atWar(x.owner, it.owner) && !it.onCarrier }
                    var left = bombs * w.defs.hitPlaneChance * w.defs.hitPlaneDamage * AIRFIELD_SCALE * aaCut
                    for (t in on) {
                        if (left <= 0.0) break
                        var n = Math.min(t.planes, Math.floor(left * (t.planes.toDouble() / on.sumOf { it.planes }.coerceAtLeast(1))).toInt() + (if (rng.nextDouble() < 0.5) 1 else 0))
                        n = Math.min(n, t.planes)
                        if (n > 0) { t.planes -= n; t.lost += n; left -= n; rep.planesLost += n; rep.building = "airfield" }
                    }
                }
                else -> {
                    val kinds = if (x.bombTarget == BombTarget.INFRASTRUCTURE) listOf("infrastructure") else industry
                    val present = kinds.filter { buildingLevel(state, it) > 0 }
                    if (present.isNotEmpty()) {
                        val sum = present.sumOf { buildingLevel(state, it) }
                        var done = 0.0
                        // the heaviest building takes the first and biggest share
                        for (b in present) done += damageBuilding(state, b, levels * buildingLevel(state, b) / sum)
                        if (done > 0.0) { rep.building = if (present.size == 1) present[0] else "industry"; rep.levels += done }
                    }
                }
            }
            // anti-air and interceptors the bombers met are in [combat]; the state's own anti-air also shoots a few down
            if (aa > 0) {
                val lost = x.planes * aa * AA_LOSS_PER_LEVEL * (0.7 + 0.6 * rng.nextDouble())
                var n = Math.floor(lost).toInt(); if (rng.nextDouble() < lost - n) n++
                n = Math.min(n, x.planes)
                if (n > 0) { x.planes -= n; x.lost += n }
            }
            rep.lastDay = day; rep.raids++
            x.lastSortie = x.planes
            w.logger?.invoke("air: strategic bombing of state $state by ${x.name} (${x.owner}): ${"%.2f".format(rep.levels)} levels damaged so far")
        }
    }

    // ------------------------------------------------------------------ port strikes

    private fun portStrikes(day: Long) {
        val strikers = w.wings.values.filter { it.mission == AirMission.PORT_STRIKE && it.planes > 0 && it.region != 0 }
        for (x in strikers) {
            val rg = w.strategic.region(x.region) ?: continue
            val rng = Random(day * 7919L + x.id * 37L)
            val eff = x.efficiency * w.capacityFactor(x.baseState) * efficiencyFactor(x.region, day)
            val wxStrike = (1.0 + wxMod(x.region, day, "naval_strike")).coerceIn(0.05, 1.0)
            val targets = w.tfs.values.filter { e ->
                e.alive.isNotEmpty() && w.atWar(x.owner, e.owner) && w.graph.isLand(e.province) && e.province in rg.provinces && seesDocked(x.owner, e)
            }
            if (targets.isEmpty()) continue
            val cover = Math.max(0.0, -w.superiority(x.region, x.owner))
            for (k in 0 until io.cwmobile.navalair.SORTIES_PER_DAY) {
                val live = targets.filter { it.alive.isNotEmpty() && w.tfs[it.id] != null }
                if (live.isEmpty() || x.planes <= 0) break
                val t = live.maxByOrNull { it.power }!!
                val atk = if (x.portAttack > 0.0) x.portAttack else x.navalAttack
                w.strikeSortie(x, x.planes * io.cwmobile.navalair.STRIKE_READY_SHARE * eff * wxStrike, t, cover, rng, atk * w.defs.portStrikeDamage)
            }
            x.lastSortie = x.planes
        }
    }

    /** Does [owner] know of the ships docked at the port (identified at sea level, or the port lies in a province its intel shows well). */
    private fun seesDocked(owner: String, e: io.cwmobile.navalair.TaskForce): Boolean =
        w.identified(owner, e) || (w.intel.quality(owner, e.province) >= io.cwmobile.intel.IntelLevel.MEDIUM.ordinal)

    // ------------------------------------------------------------------ reconnaissance

    private fun reconDaily(day: Long) {
        recon.clear()
        for (x in w.wings.values) {
            if (x.mission != AirMission.RECON || x.planes <= 0 || x.region == 0) continue
            val eff = x.efficiency * efficiencyFactor(x.region, day) * (1.0 + wxMod(x.region, day, "air_detection")).coerceIn(0.1, 1.0)
            val cov = Math.min(1.0, x.planes / RECON_FULL_PLANES) * eff
            val map = recon.getOrPut(x.owner) { HashMap() }
            map[x.region] = Math.min(1.0, (map[x.region] ?: 0.0) + cov)
        }
    }

    /** Recon coverage of [region] for the side of [viewer] today (0..1). */
    fun reconOf(viewer: String, region: Int): Double {
        var best = 0.0
        for ((o, m) in recon) if (w.friendly(viewer, o)) best = Math.max(best, m[region] ?: 0.0)
        return best
    }

    // ------------------------------------------------------------------ paradrops

    class Paradrop(val id: Int, val owner: String, val divisionIds: List<Int>, val baseState: Int, val target: Int, val prepNeeded: Double) {
        var prepDone = 0.0
        var phase = "PREPARING"
        var note = ""
        val active: Boolean get() = phase == "PREPARING"
    }

    /** Planes of transport wings of [owner] at the air base of [state]. */
    fun transportPlanes(owner: String, state: Int): Int = w.wingsInState(state).filter { it.owner == owner && it.role == AirRole.OTHER && it.stats?.can("paradrop") != false && !it.onCarrier }.sumOf { it.planes }

    fun paradropCapacity(owner: String, state: Int): Int {
        val planes = transportPlanes(owner, state)
        if (planes < w.defs.paradropMinPlanes) return 0
        return Math.max(1, Math.floor(planes / w.defs.unitWeightInPlanes).toInt())
    }

    fun paradropsOf(owner: String) = paradrops.values.filter { it.owner == owner && it.active }

    /** Plan a paradrop of [divisionIds] (paratroopers standing in the air base's state) onto [target], a land province held by the enemy with no enemy division in it. */
    fun planParadrop(owner: String, divisionIds: List<Int>, baseState: Int, target: Int): String? {
        val land = w.world ?: return "Land units are still loading"
        if (divisionIds.isEmpty()) return "No divisions selected"
        if (paradropsOf(owner).size >= 1) return "Only one paradrop plan at a time"
        val cap = paradropCapacity(owner, baseState)
        if (cap <= 0) return "Needs at least ${w.defs.paradropMinPlanes} transport planes at the air base"
        if (divisionIds.size > cap) return "The transport planes lift $cap divisions"
        if (w.airBaseLevel(baseState) < 1) return "No air base in that state"
        if (!w.graph.isLand(target)) return "Target must be land"
        val tc = w.territory.controller(target) ?: return "Nobody holds the target"
        if (!w.atWar(owner, tc)) return "The target must be held by a country you are at war with"
        if (land.divisionsAt(target).any { !it.removed && w.atWar(owner, it.owner) }) return "Enemy divisions hold the target: drop where there are none"
        val from = w.airBaseProvince(baseState)
        val km = Math.hypot((w.graph.centre(from).x - w.graph.centre(target).x).toDouble(), (w.graph.centre(from).y - w.graph.centre(target).y).toDouble()) * NavalAirWorld.KM_PER_PIXEL
        val range = w.wingsInState(baseState).filter { it.owner == owner && it.role == AirRole.OTHER }.minOfOrNull { it.range } ?: 0.0
        if (km > range) return "Out of range (${km.toInt()} km, transport range ${range.toInt()} km)"
        for (id in divisionIds) {
            val d = land.divisions.firstOrNull { it.id == id && !it.removed } ?: return "Unknown division"
            if (d.owner != owner) return "Not your division"
            if (w.territory.stateOf(d.province) != baseState) return "${d.name} is not in the air base's state"
            if (!(d.template.regiments + d.template.support + d.template.regimentalSupport).any { it.unit == "paratrooper" }) return "${d.name} has no paratrooper battalion"
            if (paradrops.values.any { it.active && id in it.divisionIds }) return "${d.name} is already in a plan"
        }
        val p = Paradrop(nextParadropId++, owner, divisionIds, baseState, target, w.defs.airInvasionDays)
        paradrops[p.id] = p
        w.news(listOf(owner, tc), "Paradrop planned on $target: ${p.prepNeeded.toInt()} days of preparation")
        w.bump()
        return null
    }

    fun cancelParadrop(id: Int) { paradrops[id]?.let { if (it.active) { it.phase = "CANCELLED"; w.bump() } } }

    private fun paradropsDaily(day: Long) {
        val land = w.world ?: return
        for (p in paradrops.values.toList()) {
            if (!p.active) continue
            val ds = p.divisionIds.mapNotNull { id -> land.divisions.firstOrNull { it.id == id && !it.removed } }
            if (ds.size < p.divisionIds.size) { p.phase = "FAILED"; p.note = "divisions lost"; continue }
            if (ds.any { w.territory.stateOf(it.province) != p.baseState }) { p.phase = "FAILED"; p.note = "divisions left the base"; continue }
            val tc = w.territory.controller(p.target)
            if (tc == null || !w.atWar(p.owner, tc)) { p.phase = "FAILED"; p.note = "target is no longer an enemy"; continue }
            if (paradropCapacity(p.owner, p.baseState) < ds.size) { p.note = "waiting: not enough transport planes"; continue }
            p.note = "preparing"
            p.prepDone += 1.0
            if (p.prepDone >= p.prepNeeded) executeParadrop(p, ds, day)
        }
    }

    private fun executeParadrop(p: Paradrop, ds: List<io.cwmobile.military.Division>, day: Long) {
        val land = w.world ?: return
        if (land.divisionsAt(p.target).any { !it.removed && w.atWar(p.owner, it.owner) }) { p.note = "waiting: enemy divisions arrived at the target"; p.prepDone = p.prepNeeded - 1.0; return }
        val region = w.strategic.regionOf(p.target)
        val sup = w.superiority(region, p.owner)
        val rng = Random(day * 31L + p.id)
        // enemy air superiority over the target shoots transports down: the divisions that drop land weakened (PARACHUTE_FAILED_* of the defines are not used)
        val hurt = if (sup < 0.0) -sup * PARADROP_SUPERIORITY_LOSS else 0.0
        val tc = w.territory.controller(p.target)
        for (d in ds) {
            land.move(d, p.target)
            w.orders?.orders?.remove(d.id)
            d.organisation = Math.max(0.1, d.organisation * PARADROP_ORG_KEEP)
            if (hurt > 0.0) d.strength = Math.max(0.05, d.strength * (1.0 - hurt * (0.7 + 0.6 * rng.nextDouble())))
            w.sim?.onArrive(d, p.target)
        }
        // the transports lose a share of their planes
        val lost = Math.ceil(transportPlanes(p.owner, p.baseState) * (PARADROP_PLANE_LOSS + hurt * 0.2)).toInt()
        var left = lost
        for (t in w.wingsInState(p.baseState).filter { it.owner == p.owner && it.role == AirRole.OTHER }) { val n = Math.min(left, t.planes); t.planes -= n; t.lost += n; left -= n }
        w.orders?.bump()
        p.phase = "DONE"; p.note = "dropped"
        w.news(listOfNotNull(p.owner, tc), "${ds.size} divisions of ${p.owner} parachute onto ${p.target}")
        w.bump()
    }

    fun toJson(j: com.badlogic.gdx.utils.Json) {
        j.writeArrayStart("paradrops")
        for (p in paradrops.values) {
            j.writeObjectStart()
            j.writeValue("id", p.id); j.writeValue("owner", p.owner); j.writeValue("base", p.baseState); j.writeValue("target", p.target)
            j.writeValue("need", p.prepNeeded); j.writeValue("done", p.prepDone); j.writeValue("phase", p.phase); j.writeValue("note", p.note)
            j.writeArrayStart("divs"); for (d in p.divisionIds) j.writeValue(d); j.writeArrayEnd()
            j.writeObjectEnd()
        }
        j.writeArrayEnd()
        j.writeArrayStart("bombs")
        for (r in reports.values) { j.writeValue(r.state); j.writeValue(r.by); j.writeValue(r.building); j.writeValue(r.levels); j.writeValue(r.planesLost); j.writeValue(r.lastDay); j.writeValue(r.raids) }
        j.writeArrayEnd()
        j.writeValue("nextParadrop", nextParadropId)
    }

    fun restore(r: com.badlogic.gdx.utils.JsonValue) {
        paradrops.clear(); reports.clear()
        nextParadropId = r.getInt("nextParadrop", 1)
        r.get("paradrops")?.forEach { o ->
            val divs = o.get("divs")?.let { a -> List(a.size) { a.get(it).asInt() } } ?: emptyList()
            val p = Paradrop(o.getInt("id"), o.getString("owner"), divs, o.getInt("base"), o.getInt("target"), o.getDouble("need", 7.0))
            p.prepDone = o.getDouble("done", 0.0); p.phase = o.getString("phase", "PREPARING"); p.note = o.getString("note", "")
            paradrops[p.id] = p
        }
        r.get("bombs")?.let { a ->
            var i = 0
            while (i + 6 < a.size) {
                val rep = BombReport(a.get(i).asInt(), a.get(i + 1).asString()); rep.building = a.get(i + 2).asString(); rep.levels = a.get(i + 3).asDouble()
                rep.planesLost = a.get(i + 4).asInt(); rep.lastDay = a.get(i + 5).asLong(); rep.raids = a.get(i + 6).asInt()
                reports[rep.state] = rep; i += 7
            }
        }
    }

    fun clear() { reports.clear(); recon.clear(); paradrops.clear(); nextParadropId = 1; ai.reset() }

    companion object {
        /** Wings take this share of their size a day from the stockpile (engine number). */
        const val REINFORCE_SHARE = 0.05
        /** Daily share of an opposing wing an attacking fighter wing shoots down at ratio 1 (tuning constant, as before). */
        const val AIR_DAILY_LOSS = 0.05
        /** Scale on [AIR_DAILY_LOSS] kills (engine tuning, 1 = unchanged). */
        const val VICTIM_SCALE = 1.0
        /** Detection of a wing that waits for the enemy, on top of the NAir DETECT_CHANCE terms (engine constant). */
        const val INTERCEPT_BASE_DETECTION = 0.25
        /** Bomb points x `AIR_WING_BOMB_DAMAGE_FACTOR` to building levels (engine tuning: 100 strategic bombers of bombing 15 do about 1.2 levels a day). */
        const val BOMB_LEVEL_SCALE = 0.0004
        /** Airfield raids: bomb points x the NAir hit chance and damage factor x this = planes destroyed on the ground (engine tuning). */
        const val AIRFIELD_SCALE = 0.02
        /** Planes the anti-air of a bombed state shoots down a day per level (share of the wing, engine tuning). */
        const val AA_LOSS_PER_LEVEL = 0.002
        /** Planes of a recon wing for full coverage of a region (engine number). */
        const val RECON_FULL_PLANES = 50.0
        /** Strength a division loses per day per point of weather attrition (engine tuning), and the floor it cannot go below. */
        const val ATTRITION_PER_POINT = 0.002
        const val MIN_ATTRITION_STRENGTH = 0.05
        const val PARADROP_ORG_KEEP = 0.5
        const val PARADROP_PLANE_LOSS = 0.05
        const val PARADROP_SUPERIORITY_LOSS = 0.5
    }
}
