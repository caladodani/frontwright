package io.cwmobile.fx

import io.cwmobile.data.Defines
import java.util.Locale

/** One demand in a conference: [action] is take_states, puppet, liberate or force_government (state 0). [beneficiary] ends up owning the state. */
class PeaceBid(val taker: String, val state: Int, val action: String, val beneficiary: String, val cost: Double)

/** Why a peace action cannot be placed, or what it costs. */
class PeaceOption(val action: String, val beneficiary: String, val cost: Double, val ok: Boolean, val reason: String = "")

/**
 * One peace conference after a capitulation. [loser] is the capitulated country, [winners] the countries that were at war with it.
 * Each winner has a score pool: `PEACE_SCORE_SCALE_FACTOR` (1.35) times the worth of all the loser's states times its share of the war
 * contribution (provinces taken and damage dealt, tracked by the war simulation), after the PEACE_SCORE_RESET_LOW_SCORE rules drop winners
 * that did almost nothing. A demand costs the state's worth times the product of the scripted cost modifiers (common/peace_conference).
 */
class Conference(val id: Int, val loser: String, val winners: List<String>, val startDay: Long) {
    val share = LinkedHashMap<String, Double>()
    val score = LinkedHashMap<String, Double>()
    val total = HashMap<String, Double>()
    /** The loser's states when the conference opened, with the owner that gave them up. */
    val states = ArrayList<Int>()
    val worth = HashMap<Int, Double>()
    val bids = ArrayList<PeaceBid>()
    val submitted = LinkedHashSet<String>()
    var resolved = false
    /** Result lines once resolved (shown to the player): "GER takes 5 states" ... */
    val result = ArrayList<String>()
    /** Costs by (taker, state, action); cleared whenever the demands change (a puppet demand can change the cost of another through `pc_is_puppeted`). */
    val costCache = HashMap<String, Double>()

    fun isPuppeted(tag: String) = bids.any { it.action == "puppet" && it.beneficiary == tag }
    fun overlordOf(tag: String): String? = bids.firstOrNull { it.action == "puppet" && it.beneficiary == tag }?.taker
    fun originalOwner(state: Int): String? = if (state in states) loser else null
    fun fought(a: String, b: String) = (a == loser && b in winners) || (b == loser && a in winners)
    /** The stackable and the whole-country actions do not own a state: only take, puppet and liberate do. */
    private fun owns(b: PeaceBid) = b.action != "force_government" && b.action != "demilitarize"
    fun claimed(state: Int) = bids.any { it.state == state && owns(it) }
    fun bidOn(state: Int) = bids.firstOrNull { it.state == state && owns(it) }
    fun demilBid(state: Int) = bids.firstOrNull { it.state == state && it.action == "demilitarize" }
    fun spent(tag: String) = bids.filter { it.taker == tag }.sumOf { it.cost }
    fun remaining(tag: String) = (score[tag] ?: 0.0) - spent(tag)
}

/**
 * Peace conferences, data driven. Opens on a capitulation, gives each winner a score pool, lets the player pick demands (the window) and
 * the AI winners pick by scored rules, then applies the result: states change owner, puppets and liberated countries appear, the loser keeps
 * what nobody took, a truce follows, world tension and opinions move.
 *
 * SIMPLIFIED (not the PC rules; also listed in the README):
 *  - one round only: the PC hands out the score over five turns (PEACE_SCORE_DISTRIBUTION) and resolves contested demands by bidding;
 *    here a winner has all its score at once, the player's demands go first and the AI winners then pick in order of score, so there are no contests;
 *  - action types: take_states, puppet, liberate and force_government; demilitarised zones, war reparations, resource rights, dismantled industry and
 *    navy transfers are not simulated;
 *  - the worth of a state is this engine's number (2 + 1.5 per factory or dockyard + 0.3 per victory point + manpower / 100 000); only ratios matter;
 *  - the base costs BASE_PEACE_TAKE_UNCONTROLLED_STATE_FACTOR (x10 for a state the taker does not control) and BASE_PEACE_TAKE_FACTION_CONTROLLED_STATE_FACTOR
 *    (read as x1.5 for a state only a faction partner controls) are applied; compliance, influence by distance, uncontested bid growth and
 *    capitulation percentage are not;
 *  - a puppet demand puts the state under a releasable country (one that has a core there and no land) or, without one, leaves it to the loser
 *    which becomes the winner's puppet; liberate needs such a country; force_government changes the loser's ruling ideology group;
 *  - the AI wants a state when the scripted ai_peace desires plus this engine's rule (+100 own core, +50 controlled by the taker, +20 next to its land) are above zero.
 */
