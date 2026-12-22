package io.cwmobile.gui

import io.cwmobile.data.EquipmentDef
import io.cwmobile.data.GameData
import io.cwmobile.economy.EconomyDefs
import io.cwmobile.game.GameSession
import io.cwmobile.map.MapModel
import java.util.Locale

/** Real numbers summed from the data the engine has (states buildings and resources). Used by panels that do not read the economy simulation. */
class Economy(val civ: Int, val mil: Int, val naval: Int, val infra: Int, val resources: Map<String, Double>, val states: Int) {
    companion object {
        val RESOURCE_ORDER = listOf("oil", "aluminium", "rubber", "tungsten", "steel", "chromium")
        fun of(data: GameData, model: MapModel, session: GameSession, tag: String = session.playerTag): Economy {
            var c = 0; var m = 0; var n = 0; var inf = 0; var cnt = 0
            val res = HashMap<String, Double>()
            val date = session.gameDate()
            for (st in data.states.values) {
                val owner = model.stateOwner[st.id] ?: st.owner
                if (owner != tag) continue
                cnt++
                val b = st.at(date).buildings
                c += b["industrial_complex"] ?: 0; m += b["arms_factory"] ?: 0; n += b["dockyard"] ?: 0; inf += b["infrastructure"] ?: 0
                for ((k, v) in st.resources) res[k] = (res[k] ?: 0.0) + v
            }
            return Economy(c, m, n, inf, res, cnt)
        }
    }
}

/**
 * interface/countryproductionlineview.gui bound to the economy simulation: the player lines (from history/units at the start, then whatever
 * was added), factory counts, efficiency and units per day, the stockpile per line, and an equipment picker for new lines (the category buttons).
 * Naval (dockyard) production is not simulated.
 */
class ProductionPanel(env: PanelEnv) : GuiPanel(env, "production", "interface/countryproductionlineview.gui", "countryproductionlineview") {
    override val hidden = listOf(
        "navy_repair_window", "ship_name_list_window", "production_deployment_window", "tutorial_glow", "tutorial_glow_2",
        "infantry_button_glow", "tank_button_glow", "aircraft_button_glow", "naval_button_glow", "production_MIOs",
    )

    private val lineHidden = arrayOf(
        "has_mio_background", "attach_manufacturer", "change_manufacturer", "production_line_selected", "outdated_equipment_overlay",
        "sub_tech", "carrier_fighter_icon", "equipment_designer", "equipment_designer_can_upgrade", "prod_line_glow", "btn_x10", "btn_x5",
        "efficiency_progressbar_to_max", "factories_sub_5x", "factories_sub_10x", "factories_add_5x", "factories_add_10x", "expand", "convert",
    )

    private var dirty = false
    private var seenVersion = -1
    private var picker: GuiNode? = null

    override fun build(r: GuiNode) {
        // the header sprite is meant at its natural height; the line list starts right below it
        r.find("production_win_top")?.hDim = Dim(272f, false)
        r.find("production_lines")?.y = 272f
        (r.find("item_grid") as? GridNode)?.let { it.slotH = 114f; it.scrollable = true }
        r.button("infantry_button")?.onClick = { openPicker("equipment") }
        r.button("tank_button")?.onClick = { openPicker("armor") }
        r.button("aircraft_button")?.onClick = { openPicker("air") }
        for (n in listOf("naval_button", "naval_repair_button")) r.button(n)?.onClick = { env.toast("Dockyard (naval) production is not simulated") }
    }

    /** Display name of an equipment id: a design name for aircraft designs, else the localisation. */
    private fun eqName(id: String): String = env.economy()?.defs?.equipmentName?.invoke(id) ?: lc(id)

    private fun closePicker() { picker?.let { removeExtra(it) }; picker = null }

    override fun hide() { closePicker(); super.hide() }

