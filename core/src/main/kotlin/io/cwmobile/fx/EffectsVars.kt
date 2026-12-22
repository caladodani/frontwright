package io.cwmobile.fx

import io.cwmobile.game.Tri
import io.cwmobile.script.Block
import io.cwmobile.script.Node
import io.cwmobile.script.Scalar
import io.cwmobile.script.Value

/**
 * Variables, temporary variables, arrays, loops and event targets (the `set_variable` family, `add_to_array`, `for_each_loop`,
 * `while_loop_effect`, `save_event_target_as`...). Names, scopes and number reading live in [Resolver].
 *
 * SIMPLIFICATIONS (not the PC rules): a loop runs at most [MAX_LOOP] times (the PC caps `while_loop_effect` at 1000 too); `break` is read from the
 * temp variable named by the loop's `break = name` after each pass; `meta_effect` only substitutes literal tokens and `[?var]` numbers.
 */
class EffectsVars(private val fx: FxWorld, private val ef: Effects) {
    companion object { const val MAX_LOOP = 1000 }

    private val res get() = fx.res
    private val cond get() = fx.conditions

    private val NOT_VAR_KEYS = setOf("tooltip", "days", "var", "value", "min", "max", "compare", "integer", "name", "target", "type")

    /** (left name, right value) of `{ x = 5 }` and `{ var = x value = 5 }`. */
    private fun args(v: Value): Pair<String, Value?>? {
        val b = v as? Block ?: return null
        val vk = b.first("var")
        if (vk is Scalar) return vk.text to b.first("value")
        val e = b.entries.firstOrNull { it.key != null && it.key !in NOT_VAR_KEYS } ?: return null
        return e.key!! to e.value
    }

    private fun scopeWord(text: String, s: Scope): Boolean {
        if (text.toDoubleOrNull() != null) return false
        return text in setOf("ROOT", "FROM", "PREV", "THIS", "root", "from", "prev", "this") || text.startsWith("event_target:") || (res.isTag(text) && !res.exists(text, s)) ||
            (text.contains('.') && text.split('.').all { it in setOf("ROOT", "FROM", "PREV", "THIS", "owner", "controller", "capital_scope", "overlord") || res.isTag(it) || it.startsWith("event_target:") })
    }

    private fun setVar(n: Node, s: Scope, temp: Boolean, op: (Double, Double) -> Double) {
        val (lhs, rhsV) = args(n.value) ?: run { fx.noteUnsupported("${n.key} (bad arguments)"); return }
        val vr = res.varRef(lhs, s, temp) ?: return
        val rhsText = (rhsV as? Scalar)?.text
        if (n.key == "set_variable" || n.key == "set_temp_variable") {
            if (rhsText != null && scopeWord(rhsText, s)) {
                val sc = res.path(rhsText, s)
                if (sc != null) {
                    fx.script.refVars["${vr.entKey}|${vr.name}"] = sc.ref()
                    res.set(vr, s, sc.state?.toDouble() ?: 0.0)
                    ef.ran(n.key!!); return
                }
            }
        }
        // a variable that was never set reads as 0, like in the game; a name that is not a variable or a value of the scope is a script error
        val rhs = res.number(rhsV, s) ?: (if (rhsText != null && res.looksLikeVariable(rhsText)) 0.0 else null)
        if (rhs == null) { fx.noteUnsupported("${n.key} (value ${rhsText ?: "?"})"); return }
        val old = res.get(vr, s) ?: 0.0
        res.set(vr, s, op(old, rhs))
        ef.ran(n.key!!)
    }

    private fun clampVar(n: Node, s: Scope, temp: Boolean) {
        val b = n.value as? Block ?: return
        val name = b.string("var") ?: return
        val vr = res.varRef(name, s, temp) ?: return
        var x = res.get(vr, s) ?: 0.0
        res.number(b.first("min"), s)?.let { x = Math.max(x, it) }
        res.number(b.first("max"), s)?.let { x = Math.min(x, it) }
        res.set(vr, s, x)
        ef.ran(n.key!!)
    }

