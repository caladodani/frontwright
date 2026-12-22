package io.cwmobile.military

/** Cost counters of the country AI (logged by the app so the time-slicing can be checked). */
class AiStats {
    var thinks = 0; var nanos = 0L; var maxNanos = 0L
    var attacks = 0; var reinforces = 0; var rearMoves = 0; var pathFails = 0
    /** Why attacks did not happen: targets seen, targets with no division able to attack from beside them, targets the available divisions were too weak for, scans cut short by the time budget. */
    var targets = 0; var noPool = 0; var tooWeak = 0; var cutShort = 0; var replans = 0
    fun copy() = AiStats().also { it.thinks = thinks; it.nanos = nanos; it.maxNanos = maxNanos; it.attacks = attacks; it.reinforces = reinforces; it.rearMoves = rearMoves; it.pathFails = pathFails; it.targets = targets; it.noPool = noPool; it.tooWeak = tooWeak; it.cutShort = cutShort; it.replans = replans }
    /** Counters since [o] (the max is kept as is). */
    fun since(o: AiStats) = AiStats().also { it.thinks = thinks - o.thinks; it.nanos = nanos - o.nanos; it.maxNanos = maxNanos; it.attacks = attacks - o.attacks; it.reinforces = reinforces - o.reinforces; it.rearMoves = rearMoves - o.rearMoves; it.pathFails = pathFails - o.pathFails; it.targets = targets - o.targets; it.noPool = noPool - o.noPool; it.tooWeak = tooWeak - o.tooWeak; it.cutShort = cutShort - o.cutShort; it.replans = replans - o.replans }
    fun reset() { thinks = 0; nanos = 0; maxNanos = 0; attacks = 0; reinforces = 0; rearMoves = 0; pathFails = 0; targets = 0; noPool = 0; tooWeak = 0; cutShort = 0; replans = 0 }
    override fun toString() = "ai: $thinks thinks, ${if (thinks > 0) String.format("%.2f", nanos / 1e6 / thinks) else "0"} ms avg, ${String.format("%.2f", maxNanos / 1e6)} ms max, " +
        "attack orders $attacks (targets $targets, no attacker beside $noPool, too weak $tooWeak), reinforce $reinforces, rear $rearMoves, no path $pathFails, cut short $cutShort, army replans $replans"
}

/**
 * Simple country AI for countries at war (never the player). Everything here is an engine heuristic, NOT the PC AI and not a game rule:
 *  - Time slicing: [slice] thinks about at most a few countries per call; the war simulation calls it a few times per game day.
 *  - Fronts: a province controlled by the country that touches a province controlled by an enemy. Each front wants a garrison of 1..3
 *    divisions depending on the enemy strength standing next to it ([rating]).
 *  - Offence: an enemy province next to our fronts is attacked when the divisions we can spare there (healthy: organisation >= 0.5,
 *    strength >= 0.35, not the last defender of a threatened front) rate at least [attackRatio] times the defenders; empty enemy provinces
 *    are simply walked into by one division.
 *  - Defence: idle divisions from the rear (and surplus on quiet fronts) walk to the front with the largest unmet garrison need, nearest first,
 *    through our own territory; leftover rear divisions drift towards the thinnest front.
 *  - Budget: at most [MAX_ORDERS_PER_THINK] orders per country per think.
 *  - Peace: [lossLevel] and [acceptsWhitePeace] decide white peace (see there). AI countries never declare war.
 */
class CountryAi(private val sim: WarSim) {
    var enabled = true
    val stats = AiStats()
    private var cursor = 0
    private val urgent = ArrayDeque<String>()
    /** Countries whose border scan ran out of its time budget; they go first at the next slice. */
    private val deferred = LinkedHashSet<String>()
    /** Routes that failed: (from province, target) -> the think number until which the AI does not try again (a failed search floods the whole reachable territory, which is slow). */
    private val noRoute = HashMap<Long, Int>()
    private var thinkNo = 0
    private var paths = 0
    private var deadline = 0L
    /** Time one think may take before it stops (tests lower it to force the sliced border scan). */
    var budgetNanos = ORDER_BUDGET_NANOS
    private fun over() = SimClock.nanoTime() > deadline

    /** Make [tag] think at the next slice (e.g. it was just attacked). */
    fun hasUrgent() = urgent.isNotEmpty() || deferred.isNotEmpty()
    fun queue(tag: String) { if (tag != sim.player() && tag !in urgent) urgent.addLast(tag) }

