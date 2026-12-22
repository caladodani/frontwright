package io.cwmobile.gui

import io.cwmobile.data.GameData
import io.cwmobile.data.StateDef
import io.cwmobile.game.GameSession
import io.cwmobile.map.MapModel
import java.util.Locale

/** interface/countrystateview.gui bound to a state: owner flag, buildings, resources, manpower and victory points. */
class StateView(
    private val view: GuiView,
    private val lib: GuiLibrary,
    private val data: GameData,
    private val model: MapModel,
    private val session: GameSession,
    private val onClose: () -> Unit,
    private val onCountry: (String) -> Unit,
) {
    val root: GuiNode? = if (lib.loadFile("interface/countrystateview.gui")) lib.build("countrystateview") else null
    val available get() = root != null
    var shownState = -1
        private set
    /** The economy (live building levels, damage, occupation); null while it loads. */
    var economy: () -> io.cwmobile.economy.EconomySim? = { null }

    init {
        root?.let { r ->
            // shown at 70% of the normal gui size so it is a side panel, not a wall over the map
            r.rootScale = 0.7f
            r.dockRight(30f, 150f)
            r.hideAll(
                "province_info_window", "claims", "state_claims", "energy_consumption_bg", "energy_icon", "energy_text",
                "resistance_container", "scorched_earth_state_button", "controller_flag", "controller_flag_border",
            )
            r.button("close_button")?.onClick = onClose
            r.visible = false
            view.add(r)
        }
    }

    fun hide() { root?.visible = false; shownState = -1 }

    // read-only column in the right half of the window (the game's province pane hangs below the window, which a phone screen cannot fit)
    private val infoBox = ContainerNode("container", "cw_state_info").also { b ->
        root?.find("state_info_window")?.let { w -> b.x = 274f; b.y = 116f; b.wDim = Dim(160f, false); b.hDim = Dim(184f, false); w.add(b) }
    }
    private val terrainPic = IconNode("cw_terrain").also { it.x = 0f; it.y = 0f; it.wDim = Dim(160f, false); it.hDim = Dim(48f, false); it.sprite = "GFX_terrain_default"; infoBox.add(it) }
    private val infoText = TextNode("cw_info").also {
        it.font = "hoi_16mbs"; it.x = 2f; it.y = 56f; it.maxW = 158f; it.maxH = 120f; it.wrap = true; it.fixedSize = true
        infoBox.add(it)
    }

    private fun fillInfo(st: StateDef, snap: io.cwmobile.data.StateSnapshot, owner: String?, province: io.cwmobile.data.ProvinceDef?) {
        val loc = data.localisation
        val db = view.ctx.assets.takeIf { it.ready }?.db
        val terrain = province?.terrain
        val sprite = terrain?.let { "GFX_terrain_$it" }?.takeIf { db?.sprite(it) != null } ?: "GFX_terrain_default"
        terrainPic.sprite = sprite
        val sb = StringBuilder()
        if (province != null) sb.append("§Y").append(loc.display(terrain ?: "", terrain ?: "?")).append("§!  (province ").append(province.id).append(")").append(NL)
        st.category?.let { sb.append("§YCategory§! ").append(loc.display(it, it)).append(NL) }
        sb.append("§YProvinces§! ").append(st.provinces.size).append(NL)
        val c = snap.controller
        if (c != null && c != owner) sb.append("§YControlled by§! ").append(data.countryName(c)).append(NL)
        if (snap.cores.isNotEmpty()) sb.append("§YCores§! ").append(snap.cores.joinToString(", ") { data.countryName(it) }).append(NL)
        if (snap.victoryPoints.isNotEmpty()) {
            sb.append("§YVictory points§!").append(NL)
            for ((k, v) in snap.victoryPoints.entries.sortedByDescending { it.value }.take(2)) sb.append("  ").append(loc.display("VICTORY_POINTS_$k", "Province $k")).append(": ").append(v).append(NL)
        }
        val sim = economy()
        val occ = sim?.occupation?.stateOf(st.id)
        if (occ != null) {
            sb.append("§YOccupied by§! ").append(data.countryName(occ.occupier)).append(NL)
            sb.append("§YResistance§! ").append(String.format(Locale.US, "%.1f", occ.resistance)).append("%  §YCompliance§! ").append(String.format(Locale.US, "%.1f", occ.compliance)).append("%").append(NL)
            sb.append("§YGarrison§! ").append(occ.garrison.toInt()).append("/").append(occ.required.toInt()).append(NL)
            sb.append("§YLaw§! ").append(loc.display(sim.occupation.lawOf(occ.occupier, occ.occupied), "law")).append(NL)
        }
        sim?.damage?.inState(st.id)?.takeIf { it.isNotEmpty() }?.let { d -> sb.append("§RDamaged§! ").append(d.entries.joinToString(", ") { loc.display(it.key, it.key) + " " + String.format(Locale.US, "%.1f", it.value) }).append(NL) }
        infoText.setText(sb.toString().trimEnd())
    }

    fun show(st: StateDef, province: io.cwmobile.data.ProvinceDef? = null) {
        val r = root ?: return
        r.visible = true
        shownState = st.id
        val loc = data.localisation
        val snap = st.at(session.gameDate())
        val owner = model.stateOwner[st.id] ?: snap.owner
        val ctx = view.ctx
        r.setText("state_name", loc.display(st.name ?: "STATE_${st.id}", "State ${st.id}"))
        r.setText("owner", "§Y" + "Owner" + "§!")
        // owner flag (+ controller if it differs)
        val owners = r.find("state_owners")
        if (owners != null) {
            owners.clearItems()
            fun flagEntry(tag: String) {
                val e = lib.build("state_stakeholder_entry") ?: return
                e.button("stakeholder_country_flag")?.apply { flagTag = tag; onClick = { onCountry(tag) }; tooltipProvider = { data.countryName(tag) } }
                e.hideAll("flag_border_thick", "flag_exclamation_mark")
                owners.add(e)
            }
            if (owner != null) flagEntry(owner)
            val c = snap.controller
            if (c != null && c != owner) flagEntry(c)
        }
        fillInfo(st, snap, owner, province)
        r.setText("victory_points", snap.victoryPoints.values.sum().let { if (it > 0) it.toString() else "" })
        r.findAll("victory_points_bg").forEach { it.visible = snap.victoryPoints.isNotEmpty() }
        r.setText("manpower", compact(st.manpower.toLong()))
        (r.find("manpower") as? TextNode)?.tooltip = null

        // buildings
        val defs = data.buildingDefs
        val standing = r.find("state_building_entries")
        val shared = r.find("state_shared_slot_building_entries")
        standing?.clearItems(); shared?.clearItems()
        var usedSlots = 0
        val sim = economy()
        val levels = LinkedHashMap<String, Int>(snap.buildings)
        if (sim != null) for (id in defs.buildings.keys) { val l = sim.level(st.id, id); if (l > 0) levels[id] = l else if (levels[id] == 0) levels.remove(id) }
        for ((id, lvl) in levels) {
            val def = defs.buildings[id]
            if (def != null && def.provincial) continue
            val dmg = sim?.damage?.of(st.id, id) ?: 0.0
            val isShared = def?.sharesSlots == true
            val entry = lib.build(if (isShared) "state_shared_slot_building_entry" else "state_building_entry") ?: continue
            entry.button("building_picture")?.apply {
                frameOverride = ((def?.iconFrame ?: 1) - 1).coerceAtLeast(0)
                tooltipProvider = { "§Y${loc.display(id)}§!\nLevel $lvl" + (if (dmg > 0.0) "\n§RDamaged: ${String.format(Locale.US, "%.1f", dmg)} levels do not work§!" else "") }
            }
            entry.setText("level", if (dmg > 0.0) "§R" + String.format(Locale.US, "%.1f", lvl - dmg) + "§!" else lvl.toString())
            entry.hideAll("damage_bar", "remove", "building_status_overlay", "level_bg")
            if (isShared) { usedSlots += lvl; shared?.add(entry) } else standing?.add(entry)
        }
        val total = sim?.slotsOf(st.id) ?: (defs.categorySlots[st.category ?: ""] ?: 0)
        r.setText("shared_slot_count", "$usedSlots/$total")

        // resources
        val res = r.find("state_resources_entries")
        res?.clearItems()
        val resFrames = mapOf("oil" to 0, "aluminium" to 1, "rubber" to 2, "tungsten" to 3, "steel" to 4, "chromium" to 5, "coal" to 6)
        for ((k, v) in st.resources) {
            if (v <= 0.0) continue
            val e = lib.build("state_resource_entry") ?: continue
            e.icon("resource")?.apply { frame = resFrames[k] ?: 0; tooltipProvider = { "§Y${loc.display(k)}§!" } }
            // what the state really yields: the file value times 1 + INFRASTRUCTURE_RESOURCE_BONUS per working infrastructure level
            val eff = if (sim != null) v * (1.0 + sim.rules.infraResourceBonus * sim.infraOfState(st.id)) else v
            e.icon("resource")?.tooltipProvider = { "§Y${loc.display(k)}§!\nIn the state file: ${String.format(Locale.US, "%.0f", v)}\nWith infrastructure ${String.format(Locale.US, "%.1f", sim?.infraOfState(st.id) ?: 0.0)}: ${String.format(Locale.US, "%.0f", eff)}" }
            e.setText("amount", String.format(Locale.US, "%.0f", eff))
            res?.add(e)
        }
        ctx.locCtx.date = session.date
    }

    private val NL = "\n"

    private fun compact(v: Long): String = when {
        v >= 1_000_000 -> String.format(Locale.US, "%.2fM", v / 1_000_000.0)
        v >= 10_000 -> String.format(Locale.US, "%.1fk", v / 1000.0)
        else -> String.format(Locale.US, "%,d", v)
    }
}
