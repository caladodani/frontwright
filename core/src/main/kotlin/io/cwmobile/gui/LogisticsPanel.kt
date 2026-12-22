package io.cwmobile.gui

import java.util.Locale

/**
 * interface/countrylogisticsview.gui: one row per starting production line with the stockpile from history/units.
 * Needs and fuel are not simulated, so need and balance are derived from the production rate only.
 */
class LogisticsPanel(env: PanelEnv) : GuiPanel(env, "logistics", "interface/countrylogisticsview.gui", "countrylogisticsview") {
    override val hidden = listOf("logistics_info_window", "logistics_fuel_window", "nuke", "viewing_flag")

    override fun build(r: GuiNode) {
        (r.find("materiel_grid") as? GridNode)?.let { it.scrollable = true; it.y += 34f }
    }

    override fun refresh() {
        val r = root ?: return
        val eco = Economy.of(data, env.model, session)
        val oob = data.oob(session.playerTag)
        val eqs = try { data.equipment } catch (_: Throwable) { emptyMap() }
        r.setText("military_factories_label", "${eco.mil}")
        r.setText("naval_factories_label", "${eco.naval}")
        r.setText("fuel_info", "")
        (r.find("resource_strip_container")?.find("resources_grid") as? GridNode)?.let { g ->
            g.clearItems(); g.slotW = 70f; g.slotH = 31f; g.maxPerRow = 7
            for ((i, k) in Economy.RESOURCE_ORDER.withIndex()) {
                val e = env.lib.build("production_resource_item") ?: env.lib.build("logistics_overview_resource_item") ?: continue
                e.icon("icon")?.frame = i
                e.setText("amount", (eco.resources[k] ?: 0.0).toInt().toString()); e.setText("value", (eco.resources[k] ?: 0.0).toInt().toString())
                g.add(e)
            }
        }
        val g = r.find("materiel_grid") as? GridNode ?: return
        g.clearItems(); g.slotW = 640f; g.slotH = 46f; g.maxPerRow = 1
        val rows = oob?.production ?: emptyList()
        for (l in rows) {
            val def = eqs[l.equipment]
            val e = env.lib.build("logistics_overview_land_equipment_entry") ?: continue
            val perDay = def?.let { if (it.buildCostIc > 0) l.factories * 4.5 * (l.efficiency / 100.0) / it.buildCostIc else 0.0 } ?: 0.0
            val stock = oob?.stockpile?.get(l.equipment) ?: 0
            e.setText("equipment_type", lc(l.equipment))
            e.setText("produced", String.format(Locale.US, "%.1f", perDay))
            e.setText("needs", "0")
            e.setText("balance", String.format(Locale.US, "§G+%.1f§!", perDay))
            e.setText("in_stock", stock.toString())
            e.icon("efficiency_progressbar")?.progress = (l.efficiency / 100.0).toFloat().coerceIn(0f, 1f)
            e.icon("status_progressbar")?.progress = 1f
            e.hideAll("status_progress_marker", "resources_grid")
            e.icon("equipment_icon")?.let { ic ->
                val db = env.view.ctx.assets.db
                listOf("GFX_${l.equipment}_medium", "GFX_${def?.picture}_medium", "GFX_archetype_${def?.archetype}_medium")
                    .firstOrNull { env.view.ctx.assets.ready && db.sprite(it) != null }?.let { s -> ic.sprite = s }
            }
            g.add(e)
        }
    }
}
