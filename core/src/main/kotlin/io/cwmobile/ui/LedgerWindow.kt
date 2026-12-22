package io.cwmobile.ui

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Table
import io.cwmobile.data.GameData
import io.cwmobile.flow.CountryRow
import io.cwmobile.flow.LedgerCalc
import io.cwmobile.flow.LedgerSample
import io.cwmobile.flow.MilitaryDetail
import io.cwmobile.flow.RankBy
import io.cwmobile.flow.WarHistory
import io.cwmobile.flow.WarRecord
import io.cwmobile.i18n.Tr
import java.time.LocalDate
import java.util.Locale

/** A line chart drawn from tinted rectangles (original shapes): a grid, one or more series over time, no text (the window labels the axes). */
class LineChart(private val kit: UiKit, private val series: List<Pair<Color, List<Pair<Long, Double>>>>) : Actor() {
    private val white = kit.skin.getRegion("white")
    val minX: Long = series.flatMap { it.second }.minOfOrNull { it.first } ?: 0L
    val maxX: Long = series.flatMap { it.second }.maxOfOrNull { it.first } ?: 1L
    val maxY: Double = Math.max(1.0, series.flatMap { it.second }.maxOfOrNull { it.second } ?: 1.0)

    private fun seg(b: Batch, x1: Float, y1: Float, x2: Float, y2: Float, th: Float) {
        val dx = x2 - x1; val dy = y2 - y1
        val len = Math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (len < 0.01f) return
        b.draw(white, x1, y1 - th / 2f, 0f, th / 2f, len, th, 1f, 1f, Math.toDegrees(Math.atan2(dy.toDouble(), dx.toDouble())).toFloat())
    }

    override fun draw(batch: Batch, parentAlpha: Float) {
        val a = parentAlpha
        batch.setColor(0.05f, 0.07f, 0.1f, 0.9f * a)
        batch.draw(white, x, y, width, height)
        batch.setColor(1f, 1f, 1f, 0.12f * a)
        for (i in 1..3) batch.draw(white, x, y + height * i / 4f, width, 1f)
        val th = Math.max(2f, kit.s * 1.6f)
        val span = Math.max(1L, maxX - minX).toFloat()
        for ((c, pts) in series) {
            batch.setColor(c.r, c.g, c.b, a)
            var px = 0f; var py = 0f; var first = true
            for ((t, v) in pts) {
                val sx = x + (t - minX) / span * width
                val sy = y + (v / maxY).toFloat() * (height - 2f)
                if (!first) seg(batch, px, py, sx, sy, th) else if (pts.size == 1) batch.draw(white, sx - th, sy - th, th * 2, th * 2)
                px = sx; py = sy; first = false
            }
        }
        batch.setColor(1f, 1f, 1f, 1f)
    }
}

/** Everything the ledger reads of the running game. */
class LedgerEnv(
    val data: GameData,
    val player: () -> String,
    val today: () -> LocalDate,
    val rows: () -> List<CountryRow>,
    val detail: () -> MilitaryDetail,
    val samples: () -> List<LedgerSample>,
    val wars: () -> WarHistory,
    /** Equipment display name, lines and research of the player's economy (null while the economy is being built). */
    val economy: () -> io.cwmobile.economy.EconomySim?,
    val conferences: () -> List<io.cwmobile.fx.Conference>,
    val flagOf: (String) -> Texture?,
    val sideNames: (WarRecord) -> Pair<List<String>, List<String>>,
)

/**
 * The ledger: military, production, losses, wars and a history graph of the player's country, with rankings against the other countries,
 * from the engine's own simulation. Original engine UI; the PC's intelligence ledger (`countryintelledger.gui`) shows estimates by intel
 * level and is not reproduced. Labels use the game's own `intel_ledger` texts where one fits.
 */
class LedgerWindow(kit: UiKit, stage: Stage, private val env: LedgerEnv) : ModalWindow(kit, stage, "Ledger", "Close") {
    enum class Tab(val title: String) { MILITARY("Military"), PRODUCTION("Production"), LOSSES("Losses"), WARS("Wars"), HISTORY("History") }

