package io.cwmobile.fx

import io.cwmobile.data.Defines

/** A modifier of common/opinion_modifiers: [value] points, [days] lifetime (0 = permanent), [decayPerDay] points that fade each day. */
class OpinionMod(val id: String, val value: Double, val days: Int, val decayPerDay: Double)

/** A stored opinion of [from] about [to]; [expires] is an epoch day (Long.MAX_VALUE = never). */
class OpinionEntry(val from: String, val to: String, val key: String, var value: Double, val expires: Long, val decayPerDay: Double)

/**
 * Opinions between countries: the opinion of A about B is the sum of stored modifiers (events, acts, `add_opinion_modifier`) and of
 * states of the world that are read when asked (at war, same faction, military access, non-aggression pact, guarantee, subject and
 * overlord, who holds whose cores, ideology), clamped to MAX_OPINION_VALUE / MIN_OPINION_VALUE (+-100).
 *
 * The values of the named modifiers are the game's own (common/opinion_modifiers: at_war -75, in_faction +50, military_access +10,
 * non_aggression_pact +25, guarantee +35, puppet_opinion +50, holds_our_cores -30, justifying_war_goal -10 for 10 days, betrayed_guarantee -100
 * for 36 months, unilateral_war -50 ...).
 *
 * SIMPLIFIED (not the PC rules): there is no trust value, no trade or lend-lease opinion and no triggered ideology modifiers; the
 * ideology term is this engine's own (+10 same ruling group, -15 democratic against fascist or communist, -25 fascist against communist,
 * -5 otherwise); democracies dislike a country that generates world tension (OPINION_FOR_DEMO_FROM_WT_GENERATION, capped at -40).
 */
class Opinions(private val fx: FxWorld) {
    private val root get() = fx.data.root
    val entries = ArrayList<OpinionEntry>()
    var version = 0; private set

    val defs: Map<String, OpinionMod> by lazy {
        val out = HashMap<String, OpinionMod>()
        for (f in root.listFiles("common/opinion_modifiers", "txt")) {
            val top = try { root.parse(f).root.block("opinion_modifiers") } catch (_: Throwable) { null } ?: continue
            for (n in top.keyed()) {
                val b = n.block ?: continue
                val life = (b.int("days") ?: 0) + (b.int("months") ?: 0) * 30 + (b.int("years") ?: 0) * 365
                out[n.key!!] = OpinionMod(n.key!!, b.double("value") ?: 0.0, life, b.double("decay") ?: 0.0)
            }
        }
        out
    }

    private fun def(name: String, d: Double) = Defines.number(root, name, d)
    private fun maxOp() = def("MAX_OPINION_VALUE", 100.0)
    private fun minOp() = def("MIN_OPINION_VALUE", -100.0)

    fun reset() { entries.clear(); version++ }

    /** [from] gets the modifier [key] about [to] (its own value and lifetime unless given). Returns false when the modifier is unknown and no value was given. */
    fun add(from: String, to: String, key: String, value: Double? = null, days: Int? = null, decayPerDay: Double? = null): Boolean {
        val d = defs[key]
        if (d == null && value == null) return false
        val life = days ?: d?.days ?: 0
        val ex = if (life > 0) fx.today + life else Long.MAX_VALUE
        // the same modifier again refreshes the old one instead of piling up
        entries.removeAll { it.from == from && it.to == to && it.key == key }
        entries.add(OpinionEntry(from, to, key, value ?: d!!.value, ex, decayPerDay ?: d?.decayPerDay ?: 0.0))
        version++
        return true
    }

    /** Raise the stored modifier [key] of [from] about [to] by [delta] up to [cap] (it is created at 0 first). */
    fun bump(from: String, to: String, key: String, delta: Double, cap: Double) {
        val e = entries.firstOrNull { it.from == from && it.to == to && it.key == key }
        if (e == null) { entries.add(OpinionEntry(from, to, key, Math.min(cap, delta), Long.MAX_VALUE, 0.0)) } else e.value = Math.min(cap, e.value + delta)
        version++
    }

    fun remove(from: String, to: String, key: String): Boolean { val r = entries.removeAll { it.from == from && it.to == to && it.key == key }; if (r) version++; return r }

    fun has(from: String, to: String, key: String) = entries.any { it.from == from && it.to == to && it.key == key }

