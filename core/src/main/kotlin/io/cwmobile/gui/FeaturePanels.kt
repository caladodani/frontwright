package io.cwmobile.gui

/** Registry of the feature panels reachable from the top bar. */
object FeaturePanels {
    fun create(env: PanelEnv): Map<String, GuiPanel> = linkedMapOf(
        "tech" to TechPanel(env),
        "production" to ProductionPanel(env),
        "construction" to ConstructionPanel(env),
        "trade" to TradePanel(env),
        "occupation" to OccupationPanel(env),
        "lendlease" to LendLeasePanel(env),
        "logistics" to LogisticsPanel(env),
        "diplomacy" to DiplomacyPanel(env),
        "worldtension" to WorldTensionPanel(env),
        "peace" to PeaceConferencePanel(env),
        "decisions" to DecisionsPanel(env),
        "army" to DivisionPanel(env),
        "deployment" to DeploymentPanel(env),
        "navy" to BranchPanel(env, "navy", "navy"),
        "air" to PlaneDesignerPanel(env),
        "officers" to CommandersPanel(env),
        "doctrines" to DoctrinePanel(env),
        "intel" to PlainPanel(
            env, "intel", "interface/countryintelligenceagencyview.gui", "countryintelligenceagencyview",
            listOf(
                "agency_crypto", "active_crypto_items", "add_new_container", "country_list_container", "no_operations_container", "agency_operations",
                "agency_defense_level", "counter_intelligence_icon", "spymaster_icon", "spymaster_title", "spymaster_button", "faction_button", "spymaster_button_name",
                "spymaster_button_cost", "spymaster_flag", "creation_button", "empty_agency_slot_glow", "cancel_creation_button", "creation_progressbar_frame",
                "creation_progressbar_content", "civilian_factory_icon", "creation_progressbar_factories", "creation_progressbar_days", "ai_factory_allocation",
                "progressbar_content", "progressbar_frame", "progressbar_desc", "progressbar_days", "cancel_upgrade", "operations_tab_button", "crypto_tab_button",
            ),
            "Read-only overview: the intelligence agency is not simulated yet.",
        ),
    )
}

/**
 * interface/countryarmyview.gui limited to one branch (army, navy or air). The engine has no unit simulation yet,
 * so the lists are empty; this is a placeholder built from the game window.
 */
class BranchPanel(env: PanelEnv, id: String, private val branch: String) : GuiPanel(env, id, "interface/countryarmyview.gui", "countryarmyview") {
    override fun build(r: GuiNode) {
        r.dockRight(6f, 70f)
        r.hDim = Dim(-76f, false)
        val others = listOf("army", "navy", "air").filter { it != branch }
        for (o in others) r.hideAll("${o}_header", "${o}_units")
        val head = r.find("${branch}_header")
        val ref = r.find("army_header")
        if (head != null && ref != null) { head.y = ref.y }
        r.find("${branch}_units")?.let { u -> r.find("army_units")?.let { a -> u.y = a.y } }
        r.setText("unit_count", "0")
        r.setText("battalion_count", "0")
        r.setText("army_title", "§H" + lc(when (branch) { "navy" -> "NAVY_VIEW_TITLE"; "air" -> "AIR_VIEW_TITLE"; else -> "ARMY_VIEW_TITLE" }, branch.replaceFirstChar { it.uppercase() }) + "§!")
    }
}
