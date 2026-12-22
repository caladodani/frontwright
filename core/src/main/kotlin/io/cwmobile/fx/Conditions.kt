package io.cwmobile.fx

import io.cwmobile.data.GameDate
import io.cwmobile.game.Tri
import io.cwmobile.script.Block
import io.cwmobile.script.Node
import io.cwmobile.script.Op
import io.cwmobile.script.Scalar
import io.cwmobile.script.Value

typealias TriggerFn = (Node, Scope) -> Tri

/**
 * Trigger evaluation against the live world ([FxWorld]): the common subset of the trigger language. Results are three valued
 * ([Tri]); a trigger this engine does not know is UNKNOWN and is counted in [FxWorld.unsupportedTriggers]. Newer triggers are
 * registered in [handlers] by `ConditionsMore`; the older ones are in [entry].
 */
class Conditions(private val fx: FxWorld) {
    private val data get() = fx.data

    private val LOGIC = setOf("AND", "OR", "NOT", "NOR", "NAND")

    /** Trigger key -> implementation (filled by `ConditionsMore`). */
    val handlers = HashMap<String, TriggerFn>()
    val more = ConditionsMore(fx, this)
    init { more.register() }
    private val AI_FIRST = setOf("fighting_army_strength_ratio", "strength_ratio", "has_army_manpower", "has_army_size", "has_manpower", "has_navy_size", "num_faction_members",
        "is_major", "has_war_with_major", "is_neighbor_of", "is_coastal")
    fun reg(vararg keys: String, fn: TriggerFn) { for (k in keys) handlers[k] = fn }

    /** Evaluate the entries of [b] as an implicit AND. A null block is true. */
    fun eval(b: Block?, s: Scope): Tri {
        if (b == null) return Tri.TRUE
        var unknown = false
        val es = b.entries
        var i = 0
        while (i < es.size) {
            val n = es[i]
            if (n.key == null) { i++; continue }
            val r: Tri
            if (n.key == "if" || n.key == "IF") { val (t, next) = chain(es, i, s, Tri.TRUE); r = t; i = next } else { r = entry(n, s); i++ }
            when (r) {
                Tri.FALSE -> return Tri.FALSE
                Tri.UNKNOWN -> unknown = true
                else -> {}
            }
        }
        return if (unknown) Tri.UNKNOWN else Tri.TRUE
    }

    /**
     * An `if` with its following `else_if` / `else` entries: the first branch whose `limit` holds decides (all of its other triggers must hold); with no branch taken
     * the chain is [none] (true inside an AND, false inside an OR). Returns the result and the index after the chain.
     */
    private fun chain(es: List<io.cwmobile.script.Node>, start: Int, s: Scope, none: Tri): Pair<Tri, Int> {
        var i = start
        var result: Tri? = null
        while (i < es.size) {
            val n = es[i]
            val k = n.key
            val head = i == start
            if (!(head || k == "else_if" || k == "ELSE_IF" || k == "else" || k == "ELSE")) break
            i++
            if (result != null) continue
            val b = n.value as? Block ?: continue
            val lim = if (k == "else" || k == "ELSE") Tri.TRUE else eval(b.block("limit"), s)
            if (lim == Tri.UNKNOWN) { result = Tri.UNKNOWN; continue }
            if (lim == Tri.TRUE) result = eval(Block(b.entries.filter { it.key != "limit" }), s)
        }
        return (result ?: none) to i
    }

    fun anyOf(v: Value, s: Scope): Tri {
        val b = v as? Block ?: return Tri.UNKNOWN
        var unknown = false
        val es = b.entries
        var i = 0
        while (i < es.size) {
            val n = es[i]
            if (n.key == null) { i++; continue }
            val r: Tri
            if (n.key == "if" || n.key == "IF") { val (t, next) = chain(es, i, s, Tri.FALSE); r = t; i = next } else { r = entry(n, s); i++ }
            when (r) { Tri.TRUE -> return Tri.TRUE; Tri.UNKNOWN -> unknown = true; else -> {} }
        }
        return if (unknown) Tri.UNKNOWN else Tri.FALSE
    }