    var tab = Tab.MILITARY
    var rank = RankBy.DIVISIONS
    var metric = 0
    private var rowsCache: List<CountryRow> = emptyList()

    init { maxWidthUnits(820f) }

    fun show(t: Tab) { tab = t; if (isOpen) rebuild() else open() }

    private val loc get() = env.data.localisation
    private fun name(tag: String) = env.data.countryName(tag)
    private fun num(v: Double) = if (v >= 100_000) String.format(Locale.US, "%,.0f", v) else if (v >= 100) String.format(Locale.US, "%.0f", v) else String.format(Locale.US, "%.1f", v)
    private fun pct(v: Double) = String.format(Locale.US, "%.0f%%", v * 100)

    private fun kv(k: String, v: String, color: Color = Color.WHITE) {
        val s = kit.s
        val t = Table()
        t.add(kit.label(k, "small", wrap = false)).left().expandX().padRight(10f * s)
        t.add(FlowWidgets.colored(kit, v, color)).right()
        body.add(t).growX().padBottom(3f * s).row()
    }

    private fun header(text: String) {
        body.add(FlowWidgets.colored(kit, text, kit.gold)).left().padTop(8f * kit.s).padBottom(4f * kit.s).row()
    }

    override fun build() {
        val s = kit.s
        rowsCache = env.rows()
        val tabs = Table()
        for (t in Tab.values()) {
            val b = kit.button(t.title, toggle = true) { tab = t; rebuild() }
            b.isChecked = t == tab
            tabs.add(b).minHeight(kit.touchMin).padRight(4f * s)
        }
        body.add(FlowWidgets.scrollRow(kit, tabs)).growX().minWidth(0f).padBottom(8f * s).row()
        when (tab) {
            Tab.MILITARY -> military()
            Tab.PRODUCTION -> production()
            Tab.LOSSES -> losses()
            Tab.WARS -> wars()
            Tab.HISTORY -> history()
        }
    }

    // ------------------------------------------------------------------ rankings

    private fun rankingButtons(options: List<RankBy>) {
        if (rank !in options) rank = options[0]
        val t = Table()
        for (o in options) {
            val b = kit.button(o.title, toggle = true) { rank = o; rebuild() }
            b.isChecked = o == rank
            t.add(b).minHeight(kit.touchMin).padRight(4f * kit.s)
        }
        body.add(FlowWidgets.scrollRow(kit, t)).growX().minWidth(0f).padBottom(4f * kit.s).row()
    }

    private fun ranking(by: RankBy, n: Int = 10, fmt: (CountryRow) -> String) {
        val me = env.player()
        val (top, myRank) = LedgerCalc.top(rowsCache, by, n, me)
        val s = kit.s
        for (r in top) {
            val place = rowsCache.filter { by.value(it) > by.value(r) }.size + 1
            val row = Table()
            if (r.tag == me) row.background = kit.tint(kit.panelLight)
            row.pad(2f * s, 4f * s, 2f * s, 4f * s)
            row.add(kit.label("$place.", "small")).width(34f * s).left()
            row.add(FlowWidgets.flag { env.flagOf(r.tag) }).size(36f * s, 24f * s).padRight(8f * s)
            row.add(FlowWidgets.colored(kit, kit.safe(name(r.tag)), if (r.tag == me) kit.gold else Color.WHITE)).left().expandX()
            row.add(kit.label(fmt(r))).right()
            body.add(row).growX().padBottom(2f * s).row()
        }
        if (myRank == 0) body.add(kit.label(Tr.t("Your country is not ranked here."), "small")).left().row()
    }

    // ------------------------------------------------------------------ tabs

