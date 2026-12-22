package io.cwmobile.fx

import com.badlogic.gdx.utils.JsonValue
import io.cwmobile.data.DecisionDef
import io.cwmobile.game.Tri
import io.cwmobile.script.Block
import io.cwmobile.script.Scalar

/** What a country has done with decisions: the ones running with a timer, the ones that can be taken once only, the cooldowns. The player's lives in [FxWorld]. */
class DecState(val active: LinkedHashMap<String, ActiveDecision> = LinkedHashMap(), val once: LinkedHashSet<String> = LinkedHashSet(), val cooldown: HashMap<String, Long> = HashMap())

/** A running mission (or targeted mission, key `id|C:TAG`): ends at epoch day [until] (Long.MAX_VALUE = no timeout), started on [start]. */
class MissionRun(val id: String, var until: Long, val start: Long) {
    val defId: String get() = id.substringBefore('|')
    val target: Ref? get() = if ('|' in id) Ref.decode(id.substringAfter('|')) else null
}

class MissionState { val active = LinkedHashMap<String, MissionRun>(); val done = LinkedHashSet<String>() }

/**
 * Decisions, targeted decisions and missions for every country. The player's state is kept in [FxWorld.active], [FxWorld.decisionOnce] and
 * [FxWorld.decisionCooldown] (the save and the panel read them there); AI countries keep theirs here.
 *
 * Rules (from `common/decisions/_documentation.md` of the install and the PC game's behaviour as far as it is written down):
 *  - `allowed` is checked for a country once; `visible` and `available` when asked; a targeted decision (`targets`, `target_array`, `state_target`)
 *    makes one entry per target that passes `target_root_trigger` / `target_trigger`, with FROM = the target (a country or a state);
 *  - taking a decision pays `cost`, runs `complete_effect`; with `days_remove` it stays active with its `modifier` and runs `remove_effect` at the end
 *    or when `remove_trigger` holds; `cancel_trigger` ends it without an effect; `fire_only_once` and `days_re_enable` are honoured;
 *  - a mission becomes active through `activate_mission` or when its `activation` trigger holds (checked every 10 days for the countries that can have it),
 *    runs `days_mission_timeout` days (`add_days_mission_timeout` adds days), ends silently when `cancel_trigger` holds, runs `timeout_effect` when the time is
 *    up, and runs `complete_effect` when `available` holds: at once for a mission that is not `selectable_mission`, on a click (or by the AI) for one that is.
 *
 * SIMPLIFICATIONS (not the PC rules, listed in the README): `targeted_modifier` is not applied; `custom_cost_trigger`/`custom_cost_text` are ignored
 * (the cost is `cost`, which may be a variable); `on_map_mode` and the map locators are not drawn; the mission rule above about non-selectable missions
 * is the engine's reading of the wiki, not something the install's files state; AI countries take at most one decision every 10 days from the
 * `ai_will_do` weights (weight > 0, picked with probability proportional to the weight) and never take targeted decisions or select missions.
 */
class DecisionEngine(private val fx: FxWorld) : Persist {
    override val key = "dec"
    private val data get() = fx.data

    private val aiStates = HashMap<String, DecState>()
    private val missionStates = HashMap<String, MissionState>()

    fun state(tag: String): DecState = if (tag == fx.playerTag) playerState else aiStates.getOrPut(tag) { DecState() }
    private val playerState by lazy { DecState(fx.active, fx.decisionOnce, fx.decisionCooldown) }
    fun missions(tag: String): MissionState = missionStates.getOrPut(tag) { MissionState() }

    private val baseById: Map<String, DecisionDef> by lazy { data.decisions.decisions.associateBy { it.id } }
    /** Definitions that are not in the data (tests make small ones); they take part in everything below. */
    val testDefs = HashMap<String, DecisionDef>()
    val byId: Map<String, DecisionDef> get() = if (testDefs.isEmpty()) baseById else baseById + testDefs