    fun aiCountriesAtWar(): List<String> =
        sim.wars.wars.flatMap { it.attackers + it.defenders }.distinct().filter { it != sim.player() && it !in sim.wars.capitulated }.sorted()

    /** Think about up to [maxCountries] AI countries (urgent ones first, then round robin). */
    fun slice(maxCountries: Int) {
        if (!enabled) return
        var left = maxCountries
        if (deferred.isNotEmpty()) { for (d in deferred) if (d !in urgent) urgent.addLast(d); deferred.clear() }
        val t0 = SimClock.nanoTime()
        // engine limit: a slice stops after SLICE_BUDGET_NANOS (the countries not reached wait for the next slice)
        while (left > 0 && urgent.isNotEmpty()) { val t = urgent.removeFirst(); if (sim.wars.isAtWar(t)) { timed(t); left--; if (SimClock.nanoTime() - t0 > SLICE_BUDGET_NANOS) return } }
        if (left <= 0) return
        val tags = aiCountriesAtWar()
        if (tags.isEmpty()) return
        repeat(minOf(left, tags.size)) { if (SimClock.nanoTime() - t0 > SLICE_BUDGET_NANOS) return@repeat; timed(tags[cursor % tags.size]); cursor++ }
    }

    private fun timed(tag: String) {
        val t0 = System.nanoTime()
        try { think(tag) } catch (e: RuntimeException) { sim.logger?.invoke("ai: $tag failed: $e") }
        val dt = System.nanoTime() - t0
        stats.thinks++; stats.nanos += dt; if (dt > stats.maxNanos) stats.maxNanos = dt
    }

    /** Strength of a division as the AI sees it (health, organisation and what it can do); a heuristic number, not a PC value. */
    fun rating(d: Division): Double {
        val s = d.statsCache ?: sim.world.statsOf(d)  // a heuristic: the cached numbers are fresh enough, and a reinforced division drops them every hour
        return d.strength * (0.4 + 0.6 * d.organisation) * (s.softAttack + 0.5 * s.hardAttack + s.defense + 1.0)
    }

    private data class FrontKey(val stamp: Int, val enemies: Set<String>)
    private val frontCache = HashMap<String, Pair<FrontKey, Map<Int, List<Int>>>>()
    private fun scanBorder(p: Int, enemies: Set<String>, out: MutableMap<Int, List<Int>>) {
        var ts: ArrayList<Int>? = null
        for (n in sim.world.graph.landNeighbours(p)) { val c = sim.territory.controller(n); if (c != null && c in enemies) (ts ?: ArrayList<Int>().also { ts = it }).add(n) }
        ts?.let { out[p] = it }
    }

    /** A border scan in progress: the owned provinces and how far the scan got. */
    private class BorderScan(val key: FrontKey, val provs: List<Int>) { var next = 0; val out = HashMap<Int, List<Int>>() }
    private val scans = HashMap<String, BorderScan>()

    private class Front(val province: Int) { val targets = LinkedHashSet<Int>(); var threat = 0.0 }

    fun attackRatio(tag: String): Double =
        // the side that declared the war is the more eager one
        if (sim.wars.wars.any { it.sideOf(tag) == 0 }) 1.1 else 1.6

    /** Issue a move for one batch with a per-think budget of route searches and a memory of failed routes (a SIMPLIFICATION for speed). Returns the number of orders. */
    private fun go(divs: List<Division>, target: Int, allow: (Int) -> Boolean): Int {
        if (divs.isEmpty()) return 0
        val keys = divs.map { (it.province.toLong() shl 32) or target.toLong() }
        if (keys.all { (noRoute[it] ?: -1) > thinkNo }) { stats.pathFails++; return 0 }
        if (paths >= MAX_PATHS_PER_THINK || over()) return 0
        paths += divs.size
        val failed = ArrayList<Division>()
        val n = sim.orders.issue(divs, target, allow, failed)
        for (d in failed) noRoute[(d.province.toLong() shl 32) or target.toLong()] = thinkNo + NO_ROUTE_THINKS
        if (noRoute.size > 20000) noRoute.entries.removeAll { it.value <= thinkNo }
        return n
    }

