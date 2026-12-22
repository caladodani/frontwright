package io.cwmobile.ai

import io.cwmobile.fx.FxWorld
import io.cwmobile.fx.Scope
import io.cwmobile.game.Tri
import io.cwmobile.script.Block
import io.cwmobile.script.Node
import io.cwmobile.script.Op
import io.cwmobile.script.Scalar

/**
 * Triggers the strategies and plans of the AI data use that the main trigger interpreter does not know ([io.cwmobile.fx.Conditions.extra] asks
 * this first). Each one is a stand-in for the PC value; where the engine has no such value the trigger is FALSE (a neutral answer under NOT).
 *
 * SIMPLIFIED (engine, not the PC rules):
 *  - game rules: `has_game_rule = { rule option }` is true for option DEFAULT (or the first option) and false for every other option;
 *  - `is_major` is the fixed list of majors of the 1936 start (GER ENG FRA ITA JAP SOV USA), as `PeaceRules.isMajor`;
 *  - `has_doctrine`, `has_completed_subdoctrine`, `has_completed_track`, `is_special_project_completed`, `is_spymaster`, `ai_wants_divisions`, intelligence
 *    and facility triggers have no counterpart here: false;
 *  - `has_navy_size` / `convoy_threat` / `mine_threat` / `naval_base` compare with 0 (the navy world is not read here);
 *  - `is_on_continent` uses the continent of the capital province when known, else false.
 */
class AiTriggers(private val fx: FxWorld) {
    private fun tri(b: Boolean) = if (b) Tri.TRUE else Tri.FALSE
    private fun cmp(op: Op, a: Double, b: Double): Boolean = when (op) {
        Op.LT -> a < b; Op.GT -> a > b; Op.LE -> a <= b; Op.GE -> a >= b; Op.NE -> a != b; else -> Math.abs(a - b) < 1e-9
    }
    private fun numOf(v: Any?): Double? = (v as? Scalar)?.asDouble()

    fun install() {
        fx.conditions.extra = ::eval
        fx.conditions.extraVar = ::variable
    }

    /** Engine-computed variables: `num_equipment_in_armies_k@arch` (thousands of pieces in divisions), `num_equipment@id` (stockpile). */
    fun variable(name: String, tag: String): Double? {
        val at = name.indexOf('@')
        if (at < 0) return null
        val head = name.substring(0, at); val arg = name.substring(at + 1)
        return when (head) {
            "num_equipment_in_armies_k" -> (fx.host?.equipmentInArmies(tag, arg) ?: 0.0) / 1000.0
            "num_equipment_in_armies" -> fx.host?.equipmentInArmies(tag, arg) ?: 0.0
            "num_equipment" -> fx.host?.economy()?.eco(tag)?.stock?.get(arg) ?: 0.0
            else -> null
        }
    }

