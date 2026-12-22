package io.cwmobile.fx

import io.cwmobile.data.DecisionDef
import io.cwmobile.data.Defines
import io.cwmobile.data.GameData
import io.cwmobile.data.GameDate
import io.cwmobile.data.Politics
import io.cwmobile.data.dated
import io.cwmobile.game.FocusLayout
import io.cwmobile.game.FocusStatus
import io.cwmobile.game.TriggerCtx
import io.cwmobile.game.Tri
import io.cwmobile.script.Block
import io.cwmobile.script.Scalar
import java.time.LocalDate

/**
 * The scripted state of the world: per-country flags, ideas, completed focuses, political power, plus the machinery that runs
 * the common subset of Clausewitz script (see [Effects], [Conditions]) for national focuses, events and decisions.
 *
 * SIMPLIFICATIONS (not the PC rules; also listed in the README):
 *  - Events are delivered to the player's country and to AI countries when an effect fires them. Only the player's country rolls
 *    `mean_time_to_happen` events, evaluated on a 10 day slice with p = 1 - exp(-1/mtth) (mtth modifiers are ignored).
 *  - An AI country answers an event with the option of the highest `ai_chance` base (default 1), first on ties.
 *  - AI countries complete the first available focus with the highest `ai_will_do` base x factor (default 1; 0 is skipped), in tree order.
 *  - Triggers or effects this engine does not know are counted and logged once ([unsupportedEffects], [unsupportedTriggers]).
 *    An unknown trigger is UNKNOWN: it counts as true for focus availability and decision availability, false for a `limit`.
 *  - Stability and war support are start value + effects + the `stability_factor` / `war_support_factor` of the ideas (no party
 *    popularity, tension or war effects). Political power gain is BASE_POLITICAL_POWER_INCREASE + `political_power_gain`, times
 *    1 + `political_power_factor`.
 *  - No factions, claims, opinions or command power.
 */
class FxWorld(val data: GameData, val playerTag: String, private val scenario: () -> GameDate) {
    var host: FxHost? = null
    var date: LocalDate = LocalDate.of(1936, 1, 1)
        private set
    val today: Long get() = date.toEpochDay()

    private val states = java.util.concurrent.ConcurrentHashMap<String, CState>()
    val preloading = java.util.concurrent.atomic.AtomicBoolean(false)
    /** True from the moment the game screen asked for the background preload until it ends: lazy loaders on the render thread then wait for it instead of parsing history themselves. */
    @Volatile var preloadPending = false
    val globalFlags = LinkedHashSet<String>()
    val stateFlags = HashMap<Int, LinkedHashSet<String>>()
    /** "eventId|tag" of events that fired (for `fire_only_once`). */
    val fired = LinkedHashSet<String>()
    val scheduled = ArrayList<SchedEvent>()
    val popups = ArrayDeque<LiveEvent>()
    /** Live events already handed to the event window and still unanswered; set by the game screen so saves keep them. */
    var pendingProvider: (() -> List<LiveEvent>)? = null
    val active = LinkedHashMap<String, ActiveDecision>()
    val decisionOnce = LinkedHashSet<String>()
    val decisionCooldown = HashMap<String, Long>()
    val extraSlots = HashMap<Int, Int>()

    /** Bumped whenever scripted state changed (panels and caches compare it). */
    var version = 0
        private set
    /** Bumped on every game day and every executed effect: the key of the trigger caches. */
    var stamp = 0
        private set
    val stampValue: Int get() = stamp

    val unsupportedEffects = HashMap<String, Int>()
    val unsupportedTriggers = HashMap<String, Int>()
    val ignoredEffects = HashMap<String, Int>()
    var executed = 0
    var eventsFired = 0
    var bypassed = 0
    var logger: ((String) -> Unit)? = null
    /** News for the player ("Idea added: ...", "Event fired"...). */
    var onNews: ((String) -> Unit)? = null
    /** The player's focus completed through a script (so the session can clear its progress). */
    var onPlayerFocus: ((String) -> Unit)? = null
    val rng = java.util.Random(1936L)

    /** Variables of states/characters/world, arrays, event targets. */
    val script = ScriptState()
    val res = Resolver(this)
    val iter = ScopeIter(this)
    val characters = Characters(this)
    val territory = Territory(this)
    val extras = CountryExtras(this)
    val decisions = DecisionEngine(this)
    val onActions = OnActions(this)
    val civilWars = CivilWars(this)
    /** Every part of the scripted world that is saved in the `ext` block of the save (see [Persist]). */
    val persisted = ArrayList<Persist>().also { it.addAll(listOf(script, characters, territory, extras, civilWars, decisions)) }
    val globalFlagExpiry get() = script.globalFlagExpiry

    val conditions = Conditions(this)
    init { data.nameOverride = { t -> script.dynamicNames[t] } }
    /** Diplomacy, party politics and advisors (see [Diplomacy]). */
    val dip = Diplomacy(this)
    /** World tension, opinions and peace conferences (see [WorldTension], [Opinions], [PeaceConferences]). */
    val tension = WorldTension(this)
    val opinions = Opinions(this)
    val peace = PeaceConferences(this)
    /** The war simulation once the unit world exists (set by [bindSim]). */
    var sim: io.cwmobile.military.WarSim? = null; private set
    val effects = Effects(this)
    /** Economy, trade and mobilisation laws: switching with political power and the AI choice. */
    val laws = LawSystem(this)
    /** The AI strategy layer: common/ai_strategy and the strategy plans (see [io.cwmobile.ai.AiBrain]). */
    val ai = io.cwmobile.ai.AiBrain(this)
    /** War making of the AI countries from those strategies (see [io.cwmobile.ai.AiWarPlanner]). */
    val war = io.cwmobile.ai.AiWarPlanner(this)
    /** Decisions and missions of the AI countries (see [io.cwmobile.ai.AiDecisions]). */
    val aiDec = io.cwmobile.ai.AiDecisions(this)
    init {
        ai.extraSerialize = { w -> aiDec.serialize(w) }
        ai.extraDeserialize = { v -> aiDec.deserialize(v) }
    }

    // cost accounting
    var tickNanos = 0L; private set
    var ticks = 0; private set
    var maxTickNanos = 0L; private set

    private val ppBase = Defines.number(data.root, "BASE_POLITICAL_POWER_INCREASE", 2.0)
    private val ppMax = Defines.number(data.root, "POLITICAL_POWER_UPPER_CAP", 2000.0)
    private val ppMin = Defines.number(data.root, "POLITICAL_POWER_LOWER_CAP", -500.0)
    private val defaultStability = Defines.number(data.root, "DEFAULT_STABILITY", 0.5)
    private val defaultWarSupport = Defines.number(data.root, "DEFAULT_WAR_SUPPORT", 0.1)
    val defaultConscription = io.cwmobile.economy.EconomyDefs.DEFAULT_CONSCRIPTION
    val defaultConsumer = io.cwmobile.economy.EconomyDefs.DEFAULT_CONSUMER

    fun scenarioDate(): GameDate = scenario()

    fun warn(msg: String) { logger?.invoke("fx: $msg") }
    fun changed() { version++; stamp++ }
    fun bumpStamp() { stamp++ }

    /** True when [tag] is a country tag of the data or a dynamic (civil war) tag. */
    fun tagExists(tag: String) = data.tags.containsKey(tag) || data.countries.containsKey(tag) || states.containsKey(tag)

