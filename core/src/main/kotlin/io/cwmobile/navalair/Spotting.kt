package io.cwmobile.navalair

/**
 * Spotting of enemy task forces (SIMPLIFIED after the NNavy spotting defines; none of this is the PC rule):
 *  - every viewer country keeps a spotting progress 0..100 for each task force it is not friendly with. At 100 the task force is fully known;
 *    from `SPOTTING_MISSION_DETECTION_THRESHOLD_LOW` it is [spotted] (a counter appears on the map, the AI may react), from
 *    `SPOTTING_MISSION_DETECTION_THRESHOLD_MEDIUM` it is [identified] (naval strikes and the AI's attacks need this much).
 *  - progress rises by a rate in percent per hour: `BASE_SPOTTING` plus `BASE_SPOTTING_FROM_NAVY` x a logistic of
 *    `NAVY_SPOTTER_DETECTION_FACTOR` x the viewer's summed ship detection in the target's region (full) and the neighbouring regions (half),
 *    plus `BASE_SPOTTING_FROM_AIR` x a logistic of `AIR_SPOTTER_DETECTION_FACTOR` x the wing detection of the viewer's air missions there
 *    (planes / `AIR_SPOTTER_NORMALIZED_AIRWING_SIZE` x the wing's `surface_detection`, scaled by the game's mission factor: air superiority and
 *    naval strike 0.5), plus a coast watch (half of `BASE_SPOTTING_FROM_NAVY`) where the viewer holds a port on that coast. The rate is scaled by
 *    the target's visibility (`surface_visibility` / 20, submarines `sub_visibility` / 4 against sub detection) and is zero where the viewer
 *    has nothing (no ship, air mission or port) in or beside the region.
 *  - the player's side also sees at once what its land fog of war shows ([landSeen]): a ship in port or in a sea province next to a province it
 *    can see. That keeps sea and land consistent with `UnitLayer.visibleProvinces`.
 *  - with nothing seeing it, progress falls by 100/24 per hour. Task forces in one battle know each other fully.
 *  - Radar (`radar_station` buildings, see io.cwmobile.intel) adds `BASE_SPOTTING_FROM_RADAR` x the share of the region the viewer's radars cover; a RECON
 *    mission counts fully (other missions 0.5 or 0.25); the weather of the region changes the navy and air terms (`naval_detection`, `air_detection`).
 *  - The player's land fog is now the intel of land forces: a ship next to land with MEDIUM intel or better is seen at once.
 *  - Not modelled: decryption, night, the spotting-speed terms for running away or catching up.
 */
class Spotting(private val w: NavalAirWorld) {
    private val progress = HashMap<String, HashMap<Int, Double>>()
    /** Land fog hook for the player's side: whether a land province is visible to the player. */
    var landSeen: ((Int) -> Boolean)? = null

    fun level(viewer: String, e: TaskForce): Double {
        if (w.friendly(viewer, e.owner)) return 100.0
        return progress[viewer]?.get(e.id) ?: 0.0
    }

    fun spotted(viewer: String, e: TaskForce): Boolean = level(viewer, e) >= w.defs.spottedLow
    fun identified(viewer: String, e: TaskForce): Boolean = level(viewer, e) >= w.defs.spottedMedium

    fun clear() { progress.clear() }

    /** Every owner in [viewers] sees [targets] fully at once (a naval battle starts or a task force joins one; [update] runs only every few hours). */
    fun reveal(viewers: Collection<String>, targets: Collection<TaskForce>) {
        for (v in viewers) { val m = progress.getOrPut(v) { HashMap() }; for (t in targets) if (!w.friendly(v, t.owner)) m[t.id] = 100.0 }
    }

    private class Obs {
        val navSurf = HashMap<Int, Double>(); val navSub = HashMap<Int, Double>(); val air = HashMap<Int, Double>(); val coast = HashSet<Int>()
        fun present(r: Int, strat: StrategicMap): Boolean {
            if ((navSurf[r] ?: 0.0) > 0.0 || (air[r] ?: 0.0) > 0.0 || r in coast) return true
            return strat.region(r)?.neighbours?.any { (navSurf[it] ?: 0.0) > 0.0 || (air[it] ?: 0.0) > 0.0 } == true
        }
    }