    private fun openPicker(cat: String) {
        val r = root ?: return
        val eco = env.economy() ?: return env.toast("The economy is still loading")
        val e = eco.eco(session.playerTag) ?: return
        closePicker()
        val w = env.lib.build("production_equipment_window_military") ?: return
        w.hideAll("production_MIOs", "checkbox", "generic_text_bg_203", "outdated_units", "resources", "close")
        w.orient = Anchor.UPPER_RIGHT; w.origo = Anchor.UPPER_RIGHT; w.x = -4f; w.y = 0f
        val g = w.find("equipments_grid") as? GridNode ?: return
        g.slotW = 335f; g.slotH = 84f; g.maxPerRow = 1; g.scrollable = true
        val list: List<EquipmentDef> = eco.availableEquipment(session.playerTag).filter { eco.defs.categoryOf(it) == cat }
            .sortedWith(compareBy({ it.archetype ?: it.id }, { -it.year }))
        // the aircraft designer is the first entry of the aircraft list: new variants are made there and built from the same list
        if (cat == "air") env.lib.build("military_equipment_info_entry")?.let { en ->
            en.hideAll("prod_line_glow", "missions", "carrier_fighter_icon", "variant", "obsolete", "general_name", "creator_flag", "role_icon", "outdated_equipment_overlay", "resources_grid")
            en.setText("name", "Aircraft designer")
            en.setText("production_cost", "Make your own variants")
            en.button("equipment_button")?.onClick = { closePicker(); env.open("air") }
            g.add(en)
        }
        for (q in list) {
            val en = env.lib.build("military_equipment_info_entry") ?: continue
            en.hideAll("prod_line_glow", "missions", "carrier_fighter_icon", "variant", "obsolete", "general_name", "creator_flag", "role_icon", "outdated_equipment_overlay")
            en.setText("name", eqName(q.id))
            en.setText("production_cost", "IC ${String.format(Locale.US, "%.2f", q.buildCostIc)}   stock ${e.stockOf(q.id).toInt()}")
            (en.find("resources_grid") as? GridNode)?.let { rg ->
                rg.clearItems(); rg.slotW = 35f; rg.slotH = 23f; rg.maxPerRow = 1
                for ((k, v) in q.resources) {
                    val ri = env.lib.build("production_resource_item") ?: continue
                    ri.icon("icon")?.frame = Economy.RESOURCE_ORDER.indexOf(k).coerceAtLeast(0)
                    ri.setText("amount", v.toString())
                    rg.add(ri)
                }
            }
            en.button("equipment_button")?.onClick = {
                if (eco.addLine(session.playerTag, q.id, 1) == null) env.toast("${eqName(q.id)}: ${eco.lastError}")
                closePicker(); dirty = true
            }
            g.add(en)
        }
        if (list.isEmpty() && cat != "air") env.toast("Nothing of this kind is unlocked yet")
        addExtra(w)
        picker = w
    }

    private var pickerDebug = System.getProperty("cw.prodpicker") != null

