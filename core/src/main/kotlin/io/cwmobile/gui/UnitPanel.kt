package io.cwmobile.gui

import io.cwmobile.map.UnitLayer
import io.cwmobile.military.Division
import java.util.Locale

/**
 * Info panel for the divisions selected on the map. Each division is a row of the game's own `army_division_view`
 * entry from interface/unitview.gui (counter symbol, name, flag, strength and organisation bars; the PC list is wider
 * and its bars are vertical, so the rows are re-laid out narrow), over the game's tiled window sprite. The numbers below
 * come from [io.cwmobile.military.TemplateStatCalculator], which is approximate (see its comments), not the PC tooltip.
 * Orders are shown from the order manager (destination and rough days left, a simplification of the PC's movement rules).
 */
class UnitPanel(private val view: GuiView, private val lib: GuiLibrary, private val layer: UnitLayer) {
    val available: Boolean = lib.loadFile("interface/unitview.gui") && lib.has("army_division_view")
    private val root = ContainerNode("container", "unit_panel")
    private val title = TextNode("title")
    private val stats = TextNode("stats")
    private val rows = ArrayList<GuiNode>()
    private var shownIds: List<Int> = emptyList()
    private var sinceUpdate = 0f
    private var orderVersion = -1

    init {
        root.background = "GFX_tiled_window"
        root.orient = Anchor.UPPER_LEFT; root.origo = Anchor.UPPER_LEFT
        root.x = 4f; root.y = 64f
        root.wDim = Dim(W, false)
        root.visible = false
        title.font = "hoi_18"; title.x = 14f; title.y = 14f; title.maxW = W - 28f; title.maxH = 22f; title.fixedSize = true
        title.wDim = Dim(W - 28f, false); title.hDim = Dim(22f, false)
        stats.font = "hoi_16mbs"; stats.x = 14f; stats.maxW = W - 28f; stats.wrap = true
        stats.wDim = Dim(W - 28f, false)
        root.add(title); root.add(stats)
        view.add(root)
    }

    val visible: Boolean get() = root.visible

    /** Call every frame; rebuilds the rows when the selection changes and refreshes numbers a few times a second. */
    fun tick(delta: Float) {
        if (!available) return
        val sel = layer.selectedDivisions()
        if (sel.isEmpty()) { root.visible = false; shownIds = emptyList(); return }
        val ids = sel.map { it.id }
        val ov = layer.orderManager?.version ?: 0
        sinceUpdate += delta
        if (ids != shownIds || ov != orderVersion) { shownIds = ids; orderVersion = ov; rebuild(sel); sinceUpdate = 0f }
        else if (sinceUpdate > 0.25f) {
            if (System.getProperty("cw.unitdump") != null) com.badlogic.gdx.Gdx.app.log("CwMobile", "unitpanel root=${root.ax},${root.ay},${root.aw},${root.ah} stats=${stats.ax},${stats.ay},${stats.aw},${stats.ah} y=${stats.y} row=${rows.firstOrNull()?.let { "${it.ax},${it.ay},${it.aw},${it.ah}" }} scale=${view.ctx.scale}")
            sinceUpdate = 0f; update(sel) }
        root.visible = true
    }

    private fun rebuild(sel: List<Division>) {
        for (r in rows) root.children.remove(r)
        rows.clear()
        val shown = sel.take(MAX_ROWS)
        var y = 44f
        for (d in shown) {
            val e = lib.build("army_division_view") ?: break
            for (c in e.children.toList()) if (c.name !in KEEP) c.visible = false
            e.x = 10f; e.y = y
            val name = e.find("unit_name") as? TextNode
            name?.apply { x = 66f; this.y = 2f; maxW = W - 90f; wDim = Dim(W - 90f, false) }
            e.find("btn_bg")?.apply { wDim = Dim(W - 20f, false) }
            e.find("flag")?.let { it.x = 36f; it.y = 8f }
            e.find("unit_icon")?.let { it.x = 0f; it.y = -2f }
            (e.find("bar_org") as? IconNode)?.apply { x = 66f; this.y = 22f; progress = 1f }
            (e.find("bar_str") as? IconNode)?.apply { x = 66f; this.y = 27f; progress = 1f }
            e.find("unitlist_movement_icon")?.let { it.x = W - 52f; it.y = 8f }
            root.add(e)
            rows.add(e)
            y += 36f
        }
        stats.y = y + 4f
        update(sel)
        root.hDim = Dim(y + 4f + STATS_H, false)
    }

    private fun lc(key: String) = view.ctx.formatter?.key(key, view.ctx.locCtx) ?: key