    fun think(tag: String) {
        thinkNo++; paths = 0; deadline = SimClock.nanoTime() + budgetNanos
        val w = sim.world; val g = w.graph; val terr = sim.territory; val om = sim.orders
        val enemies = sim.wars.enemiesOf(tag)
        if (enemies.isEmpty()) return
        // divisions held back for a naval invasion (gathering in a port or preparing there) are not part of any front plan
        val mine = w.divisionsOf(tag).filter { !sim.isReserved(it) }
        if (mine.isEmpty()) return
        manageArmies(tag, mine, enemies)
        val enemyAt = HashMap<Int, MutableList<Division>>()
        for (d in w.divisions) if (!d.removed && d.owner in enemies) enemyAt.getOrPut(d.province) { ArrayList() }.add(d)
        fun enemyRating(p: Int): Double = enemyAt[p]?.sumOf { rating(it) } ?: 0.0

        // the owned-land scan only changes when control or ownership changes, so it is cached per country (border province -> enemy neighbours).
        // A rebuild is done in slices inside the think's time budget (a first scan used to cost 100 to 250 ms in one go on the render thread).
        val key = FrontKey(sim.stampOf(tag), enemies)
        val border = frontCache[tag]?.takeIf { it.first == key }?.second ?: run {
            val sc = scans[tag]?.takeIf { it.key == key } ?: BorderScan(key, ArrayList(terr.ownedProvinces(tag))).also { scans[tag] = it }
            while (sc.next < sc.provs.size && !over()) { val p = sc.provs[sc.next++]; if (terr.controller(p) == tag) scanBorder(p, enemies, sc.out) }
            if (sc.next < sc.provs.size) { stats.cutShort++; deferred.add(tag); return }  // carry on at the next slice
            scans.remove(tag)
            frontCache[tag] = key to sc.out
            sc.out
        }
        val extra = HashMap<Int, List<Int>>()
        for (d in mine) if (d.province !in border && terr.controller(d.province) == tag) scanBorder(d.province, enemies, extra)
        val fronts = HashMap<Int, Front>()
        for (m in listOf(border, extra)) for ((p, ts) in m) {
            if (m === border && terr.controller(p) != tag) continue  // stamp changes on every control change, this is only a guard
            val f = Front(p)
            for (n in ts) { f.targets.add(n); f.threat += enemyRating(n) }
            fronts[p] = f
        }
        for (f in fronts.values) f.threat += enemyRating(f.province)  // enemies already inside

        val avg = mine.map { rating(it) }.average().coerceAtLeast(0.05)
        fun need(f: Front) = Math.ceil(f.threat / avg).toInt().coerceIn(1, 3)

        // who is where
        val gar = HashMap<Int, Int>()
        val incoming = HashMap<Int, Int>()
        for (d in mine) {
            val o = om.orders[d.id]
            if (o == null) gar.merge(d.province, 1, Int::plus) else incoming.merge(o.destination, 1, Int::plus)
        }
        val book = sim.armies.book
        // divisions in an army belong to its battle plan ([ArmyController]); only the reserve (no army) is moved by the heuristics below
        val idle = mine.filter { sim.battleOf(it) == null && !om.isMoving(it.id) && book.armyOf(it.id) == null }.toMutableList()
        // a division of a defending army may still walk into an empty enemy-held province beside it (a counter-attack the plan does not make)
        val opportunists = mine.filter { sim.battleOf(it) == null && !om.isMoving(it.id) && book.armyOf(it.id)?.let { a -> a.mode != ArmyMode.ATTACK } == true }
        val used = HashSet<Int>()
        var orders = 0
        val allowOwn = { p: Int -> terr.controller(p) == tag }
        fun spare(d: Division): Boolean {
            val f = fronts[d.province] ?: return true
            return (gar[d.province] ?: 0) > need(f)
        }

        // ---- offence
        data class Cand(val target: Int, val score: Double, val rating: Double)
        val targets = LinkedHashSet<Int>().also { s -> fronts.values.forEach { s.addAll(it.targets) } }
        val cands = targets.filter { g.canEnter(it) }.map { t ->
            val er = enemyRating(t)
            Cand(t, (if (er <= 0.0) 1000.0 else 0.0) + terr.victoryPoints(t) * 2.0 - er / avg, er)
        }.sortedByDescending { it.score }
        var attacks = 0
        val ratio = attackRatio(tag)
        for (c in cands) {
            if (attacks >= MAX_ATTACKS_PER_THINK || orders >= MAX_ORDERS_PER_THINK || over()) break
            val nb = g.landNeighbours(c.target).toSet()
            val pool = (if (c.rating <= 0.0) idle + opportunists else idle).filter { it.id !in used && it.province in nb && it.organisation >= 0.5 && it.strength >= 0.35 &&
                (if (c.rating <= 0.0) (gar[it.province] ?: 0) > 1 || (fronts[it.province]?.threat ?: 0.0) <= 0.0 else spare(it)) }
            stats.targets++
            if (pool.isEmpty()) { stats.noPool++; continue }
            val chosen = if (c.rating <= 0.0) listOf(pool.maxByOrNull { rating(it) }!!) else {
                // take divisions until they outweigh the defenders by the ratio
                val sorted = pool.sortedByDescending { rating(it) }
                val take = ArrayList<Division>(); var sum = 0.0
                for (d in sorted) { take.add(d); sum += rating(d); if (sum >= ratio * c.rating) break }
                if (sum < ratio * c.rating) { stats.tooWeak++; continue }
                take
            }
            val n = go(chosen, c.target) { p -> p == c.target || allowOwn(p) }
            if (n > 0) { for (d in chosen) { used.add(d.id); gar.merge(d.province, -1, Int::plus) }; attacks++; orders += n; stats.attacks += n }
        }

        // ---- defence: fill the fronts that are short, most threatened first
        fun dist(a: Int, b: Int): Double { val p = g.centre(a); val q = g.centre(b); return Math.hypot((p.x - q.x).toDouble(), (p.y - q.y).toDouble()) }
        val order = fronts.values.sortedWith(compareByDescending<Front> { it.threat }.thenByDescending { terr.victoryPoints(it.province) })
        for (f in order) {
            if (orders >= MAX_ORDERS_PER_THINK || over()) break
            var deficit = need(f) - (gar[f.province] ?: 0) - (incoming[f.province] ?: 0)
            while (deficit > 0 && orders < MAX_ORDERS_PER_THINK && !over()) {
                val d = idle.filter { it.id !in used && it.province != f.province && it.organisation >= 0.3 && spare(it) }.minByOrNull { dist(it.province, f.province) } ?: break
                used.add(d.id)
                val n = go(listOf(d), f.province, allowOwn)
                if (n > 0) { orders++; stats.reinforces++; incoming.merge(f.province, 1, Int::plus); gar.merge(d.province, -1, Int::plus) } else stats.pathFails++
                deficit--
            }
        }

        // ---- rear divisions drift to the thinnest front
        if (order.isNotEmpty()) for (d in idle) {
            if (orders >= MAX_ORDERS_PER_THINK || paths >= MAX_PATHS_PER_THINK || over()) break
            if (d.id in used || fronts.containsKey(d.province) || d.organisation < 0.3) continue
            val f = order.minByOrNull { dist(d.province, it.province) + 250.0 * ((gar[it.province] ?: 0) + (incoming[it.province] ?: 0)) } ?: break
            used.add(d.id)
            val n = go(listOf(d), f.province, allowOwn)
            if (n > 0) { orders++; stats.rearMoves++; incoming.merge(f.province, 1, Int::plus) } else stats.pathFails++
        }
    }


