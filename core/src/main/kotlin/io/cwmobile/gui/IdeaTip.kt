package io.cwmobile.gui

import io.cwmobile.data.GameData
import io.cwmobile.script.Scalar
import java.util.Locale

/**
 * Tooltip of a national spirit or idea: the game's own name and description and the modifiers of the idea, one per line, coloured green
 * when the effect is good for the country and red when it is bad. Names come from the game's `MODIFIER_*` / modifier localisation.
 * SIMPLIFIED: the PC colours each modifier by its definition in the game code; here "good" is a positive value except for the modifiers
 * that are costs, times or consumption (where lower is better), see [lowerIsBetter].
 */
object IdeaTip {
    /** Modifiers that the game writes as plain decimals, not percentages. */
    private val DECIMAL = setOf("political_power_gain", "command_power_gain", "stability_weekly", "war_support_weekly", "naval_base_supply", "max_command_power")

    fun lowerIsBetter(key: String): Boolean = listOf("cost", "_time", "consumption", "upkeep", "decay", "penalty", "casualties", "attrition", "lack_", "consumer_goods").any { key.contains(it) }

    fun nameOf(data: GameData, key: String): String {
        val loc = data.localisation
        for (k in listOf("MODIFIER_" + key.uppercase(), key, key.uppercase())) if (loc.has(k) && !loc.display(k, "").startsWith(" ")) return loc.display(k, key)
        return key.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }

    fun valueText(key: String, v: Double): String =
        if (key in DECIMAL) String.format(Locale.US, "%+.2f", v)
        else if (Math.abs(v) < 5.0) String.format(Locale.US, "%+.1f%%", v * 100).replace(".0%", "%")
        else String.format(Locale.US, "%+.0f", v)

    /** The tooltip of idea [id]: title, description and modifier lines. */
    fun of(data: GameData, id: String): String {
        val loc = data.localisation
        val sb = StringBuilder()
        sb.append("§Y").append(loc.display(id, id.replace('_', ' '))).append("§!")
        loc.raw("${id}_desc")?.let { sb.append('\n').append(loc.clean(it)) }
        val def = data.ideas[id]
        val mods = def?.modifier?.entries ?: emptyList()
        var n = 0
        for (m in mods) {
            val k = m.key ?: continue
            val v = (m.value as? Scalar)?.asDouble() ?: continue
            if (k == "sprite" || n >= 14) continue
            val good = (v > 0) != lowerIsBetter(k)
            sb.append('\n').append(if (good) "§G" else "§R").append(valueText(k, v)).append("§! ").append(nameOf(data, k))
            n++
        }
        def?.raw?.block("research_bonus")?.let { rb ->
            for (e in rb.entries) {
                val k = e.key ?: continue
                val v = (e.value as? Scalar)?.asDouble() ?: continue
                sb.append("\n§G").append(valueText("research", v)).append("§! ").append(io.cwmobile.i18n.Tr.t("research speed")).append(" (").append(loc.display(k, k.replace('_', ' '))).append(")")
            }
        }
        return sb.toString()
    }
}
