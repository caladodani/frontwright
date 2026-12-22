package io.cwmobile.fx

import io.cwmobile.script.Block
import io.cwmobile.script.Node
import io.cwmobile.script.Scalar
import io.cwmobile.script.Value

/**
 * State, territory and country effects added in the script coverage stage: cores and claims, state control and transfer, release of countries,
 * resistance/compliance/category/name of states, capital, cosmetic tags, command power, AI strategy lines, tech sharing, party names, rules and the
 * other facts of [CountryExtras]. Effects marked "state only" (see [Effects.regState]) keep their state, which triggers read back and the save
 * keeps, but no other system of the engine reacts to them; the README table says which.
 */
class EffectsWorld(private val fx: FxWorld, private val ef: Effects) {
    private val terr get() = fx.territory
    private val ex get() = fx.extras
    private val host get() = fx.host

    private fun stateArg(v: Value?, s: Scope): Int? {
        val n = fx.res.number(v, s)?.toInt()
        if (n != null) return n
        return (v as? Block)?.let { fx.res.number(it.first("state") ?: it.first("id"), s)?.toInt() }
    }

    private fun tagArg(v: Value?, s: Scope) = ef.tagArg(v, s)

    private fun num(v: Value?, s: Scope) = fx.res.number(v, s)

    private fun release(from: String, target: String, puppet: Boolean, onControlled: Boolean) {
        val h = host ?: return
        val states = fx.data.states.keys.filter { st ->
            fx.territory.isCore(st, target) && (if (onControlled) h.stateController(st) == from else h.stateOwner(st) == from)
        }
        for (st in states) h.transferState(st, target)
        val t = fx.state(target)
        t.exists = true
        t.overlord = if (puppet) from else null
        fx.changed()
    }

