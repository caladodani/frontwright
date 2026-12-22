package io.cwmobile.ui

import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.ScrollPane
import com.badlogic.gdx.scenes.scene2d.ui.Table
import io.cwmobile.data.GameData
import io.cwmobile.map.MapMode
import io.cwmobile.map.NavalAirLayer
import io.cwmobile.map.NavalAirLayer.Cmd
import io.cwmobile.map.UnitLayer
import io.cwmobile.navalair.AirMission
import io.cwmobile.navalair.AirRole
import io.cwmobile.navalair.AirWing
import io.cwmobile.navalair.BombTarget
import io.cwmobile.navalair.Invasion
import io.cwmobile.navalair.NavalAirWorld
import io.cwmobile.navalair.NavalMission
import io.cwmobile.navalair.ShipClass
import io.cwmobile.navalair.TaskForce
import io.cwmobile.navalair.carrierCapacity
import io.cwmobile.navalair.carrierPlanes
import io.cwmobile.navalair.shipById

/**
 * Navy and Air panels (left column). The Navy panel lists the player's task forces and gives them orders: tap a task force (here or on the map),
 * press Move / Patrol / Strike / Raid and tap the map. The Air panel lists the air wings, assigns air superiority and close air support over
 * strategic regions (tap the map), rebases wings to other air bases, and switches to the Air/Sea map view.
 */