    /** A decision or mission definition built from a block (for tests). */
    fun synth(id: String, raw: Block, category: String = "test_category"): DecisionDef =
        DecisionDef(id, category, null, 0, raw.int("cost") ?: 0, raw.int("days_remove") ?: 0, raw.block("allowed"), raw.block("visible"), raw.has("targets") || raw.has("target_array"),
            raw.has("days_mission_timeout") || raw.has("activation"), raw)

    /** Non-mission decisions the country could ever have (`allowed` not false), cached. */
    private val candidateCache = java.util.concurrent.ConcurrentHashMap<String, List<DecisionDef>>()
    private val missionCandidateCache = java.util.concurrent.ConcurrentHashMap<String, List<DecisionDef>>()
    private val aiCandidateCache = java.util.concurrent.ConcurrentHashMap<String, List<DecisionDef>>()

    /** Builds the candidate lists of [tag] (the preload thread does this for every country so that the first days of a game do not pay for it). */
    fun warm(tag: String) { candidates(tag); missionCandidates(tag); aiCandidates(tag) }

    /** The decisions the AI of [tag] may take: they have an `ai_will_do` and are not targeted. */
    fun aiCandidates(tag: String): List<DecisionDef> {
        val base = aiCandidateCache.getOrPut(tag) { candidates(tag).filter { it.id !in testDefs && it.raw?.block("ai_will_do") != null && !it.targeted && !it.raw.has("target_trigger") && !it.raw.has("state_target") } }
        return if (testDefs.isEmpty()) base else base + testDefs.values.filter { !it.mission && it.raw?.block("ai_will_do") != null && !it.targeted }
    }

    private fun allowedFor(tag: String, d: DecisionDef): Boolean {
        val sc = Scope(tag)
        val c = data.decisions.categories[d.category]
        if (c != null && fx.conditions.eval(c.allowed, sc) == Tri.FALSE) return false
        return fx.conditions.eval(d.allowed, sc) != Tri.FALSE
    }

    fun candidates(tag: String): List<DecisionDef> {
        val base = candidateCache.getOrPut(tag) {
            val tc = System.nanoTime()
            try { data.decisions.decisions.filter { !it.mission && !it.id.contains("debug", true) && io.cwmobile.data.Triggers.tagMatch(it.allowed, tag) != false && allowedFor(tag, it) } } finally { fx.prof.merge("dec.cand", System.nanoTime() - tc, Long::plus) }
        }
        return if (testDefs.isEmpty()) base else base + testDefs.values.filter { !it.mission }
    }

    fun missionCandidates(tag: String): List<DecisionDef> {
        val base = missionCandidateCache.getOrPut(tag) {
            data.decisions.decisions.filter { it.mission && io.cwmobile.data.Triggers.tagMatch(it.allowed, tag) != false && allowedFor(tag, it) }
        }
        return if (testDefs.isEmpty()) base else base + testDefs.values.filter { it.mission }
    }

    fun entryKey(d: DecisionDef, target: Ref?) = if (target == null) d.id else d.id + "|" + target.encode()

    /** The scope a decision of [tag] runs in; FROM is the target. */
    fun scopeOf(tag: String, target: Ref?): Scope {
        val base = Scope(tag)
        val t = target ?: return base
        val fromScope = fx.res.ref(t, base) ?: return base
        return base.withFrom(fromScope)
    }

    // ------------------------------------------------------------------ targets

    /** "tag|decision" -> (epoch day it was computed, targets). A state-target decision with no target list tests every state of the map (up to 130 ms on a PC for the Soviet
     *  ones), so the answer is kept [TARGET_CACHE_DAYS] days (engine shortcut, not a game rule); [take] tests the target again. */
    private val targetCache = HashMap<String, Pair<Long, List<Ref>>>()
    private val TARGET_CACHE_DAYS = 7L

    fun isStateTarget(d: DecisionDef) = d.raw?.bool("state_target") == true

