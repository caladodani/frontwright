package io.cwmobile.gui

import java.util.Locale

/**
 * interface/countrytradeview.gui bound to the trade book of the economy (see [io.cwmobile.economy.TradeBook] for the rules and every simplification).
 * The resource strip shows produced, imported, exported, used by the production lines and the balance. Tapping a resource lists the countries with
 * something to sell (the game's `country_trade_entry` rows); tapping a country opens the game's trade offer window where the amount a day is set with
 * the +/- buttons (the game's slider is not draggable here) and sent. The window title strip shows the civilian factories left for trade.
 */
class TradePanel(env: PanelEnv) : GuiPanel(env, "trade", "interface/countrytradeview.gui", "countrytradeview") {
    override val hidden = listOf("tradeoffer_window", "country_filters", "trade_back", "sort_country", "sort_export", "sort_request", "sort_convoys", "filters")

    private var sel: String? = null
    private var offer: GuiNode? = null
    private var offerSeller = ""
    private var offerAmount = 0.0
    private var dirty = false
    private var seenVersion = -1
    private var seenTrade = -1

    override fun build(r: GuiNode) {
        (r.find("trade") as? ContainerNode)?.let { it.y = 330f }
        // debug extras for screenshots: -Dcw.tradesel=steel selects a resource, -Dcw.tradeoffer=SWE opens the offer window to that seller
        System.getProperty("cw.tradesel")?.let { sel = it }
    }

    private var debugOfferDone = System.getProperty("cw.tradeoffer") == null

    override fun hide() { closeOffer(); super.hide() }

    private fun closeOffer() { offer?.let { removeExtra(it) }; offer = null }

    private fun sim() = env.economy()

    private fun fmt(d: Double) = if (Math.abs(d - Math.rint(d)) < 0.005) String.format(Locale.US, "%.0f", d) else String.format(Locale.US, "%.1f", d)

    override fun refresh() { val t0 = System.nanoTime(); try { fillAll() } finally { io.cwmobile.Perf.slow("panel.trade", t0) } }

    private fun fillAll() {
        val r = root ?: return
        dirty = false
        val sim = sim()
        val tag = session.playerTag
        val e = sim?.eco(tag)
        if (sim == null || e == null) { r.setText("factories_total", "-"); return }
        seenVersion = sim.version; seenTrade = sim.trade.version
        val trade = sim.trade
        r.setText("civ_factories", e.civ.toString())
        r.setText("factories_total", e.civ.toString())
        r.setText("factories_used", (e.consumerFactories + Math.ceil(e.tradePaid).toInt()).toString())
        r.setText("factories_available", Math.max(0.0, e.civFree - trade.committed(tag)).let { fmt(it) })
        (r.find("resources") as? ContainerNode)?.find("resources_grid")?.let { g ->
            val grid = g as? GridNode ?: return@let
            grid.clearItems(); grid.slotW = 79f; grid.slotH = 170f; grid.maxPerRow = 7
            for (res in trade.resources) {
                val k = res.id
                val en = env.lib.build("resources_info_entry") ?: continue
                val produced = e.resources[k] ?: 0.0
                val imp = e.imports[k] ?: 0.0
                val exp = e.exports[k] ?: 0.0
                val use = e.resourceUse[k] ?: 0.0
                val bal = produced + imp - exp - use
                en.button("resources_icon")?.let { b ->
                    b.frameOverride = res.iconFrame - 1
                    b.onClick = { sel = k; closeOffer(); dirty = true }
                }
                en.setText("produced", fmt(produced))
                en.setText("imported", fmt(imp)); en.setText("exported", fmt(exp)); en.setText("special_project", "0")
                en.setText("production_line", fmt(use))
                en.setText("needed", (if (bal < -0.05) "§R" else "§G") + fmt(Math.max(0.0, -bal)) + "§!")
                en.setText("balance", (if (bal >= -0.05) "§G+" else "§R") + fmt(bal) + "§!")
                en.hideAll("neededType")
                en.button("cancel_imports")?.let { c ->
                    c.visible = imp > 0.0
                    c.onClick = { trade.cancelAll(tag, k); env.toast("Imports of ${lc(k)} cancelled"); dirty = true }
                }
                en.tooltipProvider = {
                    "§Y${lc(k)}§!\nProduced by your states: ${fmt(produced)} (infrastructure included)\nBought: ${fmt(imp)}   sold: ${fmt(exp)}\nUsed by the production lines: ${fmt(use)}\n" +
                        "You can sell ${fmt(Math.max(0.0, trade.available(tag, k)))} more (${(trade.minExport(tag) * 100).toInt()}% of the spare, your trade law)\nA unit a day costs ${res.cic} civilian factories" +
                        (if (sel == k) "\n§GSelected: the sellers are listed below.§!" else "\nTap the icon to list the sellers.")
                }
                grid.add(en)
            }
        }
        fillSellers(e)
        r.setText("trade_title", "§H" + lc("TRADE_TITLE", "Trade") + "§!")
        offer?.let { fillOffer() }
    }