    private fun update(sel: List<Division>) {
        val w = layer.world ?: return
        val om = layer.orderManager
        for ((i, e) in rows.withIndex()) {
            val d = sel.getOrNull(i) ?: continue
            val stats = w.statsOf(d)
            (e.find("unit_name") as? TextNode)?.setText("§H" + d.name.take(34) + "§!")
            (e.find("bar_org") as? IconNode)?.progress = d.organisation.toFloat().coerceIn(0.02f, 1f)
            (e.find("bar_str") as? IconNode)?.progress = d.strength.toFloat().coerceIn(0.02f, 1f)
            (e.find("flag") as? IconNode)?.let { it.flagTag = d.owner }
            (e.find("unit_icon") as? IconNode)?.let { ic ->
                val t = d.template
                val unit = (t.regiments.mapNotNull { w.battalions[it.unit] }.maxByOrNull { b -> b.priority })?.id ?: "infantry"
                val cand = listOf("GFX_unit_${unit}_icon_medium", "GFX_unit_infantry_icon_medium")
                cand.firstOrNull { view.ctx.assets.ready && view.ctx.assets.db.sprite(it) != null }?.let { s -> ic.sprite = s }
            }
            e.find("unitlist_movement_icon")?.visible = om?.isMoving(d.id) == true
        }
        val first = sel.first()
        val st = w.statsOf(first)
        val sb = StringBuilder()
        if (sel.size > 1) sb.append("§H").append(sel.size).append(" divisions§!  (showing the first)\n")
        sb.append("Template: ").append(first.template.name).append('\n')
        sb.append(String.format(Locale.US, "Strength %.0f%%   Organisation %.0f%%\n", first.strength * 100, first.organisation * 100))
        sb.append(String.format(Locale.US, "Soft attack %.0f   Hard attack %.0f\n", st.softAttack, st.hardAttack))
        sb.append(String.format(Locale.US, "Defence %.0f   Breakthrough %.0f\n", st.defense, st.breakthrough))
        sb.append(String.format(Locale.US, "Hit points %.0f   Manpower %d\n", first.hitPoints(st), st.manpower))
        if (st.armor > 0.0 || st.piercing > 0.0) sb.append(String.format(Locale.US, "Armor %.0f   Piercing %.0f   Hardness %.0f%%\n", st.armor, st.piercing, st.hardness * 100))
        val land = w.land
        if (land != null) {
            val b = land.bonusOf(first)
            sb.append(String.format(Locale.US, "Experience §H%s§! %.0f%%", land.levelName(b.level), first.experience * 100))
            if (b.attack + b.defence > 0.0) sb.append(String.format(Locale.US, " atk %+.0f%% def %+.0f%%", b.attack * 100, b.defence * 100))
            if (b.planning > 0.0005) sb.append(String.format(Locale.US, "  planning %+.0f%%", b.planning * 100))
            sb.append('\n')
            val c = b.commander
            if (c == null && first.officer != null) sb.append("Officer ").append(first.officer).append('\n')
            if (c != null) sb.append(String.format(Locale.US, "Commander §H%s§!  level %d  A%d D%d P%d L%d\n", lc(c.def.nameKey), c.level, land.skill(c, 0), land.skill(c, 1), land.skill(c, 2), land.skill(c, 3)))
            val lo = first.loadout
            if (lo != null) {
                val parts = ArrayList<String>()
                val needs = w.needsOf(first.template)
                for ((arch, m) in lo.shares.entries.sortedByDescending { needs[it.key] ?: 0 }) {
                    if (arch == "support_equipment") continue
                    val top = m.entries.maxByOrNull { it.value } ?: continue
                    parts.add(lc(top.key) + (if (m.size > 1) String.format(Locale.US, " %.0f%%", top.value * 100) else ""))
                }
                if (parts.isNotEmpty()) sb.append("Equipment ").append(parts.take(2).joinToString(", ")).append('\n')
            }
            if (first.combatHours > 0) sb.append(String.format(Locale.US, "In combat %d h   casualties %.0f\n", first.combatHours, first.casualties))
        }
        val speed = sel.minOf { w.statsOf(it).speedKmh }
        sb.append(String.format(Locale.US, "Speed %.0f km/h   Width %d\n", speed, st.combatWidth))
        run {
            val grace = layer.supplyGraceHours()
            val worst = sel.maxByOrNull { it.oosHours } ?: first
            val state = if (worst.oosHours > 0.0 && worst.supplyLevel < 0.999) "§ROUT OF SUPPLY§!" else if (worst.oosHours > 0.0) "§Yrecovering§!" else if (worst.supplyLevel < 1.0) "§Ylow§!" else "§Gok§!"
            sb.append(String.format(Locale.US, "Supply %.0f%% %s  stock %.0f/%.0f h  out %.0f h\n", worst.supplyLevel * 100, state, worst.supplyStock, grace, worst.oosHours))
            if (worst.oosHours > 0.0 || worst.supplyPenalty > 0.0) sb.append(String.format(Locale.US, "Penalty %.0f%% (org cap, speed, combat)\n", worst.supplyPenalty * 100)) else sb.append("Penalty none\n")
        }
        val orders = sel.mapNotNull { om?.orders?.get(it.id) }
        val firstOrder = om?.orders?.get(first.id)
        if (firstOrder != null && om != null && firstOrder.progress > 0.0005) {
            val (a, b) = om.between(firstOrder, first)
            val na = layer.provinceName(a); val nb = layer.provinceName(b)
            // province names are state names, so two provinces of one state read as "moving in <state>"
            if (na == nb) sb.append("Location: moving in ").append(na).append('\n')
            else sb.append("Location: between ").append(na).append(" and ").append(nb).append('\n')
        } else sb.append("Location: ").append(layer.provinceName(first.province)).append('\n')
        if (orders.isNotEmpty() && om != null) {
            val o = orders.first()
            val eta = orders.maxOf { om.etaDays(it) }
            sb.append("§GOrder: move to ").append(layer.provinceName(o.destination)).append(String.format(Locale.US, ", about %d days left§!", Math.ceil(eta).toInt()))
        } else if (first.owner != layer.player) sb.append("Not your division: no orders possible")
        else sb.append("No orders. Tap a province of your territory to move.")
        stats.setText(sb.toString())
    }

    companion object {
        const val W = 250f
        const val MAX_ROWS = 4
        /** Room for the nine text lines under the rows, in gui units. */
        const val STATS_H = 19 * 19f + 14f
        private val KEEP = setOf("btn_bg", "unit_name", "unit_icon", "flag", "bar_org", "bar_str", "unitlist_movement_icon")
    }
}
