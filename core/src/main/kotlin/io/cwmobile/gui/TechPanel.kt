package io.cwmobile.gui

import io.cwmobile.data.TechDef

/** Draws prerequisite lines between tech items (code-drawn rectangles, not game art). */
class TechLinkNode : GuiNode("links", "tech_links") {
    class Link(val from: GuiNode, val to: GuiNode, val horizontal: Boolean, val active: Boolean)
    val links = ArrayList<Link>()
    override fun drawSelf(ctx: GuiContext) {
        for (l in links) {
            val col = if (l.active) 0xD8B060FF.toInt() else 0x6A6A6AFF
            if (l.horizontal) {
                val x1 = l.from.ax + l.from.aw; val y1 = l.from.ay + l.from.ah / 2
                val x2 = l.to.ax; val y2 = l.to.ay + l.to.ah / 2
                val mx = (x1 + x2) / 2
                ctx.fillRect(minOf(x1, mx), y1 - 1f, Math.abs(mx - x1), 2f, col)
                ctx.fillRect(mx - 1f, minOf(y1, y2), 2f, Math.abs(y2 - y1) + 2f, col)
                ctx.fillRect(minOf(mx, x2), y2 - 1f, Math.abs(x2 - mx), 2f, col)
            } else {
                val x1 = l.from.ax + l.from.aw / 2; val y1 = l.from.ay + l.from.ah
                val x2 = l.to.ax + l.to.aw / 2; val y2 = l.to.ay
                val my = (y1 + y2) / 2
                ctx.fillRect(x1 - 1f, minOf(y1, my), 2f, Math.abs(my - y1), col)
                ctx.fillRect(minOf(x1, x2), my - 1f, Math.abs(x2 - x1) + 2f, 2f, col)
                ctx.fillRect(x2 - 1f, minOf(my, y2), 2f, Math.abs(y2 - my), col)
            }
        }
    }
}

/**
 * Research screen: interface/countrytechtreeview.gui with the technology items of common/technologies placed on the
 * folder grids. Read-only: researched techs come from the country history; nothing can be started yet.
 */
class TechPanel(env: PanelEnv) : GuiPanel(env, "tech", "interface/countrytechtreeview.gui", "countrytechtreeview") {
    // the DLC-era folders replace the originals in the tab row
    private val folders = listOf("infantry_folder", "support_folder", "nsb_armour_folder", "artillery_folder", "mtgnavalfolder", "mtgnavalsupportfolder", "bba_air_techs_folder", "industry_folder", "electronics_folder")
    private val allFolders = folders + listOf("armour_folder", "naval_folder", "air_techs_folder")
    private var selected = "infantry_folder"
    private var researched: Set<String> = emptySet()
    private val populated = HashSet<String>()

    override val scrolling = true
    override val hidden = listOf(
        "unlock_tech_info_window", "technology_info_window", "research_MIO", "armour_folder_tab", "naval_folder_tab", "air_techs_folder_tab",
    )

    override fun build(r: GuiNode) {
        for (f in folders) tabFor(r, f)?.onClick = { select(f) }
        r.walk { n -> if (n.name.startsWith("highlight_") || n.name.startsWith("tutorial")) n.visible = false }
        researched = currentResearched()
        buildSlots(r)
        System.getProperty("cw.techFolder")?.let { if (it in allFolders) selected = it }
        val firstTab = folders.firstNotNullOfOrNull { tabFor(r, it) }
        for (f in allFolders) (r.find(f) as? ScrollContainerNode)?.clipBelow = firstTab
        select(selected)
        // debug: cw.techScroll=x,y pans the open folder (for screenshots of the far end of a tree)
        System.getProperty("cw.techScroll")?.split(',')?.mapNotNull { it.trim().toFloatOrNull() }?.takeIf { it.size == 2 }?.let { (dx, dy) ->
            (r.find(selected) as? ScrollContainerNode)?.let { sc -> sc.contentW = 4000f; sc.contentH = 4000f; sc.scrollBy(dx, dy) }
        }
    }

    private fun tabFor(r: GuiNode, folder: String): ButtonNode? {
        val base = folder.removeSuffix("_folder").removeSuffix("folder")
        return (r.find(base + "_folder_tab") ?: r.find(base + "folder_tab") ?: r.find(folder + "_tab")) as? ButtonNode
    }

