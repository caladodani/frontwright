package io.cwmobile.ai

import io.cwmobile.data.DecisionDef
import io.cwmobile.data.Triggers
import io.cwmobile.fx.FxWorld
import io.cwmobile.fx.Scope
import io.cwmobile.game.Tri
import io.cwmobile.script.Block
import io.cwmobile.script.Scalar

/**
 * Decisions and missions of the AI countries (common/decisions). A big part of the scripted history of the PC game runs through them (the Japanese
 * political crisis, the Spanish and Chinese chains, the Iran operation...), so a country the player does not play has to use them.
 *
 *  - MISSIONS (`days_mission_timeout` / `activation`): turned on when their `activation` trigger holds (or by the effect `activate_mission`), they
 *    complete (`complete_effect`) when their `available` trigger holds and nothing hides it, are cancelled by `cancel_trigger` (`cancel_effect`),
 *    and run their `timeout_effect` when the days are over.
 *  - DECISIONS: an AI country takes one when its `allowed`, `visible` and `available` hold, it can pay the political power, it is not on cooldown or used
 *    up, and its `ai_will_do` is above 0. A decision without `ai_will_do` is never taken. Timed decisions (`days_remove`) end with `remove_effect`.
 *
 * SIMPLIFIED (engine, not the PC rules): each country looks every [CHECK_DAYS] days (staggered by tag), takes at most [MAX_PER_CHECK] decisions per look,
 * the weight of `ai_will_do` only has to be positive (the PC rolls with it), targeted decisions (`targets`) are not taken, and decision modifiers are
 * not applied (only the effects run).
 */
class AiDecisions(private val fx: FxWorld) {
    /** tag -> decision id -> epoch day it ends (timeout of a mission, `days_remove` of a decision). */
    val active = HashMap<String, LinkedHashMap<String, Long>>()
    /** "id|tag" of decisions and missions that are used up. */
    val once = HashSet<String>()
    /** "id|tag" -> epoch day it can be taken again. */
    val cooldown = HashMap<String, Long>()
    private val nextCheck = HashMap<String, Long>()
    private val candidatesByTag = HashMap<String, List<DecisionDef>>()
    /** Counters for the tests and the plausibility report. */
    var looks = 0; private set
    var lookNanos = 0L; private set
    var taken = 0; private set
    var missionsStarted = 0; private set
    var timeouts = 0; private set
    val takenByTag = HashMap<String, Int>()
    val takenById = HashMap<String, Int>()

    private val byId: Map<String, DecisionDef> by lazy { fx.data.decisions.decisions.associateBy { it.id } }

    fun reset() { resume.clear(); active.clear(); once.clear(); cooldown.clear(); nextCheck.clear(); taken = 0; missionsStarted = 0; timeouts = 0; takenByTag.clear(); takenById.clear() }

    fun isActive(tag: String, id: String) = active[tag]?.containsKey(id) == true

    private fun candidates(tag: String): List<DecisionDef> = candidatesByTag.getOrPut(tag) {
        fx.data.decisions.decisions.filter { d ->
            !d.targeted && (if (d.mission) d.raw?.block("activation").let { it != null && !neverTrue(it) } else d.raw?.has("ai_will_do") == true) && Triggers.tagMatch(d.allowed, tag) != false &&
                fx.data.decisions.categories[d.category].let { c -> c == null || Triggers.tagMatch(c.allowed, tag) != false }
        }
    }

    /** A trigger block that can never be true: `always = no`, also inside `hidden_trigger` / `AND` (those missions are started by an effect only). */
    private fun neverTrue(b: Block): Boolean {
        val keyed = b.keyed()
        if (keyed.isEmpty()) return false
        return keyed.any { n ->
            when (n.key) {
                "always" -> (n.value as? Scalar)?.asBool() == false
                "hidden_trigger", "AND" -> (n.value as? Block)?.let { neverTrue(it) } == true
                else -> false
            }
        }
    }

    private fun holds(b: Block?, tag: String): Boolean = b == null || fx.conditions.eval(b, Scope(tag)) == Tri.TRUE
    private fun fails(b: Block?, tag: String): Boolean = b != null && fx.conditions.eval(b, Scope(tag)) == Tri.FALSE