    fun tri(b: Boolean) = if (b) Tri.TRUE else Tri.FALSE

    fun yesno(v: Value): Boolean = (v as? Scalar)?.asBool() ?: true

    /** `x = yes` / `x = no` style trigger: true when the fact equals the wanted value. */
    fun fact(f: Boolean, v: Value): Tri = tri(f == yesno(v))

    fun cmp(op: Op, a: Double, b: Double): Boolean = when (op) {
        Op.LT -> a < b; Op.GT -> a > b; Op.LE -> a <= b; Op.GE -> a >= b; Op.NE -> a != b
        else -> Math.abs(a - b) < 1e-9
    }

    /** Numeric trigger: `key > 5` or `key = 5` (equality means at least for the counting triggers, like the game: `=` is >=). */
    fun num(n: Node, actual: Double, s: Scope, equalsMeansAtLeast: Boolean = true): Tri {
        val want = fx.res.number(n.value, s) ?: return Tri.UNKNOWN
        return tri(if (n.op == Op.EQ && equalsMeansAtLeast) actual >= want else cmp(n.op, actual, want))
    }

    /** Triggers added by other layers (the AI strategy layer): asked before a trigger counts as unsupported; null = not known either. */
    var extra: ((String, Node, Scope) -> Tri?)? = null
    /** Variables the engine computes (`num_equipment_in_armies_k@infantry_equipment`...): asked when a country has no such variable of its own. */
    var extraVar: ((String, String) -> Double?)? = null

    fun tagOf(v: Value?, s: Scope): String? {
        val t = (v as? Scalar)?.text ?: (v as? Block)?.string("tag") ?: return null
        return fx.res.countryArg(t, s)
    }

    fun ecoOf(tag: String) = fx.host?.economy()?.eco(tag)