    /** The targets a targeted decision has for [tag] now (cached per script stamp). */
    fun targetsOf(tag: String, d: DecisionDef): List<Ref> {
        val raw = d.raw ?: return emptyList()
        val ck = tag + "|" + d.id
        targetCache[ck]?.let { if (it.first <= fx.today && fx.today - it.first < TARGET_CACHE_DAYS) return it.second }
        val sc = Scope(tag)
        val states = isStateTarget(d)
        val cands = ArrayList<Ref>()
        val tg = raw.block("targets")
        if (tg != null) {
            for (t in tg.items()) {
                if (states || t.all { it.isDigit() }) t.toIntOrNull()?.let { cands.add(Ref('S', it.toString())) }
                else fx.res.countryArg(t, sc)?.let { cands.add(Ref('C', it)) }
            }
        }
        raw.string("target_array")?.let { name ->
            val key = fx.res.arrayKey(name, sc)
            val a = key?.let { fx.res.array(it, sc, false) }
            a?.forEach { e -> Ref.decode(e)?.let { cands.add(it) } }
        }
        if (tg == null && raw.string("target_array") == null) {
            if (states) for (st in data.states.keys) cands.add(Ref('S', st.toString()))
            else for (c in fx.host?.liveCountries() ?: emptySet()) if (c != tag) cands.add(Ref('C', c))
        }
        val rootTrig = raw.block("target_root_trigger")
        val out = ArrayList<Ref>()
        if (rootTrig == null || fx.conditions.eval(rootTrig, sc) == Tri.TRUE) {
            val tt = raw.block("target_trigger")
            for (r in cands) {
                if (tt == null) { out.add(r); continue }
                val fs = fx.res.ref(r, sc) ?: continue
                if (fx.conditions.eval(tt, sc.withFrom(fs)) == Tri.TRUE) out.add(r)
            }
        }
        targetCache[ck] = fx.today to out
        return out
    }

    // ------------------------------------------------------------------ visibility, availability, cost

    fun visible(tag: String, d: DecisionDef, target: Ref? = null): Boolean {
        val sc = scopeOf(tag, target)
        val c = data.decisions.categories[d.category]
        for (b in listOf(c?.allowed, c?.visible)) if (fx.conditions.eval(b, Scope(tag)) == Tri.FALSE) return false
        val a = fx.conditions.eval(d.allowed, Scope(tag))
        val v = fx.conditions.eval(d.visible, sc)
        if (a == Tri.FALSE || v == Tri.FALSE) return false
        if (a == Tri.TRUE && v == Tri.TRUE) return true
        return io.cwmobile.data.Triggers.tagMatch(d.allowed, tag) == true
    }

    fun costOf(tag: String, d: DecisionDef, target: Ref? = null): Int {
        val v = d.raw?.first("cost") ?: return d.cost
        return fx.res.number(v, scopeOf(tag, target))?.toInt() ?: d.cost
    }

    fun availability(tag: String, d: DecisionDef, target: Ref? = null): FxWorld.Avail {
        val st = state(tag)
        val k = entryKey(d, target)
        if (k in st.active) return FxWorld.Avail.ACTIVE
        if (k in st.once) return FxWorld.Avail.USED
        if ((st.cooldown[k] ?: Long.MIN_VALUE) > fx.today) return FxWorld.Avail.COOLDOWN
        if (fx.conditions.eval(d.raw?.block("available"), scopeOf(tag, target)) != Tri.TRUE) return FxWorld.Avail.NO_TRIGGER
        if (fx.state(tag).pp < costOf(tag, d, target)) return FxWorld.Avail.NO_PP
        return FxWorld.Avail.YES
    }

