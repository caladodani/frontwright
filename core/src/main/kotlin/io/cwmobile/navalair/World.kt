package io.cwmobile.navalair

import io.cwmobile.military.EdgeKind
import io.cwmobile.military.MapPoint
import io.cwmobile.military.MilitaryWorld
import io.cwmobile.military.MoveOrder
import io.cwmobile.military.OrderManager
import io.cwmobile.military.ProvinceGraph
import io.cwmobile.military.Territory
import io.cwmobile.military.WarBook
import io.cwmobile.military.WarSim
import java.util.PriorityQueue
import java.util.Random

/** One naval battle in a sea province between two sides of task forces. */
class NavalBattle(val id: Int, val province: Int, val seed: Long) {
    val sideA = ArrayList<TaskForce>()
    val sideB = ArrayList<TaskForce>()
    var hours = 0
    var finished = false
    /** Running totals (ships sunk per side) for the panel and the log. */
    var sunkA = 0; var sunkB = 0
    var damageA = 0.0; var damageB = 0.0
    var retreatedA = false; var retreatedB = false
    fun side(tf: TaskForce): Int = if (tf in sideA) 0 else if (tf in sideB) 1 else -1
    override fun toString() = "NavalBattle#$id(prov=$province ${sideA.size} v ${sideB.size}, ${hours}h)"
}

/** Convoys of one country: the number it has, the number it started with, and what raiders sank. */
class ConvoyState(var total: Double, val initial: Double) {
    var sunk: Double = 0.0
    var lastSunkDay: Long = -1000
    val efficiency: Double get() = if (initial <= 0.0) 1.0 else (total / initial).coerceIn(0.0, 1.0)
}

/** Convoy numbers of one country for the top bar and panels. */
class ConvoySummary(val total: Double, val initial: Double, val sunk: Double, val efficiency: Double, val importFactor: Double)

/** Air power of two sides in a region for the superiority view. */
class RegionAir(val region: Int) {
    val power = HashMap<String, Double>()
    val casPlanes = HashMap<String, Double>()
    /** Sum of planes x efficiency x air attack of the CAS wings per owner (divide by [casPlanes] for the mean attack). */
    val casPower = HashMap<String, Double>()
    val wings = HashMap<String, Int>()
}

class PlanResult(val invasion: Invasion?, val error: String?)

/**
 * Fleets and air wings on top of the land war: task forces on the sea province graph, sea combat, naval missions, naval invasions,
 * air wings on state air bases with missions over strategic regions, and the effects of air superiority on land battles.
 *
 * Every rule here is SIMPLIFIED and says so where it is implemented; none of it is the PC rule, although the numbers come from the user's
 * own `common/defines` (NNavy, NAir, NMilitary), `common/units/equipment` and `history/units` files. See the README section
 * "Navies and air forces" for the list.
 */