    private fun timeoutDays(raw: Block): Long {
        val v = raw.first("days_mission_timeout") as? Scalar
        return v?.asDouble()?.toLong() ?: DEFAULT_MISSION_DAYS
    }

    /** `activate_mission`: the mission starts for [tag] now (an AI country; the player's missions are the decision window's business). */
    fun activate(tag: String, id: String) {
        val d = byId[id] ?: return
        val raw = d.raw ?: return
        if (isActive(tag, id)) return
        active.getOrPut(tag) { LinkedHashMap() }[id] = fx.today + Math.max(1L, timeoutDays(raw))
        missionsStarted++
        fx.changed()
    }

    fun deactivate(tag: String, id: String) { if (active[tag]?.remove(id) != null) fx.changed() }

    /** Daily hook: the countries that are due look at their decisions and missions, within [budgetNanos]. */
    fun daily(live: Collection<String>, budgetNanos: Long) {
        val today = fx.today
        val t0 = System.nanoTime()
        if (live.isEmpty()) return
        val list = live as? List<String> ?: live.toList()
        var i = 0
        while (i < list.size) {
            val tag = list[(cursor + i++) % list.size]
            if ((nextCheck[tag] ?: Long.MIN_VALUE) > today) continue
            val tl = System.nanoTime()
            // a look that runs out of the budget goes on at the next call (the country stays due), so one country with hundreds of decisions does not take a frame
            val done = try { look(tag, t0 + budgetNanos) } catch (t: Throwable) { fx.warn("ai decisions $tag failed: $t"); resume.remove(tag); true }
            if (done) nextCheck[tag] = today + CHECK_DAYS + (tag.hashCode() and 1)
            looks++; lookNanos += System.nanoTime() - tl
            if (io.cwmobile.military.SimClock.over(t0, budgetNanos)) { if (!done) i--; break }
        }
        cursor = (cursor + i) % list.size
    }

    private var cursor = 0

    /** Where a look that ran out of time goes on: candidate index and the decisions taken so far in this look. */
    private class Resume(val at: Int, val taken: Int)
    private val resume = HashMap<String, Resume>()

    /** One look of [tag] at its missions and decisions (also the entry point of the tests). */
    fun look(tag: String) { while (!look(tag, Long.MAX_VALUE)) { } }

