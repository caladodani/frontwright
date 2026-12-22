package io.cwmobile.economy

/** A standing resource deal: [buyer] imports up to [amount] units a day of [resource] from [seller]. [delivered] is what the last day actually moved. */
class TradeDeal(val id: Int, val seller: String, val buyer: String, val resource: String, var amount: Double, val startDay: Int) {
    var delivered = 0.0
    var limit = ""
}

class DealSave(val id: Int, val seller: String, val buyer: String, val resource: String, val amount: Double, val startDay: Int)
class TradeSave(val deals: List<DealSave>, val nextId: Int, val lastAiDay: Int)

/** Result of asking for a deal. */
class TradeResult(val deal: TradeDeal?, val message: String)

/**
 * Resource trade (SIMPLIFIED; the numbers that exist in the data are used, the PC deal logic is not copied).
 *
 *  - Price (game data, `common/resources`): importing one unit a day of a resource takes `cic` civilian factories (0.125 = 8 units per factory) of the buyer,
 *    and `convoys` convoys per unit when the route is by sea. Neighbours by land need no convoys (this engine's route rule: the two countries share a land
 *    border; no real route finding). The convoys are the buyer's `NavalAirWorld` convoys, scaled by their efficiency; with no convoys sea deals do not flow.
 *  - What a seller offers: (produced - used by its own production lines) x `min_export` of its trade law (`common/ideas` trade_laws; the default law when it has none).
 *  - The exporter keeps [EcoRules.EXPORT_FACTORY_SHARE] of the factories the buyer pays as traded civilian factories (the PC split is not modelled).
 *  - Trade opinion is an engine number: [opinion] adds faction, ideology, subject and deal-age terms; the seller's `trade_opinion_factor` scales the deal-age part and
 *    `faction_trade_opinion_factor` the faction part. A seller refuses below [MIN_OPINION], at war, or when it has nothing to spare.
 *  - Not modelled: price levels, purchase contracts of equipment (NMarket), market access, special projects, the rule that deals pause when convoys are sunk.
 *  - AI: once a month a country whose production lines miss a resource asks the sellers with the most spare; countries sell whatever the law lets them.
 */
class TradeBook(private val sim: EconomySim) {
    val deals = ArrayList<TradeDeal>()
    private var nextId = 1
    var lastAiDay = -100
    var version = 0; private set

    private val rules get() = sim.rules

    /** Resources in the order of the icon strip. */
    val resources: List<ResourceInfo> = try { EcoData.resources(sim.data.root) } catch (_: Throwable) { emptyList() }
    fun info(id: String) = resources.firstOrNull { it.id == id }

    /** `min_export` of the default trade law. */
    private val defaultMinExport: Double by lazy {
        sim.data.ideas.values.firstOrNull { it.category == "trade_laws" && it.raw?.bool("default") == true }?.modifier?.double("min_export") ?: 0.25
    }

    fun minExport(tag: String): Double = sim.modifiers(tag)["min_export"] ?: defaultMinExport

    // ------------------------------------------------------------ opinion

    /** Trade opinion of [seller] toward [buyer], roughly -100..100 (engine rule). */
    fun opinion(seller: String, buyer: String): Double {
        if (sim.atWarWith(seller, buyer)) return -100.0
        var o = 0.0
        val sm = sim.modifiers(seller)
        if (sim.sameFaction(seller, buyer)) o += 30.0 * (1.0 + (sm["faction_trade_opinion_factor"] ?: 0.0))
        val a = sim.ideologyOf(seller); val b = sim.ideologyOf(buyer)
        if (a != null && b != null) {
            if (a == b) o += 15.0
            else if (a == "democratic" && b != "neutrality" && b != "democratic" || b == "democratic" && a != "neutrality") o -= 20.0
            else if (a != "neutrality" && b != "neutrality") o -= 10.0
        }
        if (sim.isSubjectOf(buyer, seller) || sim.isSubjectOf(seller, buyer)) o += 30.0
        val age = deals.filter { (it.seller == seller && it.buyer == buyer) || (it.seller == buyer && it.buyer == seller) }.maxOfOrNull { sim.day - it.startDay } ?: 0
        o += Math.min(20.0, age / 30.0) * (1.0 + (sm["trade_opinion_factor"] ?: 0.0))
        return o.coerceIn(-100.0, 100.0)
    }

    // ------------------------------------------------------------ offers

    /** Units a day of [resource] [seller] can still sell: spare production x min_export, minus what it already promised. */
    fun available(seller: String, resource: String): Double {
        val e = sim.countries[seller] ?: return 0.0
        val spare = Math.max(0.0, (e.resources[resource] ?: 0.0) - (e.resourceUse[resource] ?: 0.0)) * minExport(seller)
        val promised = deals.filter { it.seller == seller && it.resource == resource }.sumOf { it.amount }
        return Math.max(0.0, spare - promised)
    }

