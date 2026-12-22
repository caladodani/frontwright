package io.cwmobile.fx

import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameData
import io.cwmobile.data.Triggers
import io.cwmobile.script.Block
import io.cwmobile.script.Node
import io.cwmobile.script.Scalar

/**
 * Static coverage of the game's own script: walks every focus tree, event, decision, idea, on_action and scripted effect/trigger of the
 * user's install and counts, per keyword and per occurrence, whether this engine EXECUTES it, keeps its STATE only, ACCEPTS and ignores
 * it, or does not support it at all (UNSUPPORTED). Nothing is executed against the world: effect keys are classified by the interpreter's
 * own tables ([Effects.classify]); trigger keys are classified by probing [Conditions.entry] on a scratch world and checking whether the
 * interpreter reported the key as unsupported (so the trigger numbers are measured against the real interpreter, not a list).
 *
 * "Occurrence" means one effect or trigger line met while walking a script, scripted effects/triggers expanded where they are called
 * (a scripted effect used in 50 focuses counts 50 times). Lines under a scope the engine cannot enter (for example an `every_character`
 * loop that is only accepted) are counted as UNREACHED, never as executed. Tooltip-only lines are not counted at all.
 *
 * Groups: each item (focus, event, decision...) belongs to "ALL" and, when it belongs to a major (GER SOV ENG FRA ITA JAP USA), to that
 * tag and to "MAJ". A focus belongs to the tree that [io.cwmobile.data.FocusTrees.forCountry] gives; an event to the major its file name or
 * `tag =` trigger names; a decision to the major its `allowed`/`visible` names. These attributions are approximations (documented in the README).
 */
class ScriptCoverage(private val data: GameData, private val fx: FxWorld) {
    companion object {
        val MAJORS = listOf("GER", "SOV", "ENG", "FRA", "ITA", "JAP", "USA")
        const val EXEC = 0; const val STATE = 1; const val IGNORED = 2; const val UNSUP = 3; const val UNREACHED = 4
        val KIND_NAMES = listOf("executed", "state-only", "accepted-ignored", "unsupported", "unreached")

        /** Event file name (without .txt) -> major, for events with no tag constraint of their own. */
        val FILE_MAJOR = mapOf(
            "Germany" to "GER", "WUW_Germany" to "GER", "MTG_Germany" to "GER", "WTT_Germany" to "GER",
            "SovietUnion" to "SOV", "NSB_Soviet" to "SOV", "WTT_Soviet" to "SOV",
            "Britain" to "ENG", "MTG_Britain" to "ENG", "WTT_Britain" to "ENG",
            "France" to "FRA", "LaR_France" to "FRA",
            "Italy" to "ITA", "BBA_Italy" to "ITA",
            "Japan" to "JAP", "SEA_Japan" to "JAP", "WTT_Japan" to "JAP",
            "USA" to "USA", "MTG_USA" to "USA",
        )
    }

    /** Counts of one (side, section, group): per kind a total and per key counts. */
    class Tally {
        val total = IntArray(5)
        val keys = Array(5) { HashMap<String, Int>() }
        fun add(kind: Int, key: String) { total[kind]++; keys[kind].merge(key, 1, Int::plus) }
        fun sum() = total.sum()
    }

    /** "E" or "T" | section | group -> tally. */
    val tallies = HashMap<String, Tally>()
    private fun tally(side: String, section: String, group: String) = tallies.getOrPut("$side|$section|$group") { Tally() }

    class Ctx(val section: String, val groups: Set<String>)

    private val probeScope = Scope("GER")
    private val triggerKindCache = HashMap<String, Int>()

    // ------------------------------------------------------------------ recording

    private fun rec(side: String, ctx: Ctx, kind: Int, key: String) { for (g in ctx.groups) tally(side, ctx.section, g).add(kind, key) }

    // ------------------------------------------------------------------ effects