    fun register() {
        for ((pre, temp) in listOf("" to false, "temp_" to true)) {
            val sfx = if (temp) "_temp_variable" else "_variable"
            ef.reg("set$sfx") { n, s -> setVar(n, s, temp) { _, x -> x } }
            ef.reg("add_to$sfx") { n, s -> setVar(n, s, temp) { a, x -> a + x } }
            ef.reg("subtract_from$sfx") { n, s -> setVar(n, s, temp) { a, x -> a - x } }
            ef.reg("multiply$sfx") { n, s -> setVar(n, s, temp) { a, x -> a * x } }
            ef.reg("divide$sfx") { n, s -> setVar(n, s, temp) { a, x -> if (x == 0.0) a else a / x } }
            ef.reg("modulo$sfx") { n, s -> setVar(n, s, temp) { a, x -> if (x == 0.0) a else a % x } }
            ef.reg("clamp$sfx") { n, s -> clampVar(n, s, temp) }
            ef.reg("round$sfx") { n, s ->
                val b = n.value as? Block
                val name = b?.string("var") ?: (n.value as? Scalar)?.text ?: return@reg
                val vr = res.varRef(name, s, temp) ?: return@reg
                res.set(vr, s, Math.round(res.get(vr, s) ?: 0.0).toDouble()); ef.ran(n.key!!)
            }
            ef.reg("clear$sfx") { n, s ->
                val name = (n.value as? Scalar)?.text ?: (n.value as? Block)?.string("var") ?: return@reg
                res.varRef(name, s, temp)?.let { res.clear(it, s) }
                ef.ran(n.key!!)
            }
            ef.reg("set${sfx}_to_random") { n, s ->
                val b = n.value as? Block
                val name = b?.string("var") ?: (n.value as? Scalar)?.text ?: return@reg
                val vr = res.varRef(name, s, temp) ?: return@reg
                val lo = res.number(b?.first("min"), s) ?: 0.0
                val hi = res.number(b?.first("max"), s) ?: (if (b?.has("min") == true) lo else 1.0)
                val x = lo + fx.rng.nextDouble() * (hi - lo)
                res.set(vr, s, if (b?.bool("integer") == true) Math.floor(x + 0.5).coerceIn(lo, hi) else x); ef.ran(n.key!!)
            }
        }
        // arrays
        for ((pre, temp) in listOf("" to false, "temp_" to true)) {
            ef.reg("add_to_${pre}array") { n, s -> addToArray(n, s, temp) }
            ef.reg("remove_from_${pre}array") { n, s -> removeFromArray(n, s, temp) }
            ef.reg("clear_${pre}array") { n, s ->
                val name = (n.value as? Scalar)?.text ?: (n.value as? Block)?.string("array") ?: return@reg
                res.arrayKey(name, s, temp)?.let { res.array(it, s, false)?.clear() }; ef.ran(n.key!!)
            }
            ef.reg("resize_${pre}array") { n, s ->
                val b = n.value as? Block ?: return@reg
                val key = res.arrayKey(b.string("array") ?: return@reg, s, temp) ?: return@reg
                val size = res.number(b.first("value"), s)?.toInt() ?: return@reg
                val a = res.array(key, s, true)!!
                while (a.size > size) a.removeAt(a.size - 1)
                while (a.size < size) a.add("0")
                ef.ran(n.key!!)
            }
            ef.reg("find_highest_in_${pre}array", "find_lowest_in_${pre}array") { n, s -> findInArray(n, s, temp, n.key!!.contains("highest")) }
            ef.reg("random_in_${pre}array") { n, s ->
                val b = n.value as? Block ?: return@reg
                val key = res.arrayKey(b.string("array") ?: return@reg, s, temp) ?: return@reg
                val a = res.array(key, s, false) ?: return@reg
                if (a.isEmpty()) return@reg
                val i = fx.rng.nextInt(a.size)
                b.string("value")?.let { res.varRef(it, s, true)?.let { vr -> res.set(vr, s, elementNumber(a[i])) } }
                b.string("index")?.let { res.varRef(it, s, true)?.let { vr -> res.set(vr, s, i.toDouble()) } }
                ef.ran(n.key!!)
            }
        }
        // loops
        ef.reg("for_each_scope_loop") { n, s -> forEachScope(n.value as? Block ?: return@reg, s); ef.ran(n.key!!) }
        ef.reg("for_each_loop") { n, s -> forEach(n.value as? Block ?: return@reg, s); ef.ran(n.key!!) }
        ef.reg("for_loop_effect") { n, s -> forLoop(n.value as? Block ?: return@reg, s); ef.ran(n.key!!) }
        ef.reg("while_loop_effect") { n, s -> whileLoop(n.value as? Block ?: return@reg, s); ef.ran(n.key!!) }
        ef.reg("break") { _, s -> s.ctx.loopBreak = true }
        // event targets
        ef.reg("save_event_target_as", "save_temp_event_target_as") { n, s -> (n.value as? Scalar)?.text?.let { s.ctx.targets[it] = s.ref() }; ef.ran(n.key!!) }
        ef.reg("save_global_event_target_as") { n, s -> (n.value as? Scalar)?.text?.let { fx.script.globalTargets[it] = s.ref(); fx.bumpStamp() }; ef.ran(n.key!!) }
        ef.reg("clear_global_event_target") { n, s -> (n.value as? Scalar)?.text?.let { fx.script.globalTargets.remove(it); fx.bumpStamp() }; ef.ran(n.key!!) }
        ef.reg("clear_event_target") { n, s -> (n.value as? Scalar)?.text?.let { s.ctx.targets.remove(it) }; ef.ran(n.key!!) }
        // flags with a value and a date (`set_country_flag = { flag = x value = 3 days = 30 }`)
        ef.reg("set_country_flag", "set_global_flag", "set_state_flag") { n, s -> setFlag(n, s) }
        ef.reg("modify_country_flag", "modify_global_flag", "modify_state_flag") { n, s ->
            val b = n.value as? Block ?: return@reg
            val f = b.string("flag") ?: return@reg
            val key = flagKey(n.key!!, f, s) ?: return@reg
            if (!flagExists(n.key!!, f, s)) return@reg
            fx.script.flagVal.merge(key, res.number(b.first("value"), s) ?: 0.0, Double::plus); fx.bumpStamp(); ef.ran(n.key!!)
        }
        ef.reg("meta_effect") { n, s -> metaEffect(n.value as? Block ?: return@reg, s); ef.ran(n.key!!) }
    }

