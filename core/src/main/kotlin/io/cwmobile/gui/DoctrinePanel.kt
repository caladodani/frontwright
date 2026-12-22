package io.cwmobile.gui

import io.cwmobile.data.TechMod
import java.util.Locale

/**
 * The land doctrine window from interface/doctrines/doctrines_view.gui: the grand doctrine, its four tracks with the sub-doctrine chosen for each,
 * the rewards that unlock as mastery gathers and the milestone of each completed track, all from `common/doctrines`. Doctrines cost army experience
 * (`xp_cost`). Tap the grand doctrine or a track's doctrine to open the list of choices, pick one and press the save button. Effects apply to the stats of
 * every division of the country (see [io.cwmobile.military.LandStatCalc]); tactics (`enable_tactic`) and the doctrine effects that are scripts are not used.
 */
class DoctrinePanel(env: PanelEnv) : GuiPanel(env, "doctrines", "interface/doctrines/doctrines_view.gui", "country_doctrine_view") {
    override val hidden = listOf("folders_grid", "bonus_container", "lock_icon")
    override val scrolling = true

    private val land get() = env.land()
    private val tag get() = session.playerTag
    private var list: GuiNode? = null
    private var listTrack: String? = null   // null = the grand doctrine list
    private var selected: String? = null
    private var seenVersion = -1
    private var seenMastery = -1
    private var dirty = false
    private var shownTag = ""

    override fun build(r: GuiNode) {
        // the tracks are 424 gui units wide each: draw the window smaller so four of them fit a phone screen
        r.rootScale = 0.62f
        r.orient = Anchor.UPPER_LEFT; r.origo = Anchor.UPPER_LEFT; r.x = 0f; r.y = 122f
        r.wDim = Dim(100f, true); r.hDim = Dim(100f, true)
        r.button("close_button")?.onClick = { env.close() }
    }

    override fun hide() { closeList(); super.hide() }

    private fun closeList() { list?.let { removeExtra(it) }; list = null; listTrack = null; selected = null }

    override fun refresh() {
        val r = root ?: return
        dirty = false
        val l = land ?: return
        seenVersion = l.version; seenMastery = l.masteryVersion; shownTag = tag
        val lc = l.country(tag)
        val dd = l.doctrines
        val g = lc.doctrine.grand?.let { dd.grand[it] }
        r.find("no_grand_doctrine_info")?.visible = g == null
        val gd = r.find("grand_doctrine")
        r.hideAll("bonus_text", "bonus_container")
        if (gd != null) {
            gd.setText("grand_doctrine_name", "§H" + (g?.name?.let { lc(it) } ?: "No grand doctrine") + "§!")
            (gd.find("grand_doctrine_icon") as? IconNode)?.let { ic -> g?.icon?.let { s -> if (spriteOk(s)) ic.sprite = s } }
            gd.button("grand_doctrine_button")?.onClick = { openList(null) }
            gd.tooltipProvider = { g?.let { gg -> "§Y${lc(gg.name ?: gg.id)}§!\n" + ModText.lines(gg.mods).joinToString("\n") + "\nTap to change (${gg.xpCost} army experience)" } ?: "Tap to choose a grand doctrine (100 army experience)" }
        }
        // experience and the title
        val xpText = r.find("cw_xp") as? TextNode ?: TextNode("cw_xp").also { t ->
            t.font = "hoi_20bs"; t.orient = Anchor.UPPER_LEFT; t.x = 24f; t.y = 8f; t.maxW = 700f; t.maxH = 30f; t.fixedSize = true; t.wDim = Dim(700f, false)
            r.add(t)
        }
        xpText.markup = "§HLand doctrine§!   Army experience §Y${String.format(Locale.US, "%.0f", lc.xp)}§!"
        val grid = r.find("tracks_grid") as? GridNode
        val box = r.find("tracks_container")
        if (grid != null && box != null) {
            grid.clearItems()
            val tracks = g?.tracks ?: emptyList()
            grid.slotW = 424f; grid.slotH = 764f; grid.maxPerRow = Math.max(1, tracks.size)
            box.wDim = Dim(424f * Math.max(1, tracks.size), false); box.hDim = Dim(764f, false); box.x = -212f * Math.max(1, tracks.size)
            for (track in tracks) {
                val item = env.lib.build("doctrine_track_item") ?: continue
                bindTrack(item, track)
                grid.add(item)
                if (System.getProperty("cw.dumpGui") != null && track == tracks.first()) item.walk { n -> com.badlogic.gdx.Gdx.app.log("CwDump", "track ${n.javaClass.simpleName} ${n.name} x=${n.x} y=${n.y} vis=${n.visible} w=${n.wDim?.v} h=${n.hDim?.v}" + (if (n is TextNode) " text='${n.markup}'" else "")) }
            }
        }
    }

