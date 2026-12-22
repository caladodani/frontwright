package io.cwmobile.military

import io.cwmobile.data.DataRoot

/**
 * The war simulation: wars, battles, occupation, retreats, organisation recovery and capitulation, on top of the
 * [MilitaryWorld] and [OrderManager]. Time comes from [advance] (game days, fractional); battles are resolved hourly by [LandCombat].
 *
 * Behaviour and SIMPLIFICATIONS (none of this is the PC rule unless the comment says it uses a game value):
 *  - Declaring war needs nothing (no war goal, justification, tension, guarantees). Wars are two sides of countries; factions and
 *    alliances are not loaded, so nobody joins.
 *  - A division may enter provinces controlled by its own country or by a country it is at war with. It enters an enemy province
 *    only when no enemy division stands there; otherwise it stops at the border (still standing in its own province) and fights.
 *  - One battle per contested province, attackers from any neighbouring province join it. Enemy divisions never leave a province
 *    to attack (no AI yet: they hold), but they do defend and retreat.
 *  - A division that reaches 0 organisation leaves the battle. A defender falls back to a neighbouring friendly province (see
 *    [WarRules.chooseRetreat]) or is destroyed when surrounded; an attacker stays in the province it came from and loses its order.
 *  - Taking an empty or just-cleared enemy province changes its controller to the division's country when the division arrives, and
 *    costs `ORG_LOSS_FACTOR_ON_CONQUER` of its organisation. Ownership of the state does not change until a capitulation.
 *  - Replenishment (daily): an idle division (not walking, not fighting) in a province its country controls regains strength in chunks of
 *    `REINFORCEMENT_MANPOWER_CHUNK` (from the defines) of its template every [REPLENISH_DAYS_PER_CHUNK] days (this engine's cadence), up to the
 *    strength it started with, paid from a manpower pool = [MANPOWER_POOL_SHARE] of the manpower of the states the country owns (no growth, no
 *    equipment production or stockpile, no supply, no new divisions). Organisation recovers while a division stands still out of combat.
 *  - AI ([CountryAi]): countries at war that are not the player garrison fronts, attack weak enemy provinces and reinforce, a few countries per
 *    game hour slice. AI countries never declare war. White peace: the player proposes, the AI answers by [CountryAi.acceptsWhitePeace]; an AI
 *    that is losing badly offers it to the player. After a white peace occupied land returns to its owner and divisions standing in land they
 *    may no longer enter are moved to the nearest province their country controls. No peace conference, war goals or terms.
 *  - Capitulation, checked once a day: see [WarRules.capitulates]. The loser's divisions disappear; every state it owns is annexed: by the enemy
 *    controlling at least half of its provinces, else by the victor (the enemy holding most of the loser's provinces). The loser leaves all wars.
 */
