package io.cwmobile.gui

import io.cwmobile.game.CountryInfo
import io.cwmobile.data.Politics

/**
 * interface/countrydiplomacyview.gui for a foreign country: flag, name, leader, ruling party, stability, war support,
 * national spirits and the list of diplomatic actions. The actions are listed but disabled: there is no diplomacy simulation.
 */
class DiplomacyPanel(env: PanelEnv) : GuiPanel(env, "diplomacy", "interface/countrydiplomacyview.gui", "countrydiplomacyview") {
    var target: String? = null
    private var shownTag: String? = null

    override val hidden = listOf(
        "relations_info", "trade_info", "estimated_enemy_force_info", "ideas_info", "country_list", "opinion_info",
        "political_pie_chart", "active_national_focus_info", "intel_ledger_container", "relations_tab_button", "info_tab_button", "tabs_background",
        "diplomacy_action_info_window", "diplomacy_bottom", "player_info_box",
    )

    override fun build(r: GuiNode) {
        r.dockRight(6f, 70f)
        r.hDim = Dim(-76f, false)
        // the game's actions box runs to the window bottom, under the two bottom buttons; stop it above them
        r.find("diplomatic_actions")?.let { it.hDim = Dim(-(it.y + 62f), false) }
    }

    /** The war state can change while the panel is open (clock running, AI offers peace): the cheap key check in [refresh] keeps the labels current. */
    override fun tick(delta: Float) { refresh() }

