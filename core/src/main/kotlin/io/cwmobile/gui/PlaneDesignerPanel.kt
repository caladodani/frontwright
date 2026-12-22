package io.cwmobile.gui

import io.cwmobile.air.PlaneDefs
import io.cwmobile.air.PlaneDesign
import io.cwmobile.air.PlaneDesigns
import io.cwmobile.air.PlaneStatSet
import io.cwmobile.navalair.AirRole
import io.cwmobile.navalair.ModuleDef
import io.cwmobile.navalair.ModuleSlot
import java.util.Locale

/**
 * interface/plane_designer_view.gui as a working aircraft designer (the game's own window, sprites and fonts; the 3D view, design teams and the
 * military industrial organisations are left out). A design is an airframe of the player's technology with a module in each slot; the module list
 * of a slot shows only what its categories allow and what the country has researched ([PlaneDefs.check], [PlaneDefs.moduleUnlocked]). The stats come
 * from [PlaneDefs.compute]: the hull and the modules, the per-mission stats of modules (a bomb bay adds `air_bombing` only for strategic bombing),
 * agility from engine thrust over weight. Auto fills the slots with the best researched modules for the role ([PlaneDesigns.autoDesign]), Save keeps
 * the design (production lines and wings use it from then on), Produce starts a production line for it, the list opens the designs of the country
 * (the premade ones from its history too) and the airframe button picks another airframe.
 */
class PlaneDesignerPanel(env: PanelEnv) : GuiPanel(env, "air", "interface/plane_designer_view.gui", "plane_designer_view") {
    override val hidden = listOf(
        "experience_bg", "experience", "refit_cost", "select_model", "toggle_model_selector_button", "icon_selection_container", "nubbin",
        "dynamic_version_checkbox_button", "tag_icon_bg", "niche_button", "design_company_icon", "upgrade_assigned_industrial_org", "design_team_button",
        "equipment_select_model", "equipment_select_sprite", "historical_select_design", "niche_icon_selector", "auto_upgrade_button", "auto_upgraded_checkbox_button",
        "equipments", "position_version", "plane_role", "toggle_comparison_button", "designer_intel_container", "referenced_info", "combat_adjuster_header_label",
        "adjuster_stats", "save_to_file_button", "historical_design_button", "blueprint_type_name", "module_selector_window",
    )

    private val tag get() = session.playerTag
    private val world get() = env.air()
    private val ds: PlaneDesigns? get() = world?.designs
    private val defs: PlaneDefs? get() = ds?.defs

    private var frame = ""
    private var fit = LinkedHashMap<String, String>()
    private var name = ""
    private var loaded: PlaneDesign? = null
    private var mission: String? = null
    private var changed = false
    private var designsSeen = -1
    private var selector: ContainerNode? = null
    private var listWin: ContainerNode? = null
    private var overlay: ContainerNode? = null
    private var info: GuiNode? = null
    private var debugDone = System.getProperty("cw.planedesigner") == null

    private fun researched(): Set<String> = env.economy()?.eco(tag)?.researched ?: emptySet()

    override fun build(r: GuiNode) {
        r.rootScale = 0.9f
        r.orient = Anchor.CENTER_UP; r.origo = Anchor.CENTER_UP; r.x = 0f; r.y = 78f
        env.lib.loadFile("interface/equipmentdesignerview.gui")
        r.setText("designer_title", "§HAircraft designer§!")
        r.button("reset_button")?.onClick = { reset() }
        r.button("duplicate_button")?.let { it.tooltip = "Start a new design"; it.onClick = { newDesign() } }
        r.button("auto_button")?.let { it.tooltip = "Fill the slots with the best researched modules for this role"; it.onClick = { auto() } }
        r.button("save_button")?.onClick = { save() }
        r.button("close_button")?.onClick = { env.close() }
        info = r.find("info")
        val o = ContainerNode("container", "cw_slots"); o.alwaysTransparent = true
        r.find("equipment_modules")?.add(o)
        overlay = o
        // the design name (the game's drop down becomes a button that renames) and the list of designs
        addButton(r, "cw_name", 20f, 60f, 280f, 30f, "GFX_button_123x34") { rename() }.also { it.font = "hoi_18mbs" }
        addButton(r, "cw_frame", 20f, 96f, 280f, 34f, "GFX_button_123x34") { openFrames() }.also { it.font = "hoi_16mbs" }
        addButton(r, "cw_list", 310f, 60f, 100f, 30f, "GFX_button_123x34") { openList() }.also { it.font = "hoi_16mbs"; it.textMarkup = "Designs" }
        addButton(r, "cw_produce", 540f, 502f, 123f, 34f, "GFX_button_123x34") { produce() }.also { it.font = "hoi_18mbs"; it.textMarkup = "Produce" }
        r.button("reset_button")?.let { it.textMarkup = "Reset"; it.font = "hoi_18mbs" }
        r.button("save_button")?.let { it.textMarkup = "Save"; it.font = "hoi_18mbs" }
        r.find("production_value")?.let { (it as? TextNode)?.align = 2 }
        selector = r.find("module_selector_window") as? ContainerNode
        selector?.visible = false
    }