class NavalAirWorld(
    val graph: ProvinceGraph,
    val strategic: StrategicMap,
    val defs: NavalAirDefines,
    val territory: Territory,
    val wars: WarBook,
    /** Naval base level of a port province (base data plus built levels). */
    val navalBaseLevel: (Int) -> Int,
    /** Air base level of a state. */
    val airBaseLevel: (Int) -> Int,
    val player: () -> String,
) {
    val tfs = LinkedHashMap<Int, TaskForce>()
    val wings = LinkedHashMap<Int, AirWing>()
    val battles = LinkedHashMap<Int, NavalBattle>()          // by sea province
    val invasions = LinkedHashMap<Int, Invasion>()
    val convoys = HashMap<String, ConvoyState>()
    /** Ports: province -> base level at the start (the live level comes from [navalBaseLevel]). */
    var ports: Set<Int> = emptySet()
    /** Divisions that sit in a sea province because they are embarked on a transport; id -> invasion id. */
    val embarked = HashMap<Int, Int>()
    /** Land divisions that landed from the sea: id -> game day of the landing (amphibious penalty window). */
    val landedDay = HashMap<Int, Long>()

    var nextTfId = 1; var nextShipId = 1; var nextWingId = 1; var nextBattleId = 1; var nextInvasionId = 1

    /** The air war step (weather, interception, bombing, port strikes, recon, paradrops, reinforcement) and the intel of land forces; see io.cwmobile.air and io.cwmobile.intel. */
    val airWar = io.cwmobile.air.AirWar(this)
    val intel = io.cwmobile.intel.IntelWorld(this)
    /** The aircraft designs of all countries (set when the world is built; null in tests that do not need them). */
    var designs: io.cwmobile.air.PlaneDesigns?
        get() = airWar.designs
        set(v) { airWar.designs = v }

    // land side (null in pure sea/air tests)
    var world: MilitaryWorld? = null
    var orders: OrderManager? = null
    var sim: WarSim? = null

    var dayProvider: () -> Long = { 0L }
    /**
     * Calendar hook (hour of the game clock, 0..23). When set, the daily step runs at the calendar's midnight instead of after 24 simulated hours
     * (the two drifted apart after a load or a capped frame), see [hour]. Null in tests: the world then counts its own 24 hours.
     */
    var hourOfDay: (() -> Int)? = null
    /** Debug only (the navscript `prep` command): shortens the preparation of new invasion plans for emulator tests. Null in normal play and never saved. */
    var prepDaysOverride: Double? = null
    var onEvent: ((String) -> Unit)? = null
    var logger: ((String) -> Unit)? = null
    /** Bumped on every change a view cares about (task force moved, battle, wing mission...). */
    var version = 0
        private set
    fun bump() { version++ }

    internal var hourCarry = 0.0
    internal var hoursSinceDay = 0
    /** Calendar day of the last daily step (Long.MIN_VALUE until the first hour is simulated). */
    internal var lastDailyDay = Long.MIN_VALUE
    private val shipOwnerCache = HashMap<Int, String>()

    fun news(involved: Collection<String>, msg: String) {
        logger?.invoke(msg)
        if (player() in involved) onEvent?.invoke(msg)
    }

    // ------------------------------------------------------------------ basic queries

    fun atWar(a: String, b: String) = wars.atWar(a, b)
    /** Extra friendship that has nothing to do with a war (the player's faction and subjects share their sight at peace); set by the map layer. */
    var alliance: ((String, String) -> Boolean)? = null
    fun friendly(a: String, b: String) = a == b || wars.sameSide(a, b) || alliance?.invoke(a, b) == true
    fun enemiesOf(tag: String): Set<String> = wars.enemiesOf(tag)

    fun isDocked(tf: TaskForce) = graph.isLand(tf.province)
    fun px(a: Int, b: Int): Double { val p = graph.centre(a); val q = graph.centre(b); return Math.hypot((p.x - q.x).toDouble(), (p.y - q.y).toDouble()) }
    fun kmBetween(a: Int, b: Int): Double = px(a, b) * KM_PER_PIXEL

    fun tfsOf(tag: String): List<TaskForce> = tfs.values.filter { it.owner == tag && it.alive.isNotEmpty() }
    fun tfsAt(province: Int): List<TaskForce> = tfs.values.filter { it.province == province && it.alive.isNotEmpty() }
    fun wingsOf(tag: String): List<AirWing> = wings.values.filter { it.owner == tag && it.planes > 0 }
    fun wingsInState(state: Int): List<AirWing> = wings.values.filter { it.baseState == state && it.planes > 0 }
    fun airBaseProvince(state: Int): Int {
        val ps = territory.provincesOfState(state).filter { graph.isLand(it) }
        return ps.maxByOrNull { territory.victoryPoints(it) } ?: ps.firstOrNull() ?: 0
    }

    // ------------------------------------------------------------------ sea routes

    /** Whether [tag] may sail through the canal at province [through] (Suez, Kiel, Panama): its own or an ally's land. Rule evaluation is SIMPLIFIED. */
    private fun canalOk(tag: String, through: Int): Boolean {
        if (through < 0) return true
        val c = territory.controller(through) ?: return true
        return friendly(tag, c) || !wars.isAtWar(c)
    }

    /**
     * A* over sea provinces from [from] to [to]. Either end may be a port (land) province; land provinces are never crossed. Cost is the
     * distance between province centres in pixels. Canals need [owner] access (see [canalOk]). Returns the province list or null.
     */
    fun seaPath(owner: String, from: Int, to: Int): IntArray? {
        if (from == to) return intArrayOf(from)
        val g = HashMap<Int, Double>(); val prev = HashMap<Int, Int>()
        val open = PriorityQueue<DoubleArray>(compareBy { it[0] })
        val closed = HashSet<Int>()
        g[from] = 0.0
        open.add(doubleArrayOf(px(from, to), from.toDouble()))
        while (open.isNotEmpty()) {
            val cur = open.poll()[1].toInt()
            if (cur == to) {
                val path = ArrayList<Int>(); var c = to; path.add(c)
                while (c != from) { c = prev[c]!!; path.add(c) }
                path.reverse(); return path.toIntArray()
            }
            if (!closed.add(cur)) continue
            val gc = g[cur]!!
            for (e in graph.edges(cur)) {
                val n = e.to
                if (n in closed) continue
                val ok = when (e.kind) {
                    EdgeKind.SEA -> true
                    EdgeKind.CANAL -> canalOk(owner, e.through)
                    EdgeKind.COAST -> (cur == from || n == to || cur == to || n == from)
                    else -> false
                }
                if (!ok) continue
                // only the two ends may be land
                if (graph.isLand(n) && n != to && n != from) continue
                if (!graph.isLand(n) && !graph.isSea(n)) continue
                val ng = gc + px(cur, n)
                if (ng < (g[n] ?: Double.MAX_VALUE)) { g[n] = ng; prev[n] = cur; open.add(doubleArrayOf(ng + px(n, to), n.toDouble())) }
            }
        }
        return null
    }

    fun routeLength(route: IntArray): Double { var s = 0.0; for (i in 0 until route.size - 1) s += px(route[i], route[i + 1]); return s }

    /** Days for one leg at [speedKmh]. SIMPLIFIED: pixels x 7.1 km / (speed x 24 h x [SEA_DAY_FRACTION]). */
    fun legDays(a: Int, b: Int, speedKmh: Double): Double = (kmBetween(a, b) / (speedKmh.coerceAtLeast(1.0) * 24.0 * SEA_DAY_FRACTION)).coerceAtLeast(0.05)

    fun etaDays(tf: TaskForce): Double {
        val r = tf.route ?: return 0.0
        var t = 0.0
        for (i in tf.leg until r.size - 1) { val full = legDays(r[i], r[i + 1], tf.speedKmh); t += if (i == tf.leg) full * (1.0 - tf.progress) else full }
        return t
    }

    /** Can [tag] dock in port province [p]: a land province held by it or a friend. */
    fun canDock(tag: String, p: Int): Boolean {
        if (!graph.isLand(p) || graph.coastalSeas(p).isEmpty()) return false
        val c = territory.controller(p) ?: territory.owner(p) ?: return false
        return friendly(tag, c) && navalBaseLevel(p) >= 1
    }

    /** Own ports of [tag] (docking allowed), nearest first from [from]. */
    fun nearestPorts(tag: String, from: Int, limit: Int = 4): List<Int> =
        ports.filter { canDock(tag, it) }.sortedBy { px(from, it) }.take(limit)

    // ------------------------------------------------------------------ orders for task forces

    /** Sail [tf] to [dest] (a sea province or a port). Returns an error text or null. */
    fun moveTo(tf: TaskForce, dest: Int): String? {
        if (tf.battleId >= 0) return "Task force is in battle"
        if (tf.invasionId >= 0) return "Task force is escorting an invasion"
        if (graph.isLand(dest) && !canDock(tf.owner, dest)) return "Cannot dock there"
        if (!graph.isLand(dest) && !graph.isSea(dest)) return "Ships can only sail to sea provinces or ports"
        val from = currentNode(tf)
        val r = seaPath(tf.owner, from, dest) ?: return "No sea route"
        startRoute(tf, from, r)
        tf.mission = NavalMission.HOLD; tf.region = 0
        version++
        return null
    }

    /** The province a task force is "at" for route planning: the one it stands in (the one it is heading to when mid-leg). */
    private fun currentNode(tf: TaskForce): Int {
        val r = tf.route
        return if (r != null && tf.progress > 0.0) r[tf.leg + 1] else tf.province
    }

    private fun startRoute(tf: TaskForce, from: Int, r: IntArray) {
        val mid = tf.route != null && tf.progress > 0.0 && tf.province != from
        tf.retreating = false
        tf.speedKmh = tf.slowest()
        if (r.size < 2 && !mid) { tf.route = null; tf.leg = 0; tf.progress = 0.0; return }
        if (mid) {
            // finish the leg under way, then follow the new route
            val old = tf.route!!
            tf.route = intArrayOf(old[tf.leg]) + r
            tf.leg = 0
        } else { tf.route = r; tf.leg = 0; tf.progress = 0.0 }
    }

    fun stop(tf: TaskForce) {
        val r = tf.route ?: return
        if (tf.progress > 0.0) { tf.route = intArrayOf(r[tf.leg], r[tf.leg + 1]); tf.leg = 0 } else { tf.route = null; tf.leg = 0 }
        version++
    }

    /**
     * Give [tf] a mission on strategic sea region [region]: it sails to the region anchor and stays. PATROL answers enemies in its region,
     * STRIKE_FORCE also hunts them in neighbouring regions, CONVOY_RAIDING sinks enemy convoys there. Returns an error text or null.
     */
    fun setMission(tf: TaskForce, mission: NavalMission, region: Int): String? {
        if (tf.invasionId >= 0) return "Task force is escorting an invasion"
        if (mission == NavalMission.HOLD) { tf.mission = mission; tf.region = 0; version++; return null }
        val rg = strategic.region(region) ?: return "No such region"
        if (rg.seaProvinces.isEmpty()) return "That is not a sea region"
        if (mission == NavalMission.CONVOY_RAIDING && tf.alive.none { it.cls == ShipClass.SUBMARINE || it.cls == ShipClass.SCREEN || it.cls == ShipClass.CAPITAL }) return "No ships fit for raiding"
        if (mission == NavalMission.CONVOY_ESCORT && tf.alive.none { it.cls == ShipClass.SCREEN }) return "Only task forces with screen ships escort convoys"
        if (tf.battleId < 0) {
            val dest = rg.anchor
            val from = currentNode(tf)
            if (from != dest) {
                val r = seaPath(tf.owner, from, dest) ?: return "No sea route to that region"
                startRoute(tf, from, r)
            }
        }
        tf.mission = mission; tf.region = region
        version++
        return null
    }

    /** Take [tf] off its mission (it stays where it is). */
    fun stopMission(tf: TaskForce) { tf.mission = NavalMission.HOLD; tf.region = 0; version++ }

    // ------------------------------------------------------------------ landmasses

    private val landmass = HashMap<Int, Int>()
    private var nextLandmass = 1

    /** Id of the landmass (land provinces connected without crossing sea or straits) of land province [p]; 0 for sea. Used by the AI to find coasts it cannot reach on foot. */
    fun landmassOf(p: Int): Int {
        landmass[p]?.let { return it }
        if (!graph.isLand(p)) return 0
        val id = nextLandmass++
        landmass[p] = id
        for (c in graph.landComponent(p, false)) landmass[c] = id
        return id
    }

    // ------------------------------------------------------------------ time

    /** Advance [days] game days in hourly steps (a cap per call keeps a long frame from stalling). */
    fun advance(days: Double) {
        if (days <= 0.0) return
        if (tfs.isEmpty() && wings.isEmpty()) return
        hourCarry += days * 24.0
        var steps = 0
        val t0 = System.nanoTime()
        while (hourCarry >= 1.0 && steps < MAX_HOURS) {
            hourCarry -= 1.0
            hour()
            steps++
            if (frameBudgetNanos > 0L && System.nanoTime() - t0 > frameBudgetNanos) break
        }
        if (steps >= MAX_HOURS) hourCarry = 0.0
        // hours the frame had no time for wait for the next frames, but never more than a day: the navy runs slower than the calendar instead of freezing the frame
        if (hourCarry > 24.0) hourCarry = 24.0
    }

    /** Time one [advance] call may use (ns); 0 = no limit (tests). */
    var frameBudgetNanos = 0L

    val ai = NavalAirAi(this)

    /** Longest time in nanoseconds of each part of a step (tests and profiling); slow parts also log through [io.cwmobile.Perf.slow]. */
    internal val profMax = HashMap<String, Long>()
    internal val profSum = HashMap<String, Long>()
    internal val profCount = HashMap<String, Int>()
    private inline fun <T> prof(name: String, f: () -> T): T {
        val t0 = System.nanoTime()
        try { return f() } finally {
            val dt = System.nanoTime() - t0
            if (dt > (profMax[name] ?: 0L)) profMax[name] = dt
            profSum.merge(name, dt, Long::plus); profCount.merge(name, 1, Int::plus)
            io.cwmobile.Perf.slow("naval.$name", t0)
        }
    }

    fun hour() {
        prof("moveTfs") { moveTfs(1.0 / 24.0) }
        prof("detectContacts") { detectContacts() }
        if (battles.isNotEmpty()) prof("battles") { stepBattles(); carrierSorties() }
        if (invasions.isNotEmpty()) stepInvasions(1.0 / 24.0)
        hoursSinceDay++
        if (hoursSinceDay % SPOTTING_EVERY_HOURS == 0) prof("spotting") { spotting.update(SPOTTING_EVERY_HOURS.toDouble()) }
        // daily step: with a calendar it runs when the calendar day changes (and catches up the skipped days, at most MAX_HOURS / 24: a frame simulates at most that many days of hours, so ships and the daily step stay in step at extreme speed), else after 24 hours
        if (hourOfDay != null) {
            val day = dayProvider()
            if (lastDailyDay == Long.MIN_VALUE) lastDailyDay = day
            else if (day != lastDailyDay) {
                var n = Math.min(MAX_HOURS / 24L, Math.max(1L, day - lastDailyDay))
                lastDailyDay = day; hoursSinceDay = 0
                dailyOwed += n.toInt()
            }
            sliceDaily()
        } else if (hoursSinceDay >= 24) { hoursSinceDay = 0; dailyOwed++; finishDaily() }
    }

    /** Daily steps still to run (a calendar day passed): they run one step an hour so a day with heavy parts does not land in one frame. */
    private var dailyOwed = 0
    private var dailyAt = -1
    private var dailyDay = 0L

    /** Run the daily work that is still owed to the end (a save and the tests need a settled world). */
    fun clearDaily() { dailyOwed = 0; dailyAt = -1 }

    fun finishDaily() { while (dailyAt >= 0 || dailyOwed > 0) sliceDaily() }

    private fun sliceDaily() {
        if (dailyAt < 0) {
            if (dailyOwed <= 0) return
            dailyOwed--; dailyRuns++; dailyDay = dayProvider(); dailyAt = 0
        }
        val day = dailyDay
        when (dailyAt) {
            0 -> { prof("d.capitulated") { dropCapitulated() }; prof("d.repair") { repairAndRest() } }
            1 -> prof("d.hunt") { huntTargets() }
            2 -> { prof("d.dominance") { updateDominance() }; prof("d.raid") { raidConvoys(day) }; regainConvoys(day) }
            3 -> prof("d.seaSupply") { updateSeaSupply(day) }
            4 -> prof("d.air") { airDaily(day) }
            5 -> prof("d.intel") {
                // one viewer an hour: the step stays here until the intel has none left
                if (!intel.dayOpen) intel.dailyBegin(day)
                if (intel.dailyNext()) dailyAt--
            }
            6 -> { carrierDaily(); prof("d.strike") { navalStrikeDaily(day) }; invasionDaily() }
            7 -> prof("d.ai") { ai.daily(day) }
        }
        if (++dailyAt >= DAILY_STEPS) { dailyAt = -1; version++ }
    }

    /** Number of daily steps run (tests). */
    internal var dailyRuns = 0L

    private fun dropCapitulated() {
        if (wars.capitulated.isEmpty()) return
        val gone = tfs.values.filter { it.owner in wars.capitulated }
        for (t in gone) removeTf(t)
        val w = wings.values.filter { it.owner in wars.capitulated }
        for (x in w) wings.remove(x.id)
        // an invasion of a country that has capitulated is called off; its embarked divisions are released from the transports
        for (inv in invasions.values) if (inv.owner in wars.capitulated && inv.phase != Invasion.Phase.DONE && inv.phase != Invasion.Phase.FAILED) {
            for (id in inv.divisionIds) embarked.remove(id)
            inv.phase = Invasion.Phase.FAILED; inv.note = "owner capitulated"
        }
    }

    fun removeTf(t: TaskForce) {
        battles.values.forEach { b -> b.sideA.remove(t); b.sideB.remove(t) }
        tfs.remove(t.id)
    }

    // ------------------------------------------------------------------ movement

    private fun moveTfs(dt: Double) {
        for (t in tfs.values.toList()) {
            val r = t.route ?: continue
            if (t.battleId >= 0) continue
            var left = dt
            while (left > 1e-9 && t.route != null) {
                val rt = t.route!!
                val full = legDays(rt[t.leg], rt[t.leg + 1], t.speedKmh)
                val need = full * (1.0 - t.progress)
                if (left >= need) {
                    left -= need
                    t.province = rt[t.leg + 1]
                    t.leg++; t.progress = 0.0
                    if (t.leg >= rt.size - 1) { t.route = null; t.leg = 0; arrive(t); break }
                    if (graph.isLand(t.province)) { /* passing a port: nothing */ }
                } else { t.progress += left / full; left = 0.0 }
            }
            if (r !== t.route) version++
        }
    }

    private fun arrive(t: TaskForce) {
        if (t.retreating) t.retreating = false
        version++
    }

    // ------------------------------------------------------------------ contacts and battles

    /** A battle starts when hostile task forces share a sea province (docked ships are safe: there are no port strikes here). */
    private fun detectContacts() {
        val byProv = HashMap<Int, MutableList<TaskForce>>()
        for (t in tfs.values) if (t.hasAlive && !graph.isLand(t.province)) byProv.getOrPut(t.province) { ArrayList() }.add(t)
        for ((p, list) in byProv) {
            if (list.size < 2) continue
            val free = list.filter { it.battleId < 0 && !it.retreating }
            if (free.isEmpty()) continue
            val existing = battles[p]
            if (existing != null) {
                // late arrivals join the side they are friendly with, or the side opposed to the first side they are at war with
                for (t in free) {
                    val a0 = existing.sideA.firstOrNull(); val b0 = existing.sideB.firstOrNull()
                    when {
                        a0 != null && friendly(a0.owner, t.owner) -> { existing.sideA.add(t); t.battleId = existing.id }
                        b0 != null && friendly(b0.owner, t.owner) -> { existing.sideB.add(t); t.battleId = existing.id }
                        a0 != null && atWar(a0.owner, t.owner) -> { existing.sideB.add(t); t.battleId = existing.id; t.route = null }
                        b0 != null && atWar(b0.owner, t.owner) -> { existing.sideA.add(t); t.battleId = existing.id; t.route = null }
                    }
                }
                revealBattle(existing)
                continue
            }
            val seed = free.firstOrNull { f -> free.any { atWar(f.owner, it.owner) } } ?: continue
            val a = free.filter { friendly(seed.owner, it.owner) }
            val bSide = free.filter { x -> a.none { friendly(it.owner, x.owner) } && a.any { atWar(it.owner, x.owner) } }
            if (bSide.isEmpty()) continue
            val b = NavalBattle(nextBattleId++, p, p.toLong() * 100003L + nextBattleId * 7919L)
            b.sideA.addAll(a); b.sideB.addAll(bSide)
            for (t in a + bSide) { t.battleId = b.id; t.route = null; t.progress = 0.0; t.leg = 0 }
            battles[p] = b
            revealBattle(b)
            news(a.map { it.owner } + bSide.map { it.owner }, "Naval battle at ${seaName(p)}: ${a.joinToString { it.name }} against ${bSide.joinToString { it.name }}")
            version++
        }
    }

    /** The two sides of [b] know each other fully from the first hour (the spotting update runs only every [SPOTTING_EVERY_HOURS]). */
    private fun revealBattle(b: NavalBattle) {
        spotting.reveal(b.sideA.mapTo(HashSet()) { it.owner }, b.sideB)
        spotting.reveal(b.sideB.mapTo(HashSet()) { it.owner }, b.sideA)
    }

    fun seaName(p: Int): String = strategic.region(strategic.regionOf(p))?.name?.let { regionLabel(it) } ?: "sea province $p"

    /** Region names are loc keys like STRATEGICREGION_12; the caller supplies a formatter for display. */
    var regionNamer: (String) -> String = { it }
    private fun regionLabel(key: String) = regionNamer(key)

    /** Display name of strategic region [id] (land or sea). */
    fun regionName(id: Int): String = strategic.region(id)?.name?.let { regionLabel(it) } ?: "region $id"

    private fun stepBattles() {
        for (b in battles.values.toList()) stepBattle(b)
    }

    private fun capitalClass(c: ShipClass) = c == ShipClass.CAPITAL || c == ShipClass.CARRIER || c == ShipClass.SUBMARINE

    /**
     * One battle hour. SIMPLIFIED, loosely after the NNavy defines (hit chance, evasion, damage randomness, torpedo criticals, damage to
     * strength and organisation, activation hours, minimum duration, retreat decision chance):
     *  - a ship fires each weapon it has [SHOTS_PER_HOUR] times an hour at a random enemy ship: guns (lg, hg) and torpedoes at surface
     *    ships, `sub_attack` at submarines. Carriers fire their guns only (their air groups are not modelled).
     *  - hit chance = COMBAT_BASE_HIT_CHANCE x (1 - evasion from the target's speed) x a size factor from its strength, never below
     *    COMBAT_MIN_HIT_CHANCE; halved at very low organisation. Torpedoes use COMBAT_EVASION_TO_HIT_CHANCE_TORPEDO_MULT.
     *  - damage = attack x (1 - rand x COMBAT_DAMAGE_RANDOMNESS); guns are cut by armour above their piercing; torpedoes crit for x2 (10%).
     *    Strength damage = damage x COMBAT_DAMAGE_TO_STR_FACTOR, task force organisation falls by the damage taken over its strength.
     *  - from COMBAT_MIN_DURATION hours a task force with organisation under 25 percent, or one that is outgunned 2:1, retreats with
     *    probability COMBAT_RETREAT_DECISION_CHANCE per hour (capital ships half as often) to the nearest port of its country.
     *  - no spotting, weather, fuel, air support, mines, critical hits other than torpedo ones, or fire exchange groups.
     */
    private fun stepBattle(b: NavalBattle) {
        b.sideA.removeAll { it.alive.isEmpty() || tfs[it.id] == null || it.battleId != b.id }
        b.sideB.removeAll { it.alive.isEmpty() || tfs[it.id] == null || it.battleId != b.id }
        if (b.sideA.isEmpty() || b.sideB.isEmpty()) { endBattle(b); return }
        val rng = Random(b.seed * 7919L + b.hours)
        val hitsStr = HashMap<Ship, Double>()
        val tfOf = HashMap<Ship, TaskForce>()
        for (t in b.sideA + b.sideB) for (s in t.ships) tfOf[s] = t
        fun fireSide(from: List<TaskForce>, to: List<TaskForce>, side: Int) {
            val shooters = from.flatMap { it.alive }
            // SIMPLIFIED reading of CAPITAL_ONLY_COMBAT_ACTIVATE_TIME / ALL_SHIPS_ACTIVATE_TIME: for the first ALL_SHIPS_ACTIVATE_TIME hours only
            // carriers, capital ships and submarines of a side that has some fire; screens join afterwards (a side with only screens fires at once)
            val capitalOnly = b.hours < maxOf(defs.allActivate, defs.capitalActivate) && shooters.any { capitalClass(it.cls) }
            val targets = to.flatMap { it.alive }
            if (targets.isEmpty()) return
            val surface = targets.filter { it.cls != ShipClass.SUBMARINE }
            val subs = targets.filter { it.cls == ShipClass.SUBMARINE }
            for (s in shooters) {
                if (capitalOnly && !capitalClass(s.cls)) continue
                val tf = tfOf[s] ?: continue
                val orgMod = if (tf.org < 0.3) 1.0 + defs.d("NNavy", "COMBAT_LOW_ORG_HIT_CHANCE_PENALTY", -0.5) else 1.0
                val st = s.stats
                val frac = s.strengthFraction
                for (k in 0 until SHOTS_PER_HOUR) {
                    if (st.lg > 0.0 && surface.isNotEmpty()) shoot(s, surface[rng.nextInt(surface.size)], st.lg * frac, st.lgPierce, false, orgMod, rng, hitsStr)
                    if (st.hg > 0.0 && surface.isNotEmpty()) shoot(s, pickHeavy(surface, rng), st.hg * frac, st.hgPierce, false, orgMod, rng, hitsStr)
                    if (st.torpedo > 0.0 && surface.isNotEmpty()) shoot(s, pickHeavy(surface, rng), st.torpedo * frac, 0.0, true, orgMod, rng, hitsStr)
                    if (st.subAttack > 0.0 && subs.isNotEmpty()) shoot(s, subs[rng.nextInt(subs.size)], st.subAttack * frac * 4.0, 0.0, false, orgMod, rng, hitsStr)
                }
            }
        }
        fireSide(b.sideA, b.sideB, 0)
        fireSide(b.sideB, b.sideA, 1)
        // apply damage after both sides fired (simultaneous exchange)
        val sunkNow = ArrayList<Ship>()
        for ((s, d) in hitsStr) {
            val dmg = d * defs.damageToStr
            val tf = tfOf[s] ?: continue
            val before = s.strength
            s.strength = Math.max(0.0, s.strength - dmg)
            val lost = before - s.strength
            if (b.sideA.contains(tf)) b.damageB += lost else b.damageA += lost
            tf.org = Math.max(0.0, tf.org - lost / Math.max(1.0, tf.maxStrength) * defs.damageToOrg * ORG_PER_STRENGTH)
            if (s.strength <= 1e-9) { s.sunk = true; s.strength = 0.0; sunkNow.add(s) }
        }
        for (s in sunkNow) {
            val tf = tfOf[s] ?: continue
            if (b.sideA.contains(tf)) b.sunkA++ else b.sunkB++
            news(listOf(tf.owner), "${s.name} (${tf.name}) sunk in the battle at ${seaName(b.province)}")
            onShipLost(s, tf)
            if (tf.alive.isEmpty()) { removeTf(tf) }
        }
        b.hours++
        version++
        // retreat decisions
        if (b.hours >= defs.minDuration) {
            for (side in 0..1) {
                val mine = if (side == 0) b.sideA else b.sideB
                val theirs = if (side == 0) b.sideB else b.sideA
                val theirPower = theirs.sumOf { it.power }
                val minePower = mine.sumOf { it.power }
                for (t in mine.toList()) {
                    val capital = t.countOf(ShipClass.CAPITAL) + t.countOf(ShipClass.CARRIER) > 0
                    val chance = defs.retreatChance * (if (capital) defs.capitalRetreatMult else 1.0)
                    val weak = t.org < 0.25 || (minePower * 2.0 < theirPower)
                    if (weak && Random(b.seed + b.hours * 31L + t.id).nextDouble() < chance) retreat(t, b)
                }
            }
        }
        if (b.sideA.isEmpty() || b.sideB.isEmpty() || (b.sideA + b.sideB).all { it.alive.isEmpty() }) endBattle(b)
    }

    private fun pickHeavy(targets: List<Ship>, rng: Random): Ship {
        // larger ships draw more shots: weight by max strength
        val total = targets.sumOf { it.stats.maxStrength.coerceAtLeast(1.0) }
        var r = rng.nextDouble() * total
        for (t in targets) { r -= t.stats.maxStrength.coerceAtLeast(1.0); if (r <= 0) return t }
        return targets.last()
    }

    private fun shoot(s: Ship, t: Ship, attack: Double, pierce: Double, torp: Boolean, orgMod: Double, rng: Random, hits: HashMap<Ship, Double>) {
        if (t.sunk) return
        val evasion = (t.stats.speed * defs.evasionToHit * (if (torp) defs.evasionTorpedoMult else 1.0)).coerceIn(0.0, 0.5)
        val profile = Math.sqrt((t.stats.maxStrength / 40.0).coerceIn(0.3, 6.0)).coerceIn(0.6, 2.0)
        val chance = Math.max(defs.minHitChance, defs.hitChance * (1.0 - evasion) * profile * orgMod)
        if (rng.nextDouble() >= chance) return
        var dmg = attack * (1.0 - rng.nextDouble() * defs.damageRandomness)
        if (!torp && t.stats.armor > 0.0 && pierce < t.stats.armor) dmg *= Math.max(0.2, pierce / t.stats.armor)
        if (torp && rng.nextDouble() < defs.torpedoCritChance) dmg *= defs.torpedoCritMult
        hits.merge(t, dmg, Double::plus)
    }

    private fun retreat(t: TaskForce, b: NavalBattle) {
        val ports = nearestPorts(t.owner, t.province, 3)
        for (p in ports) {
            val r = seaPath(t.owner, t.province, p) ?: continue
            b.sideA.remove(t); b.sideB.remove(t)
            if (b.sideA.contains(t)) b.retreatedA = true
            t.battleId = -1
            t.retreating = true
            t.mission = NavalMission.HOLD; t.region = 0
            t.speedKmh = t.slowest()
            t.route = r; t.leg = 0; t.progress = 0.0
            news(listOf(t.owner), "${t.name} retreats from the battle at ${seaName(b.province)}")
            return
        }
    }

    private fun endBattle(b: NavalBattle) {
        b.finished = true
        battles.remove(b.province)
        for (t in b.sideA + b.sideB) if (t.battleId == b.id) t.battleId = -1
        val ownersA = b.sideA.map { it.owner }; val ownersB = b.sideB.map { it.owner }
        news(ownersA + ownersB, "Naval battle at ${seaName(b.province)} ended after ${b.hours / 24}d ${b.hours % 24}h: ${b.sunkA} ships sunk on one side, ${b.sunkB} on the other")
        // troopships in the province are lost when no escort of theirs is left
        for (inv in invasions.values) if (inv.phase == Invasion.Phase.SAILING && inv.transitProvince == b.province) transportCheck(inv)
        version++
    }

    // ------------------------------------------------------------------ dominance and daily upkeep

    private val domCache = HashMap<Int, HashMap<String, Double>>()

    /** Naval dominance of each country in a sea region: the `naval_dominance_factor` of its ships at sea there, scaled by strength. */
    private fun updateDominance() {
        domCache.clear()
        for (t in tfs.values) {
            if (graph.isLand(t.province) || t.alive.isEmpty()) continue
            val r = strategic.regionOf(t.province)
            if (r == 0) continue
            domCache.getOrPut(r) { HashMap() }.merge(t.owner, t.dominance, Double::plus)
        }
        // air bases and naval presence in the region help a little (AIR_BASE_DOMINANCE_FACTOR per air base level of own states there)
    }

    fun dominanceOf(region: Int, tag: String): Double = domCache[region]?.get(tag) ?: 0.0

    /** Share of naval dominance in [region] held by the side of [tag] against the countries at war with it (null: nobody is there). */
    fun dominanceShare(region: Int, tag: String): Double? {
        val m = domCache[region] ?: return null
        var mine = 0.0; var theirs = 0.0
        for ((c, v) in m) { if (friendly(tag, c)) mine += v else if (atWar(tag, c)) theirs += v }
        if (mine + theirs <= 0.0) return null
        return mine / (mine + theirs)
    }

    /** True when the side of [tag] may use the sea region: no enemy there, or at least DOMINANCE_CONTROLLED_THRESHOLD_RATIO of the dominance. */
    fun hasSuperiority(region: Int, tag: String): Boolean {
        val m = domCache[region] ?: return true
        val enemy = m.entries.filter { atWar(tag, it.key) }.sumOf { it.value }
        if (enemy <= 0.0) return true
        val share = dominanceShare(region, tag) ?: return true
        return share >= defs.dominanceControl
    }

    private fun repairAndRest() {
        for (t in tfs.values) {
            if (t.alive.isEmpty()) continue
            val docked = isDocked(t) && canDock(t.owner, t.province) && t.route == null
            if (docked) {
                // SIMPLIFIED: ships in a friendly port repair 4 percent of their strength a day (the PC uses dockyards allocated to repairs)
                for (s in t.alive) s.strength = Math.min(s.stats.maxStrength, s.strength + s.stats.maxStrength * PORT_REPAIR_PER_DAY)
                t.org = Math.min(1.0, t.org + 0.25)
            } else if (t.battleId < 0) t.org = Math.min(1.0, t.org + (if (t.route == null) 0.06 else 0.01))
        }
    }

    /** Patrols and strike forces look for enemy task forces in or next to their region once a day. */
    private fun huntTargets() {
        for (t in tfs.values.toList()) {
            if (t.alive.isEmpty() || t.battleId >= 0 || t.invasionId >= 0) continue
            if (t.mission != NavalMission.PATROL && t.mission != NavalMission.STRIKE_FORCE && t.mission != NavalMission.CONVOY_ESCORT) continue
            if (t.route != null && !t.retreating && t.progress > 0.0) continue
            val rg = strategic.region(t.region) ?: continue
            val regions = HashSet<Int>(); regions.add(rg.id)
            if (t.mission == NavalMission.STRIKE_FORCE) regions.addAll(rg.neighbours)
            val here = currentNode(t)
            val targets = tfs.values.filter { e ->
                e.alive.isNotEmpty() && atWar(t.owner, e.owner) && !graph.isLand(e.province) && strategic.regionOf(e.province) in regions && identified(t.owner, e)
            }
            if (targets.isEmpty()) {
                val anchor = rg.anchor
                if (t.route == null && here != anchor && !t.retreating) { val r = seaPath(t.owner, here, anchor); if (r != null) startRoute(t, here, r) }
                continue
            }
            val e = targets.minByOrNull { px(here, it.province) } ?: continue
            // aggression: strike forces engage at AGGRESSION high (2.0): own power x 2 >= theirs; patrols only fight what comes to them
            if (t.mission == NavalMission.PATROL && px(here, e.province) > 0.0 && strategic.regionOf(e.province) != rg.id) continue
            val factor = if (t.mission == NavalMission.STRIKE_FORCE) 2.0 else 1.25
            if (t.power * factor < e.power) continue
            val r = seaPath(t.owner, here, e.province) ?: continue
            startRoute(t, here, r)
        }
    }

    val spotting = Spotting(this)
    fun regionOfTf(t: TaskForce): Int = strategic.regionOf(t.province)

    /** Whether [viewer]'s side has spotted task force [e] (progress at least `SPOTTING_MISSION_DETECTION_THRESHOLD_LOW`); see [Spotting]. */
    fun spotted(viewer: String, e: TaskForce): Boolean = spotting.spotted(viewer, e)
    /** Spotted well enough to be attacked on purpose (progress at least `SPOTTING_MISSION_DETECTION_THRESHOLD_MEDIUM`). */
    fun identified(viewer: String, e: TaskForce): Boolean = spotting.identified(viewer, e)

    // ------------------------------------------------------------------ convoys

    private fun portShare(tag: String, region: Int): Double {
        val rg = strategic.region(region) ?: return 0.0
        val near = HashSet<Int>(rg.neighbours); near.add(region)
        var inRegion = 0.0; var all = 0.0
        for (p in ports) {
            if (territory.controller(p) != tag) continue
            val lvl = navalBaseLevel(p).toDouble().coerceAtLeast(1.0)
            all += lvl
            val seas = graph.coastalSeas(p)
            if (seas.any { strategic.regionOf(it) in near }) inRegion += lvl
        }
        return if (all <= 0.0) 0.0 else inRegion / all
    }

    /**
     * Convoy raiding (SIMPLIFIED): every day each raiding task force in its mission region sinks a share of the enemy convoys that pass
     * there. The convoys that pass are the enemy's convoys times the share of its ports on that coast; the share sunk is
     * CONVOY_ATTACK_BASE_FACTOR times the raiders' strength over the escorts there. Convoys regain after CONVOY_EFFICIENCY_REGAIN_AFTER_DAYS.
     * The result is `ConvoyState`: the economy reads it through [importFactor] (imports) and the supply system through [seaSupplySources]
     * (overseas supply), see the convoy section below. Screens on a CONVOY_ESCORT mission in the region count fully against the raiders, screens
     * on other missions half.
     */
    internal fun raidConvoys(day: Long) {
        val lostToday = HashMap<String, Double>()
        for (t in tfs.values) {
            if (t.mission != NavalMission.CONVOY_RAIDING || t.alive.isEmpty() || t.battleId >= 0) continue
            if (graph.isLand(t.province) || strategic.regionOf(t.province) != t.region) continue
            val raiders = t.alive.sumOf { when (it.cls) { ShipClass.SUBMARINE -> 1.0; ShipClass.CAPITAL, ShipClass.CARRIER -> 0.4; else -> 0.6 } * it.strengthFraction }
            if (raiders <= 0.0) continue
            for (e in enemiesOf(t.owner)) {
                val cs = convoys[e] ?: continue
                val weight = portShare(e, t.region)
                if (weight <= 0.0) continue
                val escorts = tfs.values.filter { it.owner == e && !graph.isLand(it.province) && strategic.regionOf(it.province) == t.region }.sumOf { x -> x.alive.count { it.cls == ShipClass.SCREEN } * (if (x.mission == NavalMission.CONVOY_ESCORT) 1.0 else 0.5) }
                val exposed = cs.total * weight * 0.5
                // each raider unit counts for a fifth (a task force of eight submarines is not eight times a fleet), and only a quarter of the
                // intercepted share is lost per day: SIMPLIFIED tuning, five Polish submarines used to wipe 200 German convoys in a week
                val share = (defs.convoyAttackBase * raiders * 0.2 / (1.0 + escorts * 0.5)).coerceIn(0.0, 0.3)
                // all raiders together sink at most CONVOY_DAILY_LOSS_CAP of the start number a day (SIMPLIFIED: with eight sub flotillas the sum of their shares emptied a 200 convoy fleet in 25 days)
                val room = Math.max(0.0, cs.initial * CONVOY_DAILY_LOSS_CAP - (lostToday[e] ?: 0.0))
                val sunk = Math.min(Math.min(cs.total, exposed * share * 0.25), room)
                lostToday.merge(e, sunk, Double::plus)
                if (sunk < 0.01) continue
                cs.total -= sunk; cs.sunk += sunk; cs.lastSunkDay = day
                if (sunk >= 1.0 && Math.floorMod(day, 7L) == 0L) news(listOf(t.owner, e), "${t.name} has sunk ${cs.sunk.toInt()} convoys of ${e} so far")
            }
        }
    }

    private fun regainConvoys(day: Long) {
        for (c in convoys.values) {
            if (c.total >= c.initial || day - c.lastSunkDay < defs.convoyRegainDays) continue
            c.total = Math.min(c.initial, c.total + c.initial * defs.convoyRegainSpeed * 0.25)
        }
    }

    fun convoyEfficiency(tag: String): Double = Math.max(defs.convoyMinEfficiency, convoys[tag]?.efficiency ?: 1.0)

    /**
     * Share of the imports that still reach [tag] (SIMPLIFIED): the economy's stand-in for imports (a production line never drops below a quarter
     * of its speed for lack of resources) is made of land trade ([LAND_IMPORT_SHARE]) and of what convoys carry, which falls with the convoy
     * efficiency (convoys left over convoys at the start, at least CONVOY_EFFICIENCY_MIN_VALUE). 1.0 for a country with no convoy state.
     */
    fun importFactor(tag: String): Double = LAND_IMPORT_SHARE + (1.0 - LAND_IMPORT_SHARE) * convoyEfficiency(tag)

    /** What the top bar and the panels show about the convoys of [tag]; null when it has no convoys. */
    fun convoySummary(tag: String): ConvoySummary? {
        val c = convoys[tag] ?: return null
        return ConvoySummary(c.total, c.initial, c.sunk, convoyEfficiency(tag), importFactor(tag))
    }

    // ------------------------------------------------------------------ overseas supply

    /** A supply node the convoys keep alive: a controlled port the capital's land network does not reach. [scale] multiplies the node flow of the supply system. */
    class SeaSupply(val province: Int, val scale: Double)

    /** Bumped when the set of sea supply nodes or their scale changes (the supply system recomputes its flows). */
    var seaSupplyVersion = 0
        private set
    private val seaSupply = HashMap<String, List<SeaSupply>>()
    private class SeaLink(val owner: String, val regions: List<Int>, val km: Double, val checkedDay: Long)
    private val seaLinks = HashMap<Int, SeaLink>()

    fun seaSupplySources(tag: String): List<SeaSupply> = seaSupply[tag] ?: emptyList()

    /** Land provinces controlled by [tag] that are connected to its capital (or its best victory point) by provinces it controls. */
    private fun homeComponent(tag: String): Set<Int> {
        val start = territory.capitalProvince(tag)?.takeIf { territory.controller(it) == tag }
            ?: ports.filter { territory.controller(it) == tag }.maxByOrNull { territory.victoryPoints(it) } ?: return emptySet()
        val seen = HashSet<Int>(); val stack = ArrayDeque<Int>()
        seen.add(start); stack.add(start)
        while (stack.isNotEmpty()) {
            val c = stack.removeLast()
            for (n in graph.landNeighbours(c)) if (territory.controller(n) == tag && seen.add(n)) stack.add(n)
        }
        return seen
    }

    /**
     * Overseas supply (SIMPLIFIED, not the PC supply routes): a country at war that has convoys feeds every port it controls (naval base level 1+)
     * that its capital's land network does not reach, as a supply node with the flow `NODE_INITIAL_SUPPLY_FLOW x` [SEA_SUPPLY_FLOW_SHARE] x the
     * convoy efficiency x the share of the convoys it can spare: half of the convoys left carry supply, a division near the port needs
     * SUPPLY_CONVOY_FACTOR convoys times (1 + the sea distance to the nearest home port in 1500 km). A port with no sea route to a home port gets
     * nothing; a route through a sea region where the enemy has the naval dominance carries a quarter. Recomputed daily (the route search every
     * [SEA_LINK_DAYS] days). The supply system adds these nodes next to the land ones.
     */
    private fun updateSeaSupply(day: Long) {
        val w = world
        var changed = false
        // route searches are the expensive part: a few per day, the oldest links wait (the render thread runs this step)
        var budget = SEA_LINK_BUDGET
        val tags = HashSet<String>()
        for (t in tfs.values) tags.add(t.owner)
        tags.addAll(convoys.keys)
        for (tag in tags) {
            val cs = convoys[tag]
            if (cs == null || !wars.isAtWar(tag) && tag != player() || tag in wars.capitulated) { if (seaSupply.remove(tag) != null) changed = true; continue }
            val home = prof("d.ss.home") { homeComponent(tag) }
            val homePorts = ports.filter { it in home && canDock(tag, it) }
            val out = ArrayList<SeaSupply>()
            if (homePorts.isNotEmpty()) {
                var pool = cs.total * 0.5
                val eff = convoyEfficiency(tag)
                for (p in ports) {
                    if (p in home || territory.controller(p) != tag || navalBaseLevel(p) < 1 || graph.coastalSeas(p).isEmpty()) continue
                    var link = seaLinks[p]?.takeIf { it.owner == tag }  // a port that changed hands needs a new search from the new owner's home ports
                    if ((link == null || day - link.checkedDay >= SEA_LINK_DAYS) && budget > 0) {
                        budget--
                        val from = graph.coastalSeas(p).first()
                        val h = homePorts.minByOrNull { px(p, it) }!!
                        val r = prof("d.ss.path") { seaPath(tag, from, graph.coastalSeas(h).first()) }
                        link = SeaLink(tag, r?.map { strategic.regionOf(it) }?.filter { it != 0 }?.distinct() ?: emptyList(), if (r == null) -1.0 else routeLength(r) * KM_PER_PIXEL, day)
                        seaLinks[p] = link
                    }
                    if (link == null || link.km < 0.0) continue  // not searched yet (the daily budget of route searches is used up): the node comes within a few days
                    val blocked = link.regions.any { !hasSuperiority(it, tag) }
                    val near = if (w == null) 1 else (w.divisionsAt(p) + graph.landNeighbours(p).flatMap { w.divisionsAt(it) }).count { it.owner == tag && !it.removed }
                    val need = defs.supplyConvoyFactor * Math.max(1, near) * (1.0 + link.km / 1500.0)
                    val share = Math.min(1.0, pool / Math.max(1e-6, need))
                    pool = Math.max(0.0, pool - need)
                    val scale = SEA_SUPPLY_FLOW_SHARE * eff * share * (if (blocked) 0.25 else 1.0)
                    out.add(SeaSupply(p, scale))
                }
            }
            val old = seaSupply[tag]
            if (old == null || old.size != out.size || old.indices.any { old[it].province != out[it].province || Math.abs(old[it].scale - out[it].scale) > 0.03 }) { seaSupply[tag] = out; changed = true }
        }
        if (changed) seaSupplyVersion++
    }

    // ------------------------------------------------------------------ air

    fun stateOfWing(w: AirWing) = w.baseState

    fun baseCapacity(state: Int): Int = (airBaseLevel(state) * defs.airCapacityMult).toInt()
    fun basePlanes(state: Int): Int = wings.values.filter { it.baseState == state }.sumOf { it.planes }

    /** Distance in km from the wing's base to the centre of [region]. */
    fun rangeKm(w: AirWing, region: Int): Double {
        val rg = strategic.region(region) ?: return Double.MAX_VALUE
        val b = wingProvince(w)
        if (b == 0) return Double.MAX_VALUE
        val c = graph.centre(b)
        return Math.hypot((c.x - rg.centre.x).toDouble(), (c.y - rg.centre.y).toDouble()) * KM_PER_PIXEL
    }

    /** Whether the design of [x] may fly [mission] at all (its modules decide; wings of legacy equipment follow their role). */
    fun canFly(x: AirWing, mission: AirMission): Boolean {
        if (mission == AirMission.NONE) return true
        val st = x.stats
        if (st != null) return st.can(mission.token)
        return when (mission) {
            AirMission.AIR_SUPERIORITY, AirMission.INTERCEPT -> x.role == AirRole.FIGHTER
            AirMission.CAS -> x.role == AirRole.CAS || x.role == AirRole.TACTICAL
            AirMission.NAVAL_STRIKE, AirMission.PORT_STRIKE -> x.role == AirRole.NAVAL
            AirMission.STRATEGIC_BOMB -> x.role == AirRole.STRATEGIC || x.role == AirRole.TACTICAL
            AirMission.RECON -> x.role == AirRole.RECON
            else -> false
        }
    }

    /** Give [w] a mission over [region]; returns an error text or null. SIMPLIFIED: the region must lie within the wing's `air_range` of its base. */
    fun assignAir(w: AirWing, mission: AirMission, region: Int): String? {
        if (mission == AirMission.NONE) { w.mission = mission; w.region = 0; version++; return null }
        val rg = strategic.region(region) ?: return "No such region"
        if (w.role == AirRole.OTHER) return "Transport planes cannot fly this mission"
        if (!canFly(w, mission)) return "${w.name} cannot fly ${mission.label.lowercase()} (its design does not allow it)"
        if (mission == AirMission.CAS && rg.landProvinces.isEmpty()) return "CAS needs a region with land"
        if ((mission == AirMission.CAS || mission == AirMission.STRATEGIC_BOMB) && w.onCarrier) return "Carrier groups do not fly ${mission.label.lowercase()}"
        if (mission == AirMission.STRATEGIC_BOMB && rg.landProvinces.isEmpty()) return "Strategic bombing needs a region with land"
        if (mission == AirMission.NAVAL_STRIKE && rg.seaProvinces.isEmpty()) return "A naval strike needs a region with sea"
        if (mission == AirMission.PORT_STRIKE && rg.landProvinces.none { ports.contains(it) }) return "That region has no port to strike"
        if (w.onCarrier && carrierOf(w) == null) return "The carrier is gone"
        val km = rangeKm(w, region)
        if (km > w.range) return "Out of range (${km.toInt()} km, range ${w.range.toInt()} km)"
        if (w.region != region || w.mission != mission) w.efficiency = Math.max(0.1, w.efficiency * (1.0 - defs.regionChangePenalty))
        if (w.mission != mission || w.region != region) { w.targetState = 0 }
        w.mission = mission; w.region = region
        version++
        return null
    }

    /** Move [w] to another state's air base (instant here, the PC takes hours; the wing starts with low efficiency). */
    fun rebase(w: AirWing, state: Int): String? {
        if (w.onCarrier) return "A carrier air group cannot rebase"
        if (state == w.baseState) return "Already based there"
        if (airBaseLevel(state) < 1) return "That state has no air base"
        val p = airBaseProvince(state)
        val c = territory.controller(p) ?: return "Not your state"
        if (!friendly(w.owner, c)) return "Not your state"
        if (basePlanes(state) + w.planes > baseCapacity(state) * 2) return "Air base is full"
        w.baseState = state; w.mission = AirMission.NONE; w.region = 0; w.efficiency = 0.3
        version++
        return null
    }

    private val airCache = HashMap<Int, RegionAir>()

    /** Recompute the air power in each region from the wings on missions (daily, after air combat). */
    fun recomputeAir() {
        airCache.clear()
        for (w in wings.values) {
            if (w.planes <= 0 || w.mission == AirMission.NONE || w.region == 0) continue
            val ra = airCache.getOrPut(w.region) { RegionAir(w.region) }
            val pen = if (w.onCarrier) 1.0 else capacityFactor(w.baseState)
            val eff = w.efficiency * pen
            ra.wings.merge(w.owner, 1, Int::plus)
            when (w.mission) {
                AirMission.AIR_SUPERIORITY -> ra.power.merge(w.owner, w.planes * w.powerPerPlane * eff, Double::plus)
                AirMission.CAS -> { ra.casPlanes.merge(w.owner, w.planes * eff, Double::plus); ra.casPower.merge(w.owner, w.planes * eff * w.casAttack, Double::plus) }
                else -> {}
            }
        }
    }

    /** Overcrowded bases cut efficiency: planes above capacity weigh CAPACITY_PENALTY. */
    fun capacityFactor(state: Int): Double {
        val cap = baseCapacity(state)
        val used = basePlanes(state)
        if (cap <= 0) return 0.5
        if (used <= cap) return 1.0
        return (1.0 - (used - cap).toDouble() / used * defs.airCapacityPenalty).coerceIn(0.3, 1.0)
    }

    fun airOf(region: Int): RegionAir? = airCache[region]

    /** Regions where a wing flies a mission (the air balance is shown there). */
    fun airRegions(): Collection<Int> = airCache.keys

    /** Air superiority of the side of [tag] in [region]: -1 (enemy dominates) .. +1 (it dominates); 0 when nobody flies there. */
    fun superiority(region: Int, tag: String): Double {
        val ra = airCache[region] ?: return 0.0
        var mine = 0.0; var theirs = 0.0
        for ((c, v) in ra.power) { if (friendly(tag, c)) mine += v else if (atWar(tag, c)) theirs += v }
        if (mine + theirs <= 0.0) return 0.0
        val size = (strategic.region(region)?.pixels ?: 0L).toDouble() * defs.superiorityPixelScale
        return (mine - theirs) / (mine + theirs + size)
    }

    private fun airDaily(day: Long) {
        airWar.daily(day)
        recomputeAir()
    }

    // ----- effects on land combat

    /**
     * Attack bonus of the CAS wings of [tag]'s side over [province]: AIR_SUPPORT_BASE x coverage, where coverage is the CAS planes on
     * station over LAND_AIR_COMBAT_MAX_PLANES_PER_ENEMY_WIDTH planes per point of enemy front width (capped at 1). SIMPLIFIED: a flat
     * attack multiplier, the PC also rolls CAS damage dice against the enemy front each hour.
     */
    fun casAttackBonus(province: Int, tag: String, enemyWidth: Double): Double {
        val ra = airCache[strategic.regionOf(province)] ?: return 0.0
        var planes = 0.0
        for ((c, v) in ra.casPlanes) if (friendly(tag, c)) planes += v
        if (planes <= 0.0) return 0.0
        val coverage = Math.min(1.0, planes / Math.max(1.0, defs.casPlanesPerWidth * enemyWidth))
        return defs.airSupportBase * coverage
    }

    /** CAS planes of the side of [tag] on station over [province] and their mean air attack (null: none). */
    fun casStrike(province: Int, tag: String): io.cwmobile.military.AirStrike? {
        val ra = airCache[strategic.regionOf(province)] ?: return null
        var planes = 0.0; var power = 0.0
        for ((c, v) in ra.casPlanes) if (friendly(tag, c)) { planes += v; power += ra.casPower[c] ?: 0.0 }
        return if (planes <= 0.0) null else io.cwmobile.military.AirStrike(planes, power / planes)
    }

    /** Defence modifier (negative) for [tag]'s divisions in [province] when the enemy has air superiority: ENEMY_AIR_SUPERIORITY_IMPACT x how much. */
    fun superiorityDefenceMod(province: Int, tag: String): Double {
        val s = superiority(strategic.regionOf(province), tag)
        return if (s < 0.0) defs.enemySuperiorityDefence * -s else 0.0
    }

    /** Speed factor for land units of [tag] in [province] under enemy air superiority (ENEMY_AIR_SUPERIORITY_SPEED_IMPACT). */
    fun superioritySpeedFactor(province: Int, tag: String): Double {
        val s = superiority(strategic.regionOf(province), tag)
        return if (s < 0.0) 1.0 + defs.enemySuperioritySpeed * -s else 1.0
    }

    /** Amphibious landing penalty (NNavy AMPHIBIOUS_LANDING_PENALTY) on a landed division's attack for [LANDING_PENALTY_DAYS] days. */
    fun landingAttackPenalty(divisionId: Int): Double {
        val d = landedDay[divisionId] ?: return 0.0
        return if (dayProvider() - d <= LANDING_PENALTY_DAYS) defs.landingPenalty else 0.0
    }

    // ------------------------------------------------------------------ naval invasions

    /** Active invasion plans of [owner]. */
    fun invasionsOf(owner: String) = invasions.values.filter { it.owner == owner && it.phase != Invasion.Phase.DONE && it.phase != Invasion.Phase.FAILED }

    fun coastalLandingSeas(target: Int): List<Int> = graph.coastalSeas(target)

    /**
     * Plan a naval invasion of [divisionIds] standing in port province [port] against coastal land province [target] held by an enemy.
     * Needs a naval base in the port, at most BASE_NAVAL_INVASION_DIVISION_CAP divisions, at most NAVAL_INVASION_PLAN_CAP plans per
     * country, and a sea route. Preparation takes NAVAL_INVASION_PREPARE_DAYS days and only advances on days when every sea region
     * on the route is under the owner's naval superiority ([hasSuperiority]); the divisions must stay in the port.
     */
    fun planInvasion(owner: String, divisionIds: List<Int>, port: Int, target: Int): PlanResult {
        val w = world
        if (divisionIds.isEmpty()) return PlanResult(null, "No divisions selected")
        if (divisionIds.size > defs.invasionDivisionCap) return PlanResult(null, "At most ${defs.invasionDivisionCap} divisions per invasion")
        if (invasionsOf(owner).size >= defs.invasionPlanCap) return PlanResult(null, "Only ${defs.invasionPlanCap} invasion plan at a time")
        if (!graph.isLand(port) || graph.coastalSeas(port).isEmpty()) return PlanResult(null, "Divisions are not in a port")
        if (navalBaseLevel(port) < 1) return PlanResult(null, "The port has no naval base")
        if (territory.controller(port) != owner) return PlanResult(null, "You do not hold the port")
        if (!graph.isLand(target) || graph.coastalSeas(target).isEmpty()) return PlanResult(null, "Target is not a coastal province")
        val tc = territory.controller(target)
        if (tc == null || !atWar(owner, tc)) return PlanResult(null, "Target must be held by a country you are at war with")
        if (w != null) for (id in divisionIds) {
            val d = w.divisions.firstOrNull { it.id == id } ?: return PlanResult(null, "Unknown division")
            if (d.owner != owner || d.removed) return PlanResult(null, "Not your division")
            if (d.province != port) return PlanResult(null, "${d.name} is not in the port")
            if (embarked.containsKey(id)) return PlanResult(null, "${d.name} is already embarked")
        }
        var best: IntArray? = null; var bestLen = Double.MAX_VALUE; var bs = 0; var bl = 0
        for (s in graph.coastalSeas(port)) for (l in graph.coastalSeas(target)) {
            val r = seaPath(owner, s, l) ?: continue
            val len = routeLength(r)
            if (len < bestLen) { bestLen = len; best = r; bs = s; bl = l }
        }
        if (best == null) return PlanResult(null, "No sea route to the target")
        val regions = best.map { strategic.regionOf(it) }.filter { it != 0 }.distinct()
        val inv = Invasion(nextInvasionId++, owner, divisionIds, port, target, bs, bl, best, regions)
        inv.prepNeeded = prepDaysOverride ?: defs.invasionPrepareDays
        invasions[inv.id] = inv
        news(listOf(owner, tc), "Naval invasion of ${target} from ${port} planned: ${inv.prepNeeded.toInt()} days of preparation")
        version++
        return PlanResult(inv, null)
    }

    fun cancelInvasion(id: Int) {
        val inv = invasions[id] ?: return
        if (inv.phase == Invasion.Phase.SAILING || inv.phase == Invasion.Phase.LANDING) return // too late
        inv.phase = Invasion.Phase.FAILED; inv.note = "cancelled"
        for (d in inv.divisionIds) embarked.remove(d)
        releaseEscort(inv)
        version++
    }

    /** Daily preparation: advances only while the divisions wait in the port and the route is under naval superiority. */
    private fun invasionDaily() {
        // the escort of an invasion that ended is free again
        for (inv in invasions.values) if ((inv.phase == Invasion.Phase.DONE || inv.phase == Invasion.Phase.FAILED) && inv.escortFleet >= 0) releaseEscort(inv)
        for (inv in invasions.values.toList()) {
            if (inv.phase != Invasion.Phase.PREPARING) continue
            val w = world
            if (territory.controller(inv.port) != inv.owner) { inv.phase = Invasion.Phase.FAILED; inv.note = "port lost"; continue }
            if (w != null) {
                val ds = inv.divisionIds.mapNotNull { id -> w.divisions.firstOrNull { it.id == id && !it.removed } }
                if (ds.size < inv.divisionIds.size) { inv.phase = Invasion.Phase.FAILED; inv.note = "divisions lost"; continue }
                if (ds.any { it.province != inv.port }) { inv.phase = Invasion.Phase.FAILED; inv.note = "divisions left the port"; continue }
            }
            val tc = territory.controller(inv.target)
            if (tc == null || !atWar(inv.owner, tc)) { inv.phase = Invasion.Phase.FAILED; inv.note = "target no longer an enemy"; continue }
            val blocked = inv.regionsOnRoute.firstOrNull { !hasSuperiority(it, inv.owner) }
            if (blocked != null) { inv.note = "waiting: no naval superiority in ${strategic.region(blocked)?.name?.let { regionLabel(it) } ?: blocked}"; continue }
            inv.note = "preparing"
            inv.prepDone += 1.0
            if (inv.prepDone >= inv.prepNeeded) launch(inv)
        }
    }

    /** The task force escorting [inv], or null. */
    fun escortTf(inv: Invasion): TaskForce? = inv.escortFleet.takeIf { it >= 0 }?.let { tfs[it] }?.takeIf { it.invasionId == inv.id && it.alive.isNotEmpty() }

    private fun releaseEscort(inv: Invasion) {
        tfs[inv.escortFleet]?.let { if (it.invasionId == inv.id) it.invasionId = -1 }
        inv.escortFleet = -1
    }

    private fun launch(inv: Invasion) {
        val w = world; val om = orders
        if (w != null) for (id in inv.divisionIds) {
            val d = w.divisions.first { it.id == id }
            om?.orders?.remove(d.id)
            sim?.armies?.book?.detach(d.id)
            w.move(d, inv.seaStart)
            embarked[d.id] = inv.id
        }
        om?.bump()
        inv.phase = Invasion.Phase.SAILING; inv.leg = 0; inv.progress = 0.0; inv.note = "at sea"
        escortTf(inv)?.let { it.province = inv.seaStart; it.route = null; it.progress = 0.0; it.leg = 0 }
        news(listOf(inv.owner), "The invasion fleet sails for ${inv.target}")
        version++
    }

    /** Armed task forces of the owner in the invasion fleet's province: they protect the transports. */
    fun escortsOf(inv: Invasion): List<TaskForce> =
        tfs.values.filter { it.owner == inv.owner && it.alive.any { s -> s.cls != ShipClass.SUPPORT } && it.province == inv.transitProvince && !graph.isLand(it.province) }

    /** Assign [tf], docked in the invasion's port, to escort it: it sails with the transports and fights for them. */
    fun escortInvasion(tf: TaskForce, inv: Invasion): String? {
        if (tf.owner != inv.owner) return "Not your invasion"
        if (inv.phase != Invasion.Phase.PREPARING) return "The invasion has already sailed"
        if (tf.province != inv.port) return "The task force must be in ${inv.port} (the invasion port)"
        tf.invasionId = inv.id; tf.mission = NavalMission.HOLD; tf.region = 0; tf.route = null
        inv.escortFleet = tf.id
        version++
        return null
    }

    private fun stepInvasions(dt: Double) {
        for (inv in invasions.values.toList()) {
            when (inv.phase) {
                Invasion.Phase.SAILING -> {
                    val rt = inv.route
                    if (inv.leg >= rt.size - 1) { beginLanding(inv); continue }
                    // the transports wait while their escort fights
                    if (escortTf(inv)?.battleId?.let { it >= 0 } == true) { transportCheck(inv); continue }
                    val speed = defs.transferSpeed * TRANSPORT_SPEED_MULT
                    val full = legDays(rt[inv.leg], rt[inv.leg + 1], speed)
                    val need = full * (1.0 - inv.progress)
                    if (dt >= need) {
                        inv.leg++; inv.progress = 0.0
                        embarkedMove(inv, rt[inv.leg])
                        escortTf(inv)?.let { it.province = rt[inv.leg]; it.route = null; it.progress = 0.0; it.leg = 0 }
                        if (inv.leg >= rt.size - 1) beginLanding(inv)
                    } else inv.progress += dt / full
                    transportCheck(inv)
                }
                Invasion.Phase.LANDING -> {
                    inv.landingHours -= 1.0
                    if (inv.landingHours <= 0.0) finishLanding(inv)
                }
                else -> {}
            }
        }
        @Suppress("UNUSED_VARIABLE") val u = dt
    }

    private fun embarkedMove(inv: Invasion, province: Int) {
        val w = world ?: return
        for (id in inv.divisionIds) w.divisions.firstOrNull { it.id == id && !it.removed }?.let { if (it.province != province) w.move(it, province) }
        orders?.bump()
    }

    private fun beginLanding(inv: Invasion) {
        if (inv.phase == Invasion.Phase.LANDING) return
        inv.phase = Invasion.Phase.LANDING
        // AMPHIBIOUS_INVADE_MOVEMENT_COST at AMPHIBIOUS_INVADE_SPEED_BASE per hour: 24 / 0.5 = 48 hours
        inv.landingHours = defs.landingCost / Math.max(0.01, defs.landingSpeedBase)
        inv.note = "landing"
        news(listOf(inv.owner), "The invasion fleet reaches ${inv.target}; landing begins")
    }

    /**
     * Transports are lost when an armed enemy task force shares their province and no armed task force of the owner is there (40 percent
     * per hour). SIMPLIFIED: transports have no ship stats of their own; the divisions on board are lost with them.
     */
    private fun transportCheck(inv: Invasion) {
        if (inv.phase != Invasion.Phase.SAILING && inv.phase != Invasion.Phase.LANDING) return
        val p = inv.transitProvince
        val enemies = tfsAt(p).filter { atWar(it.owner, inv.owner) && it.alive.any { s -> s.cls != ShipClass.SUPPORT } }
        if (enemies.isEmpty() || escortsOf(inv).isNotEmpty()) return
        if (Random(inv.id * 977L + dayProvider() * 24 + hoursSinceDay).nextDouble() < 0.4) sinkTransports(inv, enemies.first().owner)
    }

    private fun sinkTransports(inv: Invasion, by: String) {
        val w = world
        if (w != null) for (id in inv.divisionIds) {
            val d = w.divisions.firstOrNull { it.id == id && !it.removed } ?: continue
            embarked.remove(id)
            sim?.let { s -> w.remove(d); orders?.orders?.remove(d.id) } ?: w.remove(d)
        }
        orders?.bump()
        inv.phase = Invasion.Phase.FAILED; inv.note = "transports sunk"
        news(listOf(inv.owner, by), "The invasion fleet of ${inv.owner} was sunk at sea")
    }

    private fun finishLanding(inv: Invasion) {
        val w = world; val om = orders
        val day = dayProvider()
        val tc = territory.controller(inv.target)
        var landed = 0
        if (w != null && om != null) {
            for (id in inv.divisionIds) {
                val d = w.divisions.firstOrNull { it.id == id && !it.removed } ?: continue
                embarked.remove(id)
                landedDay[d.id] = day
                // the landing is an ordinary attack order from the sea province into the target: battle if defended, occupation if not
                if (d.province != inv.seaLanding) w.move(d, inv.seaLanding)
                val speed = om.speedOf(d)
                om.orders[d.id] = MoveOrder(d.id, intArrayOf(inv.seaLanding, inv.target), 0, 0.0, speed)
                landed++
            }
            om.bump()
        }
        inv.phase = Invasion.Phase.DONE; inv.note = "landed"
        releaseEscort(inv)
        if (tc != null) news(listOf(inv.owner, tc), "$landed divisions land at ${inv.target}")
        version++
    }

    // ------------------------------------------------------------------ reset / bookkeeping

    /**
     * Connect the land war: [w] holds the divisions (invasions embark and land them), [om] the move orders (landings are move orders from
     * the sea province; air superiority slows divisions through [OrderManager.speedFactor]) and [sm] the combat (CAS bonus, enemy air
     * superiority on defence, amphibious landing penalty through the [io.cwmobile.military.LandCombat] hooks).
     */
    fun attachLand(w: MilitaryWorld, om: OrderManager, sm: WarSim) {
        world = w; orders = om; sim = sm
        val c = sm.combat
        fun tagOf(b: io.cwmobile.military.Battle, side: Int): String? = (if (side == 0) b.attackers else b.defenders).firstOrNull { !it.removed }?.owner
        c.airAttackBonus = { b, side ->
            val tag = tagOf(b, side)
            if (tag == null) 0.0 else {
                val enemy = if (side == 0) b.defenders else b.attackers
                casAttackBonus(b.province, tag, enemy.filter { !it.removed }.sumOf { w.statsOf(it).combatWidth.toDouble() })
            }
        }
        c.airDefenceMod = { b, side -> tagOf(b, side)?.let { superiorityDefenceMod(b.province, it) } ?: 0.0 }
        c.divisionAttackMod = { d -> landingAttackPenalty(d.id) }
        c.casOf = { b, side -> tagOf(b, side)?.let { casStrike(b.province, it) } }
        c.superiorityOf = { b, side -> tagOf(b, side)?.let { superiority(strategic.regionOf(b.province), it) } ?: 0.0 }
        sm.reserved = { d -> ai.reserved(d) }
        val prev = om.speedFactor
        om.speedFactor = { d ->
            val base = prev?.invoke(d) ?: 1.0
            if (airCache.isEmpty()) base else base * superioritySpeedFactor(d.province, d.owner)
        }
    }

    /** Rebuilds the start state from the order of battle (set by the builder). */
    var repopulate: (() -> Unit)? = null

    /** Back to the start of the scenario: all task forces, wings, battles and plans as the OOB gives them. */
    fun resetToStart() {
        clearDaily()
        tfs.clear(); wings.clear(); battles.clear(); invasions.clear(); convoys.clear(); embarked.clear(); landedDay.clear()
        nextTfId = 1; nextShipId = 1; nextWingId = 1; nextBattleId = 1; nextInvasionId = 1
        hourCarry = 0.0; hoursSinceDay = 0; lastDailyDay = Long.MIN_VALUE
        seaSupply.clear(); seaLinks.clear(); seaSupplyVersion++
        spotting.clear(); ai.reset()
        airWar.clear(); intel.clear(); designs?.restore(null)
        repopulate?.invoke()
        bindDesigns()
        alignClock()
        afterRestore()
    }

    /** Link the wings of the order of battle to the premade designs of their owners (so the stockpile can reinforce them). */
    fun bindDesigns() {
        for (x in wings.values) if (x.designId == null) x.designId = airWar.designIdOf(x)
    }

    /** Put the world's hour counter on the calendar's hour (a new game or a load without a saved clock). */
    fun alignClock() {
        hourOfDay?.let { hoursSinceDay = it().coerceIn(0, 23) }
        lastDailyDay = Long.MIN_VALUE
    }

    /** Recompute the derived caches after a reset or a load. */
    fun afterRestore() { updateDominance(); recomputeAir(); version++ }

    /** Dominance and air caches after the world was built. */
    fun recompute() { updateDominance(); recomputeAir() }

    fun invasionOfDivision(id: Int): Invasion? = embarked[id]?.let { invasions[it] }

    companion object {
        /** Share of the sea-borne imports that arrives by land trade instead (SIMPLIFIED engine constant, see [importFactor]). */
        const val LAND_IMPORT_SHARE = 0.25
        /** Flow of an overseas supply node as a share of NODE_INITIAL_SUPPLY_FLOW at full convoy efficiency (engine constant). */
        const val SEA_SUPPLY_FLOW_SHARE = 0.5
        const val SEA_LINK_DAYS = 6L
        const val SEA_LINK_BUDGET = 6
        const val CONVOY_DAILY_LOSS_CAP = 0.01
        /** Game hours between two spotting updates. */
        const val SPOTTING_EVERY_HOURS = 6
        /** The world map is about 5632 px for 40,000 km (same constant as land movement). */
        const val KM_PER_PIXEL = 7.1
        /** Share of the day ships actually make way. A tuning constant, not a PC value. */
        const val SEA_DAY_FRACTION = 0.5
        const val MAX_HOURS = 96
        const val DAILY_STEPS = 8
        /** Times a ship fires each weapon per hour in a naval battle (tuning constant: the PC fires in many ticks). */
        const val SHOTS_PER_HOUR = 2
        /** Task force organisation lost per unit of strength fraction damage (tuning constant). */
        const val ORG_PER_STRENGTH = 2.0
        const val PORT_REPAIR_PER_DAY = 0.04
        /** Daily share of an opposing wing an attacking fighter wing shoots down at ratio 1 (tuning constant). */
        const val AIR_DAILY_LOSS = 0.05
        const val LANDING_PENALTY_DAYS = 3L
        /** Transports sail at NAVAL_TRANSFER_BASE_SPEED times this (the PC adds technology and escort bonuses that are not modelled). */
        const val TRANSPORT_SPEED_MULT = 3.0
    }
}