    override fun refresh() {
        val r = root ?: return
        val tag = target ?: session.playerTag
        val sim0 = env.war()
        // everything the action list depends on: a war that starts or ends (also by the AI) or an open peace offer rebuilds it
        val warKey = tag + "|" + (sim0?.wars?.atWar(session.playerTag, tag) == true) + "|" + (sim0 != null) + "|" + (sim0?.peaceOffers?.containsKey(tag) == true) + "|" + (sim0?.wars?.capitulated?.contains(tag) == true) + "|" + session.fx.version + "|" + session.politicalPower.toInt() + "|" + session.fx.dip.relVersion + "|" + session.fx.opinions.version + "|" + session.fx.tension.version
        if (shownTag == warKey) return
        shownTag = warKey
        val date = session.gameDate()
        val info = CountryInfo.of(data, tag, date, session.fx.dip.polity(tag))
        r.setText("country_name", "\u00A7H" + data.countryName(tag) + "\u00A7!")
        r.setText("leader_name", info.leader ?: "")
        r.setText("party_name", info.rulingPartyName ?: "")
        // the party line already says "Democratic"; the ideology line only adds something when it is a different word
        val ideo = info.rulingParty?.replaceFirstChar { it.uppercase() } ?: ""
        r.setText("ideology_name", if (ideo.equals(info.rulingPartyName, ignoreCase = true) || ideo.isEmpty() || info.rulingPartyName?.contains(ideo, ignoreCase = true) == true) "" else ideo)
        val atWarNow = env.war()?.wars?.atWar(session.playerTag, tag) == true
        val fac = session.fx.factions
        val f = fac.factionOf(tag)
        r.setText("faction_name", if (f == null) "" else "\u00A7Y" + (f.name?.let { lc(it, it.removePrefix("faction_template_").replace('_', ' ').replaceFirstChar { c -> c.uppercase() }) } ?: "Faction") + "\u00A7!")
        val others = f?.members?.filter { it != tag } ?: emptyList()
        val extra = ArrayList<String>()
        if (f != null) extra.add(if (f.leader == tag) "Faction leader" else "Leader: ${f.leader}")
        if (others.isNotEmpty()) extra.add("Members: " + others.take(5).joinToString(", ") + if (others.size > 5) " +${others.size - 5}" else "")
        fac.overlords[tag]?.let { extra.add("Overlord: " + data.countryName(it)) }
        val dip = session.fx.dip
        if (dip.isGuaranteedBy(tag, session.playerTag)) extra.add("Guaranteed by you")
        if (dip.isGuaranteedBy(session.playerTag, tag)) extra.add("Guarantees you")
        dip.justification(session.playerTag, tag)?.let { extra.add("Justifying ${it.done}/${it.days} d") }
        if (dip.hasWargoal(session.playerTag, tag)) extra.add("War goal ready")
        if (dip.hasAccess(session.playerTag, tag)) extra.add("Access")
        if (tag != session.playerTag) {
            val op = session.fx.opinions.opinion(tag, session.playerTag)
            extra.add("Opinion of you " + (if (op >= 25) "§G" else if (op <= -25) "§R" else "") + "%+.0f".format(op) + (if (op >= 25 || op <= -25) "§!" else ""))
            if (dip.hasTruce(session.playerTag, tag)) extra.add("Truce ${dip.truceLeft(session.playerTag, tag)} d")
            if (dip.hasNap(session.playerTag, tag)) extra.add("Non-aggression pact")
            if (dip.isImproving(session.playerTag, tag)) extra.add("Improving relations")
        } else extra.add("World tension %.0f%%".format(session.fx.tension.value()))
        r.setText("elections", (if (atWarNow) "\u00A7RAt war with you\u00A7! " else "") + extra.joinToString("  "))
        // the faction / members line is long: a smaller font from the game's own set keeps it inside its box
        (r.find("elections") as? io.cwmobile.gui.TextNode)?.font = "Main_14"
        r.setText("stability_value", info.stability?.let { "${(it * 100).toInt()}%" } ?: "-")
        r.setText("war_support_value", info.warSupport?.let { "${(it * 100).toInt()}%" } ?: "-")
        r.findAll("diplo_country_flag").forEach { n ->
            (n as? IconNode)?.flagTag = tag; (n as? IconNode)?.ideology = info.rulingParty
            if (tag != session.playerTag) (n as? IconNode)?.tooltipProvider = {
                "§YOpinion of you§!\n" + session.fx.opinions.breakdown(tag, session.playerTag).joinToString("\n") { (k, v) -> "%+.0f  %s".format(v, k.replace('_', ' ')) }.ifEmpty { "none" } +
                    "\n§YYour opinion of them§!\n" + session.fx.opinions.breakdown(session.playerTag, tag).joinToString("\n") { (k, v) -> "%+.0f  %s".format(v, k.replace('_', ' ')) }.ifEmpty { "none" }
            }
        }
        r.icon("leader_portrait")?.let { ic ->
            val pic = Politics.leaderPortrait(data, tag, date, info.rulingParty)
            if (pic != null && env.view.ctx.assets.ready && env.view.ctx.assets.db.sprite(pic) != null) ic.sprite = pic
            ic.alwaysTransparent = true
        }
        // national spirits
        (r.find("national_spirit_ideas_grid") as? GridNode)?.let { g ->
            g.clearItems(); g.slotW = 60f; g.slotH = 68f; g.maxPerRow = 6
            val ideas = Politics.ideasOf(data, tag, date).mapNotNull { data.ideas[it] }.filter { !it.hidden && it.category == "country" }
            for (idea in ideas) {
                val e = env.lib.build("diplomacy_idea_entry") ?: env.lib.build("political_idea_entry") ?: continue
                e.hideAll("idea_alert_glow", "idea_traits", "empty_icon", "trait")
                val db = env.view.ctx.assets.db
                e.icon("icon")?.let { ic ->
                    listOf("GFX_idea_${idea.picture}", "GFX_idea_${idea.id}").firstOrNull { env.view.ctx.assets.ready && db.sprite(it) != null }?.let { s -> ic.sprite = s }
                    ic.tooltipProvider = { "\u00A7Y${lc(idea.id)}\u00A7!" }
                }
                e.findAll("add_idea_button").forEach { b ->
                    (b as? ButtonNode)?.let { bn ->
                        listOf("GFX_idea_${idea.picture}", "GFX_idea_${idea.id}").firstOrNull { env.view.ctx.assets.ready && db.sprite(it) != null }?.let { s -> bn.sprite = s }
                        bn.tooltipProvider = { "\u00A7Y${lc(idea.id)}\u00A7!" }
                    }
                }
                g.add(e)
            }
        }
        (r.find("actions_grid") as? GridNode)?.let { g ->
            g.clearItems(); g.slotW = 255f; g.slotH = 29f; g.maxPerRow = 1; g.scrollable = true
            g.hDim = Dim(-40f, false)
            val sim = env.war()
            val me = session.playerTag
            for (row in rows(tag, sim)) {
                val e = env.lib.build("diplomacy_action_entry") ?: continue
                e.setText("cost", row.cost)
                e.hideAll("accept_icon")
                e.setText("name", row.label)
                if (!row.enabled) e.walk { n -> n.alpha = 0.55f }
                e.findAll("diplo_actions_entry_bg").forEach { b ->
                    (b as? ButtonNode)?.apply {
                        onClick = {
                            if (!row.enabled) env.toast(row.reason)
                            else { row.run?.invoke()?.let { m -> env.toast(m) }; shownTag = null; refresh() }
                        }
                    }
                }
                e.tooltipProvider = { "§Y${row.label}§!\n" + (if (row.enabled) row.tip else "§R${row.reason}§!") }
                g.add(e)
                if (row.peace && sim != null) addPeaceRows(g, sim, me, tag)
            }
        }
    }

