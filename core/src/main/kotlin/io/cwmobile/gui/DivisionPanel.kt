package io.cwmobile.gui

import io.cwmobile.military.DesignDraft
import io.cwmobile.military.DivisionDesigner
import io.cwmobile.military.DivisionTemplate
import io.cwmobile.military.SlotKind
import io.cwmobile.military.TemplateStats
import java.util.Locale

/**
 * interface/divisiondesignerview.gui as a working division designer: the templates of the player's country (from the order of battle, with the
 * ones the player made), the regiment grid, regimental support and divisional support, a battalion picker (the game's own `designerregimentswindow`),
 * and the stats and cost of the template computed from the country's equipment and technologies ([io.cwmobile.military.LandSystems.templateStats]).
 * Rules and costs come from [DivisionDesigner] (NMilitary limits, army experience). Save, duplicate, reset, delete and "save and deploy" work;
 * the 3D model, emblems, HQ templates and division names are not available.
 */
class DivisionPanel(env: PanelEnv) : GuiPanel(env, "army", "interface/divisiondesignerview.gui", "countrydivisiondesignerview") {
    override val hidden = listOf(
        "niche_icon_selector", "div_templ_custom_icon_view", "div_template_select_model", "division_equipment_view",
        "hq_view", "hq_overlay_images", "hq_header", "hq_modifiers_list", "adjuster_stats", "subunits_hq",
        "colonial_force_flag", "colonial_force_flag_frame", "division_composition_label", "deploy_cost_container", "deploy_time_container",
        "equipment_categories", "best_match_window", "template_emblem_slot", "division_equipment_btn", "equipment_warning", "niche_icon_bg", "niche_button",
        "niche_icon_disabled", "division_priority_icon", "division_priority_bg", "priority_button_1", "priority_button_2", "priority_button_3", "can_paradrop_icon",
        "special_forces_icon", "composition_icon", "division_icon_bg", "div_templ_symbol_button", "division_names", "hq_title", "hardness_stat", "org_stat",
        "strength_stat", "speed_stat", "production_resources", "toggle_model_selector_button", "select_model", "division_template_icon", "hq_badge",
    )

    private var overlay: ContainerNode? = null
    private var picker: GuiNode? = null
    private var draft: DesignDraft? = null
    private var baseName: String? = null
    private var baselineName: String? = null
    private var index = 0
    private var seenVersion = -1
    private var dirty = false
    private var changed = false
    private var designer: DivisionDesigner? = null
    private var shownTag = ""

    private val tag get() = session.playerTag
    private val land get() = env.land()
    private fun ds(): DivisionDesigner? {
        val l = land ?: return null
        designer?.let { return it }
        val d = DivisionDesigner(l)
        d.trainingUses = { t, n -> env.economy()?.eco(t)?.training?.any { it.template == n } == true }
        designer = d
        return d
    }

    private fun templates(): List<DivisionTemplate> = land?.world?.oob(tag)?.templates ?: emptyList()

