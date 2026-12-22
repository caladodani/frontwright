package io.cwmobile.fx

import io.cwmobile.script.Block
import io.cwmobile.script.Scalar
import io.cwmobile.script.Value

/**
 * Names -> scopes and variables for effects and triggers: `ROOT`, `FROM.FROM`, `PREV`, `event_target:x`, `var:x`, tags, state ids, character ids
 * as scopes; `x`, `global.x`, `ROOT.x`, `var:x` as variables (temp variables first for names without a prefix).
 *
 * SIMPLIFICATIONS (not the PC rules): temporary variables are one flat table per run of script (not per scope); a variable that holds a scope
 * is kept as a [Ref] next to the numeric variables; `[?var]` text interpolation in names is not supported; a number used as a scope with
 * `var:` is read as a state id.
 */
class Resolver(private val fx: FxWorld) {
    private val data get() = fx.data
    private val ss get() = fx.script

    private val SCOPE_WORDS = setOf("ROOT", "FROM", "PREV", "THIS", "root", "from", "prev", "this", "OWNER", "owner", "CONTROLLER", "controller", "capital_scope", "overlord", "faction_leader", "global")

    fun isTag(k: String) = ScopeKeys.isTagKey(k, data) || (k.length == 3 && k.all { it.isUpperCase() || it.isDigit() } && fx.tagExists(k))

    // ------------------------------------------------------------------ scopes

    /** The scope a single token names, seen from [s]; null when it names nothing (yet). */
    fun token(tok: String, s: Scope): Scope? {
        when (tok) {
            "ROOT", "root" -> return s.rootScope
            "FROM", "from" -> return s.fromScope
            "PREV", "prev" -> return s.prevScope
            "THIS", "this" -> return s
            "OWNER", "owner" -> {
                if (s.state != null) { val o = fx.host?.stateOwner(s.state) ?: return null; return s.country(o) }
                return s.country(s.tag)
            }
            "CONTROLLER", "controller" -> { val st = s.state ?: return null; val o = fx.host?.stateController(st) ?: return null; return s.country(o) }
            "capital_scope", "capital" -> { val st = fx.capitalOf(s.tag) ?: return null; return s.state(st, fx.host?.stateOwner(st) ?: s.tag) }
            "overlord", "OVERLORD" -> { val o = fx.state(s.tag).overlord ?: return null; return s.country(o) }
            "faction_leader" -> { val l = fx.factions.factionOf(s.tag)?.leader ?: return null; return s.country(l) }
        }
        if (tok.startsWith("event_target:")) return ref(fx.eventTarget(tok.substring(13), s), s)
        if (tok.startsWith("var:")) return varScope(tok.substring(4), s)
        if (tok.isNotEmpty() && tok.all { it.isDigit() }) { val id = tok.toInt(); return s.state(id, fx.host?.stateOwner(id)) }
        if (isTag(tok)) return s.country(tok)
        if (tok.length > 4 && '_' in tok) { val o = fx.characters.ownerOf(tok); if (o != null || fx.characters.has(tok)) return s.character(tok, o) }
        return null
    }

    /** `a.b.c`: each part is a scope relative to the previous one. */
    fun path(p: String, s: Scope): Scope? {
        if (p.indexOf('.') < 0) return token(p, s)
        var cur: Scope = s
        for (part in p.split('.')) cur = token(part, cur) ?: return null
        return cur
    }

    fun ref(r: Ref?, s: Scope): Scope? = when (r?.kind) {
        'C' -> s.country(r.id)
        'S' -> r.id.toIntOrNull()?.let { s.state(it, fx.host?.stateOwner(it)) }
        'H' -> s.character(r.id, fx.characters.ownerOf(r.id))
        else -> null
    }

    /** The scope held by the variable [name] (a path like `SWI.x` is allowed). */
    private fun varScope(name: String, s: Scope): Scope? {
        val v = varRef(name, s, temp = false) ?: return null
        ss.refVars["${v.entKey}|${v.name}"]?.let { return ref(it, s) }
        val n = get(v, s) ?: return null
        val id = n.toInt()
        return s.state(id, fx.host?.stateOwner(id))
    }

    /** The country tag a script argument names: a literal tag, `ROOT`, `FROM`, `event_target:x`, `var:x`, `ROOT.owner`... */
    fun countryArg(text: String, s: Scope): String? {
        if (isTag(text)) return text
        val sc = path(text, s) ?: return null
        return sc.tag
    }

    // ------------------------------------------------------------------ variables

    class VarRef(val entKey: String, val name: String, val temp: Boolean)

    /** Entity key of the scope: "C:GER", "S:12" or "H:id". */
    fun entKey(s: Scope): String = when { s.char != null -> "H:${s.char}"; s.state != null -> "S:${s.state}"; else -> "C:${s.tag}" }

