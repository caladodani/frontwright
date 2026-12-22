package io.cwmobile.data

import io.cwmobile.script.Block
import io.cwmobile.script.Scalar

class DecisionCategory(val id: String, val icon: String?, val picture: String?, val priority: Int, val allowed: Block?, val visible: Block?, val visibleWhenEmpty: Boolean)

class DecisionDef(
    val id: String,
    val category: String,
    val icon: String?,
    val priority: Int,
    val cost: Int,
    val days: Int,
    val allowed: Block?,
    val visible: Block?,
    val targeted: Boolean,
    /** Missions (`days_mission_timeout` / `activation`) only appear once an effect activates them, never at start. */
    val mission: Boolean = false,
    /** The whole decision block (available, complete_effect, remove_effect, modifier...) for the effect interpreter. */
    val raw: Block? = null,
)

/**
 * Decision categories and decisions from common/decisions. The trigger language is not evaluated: [Triggers.tagMatch] only
 * looks at tag constraints, and [Triggers.looksHidden] guesses from obvious debug or flag conditions.
 */
object Decisions {
    class Loaded(val categories: Map<String, DecisionCategory>, val decisions: List<DecisionDef>)

    fun load(root: DataRoot): Loaded {
        val cats = LinkedHashMap<String, DecisionCategory>()
        for (f in root.listFiles("common/decisions/categories", "txt")) {
            val doc = try { root.parse(f).root } catch (_: Throwable) { continue }
            for (n in doc.keyed()) {
                val b = n.block ?: continue
                cats[n.key!!] = DecisionCategory(n.key!!, b.string("icon"), b.string("picture"), b.int("priority") ?: 0, b.block("allowed"), b.block("visible"), b.bool("visible_when_empty") ?: true)
            }
        }
        val out = LinkedHashMap<String, DecisionDef>()
        for (f in root.listFiles("common/decisions", "txt")) {
            val doc = try { root.parse(f).root } catch (_: Throwable) { continue }
            for (cn in doc.keyed()) {
                val cb = cn.block ?: continue
                for (dn in cb.keyed()) {
                    val d = dn.block ?: continue
                    // an id defined twice (several files) is listed once; the first definition wins
                    out.putIfAbsent(dn.key!!, DecisionDef(dn.key!!, cn.key!!, d.string("icon"), d.int("priority") ?: 0, d.int("cost") ?: 0, d.int("days_remove") ?: 0, d.block("allowed"), d.block("visible"), d.has("targets") || d.has("target_array"), d.has("days_mission_timeout") || d.has("activation"), d))
                }
            }
        }
        return Loaded(cats, out.values.toList())
    }
}

object Triggers {
    /** true: the block names [tag] (tag / original_tag); false: it names only other tags; null: no tag constraint. */
    fun tagMatch(b: Block?, tag: String): Boolean? {
        if (b == null) return null
        var any = false; var hit = false
        fun walk(x: Block, neg: Boolean) {
            for (e in x.entries) {
                val k = e.key
                val v = e.value
                if ((k == "tag" || k == "original_tag") && v is Scalar) { if (!neg) { any = true; if (v.text == tag) hit = true } }
                else if (v is Block && k != null && k !in IGNORE) walk(v, neg || k == "NOT" || k == "nor")
            }
        }
        walk(b, false)
        return if (!any) null else hit
    }

    private val IGNORE = setOf("limit", "ai_will_do")

    /** Debug-only or flag-driven visibility that this engine cannot satisfy. */
    fun looksHidden(b: Block?): Boolean {
        if (b == null) return false
        var hidden = false
        fun walk(x: Block, neg: Boolean) {
            for (e in x.entries) {
                val k = e.key ?: continue
                val v = e.value
                if (k == "is_debug" && (v as? Scalar)?.text == "yes" && !neg) hidden = true
                if (!neg && (k == "has_country_flag" || k == "has_global_flag" || k == "has_dynamic_modifier" || k == "has_idea" || k == "has_completed_focus" || k == "has_decision" || k == "has_war_with" || k == "has_government")) hidden = true
                if (v is Block) walk(v, neg || k == "NOT")
            }
        }
        walk(b, false)
        return hidden
    }
}
