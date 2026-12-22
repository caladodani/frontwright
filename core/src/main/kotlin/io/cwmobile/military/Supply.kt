package io.cwmobile.military

import io.cwmobile.data.DataRoot
import java.util.PriorityQueue

/**
 * Supply numbers from the user's `common/defines` (`NSupply` and the supply keys of `NMilitary`); defaults are the values of the data this
 * was written against, used when the file or a key is missing.
 */
class SupplyDefines(private val v: Map<String, Double> = emptyMap()) {
    private fun d(k: String, def: Double) = v[k] ?: def
    val capitalFlow by lazy(LazyThreadSafetyMode.NONE) { d("CAPITAL_INITIAL_SUPPLY_FLOW", 5.0) }
    val capitalStart by lazy(LazyThreadSafetyMode.NONE) { d("CAPITAL_STARTING_PENALTY_PER_PROVINCE", 0.5) }
    val capitalAdded by lazy(LazyThreadSafetyMode.NONE) { d("CAPITAL_ADDED_PENALTY_PER_PROVINCE", 1.2) }
    val nodeFlow by lazy(LazyThreadSafetyMode.NONE) { d("NODE_INITIAL_SUPPLY_FLOW", 2.8) }
    val nodeStart by lazy(LazyThreadSafetyMode.NONE) { d("NODE_STARTING_PENALTY_PER_PROVINCE", 0.5) }
    val nodeAdded by lazy(LazyThreadSafetyMode.NONE) { d("NODE_ADDED_PENALTY_PER_PROVINCE", 0.7) }
    val falloffK by lazy(LazyThreadSafetyMode.NONE) { d("SUPPLY_FLOW_DIST_LOGISTICS_FALLOFF_K", 1.3) }
    val falloffMid by lazy(LazyThreadSafetyMode.NONE) { d("SUPPLY_FLOW_DIST_LOGISTICS_FALLOFF_MIDPOINT", 2.3) }
    val falloffScalar by lazy(LazyThreadSafetyMode.NONE) { d("SUPPLY_FLOW_DIST_LOGISTICS_FALLOFF_SCALAR", 0.9) }
    val falloffMin by lazy(LazyThreadSafetyMode.NONE) { d("SUPPLY_FLOW_DIST_LOGISTICS_FALLOFF_MIN_PENALTY_SCALE", 0.25) }
    val flowThreshold by lazy(LazyThreadSafetyMode.NONE) { d("SUPPLY_FLOW_REDUCTION_THRESHOLD", 0.1) }
    /** `SUPPLY_GRACE`: hours of supply the troops carry. */
    val graceHours by lazy(LazyThreadSafetyMode.NONE) { d("SUPPLY_GRACE", DEFAULT_GRACE) }
    /** `SUPPLY_ORG_MAX_CAP`: max organisation factor when completely out of supply. */
    val orgCap by lazy(LazyThreadSafetyMode.NONE) { d("SUPPLY_ORG_MAX_CAP", 0.35) }
    /** `MAX_OUT_OF_SUPPLY_DAYS`: days until the full penalty. */
    val maxOosDays by lazy(LazyThreadSafetyMode.NONE) { d("MAX_OUT_OF_SUPPLY_DAYS", 30.0).coerceAtLeast(1.0) }
    val attrition by lazy(LazyThreadSafetyMode.NONE) { d("OUT_OF_SUPPLY_ATTRITION", 0.20) }
    val speed by lazy(LazyThreadSafetyMode.NONE) { d("OUT_OF_SUPPLY_SPEED", -0.8) }
    val morale by lazy(LazyThreadSafetyMode.NONE) { d("OUT_OF_SUPPLY_MORALE", -0.2) }
    val combatAttAtt by lazy(LazyThreadSafetyMode.NONE) { d("COMBAT_SUPPLY_LACK_ATTACKER_ATTACK", -0.25) }
    val combatAttDef by lazy(LazyThreadSafetyMode.NONE) { d("COMBAT_SUPPLY_LACK_ATTACKER_DEFEND", -0.65) }
    val combatDefAtt by lazy(LazyThreadSafetyMode.NONE) { d("COMBAT_SUPPLY_LACK_DEFENDER_ATTACK", -0.35) }
    val combatDefDef by lazy(LazyThreadSafetyMode.NONE) { d("COMBAT_SUPPLY_LACK_DEFENDER_DEFEND", -0.15) }