class PeaceConferences(private val fx: FxWorld) {
    val rules = PeaceRules(fx)
    val active = ArrayList<Conference>()
    /** Resolved conferences, newest last (the window of the player shows the last one involving it). */
    val history = ArrayList<Conference>()
    private var nextId = 1
    /** True (the game): a conference with the player among the winners waits for his demands. False: the AI picks for everybody at once (tests, headless runs). */
    var holdForPlayer = true
    /** Bumped on every change a window shows. */
    var version = 0; private set

    private fun def(name: String, d: Double) = Defines.number(fx.data.root, name, d)
    private fun name(tag: String) = fx.data.countryName(tag)

    fun reset() { active.clear(); history.clear(); nextId = 1; version++ }

    // ------------------------------------------------------------------ worth and cost
    fun stateWorth(st: Int): Double {
        val d = fx.data.states[st] ?: return 1.0
        val snap = d.at(fx.scenarioDate())
        val b = snap.buildings
        val fac = (b["industrial_complex"] ?: 0) + (b["arms_factory"] ?: 0) + (b["dockyard"] ?: 0)
        return 2.0 + fac * 1.5 + snap.victoryPoints.values.sum() * 0.3 + d.manpower / 100_000.0
    }

    /** Country that could be freed on [state]: has a core there, owns no land, is not the loser or the taker. */
    fun releasable(c: Conference, state: Int, taker: String): String? {
        val cores = fx.data.states[state]?.at(fx.scenarioDate())?.cores ?: return null
        val live = fx.host?.liveCountries() ?: emptySet()
        return cores.firstOrNull { it != c.loser && it != taker && it !in live && fx.data.countries.containsKey(it) }
    }

    /** Cost of [action] on [state] for [taker]; the context follows the documentation (negotiator = taker). */
    fun cost(c: Conference, taker: String, state: Int, action: String): Double =
        c.costCache.getOrPut("$taker|$state|$action") { costUncached(c, taker, state, action) }

    private fun costUncached(c: Conference, taker: String, state: Int, action: String): Double {
        val ctx = PcContext(taker, taker, c.loser, state, c)
        val w = c.worth.getOrPut(state) { stateWorth(state) }
        val base = when (action) {
            "puppet" -> def("BASE_PEACE_PUPPET_FACTOR", 100.0) / 100.0
            "liberate" -> def("BASE_PEACE_LIBERATE_FACTOR", 100.0) / 100.0
            else -> 1.0
        }
        var f = 1.0
        val ctl = fx.host?.stateController(state)
        if (action == "take_states") {
            if (ctl != taker) f *= if (ctl != null && fx.factions.sameFaction(ctl, taker) && ctl != c.loser) 1.0 + def("BASE_PEACE_TAKE_FACTION_CONTROLLED_STATE_FACTOR", 0.5) else def("BASE_PEACE_TAKE_UNCONTROLLED_STATE_FACTOR", 10.0)
        }
        return Math.min(def("PEACE_ACTION_MAX_COST", 9999.0), w * base * f * rules.costFactor(ctx, if (action == "force_government") "force_government" else action))
    }

    fun forceGovernmentCost(c: Conference, taker: String): Double =
        Math.min(def("PEACE_ACTION_MAX_COST", 9999.0), def("BASE_PEACE_FORCE_GOVERNMENT_COST", 100.0) * rules.costFactor(PcContext(taker, taker, c.loser, null, c), "force_government"))

    private fun rule(taker: String, r: String, d: Boolean) = fx.dip.rule(taker, r, d)

