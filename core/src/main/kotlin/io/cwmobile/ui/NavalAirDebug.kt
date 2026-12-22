package io.cwmobile.ui

import com.badlogic.gdx.Gdx
import io.cwmobile.game.GameSession
import io.cwmobile.map.MapMode
import io.cwmobile.map.MapView
import io.cwmobile.map.UnitLayer
import io.cwmobile.navalair.AirMission
import io.cwmobile.navalair.AirRole
import io.cwmobile.navalair.NavalMission
import io.cwmobile.navalair.shipById
import io.cwmobile.navalair.carrierWings

/**
 * Debug script for the navy and air layer, `--es navscript "navy+tf:Home+patrol:173+..."` (commands separated by `+`, one per second once the
 * navy and air world exists). Used for emulator tests; nothing here is part of normal play.
 *
 * Commands: `navy`, `air`, `close`, `airsea`, `political`, `tf:NAME` (select the player's task force whose name contains NAME), `move:PROV`,
 * `patrol:REGION`, `strike:REGION`, `raid:REGION`, `tp:NAME:PROV` (teleport any task force), `war:A:B` (declare), `center:PROV:ZOOM`, `wing:N` (select the
 * Nth wing of the player), `airsup:REGION`, `cas:REGION`, `invade:PORT:TARGET:N:PREPDAYS`, `speed:N`, `save`, `load`, `log`, `allair:REGION` (every
 * player fighter wing over REGION), `selectdivs:PROV:N`.
 */