    // ------------------------------------------------------------------ armies and battle plans

    private val orgThink = HashMap<String, Int>()
    private val orgLast = HashMap<String, Int>()
    /** The plan the AI of each country is running, for the log: tag -> "ratio r, attack n, defend m, reserve k". */
    val plans = HashMap<String, String>()

    private fun aiArmy(tag: String, name: String): Army? = sim.armies.book.of(tag).firstOrNull { it.name == name }

    /**
     * The AI forms armies per country and lets [ArmyController] run them (a SIMPLIFIED planner, not the PC AI):
     *  - the strength ratio is the rating of the country's divisions against the rating of every enemy division (not only those near the front);
     *  - the "AI Offensive" army gets a share of the healthy divisions standing nearest the objective ([attackShare]; 0 when the ratio is
     *    unfavourable, so then everything defends) and attacks towards the objective ([pickObjective]: the enemy-held province with the best
     *    victory points for its distance); the aggressor of a war attacks at a lower ratio than the defender;
     *  - the "AI Defence" army holds the rest of the front, with the most divisions; about [RESERVE_SHARE] of the divisions stay in no army as a
     *    reserve that [think] moves to thin fronts and uses against weak or empty provinces next to them (breakthroughs);
     *  - the split is redone every [REORG_THINKS] thinks of that country, or when divisions are not in an army.
     */
    fun manageArmies(tag: String, mine: List<Division>, enemies: Set<String>) {
        if (mine.size < MIN_ARMY_DIVISIONS) return
        val book = sim.armies.book
        val n = (orgThink[tag] ?: 0) + 1; orgThink[tag] = n
        val off = aiArmy(tag, OFFENSIVE); val def = aiArmy(tag, DEFENCE)
        val covered = (off?.divisions?.size ?: 0) + (def?.divisions?.size ?: 0)
        val due = def == null || n - (orgLast[tag] ?: -999) >= REORG_THINKS || covered < mine.size * 0.7
        if (!due) return
        val w = sim.world
        // the enemy that counts is the one around the place the offensive would go: a division counts 1 / (1 + distance to that place / THEATRE_SCALE), so the
        // far-away armies of an enemy's allies hardly weigh (engine heuristic; before, every enemy division counted in full wherever it stood)
        val provisional = pickObjective(tag, enemies, mine)
        val theatre = if (provisional > 0) w.graph.centre(provisional) else null
        var enemyR = 0.0
        for (d in w.divisions) if (!d.removed && d.owner in enemies) {
            val wgt = if (theatre == null) 1.0 else { val c = w.graph.centre(d.province); 1.0 / (1.0 + Math.hypot((c.x - theatre.x).toDouble(), (c.y - theatre.y).toDouble()) / THEATRE_SCALE) }
            enemyR += rating(d) * wgt
        }
        val healthy = mine.filter { it.organisation >= 0.3 && it.strength >= 0.3 }
        var ownR = 0.0
        for (d in mine) ownR += rating(d)
        val ratio = ownR / enemyR.coerceAtLeast(0.05)
        val share = attackShare(ratio, sim.wars.wars.any { it.sideOf(tag) == 0 })
        val objective = if (share > 0.0) pickObjective(tag, enemies, mine) else -1
        val centre = if (objective > 0) w.graph.centre(objective) else null
        fun dist(d: Division): Double { val c = w.graph.centre(d.province); return if (centre == null) 0.0 else Math.hypot((c.x - centre.x).toDouble(), (c.y - centre.y).toDouble()) }
        val pool = healthy.sortedBy { dist(it) }
        val nAttack = if (objective > 0) Math.round(pool.size * share).toInt() else 0
        val attackers = pool.take(nAttack)
        val rest = pool.drop(nAttack)
        val nReserve = if (mine.size >= 8) Math.max(1, Math.round(mine.size * RESERVE_SHARE).toInt()) else 0
        val reserve = rest.takeLast(nReserve)   // the ones farthest from the objective
        val defenders = rest.dropLast(nReserve)
        val wasAttack = off?.divisions?.isNotEmpty() == true
        orgLast[tag] = n
        for (d in reserve) book.detach(d.id)
        fun form(name: String, ds: List<Division>, mode: ArmyMode, obj: Int) {
            var a = aiArmy(tag, name)
            if (ds.isEmpty()) { if (a != null) book.disband(a.id); return }
            val ids = ds.map { it.id }
            if (a == null) a = book.create(tag, ids) ?: return
            else { val keep = ids.toHashSet(); for (id in a.divisions.toList()) if (id !in keep) book.detach(id); book.add(a, ids) }
            a.name = name; a.enemy = null
            if (a.mode != mode || a.objective != obj) { a.mode = mode; a.objective = obj; a.settled = false; a.lastStamp = -1; book.bump() }
        }
        form(DEFENCE, defenders, ArmyMode.DEFEND, -1)
        form(OFFENSIVE, attackers, ArmyMode.ATTACK, objective)
        plans[tag] = String.format("ratio %.2f, attack %d, defend %d, reserve %d, objective %d", ratio, attackers.size, defenders.size, reserve.size, objective)
        if (wasAttack != (attackers.isNotEmpty())) sim.logger?.invoke("ai $tag plan: ${plans[tag]}")
        stats.replans++
    }