    // ------------------------------------------------------------------ flags

    private fun flagKey(effect: String, flag: String, s: Scope): String? = when {
        effect.contains("global") -> "G|$flag"
        effect.contains("state") -> s.state?.let { "S:$it|$flag" }
        else -> "C:${s.tag}|$flag"
    }

    private fun flagExists(effect: String, flag: String, s: Scope): Boolean = when {
        effect.contains("global") -> flag in fx.globalFlags
        effect.contains("state") -> s.state?.let { fx.stateFlags[it]?.contains(flag) == true } == true
        else -> fx.hasFlag(s.tag, flag)
    }

    private fun setFlag(n: Node, s: Scope) {
        val v = n.value
        val flag = (if (v is Block) v.string("flag") else (v as? Scalar)?.text) ?: return
        val days = if (v is Block) ef.days(v) else 0
        val value = if (v is Block) res.number(v.first("value"), s) else null
        val k = n.key!!
        when {
            k.contains("global") -> { fx.globalFlags.add(flag); if (days > 0) fx.script.globalFlagExpiry[flag] = fx.today + days else fx.script.globalFlagExpiry.remove(flag) }
            k.contains("state") -> { val st = s.state ?: return fx.noteUnsupported("$k (outside a state scope)"); fx.stateFlags.getOrPut(st) { LinkedHashSet() }.add(flag) }
            else -> fx.setFlag(s.tag, flag, days)
        }
        val key = flagKey(k, flag, s) ?: return
        fx.script.flagVal[key] = value ?: 1.0
        fx.script.flagDay[key] = fx.today
        fx.changed(); ef.ran(k)
    }

