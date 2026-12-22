package io.cwmobile.gui

import io.cwmobile.data.GameData
import io.cwmobile.data.GameDate
import io.cwmobile.data.Localisation
import io.cwmobile.game.CountryInfo
import java.time.LocalDate

/** Evaluation context for scripted loc: named country scopes (Root, This, From, ...) and the current date. */
class LocContext(
    val data: GameData? = null,
    var date: LocalDate? = null,
    val scopes: MutableMap<String, String> = HashMap(),
    /** Free-form values for [?name] style lookups and for functions added by later stages. */
    val vars: MutableMap<String, String> = HashMap(),
    /** Completed focuses of the player, for scripted localisation that tests has_completed_focus. */
    var completed: () -> Set<String> = { emptySet() },
    /** The live script world: scripted localisation, `[?variable]` values, state and character names are read from it. */
    var fx: io.cwmobile.fx.FxWorld? = null,
) {
    /** Scope entity of [name] (Root, This, From, Prev...): a country tag, "#12" for a state, "@id" for a character. */
    fun scopeTag(name: String): String? = scopes[name] ?: scopes[name.replaceFirstChar { it.uppercase() }] ?: scopes[name.uppercase()] ?: scopes[name.lowercase()]

    /** Set the scopes of an event delivered to [root] by [from], with its saved event targets. */
    fun setEvent(root: String, from: String?, targets: Map<String, io.cwmobile.fx.Ref> = emptyMap()) {
        // a state event / unit leader event has the state / character as its ROOT and THIS
        val rootRef = targets["__root"]
        val rootCode = when (rootRef?.kind) { 'S' -> "#" + rootRef.id; 'H' -> "@" + rootRef.id; else -> root }
        for (k in listOf("Root", "This", "Prev")) scopes[k] = rootCode
        if (from != null) scopes["From"] = from else scopes.remove("From")
        scopes.keys.filter { it.startsWith("event_target:") }.forEach { scopes.remove(it) }
        for ((k, r) in targets) if (k != "__root") scopes["event_target:$k"] = when (r.kind) { 'S' -> "#" + r.id; 'H' -> "@" + r.id; else -> r.id }
    }
}

/**
 * Formats localisation strings into markup that [RichLayout] can draw:
 *  - `$KEY$` nested keys are expanded (recursively; a one-letter `|Y` suffix colours the result);
 *  - `[Root.GetName]`-style data functions are evaluated through [functions] / [globals] (extensible by later stages);
 *  - `\n` becomes a real newline;
 *  - colour codes (section sign + letter) and pound-sign icon tokens are kept for the renderer.
 * [plain] strips the markup to plain text.
 */
class LocFormatter(val loc: Localisation) {

    /** Scoped data function: (scopeTag, ctx) -> text or null when unknown. Key is the function name, e.g. "GetName". */
    val functions = HashMap<String, (String?, LocContext) -> String?>()

    /** Global functions without a scope, such as GetDate. */
    val globals = HashMap<String, (LocContext) -> String?>()

    private val infoCache = HashMap<String, CountryInfo>()

