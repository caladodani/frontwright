package io.cwmobile.fx

import io.cwmobile.game.Tri
import io.cwmobile.script.Block
import io.cwmobile.script.Node
import io.cwmobile.script.Op
import io.cwmobile.script.Scalar

/**
 * What a peace action is about: the negotiator (ROOT), the country that will own the land (FROM, the taker), the country that owned it
 * (FROM.FROM, the giver) and the state (FROM.FROM.FROM), as in the _documentation.md files of common/peace_conference.
 */
class PcContext(val negotiator: String, val taker: String, val giver: String, val state: Int?, val conference: Conference?)

class PcCostMod(val id: String, val category: String, val types: Set<String>, val enable: Block?, val multiplier: Double)
class PcDesire(val id: String, val types: Set<String>, val enable: Block?, val desire: Double)

/**
 * The scripted cost modifiers (common/peace_conference/cost_modifiers) and AI desires (ai_peace) of the user's install, evaluated on a
 * compact trigger subset that covers what these files use: scope chains `ROOT`, `FROM`, `FROM.FROM`, `FROM.FROM.FROM`, `ROOT.FROM...`,
 * tag/original_tag/state, is_core_of, is_subject_of, is_subject, has_government, is_major, flags and completed focuses, controls_state,
 * is_owned_by, is_controlled_by, is_in_faction_with, has_war_with, the pc_* triggers, OR/AND/NOT. Anything else is UNKNOWN and the
 * modifier or desire counts as not enabled (so an unknown trigger can never apply a discount or a wish by accident).
 * SIMPLIFIED: claims are not simulated (`is_claimed_by` is false), compliance is assumed positive where a modifier asks for it, and
 * regions, coast and area triggers are UNKNOWN.
 */
class PeaceRules(private val fx: FxWorld) {
    private val root get() = fx.data.root
    val unknownTriggers = HashMap<String, Int>()
    private val coreCache = HashMap<Int, List<String>>()
    /** Cores of [state] at the scenario date (cached: the cost modifiers ask this for every state, action and country). */
    fun coresOf(state: Int): List<String> = coreCache.getOrPut(state) { fx.data.states[state]?.at(fx.scenarioDate())?.cores ?: emptyList() }

    val costMods: List<PcCostMod> by lazy {
        val out = ArrayList<PcCostMod>()
        for (f in root.listFiles("common/peace_conference/cost_modifiers", "txt")) {
            val top = try { root.parse(f).root.block("peace_action_modifiers") } catch (_: Throwable) { null } ?: continue
            for (n in top.keyed()) {
                val b = n.block ?: continue
                val types = typesOf(b)
                val mult = b.double("cost_multiplier") ?: continue
                if (types.isEmpty()) continue
                out.add(PcCostMod(n.key!!, b.string("category") ?: "other", types, b.block("enable"), mult))
            }
        }
        out
    }

    val desires: List<PcDesire> by lazy {
        val out = ArrayList<PcDesire>()
        for (f in root.listFiles("common/peace_conference/ai_peace", "txt")) {
            val top = try { root.parse(f).root.block("peace_ai_desires") } catch (_: Throwable) { null } ?: continue
            for (n in top.keyed()) {
                val b = n.block ?: continue
                val d = b.double("ai_desire") ?: continue
                val types = typesOf(b)
                if (types.isEmpty()) continue
                out.add(PcDesire(n.key!!, types, b.block("enable"), d))
            }
        }
        out
    }

    private fun typesOf(b: Block): Set<String> {
        val t = b.first("peace_action_type") ?: return emptySet()
        return when (t) {
            is Scalar -> setOf(t.text)
            is Block -> t.items().toSet()
        }
    }

    /** Warm up the lazy tables (worker thread). */
    fun preload() { costMods; desires }

