package io.cwmobile.gui

import io.cwmobile.military.Army
import io.cwmobile.military.Commander
import java.util.Locale

/**
 * The officer corps: the generals and field marshals of the player's country from `common/characters` (recruited by the history files, hidden ones
 * appear when their `visible` condition holds), shown with the game's own `armyleaderwindow` / `armyleaderentry` from interface/unitleaderwindow.gui:
 * portrait, name, level, attack / defence / planning / logistics skill, traits and the army they lead. Pick an army from the strip under the header, then
 * tap a commander to put him in charge ("Unassign" clears it). Army groups sit in the same strip: tap a field marshal to put him over a group
 * (his skill modifiers and traits then reach its armies at `FIELD_MARSHAL_ARMY_BONUS_RATIO`, up to `FIELD_MARSHAL_ARMIES_CAP` armies). A commander's attack and defence skill add `offence` and `defence` (from
 * `common/unit_leader` skill tables) to every division of his army in battle. A button opens the doctrine window.
 */
class CommandersPanel(env: PanelEnv) : GuiPanel(env, "officers", "interface/unitleaderwindow.gui", "armyleaderwindow") {
    override val hidden = listOf("new_leader_button", "show_divisional_commanders_button", "show_assigned", "show_assigned_text", "leader_view_search", "sort_advisor", "sort_capacity")

    private val land get() = env.land()
    private val tag get() = session.playerTag
    private var armyId = 0
    /** Army group chosen in the strip (0 = an army is chosen): tapping a field marshal puts him in charge of the group. */
    private var groupId = 0
    private var sort = "skills"
    private var seenVersion = -1
    private var seenBook = -1
    private var dirty = false
    private var armyStrip: ListNode? = null
    private var armyLabel: TextNode? = null
    private var shownTag = ""

    override fun build(r: GuiNode) {
        r.orient = Anchor.CENTER_UP; r.origo = Anchor.CENTER_UP; r.x = 0f; r.y = 80f
        r.button("close_button")?.onClick = { env.close() }
        r.button("sort_name")?.onClick = { sort = "name"; dirty = true }
        r.button("sort_skills")?.onClick = { sort = "skills"; dirty = true }
        r.button("sort_attack_skill")?.onClick = { sort = "attack"; dirty = true }
        r.button("sort_defense_skill")?.onClick = { sort = "defense"; dirty = true }
        r.button("sort_planning_skill")?.onClick = { sort = "planning"; dirty = true }
        r.button("sort_supply_skill")?.onClick = { sort = "logistics"; dirty = true }
        r.setText("header_text", "§HArmy commanders§!")
        // the leaders list starts lower: an army strip and a status line sit between the sort buttons and the list
        r.find("leaders")?.let { it.y = 104f; it.hDim = Dim(430f, false) }
        val strip = ListNode("list", "cw_army_strip")
        strip.horizontal = true; strip.spacing = 4f
        strip.x = 14f; strip.y = 66f; strip.wDim = Dim(520f, false); strip.hDim = Dim(34f, false)
        r.add(strip); armyStrip = strip
        val lab = TextNode("cw_army_label")
        lab.font = "hoi_16mbs"; lab.x = 16f; lab.y = 540f; lab.maxW = 520f; lab.maxH = 22f; lab.fixedSize = true; lab.wDim = Dim(520f, false)
        r.add(lab); armyLabel = lab
        r.button("no_leader_button")?.let { b ->
            b.orient = Anchor.LOWER_RIGHT; b.origo = Anchor.LOWER_RIGHT; b.x = -20f; b.y = -6f
            b.onClick = {
                val a = army()
                if (a == null) env.toast("Choose an army first") else { land?.assign(a, null); env.toast("${a.name} has no commander now"); dirty = true }
            }
        }
        // a button for the doctrine window, where the new_leader_button sat
        val d = ButtonNode("cw_doctrines")
        d.sprite = "GFX_button_261x34"; d.font = "hoi_18mbs"; d.textMarkup = "Doctrines"
        d.orient = Anchor.LOWER_LEFT; d.origo = Anchor.LOWER_LEFT; d.x = 20f; d.y = -6f
        d.wDim = Dim(190f, false); d.hDim = Dim(34f, false)
        d.onClick = { env.open("doctrines") }
        r.add(d)
    }

