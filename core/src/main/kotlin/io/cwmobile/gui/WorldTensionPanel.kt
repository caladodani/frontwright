package io.cwmobile.gui

import io.cwmobile.fx.TensionSource
import java.time.LocalDate
import java.util.Locale

/**
 * interface/worldtensionwindowpopup.gui bound to [io.cwmobile.fx.WorldTension]: every source with the country that caused it, the date, the points and the
 * reason, sortable by date, country or value, and the list of running wars. The reasons of the sources are decoded here (war, faction, guarantee, annexed
 * state, justification) or looked up in the localisation (the `name` of an `add_named_threat`).
 */
class WorldTensionPanel(env: PanelEnv) : GuiPanel(env, "worldtension", "interface/worldtensionwindowpopup.gui", "world_tension_popup") {
    private var sort = "value"
    private var wars = false
    private var shownKey = ""

    override fun build(r: GuiNode) {
        r.center()
        r.button("sort_date_button")?.onClick = { sort = "date"; wars = false; shownKey = ""; refresh() }
        r.button("sort_country_button")?.onClick = { sort = "country"; wars = false; shownKey = ""; refresh() }
        r.button("sort_value_button")?.onClick = { sort = "value"; wars = false; shownKey = ""; refresh() }
        r.button("show_wars_button")?.onClick = { wars = !wars; shownKey = ""; refresh() }
        r.button("close_button")?.onClick = { env.close() }
        // the game sets these captions through `text =`, which the loader does not read: write them here
        for ((b, label) in listOf("sort_date_button" to "Date", "sort_country_button" to "Country", "sort_value_button" to "Tension", "show_wars_button" to "Wars")) r.button(b)?.apply { font = "hoi_16mbs"; textMarkup = "§H$label§!" }
    }

    override fun tick(delta: Float) { refresh() }

    private fun reasonText(s: TensionSource): String {
        val r = s.reason
        val name = { t: String -> data.countryName(t) }
        return when {
            r.startsWith("war:") -> "War against " + name(r.removePrefix("war:"))
            r.startsWith("justify:") -> "Justifies a war goal against " + name(r.removePrefix("justify:"))
            r.startsWith("annex:") -> "Took " + (r.removePrefix("annex:").toIntOrNull()?.let { loc.display("STATE_$it", "state $it") } ?: "a state")
            r == "faction" -> "Faction"
            r == "guarantee" -> "Guaranteed independence"
            r == "liberate" -> "Liberated a country"
            else -> loc.display(r, r.replace('_', ' '))
        }
    }

    override fun refresh() {
        val r = root ?: return
        val t = session.fx.tension
        val sim = env.war()
        val key = "${t.version}|$sort|$wars|${sim?.wars?.wars?.size}|${session.date.year}${session.date.monthValue}"
        if (key == shownKey) return
        shownKey = key
        r.setText("window_name", "§H" + lc("THREAT_WINDOW_NAME", "World Tension") + ": " + String.format(Locale.US, "%.0f%%", t.value()) + "§!")
        val g = r.find("list") as? GridNode ?: return
        g.clearItems(); g.slotW = 465f; g.slotH = 44f; g.maxPerRow = 1; g.scrollable = true
        val none = r.find("no_surces_info")
        if (wars) {
            val ws = sim?.wars?.wars ?: emptyList()
            none?.visible = ws.isEmpty()
            (none as? TextNode)?.setText("§Y" + "No wars are running." + "§!")
            for (w in ws) {
                val e = env.lib.build("world_tension_war_entry") ?: continue
                e.setText("war_name", data.countryName(w.attacker) + " - " + data.countryName(w.defender) + "\n" + w.attackers.size + " vs " + w.defenders.size)
                e.hideAll("warscore_progressbar", "tension_war_list_major")
                (e.find("attacker_country_flag") as? IconNode)?.flagTag = w.attacker
                (e.find("defender_country_flag") as? IconNode)?.flagTag = w.defender
                g.add(e)
            }
            return
        }
        val rows = t.sources.filter { Math.abs(it.value) >= 0.05 }.let { l ->
            when (sort) {
                "date" -> l.sortedByDescending { it.day }
                "country" -> l.sortedWith(compareBy({ data.countryName(it.country) }, { -it.value }))
                else -> l.sortedByDescending { it.value }
            }
        }
        none?.visible = rows.isEmpty()
        (none as? TextNode)?.setText("§Y" + lc("NO_THREAT_SOURCES_WINDOW", "No sources of world tension.") + "§!")
        for (s in rows.take(120)) {
            val e = env.lib.build("world_tension_entry") ?: continue
            e.setText("country_name", data.countryName(s.country))
            e.setText("date", LocalDate.ofEpochDay(s.day).let { io.cwmobile.i18n.Tr.date(it) })
            e.setText("value", (if (s.value >= 0) "§R+" else "§G") + String.format(Locale.US, "%.1f", s.value) + "§!")
            e.setText("reason", reasonText(s))
            e.hideAll("tracking_icon")
            (e.find("country_flag") as? IconNode)?.flagTag = s.country
            g.add(e)
        }
    }

    fun showPanel(): Boolean { shownKey = ""; return show() }
}
