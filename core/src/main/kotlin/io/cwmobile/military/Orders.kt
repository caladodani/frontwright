package io.cwmobile.military

/**
 * One division's move order: walk [path] (province ids, first = where the order started) leg by leg.
 * [leg] is the index of the province being left, [progress] (0..1) how far along the leg to `path[leg + 1]`.
 * [startX]/[startY] is the stack slot the division left from (NaN: use the province centre), only for smooth drawing.
 */
class MoveOrder(
    val divisionId: Int,
    val path: IntArray,
    var leg: Int,
    var progress: Double,
    val speedKmh: Double,
    var startX: Float = Float.NaN,
    var startY: Float = Float.NaN,
) {
    val destination: Int get() = path[path.size - 1]
}

/**
 * Movement of divisions along the province graph. SIMPLIFIED, not the PC rules:
 *  - A leg (province centre to province centre) takes `pixels * KM_PER_PIXEL * terrainCost(destination) / (speed * 24 * MARCH_FRACTION)` days.
 *    Terrain cost is the `movement_cost` of the province's terrain from common/terrain. The PC derives movement from the
 *    province's own travel time, roads/rail, weather, supply and organisation; none of that exists here.
 *  - A group ordered together moves at the speed of its slowest division (as in the PC), each division on its own path.
 *  - A new order given mid-leg lets the division finish that leg first (no turning round between provinces); a cancel stops it at the nearest province (see [cancel]).
 *  - Divisions only move through land of the player's own country (no wars, military access or alliances yet) and no
 *    straits are crossed. Other countries never move.
 * Division positions are kept by the [MilitaryWorld]: a division's province changes when it reaches the next province.
 */
class OrderManager(private val world: MilitaryWorld) {
    private val graph = world.graph
    private val byId = HashMap<Int, Division>().also { m -> world.divisions.forEach { m[it.id] = it } }
    val orders = LinkedHashMap<Int, MoveOrder>()

    init { world.onSpawn = { d -> byId[d.id] = d } }

    /** Changes whenever the set of moving divisions or a division's province changes (the layer rebuilds its stacks). */
    var version = 0
        private set

    fun bump() { version++ }

    /** Called before a division starts the leg into a province; false holds it at the border (battle, or no access). Set by the war simulation. */
    var gate: ((Division, Int) -> Boolean)? = null
    /** Speed multiplier of a division (out of supply: slower), set by the war simulation. */
    var speedFactor: ((Division) -> Double)? = null
    /** Called after a division walked into a province (occupation). */
    var onArrive: ((Division, Int) -> Unit)? = null

    fun division(id: Int): Division? = byId[id]
    fun isMoving(id: Int): Boolean = orders.containsKey(id)

    /** Days needed for the leg from [from] to [to] at [speedKmh]. */
    fun legDays(from: Int, to: Int, speedKmh: Double): Double {
        val a = graph.centre(from); val b = graph.centre(to)
        val px = Math.hypot((a.x - b.x).toDouble(), (a.y - b.y).toDouble())
        return (px * KM_PER_PIXEL * graph.movementCost(to) / (speedKmh.coerceAtLeast(1.0) * 24.0 * MARCH_FRACTION)).coerceAtLeast(0.05)
    }

    /** The two provinces a moving division is between: the one it is listed in and the one the current leg leads to (or back to). */
    fun between(o: MoveOrder, d: Division): Pair<Int, Int> {
        val next = if (o.path[o.leg] == d.province) o.path[o.leg + 1] else o.path[o.leg]
        return d.province to next
    }

    fun speedOf(d: Division): Double = world.statsOf(d).speedKmh.takeIf { it > 0.0 } ?: 4.0

    /** Days left for [o] to reach its destination. */
    fun etaDays(o: MoveOrder): Double {
        var t = 0.0
        for (i in o.leg until o.path.size - 1) {
            val full = legDays(o.path[i], o.path[i + 1], o.speedKmh)
            t += if (i == o.leg) full * (1.0 - o.progress) else full
        }
        return t
    }

    /**
     * Plan and register moves of [divs] to [target]. Returns the number of divisions that got an order; [failed] receives
     * those without a route. [allow] says which provinces may be entered. All divisions move at the slowest one's speed.
     */
    fun issue(divs: List<Division>, target: Int, allow: (Int) -> Boolean, failed: MutableList<Division> = ArrayList()): Int {
        if (divs.isEmpty()) return 0
        val speed = divs.minOf { speedOf(it) }
        var n = 0
        for (d in divs) {
            val cur = orders[d.id]
            val midLeg = cur != null && cur.progress > 0.0005 && cur.leg < cur.path.size - 1
            val from = if (midLeg) cur!!.path[cur.leg + 1] else d.province
            val route = if (from == target) listOf(from) else graph.findLandPath(from, target, false) { p -> p == from || p == d.province || allow(p) }
            if (route == null) { failed.add(d); continue }
            if (midLeg) {
                // finish the leg that is under way, then follow the new route
                val prev = cur!!.path[cur.leg]
                val path = if (route.size == 1 && route[0] == from) intArrayOf(prev, from) else intArrayOf(prev) + route.toIntArray()
                orders[d.id] = MoveOrder(d.id, path, 0, cur.progress, speed, cur.startX, cur.startY)
                n++
            } else {
                if (route.size < 2) { if (cur != null) { orders.remove(d.id) }; continue }
                val p = world.position(d)
                orders[d.id] = MoveOrder(d.id, route.toIntArray(), 0, 0.0, speed, p.x, p.y)
                n++
            }
        }
        version++
        return n
    }