    /** Dynamic tags created from [original] (civil wars). */
    fun dynamicTagsOf(original: String): List<String> = script.dynamicTags[original] ?: emptyList()

    /** State id of the capital of [tag] (history capital unless `set_capital` moved it). */
    fun capitalOf(tag: String): Int? = script.capitals[tag] ?: data.countryStart(tag, scenario())?.capital

    /** A saved event target: the local ones of the run first, then the global ones. */
    fun eventTarget(name: String, s: Scope): Ref? = s.ctx.targets[name] ?: script.globalTargets[name]

    /** Numbers a script can read by name (`num_divisions`...); null when unknown. */
    fun gameNumber(name: String, s: Scope): Double? = GameValues.value(this, name, s)

    /** `transfer_state`: [state] goes to [to] (owner and controller). */
    fun transferState(state: Int, to: String) {
        val from = host?.stateOwner(state)
        host?.transferState(state, to)
        if (from != null && from != to && from != playerTag && host?.ownedStates(from)?.isEmpty() == true) state(from).exists = false
        changed()
    }

    // ------------------------------------------------------------------ country state

    // ---- factions (SIMPLIFIED, see Factions): history gives the start state; effects change a private copy
    private val historyFactions: Factions by lazy {
        try { Factions.fromHistory(data.root, scenario()) } catch (t: Throwable) { warn("factions failed to load: $t"); Factions() }
    }
    private var factionsBacking: Factions? = null
    val factions: Factions get() = factionsBacking ?: synchronized(this) { factionsBacking ?: historyFactions.copy().also { factionsBacking = it } }

    /** Countries that join a war on the defending side of [defender]: its faction, its overlord and their subjects. */
    fun defensiveHelpers(defender: String): Set<String> =
        factions.defensiveHelpers(defender, { state(it).overlord }, { t -> allStates().filter { it.overlord == t }.map { it.tag } }).let { s -> val g = dip.guarantorsJoining(defender); if (g.isEmpty()) s else LinkedHashSet(s).also { it.addAll(g) } }

    /** Countries that join a war on the side of [tag] without being asked: its overlord and its subjects (and the other subjects of that overlord). */
    fun autoHelpers(tag: String): Set<String> {
        val out = LinkedHashSet<String>()
        val ov = state(tag).overlord
        if (ov != null) { out.add(ov); for (s in allStates()) if (s.overlord == ov) out.add(s.tag) }
        for (s in allStates()) if (s.overlord == tag) out.add(s.tag)
        out.remove(tag)
        return out
    }

    /** Connect the war simulation to the script world: access, automatic helpers, the war listener (tension, calls to arms, truces, peace conferences). */
    fun bindSim(sim: io.cwmobile.military.WarSim) {
        this.sim = sim
        sim.defensiveHelpers = { d -> autoHelpers(d) }
        sim.accessCheck = { r, g -> dip.hasAccess(r, g) }
        sim.zoneCheck = { p -> dip.demilitarized.isNotEmpty() && dip.isDemilitarized(sim.territory.stateOf(p)) }
        sim.listener = FxWar(this, sim)
    }

    private val initIdeas = HashMap<String, Set<String>>()
    private val initFlags = HashMap<String, Set<String>>()

    fun state(tag: String): CState = states[tag] ?: synchronized(states) { states[tag] ?: build(tag).also { states[tag] = it } }

    fun has(tag: String) = states.containsKey(tag)

    private fun build(tag: String): CState {
        val cs = CState(tag)
        val sd = scenario()
        val start = data.countryStart(tag, sd)
        cs.exists = start != null || data.tags.containsKey(tag)
        cs.overlord = historyFactions.overlords[tag]
        cs.stabBase = start?.stability ?: defaultStability
        cs.wsBase = start?.warSupport ?: defaultWarSupport
        try { cs.ideas.addAll(Politics.ideasOf(data, tag, sd)) } catch (_: Throwable) { }
        try { cs.flags.addAll(TriggerCtx.flagsOf(data, tag, sd)) } catch (_: Throwable) { }
        try { characters.initFor(tag, start, sd) } catch (_: Throwable) { }
        initIdeas[tag] = HashSet(cs.ideas); initFlags[tag] = HashSet(cs.flags)
        return cs
    }

    /** Create the state of every tag in [tags] (worker thread, before the game runs). */
    fun preload(tags: Collection<String>) {
        preloading.set(true)
        try { preloadAll(tags) } finally { preloading.set(false); preloadPending = false }
    }

    private fun preloadAll(tags: Collection<String>) {
        try { historyFactions } catch (_: Throwable) { }
        try { tension.ensureHistory() } catch (_: Throwable) { }
        val missing = tags.filter { !states.containsKey(it) }
        val built = io.cwmobile.data.parallelMap(missing) { t -> try { t to build(t) } catch (e: Throwable) { null } }
        synchronized(states) { for (p in built) if (p != null && !states.containsKey(p.first)) states[p.first] = p.second }
        try { dip.preload(tags) } catch (t: Throwable) { warn("diplomacy preload failed: $t") }
        try { tension.ensureHistory(); opinions.preload(); peace.rules.preload() } catch (t: Throwable) { warn("tension preload failed: $t") }
        try { data.scriptedEffects; data.scriptedTriggers; data.dynamicModifiers; data.decisions; data.ideas; data.scriptedLoc } catch (t: Throwable) { warn("script library failed: $t") }
        mtthCandidates()
        try { for (t in tags) decisions.warm(t) } catch (t: Throwable) { warn("decision candidates failed: $t") }
    }

    fun allStates(): Collection<CState> = states.values

    var politicalPower: Double
        get() = state(playerTag).pp
        set(v) { state(playerTag).pp = v }

    val completed: LinkedHashSet<String> get() = state(playerTag).completed

    // ------------------------------------------------------------------ modifiers

    /** Sum of the numeric modifiers of the ideas, dynamic modifiers and active decisions of [tag]. */
    fun mods(tag: String): Map<String, Double> {
        val cs = state(tag)
        if (!cs.modsDirty) return cs.mods
        val m = HashMap<String, Double>()
        fun add(b: Block?) {
            if (b == null) return
            for (n in b.entries) {
                val k = n.key ?: continue
                val d = (n.value as? Scalar)?.asDouble() ?: continue
                m.merge(k, d, Double::plus)
            }
        }
        for (id in cs.ideas) { add(data.ideas[id]?.modifier); dip.addAdvisorMods(tag, id, m) }
        for (id in cs.dynMods.keys) add(data.dynamicModifiers[id])
        for ((d, _) in decisions.activeOf(tag)) add(d.raw?.block("modifier"))
        cs.mods = m; cs.modsDirty = false
        return m
    }

    fun mod(tag: String, key: String): Double = mods(tag)[key] ?: 0.0

    fun stability(tag: String): Double { val cs = state(tag); return (cs.stabBase + cs.stabAdd + mod(tag, "stability_factor")).coerceIn(0.0, 1.0) }
    fun warSupport(tag: String): Double { val cs = state(tag); return (cs.wsBase + cs.wsAdd + mod(tag, "war_support_factor")).coerceIn(0.0, 1.0) }
    fun ppGain(tag: String): Double = (ppBase + mod(tag, "political_power_gain")) * (1.0 + mod(tag, "political_power_factor"))

    fun addPp(tag: String, d: Double) { val cs = state(tag); cs.pp = (cs.pp + d).coerceIn(ppMin, ppMax) }