    fun entry(n: Node, s: Scope): Tri {
        val k = n.key ?: return Tri.UNKNOWN
        val v = n.value
        handlers[k]?.let { h ->
            // the AI layer's reading of these (army manpower, strength ratio...) was tuned against the historical timeline of the AI tests and wins over the generic one
            if (k in AI_FIRST) extra?.let { x -> x(k, n, s)?.let { return it } }
            return h(n, s)
        }
        // the logic words are read without case (`Not`, `NOt` appear in the data)
        if (k.length <= 4 && v is Block && k.uppercase() in LOGIC && k != k.uppercase()) return entry(Node(k.uppercase(), n.op, v, n.line), s)
        when (k) {
            "AND", "and" -> return eval(v as? Block, s)
            "OR", "or" -> return anyOf(v, s)
            // PC behaviour: NOT = { a b } is true when NONE of the children is true (a NOR), not when "a and b" fails
            "NOT", "not" -> return !anyOf(v, s)
            "NOR" -> return !anyOf(v, s)
            "NAND" -> return !eval(v as? Block, s)
            "always" -> return fact(true, v)
            "hidden_trigger", "limit" -> return eval(v as? Block, s)
            "custom_trigger_tooltip" -> return eval(Block((v as? Block)?.entries?.filter { it.key != "tooltip" } ?: emptyList()), s)
            "else", "ELSE", "else_if", "ELSE_IF", "tooltip", "custom_override_tooltip" -> return Tri.TRUE
            "if", "IF" -> {
                val b = v as? Block ?: return Tri.UNKNOWN
                val lim = eval(b.block("limit"), s)
                if (lim == Tri.FALSE) return Tri.TRUE
                if (lim == Tri.UNKNOWN) return Tri.UNKNOWN
                return eval(Block(b.entries.filter { it.key != "limit" }), s)
            }
            "tag", "original_tag" -> { val t = tagOf(v, s) ?: return Tri.UNKNOWN; return tri(t == s.tag) }
            "has_dlc" -> return Tri.TRUE
            "is_debug" -> return fact(false, v)
            "has_government" -> {
                val want = (v as? Scalar)?.text ?: return Tri.UNKNOWN
                val g = governmentOf(s.tag) ?: return Tri.UNKNOWN
                return tri(g == want)
            }
            "has_country_flag" -> {
                val f = (v as? Scalar)?.text ?: (v as? Block)?.string("flag") ?: return Tri.UNKNOWN
                return tri(fx.hasFlag(s.tag, f))
            }
            "has_global_flag" -> { val f = (v as? Scalar)?.text ?: (v as? Block)?.string("flag") ?: return Tri.UNKNOWN; return tri(f in fx.globalFlags) }
            "has_state_flag" -> {
                val st = s.state ?: return Tri.UNKNOWN
                val f = (v as? Scalar)?.text ?: (v as? Block)?.string("flag") ?: return Tri.UNKNOWN
                return tri(fx.stateFlags[st]?.contains(f) == true)
            }
            "has_completed_focus" -> { val f = (v as? Scalar)?.text ?: return Tri.UNKNOWN; return tri(f in fx.state(s.tag).completed) }
            "has_idea" -> { val f = (v as? Scalar)?.text ?: return Tri.UNKNOWN; return tri(f in fx.state(s.tag).ideas) }
            "has_dynamic_modifier" -> { val f = (v as? Block)?.string("modifier") ?: (v as? Scalar)?.text ?: return Tri.UNKNOWN; return tri(f in fx.state(s.tag).dynMods) }
            "has_decision", "has_active_mission" -> { val f = (v as? Scalar)?.text ?: return Tri.UNKNOWN; return tri(fx.hasDecision(s.tag, f)) }
            "has_war" -> return fact(fx.host?.atWar(s.tag) == true, v)
            "has_war_with" -> { val t = tagOf(v, s) ?: return Tri.UNKNOWN; return tri(fx.host?.atWarWith(s.tag, t) == true) }
            "is_subject", "is_puppet" -> return fact(fx.state(s.tag).overlord != null, v)
            "is_subject_of", "is_puppet_of" -> { val t = tagOf(v, s) ?: return Tri.UNKNOWN; return tri(fx.state(s.tag).overlord == t) }
            "is_in_faction" -> return fact(fx.factions.factionOf(s.tag) != null, v)
            "is_faction_leader" -> return fact(fx.factions.isLeader(s.tag), v)
            "is_in_faction_with" -> { val t = tagOf(v, s) ?: return Tri.UNKNOWN; return tri(t != s.tag && fx.factions.sameFaction(s.tag, t)) }
            "is_ally_with" -> { val t = tagOf(v, s) ?: return Tri.UNKNOWN; return tri(t != s.tag && fx.factions.sameFaction(s.tag, t)) }
            "has_wargoal_against" -> { val t = tagOf(v, s) ?: return Tri.UNKNOWN; return tri(fx.dip.hasWargoal(s.tag, t)) }
            "is_justifying_wargoal_against" -> { val t = tagOf(v, s) ?: return Tri.UNKNOWN; return tri(fx.dip.isJustifying(s.tag, t)) }
            "is_guaranteed_by" -> { val t = tagOf(v, s) ?: return Tri.UNKNOWN; return tri(fx.dip.isGuaranteedBy(s.tag, t)) }
            "has_guaranteed" -> { val t = tagOf(v, s) ?: return Tri.UNKNOWN; return tri(fx.dip.isGuaranteedBy(t, s.tag)) }
            "has_military_access_to" -> { val t = tagOf(v, s) ?: return Tri.UNKNOWN; return tri(fx.dip.hasAccess(s.tag, t)) }
            "gives_military_access_to" -> { val t = tagOf(v, s) ?: return Tri.UNKNOWN; return tri(fx.dip.hasAccess(t, s.tag)) }
            "has_offensive_war", "has_defensive_war",
            "has_war_together_with", "has_volunteers_amount_from", "has_operation", "has_spy_network_with",
            "has_autonomy_state", "has_non_aggression_pact_with",
            "is_in_peace_conference" -> return if (v is Scalar && v.asBool() != null) fact(false, v) else Tri.FALSE
            "has_capitulated" -> return fact(fx.host?.capitulated(s.tag) == true, v)
            "exists", "country_exists" -> {
                val t = tagOf(v, s) ?: return Tri.UNKNOWN
                val live = fx.host?.liveCountries()
                return tri(if (live != null) t in live else fx.state(t).exists)
            }
            "is_ai" -> return fact(s.tag != fx.playerTag, v)
            // the default game rule: "historical focus" is on
            "is_historical_focus_on" -> return fact(true, v)
            "date" -> {
                val d = GameDate.parse((v as? Scalar)?.text) ?: return Tri.UNKNOWN
                val ym = java.time.YearMonth.of(d.year, d.month.coerceIn(1, 12))
                val ld = ym.atDay(d.day.coerceIn(1, ym.lengthOfMonth()))
                return tri(when (n.op) { Op.LT -> fx.date < ld; Op.GT -> fx.date > ld; Op.LE -> fx.date <= ld; Op.GE -> fx.date >= ld; Op.NE -> fx.date != ld; else -> fx.date >= ld })
            }
            "has_start_date" -> { val d = GameDate.parse((v as? Scalar)?.text) ?: return Tri.UNKNOWN; return tri(fx.date.year == d.year && fx.date.monthValue == d.month && fx.date.dayOfMonth == d.day) }
            "stability" -> return num(n, fx.stability(s.tag), s, false)
            "war_support" -> return num(n, fx.warSupport(s.tag), s, false)
            "has_stability" -> return num(n, fx.stability(s.tag), s, false)
            "has_war_support" -> return num(n, fx.warSupport(s.tag), s, false)
            "has_political_power" -> return num(n, fx.state(s.tag).pp, s, true)
            "num_of_factories" -> return num(n, ((ecoOf(s.tag)?.let { it.civ + it.mil } ?: 0)).toDouble(), s)
            "num_of_military_factories" -> return num(n, (ecoOf(s.tag)?.mil ?: 0).toDouble(), s)
            "num_of_civilian_factories" -> return num(n, (ecoOf(s.tag)?.civ ?: 0).toDouble(), s)
            "num_of_naval_factories" -> return num(n, (ecoOf(s.tag)?.dock ?: 0).toDouble(), s)
            "num_of_available_civilian_factories" -> return num(n, (ecoOf(s.tag)?.civFree ?: 0).toDouble(), s)
            "num_of_controlled_states" -> return num(n, (fx.host?.controlledStates(s.tag)?.size ?: 0).toDouble(), s)
            "num_of_owned_states" -> return num(n, (fx.host?.ownedStates(s.tag)?.size ?: 0).toDouble(), s)
            "has_tech", "has_technology" -> { val t = (v as? Scalar)?.text ?: return Tri.UNKNOWN; return tri(ecoOf(s.tag)?.researched?.contains(t) == true) }
            "owns_state" -> { val st = fx.res.number(v, s)?.toInt() ?: return Tri.UNKNOWN; return tri(fx.host?.stateOwner(st) == s.tag) }
            "controls_state", "has_full_control_of_state" -> { val st = fx.res.number(v, s)?.toInt() ?: return Tri.UNKNOWN; return tri(fx.host?.stateController(st) == s.tag) }
            "is_owned_by" -> { val st = s.state ?: return Tri.UNKNOWN; val t = tagOf(v, s) ?: return Tri.UNKNOWN; return tri(fx.host?.stateOwner(st) == t) }
            "is_controlled_by", "is_fully_controlled_by" -> { val st = s.state ?: return Tri.UNKNOWN; val t = tagOf(v, s) ?: return Tri.UNKNOWN; return tri(fx.host?.stateController(st) == t) }
            "is_core_of" -> { val st = s.state ?: return Tri.UNKNOWN; val t = tagOf(v, s) ?: return Tri.UNKNOWN; return tri(fx.territory.isCore(st, t)) }
            "free_building_slots" -> {
                val b = v as? Block ?: return Tri.UNKNOWN
                val st = s.state ?: return Tri.UNKNOWN
                val e = ecoOf(s.tag) ?: return Tri.UNKNOWN
                val sim = fx.host?.economy() ?: return Tri.UNKNOWN
                val size = b.nodes("size").firstOrNull()
                val bname = b.string("building")
                val bdef = bname?.let { data.buildingDefs.buildings[it] }
                // shared-slot buildings use the state's free slots; the others (infrastructure, bunkers...) are limited by their maximum level
                val free = if (bdef == null || bdef.sharesSlots) sim.freeSlots(e, st).toDouble()
                else ((if (bdef.maxLevel > 0) bdef.maxLevel else 10) - sim.level(st, bname) - e.builds.count { it.state == st && it.building == bname }).coerceAtLeast(0).toDouble()
                return if (size == null) tri(free > 0) else num(size, free, s, false)
            }
            "check_variable" -> return checkVariable(v, n.op, s)
            "state" -> { val st = s.state ?: return Tri.UNKNOWN; val id = (v as? Scalar)?.asInt() ?: return Tri.UNKNOWN; return tri(st == id) }
            "is_owned_and_controlled_by" -> { val st = s.state ?: return Tri.UNKNOWN; val t = tagOf(v, s) ?: return Tri.UNKNOWN; return tri(fx.host?.stateOwner(st) == t && fx.host?.stateController(st) == t) }
        }
        if (v is Block) {
            if (k == "THIS" || k == "this") return eval(v, s)
            val base = ScopeIter.baseOf(k)
            if (base != null && base in ScopeIter.bases) {
                if (k.startsWith("any_")) return anyScope(k, base, v, s)
                if (k.startsWith("all_")) return allScope(k, base, v, s)
            }
            if (k.startsWith("count_") && k != "count_triggers") fx.noteUnsupportedTrigger(k)
            else if (ScopeKeys.isTriggerScope(k, data) && !k.startsWith("any_") && !k.startsWith("all_") && !k.startsWith("count_") || fx.characters.has(k)) {
                // a scope that does not exist makes the trigger false (an unset event target, a character that is gone)
                val sc = fx.res.path(k, s) ?: return Tri.FALSE
                return eval(v, sc)
            }
        }
        data.scriptedTriggers[k]?.let { body ->
            val b = ScriptLib.expand(body, v)
            val r = eval(b, s)
            // `name = no` negates a scripted trigger
            return if (v is Scalar && v.asBool() == false) !r else r
        }
        // the AI layer first: it implements triggers (fighting_army_strength_ratio...) that the stubs of ConditionsMore only answer false
        extra?.let { x -> x(k, n, s)?.let { return it } }
        more.dynamic(n, s)?.let { return it }
        fx.noteUnsupportedTrigger(k)
        // Stays UNKNOWN (logged once): three-valued logic keeps NOT = { unknown } unknown instead of true. Availability checks
        // (focus, decision, ai_will_do, effect limits) only accept TRUE, so an unknown trigger counts as false there.
        return Tri.UNKNOWN
    }

