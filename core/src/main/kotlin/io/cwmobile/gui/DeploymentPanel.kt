package io.cwmobile.gui

import java.util.Locale

/**
 * interface/countrydeploymentview.gui bound to the economy simulation: the divisions in training (progress of the training and of the
 * equipment the stockpile could fill now, cancel button), and the division templates of the country in a second window with a button that
 * orders a division. Where it deploys is the province tapped on the map while this panel is open (the capital province at first).
 */
class DeploymentPanel(env: PanelEnv) : GuiPanel(env, "deployment", "interface/countrydeploymentview.gui", "countrydeploymentview") {
    private var dirty = false
    private var seenVersion = -1
    private var templates: GuiNode? = null
    /** Province a new division deploys in; 0 = the capital province. */
    var target = 0
        set(v) { field = v; dirty = true }

    override fun build(r: GuiNode) {
        // the game puts this window at y=78 (below the top bar) at the left; centring it hid the first rows of the training queue behind the bar
        r.orient = Anchor.UPPER_LEFT; r.origo = Anchor.UPPER_LEFT; r.x = 6f; r.y = 78f; r.hDim = Dim(-78f, false)
    }

    private fun provinceName(p: Int): String {
        val st = data.provinces.getOrNull(p)?.let { env.model.stateOf(p) } ?: 0
        val sn = data.states[st]?.name?.let { lc(it, "") } ?: ""
        return if (sn.isNotEmpty()) "$sn ($p)" else "province $p"
    }

    private fun targetProvince(): Int {
        if (target != 0) return target
        return env.model.capitalProvince(session.playerTag) ?: 0
    }

    private fun buildTemplates() {
        val r = root ?: return
        if (templates != null) return
        val w = env.lib.build("templatedeploymentwindow") ?: return
        w.hideAll("special_forces_icon", "special_forces_cap", "show_decommissioned_templates_window", "foreign_templates_drop_down", "div_templ_custom_icon_view")
        w.button("open_designer_button")?.onClick = { env.open("army") }
        w.orient = Anchor.UPPER_RIGHT; w.origo = Anchor.UPPER_RIGHT; w.x = -4f; w.y = 78f
        addExtra(w)
        templates = w
    }

    override fun refresh() {
        val r = root ?: return
        dirty = false
        val sim = env.economy()
        val e = sim?.eco(session.playerTag)
        val g = r.find("deployments_list_gridbox") as? GridNode ?: return
        g.clearItems()
        if (sim == null || e == null) { g.slotW = 520f; g.slotH = 44f; return }
        seenVersion = sim.version
        val tag = session.playerTag
        buildTemplates()
        g.slotW = 520f; g.slotH = 46f; g.maxPerRow = 1; g.scrollable = true
        val w = sim.world
        for (j in e.training) {
            val en = env.lib.build("military_deployment_line_view") ?: continue
            en.hideAll("expand_button", "expanded_window", "deploy_line_button", "series_number", "army_training")
            val tpl = sim.templateOf(tag, j.template)
            en.setText("editbox", j.template)
            en.icon("training_progressbar")?.progress = (1.0 - j.left / j.total).toFloat().coerceIn(0f, 1f)
            val fill = if (tpl != null) sim.fillOf(e, tpl) else 0.0
            en.icon("equipment_progressbar")?.progress = fill.toFloat().coerceIn(0f, 1f)
            val id = j.id
            en.button("cancel_line_button")?.onClick = { sim.cancelTraining(tag, id); dirty = true }
            en.tooltipProvider = {
                "§Y${j.template}§!\nDeploys at ${provinceName(j.province)}\n" +
                    (if (j.left > 0) "Training: ${Math.ceil(j.left).toInt()} of ${j.total.toInt()} days left" else if (j.waiting) "§RTrained, waiting for equipment§!" else "Deploying") +
                    "\nEquipment the stockpile can fill now: ${(fill * 100).toInt()}%"
            }
            g.add(en)
        }
        // the templates window
        val tw = templates
        val tg = tw?.find("templates_grid") as? GridNode
        if (tg != null) {
            tg.clearItems(); tg.slotW = 345f; tg.slotH = 76f; tg.maxPerRow = 1; tg.scrollable = true
            val list = sim.templates(tag)
            val counts = w?.divisionsOf(tag)?.groupingBy { it.template.name }?.eachCount() ?: emptyMap()
            for (t in list) {
                val en = env.lib.build("named_division_template_entry") ?: continue
                en.hideAll("edit_button", "delete_button", "obsolete", "obsolete_template_warning", "special_forces_icon", "allow_as_hq_icon", "can_paradrop_icon",
                    "division_priority_icon", "tutorial_highlight_train", "Background_obsolete", "counter", "foreign_template_flag", "colonial_force_flag_frame", "exile_force_flag_frame")
                en.setText("name", t.name)
                val mp = w?.statsOf(t)?.manpower ?: 0
                val days = w?.trainingDaysOf(t)?.toInt() ?: 0
                en.setText("template_cap", "${counts[t.name] ?: 0} in service, $mp men")
                en.button("add_template_button")?.onClick = {
                    val prov = targetProvince()
                    val job = sim.recruit(tag, t.name, prov)
                    if (job == null) env.toast("${t.name}: ${sim.lastError}") else env.toast("${t.name} in training, deploys at ${provinceName(prov)}")
                    dirty = true
                }
                en.tooltipProvider = { "§Y${t.name}§!\nTap + to train a division: ${mp} men from the pool, ${days} days, equipment from the stockpile when it deploys.\nDeploys at ${provinceName(targetProvince())} (tap another province of yours on the map to change)." }
                tg.add(en)
            }
        }
        r.setText("deployment_title", "§HDeployment§!  " + String.format(Locale.US, "pool %,d", e.manpower.toInt()))
    }

    override fun tick(delta: Float) {
        templates?.visible = root?.visible == true
        val sim = env.economy() ?: return
        if (dirty || sim.version != seenVersion) refresh()
    }
}
