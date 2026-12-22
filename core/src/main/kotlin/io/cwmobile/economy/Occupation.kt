package io.cwmobile.economy

import io.cwmobile.data.DataRoot
import io.cwmobile.script.Block

/** Occupation of one state: its occupier (controls or conquered it) and the country it was taken from. */
class OccState(val state: Int, var occupier: String, var occupied: String, var owned: Boolean) {
    var resistance = 1.0
    var compliance = 0.0
    /** Men of the occupier's garrison in the state, and the men its laws and resistance ask for. */
    var garrison = 0.0
    var required = 0.0
    /** True from the day resistance reaches 0 until the target rises above `RESISTANCE_TARGET_TO_REENABLE_RESISTANCE`. */
    var suppressed = false
    /** Last computed numbers, for the panel. */
    var target = 0.0
    var targetFree = 0.0
    var efficiency = 0.0
    var growth = 0.0
    var decay = 0.0
    var complianceGain = 0.0
    var attacks = 0
    var penetrated = 0
    /** Ids of the threshold modifiers active in this state (with hysteresis). */
    val active = HashSet<String>()
    /** Summed numeric modifiers of the law and the active thresholds (recomputed each day). */
    var mods: Map<String, Double> = emptyMap()
    fun mod(k: String) = mods[k] ?: 0.0
    /** Share of the state's population that counts as the occupier's manpower (grows with compliance). */
    var manpowerShare = 0.0
}

class OccSave(val state: Int, val occupier: String, val occupied: String, val owned: Boolean, val resistance: Double, val compliance: Double,
    val garrison: Double, val suppressed: Boolean, val active: List<String>, val attacks: Int, val penetrated: Int)
class OccLawSave(val occupier: String, val occupied: String, val law: String)
class OccupationSave(val states: List<OccSave>, val laws: List<OccLawSave>, val coreActive: List<String>)

/**
 * Resistance, compliance, garrisons and occupation laws (SIMPLIFIED from the game's NResistance defines; none of this is the PC code).
 *
 *  - A state is occupied when the country that controls it (most of its provinces) is not its owner, or when its owner conquered it by war
 *    (it was occupied, then annexed) and has no core on it. The "occupied country" is the former owner.
 *  - Per state and day: the resistance target is `RESISTANCE_TARGET_BASE` plus the define modifiers (claim = a core of the occupier, stability loss, compliance,
 *    peace, victory points, capitulated enemy, small population: the state `manpower` stands in for population), times 1 + the sum of the
 *    `resistance_target` modifiers of the occupation law and the active threshold modifiers (`common/resistance_compliance_modifiers`), cut by the
 *    garrison efficiency. Resistance moves toward it by `RESISTANCE_GROWTH_BASE` or `RESISTANCE_DECAY_BASE` per day (decay changed by claim, low
 *    resistance and the `resistance_decay` modifier). Compliance grows by `COMPLIANCE_GROWTH_BASE` x (1 + `compliance_gain` modifiers + the peace / claim
 *    buffs read as +10 % / +5 %) minus `COMPLIANCE_DECAY_AT_MAX_COMPLIANCE` x compliance / 100 (this engine's reading of those defines).
 *  - Garrison: the men needed are `SUPPRESSION_NEEDED_BY_RESISTANCE_POINT` x resistance (clamped to the define limits) x [EcoRules.MEN_PER_SUPPRESSION_POINT]
 *    x (1 + `required_garrison_factor`) x a state size weight (this engine's choice). They come from the occupier's manpower pool at most
 *    `GARRISON_MANPOWER_REINFORCEMENT_SPEED` a day; efficiency = 1 - deficiency ^ `GARRISON_STR_POW_MANPOWER`. Garrison equipment is not modelled.
 *  - Resistance activity: chance `RESISTANCE_ACTIVITY_CHANCE_AT_MAX_RESISTANCE` x resistance / 100 a day. It penetrates the garrison with probability
 *    (1 - efficiency) + `resistance_garrison_penetration_chance` (at least `RESISTANCE_ACTIVITY_MIN_GARRISON_PENETRATE_CHANCE`); a penetration kills
 *    `GARRISON_MANPOWER_LOST_BY_ATTACK` x garrison x (1 + `resistance_damage_to_garrison`) and sabotages a building: `SABOTAGE_FACTORY_DAMAGE` x (1 + resistance / 100)
 *    percent of a level of a factory or the infrastructure of the state (see [BuildingDamage]).
 *  - Effects for the occupier: resources, factories and manpower of the state (see EconomySim), supply (resistance 75: `local_supplies_for_controller`).
 */
