package io.cwmobile.ai

import io.cwmobile.fx.FxWorld

/**
 * War making of the AI countries, driven by the strategies of [AiBrain] (common/ai_strategy): `conquer`, `antagonize` and `declare_war` values per target
 * country, plus war goals that a focus or event handed out (`create_wargoal`).
 *
 * Per country, about every [THINK_DAYS] days ([io.cwmobile.fx.AiDiplomacy] calls [think]):
 *  1. A country that HOLDS a war goal against a target declares the war when the strategies do not forbid it (`declare_war` sum for the target below 0
 *     forbids it) and the target side is not far stronger.
 *  2. Otherwise the target with the highest desire = `conquer` + `antagonize` + `declare_war` + `avoid_starting_wars` (all active strategies added) is
 *     justified when the desire is at least [JUSTIFY_AT] (a war goal takes days and political power, see Diplomacy.startJustify).
 *
 * SIMPLIFIED (engine heuristics, NOT the PC rules; the PC scores every diplomatic action and compares army strength on the fronts):
 *  - strength is the division count of a side (the country and its faction against the target, its faction, subjects and guarantors); a scripted war
 *    goal is declared up to [SCRIPTED_RATIO] times stronger opposition, a goal made by this planner up to [DESIRE_RATIO];
 *  - a country already fighting [BUSY_WARS] or more enemies starts nothing new on its own desire;
 *  - a minor member of a faction only starts a war its leader also wants (or already fights);
 *  - desire thresholds are this engine's numbers (the data values are 50..1000, see the strategy files).
 */
class AiWarPlanner(private val fx: FxWorld) {
    /** What the planner did, for tests and the plausibility report: "declared", "justify", "blocked_strength", "blocked_strategy". */
    val done = HashMap<String, Int>()
    private fun count(k: String) { done.merge(k, 1, Int::plus) }
    private fun log(msg: String) { fx.logger?.invoke("ai war: $msg") }

    fun reset() { done.clear() }

    /** Every live AI country thinks once (the monthly sweep and the tests). */
    fun sweep() {
        val host = fx.host ?: return
        for (t in host.liveCountries().sorted()) think(t)
    }

    /** Desire of [tag] to go to war with [target] from the active strategies; > 0 means it wants the war. */
    fun desire(tag: String, target: String): Double {
        val ai = fx.ai
        return ai.value(tag, "conquer", target) + ai.value(tag, "antagonize", target) + ai.value(tag, "declare_war", target) + ai.value(tag, "avoid_starting_wars")
    }

    /** Division count of [tag] and the countries that would fight with it (min 1). */
    private fun power(members: Collection<String>): Double {
        val host = fx.host ?: return 1.0
        var p = 0.0
        for (m in members) p += host.divisionCount(m)
        return Math.max(1.0, p)
    }

    private fun mySide(tag: String): Set<String> = LinkedHashSet<String>().also { it.add(tag); it.addAll(fx.factions.membersOf(tag)) }
    private fun theirSide(target: String): Set<String> = LinkedHashSet<String>().also { it.add(target); it.addAll(fx.defensiveHelpers(target)) }

    /** The strategies behind a desire (log text). */
    private fun why(tag: String, t: String): String = listOf("conquer", "antagonize", "declare_war").flatMap { ty -> fx.ai.explain(tag, ty, t).map { "$ty:$it" } }.joinToString()

    /** target side power / our side power. */
    fun ratio(tag: String, target: String): Double = power(theirSide(target)) / power(mySide(tag))

    fun think(tag: String) {
        val host = fx.host ?: return
        val dip = fx.dip
        if (tag == fx.playerTag) return
        val cs = fx.state(tag)
        if (!cs.exists || cs.overlord != null || host.capitulated(tag)) return
        val live = host.liveCountries()
        if (tag !in live) return
        // 1. a war goal in hand
        val held = (dip.goals.filter { it.actor == tag }.map { it.target } + cs.wargoals.map { it.target }).distinct()
        for (t in held) {
            if (t !in live) continue
            val dw = fx.ai.value(tag, "declare_war", t)
            if (dw < 0.0) { count("blocked_strategy"); continue }
            if (!dip.canDeclare(tag, t).ok) continue
            if (ratio(tag, t) > SCRIPTED_RATIO) { count("blocked_strength"); continue }
            if (dip.declareWar(tag, t).ok) { count("declared"); log("$tag declares war on $t with its war goal (declare_war $dw, ratio %.2f)".format(ratio(tag, t))); return }
        }
        // 2. a wish
        val enemies = host.enemies(tag).size
        val wishes = ArrayList<Pair<String, Double>>()
        for (id in (fx.ai.targets(tag, "conquer").keys + fx.ai.targets(tag, "antagonize").keys + fx.ai.targets(tag, "declare_war").keys).toSet()) {
            if (id !in live || id == tag) continue
            val d = desire(tag, id)
            if (d >= JUSTIFY_AT) wishes.add(id to d)
        }
        if (wishes.isEmpty()) return
        wishes.sortByDescending { it.second }
        // a minor member of a faction does not drag its leader into a war on its own: the leader has to want it too (or be at war with the target)
        val fac = fx.factions.factionOf(tag)
        val follower = fac != null && fac.leader != tag && !fx.peace.rules.isMajor(tag)
        for ((t, d) in wishes) {
            if (follower && !(host.atWarWith(fac!!.leader, t) || desire(fac.leader, t) >= JUSTIFY_AT)) { count("blocked_follower"); continue }
            if (enemies >= BUSY_WARS) { count("blocked_busy"); return }
            if (dip.hasWargoal(tag, t)) continue  // declared above, or waiting for the strength check
            if (dip.isJustifying(tag, t)) return
            if (dip.justifying.values.count { it.actor == tag } >= MAX_JUSTIFYING) return
            val c = dip.canDeclare(tag, t)
            if (!c.ok && !dip.canJustify(tag, t).ok) continue
            val r = ratio(tag, t)
            if (r > DESIRE_RATIO) { count("blocked_strength"); continue }
            // at war already: a declaration needs no goal
            if (c.ok) { if (dip.declareWar(tag, t).ok) { count("declared"); log("$tag declares war on $t (desire %.0f, ratio %.2f, from ${why(tag, t)})".format(d, r)) }; return }
            if (dip.startJustify(tag, t).ok) { count("justify"); log("$tag starts justifying a war goal against $t (desire %.0f, ratio %.2f, from ${why(tag, t)})".format(d, r)); return }
        }
    }

    companion object {
        /** Desire at which a country starts justifying a war goal (engine number). */
        const val JUSTIFY_AT = 50.0
        /** Strength of the other side / ours up to which a scripted war goal is declared, and a goal of this planner. */
        const val SCRIPTED_RATIO = 5.0
        const val DESIRE_RATIO = 1.6
        /** Enemies at which a country starts no war of its own. */
        const val BUSY_WARS = 2
        const val MAX_JUSTIFYING = 1
    }
}
