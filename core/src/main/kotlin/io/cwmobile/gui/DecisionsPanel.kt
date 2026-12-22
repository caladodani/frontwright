package io.cwmobile.gui

import io.cwmobile.data.DecisionDef
import io.cwmobile.fx.FxWorld
import io.cwmobile.fx.Ref

/**
 * interface/countrydecisionview.gui with the categories and decisions of common/decisions for the player country. Visibility and
 * availability come from the script world: a decision can be taken when its `available` trigger holds (unknown triggers count as
 * false) and the player has the political power; taking it pays the cost, runs `complete_effect` and, with `days_remove`, keeps it
 * active until the timer ends (then `remove_effect` runs). Targeted decisions get one row per target (the target's name is added), running
 * missions are listed with their timer in the timed item; a mission that can be selected is clicked to complete it when its `available` holds.
 */
class DecisionsPanel(env: PanelEnv) : GuiPanel(env, "decisions", "interface/countrydecisionview.gui", "countrydecisionview") {
    private var list: ListNode? = null
    private var builtKey: String? = null
    private val fx get() = session.fx

    override fun build(r: GuiNode) {
        r.dockRight(6f, 78f)
        r.hDim = Dim(-84f, false)
        val container = r.find("decision_grid_container") ?: return
        container.find("decision_grid")?.visible = false
        container.hDim = Dim(-(container.y + 10f), false) // the gui gives height -10 below a 45 high header: it overran the window bottom, so the last rows could not be scrolled into view
        val l = ListNode("list", "decision_list")
        l.x = 9f; l.y = 4f
        l.wDim = Dim(502f, false); l.hDim = Dim(-4f, false)
        l.spacing = 2f
        container.add(l)
        list = l
    }

    private fun categoryIcon(icon: String?): String? {
        val db = env.view.ctx.assets.takeIf { it.ready }?.db ?: return null
        if (icon == null) return null
        return listOf(icon, "GFX_decision_category_$icon", "GFX_$icon").firstOrNull { db.sprite(it) != null }
    }

    override fun tick(delta: Float) {
        // an action changed the script world (a decision was taken, an event fired): rebuild the list
        if (builtKey != null && builtKey != key()) rebuild()
    }

    private fun key() = "${session.playerTag}|${fx.version}"

    override fun refresh() {
        rebuild()
    }

    private fun reasonText(d: DecisionDef, a: FxWorld.Avail, cost: Int = d.cost): String = when (a) {
        FxWorld.Avail.YES -> "§GClick to take this decision.§!"
        FxWorld.Avail.NO_PP -> "§RNot enough political power ($cost needed, ${fx.state(session.playerTag).pp.toInt()} available).§!"
        FxWorld.Avail.NO_TRIGGER -> "§RThe requirements are not met.§!"
        FxWorld.Avail.ACTIVE -> "§YActive.§!"
        FxWorld.Avail.COOLDOWN -> "§RCannot be taken again yet.§!"
        FxWorld.Avail.USED -> "§RAlready taken (can only be taken once).§!"
    }