    override fun build(r: GuiNode) {
        // the window is 1200 x 720 gui units and was made for a screen without the top bar: draw it at 86 percent just below the bar so the title and the template list stay reachable
        r.rootScale = 0.86f
        r.orient = Anchor.CENTER_UP; r.origo = Anchor.CENTER_UP; r.x = 0f; r.y = 92f
        r.button("duplicate_button")?.onClick = { duplicate() }
        r.button("reset_button")?.onClick = { loadDraft(); showDraft(); env.toast("Template reset") }
        r.button("save_button")?.onClick = { save(false) }
        r.button("save_and_deploy_button")?.onClick = { save(true) }
        val subunits = r.find("subunits")
        if (subunits != null) {
            val o = ContainerNode("container", "template_overlay")
            o.alwaysTransparent = true
            subunits.add(o)
            overlay = o
            subunits.find("regiments_grid")?.visible = false
            subunits.find("support_grid")?.visible = false
            subunits.find("regiment_support_grid")?.visible = false
        }
        r.find("support_header_label")?.visible = true
        r.find("regimental_support_header_label")?.visible = true
        (r.find("subunits")?.find("regiments_grid_lead"))?.visible = false
        val expand = r.find("non_hq_view")?.find("expand_button") as? ButtonNode
        val win = r.find("non_hq_view")?.find("expanded_window")
        win?.visible = false
        win?.clipping = true
        win?.y = 27f
        expand?.onClick = { win?.visible = win?.visible != true }
        // tapping the template's name renames it (the game's name box is an edit box; on a phone the system text dialog is used)
        r.find("non_hq_view")?.find("divisions")?.let { dd ->
            val b = ButtonNode("cw_rename")
            b.x = 25f; b.y = 3f; b.wDim = Dim(160f, false); b.hDim = Dim(24f, false)
            b.tooltip = "Tap to rename the template"
            b.onClick = { rename() }
            dd.add(b)
        }
        // the picker window is the game's `designerregimentswindow`; it opens over the template area
        picker = r.find("designerregimentswindow")?.also { it.visible = false; it.button("cancel_button")?.onClick = { closePicker() } }
        // experience, cost and the stat columns
        r.find("experience")?.visible = true
        r.find("combat_stats_label")?.visible = true
        r.find("equipment_stats_label")?.visible = true
    }

    override fun hide() { closePicker(); super.hide() }

    private fun closePicker() { picker?.visible = false; root?.find("non_hq_view")?.find("divisions")?.visible = true }

    // ------------------------------------------------------------------ data

    override fun refresh() {
        val r = root ?: return
        dirty = false
        val l = land
        val tpls = templates()
        if (l == null || tpls.isEmpty()) { r.setText("division_title", "§HDivision Designer§!"); r.setText("production_value", ""); return }
        seenVersion = l.version
        shownTag = tag
        if (index >= tpls.size) index = 0
        if (draft == null) loadDraft()
        // dropdown of templates
        val list = r.find("non_hq_view")?.find("divisions_grid") as? GridNode
        list?.let { g ->
            g.clearItems(); g.slotW = 198f; g.slotH = 50f; g.maxPerRow = 1; g.scrollable = true
            val counts = l.world.divisionsOf(tag).groupingBy { it.template.name }.eachCount()
            val ne = env.lib.build("designer_division_entry")
            ne?.let { e ->
                e.setText("name", "New template")
                e.button("Button")?.onClick = { newTemplate() }
                g.add(e)
            }
            for ((i, t) in tpls.withIndex()) {
                val e = env.lib.build("designer_division_entry") ?: continue
                e.setText("name", t.name + (counts[t.name]?.let { "  (x$it)" } ?: ""))
                e.button("Button")?.onClick = { index = i; r.find("non_hq_view")?.find("expanded_window")?.visible = false; loadDraft(); showDraft() }
                // delete button on templates nobody uses
                val del = ButtonNode("delete_template")
                del.sprite = "GFX_remove_icon"; del.x = 150f; del.y = 28f
                del.wDim = Dim(18f, false); del.hDim = Dim(18f, false)
                del.tooltip = "Delete this template"
                del.onClick = { deleteTemplate(t) }
                e.add(del)
                g.add(e)
            }
        }
        showDraft()
        runDebugScript()
    }

    private var debugDone = System.getProperty("cw.designer") == null

    /** Debug extra `-Pcw.designer="template:NAME;place:REGIMENT:3:0:motorized;pick:REGIMENT:3:0;save;duplicate;new"` (desktop QA): the same actions the taps do, run once when the panel first shows. */
    private fun runDebugScript() {
        if (debugDone) return
        debugDone = true
        for (cmd in System.getProperty("cw.designer").split(';')) {
            val p = cmd.trim().split(':')
            when (p[0]) {
                "template" -> { index = templates().indexOfFirst { it.name == p.getOrNull(1) }.coerceAtLeast(0); loadDraft(); showDraft() }
                "place" -> { val d = draft ?: continue; val k = SlotKind.valueOf(p[1]); val err = ds()?.place(tag, d, k, p[2].toInt(), p[3].toInt(), p[4]); if (err != null) env.toast("place failed: $err") else { changed = true; showDraft() } }
                "clear" -> { val d = draft ?: continue; ds()?.clear(d, SlotKind.valueOf(p[1]), p[2].toInt(), p[3].toInt()); changed = true; showDraft() }
                "pick" -> openPicker(SlotKind.valueOf(p[1]), p[2].toInt(), p[3].toInt())
                "save" -> save(false)
                "deploy" -> save(true)
                "duplicate" -> duplicate()
                "new" -> newTemplate()
                "xp" -> land?.addXp(tag, p[1].toDouble())
                "list" -> root?.find("non_hq_view")?.find("expanded_window")?.visible = true
                "rename" -> { draft?.name = p.getOrNull(1) ?: "Renamed"; changed = true; showDraft() }
            }
        }
    }

