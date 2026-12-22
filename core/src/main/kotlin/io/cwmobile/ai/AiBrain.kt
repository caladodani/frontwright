package io.cwmobile.ai

import io.cwmobile.data.Triggers
import io.cwmobile.fx.FxWorld
import io.cwmobile.fx.Scope
import io.cwmobile.game.Tri
import io.cwmobile.script.Block

/** A strategy added by the script effect `add_ai_strategy` (a focus, event or decision reward). */
class AddedStrategy(val type: String, val id: String?, var value: Double)

/**
 * The AI strategy layer of the script world (common/ai_strategy, common/ai_strategy_plans), one per [FxWorld].
 *
 * Every country re-evaluates its strategies every [EVAL_DAYS] days (staggered by tag): a strategy turns on when its `allowed` and `enable` triggers
 * hold and its `abort` does not, and off when `abort` holds (or, with `abort_when_not_enabled`, when `enable` fails). The numbers of all active
 * strategies add up per (type, id) and are read through [value] / [targets] by the war planner, the focus choice, the diplomacy and the economy AI.
 *
 * SIMPLIFIED (engine, not the PC rules): a trigger this engine cannot evaluate keeps a strategy off (the PC knows them all); `is_historical_focus_on`
 * is true (the default game rule) and a game rule `option = DEFAULT` holds; evaluation is every few days, not every hour; values simply add up, the
 * PC combines some types (e.g. `role_ratio`) in its own way.
 */
class AiBrain(val fx: FxWorld) {
    init { AiTriggers(fx).install() }

    private val loaded: AiDataSet by lazy { AiDataLoader.load(fx.data.root) }
    private var override: AiDataSet? = null
    val data: AiDataSet get() = override ?: loaded

    /** Replaces the strategies and plans (tests build small synthetic sets); the caches are rebuilt. */
    fun useData(d: AiDataSet?) {
        override = d; candidates.clear(); planCandidates.clear(); indexed = false; index()
        sums.clear(); active.clear(); plan.clear(); plansEnabled.clear(); nextEval.clear()
    }

    /** Strategy names that apply to each country (by the `allowed` tag test), built once per country. */
    private val candidates = HashMap<String, List<AiStrategyDef>>()
    private val planCandidates = HashMap<String, List<AiPlanDef>>()

    /** Active strategy names per country (saved). */
    val active = HashMap<String, LinkedHashSet<String>>()
    /** Active plan name per country (saved). */
    val plan = HashMap<String, String>()
    /** Every enabled plan per country (saved with [plan]). */
    val plansEnabled = HashMap<String, List<String>>()
    /** `add_ai_strategy` additions per country (saved). */
    val added = HashMap<String, ArrayList<AddedStrategy>>()

    private val nextEval = HashMap<String, Long>()
    private val sums = HashMap<String, Map<String, Double>>()
    private val sumStamp = HashMap<String, Int>()
    private val version = HashMap<String, Int>()
    private var planByName: Map<String, AiPlanDef> = emptyMap()
    private var strategyByName: Map<String, AiStrategyDef> = emptyMap()
    private var indexed = false
    private fun index() { if (!indexed) { indexed = true; planByName = data.plans.associateBy { it.name }; strategyByName = data.strategies.groupBy { it.name }.mapValues { it.value.last() } } }

    /** When set, nanoseconds spent per strategy name (tests). */
    var profile: HashMap<String, Long>? = null

    /** Counters for the performance log and the tests. */
    var evaluations = 0; private set
    var evalNanos = 0L; private set
    var activations = 0; private set

    fun reset() {
        active.clear(); plan.clear(); plansEnabled.clear(); added.clear(); nextEval.clear(); sums.clear(); sumStamp.clear(); version.clear()
    }

    private fun candidatesOf(tag: String): List<AiStrategyDef> = candidates.getOrPut(tag) { data.strategies.filter { Triggers.tagMatch(it.allowed, tag) != false } }
    private fun plansOf(tag: String): List<AiPlanDef> = planCandidates.getOrPut(tag) { data.plans.filter { Triggers.tagMatch(it.allowed, tag) != false } }

    /** An empty or missing `abort` never aborts (an empty block would evaluate as true). */
    private fun aborts(b: Block?, tag: String): Boolean = b != null && b.keyed().isNotEmpty() && fx.conditions.eval(b, Scope(tag)) == Tri.TRUE

    private fun holds(b: Block?, tag: String): Boolean = b == null || fx.conditions.eval(b, Scope(tag)) == Tri.TRUE

    // ------------------------------------------------------------------ evaluation