    /** The actions [taker] may place on [state] now, each with its cost or the reason it is closed. */
    fun options(c: Conference, taker: String, state: Int): List<PeaceOption> {
        val out = ArrayList<PeaceOption>()
        if (c.resolved) return out
        val claimed = c.bidOn(state)
        val rem = c.remaining(taker)
        fun add(action: String, ben: String, extraBlock: String? = null) {
            val cost = cost(c, taker, state, action)
            val why = extraBlock ?: when {
                claimed != null -> "Already demanded by ${name(claimed.taker)}."
                cost > rem + 1e-9 -> "Costs %.1f, you have %.1f score left.".format(Locale.US, cost, rem)
                else -> ""
            }
            out.add(PeaceOption(action, ben, cost, why.isEmpty(), why))
        }
        add("take_states", taker)
        val rel = releasable(c, state, taker)
        add("liberate", rel ?: "", if (rel == null) "No country with a core here can be freed." else null)
        val pb = if (!rule(taker, "can_puppet", true)) "Your ideology does not puppet." else null
        add("puppet", rel ?: c.loser, pb)
        // stackable: a demilitarised zone on the state (whoever ends up owning it), PEACE_COST_FACTOR_STACK_DEMILITARIZED_ZONE of its worth
        val dz = c.demilBid(state)
        val dcost = (c.worth[state] ?: stateWorth(state)) * def("PEACE_COST_FACTOR_STACK_DEMILITARIZED_ZONE", 0.25)
        val dwhy = when {
            dz != null -> "Already a demilitarised zone demand (${name(dz.taker)})."
            fx.dip.isDemilitarized(state) -> "Already a demilitarised zone."
            dcost > rem + 1e-9 -> "Costs %.1f, you have %.1f score left.".format(Locale.US, dcost, rem)
            else -> ""
        }
        out.add(PeaceOption("demilitarize", taker, dcost, dwhy.isEmpty(), dwhy))
        return out
    }

    // ------------------------------------------------------------------ opening
    /**
     * Open a conference for [loser] with the winners and their raw contributions to the war. Returns it. When the player is not a winner the
     * conference is resolved at once by the AI.
     */
    fun open(loser: String, winnersRaw: Map<String, Double>, onHold: (Conference) -> Boolean = { false }): Conference {
        // a subject's contribution counts for its overlord and subjects of the loser's enemies do not sit at the table alone
        val merged = LinkedHashMap<String, Double>()
        for ((w, v) in winnersRaw) { val o = fx.state(w).overlord; val key = if (o != null && o in winnersRaw.keys) o else w; merged.merge(key, v, Double::plus) }
        val c = Conference(nextId++, loser, merged.keys.toList(), fx.today)
        // states and worth
        val host = fx.host
        for (st in host?.ownedStates(loser) ?: emptyList()) { c.states.add(st); c.worth[st] = stateWorth(st) }
        c.states.sort()
        val pool = c.worth.values.sum() * def("PEACE_SCORE_SCALE_FACTOR", 1.35)
        // shares: winners under PEACE_SCORE_RESET_LOW_SCORE_THRESHOLD give theirs to the others (unless nobody reaches the minimum)
        val sum = merged.values.sum()
        var shares = LinkedHashMap<String, Double>()
        for ((w, v) in merged) shares[w] = if (sum > 1e-9) v / sum else 1.0 / merged.size
        val low = def("PEACE_SCORE_RESET_LOW_SCORE_THRESHOLD", 0.05)
        if (shares.values.any { it >= def("PEACE_SCORE_RESET_LOW_SCORE_MINIMUM_FOR_RECEIVER", 0.1) }) {
            val keep = shares.filter { it.value >= low }
            val ks = keep.values.sum()
            if (ks > 1e-9) shares = LinkedHashMap(keep.mapValues { it.value / ks })
            for (w in c.winners) if (w !in shares) shares[w] = 0.0
        }
        c.share.putAll(shares)
        for (w in c.winners) { val s = pool * (shares[w] ?: 0.0); c.score[w] = s; c.total[w] = s }
        active.add(c)
        version++
        fx.logger?.invoke("peace: conference for ${name(loser)}, winners " + c.winners.joinToString { "${it} %.0f%% (%.1f)".format(Locale.US, (c.share[it] ?: 0.0) * 100, c.score[it] ?: 0.0) } + ", ${c.states.size} states, pool %.1f".format(Locale.US, pool))
        if (!onHold(c)) resolve(c)
        return c
    }