    /** Take decision [d] for [tag]. Returns an error text or null on success. */
    fun take(tag: String, d: DecisionDef, target: Ref? = null): String? {
        val cost = costOf(tag, d, target)
        when (availability(tag, d, target)) {
            FxWorld.Avail.YES -> {}
            FxWorld.Avail.NO_PP -> return "Not enough political power ($cost needed)"
            FxWorld.Avail.NO_TRIGGER -> return "Requirements are not met"
            FxWorld.Avail.ACTIVE -> return "Already active"
            FxWorld.Avail.COOLDOWN -> return "Not ready again yet"
            FxWorld.Avail.USED -> return "Can only be taken once"
        }
        val raw = d.raw
        // the target list may be up to a week old: the target has to pass the decision's own test now
        if (target != null) {
            val tt = raw?.block("target_trigger")
            val fs = fx.res.ref(target, Scope(tag))
            if (tt != null && (fs == null || fx.conditions.eval(tt, Scope(tag).withFrom(fs)) != Tri.TRUE)) { targetCache.remove(tag + "|" + d.id); return "The target is no longer valid" }
        }
        val st = state(tag)
        val k = entryKey(d, target)
        fx.addPp(tag, -cost.toDouble())
        if (raw?.bool("fire_only_once") == true) st.once.add(k)
        raw?.int("days_re_enable")?.let { if (it > 0) st.cooldown[k] = fx.today + it }
        raw?.block("complete_effect")?.let { fx.runAs("decision ${d.id}", it, scopeOf(tag, target)) }
        if (d.days > 0) {
            st.active[k] = ActiveDecision(k, fx.today + d.days)
            fx.state(tag).modsDirty = true
        }
        fx.changed()
        if (tag == fx.playerTag) fx.onNews?.invoke("Decision taken: ${data.localisation.display(d.id)}")
        return null
    }

    /** Decisions of [tag] running with a timer, with their targets. */
    fun activeOf(tag: String): List<Pair<DecisionDef, Ref?>> = state(tag).active.keys.mapNotNull { k ->
        val i = k.indexOf('|')
        val d = byId[if (i < 0) k else k.substring(0, i)] ?: return@mapNotNull null
        d to (if (i < 0) null else Ref.decode(k.substring(i + 1)))
    }

    // ------------------------------------------------------------------ daily

    private var aiCursor = 0
    /** "tag|decision" -> epoch day the AI looks at it again (not saved: the AI just looks again after a load). */
    private val aiRecheck = HashMap<String, Long>()

    /** Timers, cancel/remove triggers of running decisions, missions and the AI's decisions. Called once a day by [FxWorld.daily]. */
    fun daily(live: Set<String>?, loading: Boolean) {
        val t = fx.today
        // running decisions of every country
        for (tag in listOf(fx.playerTag) + aiStates.keys.toList()) {
            val st = state(tag)
            if (st.active.isEmpty()) continue
            if (loading && tag != fx.playerTag) continue
            for (a in st.active.values.toList()) {
                val i = a.id.indexOf('|')
                val d = byId[if (i < 0) a.id else a.id.substring(0, i)] ?: continue
                val target = if (i < 0) null else Ref.decode(a.id.substring(i + 1))
                val sc = scopeOf(tag, target)
                val raw = d.raw
                var end = a.until <= t
                var runRemove = end
                if (!end && raw?.block("remove_trigger") != null && fx.conditions.eval(raw.block("remove_trigger"), sc) == Tri.TRUE) { end = true; runRemove = true }
                if (!end && raw?.block("cancel_trigger") != null && fx.conditions.eval(raw.block("cancel_trigger"), sc) == Tri.TRUE) { end = true; runRemove = false }
                if (!end) continue
                st.active.remove(a.id)
                fx.state(tag).modsDirty = true
                if (runRemove) raw?.block("remove_effect")?.let { fx.runAs("decision remove_effect ${a.id}", it, sc) }
                fx.changed()
            }
        }
        if (loading) return
        val tm = System.nanoTime(); missionsDay(live); fx.prof.merge("dec.missions", System.nanoTime() - tm, Long::plus)
        // ENGINE split: the AI countries' decisions and missions run in io.cwmobile.ai.AiDecisions (tuned against the historical timeline); this engine runs the player's.
        // The own AI scan below ([aiDecisions]) stays for tests and is only switched on with [ownAi].
        if (ownAi) { val ta = System.nanoTime(); aiDecisions(live); fx.prof.merge("dec.ai", System.nanoTime() - ta, Long::plus) }
    }