    /** Returns false when [deadline] (nanoTime) came before the look was over; the next call goes on. */
    fun look(tag: String, deadline: Long): Boolean {
        val today = fx.today
        val sc = Scope(tag)
        val cs = fx.state(tag)
        val rs = resume.remove(tag)
        // running ones first
        val act = active[tag]
        if (rs == null && act != null) for ((id, until) in act.entries.toList()) {
            val d = byId[id]
            if (d == null) { act.remove(id); continue }
            val raw = d.raw ?: continue
            if (d.mission) {
                val cancel = raw.block("cancel_trigger")
                if (cancel != null && holds(cancel, tag)) { act.remove(id); raw.block("cancel_effect")?.let { fx.effects.run(it, sc) }; fx.changed(); continue }
                if (completes(raw, tag)) { act.remove(id); once.add("$id|$tag"); raw.block("complete_effect")?.let { fx.effects.run(it, sc) }; fx.changed(); continue }
                if (until <= today) {
                    act.remove(id); timeouts++
                    if (raw.bool("fire_only_once") != false) once.add("$id|$tag")
                    raw.block("timeout_effect")?.let { fx.effects.run(it, sc) }; fx.changed(); continue
                }
                if (raw.bool("cancel_if_not_visible") == true && fails(d.visible, tag)) { act.remove(id); raw.block("cancel_effect")?.let { fx.effects.run(it, sc) }; fx.changed() }
            } else if (until <= today) {
                act.remove(id); raw.block("remove_effect")?.let { fx.effects.run(it, sc) }; cs.modsDirty = true; fx.changed()
            }
        }
        var takenNow = rs?.taken ?: 0
        val cands = candidates(tag)
        var ci = rs?.at ?: 0
        while (ci < cands.size) {
            if (!io.cwmobile.military.SimClock.frozen && System.nanoTime() > deadline && ci > (rs?.at ?: 0)) { resume[tag] = Resume(ci, takenNow); return false }
            val d = cands[ci++]
            val raw = d.raw ?: continue
            val key = "${d.id}|$tag"
            if (key in once || isActive(tag, d.id)) continue
            // the `allowed` of the decision's category (`is_literally_china = yes`...) restricts who sees its decisions; only a definite false excludes
            if (fails(fx.data.decisions.categories[d.category]?.allowed, tag)) continue
            if (d.mission) {
                // an `activation` trigger that holds starts the mission by itself
                val a = raw.block("activation") ?: continue
                if (!holds(a, tag) || fails(d.visible, tag)) continue
                activate(tag, d.id)
                continue
            }
            if (takenNow >= MAX_PER_CHECK) continue
            if ((cooldown[key] ?: Long.MIN_VALUE) > today) continue
            val will = raw.block("ai_will_do") ?: continue
            if (!holds(d.allowed, tag) || fails(d.visible, tag) || !holds(raw.block("available"), tag)) continue
            // `custom_cost_trigger` (command power, political power, equipment...) replaces the plain cost check of the data for the decisions that have it
            if (raw.block("custom_cost_trigger") != null && !holds(raw.block("custom_cost_trigger"), tag)) continue
            if (fx.aiWeightOf(will, tag) <= 0.0) continue
            if (cs.pp < d.cost) continue
            cs.pp -= d.cost
            if (raw.bool("fire_only_once") == true) once.add(key)
            // a decision that is neither used up nor timed can be taken again after its own `days_re_enable`, else after [MIN_RETAKE_DAYS] (engine rule: the PC AI
            // is limited by its political power and by `ai_will_do`, here a repeatable decision would be taken at every look)
            if (raw.bool("fire_only_once") != true) cooldown[key] = today + Math.max(MIN_RETAKE_DAYS, Math.max(raw.int("days_re_enable") ?: 0, d.days))
            if (d.days > 0) { active.getOrPut(tag) { LinkedHashMap() }[d.id] = today + d.days; cs.modsDirty = true }
            raw.block("complete_effect")?.let { fx.effects.run(it, sc) }
            fx.changed()
            taken++; takenNow++; takenByTag.merge(tag, 1, Int::plus); takenById.merge(d.id, 1, Int::plus)
            fx.warn("$tag takes decision ${d.id}")
        }
        return true
    }

    /** A mission completes by itself when its `available` holds; `hidden_trigger = { always = no }` and a missing block never complete. */
    private fun completes(raw: Block, tag: String): Boolean {
        val av = raw.block("available") ?: return false
        if (av.keyed().isEmpty()) return false
        return fx.conditions.eval(av, Scope(tag)) == Tri.TRUE
    }

    // ------------------------------------------------------------------ save
    fun serialize(w: com.badlogic.gdx.utils.Json) {
        w.writeArrayStart("aiDecActive"); for ((t, m) in active) for ((id, until) in m) { w.writeValue(t); w.writeValue(id); w.writeValue(until) }; w.writeArrayEnd()
        w.writeArrayStart("aiDecOnce"); for (k in once) w.writeValue(k); w.writeArrayEnd()
        w.writeArrayStart("aiDecCool"); for ((k, v) in cooldown) { w.writeValue(k); w.writeValue(v) }; w.writeArrayEnd()
    }

    fun deserialize(v: com.badlogic.gdx.utils.JsonValue) {
        reset()
        v.get("aiDecActive")?.let { a -> var i = 0; while (i + 2 < a.size) { active.getOrPut(a.get(i).asString()) { LinkedHashMap() }[a.get(i + 1).asString()] = a.get(i + 2).asLong(); i += 3 } }
        v.get("aiDecOnce")?.let { a -> for (e in a) once.add(e.asString()) }
        v.get("aiDecCool")?.let { a -> var i = 0; while (i + 1 < a.size) { cooldown[a.get(i).asString()] = a.get(i + 1).asLong(); i += 2 } }
    }

    companion object {
        const val CHECK_DAYS = 4
        const val MAX_PER_CHECK = 2
        const val DEFAULT_MISSION_DAYS = 30L
        const val MIN_RETAKE_DAYS = 90
    }
}