    companion object {
        const val DEFAULT_GRACE = 72.0
        fun of(c: CombatDefines) = SupplyDefines(c.raw())
        fun load(root: DataRoot) = of(CombatDefines.load(root))
    }
}

/** Railway links from `map/railways.txt` (`level count province...` per line): level of the link between two neighbouring provinces. */
class RailNet(private val links: Map<Long, Int>) {
    fun level(a: Int, b: Int): Int = links[key(a, b)] ?: 0
    val size get() = links.size

    companion object {
        val NONE = RailNet(emptyMap())
        private fun key(a: Int, b: Int) = if (a < b) (a.toLong() shl 32) or b.toLong() else (b.toLong() shl 32) or a.toLong()
        fun parse(lines: Iterable<String>): RailNet {
            val m = HashMap<Long, Int>()
            for (l in lines) {
                val t = l.trim().split(Regex("\\s+")).mapNotNull { it.toIntOrNull() }
                if (t.size < 4) continue
                val lvl = t[0]; val n = t[1]
                val provs = t.subList(2, minOf(t.size, 2 + n))
                for (i in 0 until provs.size - 1) { val k = key(provs[i], provs[i + 1]); if ((m[k] ?: 0) < lvl) m[k] = lvl }
            }
            return RailNet(m)
        }
        fun load(root: DataRoot): RailNet = try { parse(root.file("map/railways.txt").readLines()) } catch (_: Throwable) { NONE }
    }
}

/** A supply origin: a province and whether it is the capital or a local node (a controlled victory point city). */
/** [scale] multiplies the start flow of the node (1.0 for the capital and for land nodes; an overseas port node carries less, see NavalAirWorld.seaSupplySources). */
class SupplySource(val province: Int, val capital: Boolean, val scale: Double = 1.0)

/**
 * Supply reach (pure, no world state), SIMPLIFIED from the game's supply flow: supply starts as flow `CAPITAL_INITIAL_SUPPLY_FLOW` (capital) or
 * `NODE_INITIAL_SUPPLY_FLOW` (local nodes) and drops on every province it enters by a penalty of
 * `(START + ADDED x curve(distance)) x (1 + terrain supply_flow_penalty_factor) x railFactor`, where `curve` is the game's logistics falloff
 * (`SUPPLY_FLOW_DIST_LOGISTICS_FALLOFF_*`). A province is supplied with level `min(1, flow)` while the flow is at least
 * `SUPPLY_FLOW_REDUCTION_THRESHOLD`. Not modelled (not the PC rule): infrastructure, railway damage and capacity, trains and trucks, naval and
 * air supply, supply hubs built by the player, rivers, motorisation, and the per-node capacity (many divisions in one province do not drain it).
 * The rail factor is this engine's: `1 - [RAIL_REDUCTION_PER_LEVEL] x level` of the railway link that is entered, at least [RAIL_MIN_FACTOR].
 */
object SupplyCalc {
    const val RAIL_REDUCTION_PER_LEVEL = 0.16
    const val RAIL_MIN_FACTOR = 0.2

    fun curve(d: SupplyDefines, dist: Int): Double = (d.falloffScalar / (1.0 + Math.exp(-d.falloffK * (dist - d.falloffMid)))).coerceAtLeast(d.falloffMin)

    /**
     * Fill [out] (size = province count) with the supply flow reaching each province, 0 where none. [passable] says whether supply may
     * enter a province (controlled by the supplying country), [terrainPenalty] is its `supply_flow_penalty_factor`. Capital and node flows
     * are separate runs (they have their own penalty numbers); the better flow wins in each province.
     */
    fun flow(
        defs: SupplyDefines, sources: List<SupplySource>, out: FloatArray,
        neighbours: (Int) -> List<Int>, passable: (Int) -> Boolean, terrainPenalty: (Int) -> Double, rail: RailNet,
    ) {
        java.util.Arrays.fill(out, 0f)
        run(defs, sources.filter { it.capital }, true, out, neighbours, passable, terrainPenalty, rail)
        run(defs, sources.filter { !it.capital }, false, out, neighbours, passable, terrainPenalty, rail)
    }