    /** Re-evaluate the strategies and the plan of [tag] now. Returns true when the active set changed. */
    fun evaluate(tag: String): Boolean {
        index()
        val t0 = System.nanoTime()
        evaluations++
        var changed = false
        val act = active.getOrPut(tag) { LinkedHashSet() }
        for (d in candidatesOf(tag)) {
            val td = if (profile != null) System.nanoTime() else 0L
            val on = d.name in act
            if (on) {
                val off = aborts(d.abort, tag) || (d.abortWhenNotEnabled && !holds(d.enable, tag))
                if (off) { act.remove(d.name); changed = true }
            } else if (holds(d.allowed, tag) && d.enable != null && holds(d.enable, tag) && !aborts(d.abort, tag)) {
                act.add(d.name); changed = true; activations++
            }
            if (profile != null) profile!!.merge(d.name, System.nanoTime() - td, Long::plus)
        }
        // plans: every enabled plan adds its strategies; the focus order comes from the "main" plan, the one with a focus list and the highest weight
        // (a plan named after the country wins a tie, then the longer list)
        val enabled = ArrayList<AiPlanDef>()
        for (p in plansOf(tag)) {
            if (!holds(p.allowed, tag) || p.enable == null || !holds(p.enable, tag)) continue
            if (aborts(p.abort, tag)) continue
            enabled.add(p)
        }
        var best: AiPlanDef? = null; var bw = Double.NEGATIVE_INFINITY
        val cur = plan[tag]
        for (p in enabled) {
            if (p.focuses.isEmpty()) continue
            val w = weightOf(p.weight, tag) + (if (p.name == cur) 1e-6 else 0.0) + (if (p.name.startsWith(tag)) 1e-3 else 0.0) + p.focuses.size * 1e-9
            if (w > bw) { bw = w; best = p }
        }
        val names = enabled.map { it.name }
        if (plansEnabled[tag] != names) { if (names.isEmpty()) plansEnabled.remove(tag) else plansEnabled[tag] = names; changed = true }
        val newPlan = best?.name
        if (newPlan != cur) { if (newPlan == null) plan.remove(tag) else plan[tag] = newPlan; changed = true }
        if (changed) { version[tag] = (version[tag] ?: 0) + 1; sums.remove(tag) }
        evalNanos += System.nanoTime() - t0
        return changed
    }

    /** `weight = { factor = x modifier = { factor = y <triggers> } }`: x times every matching y (1 when absent). */
    fun weightOf(b: Block?, tag: String): Double {
        if (b == null) return 1.0
        var v = b.double("factor") ?: 1.0
        for (m in b.blocks("modifier")) {
            val cond = Block(m.entries.filter { it.key != "factor" && it.key != "add" && it.key != "tooltip" })
            if (cond.entries.isNotEmpty() && fx.conditions.eval(cond, Scope(tag)) != Tri.TRUE) continue
            m.double("factor")?.let { v *= it }
            m.double("add")?.let { v += it }
        }
        return v
    }

    /** Daily hook: a few countries per day, [EVAL_DAYS] days apart, within a time budget. */
    fun daily(live: Collection<String>, today: Long, budgetNanos: Long) {
        val t0 = System.nanoTime()
        for (tag in live) {
            if ((nextEval[tag] ?: Long.MIN_VALUE) > today) continue
            nextEval[tag] = today + EVAL_DAYS + (tag.hashCode() and 3)
            try { evaluate(tag) } catch (t: Throwable) { fx.warn("ai strategy $tag failed: $t") }
            if (io.cwmobile.military.SimClock.over(t0, budgetNanos)) break
        }
    }

    // ------------------------------------------------------------------ queries

    /** Bumped when the strategies of [tag] changed (caches key on it). */
    fun versionOf(tag: String): Int = version[tag] ?: 0

    private fun table(tag: String): Map<String, Double> {
        sums[tag]?.let { return it }
        index()
        val m = HashMap<String, Double>()
        fun add(type: String, id: String?, v: Double) { m.merge("$type|${id ?: ""}", v, Double::plus) }
        for (name in active[tag] ?: emptySet<String>()) strategyByName[name]?.entries?.forEach { add(it.type, it.id, it.value) }
        for (pn in plansEnabled[tag] ?: emptyList()) planByName[pn]?.entries?.forEach { e -> add(e.type, e.id, e.value) }
        added[tag]?.forEach { add(it.type, it.id, it.value) }
        sums[tag] = m
        return m
    }

    /** Sum of the values of the active entries of [type] for [id] (the target tag, equipment archetype, role...). */
    fun value(tag: String, type: String, id: String? = null): Double = table(tag)["$type|${id ?: ""}"] ?: 0.0