    /** When set, unknown triggers evaluate to UNKNOWN instead of false (used where an unknown trigger must not block the game, e.g. events fired by effects). */
    var lenient = false

    /** Evaluate with unknown triggers as UNKNOWN. */
    fun evalLenient(b: Block?, s: Scope): Tri { val old = lenient; lenient = true; try { return eval(b, s) } finally { lenient = old } }

    private fun governmentOf(tag: String): String? {
        val p = fx.dip.ruling(tag) ?: return null
        return data.ideologies.firstOrNull { it.id == p || p in it.subtypes }?.id
    }

    /**
     * `check_variable = { var = x value = 5 compare = greater_than }` or `check_variable = { x > 5 }` or `check_variable = { x > y }`; both sides can
     * be variables with scope prefixes (`ROOT.x`, `global.x`).
     */
    private fun checkVariable(v: Value, op: Op, s: Scope): Tri {
        if (v is Scalar) return Tri.UNKNOWN
        val b = v as? Block ?: return Tri.UNKNOWN
        val varNode = b.entries.firstOrNull { it.key != null && it.key != "value" && it.key != "compare" && it.key != "tooltip" } ?: return Tri.UNKNOWN
        val lhsName = if (varNode.key == "var") (varNode.value as? Scalar)?.text ?: return Tri.UNKNOWN else varNode.key!!
        val a = fx.res.number(lhsName, s) ?: extraVar?.invoke(lhsName.removePrefix("var:"), s.tag) ?: 0.0
        val cmpName = b.string("compare")
        val rhsV: Value = if (b.has("value")) b.first("value")!! else varNode.value
        val rhs = (rhsV as? Scalar)?.let { fx.res.number(it.text, s) } ?: fx.res.number(rhsV, s) ?: return Tri.UNKNOWN
        val o = when (cmpName) {
            "greater_than" -> Op.GT; "greater_than_or_equals" -> Op.GE; "less_than" -> Op.LT; "less_than_or_equals" -> Op.LE; "not_equals" -> Op.NE
            "equals" -> Op.EQ; null -> if (varNode.key == "var") Op.EQ else varNode.op else -> Op.EQ
        }
        return tri(if (o == Op.EQ) Math.abs(a - rhs) < 1e-9 else cmp(o, a, rhs))
    }