    // ------------------------------------------------------------------ ideas

    fun addIdea(tag: String, id: String): Boolean {
        val def = data.ideas[id]
        if (def == null) { noteUnsupported("idea:$id (unknown idea)"); return false }
        val cs = state(tag)
        if (id in cs.ideas) return false
        if (def.law || def.slot != null) {
            val gone = cs.ideas.filter { o -> val od = data.ideas[o]; od != null && od.category == def.category && (def.law || od.slot == def.slot) }
            cs.ideas.removeAll(gone.toSet())
        }
        cs.ideas.add(id)
        cs.modsDirty = true
        syncEconomy(tag)
        changed()
        if (tag == playerTag && !def.hidden) onNews?.invoke("Idea added: ${data.localisation.display(id)}")
        return true
    }

    fun removeIdea(tag: String, id: String): Boolean {
        val cs = state(tag)
        if (!cs.ideas.remove(id)) return false
        cs.timedIdeas.remove(id)
        cs.modsDirty = true
        syncEconomy(tag)
        changed()
        if (tag == playerTag && data.ideas[id]?.hidden != true) onNews?.invoke("Idea removed: ${data.localisation.display(id)}")
        return true
    }

    fun hasIdea(tag: String, id: String) = id in state(tag).ideas

    /** Best matching `add_tech_bonus` for [t]: returns its bonus and uses up one use (0 when none matches). */
    fun claimTechBoost(tag: String, t: io.cwmobile.data.TechDef): Double {
        val cs = state(tag)
        if (cs.techBonuses.isEmpty()) return 0.0
        val best = cs.techBonuses.filter { b -> (b.techs.isEmpty() && b.categories.isEmpty()) || t.id in b.techs || b.categories.any { it in t.categories } }.maxByOrNull { it.bonus } ?: return 0.0
        best.uses--
        if (best.uses <= 0) cs.techBonuses.remove(best)
        changed()
        return best.bonus
    }

    /** Conscription and consumer goods follow the law ideas (the economy's starting values come from the same rule). */
    fun lawValues(tag: String): Pair<Double, Double> {
        val cs = state(tag)
        var cons = defaultConscription
        var lawConsumer: Double? = null
        var otherConsumer = 0.0
        for (id in cs.ideas) {
            val d = data.ideas[id] ?: continue
            val m = d.modifier ?: continue
            if (d.law) {
                if (d.category == "mobilization_laws") m.double("conscription")?.let { cons = it }
                m.double("consumer_goods_expected_value")?.let { lawConsumer = it }
            } else m.double("consumer_goods_expected_value")?.let { otherConsumer += it }
        }
        return cons to ((lawConsumer ?: defaultConsumer) + otherConsumer).coerceIn(0.0, 1.0)
    }

    fun syncEconomy(tag: String) {
        val eco = host?.economy()?.eco(tag) ?: return
        val (c, g) = lawValues(tag)
        eco.conscription = c; eco.consumerShare = g
    }

    /** Re-apply laws and extra building slots to a fresh or restored economy. */
    fun syncEconomyAll() {
        host?.economy()?.let { sim -> sim.extraSlots.clear(); sim.extraSlots.putAll(extraSlots) }
        for (cs in states.values) syncEconomy(cs.tag)
    }

    // ------------------------------------------------------------------ flags

    fun setFlag(tag: String, flag: String, days: Int = 0) {
        val cs = state(tag)
        cs.flags.add(flag)
        if (days > 0) cs.flagExpiry[flag] = today + days else cs.flagExpiry.remove(flag)
        changed()
    }

    fun clearFlag(tag: String, flag: String) { val cs = state(tag); if (cs.flags.remove(flag)) { cs.flagExpiry.remove(flag); changed() } }
    fun hasFlag(tag: String, flag: String) = flag in state(tag).flags

    // ------------------------------------------------------------------ unsupported / ignored bookkeeping

    fun noteUnsupported(key: String) {
        val n = (unsupportedEffects[key] ?: 0) + 1
        unsupportedEffects[key] = n
        if (n == 1) warn("unsupported effect: $key")
    }

    fun noteUnsupportedTrigger(key: String) {
        val n = (unsupportedTriggers[key] ?: 0) + 1
        unsupportedTriggers[key] = n
        if (n == 1) warn("unsupported trigger: $key")
    }

    /** Per effect key: how often a line was reached and how often it did its work (the dynamic coverage measurement, see ScriptCoverage.playthrough). */
    val attempted = HashMap<String, Int>()
    val ranBy = HashMap<String, Int>()
    var measure = false
    fun noteAttempt(k: String) { if (measure) attempted.merge(k, 1, Int::plus) }
    fun noteRan(k: String) { if (measure) ranBy.merge(k, 1, Int::plus) }
    /** A few lines per key that were reached and did nothing (kept while measuring, for the report). */
    val noWork = HashMap<String, MutableList<String>>()
    fun noteNoWork(k: String, n: io.cwmobile.script.Node, s: Scope) { val l = noWork.getOrPut(k) { ArrayList() }; if (l.size < 3) l.add(n.toString().replace("\n", " ").take(160) + " @ " + s) }

    fun noteIgnored(key: String) { ignoredEffects[key] = (ignoredEffects[key] ?: 0) + 1 }

    fun summary(): String = "fx: ${executed} effects run, ${eventsFired} events fired, ${unsupportedEffects.size} unsupported effect kinds (${unsupportedEffects.values.sum()} uses), ${unsupportedTriggers.size} unsupported trigger kinds (${unsupportedTriggers.values.sum()} uses), ${ignoredEffects.values.sum()} ignored"

    // ------------------------------------------------------------------ focuses

    private val layouts = HashMap<String, FocusLayout?>()

    fun layoutFor(tag: String): FocusLayout? {
        val tree = script.focusTree[tag]?.let { data.focusTrees.byId[it] } ?: data.focusTrees.forCountry(tag) ?: return null
        return layouts.getOrPut(tree.id) { FocusLayout(tree, data.focusTrees) }
    }

    private val availCache = HashMap<String, Boolean>()
    private var availStamp = -1

    /** `available` of a focus for [tag]: unknown triggers count as false. Cached per [stamp]. */
    fun focusAvailable(tag: String, f: io.cwmobile.data.Focus): Boolean {
        val b = f.raw.block("available") ?: return true
        if (availStamp != stamp) { availCache.clear(); availStamp = stamp }
        val key = "$tag|${f.id}"
        return availCache.getOrPut(key) { conditions.eval(b, Scope(tag)) == Tri.TRUE }
    }

    /** Status of a focus for [tag], with `available` applied: an available focus whose trigger is false is LOCKED. */
    fun focusStatus(tag: String, layout: FocusLayout, node: io.cwmobile.game.FocusNode, completed: Set<String>, current: String?): FocusStatus {
        val st = layout.status(node.focus, completed, current)
        if (st == FocusStatus.AVAILABLE && !focusAvailable(tag, node.focus)) return FocusStatus.LOCKED
        return st
    }

    /** Complete [id] for [tag]: record it and run `completion_reward` (not when [bypassed]). */
    fun completeFocus(tag: String, id: String, bypassed: Boolean = false) {
        val cs = state(tag)
        if (!cs.completed.add(id)) return
        val f = layoutFor(tag)?.get(id)?.focus ?: data.focusTrees.shared[id]
        stamp++
        if (!bypassed && f != null) {
            val rw = f.raw.block("completion_reward")
            if (rw != null) { val o = origin; origin = "focus $id"; try { effects.run(rw, Scope(tag)) } finally { origin = o } }
        }
        changed()
        if (tag == playerTag) onPlayerFocus?.invoke(id)
    }