    /**
     * Cancel an order at any point of a leg. The world only knows whole provinces, so the division stops at the NEAREST
     * province: in the first half of a leg it turns round and walks back (the same distance), in the second half it
     * finishes the leg. Either way it never continues past the next province, and at progress 0 the order just vanishes.
     * SIMPLIFIED: the PC lets units halt between provinces (they stand in the province they are in).
     */
    fun cancel(id: Int): Boolean {
        val o = orders[id] ?: return false
        if (o.progress > 0.0005 && o.leg < o.path.size - 1) {
            val from = o.path[o.leg]; val to = o.path[o.leg + 1]
            if (o.progress < 0.5) {
                // walk back to where the leg started; the position stays continuous because the leg is run in reverse
                val back = legDays(to, from, o.speedKmh)
                val fwd = legDays(from, to, o.speedKmh)
                // same elapsed distance in days: progress back = 1 - progress, adjusted when the reverse leg has another terrain cost
                val daysDone = fwd * o.progress
                val p = (1.0 - daysDone / back).coerceIn(0.0, 0.999)
                val m = MoveOrder(id, intArrayOf(to, from), 0, p, o.speedKmh)
                orders[id] = m
            } else {
                orders[id] = MoveOrder(id, intArrayOf(from, to), 0, o.progress, o.speedKmh, o.startX, o.startY)
            }
        } else orders.remove(id)
        version++
        return true
    }

    /** Advance every order by [days] game days. Returns the divisions that reached their destination in this step. */
    fun advance(days: Double, arrived: MutableList<Division> = ArrayList()): MutableList<Division> {
        if (orders.isEmpty() || days <= 0.0) return arrived
        var changed = false
        // a snapshot: the war simulation may cancel orders (no access) while we walk
        for (o in orders.values.toList()) {
            if (orders[o.divisionId] !== o) continue
            val d = byId[o.divisionId]
            if (d == null || d.removed) { orders.remove(o.divisionId); changed = true; continue }
            var left = days
            var done = false
            while (left > 1e-9) {
                if (o.progress <= 1e-9 && gate?.invoke(d, o.path[o.leg + 1]) == false) {
                    // held at the border (battle or no access): the order stays, the leg does not start
                    break
                }
                val full = legDays(o.path[o.leg], o.path[o.leg + 1], o.speedKmh * (speedFactor?.invoke(d) ?: 1.0))
                val need = full * (1.0 - o.progress)
                if (left >= need) {
                    left -= need
                    world.move(d, o.path[o.leg + 1])
                    onArrive?.invoke(d, o.path[o.leg + 1])
                    o.leg++; o.progress = 0.0; o.startX = Float.NaN; o.startY = Float.NaN
                    changed = true
                    if (o.leg >= o.path.size - 1) { done = true; break }
                } else {
                    o.progress += left / full
                    left = 0.0
                }
            }
            if (done) { orders.remove(o.divisionId); arrived.add(d) }
        }
        if (changed) version++
        return arrived
    }

    /** Map position (top-down pixels) of the moving division of [o]. */
    fun position(o: MoveOrder): MapPoint {
        val a = if (o.leg == 0 && !o.startX.isNaN()) MapPoint(o.startX, o.startY) else graph.centre(o.path[o.leg])
        val last = o.leg == o.path.size - 2
        val b = if (last) {
            val dest = o.path[o.leg + 1]
            graph.stackPosition(dest, world.divisionsAt(dest).count { !orders.containsKey(it.id) })
        } else graph.centre(o.path[o.leg + 1])
        val t = o.progress.toFloat().coerceIn(0f, 1f)
        return MapPoint(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)
    }

    /** Restore saved orders on top of the current world state (positions must already be restored). */
    fun restore(saved: List<SavedOrder>) {
        orders.clear()
        for (s in saved) {
            val d = byId[s.divisionId] ?: continue
            if (s.path.size < 2 || s.leg !in 0 until s.path.size - 1) continue
            // d.province is the province being left; after a cancel in the first half of a leg the order walks back to it (it is path[leg + 1])
            if (d.province != s.path[s.leg] && !(s.progress > 0.0 && d.province == s.path[s.leg + 1])) continue
            orders[d.id] = MoveOrder(d.id, s.path, s.leg, s.progress.coerceIn(0.0, 1.0), s.speedKmh)
        }
        version++
    }

    fun toSaved(): List<SavedOrder> = orders.values.map { SavedOrder(it.divisionId, it.path, it.leg, it.progress, it.speedKmh) }

    companion object {
        /** The world map is about 5632 px for 40,000 km at the equator. */
        const val KM_PER_PIXEL = 7.1
        /** Share of a day a division actually marches (rest, roads, columns). A tuning constant, not a PC value. */
        const val MARCH_FRACTION = 0.6
    }
}

class SavedOrder(val divisionId: Int, val path: IntArray, val leg: Int, val progress: Double, val speedKmh: Double)

/** What a save needs about the divisions: provinces of the ones that left their start province, plus the orders. */
class MilitarySave(val moved: Map<Int, Int>, val orders: List<SavedOrder>, val war: WarSaveState? = null, val economy: io.cwmobile.economy.EconomySave? = null, val land: LandSave? = null, val navalAir: String? = null)
