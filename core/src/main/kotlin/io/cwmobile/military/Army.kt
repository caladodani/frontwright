package io.cwmobile.military

/** What an army does: nothing, hold its sector of the front, or attack along it. */
enum class ArmyMode(val label: String) { IDLE("Idle"), DEFEND("Defend"), ATTACK("Offensive") }

/**
 * A group of divisions of one country with a battle plan (SIMPLIFIED version of the game's army groups and battle plans, see [Fronts] and
 * [ArmyController]): the plan is a mode, the enemy it faces (null = every country at war with the owner) and an optional objective
 * province for an offensive.
 */
class Army(val id: Int, var name: String, val owner: String) {
    val divisions = LinkedHashSet<Int>()
    var mode = ArmyMode.IDLE
    var enemy: String? = null
    /** Province an offensive pushes towards (-1: attack wherever the front allows). */
    var objective = -1
    /** Planning bonus 0..: grows while the army is on the offensive (see [LandSystems.planningDaily]); an attack bonus for its divisions. Saved. */
    var planning = 0.0
    /** Id of the commander (a character of `common/characters`) in charge of the army, or null. */
    var leader: String? = null
    // ---- runtime (not saved) ----
    /** Front provinces this army holds, in the order they were claimed. */
    var sector: IntArray = IntArray(0)
    /** Front province -> the enemy provinces it faces (for drawing). */
    var facing: Map<Int, IntArray> = emptyMap()
    /** Provinces the divisions are assigned to (division id -> province). */
    var assignment: Map<Int, Int> = emptyMap()
    var status = ""
    /** True while the army still has work (orders to give, divisions walking to their posts): it is looked at every few hours. */
    var settled = false
    var lastStamp = -1
    var lastHour = -1000L
    /** Divisions that took part in the last attack wave (UI). */
    var attacking = 0
}

/**
 * An army group: armies of one country under a field marshal (`field_marshal` characters of `common/characters`). SIMPLIFIED: the group has no
 * theatre or front of its own, it only carries the field marshal, whose skill bonuses reach its armies at `FIELD_MARSHAL_ARMY_BONUS_RATIO`
 * and whose traits count for them (see [LandSystems.bonusOf]).
 */
class ArmyGroup(val id: Int, var name: String, val owner: String) {
    val armies = LinkedHashSet<Int>()
    /** Id of the field marshal in charge, or null. */
    var leader: String? = null
}

class GroupSave(val id: Int, val name: String, val owner: String, val armies: IntArray, val leader: String?)

class ArmySave(val id: Int, val name: String, val owner: String, val divisions: IntArray, val mode: String, val enemy: String?, val objective: Int, val leader: String? = null, val planning: Double = 0.0)

/** The front of one country against a set of enemies: its provinces that touch an enemy-controlled province, and the enemy provinces they touch. */
class FrontLine(val front: IntArray, val targets: Map<Int, IntArray>) {
    companion object { val EMPTY = FrontLine(IntArray(0), emptyMap()) }
}

/** Pure front computations (no world state), so they can be unit tested on a small graph. */
object Fronts {
    /**
     * Front of the country that controls [controlled] against [enemies]: a province is on the front when one of its land neighbours is controlled
     * by an enemy and may be entered. [targets] lists those neighbours. SIMPLIFIED: the game builds the line from the borders of the province
     * graph the same way, but also handles several fronts per army group, sea fronts and lines drawn by the player.
     */
    fun compute(controlled: Collection<Int>, controller: (Int) -> String?, neighbours: (Int) -> List<Int>, enemies: Set<String>, canEnter: (Int) -> Boolean = { true }): FrontLine {
        val front = ArrayList<Int>()
        val targets = HashMap<Int, IntArray>()
        for (p in controlled) {
            var ts: ArrayList<Int>? = null
            for (n in neighbours(p)) {
                val c = controller(n) ?: continue
                if (c in enemies && canEnter(n)) (ts ?: ArrayList<Int>().also { ts = it }).add(n)
            }
            if (ts != null) { front.add(p); targets[p] = ts!!.toIntArray() }
        }
        front.sort()
        return FrontLine(front.toIntArray(), targets)
    }