    private class E(val p: Int, val f: Double, val d: Int)

    private fun run(
        defs: SupplyDefines, sources: List<SupplySource>, capital: Boolean, out: FloatArray,
        neighbours: (Int) -> List<Int>, passable: (Int) -> Boolean, terrainPenalty: (Int) -> Double, rail: RailNet,
    ) {
        if (sources.isEmpty()) return
        val best = DoubleArray(out.size)
        val curves = DoubleArray(64) { -1.0 }
        val q = PriorityQueue<E>(compareByDescending<E> { it.f })
        val f0 = if (capital) defs.capitalFlow else defs.nodeFlow
        for (s in sources) if (s.province in best.indices && passable(s.province)) {
            val f = f0 * s.scale
            if (f <= best[s.province]) continue
            best[s.province] = f; q.add(E(s.province, f, 0)); if (out[s.province] < f) out[s.province] = f.toFloat()
        }
        val start = if (capital) defs.capitalStart else defs.nodeStart
        val added = if (capital) defs.capitalAdded else defs.nodeAdded
        while (q.isNotEmpty()) {
            val e = q.poll()
            if (e.f < best[e.p] - 1e-9) continue
            val nd = e.d + 1
            val cv = if (nd < curves.size) { if (curves[nd] < 0.0) curves[nd] = curve(defs, nd); curves[nd] } else curve(defs, nd)
            for (n in neighbours(e.p)) {
                if (n !in best.indices || !passable(n)) continue
                val railF = (1.0 - RAIL_REDUCTION_PER_LEVEL * rail.level(e.p, n)).coerceAtLeast(RAIL_MIN_FACTOR)
                val f = e.f - (start + added * cv) * (1.0 + terrainPenalty(n)) * railF
                if (f >= defs.flowThreshold && f > best[n] + 1e-9) {
                    best[n] = f; q.add(E(n, f, nd))
                    if (out[n] < f) out[n] = f.toFloat()
                }
            }
        }
    }

    fun level(flow: Float): Double = Math.min(1.0, flow.toDouble())
}

/** Per-division supply rules, a daily step (pure so it can be tested). */
/** The two infrastructure numbers of the supply flow (the same as [io.cwmobile.economy.EcoRules.INFRA_SUPPLY_PER_LEVEL] and `INFRA_NEUTRAL`). */
object EcoRulesSupply {
    const val INFRA_SUPPLY_PER_LEVEL = 0.06
    const val INFRA_NEUTRAL = 3.0
}

object SupplyRules {
    class Step(val stock: Double, val oosHours: Double, val penalty: Double, val lack: Double)

    /**
     * One step of [hours] for a division at supply [level] (0..1). While the level is below 1 the carried [stock] (hours, at most `SUPPLY_GRACE`)
     * drains by the shortage; once it is gone the division is out of supply: time out of supply grows, the penalty rises linearly to 1 over
     * `MAX_OUT_OF_SUPPLY_DAYS`, and [Step.lack] (the shortage) hits combat. A fully supplied division refills its stock and loses the penalty twice as fast as it came.
     */
    fun day(d: SupplyDefines, stock: Double, oos: Double, level: Double, hours: Double = 24.0): Step {
        val shortage = (1.0 - level).coerceIn(0.0, 1.0)
        var st = stock; var o = oos
        if (shortage <= 0.01) {
            st = Math.min(d.graceHours, st + hours)
            o = Math.max(0.0, o - 2.0 * hours)
        } else {
            st -= hours * shortage
            if (st < 0.0) { o += -st; st = 0.0 }  // the hours not covered by the carried supply count as out of supply
        }
        val pen = (o / (d.maxOosDays * 24.0)).coerceIn(0.0, 1.0)
        val lack = if (st <= 0.0) shortage else 0.0
        return Step(st, o, pen, lack)
    }