    private fun addButton(parent: GuiNode, id: String, x: Float, y: Float, w: Float, h: Float, sprite: String, click: () -> Unit): ButtonNode {
        val b = ButtonNode(id)
        b.sprite = sprite; b.x = x; b.y = y; b.wDim = Dim(w, false); b.hDim = Dim(h, false); b.onClick = click
        parent.add(b)
        return b
    }

    override fun hide() { selector?.visible = false; listWin?.let { removeExtraList() }; super.hide() }

    // ------------------------------------------------------------------ state

    private fun defaultFrame(): String? {
        val d = defs ?: return null
        val ds = ds ?: return null
        val res = researched()
        return listOf("small_plane_airframe", "small_plane_cas_airframe", "medium_plane_airframe").firstNotNullOfOrNull { ds.newestAirframe(tag, it) }
            ?: d.airframes.values.filter { d.airframeUnlocked(it.id, res) }.maxByOrNull { it.year }?.id
    }

    private fun load(d: PlaneDesign) {
        loaded = d; frame = d.airframe; fit = LinkedHashMap(ds!!.fitWithDefaults(d.airframe, d.modules)); name = d.name; mission = null; changed = false
    }

    private fun reset() {
        val d = ds ?: return
        if (frame.isNotEmpty()) { fit = LinkedHashMap(d.fitWithDefaults(frame, emptyMap())); changed = true; refresh() }
    }

    private fun newDesign() {
        val d = ds ?: return
        val f = defaultFrame() ?: return
        loaded = null; frame = f; fit = LinkedHashMap(d.fitWithDefaults(f, emptyMap())); mission = null
        name = d.freeName(tag, roleName(d.statsOf(frame, fit).role)); changed = true
        refresh()
    }

    private fun auto() {
        val d = ds ?: return
        if (frame.isEmpty()) return
        val role = d.defs.compute(frame, fit).role.let { if (it == AirRole.OTHER) roleOfFrame(frame) else it }
        val want = roleOfFrame(frame)
        val f = d.autoDesign(tag, frame, want)
        if (f.isEmpty()) return env.toast("No researched modules fit this airframe")
        fit = LinkedHashMap(d.fitWithDefaults(frame, f)); changed = true; mission = null
        @Suppress("UNUSED_VARIABLE") val u = role
        refresh()
    }

    /** The role the family of an airframe is built for (its default type). */
    private fun roleOfFrame(id: String): AirRole {
        val af = defs?.airframe(id) ?: return AirRole.FIGHTER
        return defs!!.roleOf(id, setOfNotNull(af.defaultType))
    }

    private fun roleName(r: AirRole) = when (r) { AirRole.FIGHTER -> "Fighter"; AirRole.CAS -> "CAS"; AirRole.TACTICAL -> "Tactical bomber"; AirRole.NAVAL -> "Naval bomber"; AirRole.STRATEGIC -> "Strategic bomber"; AirRole.RECON -> "Scout"; AirRole.OTHER -> "Plane" }

    private fun PlaneDesigns.statsOf(f: String, m: Map<String, String>): PlaneStatSet = defs.compute(f, fitWithDefaults(f, m))

    private fun rename() {
        val listener = object : com.badlogic.gdx.Input.TextInputListener {
            override fun input(text: String?) {
                val t = text?.trim().orEmpty()
                com.badlogic.gdx.Gdx.app.postRunnable { if (t.isNotEmpty() && t != name) { name = t; changed = true; refresh() } }
            }
            override fun canceled() {}
        }
        try { com.badlogic.gdx.Gdx.input.getTextInput(listener, "Design name", name, "") } catch (_: Throwable) { env.toast("Text input is not available here") }
    }