    private fun loadDraft() {
        val t = templates().getOrNull(index)
        val d = ds()
        if (t == null || d == null) { draft = null; return }
        draft = d.draftOf(t)
        baseName = t.name
        baselineName = t.name
        changed = false
    }

    private fun rename() {
        val d = draft ?: return
        val listener = object : com.badlogic.gdx.Input.TextInputListener {
            override fun input(text: String?) {
                val t = text?.trim().orEmpty()
                com.badlogic.gdx.Gdx.app.postRunnable {
                    val cur = draft ?: return@postRunnable
                    if (t.isEmpty() || t == cur.name) return@postRunnable
                    if (templates().any { it.name == t && it.name != baseName }) { env.toast("A template called \"$t\" exists"); return@postRunnable }
                    cur.name = t; changed = true; showDraft()
                }
            }
            override fun canceled() {}
        }
        try { com.badlogic.gdx.Gdx.input.getTextInput(listener, "Template name", d.name, "") } catch (_: Throwable) { env.toast("Text input is not available here") }
    }

    private fun newTemplate() {
        val d = ds() ?: return
        closeList()
        draft = DesignDraft(d.uniqueName(tag, "New template"))
        baseName = null; baselineName = null; changed = true
        showDraft()
    }

    private fun duplicate() {
        val d = ds() ?: return
        val cur = draft ?: return
        val c = cur.copy()
        c.name = d.uniqueName(tag, cur.name)
        draft = c
        baselineName = baseName ?: baselineName
        baseName = null
        changed = true
        showDraft()
        env.toast("Duplicated as \"${c.name}\". Save to keep it.")
    }

    private fun deleteTemplate(t: DivisionTemplate) {
        val err = ds()?.delete(tag, t.name)
        if (err != null) { env.toast("${t.name}: $err"); return }
        env.toast("Deleted ${t.name}")
        index = 0; draft = null; loadDraft(); dirty = true
        closeList()
    }

    private fun closeList() { root?.find("non_hq_view")?.find("expanded_window")?.visible = false }

    private fun save(deploy: Boolean) {
        val d = ds() ?: return env.toast("The army is still loading")
        val cur = draft ?: return
        val res = d.save(tag, cur, baseName, baselineName)
        if (res.error != null) { env.toast(res.error); return }
        val name = res.template!!.name
        index = templates().indexOfFirst { it.name == name }.coerceAtLeast(0)
        baseName = name; baselineName = name; changed = false
        env.toast(if (res.cost > 0) "Saved \"$name\" for ${res.cost.toInt()} army experience" else "Saved \"$name\"")
        if (deploy) {
            val sim = env.economy()
            val cap = env.model.capitalProvince(tag)
            if (sim != null && cap != null) {
                val job = sim.recruit(tag, name, cap)
                env.toast(if (job == null) "$name: ${sim.lastError}" else "$name in training, deploys at the capital")
            }
        }
        dirty = true
    }

    // ------------------------------------------------------------------ the grids

