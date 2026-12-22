package io.cwmobile.intel

import io.cwmobile.navalair.NavalAirWorld
import java.util.Random

/** How well a viewer knows what stands in a province. The PC shows a '?' counter for LOW. */
enum class IntelLevel { NONE, LOW, MEDIUM, FULL }

/** One radar: where it is, who runs it and how far it reaches (map pixels). */
class Radar(val state: Int, val owner: String, val x: Float, val y: Float, val range: Float, val level: Int)

/** One line of the intel overview: the level the viewer has of a country and what feeds it. */
class IntelLine(val target: String, val level: Double, val border: Double, val radar: Double, val recon: Double, val spy: Double, val allies: Double)

/**
 * Intelligence of land forces, replacing the old "adjacent provinces are visible" fog of war. SIMPLIFIED: none of this is the PC intel system (agencies,
 * operatives, decryption), but the numbers come from the game where it has them.
 *
 *  - Radar: a `radar_station` building of level L in a state reaches `RADAR_RANGE_BASE + RADAR_RANGE_MIN + (RADAR_RANGE_MAX - RADAR_RANGE_MIN) x (L - 1) / 14`
 *    map pixels from the state's centre (`RADAR_RANGE_*` of NBuildings, "interpolated between building levels 1-15"); every radar covering a province adds
 *    `RADAR_INTEL_EFFECT / 255` of intel there, and they sum. The radar belongs to whoever controls the state; damaged levels do not work.
 *  - Recon: a wing on a RECON mission covers its region with `planes / 50` (capped at 1) times its efficiency and the weather; the coverage adds 0.8 of
 *    intel to every province of the region (this engine's weight).
 *  - Border presence: a province next to land the viewer's side controls is seen at 0.5, one it controls (or where it has a division) at 1.
 *  - Country pair level (0..100, [level]): the more the viewer knows of a country the better it sees all of it. The target value is the sum of border
 *    contact (a neighbour gives 15 plus 2 per shared border province, at most 30), radar coverage of the country's land (x 50), recon over its regions
 *    (x 60, weighted by the share of its provinces there), a spy network placeholder ([SPY_PLACEHOLDER], no operatives exist) and
 *    `INTEL_FROM_ALLIANCE_FACTOR` of what an ally knows more than the viewer. The level climbs [CLIMB_PER_DAY] a day towards the target and falls
 *    [FALL_PER_DAY] a day; at level L every province of the country gets L / 200 intel (so level 100 alone gives MEDIUM).
 *  - A province's intel is `1 - product(1 - source)` over border, radar, recon and pair level: from [FULL_AT] it is FULL, from [MEDIUM_AT] MEDIUM, from
 *    [LOW_AT] LOW, else NONE (hidden). LOW counters show '?' and an estimate of the stack size within `INTEL_LEVEL_LOW_HALF_RANGE_PERCENTAGE` (at least 3
 *    divisions either way, `INTEL_LEVEL_LOW_HALF_RANGE_MIN_SHIPS`), MEDIUM shows the type and the size within `INTEL_LEVEL_MEDIUM_HALF_RANGE_PERCENTAGE`
 *    (at least 1). The data defines these ranges for ships; this engine applies the same numbers to divisions.
 *  - Not modelled: operatives and agency upgrades, decryption, night, fog by terrain, the enemy's counter-intelligence, intel on production and politics.
 */
class IntelWorld(private val w: NavalAirWorld) {
    /** Effective radar levels by state (building level minus damage); set by the game screen from the economy. */
    var radarLevels: () -> Map<Int, Double> = { emptyMap() }
        set(v) { field = v; radarFresh = false }
    /** The player and the countries whose intel is kept up to date (the player's side). Set by the game screen. */
    var viewers: () -> Set<String> = { emptySet() }
    /** Countries with at least one province: pair levels are only kept for these targets. */
    var countryTags: () -> Collection<String> = { emptyList() }
    var version = 0
        private set
    /** Debug only (navscript `radar`): radars added on top of the economy's. Not saved. */
    val debugRadars = HashMap<Int, Double>()

