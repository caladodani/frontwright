package io.cwmobile.gui

import io.cwmobile.economy.EcoRules
import io.cwmobile.economy.OccState
import java.util.Locale

/**
 * interface/countryoccupationview.gui bound to [io.cwmobile.economy.OccupationSim]: one entry per country the player occupies (flag, states, manpower and
 * factory yield, occupation law, garrison) with its occupied states below (resistance bar, compliance bar, active modifiers, garrison). Tapping the law
 * button of a country opens the game's law window (`select_occupation_setting_container`) with the modifiers of every law. Each country has one law
 * (SIMPLIFIED: the game also lets one state have its own law; garrison templates and the garrison log are not simulated, the garrison is a manpower number).
 * The countries that occupy the player's land are listed too, read-only.
 */
class OccupationPanel(env: PanelEnv) : GuiPanel(env, "occupation", "interface/countryoccupationview.gui", "countryoccupationview") {
    override val hidden = listOf(
        "garrison_log_open", "equipment_open", "foreign_support", "sort_buttons", "show_non_resisting_container", "resistance_tab_button", "compliance_tab_button",
        "select_law_button", "selected_law", "select_law_icon", "invalid_default_law",
    )

    private var picker: GuiNode? = null
    private var list: ListNode? = null
    private var seenVersion = -1
    private var seenOcc = -1
    private var dirty = false
    private var tick = 0f

    override fun build(r: GuiNode) {
        r.dockRight(6f, 70f)
        r.hDim = Dim(-76f, false)
        r.find("header")?.let { it.hDim = Dim(60f, false) }
        val grid = r.find("occupation_territories_list")
        val parent = grid?.parent
        if (grid != null && parent != null) {
            val l = ListNode("list", "occupation_list")
            l.x = grid.x; l.y = grid.y; l.wDim = grid.wDim; l.hDim = Dim(-6f, false); l.orient = grid.orient
            val idx = parent.children.indexOf(grid)
            parent.children[idx] = l; l.parent = parent
            list = l
        }
        r.find("occupation_territories_list_container_bottom_margin")?.y = 70f
    }

    override fun hide() { closePicker(); super.hide() }

    private fun closePicker() { picker?.let { removeExtra(it) }; picker = null }

    private fun sim() = env.economy()

    private fun fmt(d: Double) = String.format(Locale.US, "%.0f", d)
    private fun compact(v: Double) = if (v >= 1_000_000) String.format(Locale.US, "%.1fM", v / 1_000_000) else if (v >= 1000) String.format(Locale.US, "%.1fK", v / 1000) else fmt(v)

    override fun tick(delta: Float) {
        val s = sim() ?: return
        tick += delta
        if (dirty || s.occupation.version != seenOcc || (tick > 2f && s.version != seenVersion)) { tick = 0f; refresh() }
    }

    private fun modName(k: String) = lc(k, k.replace('_', ' ').replaceFirstChar { it.uppercase() })

    private fun pct(v: Double) = (if (v > 0) "+" else "") + String.format(Locale.US, "%.0f%%", v * 100)

    private fun colorFor(good: Boolean, v: Double) = if (v == 0.0) "" else if (good == (v > 0)) "§G" else "§R"

    override fun refresh() { val t0 = System.nanoTime(); try { fillAll() } finally { io.cwmobile.Perf.slow("panel.occupation", t0) } }