    private fun slotXY(kind: SlotKind, x: Int, y: Int): Pair<Float, Float> {
        val r = root
        val sub = r?.find("subunits")
        val rg = sub?.find("regiments_grid"); val sg = sub?.find("support_grid"); val rs = sub?.find("regiment_support_grid")
        return when (kind) {
            SlotKind.REGIMENT -> ((rg?.x ?: 50f) + x * COL_W) to ((rg?.y ?: 109f) + y * ROW_H)
            SlotKind.SUPPORT -> ((sg?.x ?: 552f)) to ((sg?.y ?: 130f) + y * SUP_H)
            SlotKind.REGIMENTAL_SUPPORT -> ((rs?.x ?: 54f) + x * COL_W) to ((rs?.y ?: 342f))
            SlotKind.NONE -> 0f to 0f
        }
    }

    private fun iconFor(type: String): String? {
        val def = try { data.subUnits[type] } catch (_: Throwable) { null }
        val db = env.view.ctx.assets.db
        if (!env.view.ctx.assets.ready) return null
        return listOf("GFX_unit_${def?.sprite ?: type}_icon_medium", "GFX_unit_${type}_icon_medium", "GFX_group_${def?.group}_icon").firstOrNull { db.sprite(it) != null }
    }

    private fun slotEntry(kind: SlotKind, x: Int, y: Int, unit: String?): GuiNode? {
        val d = draft ?: return null
        val win = if (kind == SlotKind.REGIMENT) "designer_division_regiment_slot_entry" else "designer_division_support_slot_entry"
        val e = env.lib.build(win) ?: return null
        val (px, py) = slotXY(kind, x, y)
        e.x = px; e.y = py
        e.hideAll("glowup", "unit_icon_hq_remove")
        // the game's support slot window puts the name at y = 27, on top of the slot's own icon: the icon covers the first letters. The name sits in the clear strip above the slot
        // (the slot box starts at y = 21 of its 53 pixel window) so a three letter abbreviation is read in full.
        if (kind != SlotKind.REGIMENT) (e.find("name") as? TextNode)?.let { it.y = 3f; it.x = 0f }
        val def = unit?.let { land?.world?.battalions?.get(it) }
        if (unit == null) {
            e.setText("name", "§G+§!")
            e.findAll("unit_icon").forEach { it.visible = false }
        } else {
            e.setText("name", def?.abbreviation ?: lc(unit))
            e.findAll("unit_icon").forEach { ic ->
                (ic as? IconNode)?.let { n -> iconFor(unit)?.let { s -> n.sprite = s }; n.alwaysTransparent = true; (n as? ButtonNode)?.frameOverride = 0 }
            }
            e.tooltipProvider = { unitTip(unit) }
        }
        val click = { openPicker(kind, x, y) }
        e.button("invisible_icon")?.onClick = click
        e.button("unit_icon")?.let { it.onClick = click; it.alwaysTransparent = false }
        e.onClick = click
        return e
    }

    private fun unitTip(type: String): String {
        val l = land ?: return lc(type)
        val b = l.world.battalions[type] ?: return lc(type)
        val soft = l.templateStats(tag, DivisionTemplate("x", listOf(io.cwmobile.military.TemplateSlot(type, 0, 0)), emptyList(), null, false, null, null))
        val ic = b.need.entries.sumOf { (a, n) -> n * (l.variantNow(tag, a)?.get("build_cost_ic") ?: 0.0) }
        return "§Y${lc(type)}§!\n" + String.format(Locale.US, "Width %d  Manpower %.0f\nHP %.1f  Organisation %.0f\nSoft %.0f  Hard %.0f  Defence %.0f  Breakthrough %.0f\nEquipment cost %.0f IC\nTraining %.0f days", b.combatWidth.toInt(), b.manpower, b.maxStrength, b.maxOrganisation, soft.softAttack, soft.hardAttack, soft.defense, soft.breakthrough, ic, b.trainingTime)
    }