    private fun spriteOk(s: String): Boolean = env.view.ctx.assets.ready && env.view.ctx.assets.db.sprite(s) != null

    private fun bindTrack(item: GuiNode, track: String) {
        val l = land ?: return
        val dd = l.doctrines
        val lc = l.country(tag)
        val tr = dd.tracks[track]
        val pick = lc.doctrine.picks[track]
        val sub = pick?.let { dd.subs[it.sub] }
        item.setText("track_name", "§H" + lc(tr?.name ?: track, track.replace('_', ' ').replaceFirstChar { it.uppercase() }) + "§!")
        (item.find("track_bg_image") as? IconNode)?.let { ic -> tr?.background?.let { s -> if (spriteOk(s)) ic.sprite = s } }
        (item.find("milestone_icon") as? IconNode)?.let { ic -> tr?.icon?.let { s -> if (spriteOk(s)) ic.sprite = s }; ic.frame = if (lc.doctrine.trackDone(dd, track)) 1 else 2 }
        (item.find("milestone_bg_icon") as? IconNode)?.let { ic -> tr?.iconFrame?.let { s -> if (spriteOk(s)) ic.sprite = s } }
        val g = lc.doctrine.grand?.let { dd.grand[it] }
        item.find("milestone")?.tooltipProvider = { g?.let { gg -> val i = gg.tracks.indexOf(track); "§YTrack reward§!\n" + ModText.lines(gg.milestones.getOrNull(i) ?: emptyList()).joinToString("\n") } }
        item.hideAll("bonus_text", "bonus_container", "lock_icon")
        val sd = item.find("sub_doctrine")
        sd?.setText("sub_doctrine_name", if (sub != null) "§H" + lc(sub.name ?: sub.id) + "§!" else "§YChoose a doctrine§!")
        (sd?.find("sub_doctrine_icon") as? IconNode)?.let { ic -> if (sub?.icon != null && spriteOk(sub.icon)) ic.sprite = sub.icon else ic.visible = sub != null }
        sd?.button("sub_doctrine_button")?.onClick = { openList(track) }
        sd?.tooltipProvider = { sub?.let { s -> "§Y${lc(s.name ?: s.id)}§!\n" + ModText.lines(s.mods).joinToString("\n") + "\nTap to change (${s.xpCost} army experience; mastery is lost)" } ?: "Tap to choose a doctrine for this track" }
        // rewards
        val rg = item.find("rewards_grid") as? GridNode
        rg?.clearItems()
        if (sub != null && rg != null) {
            rg.slotW = 72f; rg.slotH = 130f; rg.maxPerRow = 1
            val unlocked = lc.doctrine.unlocked(dd, track)
            var left = pick.mastery
            for ((i, rw) in sub.rewards.withIndex()) {
                val need = rw.mastery ?: dd.rewardMastery
                val e = env.lib.build("reward_item") ?: continue
                val done = i < unlocked
                val cur = left.coerceIn(0.0, need)
                left = Math.max(0.0, left - need)
                (e.find("progress_fill") as? IconNode)?.progress = (if (done) 1.0 else cur / need).toFloat().coerceIn(0f, 1f)
                e.hideAll("mastery_text_bg", "level", "highlight_container", "progress_line")
                e.setText("mastery_text", if (done) "§Gdone§!" else String.format(Locale.US, "%.0f/%.0f", cur, need))
                (e.find("reward_frame") as? IconNode)?.frame = if (done) 1 else 0
                (e.find("reward_level_icon") as? IconNode)?.frame = Math.min(i + 1, 4)
                e.tooltipProvider = { "§Y${lc(rw.id, rw.id.replace('_', ' ').replaceFirstChar { it.uppercase() })}§!\n" + ModText.lines(rw.mods).joinToString("\n") + (if (done) "\n§GUnlocked§!" else "\nNeeds ${need.toInt()} mastery") }
                rg.add(e)
            }
        }
        // mastery numbers (the game's own box did not draw its text here, so a plain label sits under the doctrine button)
        item.find("mastery_text_container")?.visible = false
        if (sub != null && sd != null) {
            val total = sub.rewards.sumOf { it.mastery ?: dd.rewardMastery }
            val t = TextNode("cw_mastery")
            t.font = "hoi_16mbs"; t.orient = Anchor.CENTER; t.origo = Anchor.UPPER_LEFT; t.x = -100f; t.y = 18f; t.maxW = 200f; t.maxH = 20f; t.fixedSize = true; t.align = 1; t.wDim = Dim(200f, false)
            t.markup = String.format(Locale.US, "Mastery %.0f / %.0f", Math.min(pick.mastery, total), total)
            sd.add(t)
        }
    }