    fun walkEffects(b: Block?, ctx: Ctx, reach: Boolean = true, depth: Int = 0) {
        if (b == null || depth > 30) return
        for (n in b.entries) {
            val k = n.key ?: continue
            val v = n.value
            when (fx.effects.classify(k)) {
                EffKind.TOOLTIP -> continue
                else -> {}
            }
            when {
                k == "limit" -> { walkTriggers(v as? Block, Ctx("limit", ctx.groups), depth + 1); continue }
                k == "hidden_effect" -> walkEffects(v as? Block, ctx, reach, depth + 1)
                k == "if" || k == "IF" || k == "else_if" || k == "ELSE_IF" || k == "else" || k == "ELSE" -> {
                    val vb = v as? Block ?: continue
                    vb.block("limit")?.let { walkTriggers(it, Ctx("limit", ctx.groups), depth + 1) }
                    walkEffects(Block(vb.entries.filter { it.key != "limit" }), ctx, reach, depth + 1)
                }
                k == "random_list" -> {
                    val vb = v as? Block ?: continue
                    for (c in vb.entries) {
                        val cb = c.value as? Block ?: continue
                        val ck = c.key ?: continue
                        if (ck.toDoubleOrNull() != null || ck == "var" ) {
                            for (m in cb.blocks("modifier")) walkTriggers(Block(m.entries.filter { it.key != "factor" && it.key != "add" && it.key != "tooltip" }), Ctx("limit", ctx.groups), depth + 1)
                            walkEffects(Block(cb.entries.filter { it.key != "modifier" }), ctx, reach, depth + 1)
                        }
                    }
                }
                k == "random" -> walkEffects(Block((v as? Block)?.entries?.filter { it.key != "chance" } ?: emptyList()), ctx, reach, depth + 1)
                k == "while_loop_effect" || k == "for_loop_effect" || k == "for_each_scope_loop" -> {
                    val vb = v as? Block ?: continue
                    val ok = reach && fx.effects.loopSupported(k)
                    vb.block("limit")?.let { walkTriggers(it, Ctx("limit", ctx.groups), depth + 1) }
                    walkEffects(Block(vb.entries.filter { it.key !in LOOP_KEYS }), ctx, ok, depth + 1)
                    if (!ok) rec("E", ctx, UNREACHED, k)
                }
                v is Block && (ScopeKeys.isEffectScope(k, data) || fx.characters.has(k)) -> {
                    val supported = fx.effects.scopeSupported(k)
                    val vb = v
                    vb.block("limit")?.let { walkTriggers(it, Ctx("limit", ctx.groups), depth + 1) }
                    walkEffects(Block(vb.entries.filter { it.key != "limit" && it.key != "random_select_amount" && it.key != "tooltip" && it.key != "alternative_tooltip" }), ctx, reach && supported, depth + 1)
                    if (!supported && reach) rec("E", ctx, UNSUP, k)
                }
                else -> {
                    val body = data.scriptedEffects[k]
                    if (body != null) { walkEffects(ScriptLib.expand(body, v), ctx, reach, depth + 1); continue }
                    val kind = when (fx.effects.classify(k)) {
                        EffKind.EXEC -> EXEC
                        EffKind.STATE -> STATE
                        EffKind.IGNORED -> IGNORED
                        else -> UNSUP
                    }
                    rec("E", ctx, if (reach || kind == UNSUP) (if (reach) kind else UNREACHED) else UNREACHED, k)
                }
            }
        }
    }

    private val LOOP_KEYS = setOf("limit", "array", "value", "start", "end", "add", "break", "compare", "index", "tooltip")

    // ------------------------------------------------------------------ triggers

