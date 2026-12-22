package io.cwmobile.fx

import io.cwmobile.script.Block

/**
 * `common/on_actions`: scripts the game runs when something happens. Every file may add blocks for the same action; all of them run.
 * Supported hooks and what the engine passes (ROOT, FROM follow the comments of the install's files):
 *  - `on_startup` once per new game (global: the effects name their countries; their `events` / `random_events` go to every country),
 *  - `on_daily`, `on_weekly`, `on_monthly` for every existing country (ROOT = the country) and the `_TAG` variants for that country,
 *  - `on_declare_war` / `on_war_relation_added` (ROOT attacker, FROM defender), `on_war` (ROOT = country that joined), `on_capitulation` and
 *    `on_capitulation_immediate` (ROOT capitulated, FROM winner), `on_peace` (ROOT = each country of a ended war), `on_annex` (ROOT annexer, FROM annexed),
 *    `on_puppet` / `on_release_as_puppet` (ROOT puppet, FROM overlord), `on_release_as_free`, `on_create_faction`, `on_join_faction` / `on_leave_faction`,
 *    `on_ruling_party_change`, `on_government_change`, `on_new_term_election`.
 * Not fired (no system behind them): the unit leader, ace, operative, MIO, nuke, paradrop, border war and exile hooks, `on_state_control_changed`.
 *
 * `random_events = { weight = event ... }` picks one entry by weight (an entry `0` or an event whose own trigger is false does nothing); `events = { id }` fires all.
 */
class OnActions(private val fx: FxWorld) {
    private val data get() = fx.data

    private val actions: Map<String, List<Block>> by lazy {
        val out = HashMap<String, MutableList<Block>>()
        for (f in data.root.listFiles("common/on_actions", "txt")) {
            val doc = try { data.root.parse(f).root } catch (_: Throwable) { continue }
            val top = doc.block("on_actions") ?: doc
            for (n in top.keyed()) { val b = n.block ?: continue; if (n.key!!.startsWith("on_")) out.getOrPut(n.key!!) { ArrayList() }.add(b) }
        }
        out
    }

    fun has(name: String) = actions.containsKey(name)
    fun names(): Set<String> = actions.keys

    /** Fire [name] for [root] with FROM = [from]. */
    fun fire(name: String, root: String, from: String? = null) {
        val list = actions[name] ?: return
        val sc0 = Scope(root, root, from)
        val t0 = System.nanoTime()
        for (b in list) run(name, b, sc0)
        fx.prof.merge("oa:$name", System.nanoTime() - t0, Long::plus)
    }

    private fun run(name: String, b: Block, sc: Scope) {
        for (e in b.blocks("effect")) fx.runAs("on_action $name", e, sc.fresh())
        for (ev in b.blocks("events")) for (id in ev.items()) if (id != "0") fx.fireEvent(id, sc.tag, sc.from)
        for (re in b.blocks("random_events")) {
            val opts = re.keyed().mapNotNull { n -> val w = n.key!!.toDoubleOrNull() ?: return@mapNotNull null; val id = n.scalar?.text ?: return@mapNotNull null; w to id }
            val total = opts.sumOf { it.first }
            if (total <= 0.0) continue
            var r = fx.rng.nextDouble() * total
            for ((w, id) in opts) { r -= w; if (r <= 0) { if (id != "0") fx.fireEvent(id, sc.tag, sc.from); break } }
        }
    }

    // ------------------------------------------------------------------ the calendar hooks

    /**
     * Called once a day with the live countries. `on_daily` runs for every country each day; `on_weekly` and `on_monthly` run once per 7 and 30 days for each
     * country, staggered by a number made from its tag (the PC game staggers them too) so that a day never pays for all countries at once. A 30 day period
     * stands for the month: an `on_monthly` that expects the first of the month is not honoured by this engine.
     */
    fun daily(live: Set<String>?, today: Long, date: java.time.LocalDate) {
        val countries = (live ?: fx.allStates().filter { it.exists }.map { it.tag }.toSet()).sorted()
        val hasDaily = "on_daily" in actions; val hasWeekly = "on_weekly" in actions; val hasMonthly = "on_monthly" in actions
        for (tag in countries) {
            val h = (tag.hashCode() and 0x7fffffff).toLong()
            if (hasDaily) fire("on_daily", tag)
            if ("on_daily_$tag" in actions) fire("on_daily_$tag", tag)
            if ((today + h) % 7 == 0L) { if (hasWeekly) fire("on_weekly", tag); if ("on_weekly_$tag" in actions) fire("on_weekly_$tag", tag) }
            if ((today + h) % 30 == 0L) { if (hasMonthly) fire("on_monthly", tag); if ("on_monthly_$tag" in actions) fire("on_monthly_$tag", tag) }
        }
    }

    private val IF_KEYS = setOf("if", "IF", "else_if", "ELSE_IF", "else", "ELSE")

    /** The work of `on_startup` as small pieces (one top-level effect, or an if/else chain, or one event for one country), in file order. */
    private fun startupTasks(live: Collection<String>): List<() -> Unit> {
        val out = ArrayList<() -> Unit>()
        val list = actions["on_startup"] ?: return out
        val sc = Scope(fx.playerTag)
        for (b in list) {
            for (e in b.blocks("effect")) {
                var group = ArrayList<io.cwmobile.script.Node>()
                fun flush() { if (group.isNotEmpty()) { val g = Block(group); out.add { fx.runAs("on_startup", g, sc.fresh()) }; group = ArrayList() } }
                for (n in e.entries) {
                    val k = n.key ?: continue
                    if (k !in IF_KEYS || k == "if" || k == "IF") flush()
                    group.add(n)
                }
                flush()
            }
            for (tag in live) for (ev in b.blocks("events")) for (id in ev.items()) if (id != "0") out.add { fx.fireEvent(id, tag, null) }
            for (tag in live) for (re in b.blocks("random_events")) out.add { pickRandom(re)?.let { id -> fx.fireEvent(id, tag, null) } }
        }
        return out
    }

    private fun pickRandom(re: Block): String? {
        val opts = re.keyed().mapNotNull { n -> val w = n.key!!.toDoubleOrNull() ?: return@mapNotNull null; val id = n.scalar?.text ?: return@mapNotNull null; w to id }
        val total = opts.sumOf { it.first }
        if (total <= 0.0) return null
        var r = fx.rng.nextDouble() * total
        for ((w, id) in opts) { r -= w; if (r <= 0) return id.takeIf { it != "0" } }
        return null
    }

    private var tasks: List<() -> Unit>? = null

    /**
     * Runs pieces of the new game's `on_startup` until [budgetNanos] is used (at least one piece), remembering how far it got in the script state so that a
     * save made in the middle continues there. Returns true when the start is complete.
     */
    fun startupStep(live: Collection<String>, budgetNanos: Long): Boolean {
        if (fx.script.startupDone) return true
        val list = tasks ?: startupTasks(live).also { tasks = it }
        val t0 = System.nanoTime()
        while (fx.script.startupIndex < list.size) {
            val i = fx.script.startupIndex++
            try { list[i]() } catch (t: Throwable) { fx.warn("on_startup piece $i failed: $t") }
            if (io.cwmobile.military.SimClock.over(t0, budgetNanos)) break
        }
        if (fx.script.startupIndex >= list.size) { fx.script.startupDone = true; tasks = null; fx.changed() }
        return fx.script.startupDone
    }

    /** The whole start at once (tests and tools). */
    fun startup(live: Collection<String>) { while (!startupStep(live, Long.MAX_VALUE)) { } }
}