    fun register() {
        // ---- cores and claims
        ef.reg("add_core_of", "add_state_core") { n, s ->
            // `add_core_of = TAG` in a state scope; `add_state_core = 69` in a country scope (the country gets a core on state 69)
            if (s.state != null && n.key == "add_core_of") tagArg(n.value, s)?.let { terr.addCore(s.state, it) }
            else stateArg(n.value, s)?.let { st -> terr.addCore(st, s.tag) }
            ef.ran(n.key!!)
        }
        ef.reg("remove_core_of", "remove_state_core") { n, s ->
            if (s.state != null && n.key == "remove_core_of") tagArg(n.value, s)?.let { terr.removeCore(s.state, it) }
            else stateArg(n.value, s)?.let { st -> terr.removeCore(st, s.tag) }
            ef.ran(n.key!!)
        }
        ef.reg("add_claim_by") { n, s -> val st = s.state ?: return@reg; tagArg(n.value, s)?.let { terr.addClaim(st, it) }; ef.ran(n.key!!) }
        ef.reg("remove_claim_by") { n, s -> val st = s.state ?: return@reg; tagArg(n.value, s)?.let { terr.removeClaim(st, it) }; ef.ran(n.key!!) }
        ef.reg("add_state_claim") { n, s -> stateArg(n.value, s)?.let { terr.addClaim(it, s.tag) }; ef.ran(n.key!!) }
        ef.reg("remove_state_claim") { n, s -> stateArg(n.value, s)?.let { terr.removeClaim(it, s.tag) }; ef.ran(n.key!!) }
        ef.reg("add_contested_owner") { n, s -> val st = s.state ?: return@reg; tagArg(n.value, s)?.let { terr.contested.getOrPut(st) { LinkedHashSet() }.add(it) }; fx.changed(); ef.ran(n.key!!) }
        ef.reg("remove_contested_owner") { n, s -> val st = s.state ?: return@reg; tagArg(n.value, s)?.let { terr.contested[st]?.remove(it) }; fx.changed(); ef.ran(n.key!!) }

        // ---- control and ownership
        ef.reg("set_state_controller") { n, s ->
            // in a country scope `= 784` makes the country control state 784; in a state scope `= TAG` gives that state to TAG
            if (s.state != null) tagArg(n.value, s)?.let { host?.setStateController(s.state, it) } else stateArg(n.value, s)?.let { host?.setStateController(it, s.tag) }
            fx.changed(); ef.ran(n.key!!)
        }
        ef.reg("set_state_controller_to") { n, s -> val st = s.state ?: return@reg; tagArg(n.value, s)?.let { host?.setStateController(st, it) }; fx.changed(); ef.ran(n.key!!) }
        ef.reg("transfer_state_to", "set_state_owner_to") { n, s -> val st = s.state ?: return@reg; tagArg(n.value, s)?.let { fx.transferState(st, it) }; ef.ran(n.key!!) }
        ef.reg("release") { n, s -> tagArg(n.value, s)?.let { release(s.tag, it, puppet = false, onControlled = false) }; ef.ran(n.key!!) }
        ef.reg("release_on_controlled") { n, s -> tagArg(n.value, s)?.let { release(s.tag, it, puppet = false, onControlled = true) }; ef.ran(n.key!!) }
        ef.reg("release_puppet") { n, s -> tagArg(n.value, s)?.let { release(s.tag, it, puppet = true, onControlled = false) }; ef.ran(n.key!!) }
        ef.reg("release_puppet_on_controlled") { n, s -> tagArg(n.value, s)?.let { release(s.tag, it, puppet = true, onControlled = true) }; ef.ran(n.key!!) }
        ef.reg("set_capital") { n, s ->
            val st = stateArg(n.value, s) ?: ((n.value as? Block)?.int("province")?.let { p -> fx.data.states.values.firstOrNull { p in it.provinces }?.id }) ?: return@reg
            fx.script.capitals[s.tag] = st; fx.changed(); ef.ran(n.key!!)
        }

        // ---- the state itself
        ef.reg("set_state_category") { n, s -> val st = s.state ?: return@reg; (n.value as? Scalar)?.text?.let { terr.category[st] = it; fx.changed() }; ef.ran(n.key!!) }
        ef.reg("set_state_name") { n, s -> val st = s.state ?: return@reg; (n.value as? Scalar)?.text?.let { terr.names[st] = it; fx.changed() }; ef.ran(n.key!!) }
        ef.reg("add_resistance", "set_resistance", "add_resistance_target", "set_resistance_target") { n, s ->
            val st = s.state ?: return@reg
            val x = num(n.value, s) ?: ((n.value as? Block)?.let { num(it.first("amount") ?: it.first("value"), s) }) ?: return@reg
            if (n.key!!.startsWith("set")) terr.resistance[st] = x else terr.resistance.merge(st, x, Double::plus)
            fx.changed(); ef.ran(n.key!!)
        }
        ef.reg("add_compliance", "set_compliance") { n, s ->
            val st = s.state ?: return@reg
            val x = num(n.value, s) ?: ((n.value as? Block)?.let { num(it.first("amount") ?: it.first("value"), s) }) ?: return@reg
            if (n.key == "set_compliance") terr.compliance[st] = x else terr.compliance.merge(st, x, Double::plus)
            fx.changed(); ef.ran(n.key!!)
        }
        ef.reg("add_resource") { n, s ->
            val b = n.value as? Block ?: return@reg
            val st = b.int("state") ?: s.state ?: return@reg
            val type = b.string("type") ?: return@reg
            val amt = num(b.first("amount"), s) ?: return@reg
            ex.stateResources.getOrPut(st) { HashMap() }.merge(type, amt, Double::plus); fx.changed(); ef.ran(n.key!!)
        }
        ef.reg("set_demilitarized_zone") { n, s ->
            val st = s.state ?: return@reg
            if ((n.value as? Scalar)?.asBool() == false) fx.dip.demilitarized.remove(st) else fx.dip.demilitarize(st, 3650)
            ef.ran(n.key!!)
        }
        ef.regState("add_victory_points", "set_victory_points") { n, s ->
            val b = n.value as? Block ?: return@regState
            val p = b.int("province") ?: return@regState
            val v = b.int("value") ?: return@regState
            if (n.key == "set_victory_points") ex.victoryPoints[p] = v else ex.victoryPoints.merge(p, v, Int::plus)
            fx.changed()
        }
        ef.regState("set_occupation_law") { n, s -> (n.value as? Scalar)?.text?.let { fx.territory.occupationLaw[s.tag] = it; fx.changed() } }
        ef.regState("set_garrison_strength", "set_building_level", "damage_building", "remove_building", "build_railway", "add_offsite_building", "add_building_construction_progress", "add_mines", "add_manpower_to_state", "set_zone", "force_update_map_mode") { n, s ->
            ex.misc.merge("${n.key}:${s.state ?: s.tag}", 1.0, Double::plus)
        }

        // ---- the country: simple facts
        ef.reg("set_cosmetic_tag") { n, s -> (n.value as? Scalar)?.text?.let { ex.cosmeticTag[s.tag] = it; fx.changed() }; ef.ran(n.key!!) }
        ef.reg("drop_cosmetic_tag") { n, s -> ex.cosmeticTag.remove(s.tag); fx.changed(); ef.ran(n.key!!) }
        ef.regState("add_command_power") { n, s -> num(n.value, s)?.let { ex.commandPower.merge(s.tag, it, Double::plus); fx.changed() } }
        ef.regState("add_ai_strategy_group") { n, s -> ex.misc.merge("ai_group:${s.tag}", 1.0, Double::plus) }
        ef.reg("add_to_tech_sharing_group") { n, s -> (n.value as? Scalar)?.text?.let { ex.techGroups.getOrPut(s.tag) { LinkedHashSet() }.add(it); fx.changed() }; ef.ran(n.key!!) }
        ef.reg("remove_from_tech_sharing_group") { n, s -> (n.value as? Scalar)?.text?.let { ex.techGroups[s.tag]?.remove(it); fx.changed() }; ef.ran(n.key!!) }
        ef.reg("set_rule", "add_relation_rule_override") { n, s ->
            val b = n.value as? Block ?: return@reg
            for (e in b.keyed()) e.scalar?.asBool()?.let { ex.rules.getOrPut(s.tag) { LinkedHashMap() }[e.key!!] = it }
            fx.changed(); ef.ran(n.key!!)
        }
        ef.reg("set_party_name") { n, s ->
            val b = n.value as? Block ?: return@reg
            val ideo = b.string("ideology") ?: return@reg
            ex.partyNames[s.tag + "|" + ideo] = b.string("long_name") ?: b.string("name") ?: return@reg
            fx.changed(); ef.ran(n.key!!)
        }
        ef.reg("unlock_national_focus") { n, s ->
            val id = (n.value as? Scalar)?.text ?: return@reg
            ex.unlockedFocus.getOrPut(s.tag) { LinkedHashSet() }.add(id)
            fx.completeFocus(s.tag, id)  // unlocking a focus completes it for the country without a cost (the PC game gives it for free as well)
            ef.ran(n.key!!)
        }
        ef.reg("uncomplete_national_focus") { n, s ->
            val id = (n.value as? Block)?.string("focus") ?: (n.value as? Scalar)?.text ?: return@reg
            if (fx.state(s.tag).completed.remove(id)) fx.changed()
            ef.ran(n.key!!)
        }
        ef.regState("reduce_focus_completion_cost") { n, s ->
            val b = n.value as? Block ?: return@regState
            val f = b.string("focus") ?: return@regState
            ex.misc.merge("focuscost:${s.tag}:$f", num(b.first("cost"), s) ?: 0.0, Double::plus)
        }
        ef.reg("activate_shine_on_focus") { n, s -> (n.value as? Scalar)?.text?.let { ex.shine.getOrPut(s.tag) { LinkedHashSet() }.add(it); fx.changed() }; ef.ran(n.key!!) }
        ef.reg("deactivate_shine_on_focus") { n, s -> (n.value as? Scalar)?.text?.let { ex.shine[s.tag]?.remove(it); fx.changed() }; ef.ran(n.key!!) }
        ef.reg("mark_focus_tree_layout_dirty", "force_update_dynamic_modifier") { n, s -> fx.changed(); ef.ran(n.key!!) }
        ef.reg("load_focus_tree") { n, s ->
            val id = (n.value as? Scalar)?.text ?: (n.value as? Block)?.string("tree") ?: return@reg
            fx.script.focusTree[s.tag] = id; fx.changed(); ef.ran(n.key!!)
        }
        // ---- decisions and missions (see DecisionEngine)
        fun targetRef(b: Block?, s: Scope): Ref? {
            val t = b?.string("target") ?: return null
            return fx.res.path(t, s)?.ref()
        }
        ef.reg("activate_mission") { n, s -> (n.value as? Scalar)?.text?.let { fx.decisions.activateMission(s.tag, it) }; ef.ran(n.key!!) }
        ef.reg("remove_mission") { n, s -> (n.value as? Scalar)?.text?.let { fx.decisions.removeMission(s.tag, it) }; ef.ran(n.key!!) }
        ef.reg("add_days_mission_timeout") { n, s ->
            val b = n.value as? Block ?: return@reg
            val id = b.string("mission") ?: return@reg
            fx.decisions.addMissionDays(s.tag, id, num(b.first("days"), s)?.toInt() ?: 0); ef.ran(n.key!!)
        }
        ef.reg("activate_decision") { n, s ->
            val d = (n.value as? Scalar)?.text?.let { fx.decisions.byId[it] } ?: return@reg
            fx.decisions.activate(s.tag, d); ef.ran(n.key!!)
        }
        ef.reg("remove_decision") { n, s -> (n.value as? Scalar)?.text?.let { fx.decisions.remove(s.tag, it) }; ef.ran(n.key!!) }
        ef.reg("add_days_remove") { n, s ->
            val b = n.value as? Block ?: return@reg
            fx.decisions.addDaysRemove(s.tag, b.string("decision") ?: return@reg, num(b.first("days"), s)?.toInt() ?: 0); ef.ran(n.key!!)
        }
        ef.reg("activate_targeted_decision") { n, s ->
            val b = n.value as? Block ?: return@reg
            val id = b.string("decision") ?: b.string("mission") ?: return@reg
            val d = fx.decisions.byId[id] ?: return@reg
            val t = targetRef(b, s)
            if (d.mission) fx.decisions.activateMission(s.tag, id, t, force = true) else fx.decisions.activate(s.tag, d, t)
            ef.ran(n.key!!)
        }
        ef.reg("remove_targeted_decision") { n, s ->
            val b = n.value as? Block ?: return@reg
            val id = b.string("decision") ?: b.string("mission") ?: return@reg
            val t = targetRef(b, s)
            if (fx.decisions.byId[id]?.mission == true) fx.decisions.removeMission(s.tag, id, t) else fx.decisions.remove(s.tag, id, t)
            ef.ran(n.key!!)
        }
        ef.regState("activate_decision_category", "remove_decision_category", "remove_decision_on_cooldown") { n, s -> ex.misc.merge("${n.key}:${s.tag}", 1.0, Double::plus) }
        ef.reg("start_civil_war") { n, s -> (n.value as? Block)?.let { b -> fx.civilWars.start(s.tag, b, s) }; ef.ran(n.key!!) }
        // ---- power balance (the balance of power of Waking the Tiger and others): the value is kept, no mechanic acts on it
        ef.regState("add_power_balance_value") { n, s ->
            val b = n.value as? Block ?: return@regState
            val id = b.string("id") ?: return@regState
            ex.balance.merge(id, (num(b.first("value"), s) ?: 0.0), Double::plus); fx.changed()
        }
        ef.regState("set_power_balance") { n, s ->
            val b = n.value as? Block ?: return@regState
            val id = b.string("id") ?: return@regState
            ex.balance.putIfAbsent(id, num(b.first("value"), s) ?: 0.0); fx.changed()
        }
        ef.regState("remove_power_balance") { n, s -> (n.value as? Block)?.string("id")?.let { ex.balance.remove(it); ex.balanceModifiers.remove(it); fx.changed() } }
        ef.regState("add_power_balance_modifier") { n, s ->
            val b = n.value as? Block ?: return@regState
            val id = b.string("id") ?: return@regState
            ex.balanceModifiers.getOrPut(id) { LinkedHashSet() }.add(b.string("modifier") ?: return@regState); fx.changed()
        }
        ef.regState("remove_power_balance_modifier") { n, s ->
            val b = n.value as? Block ?: return@regState
            ex.balanceModifiers[b.string("id") ?: return@regState]?.remove(b.string("modifier")); fx.changed()
        }
        ef.regState("create_production_license") { n, s ->
            val b = n.value as? Block ?: return@regState
            val t = fx.res.countryArg(b.string("target") ?: return@regState, s) ?: return@regState
            ex.licenses.getOrPut(s.tag) { ArrayList() }.add(t + "|" + (b.block("equipment")?.string("type") ?: "")); fx.changed()
        }
        ef.regState("add_faction_initiative", "add_faction_influence_ratio", "add_faction_influence", "set_faction_manifest", "set_faction_rule", "finalize_border_war", "set_border_war", "create_dynamic_country_placeholder", "add_cic",
            "add_decryption", "modify_building_resources", "remove_resource_rights", "add_equipment_bonus", "inherit_technology", "unlock_tactic", "construct_building_in_random_province", "add_relation_modifier", "remove_relation_modifier", "set_occupation_law_where_available", "reset_province_name") { n, s ->
            ex.misc.merge("${n.key}:${s.tag}", 1.0, Double::plus)
        }
        ef.reg("transfer_units_fraction") { n, s ->
            val b = n.value as? Block ?: return@reg
            val t = fx.res.countryArg(b.string("target") ?: return@reg, s) ?: return@reg
            val size = num(b.first("size"), s) ?: 1.0
            fx.host?.transferFraction(s.tag, t, size); fx.changed(); ef.ran(n.key!!)
        }
        ef.reg("give_military_access") { n, s -> tagArg(n.value, s)?.let { fx.dip.access.add(s.tag to it) }; fx.changed(); ef.ran(n.key!!) }
        ef.reg("remove_wargoal") { n, s ->
            val b = n.value as? Block ?: return@reg
            val t = tagArg(b.first("target"), s) ?: return@reg
            fx.state(s.tag).wargoals.removeAll { it.target == t && (b.string("type") == null || it.type == b.string("type")) }; fx.changed(); ef.ran(n.key!!)
        }
        ef.reg("set_division_template_cap") { n, s -> fx.extras.misc.merge("template_cap:${s.tag}", 1.0, Double::plus); ef.ran(n.key!!) }
        ef.reg("leave_faction") { n, s -> fx.factions.remove(s.tag); fx.changed(); ef.ran(n.key!!) }
        ef.reg("set_war_support") { n, s -> num(n.value, s)?.let { v -> val cs = fx.state(s.tag); cs.wsAdd += v - fx.warSupport(s.tag); fx.changed() }; ef.ran(n.key!!) }
        ef.reg("set_stability") { n, s -> num(n.value, s)?.let { v -> val cs = fx.state(s.tag); cs.stabAdd += v - fx.stability(s.tag); fx.changed() }; ef.ran(n.key!!) }
        ef.regState("add_legitimacy", "set_legitimacy") { n, s -> num(n.value, s)?.let { v -> if (n.key == "set_legitimacy") ex.legitimacy[s.tag] = v else ex.legitimacy.merge(s.tag, v, Double::plus); fx.changed() } }
        ef.regState("add_autonomy_score", "add_autonomy_ratio") { n, s ->
            val b = n.value as? Block ?: return@regState
            val t = fx.res.countryArg(b.string("target") ?: "", s) ?: return@regState
            ex.autonomyScore.merge(t, num(b.first("value"), s) ?: 0.0, Double::plus); fx.changed()
        }
        ef.regState("add_threat") { n, s -> num(n.value, s)?.let { ex.threat.merge(s.tag, it, Double::plus); fx.changed() } }
        ef.regState("add_faction_goal", "add_faction_goal_slot") { n, s -> ex.factionGoals.getOrPut(s.tag) { ArrayList() }.add(n.value.toString()) }
        ef.regState("add_breakthrough_progress") { n, s -> num(n.value, s)?.let { ex.breakthrough.merge(s.tag, it, Double::plus); fx.changed() } }
        ef.regState("add_doctrine_cost_reduction", "add_mastery_bonus", "add_mastery") { n, s ->
            val b = n.value as? Block
            ex.doctrineDiscount.merge(s.tag, b?.let { num(it.first("cost_reduction") ?: it.first("value") ?: it.first("bonus"), s) } ?: 1.0, Double::plus)
        }
        ef.regState("give_resource_rights") { n, s ->
            val b = n.value as? Block ?: return@regState
            ex.resourceRights.add(s.tag + "|" + b.string("receiver") + "|" + b.string("state"))
        }
        ef.regState("send_embargo", "release_autonomy", "send_equipment", "create_import", "add_equipment_subsidy", "add_attack_bonus", "add_war_support_policy",
            "add_intel", "create_intelligence_agency", "upgrade_intelligence_agency", "add_ace", "set_ideology_drift", "set_politics_ignored", "set_collaboration", "remove_collaboration", "add_collaboration",
            "prioritize", "add_project_progress_ratio", "start_border_war", "add_fuel", "set_fuel_ratio", "add_enemy_unit", "set_faction_name", "navy_experience", "air_experience", "add_naval_experience", "set_naval_experience",
            "create_ship_variant", "create_railway_gun", "add_tech_sharing", "complete_prototype_reward_effect", "set_equipment_fraction") { n, s ->
            ex.misc.merge("${n.key}:${s.tag}", 1.0, Double::plus)
        }
        ef.reg("add_equipment_production") { n, s ->
            val b = n.value as? Block ?: return@reg
            val eq = b.block("equipment")?.string("type") ?: return@reg
            val sim = host?.economy() ?: return@reg
            val factories = b.int("requested_factories") ?: 1
            sim.addLine(s.tag, eq, factories); fx.changed(); ef.ran(n.key!!)
        }
        ef.regState("create_equipment_variant") { n, s ->
            val b = n.value as? Block ?: return@regState
            val name = b.string("name") ?: b.string("type") ?: return@regState
            ex.variants.getOrPut(s.tag) { LinkedHashSet() }.add(name); fx.changed()
        }
    }
}