    private fun rebuild() {
        val tag = session.playerTag
        builtKey = key()
        val l = list ?: return
        val keepScroll = l.scroll // a rebuild after taking a decision or a world change keeps the reading position
        l.children.clear()
        val ld = data.decisions
        val byCat = ld.decisions.groupBy { it.category }
        val sc = io.cwmobile.fx.Scope(tag)
        val shownCats = ld.categories.values.filter { c ->
            !c.id.contains("debug") && fx.conditions.eval(c.allowed, sc) != io.cwmobile.game.Tri.FALSE && fx.conditions.eval(c.visible, sc) != io.cwmobile.game.Tri.FALSE
        }.sortedByDescending { it.priority }
        var any = false
        val eng = fx.decisions
        for (c in shownCats) {
            val ds = (byCat[c.id] ?: emptyList()).filter { d -> !d.id.contains("debug", true) && !d.mission }.sortedByDescending { it.priority }
            val rows = ArrayList<Triple<DecisionDef, Ref?, Boolean>>()  // (definition, target, is a mission)
            for (d in ds) {
                if (!d.targeted && !d.raw!!.has("target_trigger") && !d.raw!!.has("state_target")) { if (fx.decisionVisible(d)) rows.add(Triple(d, null, false)) }
                else if (eng.visible(tag, d, null) || io.cwmobile.data.Triggers.tagMatch(d.allowed, tag) == true) {
                    for (t in eng.targetsOf(tag, d)) if (eng.visible(tag, d, t)) rows.add(Triple(d, t, false))
                    // targeted decisions that are running show even when their target no longer qualifies
                    for ((ad, at) in eng.activeOf(tag)) if (ad.id == d.id && at != null && rows.none { it.first === d && it.second == at }) rows.add(Triple(d, at, false))
                }
            }
            for ((md, run) in eng.activeMissions(tag)) if (md.category == c.id) rows.add(Triple(md, run.target, true))
            if (rows.isEmpty()) continue
            any = true
            env.lib.build("category_header")?.let { h ->
                h.setText("name_text", "§Y" + lc(c.id) + "§!")
                h.icon("icon")?.let { ic -> categoryIcon(c.icon)?.let { s -> ic.sprite = s } }
                h.hideAll("track_decisions_checkbox", "category_collapse_btn")
                l.add(h)
            }
            for ((d, target, isMission) in rows) {
                val avail = if (isMission) FxWorld.Avail.ACTIVE else eng.availability(tag, d, target)
                val key = eng.entryKey(d, target)
                val activeInfo = if (isMission) null else fx.active[key]
                val run = if (isMission) eng.missions(tag).active[key] else null
                val timed = activeInfo != null || run != null
                val template = if (timed) "timed_decision_item" else if (target != null) "targeted_decision_item" else "decision_item"
                val e = env.lib.build(template) ?: env.lib.build("decision_item") ?: continue
                val targetName = target?.let { t -> when (t.kind) { 'C' -> data.countryName(t.id); 'S' -> fx.territory.names[t.id.toIntOrNull()]?.let { n -> lc(n) } ?: data.states[t.id.toIntOrNull()]?.name?.let { n -> lc("STATE_" + t.id, n) } ?: "State ${t.id}"; else -> t.id } }
                val selectable = isMission && eng.isSelectable(d)
                val ready = isMission && eng.missionAvailable(tag, d, target)
                val name = lc(d.id) + (if (targetName != null) " ($targetName)" else "")
                e.setText("name_text", if (avail == FxWorld.Avail.YES || timed) name else "§g$name§!")
                e.hideAll("btn_progress_good", "btn_progress_bad", "target_flag", "target_flag_frame", "track_decision_checkbox", "btn_select")
                if (timed) {
                    val until = activeInfo?.until ?: run!!.until
                    val left = (until - fx.today).coerceAtLeast(0)
                    e.setText("timer_text", if (until == Long.MAX_VALUE) "" else "${left}d")
                    e.setText("cost_and_timer_text", if (isMission && selectable && ready) "§G!§!" else "")
                } else {
                    val c0 = eng.costOf(tag, d, target)
                    val cost = if (c0 > 0) (if (avail == FxWorld.Avail.NO_PP) "§R$c0§!" else "$c0") else ""
                    e.setText("cost_and_timer_text", cost)
                }
                e.icon("icon")?.let { ic ->
                    val db = env.view.ctx.assets.db
                    listOf("GFX_decision_${d.icon}", d.icon ?: "").firstOrNull { it.isNotEmpty() && db.sprite(it) != null }?.let { s -> ic.sprite = s }
                }
                val tip = {
                    val a = if (isMission) FxWorld.Avail.ACTIVE else eng.availability(tag, d, target)
                    val c1 = eng.costOf(tag, d, target)
                    val state = if (isMission) (if (ready) (if (selectable) "§GClick to complete this mission.§!" else "§GThe mission completes now.§!") else "§YRunning. It completes when its requirements are met and fails when the time runs out.§!") else reasonText(d, a, c1)
                    "§Y${lc(d.id)}§!\n" + lc(d.id + "_desc", "") + "\n\n" + (if (c1 > 0 && !isMission) "Cost: $c1 political power\n" else "") + (if (d.days > 0 && !isMission) "Lasts ${d.days} days\n" else "") + state
                }
                e.tooltipProvider = tip
                val take = {
                    com.badlogic.gdx.Gdx.app.log("CwMobile", "decision click ${d.id}")
                    val err = if (isMission) { if (selectable) eng.completeMission(tag, d, target) else "This mission completes by itself" } else fx.takeDecision(d, target)
                    env.toast(err ?: ((if (isMission) "Mission completed: " else "Decision taken: ") + lc(d.id)))
                    rebuild()
                }
                // the background sprite is what a finger lands on (it carries the tooltip), so it gets the click
                e.icon("btn_bg")?.apply { tooltipProvider = tip; onClick = take }
                e.backgroundButton(take)
                l.add(e)
            }
        }
        l.scroll = keepScroll
        if (!any) env.toast("No decisions for $tag")
    }
}