    fun walkTriggers(b: Block?, ctx: Ctx, depth: Int = 0, reach: Boolean = true) {
        if (b == null || depth > 30) return
        for (n in b.entries) {
            val k = n.key ?: continue
            val v = n.value
            when (k) {
                "tooltip", "custom_override_tooltip", "alternative_tooltip", "always" -> continue
            }
            when {
                k.uppercase() in setOf("AND", "OR", "NOT", "NOR", "NAND") || k == "hidden_trigger" || k == "custom_trigger_tooltip" || k == "limit" ->
                    walkTriggers(v as? Block, ctx, depth + 1, reach)
                k == "if" || k == "IF" || k == "else_if" || k == "ELSE_IF" || k == "else" || k == "ELSE" -> {
                    val vb = v as? Block ?: continue
                    walkTriggers(Block(vb.entries), ctx, depth + 1, reach)
                }
                k == "count_triggers" -> walkTriggers(Block((v as? Block)?.entries?.filter { it.key != "amount" && it.key != "tooltip" } ?: emptyList()), ctx, depth + 1, reach)
                v is Block && (ScopeKeys.isTriggerScope(k, data) || fx.characters.has(k)) -> {
                    val supported = triggerKind(n) == EXEC
                    walkTriggers(Block(v.entries.filter { it.key != "count" && it.key != "percentage" && it.key != "tooltip" }), ctx, depth + 1, reach && supported)
                    if (!supported && reach) rec("T", ctx, UNSUP, k)
                }
                else -> {
                    val body = data.scriptedTriggers[k]
                    if (body != null) { walkTriggers(ScriptLib.expand(body, v), ctx, depth + 1, reach); continue }
                    val kind = triggerKind(n)
                    rec("T", ctx, if (reach) kind else UNREACHED, k)
                }
            }
        }
    }

    /** EXEC when the interpreter evaluates the line (the key is known to [Conditions]); UNSUP when it reports the key as unsupported. */
    fun triggerKind(n: Node): Int {
        val k = n.key ?: return UNSUP
        // the verdict depends on the key (not the arguments), so it is cached per key
        triggerKindCache[k]?.let { return it }
        val before = fx.unsupportedTriggers.values.sum()
        // a scope key is probed with an empty body so that the triggers inside it do not count against the key itself
        val probe = if (n.value is Block && ScopeKeys.isTriggerScope(k, data)) Node(k, n.op, Block(emptyList()), n.line) else n
        try { fx.conditions.entry(probe, probeScope) } catch (_: Throwable) { }
        val kind = if (fx.unsupportedTriggers.values.sum() > before) UNSUP else EXEC
        triggerKindCache[k] = kind
        return kind
    }

    // ------------------------------------------------------------------ the walk over the install