    private fun save() {
        val d = ds ?: return env.toast("The air layer is still loading")
        if (frame.isEmpty()) return
        val made = d.create(tag, name, frame, fit.filterValues { it != "empty" })
        if (made.error != null) {
            // a design with the same name and the same modules is simply the one already kept
            val same = d.of(tag).firstOrNull { it.name == name && it.airframe == frame && d.fitWithDefaults(frame, it.modules) == d.fitWithDefaults(frame, fit) }
            if (same != null) { load(same); return env.toast("\"$name\" is already saved") }
            return env.toast(made.error)
        }
        load(made.design!!)
        env.economy()?.touch()
        env.toast("Saved \"${made.design.name}\": ${made.design.id.substringAfterLast(':')} can be produced now")
        refresh()
    }

    private fun produce() {
        val d = ds ?: return
        val eco = env.economy() ?: return env.toast("The economy is still loading")
        val cur = loaded
        if (cur == null || changed) {
            // save the draft first
            save()
        }
        val design = loaded ?: return
        if (!d.buildable(design)) return env.toast("${design.name} cannot be built yet (airframe not researched)")
        val line = eco.eco(tag)?.lines?.firstOrNull { it.equipment == design.id }
        if (line != null) { eco.changeFactories(tag, line.id, 1); return env.toast("${design.name}: factory added to the line") }
        if (eco.addLine(tag, design.id, 1) == null) env.toast("${design.name}: ${eco.lastError}") else env.toast("${design.name}: a production line was started")
    }

    // ------------------------------------------------------------------ pickers

    private fun removeExtraList() { listWin?.let { root?.children?.remove(it) }; listWin = null }

    /** A window of entries next to the designer; [pick] runs when one is tapped. */
    private fun openWindow(title: String, entries: List<Triple<String, String, () -> Unit>>) {
        removeExtraList()
        selector?.visible = false
        val r = root ?: return
        val w = ContainerNode("container", "cw_window")
        w.background = "GFX_tiled_window_1b_border"
        w.orient = Anchor.UPPER_LEFT; w.x = 560f; w.y = 130f
        w.wDim = Dim(300f, false); w.hDim = Dim(380f, false)
        val t = TextNode("cw_window_title"); t.font = "hoi_18mbs"; t.markup = "§H$title§!"; t.x = 14f; t.y = 10f; t.maxW = 220f; t.maxH = 24f; t.fixedSize = true
        w.add(t)
        val close = ButtonNode("cw_window_close"); close.sprite = "GFX_closebutton"; close.x = 262f; close.y = 8f; close.wDim = Dim(26f, false); close.hDim = Dim(26f, false)
        close.onClick = { removeExtraList() }
        w.add(close)
        val g = GridNode("cw_window_grid"); g.x = 12f; g.y = 42f; g.wDim = Dim(276f, false); g.hDim = Dim(328f, false)
        g.slotW = 276f; g.slotH = 52f; g.maxPerRow = 1; g.scrollable = true
        w.add(g)
        for ((name, sub, act) in entries) {
            val e = env.lib.build("designer_equipment_entry") ?: continue
            e.setText("name", name)
            e.hideAll("creator_flag", "missions", "equipment")
            (e.find("name") as? TextNode)?.let { it.x = 12f; it.y = 4f; it.maxW = 250f; it.maxH = 24f }
            val s = TextNode("sub"); s.font = "hoi_16mbs"; s.markup = sub; s.x = 12f; s.y = 28f; s.maxW = 250f; s.maxH = 20f; s.fixedSize = true; s.wrap = false; s.alwaysTransparent = true
            e.add(s)
            e.onClick = { act() }
            g.add(e)
        }
        if (entries.isEmpty()) { val s = TextNode("none"); s.font = "hoi_16mbs"; s.markup = "Nothing here yet"; s.x = 14f; s.y = 50f; s.maxW = 250f; w.add(s) }
        r.add(w)
        listWin = w
    }