    /**
     * The part of [fl] an army holds: [size] provinces that are not [claimed] by another army, grown from the one nearest to [anchor] by always
     * adding the linked province (a land neighbour, or one that faces the same enemy province) nearest to the anchor. When the connected part is
     * used up the nearest remaining province starts the next piece. Returns provinces in claim order.
     */
    fun sector(fl: FrontLine, claimed: Set<Int>, size: Int, anchor: Pair<Float, Float>, centre: (Int) -> Pair<Float, Float>, neighbours: (Int) -> List<Int>): List<Int> {
        val cands = fl.front.filter { it !in claimed }
        if (cands.isEmpty() || size <= 0) return emptyList()
        val candSet = cands.toHashSet()
        val byTarget = HashMap<Int, ArrayList<Int>>()
        for (p in cands) for (t in fl.targets[p] ?: IntArray(0)) byTarget.getOrPut(t) { ArrayList() }.add(p)
        fun links(p: Int): List<Int> {
            val out = ArrayList<Int>()
            for (n in neighbours(p)) if (n in candSet) out.add(n)
            for (t in fl.targets[p] ?: IntArray(0)) for (q in byTarget[t] ?: emptyList<Int>()) if (q != p) out.add(q)
            return out
        }
        val dist = HashMap<Int, Double>(cands.size * 2)
        for (p in cands) { val c = centre(p); dist[p] = Math.hypot((c.first - anchor.first).toDouble(), (c.second - anchor.second).toDouble()) }
        val byDist = cands.sortedBy { dist[it]!! }
        var nextFree = 0
        val chosen = LinkedHashSet<Int>()
        class QE(val p: Int, val d: Double)
        val frontier = java.util.PriorityQueue<QE>(compareBy<QE> { it.d })
        val want = Math.min(size, cands.size)
        while (chosen.size < want) {
            var next = -1
            while (frontier.isNotEmpty()) { val e = frontier.poll(); if (e.p !in chosen) { next = e.p; break } }
            if (next < 0) { while (byDist[nextFree] in chosen) nextFree++; next = byDist[nextFree] }
            if (!chosen.add(next)) continue
            for (q in links(next)) if (q !in chosen) frontier.add(QE(q, dist[q]!!))
        }
        return chosen.toList()
    }

    /**
     * Give every division a post in [sector]. Each province gets `n / m` divisions and the first `n % m` provinces by [threat] one more.
     * A division already standing in a province with room keeps it; the others walk to the nearest province with room.
     */
    fun assign(divs: List<Triple<Int, Int, Pair<Float, Float>>>, sector: List<Int>, threat: (Int) -> Double, centre: (Int) -> Pair<Float, Float>): Map<Int, Int> {
        val out = LinkedHashMap<Int, Int>()
        if (sector.isEmpty() || divs.isEmpty()) return out
        val n = divs.size; val m = sector.size
        val quota = HashMap<Int, Int>()
        val byThreat = sector.sortedByDescending { threat(it) }
        for ((i, p) in byThreat.withIndex()) quota[p] = n / m + (if (i < n % m) 1 else 0)
        val filled = HashMap<Int, Int>()
        val rest = ArrayList<Triple<Int, Int, Pair<Float, Float>>>()
        for (d in divs) {
            val p = d.second
            if ((quota[p] ?: 0) > (filled[p] ?: 0)) { out[d.first] = p; filled.merge(p, 1, Int::plus) } else rest.add(d)
        }
        for (d in rest) {
            var best = -1; var bd = Double.MAX_VALUE
            for (p in sector) {
                if ((quota[p] ?: 0) <= (filled[p] ?: 0)) continue
                val c = centre(p)
                val dd = Math.hypot((c.first - d.third.first).toDouble(), (c.second - d.third.second).toDouble())
                if (dd < bd) { bd = dd; best = p }
            }
            if (best >= 0) { out[d.first] = best; filled.merge(best, 1, Int::plus) }
        }
        return out
    }
}

/** The armies of every country, the saves, and the plan executor. Lives in [WarSim.armies]. */
class ArmyBook {
    val armies = LinkedHashMap<Int, Army>()
    private val byDivision = HashMap<Int, Int>()
    private var nextId = 1
    /** Changes whenever armies, their members or their plans change (the UI rebuilds its list). */
    var version = 0
        private set
    fun bump() { version++ }

    /** Army groups by id, and the group of each army. */
    val groups = LinkedHashMap<Int, ArmyGroup>()
    private val groupOfArmy = HashMap<Int, Int>()
    private var nextGroupId = 1

