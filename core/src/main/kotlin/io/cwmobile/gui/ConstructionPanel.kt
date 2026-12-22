package io.cwmobile.gui

import java.util.Locale

/**
 * interface/countryconstructionsview.gui bound to the economy simulation. The location is the state picked on the map while this panel is
 * open (the capital state at first); the building buttons queue one level there (the first province of the state for provincial buildings
 * such as forts); the queue shows the projects with their progress and the civilian factories working on each, and can be reordered or cancelled.
 */
class ConstructionPanel(env: PanelEnv) : GuiPanel(env, "construction", "interface/countryconstructionsview.gui", "countryconstructionsview") {
    override val hidden = listOf("possible_facility_constructions", "tutorial_glow", "temp", "minimize", "expand")

    private var dirty = false
    private var seenVersion = -1
    /** State the building buttons act on; 0 = the capital state. */
    var target = 0
        set(v) { field = v; dirty = true }

    override fun build(r: GuiNode) {
        for (n in listOf("factories_sub_1x", "factories_sub_5x", "factories_sub_10x", "factories_add_1x", "factories_add_5x", "factories_add_10x")) {
            r.button(n)?.onClick = { env.toast("Civilian factories are assigned automatically, in queue order") }
        }
    }

    private fun stateName(id: Int): String = lc(data.states[id]?.name ?: "STATE_$id", "State $id")

    private fun targetState(): Int {
        if (target != 0) return target
        return data.countryStart(session.playerTag)?.capital ?: 0
    }