    // ---- missions

    fun missionDefs(): Map<String, DecisionDef> = byId

    /** `activate_mission = id` / the activation trigger: start the mission for [tag] (not when it is running, or done and `fire_only_once`). */
    fun activateMission(tag: String, defId: String, target: Ref? = null, force: Boolean = false): Boolean {
        val d = byId[defId] ?: return false
        if (tag != fx.playerTag && !ownAi) { fx.aiDec.activate(tag, defId); return true }
        val ms = missions(tag)
        val id = if (target == null) defId else "$defId|${target.encode()}"
        if (id in ms.active) return false
        if (!force && d.raw?.bool("fire_only_once") == true && id in ms.done) return false
        val days = d.raw?.let { fx.res.number(it.first("days_mission_timeout"), scopeOf(tag, target))?.toInt() }
        ms.active[id] = MissionRun(id, if (days != null && days > 0) fx.today + days else Long.MAX_VALUE, fx.today)
        fx.changed()
        if (tag == fx.playerTag) fx.onNews?.invoke("Mission: ${data.localisation.display(defId)}")
        return true
    }

    /** Remove a mission without its effects (all targets when [target] is null and the mission is targeted). */
    fun removeMission(tag: String, defId: String, target: Ref? = null): Boolean {
        if (tag != fx.playerTag && !ownAi) { fx.aiDec.deactivate(tag, defId); return true }
        val ms = missions(tag)
        val keys = if (target != null) listOf("$defId|${target.encode()}") else ms.active.keys.filter { it == defId || it.startsWith("$defId|") }
        var r = false
        for (k in keys) if (ms.active.remove(k) != null) r = true
        if (r) fx.changed()
        return r
    }

    fun addMissionDays(tag: String, defId: String, days: Int) {
        for (m in missions(tag).active.values) if (m.defId == defId && m.until != Long.MAX_VALUE) m.until += days
        fx.changed()
    }

    /** `activate_decision`: [d] becomes active for [tag] as if taken, without cost and conditions. */
    fun activate(tag: String, d: DecisionDef, target: Ref? = null) {
        val k = entryKey(d, target)
        val st = state(tag)
        if (d.days > 0 && k !in st.active) { st.active[k] = ActiveDecision(k, fx.today + d.days); fx.state(tag).modsDirty = true }
        d.raw?.block("complete_effect")?.let { fx.runAs("decision/mission ${d.id}", it, scopeOf(tag, target)) }
        fx.changed()
    }

    /** `remove_decision`: the decision stops without running `remove_effect` and without a cooldown. */
    fun remove(tag: String, defId: String, target: Ref? = null): Boolean {
        val st = state(tag)
        val keys = if (target != null) listOf("$defId|${target.encode()}") else st.active.keys.filter { it == defId || it.startsWith("$defId|") }
        var r = false
        for (k in keys) if (st.active.remove(k) != null) r = true
        if (r) { fx.state(tag).modsDirty = true; fx.changed() }
        return r
    }

    fun addDaysRemove(tag: String, defId: String, days: Int) {
        val st = state(tag)
        for (k in st.active.keys.filter { it == defId || it.startsWith("$defId|") }) st.active[k] = ActiveDecision(k, st.active[k]!!.until + days)
        fx.changed()
    }

    fun isSelectable(d: DecisionDef) = d.raw?.bool("selectable_mission") == true

    /** Missions of [tag] shown in the panel. */
    fun activeMissions(tag: String): List<Pair<DecisionDef, MissionRun>> = missions(tag).active.values.mapNotNull { r -> byId[r.defId]?.let { it to r } }

