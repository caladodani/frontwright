package io.cwmobile.fx

import com.badlogic.gdx.utils.JsonReader
import com.badlogic.gdx.utils.JsonValue

/** A part of the scripted world that is saved with the game as one JSON object under [key] (see [ScriptState.serialize]). */
interface Persist {
    val key: String
    /** A tree of Map / List / String / Number / Boolean / null (see [Gen]). */
    fun save(): Any?
    fun load(v: JsonValue?)
    fun reset()
}

/** Tiny JSON text writer for the saved tree of maps and lists (libGDX's own Json needs class tags for maps). */
object Gen {
    fun write(v: Any?, sb: StringBuilder = StringBuilder()): StringBuilder {
        when (v) {
            null -> sb.append("null")
            is String -> quote(v, sb)
            is Boolean -> sb.append(v)
            is Int, is Long -> sb.append(v.toString())
            is Double -> sb.append(if (v.isNaN() || v.isInfinite()) "0" else if (v == Math.floor(v) && Math.abs(v) < 1e15) v.toLong().toString() else v.toString())
            is Float -> write(v.toDouble(), sb)
            is Map<*, *> -> { sb.append('{'); var first = true; for ((k, x) in v) { if (!first) sb.append(','); first = false; quote(k.toString(), sb); sb.append(':'); write(x, sb) }; sb.append('}') }
            is Iterable<*> -> { sb.append('['); var first = true; for (x in v) { if (!first) sb.append(','); first = false; write(x, sb) }; sb.append(']') }
            else -> quote(v.toString(), sb)
        }
        return sb
    }

    private fun quote(s: String, sb: StringBuilder) {
        sb.append('"')
        for (c in s) when (c) {
            '"' -> sb.append("\\\""); '\\' -> sb.append("\\\\"); '\n' -> sb.append("\\n"); '\r' -> sb.append("\\r"); '\t' -> sb.append("\\t")
            else -> if (c < ' ') sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
        }
        sb.append('"')
    }

    fun strMap(v: JsonValue?): Map<String, String> { val out = LinkedHashMap<String, String>(); v?.forEach { out[it.name] = it.asString() ?: "" }; return out }
    fun dblMap(v: JsonValue?): Map<String, Double> { val out = LinkedHashMap<String, Double>(); v?.forEach { out[it.name] = it.asDouble() }; return out }
    fun strList(v: JsonValue?): List<String> = v?.map { it.asString() ?: "" } ?: emptyList()
}

/**
 * Variables of states, characters and the whole world, arrays, event targets and variables holding scopes. Country variables stay in
 * [CState.vars]. Arrays hold number texts or encoded [Ref]s. Everything here is saved.
 */
class ScriptState : Persist {
    override val key = "vars"
    val globalVars = HashMap<String, Double>()
    /** "S:12" / "H:charId" -> variables. */
    val entVars = HashMap<String, HashMap<String, Double>>()
    /** "G:name", "C:GER:name", "S:12:name", "H:id:name" -> array. */
    val arrays = HashMap<String, MutableList<String>>()
    val globalTargets = HashMap<String, Ref>()
    /** "entity|name" -> the scope a variable holds (set_variable = { v = FROM }). */
    val refVars = HashMap<String, Ref>()
    /** Global flag -> epoch day it expires (`set_global_flag = { flag = x days = n }`). */
    val globalFlagExpiry = HashMap<String, Long>()
    /** Original tag -> dynamic tags made from it by civil wars and `create_dynamic_country`. */
    val dynamicTags = HashMap<String, MutableList<String>>()
    /** Display names of dynamic (civil war) countries. */
    val dynamicNames = HashMap<String, String>()
    /** The new-game on_startup ran, and the last week/month the calendar on_actions ran for. */
    var startupDone = false
    /** How many pieces of `on_startup` ran (a save made while the start was running continues there). */
    var startupIndex = 0
    var lastWeekly = Long.MIN_VALUE
    var lastMonth = -1
    /** Numeric value and set day of flags: key "C:GER|flag", "S:12|flag" or "G|flag". */
    val flagVal = HashMap<String, Double>()
    val flagDay = HashMap<String, Long>()
    /** Country -> focus tree id loaded by `load_focus_tree`. */
    val focusTree = HashMap<String, String>()
    /** [character id, trait, epoch day] of `add_timed_unit_leader_trait`. */
    val timedTraits = ArrayList<List<String>>()
    /** Country -> state of its capital after `set_capital`. */
    val capitals = HashMap<String, Int>()

    fun varsOf(entKey: String): HashMap<String, Double> = entVars.getOrPut(entKey) { HashMap() }

    override fun reset() { globalVars.clear(); entVars.clear(); arrays.clear(); globalTargets.clear(); refVars.clear(); globalFlagExpiry.clear(); dynamicTags.clear(); capitals.clear(); timedTraits.clear(); focusTree.clear(); flagVal.clear(); flagDay.clear(); startupDone = false; startupIndex = 0; lastWeekly = Long.MIN_VALUE; lastMonth = -1; dynamicNames.clear() }

    override fun save(): Any? = mapOf(
        "g" to globalVars, "e" to entVars.filter { it.value.isNotEmpty() },
        "a" to arrays.filter { it.value.isNotEmpty() }, "t" to globalTargets.mapValues { it.value.encode() }, "r" to refVars.mapValues { it.value.encode() },
        "gx" to globalFlagExpiry, "dt" to dynamicTags, "cap" to capitals, "tt" to timedTraits, "ft" to focusTree, "fv" to flagVal, "fd" to flagDay, "su" to startupDone, "si" to startupIndex, "dn" to dynamicNames, "lw" to lastWeekly, "lm" to lastMonth,
    )

    override fun load(v: JsonValue?) {
        reset()
        if (v == null) return
        globalVars.putAll(Gen.dblMap(v.get("g")))
        v.get("e")?.forEach { e -> entVars[e.name] = HashMap(Gen.dblMap(e)) }
        v.get("a")?.forEach { a -> arrays[a.name] = ArrayList(Gen.strList(a)) }
        for ((k, t) in Gen.strMap(v.get("t"))) Ref.decode(t)?.let { globalTargets[k] = it }
        for ((k, t) in Gen.strMap(v.get("r"))) Ref.decode(t)?.let { refVars[k] = it }
        v.get("gx")?.forEach { globalFlagExpiry[it.name] = it.asLong() }
        v.get("dt")?.forEach { dynamicTags[it.name] = ArrayList(Gen.strList(it)) }
        v.get("cap")?.forEach { capitals[it.name] = it.asInt() }
        v.get("tt")?.forEach { timedTraits.add(Gen.strList(it)) }
        focusTree.putAll(Gen.strMap(v.get("ft")))
        dynamicNames.putAll(Gen.strMap(v.get("dn")))
        startupDone = v.getBoolean("su", false); startupIndex = v.getInt("si", 0); lastWeekly = v.getLong("lw", Long.MIN_VALUE); lastMonth = v.getInt("lm", -1)
        flagVal.putAll(Gen.dblMap(v.get("fv"))); v.get("fd")?.forEach { flagDay[it.name] = it.asLong() }
    }

    companion object {
        fun parse(text: String?): JsonValue? = if (text.isNullOrEmpty()) null else JsonReader().parse(text)
    }
}