    override fun refresh() {
        val r = root ?: return
        dirty = false
        if (pickerDebug && env.economy()?.eco(session.playerTag) != null && env.air()?.designs != null) { pickerDebug = false; openPicker(System.getProperty("cw.prodpicker")) }
        val sim = env.economy()
        val e = sim?.eco(session.playerTag)
        val eqs = try { sim?.defs?.equipment ?: data.equipment } catch (_: Throwable) { emptyMap() }
        if (sim == null || e == null) {
            r.setText("operational_factories_value", "-")
            return
        }
        seenVersion = sim.version
        val defs = sim.defs
        r.setText("operational_factories_value", "${e.used()}/${e.mil}")
        r.setText("operational_naval_factories_value", "0/${e.dock}")
        r.setText("operational_naval_factories_repair_value", "0/${e.dock}")
        r.setText("production_output_value", String.format(Locale.US, "%.0f", e.mil * defs.milFactorySpeed))
        r.setText("docyards_output_value", "0")
        r.setText("efficiency_cap_value", "${defs.maxEfficiency.toInt()}%")
        val facTotal = e.lines.sumOf { it.factories }.toDouble()
        val lossShare = if (facTotal <= 0.0) 0.0 else e.lines.sumOf { (1.0 - it.resourceFactor) * it.factories } / facTotal
        r.setText("production_efficiency_loss_value", (if (lossShare > 0.001) "§R" else "") + String.format(Locale.US, "%.0f%%", lossShare * 100) + (if (lossShare > 0.001) "§!" else ""))
        r.setText("factory_bombing_defence_value", "0%")
        val growth = e.lines.firstOrNull { it.factories > 0 && it.efficiency < defs.maxEfficiency }
            ?.let { defs.efficiencyGain * EconomyDefs.EFFICIENCY_GROWTH_SCALE * (defs.maxEfficiency - it.efficiency) / defs.maxEfficiency } ?: 0.0
        r.setText("efficiency_growth_value", String.format(Locale.US, "+%.1f%%", growth))
        val usedBy = HashMap<String, Int>()
        for (l in e.lines) usedBy.merge(defs.categoryOf(eqs[l.equipment]), l.factories, Int::plus)
        for (c in listOf("equipment", "armor", "air")) r.setText("factories_used_$c", "${usedBy[c] ?: 0}")
        for (c in listOf("capital_ships", "screen_ships", "other_ships", "resources", "outdated", "stockpiling", "reinforcing", "upgrading", "refitting")) r.setText("factories_used_$c", "0")

        // resource strip: what the owned states produce minus what the lines consume
        (r.find("resources_grid") as? GridNode)?.let { g ->
            g.clearItems()
            g.slotW = 70f; g.slotH = 31f; g.maxPerRow = 7
            for ((i, k) in Economy.RESOURCE_ORDER.withIndex()) {
                val en = env.lib.build("production_resource_item") ?: continue
                en.icon("icon")?.frame = i
                val own = e.resources[k] ?: 0.0
                val supply = own + (e.imports[k] ?: 0.0) - (e.exports[k] ?: 0.0)
                val use = e.resourceUse[k] ?: 0.0
                val bal = supply - use
                en.setText("amount", (if (bal < -0.5) "§R" else "") + bal.toInt().toString() + (if (bal < -0.5) "§!" else ""))
                en.tooltipProvider = { "§Y${lc(k)}§!\nProduced by owned states: ${own.toInt()}\nBought ${(e.imports[k] ?: 0.0).toInt()}, sold ${(e.exports[k] ?: 0.0).toInt()}\nUsed by the lines: ${String.format(Locale.US, "%.1f", use)}" + (if (bal < -0.5) "\n§RShort: the lines using it lose speed and efficiency. Buy it in the trade window.§!" else "") }
                g.add(en)
            }
        }

        val grid = r.find("item_grid") as? GridNode ?: return
        grid.clearItems()
        for ((idx, l) in e.lines.withIndex()) {
            val en = env.lib.build("production_military_line_entry") ?: continue
            val def = eqs[l.equipment]
            en.hideAll(*lineHidden)
            en.setText("priority", (idx + 1).toString())
            en.setText("name", eqName(l.equipment))
            en.setText("general_name", "")
            en.setText("total_need", "Stock ${String.format(Locale.US, "%,d", e.stockOf(l.equipment).toInt())}")
            val pic = def?.picture
            en.icon("equipment_icon")?.let { ic ->
                val cands = listOfNotNull(defs.equipmentIcon(l.equipment), "GFX_${l.equipment}_medium", "GFX_${pic}_medium", "GFX_archetype_${def?.archetype}_medium")
                val db = env.view.ctx.assets.db
                cands.firstOrNull { env.view.ctx.assets.ready && db.sprite(it) != null }?.let { s -> ic.sprite = s }
            }
            en.setText("speed", String.format(Locale.US, "%.1f", l.perDay))
            en.icon("progressbar")?.progress = l.progress.toFloat().coerceIn(0f, 1f)
            en.icon("efficiency_progressbar")?.progress = (l.efficiency / defs.maxEfficiency).toFloat().coerceIn(0f, 1f)
            en.button("creator_flag")?.flagTag = session.playerTag
            en.setText("factories_used_txt", "${l.factories}")
            (en.find("factories_grid") as? GridNode)?.let { fg ->
                fg.clearItems(); fg.slotW = 29f; fg.slotH = 23f; fg.maxPerRow = 5
                repeat(minOf(l.factories, 15)) { env.lib.build("production_military_factory_item")?.let { f -> f.hideAll("icon_overlay"); fg.add(f) } }
            }
            (en.find("resources_grid") as? GridNode)?.let { rg ->
                rg.clearItems(); rg.slotW = 40f; rg.slotH = 24f; rg.maxPerRow = 1
                for ((k, v) in (def?.resources ?: emptyMap())) {
                    val ri = env.lib.build("production_resource_item") ?: continue
                    ri.icon("icon")?.frame = (Economy.RESOURCE_ORDER.indexOf(k)).coerceAtLeast(0)
                    ri.setText("amount", v.toString())
                    rg.add(ri)
                }
            }
            val id = l.id
            val tag = session.playerTag
            en.button("factories_add_1x")?.onClick = { if (sim.changeFactories(tag, id, 1) == 0) env.toast("No free military factory"); dirty = true }
            en.button("factories_sub_1x")?.onClick = { sim.changeFactories(tag, id, -1); dirty = true }
            en.button("close_production_line")?.onClick = { sim.removeLine(tag, id); dirty = true }
            en.button("increase_priority")?.onClick = { val i = e.lines.indexOfFirst { it.id == id }; if (i > 0) { java.util.Collections.swap(e.lines, i, i - 1); sim.touch() }; dirty = true }
            en.button("decrease_priority")?.onClick = { val i = e.lines.indexOfFirst { it.id == id }; if (i >= 0 && i < e.lines.size - 1) { java.util.Collections.swap(e.lines, i, i + 1); sim.touch() }; dirty = true }
            en.tooltipProvider = {
                "§Y${eqName(l.equipment)}§!\nFactories: ${l.factories}\nEfficiency: ${l.efficiency.toInt()}% (cap ${defs.maxEfficiency.toInt()}%)\nUnits per day: ${String.format(Locale.US, "%.1f", l.perDay)}\nMade so far: ${l.made.toInt()}\nIn the stockpile: ${e.stockOf(l.equipment).toInt()}" +
                    (if (l.resourceFactor < 0.999) "\n§RResources short: speed ${(l.resourceFactor * 100).toInt()}%§!" + (if (e.importShare < 0.999) "\n§RConvoy losses: sea imports at ${(e.importShare * 100).toInt()}%§!" else "") else "")
            }
            grid.add(en)
        }
    }

    override fun tick(delta: Float) {
        val sim = env.economy() ?: return
        if (dirty || sim.version != seenVersion || pickerDebug) refresh()
    }
}
