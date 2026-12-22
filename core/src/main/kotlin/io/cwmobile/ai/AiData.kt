package io.cwmobile.ai

import io.cwmobile.data.DataRoot
import io.cwmobile.script.Block
import io.cwmobile.script.Scalar

/** One `ai_strategy = { type = x id = y value = z ... }` entry of a strategy or plan (common/ai_strategy, common/ai_strategy_plans). */
class AiEntry(val type: String, val id: String?, val value: Double, val raw: Block) {
    /** `target = ...` of the diplo_action_* entries. */
    val target: String? get() = raw.string("target")
}

/** A strategy of common/ai_strategy: switched on by [enable], off by [abort]; [allowed] is the first-step country filter. */
class AiStrategyDef(
    val name: String, val allowed: Block?, val enable: Block?, val abort: Block?, val abortWhenNotEnabled: Boolean, val entries: List<AiEntry>,
)

/**
 * A strategy plan of common/ai_strategy_plans. [focuses] is its `ai_national_focuses` list in priority order, [focusFactors] multiplies the AI
 * weight of single focuses (0 = never take), [research] are the technology folder/category weights, [weight] picks between enabled plans.
 */
class AiPlanDef(
    val name: String, val allowed: Block?, val enable: Block?, val abort: Block?, val focuses: List<String>, val focusFactors: Map<String, Double>,
    val research: Map<String, Double>, val weight: Block?, val entries: List<AiEntry>,
) {
    /** Position of each focus in [focuses] (the first mention counts). */
    val focusIndex: Map<String, Int> by lazy { val m = HashMap<String, Int>(); focuses.forEachIndexed { i, f -> m.putIfAbsent(f, i) }; m }
}

/** The static AI data of the install: loaded once per data root. */
class AiDataSet(
    val strategies: List<AiStrategyDef>,
    val plans: List<AiPlanDef>,
    /** common/ai_focuses: group name (ai_focus_aggressive_GER...) -> research weights. */
    val focusGroups: Map<String, Map<String, Double>>,
    /** common/ai_areas: area name -> strategic region ids. */
    val areas: Map<String, List<Int>>,
)

object AiDataLoader {
    private val cache = HashMap<String, AiDataSet>()

    @Synchronized
    fun load(root: DataRoot): AiDataSet = cache.getOrPut(root.toString()) { read(root) }

    private fun entriesOf(b: Block): List<AiEntry> = b.blocks("ai_strategy").mapNotNull { e ->
        val t = e.string("type") ?: return@mapNotNull null
        AiEntry(t, e.string("id"), e.double("value") ?: 0.0, e)
    }

    private fun numbers(b: Block?): Map<String, Double> {
        val out = LinkedHashMap<String, Double>()
        if (b == null) return out
        for (n in b.keyed()) (n.value as? Scalar)?.asDouble()?.let { out[n.key!!] = it }
        return out
    }

    private fun read(root: DataRoot): AiDataSet {
        val strategies = ArrayList<AiStrategyDef>()
        for (f in root.listFiles("common/ai_strategy", "txt").sortedBy { it.name }) {
            val top = try { root.parse(f).root } catch (_: Throwable) { continue }
            for (n in top.keyed()) {
                val b = n.block ?: continue
                if (!b.has("ai_strategy") && !b.has("enable")) continue
                strategies.add(AiStrategyDef(n.key!!, b.block("allowed"), b.block("enable"), b.block("abort"), b.bool("abort_when_not_enabled") == true, entriesOf(b)))
            }
        }
        val plans = ArrayList<AiPlanDef>()
        for (f in root.listFiles("common/ai_strategy_plans", "txt").sortedBy { it.name }) {
            val top = try { root.parse(f).root } catch (_: Throwable) { continue }
            for (n in top.keyed()) {
                val b = n.block ?: continue
                if (!b.has("ai_national_focuses") && !b.has("enable")) continue
                val foc = b.block("ai_national_focuses")?.items() ?: emptyList()
                plans.add(AiPlanDef(n.key!!, b.block("allowed"), b.block("enable"), b.block("abort"), foc, numbers(b.block("focus_factors")), numbers(b.block("research")), b.block("weight"), entriesOf(b)))
            }
        }
        val groups = LinkedHashMap<String, Map<String, Double>>()
        for (f in root.listFiles("common/ai_focuses", "txt").sortedBy { it.name }) {
            val top = try { root.parse(f).root } catch (_: Throwable) { continue }
            for (n in top.keyed()) { val b = n.block ?: continue; groups[n.key!!] = numbers(b.block("research")) }
        }
        val areas = LinkedHashMap<String, List<Int>>()
        for (f in root.listFiles("common/ai_areas", "txt")) {
            val top = try { root.parse(f).root.block("areas") } catch (_: Throwable) { null } ?: continue
            for (n in top.keyed()) { val b = n.block ?: continue; areas[n.key!!] = b.block("strategic_regions")?.intItems() ?: emptyList() }
        }
        return AiDataSet(strategies, plans, groups, areas)
    }
}