    private fun military() {
        val me = env.player()
        val mine = rowsCache.firstOrNull { it.tag == me }
        val d = env.detail()
        header(loc.display("ARMY_LEDGER_ARMIES", "Divisions"))
        kv("Divisions", (mine?.divisions ?: 0).toString())
        kv("Average strength", pct(mine?.avgStrength ?: 0.0))
        kv("Average organisation", pct(d.avgOrganisation))
        kv("In battle now", d.inBattle.toString())
        kv("Army experience", num(d.experience))
        kv("Commanders", d.commanders.toString())
        for ((t, n) in d.byTemplate.take(12)) kv(kit.safe(loc.display(t, t)), n.toString())
        if (d.byTemplate.size > 12) kv("...", "+" + (d.byTemplate.size - 12))
        header(loc.display("ARMY_LEDGER_EQUIPMENT", "Stockpile"))
        if (d.stock.isEmpty()) body.add(kit.label("The stockpile is empty.", "small")).left().row()
        for ((e, n) in d.stock.take(14)) kv(kit.safe(loc.display(e, e)), num(n))
        header("Ranking")
        rankingButtons(listOf(RankBy.DIVISIONS, RankBy.MANPOWER, RankBy.TECHS))
        ranking(rank) { r -> when (rank) { RankBy.MANPOWER -> num(r.manpower.toDouble()); RankBy.TECHS -> r.techs.toString(); else -> r.divisions.toString() + "  (" + pct(r.avgStrength) + ")" } }
    }

    private fun production() {
        val me = env.player()
        val mine = rowsCache.firstOrNull { it.tag == me }
        val sim = env.economy()
        val e = sim?.eco(me)
        header("Industry")
        kv("Civilian factories", (mine?.civ ?: 0).toString())
        kv("Military factories", (mine?.mil ?: 0).toString())
        kv("Naval dockyards", (mine?.dock ?: 0).toString())
        if (e != null && sim != null) {
            kv("Free military factories", sim.freeFactories(e).toString())
            kv("Manpower", num(e.manpower))
            header("Production lines")
            if (e.lines.isEmpty()) body.add(kit.label("No production lines.", "small")).left().row()
            for (l in e.lines.take(14)) kv(kit.safe(loc.display(l.equipment, l.equipment)) + "  x" + l.factories, String.format(Locale.US, "%.2f/day, %s made", l.perDay, num(l.made)))
            header("Research")
            for ((i, sl) in e.slots.withIndex()) kv("Slot " + (i + 1), sl.tech?.let { kit.safe(loc.display(it, it)) } ?: "free", if (sl.tech == null) kit.gold else Color.WHITE)
            kv("Technologies researched", e.researched.size.toString())
            header("Resources (per day)")
            val keys = (e.resources.keys + e.imports.keys + e.exports.keys).toSortedSet()
            for (k in keys) {
                val have = e.resources[k] ?: 0.0; val imp = e.imports[k] ?: 0.0; val exp = e.exports[k] ?: 0.0; val use = e.resourceUse[k] ?: 0.0
                kv(kit.safe(loc.display(k, k.replace('_', ' ').replaceFirstChar { it.uppercase() })), String.format(Locale.US, "made %.0f, used %.0f, +%.0f in, -%.0f out", have, use, imp, exp), if ((e.deficit[k] ?: 0.0) >= 1.0) Color(1f, 0.55f, 0.5f, 1f) else Color.WHITE)
            }
        } else body.add(kit.label("The economy is still being built.", "small")).left().row()
        header("Ranking")
        rankingButtons(listOf(RankBy.INDUSTRY, RankBy.STATES))
        ranking(rank) { r -> if (rank == RankBy.STATES) r.states.toString() else "${r.civ}/${r.mil}/${r.dock}" }
    }

    private fun losses() {
        val me = env.player()
        val mine = rowsCache.firstOrNull { it.tag == me }
        val d = env.detail()
        header("Your losses")
        kv("Men lost in battle", num(mine?.casualties ?: 0.0))
        kv("Divisions lost", (mine?.lostDivisions ?: 0).toString())
        kv("Equipment destroyed", num(d.equipLost))
        kv("Equipment returned to the stockpile", num(d.equipReturned))
        note("Casualties are the sum of the men every division of the country lost in battle since the game began. Equipment lost is what battles destroyed; part of it comes back (Combat depth rules).")
        header("Ranking by casualties")
        ranking(RankBy.CASUALTIES) { r -> num(r.casualties) + (if (r.lostDivisions > 0) "  (" + r.lostDivisions + " div. lost)" else "") }
    }

