package io.cwmobile.fx

import io.cwmobile.script.Block
import io.cwmobile.script.Node
import io.cwmobile.script.Scalar

/**
 * Character effects: roles (`add_country_leader_role`, `add_corps_commander_role`...), `promote_leader`, `retire_character`,
 * traits, flags, nationality, generated characters (`create_country_leader`, `create_corps_commander`...), skills. See [Characters] for the rules and
 * the simplifications.
 */
class EffectsChars(private val fx: FxWorld, private val ef: Effects) {
    private val ch get() = fx.characters

    /** The character an effect acts on: `character = X` in its block, a bare id, or the character in scope. */
    private fun target(v: io.cwmobile.script.Value?, s: Scope): String? {
        val t = (v as? Block)?.string("character") ?: (v as? Scalar)?.text
        if (t != null && t != "yes") {
            if (ch.has(t)) return t
            fx.res.path(t, s)?.char?.let { return it }
        }
        return s.char
    }

    private fun roleFrom(kind: String, b: Block?): CharRole {
        val rb = b?.block(kind) ?: b
        val stats = HashMap<String, Int>()
        for (st in Characters.STATS) rb?.int(st)?.let { stats[st] = it }
        return CharRole(kind, rb?.string("ideology"), ArrayList(rb?.block("traits")?.items() ?: emptyList()), rb?.string("slot"), rb?.string("expire"), stats)
    }

    private fun addRole(kind: String, n: Node, s: Scope) {
        val b = n.value as? Block
        val id = target(b ?: n.value, s) ?: return
        if (!ch.has(id)) return
        if (ch.peek(id)?.owner == null) ch.recruit(s.tag, id)
        ch.addRole(id, roleFrom(kind, b))
        if (kind == "country_leader" && b?.bool("promote_leader") == true) ch.promote(s.tag, id)
        ef.ran(n.key!!)
    }

    private fun generate(kind: String, n: Node, s: Scope) {
        val b = n.value as? Block ?: return
        val role = roleFrom(kind, b)
        val name = b.string("name")
        val id = ch.generate(s.tag, name, listOf(role))
        if (kind == "country_leader") {
            val ideos = fx.dip.ruling(s.tag)
            if (ideos != null && ch.leaderRole(id, s.tag) != null) ch.promote(s.tag, id)
        }
        ef.ran(n.key!!)
    }