    fun eval(k: String, n: Node, s: Scope): Tri? {
        val v = n.value
        return when (k) {
            // the data spells logic operators in lower case here and there
            "not", "NOt", "Not" -> fx.conditions.entry(Node("NOT", Op.EQ, v), s)
            "and" -> fx.conditions.eval(v as? Block, s)
            "or" -> fx.conditions.entry(Node("OR", Op.EQ, v), s)
            "is_major" -> tri(fx.peace.rules.isMajor(s.tag) == ((v as? Scalar)?.asBool() ?: true))
            "has_game_rule" -> {
                val b = v as? Block ?: return Tri.UNKNOWN
                val opt = b.string("option") ?: return Tri.UNKNOWN
                tri(opt == "DEFAULT" || opt == "default")
            }
            "has_DLC" -> Tri.TRUE
            "has_focus_tree" -> tri(fx.data.focusTrees.forCountry(s.tag)?.id == (v as? Scalar)?.text)
            "has_opinion" -> {
                val b = v as? Block ?: return Tri.UNKNOWN
                val t = b.string("target") ?: return Tri.UNKNOWN
                val node = b.nodes("value").firstOrNull() ?: return Tri.UNKNOWN
                val want = numOf(node.value) ?: return Tri.UNKNOWN
                tri(cmp(node.op, fx.opinions.opinion(s.tag, res(t, s)), want))
            }
            "focus_progress" -> {
                val b = v as? Block ?: return Tri.UNKNOWN
                val f = b.string("focus") ?: return Tri.UNKNOWN
                val node = b.nodes("progress").firstOrNull()
                val cs = fx.state(s.tag)
                val layout = fx.layoutFor(s.tag)
                val node2 = layout?.get(f)
                val prog = when {
                    f in cs.completed -> 1.0
                    cs.focus == f && node2 != null -> cs.focusDays.toDouble() / layout.daysFor(node2.focus).coerceAtLeast(1)
                    else -> 0.0
                }
                if (node == null) tri(prog > 0.0) else tri(cmp(node.op, prog, numOf(node.value) ?: return Tri.UNKNOWN))
            }
            "num_divisions" -> numeric(n, (fx.host?.divisionCount(s.tag) ?: 0).toDouble())
            "has_navy_size", "convoy_threat", "mine_threat", "threat" -> {
                // `has_navy_size = { size > x }`, `threat > x`: no navy world here (a navy of size 0); threat is the world tension the country generated (percent)
                if (k == "threat") numeric(n, fx.tension.threatOf(s.tag) / 100.0) else numeric(n, 0.0)
            }
            "surrender_progress" -> numeric(n, 0.0)
            "manpower_per_military_factory" -> {
                val e = fx.host?.economy()?.eco(s.tag)
                numeric(n, if (e == null || e.mil <= 0) 0.0 else e.manpower / e.mil)
            }
            "has_manpower" -> numeric(n, fx.host?.economy()?.eco(s.tag)?.manpower ?: 0.0)
            "has_army_manpower" -> numeric(n, fx.host?.armyManpower(s.tag) ?: 0.0)
            // ideology popularity in the country scope: `fascism > 0.35`
            "fascism", "communism", "democratic", "neutrality" -> if (v is Scalar && v.asDouble() != null) numeric(n, (fx.dip.polity(s.tag)?.pops?.get(k) ?: 0.0) / 100.0) else null
            "has_army_size" -> numeric(n, (fx.host?.divisionCount(s.tag) ?: 0).toDouble())
            "strength_ratio", "fighting_army_strength_ratio" -> {
                val b = v as? Block ?: return Tri.UNKNOWN
                val t = res(b.string("tag") ?: return Tri.UNKNOWN, s)
                val node = b.nodes("ratio").firstOrNull() ?: return Tri.UNKNOWN
                val txt = (node.value as? Scalar)?.text ?: return Tri.UNKNOWN
                // the threshold of the Anschluss rule is a global variable the data sets to 24 (a DLC rule); this engine caps any threshold at 3
                val want = Math.min(3.0, txt.toDoubleOrNull() ?: 3.0)
                val mine = fx.host?.armyManpower(s.tag) ?: 0.0; val theirs = Math.max(1.0, fx.host?.armyManpower(t) ?: 1.0)
                tri(cmp(node.op, mine / theirs, want))
            }
            "has_offensive_war_with", "has_idea_with_trait", "has_character_flag", "has_shine_effect_on_focus", "has_variable" -> never(v)
            "is_neighbor_of" -> { val t = (v as? Scalar)?.text ?: return Tri.UNKNOWN; tri(fx.host?.neighbours(s.tag)?.contains(res(t, s)) == true) }
            "is_coastal" -> Tri.TRUE.takeIf { (v as? Scalar)?.asBool() != false } ?: Tri.FALSE
            "num_faction_members" -> numeric(n, (fx.factions.membersOf(s.tag).size).toDouble())
            "has_truce_with" -> { val t = (v as? Scalar)?.text ?: return Tri.UNKNOWN; tri(fx.dip.hasTruce(s.tag, t)) }
            "has_war_with_major" -> tri((fx.host?.enemies(s.tag) ?: emptySet()).any { fx.peace.rules.isMajor(it) } == ((v as? Scalar)?.asBool() ?: true))
            "is_government_in_exile", "has_civil_war", "has_country_leader" -> never(v)
            "has_doctrine", "has_completed_subdoctrine", "has_completed_track", "is_special_project_completed", "can_assign_supportive_scientist_to_faction",
            "ai_wants_divisions", "is_spymaster", "air_facility", "naval_facility", "land_facility", "nuclear_facility", "naval_base", "garrison_manpower_need",
            "any_operative_leader", "has_done_agency_upgrade", "is_exiled_in", "has_equipment", "has_template_majority_unit", "is_in_array", "is_on_continent" -> never(v)
            "any_of_scopes", "any_province_building_level", "any_guaranteed_country", "has_war_with_wargoal_against", "num_of_civilian_factories_available_for_projects",
            "CONTROLLER", "fascism", "set_temp_variable", "modulo_temp_variable" -> null
            else -> null
        }
    }

    /** A fact the engine cannot know and answers "no" to: `x = yes` is false, `x = no` is true, any other form is false. */
    private fun never(v: Any?): Tri = if ((v as? Scalar)?.asBool() == false) Tri.TRUE else Tri.FALSE

    /** A tag argument that may be ROOT / FROM / PREV / THIS. */
    private fun res(t: String, s: Scope): String = when (t) { "ROOT" -> s.root; "FROM" -> s.from ?: t; "PREV" -> s.prev ?: t; "THIS" -> s.tag; else -> t }

    private fun numeric(n: Node, actual: Double): Tri {
        val want = numOf(n.value) ?: (n.value as? Block)?.let { b -> b.nodes("size").firstOrNull()?.let { numOf(it.value) } } ?: return Tri.UNKNOWN
        val op = if (n.value is Block) ((n.value as Block).nodes("size").firstOrNull()?.op ?: n.op) else n.op
        return tri(if (op == Op.EQ) actual >= want else cmp(op, actual, want))
    }
}