    private fun fillSellers(e: io.cwmobile.economy.CountryEco) {
        val r = root ?: return
        val sim = sim() ?: return
        val trade = sim.trade
        val tag = session.playerTag
        val box = r.find("trade") as? ContainerNode ?: return
        val grid = box.find("trade_grid") as? GridNode ?: return
        grid.clearItems(); grid.slotW = 511f; grid.slotH = 45f; grid.maxPerRow = 1; grid.scrollable = true
        val k = sel
        if (k == null) {
            env.lib.build("filter_entry")?.let { f -> f.setText("name", "Tap a resource above to see who sells it"); grid.add(f) }
            return
        }
        val rows = sim.countries.values.filter { it.tag != tag }.mapNotNull { c ->
            val av = trade.available(c.tag, k)
            val mine = trade.deals.firstOrNull { it.buyer == tag && it.seller == c.tag && it.resource == k }?.amount ?: 0.0
            if (av < 0.5 && mine <= 0.0) null else Triple(c.tag, av, mine)
        }.sortedWith(compareByDescending<Triple<String, Double, Double>> { it.third > 0 }.thenByDescending { it.second }).take(40)
        if (rows.isEmpty()) env.lib.build("filter_entry")?.let { f -> f.setText("name", "Nobody has ${lc(k)} to spare"); grid.add(f) }
        val info = trade.info(k)
        for ((t, av, mine) in rows) {
            val en = env.lib.build("country_trade_entry") ?: continue
            en.button("country_flag")?.let { b ->
                b.flagTag = t
                b.onClick = { openOffer(t) }
            }
            en.setText("country", data.countryName(t))
            en.setText("available_export", fmt(av + mine))
            en.setText("exported", if (mine > 0) "§G" + fmt(mine) + "§!" else "0")
            val sea = trade.seaRoute(tag, t)
            en.setText("convoys", if (sea) "§Y" + String.format(Locale.US, "%.1f", (info?.convoys ?: 0.1) * Math.max(1.0, mine)) + "§! sea" else "land")
            val op = trade.opinion(t, tag)
            val deal = trade.deals.firstOrNull { it.buyer == tag && it.seller == t && it.resource == k }
            val flow = if (deal == null) "" else "\nDelivering ${fmt(deal.delivered)} of ${fmt(deal.amount)} a day" + when (deal.limit) { "convoys" -> " (§Rwaiting for convoys§!)"; "factories" -> " (§Rnot enough civilian factories§!)"; "seller" -> " (§Rseller has less to spare§!)"; else -> "" }
            en.tooltipProvider = { "§Y${data.countryName(t)}§!\nSpare ${lc(k)} for sale: ${fmt(av)} a day\nYou buy: ${fmt(mine)}\nTrade opinion of you: ${op.toInt()}" + flow + "\n" + (if (sea) "Sea route: needs convoys" else "Land border: no convoys") + "\nTap the flag to trade." }
            grid.add(en)
        }
    }

    // ------------------------------------------------------------------ offer window

    private fun openOffer(seller: String) {
        val k = sel ?: return
        val sim = sim() ?: return
        closeOffer()
        val w = env.lib.build("tradeoffer_window") ?: return
        w.hideAll("buy_slider", "trade_reset", "warning_icon", "min_amount", "convoys_icon_bg")
        w.center()
        offerSeller = seller
        offerAmount = sim.trade.deals.firstOrNull { it.buyer == session.playerTag && it.seller == seller && it.resource == k }?.amount ?: 0.0
        val steps = listOf("-10" to -10.0, "-1" to -1.0, "+1" to 1.0, "+10" to 10.0)
        for ((i, s) in steps.withIndex()) {
            val b = ButtonNode("cw_amount_${s.first}")
            b.sprite = "GFX_button_123x34"; b.font = "hoi_16mbs"; b.textMarkup = s.first
            b.wDim = Dim(66f, false); b.hDim = Dim(34f, false)
            b.x = 60f + i * 96f; b.y = 312f
            b.onClick = { offerAmount = (offerAmount + s.second).coerceIn(0.0, maxAmount()); fillOffer() }
            w.add(b)
        }
        w.button("buy_needed_amount_button")?.onClick = {
            val e = sim.eco(session.playerTag)
            offerAmount = ((e?.deficit?.get(k) ?: 0.0) + 0.5).coerceAtMost(maxAmount()).let { Math.ceil(it) }.coerceAtMost(maxAmount())
            fillOffer()
        }
        w.button("send_button")?.onClick = { sendOffer() }
        w.button("cancel_button")?.onClick = { closeOffer() }
        addExtra(w)
        w.visible = true
        offer = w
        fillOffer()
    }

