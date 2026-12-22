package io.cwmobile.game

import io.cwmobile.data.Focus
import io.cwmobile.data.GameData
import io.cwmobile.script.Block
import java.util.Locale

/** Best-effort, localised summary of a focus' completion_reward (markup with colour codes). Unknown effects are counted. */
object FocusText {
    private fun pct(d: Double) = String.format(Locale.US, "%+.0f%%", d * 100).let { if (d >= 0) "§G$it§!" else "§R$it§!" }
    private fun num(d: Double) = (if (d == d.toInt().toDouble()) d.toInt().toString().let { if (d >= 0) "+$it" else it } else String.format(Locale.US, "%+.1f", d)).let { if (d >= 0) "§G$it§!" else "§R$it§!" }

    fun reward(data: GameData, f: Focus): String {
        val rb = f.raw.block("completion_reward") ?: return ""
        val loc = data.localisation
        val lines = ArrayList<String>()
        var other = 0
        fun walk(b: Block) {
            for (n in b.entries) {
                val k = n.key ?: continue
                val v = n.value
                val sc = (v as? io.cwmobile.script.Scalar)?.text
                val d = sc?.toDoubleOrNull()
                when (k) {
                    "add_stability" -> if (d != null) lines.add("Stability: ${pct(d)}")
                    "add_war_support" -> if (d != null) lines.add("War support: ${pct(d)}")
                    "add_political_power" -> if (d != null) lines.add("Political power: ${num(d)}")
                    "add_manpower" -> if (d != null) lines.add("Manpower: ${num(d)}")
                    "add_command_power" -> if (d != null) lines.add("Command power: ${num(d)}")
                    "add_research_slot" -> lines.add("Research slot: §G+${sc ?: 1}§!")
                    "add_ideas", "remove_ideas" -> {
                        val ids = if (v is Block) v.items() else listOfNotNull(sc)
                        for (id in ids) lines.add((if (k == "add_ideas") "Adds idea: " else "Removes idea: ") + "§Y" + loc.display(id) + "§!")
                    }
                    "country_event", "news_event" -> {
                        val id = (v as? Block)?.string("id") ?: sc
                        if (id != null) lines.add("Triggers event: §Y" + (data.events[id]?.title?.let { loc.display(it) } ?: id) + "§!")
                    }
                    "add_popularity" -> if (v is Block) {
                        val i = v.string("ideology"); val p = v.double("popularity")
                        if (i != null && p != null) lines.add("${if (i == "ROOT") "Ruling party" else loc.display(i)} popularity: ${pct(p)}")
                    }
                    "custom_effect_tooltip" -> if (sc != null && !sc.contains("skip")) loc.raw(sc)?.let { lines.add(loc.clean(it)) }
                    "hidden_effect", "limit", "ai_will_do" -> {}
                    else -> if (v is Block && (k == "if" || k == "else" || k == "ROOT" || k.length == 3 && k.all { it.isUpperCase() })) other++ else if (d != null || v is Block) other++
                }
            }
        }
        walk(rb)
        if (other > 0) lines.add("§g+ $other more effect${if (other > 1) "s" else ""}§!")
        return lines.joinToString("\n")
    }
}