    /** Product of the multipliers of every enabled cost modifier for [type] (take_states, puppet, liberate, force_government). */
    fun costFactor(c: PcContext, type: String): Double {
        var f = 1.0
        for (m in costMods) if (type in m.types && enabled(m.enable, c)) f *= m.multiplier
        return f
    }

    /** Sum of the enabled AI desires for [type] (percent; 100 = strongly wanted, below 0 = avoided). */
    fun aiDesire(c: PcContext, type: String): Double {
        var d = 0.0
        for (m in desires) if (type in m.types && enabled(m.enable, c)) d += m.desire
        return d
    }

    fun enabled(b: Block?, c: PcContext): Boolean = b == null || block(b, Sc.None, c) == Tri.TRUE

    // ------------------------------------------------------------------ evaluator
    private sealed class Sc {
        object None : Sc()
        class Country(val tag: String) : Sc()
        class State(val id: Int) : Sc()
    }

    private fun scopeOf(path: String, c: PcContext): Sc? {
        val parts = path.split('.')
        if (parts.isEmpty() || parts.any { it != "ROOT" && it != "FROM" }) return null
        val froms = parts.count { it == "FROM" }
        if (parts[0] == "ROOT") {
            return when (froms) { 0 -> Sc.Country(c.negotiator); 1 -> Sc.Country(c.taker); 2 -> Sc.Country(c.giver); 3 -> c.state?.let { Sc.State(it) }; else -> null }
        }
        return when (froms) { 1 -> Sc.Country(c.taker); 2 -> Sc.Country(c.giver); 3 -> c.state?.let { Sc.State(it) }; else -> null }
    }

    private fun refTag(v: Scalar, c: PcContext): String? {
        val t = v.text
        if (t.startsWith("ROOT") || t.startsWith("FROM")) return (scopeOf(t, c) as? Sc.Country)?.tag
        return t
    }

    private fun block(b: Block, sc: Sc, c: PcContext): Tri {
        var unknown = false
        for (n in b.entries) {
            if (n.key == null) continue
            when (entry(n, sc, c)) { Tri.FALSE -> return Tri.FALSE; Tri.UNKNOWN -> unknown = true; else -> {} }
        }
        return if (unknown) Tri.UNKNOWN else Tri.TRUE
    }

    private fun orOf(b: Block, sc: Sc, c: PcContext): Tri {
        var unknown = false
        for (n in b.entries) {
            if (n.key == null) continue
            when (entry(n, sc, c)) { Tri.TRUE -> return Tri.TRUE; Tri.UNKNOWN -> unknown = true; else -> {} }
        }
        return if (unknown) Tri.UNKNOWN else Tri.FALSE
    }

    private fun tri(b: Boolean) = if (b) Tri.TRUE else Tri.FALSE
    private fun yes(v: Scalar?) = v?.asBool() ?: true
    private fun unk(k: String): Tri { unknownTriggers.merge(k, 1, Int::plus); return Tri.UNKNOWN }

    private fun isPuppeted(tag: String, c: PcContext): Boolean = fx.state(tag).overlord != null || c.conference?.isPuppeted(tag) == true