class NavalAirUi(
    private val kit: UiKit,
    private val data: GameData,
    private val layer: NavalAirLayer,
    private val units: () -> UnitLayer?,
    private val player: String,
    private val toast: (String) -> Unit,
    private val setMapMode: (MapMode) -> Unit,
) {
    enum class Kind { NONE, NAVY, AIR }

    val table = Table()
    var kind = Kind.NONE
        private set
    private var key = ""
    private var since = 0f
    /** Called whenever the open panel changes (the bottom bar buttons follow it). */
    var onKindChanged: (() -> Unit)? = null
    /** Height the panel may take on screen (below the war line, above the bottom bar); the lists shrink to fit. Set by the game screen. */
    var maxHeight: () -> Float = { Float.MAX_VALUE }
    /** 0 = fleets, 1 = naval invasion planner. */
    private var tab = 0
    private val listPanes = ArrayList<Pair<ScrollPane, Float>>()
    /** Where the rows of the open panel go (the Air panel puts them in a scrolling body, see buildAir). */
    private var bodyT: Table = table
    private val s = kit.s

    init {
        table.touchable = Touchable.childrenOnly
        table.background = kit.tint(com.badlogic.gdx.graphics.Color(0.05f, 0.07f, 0.1f, 0.88f))
        table.pad(6f * s)
        table.isVisible = false
    }

    fun toggle(k: Kind) {
        kind = if (kind == k) Kind.NONE else k
        layer.showFleets = kind != Kind.AIR || true
        layer.showAir = kind == Kind.AIR
        if (kind == Kind.NONE) layer.cmd = Cmd.NONE
        key = ""
        table.isVisible = kind != Kind.NONE
        if (kind == Kind.NONE) table.clearChildren()
        onKindChanged?.invoke()
    }

    fun isOpen() = kind != Kind.NONE

    /** Open the Navy panel on its invasion planner tab (also used by the debug script). */
    fun showInvasionTab() { if (kind != Kind.NAVY) { if (kind != Kind.NONE) toggle(kind); toggle(Kind.NAVY) }; tab = 1; key = "" }
    fun showFleetsTab() { tab = 0; key = "" }

    fun close() { if (kind != Kind.NONE) toggle(kind) }

    // ------------------------------------------------------------------ helpers

    private fun where(w: NavalAirWorld, p: Int): String = if (w.graph.isLand(p)) (units()?.provinceName(p) ?: "port $p") else w.seaName(p)
    private fun stateName(id: Int) = if (id < 0) "carrier" else data.localisation.display("STATE_$id", "State $id")
    private fun pct(x: Double) = Math.round(x * 100).toInt()

    private fun status(w: NavalAirWorld, t: TaskForce): String = when {
        t.battleId >= 0 -> "IN BATTLE"
        t.invasionId >= 0 -> "escorting invasion"
        t.retreating -> "retreating to port"
        t.isMoving -> "sailing to ${where(w, t.route!!.last())}, ~${Math.ceil(w.etaDays(t)).toInt()}d"
        w.isDocked(t) -> "in port ${where(w, t.province)}"
        t.mission != NavalMission.HOLD -> "${t.mission.label.lowercase()} ${where(w, t.province)}"
        else -> "holding ${where(w, t.province)}"
    }

    fun uiKey(): String = "$kind|${layer.version}|${layer.world?.version ?: -1}"

    fun update(delta: Float) {
        layer.applyPending()  // a reset or load waits for the world; do it while the clock is paused too, or orders given meanwhile would be wiped
        if (kind == Kind.NONE) return
        since += delta
        val w = layer.world
        // the Air panel is heavy to rebuild: it follows the world's version (a day passed, a mission changed) and refreshes every 4 seconds otherwise
        val k = "$kind|${layer.version}|${w != null}|${layer.selectedTf}|${layer.selectedWing}|${layer.cmd}" + (if (kind == Kind.AIR) "|$airTab|${w?.version ?: -1}" else "")
        // rebuild when something the player did changed, and once a second (Air: every 4 seconds) for the changing numbers
        if (k != key || since >= (if (kind == Kind.AIR) 4f else 1f)) {
            key = k; since = 0f
            rebuild(w)
        }
    }

    private fun rebuild(w: NavalAirWorld?) {
        table.clearChildren()
        listPanes.clear()
        bodyT = table
        if (w == null) {
            table.add(kit.label(layer.status, "small")).left().row()
            table.add(kit.button("Close") { close() }).left()
            table.pack()
            return
        }
        val t0 = System.nanoTime()
        if (kind == Kind.NAVY) (if (tab == 1) buildInvasion(w) else buildNavy(w)) else buildAir(w)
        table.pack()
        fitHeight()
        io.cwmobile.Perf.slow(if (kind == Kind.NAVY) "ui.navy" else "ui.air", t0)
    }

    /** Shrink the scroll lists until the panel fits under the war line and above the bottom bar (the panel used to cover the "AT WAR" label). */
    private fun fitHeight() {
        val max = maxHeight()
        var over = table.prefHeight - max
        if (over <= 0f) return
        for ((sp, base) in listPanes) {
            if (over <= 0f) break
            val cell = table.getCell(sp) ?: continue
            val min = 40f * s
            val cut = Math.min(over, Math.max(0f, base - min))
            cell.height(base - cut); over -= cut
        }
        table.invalidateHierarchy()
        table.pack()
    }

    private fun addList(sp: ScrollPane, h: Float) {
        listPanes.add(sp to h)
        bodyT.add(sp).growX().height(h).padBottom(4f * s).row()
    }

    private fun tabs() {
        val row = Table()
        val a = kit.button("Fleets", toggle = true) { tab = 0; key = "" }
        a.isChecked = tab == 0
        val b = kit.button("Invasion", toggle = true) { tab = 1; key = "" }
        b.isChecked = tab == 1
        row.add(a).padRight(4f * s); row.add(b)
        table.add(row).left().padBottom(4f * s).row()
    }

    private fun header(title: String, withTabs: Boolean = false) {
        val row = Table()
        row.add(kit.label(title)).left().growX().padRight(12f * s)
        if (withTabs) {
            val a = kit.button("Fleets", toggle = true) { tab = 0; key = "" }
            a.isChecked = tab == 0
            val b = kit.button("Invasion", toggle = true) { tab = 1; key = "" }
            b.isChecked = tab == 1
            row.add(a).padRight(4f * s); row.add(b).padRight(8f * s)
        }
        row.add(kit.button("X") { close() })
        table.add(row).growX().padBottom(4f * s).row()
    }

    private fun cmdButton(row: Table, label: String, c: Cmd, enabled: Boolean = true) {
        val b = kit.button(label, toggle = true) { layer.toggleCmd(c) }
        b.isChecked = layer.cmd == c
        b.isDisabled = !enabled
        row.add(b).padRight(4f * s).padBottom(4f * s)
    }

    private fun plainButton(row: Table, label: String, act: () -> Unit) {
        row.add(kit.button(label) { act() }).padRight(4f * s).padBottom(4f * s)
    }

    // ------------------------------------------------------------------ navy

    private fun buildNavy(w: NavalAirWorld) {
        val mine = w.tfsOf(player).sortedWith(compareBy({ w.isDocked(it) }, { it.name }))
        val cv = w.convoys[player]
        header("Navy: ${mine.size} task forces, ${mine.sumOf { it.alive.size }} ships" + (cv?.let { "   convoys ${Math.round(it.total)}/${Math.round(it.initial)} (sunk ${Math.round(it.sunk)})" } ?: ""))
        tabs()
        val list = Table()
        for (t in mine.take(60)) {
            val b = kit.button(kit.safe("${t.name}  ${t.alive.size} ships  ${pct(t.strengthFraction)}%  ${status(w, t)}"), toggle = true) { layer.selectTf(t.id) }
            b.isChecked = t.id == layer.selectedTf
            b.label.setAlignment(com.badlogic.gdx.utils.Align.left)
            list.add(b).growX().left().minHeight(30f * s).padBottom(2f * s).row()
        }
        if (mine.isEmpty()) list.add(kit.label("You have no task forces", "small")).left().row()
        val sp = ScrollPane(list, kit.skin)
        sp.setScrollingDisabled(true, false)
        addList(sp, Math.min(com.badlogic.gdx.Gdx.graphics.height * 0.17f, 34f * s * Math.max(1, mine.size.coerceAtMost(3))))

        val t = layer.selectedTaskForce()
        if (t != null && t.owner == player) {
            val d = Table()
            val counts = "Capital ${t.countOf(ShipClass.CAPITAL)}, carriers ${t.countOf(ShipClass.CARRIER)}, screens ${t.countOf(ShipClass.SCREEN)}, subs ${t.countOf(ShipClass.SUBMARINE)}, other ${t.countOf(ShipClass.SUPPORT)}"
            d.add(kit.label(t.name + ": " + counts, "small", wrap = true)).left().growX().row()
            val m = if (t.mission == NavalMission.HOLD) "none" else "${t.mission.label} in ${w.strategic.region(t.region)?.let { w.seaName(it.anchor) } ?: "?"}"
            d.add(kit.label("Strength ${pct(t.strengthFraction)}%  Org ${pct(t.org)}%  ${t.slowest().toInt()} km/h  Dominance ${t.dominance.toInt()}.  Mission: $m, ${status(w, t)}", "small", wrap = true)).left().growX().row()
            val carriers = t.alive.filter { it.cls == ShipClass.CARRIER }
            if (carriers.isNotEmpty()) d.add(kit.label("Air groups: " + carriers.joinToString("; ") { c -> "${c.name} ${w.carrierPlanes(c.id)}/${w.carrierCapacity(c)} planes" }, "small", wrap = true)).left().growX().row()
            d.add(kit.label(t.alive.take(3).joinToString("; ") { "${it.name} (${it.definition.replace('_', ' ')} ${pct(it.strengthFraction)}%)" } + if (t.alive.size > 3) "; ..." else "", "small", wrap = true)).left().growX().row()
            table.add(d).growX().padBottom(4f * s).row()
            val row = Table()
            cmdButton(row, "Move", Cmd.MOVE)
            cmdButton(row, "Patrol", Cmd.PATROL)
            cmdButton(row, "Strike force", Cmd.STRIKE)
            cmdButton(row, "Raid convoys", Cmd.RAID)
            cmdButton(row, "Escort convoys", Cmd.ESCORT)
            table.add(row).left().row()
            val row2 = Table()
            plainButton(row2, "Hold") { w.setMission(t, NavalMission.HOLD, 0); layer.bump() }
            plainButton(row2, "To port") {
                val p = w.nearestPorts(player, t.province, 1).firstOrNull()
                val err = if (p == null) "No friendly port" else w.moveTo(t, p)
                toast(err ?: "${t.name} sails for ${where(w, p!!)}"); layer.bump()
            }
            plainButton(row2, "Stop") { w.stop(t); layer.bump() }
            val inv = w.invasionsOf(player).firstOrNull { it.phase == Invasion.Phase.PREPARING && t.province == it.port }
            if (inv != null) plainButton(row2, "Escort invasion") { toast(w.escortInvasion(t, inv) ?: "${t.name} will escort the invasion"); layer.bump() }
            table.add(row2).left().row()
            hint()
        }
        for (inv in w.invasionsOf(player)) table.add(kit.label("Invasion of ${where(w, inv.target)}: " + phaseText(inv), "small", wrap = true)).left().growX().padTop(2f * s).row()
    }

    private fun phaseText(inv: Invasion) = when (inv.phase) {
        Invasion.Phase.PREPARING -> "preparing ${inv.prepDone.toInt()}/${inv.prepNeeded.toInt()} days"
        Invasion.Phase.SAILING -> "at sea"
        Invasion.Phase.LANDING -> "landing, ${Math.ceil(inv.landingHours).toInt()}h left"
        else -> inv.phase.name.lowercase()
    }

    private fun bar(frac: Float, width: Float): Table {
        val t = Table()
        t.background = kit.tint(com.badlogic.gdx.graphics.Color(0.12f, 0.14f, 0.2f, 1f))
        val f = com.badlogic.gdx.scenes.scene2d.ui.Image(kit.tint(com.badlogic.gdx.graphics.Color(0.45f, 0.78f, 0.4f, 1f)))
        t.add(f).width(Math.max(1f, width * frac.coerceIn(0f, 1f))).height(9f * s).left()
        t.add().growX()
        return t
    }

    // ------------------------------------------------------------------ invasion planner

    /**
     * Naval invasion planner for a phone: 1. a port that holds your divisions, 2. the enemy coast (tap the map), 3. up to the division cap of
     * divisions in that port, then Plan. Above that, the running plan: preparation timer (it only runs while the route is under your naval
     * superiority and the divisions stay in the port), escort, Cancel.
     */
    private fun buildInvasion(w: NavalAirWorld) {
        header("Naval invasion", true)
        val land = units()?.world
        val active = w.invasionsOf(player)
        for (inv in active) {
            val box = Table()
            box.add(kit.label("Invasion of ${where(w, inv.target)} from ${where(w, inv.port)} with ${inv.divisionIds.size} divisions", "small", wrap = true)).left().growX().row()
            val timer = if (inv.phase == Invasion.Phase.PREPARING) inv.prepDone / Math.max(1.0, inv.prepNeeded) else 1.0
            box.add(kit.label(phaseText(inv) + (if (inv.note.isNotEmpty() && inv.phase == Invasion.Phase.PREPARING) " (" + inv.note + ")" else ""), "small", wrap = true)).left().growX().row()
            box.add(bar(timer.toFloat(), Math.min(420f * s, com.badlogic.gdx.Gdx.graphics.width * 0.4f))).left().padTop(2f * s).row()
            val esc = w.escortTf(inv)
            box.add(kit.label(if (esc != null) "Escort: ${esc.name}" else "No escort: transports are lost to any armed enemy ship", "small", wrap = true)).left().growX().row()
            val r = Table()
            if (inv.phase == Invasion.Phase.PREPARING) {
                val docked = w.tfsOf(player).filter { it.invasionId < 0 && it.province == inv.port && it.alive.any { s2 -> s2.cls != ShipClass.SUPPORT } }
                val pick = docked.maxByOrNull { it.power }
                if (esc == null && pick != null) plainButton(r, "Escort: ${pick.name}") { toast(w.escortInvasion(pick, inv) ?: "${pick.name} will escort"); layer.bump() }
                plainButton(r, "Cancel invasion") { w.cancelInvasion(inv.id); layer.bump(); toast("Invasion cancelled") }
            }
            box.add(r).left().row()
            table.add(box).growX().left().padBottom(4f * s).row()
        }
        if (active.isNotEmpty()) { table.add(kit.label("Only ${w.defs.invasionPlanCap} invasion plan at a time", "small")).left().row(); return }
        if (land == null) { table.add(kit.label("Land units are still loading", "small")).left().row(); return }

        // 1. ports that hold divisions of the player
        val inPort = land.divisionsOf(player).filter { w.canDock(player, it.province) }.groupBy { it.province }
        table.add(kit.label("1. Port with your divisions (naval base needed)", "small")).left().row()
        val ports = Table()
        for ((p, ds) in inPort.entries.sortedByDescending { it.value.size }.take(8)) {
            val b = kit.button(kit.safe("${where(w, p)} (${ds.size})"), toggle = true) { layer.invadePort = p; layer.invadeDivisions = ds.take(w.defs.invasionDivisionCap).map { it.id }; layer.bump() }
            b.isChecked = layer.invadePort == p
            ports.add(b).padRight(4f * s).padBottom(4f * s)
        }
        if (inPort.isEmpty()) table.add(kit.label("None. Select divisions and move them into one of your ports.", "small", wrap = true)).left().growX().row()
        else { val sp = ScrollPane(ports, kit.skin); sp.setScrollingDisabled(false, true); table.add(sp).growX().height(44f * s).padBottom(2f * s).row() }

        // 2. target
        table.add(kit.label("2. Enemy coast", "small")).left().row()
        val tr = Table()
        cmdButton(tr, "Tap the map", Cmd.INVADE)
        tr.add(kit.label(if (layer.cmd == Cmd.INVADE) "tap a coastal province held by the enemy" else if (layer.invadeTarget > 0) "Target: ${where(w, layer.invadeTarget)}" else "no target yet", "small")).left().padBottom(4f * s)
        table.add(tr).left().row()

        // 3. divisions
        val here = inPort[layer.invadePort] ?: emptyList()
        table.add(kit.label("3. Divisions (at most ${w.defs.invasionDivisionCap})", "small")).left().row()
        val dl = Table()
        for (d in here.take(24)) {
            val b = kit.button(kit.safe("${d.name}  ${Math.round(d.strength * 100)}%"), toggle = true) {
                val cur = layer.invadeDivisions.toMutableList()
                if (d.id in cur) cur.remove(d.id) else if (cur.size < w.defs.invasionDivisionCap) cur.add(d.id) else toast("At most ${w.defs.invasionDivisionCap} divisions")
                layer.invadeDivisions = cur; layer.bump()
            }
            b.isChecked = d.id in layer.invadeDivisions
            b.label.setAlignment(com.badlogic.gdx.utils.Align.left)
            dl.add(b).growX().left().minHeight(28f * s).padBottom(2f * s).row()
        }
        if (here.isEmpty()) dl.add(kit.label("Choose a port first", "small")).left().row()
        val sp = ScrollPane(dl, kit.skin); sp.setScrollingDisabled(true, false)
        addList(sp, Math.min(com.badlogic.gdx.Gdx.graphics.height * 0.14f, 32f * s * Math.max(1, here.size.coerceAtMost(4))))

        val ok = layer.invadePort > 0 && layer.invadeTarget > 0 && layer.invadeDivisions.isNotEmpty()
        val go = Table()
        val planBtn = kit.button("Plan invasion (${w.defs.invasionPrepareDays.toInt()} days)") {
            val r = w.planInvasion(player, layer.invadeDivisions, layer.invadePort, layer.invadeTarget)
            toast(r.error?.let { "Invasion: $it" } ?: "Invasion planned: ${r.invasion!!.prepNeeded.toInt()} days of preparation")
            if (r.error == null) { layer.invadeTarget = 0; layer.invadeDivisions = emptyList() }
            layer.bump()
        }
        planBtn.isDisabled = !ok
        go.add(planBtn).padRight(6f * s)
        go.add(kit.label(if (ok) "" else "choose port, target and divisions", "small")).left()
        table.add(go).left().padTop(2f * s).row()
    }

    private fun hint() {
        val t = when (layer.cmd) {
            Cmd.MOVE -> "Tap a sea province or one of your ports"
            Cmd.PATROL, Cmd.STRIKE, Cmd.RAID, Cmd.ESCORT -> "Tap a sea region on the map"
            Cmd.AIR_SUPERIORITY, Cmd.CAS, Cmd.NAVAL_STRIKE, Cmd.INTERCEPT, Cmd.STRATEGIC_BOMB, Cmd.PORT_STRIKE, Cmd.RECON -> "Tap a region on the map (within range)"
            Cmd.PARADROP -> "Tap an enemy-held province"
            Cmd.REBASE -> "Tap a state with an air base"
            Cmd.INVADE -> "Tap a coastal province held by the enemy"
            else -> ""
        }
        if (t.isNotEmpty()) table.add(kit.label(t, "small")).left().padTop(2f * s).row()
    }

    // ------------------------------------------------------------------ air

    private fun roleShort(r: AirRole) = when (r) { AirRole.FIGHTER -> "Fighter"; AirRole.CAS -> "CAS"; AirRole.TACTICAL -> "Tac bomber"; AirRole.NAVAL -> "Nav bomber"; AirRole.STRATEGIC -> "Str bomber"; AirRole.OTHER -> "Transport"; AirRole.RECON -> "Recon" }

    /** Open another game panel (the aircraft designer is the panel `air`, production is `production`). Set by the game screen. */
    var openPanel: (String) -> Unit = {}
    /** 0 wings, 1 stock and new wings, 2 intel, 3 operations (bombing reports, paradrops). */
    var airTab = 0
    fun showAirTab(n: Int) { airTab = n; key = "" }
    private var newDesign: String? = null
    private var newBase = 0
    private var newSize = 60
    private var paraBase = 0
    private var paraDivs: List<Int> = emptyList()
    private val panelW: Float get() = Math.min(com.badlogic.gdx.Gdx.graphics.width * 0.40f, 480f * s)

    private fun lab(text: String, style: String = "small", pad: Float = 0f) {
        bodyT.add(kit.label(kit.safe(text), style, wrap = true)).left().width(panelW).padBottom(pad).row()
    }

    private fun airTabs() {
        val row = Table()
        val names = listOf("Wings", "Stock", "Intel", "Ops")
        for ((i, n) in names.withIndex()) {
            val b = kit.button(n, toggle = true) { airTab = i; key = "" }
            b.isChecked = airTab == i
            row.add(b).padRight(4f * s)
        }
        bodyT.add(row).left().padBottom(4f * s).row()
    }

    private fun designName(w: NavalAirWorld, id: String?): String = id?.let { w.designs?.get(it)?.name } ?: id ?: "?"

    private fun buildAir(w: NavalAirWorld) {
        val all = w.wingsOf(player)
        bodyT = table
        header("Air: ${all.size} wings, ${all.sumOf { it.planes }} planes")
        airTabs()
        table.pack()
        val used = table.prefHeight
        val content = Table()
        bodyT = content
        when (airTab) {
            1 -> buildStock(w)
            2 -> buildIntel(w)
            3 -> buildOps(w)
            else -> buildWings(w, all)
        }
        bodyT = table
        content.pack()
        val room = Math.max(120f * s, maxHeight() - used - 16f * s)
        val sp = ScrollPane(content, kit.skin)
        sp.setScrollingDisabled(true, false)
        sp.setOverscroll(false, false)
        table.add(sp).width(panelW + 16f * s).height(Math.min(content.prefHeight, room)).left().row()
    }

    /** A row of buttons that wraps at the panel width. */
    private fun flow(): com.badlogic.gdx.scenes.scene2d.ui.HorizontalGroup {
        val g = com.badlogic.gdx.scenes.scene2d.ui.HorizontalGroup()
        g.wrap(); g.space(4f * s); g.wrapSpace(4f * s); g.left()
        return g
    }

    private fun addFlow(g: com.badlogic.gdx.scenes.scene2d.ui.HorizontalGroup) { bodyT.add(g).left().width(panelW).padBottom(2f * s).row() }

    private fun viewButtons() {
        val top = flow()
        for (v in NavalAirLayer.AirView.values()) {
            val b = kit.button(when (v) { NavalAirLayer.AirView.SUPERIORITY -> "Air map"; NavalAirLayer.AirView.INTEL -> "Intel map"; else -> "Weather" }, toggle = true) { setMapMode(MapMode.SUPERIORITY); layer.airSeaMode = true; layer.airView = v; layer.bump() }
            b.isChecked = layer.airSeaMode && layer.airView == v
            top.addActor(b)
        }
        top.addActor(kit.button("Political") { setMapMode(MapMode.POLITICAL); layer.airSeaMode = false; layer.bump() })
        addFlow(top)
    }

    private fun wxLine(w: NavalAirWorld, region: Int): String {
        val wx = w.airWar.weatherOf(region, w.dayProvider()) ?: return "No weather data"
        val eff = Math.round(w.airWar.wxMod(region, w.dayProvider(), "air_mission_efficiency") * 100)
        val acc = Math.round(w.airWar.wxMod(region, w.dayProvider(), "air_accidents") * 100)
        return "Weather over ${w.regionName(region)}: ${wx.label}, ${Math.round(wx.temperature)} C" + (if (eff != 0L || acc != 0L) " (missions ${if (eff >= 0) "+" else ""}$eff%, accidents ${if (acc >= 0) "+" else ""}$acc%)" else "")
    }

    private fun buildWings(w: NavalAirWorld, all: List<AirWing>) {
        viewButtons()
        if (layer.selectedBase >= 0) plainButtonRow("All bases") { layer.selectBase(-1) }
        val shown = (if (layer.selectedBase >= 0) all.filter { it.baseState == layer.selectedBase } else all).sortedWith(compareBy({ it.role }, { it.baseState }))
        val list = Table()
        for (x in shown.take(80)) {
            val m = if (x.mission == AirMission.NONE) "rest" else "${x.mission.label.lowercase()} ${w.regionName(x.region)}"
            val base = if (x.onCarrier) (w.shipById(x.carrierShip)?.name ?: "carrier") else stateName(x.baseState)
            val b = kit.button(kit.safe("${roleShort(x.role)}  ${x.name}  x${x.planes}  $base  $m"), toggle = true) { layer.selectWing(x.id) }
            b.isChecked = x.id == layer.selectedWing
            b.label.setAlignment(com.badlogic.gdx.utils.Align.left)
            b.label.setEllipsis(true)
            b.labelCell.width(panelW - 56f * s).minWidth(0f).left()
            list.add(b).width(panelW - 28f * s).left().minHeight(30f * s).padBottom(2f * s).row()
        }
        if (shown.isEmpty()) list.add(kit.label("No air wings", "small")).left().row()
        val sp = ScrollPane(list, kit.skin)
        sp.setScrollingDisabled(true, false)
        addList(sp, Math.min(com.badlogic.gdx.Gdx.graphics.height * 0.15f, 34f * s * Math.max(1, shown.size.coerceAtMost(3))))
        val x = layer.selectedAirWing()
        if (x == null || x.owner != player) { lab("Tap an air base icon on the map or a wing to give orders"); return }
        lab("${x.name} (${designName(w, x.designId ?: x.versionName)}): ${x.planes}/${x.maxPlanes} planes, lost ${x.lost}, kills ${x.kills}")
        val sb = StringBuilder("Attack ${x.attack.toInt()}  Defence ${x.defence.toInt()}  Agility ${x.agility.toInt()}  Speed ${x.speed.toInt()}  Range ${x.range.toInt()} km  Reliability ${pct(x.reliability)}%")
        if (x.groundAttack > 0.0) sb.append("  Ground attack ${x.groundAttack.toInt()}")
        if (x.bombing > 0.0) sb.append("  Bombing ${x.bombing.toInt()}")
        if (x.navalAttack > 0.0) sb.append("  Naval strike ${x.navalAttack.toInt()} (targeting ${x.navalTargeting.toInt()})")
        if (x.portAttack > 0.0) sb.append("  Port strike ${x.portAttack.toInt()}")
        lab(sb.toString())
        val eb = Table(); eb.add(kit.label("Efficiency ${pct(x.efficiency)}%", "small")).padRight(8f * s); eb.add(bar(x.efficiency.toFloat(), Math.min(200f * s, panelW * 0.5f)))
        bodyT.add(eb).left().padBottom(2f * s).row()
        if (x.onCarrier) {
            val sh = w.shipById(x.carrierShip)
            lab("On ${sh?.name ?: "a carrier"}: ${w.carrierPlanes(x.carrierShip)} of ${sh?.let { w.carrierCapacity(it) } ?: 0} planes aboard; flies from the carrier's position")
        } else lab("Base: ${stateName(x.baseState)}  planes ${w.basePlanes(x.baseState)} / capacity ${w.baseCapacity(x.baseState)}" + if (w.capacityFactor(x.baseState) < 1.0) "  (overcrowded: efficiency ${pct(w.capacityFactor(x.baseState))}%)" else "")
        if (x.mission != AirMission.NONE) {
            val sup = w.superiority(x.region, player)
            lab("Mission: ${x.mission.label} over ${w.regionName(x.region)}   superiority there ${if (sup >= 0) "+" else ""}${pct(sup)}%")
            lab(wxLine(w, x.region))
            if (x.mission == AirMission.INTERCEPT) lab("Detection chance there: ${pct(w.airWar.detectChance(player, x.region, w.dayProvider()))}%")
            if (x.mission == AirMission.RECON) lab("Recon coverage: ${pct(w.airWar.reconOf(player, x.region))}%")
        } else lab("Resting. Pick a mission, then tap a region on the map.")
        val row = flow()
        fun mb(label: String, c: Cmd, m: AirMission) { val b = kit.button(label, toggle = true) { layer.toggleCmd(c) }; b.isChecked = layer.cmd == c; b.isDisabled = !(w.canFly(x, m) && !(x.onCarrier && (m == AirMission.CAS || m == AirMission.STRATEGIC_BOMB))); row.addActor(b) }
        mb("Air superiority", Cmd.AIR_SUPERIORITY, AirMission.AIR_SUPERIORITY)
        mb("Intercept", Cmd.INTERCEPT, AirMission.INTERCEPT)
        mb("CAS", Cmd.CAS, AirMission.CAS)
        mb("Strategic bombing", Cmd.STRATEGIC_BOMB, AirMission.STRATEGIC_BOMB)
        mb("Port strike", Cmd.PORT_STRIKE, AirMission.PORT_STRIKE)
        mb("Naval strike", Cmd.NAVAL_STRIKE, AirMission.NAVAL_STRIKE)
        mb("Recon", Cmd.RECON, AirMission.RECON)
        row.addActor(kit.button("Rest") { w.assignAir(x, AirMission.NONE, 0); layer.bump() })
        val rb = kit.button("Rebase", toggle = true) { layer.toggleCmd(Cmd.REBASE) }; rb.isChecked = layer.cmd == Cmd.REBASE; rb.isDisabled = x.onCarrier; row.addActor(rb)
        addFlow(row)
        if (w.canFly(x, AirMission.STRATEGIC_BOMB)) {
            val bt = flow()
            bt.addActor(kit.label("Bombing aims at:", "small"))
            for (t in BombTarget.values()) {
                val b = kit.button(t.label, toggle = true) { x.bombTarget = t; layer.bump(); key = "" }
                b.isChecked = x.bombTarget == t
                bt.addActor(b)
            }
            addFlow(bt)
            if (x.mission == AirMission.STRATEGIC_BOMB) {
                val targets = w.airWar.bombableStates(player, x.region)
                val tr = flow()
                tr.addActor(kit.label(if (targets.isEmpty()) "No enemy state in this region" else "Target state:", "small"))
                if (targets.isNotEmpty()) {
                    val auto = kit.button("Auto", toggle = true) { x.targetState = 0; layer.bump(); key = "" }
                    auto.isChecked = x.targetState == 0
                    tr.addActor(auto)
                    for (st in targets.take(4)) {
                        val b = kit.button(kit.safe(stateName(st)), toggle = true) { x.targetState = st; layer.bump(); key = "" }
                        b.isChecked = x.targetState == st
                        tr.addActor(b)
                    }
                }
                addFlow(tr)
            }
        }
        hint()
    }

    private fun plainButtonRow(label: String, act: () -> Unit) { val r = Table(); plainButton(r, label, act); bodyT.add(r).left().row() }

    // ------------------------------------------------------------------ stock, new wings, conversion

    private fun buildStock(w: NavalAirWorld) {
        val ds = w.designs
        val eco = units()?.economy
        val e = eco?.eco(player)
        if (ds == null || eco == null || e == null) { lab("The economy is still loading"); return }
        val stock = e.stock.entries.filter { it.key.startsWith("pd:") && it.value >= 1.0 && ds.get(it.key) != null }.sortedByDescending { it.value }
        val top = Table()
        plainButton(top, "Aircraft designer") { openPanel("air") }
        plainButton(top, "Production") { openPanel("production") }
        bodyT.add(top).left().row()
        lab("In the stockpile: " + (if (stock.isEmpty()) "no aircraft of your designs yet. Build some in Production." else stock.take(6).joinToString("; ") { "${designName(w, it.key)} x${it.value.toInt()}" }))
        val lines = e.lines.filter { it.equipment.startsWith("pd:") }
        if (lines.isNotEmpty()) lab("Production: " + lines.take(5).joinToString("; ") { "${designName(w, it.equipment)} ${it.factories} factories, ${"%.1f".format(it.perDay)} a day" })
        // new wing
        lab("New wing from the stockpile", "default", 2f * s)
        val designs = Table()
        for ((id, n) in stock.take(8)) {
            val b = kit.button(kit.safe("${designName(w, id)} x${n.toInt()}"), toggle = true) { newDesign = id; newSize = Math.min(newSize, n.toInt()).coerceAtLeast(1); key = "" }
            b.isChecked = newDesign == id
            designs.add(b).padRight(4f * s).padBottom(4f * s)
        }
        if (stock.isNotEmpty()) { val sp = ScrollPane(designs, kit.skin); sp.setScrollingDisabled(false, true); bodyT.add(sp).left().width(panelW).height(44f * s).row() }
        val chosen = newDesign?.takeIf { id -> stock.any { it.key == id } }
        if (chosen != null) {
            val have = (e.stock[chosen] ?: 0.0).toInt()
            val bases = w.territory.ownedProvinces(player).map { w.territory.stateOf(it) }.distinct().filter { it != 0 && w.airBaseLevel(it) >= 1 }
                .map { it to (w.baseCapacity(it) * 2 - w.basePlanes(it)) }.sortedByDescending { it.second }
            if (newBase == 0 || bases.none { it.first == newBase }) newBase = bases.firstOrNull()?.first ?: 0
            val br = Table()
            for ((st, room) in bases.take(6)) {
                val b = kit.button(kit.safe("${stateName(st)} (room $room)"), toggle = true) { newBase = st; key = "" }
                b.isChecked = newBase == st
                br.add(b).padRight(4f * s).padBottom(4f * s)
            }
            if (bases.isEmpty()) lab("You hold no air base.") else { val sp = ScrollPane(br, kit.skin); sp.setScrollingDisabled(false, true); bodyT.add(sp).left().width(panelW).height(44f * s).row() }
            val sz = Table()
            sz.add(kit.label("Planes: $newSize", "small")).padRight(8f * s)
            plainButton(sz, "-10") { newSize = Math.max(1, newSize - 10); key = "" }
            plainButton(sz, "+10") { newSize = Math.min(Math.min(have, w.defs.airWingMaxSize), newSize + 10); key = "" }
            plainButton(sz, "All ($have)") { newSize = Math.min(have, w.defs.airWingMaxSize); key = "" }
            val go = kit.button("Create wing") {
                val err = w.airWar.createWing(player, chosen, newBase, newSize)
                toast(err ?: "New wing of $newSize ${designName(w, chosen)} at ${stateName(newBase)}"); layer.bump(); key = ""
            }
            go.isDisabled = newBase == 0
            sz.add(go)
            bodyT.add(sz).left().row()
        }
        // conversion of the selected wing
        val x = layer.selectedAirWing()
        if (x != null && x.owner == player && !x.onCarrier && x.role != AirRole.OTHER) {
            lab("Convert ${x.name} (${designName(w, x.designId ?: x.versionName)}, ${x.planes} planes) to another design of the same role", "default", 2f * s)
            val cands = ds.buildableOf(player).filter { ds.statsOf(it).role == x.role && it.id != x.designId }
            val cr = Table()
            for (d in cands.take(8)) {
                val have = (e.stock[d.id] ?: 0.0).toInt()
                val b = kit.button(kit.safe("${d.name} (stock $have)")) { toast(w.airWar.convertWing(x, d.id) ?: "${x.name} is now ${d.name}"); layer.bump(); key = "" }
                b.isDisabled = have < x.planes
                cr.add(b).padRight(4f * s).padBottom(4f * s)
            }
            if (cands.isEmpty()) lab("No other design of this role.") else { val sp = ScrollPane(cr, kit.skin); sp.setScrollingDisabled(false, true); bodyT.add(sp).left().width(panelW).height(44f * s).row() }
            lab("A conversion needs that many planes of the new design in the stockpile; the old planes go back into it.")
        } else lab("Select a wing in the Wings tab to convert it to another design.")
    }

    // ------------------------------------------------------------------ intel

    private fun buildIntel(w: NavalAirWorld) {
        val iw = w.intel
        val top = Table()
        plainButton(top, "Intel map") { setMapMode(MapMode.SUPERIORITY); layer.airSeaMode = true; layer.airView = NavalAirLayer.AirView.INTEL; layer.bump() }
        plainButton(top, "Weather map") { setMapMode(MapMode.SUPERIORITY); layer.airSeaMode = true; layer.airView = NavalAirLayer.AirView.WEATHER; layer.bump() }
        bodyT.add(top).left().row()
        val mine = iw.radars().filter { w.friendly(player, it.owner) }
        val recon = w.wingsOf(player).filter { it.mission == AirMission.RECON }
        lab("Radar stations: ${mine.size}" + (if (mine.isNotEmpty()) " (reach " + mine.take(3).joinToString(", ") { "${Math.round(it.range * NavalAirWorld.KM_PER_PIXEL)} km" } + ")" else "") + ".  Recon wings flying: ${recon.size}, covering ${recon.map { it.region }.distinct().size} regions.")
        lab("Intel level of each country (0 to 100): border contact, radar, recon, the spy network (a placeholder, no operatives are simulated) and allies add up. At 100 you see all its land at medium detail. Enemy stacks you see only at low intel show a ? and an estimate of their size.")
        val lines = iw.lines(player)
        if (lines.isEmpty()) lab("No foreign country is known yet: border contact, radar or recon give intel.")
        val list = Table()
        for (l in lines.take(20)) {
            val name = data.countryName(l.target)
            // two rows per country: one row with name, bar and the sources was wider than the panel, so the scroll pane clipped its left edge
            val head = Table()
            head.add(kit.label(kit.safe("$name  ${l.level.toInt()}%"), "default")).left().padRight(10f * s)
            head.add(bar((l.level / 100.0).toFloat(), 120f * s)).left()
            list.add(head).left().row()
            list.add(kit.label("border ${l.border.toInt()}  radar ${l.radar.toInt()}  recon ${l.recon.toInt()}  spies ${l.spy.toInt()}" + (if (l.allies > 0.5) "  allies ${l.allies.toInt()}" else ""), "small", wrap = true)).left().width(panelW - 28f * s).padBottom(4f * s).row()
        }
        val sp = ScrollPane(list, kit.skin); sp.setScrollingDisabled(true, false)
        addList(sp, Math.min(com.badlogic.gdx.Gdx.graphics.height * 0.3f, 56f * s * Math.max(1, lines.size.coerceAtMost(4))))
        val foes = w.enemiesOf(player)
        if (foes.isNotEmpty()) lab("At war with: " + foes.take(4).joinToString(", ") { data.countryName(it) + " (intel ${iw.level(player, it).toInt()}%)" })
    }

    // ------------------------------------------------------------------ operations: strategic bombing reports and paradrops

    private fun buildOps(w: NavalAirWorld) {
        val aw = w.airWar
        lab("Strategic bombing", "default", 2f * s)
        val reps = aw.reports.values.filter { it.raids > 0 }.sortedByDescending { it.lastDay }.take(6)
        if (reps.isEmpty()) lab("No raids yet. Give bombers the Strategic bombing mission over an enemy region.")
        for (r in reps) lab("${stateName(r.state)}: ${r.building.ifEmpty { "-" }}, ${"%.2f".format(r.levels)} building levels damaged, ${r.raids} raids${if (r.planesLost > 0) ", ${r.planesLost} planes destroyed on the ground" else ""} (by ${data.countryName(r.by)})")
        val dmg = units()?.economy?.damage
        if (dmg != null && dmg.any()) {
            val mineDamaged = dmg.entries().filter { (st, _, _) -> w.territory.provincesOfState(st).firstOrNull()?.let { w.territory.controller(it) } == player }
            if (mineDamaged.isNotEmpty()) lab("Your damaged buildings (repaired by idle civilian factories): " + mineDamaged.groupBy { it.first }.entries.take(5).joinToString("; ") { (st, l) -> "${stateName(st)} ${"%.1f".format(l.sumOf { it.third })}" })
        }
        // paradrops
        lab("Paradrop", "default", 2f * s)
        val land = units()?.world
        val active = aw.paradropsOf(player)
        for (p in active) {
            lab("Drop on ${units()?.provinceName(p.target) ?: p.target}: ${p.prepDone.toInt()}/${p.prepNeeded.toInt()} days, ${p.divisionIds.size} divisions, ${p.note}")
            val r = Table(); plainButton(r, "Cancel paradrop") { aw.cancelParadrop(p.id); layer.bump(); key = "" }; bodyT.add(r).left().row()
        }
        if (active.isNotEmpty()) return
        if (land == null) { lab("Land units are still loading"); return }
        val bases = w.territory.ownedProvinces(player).map { w.territory.stateOf(it) }.distinct().filter { it != 0 && aw.paradropCapacity(player, it) > 0 }
        if (bases.isEmpty()) { lab("Needs at least ${w.defs.paradropMinPlanes} transport planes at one of your air bases (they lift one division per ${w.defs.unitWeightInPlanes.toInt()} planes), and paratrooper divisions in that state."); return }
        if (paraBase == 0 || paraBase !in bases) paraBase = bases.first()
        val br = Table()
        for (st in bases.take(6)) {
            val b = kit.button(kit.safe("${stateName(st)} (lifts ${aw.paradropCapacity(player, st)})"), toggle = true) { paraBase = st; paraDivs = emptyList(); key = "" }
            b.isChecked = paraBase == st
            br.add(b).padRight(4f * s).padBottom(4f * s)
        }
        val sp = ScrollPane(br, kit.skin); sp.setScrollingDisabled(false, true); bodyT.add(sp).left().width(panelW).height(44f * s).row()
        val paras = land.divisionsOf(player).filter { d -> w.territory.stateOf(d.province) == paraBase && (d.template.regiments + d.template.support + d.template.regimentalSupport).any { it.unit == "paratrooper" } }
        val dl = Table()
        for (d in paras.take(10)) {
            val b = kit.button(kit.safe("${d.name} ${Math.round(d.strength * 100)}%"), toggle = true) {
                val cur = paraDivs.toMutableList(); if (d.id in cur) cur.remove(d.id) else if (cur.size < aw.paradropCapacity(player, paraBase)) cur.add(d.id) else toast("The planes lift ${aw.paradropCapacity(player, paraBase)} divisions")
                paraDivs = cur; key = ""
            }
            b.isChecked = d.id in paraDivs
            dl.add(b).padRight(4f * s).padBottom(4f * s)
        }
        if (paras.isEmpty()) lab("No paratrooper division in this state.") else { val sp2 = ScrollPane(dl, kit.skin); sp2.setScrollingDisabled(false, true); bodyT.add(sp2).left().width(panelW).height(44f * s).row() }
        // the button and its caption on two rows: a caption that does not wrap made the whole body wider than the scroll pane and clipped its left edge
        val tr = Table()
        cmdButton(tr, "Tap the target", Cmd.PARADROP)
        bodyT.add(tr).left().row()
        lab(if (layer.paradropTarget > 0) "Target: ${units()?.provinceName(layer.paradropTarget) ?: layer.paradropTarget}" else "Tap an enemy-held province with no enemy division.", "small", 4f * s)
        val plan = kit.button("Plan paradrop (${w.defs.airInvasionDays.toInt()} days)") {
            val err = aw.planParadrop(player, paraDivs, paraBase, layer.paradropTarget)
            toast(err ?: "Paradrop planned"); if (err == null) { layer.paradropTarget = 0; paraDivs = emptyList() }; layer.bump(); key = ""
        }
        plan.isDisabled = paraDivs.isEmpty() || layer.paradropTarget <= 0
        bodyT.add(plan).left().row()
        hint()
    }

    // ------------------------------------------------------------------ invasion from the unit bar

    /** True when the selected divisions all stand in one port of the player. */
    fun canInvade(u: UnitLayer): Boolean {
        val w = layer.world ?: return false
        val sel = u.selectedDivisions()
        if (sel.isEmpty() || sel.any { it.owner != player }) return false
        val p = sel.first().province
        return sel.all { it.province == p } && w.graph.isLand(p) && w.canDock(player, p) && w.wars.isAtWar(player)
    }

    fun startInvasion(u: UnitLayer) {
        val w = layer.world ?: return
        if (!canInvade(u)) { toast("Select divisions standing in one of your ports"); return }
        val sel = u.selectedDivisions()
        val cap = w.defs.invasionDivisionCap
        layer.invadeDivisions = sel.take(cap).map { it.id }
        layer.invadePort = sel.first().province
        layer.invadeTarget = 0
        layer.cmd = Cmd.INVADE
        tab = 1; key = ""
        if (kind != Kind.NAVY) { if (kind != Kind.NONE) toggle(kind); toggle(Kind.NAVY) }
        layer.bump()
        toast("Naval invasion: ${layer.invadeDivisions.size} divisions" + (if (sel.size > cap) " (limit $cap)" else "") + ". Tap the enemy coast, then Plan invasion.")
    }
}