class OccupationSim(private val sim: EconomySim) {
    val rules = sim.rules
    val laws: List<OccLaw> = try { EcoData.occupationLaws(sim.data.root) } catch (_: Throwable) { emptyList() }
    val thresholds: List<ThresholdMod> = try { EcoData.thresholds(sim.data.root) } catch (_: Throwable) { emptyList() }
    val lawById = laws.associateBy { it.id }
    val defaultLaw: String = (laws.firstOrNull { it.default } ?: laws.firstOrNull { it.starting } ?: laws.firstOrNull())?.id ?: "military_governor_occupation"
    private val vpTable: List<Pair<Double, Double>> = parseVpTable(sim.data.root)

    val states = LinkedHashMap<Int, OccState>()
    private val lawChoice = HashMap<String, String>()
    private val coreActive = HashMap<String, HashSet<String>>()
    private val controllerCache = HashMap<Int, String?>()
    private var stamp = Int.MIN_VALUE
    var version = 0; private set

    private fun key(occupier: String, occupied: String) = "$occupier>$occupied"

    fun lawOf(occupier: String, occupied: String): String = lawChoice[key(occupier, occupied)]?.takeIf { lawById.containsKey(it) } ?: defaultLaw

    /** Laws [tag] may pick against [occupied] now (the `visible` and `available` scripts, when the script world is connected). */
    fun lawsFor(tag: String, occupied: String): List<OccLaw> =
        laws.filter { it.id == "missing_garrison_scaled_effect" || sim.lawVisible(tag, it.visible, occupied) }
            .filter { it.id != "missing_garrison_scaled_effect" }.sortedWith(compareBy({ it.gui }, { it.icon }))

    fun lawAvailable(tag: String, law: OccLaw, occupied: String) = sim.lawVisible(tag, law.available, occupied)

    fun setLaw(occupier: String, occupied: String, law: String): Boolean {
        val d = lawById[law] ?: return false
        if (!sim.lawVisible(occupier, d.visible, occupied) || !sim.lawVisible(occupier, d.available, occupied)) return false
        lawChoice[key(occupier, occupied)] = law
        version++; sim.touchAgg()
        return true
    }

    fun stateOf(state: Int): OccState? = states[state]
    /** Occupied states of one pair. */
    fun pair(occupier: String, occupied: String) = states.values.filter { it.occupier == occupier && it.occupied == occupied }
    fun occupiedBy(tag: String) = states.values.filter { it.occupier == tag }
    fun occupiedOf(tag: String) = states.values.filter { it.occupied == tag && !it.owned }
    /** Countries [tag] occupies, with the number of states. */
    fun occupiedCountries(tag: String): List<Pair<String, Int>> = occupiedBy(tag).groupingBy { it.occupied }.eachCount().toList().sortedByDescending { it.second }

    fun controllerOf(state: Int): String? = controllerCache[state]

    // ------------------------------------------------------------ territory

    private fun parseVpTable(root: DataRoot): List<Pair<Double, Double>> {
        val def = listOf(0.0 to 0.0, 5.0 to 5.0, 20.0 to 10.0, 50.0 to 20.0)
        return try {
            val text = root.listFiles("common/defines", "lua").joinToString("\n") { it.readText() }
            val i = text.indexOf("RESISTANCE_TARGET_MODIFIER_STATE_VP")
            if (i < 0) return def
            val a = text.indexOf('{', i); val b = text.indexOf('}', a)
            val nums = Regex("""-?[0-9.]+""").findAll(text.substring(a + 1, b).lines().joinToString(" ") { it.substringBefore("--") }).map { it.value.toDouble() }.toList()
            val out = nums.chunked(2).filter { it.size == 2 }.map { it[0] to it[1] }
            if (out.isEmpty()) def else out
        } catch (_: Throwable) { def }
    }

    private val provCount = HashMap<String, Int>()
    /** True after a restore until the war state (which holds the controllers) is restored too: the saved occupations must not be dropped meanwhile. */
    var hold = false