    private fun openList() {
        val d = ds ?: return
        val entries = d.of(tag).sortedWith(compareBy({ it.obsolete }, { -(d.defs.airframe(it.airframe)?.year ?: 0) }, { it.name })).map { x ->
            val st = d.statsOf(x)
            val line = env.economy()?.eco(tag)?.stock?.get(x.id)?.toInt() ?: 0
            Triple((if (x.obsolete) "§G" else "") + x.name + (if (x.obsolete) "§!" else ""), "${roleName(st.role)}, ${lc(x.airframe, x.airframe).removeSuffix(" Airframe")}" + (if (line > 0) ", stock $line" else ""), { load(x); removeExtraList(); refresh() })
        }
        openWindow("Designs of ${session.playerTag}", entries)
    }

    private fun openFrames() {
        val d = defs ?: return
        val res = researched()
        val list = d.airframes.values.filter { d.airframeUnlocked(it.id, res) && it.id.startsWith("cv_").not() }.sortedWith(compareBy({ it.archetype }, { it.year }))
        val entries = list.map { f ->
            Triple(lc(f.id, f.id), "${lc(f.archetype, f.archetype)} ${f.year}", {
                if (f.id != frame) { frame = f.id; fit = LinkedHashMap(ds!!.fitWithDefaults(f.id, emptyMap())); mission = null; loaded = null; changed = true; name = ds!!.freeName(tag, roleName(roleOfFrame(f.id))) }
                removeExtraList(); refresh()
            })
        }
        openWindow("Airframes", entries)
    }

    private fun openModules(slot: ModuleSlot) {
        val d = defs ?: return
        val r = root ?: return
        val res = researched()
        removeExtraList()
        val entries = ArrayList<Triple<String, String, () -> Unit>>()
        if (!slot.required) entries.add(Triple("None", "empty slot", { fit[slot.name] = "empty"; changed = true; selector?.visible = false; refresh() }))
        for (m in d.modulesFor(slot).filter { d.moduleUnlocked(it.id, res) }) {
            val test = LinkedHashMap(fit); test[slot.name] = m.id
            val bad = ArrayList<String>(); d.validate(d.airframe(frame)!!, test, bad)
            val set = d.compute(frame, test)
            val tx = StringBuilder()
            m.add["build_cost_ic"]?.let { tx.append(String.format(Locale.US, "IC %.1f  ", it)) }
            for (k in listOf("air_attack", "air_defence", "air_agility", "thrust", "weight")) m.add[k]?.let { if (it != 0.0) tx.append(String.format(Locale.US, "%s %+.0f  ", shortStat(k), it)) }
            m.mult["maximum_speed"]?.let { tx.append(String.format(Locale.US, "speed %+.0f%%", it * 100)) }
            val cur = fit[slot.name] == m.id
            @Suppress("UNUSED_VARIABLE") val u = set
            entries.add(Triple((if (cur) "§Y" else if (bad.isNotEmpty()) "§R" else "") + lc(m.id, m.id) + (if (cur || bad.isNotEmpty()) "§!" else ""), tx.toString().trim().ifEmpty { bad.firstOrNull() ?: "" }, {
                if (bad.isNotEmpty()) env.toast(bad.first()) else { fit[slot.name] = m.id; changed = true; removeExtraList(); refresh() }
            }))
        }
        openWindow(lc("EQ_MOD_SLOT_${slot.name}_TITLE", slot.name.replace('_', ' ')), entries)
        @Suppress("UNUSED_VARIABLE") val rr = r
    }

    private fun shortStat(k: String) = when (k) { "air_attack" -> "atk"; "air_defence" -> "def"; "air_agility" -> "agi"; "thrust" -> "thr"; "weight" -> "wt"; else -> k }

    // ------------------------------------------------------------------ refresh