    private fun fillAll() {
        val r = root ?: return
        dirty = false
        val s = sim()
        val l = list ?: return
        l.children.clear()
        r.setText("title", "§H" + lc("COUNTRY_OCCUPATION_TITLE", "Occupation") + "§!")
        if (s == null) { r.setText("garrison_template_text", "The economy is still loading"); return }
        seenVersion = s.version; seenOcc = s.occupation.version
        val me = session.playerTag
        val occ = s.occupation
        val mine = occ.occupiedBy(me)
        val total = mine.sumOf { it.garrison }; val need = mine.sumOf { it.required }
        r.setText("garrison_template_text", if (mine.isEmpty()) "You occupy no state" else "Garrison §Y${compact(total)}§! of ${compact(need)} men   (pool ${compact(s.eco(me)?.manpower ?: 0.0)})")
        val groups = mine.groupBy { it.occupied }.entries.sortedByDescending { e -> e.value.sumOf { it.resistance } }
        for ((occupied, states) in groups) l.add(countryEntry(me, occupied, states, true))
        // the countries that hold the player's land
        val lost = occ.occupiedOf(me).groupBy { it.occupier }
        for ((occupier, states) in lost) l.add(countryEntry(occupier, me, states, false))
        if (groups.isEmpty() && lost.isEmpty()) {
            val t = TextNode("cw_none"); t.font = "hoi_18mbs"; t.markup = "§YNo state is occupied.§!\nStates held by an enemy army, or conquered without a core, appear here."
            t.wrap = true; t.fixedSize = true; t.maxW = 460f; t.maxH = 80f; t.wDim = Dim(460f, false); t.hDim = Dim(80f, false); t.x = 24f; t.y = 12f
            l.add(t)
        }
    }

    private fun countryEntry(occupier: String, occupied: String, states: List<OccState>, mineToManage: Boolean): GuiNode {
        val s = sim()!!
        val e = env.lib.build("occupied_territory_country_entry") ?: return ContainerNode("container", "cw_empty")
        e.hideAll("top_bg_locked", "expand", "return_territory_button", "release_button", "garrison_template_button", "garrison_template_icon", "change_template_icon", "return_territory_button_pos_for_non_resistance")
        val shown = if (mineToManage) occupied else occupier
        e.button("flag")?.apply { flagTag = shown; onClick = { env.openCountry(shown) } }
        e.setText("country_name", "§H" + data.countryName(shown) + (if (mineToManage) "" else " §R(holds your land)§!") + "§!")
        e.setText("occupied_state_count", "${states.size}")
        val mp = states.sumOf { (data.states[it.state]?.manpower ?: 0) * it.manpowerShare }
        e.setText("manpower", "+" + compact(mp))
        val fac = states.sumOf { st -> s.effLevel(st.state, "industrial_complex") + s.effLevel(st.state, "arms_factory") }
        val yieldFac = states.sumOf { st -> (s.effLevel(st.state, "industrial_complex") + s.effLevel(st.state, "arms_factory")) * (if (st.owned) 1.0 else EcoRules.OCCUPIED_BASE_YIELD) * (1.0 + st.mod("local_factories")) }
        e.setText("industrial_capacity", "${fmt(yieldFac)}/${fmt(fac)}")
        val avgRes = states.sumOf { (if (it.owned) 1.0 else EcoRules.OCCUPIED_BASE_YIELD) * (1.0 + it.mod("local_resources")) } / states.size
        e.setText("resources", "${fmt(avgRes * 100)}%")
        e.tooltipProvider = null
        // garrison bar and text
        val gar = states.sumOf { it.garrison }; val req = states.sumOf { it.required }
        e.setText("template_need_text", compact(gar) + "/" + compact(req))
        e.icon("bar_str")?.progress = if (req <= 0.0) 1f else (gar / req).toFloat().coerceIn(0f, 1f)
        // law
        val lawId = s.occupation.lawOf(occupier, occupied)
        val law = s.occupation.lawById[lawId]
        e.setText("selected_law", lc(lawId, lawId.replace('_', ' ')))
        e.icon("select_law_icon")?.frame = ((law?.icon ?: 1) - 1).coerceAtLeast(0)
        e.button("select_law_button")?.apply {
            if (mineToManage) onClick = { openLawPicker(occupied) } else { onClick = { env.toast("${data.countryName(occupier)} sets the law of its occupation") } }
            tooltipProvider = { "§Y${lc(lawId, lawId)}§!\n" + lawLines(law?.state ?: emptyMap()) }
        }
        // status bars for the whole country
        val avgR = states.sumOf { it.resistance } / states.size
        val avgC = states.sumOf { it.compliance } / states.size
        statusBars(e, "medium_resistance_status_container", avgR, true, states.firstOrNull(), s.occupation.activeMods(states.maxByOrNull { it.resistance }!!).filter { it.resistance })
        statusBars(e, "tiny_compliance_status_container", avgC, false, states.firstOrNull(), s.occupation.activeMods(states.maxByOrNull { it.compliance }!!).filter { !it.resistance })
        // the states
        val grid = e.find("state_grid") as? GridNode
        grid?.let { g ->
            g.clearItems(); g.slotW = 502f; g.slotH = 60f; g.maxPerRow = 1
            var h = 0f
            for (st in states.sortedByDescending { it.resistance }) {
                val se = stateEntry(st, mineToManage)
                g.add(se)
                h += g.slotH
            }
            g.hDim = Dim(h, false)
            e.hDim = Dim(124f + h, false)
        }
        return e
    }