    private class Row(val label: String, val enabled: Boolean, val reason: String = "", val cost: String = "", val tip: String = "", val peace: Boolean = false, val run: (() -> String?)? = null)

    private fun costText(pp: Double) = if (pp <= 0.0) "" else if (pp != Math.floor(pp)) "%.1f PP".format(pp) else "%.0f PP".format(pp)

    /** The action list for [tag]: every row is a rule of [io.cwmobile.fx.Diplomacy] (its refusal text is the tooltip of a disabled row). */
    private fun rows(tag: String, sim: io.cwmobile.military.WarSim?): List<Row> {
        val me = session.playerTag
        val dip = session.fx.dip
        val name = data.countryName(tag)
        val out = ArrayList<Row>()
        if (tag == me) {
            // the own country: found or leave a faction (the faction window of the PC is not ported)
            val f = session.fx.factions.factionOf(me)
            if (f == null) {
                val c = dip.canCreateFaction(me)
                out.add(Row(lc("DIPLOMACY_CREATE_FACTION_TITLE", "Create faction"), c.ok, c.message, tip = c.message.ifEmpty { "Found a faction of the " + (dip.group(me) ?: "") + " kind; others can join it." }, run = { dip.createFaction(me).message }))
            } else {
                out.add(Row(lc("DIPLOMACY_LEAVE_FACTION_TITLE", "Leave faction"), true, tip = "Leave " + (f.name?.let { lc(it, it) } ?: "the faction") + ". The leader thinks less of you.", run = { dip.leaveFaction(me).message }))
                if (f.leader == me) for (m in f.members.filter { it != me }.take(8)) out.add(Row("Remove " + data.countryName(m), true, tip = "Remove $m from your faction (they dislike it for a while).", run = { dip.kick(me, m).message }))
            }
            out.add(Row("World tension %.0f%%".format(session.fx.tension.value()), false, "Open the threat meter in the top bar for its sources."))
            return out
        }
        // declare war (or "At war" with the peace rows below)
        val atWar = sim?.wars?.atWar(me, tag) == true
        if (atWar) out.add(Row("At war", false, "You are at war with $name.", peace = true))
        else {
            val c = dip.canDeclare(me, tag)
            out.add(Row(lc("DIPLOMACY_WAR_TITLE", "Declare war"), c.ok, c.message,
                tip = c.message.ifEmpty { "Uses your war goal against $name." },
                run = { val r = dip.declareWar(me, tag); if (r.ok) "War declared on $name" else r.message }))
        }
        // justify / cancel / goal ready
        val just = dip.justification(me, tag)
        val exp = dip.goalExpiry(me, tag)
        if (just != null) out.add(Row(lc("DIPLOMACY_CANCEL_GENERATE_WARGOAL_TITLE", "Cancel Justification"), true, cost = "${just.done}/${just.days} d",
            tip = "${just.done} of ${just.days} days done, %.1f PP per day.".format(just.dailyCost), run = { dip.cancelJustify(me, tag); "Justification cancelled" }))
        else if (dip.hasWargoal(me, tag)) out.add(Row("War goal ready", false, "You hold a war goal against $name" + (exp?.let { " until " + java.time.LocalDate.ofEpochDay(it) } ?: "") + ". Declare war."))
        else {
            val c = dip.canJustify(me, tag)
            out.add(Row(lc("DIPLOMACY_GENERATE_WARGOAL_TITLE", "Justify War goal"), c.ok, c.message, cost = if (c.days > 0) "${c.days} d" else "",
                tip = "Takes ${c.days} days and %.1f political power per day (from the game's NDiplomacy defines and common/wargoals).".format(c.cost),
                run = { dip.startJustify(me, tag).message }))
        }
        // guarantee
        if (dip.isGuaranteedBy(tag, me)) {
            val cost = io.cwmobile.data.Defines.number(data.root, "REVOKE_GUARANTEE_COST", 15.0)
            out.add(Row(lc("DIPLOMACY_REVOKE_GUARANTEE_TITLE", "Revoke guarantee"), session.politicalPower >= cost, "Not enough political power.", cost = costText(cost),
                tip = "Withdraw your guarantee of $name.", run = { dip.revokeGuarantee(me, tag).message }))
        } else {
            val c = dip.canGuarantee(me, tag)
            out.add(Row(lc("DIPLOMACY_GUARANTEE_TITLE", "Guarantee independence"), c.ok, c.message, cost = costText(dip.guaranteeCost(me)),
                tip = "If $name is attacked, you join the war on its side.", run = { dip.guarantee(me, tag).message }))
        }
        // factions
        val fac = session.fx.factions
        val myFaction = fac.factionOf(me)
        if (myFaction != null && myFaction.leader == me) {
            val c = dip.acceptsFaction(tag, me)
            out.add(Row(lc("DIPLOMACY_OFFER_JOIN_FACTION_TITLE", "Invite to faction"), c.ok, c.message, tip = c.message.ifEmpty { "$name would accept." }, run = { dip.invite(me, tag).message }))
        } else {
            out.add(Row(lc("DIPLOMACY_OFFER_JOIN_FACTION_TITLE", "Invite to faction"), false, if (myFaction == null) "You are not in a faction." else "Only the faction leader can invite."))
        }
        val theirs = fac.factionOf(tag)
        if (myFaction == null && theirs != null) {
            val c = dip.acceptsFaction(me, theirs.leader)
            out.add(Row(lc("DIPLOMACY_JOIN_FACTION_TITLE", "Ask to join Faction"), c.ok, c.message.replace(data.countryName(me), "You"), tip = c.message.ifEmpty { "They would accept." }, run = { dip.askToJoin(me, tag).message }))
        }
        // military access
        if (dip.access.contains(tag to me)) out.add(Row(lc("DIPLOMACY_REVOKE_MILACC_TITLE", "Cancel our military access"), true, tip = "Your divisions may no longer enter the land of $name.", run = { dip.revokeAccess(tag, me); "Military access cancelled" }))
        else if (fac.sameFaction(me, tag)) out.add(Row(lc("DIPLOMACY_MILACC_TITLE", "Ask for military access"), false, "Faction members already share military access."))
        else {
            val c = dip.acceptsAccess(tag, me)
            out.add(Row(lc("DIPLOMACY_MILACC_TITLE", "Ask for military access"), c.ok, c.message, tip = c.message.ifEmpty { "$name would agree." }, run = { dip.requestAccess(me, tag).message }))
        }
        // boost party popularity
        val boosting = dip.isBoosting(me, tag)
        out.add(Row(if (boosting) lc("DIPLOMACY_CANCEL_BOOST_PARTY_POPULARITY_TITLE", "Cancel boost popularity") else lc("DIPLOMACY_BOOST_PARTY_POPULARITY_TITLE", "Boost party popularity"),
            true, cost = if (boosting) "" else costText(dip.boostCost()) + "/d", tip = "Your ruling party gains 0.1 points of popularity per day in $name for %.2f PP per day.".format(dip.boostCost()),
            run = { dip.toggleBoost(me, tag).message }))
        // improve relations and non-aggression pacts
        val improving = dip.isImproving(me, tag)
        out.add(Row(if (improving) lc("DIPLOMACY_CANCEL_IMPROVERELATION_TITLE", "Stop improving relations") else lc("DIPLOMACY_IMPROVERELATION_TITLE", "Improve relations"),
            improving || session.politicalPower >= dip.improveCost(), "Not enough political power.", cost = if (improving) "" else costText(dip.improveCost()),
            tip = "Costs %.0f PP, then %.1f PP per day; $name likes you more every day (up to +50).".format(dip.improveCost(), dip.improveUpkeep(me, tag)), run = { dip.toggleImprove(me, tag).message }))
        if (dip.hasNap(me, tag)) {
            val br = dip.napBreakable(me, tag)
            out.add(Row("Cancel non-aggression pact", br, "The pact holds for ${io.cwmobile.data.Defines.number(data.root, "NAP_UNBREAKABLE_MONTHS", 12.0).toInt()} months after it is signed.", tip = "Ends the pact; $name will not forget.", run = { dip.breakNap(me, tag).message }))
        } else {
            val c = dip.acceptsNap(tag, me)
            out.add(Row(lc("DIPLOMACY_NAP_TITLE", "Propose non-aggression pact"), c.ok, c.message, tip = c.message.ifEmpty { "$name would sign." }, run = { dip.proposeNap(me, tag).message }))
        }
        val fm = session.fx.factions.factionOf(me)
        if (fm != null && fm.leader == me && tag in fm.members) out.add(Row("Remove from faction", true, tip = "$name leaves your faction and dislikes it for a while.", run = { dip.kick(me, tag).message }))
        // lend-lease: the economy's shipment rules (an enemy gets nothing)
        run {
            val atWar2 = sim?.wars?.atWar(me, tag) == true
            out.add(Row(lc("DIPLOMACY_LEND_LEASE_TITLE", "Lend-lease equipment"), !atWar2 && tag != me, if (atWar2) "You are at war with $name." else "",
                tip = "Send equipment from your stockpile to $name (land neighbours in ${io.cwmobile.economy.EcoRules.SHIP_DAYS_LAND.toInt()} days, others by sea with convoys).",
                run = { LendLeasePanel.next = tag; env.open("lendlease"); null }))
        }
        // not simulated
        for ((key, fallback) in listOf("DIPLOMACY_SEND_VOLUNTEERS_TITLE" to "Send volunteers", "DIPLOMACY_SEND_ATTACHE_TITLE" to "Send attache", "" to "Embargo")) {
            val label = if (key.isEmpty()) fallback else lc(key, fallback)
            out.add(Row(label, false, "$label: not simulated in this build (no volunteers or intelligence; trade deals are made in the trade window)."))
        }
        return out
    }