    fun walkAll(root: DataRoot = data.root) {
        // focus trees
        val majorTrees = MAJORS.associateWith { data.focusTrees.forCountry(it)?.id }
        for (tree in data.focusTrees.trees) {
            val groups = LinkedHashSet<String>(); groups.add("ALL")
            for ((m, id) in majorTrees) if (id == tree.id) { groups.add(m); groups.add("MAJ") }
            for (f in tree.focuses) walkFocus(f, groups)
        }
        val sharedGroups = setOf("ALL")
        for (f in data.focusTrees.shared.values) walkFocus(f, sharedGroups)

        // events
        for (f in root.listFiles("events", "txt")) {
            val doc = try { root.parse(f).root } catch (_: Throwable) { continue }
            val fileMajor = FILE_MAJOR[f.name.removeSuffix(".txt")]
            for (n in doc.entries) {
                val t = n.key ?: continue
                if (t !in setOf("country_event", "news_event", "state_event", "unit_leader_event", "operative_leader_event")) continue
                val b = n.block ?: continue
                val groups = LinkedHashSet<String>(); groups.add("ALL")
                val tr = b.block("trigger")
                val named = MAJORS.filter { Triggers.tagMatch(tr, it) == true }
                for (m in named) { groups.add(m); groups.add("MAJ") }
                if (named.isEmpty() && fileMajor != null && Triggers.tagMatch(tr, fileMajor) != false) { groups.add(fileMajor); groups.add("MAJ") }
                walkEvent(b, groups)
            }
        }

        // decisions and missions
        for (d in data.decisions.decisions) {
            val raw = d.raw ?: continue
            val groups = LinkedHashSet<String>(); groups.add("ALL")
            for (m in MAJORS) if (Triggers.tagMatch(d.allowed, m) == true || Triggers.tagMatch(d.visible, m) == true || (Triggers.tagMatch(d.allowed, m) == null && Triggers.tagMatch(raw.block("available"), m) == true)) { groups.add(m); groups.add("MAJ") }
            val sec = if (d.mission) "mission" else "decision"
            for (key in listOf("complete_effect", "remove_effect", "timeout_effect")) walkEffects(raw.block(key), Ctx("$sec.effect", groups))
            for (key in listOf("available", "allowed", "visible", "cancel_trigger", "fixed_random_seed", "custom_cost_trigger", "target_trigger", "target_root_trigger", "target_array")) if (key != "target_array" && key != "fixed_random_seed") walkTriggers(raw.block(key), Ctx("$sec.trigger", groups))
            raw.block("ai_will_do")?.let { walkTriggers(Block(it.blocks("modifier").flatMap { m -> m.entries.filter { e -> e.key != "factor" && e.key != "add" } }), Ctx("ai_will_do", groups)) }
        }
        for (c in data.decisions.categories.values) { /* category allowed/visible triggers are small; counted with decisions */
            val groups = setOf("ALL")
            walkTriggers(c.allowed, Ctx("decision.trigger", groups)); walkTriggers(c.visible, Ctx("decision.trigger", groups))
        }

        // ideas
        val gAll = setOf("ALL")
        for (i in data.ideas.values) {
            val raw = i.raw ?: continue
            walkEffects(raw.block("on_add"), Ctx("idea.effect", gAll)); walkEffects(raw.block("on_remove"), Ctx("idea.effect", gAll))
            for (key in listOf("allowed", "allowed_civil_war", "cancel", "visible", "available")) walkTriggers(raw.block(key), Ctx("idea.trigger", gAll))
        }

        // on_actions
        for (f in root.listFiles("common/on_actions", "txt")) {
            val doc = try { root.parse(f).root } catch (_: Throwable) { continue }
            val top = doc.block("on_actions") ?: continue
            for (oa in top.keyed()) {
                val b = oa.block ?: continue
                for (e in b.blocks("effect")) walkEffects(e, Ctx("on_action.effect", gAll))
                for (e in b.blocks("trigger")) walkTriggers(e, Ctx("on_action.trigger", gAll))
            }
        }

        // the scripted libraries on their own (not weighted by use)
        for ((_, body) in data.scriptedEffects) walkEffects(body, Ctx("library.effect", gAll))
        for ((_, body) in data.scriptedTriggers) walkTriggers(body, Ctx("library.trigger", gAll))
    }

    private fun walkFocus(f: io.cwmobile.data.Focus, groups: Set<String>) {
        val raw = f.raw
        walkEffects(raw.block("completion_reward"), Ctx("focus.reward", groups))
        walkEffects(raw.block("select_effect"), Ctx("focus.reward", groups))
        for (key in listOf("available", "bypass", "cancel", "allow_branch", "cancel_if_invalid_trigger")) walkTriggers(raw.block(key), Ctx("focus.trigger", groups))
        raw.block("ai_will_do")?.let { walkTriggers(Block(it.blocks("modifier").flatMap { m -> m.entries.filter { e -> e.key != "factor" && e.key != "add" } }), Ctx("ai_will_do", groups)) }
    }

    private fun walkEvent(b: Block, groups: Set<String>) {
        walkTriggers(b.block("trigger"), Ctx("event.trigger", groups))
        walkEffects(b.block("immediate"), Ctx("event.effect", groups))
        walkEffects(b.block("after"), Ctx("event.effect", groups))
        for (o in b.blocks("option")) {
            walkTriggers(o.block("trigger"), Ctx("event.trigger", groups))
            walkEffects(Block(o.entries.filter { it.key != "trigger" && it.key != "name" && it.key != "ai_chance" }), Ctx("event.effect", groups))
            o.block("ai_chance")?.let { a -> walkTriggers(Block(a.blocks("modifier").flatMap { m -> m.entries.filter { e -> e.key != "factor" && e.key != "add" } }), Ctx("ai_will_do", groups)) }
        }
    }

    // ------------------------------------------------------------------ the dynamic measurement

