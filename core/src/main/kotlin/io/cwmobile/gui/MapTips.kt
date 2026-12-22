package io.cwmobile.gui

import io.cwmobile.data.GameData
import io.cwmobile.economy.EconomySim
import io.cwmobile.game.GameSession
import io.cwmobile.map.MapModel
import io.cwmobile.map.PickResult
import io.cwmobile.military.MilitaryWorld
import java.util.Locale

/**
 * The tooltip of a long press on the map: what the province and its state are (names from the game's own localisation, owner and
 * controller, terrain, victory points, live building levels, resources, occupation, the divisions standing there). Markup uses the
 * game's colour codes. Read-only; reads the running simulation, no game rule is evaluated here.
 */
class MapTips(
    private val data: GameData,
    private val model: MapModel,
    private val session: GameSession,
    private val economy: () -> EconomySim?,
    private val world: () -> MilitaryWorld?,
) {
    private val loc get() = data.localisation
    private fun yellow(label: String) = "§Y$label§! "

    /** Markup for the province under [r], or null when nothing is there. */
    fun tip(r: PickResult): String? {
        if (r.provinceId == 0) return null
        val p = r.province
        // the game names only some provinces (PROV<id>); the others are shown by number
        val provName = loc.raw("PROV${r.provinceId}")?.let { loc.clean(it) }?.takeIf { it.isNotBlank() }?.let { "$it (${r.provinceId})" } ?: "Province ${r.provinceId}"
        val terrain = p?.terrain?.let { loc.display(it, it.replace('_', ' ').replaceFirstChar { c -> c.uppercase() }) }
        val sb = StringBuilder()
        val st = if (p?.isLand == true && r.stateId != 0) data.states[r.stateId] else null
        if (st == null) {
            sb.append("§Y").append(provName).append("§!\n")
            sb.append(if (p?.type == "lake") "Lake" else "Sea zone").append(terrain?.let { ", $it" } ?: "")
            units(r.provinceId, sb)
            return sb.toString()
        }
        val snap = st.at(session.gameDate())
        val owner = model.stateOwner[st.id] ?: snap.owner
        val ctl = model.controller(r.provinceId)
        val sim = economy()
        sb.append("§Y").append(loc.display(st.name ?: "STATE_${st.id}", "State ${st.id}")).append("§!  (state ${st.id})\n")
        sb.append(yellow("Province")).append(provName).append(terrain?.let { ", $it" } ?: "").append(if (p?.coastal == true) ", coastal" else "").append('\n')
        sb.append(yellow("Owner")).append(owner?.let { data.countryName(it) } ?: "none")
        if (ctl != null && ctl != owner) sb.append("  §R(held by ").append(data.countryName(ctl)).append(")§!")
        sb.append('\n')
        snap.victoryPoints[r.provinceId]?.let { sb.append(yellow("Victory points")).append(it).append('\n') }
        if (snap.victoryPoints.size > 1 || (snap.victoryPoints.size == 1 && r.provinceId !in snap.victoryPoints)) sb.append(yellow("State victory points")).append(snap.victoryPoints.values.sum()).append('\n')
        sb.append(yellow("Manpower")).append(String.format(Locale.US, "%,d", st.manpower)).append('\n')
        // buildings: the live levels of the economy, else the history
        val defs = data.buildingDefs
        val levels = LinkedHashMap<String, Int>()
        for (id in listOf("infrastructure", "industrial_complex", "arms_factory", "dockyard", "air_base", "anti_air_building", "radar_station")) {
            val l = sim?.level(st.id, id) ?: snap.buildings[id] ?: 0
            if (l > 0) levels[id] = l
        }
        if (levels.isNotEmpty()) sb.append(levels.entries.joinToString(", ") { loc.display(it.key, it.key.replace('_', ' ')) + " " + it.value }).append('\n')
        val fort = sim?.fortLevel(r.provinceId) ?: snap.provinceBuildings[r.provinceId]?.get("bunker") ?: 0
        val nav = sim?.provinceLevel(r.provinceId, "naval_base") ?: snap.provinceBuildings[r.provinceId]?.get("naval_base") ?: 0
        if (fort > 0 || nav > 0) sb.append(yellow("Province")).append(listOfNotNull(if (fort > 0) "fort $fort" else null, if (nav > 0) "naval base $nav" else null).joinToString(", ")).append('\n')
        if (st.resources.isNotEmpty()) sb.append(st.resources.entries.joinToString(", ") { loc.display(it.key, it.key.replaceFirstChar { c -> c.uppercase() }) + " " + it.value.toInt() }).append('\n')
        if (snap.cores.isNotEmpty() && owner != null && owner !in snap.cores) sb.append(yellow("Cores")).append(snap.cores.take(3).joinToString(", ") { data.countryName(it) }).append('\n')
        val occ = sim?.occupation?.stateOf(st.id)
        if (occ != null) sb.append("§RResistance ").append(String.format(Locale.US, "%.0f", occ.resistance)).append("%§!  §GCompliance ").append(String.format(Locale.US, "%.0f", occ.compliance)).append("%§!\n")
        units(r.provinceId, sb)
        return sb.toString().trimEnd()
    }

    private fun units(province: Int, sb: StringBuilder) {
        val here = world()?.divisionsAt(province)?.filter { !it.removed } ?: return
        if (here.isEmpty()) return
        sb.append('\n').append(yellow("Divisions")).append(here.groupingBy { it.owner }.eachCount().entries.sortedByDescending { it.value }.joinToString(", ") { "${it.value} ${data.countryName(it.key)}" })
    }
}