    private fun wars() {
        val me = env.player()
        val h = env.wars()
        val list = h.records.sortedWith(compareByDescending<WarRecord> { it.running }.thenByDescending { it.startDay })
        if (list.isEmpty()) body.add(kit.label("No wars have been fought in this game yet.", "small")).left().row()
        val s = kit.s
        for (r in list.take(30)) {
            val t = Table()
            t.background = kit.tint(kit.panelLight)
            t.pad(6f * s)
            val (a, d) = env.sideNames(r)
            val outcome = h.outcomeFor(r, me)
            val color = when (outcome) { "won" -> Color(0.5f, 0.9f, 0.5f, 1f); "lost" -> Color(1f, 0.5f, 0.45f, 1f); else -> Color.WHITE }
            t.add(FlowWidgets.colored(kit, kit.safe(a.joinToString(", ")) + "  vs  " + kit.safe(d.joinToString(", ")), color, wrap = true)).growX().left().row()
            val start = Tr.date(LocalDate.ofEpochDay(r.startDay))
            val end = if (r.running) Tr.t("running") else Tr.date(LocalDate.ofEpochDay(r.endDay))
            val days = (if (r.running) env.today().toEpochDay() else r.endDay) - r.startDay
            t.add(kit.label("$start - $end  ($days days)  -  " + (outcome ?: r.result), "small", wrap = true)).growX().left().row()
            body.add(t).growX().padBottom(4f * s).row()
        }
        val conf = env.conferences()
        if (conf.isNotEmpty()) {
            header("Peace conferences")
            for (c in conf.takeLast(10).reversed()) {
                kv(kit.safe(name(c.loser)), (if (c.resolved) "settled" else "open") + ", " + c.winners.joinToString(", ") { kit.safe(name(it)) })
            }
        }
    }

    private fun history() {
        val s = kit.s
        val samples = env.samples()
        val metrics = listOf<Pair<String, (LedgerSample) -> Double>>(
            "Divisions" to { x -> x.divisions.toDouble() }, "Factories" to { x -> (x.civ + x.mil + x.dock).toDouble() },
            "Manpower" to { x -> x.manpower.toDouble() }, "Casualties" to { x -> x.casualties }, "States" to { x -> x.states.toDouble() }, "Technologies" to { x -> x.techs.toDouble() },
        )
        val t = Table()
        for ((i, m) in metrics.withIndex()) {
            val b = kit.button(m.first, toggle = true) { metric = i; rebuild() }
            b.isChecked = i == metric
            t.add(b).minHeight(kit.touchMin).padRight(4f * s)
        }
        body.add(FlowWidgets.scrollRow(kit, t)).growX().minWidth(0f).padBottom(6f * s).row()
        if (samples.size < 2) {
            body.add(kit.label("The graph needs at least two monthly samples: let the game run a while.", "small", wrap = true)).growX().left().row()
            return
        }
        val m = metrics[metric.coerceIn(0, metrics.size - 1)]
        val pts = samples.map { it.epochDay to m.second(it) }
        val chart = LineChart(kit, listOf(kit.gold to pts))
        body.add(chart).growX().height(190f * s).padBottom(4f * s).row()
        val axis = Table()
        axis.add(kit.label(Tr.date(LocalDate.ofEpochDay(chart.minX)), "small")).left().expandX()
        axis.add(kit.label("max " + num(chart.maxY), "small")).center().expandX()
        axis.add(kit.label(Tr.date(LocalDate.ofEpochDay(chart.maxX)), "small")).right()
        body.add(axis).growX().row()
        note("One sample a month is kept for the player's country (up to 30 years).")
    }
}