    private fun stateEntry(o: OccState, mine: Boolean): GuiNode {
        val s = sim()!!
        val e = env.lib.build("occupied_territory_state_entry") ?: return ContainerNode("container", "cw_empty")
        e.hideAll("select_law_button", "select_law_icon", "garrison_template_button", "garrison_template_icon", "change_template_icon")
        e.setText("state_name", lc(data.states[o.state]?.name ?: "STATE_${o.state}", "State ${o.state}") + (if (o.owned) " §Y(annexed)§!" else ""))
        e.setText("template_need_text", compact(o.garrison) + "/" + compact(o.required))
        e.icon("bar_str")?.progress = if (o.required <= 0.0) 1f else (o.garrison / o.required).toFloat().coerceIn(0f, 1f)
        statusBars(e, "medium_resistance_status_container", o.resistance, true, o, s.occupation.activeMods(o).filter { it.resistance })
        statusBars(e, "tiny_compliance_status_container", o.compliance, false, o, s.occupation.activeMods(o).filter { !it.resistance })
        e.tooltipProvider = {
            "§Y${lc(data.states[o.state]?.name ?: "", "State ${o.state}")}§!\n" +
                "Resistance ${String.format(Locale.US, "%.1f", o.resistance)}% (target ${String.format(Locale.US, "%.1f", o.target)}%, without garrison ${String.format(Locale.US, "%.1f", o.targetFree)}%)\n" +
                "Compliance ${String.format(Locale.US, "%.1f", o.compliance)}% (${if (o.complianceGain >= 0) "+" else ""}${String.format(Locale.US, "%.3f", o.complianceGain)} a day)\n" +
                "Garrison ${fmt(o.garrison)} of ${fmt(o.required)} men, efficiency ${(o.efficiency * 100).toInt()}%\n" +
                (if (o.suppressed) "§GResistance suppressed§!\n" else "") +
                "Resistance attacks ${o.attacks}, got through ${o.penetrated}\n" +
                (s.damage.inState(o.state).takeIf { it.isNotEmpty() }?.let { d -> "§RDamaged: " + d.entries.joinToString(", ") { "${lc(it.key)} ${String.format(Locale.US, "%.1f", it.value)}" } + "§!" } ?: "")
        }
        return e
    }