    /** White peace rows under "At war": accept an open offer, or propose one (the AI answers, see CountryAi.acceptsWhitePeace). */
    private fun addPeaceRows(g: GridNode, sim: io.cwmobile.military.WarSim, me: String, tag: String) {
        val offered = sim.peaceOffers.containsKey(tag)
        val e = env.lib.build("diplomacy_action_entry") ?: return
        e.setText("cost", ""); e.hideAll("accept_icon")
        e.setText("name", if (offered) "Accept white peace" else "Propose white peace")
        e.findAll("diplo_actions_entry_bg").forEach { b ->
            (b as? ButtonNode)?.apply {
                onClick = {
                    if (offered) { if (sim.acceptPeaceOffer(me, tag)) env.toast("White peace with ${data.countryName(tag)}") else env.toast("The offer has lapsed") }
                    else { val r = sim.proposeWhitePeace(me, tag); env.toast(r.message) }
                    shownTag = null; refresh()
                }
            }
        }
        e.tooltipProvider = { "\u00a7YWhite peace\u00a7!\n" + (if (offered) "${data.countryName(tag)} has offered to end the war; land taken is handed back." else "Ask ${data.countryName(tag)} to end the war. It accepts when it is losing badly or the war is a stalemate (simplified AI rule).") }
        g.add(e)
    }

    fun showFor(tag: String): Boolean {
        target = tag
        shownTag = null
        return show().also { if (it) refresh() }
    }
}
