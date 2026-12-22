package io.cwmobile.gui

import io.cwmobile.data.TechMod
import java.util.Locale

/** Readable text for technology and doctrine modifiers (the game's own modifier names are used, spelled out). */
object ModText {
    /** Modifiers that are flat additions to a battalion (the game's files write them as whole numbers). */
    private val FLAT = setOf("max_organisation", "max_strength", "supply_consumption", "recon", "entrenchment", "suppression", "default_morale", "combat_width", "manpower")

    private fun pretty(s: String) = s.removePrefix("category_").removePrefix("army_").removePrefix("modifier_").replace('_', ' ').replaceFirstChar { it.uppercase() }

    fun value(m: TechMod): String {
        val v = m.value
        return if (m.key in FLAT && m.key != "default_morale" && m.key != "supply_consumption") String.format(Locale.US, "%+.0f", v)
        else if (m.key == "supply_consumption") String.format(Locale.US, "%+.0f%%", v * 100)
        else if (Math.abs(v) < 5.0) String.format(Locale.US, "%+.0f%%", v * 100) else String.format(Locale.US, "%+.1f", v)
    }

    fun line(m: TechMod): String {
        val scope = if (m.scope.isEmpty()) "" else "  (" + pretty(m.scope) + ")"
        return value(m) + " " + pretty(m.key) + scope
    }

    /** Distinct lines of [mods] (the same line is not repeated), at most [max]. */
    fun lines(mods: List<TechMod>, max: Int = 12): List<String> {
        val merged = LinkedHashMap<String, Double>()
        for (m in mods) merged.merge(m.scope + "|" + m.key, m.value, Double::plus)
        return merged.entries.take(max).map { (k, v) -> line(TechMod(k.substringBefore('|'), k.substringAfter('|'), v)) }
    }
}
