package io.cwmobile.data

import io.cwmobile.script.Block

/**
 * `defined_text` entries from common/scripted_localisation. Each has ordered `text = { trigger = {..} localization_key = K }`
 * alternatives; the game shows the first whose trigger holds (a text without trigger is the default).
 */
class ScriptedLoc(private val defs: Map<String, List<Alt>>) {
    class Alt(val trigger: Block?, val key: String)

    fun has(name: String) = defs.containsKey(name)
    val size get() = defs.size
    fun names(): Set<String> = defs.keys
    fun alternatives(name: String): List<Alt> = defs[name] ?: emptyList()

    companion object {
        val EMPTY = ScriptedLoc(emptyMap())

        fun load(root: DataRoot): ScriptedLoc {
            val out = HashMap<String, MutableList<Alt>>()
            for (f in root.listFiles("common/scripted_localisation", "txt")) {
                val doc = try { root.parse(f).root } catch (_: Throwable) { continue }
                for (d in doc.blocks("defined_text")) {
                    val name = d.string("name") ?: continue
                    val list = out.getOrPut(name) { ArrayList() }
                    for (t in d.blocks("text")) {
                        val k = t.string("localization_key") ?: continue
                        list.add(Alt(t.block("trigger"), k))
                    }
                }
            }
            return ScriptedLoc(out)
        }
    }
}
