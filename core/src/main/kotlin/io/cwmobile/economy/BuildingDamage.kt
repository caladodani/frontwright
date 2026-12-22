package io.cwmobile.economy

class DamageSave(val state: Int, val building: String, val levels: Double)

/**
 * Damaged buildings (sabotage by resistance, air raids through [add]). A damaged building level does not work: the factory counts, the
 * infrastructure level (supply, resource bonus, construction cost) all use `level - damaged`. SIMPLIFIED, not the PC rule: damage is kept as
 * a fraction of a level per state and building (the game tracks every level), and the game's own sabotage numbers are in [EcoRules].
 *
 * Repair: the civilian factories of the controller of the state not taken by consumer goods spend up to `INITIAL_ALLOWED_FACTORY_RATIO_FOR_REPAIRS`
 * of themselves on the repair queue before construction. Each factory repairs `BASE_FACTORY_REPAIR x BASE_FACTORY_REPAIR_FACTOR` percent of a level
 * a day (this engine's reading of those two defines), times 1 + the `repair_speed_<building>_factor` modifier (occupation law of the state, ideas),
 * at most `MAX_CIV_FACTORIES_PER_LINE` factories on one building. The queue order is factories, then the rest, infrastructure last.
 */
class BuildingDamage(private val sim: EconomySim) {
    private val map = LinkedHashMap<Int, LinkedHashMap<String, Double>>()
    var version = 0; private set

    fun of(state: Int, building: String): Double = map[state]?.get(building) ?: 0.0
    fun total(state: Int): Double = map[state]?.values?.sum() ?: 0.0
    fun any(): Boolean = map.isNotEmpty()
    fun entries(): List<Triple<Int, String, Double>> = map.flatMap { (s, m) -> m.map { (b, d) -> Triple(s, b, d) } }
    fun inState(state: Int): Map<String, Double> = map[state] ?: emptyMap()

    /** Damage [levels] (fraction of a level) to [building] in [state], never more than the levels it has. Returns the damage applied. */
    fun add(state: Int, building: String, levels: Double): Double {
        if (levels <= 0.0) return 0.0
        val cap = sim.level(state, building).toDouble()
        val m = map.getOrPut(state) { LinkedHashMap() }
        val cur = m[building] ?: 0.0
        val now = Math.min(cap, cur + levels)
        if (now <= 1e-9) { if (m.isEmpty()) map.remove(state); return 0.0 }
        m[building] = now
        version++; sim.touchAgg()
        return now - cur
    }

    fun clear() { map.clear(); version++ }

    private fun rank(b: String) = when (b) { "arms_factory" -> 0; "industrial_complex" -> 1; "dockyard" -> 2; "infrastructure" -> 9; else -> 5 }

    /** Repair for the country [e]; returns the civilian factories it spent. */
    fun repair(e: CountryEco): Int {
        if (map.isEmpty()) return 0
        val rules = sim.rules
        var pool = Math.floor(Math.max(0, e.civ - e.consumerFactories) * rules.repairRatio).toInt()
        if (pool <= 0) return 0
        val mods = sim.modifiers(e.tag)
        val list = entries().filter { (sim.occupation.controllerOf(it.first) ?: sim.currentOwners()[it.first]) == e.tag }
            .sortedWith(compareBy({ rank(it.second) }, { it.first }))
        var used = 0
        val perFactory = rules.factoryRepair * rules.factoryRepairFactor / 100.0
        for ((st, b, dmg) in list) {
            if (pool <= 0) break
            val n = Math.min(pool, sim.defs.maxCivFactoriesPerProject)
            val speed = 1.0 + (mods["repair_speed_${b}_factor"] ?: 0.0) + (sim.occupation.stateOf(st)?.mod("repair_speed_${b}_factor") ?: 0.0)
            val done = Math.min(dmg, n * perFactory * Math.max(0.1, speed))
            val need = Math.min(n, Math.ceil(dmg / (perFactory * Math.max(0.1, speed))).toInt())
            val m = map[st] ?: continue
            val left = dmg - done
            if (left <= 1e-6) { m.remove(b); if (m.isEmpty()) map.remove(st) } else m[b] = left
            pool -= need; used += need
            sim.touchAgg(); version++
        }
        return used
    }

    fun toSave(): List<DamageSave> = entries().map { DamageSave(it.first, it.second, it.third) }

    fun restore(l: List<DamageSave>?) {
        map.clear()
        for (d in l ?: emptyList()) map.getOrPut(d.state) { LinkedHashMap() }[d.building] = d.levels
        version++
    }
}
