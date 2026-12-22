package io.cwmobile.gui

import io.cwmobile.data.GameData
import io.cwmobile.flow.Alert
import io.cwmobile.flow.AlertCategory

/**
 * The alert icons under the top bar, built from the game's own `interface/alerts.gui` (`global_alerticon_window`: the icon strip
 * `GFX_global_alert_icons` of interface/alerts.gfx and the red / yellow glow of the category). The PC lays them out in rows from
 * `alerticon_startposition` with `alerticon_offset` steps; a phone has less room, so the rows here start at the left edge below the
 * top bar. The count of each alert is drawn on a badge (the PC shows the count only in the tooltip). Tapping an icon runs [onTap].
 */
class AlertsBar(
    private val view: GuiView,
    private val lib: GuiLibrary,
    private val data: GameData,
) {
    /** Called when an icon is tapped. */
    var onTap: (Alert) -> Unit = {}
    val available: Boolean
    private val root = ContainerNode("container", "alerts_bar")
    private var signature = ""
    private var shown: List<Alert> = emptyList()

    init {
        available = lib.loadFile("interface/alerts.gui") && lib.build("global_alerticon_window") != null
        root.orient = Anchor.UPPER_LEFT
        root.x = 6f
        root.y = 50f
        root.wDim = Dim(0f, false); root.hDim = Dim(0f, false)
        root.alwaysTransparent = true
        if (available) view.add(root)
    }

    /** Alerts currently on the bar (for tests of the screen and the debug log). */
    val alerts: List<Alert> get() = shown

    fun setVisible(v: Boolean) { root.visible = v && available }

    /** Keep the bar under the top bar (its height depends on the screen). Call every frame; cheap. */
    fun place() {
        val scale = view.ctx.scale
        val bottom = view.bottomPx("background")
        if (bottom > 0f && scale > 0f) root.y = bottom / scale + 4f
    }

    /** Rebuild the icons when the set of alerts (or a count) changed. */
    fun update(list: List<Alert>) {
        if (!available) return
        val sig = list.joinToString("|") { it.signature }
        if (sig == signature) return
        signature = sig
        shown = list
        root.children.clear()
        var i = 0
        for (a in list) {
            val w = lib.build("global_alerticon_window") ?: continue
            w.x = (i % PER_ROW) * STEP_X
            w.y = (i / PER_ROW) * STEP_Y
            w.findAll("red_alert_glow").forEach { it.visible = a.category == AlertCategory.HIGH }
            w.findAll("yellow_alert_glow").forEach { it.visible = a.category == AlertCategory.MEDIUM }
            w.button("icon")?.let { b ->
                b.frameOverride = a.id.frame
                b.onClick = { onTap(a) }
                b.tooltipProvider = { tip(a) }
            }
            if (a.count > 1) {
                val bg = IconNode("count_bg").apply { sprite = "GFX_topbar_alert_bg"; frame = 1; x = 24f; y = 22f; alwaysTransparent = true }
                val t = TextNode("count").apply {
                    font = "hoi_16mbs"; markup = a.count.toString(); align = 1; x = 22f; y = 22f; maxW = 20f; maxH = 24f; fixedSize = true; alwaysTransparent = true
                }
                w.add(bg); w.add(t)
            }
            root.add(w)
            i++
        }
    }

    /** Tooltip of an alert: the game's own title and description of the alert, the count and the lines of what it is about. */
    fun tip(a: Alert): String {
        val loc = data.localisation
        val base = a.id.locKey
        val titleKey = listOf(base + "_instant", base.uppercase() + "_INSTANT").firstOrNull { loc.has(it) }
        val descKey = listOf(base + "_delayed", base.uppercase() + "_DELAYED").firstOrNull { loc.has(it) }
        val sb = StringBuilder()
        sb.append("§Y").append(titleKey?.let { loc.display(it) } ?: a.id.title).append("§!")
        if (a.count > 1) sb.append("  (").append(a.count).append(")")
        descKey?.let { k -> sb.append("\n").append(fill(loc.display(k), a)) }
        for (l in a.lines.take(8)) sb.append("\n - ").append(l)
        if (a.lines.size > 8) sb.append("\n...")
        return sb.toString()
    }

    /** Fills the `$COUNT|Y$` of the game's alert texts and removes placeholders this engine has no value for. */
    private fun fill(text: String, a: Alert): String {
        // the game's texts end with its right-click hint (ALERT_RIGHTCLICK); alerts cannot be dismissed here, so the hint goes (in whatever language it is written)
        val hint = data.localisation.display("ALERT_RIGHTCLICK", "")
        var t = text.replace(Regex("[$]COUNT[|][^$]*[$]"), a.count.toString()).replace(Regex("[$][A-Z_|0-9%+*.]+[$]"), "")
        if (hint.isNotEmpty()) t = t.replace(hint, "")
        return t.trim()
    }

    companion object {
        const val PER_ROW = 12
        const val STEP_X = 46f
        const val STEP_Y = 42f
    }
}