    private val TRIGGER_SKIP = setOf("tooltip", "limit", "count", "percentage", "include_invisible", "array", "value", "index", "original_tag_to_check")

    /** `any_X = { limit? triggers }`: true when one candidate holds the optional `limit` and the triggers (`count = n` / `percentage` ask for more). */
    private fun anyScope(k: String, base: String, b: Block, s: Scope): Tri {
        val cands = fx.iter.all(base, b, s) ?: return Tri.UNKNOWN.also { fx.noteUnsupportedTrigger(k) }
        val limit = b.block("limit")
        val body = Block(b.entries.filter { it.key !in TRIGGER_SKIP })
        val need = b.int("count")
        val pct = b.double("percentage")
        var hits = 0; var seen = 0
        var unknown = false
        for (c in cands) {
            if (limit != null) { val l = eval(limit, c); if (l == Tri.FALSE) continue; if (l == Tri.UNKNOWN) { unknown = true; continue } }
            seen++
            when (eval(body, c)) {
                Tri.TRUE -> { hits++; if (need == null && pct == null) return Tri.TRUE }
                Tri.UNKNOWN -> unknown = true
                else -> {}
            }
        }
        if (need != null) return if (hits >= need) Tri.TRUE else if (unknown) Tri.UNKNOWN else Tri.FALSE
        if (pct != null) return if (seen > 0 && hits.toDouble() / seen >= pct) Tri.TRUE else if (unknown) Tri.UNKNOWN else Tri.FALSE
        return if (unknown) Tri.UNKNOWN else Tri.FALSE
    }

    /** `all_X = { limit? triggers }`: true when every candidate that holds `limit` holds the triggers. */
    private fun allScope(k: String, base: String, b: Block, s: Scope): Tri {
        val cands = fx.iter.all(base, b, s) ?: return Tri.UNKNOWN.also { fx.noteUnsupportedTrigger(k) }
        val limit = b.block("limit")
        val body = Block(b.entries.filter { it.key !in TRIGGER_SKIP })
        var unknown = false
        for (c in cands) {
            if (limit != null && eval(limit, c) != Tri.TRUE) continue
            when (eval(body, c)) { Tri.FALSE -> return Tri.FALSE; Tri.UNKNOWN -> unknown = true; else -> {} }
        }
        return if (unknown) Tri.UNKNOWN else Tri.TRUE
    }
}
