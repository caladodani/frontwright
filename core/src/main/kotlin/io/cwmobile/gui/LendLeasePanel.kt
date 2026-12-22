package io.cwmobile.gui

import java.util.Locale

/**
 * Lend-lease: the game's trade offer window (interface/countrytradeview.gui `tradeoffer_window`) used to send equipment from the stockpile of the player to
 * [target] (see [io.cwmobile.economy.LendLease] for the rules). The arrows pick the equipment (the biggest stocks first), the +/- buttons the amount.
 * Opened from the diplomacy window of a country.
 */
class LendLeasePanel(env: PanelEnv) : GuiPanel(env, "lendlease", "interface/countrytradeview.gui", "tradeoffer_window") {
    override val hidden = listOf("buy_slider", "trade_reset", "warning_icon", "min_amount", "convoys_icon_bg", "buy_needed_amount_button", "resources_icon", "flags", "convoys_icon", "civilian_factory_icon")

    companion object { var next: String? = null }

    var target: String = ""
    private var index = 0
    private var amount = 0.0

    private fun stocks(): List<Pair<String, Double>> {
        val e = env.economy()?.eco(session.playerTag) ?: return emptyList()
        return e.stock.entries.filter { it.value >= 1.0 }.sortedByDescending { it.value }.map { it.key to it.value }
    }

    override fun build(r: GuiNode) {
        r.center()
        fun btn(label: String, x: Float, y: Float, w: Float, f: () -> Unit) {
            val b = ButtonNode("cw_ll_$label")
            b.sprite = "GFX_button_123x34"; b.font = "hoi_16mbs"; b.textMarkup = label
            b.wDim = Dim(w, false); b.hDim = Dim(34f, false); b.x = x; b.y = y
            b.onClick = { f() }
            r.add(b)
        }
        btn("<", 30f, 150f, 50f) { index = if (index <= 0) Math.max(0, stocks().size - 1) else index - 1; amount = 0.0; refresh() }
        btn(">", 440f, 150f, 50f) { index = if (index + 1 >= stocks().size) 0 else index + 1; amount = 0.0; refresh() }
        for ((i, p) in listOf("-100" to -100.0, "-10" to -10.0, "+10" to 10.0, "+100" to 100.0).withIndex()) btn(p.first, 60f + i * 96f, 312f, 66f) { amount = (amount + p.second).coerceIn(0.0, maxAmount()); refresh() }
        r.button("send_button")?.onClick = { send() }
        r.button("cancel_button")?.onClick = { env.close() }
    }

    override fun hide() { super.hide() }

    private fun maxAmount(): Double { val s = stocks().getOrNull(index) ?: return 0.0; return Math.floor(s.second) }

    fun open(tag: String): Boolean { target = tag; index = 0; amount = 0.0; return show() }

    override fun refresh() {
        val r = root ?: return
        val sim = env.economy()
        val tag = session.playerTag
        next?.let { target = it; index = 0; amount = 0.0; next = null }
        r.setText("country", "§H" + (if (target.isEmpty()) "Lend-lease" else data.countryName(target)) + "§!")
        (r.find("player_flag") as? IconNode)?.flagTag = target.ifEmpty { tag }
        if (sim == null) { r.setText("trade", "The economy is still loading"); return }
        val list = stocks()
        if (index >= list.size) index = 0
        val cur = list.getOrNull(index)
        if (cur == null) { r.setText("trade", "Your stockpile is empty"); r.setText("max_amount", "0"); return }
        amount = amount.coerceIn(0.0, Math.floor(cur.second))
        r.setText("trade", "§Y${lc(cur.first)}§!\nIn stock ${String.format(Locale.US, "%,d", cur.second.toInt())}\nSending ${amount.toInt()}")
        val sea = !sim.landAdjacent(tag, target)
        val need = if (sea) amount * io.cwmobile.economy.EcoRules.LEND_CONVOYS_PER_UNIT else 0.0
        r.setText("convoys_description", if (sea) "Sea route: ${io.cwmobile.economy.EcoRules.SHIP_DAYS_SEA.toInt()} days, ${String.format(Locale.US, "%.1f", need)} convoys held (${String.format(Locale.US, "%.1f", Math.max(0.0, sim.convoys(tag) - sim.lend.convoysInUse(tag)))} free)" else "Land border: ${io.cwmobile.economy.EcoRules.SHIP_DAYS_LAND.toInt()} days, no convoys")
        r.setText("factories_description", "A gift: the equipment does not come back")
        r.setText("max_amount", maxAmount().toInt().toString())
        r.setText("traded_nations_label", "")
    }

    private fun send() {
        val sim = env.economy() ?: return
        val cur = stocks().getOrNull(index) ?: return
        if (amount < 1.0) { env.toast("Set an amount first"); return }
        val err = sim.lend.send(session.playerTag, target, cur.first, amount)
        env.toast(if (err == null) "${amount.toInt()} ${lc(cur.first)} sent to ${data.countryName(target)}" else "Lend-lease refused: $err")
        if (err == null) { amount = 0.0; refresh() }
    }
}