    /** What one run of a country's script content did (see [playthrough]). */
    class Play(val tag: String, val focuses: Int, val events: Int, val options: Int, val decisions: Int, val missions: Int, val errors: List<String>,
               val attempted: Map<String, Int>, val ran: Map<String, Int>, val unsupported: Map<String, Int>, val unsupportedTriggers: Map<String, Int>, val noWork: Map<String, List<String>> = emptyMap()) {
        val attemptedTotal get() = attempted.values.sum()
        val ranTotal get() = ran.entries.sumOf { Math.min(it.value, attempted[it.key] ?: it.value) }
    }

    /** Events a major gets (by its `tag =` trigger, or by the file the event is in), as raw blocks. */
    private fun eventsOf(root: DataRoot, tag: String): List<Block> {
        val out = ArrayList<Block>()
        for (f in root.listFiles("events", "txt")) {
            val doc = try { root.parse(f).root } catch (_: Throwable) { continue }
            val fileMajor = FILE_MAJOR[f.name.removeSuffix(".txt")]
            for (n in doc.entries) {
                if (n.key !in setOf("country_event", "news_event")) continue
                val b = n.block ?: continue
                val tr = b.block("trigger")
                val named = Triggers.tagMatch(tr, tag) == true
                if (named || (Triggers.tagMatch(tr, tag) == null && fileMajor == tag)) out.add(b)
            }
        }
        return out
    }

    /**
     * Plays the script content of [tag] in the world [fx] (a scratch world: the host is already set): completes every focus of its tree
     * (rewards run, whatever the prerequisites), fires every event attributed to it and takes every option of it, forces every decision of its list and runs
     * every mission's complete and timeout effects. The counters of [FxWorld] say which effect lines were reached and which did their work.
     * This is a measurement of the interpreter on the real data, in one fixed order; the world drifts (wars start, countries are annexed), so a late line may
     * meet a world where its target is gone: such a line is counted as reached and not run.
     */
    fun playthrough(tag: String): Play {
        val errors = ArrayList<String>()
        fx.noWork.clear(); fx.attempted.clear(); fx.ranBy.clear(); fx.unsupportedEffects.clear(); fx.unsupportedTriggers.clear()
        fx.measure = true
        var focuses = 0; var events = 0; var options = 0; var decisions = 0; var missions = 0
        fun guard(what: String, f: () -> Unit) { try { f() } catch (t: Throwable) { if (errors.size < 40) errors.add("$what: $t") } }
        val layout = fx.layoutFor(tag)
        if (layout != null) for (n in layout.nodes) { focuses++; guard("focus ${n.id}") { fx.completeFocus(tag, n.id) } }
        for (b in eventsOf(data.root, tag)) {
            val id = b.string("id") ?: continue
            events++
            guard("event $id") {
                fx.fireEvent(id, tag, null)
                val def = data.events[id]
                if (def != null) {
                    val ev = fx.popups.firstOrNull { it.id == id }
                    if (ev != null) fx.popups.remove(ev)
                    for (i in def.options.indices) { options++; guard("event $id option $i") { fx.chooseOption(LiveEvent(id, tag, null), i) } }
                }
            }
        }
        fx.popups.clear()
        for (d in fx.decisions.candidates(tag)) {
            if (d.targeted) continue
            decisions++
            guard("decision ${d.id}") { fx.decisions.activate(tag, d); fx.decisions.remove(tag, d.id); d.raw?.block("remove_effect")?.let { fx.effects.run(it, Scope(tag)) } }
        }
        for (d in fx.decisions.missionCandidates(tag)) {
            missions++
            guard("mission ${d.id}") {
                d.raw?.block("complete_effect")?.let { fx.effects.run(it, Scope(tag)) }
                d.raw?.block("timeout_effect")?.let { fx.effects.run(it, Scope(tag)) }
            }
        }
        fx.measure = false
        return Play(tag, focuses, events, options, decisions, missions, errors, HashMap(fx.attempted), HashMap(fx.ranBy), HashMap(fx.unsupportedEffects), HashMap(fx.unsupportedTriggers), HashMap(fx.noWork))
    }