    /** Recompute who controls each state and which states are occupied. Cheap when nothing changed. */
    fun refresh(controlStamp: Int) {
        if (hold) return
        val t = sim.territory
        if (t == null) { if (states.isNotEmpty() || controllerCache.isNotEmpty()) { releaseAll(); controllerCache.clear() }; return }
        if (controlStamp == stamp) return
        stamp = controlStamp
        controllerCache.clear()
        val owners = sim.currentOwners()
        val seen = HashSet<Int>()
        for ((id, o) in owners) {
            if (o == null) continue
            val s = sim.data.states[id] ?: continue
            provCount.clear()
            for (p in s.provinces) { val c = t.controller(p) ?: o; provCount.merge(c, 1, Int::plus) }
            var c: String = o; var best = -1
            for ((k, n) in provCount) if (n > best || (n == best && k == o)) { best = n; c = k }
            controllerCache[id] = c
            val prev = states[id]
            if (c != o) {
                seen.add(id)
                if (prev == null) states[id] = newState(id, c, o, false)
                else if (prev.occupier != c || prev.occupied != o) retarget(prev, c, o, false)
                else prev.owned = false
            } else if (prev != null && prev.occupier == o && prev.occupied != o && !s.cores.contains(o)) {
                // conquered by war and annexed by the occupier: stays an occupation until the owner has a core on it
                seen.add(id); prev.owned = true
            }
        }
        for (id in states.keys.toList()) if (id !in seen) { removeState(states[id]!!); states.remove(id) }
        version++
    }

    private fun newState(id: Int, occupier: String, occupied: String, owned: Boolean): OccState {
        val o = OccState(id, occupier, occupied, owned)
        o.resistance = rules.initialResistance; o.compliance = rules.initialCompliance
        sim.onOccupied?.invoke(id, occupier, occupied)
        return o
    }

    /** The controller of an occupied state changed: compliance is cut by `COMPLIANCE_FACTOR_ON_STATE_CONTROLLER_CHANGE`, the old garrison goes home. */
    private fun retarget(o: OccState, occupier: String, occupied: String, owned: Boolean) {
        sim.countries[o.occupier]?.let { it.manpower += o.garrison }
        o.garrison = 0.0
        o.compliance = (o.compliance * (1.0 + rules.complianceOnControllerChange)).coerceIn(0.0, 100.0)
        o.occupier = occupier; o.occupied = occupied; o.owned = owned
        o.active.clear()
    }

    private fun removeState(o: OccState) { sim.countries[o.occupier]?.let { it.manpower += o.garrison }; o.garrison = 0.0 }
    private fun releaseAll() { for (o in states.values) removeState(o); states.clear() }

    // ------------------------------------------------------------ daily step

    private fun vpOf(state: Int): Int {
        val t = sim.territory ?: return 0
        var n = 0
        for (p in sim.data.states[state]?.provinces ?: emptyList()) n += t.victoryPoints(p)
        return n
    }

    private fun atPeace(tag: String) = sim.wars?.isAtWar(tag) != true

    private fun lawMods(o: OccState): Map<String, Double> {
        val law = lawById[lawOf(o.occupier, o.occupied)] ?: return emptyMap()
        return if (o.suppressed && law.suppressed.isNotEmpty()) law.suppressed else law.state
    }

    /** Resistance target (percent) of [o] given [mods] and [compliance]; the garrison is not applied. */
    fun resistanceTarget(o: OccState, mods: Map<String, Double>): Double {
        val st = sim.data.states[o.state]
        var sum = rules.resistanceTargetBase
        val claim = st?.cores?.contains(o.occupier) == true
        if (claim) sum += rules.targetHasClaim
        sum += (1.0 - sim.stability(o.occupier)).coerceIn(0.0, 1.0) * 100.0 * rules.targetPerStabilityLoss
        if (atPeace(o.occupier)) sum += rules.targetAtPeace
        val vp = vpOf(o.state).toDouble()
        var vpMod = 0.0
        for ((lim, v) in vpTable) if (vp >= lim) vpMod = v
        sum += vpMod
        if (sim.wars?.capitulated?.contains(o.occupied) == true) sum += rules.targetCapitulated
        val pop = (st?.manpower ?: 0).toDouble()
        if (pop < rules.popVeryLowCutoff) sum += rules.targetPopVeryLow else if (pop < rules.popLowCutoff) sum += rules.targetPopLow
        val withoutCompliance = sum
        sum += o.compliance * rules.targetPerCompliance
        val factor = 1.0 + (mods["resistance_target"] ?: 0.0)
        val floor = Math.min(rules.noComplianceFloor, withoutCompliance * factor)
        return Math.max(sum * factor, floor).coerceIn(0.0, 100.0)
    }