    override fun refresh() {
        val r = root ?: return
        val d = ds
        if (d == null) { r.setText("designer_title", "§HAircraft designer§!"); r.setText("production_value", "The air layer is still loading"); return }
        designsSeen = d.version
        if (frame.isEmpty()) {
            val first = d.buildableOf(tag).firstOrNull { d.statsOf(it).role == AirRole.FIGHTER } ?: d.buildableOf(tag).firstOrNull()
            if (first != null) load(first) else newDesign()
        }
        if (frame.isEmpty()) { r.setText("production_value", "No airframe researched"); return }
        val af = d.defs.airframe(frame) ?: return
        val set = d.defs.compute(frame, d.fitWithDefaults(frame, fit))
        r.button("cw_name")?.textMarkup = (name.ifEmpty { "Design" }) + (if (changed) " *" else "")
        r.button("cw_frame")?.textMarkup = "${lc(frame, frame)}  (${af.year})"
        // slots on the blueprint
        val o = overlay
        o?.children?.clear()
        var fixedN = 0; var customN = 0
        for (slot in af.slots) {
            val e = env.lib.build("equipment_designer_module_slot_entry") ?: continue
            // the columns and the two rows are the game's own (`@fixed_btn_mod_col_n` / `@fixed_btn_mod_row_n` of plane_designer_view.gui): weapons and engine on top, special modules below
            val col = if (slot.name.startsWith("special")) customN++ else fixedN++
            e.x = 1f + col * 73f; e.y = if (slot.name.startsWith("special")) 300f else 1f
            val mid = fit[slot.name] ?: "empty"
            val btn = e.button("btn_module_slot")
            val spriteName = "GFX_EMI_$mid"
            if (mid != "empty" && env.view.ctx.assets.ready && env.view.ctx.assets.db.sprite(spriteName) != null) btn?.sprite = spriteName
            e.hideAll("icn_requirements")
            val invalid = slot.required && mid == "empty"
            if (!invalid) e.hideAll("icn_warning")
            val click = { openModules(slot) }
            btn?.onClick = click; e.onClick = click
            btn?.tooltipProvider = { "§Y${lc("EQ_MOD_SLOT_${slot.name}_TITLE", slot.name.replace('_', ' '))}§!\n" + (if (mid == "empty") "Empty" else lc(mid, mid)) + (if (slot.required) "\nRequired" else "") }
            val cap = TextNode("cap"); cap.font = "hoi_16mbs"; cap.markup = if (mid == "empty") "§G" + lc("EQ_MOD_SLOT_${slot.name}_TITLE", "-") + "§!" else lc(mid, mid)
            cap.x = 0f; cap.y = if (slot.name.startsWith("special")) -34f else 48f; cap.maxW = 72f; cap.maxH = 30f; cap.fixedSize = true; cap.align = 1; cap.alwaysTransparent = true
            e.add(cap)
            o?.add(e)
        }
        // stats
        val st = mission?.takeIf { set.can(it) }?.let { set.forMission(it) } ?: set.primary
        val shown = mission?.takeIf { set.can(it) } ?: set.primaryMission
        fillGrid(r, "base_stats", listOf(
            "Cost" to String.format(Locale.US, "%.1f IC", set.cost),
            "Weight" to fmt(st["weight"]), "Thrust" to fmt(st["thrust"]), "Reliability" to String.format(Locale.US, "%.0f%%", (st["reliability"] ?: 0.8) * 100),
            "Fuel use" to String.format(Locale.US, "%.2f", st["fuel_consumption"] ?: 0.0), "Manpower" to fmt(st["manpower"]),
        ))
        val combat = ArrayList<Pair<String, String>>()
        combat.add("Mission" to missionName(shown))
        for ((k, label) in listOf("air_attack" to "Air attack", "air_defence" to "Air defence", "air_agility" to "Agility", "maximum_speed" to "Speed", "air_range" to "Range")) combat.add(label to fmt(st[k]))
        for ((k, label) in listOf("air_ground_attack" to "Ground attack", "air_bombing" to "Bombing", "naval_strike_attack" to "Naval strike", "naval_strike_targetting" to "Strike targeting", "surface_detection" to "Surface detection"))
            if ((st[k] ?: 0.0) > 0.0 && (k != "naval_strike_attack" && k != "naval_strike_targetting" || shown == "naval_bomber" || shown == "port_strike")) combat.add(label to fmt(st[k]))
        fillGrid(r, "combat_stats", combat)
        val misc = ArrayList<Pair<String, String>>()
        misc.add("Role" to roleName(set.role))
        misc.add("Resources" to (set.resources.entries.joinToString(", ") { lc(it.key, it.key).take(3) + " " + it.value }.ifEmpty { "-" }))
        val errs = ArrayList<String>(); d.defs.validate(af, d.fitWithDefaults(frame, fit), errs)
        for (m in fit.values) if (m != "empty" && !d.defs.moduleUnlocked(m, researched())) errs.add("$m not researched")
        misc.add("Check" to (if (errs.isEmpty() && set.errors.isEmpty()) "§Gready§!" else "§R" + (errs + set.errors).distinct().first() + "§!"))
        fillGrid(r, "misc_stats", misc)
        r.setText("production_value", String.format(Locale.US, "%.1f IC", set.cost))
        r.setText("production_resources", set.resources.entries.joinToString("  ") { "${it.key.take(3)} ${it.value}" })
        showMissionChips(r, set, shown)
        (r.find("production_resources") as? TextNode)?.visible = true
        r.find("resources_bg")?.visible = true
        runDebug()
    }