    private var radars: List<Radar> = emptyList()
    private var radarCheckedDay = Long.MIN_VALUE
    private var radarFresh = false
    private var radarStamp = ""
    private val levels = HashMap<String, HashMap<String, Double>>()
    private val sources = HashMap<String, HashMap<String, DoubleArray>>()   // viewer -> target -> border, radar, recon, spy, allies
    private val extraCache = HashMap<String, FloatArray>()
    private var extraStamp = HashMap<String, Long>()
    private val radarCoverageCache = HashMap<String, Double>()
    private var radarCoverageDay = Long.MIN_VALUE

    fun level(viewer: String, target: String): Double = if (viewer == target || w.friendly(viewer, target)) 100.0 else levels[viewer]?.get(target) ?: 0.0
    fun levelOf(score: Float): IntelLevel = when {
        score >= FULL_AT -> IntelLevel.FULL
        score >= MEDIUM_AT -> IntelLevel.MEDIUM
        score >= LOW_AT -> IntelLevel.LOW
        else -> IntelLevel.NONE
    }

    // ------------------------------------------------------------------ radars

    private fun controllerOfState(state: Int): String? {
        val p = w.territory.provincesOfState(state).firstOrNull() ?: return null
        return w.territory.controller(p)
    }

    private fun centreOfState(state: Int): FloatArray? {
        val ps = w.territory.provincesOfState(state).filter { w.graph.isLand(it) }
        if (ps.isEmpty()) return null
        var sx = 0f; var sy = 0f
        for (p in ps) { val c = w.graph.centre(p); sx += c.x; sy += c.y }
        return floatArrayOf(sx / ps.size, sy / ps.size)
    }

    fun rangeOf(level: Double): Float {
        val d = w.defs
        val l = (level - 1.0).coerceIn(0.0, 14.0)
        return (d.radarRangeBase + d.radarRangeMin + (d.radarRangeMax - d.radarRangeMin) * l / 14.0).toFloat()
    }