    /** Share of the divisions that attack at a given strength ratio (own rating over all enemy rating); an engine heuristic. */
    fun attackShare(ratio: Double, aggressor: Boolean): Double = when {
        ratio >= 1.5 -> 0.65
        ratio >= (if (aggressor) 1.0 else 1.25) -> if (aggressor) 0.55 else 0.4
        ratio >= 0.8 && aggressor -> 0.3
        else -> 0.0
    }

    /** The enemy-held province worth taking most for [tag]: victory points over distance from the army's centre of mass (capitals count triple); -1 when none. */
    fun pickObjective(tag: String, enemies: Set<String>, mine: List<Division>): Int {
        val terr = sim.territory; val g = sim.world.graph
        var sx = 0f; var sy = 0f
        for (d in mine) { val c = g.centre(d.province); sx += c.x; sy += c.y }
        sx /= mine.size; sy /= mine.size
        var best = -1; var bestScore = 0.0
        for (e in enemies) {
            val cap = terr.capitalProvince(e)
            for (p in terr.ownedProvinces(e)) {
                val c = terr.controller(p)
                if (c == null || c !in enemies) continue
                val vp = terr.victoryPoints(p)
                if (vp <= 0 || !g.isLand(p)) continue
                val pc = g.centre(p)
                val dist = Math.hypot((pc.x - sx).toDouble(), (pc.y - sy).toDouble())
                val score = (if (cap == p) 3.0 else 1.0) * vp / (1.0 + dist / 300.0)
                if (score > bestScore) { bestScore = score; best = p }
            }
        }
        return best
    }