    fun garrisonWeight(state: Int): Double = ((sim.data.states[state]?.manpower ?: 0) / 500000.0).coerceIn(0.4, 4.0)

    fun requiredGarrison(o: OccState, mods: Map<String, Double>): Double {
        val r = o.resistance.coerceIn(rules.suppressionLow, rules.suppressionHigh)
        val f = Math.max(0.0, 1.0 + (mods["required_garrison_factor"] ?: 0.0))
        return rules.suppressionPerPoint * r * EcoRules.MEN_PER_SUPPRESSION_POINT * f * garrisonWeight(o.state)
    }

    /** Garrison efficiency 0..1 = 1 - deficiency ^ GARRISON_STR_POW_MANPOWER (the equipment part is not modelled). */
    fun efficiency(garrison: Double, required: Double): Double {
        if (required <= 1e-9) return 0.0
        val def = (1.0 - garrison / required).coerceIn(0.0, 1.0)
        return 1.0 - Math.pow(def, rules.garrisonPowManpower)
    }

    private fun updateThresholds(o: OccState) {
        for (t in thresholds) {
            if (t.core) continue
            val v = if (t.resistance) o.resistance else o.compliance
            val on = t.id in o.active
            if (!on && v >= t.threshold && t.threshold > 0) o.active.add(t.id)
            else if (on && v < t.threshold - t.margin) o.active.remove(t.id)
        }
    }

    private fun updateCore(occupier: String, occupied: String) {
        val list = pair(occupier, occupied)
        if (list.isEmpty()) return
        val avgR = list.sumOf { it.resistance } / list.size
        val avgC = list.sumOf { it.compliance } / list.size
        val set = coreActive.getOrPut(key(occupier, occupied)) { HashSet() }
        for (t in thresholds) {
            if (!t.core) continue
            val v = if (t.resistance) avgR else avgC
            val on = t.id in set
            if (!on && v >= t.threshold) set.add(t.id) else if (on && v < t.threshold - t.margin) set.remove(t.id)
        }
    }

    private fun gatherMods(o: OccState): Map<String, Double> {
        val m = HashMap<String, Double>(lawMods(o))
        for (id in o.active) thresholds.firstOrNull { it.id == id }?.let { t -> for ((k, v) in t.mods) m.merge(k, v, Double::plus) }
        coreActive[key(o.occupier, o.occupied)]?.let { set -> for (id in set) thresholds.firstOrNull { it.id == id }?.let { t -> for ((k, v) in t.mods) m.merge(k, v, Double::plus) } }
        return m
    }

