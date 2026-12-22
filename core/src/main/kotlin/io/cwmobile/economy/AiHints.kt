package io.cwmobile.economy

import io.cwmobile.data.TechDef

/**
 * What the AI economy needs to know from the strategy layer (common/ai_strategy, plans): set by the script world as [EconomySim.aiHints]; null in
 * tests that run the economy alone (the economy AI then uses its plain defaults).
 */
interface AiEconomyHints {
    /** 0 peace, 1 preparing for a war (prepare_for_war strategy, a war goal in hand, a justification running), 2 at war. */
    fun warState(tag: String): Int
    /** Sum of the active strategy entries of [type] for [id] (see io.cwmobile.ai.AiBrain.value). */
    fun value(tag: String, type: String, id: String? = null): Double
    /** id -> value of every active entry of [type]. */
    fun targets(tag: String, type: String): Map<String, Double>
    /** Weight of researching [t] for [tag]: its `ai_will_do`, the research weights of the country's plan and `research_weight_factor` strategies. 0 = never. */
    fun techWeight(tag: String, t: TechDef): Double
}