    /** Mark focuses whose `bypass` trigger holds as completed without their reward. */
    /** Focuses with a `bypass` block per country (found once), and where the sliced check of the player's tree stopped. */
    private val bypassNodes = HashMap<String, List<io.cwmobile.game.FocusNode>>()
    private val bypassCursor = HashMap<String, Int>()

    /**
     * Completes every focus of [tag] whose `bypass` holds. With [budgetNanos] > 0 it stops when the time is used up and the next call goes on
     * where it stopped (the evaluation of a big tree took 200 ms on a phone, once in 5 days, and froze the frame).
     */
    fun checkBypass(tag: String, budgetNanos: Long = 0L) {
        val tl = System.nanoTime()
        val layout = layoutFor(tag) ?: return
        io.cwmobile.Perf.slow("layoutFor $tag", tl)
        val cs = state(tag)
        val list = bypassNodes.getOrPut(tag) { layout.nodes.filter { it.focus.raw.block("bypass")?.entries?.isNotEmpty() == true } }
        if (list.isEmpty()) return
        val t0 = System.nanoTime()
        val sliced = budgetNanos > 0
        var i = if (sliced) (bypassCursor[tag] ?: 0) % list.size else 0
        var left = list.size
        while (left-- > 0) {
            val n = list[i]
            i = (i + 1) % list.size
            val tn = System.nanoTime()
            val ok = n.id !in cs.completed && n.id != cs.focus && conditions.eval(n.focus.raw.block("bypass")!!, Scope(tag)) == Tri.TRUE
            io.cwmobile.Perf.slow("bypass ${n.id}", tn)
            if (ok) { cs.completed.add(n.id); stamp++; changed(); bypassed++ }
            if (sliced && io.cwmobile.military.SimClock.over(t0, budgetNanos)) break
        }
        if (sliced) bypassCursor[tag] = i
    }

    /**
     * `ai_will_do` of a focus for [tag]: base (default 1) x top-level factor, then every `modifier` block whose triggers hold
     * multiplies by its `factor` and/or adds its `add`, in file order. A modifier with an unknown trigger does not apply.
     */
    fun aiWeight(f: io.cwmobile.data.Focus, tag: String): Double = aiWeightOf(f.raw.block("ai_will_do"), tag)

    /** The `base`/`factor`/`modifier` weight block shared by `ai_will_do` and `ai_chance` (1 when the block is absent), evaluated for [tag] with [from]. */
    fun aiWeightOf(a: Block?, tag: String, from: String? = null): Double = if (a == null) 1.0 else modifierWeight(a, Scope(tag, tag, from))

    private val civilWarFocus = HashMap<String, Boolean>()

    /**
     * ENGINE rule, not the PC rule: an AI country does not pick a focus that starts a civil war when the focus has no `ai_will_do` of its own (the PC AI follows the
     * historical focuses; this engine would otherwise pick such a focus by its default weight and break whole countries in the first year).
     */
    private fun startsCivilWar(f: io.cwmobile.data.Focus): Boolean = civilWarFocus.getOrPut(f.id) {
        fun has(b: Block?, depth: Int): Boolean {
            if (b == null || depth > 6) return false
            for (n in b.entries) {
                val k = n.key ?: continue
                if (k == "start_civil_war") return true
                val v = n.value as? Block
                if (v != null && has(v, depth + 1)) return true
                if (v == null) data.scriptedEffects[k]?.let { if (has(it, depth + 1)) return true }
                if (v != null) data.scriptedEffects[k]?.let { body -> if (has(ScriptLib.expand(body, n.value), depth + 1)) return true }
            }
            return false
        }
        has(f.raw.block("completion_reward"), 0)
    }

    /**
     * The focus an AI country starts next. With an active strategy plan (common/ai_strategy_plans) the available focus that stands first in the plan's
     * `ai_national_focuses` wins (a plan `focus_factors` of 0 or an `ai_will_do` of 0 skips it). When none of the listed ones is available but some are
     * still to come (locked behind a prerequisite, a date or an availability trigger) the country waits, up to [PLAN_WAIT_PICKS] looks (about 40
     * weeks, then the plan is treated as stuck); when the list is used up, or the country has no plan, the available focus with the highest `ai_will_do`
     * (times the plan's `focus_factors`) wins, in tree order.
     * SIMPLIFIED: the PC multiplies the list position into one weight; this engine takes the list as strict priority and does not start a focus that is
     * not in the list while the list still has something to offer (that stops alternative-history focuses from being taken before the historical ones).
     */
    private fun aiPick(cs: CState) {
        val layout = layoutFor(cs.tag) ?: return
        checkBypass(cs.tag, 3_000_000L)
        val plan = ai.planOf(cs.tag)
        // priority of a focus: its list index; a focus the plan does not list but that a listed one needs (a prerequisite, directly or further up) gets
        // the index of the first listed focus that needs it, plus a half
        val prio = HashMap<String, Double>()
        var listedToCome = false
        if (plan != null) for ((i, id) in plan.focuses.withIndex()) {
            val n = layout.get(id) ?: continue
            when (layout.status(n.focus, cs.completed, null)) {
                io.cwmobile.game.FocusStatus.COMPLETED, io.cwmobile.game.FocusStatus.EXCLUDED -> {}
                else -> if ((plan.focusFactors[id] ?: 1.0) > 0.0) {
                    listedToCome = true
                    prio.merge(id, i.toDouble(), ::minOf)
                    // only a listed focus whose own `available` holds now is waiting for its prerequisites alone (one that is locked by a date or a
                    // condition does not drag its whole chain forward)
                    if (focusAvailable(cs.tag, n.focus)) for (a in ancestors(layout, id)) if (a !in cs.completed) prio.merge(a, i + 0.5, ::minOf)
                }
            }
        }
        var best: io.cwmobile.game.FocusNode? = null
        var bw = 0.0
        var bestPrio = Double.MAX_VALUE
        for (n in layout.nodes) {
            if (focusStatus(cs.tag, layout, n, cs.completed, null) != FocusStatus.AVAILABLE) continue
            if (n.focus.raw.block("ai_will_do") == null && startsCivilWar(n.focus)) continue
            var w = aiWeight(n.focus, cs.tag)
            if (plan != null) w *= plan.focusFactors[n.id] ?: 1.0
            if (w <= 0.0) continue
            val p = prio[n.id]
            if (p != null) { if (p < bestPrio || (p == bestPrio && w > bw)) { bestPrio = p; best = n; bw = w } }
            else if (bestPrio == Double.MAX_VALUE && w > bw) { bw = w; best = n }
        }
        if (best != null && bestPrio == Double.MAX_VALUE && listedToCome) {
            // only unlisted focuses are open and the plan still has focuses to come: wait a while for the listed ones
            val waits = (planWaits[cs.tag] ?: 0) + 1
            planWaits[cs.tag] = waits
            if (waits <= PLAN_WAIT_PICKS) best = null
        }
        if (best != null) {
            cs.focus = best.id; cs.focusDays = 0; planWaits.remove(cs.tag)
            if (logger != null) warn("${cs.tag} starts focus ${best.id} (plan ${plan?.name}, priority ${if (bestPrio == Double.MAX_VALUE) "none" else "%.1f".format(bestPrio)}, weight %.1f)".format(bw))
        }
    }