    init {
        functions["GetName"] = { t, c -> t?.let { entityName(it, c) } }
        functions["GetNameDef"] = { t, c -> t?.let { loc.display("${it}_DEF", c.data?.countryName(it) ?: it) } }
        functions["GetNameWithFlag"] = { t, c -> t?.let { "£flag|$it " + (c.data?.countryName(it) ?: it) } }
        functions["GetAdjective"] = { t, _ -> t?.let { loc.display("${it}_ADJ", it) } }
        functions["GetTag"] = { t, _ -> t }
        functions["GetFlag"] = { t, _ -> t?.let { "£flag|$it" } }
        functions["GetLeader"] = { t, c -> t?.let { info(it, c)?.leader } }
        functions["GetRulingParty"] = { t, c -> t?.let { info(it, c)?.rulingPartyName } }
        functions["GetCapitalName"] = { t, c ->
            t?.let { tag -> info(tag, c)?.capitalState?.let { s -> loc.display(c.data?.states?.get(s)?.name ?: "STATE_$s", "State $s") } }
        }
        functions["GetNameDefCap"] = { t, c -> t?.let { loc.display("${it}_DEF", c.data?.countryName(it) ?: it).replaceFirstChar { ch -> ch.uppercase() } } }
        functions["GetAdjectiveCap"] = { t, _ -> t?.let { loc.display("${it}_ADJ", it).replaceFirstChar { ch -> ch.uppercase() } } }
        functions["GetRulingPartyLong"] = { t, c -> t?.let { info(it, c)?.rulingPartyName } }
        functions["GetRulingIdeology"] = { t, c -> t?.let { c.fx?.dip?.ruling(it)?.let { p -> loc.display(p, p) } } }
        functions["GetRulingIdeologyNoun"] = functions["GetRulingIdeology"]!!
        functions["GetNonIdeologyName"] = { t, c -> t?.let { c.data?.countryName(it) } }
        functions["GetNonIdeologyNameDef"] = functions["GetNameDef"]!!
        functions["GetNonIdeologyAdjective"] = functions["GetAdjective"]!!
        functions["GetFactionName"] = { t, c -> t?.let { c.fx?.factions?.factionOf(it)?.name } ?: "" }
        functions["GetManpower"] = { t, c -> t?.let { c.fx?.host?.economy()?.eco(it)?.manpower?.toLong()?.toString() } }
        functions["GetID"] = { t, _ -> t?.removePrefix("#") }
        functions["GetContinent"] = { _, _ -> "" }
        for ((k, v) in listOf("GetSheHe" to ("she" to "he"), "GetHerHim" to ("her" to "him"), "GetHerHis" to ("her" to "his"), "GetHersHis" to ("hers" to "his"), "GetHerselfHimself" to ("herself" to "himself"))) {
            functions[k] = { t, c -> t?.let { code -> val fem = code.startsWith("@") && c.fx?.characters?.def(code.substring(1))?.raw?.string("gender") == "female"; if (fem) v.first else v.second } }
            functions[k + "Cap"] = { t, c -> functions[k]!!(t, c)?.replaceFirstChar { ch -> ch.uppercase() } }
        }
        functions["GetIdeology"] = { t, c -> t?.let { code -> if (code.startsWith("@")) c.fx?.characters?.let { ch -> ch.rolesOf(code.substring(1)).firstOrNull { it.kind == "country_leader" }?.ideology?.let { i -> loc.display(i, i) } } else null } }
        globals["GetMonth"] = { c -> c.date?.let { MONTHS[it.monthValue - 1] } }
        globals["GetDate"] = { c -> c.date?.let { formatDate(it) } }
        globals["GetYear"] = { c -> c.date?.year?.toString() }
        globals["GetDateText"] = globals["GetDate"]!!
    }

    // ---- entities: "GER", "#12" (state), "@id" (character)

    private fun entityName(code: String, c: LocContext): String = when {
        code.startsWith("#") -> code.substring(1).toIntOrNull()?.let { id ->
            c.fx?.territory?.names?.get(id)?.let { n -> loc.display(n, n) } ?: loc.display(c.data?.states?.get(id)?.name ?: "STATE_$id", "State $id")
        } ?: code
        code.startsWith("@") -> c.fx?.characters?.displayName(code.substring(1)) ?: loc.display(code.substring(1), code.substring(1))
        else -> c.fx?.extras?.let { _ -> c.data?.countryName(code) } ?: c.data?.countryName(code) ?: loc.display(code)
    }

    /** The entity named by one token seen from [cur] (a promotion such as Owner, Capital, Overlord) or a scope name of the context. */
    private fun promote(tok: String, cur: String?, c: LocContext): String? {
        c.scopeTag(tok)?.let { if (cur == null) return it }
        val fx = c.fx
        if (cur == null) return if (tok.length == 3 && tok.all { ch -> ch.isUpperCase() || ch.isDigit() }) tok else null
        return when (tok) {
            "Owner", "OWNER" -> if (cur.startsWith("#")) cur.substring(1).toIntOrNull()?.let { fx?.host?.stateOwner(it) } else if (cur.startsWith("@")) fx?.characters?.ownerOf(cur.substring(1)) else cur
            "Controller", "CONTROLLER" -> if (cur.startsWith("#")) cur.substring(1).toIntOrNull()?.let { fx?.host?.stateController(it) } else cur
            "Capital" -> if (cur.startsWith("#") || cur.startsWith("@")) null else fx?.capitalOf(cur)?.let { "#$it" }
            "Overlord" -> fx?.state(cur)?.overlord
            "FactionLeader" -> fx?.factions?.factionOf(cur)?.leader
            "From", "FROM", "Prev", "PREV", "Root", "ROOT", "This", "THIS" -> c.scopeTag(tok)
            else -> null
        }
    }

