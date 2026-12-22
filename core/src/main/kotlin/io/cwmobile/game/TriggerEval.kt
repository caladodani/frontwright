package io.cwmobile.game

import io.cwmobile.data.GameData
import io.cwmobile.data.GameDate
import io.cwmobile.data.dated
import io.cwmobile.script.Block
import io.cwmobile.script.Scalar
import io.cwmobile.script.Value

/** Three-valued result: triggers this engine cannot evaluate are [UNKNOWN] instead of being guessed silently. */
enum class Tri {
    TRUE, FALSE, UNKNOWN;

    operator fun not(): Tri = when (this) { TRUE -> FALSE; FALSE -> TRUE; UNKNOWN -> UNKNOWN }
}

/**
 * Facts a trigger is evaluated against: the country in scope and the game state at day one. Everything beyond tag,
 * government, date, completed focuses, start flags and ideas is UNKNOWN. This is deliberately a small subset of the
 * trigger language (see [TriggerEval]).
 */
class TriggerCtx(
    val data: GameData,
    val tag: String,
    val date: GameDate,
    val completedFocuses: () -> Set<String> = { emptySet() },
    /** Flags set at start by history (set_country_flag in the country file). */
    val countryFlags: Set<String> = emptySet(),
    val isPlayer: Boolean = true,
    /** Root country for ROOT.* and for scripted localisation (Root). */
    val rootTag: String = tag,
) {
    fun withTag(t: String) = if (t == tag) this else TriggerCtx(data, t, date, completedFocuses, flagsOf(data, t, date), isPlayer && t == rootTag, rootTag)

    private val startCache by lazy { data.countryStart(tag, date) }
    val rulingParty: String? get() = startCache?.rulingParty

    /** Ideology group of the ruling party (government), e.g. nazism -> fascism. */
    val government: String? by lazy {
        val p = rulingParty
        if (p == null) null else data.ideologies.firstOrNull { it.id == p || p in it.subtypes }?.id
    }

    val ideas: Set<String> by lazy { io.cwmobile.data.Politics.ideasOf(data, tag, date).toSet() }

    companion object {
        fun flagsOf(data: GameData, tag: String, date: GameDate): Set<String> {
            val s = data.countryStart(tag, date) ?: return emptySet()
            val out = HashSet<String>()
            fun take(b: Block) {
                for (n in b.entries) if (n.key == "set_country_flag") {
                    when (val v = n.value) { is Scalar -> out.add(v.text); is Block -> v.string("flag")?.let { out.add(it) } }
                }
            }
            take(s.raw)
            for ((d, b) in s.raw.dated()) { if (d > date) break; take(b) }
            return out
        }
    }
}

/**
 * Evaluates the common cheap subset of Paradox triggers: boolean combinators, tag, original_tag, has_government,
 * has_dlc, flags (country flags from history only; global/state/dynamic flags are false at start), has_completed_focus,
 * has_idea, date tests, is_debug/is_ai, plus `TAG = { ... }` country scopes. Anything else is UNKNOWN.
 */
object TriggerEval {
    private val FALSE_AT_START = setOf(
        "has_global_flag", "has_state_flag", "has_dynamic_modifier", "has_cosmetic_tag", "is_debug", "has_war", "has_war_with",
        "is_subject", "is_subject_of", "has_autonomy_state", "is_in_faction", "is_in_faction_with", "has_capitulated",
        "is_puppet_of", "has_war_together_with", "is_faction_leader", "has_decision", "has_active_mission", "has_event_target",
        "has_wargoal_against", "has_offensive_war", "has_defensive_war", "is_at_war_with", "has_volunteers_amount_from",
        "is_justifying_wargoal_against", "has_political_power_of_at_least", "has_operation", "has_spy_network_with",
        "has_mission", "is_ally_with",
    )

    private val ANY_SCOPES = setOf("any_other_country", "any_country", "any_neighbor_country", "any_allied_country", "any_enemy_country", "any_subject_country", "any_state", "any_owned_state", "any_controlled_state", "any_core_state")
    private val FLAG_KEYS = setOf("has_country_flag", "has_global_flag", "has_state_flag", "has_decision", "has_active_mission")

    /** True when [b] holds nothing but flag tests (combined with AND/OR/NOT): those are false for every country at start. */
    private fun onlyFlagTests(b: Block): Boolean = b.entries.all { n ->
        val k = n.key ?: return@all false
        val v = n.value
        (k in FLAG_KEYS) || ((k == "AND" || k == "OR" || k == "NOT" || k == "NOR") && v is Block && onlyFlagTests(v))
    }

    /** Evaluate every entry of [b] as an implicit AND. */
    fun evalBlock(b: Block?, c: TriggerCtx): Tri {
        if (b == null) return Tri.TRUE
        var unknown = false
        for (n in b.entries) {
            val k = n.key ?: continue
            when (evalEntry(k, n.value, c)) {
                Tri.FALSE -> return Tri.FALSE
                Tri.UNKNOWN -> unknown = true
                else -> {}
            }
        }
        return if (unknown) Tri.UNKNOWN else Tri.TRUE
    }