    private val ancestorCache = HashMap<String, Set<String>>()
    /** Every focus [id] needs, directly or further up (any option of an OR group counts). */
    private fun ancestors(layout: FocusLayout, id: String): Set<String> = ancestorCache.getOrPut(layout.tree.id + "|" + id) {
        val out = LinkedHashSet<String>()
        val todo = ArrayDeque<String>(); todo.add(id)
        while (todo.isNotEmpty()) {
            val f = layout.get(todo.removeFirst())?.focus ?: continue
            for (g in f.prerequisites) for (p in g) if (out.add(p)) todo.add(p)
        }
        out
    }

    private val planWaits = HashMap<String, Int>()
    private val PLAN_WAIT_PICKS = 40

    private fun aiFocusDay(cs: CState, day: Long) {
        val cur = cs.focus
        // days this country was skipped because the time budget of a day ran out are added now
        val owed = if (cs.aiDay == Long.MIN_VALUE) 1 else (day - cs.aiDay).toInt().coerceIn(1, 30)
        cs.aiDay = day
        if (cur != null) {
            val layout = layoutFor(cs.tag)
            val node = layout?.get(cur)
            if (node == null) { cs.focus = null; return }
            cs.focusDays += owed
            if (cs.focusDays >= layout.daysFor(node.focus)) {
                cs.focus = null; cs.focusDays = 0
                completeFocus(cs.tag, cur)
                warn("${cs.tag} completed focus $cur")
            }
        } else if (day >= cs.nextPick && aiPicks < AI_PICKS_PER_DAY) {
            ai.ensure(cs.tag, day)
            aiPicks++
            aiPick(cs)
            if (cs.focus == null) cs.nextPick = day + 7
        }
    }

    private var aiPicks = 0
    private var aiCursor = 0
    private val AI_BUDGET_NANOS = 3_000_000L

    // ------------------------------------------------------------------ events

    fun scheduleEvent(id: String, to: String, from: String?, days: Int, news: Boolean, targets: Map<String, Ref> = emptyMap()) {
        scheduled.add(SchedEvent(id, to, from, today + days, news, targets))
        changed()
    }

    /** Deliver event [id] to [to] now. Returns false when it did not fire (unknown id, `fire_only_once`, false trigger). */
    fun fireEvent(id: String, to: String, from: String?, targets: Map<String, Ref> = emptyMap()): Boolean {
        val def = data.events[id]
        if (def == null) { warn("event $id does not exist"); return false }
        val raw = def.raw
        val key = "$id|$to"
        if (def.fireOnlyOnce && key in fired) return false
        if (raw != null && conditions.evalLenient(raw.block("trigger"), Scope(to, to, from)) == Tri.FALSE) return false
        if (def.fireOnlyOnce) fired.add(key)
        eventsFired++
        val sc = eventScope(to, from, targets)
        raw?.block("immediate")?.let { val o = origin; origin = "event $id immediate"; try { effects.run(it, sc) } finally { origin = o } }
        changed()
        if (def.hidden) return true
        if (to == playerTag) {
            popups.add(LiveEvent(id, to, from, HashMap(sc.ctx.targets)))
            return true
        }
        // AI: the option with the highest ai_chance base answers
        val opts = visibleOptions(id, to, from)
        if (opts.isNotEmpty()) chooseOption(LiveEvent(id, to, from, HashMap(sc.ctx.targets)), opts.maxByOrNull { aiChance(def.options[it].raw, to, from) } ?: opts.first())
        return true
    }

    /** A scope for an event delivered to [to]: ROOT and THIS are the receiver, FROM the sender, and the event targets of the sender's run are known. */
    fun eventScope(to: String, from: String?, targets: Map<String, Ref>): Scope {
        var sc = Scope(to, to, from)
        sc.ctx.targets.putAll(targets)
        // a state event or unit leader event: ROOT / THIS is the state or the character (the receiving country is its owner)
        val r = targets["__root"]
        if (r != null) {
            val inner = when (r.kind) { 'S' -> r.id.toIntOrNull()?.let { sc.state(it, to) }; 'H' -> sc.character(r.id, to); else -> null }
            if (inner != null) { inner.rootIsThis = true; sc = inner }
        }
        return sc
    }

    // ---- event text: title, description and picture are the first alternative whose trigger holds (`desc = { text = KEY trigger = { ... } }`)

    private fun pickAlternative(raw: Block?, key: String, inner: String, sc: Scope): String? {
        if (raw == null) return null
        for (n in raw.nodes(key)) {
            when (val v = n.value) {
                is Scalar -> return v.text
                is Block -> {
                    val tr = v.block("trigger")
                    if (tr == null || conditions.eval(tr, sc) == Tri.TRUE) v.string(inner)?.let { return it }
                }
            }
        }
        return null
    }

    /** The localisation key of the title / description and the picture sprite of event [def] for [tag] (FROM = [from]). */
    fun eventTitleKey(def: io.cwmobile.data.EventDef, tag: String, from: String?, targets: Map<String, Ref> = emptyMap()): String? = pickAlternative(def.raw, "title", "text", eventScope(tag, from, targets)) ?: def.title
    fun eventDescKey(def: io.cwmobile.data.EventDef, tag: String, from: String?, targets: Map<String, Ref> = emptyMap()): String? = pickAlternative(def.raw, "desc", "text", eventScope(tag, from, targets)) ?: def.desc
    fun eventPicture(def: io.cwmobile.data.EventDef, tag: String, from: String?, targets: Map<String, Ref> = emptyMap()): String? = pickAlternative(def.raw, "picture", "picture", eventScope(tag, from, targets)) ?: def.picture

    /** `ai_chance` of an option: base (default 1) x factor, then the `modifier` blocks whose triggers hold (factor multiplies, add adds). */
    private fun aiChance(o: Block?, to: String, from: String?): Double {
        val a = o?.block("ai_chance") ?: return 1.0
        return modifierWeight(a, eventScope(to, from, emptyMap()))
    }

    /** The `ai_will_do` / `ai_chance` rule: `base` (default 1) x `factor` (default 1), then every `modifier` whose triggers are TRUE multiplies by its `factor` and adds its `add`, in file order. */
    fun modifierWeight(a: Block, sc: Scope): Double {
        var v = (a.double("base") ?: 1.0) * (a.double("factor") ?: 1.0)
        for (m in a.blocks("modifier")) {
            val cond = Block(m.entries.filter { it.key != "factor" && it.key != "add" && it.key != "tooltip" && it.key != "base" })
            if (conditions.eval(cond, sc) != Tri.TRUE) continue
            m.double("factor")?.let { v *= it }
            m.double("add")?.let { v += it }
        }
        return v
    }

    /** Indexes of the options of [id] whose own `trigger` is not definitely false for [tag]. */
    fun visibleOptions(id: String, tag: String, from: String?): List<Int> {
        val def = data.events[id] ?: return emptyList()
        val out = ArrayList<Int>()
        for ((i, o) in def.options.withIndex()) {
            val tr = o.raw?.block("trigger")
            if (tr == null || conditions.evalLenient(tr, Scope(tag, tag, from)) != Tri.FALSE) out.add(i)
        }
        return out
    }