    private fun armies(): List<Army> = env.war()?.armies?.book?.of(tag)?.sortedBy { it.id } ?: emptyList()
    private fun army(): Army? = armies().firstOrNull { it.id == armyId } ?: armies().firstOrNull()

    private fun name(c: Commander) = lc(c.def.nameKey, c.def.nameKey.substringAfter('_').replace('_', ' '))

    override fun refresh() {
        val r = root ?: return
        dirty = false
        val l = land
        val book = env.war()?.armies?.book
        if (l == null) { armyLabel?.setText("The army is still loading"); return }
        seenVersion = l.version; seenBook = book?.version ?: -1; shownTag = tag
        val list = armies()
        if (armyId == 0 || list.none { it.id == armyId }) armyId = list.firstOrNull()?.id ?: 0
        // army strip
        armyStrip?.let { st ->
            st.children.clear()
            for (a in list) {
                val b = ButtonNode("cw_army_${a.id}")
                b.sprite = "GFX_button_123x34"; b.font = "hoi_16mbs"
                b.textMarkup = (if (a.id == armyId) "§Y" else "") + a.name + (if (a.id == armyId) "§!" else "")
                b.wDim = Dim(123f, false); b.hDim = Dim(34f, false)
                b.checkbox = false
                val id = a.id
                b.onClick = { armyId = id; groupId = 0; dirty = true }
                st.add(b)
            }
            for (g in book?.groupsOf(tag) ?: emptyList()) {
                val b = ButtonNode("cw_group_${g.id}")
                b.sprite = "GFX_button_123x34"; b.font = "hoi_16mbs"
                b.textMarkup = (if (g.id == groupId) "§Y" else "§g") + g.name.replace("Army Group", "Group") + (if (g.id == groupId) "§!" else "§!")
                b.wDim = Dim(123f, false); b.hDim = Dim(34f, false)
                b.checkbox = false
                val id = g.id
                b.onClick = { groupId = id; dirty = true }
                st.add(b)
            }
        }
        val a = army()
        val grp = book?.groups?.get(groupId)?.takeIf { it.owner == tag }
        if (grp == null) groupId = 0
        val xp = l.country(tag).xp
        r.setText("header_text", "§HArmy commanders§!   Army XP ${xp.toInt()}")
        armyLabel?.setText(if (grp != null) {
            val lead = grp.leader?.let { l.country(tag).commanders[it] }
            "Tap a §Yfield marshal§! to command §Y${grp.name}§! (${grp.armies.size} armies, up to ${lead?.let { l.groupCap(it) } ?: l.ld.fieldMarshalArmiesCap} get his bonuses). Now: " + (lead?.let { name(it) } ?: "none")
        } else if (a == null) "§RYou have no army yet: select divisions on the map and press Create army.§!" else {
            val lead = a.leader?.let { l.country(tag).commanders[it] }
            "Tap a commander to lead §Y${a.name}§! (${a.divisions.size} divisions). Now: " + (lead?.let { name(it) } ?: "none")
        })
        // rows
        val grid = r.find("leaders_grid") as? GridNode ?: return
        grid.clearItems()
        grid.slotW = 510f; grid.slotH = 98f; grid.maxPerRow = 1; grid.scrollable = true
        grid.wDim = Dim(524f, false); grid.hDim = Dim(426f, false)
        val all = l.commandersOf(tag)
        val sorted = when (sort) {
            "name" -> all.sortedBy { name(it) }
            "attack" -> all.sortedByDescending { l.skill(it, 0) }
            "defense" -> all.sortedByDescending { l.skill(it, 1) }
            "planning" -> all.sortedByDescending { l.skill(it, 2) }
            "logistics" -> all.sortedByDescending { l.skill(it, 3) }
            else -> all.sortedByDescending { it.level * 100 + it.role.length }  // level first, field marshals before corps commanders
        }
        val book2 = book
        for (c in sorted) {
            val e = env.lib.build("armyleaderentry") ?: continue
            e.hideAll("clip_icon", "army_hq_icon", "leader_enroute", "generate_advisor_button", "advisor_role_icon", "advisor_role_traits_icon", "promote_btn", "traits_btn", "medal_collection", "country_flag", "faction_commander", "skill_tooltip_icon")
            e.setText("title", if (c.role == "field_marshal") "Field Marshal" else "General")
            e.setText("name", name(c))
            e.setText("skill", "${c.level}")
            val sc = e.find("skill_container")
            sc?.setText("leader_stat_attack", "${l.skill(c, 0)}"); sc?.setText("leader_stat_defense", "${l.skill(c, 1)}")
            sc?.setText("leader_stat_planning", "${l.skill(c, 2)}"); sc?.setText("leader_stat_logistics", "${l.skill(c, 3)}")
            val led = book2?.armies?.get(c.army)?.takeIf { it.owner == tag && it.leader == c.id }
            val ledGroup = book2?.groups?.get(c.group)?.takeIf { it.owner == tag && it.leader == c.id }
            e.setText("divisions_count", if (led != null) "§Y${led.name}§!" else if (ledGroup != null) "§Y${ledGroup.name}§!" else "free")
            e.button("leader_button")?.let { b ->
                portrait(c)?.let { s -> b.sprite = s }
                b.onClick = { assign(c) }
            }
            // traits as text (the game's trait icons are not wired)
            val traits = c.def.traits.joinToString(", ") { lc(it, it.replace('_', ' ')) }
            if (traits.isNotEmpty()) {
                val t = TextNode("cw_traits")
                t.font = "hoi_16mbs"; t.x = 128f; t.y = 56f; t.maxW = 370f; t.maxH = 36f; t.wrap = true; t.fixedSize = true; t.wDim = Dim(370f, false)
                t.markup = "§g$traits§!"
                e.add(t)
            }
            e.tooltipProvider = { tip(c) }
            e.find("Background")?.onClick = { assign(c) }
            e.onClick = { assign(c) }
            grid.add(e)
        }
        if (sorted.isEmpty()) armyLabel?.setText("No commanders are available to this country.")
    }