    fun register() {
        ef.reg("add_country_leader_role") { n, s -> addRole("country_leader", n, s) }
        ef.reg("add_corps_commander_role") { n, s -> addRole("corps_commander", n, s) }
        ef.reg("add_field_marshal_role") { n, s -> addRole("field_marshal", n, s) }
        ef.reg("add_naval_commander_role", "add_navy_leader_role") { n, s -> addRole("navy_leader", n, s) }
        ef.reg("add_advisor_role") { n, s -> addRole("advisor", n, s) }
        ef.reg("add_scientist_role") { n, s -> addRole("scientist", n, s) }
        ef.reg("add_operative_role") { n, s -> addRole("operative", n, s) }
        ef.reg("remove_country_leader_role") { n, s ->
            val b = n.value as? Block; val id = target(b, s) ?: return@reg
            ch.removeRole(id, "country_leader", b?.string("ideology")); ch.promoted.entries.removeAll { it.value == id && ch.leaderRole(id, it.key) == null }; ef.ran(n.key!!)
        }
        ef.reg("remove_unit_leader_role", "remove_advisor_role") { n, s ->
            val id = target(n.value, s) ?: return@reg
            ch.removeRole(id, if (n.key!!.contains("advisor")) "advisor" else "corps_commander"); ef.ran(n.key!!)
        }
        ef.reg("create_country_leader") { n, s -> generate("country_leader", n, s) }
        ef.reg("create_corps_commander") { n, s -> generate("corps_commander", n, s) }
        ef.reg("create_field_marshal") { n, s -> generate("field_marshal", n, s) }
        ef.reg("create_navy_leader") { n, s -> generate("navy_leader", n, s) }
        ef.reg("create_operative_leader") { n, s -> generate("operative", n, s) }
        ef.reg("generate_character") { n, s ->
            val b = n.value as? Block ?: return@reg
            val roles = ArrayList<CharRole>()
            for (k in Characters.ROLE_KEYS) for (rb in b.blocks(k)) roles.add(roleFrom(k, rb))
            ch.generate(s.tag, b.string("name"), roles); ef.ran(n.key!!)
        }

        ef.reg("promote_leader") { n, s ->
            if (s.char != null) ch.promote(s.tag, s.char) else ch.promoteBest(s.tag)
            ef.ran(n.key!!)
        }
        ef.reg("promote_character") { n, s ->
            val id = target(n.value, s) ?: return@reg
            ch.promote(s.tag, id); ef.ran(n.key!!)
        }
        ef.reg("retire_character") { n, s -> target(n.value, s)?.let { ch.retire(it); fx.host?.retireCharacter(s.tag, it) }; ef.ran(n.key!!) }
        ef.reg("retire_country_leader", "retire") { n, s ->
            val b = n.value as? Block
            val id = if (s.char != null) s.char else ch.leaderOf(s.tag)?.id
            if (id != null) { if (b?.string("ideology") == null || ch.leaderRole(id, s.tag)?.ideology == b.string("ideology")) ch.retire(id) }
            ef.ran(n.key!!)
        }
        ef.reg("kill_country_leader") { n, s -> (ch.leaderOf(s.tag)?.id ?: s.char)?.let { ch.kill(it) }; ef.ran(n.key!!) }
        ef.reg("remove_unit_leader") { n, s -> target(n.value, s)?.let { ch.retire(it) }; ef.ran(n.key!!) }
        ef.reg("set_nationality") { n, s ->
            val v = n.value
            val id = target(if (v is Block) v else null, s) ?: s.char ?: return@reg
            val t = (if (v is Block) v.string("target_country") ?: v.string("country") else (v as? Scalar)?.text) ?: return@reg
            val tag = fx.res.countryArg(t, s) ?: return@reg
            ch.setNationality(id, tag); ef.ran(n.key!!)
        }
        ef.reg("set_character_name", "set_leader_name") { n, s ->
            val id = target(n.value, s) ?: return@reg
            val name = (n.value as? Scalar)?.text ?: (n.value as? Block)?.string("name")
            if (name != null) { ch.state(id).name = name; fx.changed() }; ef.ran(n.key!!)
        }
        ef.regState("set_portraits") { n, s -> val id = target(n.value, s) ?: return@regState; ch.state(id).portrait = n.value.toString(); fx.changed() }

        // traits
        ef.reg("add_trait", "add_unit_leader_trait", "add_country_leader_trait", "add_timed_unit_leader_trait") { n, s ->
            val b = n.value as? Block
            val trait = b?.string("trait") ?: (n.value as? Scalar)?.text ?: return@reg
            val id = (if (n.key == "add_country_leader_trait" && s.char == null) ch.leaderOf(s.tag)?.id else target(b, s)) ?: return@reg
            ch.addTrait(id, trait, b?.string("slot")?.let { null } ?: if (n.key == "add_country_leader_trait") "country_leader" else null)
            if (n.key == "add_timed_unit_leader_trait" && b != null) {
                val d = ef.days(b); if (d > 0) fx.script.timedTraits.add(listOf(id, trait, (fx.today + d).toString()))
            }
            ef.ran(n.key!!)
        }
        ef.reg("remove_trait", "remove_unit_leader_trait", "remove_country_leader_trait") { n, s ->
            val b = n.value as? Block
            val trait = b?.string("trait") ?: (n.value as? Scalar)?.text ?: return@reg
            val id = (if (n.key == "remove_country_leader_trait" && s.char == null) ch.leaderOf(s.tag)?.id else target(b, s)) ?: return@reg
            ch.removeTrait(id, trait); ef.ran(n.key!!)
        }
        ef.reg("swap_ruler_traits", "swap_country_leader_traits") { n, s ->
            val b = n.value as? Block ?: return@reg
            val id = (if (s.char != null) s.char else ch.leaderOf(s.tag)?.id) ?: return@reg
            b.string("remove")?.let { ch.removeTrait(id, it) }
            b.string("add")?.let { ch.addTrait(id, it, "country_leader") }
            ef.ran(n.key!!)
        }
        ef.reg("add_random_trait") { n, s -> ef.ran(n.key!!) }

        // flags
        ef.reg("set_character_flag", "set_unit_leader_flag") { n, s ->
            val id = target(n.value, s) ?: return@reg
            val f = (n.value as? Scalar)?.text ?: (n.value as? Block)?.string("flag") ?: return@reg
            ch.setFlag(id, if (n.key == "set_unit_leader_flag") "ul:$f" else f); ef.ran(n.key!!)
        }
        ef.reg("clr_character_flag", "clr_unit_leader_flag") { n, s ->
            val id = target(n.value, s) ?: return@reg
            val f = (n.value as? Scalar)?.text ?: (n.value as? Block)?.string("flag") ?: return@reg
            ch.clearFlag(id, if (n.key == "clr_unit_leader_flag") "ul:$f" else f); ef.ran(n.key!!)
        }

        // skills
        ef.reg("add_skill_level") { n, s -> val id = s.char ?: return@reg; ch.addStat(id, "skill", fx.res.number(n.value, s)?.toInt() ?: return@reg); ef.ran(n.key!!) }
        for ((k, st) in listOf("add_attack" to "attack_skill", "add_defense" to "defense_skill", "add_planning" to "planning_skill", "add_logistics" to "logistics_skill", "add_maneuver" to "maneuvering_skill", "add_maneuvering" to "maneuvering_skill", "add_coordination" to "coordination_skill"))
            ef.reg(k) { n, s -> val id = s.char ?: return@reg; ch.addStat(id, st, fx.res.number(n.value, s)?.toInt() ?: return@reg); ef.ran(n.key!!) }
        ef.regState("add_scientist_level", "add_scientist_xp", "add_scientist_trait", "add_spy_xp", "add_divisional_commander_xp", "add_unit_leader_xp") { n, s ->
            val id = s.char ?: return@regState
            fx.extras.misc.merge("xp:$id", fx.res.number(n.value, s) ?: ((n.value as? Block)?.let { fx.res.number(it.first("level") ?: it.first("experience") ?: it.first("value"), s) }) ?: 0.0, Double::plus)
        }
        ef.regState("set_can_be_fired_in_advisor_role") { n, s -> val id = target(n.value, s) ?: return@regState; ch.setFlag(id, "no_fire:" + ((n.value as? Block)?.string("slot") ?: "")) }
    }
}
