package io.cwmobile.ai

import io.cwmobile.data.TechDef
import io.cwmobile.economy.AiEconomyHints
import io.cwmobile.fx.FxWorld

/**
 * [AiEconomyHints] over the strategy layer of one [FxWorld].
 *
 * Research weight of a technology = its `ai_will_do` (base x factor, matching modifiers; 1 when absent) x (1 + the plan's research weight of its
 * categories and folder / [CATEGORY_SCALE] + the `research_weight_factor` strategies that name the tech, a category, a unit or an equipment / 100).
 * A country without a plan research list uses the generic `ai_focus_war_production` + `ai_focus_military_equipment` groups of common/ai_focuses.
 * The `ai_research_weights` of the technology (offensive, defensive...) are multiplied with the same research weights and added to the category bonus.
 * SIMPLIFIED (engine, not the PC rules): the PC also divides by the research slot cost and uses the AI focus group a country has chosen; this engine
 * has no choice of focus group.
 */
class AiHintsImpl(private val fx: FxWorld) : AiEconomyHints {
    private val warCache = HashMap<String, Pair<Long, Int>>()
    private val techCache = HashMap<String, Pair<Long, Double>>()

    override fun warState(tag: String): Int {
        val today = fx.today
        warCache[tag]?.let { if (it.first == today) return it.second }
        val host = fx.host
        val dip = fx.dip
        val s = when {
            host?.atWar(tag) == true -> 2
            fx.ai.targets(tag, "prepare_for_war").any { it.value > 0.0 } || dip.goals.any { it.actor == tag } || dip.justifying.values.any { it.actor == tag } || fx.state(tag).wargoals.isNotEmpty() -> 1
            else -> 0
        }
        warCache[tag] = today to s
        return s
    }

    override fun value(tag: String, type: String, id: String?): Double = fx.ai.value(tag, type, id)
    override fun targets(tag: String, type: String): Map<String, Double> = fx.ai.targets(tag, type)

    private val genericResearch: Map<String, Double> by lazy {
        val m = HashMap<String, Double>()
        for (g in listOf("ai_focus_war_production", "ai_focus_military_equipment")) fx.ai.data.focusGroups[g]?.forEach { (k, v) -> m.merge(k, v, Double::plus) }
        m
    }

    override fun techWeight(tag: String, t: TechDef): Double {
        val today = fx.today
        val key = tag + "|" + t.id
        techCache[key]?.let { if (it.first > today) return it.second }
        val plan = fx.ai.planOf(tag)
        val research = plan?.research?.takeIf { it.isNotEmpty() } ?: genericResearch
        var bonus = research[t.folder.removeSuffix("_folder")] ?: 0.0
        for (c in t.categories) bonus += research[c] ?: 0.0
        // `ai_research_weights` of the technology against the research weights of the country (a negative one holds a technology back)
        for ((k, tw) in t.aiResearchWeights) bonus += tw * (research[k] ?: 0.0)
        var rwf = 0.0
        for ((id, v) in fx.ai.targets(tag, "research_weight_factor")) if (id == t.id || id in t.categories || id in t.subunits || id in t.equipments) rwf += v
        val base = if (t.aiWill == null) 1.0 else fx.aiWeightOf(t.aiWill, tag)
        val w = base * Math.max(0.0, 1.0 + bonus / CATEGORY_SCALE + rwf / 100.0)
        techCache[key] = (today + 20) to w
        return w
    }

    companion object {
        const val CATEGORY_SCALE = 10.0
    }
}