    /** A status bar of the game's own windows at the position node of [entry]. */
    private fun statusBars(entry: GuiNode, window: String, value: Double, resistance: Boolean, @Suppress("UNUSED_PARAMETER") o: OccState?, mods: List<io.cwmobile.economy.ThresholdMod>) {
        val c = env.lib.build(window) ?: return
        val pos = entry.find(if (resistance) "resistance_status_pos" else "compliance_status_pos")
        if (pos != null) { c.x = pos.x; c.y = pos.y }
        c.icon("progress")?.progress = (value / 100.0).toFloat().coerceIn(0f, 1f)
        c.setText("progress_text", (if (resistance) "§R" else "§G") + String.format(Locale.US, "%.0f%%", value) + "§!")
        c.hideAll("resistance_target")
        (c.find("modifier_container") as? GridNode)?.let { g ->
            g.clearItems(); g.slotW = 26f; g.slotH = 20f; g.maxPerRow = 8
            for (m in mods) {
                val me = env.lib.build("occupation_modifier_entry") ?: continue
                me.icon("icon")?.let { ic ->
                    ic.sprite = if (m.resistance) "GFX_occupation_resistance_modifier_small_strip" else "GFX_occupation_compliance_modifier_small_strip"
                    ic.frame = (m.iconFrame - 1).coerceAtLeast(0)
                }
                me.tooltipProvider = { "§Y${lc(m.id, m.id)}§! (from ${m.threshold.toInt()}%)\n" + lawLines(m.mods) }
                g.add(me)
            }
        }
        entry.add(c)
    }

    private fun lawLines(m: Map<String, Double>): String {
        val sb = StringBuilder()
        for ((k, v) in m) {
            if (k == "custom_modifier_tooltip") continue
            val worseWhenUp = k == "resistance_target" || k == "required_garrison_factor" || k == "resistance_damage_to_garrison" || k.startsWith("attrition") || k == "enemy_operative_detection_chance"
            val col = colorFor(!worseWhenUp, v)
            sb.append("  ").append(modName(k)).append(": ").append(col).append(if (Math.abs(v) < 5) pct(v) else String.format(Locale.US, "%.1f", v)).append(if (col.isEmpty()) "" else "§!").append('\n')
        }
        return sb.toString().trimEnd()
    }

    private fun openLawPicker(occupied: String) {
        val s = sim() ?: return
        closePicker()
        val w = env.lib.build("select_occupation_setting_container") ?: return
        w.hideAll("clear_override", "header_bg")
        w.setText("title", "§H" + data.countryName(occupied) + "§!")
        w.dockRight(560f, 80f)
        w.button("close_button")?.onClick = { closePicker() }
        val me = session.playerTag
        val g = w.find("setting_list") as? GridNode
        g?.let {
            it.clearItems(); it.slotW = 552f; it.slotH = 48f; it.maxPerRow = 1; it.scrollable = true
            val cur = s.occupation.lawOf(me, occupied)
            for (law in s.occupation.lawsFor(me, occupied)) {
                val e = env.lib.build("select_law_entry_container") ?: continue
                val avail = s.occupation.lawAvailable(me, law, occupied)
                e.setText("selected_law", (if (law.id == cur) "§Y" else "") + lc(law.id, law.id.replace('_', ' ')) + (if (law.id == cur) "§!" else ""))
                e.icon("select_law_icon")?.frame = (law.icon - 1).coerceAtLeast(0)
                for ((k, nm) in listOf("resistance_target" to "modifier_resistance_target", "compliance_gain" to "modifier_compliance_gain", "required_garrison_factor" to "modifier_required_garrison_factor")) {
                    val v = law.state[k] ?: 0.0
                    val worseUp = k != "compliance_gain"
                    e.setText(nm, colorFor(!worseUp, v) + pct(v) + (if (v == 0.0) "" else "§!"))
                }
                if (!avail) e.walk { n -> n.alpha = 0.5f }
                e.button("select_law_button")?.apply {
                    onClick = {
                        if (!avail) env.toast("${lc(law.id)} is not available to you now")
                        else { s.occupation.setLaw(me, occupied, law.id); env.toast("${data.countryName(occupied)}: ${lc(law.id)}"); closePicker(); dirty = true }
                    }
                    tooltipProvider = { "§Y${lc(law.id, law.id)}§!\n" + lawLines(law.state) + (law.suppressed.takeIf { m -> m.isNotEmpty() }?.let { m -> "\n§YWhen resistance is suppressed:§!\n" + lawLines(m) } ?: "") }
                }
                it.add(e)
            }
        }
        addExtra(w)
        w.visible = true
        picker = w
    }
}