    private fun select(folder: String) {
        val r = root ?: return
        selected = folder
        for (f in allFolders) r.find(f)?.visible = (f == folder)
        for (f in folders) tabFor(r, f)?.frameOverride = if (f == folder) 1 else 0
        if (r.find(folder) != null && populated.add(folder)) populate(r, folder)
    }

    override fun refresh() {
        val now = try { currentResearched() } catch (_: Throwable) { emptySet() }
        val key = slotKey()
        seenVersion = env.economy()?.version ?: -1
        if (now != researched || key != lastSlotKey) {
            lastSlotKey = key
            researched = now
            val r = root ?: return
            for (f in allFolders) r.find(f)?.find("techtree_stripes")?.children?.removeAll { it is TechLinkNode || it.name.startsWith("tech_item_") }
            populated.clear()
            select(selected)
        }
        fillSlots()
        updateProgressLabels()
    }

    private var seenVersion = -1
    private var lastSlotKey = ""
    private val itemNodes = HashMap<String, GuiNode>()
    private var slotsGrid: GridNode? = null

    override fun tick(delta: Float) {
        val sim = env.economy() ?: return
        if (sim.version != seenVersion) refresh()
    }

    /** Technologies the player has: the economy simulation when it runs, else the country start data. */
    private fun currentResearched(): Set<String> =
        env.economy()?.eco(session.playerTag)?.researched ?: Techs2.researched(data, session)

    private fun slotKey(): String = env.economy()?.eco(session.playerTag)?.slots?.joinToString(",") { it.tech ?: "-" } ?: ""

    /** Research slots window (interface/countrytechnologyview.gui) docked at the right edge. */
    private fun buildSlots(r: GuiNode) {
        if (!env.lib.loadFile("interface/countrytechnologyview.gui")) return
        val w = env.lib.build("countrytechnologyview") ?: return
        w.hideAll("tabs", "facilities", "research_win_top", "production_header_bg", "close_button")
        w.orient = Anchor.UPPER_RIGHT; w.origo = Anchor.UPPER_RIGHT; w.x = -4f; w.y = 96f
        w.hDim = Dim(680f, false)
        w.find("research_slots")?.let { it.y = 40f }
        w.find("slots_window")?.let { it.y = 0f }
        slotsGrid = w.find("research_slots_grid") as? GridNode
        slotsGrid?.let { it.slotW = 500f; it.slotH = 100f; it.maxPerRow = 1 }
        r.add(w)
    }

    private fun fillSlots() {
        val g = slotsGrid ?: return
        val sim = env.economy() ?: return
        val e = sim.eco(session.playerTag) ?: return
        g.clearItems()
        for ((i, s) in e.slots.withIndex()) {
            val en = env.lib.build("research_slot_entry") ?: continue
            en.hideAll("empty_research_slot_glow", "designer", "equipment", "carrier_fighter")
            val id = s.tech
            if (id == null) {
                en.setText("title", "Empty slot")
                en.setText("year", "saved ${s.saved.toInt()} points")
                en.setText("eta", "")
                en.icon("research_progressbar")?.progress = 0f
                en.icon("technology")?.visible = false
            } else {
                val cost = sim.techCost(id)
                en.setText("title", techName(id))
                en.setText("year", "${s.progress.toInt()} / ${cost.toInt()} points")
                en.setText("eta", "${Math.ceil(cost - s.progress).toInt()} days")
                en.icon("research_progressbar")?.progress = (s.progress / cost).toFloat().coerceIn(0f, 1f)
                en.icon("technology")?.let { ic -> val sp = "GFX_${id}_medium"; if (env.view.ctx.assets.ready && env.view.ctx.assets.db.sprite(sp) != null) ic.sprite = sp }
                en.tooltipProvider = { "Tap to cancel research (progress up to ${sim.defs.researchSaved.toInt()} points is kept)" }
                (en as? ContainerNode)?.onClick = { sim.cancelResearch(session.playerTag, i) }
            }
            g.add(en)
        }
    }

    private fun updateProgressLabels() {
        val sim = env.economy() ?: return
        val e = sim.eco(session.playerTag) ?: return
        for (s in e.slots) {
            val id = s.tech ?: continue
            val n = itemNodes[id] ?: continue
            val pct = (s.progress / sim.techCost(id) * 100).toInt()
            n.setText("Name", techName(id) + "  " + pct + "%")
        }
    }

    private fun stateOf(t: TechDef): Int {
        if (t.id in researched) return 2
        val parentsOk = t.parents.isEmpty() || t.parents.any { it in researched }
        val depsOk = t.dependencies.all { it in researched }
        return if (parentsOk && depsOk) 1 else 0
    }