    /**
     * Parse a variable name with an optional scope prefix. A name without a prefix is a temp variable when one with that name exists in the run
     * (or [temp] is asked for), otherwise a variable of the scope in [s].
     */
    fun varRef(text0: String, s: Scope, temp: Boolean? = null): VarRef? {
        val text = text0.removePrefix("var:")
        val dot = text.lastIndexOf('.')
        if (dot < 0) {
            val isTemp = temp ?: s.ctx.temps.containsKey(text)
            return VarRef(if (isTemp) "T" else entKey(s), text, isTemp)
        }
        val prefix = text.substring(0, dot); val name = text.substring(dot + 1)
        if (temp == true) return VarRef("T", name, true)
        if (prefix == "global") return VarRef("G", name, false)
        val sc = path(prefix, s) ?: return null
        return VarRef(entKey(sc), name, false)
    }

    fun get(v: VarRef, s: Scope): Double? = when (v.entKey) {
        "T" -> s.ctx.temps[v.name]
        "G" -> ss.globalVars[v.name]
        else -> varMap(v.entKey)?.get(v.name)
    }

    /** Variables of an entity: country variables live in [CState], the rest in [ScriptState]. */
    fun varMap(entKey: String): MutableMap<String, Double>? = when {
        entKey.startsWith("C:") -> fx.state(entKey.substring(2)).vars
        entKey == "G" -> ss.globalVars
        else -> ss.varsOf(entKey)
    }

    fun set(v: VarRef, s: Scope, x: Double) {
        when (v.entKey) {
            "T" -> s.ctx.temps[v.name] = x
            else -> varMap(v.entKey)?.put(v.name, x)
        }
        if (v.entKey != "T") fx.bumpStamp()
    }

    fun clear(v: VarRef, s: Scope) {
        when (v.entKey) {
            "T" -> s.ctx.temps.remove(v.name)
            else -> varMap(v.entKey)?.remove(v.name)
        }
        ss.refVars.remove("${v.entKey}|${v.name}")
    }

    /** True when [text] names a variable that exists (for `has_variable`). */
    fun exists(text: String, s: Scope): Boolean {
        val v = varRef(text, s) ?: return false
        return v.entKey == "T" && s.ctx.temps.containsKey(v.name) || v.entKey != "T" && (varMap(v.entKey)?.containsKey(v.name) == true || ss.refVars.containsKey("${v.entKey}|${v.name}"))
    }

    // ------------------------------------------------------------------ numbers

    /**
     * A number the script writes as a literal, a variable, `{ value = x }`, a property (`THIS.id`, `building_level@arms_factory`) or a
     * game value that has a meaning as a number (`stability`, `political_power`...). Null when it cannot be read.
     */
    fun number(v: Value?, s: Scope): Double? = when (v) {
        is Scalar -> number(v.text, s)
        is Block -> v.first("value")?.let { number(it, s) }
        else -> null
    }

    fun number(text: String, s: Scope): Double? {
        text.toDoubleOrNull()?.let { return it }
        if (text == "yes" || text == "true") return 1.0
        if (text == "no" || text == "false") return 0.0
        val t = text.removePrefix("var:")
        val at = t.indexOf('@')
        if (at > 0 && t.indexOf('.') < 0) return gameValue(t.substring(0, at), t.substring(at + 1), s)
        val dot = t.lastIndexOf('.')
        if (dot < 0) {
            s.ctx.temps[t]?.let { return it }
            varMap(entKey(s))?.get(t)?.let { return it }
            return gameValue(t, null, s)
        }
        val prefix = t.substring(0, dot); val name = t.substring(dot + 1)
        if (prefix == "global") return ss.globalVars[name]
        val sc = path(prefix, s) ?: return null
        varMap(entKey(sc))?.get(name)?.let { return it }
        return gameValue(name, null, sc)
    }

    private val NAME = Regex("^[A-Za-z_][A-Za-z0-9_@:.]*$")

    /** True for a text that can be the name of a variable (so reading it before it was set gives 0). */
    fun looksLikeVariable(text: String): Boolean = NAME.matches(text.removePrefix("var:")) && text.removePrefix("var:").substringBefore('@') !in setOf("yes", "no")

    /** Properties of the scope that can be read like variables. */
    fun gameValue(name: String, arg: String?, s: Scope): Double? {
        if (arg != null) {
            if (name == "party_popularity" || name == "party_popularity_100") {
                val ideo = if (arg == "ruling_party") fx.dip.ruling(s.tag) else arg
                val pop = (fx.dip.polity(s.tag)?.pops?.get(ideo ?: return null) ?: 0.0)
                return if (name == "party_popularity") pop / 100.0 else pop
            }
            if (name == "opinion") { val other = fx.res.countryArg(arg, s) ?: return null; return fx.opinions.opinion(s.tag, other) }
            if (name == "num_equipment") return fx.host?.economy()?.eco(s.tag)?.stock?.entries?.filter { it.key == arg || it.key.startsWith(arg + "_") }?.sumOf { it.value }
            if (name == "resource" || name == "resource_surplus") {
                val st = s.state
                return if (st != null) (fx.data.states[st]?.resources?.get(arg) ?: 0.0) + (fx.extras.stateResources[st]?.get(arg) ?: 0.0)
                else fx.host?.ownedStates(s.tag)?.sumOf { (fx.data.states[it]?.resources?.get(arg) ?: 0.0) + (fx.extras.stateResources[it]?.get(arg) ?: 0.0) }
            }
            val st = s.state ?: return null
            return when (name) {
                "building_level", "non_damaged_building_level", "level" -> fx.host?.economy()?.level(st, arg)?.toDouble()
                else -> null
            }
        }
        return when (name) {
            "id" -> s.state?.toDouble()
            "stability" -> fx.stability(s.tag)
            "war_support" -> fx.warSupport(s.tag)
            "political_power" -> fx.state(s.tag).pp
            "random" -> fx.rng.nextDouble()
            "state_population_k" -> s.state?.let { (fx.data.states[it]?.manpower ?: 0) / 1000.0 }
            "num_days" -> fx.today.toDouble()
            "num_armies" -> 0.0
            "infrastructure_level", "arms_factory_level", "industrial_complex_level", "dockyard_level", "air_base_level", "naval_base_level" -> s.state?.let { fx.host?.economy()?.level(it, name.removeSuffix("_level"))?.toDouble() }
            "autonomy_ratio" -> if (fx.state(s.tag).overlord != null) 0.5 else -1.0
            "party_popularity_100" -> null
            else -> fx.gameNumber(name, s)
        }
    }