    private fun entry(n: Node, sc: Sc, c: PcContext): Tri {
        val k = n.key ?: return Tri.TRUE
        val v = n.value
        // scope changes
        if (v is Block) {
            when (k) {
                "OR" -> return orOf(v, sc, c)
                "AND" -> return block(v, sc, c)
                "NOT" -> return !orOf(v, sc, c)
                "NOR" -> return !orOf(v, sc, c)
            }
            val s = scopeOf(k, c) ?: return unk(k)
            return block(v, s, c)
        }
        val sv = v as? Scalar ?: return Tri.UNKNOWN
        val country = (sc as? Sc.Country)?.tag
        val state = (sc as? Sc.State)?.id
        return when (k) {
            "always" -> tri(yes(sv) == (sv.asBool() ?: true))
            "tag", "original_tag" -> { val want = refTag(sv, c) ?: return Tri.UNKNOWN; if (country == null) Tri.UNKNOWN else tri(country == want) }
            "state" -> { if (state == null) Tri.UNKNOWN else tri(state == sv.asInt()) }
            "has_government" -> { if (country == null) Tri.UNKNOWN else tri(fx.dip.group(country) == sv.text || fx.dip.ruling(country) == sv.text) }
            "is_subject" -> { if (country == null) Tri.UNKNOWN else tri(isPuppeted(country, c) == yes(sv)) }
            "is_subject_of" -> { val want = refTag(sv, c) ?: return Tri.UNKNOWN; if (country == null) Tri.UNKNOWN else tri(fx.state(country).overlord == want || c.conference?.overlordOf(country) == want) }
            "is_major" -> { if (country == null) Tri.UNKNOWN else tri(isMajor(country) == yes(sv)) }
            "is_core_of" -> {
                val want = refTag(sv, c) ?: return Tri.UNKNOWN
                if (state != null) tri(want in coresOf(state)) else Tri.UNKNOWN
            }
            "is_claimed_by", "pc_is_state_claimed_by" -> Tri.FALSE
            "is_owned_by" -> { val want = refTag(sv, c) ?: return Tri.UNKNOWN; if (state == null) Tri.UNKNOWN else tri((c.conference?.originalOwner(state) ?: fx.host?.stateOwner(state)) == want) }
            "is_controlled_by" -> { val want = refTag(sv, c) ?: return Tri.UNKNOWN; if (state == null) Tri.UNKNOWN else tri(fx.host?.stateController(state) == want) }
            "controls_state" -> { if (country == null) Tri.UNKNOWN else tri(fx.host?.stateController(sv.asInt() ?: -1) == country) }
            "compliance" -> Tri.TRUE
            "has_completed_focus" -> { if (country == null) Tri.UNKNOWN else tri(sv.text in fx.state(country).completed) }
            "has_global_flag" -> tri(sv.text in fx.globalFlags)
            "has_country_flag" -> { if (country == null) Tri.UNKNOWN else tri(sv.text in fx.state(country).flags) }
            "has_state_flag" -> { if (state == null) Tri.UNKNOWN else tri(fx.stateFlags[state]?.contains(sv.text) == true) }
            "has_war_with" -> { val want = refTag(sv, c) ?: return Tri.UNKNOWN; if (country == null) Tri.UNKNOWN else tri(fx.host?.atWarWith(country, want) == true || (c.conference?.fought(country, want) == true)) }
            "is_in_faction_with" -> { val want = refTag(sv, c) ?: return Tri.UNKNOWN; if (country == null) Tri.UNKNOWN else tri(fx.factions.sameFaction(country, want)) }
            "pc_is_loser" -> { if (country == null) Tri.UNKNOWN else tri((c.conference?.loser == country) == yes(sv)) }
            "pc_is_puppeted" -> { if (country == null) Tri.UNKNOWN else tri(isPuppeted(country, c) == yes(sv)) }
            "pc_is_puppeted_by" -> { val want = refTag(sv, c) ?: return Tri.UNKNOWN; if (country == null) Tri.UNKNOWN else tri(fx.state(country).overlord == want || c.conference?.overlordOf(country) == want) }
            "pc_is_on_same_side_as" -> { val want = refTag(sv, c) ?: return Tri.UNKNOWN; if (country == null) Tri.UNKNOWN else tri(country == want || fx.factions.sameFaction(country, want) || (c.conference?.winners?.let { country in it && want in it } == true)) }
            "pc_is_liberated" -> Tri.FALSE
            else -> unk(k)
        }
    }

    private val majors = setOf("GER", "ENG", "FRA", "ITA", "JAP", "SOV", "USA")
    fun isMajor(tag: String): Boolean = tag in majors

    @Suppress("unused") private fun op(n: Node) = n.op == Op.EQ
}