    fun playReport(plays: List<Play>): String {
        val sb = StringBuilder()
        sb.append("DYNAMIC MEASUREMENT (each major's focuses, events with every option, decisions and missions played once in a scratch world)\n")
        sb.append(String.format("%-5s %7s %7s %7s %7s %7s | %9s %9s %7s | %6s %6s\n", "tag", "focus", "events", "options", "decis.", "missions", "reached", "did work", "share", "unsup", "errors"))
        var ta = 0; var tr = 0
        for (p in plays) {
            ta += p.attemptedTotal; tr += p.ranTotal
            sb.append(String.format("%-5s %7d %7d %7d %7d %7d | %9d %9d %7s | %6d %6d\n", p.tag, p.focuses, p.events, p.options, p.decisions, p.missions, p.attemptedTotal, p.ranTotal, pct(p.ranTotal, p.attemptedTotal), p.unsupported.values.sum(), p.errors.size))
        }
        sb.append(String.format("ALL   reached %d, did work %d (%s)\n", ta, tr, pct(tr, ta)))
        val gap = HashMap<String, Int>()
        for (p in plays) for ((k, a) in p.attempted) { val d = a - Math.min(a, p.ran[k] ?: 0); if (d > 0) gap.merge(k, d, Int::plus) }
        sb.append("Effects reached but that did no work (top 30): " + gap.entries.sortedByDescending { it.value }.take(30).joinToString(" ") { "${it.key}:${it.value}" } + "\n")
        val uns = HashMap<String, Int>()
        for (p in plays) for ((k, a) in p.unsupported) uns.merge(k, a, Int::plus)
        sb.append("Unsupported effects met (top 30): " + uns.entries.sortedByDescending { it.value }.take(30).joinToString(" ") { "${it.key}:${it.value}" } + "\n")
        sb.append("Samples of lines that did no work:\n")
        for ((k, c) in gap.entries.sortedByDescending { it.value }.take(14)) for (p in plays) { val l = p.noWork[k]; if (!l.isNullOrEmpty()) { sb.append("  $k (${p.tag}): " + l.joinToString(" || ") + "\n"); break } }
        val ut = HashMap<String, Int>()
        for (p in plays) for ((k, a) in p.unsupportedTriggers) ut.merge(k, a, Int::plus)
        sb.append("Unsupported triggers met (top 30): " + ut.entries.sortedByDescending { it.value }.take(30).joinToString(" ") { "${it.key}:${it.value}" } + "\n")
        for (p in plays) if (p.errors.isNotEmpty()) sb.append("ERRORS ${p.tag}: " + p.errors.take(12).joinToString(" | ") + "\n")
        return sb.toString()
    }

    // ------------------------------------------------------------------ reporting

    private fun pct(a: Int, t: Int) = if (t == 0) "-" else String.format("%.1f%%", 100.0 * a / t)

    /** Sum of the tallies of [side] over the sections whose name starts with a prefix in [sections], for [group]. */
    fun sum(side: String, sections: Collection<String>, group: String): Tally {
        val out = Tally()
        for ((k, t) in tallies) {
            val p = k.split("|")
            if (p[0] != side || p[2] != group) continue
            if (sections.none { p[1] == it || p[1].startsWith("$it.") }) continue
            for (i in 0 until 5) { out.total[i] += t.total[i]; for ((kk, c) in t.keys[i]) out.keys[i].merge(kk, c, Int::plus) }
        }
        return out
    }

    /** Executed share of focus rewards + events + decisions (effect lines) for [group]; the "state-only" kind is reported separately. */
    fun executedShare(group: String, countState: Boolean = false): Double {
        val t = sum("E", listOf("focus.reward", "event.effect", "decision.effect", "mission.effect"), group)
        val n = t.sum()
        if (n == 0) return 0.0
        return (t.total[EXEC] + if (countState) t.total[STATE] else 0).toDouble() / n
    }