    /** Player-involved conferences wait for [submit]; this tells whether [tag] sits at an unresolved one. */
    fun pendingFor(tag: String): Conference? = active.firstOrNull { !it.resolved && tag in it.winners }

    // ------------------------------------------------------------------ player demands
    fun place(c: Conference, taker: String, state: Int, action: String): Check {
        if (c.resolved) return Check(false, "The conference is over.")
        if (taker !in c.winners) return Check(false, "${name(taker)} is not a winner.")
        if (state !in c.states) return Check(false, "That state does not belong to ${name(c.loser)}.")
        val o = options(c, taker, state).firstOrNull { it.action == action } ?: return Check(false, "Unknown action.")
        if (!o.ok) return Check(false, o.reason)
        c.bids.add(PeaceBid(taker, state, action, o.beneficiary.ifEmpty { taker }, o.cost))
        c.costCache.clear()
        version++
        return Check(true, "", o.cost)
    }

    fun placeForceGovernment(c: Conference, taker: String): Check {
        if (c.resolved) return Check(false, "The conference is over.")
        if (!rule(taker, "can_force_government", false)) return Check(false, "Your ideology does not force a government.")
        if (c.bids.any { it.action == "force_government" }) return Check(false, "A government is already being forced.")
        val cost = forceGovernmentCost(c, taker)
        if (cost > c.remaining(taker) + 1e-9) return Check(false, "Costs %.1f, you have %.1f score left.".format(Locale.US, cost, c.remaining(taker)))
        c.bids.add(PeaceBid(taker, 0, "force_government", taker, cost))
        c.costCache.clear()
        version++
        return Check(true, "", cost)
    }

    /** Withdraw the demands of [taker] on [state]; with [action] only that kind (the stackable zone is separate from the take). */
    fun withdraw(c: Conference, taker: String, state: Int, action: String? = null): Boolean {
        val r = c.bids.removeAll { it.taker == taker && it.state == state && !c.resolved && (action == null || it.action == action) }
        if (r) { c.costCache.clear(); version++ }
        return r
    }

    fun reset(c: Conference, taker: String) { c.bids.removeAll { it.taker == taker }; c.costCache.clear(); version++ }

    /** The player is done: the AI winners pick, the result is applied. */
    fun submit(c: Conference, taker: String) { c.submitted.add(taker); resolve(c) }

    // ------------------------------------------------------------------ AI
    /** Demand value of the AI: scripted desires plus this engine's rule, for [action] on [state]. */
    fun desire(c: Conference, w: String, state: Int, action: String): Double {
        val ctx = PcContext(w, w, c.loser, state, c)
        var d = rules.aiDesire(ctx, action)
        if (action == "take_states") {
            val snap = fx.data.states[state]?.at(fx.scenarioDate())
            if (snap != null && w in snap.cores) d += 100.0
            if (fx.host?.stateController(state) == w) d += 50.0
            if (fx.host?.neighbours(w)?.contains(c.loser) == true) d += 20.0
        }
        return d
    }