    private fun tip(c: Commander): String {
        val l = land ?: return ""
        val sk = l.commanders.skills
        val (att, def) = l.leaderMods(c, null)
        return "§Y${name(c)}§!\n" + String.format(Locale.US, "Level %d (%.0f experience)\nAttack %d: +%.1f%% attack\nDefence %d: +%.1f%% defence\nPlanning %d   Logistics %d\n", c.level, c.xp, l.skill(c, 0), att * 100, l.skill(c, 1), def * 100, l.skill(c, 2), l.skill(c, 3)) +
            c.def.traits.joinToString("\n") { "• " + lc(it, it.replace('_', ' ')) } + (if (c.def.legacyId != null) "" else "")
    }

    private fun portrait(c: Commander): String? {
        val db = env.view.ctx.assets.db
        if (!env.view.ctx.assets.ready) return null
        return listOfNotNull(c.def.portraitLarge, c.def.portraitSmall, "GFX_portrait_unknown").firstOrNull { db.sprite(it) != null }
    }

    private fun assign(c: Commander) {
        val l = land ?: return
        val grp = env.war()?.armies?.book?.groups?.get(groupId)?.takeIf { it.owner == tag }
        if (grp != null) {
            if (grp.leader == c.id) { l.assignGroup(grp, null); env.toast("${name(c)} no longer commands ${grp.name}") }
            else l.assignGroup(grp, c)?.let { env.toast(it) } ?: env.toast("${name(c)} now commands ${grp.name}")
            dirty = true
            return
        }
        val a = army() ?: return env.toast("Create an army first (select divisions on the map, then Create army)")
        if (a.leader == c.id) { l.assign(a, null); env.toast("${name(c)} no longer leads ${a.name}") }
        else { l.assign(a, c); env.toast("${name(c)} now leads ${a.name}") }
        dirty = true
    }

    override fun tick(delta: Float) {
        val l = land ?: return
        val b = env.war()?.armies?.book?.version ?: -1
        if (dirty || l.version != seenVersion || b != seenBook || shownTag != tag) refresh()
    }
}
