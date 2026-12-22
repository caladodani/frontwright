package io.cwmobile.economy

import io.cwmobile.data.Defines
import io.cwmobile.data.EquipmentDef
import io.cwmobile.data.GameData
import io.cwmobile.data.GameDate
import io.cwmobile.data.Politics
import io.cwmobile.data.TechDef

/**
 * Every number the economy simulation uses, read at runtime from the user's own data (common/defines NProduction / NCountry /
 * NTechnology, common/ideas laws, common/units/equipment, common/technologies, common/buildings). Nothing is hard coded except the
 * fallbacks used when a define is missing (the values of the install this was written against).
 */
class EconomyDefs(val data: GameData) {
    private val root = data.root
    private fun n(name: String, d: Double) = Defines.number(root, name, d)

    /** Daily IC of one powered military / civilian factory (POWERED_FACTORY_SPEED_MIL / POWERED_FACTORY_SPEED). Energy is not modelled, every factory counts as powered. */
    val milFactorySpeed = n("POWERED_FACTORY_SPEED_MIL", 4.5)
    val civFactorySpeed = n("POWERED_FACTORY_SPEED", 5.0)
    val startEfficiency = n("BASE_FACTORY_START_EFFICIENCY_FACTOR", 10.0)
    val maxEfficiency = n("BASE_FACTORY_MAX_EFFICIENCY_FACTOR", 50.0)
    val efficiencyGain = n("BASE_FACTORY_EFFICIENCY_GAIN", 1.0)
    val efficiencyLossUnused = n("EFFICIENCY_LOSS_PER_UNUSED_DAY", 1.0)
    val maxMilFactoriesPerLine = n("MAX_MIL_FACTORIES_PER_LINE", 150.0).toInt()
    val maxCivFactoriesPerProject = n("MAX_CIV_FACTORIES_PER_LINE", 15.0).toInt()
    val lackPenalty = n("PRODUCTION_RESOURCE_LACK_PENALTY", -0.05)
    val baseResearchSlots = n("BASE_RESEARCH_SLOTS", 2.0).toInt()
    val baseTechCost = n("BASE_TECH_COST", 110.0)
    val aheadPenalty = n("BASE_YEAR_AHEAD_PENALTY_FACTOR", 2.0)
    val researchSaved = n("BASE_RESEARCH_POINTS_SAVED", 30.0)
    val populationGrowth = n("POPULATION_YEARLY_GROWTH_BASE", 0.015)
    val minConsumerFactories = n("MINIMUM_NUMBER_OF_FACTORIES_TAKEN_BY_CONSUMER_GOODS_VALUE", 1.0).toInt()
    val consumerFactoriesMinShare = n("MINIMUM_NUMBER_OF_FACTORIES_TAKEN_BY_CONSUMER_GOODS_PERCENT", 0.1)

    /** Engine numbers that are NOT game values (documented in the README). */
    companion object {
        /** Efficiency growth per day, in percentage points: [efficiencyGain] x this x (cap - eff) / cap. */
        const val EFFICIENCY_GROWTH_SCALE = 2.0
        /** A line never runs below this share of its speed because of missing resources (stand-in for the imports the PC allows). */
        const val MIN_RESOURCE_FACTOR = 0.25
        /** A trained division deploys once it can be filled at least this much. */
        const val MIN_DEPLOY_FILL = 0.2
        /** The starting manpower pool is never below this share of the recruitable population. */
        const val MIN_START_POOL_SHARE = 0.2
        /** Fallback conscription share (the `volunteer_only` law) for a country without a law idea. */
        const val DEFAULT_CONSCRIPTION = 0.015
        /** Fallback consumer goods share (the `civilian_economy` law). */
        const val DEFAULT_CONSUMER = 0.35
    }

    /** Idea id -> `conscription` modifier for the mobilization laws, and idea id -> `consumer_goods_expected_value`. */
    val conscriptionLaws: Map<String, Double>
    val consumerLaws: Map<String, Double>
    init {
        val c = HashMap<String, Double>()
        val g = HashMap<String, Double>()
        try {
            for ((id, def) in data.ideas) {
                val m = def.modifier ?: continue
                if (def.category == "mobilization_laws") m.double("conscription")?.let { c[id] = it }
                m.double("consumer_goods_expected_value")?.let { g[id] = it }
            }
        } catch (_: Throwable) { }
        conscriptionLaws = c; consumerLaws = g
    }