    fun report(topN: Int = 50): String {
        val sb = StringBuilder()
        val groups = listOf("ALL", "MAJ") + MAJORS
        val effSections = listOf("focus.reward", "event.effect", "decision.effect", "mission.effect", "idea.effect", "on_action.effect", "limit")
        sb.append("SCRIPT COVERAGE (occurrences; effects counted per effect line, triggers per trigger line; scripted effects/triggers expanded at each call)\n\n")
        sb.append("== Effects: focus rewards + events + decisions + missions (the 90% target set) ==\n")
        sb.append(String.format("%-5s %9s %9s %9s %9s %9s %9s %9s\n", "group", "total", "exec", "exec%", "state", "ignored", "unsup", "unreach"))
        for (g in groups) {
            val t = sum("E", listOf("focus.reward", "event.effect", "decision.effect", "mission.effect"), g)
            sb.append(String.format("%-5s %9d %9d %9s %9d %9d %9d %9d  (exec+state %s)\n", g, t.sum(), t.total[EXEC], pct(t.total[EXEC], t.sum()), t.total[STATE], t.total[IGNORED], t.total[UNSUP], t.total[UNREACHED], pct(t.total[EXEC] + t.total[STATE], t.sum())))
        }
        sb.append("\n== Effects per section (ALL) ==\n")
        for (s in listOf("focus.reward", "event.effect", "decision.effect", "mission.effect", "idea.effect", "on_action.effect", "library.effect")) {
            val t = sum("E", listOf(s), "ALL")
            sb.append(String.format("%-16s total %7d  exec %s  state %s  ignored %s  unsup %s  unreached %s\n", s, t.sum(), pct(t.total[EXEC], t.sum()), pct(t.total[STATE], t.sum()), pct(t.total[IGNORED], t.sum()), pct(t.total[UNSUP], t.sum()), pct(t.total[UNREACHED], t.sum())))
        }
        sb.append("\n== Triggers per section (ALL; the interpreter reports unknown keys) ==\n")
        for (s in listOf("focus.trigger", "event.trigger", "decision.trigger", "mission.trigger", "idea.trigger", "on_action.trigger", "ai_will_do", "limit", "library.trigger")) {
            val t = sum("T", listOf(s), "ALL")
            sb.append(String.format("%-16s total %7d  supported %s  unsupported %s  unreached %s\n", s, t.sum(), pct(t.total[EXEC], t.sum()), pct(t.total[UNSUP], t.sum()), pct(t.total[UNREACHED], t.sum())))
        }
        val tm = sum("T", listOf("focus.trigger", "event.trigger", "decision.trigger", "mission.trigger", "ai_will_do", "limit"), "MAJ")
        sb.append(String.format("MAJ triggers (focus+event+decision+ai+limit): total %d supported %s unsupported %s unreached %s\n", tm.sum(), pct(tm.total[EXEC], tm.sum()), pct(tm.total[UNSUP], tm.sum()), pct(tm.total[UNREACHED], tm.sum())))

        fun top(title: String, side: String, sections: List<String>, group: String, kinds: List<Int>, n: Int) {
            val t = sum(side, sections, group)
            val m = HashMap<String, Int>()
            for (kd in kinds) for ((k, c) in t.keys[kd]) m.merge(k, c, Int::plus)
            sb.append("\n== $title ==\n")
            var i = 1
            for ((k, c) in m.entries.sortedByDescending { it.value }.take(n)) { sb.append(String.format("%3d. %-48s %6d\n", i++, k, c)); }
        }
        top("Top $topN UNSUPPORTED effects (ALL groups: focus+event+decision+mission+idea+on_action)", "E", effSections.filter { it != "limit" }, "ALL", listOf(UNSUP), topN)
        top("Top $topN UNSUPPORTED effects (MAJ: focus+event+decision+mission)", "E", listOf("focus.reward", "event.effect", "decision.effect", "mission.effect"), "MAJ", listOf(UNSUP), topN)
        top("Top 30 ACCEPTED-IGNORED effects (MAJ)", "E", listOf("focus.reward", "event.effect", "decision.effect", "mission.effect"), "MAJ", listOf(IGNORED), 30)
        top("Top 30 state-only effects (MAJ)", "E", listOf("focus.reward", "event.effect", "decision.effect", "mission.effect"), "MAJ", listOf(STATE), 30)
        top("Top 15 UNREACHED effects (MAJ)", "E", listOf("focus.reward", "event.effect", "decision.effect", "mission.effect"), "MAJ", listOf(UNREACHED), 15)
        top("Top $topN UNSUPPORTED triggers (ALL)", "T", listOf("focus.trigger", "event.trigger", "decision.trigger", "mission.trigger", "idea.trigger", "on_action.trigger", "ai_will_do", "limit"), "ALL", listOf(UNSUP), topN)
        sb.append("\n== FULL LISTS (MAJ, focus+event+decision+mission effects; ALL triggers) ==\n")
        for ((nm, kd) in listOf("unsupported" to UNSUP, "ignored" to IGNORED, "state-only" to STATE, "unreached" to UNREACHED)) {
            val t = sum("E", listOf("focus.reward", "event.effect", "decision.effect", "mission.effect"), "MAJ")
            sb.append("E $nm: " + t.keys[kd].entries.sortedByDescending { it.value }.joinToString(" ") { "${it.key}:${it.value}" } + "\n")
        }
        run { val t = sum("T", listOf("focus.trigger", "event.trigger", "decision.trigger", "mission.trigger", "idea.trigger", "ai_will_do", "limit"), "MAJ"); sb.append("T unsupported (MAJ): " + t.keys[UNSUP].entries.sortedByDescending { it.value }.joinToString(" ") { "${it.key}:${it.value}" } + "\n") }
        top("Top 30 UNSUPPORTED triggers (MAJ)", "T", listOf("focus.trigger", "event.trigger", "decision.trigger", "mission.trigger", "ai_will_do", "limit"), "MAJ", listOf(UNSUP), 30)
        return sb.toString()
    }
}