    private fun scopeOfCode(code: String, c: LocContext): io.cwmobile.fx.Scope? {
        val fx = c.fx ?: return null
        return when {
            code.startsWith("#") -> code.substring(1).toIntOrNull()?.let { id -> io.cwmobile.fx.Scope(fx.host?.stateOwner(id) ?: fx.playerTag).state(id, fx.host?.stateOwner(id)) }
            code.startsWith("@") -> fx.characters.ownerOf(code.substring(1)).let { o -> io.cwmobile.fx.Scope(o ?: fx.playerTag).character(code.substring(1), o) }
            else -> io.cwmobile.fx.Scope(code)
        }
    }

    /** `[?var|format]` / `[?ROOT.var]` / `[?global.var]`: a variable (or a value of the scope) as text; format letters: digits = decimals, % percent, + sign, a colour letter. */
    private fun variableText(expr: String, fmt: String, c: LocContext): String {
        val fx = c.fx ?: return c.vars[expr] ?: ""
        val root = c.scopeTag("Root") ?: fx.playerTag
        val sc = (scopeOfCode(root, c) ?: io.cwmobile.fx.Scope(fx.playerTag))
        // event targets of the event shown are known to the context: scopes entered through them resolve by the saved targets
        for ((k, v) in c.scopes) if (k.startsWith("event_target:")) io.cwmobile.fx.Ref.decode(when { v.startsWith("#") -> "S:" + v.substring(1); v.startsWith("@") -> "H:" + v.substring(1); else -> "C:$v" })?.let { sc.ctx.targets[k.substring(13)] = it }
        val value = fx.res.number(expr, sc) ?: return ""
        var decimals = 0; var percent = false; var sign = false; var colour: Char? = null
        for (ch in fmt) when {
            ch.isDigit() -> decimals = ch - '0'
            ch == '%' -> percent = true
            ch == '+' -> sign = true
            ch.isLetter() -> colour = ch
        }
        val v = if (percent) value * 100.0 else value
        var t = String.format(java.util.Locale.ROOT, "%." + decimals + "f", v)
        if (percent) t += "%"
        if (sign && v > 0) t = "+$t"
        return if (colour != null) "§$colour$t§!" else t
    }

    private fun keyOrExpr(k: String, ctx: LocContext) = if (k.startsWith("[")) format(k, ctx) else key(k, ctx)

    /** Scripted localisation: first alternative whose trigger is not false for [tag] (unknown triggers count as a match). */
    private fun scripted(name: String, tag: String?, ctx: LocContext): String? {
        val d = ctx.data ?: return null
        if (tag == null || !d.scriptedLoc.has(name)) return null
        val fx = ctx.fx
        if (fx != null) {
            // the live script world decides: the first alternative whose trigger is true, an alternative without a trigger being the default
            val sc = scopeOfCode(tag, ctx) ?: return null
            val root = ctx.scopeTag("Root")
            val base = if (root != null) scopeOfCode(root, ctx) else null
            val scope = if (base != null) io.cwmobile.fx.Scope(sc.tag, base.tag, ctx.scopeTag("From")?.takeIf { !it.startsWith("#") && !it.startsWith("@") }, sc.state, base.tag, sc.char) else sc
            for ((k, v) in ctx.scopes) if (k.startsWith("event_target:")) io.cwmobile.fx.Ref.decode(when { v.startsWith("#") -> "S:" + v.substring(1); v.startsWith("@") -> "H:" + v.substring(1); else -> "C:$v" })?.let { scope.ctx.targets[k.substring(13)] = it }
            var fallback: String? = null
            for (a in d.scriptedLoc.alternatives(name)) {
                if (a.trigger == null) { if (fallback == null) fallback = a.key; continue }
                when (fx.conditions.eval(a.trigger, scope)) {
                    io.cwmobile.game.Tri.TRUE -> return keyOrExpr(a.key, ctx)
                    else -> {}
                }
            }
            return fallback?.let { keyOrExpr(it, ctx) }
        }
        val dt = ctx.date ?: LocalDate.of(1936, 1, 1)
        val tc = io.cwmobile.game.TriggerCtx(d, tag, GameDate(dt.year, dt.monthValue, dt.dayOfMonth, 12), ctx.completed, rootTag = ctx.scopeTag("Root") ?: tag)
        tc.let { c ->
            var fallback: String? = null
            for (a in d.scriptedLoc.alternatives(name)) {
                when (io.cwmobile.game.TriggerEval.evalBlock(a.trigger, c)) {
                    io.cwmobile.game.Tri.TRUE -> return keyOrExpr(a.key, ctx)
                    io.cwmobile.game.Tri.UNKNOWN -> if (fallback == null) fallback = a.key
                    else -> {}
                }
            }
            return fallback?.let { keyOrExpr(it, ctx) }
        }
    }