    /** Opinion of [a] about [b] with the reason of every part. */
    fun breakdown(a: String, b: String): List<Pair<String, Double>> {
        val out = ArrayList<Pair<String, Double>>()
        if (a == b) return out
        val dip = fx.dip
        fun mod(id: String, d: Double) = defs[id]?.value ?: d
        for (e in entries) if (e.from == a && e.to == b) out.add(e.key to e.value)
        if (fx.host?.atWarWith(a, b) == true) out.add("at_war" to mod("at_war", -75.0))
        else {
            // fighting someone of b's faction
            val fb = fx.factions.membersOf(b).filter { it != b }
            if (fb.any { fx.host?.atWarWith(a, it) == true }) out.add("at_war_with_faction" to mod("at_war_with_faction", -25.0))
        }
        if (fx.factions.sameFaction(a, b)) out.add("in_faction" to mod("in_faction", 50.0))
        if ((a to b) in dip.access || (b to a) in dip.access) out.add("military_access" to mod("military_access", 10.0))
        if (dip.hasNap(a, b)) out.add("non_aggression_pact" to mod("non_aggression_pact", 25.0))
        if (dip.isGuaranteedBy(a, b)) out.add("guarantee" to 35.0)
        if (fx.state(a).overlord == b || fx.state(b).overlord == a) out.add("puppet_opinion" to mod("puppet_opinion", 50.0))
        if (holdsCores(b, a)) out.add("holds_our_cores" to mod("holds_our_cores", -30.0))
        val ig = ideologyTerm(a, b)
        if (ig != 0.0) out.add("ideology" to ig)
        if (dip.group(a) == "democratic") {
            val gen = fx.tension.threatOf(b)
            if (gen > 0.0) out.add("generates_world_tension" to -Math.min(40.0, gen * Math.abs(def("OPINION_FOR_DEMO_FROM_WT_GENERATION", -2.0))))
        }
        return out
    }

    fun opinion(a: String, b: String): Double {
        if (a == b) return 0.0
        return breakdown(a, b).sumOf { it.second }.coerceIn(minOp(), maxOp())
    }

    private fun ideologyTerm(a: String, b: String): Double {
        val ga = fx.dip.group(a) ?: return 0.0
        val gb = fx.dip.group(b) ?: return 0.0
        if (ga == gb) return 10.0
        val pair = setOf(ga, gb)
        return when {
            pair == setOf("democratic", "fascism") || pair == setOf("democratic", "communism") -> -15.0
            pair == setOf("fascism", "communism") -> -25.0
            else -> -5.0
        }
    }

    private val coresByTag: Map<String, Set<Int>> by lazy {
        val sd = fx.scenarioDate()
        val out = HashMap<String, HashSet<Int>>()
        for (st in fx.data.states.values) for (c in st.at(sd).cores) out.getOrPut(c) { HashSet() }.add(st.id)
        out
    }

    /** [holder] owns a state that is a core of [victim] (who is another country). */
    fun holdsCores(holder: String, victim: String): Boolean {
        val cs = coresByTag[victim] ?: return false
        val h = fx.host ?: return false
        for (s in cs) if (h.stateOwner(s) == holder) return true
        return false
    }

    /** Warm up the lazy tables (worker thread). */
    fun preload() { defs; coresByTag }

    fun daily() {
        if (entries.isEmpty()) return
        val today = fx.today
        var changed = false
        val it = entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.expires <= today) { it.remove(); changed = true; continue }
            if (e.decayPerDay > 0.0) {
                if (e.value > 0) e.value = Math.max(0.0, e.value - e.decayPerDay) else if (e.value < 0) e.value = Math.min(0.0, e.value + e.decayPerDay)
                changed = true
                if (Math.abs(e.value) < 1e-9) it.remove()
            }
        }
        if (changed) version++
    }

    fun serialize(w: com.badlogic.gdx.utils.Json) {
        w.writeArrayStart("opinions")
        for (e in entries) { w.writeObjectStart(); w.writeValue("f", e.from); w.writeValue("t", e.to); w.writeValue("k", e.key); w.writeValue("v", e.value); w.writeValue("x", e.expires); w.writeValue("d", e.decayPerDay); w.writeObjectEnd() }
        w.writeArrayEnd()
    }

    fun deserialize(v: com.badlogic.gdx.utils.JsonValue?) {
        reset()
        v?.get("opinions")?.forEach { e -> entries.add(OpinionEntry(e.getString("f"), e.getString("t"), e.getString("k"), e.getDouble("v"), e.getLong("x", Long.MAX_VALUE), e.getDouble("d", 0.0))) }
        version++
    }
}
