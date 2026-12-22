package io.cwmobile.fx

import io.cwmobile.data.Defines

/**
 * What AI countries do with their diplomacy and political power, a few countries a day, each about every two weeks:
 *  - hire an advisor when political power is above a reserve (scored by the modifiers of its traits, cheaper is better),
 *  - found a faction (a major or large country whose government accepts at the current world tension, when no faction of its ideology exists),
 *  - invite countries to the faction it leads (needs [Diplomacy.acceptsFaction], so opinion, ideology and tension decide) or, without a faction, ask a leader to take it,
 *  - guarantee the independence of a country next to a source of world tension (democracies and others whose ideology allows it),
 *  - ask a neighbour for military access when at war, and propose non-aggression pacts to well-liked neighbours.
 *
 * SIMPLIFIED (not the PC AI, which scores every diplomatic action against DIPLOMATIC_ACTION_PROPOSE_SCORE): fixed small rules with the numbers noted
 * below; the choices that need a roll use a deterministic hash of the tag and the day so a run repeats.
 */
class AiDiplomacy(private val dip: Diplomacy) {
    private val fx get() = dip.fx
    var enabled = true
    private val nextThink = HashMap<String, Long>()
    private var cursor = 0
    /** Counters of what the AI did (for the log and tests). */
    val done = HashMap<String, Int>()
    private fun def(name: String, d: Double) = Defines.number(fx.data.root, name, d)

    fun reset() { nextThink.clear(); cursor = 0; done.clear(); askedPlayer.clear(); advisorDay = -1L }

    /** "kind|from" -> day before which that country does not put the same question to the player again (it asked, whatever he answered). */
    private val askedPlayer = HashMap<String, Long>()
    private fun mayAskPlayer(kind: String, from: String) = (askedPlayer["$kind|$from"] ?: Long.MIN_VALUE) <= fx.today && dip.offers.none { it.kind == kind && it.from == from }
    private fun askedPlayerNow(kind: String, from: String) { askedPlayer["$kind|$from"] = fx.today + ASK_AGAIN_DAYS }

    private fun count(k: String) { done.merge(k, 1, Int::plus) }
    private fun log(msg: String) { fx.logger?.invoke("ai dip: $msg") }

    /** Deterministic chance: true for about [p] of the (tag, salt, day) combinations. */
    private fun roll(tag: String, salt: Int, p: Double): Boolean {
        val h = (tag.hashCode() * 31 + salt * 7919 + (fx.today / 7).toInt() * 104729) and 0x7fffffff
        return (h % 1000) / 1000.0 < p
    }

    fun daily() {
        if (!enabled) return
        val host = fx.host ?: return
        if (fx.preloading.get()) return
        val live = host.liveCountries().toList().sorted()
        if (live.isEmpty()) return
        val t0 = System.nanoTime()
        val today = fx.today
        var n = live.size
        var thought = 0
        while (n-- > 0 && thought < PER_DAY) {
            val tag = live[cursor % live.size]; cursor = (cursor + 1) % live.size
            if (tag == fx.playerTag || (nextThink[tag]?.let { it > today } == true)) continue
            nextThink[tag] = today + 10 + (tag.hashCode() and 7)
            if (fx.state(tag).overlord != null || !fx.state(tag).exists || host.capitulated(tag)) continue
            think(tag)
            thought++
            if (io.cwmobile.military.SimClock.over(t0, BUDGET_NANOS)) break
        }
        io.cwmobile.Perf.slow("fx.aiDip", t0)
    }

    /** One think of [tag] now (tests and the debug script), whatever the schedule says. */
    fun thinkNow(tag: String) = think(tag)

    /** Time spent per kind of action (ns) and the slowest single action, for the performance log. */
    val timing = HashMap<String, Long>()
    var slowest = 0L; var slowestWhat = ""

    private inline fun timed(what: String, tag: String, f: () -> Unit) {
        val t0 = System.nanoTime()
        f()
        val dt = System.nanoTime() - t0
        timing.merge(what, dt, Long::plus)
        if (dt > slowest) { slowest = dt; slowestWhat = "$what $tag" }
    }

