package io.cwmobile.fx

import com.badlogic.gdx.utils.JsonValue

/**
 * Cores, claims and the other per-state facts that scripts change: category, name, resistance and compliance, `add_core_of`, `add_claim_by`.
 * The start values come from the state history at the scenario date; scripted changes are kept on top and saved.
 *
 * SIMPLIFICATIONS (not the PC rules): cores and claims are kept and tested (`is_core_of`, `is_claimed_by`, `every_core_state`...) and used by the
 * AI's war targets and the peace conference only through those triggers; resistance, compliance and occupation laws are state values with no
 * simulation behind them (they are kept so scripts that read them back see what they wrote); a state category change does not change building slots.
 */
class Territory(private val fx: FxWorld) : Persist {
    override val key = "terr"
    private val data get() = fx.data

    private val addedCores = HashMap<Int, LinkedHashSet<String>>()
    private val removedCores = HashMap<Int, LinkedHashSet<String>>()
    private val addedClaims = HashMap<Int, LinkedHashSet<String>>()
    private val removedClaims = HashMap<Int, LinkedHashSet<String>>()
    val category = HashMap<Int, String>()
    val names = HashMap<Int, String>()
    val resistance = HashMap<Int, Double>()
    val compliance = HashMap<Int, Double>()
    val occupationLaw = HashMap<String, String>()
    /** Tags that took part in a state's ownership before ("add_contested_owner"). */
    val contested = HashMap<Int, LinkedHashSet<String>>()

    private val baseCores: Map<Int, Set<String>> by lazy { data.states.mapValues { (_, d) -> d.at(fx.scenarioDate()).cores.toSet() } }
    private val baseClaims: Map<Int, Set<String>> by lazy { data.states.mapValues { (_, d) -> d.at(fx.scenarioDate()).claims.toSet() } }

    fun coresOf(state: Int): Set<String> {
        val base = baseCores[state] ?: emptySet()
        val add = addedCores[state]; val rem = removedCores[state]
        if (add == null && rem == null) return base
        return LinkedHashSet(base).also { s -> add?.let { s.addAll(it) }; rem?.let { s.removeAll(it) } }
    }

    fun claimsOf(state: Int): Set<String> {
        val base = baseClaims[state] ?: emptySet()
        val add = addedClaims[state]; val rem = removedClaims[state]
        if (add == null && rem == null) return base
        return LinkedHashSet(base).also { s -> add?.let { s.addAll(it) }; rem?.let { s.removeAll(it) } }
    }

    fun isCore(state: Int, tag: String) = tag in coresOf(state)
    fun isClaimed(state: Int, tag: String) = tag in claimsOf(state)

    fun coreStates(tag: String): List<Int> = data.states.keys.filter { isCore(it, tag) }
    fun claimedStates(tag: String): List<Int> = data.states.keys.filter { isClaimed(it, tag) }

    fun addCore(state: Int, tag: String) { removedCores[state]?.remove(tag); if (tag !in (baseCores[state] ?: emptySet())) addedCores.getOrPut(state) { LinkedHashSet() }.add(tag); fx.changed() }
    fun removeCore(state: Int, tag: String) { addedCores[state]?.remove(tag); if (tag in (baseCores[state] ?: emptySet())) removedCores.getOrPut(state) { LinkedHashSet() }.add(tag); fx.changed() }
    fun addClaim(state: Int, tag: String) { removedClaims[state]?.remove(tag); if (tag !in (baseClaims[state] ?: emptySet())) addedClaims.getOrPut(state) { LinkedHashSet() }.add(tag); fx.changed() }
    fun removeClaim(state: Int, tag: String) { addedClaims[state]?.remove(tag); if (tag in (baseClaims[state] ?: emptySet())) removedClaims.getOrPut(state) { LinkedHashSet() }.add(tag); fx.changed() }

    fun categoryOf(state: Int): String? = category[state] ?: data.states[state]?.category

    override fun reset() {
        addedCores.clear(); removedCores.clear(); addedClaims.clear(); removedClaims.clear(); category.clear(); names.clear(); resistance.clear(); compliance.clear(); occupationLaw.clear(); contested.clear()
    }

    private fun setMap(m: Map<Int, Set<String>>): Map<String, List<String>> = m.filter { it.value.isNotEmpty() }.entries.associate { it.key.toString() to it.value.toList() }
    private fun loadSet(v: JsonValue?, into: HashMap<Int, LinkedHashSet<String>>) { v?.forEach { e -> e.name.toIntOrNull()?.let { into[it] = LinkedHashSet(Gen.strList(e)) } } }

    override fun save(): Any? = mapOf(
        "ac" to setMap(addedCores), "rc" to setMap(removedCores), "al" to setMap(addedClaims), "rl" to setMap(removedClaims), "co" to setMap(contested),
        "cat" to category.mapKeys { it.key.toString() }, "nm" to names.mapKeys { it.key.toString() },
        "res" to resistance.mapKeys { it.key.toString() }, "cmp" to compliance.mapKeys { it.key.toString() }, "law" to occupationLaw,
    )

    override fun load(v: JsonValue?) {
        reset()
        if (v == null) return
        loadSet(v.get("ac"), addedCores); loadSet(v.get("rc"), removedCores); loadSet(v.get("al"), addedClaims); loadSet(v.get("rl"), removedClaims); loadSet(v.get("co"), contested)
        for ((k, x) in Gen.strMap(v.get("cat"))) k.toIntOrNull()?.let { category[it] = x }
        for ((k, x) in Gen.strMap(v.get("nm"))) k.toIntOrNull()?.let { names[it] = x }
        for ((k, x) in Gen.dblMap(v.get("res"))) k.toIntOrNull()?.let { resistance[it] = x }
        for ((k, x) in Gen.dblMap(v.get("cmp"))) k.toIntOrNull()?.let { compliance[it] = x }
        occupationLaw.putAll(Gen.strMap(v.get("law")))
    }
}