    // ------------------------------------------------------------------ peace

    /**
     * How badly [tag] is doing, 0 (untouched) to 1 (lost everything): half the share of its victory points held by others, a quarter the
     * share of its provinces held by others, a quarter the strength its divisions lost. An engine heuristic, not the PC war score.
     */
    fun lossLevel(tag: String): Double {
        val terr = sim.territory
        var total = 0; var held = 0; var provs = 0; var heldProvs = 0
        for (p in terr.ownedProvinces(tag)) {
            provs++
            val own = terr.controller(p) == tag
            if (own) heldProvs++
            val vp = terr.victoryPoints(p)
            if (vp > 0) { total += vp; if (own) held += vp }
        }
        val vpLost = if (total == 0) 0.0 else 1.0 - held.toDouble() / total
        val provLost = if (provs == 0) 0.0 else 1.0 - heldProvs.toDouble() / provs
        var start = 0.0; var cur = 0.0
        for (d in sim.world.divisions) if (d.owner == tag) { start += d.fullStrength; if (!d.removed) cur += d.strength }
        val armyLost = if (start <= 0.0) 0.0 else (1.0 - cur / start).coerceIn(0.0, 1.0)
        return 0.5 * vpLost + 0.25 * provLost + 0.25 * armyLost
    }

    /**
     * Would AI country [ai] accept a white peace with [other]? It does when it is losing badly ([lossLevel] >= [ACCEPT_LOSS]), or when the
     * war is a stalemate: it has lasted `BASE_CONDITIONAL_PEACE_MONTHS` (3, from the user's defines) and [ai] is not doing better than
     * [other]. Returns the answer and the reason shown to the player.
     */
    fun acceptsWhitePeace(ai: String, other: String, warDays: Long, stalemateDays: Int): Pair<Boolean, String> {
        if (sim.peaceOffers.containsKey(ai) && other == sim.player()) return true to "accepted its own offer"
        val mine = lossLevel(ai); val theirs = lossLevel(other)
        if (mine >= ACCEPT_LOSS) return true to "is losing badly"
        if (warDays >= stalemateDays && mine >= theirs - 0.05) return true to "the war is a stalemate"
        return false to if (mine < theirs - 0.05) "is winning and refuses" else "is not ready for peace yet"
    }

    companion object {
        /** Time one AI slice may spend before it leaves the other countries to the next slice (ns, an engine limit). */
        const val SLICE_BUDGET_NANOS = 5_000_000L
        /** Distance (map pixels) at which an enemy division counts half in the strength ratio of an offensive. */
        const val THEATRE_SCALE = 450.0
        const val DEFENCE = "AI Defence"
        const val OFFENSIVE = "AI Offensive"
        const val REORG_THINKS = 8
        const val MIN_ARMY_DIVISIONS = 4
        const val RESERVE_SHARE = 0.1
        const val MAX_ORDERS_PER_THINK = 12
        const val MAX_ATTACKS_PER_THINK = 4
        /** Route searches (divisions routed) per think and how many thinks a failed route is remembered. */
        const val MAX_PATHS_PER_THINK = 10
        const val NO_ROUTE_THINKS = 60
        /** Time after which a think stops giving orders (keeps the render thread's hitch small; the next think carries on). */
        const val ORDER_BUDGET_NANOS = 6_000_000L
        /** Loss level at which an AI country accepts (and offers) white peace. */
        const val ACCEPT_LOSS = 0.25
        const val OFFER_COOLDOWN_DAYS = 30
        const val OFFER_VALID_DAYS = 20
    }
}
