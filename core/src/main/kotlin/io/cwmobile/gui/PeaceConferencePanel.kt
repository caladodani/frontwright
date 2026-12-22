package io.cwmobile.gui

import io.cwmobile.fx.Conference
import io.cwmobile.fx.PeaceBid
import java.util.Locale

/**
 * interface/peaceconferencewindow.gui for the player: the title bar, the action buttons (take states, liberate, puppet, change government), the list of
 * the loser states with their cost for the chosen action (green when affordable), the current demands on the right and the score of the player. One
 * round: Submit demands lets the AI winners pick, applies the result and switches the window to the result view with the Done button.
 * (The PC window also has the map with the influence overlay, several rounds with bidding and the stackable actions; see [io.cwmobile.fx.PeaceConferences].)
 */
class PeaceConferencePanel(env: PanelEnv) : GuiPanel(env, "peace", "interface/peaceconferencewindow.gui", "peaceconference_full_window") {
    /** Called when the player is done (Done in the result view). */
    var onDone: (() -> Unit)? = null
    var conf: Conference? = null
        private set
    private var mode = "take_states"
    private var shownKey = ""
    private var left: ListNode? = null
    private var right: ListNode? = null
    private val peace get() = session.fx.peace

    override val hidden = listOf(
        "peaceconference_chat_window", "reopen_ingame_lobby_container", "taker_tabs", "take_navy_action_window",
        "resource_rights_action_window", "war_reparation_action_window", "dismantle_industry_action_window",
        "hide_available_actions", "tutorial_peace_conference_glow_1", "instructions", "bidphase_panel", "peace_conference_top_art", "make_demands_description",
    )

    private fun top(r: GuiNode, n: String) = r.children.firstOrNull { it.name.equals(n, true) }

    override fun build(r: GuiNode) {
        // the game slides these windows in with show_position; here they are simply placed at it
        top(r, "peaceconference_select_action_window")?.x = -3f
        top(r, "peaceconference_actions_window")?.x = -3f
        top(r, "reset_container")?.x = -5f
        top(r, "peaceconference_right_window")?.let { it.x = -335f }
        r.find("peaceconference_buttons")?.x = 0f
        r.setText("title", "§H" + lc("PEACE_PEACE_CONFERENCE", "Peace Conference") + "§!")
        // the action buttons choose what a tap on a state demands
        for ((btn, m) in listOf("take_state_action" to "take_states", "liberate_action" to "liberate", "puppet_action" to "puppet", "force_government_action" to "force_government", "demilitarize_zone_action" to "demilitarize")) {
            r.button(btn)?.apply {
                enabled = true; checkbox = true
                onClick = { mode = m; shownKey = ""; refresh() }
                tooltipProvider = { "§Y" + modeTitle(m) + "§!\n" + modeDesc(m) }
            }
        }
        r.button("reset_button")?.apply { enabled = true; onClick = { conf?.let { c -> peace.reset(c, session.playerTag); shownKey = ""; refresh() } } }
        // the bottom right button submits the demands and, once the result shows, closes the window (the Done button of the PC sits under the top bar here)
        r.button("end_turn_button")?.apply {
            enabled = true
            textMarkup = "§H" + "Submit demands" + "§!"
            onClick = {
                val c = conf
                if (c != null) { if (c.resolved) onDone?.invoke() else { peace.submit(c, session.playerTag); shownKey = ""; refresh() } }
            }
        }
        r.find("done_button")?.visible = false
        // left and right lists: one scrolling column each
        left = ListNode("list", "pc_left_list").also { l -> l.wDim = Dim(100f, true); l.hDim = Dim(100f, true); r.find("available_actions_list")?.add(l) }
        right = ListNode("list", "pc_right_list").also { l -> l.wDim = Dim(100f, true); l.hDim = Dim(-62f, false); l.y = 62f; l.x = 8f; r.find("country_biddings_list")?.add(l) }
    }

    private fun modeTitle(m: String) = when (m) {
        "liberate" -> lc("PEACE_LIBERATE_LABEL", "Liberate")
        "puppet" -> lc("PEACE_PUPPET_STATE_LABEL", "Puppet").replace("\$STATE\$", "").trim().ifEmpty { "Puppet" }
        "force_government" -> lc("PEACE_FORCE_GOVERNMENT_LABEL", "Change government")
        "demilitarize" -> lc("PEACE_DEMILITARIZED_ZONE", "Demilitarized Zone").replace("and this state will become a ", "").replaceFirstChar { it.uppercase() }
        else -> lc("PEACE_TAKE_STATES_DEMAND", "Take State")
    }