/** Which keys open a scope (a country, state, character...) in effect and trigger blocks. Used by the coverage walk and the interpreter. */
object ScopeKeys {
    private val EXTRA_EFFECT_SCOPES = setOf("ROOT", "FROM", "PREV", "THIS", "OWNER", "CONTROLLER", "OVERLORD", "owner", "controller", "capital_scope", "capital", "overlord", "faction_leader", "occupied_country_tag", "original_tag_scope", "root", "from", "prev", "this")
    private val DOTTED = Regex("^(ROOT|FROM|PREV|THIS|OWNER|CONTROLLER|OVERLORD|owner|controller|overlord|capital_scope|prev|root|from|this|faction_leader)(\\.[A-Za-z_]+)+$")

    /** `FROM.FROM`, `ROOT.owner`... */
    fun dotted(k: String) = DOTTED.matches(k)

    /** Three upper case letters or digits: a country tag. With [data] the tag has to exist there, or be a dynamic tag (any 3 letter name is accepted for those). */
    fun isTagKey(k: String, data: GameData?): Boolean = k.length == 3 && k.all { it.isUpperCase() || it.isDigit() } && !k.all { it.isDigit() } && (data == null || data.tags.containsKey(k) || data.countries.containsKey(k) || k !in NOT_TAGS)

    private val NOT_TAGS = setOf("AND", "NOT", "NOR", "OR", "IF", "ELSE", "TAG", "YES")

    private fun commonScope(k: String, data: GameData?): Boolean =
        isTagKey(k, data) || (k.isNotEmpty() && k.all { it.isDigit() }) || k.startsWith("event_target:") || k.startsWith("var:") || k.startsWith("global.") || dotted(k)

    fun isEffectScope(k: String, data: GameData?): Boolean =
        commonScope(k, data) || k in EXTRA_EFFECT_SCOPES ||
            ((k.startsWith("every_") || k.startsWith("random_")) && k != "random_list" && k != "random" && !k.startsWith("random_select") && k != "random_in_array")

    fun isTriggerScope(k: String, data: GameData?): Boolean =
        commonScope(k, data) || k in EXTRA_EFFECT_SCOPES || k.startsWith("any_") || k.startsWith("all_") || k.startsWith("count_") && k != "count_triggers" || k == "has_event_target_scope"
}
