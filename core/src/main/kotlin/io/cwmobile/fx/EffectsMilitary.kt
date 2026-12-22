package io.cwmobile.fx

import io.cwmobile.script.Block
import io.cwmobile.script.Scalar

/**
 * Army effects: `create_unit`, `division_template`, `delete_unit_template_and_units`, `add_units_to_division_template`, `set_division_template_lock`,
 * `load_oob`, `add_to_war`, `delete_units`. The war simulation and land systems do the work through [FxHost].
 *
 * SIMPLIFICATIONS (not the PC rules): a created division appears at once at full organisation in the first land province of the state in
 * scope (or the capital of its owner); it is a "trained division" for the save (re-created at full strength on load, experience level lost);
 * `division_names_group` follows the template; `start_equipment_factor` is the starting strength, equipment is not taken from the stockpile; no
 * `officer`, `force_equipment_variants`, `location` outside the state, or `prioritize_location` rules; naval effects (`create_ship`,
 * `transfer_ship`, `destroy_ships`) only keep a counter ("state only"); `teleport_armies` only keeps a counter.
 */
class EffectsMilitary(private val fx: FxWorld, private val ef: Effects) {
    private val host get() = fx.host
    private val KV = Regex("(\\w+)\\s*=\\s*(\"((?:[^\"\\\\]|\\\\.)*)\"|[^\\s]+)")

    /** `name = \"X\" division_template = \"Y\" start_experience_factor = 0.3` -> map. */
    private fun parseDivisionString(t: String): Map<String, String> {
        val out = HashMap<String, String>()
        for (m in KV.findAll(t)) out[m.groupValues[1]] = (if (m.groupValues[3].isNotEmpty() || m.groupValues[2].startsWith("\"")) m.groupValues[3] else m.groupValues[2]).replace("\\\"", "\"")
        return out
    }

    fun register() {
        ef.reg("create_unit") { n, s ->
            val b = n.value as? Block ?: return@reg
            val owner = fx.res.countryArg(b.string("owner") ?: s.tag, s) ?: s.tag
            val spec = parseDivisionString(b.string("division") ?: return@reg)
            val tpl = spec["division_template"] ?: return@reg
            val count = fx.res.number(b.first("count"), s)?.toInt() ?: 1
            val h = host ?: return@reg
            val province = b.int("location") ?: s.state?.let { h.provinceOfState(it) } ?: h.capitalProvince(owner) ?: return@reg
            val made = h.createUnits(owner, tpl, spec["name"], count, province, spec["start_experience_factor"]?.toDoubleOrNull() ?: 0.0, spec["start_equipment_factor"]?.toDoubleOrNull() ?: 1.0)
            if (made > 0) { fx.changed(); ef.ran(n.key!!) } else fx.warn("create_unit: template \"$tpl\" of $owner does not exist")
        }
        ef.reg("division_template") { n, s ->
            val b = n.value as? Block ?: return@reg
            if (host?.defineTemplate(s.tag, b) == true) { fx.changed(); ef.ran(n.key!!) }
        }
        ef.reg("delete_unit_template_and_units") { n, s ->
            val b = n.value as? Block
            val id = b?.string("division_template") ?: (n.value as? Scalar)?.text ?: return@reg
            host?.removeTemplate(s.tag, id); fx.changed(); ef.ran(n.key!!)
        }
        ef.reg("add_units_to_division_template") { n, s ->
            val b = n.value as? Block ?: return@reg
            if (host?.extendTemplate(s.tag, b) == true) { fx.changed(); ef.ran(n.key!!) }
        }
        ef.reg("set_division_template_lock") { n, s ->
            val b = n.value as? Block ?: return@reg
            val name = b.string("division_template") ?: return@reg
            host?.lockTemplate(s.tag, name, b.bool("is_locked") ?: true); fx.changed(); ef.ran(n.key!!)
        }
        ef.reg("load_oob", "load_oob_after_load", "set_oob") { n, s ->
            val f = (n.value as? Scalar)?.text ?: return@reg
            if (host?.loadOob(s.tag, f) == true) { fx.changed(); ef.ran(n.key!!) }
        }
        ef.reg("add_to_war", "force_add_to_war") { n, s ->
            val b = n.value as? Block ?: return@reg
            val ally = fx.res.countryArg(b.string("targeted_alliance") ?: b.string("ally") ?: return@reg, s) ?: return@reg
            val enemy = fx.res.countryArg(b.string("enemy") ?: return@reg, s) ?: return@reg
            if (host?.joinWarOf(s.tag, ally, enemy) != true) host?.declareWar(s.tag, enemy)
            fx.changed(); ef.ran(n.key!!)
        }
        ef.reg("delete_unit", "delete_units") { n, s ->
            val b = n.value as? Block
            val count = b?.let { fx.res.number(it.first("amount") ?: it.first("count"), s)?.toInt() } ?: Int.MAX_VALUE
            host?.disband(s.tag, count, s.state); fx.changed(); ef.ran(n.key!!)
        }
        ef.regState("teleport_armies", "set_division_template_cap", "create_ship", "transfer_ship", "transfer_navy", "destroy_ships", "damage_units", "delete_unit_template", "add_manpower_to_state", "create_unit_leader", "add_equipment_bonus", "add_relation_modifier") { n, s ->
            fx.extras.misc.merge("${n.key}:${s.tag}", 1.0, Double::plus)
        }
    }
}