    fun groupOf(armyId: Int): ArmyGroup? = groupOfArmy[armyId]?.let { groups[it] }
    fun groupsOf(owner: String): List<ArmyGroup> = groups.values.filter { it.owner == owner }

    /** New army group of [owner] with [armyIds] (armies leave the group they were in). Null when the list is empty. */
    fun createGroup(owner: String, armyIds: Collection<Int>): ArmyGroup? {
        val ids = armyIds.filter { armies[it]?.owner == owner }
        if (ids.isEmpty()) return null
        val n = (groupsOf(owner).mapNotNull { it.name.removePrefix("Army Group ").toIntOrNull() }.maxOrNull() ?: 0) + 1
        val g = ArmyGroup(nextGroupId++, "Army Group $n", owner)
        groups[g.id] = g
        for (id in ids) addToGroup(g, id)
        version++
        return g
    }

    fun addToGroup(g: ArmyGroup, armyId: Int) {
        val a = armies[armyId] ?: return
        if (a.owner != g.owner) return
        removeFromGroup(armyId)
        g.armies.add(armyId); groupOfArmy[armyId] = g.id
        version++
    }

    fun removeFromGroup(armyId: Int) {
        val g = groupOfArmy.remove(armyId)?.let { groups[it] } ?: return
        g.armies.remove(armyId)
        if (g.armies.isEmpty()) groups.remove(g.id)
        version++
    }

    fun disbandGroup(id: Int) {
        val g = groups.remove(id) ?: return
        for (a in g.armies) groupOfArmy.remove(a)
        version++
    }

    /** Divisions of all armies of [g]. */
    fun divisionsOf(g: ArmyGroup): List<Int> = g.armies.flatMap { armies[it]?.divisions ?: emptySet<Int>() }

    fun armyOf(divisionId: Int): Army? = byDivision[divisionId]?.let { armies[it] }
    fun of(owner: String): List<Army> = armies.values.filter { it.owner == owner }

    /** New army of [owner] with [ids]; the divisions leave the armies they were in (an emptied army is dissolved). */
    fun create(owner: String, ids: Collection<Int>): Army? {
        if (ids.isEmpty()) return null
        for (id in ids) detach(id)
        val n = (of(owner).mapNotNull { it.name.removePrefix("Army ").toIntOrNull() }.maxOrNull() ?: 0) + 1
        val a = Army(nextId++, "Army $n", owner)
        armies[a.id] = a
        for (id in ids) { a.divisions.add(id); byDivision[id] = a.id }
        version++
        return a
    }

    fun add(a: Army, ids: Collection<Int>) { for (id in ids) { detach(id); a.divisions.add(id); byDivision[id] = a.id }; a.settled = false; version++ }

    /** Take a division out of its army. */
    fun detach(divisionId: Int) {
        val a = byDivision.remove(divisionId)?.let { armies[it] } ?: return
        a.divisions.remove(divisionId)
        if (a.divisions.isEmpty()) { armies.remove(a.id); removeFromGroup(a.id) } else a.settled = false
        version++
    }

    fun disband(id: Int) {
        val a = armies.remove(id) ?: return
        for (d in a.divisions) byDivision.remove(d)
        removeFromGroup(id)
        version++
    }

    fun clear() { armies.clear(); byDivision.clear(); nextId = 1; groups.clear(); groupOfArmy.clear(); nextGroupId = 1; version++ }

    fun toSave(): List<ArmySave> = armies.values.map { ArmySave(it.id, it.name, it.owner, it.divisions.toIntArray(), it.mode.name, it.enemy, it.objective, it.leader, it.planning) }

    fun groupsToSave(): List<GroupSave> = groups.values.map { GroupSave(it.id, it.name, it.owner, it.armies.toIntArray(), it.leader) }

    fun restoreGroups(list: List<GroupSave>) {
        groups.clear(); groupOfArmy.clear()
        for (s in list) {
            val g = ArmyGroup(s.id, s.name, s.owner)
            for (a in s.armies) if (armies[a]?.owner == s.owner) { g.armies.add(a); groupOfArmy[a] = g.id }
            if (g.armies.isEmpty()) continue
            g.leader = s.leader
            groups[g.id] = g
            nextGroupId = maxOf(nextGroupId, s.id + 1)
        }
        version++
    }