    // ------------------------------------------------------------------ arrays

    /** Key of the array named by [text]: "T:name" for a temp array of the run, otherwise "G:name" / "C:GER:name" / "S:12:name". */
    fun arrayKey(text0: String, s: Scope, temp: Boolean = false): String? {
        val text = text0.removePrefix("var:")
        if (temp) return "T:" + text.substringAfterLast('.')
        val dot = text.lastIndexOf('.')
        if (dot < 0) return if (s.ctx.arrays.containsKey("T:$text")) "T:$text" else entKey(s) + ":" + text
        val prefix = text.substring(0, dot); val name = text.substring(dot + 1)
        if (prefix == "global") return "G:$name"
        val sc = path(prefix, s) ?: return null
        return entKey(sc) + ":" + name
    }

    fun array(key: String, s: Scope, create: Boolean): MutableList<String>? {
        val m: MutableMap<String, MutableList<String>> = if (key.startsWith("T:")) s.ctx.arrays else ss.arrays
        if (create) return m.getOrPut(key) { ArrayList() }
        m[key]?.let { return it }
        return dynamicArray(key)
    }

    /**
     * The arrays the game makes up from the world (`core_states`, `owned_states`, `controlled_states`, `faction_members`, `allies`, `subjects`, `neighbors`,
     * `potential_and_current_enemies`, `capital` for a country; `countries`, `majors` globally), built when the key names no stored array. Not supported:
     * the arrays of hired advisors and unit leaders.
     */
    private fun dynamicArray(key: String): MutableList<String>? {
        val host = fx.host ?: return null
        val name = key.substringAfterLast(':')
        if (key.startsWith("G:")) return when (name) {
            "countries" -> fx.data.tags.keys.sorted().map { Ref('C', it).encode() }.toMutableList()
            "majors" -> fx.conditions.more.majorTags().sorted().map { Ref('C', it).encode() }.toMutableList()
            else -> null
        }
        if (!key.startsWith("C:")) return null
        val tag = key.substring(2).substringBeforeLast(':')
        fun states(l: Collection<Int>) = l.sorted().map { Ref('S', it.toString()).encode() }.toMutableList()
        fun countries(l: Collection<String>) = l.sorted().map { Ref('C', it).encode() }.toMutableList()
        return when (name) {
            "core_states" -> states(fx.territory.coreStates(tag))
            "owned_states" -> states(host.ownedStates(tag))
            "controlled_states" -> states(host.controlledStates(tag))
            "owned_controlled_states" -> states(host.ownedStates(tag).filter { host.stateController(it) == tag })
            "faction_members", "allies" -> countries(fx.factions.membersOf(tag).filter { it != tag })
            "subjects" -> countries(fx.allStates().filter { it.overlord == tag }.map { it.tag })
            "neighbors" -> countries(host.neighbours(tag))
            "potential_and_current_enemies" -> countries(host.enemies(tag))
            "capital" -> fx.capitalOf(tag)?.let { mutableListOf(Ref('S', it.toString()).encode()) }
            else -> null
        }
    }

    /** The text an array keeps for [text]: a number, or an encoded scope. */
    fun encodeElement(text: String, s: Scope): String? {
        text.toDoubleOrNull()?.let { return numText(it) }
        val isScopeWord = text in SCOPE_WORDS || text.startsWith("event_target:") || isTag(text) || text.split('.').let { it.size > 1 && it.all { p -> p in SCOPE_WORDS || isTag(p) || p.startsWith("event_target:") || p.startsWith("var:") } }
        if (isScopeWord) path(text, s)?.let { return it.ref().encode() }
        number(text, s)?.let { return numText(it) }
        // a variable that holds a scope
        val vr = varRef(text, s)
        if (vr != null) ss.refVars["${vr.entKey}|${vr.name}"]?.let { return it.encode() }
        return path(text, s)?.ref()?.encode()
    }

    fun numText(x: Double): String = if (x == Math.floor(x) && Math.abs(x) < 1e12) x.toLong().toString() else x.toString()
}