    override fun refresh() {
        val r = root ?: return
        dirty = false
        val sim = env.economy()
        val e = sim?.eco(session.playerTag)
        if (sim == null || e == null) { r.setText("construction_title", "§HConstruction§!"); return }
        seenVersion = sim.version
        val tag = session.playerTag
        val pool = Math.max(0, e.civFree - Math.ceil(e.tradePaid).toInt() - e.repairFactories + Math.floor(e.tradeGained).toInt())
        r.setText("available_factories_value", pool.toString())
        r.setText("traded_factories_value", String.format(Locale.US, "%+.0f", e.tradeGained - Math.ceil(e.tradePaid)))
        r.setText("local_factories_value", e.civ.toString())
        r.setText("cic_bank_value", "0")
        val mods = sim.modifiers(tag)
        r.setText("construction_speed_value", String.format(Locale.US, "%+.0f%%", (mods["production_speed_buildings_factor"] ?: 0.0) * 100))
        r.setText("factories_used_txt", "${e.civUsed}/$pool")
        val st = targetState()
        val free = if (st != 0) sim.freeSlots(e, st) else 0
        r.setText("construction_title", "§H" + lc("CONSTRUCTION_CONSTRUCTION_LABEL", "Construction") + "§!")

        val lines = r.find("item_grid") as? GridNode
        lines?.let { g ->
            g.clearItems(); g.slotW = 400f; g.slotH = 54f; g.scrollable = true
            // repairs of damaged buildings come first: the civilian factories that go to the repair queue before the projects
            for ((dst, dbld, dmg) in sim.damage.entries().filter { (sim.occupation.controllerOf(it.first) ?: sim.currentOwners()[it.first]) == tag }.take(8)) {
                val en = env.lib.build("production_building_line_entry") ?: continue
                en.hideAll("new_glow", "relative_flag", "ongoing_contruction_anim", "increase_amount", "decrease_amount", "scorched_icon", "overlay", "close_production_line", "increase_priority", "decrease_priority")
                val def = data.buildingDefs.buildings[dbld]
                en.setText("location", "§RRepair§! " + stateName(dst))
                en.icon("picture")?.frame = ((def?.iconFrame ?: 1) - 1).coerceAtLeast(0)
                val lvl = sim.level(dst, dbld).coerceAtLeast(1)
                en.icon("progress")?.progress = (1.0 - dmg / lvl).toFloat().coerceIn(0f, 1f)
                en.setText("factories", "${e.repairFactories}")
                en.setText("queued", String.format(Locale.US, "%.1f", dmg))
                en.tooltipProvider = { "§Y${lc(dbld)}§! in ${stateName(dst)}\n${String.format(Locale.US, "%.2f", dmg)} damaged levels do not work\nThe civilian factories repair ${String.format(Locale.US, "%.0f", sim.rules.factoryRepair * sim.rules.factoryRepairFactor)}% of a level a day each, before construction" }
                g.add(en)
            }
            for (j in e.builds) {
                val en = env.lib.build("production_building_line_entry") ?: continue
                en.hideAll("new_glow", "relative_flag", "repair", "ongoing_contruction_anim", "increase_amount", "decrease_amount", "scorched_icon", "overlay")
                val def = data.buildingDefs.buildings[j.building]
                en.setText("location", stateName(j.state) + (if (j.province != 0) " (province ${j.province})" else ""))
                en.icon("picture")?.frame = ((def?.iconFrame ?: 1) - 1).coerceAtLeast(0)
                en.icon("progress")?.progress = (j.progress / j.cost).toFloat().coerceIn(0f, 1f)
                en.setText("factories", "${j.factories}")
                en.setText("queued", "${(j.progress / j.cost * 100).toInt()}%")
                val id = j.id
                en.button("close_production_line")?.onClick = { sim.cancelBuild(tag, id); dirty = true }
                en.button("increase_priority")?.onClick = { val i = e.builds.indexOfFirst { it.id == id }; if (i > 0) { java.util.Collections.swap(e.builds, i, i - 1); sim.touch() }; dirty = true }
                en.button("decrease_priority")?.onClick = { val i = e.builds.indexOfFirst { it.id == id }; if (i >= 0 && i < e.builds.size - 1) { java.util.Collections.swap(e.builds, i, i + 1); sim.touch() }; dirty = true }
                en.tooltipProvider = { "§Y${lc(j.building)}§!\n${stateName(j.state)}\nProgress ${j.progress.toInt()} / ${j.cost.toInt()} IC\nCivilian factories on it: ${j.factories}" }
                g.add(en)
            }
            env.lib.build("static_consumer_goods_entry")?.let { en -> en.setText("factories", e.consumerFactories.toString()); g.add(en) }
        }

        // Offered buildings: buildable ones whose unlocking technology (if any) the country has researched. Sections follow the
        // level cap in common/buildings: province_max = province building, shares_slots = shared slot building, otherwise a state building.
        val defs = sim.buildable(tag)
        fun fill(gridName: String, pick: (io.cwmobile.data.BuildingDef) -> Boolean) {
            val g = r.find(gridName) as? GridNode ?: return
            g.clearItems()
            g.slotW = 46f; g.slotH = 50f; g.maxPerRow = 5
            for (d in defs.filter(pick)) {
                val en = env.lib.build("start_construction_entry") ?: continue
                en.button("start_construction_button")?.apply {
                    frameOverride = (d.iconFrame - 1).coerceAtLeast(0)
                    tooltipProvider = { "§Y${lc(d.id)}§!\n" + lc(d.id + "_desc", "") + "\nCost ${sim.buildCost(d, targetState()).toInt()} IC in ${stateName(targetState())}" + (if (d.sharesSlots && !d.provincial) " (base ${d.baseCost.toInt()}, infrastructure ${String.format(Locale.US, "%.1f", sim.infraOfState(targetState()))} lowers it)" else "") }
                    onClick = {
                        val s = targetState()
                        val prov = if (d.provincial) (data.states[s]?.provinces?.firstOrNull { p -> env.war()?.world?.graph?.isLand(p) != false } ?: 0) else 0
                        val job = sim.startBuild(tag, s, d.id, prov)
                        if (job == null) env.toast("${lc(d.id)}: ${sim.lastError}") else env.toast("${lc(d.id)} queued in ${stateName(s)}")
                        dirty = true
                    }
                }
                en.hideAll("start_construction_overlay")
                g.add(en)
            }
        }
        fill("non_shared_item_grid") { !it.provincial && !it.sharesSlots }
        fill("shared_item_grid") { it.sharesSlots && !it.provincial }
        fill("province_item_grid") { it.provincial }
        // sections stack under each other (the game collapses/expands them in code)
        var y = 0f
        for ((sec, grid) in listOf("possible_state_constructions" to "non_shared_item_grid", "possible_shared_constructions" to "shared_item_grid", "possible_province_constructions" to "province_item_grid")) {
            val sn = r.find(sec) ?: continue
            val g = r.find(grid) as? GridNode ?: continue
            sn.y = y
            val rows = (g.children.size + g.maxPerRow - 1) / g.maxPerRow
            y += 62f + rows * g.slotH + 6f
        }
        r.setText("location", stateName(st) + ": $free of ${sim.slotsOf(st)} slots free, infrastructure ${String.format(Locale.US, "%.1f", sim.infraOfState(st))}")
        @Suppress("UNUSED_VARIABLE") val unused = String.format(Locale.US, "%d", e.states)
    }

    override fun tick(delta: Float) {
        val sim = env.economy() ?: return
        if (dirty || sim.version != seenVersion) refresh()
    }
}