    private fun fmt(v: Double?): String = if (v == null) "-" else String.format(Locale.US, if (Math.abs(v - Math.round(v)) < 0.05) "%.0f" else "%.1f", v)

    private fun missionName(token: String): String = when (token) {
        "air_superiority" -> "Air superiority"; "interception" -> "Interception"; "cas" -> "Close air support"; "attack_logistics" -> "Logistics strike"
        "strategic_bomber" -> "Strategic bombing"; "naval_bomber" -> "Naval strike"; "port_strike" -> "Port strike"; "recon" -> "Recon"; "paradrop" -> "Paradrop"
        "naval_patrol" -> "Naval patrol"; "training" -> "Training"; "naval_mines_planting" -> "Mine laying"; "naval_kamikaze" -> "Kamikaze"; else -> token.replace('_', ' ')
    }

    private fun fillGrid(r: GuiNode, container: String, rows: List<Pair<String, String>>) {
        val g = r.find(container)?.find("stats_grid") as? GridNode ?: return
        g.clearItems(); g.slotW = 160f; g.slotH = 21f; g.maxPerRow = 1
        for ((k, v) in rows) {
            val t = TextNode("row"); t.font = "hoi_16mbs"; t.markup = "§T$k:§! $v"; t.maxW = 158f; t.maxH = 20f; t.fixedSize = false; t.wrap = false; t.alwaysTransparent = true
            g.add(t)
        }
    }

    private fun showMissionChips(r: GuiNode, set: PlaneStatSet, shown: String) {
        val host = info ?: return
        host.findAll("cw_chip").forEach { host.children.remove(it) }
        host.find("cw_chip_label")?.let { host.children.remove(it) }
        val label = TextNode("cw_chip_label"); label.font = "hoi_18mbs"; label.markup = "Stats shown for the mission:"; label.x = 15f; label.y = 236f; label.maxW = 400f; label.maxH = 22f; label.fixedSize = true
        host.add(label)
        var x = 15f; var y = 262f
        for (m in PlaneDefs.MISSIONS) {
            if (!set.can(m) || m == "training") continue
            val b = ButtonNode("cw_chip")
            b.sprite = "GFX_button_123x34"; b.x = x; b.y = y; b.wDim = Dim(124f, false); b.hDim = Dim(30f, false)
            b.font = "hoi_16mbs"; b.textMarkup = (if (m == shown) "§Y" else "") + missionName(m) + (if (m == shown) "§!" else "")
            b.onClick = { mission = m; refresh() }
            host.add(b)
            x += 130f
            if (x > 400f) { x = 15f; y += 34f }
        }
    }

    private fun runDebug() {
        if (debugDone) return
        debugDone = true
        for (cmd in System.getProperty("cw.planedesigner").split(';')) {
            val p = cmd.trim().split(':')
            when (p[0]) {
                "frame" -> { frame = p[1]; fit = LinkedHashMap(ds!!.fitWithDefaults(frame, emptyMap())); loaded = null; changed = true; name = ds!!.freeName(tag, "Test") }
                "module" -> { fit[p[1]] = p[2]; changed = true }
                "auto" -> auto()
                "save" -> save()
                "produce" -> produce()
                "mission" -> mission = p[1]
                "slot" -> defs?.airframe(frame)?.slots?.firstOrNull { it.name == p[1] }?.let { openModules(it) }
                "list" -> openList()
                "frames" -> openFrames()
                "name" -> { name = p.getOrNull(1) ?: name; changed = true }
            }
        }
        refresh()
    }

    override fun tick(delta: Float) {
        val d = ds ?: return
        // the air layer is built a few seconds after the game starts: fill the window once it exists, and again after a load or a design made elsewhere
        if (frame.isEmpty() || d.version != designsSeen) refresh()
    }
}
