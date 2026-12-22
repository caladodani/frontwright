package io.cwmobile.gui

import io.cwmobile.data.GameData
import io.cwmobile.data.GameDate
import io.cwmobile.game.CountryInfo
import io.cwmobile.game.GameSession
import io.cwmobile.map.MapModel
import java.util.Locale

/**
 * The in-game top bar: interface/topbar.gui bound to the running [GameSession]. Values the engine does not simulate
 * yet show 0 or come from history. Callers provide the actions; everything else falls back to [onUnavailable].
 */
class TopBar(
    private val view: GuiView,
    private val lib: GuiLibrary,
    private val session: GameSession,
    private val model: MapModel,
    private val actions: Actions,
    private val economy: () -> io.cwmobile.economy.EconomySim? = { null },
    /** True while the unit world and economy are still being built (the manpower then shows a placeholder instead of the whole-country sum). */
    private val economyPending: () -> Boolean = { false },
    /** The land systems: the army experience the top bar shows. */
    private val land: () -> io.cwmobile.military.LandSystems? = { null },
    /** The player's convoys (navy layer): total, start number, sunk and the share of imports that still arrives; null while the navy layer is not built. */
    private val convoys: () -> io.cwmobile.navalair.ConvoySummary? = { null },
    /** (decisions that can be taken, decisions or events about to time out) for the badges on the decisions button. */
    private val decisionBadges: () -> IntArray = { IntArray(2) },
) {
    class Actions(
        val menu: () -> Unit,
        val country: () -> Unit,
        val focus: () -> Unit,
        val openPanel: (String) -> Unit = {},
        val onUnavailable: (String) -> Unit,
        /** The help button: the first-run guide. */
        val help: () -> Unit = {},
    )

    val root: GuiNode? = lib.build("topbar")
    private val data: GameData = session.data
    private val fmt = view.ctx.formatter

    private var statsKey = ""
    private var civ = 0
    private var mil = 0
    private var navy = 0
    private var manpower = 0L
    private var info: CountryInfo? = null
    private var lastSpeedShown = -1
    private var badgeTake = -1
    private var badgeTimeout = -1

    val available: Boolean get() = root != null

    /** Draw (and hit-test) the top bar above any full-screen panel so the menu button stays reachable. */
    fun raise() { root?.let { view.remove(it); view.add(it) } }

    private fun text(name: String, value: String) { (root?.find(name) as? TextNode)?.setText(value) }
    private fun hide(vararg names: String) { for (n in names) root?.findAll(n)?.forEach { it.visible = false } }
    private fun btn(name: String): ButtonNode? = root?.find(name) as? ButtonNode

    init {
        val r = root
        if (r != null) {
            view.add(r)
            // not applicable on a phone / not simulated yet
            hide(
                "reopen_ingame_lobby", "reopen_ingame_lobby_label", "toggle_music_commands_win", "observer_flag_overlay",
                "nukes", "decision_view_alert_glow",
                "intelview_ops_prepared_or_completed_bg", "intelview_ops_prepared_or_completed_items",
                "intelview_ops_available_bg", "intelview_ops_available_items", "prototype_rewards_aquired_bg",
                "prototype_rewards_aquired", "non_delivering_contracts", "delivering_contracts", "production_button_glow",
                "initiative_text", "threat_icon_glow", "playlist_button", "achievements_button", "dismissed_alerts_button",
                "faction_icon",
            )
            // every button without a real action says so instead of doing nothing
            r.walk { n ->
                if (n is ButtonNode && n.onClick == null) {
                    n.onClick = { actions.onUnavailable(pretty(n.name)) }
                }
            }
            btn("menu_button")?.onClick = actions.menu
            btn("player_flag")?.onClick = actions.country
            val map = mapOf(
                "technology_button" to "tech", "production_button" to "production", "construction_button" to "construction",
                "trade_button" to "trade", "logistics_button" to "logistics", "diplomacy_button" to "diplomacy",
                "decisionview_button" to "decisions", "intel_agency_button" to "intel", "army_button" to "army",
                "navy_button" to "navy", "air_button" to "air", "deployment_button" to "deployment",
                "officer_corp_button" to "officers", "faction_button" to "faction",
                "threat_button" to "worldtension", "threat_value_button" to "worldtension",
            )
            for ((b, id) in map) btn(b)?.onClick = { actions.openPanel(id) }
            btn("help_button")?.onClick = { actions.help() }
            for (n in listOf("pause_button_date", "pause_button_date_paused")) btn(n)?.onClick = { toggle() }
            btn("button_speeddown")?.onClick = { session.speed = (session.speed - 1).coerceAtLeast(0) }
            btn("button_speedup")?.onClick = { session.speed = (session.speed + 1).coerceAtMost(5) }
            for (i in 1..5) btn("button_speedstep$i")?.onClick = { session.speed = i }
            btn("player_flag")?.apply {
                flagTag = session.playerTag
                tooltipProvider = { "§Y" + data.countryName(session.playerTag) + "§!" }
            }
            
            btn("player_flag")?.tooltip = null
            // long-press texts of the buttons: the game's own TOPBAR_* title and description, in the language of the player
            val loc = data.localisation
            val buttonTips = mapOf(
                "technology_button" to "TOPBAR_TECHNOLOGY", "production_button" to "TOPBAR_PRODUCTION", "construction_button" to "TOPBAR_CONSTRUCTION",
                "trade_button" to "TOPBAR_TRADE", "logistics_button" to "TOPBAR_LOGISTICS", "diplomacy_button" to "TOPBAR_DIPLOMACY",
                "decisionview_button" to "TOPBAR_DECISIONVIEW", "intel_agency_button" to "TOPBAR_INTELLIGENCE", "army_button" to "TOPBAR_ARMY",
                "navy_button" to "TOPBAR_NAVY", "air_button" to "TOPBAR_AIR", "deployment_button" to "TOPBAR_DEPLOYMENT",
                "officer_corp_button" to "TOPBAR_OFFICER_CORP", "politics_button" to "TOPBAR_POLITICS",
            )
            for ((b, k) in buttonTips) btn(b)?.let { bn ->
                if (bn.tooltip == null && bn.tooltipProvider == null && loc.has(k)) {
                    bn.tooltipProvider = { "§Y" + loc.display(k) + "§!" + loc.display(k + "_DESC", "").let { d -> if (d.isEmpty()) "" else "\n" + d } }
                }
            }
            tip("pol_power_value_bg") { "§YPolitical power§!\n" + String.format(Locale.US, "%.1f (%+.2f per day)", session.politicalPower, session.fx.ppGain(session.playerTag)) }
            tip("sability_value_bg") { stabilityTip("Stability", session.fx.stability(session.playerTag), session.fx.state(session.playerTag).stabBase, session.fx.state(session.playerTag).stabAdd, "stability_factor") }
            tip("war_support_value_bg") { stabilityTip("War support", session.fx.warSupport(session.playerTag), session.fx.state(session.playerTag).wsBase, session.fx.state(session.playerTag).wsAdd, "war_support_factor") }
            tip("manpower_value_bg") { "§YManpower§!\n" + String.format(Locale.US, "%,d", manpower) }
            tip("industrial_capacity_bg") { "§YFactories§!\nCivilian $civ\nMilitary $mil\nNaval $navy" }
            tip("threat_button") { tensionTip() }
            tip("threat_value_button") { tensionTip() }
            tip("fuel_value_bg") { "§YFuel§!\nNot simulated yet" }
            tip("supply_value_bg") { "§YSupply§!\nNot simulated yet" }
            tip("convoy_text_bg") { convoyTip() }
            tip("land_xp_bg") { armyXpTip() }
            tip("experience_icon") { armyXpTip() }
            update(force = true)
        }
    }

    private fun tensionTip(): String {
        val t = session.fx.tension
        val top = t.sources.groupBy { it.country }.mapValues { e -> e.value.sumOf { it.value } }.entries.sortedByDescending { it.value }.take(4)
        return "§YWorld tension§!\n" + String.format(Locale.US, "%.1f%%", t.value()) + top.joinToString("") { "\n" + data.countryName(it.key) + String.format(Locale.US, " %+.1f", it.value) } +
            "\nDemocracies join factions at " + String.format(Locale.US, "%.0f%%", t.joinFactionLimit(session.playerTag, false) * 100) + " or more."
    }

    private fun convoyTip(): String {
        val cv = convoys() ?: return "§YConvoys§!\nThis country has no convoys"
        return "§YConvoys§!\n${Math.round(cv.total)} of ${Math.round(cv.initial)} left, ${Math.round(cv.sunk)} sunk\nSea trade at ${(cv.efficiency * 100).toInt()}% efficiency: imports ${(cv.importFactor * 100).toInt()}%, overseas supply follows it"
    }

    private fun armyXpTip(): String {
        val l = land() ?: return "§YArmy experience§!"
        val c = l.country(session.playerTag)
        return "§YArmy experience§!\n" + String.format(Locale.US, "%.1f of %.0f\nEarned %.1f, spent %.1f\nDrilling and battles give it; division templates and doctrines cost it.", c.xp, l.ld.maxArmyExperience, c.earned, c.spent)
    }

    private fun stabilityTip(title: String, value: Double, base: Double, added: Double, key: String): String =
        "§Y$title§!\n" + pct(value) + "\nStart value ${pct(base)}\nEvents and decisions ${String.format(Locale.US, "%+.0f%%", added * 100)}\nIdeas ${String.format(Locale.US, "%+.0f%%", session.fx.mod(session.playerTag, key) * 100)}"

    private fun tip(name: String, p: () -> String) { (root?.find(name) as? IconNode)?.tooltipProvider = p }

    private fun toggle() {
        session.speed = if (session.speed == 0) session.resumeSpeed else 0
    }


    private fun pretty(n: String) = n.removeSuffix("_button").replace('_', ' ').replaceFirstChar { it.uppercase() }

    private fun pct(d: Double?): String = if (d == null) "-" else "${(d * 100).toInt()}%"

    private fun compact(v: Long): String = when {
        v >= 10_000_000 -> String.format(Locale.US, "%.1fM", v / 1_000_000.0)
        v >= 1_000_000 -> String.format(Locale.US, "%.2fM", v / 1_000_000.0)
        v >= 10_000 -> String.format(Locale.US, "%.1fk", v / 1000.0)
        else -> v.toString()
    }

    private fun refreshStats() {
        val key = "${session.playerTag}|${session.date.year}-${session.date.monthValue}|${model.stateOwner.size}"
        if (key == statsKey) return
        statsKey = key
        val date = session.gameDate()
        info = CountryInfo.of(data, session.playerTag, date, session.fx.dip.polity(session.playerTag))
        var c = 0; var m = 0; var n = 0; var mp = 0L
        for (st in data.states.values) {
            val owner = model.stateOwner[st.id] ?: st.owner
            if (owner != session.playerTag) continue
            mp += st.manpower
            val b = st.at(date).buildings
            c += b["industrial_complex"] ?: 0
            m += b["arms_factory"] ?: 0
            n += b["dockyard"] ?: 0
        }
        civ = c; mil = m; navy = n; manpower = mp
    }

    /** Call every frame (cheap): rebinds the numbers when the underlying values changed. */
    fun update(force: Boolean = false) {
        val r = root ?: return
        refreshStats()
        view.ctx.locCtx.date = session.date
        if (session.speed > 0) session.resumeSpeed = session.speed
        text("pol_power", String.format(Locale.US, "%.0f", session.politicalPower))
        text("stability", pct(session.fx.stability(session.playerTag)))
        text("war_support", pct(session.fx.warSupport(session.playerTag)))
        // the economy simulation owns the manpower pool and the factory counts once it runs
        val eco = economy()?.eco(session.playerTag)
        if (eco != null) { manpower = eco.manpower.toLong(); civ = eco.civ; mil = eco.mil; navy = eco.dock }
        // until the economy exists the pool is unknown: the sum of all state manpower (65M for Germany) would be a wrong number to show
        text("manpower", if (eco == null && economyPending()) "..." else compact(manpower))
        text("industrial_capacity", "$civ/$mil/$navy")
        (r.find("industrial_ratio_bar") as? IconNode)?.progress = if (civ + mil == 0) 0f else mil.toFloat() / (civ + mil)
        text("fuel_value", "0")
        (r.find("fuel_ratio_bar") as? IconNode)?.progress = 0f
        text("supply_value", "0")
        (r.find("supply_ratio_bar") as? IconNode)?.progress = 0f
        val cv = convoys()
        text("convoys_count", if (cv == null) "0" else Math.round(cv.total).toString())
        (r.find("convoys_ratio_bar") as? IconNode)?.progress = if (cv == null || cv.initial <= 0.0) 0f else (cv.total / cv.initial).toFloat().coerceIn(0f, 1f)
        text("experience_value", land()?.country(session.playerTag)?.xp?.let { String.format(Locale.US, "%.0f", it) } ?: "0"); text("navy_experience_value", "0"); text("air_experience_value", "0")
        text("command_power_value", "0")
        val badges = decisionBadges()
        if (badges[0] != badgeTake || badges[1] != badgeTimeout || force) {
            badgeTake = badges[0]; badgeTimeout = badges[1]
            for (n in listOf("decisionview_amount_to_take_bg", "decisionview_amount_to_take_items")) r.findAll(n).forEach { it.visible = badgeTake > 0 }
            for (n in listOf("decisionview_amount_timeout_bg", "decisionview_amount_timeout_items")) r.findAll(n).forEach { it.visible = badgeTimeout > 0 }
            text("decisionview_amount_to_take_items", badgeTake.toString())
            text("decisionview_amount_timeout_items", badgeTimeout.toString())
        }
        val d = session.date
        // the text box is 150 units wide and sits between the speed buttons: the clock has no hours, and a short date keeps the text clear of the play/pause arrow
        text("DateText", io.cwmobile.i18n.Tr.date(d))
        btn("pause_button_date_paused")?.visible = session.speed == 0
        for (i in 1..5) btn("button_speedstep$i")?.frameOverride = if (i <= session.speed) 2 else 0
        lastSpeedShown = session.speed
        // the dynamic ruling party: the player flag follows elections and coups
        btn("player_flag")?.ideology = session.fx.dip.ruling(session.playerTag) ?: info?.rulingParty
        val tv = session.fx.tension.value()
        text("threat_value", String.format(Locale.US, "%.0f%%", tv))
        btn("threat_button")?.frameOverride = ((tv / 100.0) * 10).toInt().coerceIn(0, 9)
    }
}