    fun restore(list: List<ArmySave>, valid: (Int) -> Boolean) {
        clear()
        for (s in list) {
            val a = Army(s.id, s.name, s.owner)
            for (d in s.divisions) if (valid(d)) { a.divisions.add(d); byDivision[d] = a.id }
            if (a.divisions.isEmpty()) continue
            a.mode = ArmyMode.values().firstOrNull { it.name == s.mode } ?: ArmyMode.IDLE
            a.enemy = s.enemy; a.objective = s.objective; a.leader = s.leader; a.planning = s.planning
            armies[a.id] = a
            nextId = maxOf(nextId, s.id + 1)
        }
        version++
    }
}

/**
 * Executes the plans of the armies (battle plans, SIMPLIFIED, not the PC planner). Every few game hours, and at once when control of a
 * province changed or the plan was edited, each army:
 *  1. computes the front of its owner against its enemy ([Fronts.compute], cached until control changes),
 *  2. claims a sector of it ([Fronts.sector]: as many provinces as it has divisions, or for an offensive with an objective half of them, nearest to
 *     the army or to the objective; armies of one owner do not share provinces),
 *  3. gives every division a post in the sector ([Fronts.assign]) and sends those that are elsewhere,
 *  4. in ATTACK mode, picks for every enemy province the sector faces the healthy, supplied divisions standing beside it and attacks when their
 *     rating reaches [ATTACK_RATIO] times the defenders' (an empty province is simply walked into). With an objective only provinces that bring
 *     the front closer to it are attacked; when the objective is ours the army goes back to DEFEND.
 * The enemy AI keeps its own heuristics ([CountryAi]) over the same definition of a front line.
 * Not modelled: reserves, plan priorities and aggression levels, fall-back lines, several fronts per army, army group hierarchy, leaders.
 */
class ArmyController(private val sim: WarSim) {
    val book = ArmyBook()
    private val world = sim.world
    private val graph = world.graph
    private val terr = sim.territory
    private var hour = 0L
    /** A finished front with the stamp of the country and the game hour it was computed at. */
    private class FrontCache(val stamp: Int, val hour: Long, val line: FrontLine)
    /** A front scan under way: it goes through the controlled provinces a slice at a time so no single hour pays for a big country. */
    private class FrontScan(val stamp: Int, val provs: IntArray) { var next = 0; val front = ArrayList<Int>(); val targets = HashMap<Int, IntArray>() }
    private val fronts = HashMap<String, FrontCache>()
    private val scans = HashMap<String, FrontScan>()
    private var syncMode = false
    /** (division, post) -> hour when no route was found; not retried for [NO_ROUTE_HOURS]. */
    private val noRoute = HashMap<Long, Long>()
    /** How often a settled / unsettled army is looked at (game hours). */
    private val everyHours = 12; private val busyHours = 3
    /** Messages for the player (plan done, front quiet). */
    var onMessage: ((String) -> Unit)? = null

    fun enemiesOf(a: Army): Set<String> {
        val all = sim.wars.enemiesOf(a.owner)
        val e = a.enemy
        return if (e == null) all else if (e in all) setOf(e) else emptySet()
    }

    private fun controlled(me: String): IntArray {
        val owned = terr.ownedProvinces(me); val occ = terr.occupiedBy(me)
        val out = IntArray(owned.size + occ.size)
        var n = 0
        for (p in owned) if (terr.controller(p) == me && graph.isLand(p)) out[n++] = p
        for (p in occ) if (graph.isLand(p)) out[n++] = p  // occupied land is never owned, so nothing is listed twice
        return out.copyOf(n)
    }

    /**
     * The front of [me] against [enemies]. A cached front is reused while the country stamp is unchanged and, for FRONT_MIN_HOURS game hours, even
     * after it changed (the army reacts to a captured province a few hours later, which is the speed of a real staff). A rescan runs in slices
     * of SCAN_SLICE_NANOS inside the hourly budget and the old front stays in use meanwhile; null only while the very first scan is not done.
     * With [sync] (the player pressed a button) the scan finishes at once.
     */
    fun frontOf(me: String, enemies: Set<String>): FrontLine = frontSlice(me, enemies, true)!!