    /** Run the effects of option [index] of a live event. */
    /** What is running (for logs): the focus, event or other source whose effects are being executed. */
    @Volatile var origin: String = ""

    /** Runs [b] with [label] as the logged source. */
    fun runAs(label: String, b: Block, sc: Scope) { val o = origin; origin = label; try { effects.run(b, sc) } finally { origin = o } }

    fun chooseOption(ev: LiveEvent, index: Int) {
        val def = data.events[ev.id] ?: return
        val opt = def.options.getOrNull(index)?.raw ?: return
        val o = origin; origin = "event ${ev.id} option $index"
        try { effects.run(opt, eventScope(ev.tag, ev.from, ev.targets)) } finally { origin = o }
        changed()
        if (ev.tag == playerTag) onNews?.invoke("Event option chosen")
    }

    private fun processScheduled() {
        if (scheduled.isEmpty()) return
        val t = today
        val due = scheduled.filter { it.due <= t }
        if (due.isEmpty()) return
        scheduled.removeAll(due.toSet())
        for (e in due) fireEvent(e.id, e.tag, e.from, e.targets)
    }

    // ---- mean time to happen (player only)

    private var mtth: List<Pair<io.cwmobile.data.EventDef, Double>>? = null

    private fun mtthDays(b: Block): Double? {
        val m = b.block("mean_time_to_happen") ?: return null
        val d = (m.double("days") ?: 0.0) + (m.double("months") ?: 0.0) * 30 + (m.double("years") ?: 0.0) * 365
        return if (d > 0) d else null
    }

    @Synchronized
    fun mtthCandidates(): List<Pair<io.cwmobile.data.EventDef, Double>> {
        mtth?.let { return it }
        val out = ArrayList<Pair<io.cwmobile.data.EventDef, Double>>()
        try {
            for (e in data.events.values) {
                if (e.triggeredOnly || e.type != "country_event") continue
                val raw = e.raw ?: continue
                val d = mtthDays(raw) ?: continue
                val tr = raw.block("trigger") ?: continue
                if (io.cwmobile.data.Triggers.tagMatch(tr, playerTag) == false) continue
                out.add(e to d)
            }
        } catch (t: Throwable) { warn("mtth scan failed: $t") }
        mtth = out
        warn("${out.size} timed events can happen to $playerTag")
        return out
    }

    private fun mtthDay(day: Long) {
        val list = mtth ?: return
        for ((i, p) in list.withIndex()) {
            if ((i + day) % 10 != 0L) continue
            val e = p.first
            val key = "${e.id}|$playerTag"
            if (e.fireOnlyOnce && key in fired) continue
            if (conditions.eval(e.raw?.block("trigger"), Scope(playerTag)) != Tri.TRUE) continue
            val perDay = 1.0 - Math.exp(-1.0 / p.second)
            val p10 = 1.0 - Math.pow(1.0 - perDay, 10.0)
            if (rng.nextDouble() < p10) fireEvent(e.id, playerTag, null)
        }
    }

    // ---- mean time to happen for AI countries

    private var aiMtthAll: List<Pair<io.cwmobile.data.EventDef, Double>>? = null
    private val aiMtthByTag = HashMap<String, List<Pair<io.cwmobile.data.EventDef, Double>>>()
    private val aiMtthNext = HashMap<String, Long>()
    /** Timed events that fired for AI countries (for the plausibility report and the tests). */
    var aiTimedEvents = 0; private set
    /** Timed events of AI countries by event id (the plausibility report lists the most frequent ones). */
    val aiTimedEventCounts = HashMap<String, Int>()

    private fun aiMtthFor(tag: String): List<Pair<io.cwmobile.data.EventDef, Double>> {
        val all = aiMtthAll ?: synchronized(this) {
            aiMtthAll ?: ArrayList<Pair<io.cwmobile.data.EventDef, Double>>().also { out ->
                try {
                    for (e in data.events.values) {
                        if (e.triggeredOnly || e.type != "country_event") continue
                        val raw = e.raw ?: continue
                        val d = mtthDays(raw) ?: continue
                        if (raw.block("trigger") == null) continue
                        out.add(e to d)
                    }
                } catch (t: Throwable) { warn("ai mtth scan failed: $t") }
                aiMtthAll = out
            }
        }
        return aiMtthByTag.getOrPut(tag) { all.filter { io.cwmobile.data.Triggers.tagMatch(it.first.raw?.block("trigger"), tag) != false } }
    }

    /**
     * Timed (`mean_time_to_happen`) country events of AI countries: every 10 days (staggered by tag) each country rolls the events whose `trigger` holds,
     * with p = 1 - exp(-10/days) where days is the base times the `factor` of every matching `modifier` (a factor of 0 blocks the event).
     * SIMPLIFIED: the PC rolls daily; the roll order and the random numbers are this engine's ([rng], seeded).
     */
    private fun aiMtthDay(day: Long, live: Set<String>?, budgetNanos: Long) {
        val t0 = System.nanoTime()
        val order = states.values.toList().sortedBy { it.tag }
        for (cs in order) {
            if (cs.tag == playerTag || !cs.exists || (live != null && cs.tag !in live)) continue
            if ((aiMtthNext[cs.tag] ?: Long.MIN_VALUE) > day) continue
            aiMtthNext[cs.tag] = day + 10 + (cs.tag.hashCode() and 3)
            for ((e, base) in aiMtthFor(cs.tag)) {
                val key = "${e.id}|${cs.tag}"
                if (e.fireOnlyOnce && key in fired) continue
                val raw = e.raw ?: continue
                if (conditions.eval(raw.block("trigger"), Scope(cs.tag)) != Tri.TRUE) continue
                var days = base
                val m = raw.block("mean_time_to_happen")
                if (m != null) for (mod in m.blocks("modifier")) {
                    val f = mod.double("factor") ?: continue
                    val cond = Block(mod.entries.filter { it.key != "factor" && it.key != "tooltip" })
                    if (cond.entries.isEmpty() || conditions.eval(cond, Scope(cs.tag)) == Tri.TRUE) days *= f
                }
                if (days <= 0.0) continue
                val p10 = 1.0 - Math.exp(-10.0 / days)
                if (rng.nextDouble() < p10) { aiTimedEvents++; aiTimedEventCounts.merge(e.id, 1, Int::plus); fireEvent(e.id, cs.tag, null) }
            }
            if (io.cwmobile.military.SimClock.over(t0, budgetNanos)) break
        }
    }

    // ------------------------------------------------------------------ decisions

    /** True when [tag] has taken decision / holds mission [id] (only the player's decisions are kept). */
    fun hasDecision(tag: String, id: String): Boolean = (tag != playerTag && aiDec.isActive(tag, id)) || id in decisions.state(tag).active || id in decisions.missions(tag).active || decisions.state(tag).active.keys.any { it.startsWith("$id|") }

    /** The focus the player is working on, and a country's progress in it as a fraction. */
    var playerFocusProvider: (() -> Pair<String?, Double>)? = null
    fun currentFocusOfPlayer(): String? = playerFocusProvider?.invoke()?.first
    fun focusProgress(tag: String): Double {
        if (tag == playerTag) return playerFocusProvider?.invoke()?.second ?: 0.0
        val cs = state(tag); val f = cs.focus ?: return 0.0
        val l = layoutFor(tag)?.get(f) ?: return 0.0
        return cs.focusDays.toDouble() / layoutFor(tag)!!.daysFor(l.focus).coerceAtLeast(1)
    }