    private fun info(tag: String, c: LocContext): CountryInfo? {
        val d = c.data ?: return null
        val date = c.date ?: LocalDate.of(1936, 1, 1)
        return infoCache.getOrPut("$tag|$date") {
            CountryInfo.of(d, tag, GameDate(date.year, date.monthValue, date.dayOfMonth, 12))
        }
    }

    /** Markup for a localisation key (the key itself when absent). */
    fun key(key: String, ctx: LocContext = LocContext()): String =
        loc.raw(key)?.let { format(it, ctx) } ?: key

    fun format(text: String, ctx: LocContext = LocContext(), depth: Int = 0): String {
        if (text.isEmpty()) return text
        val sb = StringBuilder(text.length + 16)
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            when {
                c == '\\' && i + 1 < n && text[i + 1] == 'n' -> { sb.append('\n'); i += 2 }
                c == '$' -> {
                    val e = text.indexOf('$', i + 1)
                    if (e > i + 1 && text.substring(i + 1, e).none { it.isWhitespace() }) {
                        val inner = text.substring(i + 1, e)
                        val ref = inner.substringBefore('|')
                        val colour = inner.substringAfter('|', "").takeIf { it.length == 1 && it[0].isLetterOrDigit() }
                        val r = loc.raw(ref)
                        val expanded = if (r != null && depth < 6) format(r, ctx, depth + 1) else ctx.vars[ref] ?: ""
                        if (colour != null && expanded.isNotEmpty()) sb.append('§').append(colour).append(expanded).append("§!")
                        else sb.append(expanded)
                        i = e + 1
                    } else { sb.append(c); i++ }
                }
                c == '[' -> {
                    val e = text.indexOf(']', i)
                    if (e < 0) { i = n } else {
                        sb.append(evalScript(text.substring(i + 1, e), ctx))
                        i = e + 1
                    }
                }
                else -> { sb.append(c); i++ }
            }
        }
        return sb.toString()
    }

    fun evalScript(expr0: String, ctx: LocContext): String {
        var expr = expr0.trim()
        val fmt = expr.substringAfter('|', "")
        expr = expr.substringBefore('|')
        val value: String = if (expr.startsWith("?")) {
            ctx.vars[expr.substring(1)] ?: variableText(expr.substring(1), fmt, ctx)
        } else {
            val parts = expr.split('.')
            val fn = parts.last()
            var tag: String? = null
            if (parts.size > 1) {
                var cur: String? = null
                for (tok in parts.dropLast(1)) { cur = promote(tok, cur, ctx) ?: run { cur = null; null } ; if (cur == null) break }
                tag = cur
            }
            val f = functions[fn]
            val g = globals[fn]
            val sloc = if (f == null && g == null) scripted(fn, tag ?: ctx.scopeTag("Root"), ctx) else null
            when {
                sloc != null -> sloc
                f != null && tag != null -> f(tag, ctx) ?: ""
                f != null && parts.size == 1 -> f(ctx.scopeTag("Root"), ctx) ?: ""
                g != null -> g(ctx) ?: ""
                else -> ctx.vars[expr] ?: ""
            }
        }
        if (value.isEmpty()) return ""
        if (expr.startsWith("?")) return value
        val colour = if (fmt.length == 1 && fmt[0].isLetterOrDigit()) fmt[0] else null
        return if (colour != null) "§$colour$value§!" else value
    }

    companion object {
        private val MONTHS = listOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")
        fun formatDate(d: LocalDate): String = io.cwmobile.i18n.Tr.date(d, true)

        /** Strip colour codes and inline icons from markup. */
        fun plain(markup: String): String {
            val sb = StringBuilder(markup.length)
            var i = 0
            while (i < markup.length) {
                val c = markup[i]
                when (c) {
                    '§' -> i += if (i + 1 < markup.length) 2 else 1
                    '£' -> {
                        i++
                        while (i < markup.length && (markup[i].isLetterOrDigit() || markup[i] == '_' || markup[i] == '|')) i++
                        if (i < markup.length && markup[i] == ' ') i++
                    }
                    else -> { sb.append(c); i++ }
                }
            }
            return sb.toString()
        }
    }
}