    private fun modeDesc(m: String) = when (m) {
        "liberate" -> lc("PEACE_LIBERATE_DESC", "Liberate a nation that has a core on the state.")
        "puppet" -> lc("PEACE_PUPPET_COUNTRY_DESC", "Create a puppet from the defeated country.")
        "force_government" -> lc("PEACE_FORCE_GOVERNMENT_DESC", "Force your ideology on the defeated country.")
        "demilitarize" -> "No division may enter the state for five years (a quarter of its worth). It can stack on any state."
        else -> lc("PEACE_TAKE_STATES_DEMAND_DESC", "Annex territory to yourself.")
    }

    /** Open the window on [c]; a resolved conference opens in the result view. */
    fun open(c: Conference): Boolean {
        conf = c
        mode = "take_states"
        shownKey = ""
        return show()
    }

    override fun tick(delta: Float) { refresh() }

    private fun stateName(id: Int) = loc.display("STATE_$id", data.states[id]?.name ?: "State $id")
    private fun fmt(v: Double) = String.format(Locale.US, if (v >= 100) "%.0f" else "%.1f", v)

    private fun bidTitle(b: PeaceBid): String = when (b.action) {
        "force_government" -> lc("PEACE_FORCE_GOVERNMENT_LABEL", "Change government")
        "demilitarize" -> "Demilitarize " + stateName(b.state)
        "liberate" -> "Liberate " + stateName(b.state) + " to " + data.countryName(b.beneficiary)
        "puppet" -> "Puppet " + stateName(b.state)
        else -> "Take " + stateName(b.state)
    }

    override fun refresh() {
        val r = root ?: return
        val c = conf ?: return
        val me = session.playerTag
        val key = "${peace.version}|$mode|${c.resolved}|${c.bids.size}|${(c.remaining(me) * 10).toInt()}"
        if (key == shownKey) return
        shownKey = key
        val resolved = c.resolved
        r.setText("title", "§H" + lc("PEACE_PEACE_CONFERENCE", "Peace Conference") + "§! " + data.countryName(c.loser))
        r.setText("current_player", "§H" + data.countryName(me) + "§!")
        r.setText("current_score", if (me in c.winners) "Score " + fmt(c.remaining(me)) + " / " + fmt(c.total[me] ?: 0.0) else "Not a winner")
        r.setText("tension", String.format(Locale.US, "%.0f%%", session.fx.tension.value()))
        r.button("end_turn_button")?.apply { enabled = resolved || me in c.winners; textMarkup = "§H" + (if (resolved) "Done" else "Submit demands") + "§!" }
        r.button("reset_button")?.visible = !resolved
        for ((btn, m) in listOf("take_state_action" to "take_states", "liberate_action" to "liberate", "puppet_action" to "puppet", "force_government_action" to "force_government", "demilitarize_zone_action" to "demilitarize")) r.button(btn)?.checked = (mode == m)
        r.setText("make_demands_label", "§H" + lc("PEACE_MAKE_DEMANDS_LABEL", "Make demands") + "§!")
        fillLeft(c, resolved, me)
        fillRight(c, resolved, me)
    }