    val decisionById: Map<String, DecisionDef> get() = decisions.byId

    enum class Avail { YES, NO_TRIGGER, NO_PP, ACTIVE, COOLDOWN, USED }

    /** The player's decision state and the rules for every country live in [DecisionEngine]. */
    fun decisionAvailability(d: DecisionDef, target: Ref? = null): Avail = decisions.availability(playerTag, d, target)
    fun decisionVisible(d: DecisionDef, target: Ref? = null): Boolean = decisions.visible(playerTag, d, target)

    /** Take decision [d] for the player. Returns an error text or null on success. */
    fun takeDecision(d: DecisionDef, target: Ref? = null): String? = decisions.take(playerTag, d, target)

    // ------------------------------------------------------------------ the daily tick

    private val AI_PICKS_PER_DAY = 2

    fun setDate(d: LocalDate) { date = d; stamp++ }

    /** Runs a slice of the new game's `on_startup` (the game screen calls this every frame until it is done). */
    fun pumpStartup(budgetNanos: Long) {
        if (script.startupDone || preloading.get() || host?.economy() == null) return
        val live = host?.liveCountries() ?: return
        onActions.startupStep(live, budgetNanos)
    }

    /** Nanoseconds spent per part of [daily] (for the cost report). */
    val prof = HashMap<String, Long>()
    private fun pf(label: String, t0: Long) { prof.merge(label, System.nanoTime() - t0, Long::plus) }

    /** One game day passed ([newDate] is the new date). Political power, expiries, scheduled events, AI focuses, timed events. */
    fun daily(newDate: LocalDate) {
        dailyBegin(newDate)
        while (dailyStep(Long.MAX_VALUE)) { }
    }

    private var dayStepAt = -1
    private var dayDate: LocalDate = LocalDate.of(1936, 1, 1)
    private var dayT0 = 0L
    private var dayLoading = false

    /** Number of parts a day of the script world is cut into. */
    private val DAY_PARTS = 10

    /** Start a day that [dailyStep] runs part by part (a day in progress is finished first). */
    fun dailyBegin(newDate: LocalDate) {
        while (dayStepAt >= 0) dailyStep(Long.MAX_VALUE)
        val t0 = System.nanoTime()
        dayT0 = t0
        date = newDate
        dayDate = newDate
        stamp++
        val t = today
        // while the script libraries load on the worker thread, touching ideas would block the render thread on their lazy lock (1.5 s on the
        // emulator): only the player's country ticks until the load is done (the AI countries lose those few days of political power)
        val loading = preloading.get()
        dayLoading = loading
        for (cs in states.values) {
            if (!cs.exists || (loading && cs.tag != playerTag)) continue
            cs.pp = (cs.pp + ppGain(cs.tag)).coerceIn(ppMin, ppMax)
            if (cs.flagExpiry.isNotEmpty()) {
                val gone = cs.flagExpiry.filter { it.value <= t }.keys
                for (f in gone) { cs.flags.remove(f); cs.flagExpiry.remove(f) }
            }
            if (cs.timedIdeas.isNotEmpty()) {
                val gone = cs.timedIdeas.filter { it.value <= t }.keys.toList()
                for (id in gone) removeIdea(cs.tag, id)
            }
            if (cs.dynMods.isNotEmpty()) {
                val gone = cs.dynMods.filter { it.value <= t }.keys.toList()
                if (gone.isNotEmpty()) { for (id in gone) cs.dynMods.remove(id); cs.modsDirty = true }
            }
        }
        if (globalFlagExpiry.isNotEmpty()) { val gone = globalFlagExpiry.filter { it.value <= t }.keys.toList(); for (f in gone) { globalFlags.remove(f); globalFlagExpiry.remove(f); changed() } }
        io.cwmobile.Perf.slow("fx.loop1", t0); pf("fx.loop1", t0)
        dayStepAt = 0
    }

    val dayInProgress: Boolean get() = dayStepAt >= 0

    /** Run parts of the day in progress until [budgetNanos] is used. Returns true when parts are left. */
    fun dailyStep(budgetNanos: Long): Boolean {
        val t0 = System.nanoTime()
        val t = today
        val loading = dayLoading
        val newDate = dayDate
        while (dayStepAt >= 0) {
            val part = dayStepAt
            when (part) {
                0 -> {
                    val s0 = System.nanoTime(); processScheduled(); io.cwmobile.Perf.slow("fx.scheduled", s0); pf("fx.scheduled", s0)
                    checkBypass(playerTag, 3_000_000L)
                    val s2 = System.nanoTime(); mtthDay(t); io.cwmobile.Perf.slow("fx.mtth", s2); pf("fx.mtth", s2)
                }
                1 -> if (!loading && !preloading.get()) { val sm = System.nanoTime(); try { aiMtthDay(t, host?.liveCountries(), 4_000_000L) } catch (e: Throwable) { warn("ai timed events failed: $e") }; io.cwmobile.Perf.slow("fx.aiMtth", sm) }
                2 -> if (!loading) { val s3 = System.nanoTime(); dip.daily(); io.cwmobile.Perf.slow("fx.dip", s3); pf("fx.dip", s3) }
                3 -> { val s1 = System.nanoTime(); decisions.daily(host?.liveCountries(), loading); io.cwmobile.Perf.slow("fx.decisions", s1); pf("fx.decisions", s1) }
                4 -> if (!loading && host != null) {
                    val s4 = System.nanoTime()
                    if (script.startupDone) onActions.daily(host?.liveCountries(), t, newDate)
                    io.cwmobile.Perf.slow("fx.onActions", s4); pf("fx.onActions", s4)
                }
                5 -> if (!loading && !preloading.get()) { val sd = System.nanoTime(); host?.liveCountries()?.let { aiDec.daily(it.filter { c -> c != playerTag }.sorted(), 3_000_000L) }; io.cwmobile.Perf.slow("fx.aiDecisions", sd) }
                6 -> {
                    host?.economy()?.let { e -> if (e.aiHints == null) e.aiHints = io.cwmobile.ai.AiHintsImpl(this) }
                    if (!loading && !preloading.get()) { val s4 = System.nanoTime(); host?.liveCountries()?.let { ai.daily(it.filter { c -> c != playerTag }.sorted(), t, 3_000_000L) }; io.cwmobile.Perf.slow("fx.aiStrategy", s4) }
                }
                7 -> {
                    // AI focuses wait until the country states are loaded (the first days of a game)
                    aiPicks = 0
                    val live = host?.liveCountries()
                    val tAi = System.nanoTime()
                    if (!preloading.get()) {
                        val order = states.values.toList().sortedBy { it.tag }
                        var i = 0
                        // time budget: the AI focus work of a day stops after AI_BUDGET_NANOS and the rest goes on the next day (round robin)
                        var n = order.size
                        while (n-- > 0) {
                            val cs = order[(aiCursor + i++) % order.size]
                            if (cs.tag == playerTag || !cs.exists) continue
                            if (live != null && cs.tag !in live) continue
                            aiFocusDay(cs, t)
                            if (io.cwmobile.military.SimClock.over(tAi, AI_BUDGET_NANOS)) break
                        }
                        aiCursor = (aiCursor + i) % order.size.coerceAtLeast(1)
                    }
                    io.cwmobile.Perf.slow("fx.aiFocus", tAi); pf("fx.aiFocus", tAi)
                }
                8 -> if (!preloading.get()) {
                    // once a month per country (spread over the days by the tag), within a small budget
                    val live = host?.liveCountries()
                    val sl = System.nanoTime()
                    val slot = newDate.dayOfMonth % 30
                    for (cs in states.values) {
                        if (cs.tag == playerTag || !cs.exists || Math.abs(cs.tag.hashCode()) % 30 != slot) continue
                        if (live != null && cs.tag !in live) continue
                        try { laws.aiMonthly(cs.tag) } catch (_: Throwable) { }
                        if (io.cwmobile.military.SimClock.over(sl, 4_000_000L)) break
                    }
                    io.cwmobile.Perf.slow("fx.laws", sl)
                }
                else -> {
                    val dt = System.nanoTime() - dayT0
                    tickNanos += dt; ticks++; if (dt > maxTickNanos) maxTickNanos = dt
                    if (ticks % 30 == 0) {
                        logger?.invoke("fx: ${String.format("%.2f", tickNanos / 1e6 / ticks)} ms avg per day, ${String.format("%.2f", maxTickNanos / 1e6)} ms max; " + summary())
                    }
                }
            }
            dayStepAt = if (part >= DAY_PARTS - 1) -1 else part + 1
            if (dayStepAt >= 0 && System.nanoTime() - t0 > budgetNanos) return true
        }
        return false
    }