class WarSim(
    val world: MilitaryWorld,
    val orders: OrderManager,
    val territory: Territory,
    val wars: WarBook,
    val combat: LandCombat,
    val player: () -> String,
    private val terrainName: (Int) -> String?,
    private val provinceName: (Int) -> String,
    private val countryName: (String) -> String,
) {
    val battles = LinkedHashMap<Int, Battle>()
    private var nextBattleId = 1
    private var hourCarry = 0.0
    private var hoursSinceDay = 0
    private val battleOf = HashMap<Int, Battle>()  // division id -> battle
    private val graph = world.graph
    val ai = CountryAi(this)
    /** Armies, fronts and battle plans (see [ArmyController]). */
    val armies = ArmyController(this)
    /** Supply of the countries at war; null in tests that do not model it. */
    var supply: SupplySystem? = null
        set(v) { field = v; combat.supplyDefs = v?.defs; combat.lackOf = { d -> d.supplyLack }; v?.consumption = { d -> world.land?.supplyFactor(d) ?: 0.0 } }

    /** Land fort level of a province (bunkers: the start data plus construction); set by the app from the economy. */
    var fortLevelOf: (Int) -> Int = { 0 }

    init {
        orders.speedFactor = { d -> val s = supply; if (s == null || d.supplyPenalty <= 0.0) 1.0 else SupplyRules.speedFactor(s.defs, d.supplyPenalty) }
        // combat depth hooks that need the world: rivers, dig-in, victory points, forts and equipment losses
        combat.riverOf = { a, b -> graph.riverBetween(a, b) }
        combat.digOf = { d -> d.digIn }
        combat.vpOf = { territory.victoryPoints(it) }
        combat.fortOf = { fortLevelOf(it) }
        combat.onLoss = { d, lost -> world.land?.combatLoss(d, lost) }
    }

    /** Diplomacy layer: world tension, truces, calls to arms and peace conferences hook in here (null in tests that do not model them). */
    var listener: WarListener? = null
        set(v) { field = v; wars.onEnded = if (v == null) null else { w -> v.warEnded(w) } }

    /** War score "winner>victim" collected for the peace conference (provinces taken for the first time, damage dealt). */
    val contrib = HashMap<String, Double>()
    private val creditedProvinces = HashSet<String>()
    private val lossScratch = HashMap<Int, Double>()
    fun contribution(winner: String, victim: String): Double = contrib["$winner>$victim"] ?: 0.0
    /** A war between [a] and [b] is over: what they scored against each other must not count in a later war between them. (The credited provinces are not saved, so a loaded game may credit a recapture again.) */
    private fun clearContribution(a: String, b: String) {
        for (k in listOf("$a>$b", "$b>$a")) { contrib.remove(k); creditedProvinces.removeAll { it.startsWith("$k>") } }
    }
    private fun credit(winner: String, victim: String, points: Double) { if (points > 0.0 && winner != victim) contrib.merge("$winner>$victim", points, Double::plus) }

    /** Open white peace offers from AI countries to the player: AI tag -> day the offer lapses. */
    val peaceOffers = LinkedHashMap<String, Long>()
    private val peaceCooldown = HashMap<String, Long>()
    /** Manpower spent on replenishment per country. */
    private val manpowerUsed = HashMap<String, Double>()

    /** Bumped whenever something the map or panels show changed (divisions' bars, battles, control). */
    var version = 0
        private set

    /** News for the player (battles and captures that involve the player's country, capitulations). */
    var onEvent: ((String) -> Unit)? = null
    /** A province changed controller / state owner (the map refreshes its colours). */
    var onControlChanged: ((Int) -> Unit)? = null
    /** Counts every change of control or ownership; the AI re-scans the front line only when it moved. */
    var controlStamp = 0; private set
    /** Per-country change counters: a country stamp moves only when control of land that touches it changed, so the caches of one country survive wars elsewhere. */
    private val tagStamps = HashMap<String, Int>()
    /** Bumped by the changes that affect every country (a war starts or ends, a load, a reset). */
    private var epoch = 0
    /** Change counter of everything that matters for [tag] front and supply (its own control, its borders, the wars). */
    fun stampOf(tag: String): Int = epoch * 100003 + (tagStamps[tag] ?: 0)
    private fun bumpStamp(tag: String?) { if (tag != null) tagStamps[tag] = (tagStamps[tag] ?: 0) + 1 }
    private fun bumpAll() { epoch++; controlStamp++ }
    /** [prev] is the country that held (or owned) [p] before, when known. */
    private fun controlChanged(p: Int, prev: String? = null) {
        controlStamp++
        bumpStamp(prev); bumpStamp(territory.owner(p)); bumpStamp(territory.controller(p))
        for (n in graph.landNeighbours(p)) bumpStamp(territory.controller(n))
        onControlChanged?.invoke(p)
    }
    /** A script changed who controls the provinces of [state]: armies, supply and fronts look at it again. */
    fun onControlRefresh(state: Int) { for (p in territory.provincesOfState(state)) controlChanged(p); bumpAll(); version++ }

    /** Game date in whole days since some epoch, for war start days (set by the owner). */
    var dayProvider: () -> Long = { 0L }

    /** Every war event, whoever it involves (the app logs it). */
    var logger: ((String) -> Unit)? = null

    private fun news(involved: Collection<String>, msg: String) {
        logger?.invoke(msg)
        val me = player()
        if (me in involved) onEvent?.invoke(msg)
    }

    // ---------------------------------------------------------------- rules for orders

    /** True when a division of [tag] may enter [province] (its own control, or an enemy's). */
    /** True for a province in a demilitarised zone (peace conference): nobody may enter it. Set by the owner of the script world. */
    var zoneCheck: ((Int) -> Boolean)? = null

    fun canEnter(tag: String, province: Int): Boolean {
        if (!graph.canEnter(province)) return false
        if (zoneCheck?.invoke(province) == true) return false
        val c = territory.controller(province) ?: return territory.owner(province) == null
        return c == tag || wars.atWar(tag, c) || accessCheck?.invoke(tag, c) == true
    }

    /** (receiver, grantor): true when the receiver may move through land the grantor controls (military access, same faction, overlord). Set by the owner of the script world. */
    var accessCheck: ((String, String) -> Boolean)? = null

    fun enemyDivisionsAt(tag: String, province: Int): List<Division> =
        world.divisionsAt(province).filter { !it.removed && wars.atWar(tag, it.owner) }

    fun battleAt(province: Int): Battle? = battles[province]
    fun terrainOf(province: Int): String? = terrainName(province)
    fun battleOf(d: Division): Battle? = battleOf[d.id]

    /**
     * Called by the order manager before [d] starts the leg into [to]. Returns false to hold the division at the border:
     * it joins (or starts) a battle there when enemy divisions stand in [to].
     */
    fun gate(d: Division, to: Int): Boolean {
        val enemies = enemyDivisionsAt(d.owner, to)
        if (enemies.isNotEmpty()) {
            val fresh = !battles.containsKey(to)
            val b = battles.getOrPut(to) { newBattle(to, enemies) }
            for (e in enemies) if (!b.defenders.contains(e)) { b.defenders.add(e); battleOf[e.id] = b }
            if (!b.attackers.contains(d)) {
                b.attackers.add(d); b.origin[d.id] = d.province; battleOf[d.id] = b
                if (fresh) news(listOf(d.owner, enemies[0].owner), "Battle for ${provinceName(to)} begins")
                version++
            }
            return false
        }
        // friendly reinforcement of a battle in progress, or an ordinary step
        val c = territory.controller(to)
        if (c != null && c != d.owner && !wars.atWar(d.owner, c) && accessCheck?.invoke(d.owner, c) != true) {
            orders.cancel(d.id)
            news(listOf(d.owner), "${d.name}: cannot enter ${provinceName(to)} (${countryName(c)})")
            return false
        }
        return true
    }

    private fun newBattle(province: Int, defenders: List<Division>): Battle {
        val b = Battle(nextBattleId++, province, province.toLong() * 100003L + nextBattleId * 7919L)
        b.defenders.addAll(defenders)
        for (e in defenders) battleOf[e.id] = b
        return b
    }

    /** Called when [d] has walked into [province]. */
    fun onArrive(d: Division, province: Int) {
        val c = territory.controller(province)
        if (c != null && c != d.owner && wars.atWar(d.owner, c)) {
            territory.setController(province, d.owner)
            lostControl.add(c)
            if (creditedProvinces.add("${d.owner}>$c>$province")) credit(d.owner, c, listener?.provinceScore(province) ?: 0.0)
            d.organisation = Math.max(MIN_ORG_AFTER_CONQUEST, d.organisation - combat.defs.conquerOrgLoss)
            controlChanged(province, c)
            news(listOf(d.owner, c), "${provinceName(province)} taken by ${countryName(d.owner)}")
            version++
        }
        battles[province]?.let { b -> if (b.defenders.any { it.owner == d.owner } || wars.sameSide(d.owner, b.defenders.firstOrNull()?.owner ?: "")) { b.defenders.add(d); battleOf[d.id] = b } }
    }

    /**
     * Countries that follow [defender] into a war it is attacked in (its faction, its overlord, subjects). Set by the owner of the
     * script world. SIMPLIFIED: they join at once and always, only on the defending side; there is no call-to-arms, no invitations to
     * the attacker's allies and no refusal by independent AI countries.
     */
    var defensiveHelpers: ((String) -> Collection<String>)? = null
    /** Divisions the navy and air layer holds back for a naval invasion: the country AI leaves them alone. */
    var reserved: ((Division) -> Boolean)? = null
    fun isReserved(d: Division): Boolean = reserved?.invoke(d) == true

    fun declareWar(attacker: String, defender: String): Boolean {
        val w = wars.declare(attacker, defender, dayProvider()) ?: return false
        val joined = ArrayList<String>()
        for (h in defensiveHelpers?.invoke(defender) ?: emptyList()) {
            if (h == attacker || h in w.attackers || h in w.defenders || h in wars.capitulated || wars.atWar(h, defender)) continue
            // a helper that is allied with the attacker (same side of another war against the defender) stays out
            if (wars.sameSide(h, attacker)) continue
            w.defenders.add(h); joined.add(h)
        }
        if (joined.isNotEmpty()) {
            val names = joined.joinToString(", ") { countryName(it) }
            news(joined + attacker + defender, "$names joined ${countryName(defender)} in the defensive war against ${countryName(attacker)}")
            joined.forEach { ai.queue(it) }
        }
        news(listOf(attacker, defender), "${countryName(attacker)} declared war on ${countryName(defender)}")
        bumpAll()  // armies and the supply map look at the new war
        ai.queue(defender); ai.queue(attacker)
        version++
        listener?.warStarted(w)
        return true
    }

    /** [tag] enters [war] on the attacking or defending side (call to arms accepted). False when it cannot (already in it, capitulated, at war with its new side). */
    fun joinWar(tag: String, war: War, attackers: Boolean): Boolean {
        if (war !in wars.wars || war.involves(tag) || tag in wars.capitulated) return false
        val side = if (attackers) war.attackers else war.defenders
        val other = if (attackers) war.defenders else war.attackers
        if (side.any { wars.atWar(tag, it) } ) return false
        side.add(tag)
        // the new member is at war with the other side; its subjects follow the same rule as in declareWar
        for (h in defensiveHelpers?.invoke(tag) ?: emptyList()) {
            if (h in side || h in other || h in wars.capitulated || wars.atWar(h, tag)) continue
            if (other.any { wars.sameSide(h, it) }) continue
            if (attackers) war.attackers.add(h) else war.defenders.add(h)
        }
        news(listOf(tag) + other, "${countryName(tag)} joined the war " + (if (attackers) "of ${countryName(war.attacker)}" else "on the side of ${countryName(war.defender)}"))
        bumpAll()
        ai.queue(tag)
        version++
        listener?.joined(war, tag, attackers)
        return true
    }

    // ---------------------------------------------------------------- time

    /**
     * Time one [advance] call may spend (ns, an engine limit that keeps frames short): the hours that do not fit stay as a backlog (at most
     * MAX_BACKLOG_HOURS) and are done in the next frames, so a heavy world runs the war slower than the calendar instead of freezing the frame.
     * 0 turns the limit off (tests). At least one hour is always done.
     */
    var frameBudgetNanos = 0L
    /** Game hours of war simulation owed to the calendar (see [frameBudgetNanos]). */
    val backlogHours: Double get() = hourCarry

    /**
     * Advance by [days] game days: hourly steps, with a cap so a long frame cannot stall. Returns the days the simulation really covered: less than
     * [days] when the frame budget ran out (the movement of divisions follows it so they do not outrun the fighting).
     */
    fun advance(days: Double): Double {
        if (days <= 0.0) return 0.0
        val before = hourCarry
        hourCarry += days * 24.0
        var steps = 0
        val t0 = SimClock.nanoTime()
        while (hourCarry >= 1.0 && steps < MAX_HOURS_PER_CALL) {
            hourCarry -= 1.0
            tickHour()
            steps++
            if (frameBudgetNanos > 0L && SimClock.nanoTime() - t0 > frameBudgetNanos) break
        }
        if (steps >= MAX_HOURS_PER_CALL) hourCarry = 0.0
        if (hourCarry > MAX_BACKLOG_HOURS) hourCarry = MAX_BACKLOG_HOURS
        return Math.max(0.0, days - (hourCarry - before) / 24.0)
    }

    /** Game hours stepped so far (a steady counter for caches that must not be rebuilt every hour). */
    var hoursTotal = 0L; private set

    fun tickHour() {
        hoursTotal++
        if (wars.wars.isEmpty() && battles.isEmpty() && !anyHurt) {
            // a division trained in game starts below full strength: look once whenever the world changed
            if (world.version == worldSeen) return
            worldSeen = world.version
            anyHurt = true
        }
        // 1) battles
        if (battles.isNotEmpty()) {
            val tb = System.nanoTime(); for (b in battles.values.toList()) stepBattle(b); io.cwmobile.Perf.slow("battles", tb)
            version++
        }
        // 2) organisation recovery for idle divisions (not fighting, not walking)
        val tr = System.nanoTime(); regain(); io.cwmobile.Perf.slow("regain", tr)
        // the AI thinks a few countries every 6th game hour (urgent ones, e.g. just attacked, at the next hour)
        if (wars.wars.isNotEmpty() && (hoursSinceDay % AI_EVERY_HOURS == 0 || ai.hasUrgent())) { val t0 = System.nanoTime(); ai.slice(AI_COUNTRIES_PER_SLICE); val dt = System.nanoTime() - t0; io.cwmobile.Perf.slow("ai.slice", t0); aiSliceNanos += dt; if (dt > aiSliceWorst) aiSliceWorst = dt }
        if (wars.wars.isNotEmpty() && armies.book.armies.isNotEmpty()) { val t0 = System.nanoTime(); armies.hourly(); val dt = System.nanoTime() - t0; io.cwmobile.Perf.slow("armies.hourly", t0); armyNanos += dt; if (dt > armyWorst) armyWorst = dt }
        // the daily supply step of the divisions is spread over the 24 hours of the day, one block of divisions an hour (each division still gets one step a day)
        // the daily work is spread over the 24 hours of the day: block h (of 24) of the divisions for supply and replenishment, a slice of the countries for the capitulation test
        val ts = System.nanoTime(); supplyBlock(hoursSinceDay); supplyNanos += System.nanoTime() - ts; io.cwmobile.Perf.slow("supply.block", ts)
        val tq = System.nanoTime(); replenishBlock(hoursSinceDay); io.cwmobile.Perf.slow("replenish.block", tq)
        val tc = System.nanoTime(); capitulationBlock(hoursSinceDay); io.cwmobile.Perf.slow("capitulation.block", tc)
        if (++hoursSinceDay >= 24) { hoursSinceDay = 0; val td = System.nanoTime(); dailyCheck(); io.cwmobile.Perf.slow("dailyCheck", td) }
    }

    /** The supply step of block [h] (of 24) of the divisions; contiguous blocks keep the divisions of one country together so its supply map is built in one hour. */
    private fun supplyBlock(h: Int) {
        val sp = supply ?: return
        val all = world.divisions
        val n = all.size
        val from = (n.toLong() * h / 24).toInt(); val to = (n.toLong() * (h + 1) / 24).toInt()
        if (to > from && sp.daily(all.subList(from, to))) version++
    }

    /** True while [d] stands still, out of battle, in land its country controls (drills, upgrades its equipment, gathers doctrine mastery). */
    fun isIdle(d: Division): Boolean = !d.removed && !battleOf.containsKey(d.id) && !orders.isMoving(d.id) && territory.controller(d.province) == d.owner

    /** Equipment upgrades happen at the replenishment rate. */
    val upgradePerDay: Double get() = combat.defs.reinforceChunk / REPLENISH_DAYS_PER_CHUNK

    private var anyHurt = false
    private var worldSeen = -1
    /** Countries that lost control of a province to an enemy while at war; only these are tested for capitulation. */
    private val lostControl = HashSet<String>()

    private fun regain() {
        var hurt = false
        for (d in world.divisions) {
            if (d.removed || (d.organisation >= 1.0 - 1e-9 && d.strength >= d.fullStrength - 1e-9)) continue
            hurt = true
            if (battleOf.containsKey(d.id) || orders.isMoving(d.id)) continue
            val sp = supply
            if (sp != null && d.supplyPenalty > 0.0) {
                // out of supply: slower regain and an organisation ceiling (SUPPLY_ORG_MAX_CAP at the full penalty)
                val cap = SupplyRules.orgCap(sp.defs, d.supplyPenalty)
                if (d.organisation < cap) d.organisation = Math.min(cap, d.organisation + combat.orgRegainPerHour(d) * SupplyRules.regainFactor(sp.defs, d.supplyPenalty))
            } else if (d.organisation < 1.0) d.organisation = Math.min(1.0, d.organisation + combat.orgRegainPerHour(d))
        }
        if (hurt != anyHurt) version++
        anyHurt = hurt
    }

    private fun stepBattle(b: Battle) {
        // members that stopped taking part: attackers whose order is gone/changed, defenders that left
        b.attackers.removeAll { a ->
            val o = orders.orders[a.id]
            val gone = a.removed || o == null || o.path.getOrNull(o.leg + 1) != b.province || o.progress > 0.0
            if (gone) { battleOf.remove(a.id); if (!a.removed && b.withdrawnOwner == null) b.withdrawnOwner = a.owner }
            gone
        }
        b.defenders.removeAll { d ->
            val gone = d.removed || d.province != b.province || (orders.orders[d.id]?.progress ?: 0.0) > 0.0
            if (gone) battleOf.remove(d.id)
            gone
        }
        // fresh defenders / attackers of other provinces that walked in are picked up by gate/onArrive; also a defender whose country joined late
        val before = lossScratch; before.clear()
        val lis = listener
        if (lis != null) { for (x in b.attackers) before[x.id] = x.strength; for (x in b.defenders) before[x.id] = x.strength }
        val res = combat.hour(b)
        if (lis != null) {
            // war score for the strength each side destroyed, shared among the countries of the other side
            var lossA = 0.0; var lossD = 0.0
            for (x in b.attackers) lossA += Math.max(0.0, (before[x.id] ?: x.strength) - (if (x.removed) 0.0 else x.strength))
            for (x in b.defenders) lossD += Math.max(0.0, (before[x.id] ?: x.strength) - (if (x.removed) 0.0 else x.strength))
            if (lossA > 0.0 || lossD > 0.0) {
                val ownersA = b.attackers.map { it.owner }.distinct(); val ownersD = b.defenders.map { it.owner }.distinct()
                if (lossD > 0.0 && ownersA.isNotEmpty() && ownersD.isNotEmpty()) { val pts = lis.damageScore(lossD) / ownersA.size / ownersD.size; for (a in ownersA) for (v in ownersD) credit(a, v, pts) }
                if (lossA > 0.0 && ownersA.isNotEmpty() && ownersD.isNotEmpty()) { val pts = lis.damageScore(lossA) / ownersD.size / ownersA.size; for (d in ownersD) for (v in ownersA) credit(d, v, pts) }
            }
        }
        world.land?.onCombatHour(res.fought, res.casualties)
        if (res.broken.any { b.attackers.contains(it) } || res.destroyed.any { b.attackers.contains(it) }) b.attackerBeaten = true
        for (d in res.destroyed) { destroy(d, "destroyed in battle") ; b.attackers.remove(d); b.defenders.remove(d) }
        for (d in res.broken) {
            if (b.defenders.contains(d)) {
                b.defenders.remove(d); battleOf.remove(d.id)
                val to = retreatTarget(d, b)
                if (to >= 0) {
                    world.move(d, to)
                    orders.cancel(d.id)
                    news(listOf(d.owner), "${d.name} retreats from ${provinceName(b.province)} to ${provinceName(to)}")
                } else destroy(d, "surrounded")
            } else if (b.attackers.contains(d)) {
                b.attackers.remove(d); battleOf.remove(d.id)
                orders.cancel(d.id)
            }
        }
        // the front lines drop the divisions that left (broken, destroyed or withdrawn) so the window and the win chance never count them
        b.frontA.removeAll { !b.attackers.contains(it) }; b.frontD.removeAll { !b.defenders.contains(it) }
        if (combat.isOver(b)) endBattle(b)
    }

    private fun retreatTarget(d: Division, b: Battle): Int {
        val origins = b.origin.values
        return WarRules.chooseRetreat(
            b.province, d.owner,
            neighbours = { graph.landNeighbours(it) },
            controller = { territory.controller(it) }, owner = { territory.owner(it) },
            friendly = { c -> c != null && wars.sameSide(d.owner, c) },
            enemyDivisionsIn = { enemyDivisionsAt(d.owner, it).isNotEmpty() || battles[it] != null },
            attackerOrigins = origins,
            distance = { a, c -> val pa = graph.centre(a); val pc = graph.centre(c); Math.hypot((pa.x - pc.x).toDouble(), (pa.y - pc.y).toDouble()) },
            blocked = { !graph.canEnter(it) },
        )
    }

    private fun destroy(d: Division, why: String) {
        battleOf.remove(d.id)
        orders.orders.remove(d.id)
        world.remove(d)
        news(listOf(d.owner), "${d.name} $why")
    }

    private fun endBattle(b: Battle) {
        b.finished = true
        battles.remove(b.province)
        for (d in b.attackers + b.defenders) battleOf.remove(d.id)
        val aliveA = b.alive(b.attackers)
        b.attackerWon = aliveA.isNotEmpty() && b.alive(b.defenders).isEmpty()
        val tagA = (b.attackers.firstOrNull() ?: aliveA.firstOrNull())?.owner ?: b.withdrawnOwner
        val calledOff = !b.attackerWon && b.withdrawnOwner != null && !b.attackerBeaten
        news(listOfNotNull(tagA) + b.defenders.map { it.owner },
            (if (b.attackerWon) "Battle for ${provinceName(b.province)} won by the attacker" else if (calledOff) "Attack on ${provinceName(b.province)} called off" else "Attack on ${provinceName(b.province)} repulsed") +
                " after ${b.hours / 24}d ${b.hours % 24}h (attackers left ${aliveA.size}, defenders left ${b.alive(b.defenders).size})")
        orders.bump()
        version++
    }

    // ---------------------------------------------------------------- capitulation

    private fun dailyCheck() {
        val tg = System.nanoTime(); digDaily(); io.cwmobile.Perf.slow("digDaily", tg)
        val tp = System.nanoTime(); peaceDaily(); io.cwmobile.Perf.slow("peaceDaily", tp)
        logAi()
    }

    /** The capitulation test of the countries at war, a slice of them each hour (every country once a day, in name order). */
    private fun capitulationBlock(h: Int) {
        val all = wars.wars.flatMap { it.attackers + it.defenders }.toSortedSet().toList()
        if (all.isEmpty()) return
        val from = (all.size.toLong() * h / 24).toInt(); val to = (all.size.toLong() * (h + 1) / 24).toInt()
        for (tag in all.subList(from, to)) {
            if (tag in wars.capitulated || tag !in lostControl) continue
            // PC: no surrender before DAYS_OF_WAR_BEFORE_SURRENDER days of war, then BASE_SURRENDER_LIMIT of the VP worth occupied
            val age = wars.wars.filter { it.sideOf(tag) >= 0 }.maxOfOrNull { dayProvider() - it.startDay } ?: 0L
            if (age < combat.defs.daysBeforeSurrender) continue
            if (WarRules.capitulates(tag, territory, 1.0 - combat.defs.surrenderLimit)) capitulate(tag)
        }
    }

    // ---------------------------------------------------------------- dig-in

    /**
     * Once a day: a division that stands still without an order and is not an attacker in a battle digs in by `UNIT_DIGIN_SPEED` (times the `dig_in_speed_factor` of its
     * country and commanders) up to `UNIT_DIGIN_CAP` (+ `max_dig_in`...); a division with an order loses its dug-in levels. Defenders in a battle keep what they have.
     * SIMPLIFIED: no terrain or fort dependence of the speed, the same rate for every unit type.
     */
    fun digDaily() {
        val land = world.land
        val perCountry = HashMap<String, DoubleArray>()
        for (d in world.divisions) {
            if (d.removed) continue
            if (orders.isMoving(d.id)) { d.digIn = 0.0; continue }
            val b = battleOf[d.id]
            if (b != null) { if (b.attackers.contains(d)) d.digIn = 0.0; continue }
            // a division outside every army has no commander: the numbers are the country's, worked out once per country (this runs over every division of the world)
            val inArmy = armies.book.armyOf(d.id) != null
            val pair = if (land == null) null else if (inArmy) doubleArrayOf(land.digCap(d), land.digSpeed(d)) else perCountry.getOrPut(d.owner) { doubleArrayOf(land.digCap(d), land.digSpeed(d)) }
            val cap = pair?.get(0) ?: combat.defs.digInCap
            val speed = pair?.get(1) ?: combat.defs.digInSpeed
            if (d.digIn < cap) d.digIn = Math.min(cap, d.digIn + speed)
            else if (d.digIn > cap) d.digIn = cap
        }
    }

    // ---------------------------------------------------------------- replenishment

    /** Pool of manpower a country can still spend on replenishment, or +infinity when the territory does not know manpower. */
    fun manpowerLeft(tag: String): Double {
        val m = territory.manpower(tag)
        if (m < 0) return Double.POSITIVE_INFINITY
        return Math.max(0.0, m * MANPOWER_POOL_SHARE - (manpowerUsed[tag] ?: 0.0))
    }

    /** The economy: replenishment draws equipment from the stockpile and manpower from the pool. Null: the old manpower approximation is used. */
    var logistics: Logistics? = null

    /** Reinforcement of block [h] (of 24) of the divisions: every division gets its daily chunk once a day, spread over the hours. */
    private fun replenishBlock(h: Int) {
        val all = world.divisions
        val from = (all.size.toLong() * h / 24).toInt(); val to = (all.size.toLong() * (h + 1) / 24).toInt()
        if (to > from) replenish(all.subList(from, to))
    }

    private fun replenish(divisions: List<Division> = world.divisions) {
        val perDay = combat.defs.reinforceChunk / REPLENISH_DAYS_PER_CHUNK
        val left = HashMap<String, Double>()
        val lg = logistics
        var changed = false
        for (d in divisions) {
            if (d.removed || d.strength >= d.fullStrength - 1e-9) continue
            if (battleOf.containsKey(d.id) || orders.isMoving(d.id)) continue
            if (territory.controller(d.province) != d.owner) continue  // out of supply (SIMPLIFIED: only own-controlled land supplies)
            if (d.supplyLack > 0.0) continue  // cut off: nothing arrives
            val mp = (d.statsCache ?: world.statsOf(d)).manpower.toDouble().coerceAtLeast(1.0)  // the cached stats are enough for the manpower (a reinforcement drops them every time)
            var gain = Math.min(perDay, d.fullStrength - d.strength)
            if (lg != null) {
                // equipment from the stockpile and manpower from the pool (EconomySim.draw)
                val before = d.strength
                gain = lg.draw(d.owner, world.needsOf(d.template), mp, gain)
                if (gain <= 1e-9) continue
                d.strength += gain
                world.land?.reinforced(d, before, lg.lastDraw, world.needsOf(d.template))
                manpowerUsed.merge(d.owner, gain * mp, Double::plus)
                changed = true
                continue
            }
            val pool = left.getOrPut(d.owner) { manpowerLeft(d.owner) }
            if (gain * mp > pool) gain = pool / mp
            if (gain <= 1e-9) continue
            d.strength += gain
            left[d.owner] = pool - gain * mp
            manpowerUsed.merge(d.owner, gain * mp, Double::plus)
            changed = true
        }
        if (changed) version++
    }

    // ---------------------------------------------------------------- peace

    private fun warDaysBetween(a: String, b: String): Long {
        val w = wars.wars.filter { it.sideOf(a) >= 0 && it.sideOf(b) >= 0 && it.sideOf(a) != it.sideOf(b) }.minByOrNull { it.startDay } ?: return 0
        return dayProvider() - w.startDay
    }

    /** Result of a peace proposal: accepted, and the sentence to show. */
    class PeaceResult(val accepted: Boolean, val message: String)

    /** The player asks [other] for a white peace. The AI answers by [CountryAi.acceptsWhitePeace]. */
    fun proposeWhitePeace(me: String, other: String): PeaceResult {
        if (!wars.atWar(me, other)) return PeaceResult(false, "You are not at war with ${countryName(other)}.")
        val (ok, why) = ai.acceptsWhitePeace(other, me, warDaysBetween(me, other), combat.defs.stalemateDays)
        if (!ok) { logger?.invoke("peace: ${countryName(other)} refuses ($why)"); return PeaceResult(false, "${countryName(other)} $why.") }
        whitePeace(me, other)
        return PeaceResult(true, "White peace with ${countryName(other)} ($why).")
    }

    /** Accept an open offer from [other]. */
    fun acceptPeaceOffer(me: String, other: String): Boolean {
        val until = peaceOffers[other] ?: return false
        if (until < dayProvider()) { peaceOffers.remove(other); return false }
        if (!wars.atWar(me, other)) return false
        whitePeace(me, other)
        return true
    }

    /**
     * End the war between [a] and [b] with a white peace. SIMPLIFIED (no peace conference): the whole war ends, land taken by either side from
     * the other goes back to its owner, battles between the two stop, orders into land that is closed again are dropped, and divisions
     * standing in land their country may no longer enter move to the nearest province it controls.
     */
    fun whitePeace(a: String, b: String): Boolean {
        val involved = LinkedHashSet<String>()
        for (w in wars.wars) if (w.sideOf(a) >= 0 && w.sideOf(b) >= 0 && w.sideOf(a) != w.sideOf(b)) { involved.addAll(w.attackers); involved.addAll(w.defenders) }
        val ended = wars.wars.filter { w -> w.sideOf(a) >= 0 && w.sideOf(b) >= 0 && w.sideOf(a) != w.sideOf(b) }.map { it.attackers.toList() to it.defenders.toList() }
        if (!wars.makePeace(a, b)) return false
        for ((att, dfn) in ended) for (x in att) for (y in dfn) clearContribution(x, y)
        peaceOffers.remove(a); peaceOffers.remove(b)
        cleanupAfterPeace(involved)
        news(listOf(a, b), "White peace between ${countryName(a)} and ${countryName(b)}")
        version++
        return true
    }

    /**
     * After countries stopped fighting: land returns to its owner when the occupier is no longer at war with it, battles between countries
     * that are no longer enemies end, orders into land that is closed again are dropped, and divisions standing in land their country may no
     * longer enter move to the nearest province it controls.
     */
    private fun cleanupAfterPeace(involved: Set<String>) {
        // land returns to its owner when the occupier is no longer at war with it
        for ((p, c) in territory.controllerOverrides().entries.toList()) {
            val o = territory.owner(p) ?: continue
            if (c in involved && o in involved && !wars.atWar(c, o)) { territory.setController(p, null); controlChanged(p, c) }
        }
        // battles whose two sides are no longer at war end
        for (bt in battles.values.toList()) {
            val ta = bt.attackers.firstOrNull()?.owner; val td = bt.defenders.firstOrNull()?.owner
            if (ta != null && td != null && !wars.atWar(ta, td)) {
                bt.finished = true; battles.remove(bt.province)
                for (d in bt.attackers + bt.defenders) battleOf.remove(d.id)
            }
        }
        // orders into land that may not be entered any more
        for (o in orders.orders.values.toList()) {
            val d = orders.division(o.divisionId) ?: continue
            if (d.owner !in involved) continue
            var bad = false
            for (i in o.leg + 1 until o.path.size) if (!canEnter(d.owner, o.path[i])) bad = true
            if (bad) orders.orders.remove(o.divisionId)
        }
        // divisions standing in forbidden land
        for (d in world.divisions) {
            if (d.removed || d.owner !in involved) continue
            if (canEnter(d.owner, d.province) || territory.controller(d.province) == null) continue
            val to = nearestControlled(d)
            if (to >= 0) world.move(d, to)
        }
        orders.bump()
    }

    private fun nearestControlled(d: Division): Int {
        val seen = HashSet<Int>(); seen.add(d.province)
        var frontier = listOf(d.province)
        repeat(8) {
            val next = ArrayList<Int>()
            for (p in frontier) for (n in graph.landNeighbours(p)) {
                if (!seen.add(n)) continue
                if (graph.canEnter(n) && territory.controller(n) == d.owner && zoneCheck?.invoke(n) != true && enemyDivisionsAt(d.owner, n).isEmpty()) return n
                next.add(n)
            }
            frontier = next
        }
        return -1
    }

    private fun peaceDaily() {
        val day = dayProvider()
        val me = player()
        peaceOffers.entries.removeAll { (tag, until) -> until < day || !wars.atWar(me, tag) }
        if (wars.wars.isEmpty()) return
        // AI against AI (only scripted wars): the one losing badly ends it
        for (w in wars.wars.toList()) {
            if (me in w.attackers || me in w.defenders) continue
            val a = w.attackers.firstOrNull() ?: continue
            val b = w.defenders.firstOrNull() ?: continue
            // both sides must agree: the winner only does when the war is a stalemate, so a country that is being beaten gets conquered instead
            val days = warDaysBetween(a, b)
            val ra = ai.acceptsWhitePeace(a, b, days, combat.defs.stalemateDays); val rb = ai.acceptsWhitePeace(b, a, days, combat.defs.stalemateDays)
            if (ra.first && rb.first) { logger?.invoke("ai peace: $a and $b make a white peace after $days days ($a ${ra.second}, $b ${rb.second})"); whitePeace(a, b) }
        }
        // AI against the player: a country that is losing badly offers a white peace now and then
        for (e in wars.enemiesOf(me)) {
            if (peaceOffers.containsKey(e) || (peaceCooldown[e] ?: 0L) > day) continue
            if (ai.lossLevel(e) < CountryAi.ACCEPT_LOSS) continue
            peaceOffers[e] = day + CountryAi.OFFER_VALID_DAYS
            peaceCooldown[e] = day + CountryAi.OFFER_COOLDOWN_DAYS
            news(listOf(me), "${countryName(e)} offers a white peace (diplomacy panel)")
            version++
        }
    }

    private var aiLogDays = 0
    private var aiLogged = AiStats()
    /** Every 5 game days: what the AI cost since the last line (the render thread pays this on the hourly tick). */
    private var aiSliceNanos = 0L; private var aiSliceWorst = 0L
    private var armyNanos = 0L; private var armyWorst = 0L; private var supplyNanos = 0L
    private fun logAi() {
        if (++aiLogDays < 5) return
        aiLogDays = 0
        val d = ai.stats.since(aiLogged)
        aiLogged = ai.stats.copy()
        if (d.thinks > 0) logger?.invoke(d.toString())
        for ((t, pl) in ai.plans.entries.sortedBy { it.key }.take(6)) if (wars.isAtWar(t)) logger?.invoke("ai plan $t: $pl, ${(wars.enemiesOf(t).sumOf { e -> territory.ownedProvinces(e).count { territory.controller(it) != e } })} enemy provinces taken")
        if (armies.book.armies.isNotEmpty()) logger?.invoke("armies: ${armyNanos / 1_000_000} ms in 5 days (worst hour ${armyWorst / 1_000_000} ms), supply step ${supplyNanos / 1_000_000} ms; front/sector/posts/attacks ms ${armies.prof.joinToString("/") { (it / 1_000_000).toString() }}")
        java.util.Arrays.fill(armies.prof, 0L)
        if (aiSliceNanos > 0) logger?.invoke("ai time: ${aiSliceNanos / 1_000_000} ms in 5 days = ${aiSliceNanos / 120 / 1000} us per hour (worst slice ${aiSliceWorst / 1_000_000} ms)")
        aiSliceNanos = 0; aiSliceWorst = 0
        armyNanos = 0; armyWorst = 0; supplyNanos = 0
    }

    fun capitulate(tag: String) {
        // the victor: the enemy that holds most of the loser's provinces
        val enemies = wars.enemiesOf(tag)
        val owned = territory.ownedProvinces(tag)
        val byController = HashMap<String, Int>()
        for (p in owned) { val c = territory.controller(p); if (c != null && c in enemies) byController.merge(c, 1, Int::plus) }
        val victor = byController.maxByOrNull { it.value }?.key ?: enemies.firstOrNull()
        val winners = LinkedHashMap<String, Double>()
        for (e in enemies) winners[e] = contribution(e, tag)
        // the states and who held them at the moment of the capitulation (the old rule below annexes by it)
        val states = owned.map { territory.stateOf(it) }.filter { it != 0 }.toSet()
        val plans = HashMap<Int, String>()
        for (st in states) {
            val provs = territory.provincesOfState(st)
            val mine = provs.groupingBy { territory.controller(it) }.eachCount()
            val top = mine.filter { it.key != null && it.key in enemies }.maxByOrNull { it.value }
            // the rest of the country goes to the victor too (without a peace conference there are no demands, puppets or partial surrender)
            val newOwner = if (top != null && top.value * 2 >= provs.size) top.key!! else victor ?: continue
            plans[st] = newOwner
        }
        // land of other countries that the loser had occupied goes back to its owner (the controller override is dropped),
        // so a capitulated country never keeps control of a province and "cannot enter" never blocks the winners
        for ((p, c) in territory.controllerOverrides().entries.toList()) if (c == tag) { territory.setController(p, null); controlChanged(p, c) }
        for (d in world.divisionsOf(tag).toList()) {
            battleOf[d.id]?.let { b -> b.attackers.remove(d); b.defenders.remove(d) }
            battleOf.remove(d.id)
            orders.orders.remove(d.id)
            world.remove(d)
        }
        for (b in battles.values.toList()) if (b.alive(b.defenders).isEmpty() || b.alive(b.attackers).isEmpty()) { b.finished = true; battles.remove(b.province) }
        bumpAll()
        wars.capitulated.add(tag)
        lostControl.remove(tag)
        wars.leave(tag)
        orders.bump()
        version++
        // a peace conference (diplomacy layer) decides the land; without one the winners simply annex it
        val handled = listener?.capitulated(tag, winners) == true
        for (e in enemies) clearContribution(e, tag)
        var annexed = 0
        if (!handled) {
            for ((st, newOwner) in plans) {
                territory.setStateOwner(st, newOwner)
                for (p in territory.provincesOfState(st)) controlChanged(p, tag)
                annexed++
            }
            version++
        }
        val msg = "${countryName(tag)} has capitulated" + (if (victor != null) " to ${countryName(victor)}" else "") + (if (annexed > 0) " ($annexed states annexed)" else if (handled) " (peace conference)" else "")
        logger?.invoke(msg)
        onEvent?.invoke(msg)
    }

    /**
     * Peace conference result: [transfers] (state -> new owner) take effect, the rest of [loser] is handed back (the winners stop occupying
     * it) and its capitulation ends when it still owns land, then divisions in land closed by the peace move out.
     */
    fun settlePeace(loser: String, winners: Collection<String>, transfers: Map<Int, String>) {
        val involved = LinkedHashSet<String>(winners); involved.add(loser); involved.addAll(transfers.values)
        for ((st, to) in transfers) {
            territory.setStateOwner(st, to)
            for (p in territory.provincesOfState(st)) controlChanged(p, loser)
        }
        for ((p, c) in territory.controllerOverrides().entries.toList()) {
            val o = territory.owner(p) ?: continue
            if (o == loser && c in winners) { territory.setController(p, null); controlChanged(p, c) }
        }
        if (territory.ownedProvinces(loser).isNotEmpty()) wars.capitulated.remove(loser)
        for (t in transfers.values) wars.capitulated.remove(t)
        cleanupAfterPeace(involved)
        bumpAll()
        version++
        logger?.invoke("peace settled for ${countryName(loser)}: ${transfers.size} states changed owner")
    }

    /**
     * Script hook (`annex_country`): [by] takes every state of [target]. SIMPLIFIED: the target's divisions pass to [by] when [transferTroops]
     * is set, else they disappear; the target leaves its wars and counts as capitulated so no war can involve it again.
     */
    fun annexCountry(target: String, by: String, transferTroops: Boolean) {
        val states = territory.ownedProvinces(target).map { territory.stateOf(it) }.filter { it != 0 }.toSet()
        for (st in states) {
            territory.setStateOwner(st, by)
            for (p in territory.provincesOfState(st)) controlChanged(p, target)
        }
        for ((p, c) in territory.controllerOverrides().entries.toList()) if (c == target) { territory.setController(p, null); controlChanged(p, c) }
        for (d in world.divisionsOf(target).toList()) {
            battleOf[d.id]?.let { b -> b.attackers.remove(d); b.defenders.remove(d) }
            battleOf.remove(d.id)
            orders.orders.remove(d.id)
            if (transferTroops) d.owner = by else world.remove(d)
        }
        for (b in battles.values.toList()) if (b.alive(b.defenders).isEmpty() || b.alive(b.attackers).isEmpty()) { b.finished = true; battles.remove(b.province) }
        wars.capitulated.add(target)
        lostControl.remove(target)
        wars.leave(target)
        orders.bump()
        version++
        logger?.invoke("${countryName(by)} annexed ${countryName(target)} (${states.size} states)")
    }

    // ---------------------------------------------------------------- save / load

    fun reset() { bumpAll(); world.land?.reset(); supply?.clearCache()
        contrib.clear(); creditedProvinces.clear()
        wars.clear(); lostControl.clear(); battles.clear(); battleOf.clear(); nextBattleId = 1; hourCarry = 0.0; hoursSinceDay = 0; anyHurt = false
        peaceOffers.clear(); peaceCooldown.clear(); manpowerUsed.clear(); ai.stats.reset(); aiLogged = AiStats()
        for (d in world.divisions) {
            d.digIn = 0.0
            if (d.owner != d.startOwner) d.owner = d.startOwner
            if (d.removed || d.organisation != 1.0 || d.strength != d.startStrength) world.revive(d)
            d.supplyStock = supply?.defs?.graceHours ?: SupplyDefines.DEFAULT_GRACE; d.oosHours = 0.0; d.supplyLevel = 1.0; d.supplyPenalty = 0.0; d.supplyLack = 0.0
        }
        armies.book.clear()
        version++
    }

    fun toSave(): WarSaveState {
        val divs = world.divisions.filter { it.owner != it.startOwner || it.removed || it.organisation < 1.0 - 1e-9 || it.oosHours > 0.0 || it.supplyStock < (supply?.defs?.graceHours ?: SupplyDefines.DEFAULT_GRACE) - 1e-9 || Math.abs(it.strength - (if (it.created) 1.0 else it.startStrength)) > 1e-9 }  // a trained division is re-spawned at full strength on load
            .map { DivisionSave(it.id, it.strength, it.organisation, it.removed, it.supplyStock, it.oosHours, it.owner.takeIf { o -> o != it.startOwner }) }
        val bs = battles.values.map { b ->
            BattleSave(b.id, b.province, b.seed, b.hours, b.attackers.map { it.id }.toIntArray(), b.defenders.map { it.id }.toIntArray(),
                b.attackers.map { b.origin[it.id] ?: it.province }.toIntArray(),
                b.phase, b.tacticA?.id, b.tacticA?.countered ?: false, b.tacticD?.id, b.tacticD?.countered ?: false, b.nextSwap,
                b.frontA.map { it.id }.toIntArray(), b.frontD.map { it.id }.toIntArray())
        }
        return WarSaveState(wars.toSave(), wars.capitulated.toList(), territory.controllerOverrides(), territory.stateOwnerChanges(), divs, bs, nextBattleId,
            HashMap(manpowerUsed), HashMap(peaceOffers), HashMap(peaceCooldown), armies.book.toSave(), HashMap(contrib), armies.book.groupsToSave())
    }

    /** Restore after the world and territory were reset to the start state and divisions moved to their saved provinces. */
    fun restore(s: WarSaveState?) {
        reset()
        if (s == null) return
        wars.restore(s.wars, s.capitulated)
        contrib.putAll(s.contribution)
        manpowerUsed.putAll(s.manpowerUsed); peaceOffers.putAll(s.peaceOffers); peaceCooldown.putAll(s.peaceCooldown)
        for (w in wars.wars) for (t in w.attackers + w.defenders) ai.queue(t)
        territory.restoreControl(s.controllers, s.stateOwners); bumpAll()
        lostControl.clear()
        for ((p, c) in s.controllers) territory.owner(p)?.let { o -> if (o != c && wars.atWar(o, c)) lostControl.add(o) }
        val byId = HashMap<Int, Division>().also { m -> world.divisions.forEach { m[it.id] = it } }
        for (ds in s.divisions) {
            val d = byId[ds.id] ?: continue
            d.strength = ds.strength; d.organisation = ds.organisation
            d.supplyStock = ds.supplyStock; d.oosHours = ds.oosHours
            ds.owner?.let { d.owner = it }
            d.supplyPenalty = (ds.oosHours / ((supply?.defs?.maxOosDays ?: 30.0) * 24.0)).coerceIn(0.0, 1.0)  // lack and level follow at the next daily supply step
            if (ds.removed) world.remove(d)
        }
        for (bs in s.battles) {
            val b = Battle(bs.id, bs.province, bs.seed)
            b.hours = bs.hours
            bs.attackers.forEachIndexed { i, id -> byId[id]?.let { d -> if (!d.removed) { b.attackers.add(d); b.origin[id] = bs.origins.getOrElse(i) { d.province }; battleOf[id] = b } } }
            for (id in bs.defenders) byId[id]?.let { d -> if (!d.removed) { b.defenders.add(d); battleOf[id] = b } }
            b.phase = bs.phase; b.nextSwap = bs.nextSwap
            b.tacticA = bs.tacticA?.let { TacticPick(it, bs.tacticAx) }; b.tacticD = bs.tacticD?.let { TacticPick(it, bs.tacticDx) }
            combat.tactics?.let { ts -> val e = ts.effects(b.tacticA, b.tacticD); b.damageA = e.attDamage; b.damageD = e.defDamage; b.widthMod = e.width; b.orgModA = e.attOrg; b.orgModD = e.defOrg }
            for (id in bs.frontA) byId[id]?.let { if (b.attackers.contains(it)) b.frontA.add(it) }
            for (id in bs.frontD) byId[id]?.let { if (b.defenders.contains(it)) b.frontD.add(it) }
            if (b.attackers.isNotEmpty() && b.defenders.isNotEmpty()) { battles[b.province] = b; b.width = combat.effectiveWidth(b); b.fort = combat.fortOf(b.province); b.attackerWinChance = combat.winChance(b) }
        }
        nextBattleId = maxOf(s.nextBattleId, (battles.values.maxOfOrNull { it.id } ?: 0) + 1)
        armies.book.restore(s.armies) { id -> byId[id]?.removed == false }
        armies.book.restoreGroups(s.groups)
        anyHurt = true
        version++
    }

    companion object {
        const val MAX_HOURS_PER_CALL = 24 * 6
        const val MAX_BACKLOG_HOURS = 24.0
        const val MIN_ORG_AFTER_CONQUEST = 0.1
        /** One reinforcement chunk arrives every this many days (this engine's cadence; the chunk size is the game's). */
        const val REPLENISH_DAYS_PER_CHUNK = 3.0
        /** Share of the manpower of the owned states that can be spent on replenishing divisions (this engine's number, not a PC rule). */
        const val MANPOWER_POOL_SHARE = 0.03
        const val AI_EVERY_HOURS = 6
        const val AI_COUNTRIES_PER_SLICE = 3

        /** Build the combat engine from the user's own terrain and defines. */
        fun combatFor(root: DataRoot, world: MilitaryWorld, terrainOf: (Int) -> String?): LandCombat {
            val terrain = UnitDefs.loadTerrain(root)
            val c = LandCombat(
                CombatDefines.load(root), { world.statsOf(it) },
                { p -> terrainOf(p)?.let { terrain[it]?.combatWidth } ?: DEFAULT_WIDTH },
                { p -> terrainOf(p)?.let { terrain[it]?.attackModifier } ?: 0.0 },
            )
            c.landOf = { world.land }
            c.ld = LandDefines.load(root)
            c.battalions = world.battalions
            c.terrainNameOf = terrainOf
            val ts = TacticSystem(TacticDefs.load(root), c.defs.tacticSwapHours, c.defs.counterAdvantage, c.defs.preferredTacticWeight)
            ts.preferredOf = { tag -> world.land?.country(tag)?.preferredTactic }
            ts.weightFactorOf = { tag, id -> world.land?.country(tag)?.countryMods?.get("${id}_preferred_weight_factor") ?: 0.0 }
            if (ts.defs.tactics.isNotEmpty()) c.tactics = ts
            return c
        }
        const val DEFAULT_WIDTH = 70
    }
}
