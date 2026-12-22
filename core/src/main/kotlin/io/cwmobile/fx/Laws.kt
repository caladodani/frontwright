package io.cwmobile.fx

import io.cwmobile.data.IdeaDef
import io.cwmobile.game.Tri

/** One law of a category as the law window shows it. */
class LawOption(val id: String, val category: String, val cost: Int, val current: Boolean, val allowed: Boolean, val available: Boolean, val reason: String?, val default: Boolean)

/**
 * Country laws: economy, trade and mobilisation (`common/ideas` categories with `law = yes`). Switching a law costs the idea's `cost` political power, changed by
 * the `<category>_cost_factor` modifier of the country (SIMPLIFIED: the game also has `removal_cost`; here the cost of the new law is the whole price).
 * A law can be taken when its `allowed` script is true (a law with `allowed = { always = no }` can only be given by scripts), its `available` script is true
 * and the law being left passes its `allowed_to_remove` script. `on_add` / `on_remove` effects are NOT run (their effect would be missing here), and
 * `cancel_if_invalid` is ignored. The effects reach the simulations through the idea modifiers (conscription, consumer goods, factory output,
 * construction speed, training time, trade `min_export` and the others the economy reads); modifiers nothing reads (fuel, energy, tension) are listed
 * in the window but have no effect.
 *
 * AI: once a month an AI country with spare political power switches to the law of its category with the most "military" weight
 * (conscription, factory output) while at war, or back to the most "civilian" one when its war support is low; this is an engine rule, not the `ai_will_do` scripts.
 */
class LawSystem(private val fx: FxWorld) {
    val categories = listOf("economy", "trade_laws", "mobilization_laws")
    private val data get() = fx.data

    fun ideasOf(category: String): List<IdeaDef> = data.ideas.values.filter { it.category == category && it.law }

    private fun ok(b: io.cwmobile.script.Block?, tag: String): Boolean = b == null || fx.conditions.evalLenient(b, Scope(tag)) != Tri.FALSE

    /** The law of [category] the country has now (an idea it holds), or null (then the category default counts). */
    fun current(tag: String, category: String): String? = fx.state(tag).ideas.firstOrNull { data.ideas[it]?.let { d -> d.law && d.category == category } == true }

    fun default(category: String): String? = ideasOf(category).firstOrNull { it.raw?.bool("default") == true }?.id

    fun costOf(tag: String, id: String): Int {
        val d = data.ideas[id] ?: return 0
        val base = d.raw?.double("cost") ?: 0.0
        return Math.max(0.0, base * (1.0 + fx.mod(tag, "${d.category}_cost_factor"))).toInt()
    }

    /** All laws of [category] for [tag], most expensive last; laws the country can never take (`allowed` false) are left out unless it holds them. */
    fun options(tag: String, category: String): List<LawOption> {
        val cur = current(tag, category) ?: default(category)
        val curDef = cur?.let { data.ideas[it] }
        val canLeave = curDef == null || ok(curDef.raw?.block("allowed_to_remove"), tag)
        val out = ArrayList<LawOption>()
        for (d in ideasOf(category)) {
            val isCur = d.id == cur
            val allowed = ok(d.raw?.block("allowed"), tag)
            if (!allowed && !isCur) continue
            val avail = ok(d.raw?.block("available"), tag)
            val cost = costOf(tag, d.id)
            val reason = when {
                isCur -> null
                !avail -> "Not available now."
                !canLeave -> "The current law cannot be left yet."
                fx.state(tag).pp < cost -> "Needs $cost political power."
                else -> null
            }
            out.add(LawOption(d.id, category, cost, isCur, allowed, avail, reason, d.raw?.bool("default") == true))
        }
        return out.sortedWith(compareBy({ it.cost }, { it.id }))
    }

    /** Switch to law [id] for [tag]. Returns null on success, else the reason. */
    fun change(tag: String, id: String): String? {
        val d = data.ideas[id] ?: return "unknown law"
        if (!d.law || d.category !in categories) return "not a country law"
        val o = options(tag, d.category).firstOrNull { it.id == id } ?: return "this law is not open to your country"
        if (o.current) return "already in force"
        if (o.reason != null) return o.reason
        fx.addPp(tag, -o.cost.toDouble())
        fx.addIdea(tag, id)
        return null
    }

    /** Monthly AI law choice (see the class comment). */
    fun aiMonthly(tag: String) {
        if (tag == fx.playerTag) return
        val atWar = fx.host?.atWar(tag) == true
        val ws = fx.warSupport(tag)
        for (cat in categories) {
            if (cat == "trade_laws") continue
            val opts = options(tag, cat).filter { it.reason == null && !it.current }
            if (opts.isEmpty()) continue
            fun weight(o: LawOption): Double {
                val m = data.ideas[o.id]?.modifier ?: return 0.0
                return (m.double("conscription") ?: 0.0) * 20.0 + (m.double("industrial_capacity_factory") ?: 0.0) * 3.0 - (m.double("consumer_goods_expected_value") ?: 0.0) * 4.0 + (m.double("production_speed_buildings_factor") ?: 0.0)
            }
            val cur = current(tag, cat) ?: default(cat)
            val curW = cur?.let { data.ideas[it] }?.let { weight(LawOption(it.id, cat, 0, true, true, true, null, false)) } ?: 0.0
            val best = (if (atWar && ws > 0.3) opts.maxByOrNull { weight(it) } else if (!atWar && ws < 0.2) opts.minByOrNull { weight(it) } else null) ?: continue
            val better = if (atWar) weight(best) > curW + 0.01 else weight(best) < curW - 0.01
            if (better) change(tag, best.id)
        }
    }
}