    /** Ideas of [tag] at [date] (history `add_ideas`, later ones win inside a law category). */
    fun lawsOf(tag: String, date: GameDate): Pair<Double, Double> {
        var conscription = DEFAULT_CONSCRIPTION
        var consumer = DEFAULT_CONSUMER
        for (id in try { Politics.ideasOf(data, tag, date) } catch (_: Throwable) { emptyList() }) {
            conscriptionLaws[id]?.let { conscription = it }
            consumerLaws[id]?.let { consumer = it }
        }
        return conscription to consumer
    }

    // ---------------------------------------------------------------- equipment

    /**
     * Equipment that exists only at run time: the aircraft designs of the countries (io.cwmobile.air). [equipment] answers them by id (a design that was not
     * built yet is read from the history on the first lookup), [runtimeDesigns] lists the ones a country may build today, [equipmentName] gives their
     * display name, and [hideEquipment] hides the plain airframe and legacy plane entries of the equipment files that designs replace.
     */
    var runtimeEquipment: (String) -> EquipmentDef? = { null }
    var runtimeDesigns: (String) -> List<EquipmentDef> = { emptyList() }
    var equipmentName: (String) -> String? = { null }
    var equipmentIcon: (String) -> String? = { null }
    var hideEquipment: (EquipmentDef) -> Boolean = { false }
    /** The design that stands in for a hidden legacy plane equipment in a start production line of [tag] (null drops the line). */
    var mapStartEquipment: (String, EquipmentDef, Set<String>) -> String? = { _, e, _ -> e.id }

    private class Overlay(val base: Map<String, EquipmentDef>, val extra: () -> ((String) -> EquipmentDef?)) : Map<String, EquipmentDef> by base {
        override fun get(key: String): EquipmentDef? = base[key] ?: (if (key.startsWith("pd:")) extra()(key) else null)
        override fun containsKey(key: String): Boolean = get(key) != null
    }

    val equipment: Map<String, EquipmentDef> by lazy { Overlay(data.equipment) { runtimeEquipment } }

    /** Equipment id -> technologies that unlock it. */
    val unlockedBy: Map<String, List<String>> by lazy {
        val m = HashMap<String, MutableList<String>>()
        for (t in data.techs.values) for (e in t.equipments) m.getOrPut(e) { ArrayList() }.add(t.id)
        m
    }

    /** Production category of an equipment: `equipment` (infantry side), `armor`, `air` or `naval`. */
    fun categoryOf(e: EquipmentDef?): String {
        val id = e?.id ?: return "equipment"
        val ic = e.interfaceCategory ?: ""
        val type = e.type ?: ""
        return when {
            ic.contains("ship") || ic.contains("naval") || type.contains("ship") || type.contains("submarine") || type.contains("destroyer") || type.contains("cruiser") || type.contains("carrier") || type.contains("battleship") || type.contains("convoy") -> "naval"
            ic.contains("air") || type.contains("fighter") || type.contains("bomber") || type.contains("cas") || type.contains("plane") || type.contains("rocket") && ic.contains("air") -> "air"
            id.contains("tank") || id.contains("armor") || id.contains("spg") || type.contains("armor") || type.contains("tank") -> "armor"
            else -> "equipment"
        }
    }

    /** Archetype an equipment variant belongs to (the `need` key of battalions); an archetype is its own. */
    fun archetypeOf(id: String): String = equipment[id]?.archetype ?: id

    /** True for an equipment the land/air production panel can build (naval is dockyard work and not simulated). */
    fun producible(e: EquipmentDef): Boolean = e.buildable && !e.isArchetype && e.buildCostIc > 0.0 && categoryOf(e) != "naval" && !hideEquipment(e)

    /** Equipment of [tag] it may produce at [date]: unlocked by a researched technology, (equipment no technology unlocks is not offered). */
    fun available(researched: Set<String>, @Suppress("UNUSED_PARAMETER") date: GameDate): List<EquipmentDef> {
        val out = ArrayList<EquipmentDef>()
        for (e in equipment.values) {
            if (!producible(e)) continue
            val techs = unlockedBy[e.id]
            // no technology unlocks it: it comes from a script or a DLC feature (helicopters, missiles, convoys...) and is not buildable here
            val ok = !techs.isNullOrEmpty() && techs.any { it in researched }
            if (ok) out.add(e)
        }
        return out
    }

    // ---------------------------------------------------------------- research

    /** Research cost in points: tech `research_cost` x BASE_TECH_COST, times (1 + years ahead x BASE_YEAR_AHEAD_PENALTY_FACTOR). SIMPLIFIED reading of the define. */
    fun techCost(t: TechDef, date: GameDate): Double {
        val ahead = Math.max(0, t.startYear - date.year)
        return t.cost * baseTechCost * (1.0 + ahead * aheadPenalty)
    }
}