    private fun fillLeft(c: Conference, resolved: Boolean, me: String) {
        val l = left ?: return
        l.clearItems()
        if (resolved) {
            val h = header(modeTitleResult(c), c.loser, "")
            l.add(h)
            for (line in c.result) {
                val row = env.lib.build("available_action_item") ?: continue
                row.hideAll("country_flag", "score", "contested_icon", "wargoal_icon")
                row.setText("action_name", line)
                (row.find("action_name") as? TextNode)?.let { t -> t.wDim = Dim(300f, false); t.maxW = 300f; t.x = 12f; t.font = "Main_14" }
                l.add(row)
            }
            return
        }
        val iAmWinner = me in c.winners
        if (mode == "force_government") {
            val cost = peace.forceGovernmentCost(c, me)
            l.add(header(lc("PEACE_FORCE_GOVERNMENT_LABEL", "Change government"), c.loser, ""))
            val row = env.lib.build("available_action_item")
            if (row != null) {
                val mine = c.bids.any { it.taker == me && it.action == "force_government" }
                row.hideAll("contested_icon", "wargoal_icon")
                (row.find("country_flag") as? IconNode)?.flagTag = c.loser
                row.setText("score", (if (cost <= c.remaining(me) || mine) "§G" else "§R") + fmt(cost) + "§!")
                row.setText("action_name", (if (mine) "§G" else "") + data.countryName(c.loser) + " " + (session.fx.dip.ruling(me) ?: "") + (if (mine) "§!" else ""))
                row.tooltipProvider = { modeDesc("force_government") }
                row.onClick = {
                    val res = if (mine) { peace.withdraw(c, me, 0); io.cwmobile.fx.Check(true) } else peace.placeForceGovernment(c, me)
                    if (!res.ok) env.toast(res.message)
                    shownKey = ""; refresh()
                }
                l.add(row)
            }
            return
        }
        val free = c.states.count { !c.claimed(it) }
        l.add(header(modeTitle(mode) + " - " + data.countryName(c.loser), c.loser, free.toString()))
        val host = session.fx.host
        val order = c.states.sortedWith(compareBy<Int>({ if (host?.stateController(it) == me) 0 else 1 }, { -(c.worth[it] ?: 0.0) }))
        for (st in order) {
            val row = env.lib.build("available_action_item") ?: continue
            row.hideAll("contested_icon", "wargoal_icon")
            (row.find("country_flag") as? IconNode)?.flagTag = c.loser
            val bid = if (mode == "demilitarize") c.demilBid(st) else c.bidOn(st)
            val opt = peace.options(c, me, st).firstOrNull { it.action == mode }
            val mine = bid != null && bid.taker == me
            val cost = opt?.cost ?: peace.cost(c, me, st, mode)
            val ok = iAmWinner && opt?.ok == true
            row.setText("score", (if (mine) "§G" else if (ok) "§Y" else "§R") + fmt(if (mine) bid!!.cost else cost) + "§!")
            val ctl = host?.stateController(st)
            row.setText("action_name", (if (mine) "§G" else if (!ok) "§g" else "") + stateName(st) + (if (ctl == me) " *" else "") + (if (mine) "§!" else if (!ok) "§!" else ""))
            if (!ok && !mine) row.walk { n -> n.alpha = 0.6f }
            row.tooltipProvider = {
                "§Y" + stateName(st) + "§!\n" + "Worth " + fmt(c.worth[st] ?: 0.0) + ", " + modeTitle(mode) + " costs " + fmt(cost) + "\n" +
                    (if (ctl == me) "You control it (cheaper).\n" else if (ctl != null) "Controlled by " + data.countryName(ctl) + ".\n" else "") +
                    (if (mine) "Tap to withdraw this demand." else if (bid != null) "Demanded by " + data.countryName(bid.taker) + "." else if (!ok) (opt?.reason ?: "") else "Tap to demand it.")
            }
            row.onClick = {
                if (mine) peace.withdraw(c, me, st, bid!!.action)
                else if (!ok) env.toast(opt?.reason ?: "Not possible")
                else { val res = peace.place(c, me, st, mode); if (!res.ok) env.toast(res.message) }
                shownKey = ""; refresh()
            }
            l.add(row)
        }
    }

    private fun modeTitleResult(c: Conference) = "Result: " + data.countryName(c.loser)

    private fun header(title: String, flag: String, count: String): GuiNode {
        val item = env.lib.build("aggregated_action_item")
        val h = item?.find("aggregated_action_header") ?: GuiNode("container", "empty")
        h.hideAll("player_icon", "wargoal_icon", "number_of_wargoals", "contested_icon", "number_of_contested_states", "expand")
        (h.find("country_flag") as? IconNode)?.flagTag = flag
        h.setText("action_name", "§H$title§!")
        (h.find("action_name") as? TextNode)?.let { t -> t.font = "Main_14"; t.wDim = Dim(250f, false); t.maxW = 250f }
        h.setText("number_of_available_states", count)
        h.hideAll(*(if (count.isEmpty()) arrayOf("bid_icon", "number_of_available_states") else emptyArray()))
        h.wDim = Dim(342f, false); h.hDim = Dim(54f, false)
        h.parent = null
        return h
    }

    private fun fillRight(c: Conference, resolved: Boolean, me: String) {
        val l = right ?: return
        l.clearItems()
        val bids = if (resolved) c.bids else c.bids.filter { it.taker == me }
        if (bids.isEmpty()) {
            val t = TextNode("pc_none")
            t.font = "Main_14"; t.markup = "§Y" + (if (resolved) "No demands were made." else "No demands yet. Pick an action and tap states on the left.") + "§!"
            t.align = 1; t.wrap = true; t.fixedSize = true; t.maxW = 280f; t.maxH = 80f; t.wDim = Dim(280f, false); t.hDim = Dim(80f, false); t.x = 6f
            l.add(t)
            return
        }
        for (b in bids) {
            val row = env.lib.build("conference_bidding_entry") ?: continue
            row.hideAll("contested_icon", "wargoal_icon")
            (row.find("country_flag") as? IconNode)?.flagTag = b.taker
            row.setText("cost", "§Y" + fmt(b.cost) + "§!")
            row.setText("action_name", bidTitle(b))
            (row.find("action_name") as? TextNode)?.let { t -> t.font = "Main_14" }
            if (!resolved && b.taker == me) {
                row.tooltipProvider = { "Tap to withdraw this demand." }
                row.onClick = { peace.withdraw(c, me, b.state, b.action); shownKey = ""; refresh() }
            }
            l.add(row)
        }
    }
}