    fun dealsOf(tag: String) = deals.filter { it.seller == tag || it.buyer == tag }
    fun importsOf(tag: String) = deals.filter { it.buyer == tag }
    fun exportsOf(tag: String) = deals.filter { it.seller == tag }

    /** Factories the deals [buyer] asked for would cost if they flowed in full. */
    fun committed(buyer: String): Double = deals.filter { it.buyer == buyer }.sumOf { it.amount * cicOf(it.resource) }

    /** Factories one unit a day of [resource] costs. */
    fun cicOf(resource: String) = info(resource)?.cic ?: 0.125

    fun seaRoute(a: String, b: String) = !sim.landAdjacent(a, b)

    /**
     * [buyer] asks [seller] for [amount] units a day of [resource] (adds to a deal that exists). The answer comes at once: a refusal says why.
     * The buyer must have the civilian factories (not taken by consumer goods) for the whole price.
     */
    fun request(buyer: String, seller: String, resource: String, amount: Double): TradeResult {
        if (buyer == seller) return TradeResult(null, "cannot trade with yourself")
        val be = sim.countries[buyer] ?: return TradeResult(null, "no economy")
        if (sim.countries[seller] == null) return TradeResult(null, "that country has no economy")
        if (info(resource) == null) return TradeResult(null, "unknown resource")
        if (amount <= 0.0) return TradeResult(null, "nothing asked")
        if (sim.atWarWith(seller, buyer)) return TradeResult(null, "at war")
        val op = opinion(seller, buyer)
        if (op < MIN_OPINION) return TradeResult(null, "opinion too low (${op.toInt()})")
        val spare = available(seller, resource)
        if (spare < 1e-6) return TradeResult(null, "nothing to spare")
        val get = Math.min(amount, spare)
        val freeFactories = be.civFree - committed(buyer)
        val maxByFactories = freeFactories / cicOf(resource)
        if (maxByFactories < 0.5) return TradeResult(null, "no free civilian factories")
        val take = Math.min(get, maxByFactories)
        val existing = deals.firstOrNull { it.seller == seller && it.buyer == buyer && it.resource == resource }
        val d = if (existing != null) { existing.amount += take; existing } else TradeDeal(nextId++, seller, buyer, resource, take, sim.day).also { deals.add(it) }
        version++; sim.touch()
        return TradeResult(d, if (take < amount - 1e-6) "got ${take.toInt()} of ${amount.toInt()} units a day" else "agreed")
    }

    fun cancel(id: Int): Boolean {
        val r = deals.removeAll { it.id == id }
        if (r) { version++; sim.touch() }
        return r
    }

    fun cancelAll(buyer: String, resource: String): Int {
        val n = deals.count { it.buyer == buyer && it.resource == resource }
        deals.removeAll { it.buyer == buyer && it.resource == resource }
        if (n > 0) { version++; sim.touch() }
        return n
    }

    /** Change the amount of a deal (0 cancels). Returns the amount now. */
    fun setAmount(id: Int, amount: Double): Double {
        val d = deals.firstOrNull { it.id == id } ?: return 0.0
        if (amount <= 0.0) { cancel(id); return 0.0 }
        val others = deals.filter { it.seller == d.seller && it.resource == d.resource && it.id != id }.sumOf { it.amount }
        val e = sim.countries[d.seller]
        val spare = if (e == null) 0.0 else Math.max(0.0, (e.resources[d.resource] ?: 0.0) - (e.resourceUse[d.resource] ?: 0.0)) * minExport(d.seller) - others
        d.amount = amount.coerceAtMost(Math.max(0.0, spare))
        if (d.amount <= 0.0) { cancel(id); return 0.0 }
        version++; sim.touch()
        return d.amount
    }

    // ------------------------------------------------------------ the daily resolution

