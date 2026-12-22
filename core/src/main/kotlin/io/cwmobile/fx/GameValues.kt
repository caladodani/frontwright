package io.cwmobile.fx

import io.cwmobile.data.DataRoot

/** Game rules (`common/game_rules`): the option every rule has by default (the first option, or the one written as `default = {`). The engine has no game rules screen. */
class GameRules(root: DataRoot) {
    private val defaults = HashMap<String, String>()
    private val options = HashMap<String, MutableSet<String>>()

    init {
        for (f in root.listFiles("common/game_rules", "txt")) {
            val doc = try { root.parse(f).root } catch (_: Throwable) { continue }
            for (r in doc.keyed()) {
                val b = r.block ?: continue
                val opts = options.getOrPut(r.key!!) { LinkedHashSet() }
                var first: String? = null
                for (o in b.entries) {
                    if (o.key != "option" && o.key != "default") continue
                    val n = o.block?.string("name") ?: continue
                    opts.add(n)
                    if (first == null) first = n
                    if (o.key == "default") { defaults[r.key!!] = n }
                }
                if (r.key !in defaults && first != null) defaults[r.key!!] = first
            }
        }
    }

    fun optionOf(rule: String): String? = defaults[rule]
    fun has(rule: String, option: String) = defaults[rule] == option
}

/** Numbers scripts read by name that are not variables: counts and levels of the scope (see [Resolver.gameValue]). */
object GameValues {
    fun value(fx: FxWorld, name: String, s: Scope): Double? {
        val host = fx.host
        return when (name) {
            "num_divisions" -> host?.divisionCount(s.tag)?.toDouble()
            "num_of_factories" -> fx.host?.economy()?.eco(s.tag)?.let { (it.civ + it.mil).toDouble() }
            "num_of_civilian_factories" -> fx.host?.economy()?.eco(s.tag)?.civ?.toDouble()
            "num_of_military_factories" -> fx.host?.economy()?.eco(s.tag)?.mil?.toDouble()
            "num_of_naval_factories" -> fx.host?.economy()?.eco(s.tag)?.dock?.toDouble()
            "num_of_owned_states", "num_owned_states" -> host?.ownedStates(s.tag)?.size?.toDouble()
            "num_subjects" -> fx.allStates().count { it.overlord == s.tag }.toDouble()
            "command_power" -> fx.extras.commandPower[s.tag] ?: 0.0
            "manpower", "has_manpower" -> fx.host?.economy()?.eco(s.tag)?.manpower
            "pp", "political_power_daily" -> fx.ppGain(s.tag)
            "resistance" -> s.state?.let { fx.territory.resistance[it] ?: 0.0 }
            "compliance" -> s.state?.let { fx.territory.compliance[it] ?: 0.0 }
            "num_core_states" -> fx.territory.coreStates(s.tag).size.toDouble()
            "state_population", "manpower_in_state" -> s.state?.let { fx.data.states[it]?.manpower?.toDouble() }
            else -> null
        }
    }
}