    /** True when the mission can be completed now (`available` holds). */
    fun missionAvailable(tag: String, d: DecisionDef, target: Ref? = null): Boolean = fx.conditions.eval(d.raw?.block("available"), scopeOf(tag, target)) == Tri.TRUE

    fun completeMission(tag: String, d: DecisionDef, target: Ref? = null): String? {
        val ms = missions(tag)
        val k = entryKey(d, target)
        if (k !in ms.active) return "Not active"
        if (!missionAvailable(tag, d, target)) return "Requirements are not met"
        ms.active.remove(k); ms.done.add(k)
        d.raw?.block("complete_effect")?.let { fx.runAs("decision/mission ${d.id}", it, scopeOf(tag, target)) }
        fx.changed()
        if (tag == fx.playerTag) fx.onNews?.invoke("Mission completed: ${data.localisation.display(d.id)}")
        return null
    }

    private fun missionsDay(live: Set<String>?) {
        val t = fx.today
        // 1. running missions: cancel, complete, time out
        for ((tag, ms) in missionStates.entries.toList()) {
            if (ms.active.isEmpty()) continue
            if (live != null && tag !in live && tag != fx.playerTag) continue
            if (tag != fx.playerTag && !ownAi) continue
            for (r in ms.active.values.toList()) {
                val d = byId[r.defId] ?: continue
                val raw = d.raw ?: continue
                val sc = scopeOf(tag, r.target)
                if (raw.block("cancel_trigger") != null && fx.conditions.eval(raw.block("cancel_trigger"), sc) == Tri.TRUE) { ms.active.remove(r.id); fx.changed(); continue }
                if (!isSelectable(d) && missionAvailable(tag, d, r.target)) { completeMission(tag, d, r.target); continue }
                if (r.until <= t) {
                    ms.active.remove(r.id)
                    if (raw.bool("fire_only_once") == true) ms.done.add(r.id)
                    raw.block("timeout_effect")?.let { fx.runAs("mission timeout ${r.id}", it, sc) }
                    fx.changed()
                    if (tag == fx.playerTag) fx.onNews?.invoke("Mission failed: ${data.localisation.display(r.defId)}")
                }
            }
        }
        // 2. activation triggers: each country is looked at every 10 days (staggered by its tag), the work of a day is capped
        val tags = if (ownAi) (live ?: fx.allStates().filter { it.exists }.map { it.tag }.toSet()) else setOf(fx.playerTag)
        val t0 = System.nanoTime()
        for (tag in tags) {
            if ((t + (tag.hashCode() and 0x7fffffff)) % 10 != 0L) continue
            for (d in missionCandidates(tag)) {
                val act = d.raw?.block("activation") ?: continue
                if (act.entries.size == 1 && act.entries[0].key == "always" && (act.entries[0].value as? Scalar)?.asBool() == false) continue
                val ms = missions(tag)
                if (d.id in ms.active) continue
                if (d.raw.bool("fire_only_once") == true && d.id in ms.done) continue
                if (fx.conditions.eval(act, Scope(tag)) == Tri.TRUE) activateMission(tag, d.id)
            }
            if (io.cwmobile.military.SimClock.over(t0, 2_500_000L)) break
        }
    }

    // ---- AI

    /** Run this engine's own AI decision scan (off: [io.cwmobile.ai.AiDecisions] plays the AI countries). */
    var ownAi = false
    /** Time the AI may spend on decisions in one day (tests raise it). */
    var aiBudgetNanos = 1_000_000L
    private var scanTag: String? = null
    private var scanPos = 0
    private val scanPicks = ArrayList<Pair<DecisionDef, Double>>()