    private fun think(tag: String) {
        try {
            if (dip.aiJustify) timed("war", tag) { fx.war.think(tag) }
            timed("advisor", tag) { hireAdvisor(tag) }
            timed("faction", tag) { foundFaction(tag) }
            val f = fx.factions.factionOf(tag)
            if (f != null && f.leader == tag) timed("invite", tag) { inviteToFaction(tag) } else if (f == null) timed("join", tag) { askToJoin(tag) }
            timed("guarantee", tag) { guarantee(tag) }
            timed("access", tag) { askAccess(tag) }
            timed("nap", tag) { offerNap(tag) }
        } catch (t: Throwable) { fx.warn("ai diplomacy $tag failed: $t") }
    }

    // ------------------------------------------------------------------ advisors
    /** Weighted worth of the modifiers an advisor brings the country; the weights are this engine choice. */
    private fun worth(tag: String, mods: Map<String, Double>): Double {
        val ruling = dip.ruling(tag)
        var w = 0.0
        for ((k, v) in mods) {
            w += when {
                k == "stability_factor" || k == "war_support_factor" || k == "political_power_factor" -> v * 100.0
                k == "political_power_gain" -> v * 20.0
                ruling != null && k == "${ruling}_drift" -> v * 400.0
                k.endsWith("_drift") -> -Math.abs(v) * 20.0
                k.contains("production") || k.contains("research") || k.contains("industry") || k.contains("construction") -> v * 60.0
                k.contains("army") || k.contains("land") || k.contains("conscription") || k.contains("training") || k.contains("division") -> v * 40.0
                else -> Math.abs(v) * 5.0
            }
        }
        return w
    }

    private var advisorDay = -1L

    private fun hireAdvisor(tag: String) {
        val cs = fx.state(tag)
        val reserve = RESERVE_PP
        if (cs.pp < reserve + def("DEFAULT_PP_COST_FOR_MILITARY_ADVISOR", 50.0)) return
        // the first look at the advisors of a country evaluates all their conditions (30 to 75 ms on the PC): one country a day, so that never lands twice in a frame
        if (advisorDay == fx.today) return
        advisorDay = fx.today
        var best: io.cwmobile.data.Advisor? = null; var bestScore = 0.5
        for (a in dip.advisorsEligible(tag)) {
            if (a.id in cs.ideas) continue
            val cost = dip.advisorCost(a)
            if (cost > cs.pp - reserve || dip.freeSlots(tag, a.slot) <= 0) continue
            val sc = worth(tag, dip.advisorMods(a)) - cost / 100.0
            if (sc > bestScore) { bestScore = sc; best = a }
        }
        val b = best ?: return
        if (dip.hire(tag, b.id).ok) { count("advisor"); log("$tag hired ${b.id} (${dip.advisorCost(b)} PP)") }
    }

    // ------------------------------------------------------------------ factions
    /**
     * Countries [tag] would ally with: an active `alliance` strategy with a positive value (the data of common/ai_strategy, switched on by focuses and events),
     * either way round, plus (at war) the countries that fight one of its enemies. SIMPLIFIED: the PC AI also weighs opinion, distance and tension.
     */
    private fun allyWishes(tag: String): Set<String> {
        val host = fx.host ?: return emptySet()
        val out = LinkedHashSet<String>()
        val live = host.liveCountries()
        for ((id, v) in fx.ai.targets(tag, "alliance")) if (v > 0.0 && id in live) out.add(id)
        for (c in live) if (c != tag && fx.ai.value(c, "alliance", tag) > 0.0) out.add(c)
        if (host.atWar(tag)) { val en = host.enemies(tag); for (c in live) if (c != tag && c !in en && host.enemies(c).any { it in en }) out.add(c) }
        out.remove(tag)
        return out
    }