    // ------------------------------------------------------------------ the list of choices

    private fun openList(track: String?) {
        val l = land ?: return
        closeList()
        val w = env.lib.build("doctrine_selection_list") ?: return
        w.hideAll("details_button", "details_enabled_icon")
        w.orient = Anchor.CENTER; w.origo = Anchor.CENTER; w.x = 0f; w.y = 0f
        listTrack = track
        val dd = l.doctrines
        val lc = l.country(tag)
        val g = lc.doctrine.grand?.let { dd.grand[it] }
        w.setText("title_text", "§H" + (if (track == null) "Grand doctrine" else lc(dd.tracks[track]?.name ?: track, track)) + "§!")
        val grid = w.find("doctrines_grid") as? GridNode
        grid?.clearItems()
        grid?.slotW = 250f; grid?.slotH = 75f; grid?.maxPerRow = 2
        data class Option(val id: String, val name: String, val icon: String?, val cost: Int, val mods: List<TechMod>, val desc: String?)
        val options: List<Option> = if (track == null) dd.grand.values.map { Option(it.id, it.name ?: it.id, it.icon, it.xpCost, it.mods, it.description) }
        else dd.subsOf(track).filter { g == null || track in g.tracks }.map { Option(it.id, it.name ?: it.id, it.icon, it.xpCost, it.mods + (it.rewards.firstOrNull()?.mods ?: emptyList()), it.description) }
        val current = if (track == null) lc.doctrine.grand else lc.doctrine.picks[track]?.sub
        selected = current
        val items = ArrayList<Pair<String, GuiNode>>()
        fun describe(o: Option) {
            w.setText("description_text", ("§Y" + lc(o.name) + "§!\n" + ModText.lines(o.mods, 5).joinToString("\n")))
        }
        for (o in options) {
            val e = env.lib.build("doctrine_list_item") ?: continue
            e.hideAll("extra_advisor_window", "main_advisor_window")
            e.setText("doctrine_name", lc(o.name))
            e.setText("xp_cost_text", (if (o.id == current) "§G" else if (lc.xp + 1e-9 < o.cost) "§R" else "") + "${o.cost} XP" + (if (o.id == current || lc.xp + 1e-9 < o.cost) "§!" else ""))
            (e.find("doctrine_icon") as? IconNode)?.let { ic -> o.icon?.let { s -> if (spriteOk(s)) ic.sprite = s } }
            val sel = e.button("selected_frame")
            sel?.visible = o.id == current
            e.button("select_button")?.onClick = {
                selected = o.id
                for ((id, node) in items) node.button("selected_frame")?.visible = id == o.id
                describe(o)
            }
            e.tooltipProvider = { "§Y${lc(o.name)}§!\n" + ModText.lines(o.mods).joinToString("\n") }
            items.add(o.id to e)
            grid?.add(e)
        }
        options.firstOrNull { it.id == current }?.let { describe(it) } ?: w.setText("description_text", "Choose a doctrine from the list, then press Save. It costs army experience.")
        w.button("close_button")?.onClick = { closeList() }
        w.button("unlock_button")?.onClick = {
            val s = selected
            if (s == null) env.toast("Choose a doctrine first")
            else {
                val err = if (track == null) land?.pickGrand(tag, s) else land?.pickSub(tag, track, s)
                if (err != null) env.toast(err) else { closeList(); dirty = true }
            }
        }
        list = w
        addExtra(w)
        w.visible = true
    }

    private var debugDone = System.getProperty("cw.doctrine") == null

    override fun tick(delta: Float) {
        val l = land ?: return
        if (!debugDone && root?.visible == true && l.country(tag).doctrine.grand != null) { debugDone = true; System.getProperty("cw.doctrine").let { d -> if (d == "grand") openList(null) else if (d.startsWith("list:")) openList(d.substring(5)) } }
        if (dirty || l.version != seenVersion || l.masteryVersion != seenMastery || shownTag != tag) refresh()
    }
}