    fun frontSlice(me: String, enemies: Set<String>, sync: Boolean = false): FrontLine? {
        if (enemies.isEmpty()) return FrontLine.EMPTY
        val k = me + "|" + enemies.sorted().joinToString(",")
        val st = sim.stampOf(me)
        val c = fronts[k]
        if (c != null && (c.stamp == st || (!sync && hour - c.hour < FRONT_MIN_HOURS))) return c.line
        var sc = scans[k]
        if (sc == null || (sync && sc.stamp != st)) { sc = FrontScan(st, controlled(me)); scans[k] = sc }
        val limit = if (deadline != 0L) Math.min(deadline, SimClock.nanoTime() + SCAN_SLICE_NANOS) else SimClock.nanoTime() + SCAN_SLICE_NANOS
        while (sc.next < sc.provs.size) {
            if (!sync && (sc.next and 15) == 0 && SimClock.nanoTime() > limit) break
            val p = sc.provs[sc.next++]
            var ts: ArrayList<Int>? = null
            for (n in graph.landNeighbours(p)) {
                val cc = terr.controller(n) ?: continue
                if (cc in enemies && graph.canEnter(n)) (ts ?: ArrayList<Int>().also { ts = it }).add(n)
            }
            if (ts != null) { sc.front.add(p); sc.targets[p] = ts!!.toIntArray() }
        }
        if (sc.next < sc.provs.size) return c?.line
        scans.remove(k)
        sc.front.sort()
        val line = FrontLine(sc.front.toIntArray(), sc.targets)
        if (fronts.size > 60) fronts.clear()
        fronts[k] = FrontCache(sc.stamp, hour, line)
        return line
    }

    private fun centreOf(p: Int): Pair<Float, Float> { val c = graph.centre(p); return c.x to c.y }

    /**
     * Connected pieces of the land [owner] controls, so a division is only sent where a route through own land can exist (a failed route search explores
     * the whole piece and used to be the most frequent search). Rebuilt when the stamp of the country moves.
     */
    private class OwnLand(val stamp: Int, val hour: Long, val label: IntArray)
    private val ownLand = HashMap<String, OwnLand>()
    private fun ownLandOf(owner: String): IntArray {
        val st = sim.stampOf(owner)
        ownLand[owner]?.let { if (it.stamp == st || hour - it.hour < FRONT_MIN_HOURS) return it.label }
        val label = IntArray(graph.size)
        var next = 0
        val stack = ArrayList<Int>()
        // seeds: the land the country controls (a country is small next to the map, so this is far cheaper than walking every province)
        for (p in controlled(owner)) {
            if (label[p] != 0 || !graph.canEnter(p)) continue
            next++
            stack.clear(); stack.add(p); label[p] = next
            while (stack.isNotEmpty()) {
                val c = stack.removeAt(stack.size - 1)
                for (n in graph.landNeighbours(c)) if (label[n] == 0 && graph.canEnter(n) && terr.controller(n) == owner) { label[n] = next; stack.add(n) }
            }
        }
        ownLand[owner] = OwnLand(st, hour, label)
        return label
    }

    /** True when a route over land controlled by [owner] can lead from [from] (own land, or a province next to it) to [to] (own land). */
    private fun reachable(label: IntArray, from: Int, to: Int): Boolean {
        val lt = label.getOrElse(to) { 0 }
        if (lt == 0) return false
        val lf = label.getOrElse(from) { 0 }
        if (lf != 0) return lf == lt
        for (n in graph.landNeighbours(from)) if (label.getOrElse(n) { 0 } == lt) return true
        return false
    }

    /** Wall-clock limit (System.nanoTime) after which [step] stops giving orders and leaves the rest for the next look (engine limit, keeps frames short); 0 = none. */
    /** Profile (ns): front, sector, posts and orders, attacks. */
    val prof = LongArray(4)
    /** Steps taken, their total time and the longest one (ns), for the performance log. */
    var stepCount = 0L; var stepNanos = 0L; var stepWorst = 0L
    private var deadline = 0L
    private fun late() = deadline != 0L && SimClock.nanoTime() > deadline