    private fun logistic(x: Double) = 2.0 / (1.0 + Math.exp(-x)) - 1.0

    private fun missionFactor(m: AirMission) = when (m) { AirMission.AIR_SUPERIORITY -> 0.5; AirMission.NAVAL_STRIKE -> 0.5; AirMission.PORT_STRIKE -> 0.25; AirMission.INTERCEPT -> 0.25; AirMission.RECON -> 1.0; else -> 0.0 }

    /** The viewers that need a progress map: the player and every country at war that owns ships or wings. */
    private fun viewers(): Set<String> {
        val out = LinkedHashSet<String>()
        out.add(w.player())
        for (t in w.tfs.values) if (w.wars.isAtWar(t.owner)) out.add(t.owner)
        for (x in w.wings.values) if (x.planes > 0 && w.wars.isAtWar(x.owner)) out.add(x.owner)
        return out
    }

    /** Sea regions along the ports of each controller. Ports change hands rarely: rebuilt once a day (the update runs every few hours for every viewer). */
    private var coastCache: Map<String, Set<Int>> = emptyMap()
    private var coastDay = -1L
    private fun coastRegions(): Map<String, Set<Int>> {
        if (coastDay == w.dailyRuns && coastCache.isNotEmpty()) return coastCache
        val out = HashMap<String, HashSet<Int>>()
        for (p in w.ports) {
            val c = w.territory.controller(p) ?: continue
            val set = out.getOrPut(c) { HashSet() }
            for (s in w.graph.coastalSeas(p)) { val r = w.strategic.regionOf(s); if (r != 0) set.add(r) }
        }
        coastCache = out; coastDay = w.dailyRuns
        return out
    }

    /** Per task force facts that do not depend on the viewer: its region, whether it is only submarines, and its visibility factor. */
    private class TfInfo(val region: Int, val allSubs: Boolean, val vis: Double)

    private fun infoOf(e: TaskForce): TfInfo {
        val allSubs = e.alive.all { it.cls == ShipClass.SUBMARINE }
        var sum = 0.0; var n = 0
        for (s in e.alive) { if (allSubs) { sum += s.stats.subVisibility; n++ } else if (s.cls != ShipClass.SUBMARINE) { sum += s.stats.surfaceVisibility; n++ } }
        val vis = if (n == 0) 1.0 else sum / n / (if (allSubs) 4.0 else 20.0)
        return TfInfo(w.regionOfTf(e), allSubs, vis.coerceIn(0.25, 2.0))
    }

    private fun observation(v: String): Obs {
        val o = Obs()
        val friends = HashMap<String, Boolean>()  // owners are few, the friendship check walks the wars: ask once per owner
        val isFriend = { owner: String -> friends.getOrPut(owner) { w.friendly(v, owner) } }
        for (t in w.tfs.values) {
            if (t.alive.isEmpty() || !isFriend(t.owner)) continue
            val r = w.regionOfTf(t)
            if (r == 0) continue
            var surf = 0.0; var sub = 0.0
            for (s in t.alive) { surf += s.stats.surfaceDetection * s.strengthFraction; sub += s.stats.subDetection * s.strengthFraction }
            o.navSurf.merge(r, surf, Double::plus); o.navSub.merge(r, sub, Double::plus)
        }
        for (x in w.wings.values) {
            if (x.planes <= 0 || x.region == 0 || !isFriend(x.owner)) continue
            val f = missionFactor(x.mission); if (f <= 0.0) continue
            o.air.merge(x.region, x.planes / w.defs.airSpotterWingSize * x.detection * f, Double::plus)
        }
        for ((c, regions) in coastRegions()) if (isFriend(c)) o.coast.addAll(regions)
        return o
    }