    private fun populate(r: GuiNode, folder: String) {
        val fw = r.find(folder) ?: return
        val stripes = fw.find("techtree_stripes") ?: fw
        val techs = data.techs.values.filter { it.folder == folder }
        if (techs.isEmpty()) return
        val itemWin = listOf("techtree_${folder}_item", "techtree_${folder.removeSuffix("_folder")}_folder_item", "techtree_${folder}_small_item", "techtree_infantry_folder_item")
            .firstOrNull { env.lib.has(it) } ?: return
        // axis fit from the year captions of this folder: caption position = a + b * gridUnit(year)
        val unitOfYear = techs.groupBy { it.startYear }.mapValues { e -> e.value.map { it.y }.sorted()[e.value.size / 2] }
        val pts = ArrayList<Triple<Float, Float, Float>>() // unit, x, y
        val labels = ArrayList<Pair<TextNode, Float>>()
        stripes.walk { n ->
            if (n is TextNode) {
                val yr = n.markup.trim().toIntOrNull()
                if (yr != null && yr in 1900..1960) unitOfYear[yr]?.let { pts.add(Triple(it.toFloat(), n.x, n.y)); labels.add(n to it.toFloat()) }
            }
        }
        val horizontal = pts.isEmpty() || (pts.maxOf { it.second } - pts.minOf { it.second }) > (pts.maxOf { it.third } - pts.minOf { it.third })
        var a = 130f; var b = 70f
        if (pts.size >= 2) {
            val us = pts.map { it.first }; val ps = pts.map { if (horizontal) it.second else it.third }
            val mu = us.average().toFloat(); val mp = ps.average().toFloat()
            val den = us.sumOf { ((it - mu) * (it - mu)).toDouble() }.toFloat()
            if (den > 0f) { b = us.indices.sumOf { ((us[it] - mu) * (ps[it] - mp)).toDouble() }.toFloat() / den; a = mp - b * mu }
        }
        val proto = env.lib.build(itemWin) ?: return
        val iw = proto.wDim?.v ?: 183f
        val ih = proto.hDim?.v ?: 84f
        // the game's year spacing is tighter than the item width on this layout; widen it so items never overlap
        val minPitch = ((if (horizontal) iw else ih) + 10f) / 2f
        if (b < minPitch) {
            val b0 = b
            b = minPitch
            // move EVERY year caption with the stretch (also the years no tech starts in), otherwise they end up out of order
            stripes.walk { n ->
                if (n is TextNode && (n.markup.trim().toIntOrNull() ?: 0) in 1900..1960) {
                    val p0 = if (horizontal) n.x else n.y
                    val u = (p0 - a) / b0
                    val p1 = p0 + (b - b0) * u
                    if (horizontal) n.x = p1 else n.y = p1
                }
            }
        }
        val items = HashMap<String, GuiNode>()
        val minX = techs.minOf { it.x }
        val smallWin = listOf("techtree_${folder}_small_item", "techtree_${folder.removeSuffix("_folder")}_folder_small_item").firstOrNull { env.lib.has(it) }
        val xs = techs.groupBy { it.y }.mapValues { e -> e.value.map { it.x }.toSet() }
        // items are placed on half-item columns; where a window design has no small variant (industry, electronics) and
        // neighbouring columns are both used in a row they would overlap, so the column pitch becomes a full item
        val crowded = smallWin == null && techs.any { t -> xs[t.y]!!.let { (t.x - 1) in it || (t.x + 1) in it } }
        val unit = if (horizontal) ih + 2f else if (crowded) iw + 6f else iw / 2f
        for (t in techs) {
            // neighbouring grid columns in the same row only fit if both entries use the small (icon only) item
            val small = smallWin != null && xs[t.y]!!.let { (t.x - 1) in it || (t.x + 1) in it }
            val n = env.lib.build(if (small) smallWin!! else itemWin) ?: continue
            val along = a + b * t.y
            val across = 100f + (t.x - minOf(0, minX)) * unit
            n.orient = Anchor.UPPER_LEFT; n.origo = Anchor.UPPER_LEFT
            if (horizontal) { n.x = along - 56f; n.y = across - 7f } else { n.x = across - 56f + 10f; n.y = along - 7f + 30f }
            bind(n, t)
            stripes.add(n)
            items[t.id] = n
            itemNodes[t.id] = n
        }
        val ln = TechLinkNode()
        for (t in techs) for (p in t.parents) {
            val from = items[p] ?: continue
            val to = items[t.id] ?: continue
            ln.links.add(TechLinkNode.Link(from, to, horizontal, p in researched))
        }
        // links go underneath the items
        ln.parent = stripes; stripes.children.add(0, ln)
        // make sure the stripes cover every item (the panel scrolls over it)
        val maxX = techs.maxOf { items[it.id]!!.x } + iw + 40f
        val maxY = techs.maxOf { items[it.id]!!.y } + ih + 40f
        if ((stripes.wDim?.v ?: 0f) < maxX) stripes.wDim = Dim(maxX, false)
        if ((stripes.hDim?.v ?: 0f) < maxY) stripes.hDim = Dim(maxY, false)
    }

