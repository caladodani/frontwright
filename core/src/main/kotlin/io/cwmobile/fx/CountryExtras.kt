package io.cwmobile.fx

import com.badlogic.gdx.utils.JsonValue

/** One `add_ai_strategy`: the AI of [tag] is told to [type] [id] with [value]. */
class AiStrategy(val type: String, val id: String, val value: Double)

/**
 * Country facts that scripts set and read back and that no other system of the engine consumes yet: command power, cosmetic tags, AI strategy
 * lines, tech sharing groups, rules, party names, victory point changes, granted resource rights, doctrine cost reductions, unlocked focuses...
 * Everything here is saved, and the matching triggers (`command_power`, `has_cosmetic_tag`, `is_in_tech_sharing_group`, `has_rule`...) read it.
 * These effects are counted as "state only" by the coverage report: the state is real, but no system reacts to it.
 *
 * Exception: the AI strategy lines `conquer`, `antagonize`, `declare_war`, `alliance`, `befriend` and `protect` are read by the war and diplomacy AI
 * through [strategyValue] (see DiplomacyAi) where they bias which target the AI picks; the other lines are only stored.
 */
class CountryExtras(private val fx: FxWorld) : Persist {
    override val key = "cx"

    val commandPower = HashMap<String, Double>()
    val cosmeticTag = HashMap<String, String>()
    val aiStrategies = HashMap<String, MutableList<AiStrategy>>()
    val techGroups = HashMap<String, MutableSet<String>>()
    val rules = HashMap<String, MutableMap<String, Boolean>>()
    val partyNames = HashMap<String, String>()
    val victoryPoints = HashMap<Int, Int>()
    val unlockedFocus = HashMap<String, MutableSet<String>>()
    val doctrineDiscount = HashMap<String, Double>()
    val resourceRights = HashSet<String>()
    val legitimacy = HashMap<String, Double>()
    val autonomyScore = HashMap<String, Double>()
    val threat = HashMap<String, Double>()
    val factionGoals = HashMap<String, MutableList<String>>()
    val breakthrough = HashMap<String, Double>()
    val stateResources = HashMap<Int, MutableMap<String, Double>>()
    val demilitarized = HashSet<Int>()
    val misc = HashMap<String, Double>()
    /** Power balances (balance of power): id -> value in -1..1, and the modifiers on it. */
    val balance = HashMap<String, Double>()
    val balanceModifiers = HashMap<String, MutableSet<String>>()
    val licenses = HashMap<String, MutableList<String>>()
    /** Focuses with the shine effect on (`activate_shine_on_focus`): tag -> focus ids. */
    val shine = HashMap<String, MutableSet<String>>()
    /** Equipment variants made by `create_equipment_variant` (names only). */
    val variants = HashMap<String, MutableSet<String>>()

    fun strategyValue(tag: String, type: String, target: String): Double =
        aiStrategies[tag]?.filter { it.type == type && it.id == target }?.sumOf { it.value } ?: 0.0

    fun addStrategy(tag: String, type: String, id: String, value: Double) {
        val l = aiStrategies.getOrPut(tag) { ArrayList() }
        l.removeAll { it.type == type && it.id == id && type !in ADDITIVE }
        l.add(AiStrategy(type, id, value))
        fx.changed()
    }

    override fun reset() {
        commandPower.clear(); cosmeticTag.clear(); aiStrategies.clear(); techGroups.clear(); rules.clear(); partyNames.clear(); victoryPoints.clear(); unlockedFocus.clear()
        doctrineDiscount.clear(); resourceRights.clear(); legitimacy.clear(); autonomyScore.clear(); threat.clear(); factionGoals.clear(); breakthrough.clear(); stateResources.clear(); demilitarized.clear(); misc.clear(); shine.clear(); variants.clear(); balance.clear(); balanceModifiers.clear(); licenses.clear()
    }

    override fun save(): Any? = mapOf(
        "cp" to commandPower, "ct" to cosmeticTag, "ai" to aiStrategies.mapValues { it.value.map { s -> listOf(s.type, s.id, s.value) } },
        "tg" to techGroups.mapValues { it.value.toList() }, "ru" to rules.mapValues { it.value.map { e -> e.key + (if (e.value) "+" else "-") } },
        "pn" to partyNames, "vp" to victoryPoints.mapKeys { it.key.toString() }, "uf" to unlockedFocus.mapValues { it.value.toList() },
        "dd" to doctrineDiscount, "rr" to resourceRights.toList(), "lg" to legitimacy, "au" to autonomyScore, "th" to threat,
        "fg" to factionGoals, "bt" to breakthrough, "sr" to stateResources.mapKeys { it.key.toString() }, "dm" to demilitarized.toList(), "ms" to misc, "sh" to shine.mapValues { it.value.toList() }, "va" to variants.mapValues { it.value.toList() }, "pb" to balance, "pm" to balanceModifiers.mapValues { it.value.toList() }, "li" to licenses,
    )

    override fun load(v: JsonValue?) {
        reset()
        if (v == null) return
        commandPower.putAll(Gen.dblMap(v.get("cp"))); cosmeticTag.putAll(Gen.strMap(v.get("ct")))
        v.get("ai")?.forEach { e -> aiStrategies[e.name] = e.map { a -> AiStrategy(a.getString(0), a.getString(1), a.get(2).asDouble()) }.toMutableList() }
        v.get("tg")?.forEach { techGroups[it.name] = LinkedHashSet(Gen.strList(it)) }
        v.get("ru")?.forEach { e -> val m = LinkedHashMap<String, Boolean>(); for (x in Gen.strList(e)) m[x.dropLast(1)] = x.last() == '+'; rules[e.name] = m }
        partyNames.putAll(Gen.strMap(v.get("pn")))
        for ((k, x) in Gen.dblMap(v.get("vp"))) k.toIntOrNull()?.let { victoryPoints[it] = x.toInt() }
        v.get("uf")?.forEach { unlockedFocus[it.name] = LinkedHashSet(Gen.strList(it)) }
        doctrineDiscount.putAll(Gen.dblMap(v.get("dd"))); resourceRights.addAll(Gen.strList(v.get("rr"))); legitimacy.putAll(Gen.dblMap(v.get("lg")))
        autonomyScore.putAll(Gen.dblMap(v.get("au"))); threat.putAll(Gen.dblMap(v.get("th")))
        v.get("fg")?.forEach { factionGoals[it.name] = ArrayList(Gen.strList(it)) }
        breakthrough.putAll(Gen.dblMap(v.get("bt")))
        v.get("sr")?.forEach { e -> e.name.toIntOrNull()?.let { stateResources[it] = HashMap(Gen.dblMap(e)) } }
        v.get("dm")?.forEach { demilitarized.add(it.asInt()) }
        misc.putAll(Gen.dblMap(v.get("ms")))
        v.get("sh")?.forEach { shine[it.name] = LinkedHashSet(Gen.strList(it)) }
        v.get("va")?.forEach { variants[it.name] = LinkedHashSet(Gen.strList(it)) }
        balance.putAll(Gen.dblMap(v.get("pb"))); v.get("pm")?.forEach { balanceModifiers[it.name] = LinkedHashSet(Gen.strList(it)) }; v.get("li")?.forEach { licenses[it.name] = ArrayList(Gen.strList(it)) }
    }

    companion object { val ADDITIVE = setOf("conquer", "antagonize", "contain", "support", "protect", "befriend", "ignore") }
}