    /** Call every game hour. */
    fun hourly() {
        hour++
        deadline = SimClock.nanoTime() + HOURLY_BUDGET_NANOS
        if (book.armies.isEmpty()) return
        val claimedBy = HashMap<String, HashSet<Int>>()
        var budget = MAX_ORDERS_PER_HOUR
        // offensives pick their sector first (nearest their objective); the defence armies hold what is left
        var steps = 0
        // the armies that waited longest first inside each group
        for (a in book.armies.values.sortedWith(compareBy<Army>({ if (it.mode == ArmyMode.ATTACK) 0 else 1 }, { it.lastHour }))) {
            if (a.mode == ArmyMode.IDLE) continue
            // a changed front is looked at after MIN_REPLAN_HOURS at the earliest (an army edited by the player has lastStamp -1 and goes at once)
            val age = hour - a.lastHour
            val due = (a.lastStamp != sim.stampOf(a.owner) && age >= MIN_REPLAN_HOURS) || a.lastStamp == -1 || age >= (if (a.settled) everyHours else busyHours)
            val claimed = claimedBy.getOrPut(a.owner) { HashSet() }
            if (!due || steps >= MAX_STEPS_PER_HOUR || late()) { claimed.addAll(a.sector.toList()); continue }
            val ts = System.nanoTime()
            budget -= step(a, claimed, budget)
            steps++
            val dts = System.nanoTime() - ts; stepCount++; stepNanos += dts; if (dts > stepWorst) stepWorst = dts
            if (budget <= 0) break
        }
        deadline = 0L
    }

    /** Re-plan one army now (the player pressed a button). Other armies' sectors are respected. */
    fun replan(a: Army) {
        val claimed = HashSet<Int>()
        for (o in book.armies.values) if (o !== a && o.owner == a.owner && o.mode != ArmyMode.IDLE) claimed.addAll(o.sector.toList())
        deadline = SimClock.nanoTime() + REPLAN_BUDGET_NANOS
        syncMode = true
        try { step(a, claimed, 60) } finally { syncMode = false; deadline = 0L }
    }

    fun setMode(a: Army, mode: ArmyMode, objective: Int = -1) {
        a.mode = mode; a.objective = if (mode == ArmyMode.ATTACK) objective else -1
        a.settled = false; a.lastStamp = -1
        if (mode == ArmyMode.IDLE) { a.sector = IntArray(0); a.facing = emptyMap(); a.assignment = emptyMap(); a.status = "" }
        book.bump()
        if (mode != ArmyMode.IDLE) replan(a)
    }

    private fun rating(d: Division) = sim.ai.rating(d)