    /** Localised name; a few techs have no localisation in the install, so those get a readable name made from the id. */
    private fun techName(id: String): String {
        if (loc.has(id)) return lc(id)
        return id.removePrefix("tech_").split('_').filter { it.isNotEmpty() }.joinToString(" ") { it.replaceFirstChar { c -> c.uppercase() } }
    }

    private fun bind(n: GuiNode, t: TechDef) {
        val st = stateOf(t)
        (n as? ContainerNode)?.background = when (st) { 2 -> "GFX_technology_researched_item_bg"; 1 -> "GFX_technology_available_item_bg"; else -> "GFX_technology_unavailable_item_bg" }
        // some folder designs (industry, electronics) have no name label at all; add one next to the icon
        if (n.find("Name") == null && n is ContainerNode) {
            val tn = TextNode("Name")
            tn.font = "hoi_16mbs"; tn.x = 68f; tn.y = 8f
            tn.wDim = Dim((n.wDim?.v ?: 204f) - 76f, false); tn.hDim = Dim((n.hDim?.v ?: 72f) - 12f, false)
            tn.maxW = (n.wDim?.v ?: 204f) - 76f; tn.maxH = (n.hDim?.v ?: 72f) - 12f
            tn.wrap = true; tn.fixedSize = true
            tn.alwaysTransparent = true
            n.add(tn)
        }
        n.setText("Name", techName(t.id))
        n.hideAll("bonus", "bonus_icon", "special_project_specialization_list", "sub_technology_slot_0", "sub_technology_slot_1", "sub_technology_slot_2", "sub_technology_slot_3", "sub_technology_slot_4")
        n.icon("Icon")?.let { ic ->
            val s = "GFX_${t.id}_medium"
            if (env.view.ctx.assets.ready && env.view.ctx.assets.db.sprite(s) != null) ic.sprite = s
        }
        n.walk { c -> if (c !== n && c is IconNode) c.alwaysTransparent = true }
        val tip = {
            val sb = StringBuilder("§Y").append(lc(t.id)).append("§!\n")
            val desc = lc(t.id + "_desc", "")
            if (desc.isNotEmpty() && desc != t.id + "_desc") sb.append(desc).append("\n\n")
            sb.append("Year: ").append(t.startYear).append('\n')
            val sim = env.economy()
            sb.append("Research cost: ").append(sim?.techCost(t.id)?.toInt() ?: (t.cost * 110).toInt()).append(" points\n")
            sb.append(when (st) { 2 -> "§GResearched§!"; 1 -> "§YAvailable§! (tap to research)"; else -> "§RRequires earlier technology§!" })
            if (t.equipments.isNotEmpty()) sb.append("\nUnlocks: ").append(t.equipments.joinToString(", ") { lc(it) })
            sb.toString()
        }
        n.tooltipProvider = tip
        if (n is ContainerNode) n.onClick = {
            val sim = env.economy()
            if (st == 1 && sim != null && sim.eco(session.playerTag) != null) {
                val slot = sim.startResearch(session.playerTag, t.id)
                if (slot >= 0) env.toast("Researching ${techName(t.id)} (slot ${slot + 1}, ${sim.techCost(t.id).toInt()} points)") else env.toast("${techName(t.id)}: ${sim.lastError}")
            } else env.view.showTipAt(tip(), n.ax, n.ay, n.aw, n.ah)
        }
    }
}

/** Glue between the tech panel and the game session: the techs the player country starts with. */
object Techs2 {
    fun researched(data: io.cwmobile.data.GameData, session: io.cwmobile.game.GameSession): Set<String> {
        val start = data.countryStart(session.playerTag, session.gameDate()) ?: return emptySet()
        return io.cwmobile.data.Techs.researched(start, session.gameDate())
    }
}