    private fun showDraft() {
        val r = root ?: return
        val o = overlay ?: return
        o.children.clear()
        val d = draft
        val l = land
        val title = d?.name ?: "No template"
        r.setText("division_title", "§HDivision Designer§!")
        r.find("non_hq_view")?.find("divisions")?.find("name")?.let { (it as? TextNode)?.let { tn -> tn.setText(title + if (changed) " *" else ""); tn.colorOverride = 0xFFFFFFFF.toInt() } }
        if (d == null || l == null) return
        val ldf = l.ld
        // regiment grid: the filled slots plus the next free slot of every column and the next column
        val cols = Math.min(d.columns + 1, ldf.maxBrigadeWidth)
        for (x in 0 until cols) {
            val n = d.columnSize(x)
            for (y in 0..Math.min(n, ldf.maxBrigadeHeight - 1)) slotEntry(SlotKind.REGIMENT, x, y, d.regiments[x to y])?.let { o.add(it) }
        }
        // regimental support: under every column with enough battalions
        val need = ldf.regSupportRequired.firstOrNull()?.toInt() ?: 3
        for (x in 0 until d.columns) if (d.columnSize(x) >= need || d.regimentalSupport.containsKey(x)) slotEntry(SlotKind.REGIMENTAL_SUPPORT, x, 0, d.regimentalSupport[x])?.let { o.add(it) }
        // divisional support: filled rows plus the next one
        for (y in 0..Math.min(d.support.size, ldf.maxSupportHeight - 1)) slotEntry(SlotKind.SUPPORT, 0, y, d.support[y])?.let { o.add(it) }
        showStats()
    }

    // ------------------------------------------------------------------ picker

    private fun openPicker(kind: SlotKind, x: Int, y: Int) {
        val d = draft ?: return
        val ds = ds() ?: return
        val l = land ?: return
        val win = picker ?: return
        val grid = win.find("designer_regiments_grid") as? GridNode ?: return
        grid.clearItems(); grid.slotW = 256f; grid.slotH = 69f; grid.maxPerRow = 2; grid.scrollable = true
        val current = when (kind) { SlotKind.REGIMENT -> d.regiments[x to y]; SlotKind.SUPPORT -> d.support[y]; SlotKind.REGIMENTAL_SUPPORT -> d.regimentalSupport[x]; else -> null }
        win.setText("regiment_desc_title", when (kind) { SlotKind.REGIMENT -> "Choose a battalion"; SlotKind.SUPPORT -> "Choose a support company"; else -> "Choose a regimental support company" })
        fun add(name: String, line: String, icon: String?, click: () -> Unit) {
            val e = env.lib.build("designer_subunit_entry") ?: return
            e.hideAll("special_forces_icon", "can_paradrop_icon")
            e.setText("name", name); e.setText("cost", line)
            (e.find("subunit_icon") as? IconNode)?.let { ic -> if (icon != null) ic.sprite = icon }
            e.onClick = click
            e.walk { n -> if (n.name == "Background") n.onClick = click }
            grid.add(e)
        }
        if (current != null) add("§RRemove§!", "empty the slot", "GFX_remove_icon") { ds.clear(d, kind, x, y); closePicker(); changed = true; showDraft() }
        for (b in ds.available(tag, kind)) {
            val why = ds.whyNot(tag, d, kind, x, y, b.id)
            val ic = b.need.entries.sumOf { (a, n) -> n * (l.variantNow(tag, a)?.get("build_cost_ic") ?: 0.0) }
            val e0 = env.lib.build("designer_subunit_entry") ?: continue
            e0.hideAll("special_forces_icon", "can_paradrop_icon")
            e0.setText("name", if (why == null) lc(b.id) else "§g${lc(b.id)}§!")
            e0.setText("cost", if (why == null) String.format(Locale.US, "%.0f IC  %.0f men", ic, b.manpower) else "§R$why§!")
            (e0.find("subunit_icon") as? IconNode)?.let { ic2 -> iconFor(b.id)?.let { s -> ic2.sprite = s } }
            e0.tooltipProvider = { unitTip(b.id) }
            val id = b.id
            val click = {
                val err = ds.place(tag, d, kind, x, y, id)
                if (err != null) env.toast("${lc(id)}: $err") else { closePicker(); changed = true; showDraft() }
            }
            e0.onClick = click
            e0.walk { n -> if (n.name == "Background") n.onClick = click }
            grid.add(e0)
        }
        win.visible = true
        root?.find("non_hq_view")?.find("divisions")?.visible = false  // its drop-down would sit on the picker's title
    }