    /** Organisation ceiling at penalty [p] (`SUPPLY_ORG_MAX_CAP` at the full penalty). */
    fun orgCap(d: SupplyDefines, p: Double) = 1.0 - p * (1.0 - d.orgCap)
    /** Speed factor at penalty [p] (`OUT_OF_SUPPLY_SPEED` is negative). */
    fun speedFactor(d: SupplyDefines, p: Double) = (1.0 + d.speed * p).coerceAtLeast(0.05)
    /** Organisation regain factor at penalty [p] (`OUT_OF_SUPPLY_MORALE`). */
    fun regainFactor(d: SupplyDefines, p: Double) = (1.0 + d.morale * p).coerceAtLeast(0.0)
}

/**
 * Supply of the countries at war (and the player's), recomputed when control changes, and the daily supply step of every division of those
 * countries. Divisions of countries that are not at war are always fully supplied (SIMPLIFIED: peacetime logistics are not modelled).
 * Sources: the capital province when the country still controls it, else its best controlled victory point province; plus every controlled
 * victory point province as a local node. Supply flows only through provinces the country itself controls.
 * Effects (the game's own numbers, applied in a simple way): organisation ceiling, slower organisation regain, slower movement, combat penalties
 * (see [LandCombat.lackOf]), and attrition: strength lost per day = `OUT_OF_SUPPLY_ATTRITION` x penalty x [ATTRITION_DAILY_SCALE] (this engine's scale).
 */