    private fun foundFaction(tag: String) {
        val host = fx.host ?: return
        if (fx.factions.factionOf(tag) != null) return
        val big = dip.fx.peace.rules.isMajor(tag) || host.ownedStates(tag).size >= 20
        if (!big) return
        val g = dip.group(tag) ?: return
        if (fx.factions.all().any { dip.group(it.leader) == g && !host.capitulated(it.leader) }) return
        // a faction needs a reason: somebody it wants as an ally (strategies) or a war it fights
        if (allyWishes(tag).isEmpty()) return
        if (!roll(tag, 1, def("DIPLOMACY_CREATE_FACTION_FACTOR", 0.75))) return
        if (dip.createFaction(tag).ok) { count("faction"); log("$tag founded a faction at world tension %.0f%%".format(fx.tension.value())) }
    }

    private fun inviteToFaction(leader: String) {
        val host = fx.host ?: return
        val f = fx.factions.factionOf(leader) ?: return
        val liveSet = host.liveCountries()
        // the countries the leader or its members want as allies (strategies), and countries at war with its enemies
        val pool = LinkedHashSet<String>()
        for (m in f.members) pool.addAll(allyWishes(m))
        var best: String? = null; var bestScore = -1e9
        for (c in pool) {
            if (c == leader || c in f.members || c !in liveSet || host.capitulated(c) || fx.factions.factionOf(c) != null) continue
            if (fx.state(c).overlord != null) continue
            if (dip.hasTruce(leader, c)) continue
            if (c != fx.playerTag && !dip.acceptsFaction(c, leader).ok) continue
            val sc = dip.factionDesire(c, leader).first + (if (host.neighbours(leader).contains(c)) 5.0 else 0.0) + f.members.maxOf { m -> fx.ai.value(m, "alliance", c) / 10.0 }
            if (sc > bestScore) { bestScore = sc; best = c }
        }
        val c = best ?: return
        if (c == fx.playerTag) {
            val ok = dip.acceptsFaction(c, leader).ok || dip.factionDesire(c, leader).first > -60.0
            if (ok && mayAskPlayer("invite", leader)) { askedPlayerNow("invite", leader); dip.addOffer("invite", leader, c, null, 0, false); count("invite_player"); log("$leader invites the player") }
            return
        }
        if (dip.invite(leader, c).ok) { count("invite"); log("$leader invited $c to its faction") }
    }

    private fun askToJoin(tag: String) {
        val host = fx.host ?: return
        if (!roll(tag, 2, 0.5)) return
        var best: Faction? = null; var bestScore = -1e9
        // the three factions of its own ideology (or the nearest) are looked at: asking every faction was the most expensive thing the AI did
        val g = dip.group(tag)
        val lim = fx.tension.joinFactionLimit(tag, host.atWar(tag))
        if (fx.tension.fraction() + 1e-9 < lim) return
        val near = host.neighbours(tag)
        val cands = fx.factions.all().sortedWith(compareBy({ if (dip.group(it.leader) == g) 0 else 1 }, { if (it.members.any { m -> m in near }) 0 else 1 })).take(3)
        val wishes = allyWishes(tag)
        for (f in cands) {
            if (host.capitulated(f.leader)) continue
            // only a faction it wants to be in (alliance strategy either way) or one that fights its enemies
            if (f.members.none { it in wishes }) continue
            if (!dip.acceptsFaction(tag, f.leader).ok) continue
            // the leader also has to like the country enough to take it (same rule it applies to its invitations)
            val back = fx.opinions.opinion(f.leader, tag)
            if (back < -10.0) continue
            val sc = dip.factionDesire(tag, f.leader).first
            if (sc > bestScore) { bestScore = sc; best = f }
        }
        val f = best ?: return
        if (f.leader == fx.playerTag) {
            // the leader is the player: it decides in a dialog
            if (mayAskPlayer("request", tag)) { askedPlayerNow("request", tag); dip.addOffer("request", tag, f.leader, null, 0, false); count("request_player"); log("$tag asks to join the faction of the player") }
            return
        }
        fx.factions.add(f.leader, tag); fx.tension.factionJoined(tag); fx.changed()
        count("join"); log("$tag joined the faction of ${f.leader}")
    }