    /** One planning step of [a]; returns the number of orders given. [claimed] holds the sector provinces of armies already planned. */
    fun step(a: Army, claimed: MutableSet<Int>, budget: Int): Int {
        val tStart = System.nanoTime(); val p0 = prof.copyOf()
        a.lastHour = hour; a.lastStamp = sim.stampOf(a.owner)
        val om = sim.orders
        val live = a.divisions.mapNotNull { om.division(it) }.filter { !it.removed && it.owner == a.owner }
        if (live.size != a.divisions.size) { for (id in a.divisions.toList()) if (om.division(id)?.let { it.removed || it.owner != a.owner } != false) book.detach(id) }
        if (live.isEmpty() || book.armies[a.id] == null) return 0
        val enemies = enemiesOf(a)
        val t0 = System.nanoTime()
        val fl = frontSlice(a.owner, enemies, syncMode)
        prof[0] += System.nanoTime() - t0
        if (fl == null) { a.lastStamp = -1; a.status = "planning the front"; return 0 }
        if (fl.front.isEmpty()) {
            a.sector = IntArray(0); a.facing = emptyMap(); a.assignment = emptyMap(); a.settled = true
            a.status = if (sim.wars.enemiesOf(a.owner).isEmpty()) "no war" else "front quiet"
            if (a.mode == ArmyMode.ATTACK && a.objective > 0) { a.mode = ArmyMode.DEFEND; a.objective = -1; book.bump(); onMessage?.invoke("${a.name}: offensive over, no enemy on the front") }
            return 0
        }
        // objective reached
        if (a.mode == ArmyMode.ATTACK && a.objective > 0 && terr.controller(a.objective) == a.owner) {
            a.mode = ArmyMode.DEFEND; a.objective = -1; book.bump()
            onMessage?.invoke("${a.name}: objective taken, holding the front")
        }
        val withObjective = a.mode == ArmyMode.ATTACK && a.objective > 0
        val anchor: Pair<Float, Float> = if (withObjective) centreOf(a.objective) else {
            var sx = 0f; var sy = 0f
            for (d in live) { val c = graph.centre(d.province); sx += c.x; sy += c.y }
            sx / live.size to sy / live.size
        }
        val size = if (withObjective) (live.size / 2).coerceIn(3, live.size.coerceAtLeast(3)) else live.size
        val t1 = System.nanoTime()
        val sector = Fronts.sector(fl, claimed, size, anchor, ::centreOf) { graph.landNeighbours(it) }
        prof[1] += System.nanoTime() - t1
        claimed.addAll(sector)
        a.sector = sector.toIntArray()
        a.facing = sector.associateWith { fl.targets[it] ?: IntArray(0) }
        if (sector.isEmpty()) { a.status = "front taken by other armies"; a.assignment = emptyMap(); a.settled = true; return 0 }
        fun enemyRating(p: Int) = world.divisionsAt(p).filter { !it.removed && it.owner in enemies }.sumOf { rating(it) }
        val threat = HashMap<Int, Double>()
        for (p in sector) threat[p] = (fl.targets[p] ?: IntArray(0)).sumOf { enemyRating(it) } + enemyRating(p)
        val posts = Fronts.assign(live.map { Triple(it.id, it.province, centreOf(it.province)) }, sector, { threat[it] ?: 0.0 }, ::centreOf)
        a.assignment = posts
        var orders = 0
        val allowOwn = { p: Int -> terr.controller(p) == a.owner }
        val t2 = System.nanoTime()
        // send divisions to their posts
        var pending = 0
        val sectorArr = sector.toIntArray()
        val sx = FloatArray(sectorArr.size); val sy = FloatArray(sectorArr.size)
        for (i in sectorArr.indices) { val c = graph.centre(sectorArr[i]); sx[i] = c.x; sy[i] = c.y }
        for (d in live) {
            val post = posts[d.id] ?: continue
            if (d.province == post) { if (om.isMoving(d.id) && om.orders[d.id]!!.destination == post) continue; continue }
            val o = om.orders[d.id]
            if (o != null && o.destination == post) { pending++; continue }
            if (o != null && terr.controller(o.destination) != a.owner) { pending++; continue }  // an attack order is under way, leave it
            if (sim.battleOf(d) != null) { pending++; continue }
            if (orders >= budget || late()) { pending++; continue }
            if (d.organisation < MIN_ORG_TO_MOVE) { pending++; continue }
            // a post the division cannot walk to (cut off by foreign land, e.g. East Prussia) is remembered; the nearest reachable post of the sector is tried instead
            var n = 0; var tries = 0
            val dcp = graph.centre(d.province); val dcx = dcp.x; val dcy = dcp.y
            val label = ownLandOf(a.owner)
            val lf = label.getOrElse(d.province) { 0 }
            var cand = post
            val tried = ArrayList<Int>(4)
            while (true) {
                val key = (d.id.toLong() shl 32) or cand.toLong()
                val bad = noRoute[key]
                var ok = bad == null || hour - bad >= NO_ROUTE_HOURS
                if (ok && cand == d.province) break
                if (ok && !reachable(label, d.province, cand)) { noRoute[key] = hour; ok = false }
                if (ok) {
                    if (tries >= 3 || late()) break
                    tries++
                    n = om.issue(listOf(d), cand, allowOwn)
                    if (n > 0) break
                    noRoute[key] = hour
                }
                tried.add(cand)
                if (tried.size >= 4) break
                // the nearest other province of the sector the division can reach over own land (a scan over flat arrays: this was the hottest part of a step)
                var best = -1; var bd = Float.MAX_VALUE
                for (i in sectorArr.indices) {
                    val q = sectorArr[i]
                    if (q in tried) continue
                    if (lf != 0 && label.getOrElse(q) { 0 } != lf) continue
                    val dx = sx[i] - dcx; val dy = sy[i] - dcy
                    val dd = dx * dx + dy * dy
                    if (dd < bd) { bd = dd; best = q }
                }
                if (best < 0) break
                cand = best
            }
            if (noRoute.size > 20000) noRoute.clear()
            if (n > 0) { orders++; pending++ }
        }
        prof[2] += System.nanoTime() - t2
        val t3 = System.nanoTime()
        // attacks
        var attackers = 0
        if (a.mode == ArmyMode.ATTACK) {
            val used = HashSet<Int>()
            val sectorSet = sector.toHashSet()
            val tset = LinkedHashSet<Int>()
            for (p in sector) for (t in fl.targets[p] ?: IntArray(0)) tset.add(t)
            data class Cand(val t: Int, val score: Double, val er: Double)
            val cands = tset.map { t ->
                val er = enemyRating(t)
                val prog = if (withObjective) { val oc = centreOf(a.objective); val tc = centreOf(t); -Math.hypot((tc.first - oc.first).toDouble(), (tc.second - oc.second).toDouble()) } else 0.0
                Cand(t, prog + terr.victoryPoints(t) * 40.0 - (if (er <= 0.0) -500.0 else er * 5.0), er)
            }.sortedByDescending { it.score }
            var waves = 0
            val besideDist = HashMap<Int, Double>()
            if (withObjective) { val oc = centreOf(a.objective); for (p in sector) { val pc = centreOf(p); val dp = Math.hypot((pc.first - oc.first).toDouble(), (pc.second - oc.second).toDouble()); for (t in fl.targets[p] ?: IntArray(0)) { val o = besideDist[t]; if (o == null || dp < o) besideDist[t] = dp } } }
            for (c in cands) {
                if (waves >= MAX_ATTACKS_PER_STEP || orders >= budget || late()) break
                if (withObjective) {
                    // only provinces that bring us closer to the objective than the front province beside them
                    val oc = centreOf(a.objective); val tc = centreOf(c.t)
                    val dt = Math.hypot((tc.first - oc.first).toDouble(), (tc.second - oc.second).toDouble())
                    val db = besideDist[c.t] ?: Double.MAX_VALUE
                    if (dt > db * 1.02) continue
                }
                val nb = graph.landNeighbours(c.t).toHashSet()
                val pool = live.filter { it.id !in used && it.province in nb && it.province in sectorSet && sim.battleOf(it) == null && !om.isMoving(it.id) && healthy(it) }
                if (pool.isEmpty()) continue
                val chosen = if (c.er <= 0.0) listOf(pool.maxByOrNull { rating(it) }!!) else {
                    val take = ArrayList<Division>(); var sum = 0.0
                    for (d in pool.sortedByDescending { rating(it) }) { take.add(d); sum += rating(d); if (sum >= ATTACK_RATIO * c.er) break }
                    if (sum < ATTACK_RATIO * c.er) continue
                    take
                }
                val n = om.issue(chosen, c.t, { p -> p == c.t || allowOwn(p) })
                if (n > 0) { for (d in chosen) used.add(d.id); orders += n; attackers += chosen.size; waves++ }
            }
        }
        prof[3] += System.nanoTime() - t3
        a.attacking = attackers
        a.settled = pending == 0 && attackers == 0 && !late()
        val supplied = live.count { it.supplyLack <= 0.0 }
        val tTotal = System.nanoTime() - tStart
        if (tTotal > SLOW_STEP_NANOS) sim.logger?.invoke("armies: slow step ${a.name} of ${a.owner} (${live.size} divisions, sector ${sector.size}): ${tTotal / 1_000_000} ms = front ${(prof[0] - p0[0]) / 1_000_000} sector ${(prof[1] - p0[1]) / 1_000_000} posts ${(prof[2] - p0[2]) / 1_000_000} attacks ${(prof[3] - p0[3]) / 1_000_000}")
        a.status = "${sector.size} front provinces, ${live.size} divisions" + (if (pending > 0) ", $pending on the march" else "") + (if (attackers > 0) ", $attackers attacking" else "") + (if (supplied < live.size) ", ${live.size - supplied} out of supply" else "")
        return orders
    }