    // ------------------------------------------------------------------ arrays

    private fun elementNumber(e: String): Double = e.toDoubleOrNull() ?: Ref.decode(e)?.let { if (it.kind == 'S') it.id.toDoubleOrNull() else null } ?: 0.0

    private fun addToArray(n: Node, s: Scope, temp: Boolean) {
        val b = n.value as? Block ?: return
        val (arrName, valueV) = if (b.has("array")) b.string("array")!! to b.first("value")
        else b.entries.firstOrNull { it.key != null && it.key != "index" && it.key != "tooltip" }?.let { it.key!! to it.value } ?: return
        val key = res.arrayKey(arrName, s, temp) ?: return
        val text = (valueV as? Scalar)?.text ?: return
        val enc = res.encodeElement(text, s) ?: return
        val a = res.array(key, s, true)!!
        val idx = b.int("index")
        if (idx != null && idx in 0..a.size) a.add(idx, enc) else a.add(enc)
        fx.bumpStamp(); ef.ran(n.key!!)
    }

    private fun removeFromArray(n: Node, s: Scope, temp: Boolean) {
        val b = n.value as? Block ?: return
        val (arrName, valueV) = if (b.has("array")) b.string("array")!! to b.first("value")
        else b.entries.firstOrNull { it.key != null && it.key != "index" && it.key != "tooltip" }?.let { it.key!! to it.value } ?: return
        val key = res.arrayKey(arrName, s, temp) ?: return
        val a = res.array(key, s, false) ?: return
        val idx = b.int("index") ?: res.number(b.first("index"), s)?.toInt()
        if (idx != null && !b.has("value") && valueV == null) { if (idx in a.indices) a.removeAt(idx) }
        else {
            val text = (valueV as? Scalar)?.text ?: return
            val enc = res.encodeElement(text, s) ?: return
            a.remove(enc)
        }
        fx.bumpStamp(); ef.ran(n.key!!)
    }

    private fun findInArray(n: Node, s: Scope, temp: Boolean, highest: Boolean) {
        val b = n.value as? Block ?: return
        val key = res.arrayKey(b.string("array") ?: return, s, temp) ?: return
        val a = res.array(key, s, false) ?: return
        if (a.isEmpty()) return
        var bi = 0
        for (i in a.indices) if (if (highest) elementNumber(a[i]) > elementNumber(a[bi]) else elementNumber(a[i]) < elementNumber(a[bi])) bi = i
        b.string("value")?.let { res.varRef(it, s, true)?.let { vr -> res.set(vr, s, elementNumber(a[bi])) } }
        b.string("index")?.let { res.varRef(it, s, true)?.let { vr -> res.set(vr, s, bi.toDouble()) } }
        ef.ran(n.key!!)
    }

    // ------------------------------------------------------------------ loops

    private val LOOP_KEYS = setOf("limit", "array", "value", "start", "end", "add", "break", "compare", "index", "tooltip")

    private fun body(b: Block) = Block(b.entries.filter { it.key !in LOOP_KEYS })

    private fun broke(b: Block, s: Scope): Boolean {
        val brk = b.string("break")?.let { s.ctx.temps[it] }
        if (brk != null && brk > 0.5) return true
        if (s.ctx.loopBreak) { s.ctx.loopBreak = false; return true }
        return false
    }