class SupplySystem(
    private val graph: ProvinceGraph,
    private val territory: Territory,
    val defs: SupplyDefines,
    private val rail: RailNet,
    private val wars: WarBook,
    private val player: () -> String,
    private val stamp: (String) -> Int,
    /** Game hours passed (any steady counter): a supply map is kept for [MIN_REBUILD_HOURS] after the country stamp moved, so a front that changes every hour does not rebuild it every hour. */
    private val hours: (() -> Long)? = null,
) {
    /** Supply consumption factor of a division (negative = less than normal): the logistics skill of its commanders. Set by [WarSim]. */
    var consumption: (Division) -> Double = { 0.0 }
    /**
     * Working infrastructure level (0..5) of a province, from the economy; null = not modelled. SIMPLIFIED, not the PC rule: the flow penalty of entering a province
     * is multiplied by `1 + [INFRA_SUPPLY_PER_LEVEL] x ([INFRA_NEUTRAL] - level)` (level 0: slower, level 5: faster); damaged infrastructure counts less.
     */
    var infra: ((Int) -> Double)? = null
    /** Multiplier (1.0 = none) on the supply that reaches a province, from the occupation: resistance 75 gives `local_supplies_for_controller` -50 percent. */
    var localSupply: ((Int) -> Double)? = null
    /** Changes when infrastructure or resistance changed (the supply flow is recomputed). */
    var salt: () -> Int = { 0 }
    private class Cached(val stamp: Int, val hour: Long, val level: FloatArray)
    /** Extra nodes per country next to the capital and victory point nodes (the navy layer's overseas ports), and a number that changes when they do. */
    var extraSources: ((String) -> List<SupplySource>)? = null
    var extraStamp: () -> Int = { 0 }
    private val cache = HashMap<String, Cached>()
    private var vpProvinces: List<Int>? = null

    private fun vps(): List<Int> = vpProvinces ?: (0 until graph.size).filter { graph.isLand(it) && territory.victoryPoints(it) > 0 }.also { vpProvinces = it }

    /** Supply flow per province for [tag] (the cached array must not be modified). */
    fun flowOf(tag: String): FloatArray {
        val st = (stamp(tag) * 31 + salt()) * 31 + extraStamp()
        val now = hours?.invoke()
        cache[tag]?.let { if (it.stamp == st || (now != null && now - it.hour < MIN_REBUILD_HOURS)) return it.level }
        val out = cache[tag]?.level ?: FloatArray(graph.size)
        val ctl = { p: Int -> territory.controller(p) == tag }
        val sources = ArrayList<SupplySource>()
        val cap = territory.capitalProvince(tag)
        val vp = vps().filter { ctl(it) }
        if (cap != null && ctl(cap)) sources.add(SupplySource(cap, true))
        else vp.maxByOrNull { territory.victoryPoints(it) }?.let { sources.add(SupplySource(it, true)) }
        for (p in vp) sources.add(SupplySource(p, false))
        // overseas convoy nodes (navy layer) join the sources; the infrastructure and resistance multipliers below apply to them too
        extraSources?.invoke(tag)?.let { for (x in it) if (ctl(x.province) && x.scale > 0.0) sources.add(x) }
        val hasInfra = infra != null
        val penalty = DoubleArray(graph.size) { Double.NaN }  // the infrastructure lookups are slow and the flow asks for a province once per neighbour
        SupplyCalc.flow(defs, sources, out, { graph.landNeighbours(it) }, ctl,
            if (hasInfra) { p -> var f = penalty[p]; if (f.isNaN()) { f = (1.0 + (graph.terrainOf(p)?.supplyPenalty ?: 0.0)) * infraFactor(p) - 1.0; penalty[p] = f }; f } else { p -> graph.terrainOf(p)?.supplyPenalty ?: 0.0 }, rail)
        localSupply?.let { ls -> for (i in out.indices) if (out[i] > 0f) { val m = ls(i); if (m != 1.0) out[i] = (out[i] * m).toFloat() } }
        cache[tag] = Cached(st, now ?: 0L, out)
        return out
    }

    /** Forget the supply maps (a reset or a load: the rebuild throttle must not keep the previous game's map). */
    fun clearCache() { cache.clear() }

    /** Supply level 0..1 of [province] for [tag]. */
    fun level(tag: String, province: Int): Double = flowOf(tag).getOrElse(province) { 0f }.let { SupplyCalc.level(it) }

    private fun infraFactor(p: Int): Double {
        val f = infra ?: return 1.0
        return (1.0 + EcoRulesSupply.INFRA_SUPPLY_PER_LEVEL * (EcoRulesSupply.INFRA_NEUTRAL - f(p))).coerceIn(0.5, 1.5)
    }

    private fun tracked(tag: String) = tag == player() || wars.isAtWar(tag)

    /** True when supply matters for [tag] right now. */
    fun active(tag: String) = tracked(tag)

    /** The daily step for every division; returns the divisions whose supply penalty or lack changed in a visible way. */
    fun daily(divisions: List<Division>): Boolean {
        var changed = false
        for (d in divisions) {
            if (d.removed) continue
            if (!tracked(d.owner)) {
                if (d.supplyLevel != 1.0 || d.supplyPenalty != 0.0 || d.oosHours != 0.0) { d.supplyLevel = 1.0; d.supplyPenalty = 0.0; d.supplyLack = 0.0; d.oosHours = 0.0; d.supplyStock = defs.graceHours; changed = true }
                continue
            }
            var lv = level(d.owner, d.province)
            // a better logistics skill makes the same supply go further: the shortage shrinks by the factor
            val cf = consumption(d)
            if (cf != 0.0 && lv < 1.0) lv = 1.0 - (1.0 - lv) * Math.max(0.0, 1.0 + cf)
            val s = SupplyRules.day(defs, d.supplyStock, d.oosHours, lv)
            if (Math.abs(s.penalty - d.supplyPenalty) > 1e-6 || Math.abs(lv - d.supplyLevel) > 0.05 || (s.lack > 0.0) != (d.supplyLack > 0.0)) changed = true
            d.supplyStock = s.stock; d.oosHours = s.oosHours; d.supplyPenalty = s.penalty; d.supplyLack = s.lack; d.supplyLevel = lv
            if (s.penalty > 0.0) {
                val cap = SupplyRules.orgCap(defs, s.penalty)
                if (d.organisation > cap) d.organisation = cap
                val loss = defs.attrition * s.penalty * ATTRITION_DAILY_SCALE
                d.strength = Math.max(MIN_STRENGTH, d.strength - loss)
            }
        }
        return changed
    }

    companion object {
        /** Engine tuning, not a game value: the share of `OUT_OF_SUPPLY_ATTRITION` lost as strength per day (max 1 percent a day). */
        const val ATTRITION_DAILY_SCALE = 0.05
        /** Engine limit (not a game value): the supply map of a country is rebuilt at most this often after its borders moved. */
        const val MIN_REBUILD_HOURS = 12L
        const val MIN_STRENGTH = 0.1
    }
}