    private fun healthy(d: Division) = d.organisation >= 0.5 && d.strength >= 0.35 && d.supplyLack <= 0.0 && d.supplyPenalty < 0.5

    companion object {
        const val SLOW_STEP_NANOS = 15_000_000L
        /** Engine limits (not game values): a front is reused for this many game hours after control changed, a changed front is re-planned after at least this many, and an hourly look plans at most this many armies. */
        const val FRONT_MIN_HOURS = 6
        const val MIN_REPLAN_HOURS = 3
        const val MAX_STEPS_PER_HOUR = 4
        /** Time of one front scan slice (ns). */
        const val SCAN_SLICE_NANOS = 3_000_000L
        const val MAX_ORDERS_PER_HOUR = 16
        const val MAX_ATTACKS_PER_STEP = 8
        /** Attackers must rate at least this much against the defenders of a province (an engine number; 1.0 = even odds by the AI's rating). */
        const val ATTACK_RATIO = 1.0
        const val MIN_ORG_TO_MOVE = 0.2
        const val NO_ROUTE_HOURS = 72
        /** Engine limits: time an hourly look at all armies may spend (ns), and a replan the player asked for. */
        const val HOURLY_BUDGET_NANOS = 12_000_000L
        const val REPLAN_BUDGET_NANOS = 60_000_000L
    }
}