    /** The AI winner [w] places demands greedily by desire per cost until its score runs out. */
    fun aiBid(c: Conference, w: String) {
        class Cand(val st: Int, val action: String, val ben: String, val cost: Double, val ratio: Double)
        val cands = ArrayList<Cand>()
        val democratic = fx.dip.group(w) == "democratic"
        for (st in c.states) {
            if (c.claimed(st)) continue
            val take = desire(c, w, st, "take_states")
            val rel = releasable(c, st, w)
            var action = "take_states"; var dv = take; var ben = w
            if (rel != null) {
                val lib = rules.aiDesire(PcContext(w, w, c.loser, st, c), "liberate") + (if (democratic) 40.0 else 0.0)
                if (lib > dv) { action = "liberate"; dv = lib; ben = rel }
            }
            if (rule(w, "can_puppet", true)) {
                val pv = rules.aiDesire(PcContext(w, w, c.loser, st, c), "puppet")
                if (pv > dv) { action = "puppet"; dv = pv; ben = rel ?: c.loser }
            }
            if (dv <= 0.0) continue
            val cost = cost(c, w, st, action)
            cands.add(Cand(st, action, ben, cost, dv / Math.max(0.1, cost)))
        }
        cands.sortWith(compareByDescending<Cand> { it.ratio }.thenBy { it.st })
        for (cd in cands) {
            if (c.claimed(cd.st)) continue
            if (cd.cost > c.remaining(w) + 1e-9) continue
            c.bids.add(PeaceBid(w, cd.st, cd.action, cd.ben, cd.cost))
        }
        // a forced government when a scripted desire asks for it and the score is there
        if (rule(w, "can_force_government", false) && c.bids.none { it.action == "force_government" }) {
            val fgCost = forceGovernmentCost(c, w)
            val fg = rules.aiDesire(PcContext(w, w, c.loser, null, c), "force_government")
            if (fg > 0.0 && fgCost <= c.remaining(w)) c.bids.add(PeaceBid(w, 0, "force_government", w, fgCost))
        }
    }

    // ------------------------------------------------------------------ resolution
    fun resolve(c: Conference) {
        if (c.resolved) return
        // AI winners pick, biggest score first; the player's demands (placed earlier) are already in
        for (w in c.winners.sortedByDescending { c.score[it] ?: 0.0 }) {
            if (w in c.submitted) continue
            aiBid(c, w)
        }
        apply(c)
    }

    private fun apply(c: Conference) {
        c.resolved = true
        val transfers = LinkedHashMap<Int, String>()
        val taken = HashMap<String, Int>()
        // a state that changed hands while the conference waited (an event, an annexation) is no longer the loser's to give
        val gone = c.states.filter { st -> fx.host?.stateOwner(st)?.let { it != c.loser } == true }.toSet()
        c.bids.removeAll { it.state in gone && it.action != "force_government" }
        val forced = ArrayList<PeaceBid>()
        for (b in c.bids) {
            when (b.action) {
                "force_government" -> forced.add(b)
                "demilitarize" -> {
                    fx.dip.demilitarize(b.state, def("PEACE_TIMED_EFFECT_LENGTH_DEMILITARIZED_ZONE", 1825.0).toInt())
                    fx.tension.add(b.taker, "demilitarize:${b.state}", def("TENSION_DEMILITARIZE_ZONE", -0.5) * fx.tension.timeScale(), kind = "demil")
                }
                else -> {
                    transfers[b.state] = b.beneficiary
                    taken.merge(b.taker, 1, Int::plus)
                    when (b.action) {
                        "take_states" -> {
                            val core = b.taker in (fx.data.states[b.state]?.at(fx.scenarioDate())?.cores ?: emptyList())
                            fx.tension.stateTaken(b.taker, b.state, core, false)
                        }
                        "puppet" -> {
                            if (b.beneficiary != b.taker && fx.state(b.beneficiary).overlord == null) {
                                fx.state(b.beneficiary).overlord = b.taker; fx.factions.setOverlord(b.beneficiary, b.taker)
                                fx.opinions.add(b.beneficiary, b.taker, "puppet_opinion")
                            }
                        }
                        "liberate" -> { fx.tension.liberated(b.taker); fx.opinions.add(b.beneficiary, b.taker, "our_liberators") }
                    }
                }
            }
        }
        // a forced government only matters while the loser still has a state left
        for (b in forced) { val g = fx.dip.ruling(b.taker); if (g != null && c.states.any { it !in transfers && it !in gone }) fx.dip.setRuling(c.loser, g) }
        // result text: per taker
        for (t in c.bids.map { it.taker }.distinct().filter { x -> c.bids.any { it.taker == x && it.action != "force_government" } }) {
            val acts = c.bids.filter { it.taker == t && it.action != "force_government" }.groupBy { it.action }.map { (a, l) -> "${l.size} ${a.replace('_', ' ')}" }.joinToString(", ")
            c.result.add("${name(t)}: $acts")
        }
        if (c.bids.any { it.action == "force_government" }) c.result.add("${name(c.loser)} has a new government")
        val kept = c.states.count { it !in transfers && it !in gone }
        c.result.add("${name(c.loser)} keeps $kept of ${c.states.size - gone.size} states")
        fx.host?.settlePeace(c.loser, c.winners, transfers)
        // the beneficiaries are countries now
        for (b in c.bids) if (b.beneficiary.isNotEmpty() && b.action != "force_government") { fx.state(b.beneficiary).exists = true }
        // truce between every winner and the loser, and with what the loser became
        for (w in c.winners) fx.dip.addTruce(w, c.loser)
        for (b in c.bids) if (b.action == "liberate" || b.action == "puppet") for (w in c.winners) if (w != b.beneficiary) fx.dip.addTruce(w, b.beneficiary)
        // opinion: the loser has no love for those that took its land
        for ((t, _) in taken) fx.opinions.add(c.loser, t, "unilateral_war", days = 730)
        active.remove(c); history.add(c)
        while (history.size > 12) history.removeAt(0)
        version++; fx.changed()
        val line = "Peace conference for ${name(c.loser)}: " + c.result.joinToString("; ")
        fx.logger?.invoke("peace: $line")
        if (fx.playerTag == c.loser || fx.playerTag in c.winners) fx.onNews?.invoke(line)
    }