    /** One game day for every occupied state. */
    fun daily(day: Int) {
        if (states.isEmpty()) return
        for ((a, b) in states.values.map { it.occupier to it.occupied }.distinct()) updateCore(a, b)
        var changed = false
        for (o in states.values) {
            val before = HashSet(o.active)
            updateThresholds(o)
            val mods = gatherMods(o)
            o.mods = mods
            val claim = sim.data.states[o.state]?.cores?.contains(o.occupier) == true
            // garrison goes toward the men required
            o.required = requiredGarrison(o, mods)
            val e = sim.countries[o.occupier]
            if (o.garrison < o.required) {
                val want = Math.min(rules.garrisonReinforce, o.required - o.garrison)
                val give = if (e == null) want else Math.min(want, Math.max(0.0, e.manpower))
                o.garrison += give; if (e != null) e.manpower -= give
            } else if (o.garrison > o.required) {
                val back = Math.min(rules.garrisonReinforce, o.garrison - o.required)
                o.garrison -= back; if (e != null) e.manpower += back
            }
            o.efficiency = efficiency(o.garrison, o.required)
            // resistance
            o.targetFree = resistanceTarget(o, mods)
            val target = o.targetFree * (1.0 - o.efficiency)
            o.target = target
            if (o.suppressed && o.targetFree > rules.reenableTarget) o.suppressed = false
            if (o.suppressed) { o.resistance = 0.0; o.growth = 0.0; o.decay = 0.0 }
            else if (o.resistance > target) {
                var dm = 0.0
                if (claim) dm += rules.decayHasClaim / 100.0
                if (o.resistance < 10.0) dm -= 0.5 else if (o.resistance < 20.0) dm -= 0.25
                dm += mods["resistance_decay"] ?: 0.0
                o.decay = (rules.decayBase * (1.0 + dm)).coerceIn(rules.decayMin, rules.decayMax)
                o.growth = 0.0
                o.resistance = Math.max(target, o.resistance - o.decay)
            } else {
                o.growth = (rules.growthBase * (1.0 + (mods["resistance_growth"] ?: 0.0))).coerceIn(rules.growthMin, rules.growthMax)
                o.decay = 0.0
                o.resistance = Math.min(target, o.resistance + o.growth)
            }
            if (!o.suppressed && o.resistance <= 1e-9) { o.resistance = 0.0; o.suppressed = true }
            // compliance
            val noGain = (mods["no_compliance_gain"] ?: 0.0) > 0.0  // NO_COMPLIANCE_GAIN_ENABLE_LIMIT: with one law per pair the ratio of states under it is always 1
            var gm = 1.0 + (mods["compliance_gain"] ?: 0.0)
            if (atPeace(o.occupier)) gm += rules.complianceAtPeace / 100.0
            if (claim) gm += rules.complianceHasClaim / 100.0
            val gain = if (noGain) 0.0 else rules.complianceGrowthBase * Math.max(0.0, gm)
            val decayC = if (noGain) 0.0 else -rules.complianceDecayAtMax * o.compliance / 100.0
            o.complianceGain = gain - decayC
            o.compliance = (o.compliance + o.complianceGain).coerceIn(0.0, 100.0)
            // resistance activity
            if (!o.suppressed && o.resistance > 0.0) {
                val chance = rules.activityChanceAtMax * o.resistance / 100.0
                if (rand(day, o.state, 1) < chance) {
                    o.attacks++
                    val pen = Math.max(rules.minPenetrate, (1.0 - o.efficiency) + o.mod("resistance_garrison_penetration_chance"))
                    if (rand(day, o.state, 2) < pen) {
                        o.penetrated++
                        val dmg = Math.max(rules.minDamageToGarrison, 1.0 + o.mod("resistance_damage_to_garrison"))
                        o.garrison = Math.max(0.0, o.garrison - o.garrison * rules.garrisonLostByAttack * dmg)
                        sabotage(o, day)
                        changed = true
                    }
                }
            }
            if (o.active != before) changed = true
            // manpower share for the occupier grows with compliance
            val share = o.compliance / 100.0 * (1.0 + o.mod("local_manpower") + o.mod("recruitable_population_factor")) + o.mod("recruitable_population")
            if (Math.abs(share - o.manpowerShare) > 0.004) changed = true
            o.manpowerShare = share.coerceIn(0.0, 1.5)
        }
        if (changed) { version++; sim.touchAgg() }
    }

    private fun rand(day: Int, state: Int, salt: Int): Double {
        var h = day.toLong() * 0x9E3779B97F4A7C15uL.toLong() + state.toLong() * 0xC2B2AE3D27D4EB4FuL.toLong() + salt * 0x165667B19E3779F9L
        h = h xor (h ushr 29); h *= -4658895280553007687L; h = h xor (h ushr 32)
        return ((h ushr 11) and ((1L shl 53) - 1)).toDouble() / (1L shl 53).toDouble()
    }

    private val sabotageTargets = listOf("arms_factory", "industrial_complex", "infrastructure")

    private fun sabotage(o: OccState, day: Int) {
        val choices = sabotageTargets.filter { sim.level(o.state, it) - sim.damage.of(o.state, it) > 0.0 }
        if (choices.isEmpty()) return
        val b = choices[(rand(day, o.state, 3) * choices.size).toInt().coerceIn(0, choices.size - 1)]
        val pts = rules.sabotageDamage * (1.0 + o.resistance / 100.0) / 100.0
        sim.damage.add(o.state, b, pts)
        sim.touchAgg()
    }