    /** Runs the rest of a day in progress now (before a save, and in tests). */
    fun pumpAll() { while (dayStepAt >= 0) dailyStep(Long.MAX_VALUE) }

    // ------------------------------------------------------------------ reset / save

    fun reset() {
        dayStepAt = -1
        aiMtthNext.clear(); states.clear(); globalFlags.clear(); stateFlags.clear(); fired.clear(); scheduled.clear(); popups.clear(); active.clear()
        for (p in persisted) p.reset(); ai.reset(); war.reset(); aiDec.reset(); planWaits.clear(); dip.reset(); tension.reset(); opinions.reset(); peace.reset(); decisionOnce.clear(); decisionCooldown.clear(); extraSlots.clear(); initIdeas.clear(); initFlags.clear(); layouts.clear(); ancestorCache.clear(); availCache.clear(); factionsBacking = null
        changed()
    }

    fun toSave(): FxSave {
        pumpAll()
        val cs = ArrayList<FxCountrySave>()
        for (c in states.values) {
            val changed = c.tag == playerTag || c.completed.isNotEmpty() || c.focus != null || c.stabAdd != 0.0 || c.wsAdd != 0.0 || c.vars.isNotEmpty() ||
                c.overlord != historyFactions.overlords[c.tag] || c.timedIdeas.isNotEmpty() || c.dynMods.isNotEmpty() || c.techBonuses.isNotEmpty() || c.wargoals.isNotEmpty() ||
                !c.exists || c.ideas != initIdeas[c.tag] || c.flags != initFlags[c.tag]
            if (!changed) continue
            cs.add(FxCountrySave(c.tag, c.pp, c.stabAdd, c.wsAdd, c.exists, c.ideas.toList(), c.flags.toList(), c.flagExpiry.toList(), c.completed.toList(),
                c.focus, c.focusDays, c.vars.toList(), c.overlord, c.timedIdeas.toList(), c.dynMods.filter { it.value != Long.MAX_VALUE }.toList(), c.dynMods.filter { it.value == Long.MAX_VALUE }.keys.toList(),
                c.techBonuses.map { FxTechBonusSave(it.bonus, it.uses, it.categories, it.techs, it.name) }, c.wargoals.map { it.type to it.target }))
        }
        return FxSave(cs, globalFlags.toList(), stateFlags.flatMap { (s, fl) -> fl.map { s to it } }, fired.toList(),
            scheduled.map { FxSchedSave(it.id, it.tag, it.from, it.due, it.news, encodeTargets(it.targets)) }, active.values.map { it.id to it.until }, decisionOnce.toList(),
            decisionCooldown.toList(), extraSlots.toList(),
            ((pendingProvider?.invoke() ?: emptyList()) + popups).map { FxSchedSave(it.id, it.tag, it.from, 0L, false, encodeTargets(it.targets)) },
            factions.all().map { Triple(it.name, it.leader, it.members.toList()) }, dip.serialize(), Gen.write(persisted.associate { it.key to it.save() }).toString())
    }

    private fun encodeTargets(m: Map<String, Ref>): List<String> = m.map { (k, r) -> k + "=" + r.encode() }
    private fun decodeTargets(l: List<String>): Map<String, Ref> { val m = HashMap<String, Ref>(); for (t in l) { val i = t.indexOf('='); if (i > 0) Ref.decode(t.substring(i + 1))?.let { m[t.substring(0, i)] = it } }; return m }

    /** Put the scripted state back. [s] null (an old save) leaves the scenario start state. */
    fun restore(s: FxSave?) {
        reset()
        if (s == null) { script.startupDone = true; return }
        for (c in s.countries) {
            val cs = state(c.tag)
            cs.pp = c.pp; cs.stabAdd = c.stabAdd; cs.wsAdd = c.wsAdd; cs.exists = c.exists
            cs.ideas.clear(); cs.ideas.addAll(c.ideas)
            cs.flags.clear(); cs.flags.addAll(c.flags)
            cs.flagExpiry.clear(); cs.flagExpiry.putAll(c.flagExpiry)
            cs.completed.clear(); cs.completed.addAll(c.completed)
            cs.focus = c.focus; cs.focusDays = c.focusDays
            cs.vars.clear(); cs.vars.putAll(c.vars)
            cs.overlord = c.overlord
            cs.timedIdeas.clear(); cs.timedIdeas.putAll(c.timedIdeas)
            cs.dynMods.clear(); cs.dynMods.putAll(c.dynMods); for (m in c.permMods) cs.dynMods[m] = Long.MAX_VALUE
            cs.techBonuses.clear(); for (b in c.techBonuses) cs.techBonuses.add(TechBonus(b.bonus, b.uses, b.categories, b.techs, b.name))
            cs.wargoals.clear(); for ((t, tg) in c.wargoals) cs.wargoals.add(Wargoal(t, tg))
            cs.modsDirty = true
        }
        globalFlags.addAll(s.globalFlags)
        for ((st, f) in s.stateFlags) stateFlags.getOrPut(st) { LinkedHashSet() }.add(f)
        fired.addAll(s.fired)
        for (e in s.scheduled) scheduled.add(SchedEvent(e.id, e.tag, e.from, e.due, e.news, decodeTargets(e.targets)))
        for ((id, until) in s.active) active[id] = ActiveDecision(id, until)
        decisionOnce.addAll(s.decisionOnce)
        decisionCooldown.putAll(s.decisionCooldown)
        extraSlots.putAll(s.extraSlots)
        for (e in s.pending) popups.add(LiveEvent(e.id, e.tag, e.from, decodeTargets(e.targets)))
        dip.deserialize(s.dip)
        val ext = ScriptState.parse(s.ext)
        for (p in persisted) p.load(ext?.get(p.key))
        // an old save has no `ext` block: its game started long ago, so the new-game on_startup must not run again
        if (s.ext == null) script.startupDone = true
        s.factions?.let { sf -> factionsBacking = Factions().also { it.load(sf); it.overlords.putAll(historyFactions.overlords) } }
        changed()
    }
}