    // ------------------------------------------------------------------ save
    fun serialize(w: com.badlogic.gdx.utils.Json) {
        w.writeArrayStart("conferences")
        for (c in active) {
            w.writeObjectStart()
            w.writeValue("id", c.id); w.writeValue("loser", c.loser); w.writeValue("day", c.startDay)
            w.writeArrayStart("winners"); for (x in c.winners) w.writeValue(x); w.writeArrayEnd()
            w.writeArrayStart("share"); for (x in c.winners) w.writeValue(c.share[x] ?: 0.0); w.writeArrayEnd()
            w.writeArrayStart("score"); for (x in c.winners) w.writeValue(c.score[x] ?: 0.0); w.writeArrayEnd()
            w.writeArrayStart("states"); for (x in c.states) w.writeValue(x); w.writeArrayEnd()
            w.writeArrayStart("bids"); for (b in c.bids) { w.writeObjectStart(); w.writeValue("t", b.taker); w.writeValue("s", b.state); w.writeValue("a", b.action); w.writeValue("b", b.beneficiary); w.writeValue("c", b.cost); w.writeObjectEnd() }; w.writeArrayEnd()
            w.writeObjectEnd()
        }
        w.writeArrayEnd()
        w.writeValue("nextConf", nextId)
    }

    fun deserialize(v: com.badlogic.gdx.utils.JsonValue?) {
        reset()
        nextId = v?.getInt("nextConf", 1) ?: 1
        v?.get("conferences")?.forEach { j ->
            val winners = j.get("winners").map { it.asString() }
            val c = Conference(j.getInt("id"), j.getString("loser"), winners, j.getLong("day"))
            val sh = j.get("share").map { it.asDouble() }; val sc = j.get("score").map { it.asDouble() }
            winners.forEachIndexed { i, w -> c.share[w] = sh.getOrElse(i) { 0.0 }; c.score[w] = sc.getOrElse(i) { 0.0 }; c.total[w] = sc.getOrElse(i) { 0.0 } }
            j.get("states").forEach { c.states.add(it.asInt()); c.worth[it.asInt()] = stateWorth(it.asInt()) }
            j.get("bids")?.forEach { b -> c.bids.add(PeaceBid(b.getString("t"), b.getInt("s"), b.getString("a"), b.getString("b"), b.getDouble("c"))) }
            active.add(c)
        }
        version++
    }
}