    /**
     * The AI looks at one country's decisions at a time, a few at a time (a day's work is capped at about 1 ms): when it has been through all of the
     * country's candidates it takes one of the decisions that were eligible, picked by weight. A decision it could not take is looked at again 20 to 29 days later.
     */
    private fun aiDecisions(live: Set<String>?) {
        val tags = (live ?: fx.allStates().filter { it.exists }.map { it.tag }.toSet()).filter { it != fx.playerTag }.sorted()
        if (tags.isEmpty()) return
        val t0 = System.nanoTime()
        while (System.nanoTime() - t0 < aiBudgetNanos) {
            var tag = scanTag
            if (tag == null || tag !in tags) { tag = tags[aiCursor++ % tags.size]; scanTag = tag; scanPos = 0; scanPicks.clear() }
            val cands = aiCandidates(tag)
            if (scanPos >= cands.size) {
                if (scanPicks.isNotEmpty()) aiChoose(tag)
                scanTag = null
                continue
            }
            val cs = fx.state(tag); val st = state(tag)
            val sc = Scope(tag)
            var n = 0
            while (scanPos < cands.size && n++ < 8) {
                val d = cands[scanPos++]
                val aw = d.raw?.block("ai_will_do") ?: continue
                val k = d.id
                if (k in st.active || k in st.once || (st.cooldown[k] ?: Long.MIN_VALUE) > fx.today) continue
                if (cs.pp < costOf(tag, d)) continue
                val ck = "$tag|$k"
                if ((aiRecheck[ck] ?: Long.MIN_VALUE) > fx.today) continue
                val w = fx.modifierWeight(aw, sc)
                val ok = w > 0.0 && fx.conditions.eval(d.visible, sc) != Tri.FALSE && fx.conditions.eval(d.raw.block("available"), sc) == Tri.TRUE
                if (!ok) { aiRecheck[ck] = fx.today + 20 + (ck.hashCode() and 0x7fffffff) % 10; continue }
                scanPicks.add(d to w)
            }
        }
    }

    private fun aiChoose(tag: String) {
        if (scanPicks.isEmpty()) return
        // one decision per pass: random by weight
        var r = fx.rng.nextDouble() * scanPicks.sumOf { it.second }
        var chosen = scanPicks.last().first
        for ((d, w) in scanPicks) { r -= w; if (r <= 0) { chosen = d; break } }
        scanPicks.clear()
        val err = take(tag, chosen)
        if (err == null) fx.warn("$tag took decision ${chosen.id}")
    }

    // ------------------------------------------------------------------ save

    override fun reset() { aiStates.clear(); missionStates.clear(); candidateCache.clear(); missionCandidateCache.clear(); aiCandidateCache.clear(); targetCache.clear(); aiCursor = 0; aiRecheck.clear(); scanTag = null; scanPicks.clear() }

    override fun save(): Any? = mapOf(
        "ai" to aiStates.filter { it.value.active.isNotEmpty() || it.value.once.isNotEmpty() || it.value.cooldown.isNotEmpty() }.mapValues { (_, s) ->
            mapOf("a" to s.active.values.map { listOf(it.id, it.until) }, "o" to s.once.toList(), "c" to s.cooldown)
        },
        "m" to missionStates.filter { it.value.active.isNotEmpty() || it.value.done.isNotEmpty() }.mapValues { (_, s) ->
            mapOf("a" to s.active.values.map { listOf(it.id, it.until, it.start) }, "d" to s.done.toList())
        },
    )

    override fun load(v: JsonValue?) {
        reset()
        if (v == null) return
        v.get("ai")?.forEach { e ->
            val s = DecState()
            e.get("a")?.forEach { a -> s.active[a.getString(0)] = ActiveDecision(a.getString(0), a.get(1).asLong()) }
            s.once.addAll(Gen.strList(e.get("o")))
            e.get("c")?.forEach { s.cooldown[it.name] = it.asLong() }
            aiStates[e.name] = s
        }
        v.get("m")?.forEach { e ->
            val s = MissionState()
            e.get("a")?.forEach { a -> s.active[a.getString(0)] = MissionRun(a.getString(0), a.get(1).asLong(), a.get(2).asLong()) }
            s.done.addAll(Gen.strList(e.get("d")))
            missionStates[e.name] = s
        }
    }
}