class NavalAirDebug(
    private val script: String,
    private val units: UnitLayer,
    private val ui: NavalAirUi,
    private val session: GameSession,
    private val setSpeed: (Int) -> Unit,
    private val map: () -> MapView,
    private val toast: (String) -> Unit,
    private val save: () -> Unit,
    private val load: () -> Unit,
    private val syncModes: () -> Unit,
) {
    private var step = 0
    private var found = 0
    private var wait = 3f
    private val cmds = script.split('+')

    fun step(delta: Float) {
        if (step >= cmds.size) return
        val layer = units.navalAir
        val w = layer.world ?: return
        wait -= delta
        if (wait > 0f) return
        wait = 1.0f
        val p = cmds[step++].trim().split(':')
        val me = session.playerTag
        val msg: String = try {
            when (p[0]) {
                "navy" -> { if (ui.kind != NavalAirUi.Kind.NAVY) ui.toggle(NavalAirUi.Kind.NAVY); "navy panel" }
                "air" -> { if (ui.kind != NavalAirUi.Kind.AIR) ui.toggle(NavalAirUi.Kind.AIR); "air panel" }
                "close" -> { ui.close(); "closed" }
                "airsea" -> { map().setMode(MapMode.SUPERIORITY); syncModes(); "air/sea mode" }
                "political" -> { map().setMode(MapMode.POLITICAL); syncModes(); "political mode" }
                "tf" -> { val t = w.tfsOf(me).firstOrNull { it.name.contains(p[1], true) }; if (t != null) { layer.selectTf(t.id); "selected ${t.name} at ${t.province}" } else "no task force ${p[1]}" }
                "move" -> { val t = layer.selectedTaskForce(); if (t == null) "no tf" else (w.moveTo(t, p[1].toInt()) ?: "moving, eta ${w.etaDays(t)}") }
                "patrol", "strike", "raid" -> {
                    val t = layer.selectedTaskForce()
                    val m = when (p[0]) { "patrol" -> NavalMission.PATROL; "strike" -> NavalMission.STRIKE_FORCE; else -> NavalMission.CONVOY_RAIDING }
                    if (t == null) "no tf" else (w.setMission(t, m, p[1].toInt()) ?: "${t.name} ${m.label} ${p[1]}")
                }
                "tp" -> { val t = w.tfs.values.firstOrNull { it.name.contains(p[1], true) }; if (t != null) { t.province = p[2].toInt(); t.route = null; w.bump(); "teleported ${t.name}" } else "no tf ${p[1]}" }
                "war" -> { val sim = units.sim; if (sim != null && sim.declareWar(p[1], p[2])) "war ${p[1]} v ${p[2]}" else "war failed" }
                "centercap" -> { val c = w.territory.capitalProvince(p[1]); if (c != null) { map().centerOnProvince(c, p.getOrNull(2)?.toFloatOrNull() ?: 0.3f); "centered on ${p[1]} capital" } else "no capital" }
                "center" -> { map().centerOnProvince(p[1].toInt(), p.getOrNull(2)?.toFloatOrNull() ?: 0.2f); "centered" }
                "wing" -> { val x = w.wingsOf(me).sortedWith(compareBy({ it.role }, { it.baseState })).getOrNull(p[1].toInt()); if (x != null) { layer.selectWing(x.id); "selected wing ${x.name} x${x.planes}" } else "no wing" }
                "airsup" -> { val x = layer.selectedAirWing(); if (x == null) "no wing" else (w.assignAir(x, AirMission.AIR_SUPERIORITY, p[1].toInt()) ?: "air superiority ${p[1]}") }
                "cas" -> { val x = layer.selectedAirWing(); if (x == null) "no wing" else (w.assignAir(x, AirMission.CAS, p[1].toInt()) ?: "cas ${p[1]}") }
                "allair" -> {
                    var n = 0
                    for (x in w.wingsOf(me)) {
                        val m = if (x.role == AirRole.FIGHTER) AirMission.AIR_SUPERIORITY else if (x.role == AirRole.CAS || x.role == AirRole.TACTICAL) AirMission.CAS else continue
                        if (w.assignAir(x, m, p[1].toInt()) == null) n++
                    }
                    "assigned $n wings"
                }
                "invade" -> {
                    val port = p[1].toInt(); val target = p[2].toInt(); val n = p.getOrNull(3)?.toIntOrNull() ?: 3
                    val land = units.world
                    if (land == null) "no land world" else {
                        val g = land.graph; val c = g.centre(port)
                        val ds = land.divisionsOf(me).sortedBy { d -> val q = g.centre(d.province); Math.hypot((q.x - c.x).toDouble(), (q.y - c.y).toDouble()) }.take(n)
                        for (d in ds) { units.orderManager?.orders?.remove(d.id); land.move(d, port) }
                        units.orderManager?.bump()
                        val r = w.planInvasion(me, ds.map { it.id }, port, target)
                        r.invasion?.let { inv -> p.getOrNull(4)?.toDoubleOrNull()?.let { inv.prepNeeded = it } }
                        "invasion: ${r.error ?: "planned ${r.invasion!!.prepNeeded} days route ${r.invasion.route.size}"}"
                    }
                }
                "findport" -> {
                    // nearest port held by an enemy of the player (to province FROM), for tapping a target without hunting for it on the map
                    val from = p[1].toInt()
                    val t = w.ports.filter { pp -> w.territory.controller(pp)?.let { w.atWar(me, it) } == true && w.graph.isLand(pp) && w.landmassOf(pp) != w.landmassOf(from) }.minByOrNull { w.px(from, it) }
                    found = t ?: 0; if (t != null) map().centerOnProvince(t, 0.3f)
                    "enemy port $found controller ${w.territory.controller(found)}"
                }
                "tap" -> { val pr = p.getOrNull(1)?.toIntOrNull() ?: found; "tap $pr used=${layer.onTap(0f, 0f, pr)}" }
                "cmdinvade" -> { layer.toggleCmd(io.cwmobile.map.NavalAirLayer.Cmd.INVADE); "invade command ${layer.cmd}" }
                "strikesetup" -> {
                    // emulator scenario: the player's carrier with naval bombers and an enemy task force in two sea provinces of one region, the bombers on a naval strike there
                    val enemy = w.tfs.values.filter { w.atWar(me, it.owner) && it.alive.size >= 3 && it.alive.none { s -> s.cls == io.cwmobile.navalair.ShipClass.SUBMARINE } }.minByOrNull { it.power }
                    val cv = w.tfsOf(me).firstOrNull { t -> t.alive.any { s -> s.cls == io.cwmobile.navalair.ShipClass.CARRIER && w.carrierWings(s.id).any { it.role == AirRole.NAVAL } } }
                    val region = w.strategic.seaRegions.firstOrNull { it.seaProvinces.size >= 2 && it.id == (p.getOrNull(1)?.toIntOrNull() ?: it.id) }
                    if (enemy == null || cv == null || region == null) "no setup: enemy=$enemy carrier=$cv region=$region" else {
                        val a = region.anchor; val b = region.seaProvinces.first { it != a }
                        cv.province = a; cv.route = null; cv.mission = NavalMission.HOLD
                        enemy.province = b; enemy.route = null; enemy.mission = NavalMission.HOLD
                        var n = 0
                        for (s in cv.alive) if (s.cls == io.cwmobile.navalair.ShipClass.CARRIER) for (x in w.carrierWings(s.id)) if (x.role == AirRole.NAVAL && w.assignAir(x, AirMission.NAVAL_STRIKE, region.id) == null) n++
                        w.spotting.restore(w.spotting.toList() + Triple(me, enemy.id, 100.0))
                        layer.selectTf(cv.id); w.bump(); map().centerOnProvince(a, 0.35f)
                        "strike setup: ${cv.name} at $a, ${enemy.owner} ${enemy.name} (${enemy.alive.size} ships, str ${enemy.strength.toInt()}) at $b in region ${region.id}, $n wings on naval strike"
                    }
                }
                "invtab" -> { ui.showInvasionTab(); "invasion tab" }
                "fleetstab" -> { ui.showFleetsTab(); "fleets tab" }
                "prep" -> { w.prepDaysOverride = p[1].toDouble(); "new invasion plans prepare ${p[1]} days (debug)" }
                "sinkconv" -> { val c = w.convoys[p[1]]; if (c == null) "no convoys" else { c.total = c.initial * p[2].toDouble(); c.lastSunkDay = session.date.toEpochDay(); c.sunk = c.initial - c.total; w.bump(); "convoys ${p[1]} now ${c.total.toInt()}" } }
                "eco" -> { val e = units.economy?.eco(p.getOrNull(1) ?: me); if (e == null) "no economy" else "eco ${e.tag}: importShare=${e.importShare} lines=" + e.lines.take(4).joinToString { "${it.equipment} rf=${"%.2f".format(it.resourceFactor)}" } }
                "cwing" -> { val x = w.wingsOf(me).filter { it.onCarrier && it.role == io.cwmobile.navalair.AirRole.NAVAL }.getOrNull(p[1].toInt()); if (x != null) { layer.selectWing(x.id); "selected carrier wing ${x.name} x${x.planes} on ${w.shipById(x.carrierShip)?.name}" } else "no carrier wing" }
                "navstrike" -> { val x = layer.selectedAirWing(); if (x == null) "no wing" else (w.assignAir(x, AirMission.NAVAL_STRIKE, p[1].toInt()) ?: "naval strike ${p[1]}") }
                "seen" -> "enemy tfs=${w.tfs.values.count { w.atWar(me, it.owner) }} spotted=${w.tfs.values.count { w.atWar(me, it.owner) && w.spotted(me, it) }} identified=${w.tfs.values.count { w.atWar(me, it.owner) && w.identified(me, it) }}"
                "sea" -> { val r = w.seaSupplySources(p[1]); "sea supply ${p[1]}: ${r.size} nodes " + r.take(4).joinToString { "${it.province}:${"%.2f".format(it.scale)}" } }
                "speed" -> { setSpeed(p[1].toInt()); "speed ${p[1]}" }
                "save" -> { save(); "saved" }
                "load" -> { load(); "loaded" }
                "hash" -> { val j = io.cwmobile.navalair.NavalAirSave.toJson(w); "state hash ${j.hashCode()} len ${j.length} wings=${w.wings.size} strikes=${w.wings.values.count { it.mission == AirMission.NAVAL_STRIKE }} spot=${w.spotting.toList().size} invasions=${w.invasions.size} convoys=${w.convoys[me]?.total?.toInt()} clock=${w.hoursSinceDay}/${"%.2f".format(w.hourCarry)} lastDaily=${w.lastDailyDay} day=${w.dayProvider()} cal=${w.hourOfDay != null}" }
                "log" -> "tfs=${w.tfs.size} mine=${w.tfsOf(me).size} wings=${w.wings.size} battles=${w.battles.size} invasions=${w.invasions.size} " +
                    w.tfsOf(me).take(6).joinToString { "${it.name}@${it.province}/${it.mission.name}/${(it.strengthFraction * 100).toInt()}%" } +
                    " convoys=" + w.convoys.entries.filter { it.value.sunk > 0 }.joinToString { "${it.key}:${it.value.total.toInt()}/${it.value.initial.toInt()}" }
                "selectdivs" -> {
                    val land = units.world
                    if (land == null) "no land world" else {
                        val ds = land.divisionsAt(p[1].toInt()).filter { it.owner == me }.take(p.getOrNull(2)?.toIntOrNull() ?: 3)
                        units.select(ds.map { land.divisions.indexOf(it) }.toIntArray())
                        "selected ${ds.size} divisions"
                    }
                }
                "airday" -> { val n = p[1].toInt(); repeat(n) { w.airWar.daily(w.dayProvider() + it); w.intel.daily(w.dayProvider() + it) }; w.recompute(); w.bump(); "ran $n air days; bombing reports ${w.airWar.reports.size}" }
                "airtab" -> { ui.showAirTab(p[1].toInt()); "air tab ${p[1]}" }
                "view" -> {
                    layer.airSeaMode = true; map().setMode(MapMode.SUPERIORITY); syncModes()
                    layer.airView = when (p[1]) { "intel" -> io.cwmobile.map.NavalAirLayer.AirView.INTEL; "weather" -> io.cwmobile.map.NavalAirLayer.AirView.WEATHER; else -> io.cwmobile.map.NavalAirLayer.AirView.SUPERIORITY }
                    "air view ${layer.airView}"
                }
                "give" -> {
                    val ds = w.designs; val e = units.economy?.eco(me)
                    val d = ds?.of(me)?.firstOrNull { it.name.contains(p[1], true) }
                    if (d == null || e == null) "no design ${p[1]}" else { e.stock[d.id] = (e.stock[d.id] ?: 0.0) + p[2].toDouble(); units.economy?.touch(); "stock ${d.name} = ${e.stock[d.id]}" }
                }
                "airmission" -> {
                    val x = layer.selectedAirWing()
                    val m = when (p[1]) { "intercept" -> AirMission.INTERCEPT; "bomb" -> AirMission.STRATEGIC_BOMB; "port" -> AirMission.PORT_STRIKE; "recon" -> AirMission.RECON; "nav" -> AirMission.NAVAL_STRIKE; "cas" -> AirMission.CAS; else -> AirMission.AIR_SUPERIORITY }
                    if (x == null) "no wing" else (w.assignAir(x, m, p[2].toInt()) ?: "${x.name}: ${m.label} ${p[2]}")
                }
                "radar" -> { w.intel.debugRadars[p[1].toInt()] = p[2].toDouble(); w.intel.clear(); w.bump(); "radar in state ${p[1]} level ${p[2]}" }
                "intellevel" -> { w.intel.restore(listOf(Triple(me, p[1], p[2].toDouble()))); "intel of ${p[1]} = ${p[2]}" }
                "airwar" -> {
                    // emulator scenario: war with TAG, every player fighter on air superiority over our capital region and the bombers on strategic bombing over the enemy region with the most industry
                    val enemy = p[1]
                    if (!w.atWar(me, enemy)) units.sim?.declareWar(me, enemy)
                    val capRegion = w.territory.capitalProvince(me)?.let { w.strategic.regionOf(it) } ?: 0
                    val targets = w.strategic.regions.values.filter { rg -> rg.landProvinces.isNotEmpty() && w.airWar.bombableStates(me, rg.id).isNotEmpty() }
                        .sortedByDescending { rg -> w.airWar.bombableStates(me, rg.id).sumOf { st -> w.airWar.buildingLevel(st, "arms_factory") + w.airWar.buildingLevel(st, "industrial_complex") } }
                    var n = 0
                    p.getOrNull(3)?.toDoubleOrNull()?.let { r -> for (x in w.wingsOf(me)) x.range = r }  // debug: range for every wing so the front is reachable
                    for (x in w.wingsOf(me)) {
                        val ok = when {
                            x.role == AirRole.FIGHTER -> w.assignAir(x, if (n % 2 == 0) AirMission.INTERCEPT else AirMission.AIR_SUPERIORITY, p.getOrNull(2)?.toIntOrNull() ?: targets.firstOrNull()?.id ?: capRegion) == null
                            w.canFly(x, AirMission.STRATEGIC_BOMB) -> targets.any { w.assignAir(x, AirMission.STRATEGIC_BOMB, it.id) == null }
                            else -> false
                        }
                        if (ok) n++
                    }
                    "air war on $enemy: $n wings on missions, bombing target region ${targets.firstOrNull()?.id}"
                }
                "reconwing" -> {
                    val x = w.wingsOf(me).firstOrNull { it.role == AirRole.RECON } ?: w.wingsOf(me).firstOrNull { it.role == AirRole.TACTICAL }
                    if (x == null) "no wing" else {
                        val c = w.designs?.defs?.compute(x.airframe, w.designs!!.fitWithDefaults(x.airframe, mapOf("fixed_main_weapon_slot" to "recon_camera")))
                        if (c != null) x.applyStats(c)
                        val reg = p[1].toIntOrNull() ?: w.territory.capitalProvince(p[1])?.let { w.strategic.regionOf(it) } ?: 0
                        x.range = 5000.0
                        layer.selectWing(x.id); w.assignAir(x, AirMission.RECON, reg) ?: "recon wing ${x.name} over $reg"
                    }
                }
                "else" -> ""
                else -> "unknown ${p[0]}"
            }
        } catch (t: Throwable) { "error ${t.message}" }
        Gdx.app.log("CwMobile", "navscript: $msg")
    }
}