    /** Work out what flows today. Needs [CountryEco.resources] and [CountryEco.resourceUse] of the day. */
    fun resolve() {
        for (e in sim.countries.values) { e.imports = emptyMap(); e.exports = emptyMap(); e.tradePaid = 0.0; e.tradeGained = 0.0; e.convoysNeeded = 0.0 }
        if (deals.isEmpty()) return
        // drop deals that cannot continue
        val gone = deals.filter { d -> sim.countries[d.seller] == null || sim.countries[d.buyer] == null || sim.atWarWith(d.seller, d.buyer) }
        if (gone.isNotEmpty()) {
            deals.removeAll(gone.toSet()); version++
            for (g in gone) if (g.buyer == sim.playerTag || g.seller == sim.playerTag) sim.onNews?.invoke(sim.playerTag, "Trade deal of ${g.resource} ended: ${if (sim.atWarWith(g.seller, g.buyer)) "war" else "country gone"}")
        }
        val imp = HashMap<String, HashMap<String, Double>>()
        val exp = HashMap<String, HashMap<String, Double>>()
        // 1. seller side: scale deals so the seller never gives more than it can spare
        val sellerRatio = HashMap<Pair<String, String>, Double>()
        for ((k, list) in deals.groupBy { it.seller to it.resource }) {
            val e = sim.countries[k.first]!!
            val spare = Math.max(0.0, (e.resources[k.second] ?: 0.0) - (e.resourceUse[k.second] ?: 0.0)) * minExport(k.first)
            val total = list.sumOf { it.amount }
            sellerRatio[k] = if (total <= 1e-9) 1.0 else Math.min(1.0, spare / total)
        }
        // 2. buyer side: civilian factories and convoys, in deal order
        val factoriesLeft = HashMap<String, Double>()
        val convoysLeft = HashMap<String, Double>()
        for (d in deals.sortedBy { it.id }) {
            val be = sim.countries[d.buyer]!!
            val left = factoriesLeft.getOrPut(d.buyer) { be.civFree.toDouble() }
            var want = d.amount * (sellerRatio[d.seller to d.resource] ?: 1.0)
            d.limit = if (want < d.amount - 1e-6) "seller" else ""
            val cic = cicOf(d.resource)
            if (want * cic > left) { want = left / cic; d.limit = "factories" }
            val sea = seaRoute(d.seller, d.buyer)
            val per = if (sea) info(d.resource)?.convoys ?: 0.1 else 0.0
            if (per > 0.0) {
                val cl = convoysLeft.getOrPut(d.buyer) { sim.convoys(d.buyer) }
                if (want * per > cl) { want = cl / per; d.limit = "convoys" }
                convoysLeft[d.buyer] = cl - want * per
                be.convoysNeeded += want * per
            }
            want = Math.max(0.0, want)
            factoriesLeft[d.buyer] = left - want * cic
            d.delivered = want
            if (want > 0.0) {
                imp.getOrPut(d.buyer) { HashMap() }.merge(d.resource, want, Double::plus)
                exp.getOrPut(d.seller) { HashMap() }.merge(d.resource, want, Double::plus)
                be.tradePaid += want * cic
                sim.countries[d.seller]!!.tradeGained += want * cic * EcoRules.EXPORT_FACTORY_SHARE
            }
        }
        for ((t, m) in imp) sim.countries[t]?.imports = m
        for ((t, m) in exp) sim.countries[t]?.exports = m
    }

    // ------------------------------------------------------------ AI

    /** Once a month: AI countries whose lines miss a resource ask the sellers with the most spare. */
    fun aiMonthly(day: Int) {
        if (day - lastAiDay < 30) return
        lastAiDay = day
        val sellersCache = HashMap<String, List<Triple<String, Double, Double>>>()
        for (e in sim.countries.values) {
            if (e.tag == sim.playerTag || e.lines.isEmpty() || e.civFree < 2) continue
            // keep half of the free factories for construction (this engine's AI budget)
            val budget = (e.civFree * AI_TRADE_SHARE) - committed(e.tag)
            if (budget < 1.0) continue
            var left = budget
            for (r in resources) {
                val use = e.resourceUse[r.id] ?: 0.0
                if (use <= 0.0) continue
                val have = (e.resources[r.id] ?: 0.0) + (e.imports[r.id] ?: 0.0) - (e.exports[r.id] ?: 0.0)
                val deficit = use - have
                if (deficit < 1.0) continue
                val sellers = sellersCache.getOrPut(r.id) {
                    sim.countries.values.mapNotNull { s ->
                        val av = available(s.tag, r.id)
                        if (av >= 1.0) Triple(s.tag, av, 0.0) else null
                    }.sortedByDescending { it.second }.take(40)
                }
                var need = deficit
                for ((s, _, _) in sellers) {
                    if (need < 1.0 || left < 1.0) break
                    if (s == e.tag || opinion(s, e.tag) < MIN_OPINION) continue
                    val ask = Math.min(need, Math.min(available(s, r.id), left / cicOf(r.id)))
                    if (ask < 1.0) continue
                    val res = request(e.tag, s, r.id, ask)
                    val got = res.deal?.let { Math.min(ask, it.amount) } ?: 0.0
                    if (res.deal != null) { need -= got; left -= got * cicOf(r.id) }
                }
            }
        }
    }

    // ------------------------------------------------------------ save

    fun toSave() = TradeSave(deals.map { DealSave(it.id, it.seller, it.buyer, it.resource, it.amount, it.startDay) }, nextId, lastAiDay)

    fun restore(s: TradeSave?) {
        deals.clear()
        if (s != null) { for (d in s.deals) deals.add(TradeDeal(d.id, d.seller, d.buyer, d.resource, d.amount, d.startDay)); nextId = s.nextId; lastAiDay = s.lastAiDay } else { nextId = 1; lastAiDay = -100 }
        version++
    }

    fun clear() { deals.clear(); nextId = 1; lastAiDay = -100; version++ }

    companion object {
        /** A seller refuses at or below this trade opinion. */
        const val MIN_OPINION = -15.0
        /** Share of its free civilian factories an AI country may spend on imports. */
        const val AI_TRADE_SHARE = 0.5
    }
}