    /** The radars in the game now (rebuilt when the economy's levels or the controller of a radar state changed). */
    fun radars(): List<Radar> {
        // the economy is asked once a game day (and after a debug change): this is called for every province of a map refresh
        val day = w.dayProvider()
        if (day == radarCheckedDay && radarFresh) return radars
        radarCheckedDay = day; radarFresh = true
        val t0 = System.nanoTime()
        val lv = if (debugRadars.isEmpty()) radarLevels() else radarLevels() + debugRadars
        val stamp = lv.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}:${controllerOfState(it.key)}" }
        io.cwmobile.Perf.slow("intel.radars", t0)
        if (stamp != radarStamp) {
            radarStamp = stamp
            val out = ArrayList<Radar>()
            for ((st, l) in lv) {
                if (l <= 0.0) continue
                val c = controllerOfState(st) ?: continue
                val ctr = centreOfState(st) ?: continue
                out.add(Radar(st, c, ctr[0], ctr[1], rangeOf(l), Math.ceil(l).toInt()))
            }
            radars = out
            extraCache.clear(); radarCoverageCache.clear(); version++
        }
        return radars
    }

    /** Intel a single radar gives to every province in its range. */
    val radarEffect: Float get() = (w.defs.radarIntelEffect / 255.0).toFloat()

    /** Share (0..1) of the land and sea provinces of [region] that radars of [viewer]'s side reach, weighted by their summed effect (capped). */
    fun radarCoverage(viewer: String, region: Int): Double {
        val day = w.dayProvider()
        if (day != radarCoverageDay) { radarCoverageCache.clear(); radarCoverageDay = day }
        val key = "$viewer|$region"
        radarCoverageCache[key]?.let { return it }
        val rs = radars().filter { w.friendly(viewer, it.owner) }
        var v = 0.0
        if (rs.isNotEmpty()) {
            val rg = w.strategic.region(region)
            if (rg != null) {
                var n = 0; var sum = 0.0
                for (p in rg.provinces) {
                    n++
                    val c = w.graph.centre(p)
                    var s = 0.0
                    for (r in rs) if (Math.hypot((c.x - r.x).toDouble(), (c.y - r.y).toDouble()) <= r.range) s += radarEffect
                    sum += Math.min(1.0, s * RADAR_COVER_GAIN)
                }
                v = if (n == 0) 0.0 else sum / n
            }
        }
        radarCoverageCache[key] = v
        return v
    }

    // ------------------------------------------------------------------ province intel

    /** Intel from radar, recon and the pair level of [viewer] for every province (0..1, without the border term). Cached until the sources change. */
    fun extra(viewer: String): FloatArray {
        val rs = radars().filter { w.friendly(viewer, it.owner) }
        val key = viewer
        val stamp = java.util.Objects.hash(version, w.airWar.version, rs.size, w.dayProvider()).toLong()
        extraCache[key]?.let { if (extraStamp[key] == stamp) return it }
        val g = w.graph
        val out = FloatArray(g.size)
        // radar
        if (rs.isNotEmpty()) {
            val eff = radarEffect
            for (p in 0 until g.size) {
                if (!g.isLand(p) && !g.isSea(p)) continue
                val c = g.centre(p)
                var s = 0f
                for (r in rs) if (Math.hypot((c.x - r.x).toDouble(), (c.y - r.y).toDouble()) <= r.range) s += eff
                if (s > 0f) out[p] = Math.min(1f, s)
            }
        }
        // recon coverage of the regions
        for (rg in w.strategic.regions.values) {
            val cov = w.airWar.reconOf(viewer, rg.id).toFloat()
            if (cov <= 0f) continue
            val add = RECON_WEIGHT * cov
            for (p in rg.provinces) out[p] = 1f - (1f - out[p]) * (1f - add)
        }
        // the pair level: every province of a country the viewer knows
        val lv = levels[viewer]
        if (lv != null) {
            for (p in 0 until g.size) {
                if (!g.isLand(p)) continue
                val o = w.territory.owner(p) ?: continue
                val l = lv[o] ?: continue
                if (l <= 0.0) continue
                val s = (l / 200.0).toFloat()
                out[p] = 1f - (1f - out[p]) * (1f - s)
            }
        }
        extraCache[key] = out; extraStamp[key] = stamp
        return out
    }

    /** Intel level of province [p] for [viewer] from everything but a division standing there or next to it: its own side's land counts as FULL. */
    fun quality(viewer: String, p: Int): Int {
        val c = w.territory.controller(p)
        if (c != null && w.friendly(viewer, c)) return IntelLevel.FULL.ordinal
        return levelOf(extra(viewer).getOrElse(p) { 0f }).ordinal
    }

    /** Combine the border term (1 own / 0.5 next to own land, from the unit layer) with [extra]. */
    fun combine(border: Float, extra: Float): Float = 1f - (1f - border) * (1f - extra)

    /**
     * The intel level (IntelLevel ordinal) of every province for [viewer]: [own] marks provinces its side controls or has a division in (FULL), [seen] those plus their
     * land neighbours (border presence 0.5), the rest comes from radar, recon and the country levels ([extra]).
     */
    fun levelsFor(viewer: String, own: BooleanArray, seen: BooleanArray): IntArray {
        val ex = extra(viewer)
        return IntArray(own.size) { p ->
            if (own[p]) IntelLevel.FULL.ordinal
            else levelOf(combine(if (seen[p]) 0.5f else 0f, ex.getOrElse(p) { 0f })).ordinal
        }
    }

    // ------------------------------------------------------------------ pair levels

    private fun neighbours(viewer: String): Map<String, Int> {
        // border provinces of foreign countries next to land the viewer's side controls
        val out = HashMap<String, Int>()
        val g = w.graph
        // friendly() asks the war book every time; a map has 13000 provinces and about 4 neighbours each, so remember the answer per tag
        val fr = HashMap<String, Boolean>()
        fun friendly(t: String) = fr.getOrPut(t) { w.friendly(viewer, t) }
        for (p in 0 until g.size) {
            if (!g.isLand(p)) continue
            val c = w.territory.controller(p) ?: continue
            if (!friendly(c)) continue
            for (n in g.landNeighbours(p)) {
                val o = w.territory.controller(n) ?: continue
                if (friendly(o) || o == viewer) continue
                out.merge(w.territory.owner(n) ?: o, 1, Int::plus)
            }
        }
        return out
    }

    /** Daily: move the pair levels towards their targets. Cheap enough for the player's side only. */
    fun daily(day: Long) {
        dailyBegin(day)
        while (dailyNext()) { }
    }

    private class Pending(val vs: List<String>, val tags: Collection<String>, val owned: HashMap<String, Int>) { var next = 0 }
    private var pending: Pending? = null

    /** True while a day started with [dailyBegin] has viewers left. */
    val dayOpen: Boolean get() = pending != null

    /** Start the daily step; [dailyNext] then does one viewer at a time (the world slices its day over the hours). */
    fun dailyBegin(@Suppress("UNUSED_PARAMETER") day: Long) {
        while (pending != null) dailyNext()
        val t0 = System.nanoTime()
        radarFresh = false
        val vs = viewers().toList()
        if (vs.isEmpty()) return
        val tags = countryTags()
        // provinces of each country: the same for every viewer
        val owned = HashMap<String, Int>()
        for (rg in w.strategic.regions.values) for (p in rg.landProvinces) { val o = w.territory.owner(p) ?: continue; owned.merge(o, 1, Int::plus) }
        levels.keys.retainAll(vs.toSet())
        pending = Pending(vs, tags, owned)
        io.cwmobile.Perf.slow("intel.begin", t0)
    }

    /** Do the next viewer of the daily step; false when there is nothing left (the step is over). */
    fun dailyNext(): Boolean {
        val pd = pending ?: return false
        val t0 = System.nanoTime()
        try {
            if (pd.next < pd.vs.size) viewerStep(pd.vs[pd.next++], pd.vs, pd.tags, pd.owned)
            if (pd.next >= pd.vs.size) { pending = null; extraCache.clear(); version++; return false }
            return true
        } finally { io.cwmobile.Perf.slow("intel.daily", t0) }
    }

    private fun viewerStep(v: String, vs: List<String>, tags: Collection<String>, owned: HashMap<String, Int>) {
        val lv = levels.getOrPut(v) { HashMap() }
        val src = sources.getOrPut(v) { HashMap() }
        val tn = System.nanoTime(); val nb = neighbours(v); io.cwmobile.Perf.slow("intel.neighbours", tn)
        val tr = System.nanoTime()
        // provinces of each target country, and how many are covered
        val radarCovered = HashMap<String, Int>(); val reconW = HashMap<String, Double>()
        val ex = radars().filter { w.friendly(v, it.owner) }
        for (rg in w.strategic.regions.values) {
            val cov = w.airWar.reconOf(v, rg.id)
            if (cov <= 0.0 && ex.isEmpty()) continue  // nothing of this viewer reaches the region: no need to look at its provinces
            for (p in rg.landProvinces) {
                val o = w.territory.owner(p) ?: continue
                if (cov > 0.0) reconW.merge(o, cov, Double::plus)
                if (ex.isNotEmpty()) { val c = w.graph.centre(p); if (ex.any { Math.hypot((c.x - it.x).toDouble(), (c.y - it.y).toDouble()) <= it.range }) radarCovered.merge(o, 1, Int::plus) }
            }
        }
        io.cwmobile.Perf.slow("intel.regions", tr)
        val candidates = HashSet<String>()
        candidates.addAll(nb.keys); candidates.addAll(w.enemiesOf(v)); candidates.addAll(radarCovered.keys); candidates.addAll(reconW.keys); candidates.addAll(lv.keys)
        candidates.remove(v)
        for (t in candidates) {
            if (tags.isNotEmpty() && t !in tags) continue
            if (w.friendly(v, t)) { lv.remove(t); continue }
            val n = owned[t] ?: 0
            val border = if (nb.containsKey(t)) Math.min(BORDER_MAX, BORDER_BASE + BORDER_PER_PROVINCE * nb[t]!!) else 0.0
            val radar = if (n > 0) (radarCovered[t] ?: 0).toDouble() / n * RADAR_PAIR_WEIGHT else 0.0
            val recon = if (n > 0) Math.min(1.0, (reconW[t] ?: 0.0) / n) * RECON_PAIR_WEIGHT else 0.0
            val spy = if (border > 0.0 || t in w.enemiesOf(v)) SPY_PLACEHOLDER else 0.0
            val allies = src[t]?.get(4) ?: 0.0
            val target = Math.min(100.0, border + radar + recon + spy + allies)
            val cur = lv[t] ?: 0.0
            val now = if (target > cur) Math.min(target, cur + CLIMB_PER_DAY) else Math.max(target, cur - FALL_PER_DAY)
            if (now > 0.05) lv[t] = now else lv.remove(t)
            src[t] = doubleArrayOf(border, radar, recon, spy, allies)
        }
        // allies share: a faction member that knows a country better lifts the viewer by INTEL_FROM_ALLIANCE_FACTOR of the difference
        val friendsIntel = HashMap<String, Double>()
        for (a in vs) if (a != v) levels[a]?.forEach { (t, l) -> friendsIntel.merge(t, l, ::maxOf) }
        for ((t, l) in friendsIntel) {
            val own = lv[t] ?: 0.0
            if (l > own) {
                val extra = (l - own) * w.defs.intelFromAlliance
                lv[t] = Math.min(100.0, own + Math.min(extra, CLIMB_PER_DAY))
                src.getOrPut(t) { DoubleArray(5) }[4] = extra
            }
        }
        sources[v] = src
}

    /** The overview lines for [viewer], best known first. */
    fun lines(viewer: String): List<IntelLine> {
        val lv = levels[viewer] ?: return emptyList()
        val src = sources[viewer] ?: HashMap()
        return lv.entries.sortedByDescending { it.value }.map { (t, l) ->
            val s = src[t] ?: DoubleArray(5)
            IntelLine(t, l, s[0], s[1], s[2], s[3], s[4])
        }
    }

    // ------------------------------------------------------------------ uncertain numbers

    /**
     * What [viewer] reads for a stack of [count] divisions seen at [level]: LOW and MEDIUM add a deterministic error within the half ranges of the
     * data (see the class comment). [seed] (province and owner) and the day keep the number steady for a few days.
     */
    fun estimate(count: Int, level: IntelLevel, seed: Int, day: Long): Int {
        if (level == IntelLevel.FULL || count <= 0) return count
        val d = w.defs
        val pct = (if (level == IntelLevel.LOW) d.intelLowRange else d.intelMediumRange) / 100.0
        val min = (if (level == IntelLevel.LOW) d.intelLowMin else d.intelMediumMin).toInt()
        val half = Math.max(min, Math.round(count * pct).toInt())
        val r = Random(seed * 7919L + Math.floorDiv(day, ESTIMATE_DAYS.toLong()))
        return Math.max(1, count + r.nextInt(2 * half + 1) - half)
    }

    // ------------------------------------------------------------------ save

    fun toList(): List<Triple<String, String, Double>> {
        val out = ArrayList<Triple<String, String, Double>>()
        for ((v, m) in levels) for ((t, l) in m) if (l >= 0.5) out.add(Triple(v, t, Math.round(l * 100.0) / 100.0))
        out.sortWith(compareBy({ it.first }, { it.second }))
        return out
    }

    fun restore(list: List<Triple<String, String, Double>>) {
        levels.clear(); sources.clear(); extraCache.clear(); pending = null
        for ((v, t, l) in list) levels.getOrPut(v) { HashMap() }[t] = l.coerceIn(0.0, 100.0)
        version++
    }

    fun clear() { levels.clear(); sources.clear(); extraCache.clear(); pending = null; radarStamp = ""; radars = emptyList(); radarFresh = false; version++ }

    companion object {
        const val FULL_AT = 0.85f
        const val MEDIUM_AT = 0.40f
        const val LOW_AT = 0.12f
        const val RECON_WEIGHT = 0.8f
        const val RADAR_COVER_GAIN = 3.0
        const val BORDER_BASE = 15.0
        const val BORDER_PER_PROVINCE = 2.0
        const val BORDER_MAX = 30.0
        const val RADAR_PAIR_WEIGHT = 50.0
        const val RECON_PAIR_WEIGHT = 60.0
        /** No operatives exist in this engine: a small flat network value for countries the viewer is in contact with (placeholder). */
        const val SPY_PLACEHOLDER = 5.0
        const val CLIMB_PER_DAY = 3.0
        const val FALL_PER_DAY = 1.5
        const val ESTIMATE_DAYS = 4
    }
}