    private fun forEachScope(b: Block, s: Scope) {
        val key = res.arrayKey(b.string("array") ?: return, s) ?: return
        val a = res.array(key, s, false)?.toList() ?: return
        val body = body(b)
        for ((i, e) in a.withIndex()) {
            if (i >= MAX_LOOP) break
            val sc = res.ref(Ref.decode(e), s) ?: continue
            b.string("value")?.let { res.varRef(it, s, true)?.let { vr -> res.set(vr, s, elementNumber(e)) } }
            b.string("index")?.let { res.varRef(it, s, true)?.let { vr -> res.set(vr, s, i.toDouble()) } }
            ef.run(body, sc)
            if (broke(b, s)) break
        }
    }

    private fun forEach(b: Block, s: Scope) {
        val key = res.arrayKey(b.string("array") ?: return, s) ?: return
        val a = res.array(key, s, false)?.toList() ?: return
        val body = body(b)
        for ((i, e) in a.withIndex()) {
            if (i >= MAX_LOOP) break
            b.string("value")?.let { res.varRef(it, s, true)?.let { vr -> res.set(vr, s, elementNumber(e)) } }
            b.string("index")?.let { res.varRef(it, s, true)?.let { vr -> res.set(vr, s, i.toDouble()) } }
            // an array of scopes also sets the scope for THIS in the body
            val sc = Ref.decode(e)?.let { res.ref(it, s) } ?: s
            ef.run(body, sc)
            if (broke(b, s)) break
        }
    }

    private fun forLoop(b: Block, s: Scope) {
        var i = res.number(b.first("start"), s)?.toInt() ?: 0
        val end = res.number(b.first("end"), s)?.toInt() ?: return
        val step = res.number(b.first("add"), s)?.toInt() ?: 1
        val inclusive = b.string("compare") == "less_than_or_equals"
        val name = b.string("value")
        val body = body(b)
        var n = 0
        while ((if (inclusive) i <= end else i < end) && n++ < MAX_LOOP && step > 0) {
            name?.let { res.varRef(it, s, true)?.let { vr -> res.set(vr, s, i.toDouble()) } }
            ef.run(body, s)
            if (broke(b, s)) break
            i += step
        }
    }

    private fun whileLoop(b: Block, s: Scope) {
        val body = body(b)
        val limit = b.block("limit")
        var n = 0
        while (n++ < MAX_LOOP && (limit == null || cond.eval(limit, s) == Tri.TRUE)) {
            ef.run(body, s)
            if (broke(b, s)) break
        }
    }

    // ------------------------------------------------------------------ meta_effect

    /** `meta_effect = { text = { effects with [TOKEN] } TOKEN = value }`: the tokens are replaced by their literal value ([?var] by the variable as an integer). */
    private fun metaEffect(b: Block, s: Scope) {
        val text = b.block("text") ?: return
        val subs = HashMap<String, String>()
        for (n in b.entries) { val k = n.key ?: continue; if (k == "text" || k == "tooltip") continue; (n.value as? Scalar)?.let { subs[k] = metaValue(it.text, s) } }
        ef.run(substitute(text, subs, s), s)
    }

    private fun metaValue(t: String, s: Scope): String {
        val m = Regex("^\\[\\?(.+)]$").find(t)
        if (m != null) return res.number(m.groupValues[1], s)?.let { res.numText(Math.floor(it)) } ?: t
        return t
    }

    private fun sub(t: String, subs: Map<String, String>, s: Scope): String {
        if (t.indexOf('[') < 0) return t
        var r = t
        for ((k, v) in subs) r = r.replace("[$k]", v)
        return Regex("\\[\\?([^\\]]+)]").replace(r) { m -> res.number(m.groupValues[1], s)?.let { res.numText(Math.floor(it)) } ?: m.value }
    }

    private fun substitute(b: Block, subs: Map<String, String>, s: Scope): Block = Block(b.entries.map { n ->
        val v = n.value
        Node(n.key?.let { sub(it, subs, s) }, n.op, when (v) { is Scalar -> Scalar(sub(v.text, subs, s), v.quoted); is Block -> substitute(v, subs, s) }, n.line)
    }, b.tag)
}