    /** The most a day that can be asked: the seller's spare plus what is already bought there, and what the free factories pay. */
    private fun maxAmount(): Double {
        val k = sel ?: return 0.0
        val sim = sim() ?: return 0.0
        val tag = session.playerTag
        val e = sim.eco(tag) ?: return 0.0
        val mine = sim.trade.deals.firstOrNull { it.buyer == tag && it.seller == offerSeller && it.resource == k }?.amount ?: 0.0
        val byFactories = (e.civFree - sim.trade.committed(tag) + mine * sim.trade.cicOf(k)) / sim.trade.cicOf(k)
        return Math.floor(Math.max(0.0, Math.min(sim.trade.available(offerSeller, k) + mine, byFactories)))
    }

    private fun fillOffer() {
        val w = offer ?: return
        val k = sel ?: return
        val sim = sim() ?: return
        val tag = session.playerTag
        val trade = sim.trade
        val e = sim.eco(tag) ?: return
        w.setText("country", "§H" + data.countryName(offerSeller) + "§!")
        (w.find("player_flag") as? IconNode)?.flagTag = offerSeller
        (w.find("resources_icon") as? IconNode)?.frame = ((trade.info(k)?.iconFrame ?: 1) - 1).coerceAtLeast(0)
        w.setText("trade", "§Y${lc(k)}§!\nBuying ${fmt(offerAmount)} a day")
        val sea = trade.seaRoute(tag, offerSeller)
        val per = trade.info(k)?.convoys ?: 0.1
        w.setText("convoys_description", if (sea) "Sea route: ${String.format(Locale.US, "%.1f", offerAmount * per)} convoys needed, ${fmt(sim.convoys(tag))} available" else "Land border: no convoys needed")
        val cost = offerAmount * trade.cicOf(k)
        w.setText("factories_description", "${String.format(Locale.US, "%.1f", cost)} civilian factories of ${fmt(Math.max(0.0, e.civFree - trade.committed(tag)))} free")
        w.setText("max_amount", fmt(maxAmount()))
        val op = trade.opinion(offerSeller, tag)
        w.setText("traded_nations_label", "Trade opinion ${op.toInt()}")
        (w.find("flags_grid") as? GridNode)?.let { g ->
            g.clearItems()
            for (d in trade.importsOf(tag).filter { it.resource == k }) {
                val f = IconNode("cw_flag_${d.seller}"); f.sprite = "GFX_flag_small2"; f.flagTag = d.seller; f.wDim = Dim(45f, false); f.hDim = Dim(31f, false)
                f.tooltipProvider = { "${data.countryName(d.seller)}: ${fmt(d.amount)} a day" }
                g.add(f)
            }
        }
    }

    private fun sendOffer() {
        val k = sel ?: return
        val sim = sim() ?: return
        val tag = session.playerTag
        val trade = sim.trade
        val existing = trade.deals.firstOrNull { it.buyer == tag && it.seller == offerSeller && it.resource == k }
        if (offerAmount <= 0.0) {
            if (existing != null) { trade.cancel(existing.id); env.toast("Deal with ${data.countryName(offerSeller)} ended") }
            else env.toast("Set an amount first")
        } else if (existing != null) {
            val got = trade.setAmount(existing.id, offerAmount)
            env.toast("${data.countryName(offerSeller)}: ${fmt(got)} a day of ${lc(k)}")
        } else {
            val res = trade.request(tag, offerSeller, k, offerAmount)
            env.toast(if (res.deal != null) "${data.countryName(offerSeller)}: ${res.message}" else "${data.countryName(offerSeller)} refuses: ${res.message}")
        }
        closeOffer()
        dirty = true
    }

    override fun tick(delta: Float) {
        val sim = sim() ?: return
        if (!debugOfferDone && shown && sim.eco(session.playerTag) != null) { debugOfferDone = true; System.getProperty("cw.tradeoffer")?.let { openOffer(it) } }
        if (dirty || sim.version != seenVersion || sim.trade.version != seenTrade) refresh()
    }
}