    private fun anyOf(v: Value, c: TriggerCtx): Tri {
        val b = v as? Block ?: return Tri.UNKNOWN
        var unknown = false
        for (n in b.entries) {
            val k = n.key ?: continue
            when (evalEntry(k, n.value, c)) { Tri.TRUE -> return Tri.TRUE; Tri.UNKNOWN -> unknown = true; else -> {} }
        }
        return if (unknown) Tri.UNKNOWN else Tri.FALSE
    }

    private fun yes(v: Value): Boolean? = (v as? Scalar)?.asBool()

    private fun bool(r: Boolean, v: Value): Tri = (yes(v) ?: true).let { if (it == r) Tri.TRUE else Tri.FALSE }

    fun evalEntry(k: String, v: Value, c: TriggerCtx): Tri {
        when (k) {
            "AND" -> return evalBlock(v as? Block, c)
            "OR" -> return anyOf(v, c)
            "NOT" -> return !evalBlock(v as? Block, c)
            "NOR" -> return !anyOf(v, c)
            "NAND" -> return !evalBlock(v as? Block, c)
            "always" -> return bool(true, v)
            "hidden_trigger" -> return evalBlock(v as? Block, c)
            "custom_trigger_tooltip" -> return evalBlock((v as? Block)?.let { withoutTooltip(it) }, c)
            "tag" -> return if ((v as? Scalar)?.text == c.tag) Tri.TRUE else if (v is Scalar) Tri.FALSE else Tri.UNKNOWN
            "original_tag" -> return if ((v as? Scalar)?.text == c.tag) Tri.TRUE else if (v is Scalar) Tri.FALSE else Tri.UNKNOWN
            "has_government" -> { val g = c.government ?: return Tri.UNKNOWN; return if (g == (v as? Scalar)?.text) Tri.TRUE else Tri.FALSE }
            "has_country_leader_ideology" -> {
                val p = c.rulingParty ?: return Tri.UNKNOWN
                val want = (v as? Scalar)?.text ?: return Tri.UNKNOWN
                return if (p == want || c.government == want) Tri.TRUE else Tri.UNKNOWN
            }
            "has_dlc" -> return Tri.TRUE
            "has_country_flag" -> {
                val f = (v as? Scalar)?.text ?: (v as? Block)?.string("flag") ?: return Tri.UNKNOWN
                return if (f in c.countryFlags) Tri.TRUE else Tri.FALSE
            }
            "has_completed_focus" -> {
                val f = (v as? Scalar)?.text ?: return Tri.UNKNOWN
                return if (f in c.completedFocuses()) Tri.TRUE else Tri.FALSE
            }
            "has_idea" -> { val f = (v as? Scalar)?.text ?: return Tri.UNKNOWN; return if (f in c.ideas) Tri.TRUE else Tri.UNKNOWN }
            "is_ai" -> return bool(!c.isPlayer, v)
            "is_historical_focus_on" -> return Tri.UNKNOWN
            "date" , "has_start_date" -> return Tri.UNKNOWN
            "threat" , "num_of_factories" -> return Tri.UNKNOWN
        }
        if (k in FALSE_AT_START) return bool(false, v)
        // current date comparisons are handled by the caller through year/date triggers when needed
        val sc = k
        if (sc.length == 3 && sc.all { it.isUpperCase() || it.isDigit() } && v is Block) {
            if (c.data.countries.containsKey(sc) || c.data.tags.containsKey(sc)) return evalBlock(v, c.withTag(sc))
        }
        if (k in ANY_SCOPES && v is Block) return if (onlyFlagTests(v) && evalBlock(v, c) == Tri.FALSE) Tri.FALSE else Tri.UNKNOWN
        if (sc == "ROOT" || sc == "THIS") return evalBlock(v as? Block, c)
        return Tri.UNKNOWN
    }

    /**
     * Visibility at the current date: `allowed` and `visible` are evaluated with the start-of-game facts (tag, government, DLC,
     * flags set by history, completed focuses). A definite false hides it, a definite true shows it, and an expression this
     * engine cannot evaluate shows it only when `allowed` names the player's tag, so country-specific decisions stay and
     * generic situational ones do not.
     */
    fun decisionShown(ctx: TriggerCtx, allowed: Block?, visible: Block?): Boolean {
        val a = TriggerEval.evalBlock(allowed, ctx)
        val v = TriggerEval.evalBlock(visible, ctx)
        if (a == Tri.FALSE || v == Tri.FALSE) return false
        if (a == Tri.TRUE && v == Tri.TRUE) return true
        return io.cwmobile.data.Triggers.tagMatch(allowed, ctx.tag) == true
    }

    private fun withoutTooltip(b: Block): Block = Block(b.entries.filter { it.key != "tooltip" })
}