    /** Advance the spotting by [hours] (the world calls this every few game hours). */
    fun update(hours: Double) {
        val d = w.defs
        val vs = viewers()
        val me = w.player()
        progress.keys.retainAll(vs)
        val live = HashSet<Int>()
        val info = HashMap<Int, TfInfo>()
        for (t in w.tfs.values) if (t.alive.isNotEmpty()) { live.add(t.id); info[t.id] = infoOf(t) }
        for (v in vs) {
            val map = progress.getOrPut(v) { HashMap() }
            map.keys.retainAll(live)
            val obs = observation(v)
            // an AI country only needs sight of the fleets of the countries it is at war with; the player sees every foreign fleet
            val foes = if (v == me) null else w.enemiesOf(v)
            if (foes != null) map.keys.removeAll { id -> w.tfs[id]?.owner.let { o -> o == null || o !in foes } }  // peace: the sight of a former enemy is forgotten
            if (foes != null && foes.isEmpty()) continue
            for (e in w.tfs.values) {
                if (foes != null && e.owner !in foes) continue
                if (e.alive.isEmpty() || w.friendly(v, e.owner)) continue
                val inf = info[e.id] ?: continue
                val r = inf.region
                var rate = 0.0
                val inBattle = e.battleId >= 0
                val allSubs = inf.allSubs
                val radarCov = if (r != 0) w.intel.radarCoverage(v, r) else 0.0
                if (r != 0 && (radarCov > 0.0 || obs.present(r, w.strategic))) {
                    val nb = w.strategic.region(r)?.neighbours ?: emptySet<Int>()
                    var nav = if (allSubs) (obs.navSub[r] ?: 0.0) else (obs.navSurf[r] ?: 0.0)
                    for (n in nb) nav += 0.5 * (if (allSubs) (obs.navSub[n] ?: 0.0) else (obs.navSurf[n] ?: 0.0))
                    var air = obs.air[r] ?: 0.0
                    for (n in nb) air += 0.5 * (obs.air[n] ?: 0.0)
                    val day = w.dayProvider()
                    val wxNav = (1.0 + w.airWar.wxMod(r, day, "naval_detection")).coerceIn(0.1, 1.5)
                    val wxAir = (1.0 + w.airWar.wxMod(r, day, "air_detection")).coerceIn(0.1, 1.5)
                    rate = d.baseSpotting + d.spottingFromNavy * logistic(d.navySpotterFactor * nav) * wxNav + d.spottingFromAir * logistic(d.airSpotterFactor * air) * wxAir
                    if (r in obs.coast) rate += d.spottingFromNavy * 0.5 * wxNav
                    // radar stations on the coast (NNavy BASE_SPOTTING_FROM_RADAR x the share of the region they cover)
                    rate += d.spottingFromRadar * radarCov
                    rate *= inf.vis
                }
                if (v == me && !allSubs) {
                    val ls = landSeen
                    if (ls != null && landFogSees(e, ls)) rate += 100.0 / Math.max(1.0, hours)
                }
                var pr = map[e.id] ?: 0.0
                pr = if (inBattle) 100.0 else if (rate > 0.0) Math.min(100.0, pr + rate * hours) else Math.max(0.0, pr - 100.0 / 24.0 * hours)
                if (pr > 0.0) map[e.id] = pr else map.remove(e.id)
            }
        }
    }

    /** True when the player's land fog shows the port the task force is in or a province on the coast beside its sea province. */
    private fun landFogSees(e: TaskForce, ls: (Int) -> Boolean): Boolean {
        if (w.graph.isLand(e.province)) return ls(e.province)
        for (edge in w.graph.edges(e.province)) if (w.graph.isLand(edge.to) && ls(edge.to)) return true
        return false
    }

    // --- save: only the player's own map matters across a load; the AI rebuilds its sight within hours
    fun toList(): List<Triple<String, Int, Double>> {
        val out = ArrayList<Triple<String, Int, Double>>()
        for ((v, m) in progress) for ((id, p) in m) if (p >= 5.0) out.add(Triple(v, id, p))
        out.sortWith(compareBy({ it.first }, { it.second }))
        return out
    }

    fun restore(list: List<Triple<String, Int, Double>>) {
        progress.clear()
        for ((v, id, p) in list) progress.getOrPut(v) { HashMap() }[id] = p.coerceIn(0.0, 100.0)
    }
}