    // ------------------------------------------------------------------ stats

    private fun fmt(v: Double, digits: Int = 1) = String.format(Locale.US, "%.${digits}f", v)

    private fun showStats() {
        val r = root ?: return
        val l = land ?: return
        val d = draft ?: return
        val ds = ds() ?: return
        val t = ds.templateOf(d, l.world.oob(tag)?.template(d.name))
        val s = l.templateStats(tag, t)
        fun row(g: GridNode, label: String, v: Double, digits: Int = 1) {
            val e = env.lib.build("designer_stat_entry") ?: return
            e.setText("label", label)
            e.setText("count", fmt(v, digits))
            g.add(e)
        }
        fun setup(parent: String, label: String, vararg rows: Triple<String, Double, Int>) {
            val box = r.find(parent) ?: return
            val g = box.find("stats_grid") as? GridNode ?: return
            g.clearItems(); g.slotW = 155f; g.slotH = 20f; g.maxPerRow = 1
            for ((n, v, dg) in rows) row(g, n, v, dg)
        }
        r.setText("combat_width_text", "${s.combatWidth}")
        setup("base_stats", "Base", Triple("Manpower", s.manpower.toDouble(), 0), Triple("Hit points", s.maxStrength, 1), Triple("Organisation", s.maxOrganisation, 1),
            Triple("Speed (km/h)", s.speedKmh, 1), Triple("Combat width", s.combatWidth.toDouble(), 0), Triple("Supply use", s.supplyUse, 2), Triple("Training (days)", s.trainingDays, 0),
            Triple("Battalions", s.battalions.toDouble(), 0), Triple("Support", s.supportCompanies.toDouble(), 0))
        setup("combat_stats", "Combat", Triple("Soft attack", s.softAttack, 1), Triple("Hard attack", s.hardAttack, 1), Triple("Defence", s.defense, 1), Triple("Breakthrough", s.breakthrough, 1),
            Triple("Armor", s.armor, 1), Triple("Piercing", s.piercing, 1), Triple("Hardness", s.hardness * 100, 0))
        // equipment column: what a full division needs, by archetype, with the variant a division built now would use
        run {
            val box = r.find("equipment_stats") ?: return@run
            val g = box.find("stats_grid") as? GridNode ?: return@run
            g.clearItems(); g.slotW = 155f; g.slotH = 20f; g.maxPerRow = 1
            for ((arch, n) in s.equipNeed.entries.sortedByDescending { it.value }.take(9)) {
                val e = env.lib.build("designer_stat_entry") ?: continue
                val variant = l.variantNow(tag, arch)?.id ?: arch
                e.setText("label", lc(arch, arch).removeSuffix(" Equipment").removeSuffix(" equipment").take(16))
                e.setText("count", n.toString())
                e.tooltipProvider = { "§Y${lc(arch, arch)}§!\n$n units for a full division\nNew divisions get: ${lc(variant, variant)}" }
                g.add(e)
            }
        }
        r.setText("production_value", "IC " + String.format(Locale.US, "%,.0f", s.icCost))
        val cost = ds.xpCost((baselineName)?.let { l.world.oob(tag)?.template(it) }, d)
        val xp = l.country(tag).xp
        (r.find("experience") as? TextNode)?.let { it.font = "hoi_18mbs"; it.maxW = 260f; it.wDim = Dim(260f, false) }
        r.setText("experience", (if (cost > xp + 1e-9) "§R" else "") + "Army XP " + String.format(Locale.US, "%.0f", xp) + (if (cost > 0 && changed) "  (cost ${cost.toInt()})" else "") + (if (cost > xp + 1e-9) "§!" else ""))
        val err = ds.validate(tag, d)
        r.button("save_button")?.enabled = err == null && (changed || baseName == null)
        r.button("save_and_deploy_button")?.enabled = err == null
    }

    override fun tick(delta: Float) {
        val l = land ?: return
        if (dirty || l.version != seenVersion || shownTag != tag) refresh()
    }

    companion object {
        const val COL_W = 102f
        const val ROW_H = 46f
        const val SUP_H = 54f
    }
}
