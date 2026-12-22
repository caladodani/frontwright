package io.cwmobile.gui

import io.cwmobile.data.GameData
import io.cwmobile.game.CountryInfo
import io.cwmobile.game.GameSession

/** Stacked bar of ideology popularities drawn from the ideology colours (stands in for the PC pie chart). */
class BarNode(name: String) : GuiNode("bar", name) {
    var segments: List<Pair<Float, Int>> = emptyList()
    override fun drawSelf(ctx: GuiContext) {
        if (aw <= 0f) return
        ctx.fillRect(ax - 1.5f, ay - 1.5f, aw + 3f, ah + 3f, 0x000000FF, 0.8f)
        var x = ax
        val total = segments.sumOf { it.first.toDouble() }.toFloat().coerceAtLeast(0.001f)
        for ((v, c) in segments) {
            val w = aw * v / total
            ctx.fillRect(x, ay, w, ah, (c shl 8) or 0xFF)
            x += w
        }
    }
}

/** interface/countrypoliticsview.gui bound to a country: leader, ruling party, popularities, national spirits, ideas. */
class PoliticsView(
    private val view: GuiView,
    private val lib: GuiLibrary,
    private val data: GameData,
    private val session: GameSession,
    private val onClose: () -> Unit,
) {
    val root: GuiNode? = if (lib.loadFile("interface/countrypoliticsview.gui")) lib.build("countrypoliticsview") else null
    val available get() = root != null
    /** Shows a short message (set by the game screen). */
    var toast: (String) -> Unit = {}
    /** Opens a feature panel by id (the occupation window); set by the game screen. */
    var openPanel: (String) -> Unit = {}
    /** Occupied states of the player, for the manage button (set by the game screen). */
    var occupied: () -> Int = { 0 }
    private var lawWindow: GuiNode? = null
    private var shownTag: String? = null
    val isShown get() = root?.visible == true
    /** The flag of the shown country beside the window title (the game's own flag shield sprite; the ruling party picks the flag variant). */
    private val flagIcon = IconNode("cw_country_flag").also { it.sprite = "GFX_flag_small"; it.x = 6f; it.y = 4f; it.alwaysTransparent = true }

    init {
        root?.let { r ->
            r.dockRight(8f, 80f)
            r.hideAll(
                "faction", "pol_faction_icon", "power_balance_button", "autonomy_progress_view", "overlord_name", "autonomy_country_flag",
                "active_goal", "tutorial_glow", "rules", "subjects_button_container",
                "show_exiles_collaborations_button", "manage_exiled_collaborations_governments", "icon_exiled_collaborations_governments",
                "icon_occupied_territories", "political_pie_chart", "spirit_grid_over_defined", "production_header_bg",
            )
            r.button("close_button")?.onClick = onClose
            r.add(flagIcon)
            r.visible = false
            view.add(r)
        }
    }

    fun hide() { closeLawWindow(); root?.visible = false }

    private fun closeLawWindow() { lawWindow?.let { view.remove(it) }; lawWindow = null }

    /** The law window of one category: the laws open to the player with their cost, modifiers and the reason one cannot be taken. */
    private fun openLawWindow(category: String) {
        closeLawWindow()
        val w = lib.build("political_ideas_window") ?: return
        w.hideAll("switch")
        val laws = session.fx.laws
        val tag = session.playerTag
        w.setText("title", "§H" + data.localisation.display(category, category.replace('_', ' ')) + "§!   " + session.fx.politicalPower.toInt() + " PP")
        w.orient = Anchor.UPPER_RIGHT; w.origo = Anchor.UPPER_RIGHT; w.x = -420f; w.y = 80f
        w.button("close")?.onClick = { closeLawWindow() }
        val grid = w.find("box_list") as? GridNode
        (w.find("box_grid") as? GridNode)?.visible = false
        grid?.let { g ->
            g.clearItems(); g.slotW = 462f; g.slotH = 78f; g.maxPerRow = 1; g.scrollable = true; g.wDim = Dim(476f, false); g.hDim = Dim(480f, false)
            for (o in laws.options(tag, category)) {
                val e = lib.build("political_selectable_idea_entry_list") ?: continue
                val def = data.ideas[o.id]
                e.hideAll("idea_traits")
                e.setText("name", (if (o.current) "§G" else "") + data.localisation.display(o.id, o.id) + (if (o.current) "§!" else ""))
                val mods = def?.modifier?.entries?.mapNotNull { n -> val k = n.key ?: return@mapNotNull null; val v = (n.value as? io.cwmobile.script.Scalar)?.asDouble() ?: return@mapNotNull null; k to v } ?: emptyList()
                val shown = LAW_KEYS.mapNotNull { k -> mods.firstOrNull { it.first == k } }.take(3)
                e.setText("traits", shown.joinToString("\n") { (k, v) -> (LAW_SHORT[k] ?: k.replace('_', ' ')) + " " + (if (Math.abs(v) < 5) String.format(java.util.Locale.US, "%+.0f%%", v * 100) else String.format(java.util.Locale.US, "%+.1f", v)) })
                e.setText("cost", if (o.current) "§GIn force§!" else if (o.reason != null) "§R${o.cost} PP§!" else "§Y${o.cost} PP§!")
                e.setText("stats", "")
                val cand = listOf("GFX_idea_${def?.picture}", "GFX_idea_${o.id}").firstOrNull { view.ctx.assets.ready && view.ctx.assets.db.sprite(it) != null }
                e.icon("icon")?.let { ic -> if (cand != null) ic.sprite = cand }
                if (o.reason != null && !o.current) e.walk { n -> n.alpha = 0.55f }
                e.button("idea_entry_bg")?.apply {
                    onClick = {
                        val err = if (o.current) "This law is already in force." else laws.change(tag, o.id)
                        if (err == null) { toast(data.localisation.display(o.id, o.id) + ": law changed"); closeLawWindow(); show(tag) } else toast(err)
                    }
                    tooltipProvider = {
                        "§Y${data.localisation.display(o.id, o.id)}§!" + (data.localisation.raw("${o.id}_desc")?.let { "\n" + data.localisation.clean(it) } ?: "") +
                            "\n" + mods.joinToString("\n") { (k, v) -> "  " + data.localisation.display(k, k.replace('_', ' ')) + " " + String.format(java.util.Locale.US, if (Math.abs(v) < 5) "%+.2f" else "%+.1f", v) } +
                            (if (o.reason != null) "\n§R${o.reason}§!" else "")
                    }
                }
                g.add(e)
            }
        }
        view.add(w)
        w.visible = true
        lawWindow = w
    }

    private val categoryFrame = mapOf("economy" to 0, "trade_laws" to 1, "mobilization_laws" to 2, "political_advisor" to 3)

    private var debugLawDone = System.getProperty("cw.lawwin") == null

    fun show(tag: String) {
        val r = root ?: return
        if (!debugLawDone && tag == session.playerTag) { debugLawDone = true; System.getProperty("cw.lawwin")?.let { c -> com.badlogic.gdx.Gdx.app.postRunnable { openLawWindow(c) } } }
        r.visible = true
        val loc = data.localisation
        val date = session.gameDate()
        val info = CountryInfo.of(data, tag, date, session.fx.dip.polity(tag))
        r.button("manage_occupied_button")?.let { b ->
            val n = if (tag == session.playerTag) occupied() else 0
            b.visible = n > 0
            b.onClick = { openPanel("occupation") }
            r.setText("manage_occupied_button_text", "Occupation ($n)")
        }
        r.setText("political_title", "§H" + loc.display("POLITICAL_POLITICAL", "Politics") + "§!")
        r.setText("leader_name", info.leader ?: "")
        flagIcon.flagTag = tag
        flagIcon.ideology = dipRuling(tag) ?: info.rulingParty
        flagIcon.tooltipProvider = { "§Y" + data.countryName(tag) + "§!" + (if (tag == session.playerTag) "\n(your country)" else "") }
        r.setText("ideology", info.rulingPartyName ?: "")
        val dip = session.fx.dip
        shownTag = tag
        val polity = dip.polity(tag)
        val driftText = data.ideologies.mapNotNull { i -> val d = dip.driftOf(tag, i.id); if (Math.abs(d) < 0.0005) null else "${loc.display(i.id)} %+.2f/day".format(d) }.joinToString("  ")
        val election = polity?.let { p -> if (!p.elections || p.lastElection == null) null else java.time.LocalDate.ofEpochDay(p.lastElection!!).plusMonths(p.frequencyMonths.toLong()).let { "Vote %d.%02d.%02d".format(it.year, it.monthValue, it.dayOfMonth) } }
        r.setText("elections", listOfNotNull(election, driftText.ifEmpty { null }).joinToString("\n").ifEmpty { data.countryName(tag) })
        (r.find("elections") as? TextNode)?.font = "Main_14"
        r.icon("leader")?.let { ic ->
            val pic = io.cwmobile.data.Politics.leaderPortrait(data, tag, date, info.rulingParty)
            if (pic != null && view.ctx.assets.db.sprite(pic) != null) ic.sprite = pic
            ic.alwaysTransparent = false
            ic.tooltipProvider = {
                val party = info.rulingPartyName
                "§Y" + (info.leader ?: data.countryName(tag)) + "§!" + (if (party != null) "\n" + party else "") +
                    "\n" + loc.display("STABILITY", "Stability") + " " + (info.stability?.let { "${(it * 100).toInt()}%" } ?: "-") +
                    (if (tag == session.playerTag) "  " + loc.display("WAR_SUPPORT", "War support") + " " + "${(session.fx.warSupport(tag) * 100).toInt()}%" else "")
            }
        }

        // popularity: stacked bar + legend rows
        val grid = r.find("parties_grid")
        grid?.let { g ->
            g.clearItems()
            (g as? GridNode)?.apply { maxPerRow = 1 }
            val pops = info.popularities.filter { it.second > 0 }
            for ((id, pct) in pops) {
                val e = lib.build("political_party_info_entry") ?: continue
                val col = data.ideologies.firstOrNull { it.id == id }?.color?.packed ?: 0x808080
                e.icon("color_block")?.tint = col
                e.hideAll("leading_pol_party_bg")
                if (id == info.rulingParty) e.findAll("leading_pol_party_bg").forEach { it.visible = true }
                e.setText("name", "${loc.display(id)}  $pct%")
                g.add(e)
            }
        }
        r.find("chart_explanation")?.let { ce ->
            ce.findAll("popbar").forEach { ce.children.remove(it) }
            val bar = BarNode("popbar")
            bar.x = 0f; bar.y = 5f; bar.wDim = Dim(300f, false); bar.hDim = Dim(16f, false)
            bar.segments = info.popularities.filter { it.second > 0 }.map { (id, pct) ->
                pct.toFloat() to (data.ideologies.firstOrNull { it.id == id }?.color?.packed ?: 0x808080)
            }
            ce.add(bar)
        }

        // ideas
        // the ideas the country has now (the script world adds and removes them), the starting ones while its state is not loaded
        val ids = if (session.fx.has(tag)) session.fx.state(tag).ideas.toList() else io.cwmobile.data.Politics.ideasOf(data, tag, date)
        val all = ids.mapNotNull { data.ideas[it] }.filter { !it.hidden }
        val spirits = all.filter { it.category == "country" }
        val sg = r.find("spirit_grid")
        sg?.clearItems()
        for (idea in spirits) {
            val e = lib.build("political_idea_entry") ?: continue
            decorateIdea(e, idea.id, idea.picture)
            sg?.add(e)
        }
        val others = all.filter { it.category != "country" && it.category != "political_advisor" }.groupBy { it.category }
        val advisorPool = if (tag == session.playerTag) dip.advisorPool(tag) else emptyList()
        val cats = r.find("idea_categories_grid")
        val parent = cats?.parent
        if (cats != null && parent != null) {
            val list = ListNode("list", "idea_categories_grid")
            list.x = cats.x; list.y = cats.y; list.wDim = cats.wDim; list.hDim = cats.hDim; list.orient = cats.orient
            val idx = parent.children.indexOf(cats)
            parent.children[idx] = list; list.parent = parent
            for ((cat, ideas) in others) {
                val e = lib.build("country_politics_idea_category_entry") ?: continue
                e.setText("name", loc.display(cat, cat.replace('_', ' ').replaceFirstChar { it.uppercase() }))
                e.icon("category_icon")?.frame = categoryFrame[cat] ?: 4
                val ig = e.find("ideas_grid")
                for (idea in ideas) {
                    val ie = lib.build("political_idea_entry") ?: continue
                    decorateIdea(ie, idea.id, idea.picture)
                    // the player's own laws open the law window
                    if (idea.law && tag == session.playerTag && cat in session.fx.laws.categories) ie.button("add_idea_button")?.let { b -> b.onClick = { openLawWindow(cat) } }
                    ig?.add(ie)
                }
                if (tag == session.playerTag && cat in session.fx.laws.categories) e.setText("name", data.localisation.display(cat, cat.replace('_', ' ').replaceFirstChar { it.uppercase() }) + "  §Y(tap to change)§!")
                list.add(e)
            }
            // advisors: hired ones first (tap to dismiss), then the ones that can be hired (tap to hire; dimmed with the reason when not possible)
            // advisors that fail their own `available` trigger are left out (they would only fill the window)
            val bySlot = advisorPool.filter { it.hired || it.available || it.reason != "Not available now." }.groupBy { it.advisor.slot }
            for ((slot, views) in bySlot.entries.sortedBy { if (it.key == "political_advisor") "" else it.key }) {
                val e = lib.build("country_politics_idea_category_entry") ?: continue
                val hired = views.count { it.hired }
                e.setText("name", slotTitle(slot) + "  $hired/${dip.slotCapacity(slot)}")
                e.icon("category_icon")?.frame = if (slot == "political_advisor") 3 else 4
                val ig = e.find("ideas_grid")
                for (v in views.sortedWith(compareBy({ !it.hired }, { !it.available }, { it.advisor.id }))) {
                    val ie = lib.build("political_idea_entry") ?: continue
                    decorateAdvisor(ie, v, tag)
                    ig?.add(ie)
                }
                // the game's category box has room for one row of slots: grow it with the number of advisors
                (ig as? GridNode)?.let { gr -> gr.maxPerRow = 6; val rows = (views.size + 5) / 6; e.hDim = Dim(56f + rows * 66f, false); gr.hDim = Dim(rows * 66f, false) }
                list.add(e)
            }
        }
    }

    private fun dipRuling(tag: String): String? = session.fx.dip.ruling(tag)

    private fun slotTitle(slot: String): String = data.localisation.display(slot, slot.replace('_', ' ').replaceFirstChar { it.uppercase() })

    private fun decorateAdvisor(e: GuiNode, v: io.cwmobile.fx.AdvisorView, tag: String) {
        e.hideAll("idea_alert_glow", "idea_traits")
        val a = v.advisor
        val db = view.ctx.assets.db
        val dip = session.fx.dip
        e.button("add_idea_button")?.apply {
            sprite = a.sprites.firstOrNull { db.sprite(it) != null } ?: "GFX_idea_unknown"
            alpha = if (v.hired || v.available) 1f else 0.45f
            val nm = data.localisation.display(a.nameKey, a.id)
            val traits = a.traits.joinToString(", ") { data.localisation.display(it, it.replace('_', ' ')) }
            val mods = HashMap<String, Double>(); dip.addAdvisorMods(tag, a.id, mods)
            val effects = mods.entries.filter { it.key != "sprite" }.joinToString("\n") { (k, x) -> "  " + data.localisation.display(k, k.replace('_', ' ')) + " %+.2f".format(x) }
            tooltipProvider = { "\u00a7Y$nm\u00a7!\n" + a.slot.replace('_', ' ') + (if (traits.isNotEmpty()) "\n$traits" else "") + (if (effects.isNotEmpty()) "\n$effects" else "") +
                (if (v.hired) "\n\u00a7GHired. Tap to dismiss.\u00a7!" else if (v.available) "\n\u00a7GTap to hire for ${v.cost} PP.\u00a7!" else "\n\u00a7R${v.reason}\u00a7!") }
            onClick = {
                val r = if (v.hired) dip.dismiss(tag, a.id) else dip.hire(tag, a.id)
                toast(if (r.ok && !v.hired) "$nm hired for ${v.cost} PP" else if (r.ok) "$nm dismissed" else r.message)
                show(tag)
            }
        }
    }

    private fun decorateIdea(e: GuiNode, id: String, picture: String) {
        e.hideAll("idea_alert_glow", "idea_traits")
        e.button("add_idea_button")?.apply {
            val cand = listOf("GFX_idea_$picture", "GFX_idea_$id").firstOrNull { view.ctx.assets.db.sprite(it) != null }
            sprite = cand ?: "GFX_idea_generic_agrarian_society"
            tooltipProvider = { IdeaTip.of(data, id) }
        }
    }

    private companion object {
        /** The law modifiers worth listing in the law window, most telling first (the others have no effect in this engine or are long tails of tension numbers). */
        val LAW_KEYS = listOf("conscription", "consumer_goods_expected_value", "industrial_capacity_factory", "production_speed_buildings_factor", "min_export", "training_time_factor", "research_speed_factor",
            "production_speed_industrial_complex_factor", "production_speed_arms_factory_factor", "trade_opinion_factor")
        val LAW_SHORT = mapOf("conscription" to "Conscription", "consumer_goods_expected_value" to "Consumer goods", "industrial_capacity_factory" to "Factory output",
            "production_speed_buildings_factor" to "Construction", "min_export" to "Exports", "training_time_factor" to "Training time", "research_speed_factor" to "Research",
            "production_speed_industrial_complex_factor" to "Civ. factory build", "production_speed_arms_factory_factor" to "Mil. factory build", "trade_opinion_factor" to "Trade opinion")
    }
}