    // ------------------------------------------------------------ AI

    /** Monthly law choice for AI occupiers. SIMPLIFIED: a score from the law's own numbers, not the `ai_will_do` scripts. */
    fun aiChooseLaws(day: Int, player: String) {
        for ((a, b) in states.values.map { it.occupier to it.occupied }.distinct()) {
            if (a == player) continue
            val list = pair(a, b)
            if (list.isEmpty()) continue
            val avgRes = list.sumOf { it.resistance } / list.size
            val avgComp = list.sumOf { it.compliance } / list.size
            val cur = lawOf(a, b)
            var best = cur; var bestScore = score(lawById[cur] ?: continue, avgRes, avgComp, a, b) * 1.1
            for (l in lawsFor(a, b)) {
                if (!lawAvailable(a, l, b)) continue
                val s = score(l, avgRes, avgComp, a, b)
                if (s > bestScore) { best = l.id; bestScore = s }
            }
            if (best != cur) { lawChoice[key(a, b)] = best; version++; sim.touchAgg() }
        }
    }

    private fun score(l: OccLaw, resistance: Double, compliance: Double, occupier: String, occupied: String): Double {
        val m = l.state
        val poolLow = (sim.countries[occupier]?.manpower ?: 1e9) < 100000.0
        val rw = (resistance / 20.0).coerceIn(0.2, 3.0)
        val gw = if (poolLow) 2.0 else 0.6
        val atWar = sim.wars?.isAtWar(occupier) == true
        return -(m["resistance_target"] ?: 0.0) * rw * 2.0 +
            ((m["local_resources"] ?: 0.0) * 1.5 + (m["local_factories"] ?: 0.0) * 2.0 + (m["local_manpower"] ?: 0.0) * 0.7) * (if (atWar) 1.4 else 1.0) +
            (m["compliance_gain"] ?: 0.0) * (if (atWar) 1.0 else 3.0) * (1.0 + (60.0 - compliance) / 100.0) -
            (m["required_garrison_factor"] ?: 0.0) * gw - (m["resistance_damage_to_garrison"] ?: 0.0) * 0.2
    }

    // ------------------------------------------------------------ views

    /** Names of the active threshold modifiers of [o], for the panel. */
    fun activeMods(o: OccState): List<ThresholdMod> {
        val out = ArrayList<ThresholdMod>()
        for (id in o.active) thresholds.firstOrNull { it.id == id }?.let { out.add(it) }
        coreActive[key(o.occupier, o.occupied)]?.let { s -> for (id in s) thresholds.firstOrNull { it.id == id }?.let { out.add(it) } }
        return out
    }

    // ------------------------------------------------------------ save

    fun toSave() = OccupationSave(
        states.values.map { OccSave(it.state, it.occupier, it.occupied, it.owned, it.resistance, it.compliance, it.garrison, it.suppressed, it.active.toList(), it.attacks, it.penetrated) },
        lawChoice.map { (k, v) -> OccLawSave(k.substringBefore('>'), k.substringAfter('>'), v) },
        coreActive.flatMap { (k, set) -> set.map { "$k|$it" } },
    )

    fun restore(s: OccupationSave?) {
        states.clear(); lawChoice.clear(); coreActive.clear(); controllerCache.clear(); stamp = Int.MIN_VALUE
        if (s == null) return
        hold = true
        for (o in s.states) {
            val st = OccState(o.state, o.occupier, o.occupied, o.owned)
            st.resistance = o.resistance; st.compliance = o.compliance; st.garrison = o.garrison; st.suppressed = o.suppressed
            st.active.addAll(o.active); st.attacks = o.attacks; st.penetrated = o.penetrated
            states[o.state] = st
        }
        for (l in s.laws) lawChoice[key(l.occupier, l.occupied)] = l.law
        for (c in s.coreActive) coreActive.getOrPut(c.substringBefore('|')) { HashSet() }.add(c.substringAfter('|'))
        version++
    }

    fun clear() { states.clear(); lawChoice.clear(); coreActive.clear(); controllerCache.clear(); stamp = Int.MIN_VALUE; version++ }
}