    /** id -> summed value of every active entry of [type]. */
    fun targets(tag: String, type: String): Map<String, Double> {
        val out = LinkedHashMap<String, Double>()
        val pre = "$type|"
        for ((k, v) in table(tag)) if (k.startsWith(pre)) out[k.substring(pre.length)] = v
        return out
    }

    /** Evaluates [tag] now when it never was (the focus choice needs its plan: without one it would pick by `ai_will_do` alone). */
    fun ensure(tag: String, today: Long) {
        if (nextEval.containsKey(tag)) return
        nextEval[tag] = today + EVAL_DAYS + (tag.hashCode() and 3)
        try { evaluate(tag) } catch (t: Throwable) { fx.warn("ai strategy $tag failed: $t") }
    }

    /** Names of the active strategies and plans of [tag] that hold an entry of [type] for [id] (for the log and the tests). */
    fun explain(tag: String, type: String, id: String?): List<String> {
        index()
        val out = ArrayList<String>()
        for (name in active[tag] ?: emptySet<String>()) if (strategyByName[name]?.entries?.any { it.type == type && it.id == id } == true) out.add(name)
        for (pn in plansEnabled[tag] ?: emptyList()) if (planByName[pn]?.entries?.any { it.type == type && it.id == id } == true) out.add(pn)
        if (added[tag]?.any { it.type == type && it.id == id } == true) out.add("add_ai_strategy")
        return out
    }

    fun isActive(tag: String, strategy: String) = active[tag]?.contains(strategy) == true

    /** The active plan of [tag], or null. */
    fun planOf(tag: String): AiPlanDef? { index(); return plan[tag]?.let { planByName[it] } }

    /** `add_ai_strategy`: adds [value] to (type, id). The PC keeps these until the game ends or they are removed by a matching negative one. */
    fun addStrategy(tag: String, type: String, id: String?, value: Double) {
        val l = added.getOrPut(tag) { ArrayList() }
        val e = l.firstOrNull { it.type == type && it.id == id }
        if (e != null) e.value = value else l.add(AddedStrategy(type, id, value))
        sums.remove(tag); version[tag] = (version[tag] ?: 0) + 1
    }

    // ------------------------------------------------------------------ save

    fun serialize(w: com.badlogic.gdx.utils.Json) {
        w.writeObjectStart("aiBrain")
        w.writeArrayStart("active"); for ((t, names) in active) { if (names.isEmpty()) continue; w.writeValue(t); w.writeValue(names.joinToString(",")) }; w.writeArrayEnd()
        w.writeArrayStart("plan"); for ((t, n) in plan) { w.writeValue(t); w.writeValue(n) }; w.writeArrayEnd()
        w.writeArrayStart("plans"); for ((t, l) in plansEnabled) { w.writeValue(t); w.writeValue(l.joinToString(",")) }; w.writeArrayEnd()
        w.writeArrayStart("added"); for ((t, l) in added) for (a in l) { w.writeValue(t); w.writeValue(a.type); w.writeValue(a.id ?: ""); w.writeValue(a.value) }; w.writeArrayEnd()
        extraSerialize?.invoke(w)
        w.writeObjectEnd()
    }

    /** Other AI parts (war planner, economy director) save into the same object. */
    var extraSerialize: ((com.badlogic.gdx.utils.Json) -> Unit)? = null
    var extraDeserialize: ((com.badlogic.gdx.utils.JsonValue) -> Unit)? = null

    fun deserialize(root: com.badlogic.gdx.utils.JsonValue) {
        reset()
        val v = root.get("aiBrain") ?: return
        v.get("active")?.let { a -> var i = 0; while (i + 1 < a.size) { active[a.get(i).asString()] = LinkedHashSet(a.get(i + 1).asString().split(',').filter { it.isNotEmpty() }); i += 2 } }
        v.get("plan")?.let { a -> var i = 0; while (i + 1 < a.size) { plan[a.get(i).asString()] = a.get(i + 1).asString(); i += 2 } }
        v.get("plans")?.let { a -> var i = 0; while (i + 1 < a.size) { plansEnabled[a.get(i).asString()] = a.get(i + 1).asString().split(',').filter { it.isNotEmpty() }; i += 2 } }
        v.get("added")?.let { a -> var i = 0; while (i + 3 < a.size) { added.getOrPut(a.get(i).asString()) { ArrayList() }.add(AddedStrategy(a.get(i + 1).asString(), a.get(i + 2).asString().ifEmpty { null }, a.get(i + 3).asDouble())); i += 4 } }
        extraDeserialize?.invoke(v)
        for (t in active.keys + plan.keys + plansEnabled.keys + added.keys) version[t] = (version[t] ?: 0) + 1
    }

    companion object {
        const val EVAL_DAYS = 5
    }
}