    // ------------------------------------------------------------------ guarantees
    /**
     * Guarantees follow the `protect` strategies (common/ai_strategy; a positive value, switched on by focuses and events such as the British guarantee of
     * Poland), most wanted first, paid with the usual cost. SIMPLIFIED: the PC AI also guarantees on its own where it sees a threat; this engine only
     * does what the data asks (the generic far-away guarantees it made before were not plausible).
     */
    private fun guarantee(tag: String) {
        val host = fx.host ?: return
        val cs = fx.state(tag)
        if (dip.guaranteesOf(tag).size >= MAX_GUARANTEES + (if (dip.fx.peace.rules.isMajor(tag)) 3 else 0)) return
        val cost = dip.guaranteeCost(tag)
        if (cs.pp < cost) return
        val liveSet = host.liveCountries()
        val wanted = fx.ai.targets(tag, "protect").entries.filter { it.value > 0.0 && it.key in liveSet }.sortedByDescending { it.value }
        for ((t, _) in wanted) {
            if (t == tag || host.capitulated(t) || fx.state(t).overlord != null || dip.isGuaranteedBy(t, tag)) continue
            if (!dip.canGuarantee(tag, t).ok) continue
            if (dip.guarantee(tag, t).ok) { count("guarantee"); log("$tag guaranteed $t") }
            return
        }
    }

    // ------------------------------------------------------------------ access and pacts
    private fun askAccess(tag: String) {
        val host = fx.host ?: return
        if (!host.atWar(tag)) return
        var asked = 0
        val enemies = host.enemies(tag)
        val mine = host.neighbours(tag)
        for (n in mine.sorted()) {
            if (asked >= 2) break
            if (n in enemies || host.capitulated(n) || (n to tag) in dip.access || n == tag) continue
            // only a country that lies between us and an enemy is worth asking
            if (enemies.none { e -> host.neighbours(e).contains(n) }) continue
            if (n == fx.playerTag) continue
            if (dip.requestAccess(tag, n).ok) { asked++; count("access"); log("$tag was given access by $n") }
        }
    }

    private fun offerNap(tag: String) {
        val host = fx.host ?: return
        if (host.atWar(tag) || !roll(tag, 4, 0.3)) return
        val cs = fx.state(tag)
        if (cs.pp < 5.0) return
        var best: String? = null; var bestOp = 10.0
        for (n in host.neighbours(tag).sorted()) {
            if (dip.hasNap(tag, n) || dip.hasTruce(tag, n) || host.capitulated(n) || fx.state(n).overlord != null || fx.factions.sameFaction(tag, n)) continue
            val op = fx.opinions.opinion(n, tag)
            if (op > bestOp) { bestOp = op; best = n }
        }
        val n = best ?: return
        if (n == fx.playerTag) {
            if (mayAskPlayer("nap", tag)) { askedPlayerNow("nap", tag); dip.addOffer("nap", tag, n, null, 0, false); count("nap_player"); log("$tag offers the player a non-aggression pact") }
            return
        }
        if (dip.proposeNap(tag, n).ok) { count("nap"); log("$tag signed a non-aggression pact with $n") }
    }

    // ------------------------------------------------------------------ save
    fun serialize(w: com.badlogic.gdx.utils.Json) {
        w.writeArrayStart("aiThink"); for ((k, v) in nextThink) { w.writeValue(k); w.writeValue(v) }; w.writeArrayEnd()
    }

    fun deserialize(v: com.badlogic.gdx.utils.JsonValue) {
        nextThink.clear()
        v.get("aiThink")?.let { a -> var i = 0; while (i + 1 < a.size) { nextThink[a.get(i).asString()] = a.get(i + 1).asLong(); i += 2 } }
    }

    companion object {
        const val PER_DAY = 6
        /** Game days before the same country puts the same question to the player again. Engine rule. */
        const val ASK_AGAIN_DAYS = 180L
        const val BUDGET_NANOS = 3_000_000L
        /** Political power an AI keeps back for focuses and decisions before it buys an advisor or a guarantee. */
        const val RESERVE_PP = 100.0
        const val MAX_GUARANTEES = 3
        /** World tension points a country must have generated to count as a source of tension for guarantees. */
        const val THREAT_SOURCE = 8.0
    }
}
