package io.cwmobile.fx

import io.cwmobile.economy.ResearchSlot
import io.cwmobile.game.Tri
import io.cwmobile.script.Block
import io.cwmobile.script.Node
import io.cwmobile.script.Scalar
import io.cwmobile.script.Value

/** How the interpreter treats an effect key: executes it, keeps its state only, accepts and ignores it, does not know it, or only draws a tooltip. */
enum class EffKind { EXEC, STATE, IGNORED, UNSUPPORTED, TOOLTIP }

typealias EffectFn = (Node, Scope) -> Unit

/**
 * Runs the common subset of Clausewitz effects against the live world. Anything it does not know is counted in
 * [FxWorld.unsupportedEffects] and skipped. Effects that need systems this engine does not have are accepted and counted in
 * [FxWorld.ignoredEffects] so that a focus is not reported as failed because of them. Newer effects are registered in [handlers] by the
 * modules `EffectsVars`, `EffectsChars`, `EffectsWorld`... (a key in [handlers] is EXECUTED, in [stateOnly] only its state is kept).
 */
class Effects(private val fx: FxWorld) {
    private val data get() = fx.data
    private val cond get() = fx.conditions

    /** Effect key -> implementation (the modules fill it in; the older effects are in [exec]). */
    val handlers = HashMap<String, EffectFn>()
    /** Handlers that only keep state (saved and readable by triggers) and have no other system behind them. */
    val stateOnly = HashSet<String>()

    init {
        EffectsVars(fx, this).register()
        EffectsChars(fx, this).register()
        EffectsWorld(fx, this).register()
        EffectsMilitary(fx, this).register()
    }

    fun reg(vararg keys: String, fn: EffectFn) { for (k in keys) handlers[k] = fn }
    /** A handler that only keeps state: it counts as run when it returns (the others call [ran] themselves when they did their work). */
    fun regState(vararg keys: String, fn: EffectFn) { for (k in keys) { handlers[k] = { n, s -> fn(n, s); fx.noteRan(k) }; stateOnly.add(k) } }

    companion object {
        /** Effects that only draw a tooltip or are keys of an event option / focus that are not effects. */
        val TOOLTIP_ONLY = setOf(
            "custom_effect_tooltip", "effect_tooltip", "tooltip", "show_ideas_tooltip", "custom_override_tooltip", "log", "name", "trigger", "ai_chance",
            "original_recipient_only", "highlight_states", "random_select_amount", "event_option_tooltip", "display_individual_scopes", "show_unit_leaders_tooltip", "show_mio_idea_tooltip", "fire_only_once", "hidden", "ai_will_do", "set_province_name", "modifier",
            "unlock_decision_tooltip", "unlock_decision_category_tooltip", "show_mio_tooltip", "unlock_military_industrial_organization_tooltip", "unlock_mio_trait_tooltip", "character_list_tooltip",
            "activate_mission_tooltip", "play_song", "reset_province_name", "alternative_tooltip", "include_invisible", "limit",
            // the profile / statistics steps of the shipped scripts (career profile, achievements): nothing a game state depends on
            "career_profile_step_missiolini", "career_profile_step",

        )

        /** Effects accepted but not simulated: this engine has no threat, command power, AI strategy, intelligence or equipment-variant systems. */
        val IGNORED = setOf(
            "add_command_power",
            "add_to_tech_sharing_group", "set_rule", "create_import", "send_equipment", "add_attack_bonus", "add_war_support_policy",
            "add_breakthrough_progress", "add_offsite_building",
            "set_victory_points", "add_victory_points", "force_update_map_mode",
            "create_unit", "create_operative_leader", "upgrade_intelligence_agency", "create_intelligence_agency", "add_ace", "delete_unit_template_and_units",
            "add_doctrine_cost_reduction", "add_mastery_bonus", "add_mastery", "prioritize", "set_demilitarized_zone", "add_resource", "remove_building",
            "create_faction_from_template", "add_faction_goal",
            "add_faction_goal_slot", "remove_from_tech_sharing_group", "send_embargo", "release_autonomy", "set_can_be_fired_in_advisor_role",
            "add_scientist_role", "remove_unit_leader",
            "navy_experience", "air_experience", "add_naval_experience", "set_naval_experience",
            "create_equipment_variant", "create_ship_variant", "create_railway_gun", "load_oob", "load_oob_after_load", "set_oob", "set_naval_oob", "division_template",
            "add_equipment_production", "add_tech_sharing", "add_manpower_to_state", "add_building_construction_progress",
            "add_equipment_subsidy", "set_ideology_drift", "set_politics_ignored",
            "set_equipment_fraction", "set_occupation_law", "set_garrison_strength",
            "add_intel", "add_scientist_xp", "add_spy_xp", "build_railway", "set_legitimacy",
            "give_resource_rights", "add_project_progress_ratio", "start_border_war", "set_zone",
            "complete_prototype_reward_effect", "add_scientist_trait",
            "damage_building", "set_building_level", "create_colonial_puppet", "add_fuel", "set_fuel_ratio", "add_enemy_unit", "set_faction_name",
            "set_collaboration", "remove_collaboration", "add_collaboration", "add_legitimacy",
            "add_ai_strategy_group", "add_mines",
        )

        /** Effect keys the older `exec` implements. */
        val SUPPORTED = setOf(
            "add_political_power", "add_stability", "add_war_support", "add_manpower", "add_research_slot", "set_research_slots", "add_ideas", "add_idea", "remove_ideas", "remove_idea",
            "swap_ideas", "add_timed_idea", "add_tech_bonus", "set_technology", "add_equipment_to_stockpile", "add_building_construction",
            "add_extra_state_shared_building_slots", "set_country_flag", "clr_country_flag", "set_global_flag", "clr_global_flag", "set_state_flag", "clr_state_flag",
            "country_event", "news_event", "declare_war_on", "create_wargoal", "annex_country", "puppet", "end_puppet", "transfer_state",
            "complete_national_focus", "random_list", "random", "hidden_effect", "if", "IF", "else", "ELSE", "else_if", "ELSE_IF",
            "create_faction", "create_faction_from_template", "add_to_faction", "remove_from_faction", "dismantle_faction", "set_autonomy",
            "add_popularity", "set_politics", "set_popularities", "give_guarantee", "add_ai_strategy", "activate_mission", "remove_mission",
            "add_named_threat", "add_opinion_modifier", "reverse_add_opinion_modifier", "remove_opinion_modifier", "set_truce", "diplomatic_relation", "white_peace",
            "army_experience", "set_grand_doctrine", "recruit_character", "add_dynamic_modifier", "remove_dynamic_modifier", "state_event", "unit_leader_event", "operative_leader_event",
        )

        private val SCOPE_KEYS = setOf("ROOT", "FROM", "PREV", "THIS", "OWNER", "CONTROLLER", "owner", "controller", "capital_scope", "overlord", "faction_leader", "root", "from", "prev", "this", "OVERLORD")
        private val CONTAINER_KEYS = setOf("hidden_effect", "if", "IF", "else", "ELSE", "else_if", "ELSE_IF", "random_list", "random", "while_loop_effect", "for_loop_effect", "for_each_loop", "for_each_scope_loop")
    }

    /** True for a key that only holds other effects (so the coverage walk looks inside it). */
    fun isContainer(k: String): Boolean = k in CONTAINER_KEYS || ScopeIter.supported(k) || k in SCOPE_KEYS || ScopeKeys.isTagKey(k, data) || k.all { it.isDigit() }

    fun classify(k: String): EffKind = when {
        k in handlers -> if (k in stateOnly) EffKind.STATE else EffKind.EXEC
        k in SUPPORTED -> EffKind.EXEC
        k in TOOLTIP_ONLY -> EffKind.TOOLTIP
        k in IGNORED -> EffKind.IGNORED
        else -> EffKind.UNSUPPORTED
    }

    /** True when the interpreter enters the scope [k] and runs the effects inside. */
    fun scopeSupported(k: String): Boolean {
        if (k in SCOPE_KEYS || ScopeKeys.isTagKey(k, data) || k.all { it.isDigit() } || k.startsWith("event_target:") || k.startsWith("var:") || k.startsWith("global.")) return true
        if (ScopeKeys.dotted(k)) return true
        if (ScopeIter.supported(k) && !k.startsWith("any_") && !k.startsWith("all_")) return true
        return fx.characters.has(k)
    }

    fun loopSupported(k: String): Boolean = k in handlers

    private var depth = 0

    /** Run every effect of [b] in scope [s]. */
    fun run(b: Block?, s: Scope) {
        if (b == null || depth > 60) return
        depth++
        try {
            var lastCond: Boolean? = null
            for (n in b.entries) {
                val k = n.key ?: continue
                if (s.ctx.loopBreak) return
                when (k) {
                    "if", "IF" -> lastCond = doIf(n.value as? Block, s)
                    "else_if", "ELSE_IF" -> if (lastCond == false) lastCond = doIf(n.value as? Block, s)
                    "else", "ELSE" -> if (lastCond == false) { run(n.value as? Block, s); lastCond = true }
                    else -> { lastCond = null; exec(k, n, s) }
                }
            }
        } finally { depth-- }
    }

    private fun doIf(b: Block?, s: Scope): Boolean {
        if (b == null) return false
        val ok = b.block("limit")?.let { cond.eval(it, s) == Tri.TRUE } ?: true
        // an `else` that follows an `if` / `else_if` inside the block belongs to that inner chain (the data has `IF = { limit = .. if = { .. } else = { .. } }`):
        // it runs with the block when the limit holds and is skipped with it. Only an `else` that stands alone in the block (no inner if before it) is read
        // as the else of this `if` (ENGINE reading kept from the earlier code; the game's own files do not use that form).
        if (ok) { run(Block(b.entries.filter { it.key != "limit" }), s); return true }
        val es = b.entries
        for ((i, e) in es.withIndex()) {
            if (!e.key.equals("else", true)) continue
            val prev = es.take(i).lastOrNull { it.key != null && it.key != "limit" }?.key
            if (prev != null && (prev.equals("if", true) || prev.equals("else_if", true))) continue
            (e.value as? Block)?.let { run(it, s) }
            break
        }
        return false
    }

    // ------------------------------------------------------------------ values

    private fun cs(s: Scope) = fx.state(s.tag)

    /** A number written as a literal, as `{ value = x }`, as a variable or as a property of the scope. */
    fun number(v: Value?, s: Scope): Double? = fx.res.number(v, s)

    private fun isTag(k: String) = k.length == 3 && k.all { it.isUpperCase() || it.isDigit() } && (data.tags.containsKey(k) || data.countries.containsKey(k))

    fun tagArg(v: Value?, s: Scope): String? {
        val t = ((v as? Scalar)?.text ?: (v as? Block)?.string("target") ?: (v as? Block)?.string("tag")) ?: return null
        return fx.res.countryArg(t, s)
    }

    fun days(b: Block): Int = ((b.double("days") ?: 0.0) + (b.double("months") ?: 0.0) * 30 + (b.double("years") ?: 0.0) * 365).toInt()

    // ------------------------------------------------------------------ dispatch

    fun ran(k: String) { fx.executed++; fx.noteRan(k) }

    private fun exec(k: String, n: Node, s: Scope) {
        if (!fx.measure || k in handlers || k !in SUPPORTED || k in CONTAINER_KEYS) { execInner(k, n, s); return }
        val before = fx.ranBy[k] ?: 0
        execInner(k, n, s)
        if ((fx.ranBy[k] ?: 0) == before) fx.noteNoWork(k, n, s)
    }

    private fun execInner(k: String, n: Node, s: Scope) {
        val v = n.value
        handlers[k]?.let {
            fx.noteAttempt(k)
            if (fx.measure) {
                val before = fx.ranBy[k] ?: 0
                it(n, s)
                if ((fx.ranBy[k] ?: 0) == before) fx.noteNoWork(k, n, s)
            } else it(n, s)
            return
        }
        if (scopeChange(k, v, s)) return
        if (k in SUPPORTED && k !in CONTAINER_KEYS) fx.noteAttempt(k)
        when (k) {
            "hidden_effect" -> run(v as? Block, s)
            "random" -> {
                val b = v as? Block ?: return
                val ch = number(b.first("chance"), s) ?: 50.0
                if (fx.rng.nextDouble() * 100.0 < ch) run(Block(b.entries.filter { it.key != "chance" }), s)
                ran(k)
            }
            "add_political_power" -> number(v, s)?.let { fx.addPp(s.tag, it); ran(k) } ?: fx.noteUnsupported("$k (non-numeric value)")
            "add_stability" -> number(v, s)?.let { cs(s).stabAdd += it; fx.changed(); ran(k) }
            "add_war_support" -> number(v, s)?.let { cs(s).wsAdd += it; fx.changed(); ran(k) }
            "army_experience" -> number(v, s)?.let { if (fx.host?.addArmyExperience(s.tag, it) == true) ran(k) }
            "set_grand_doctrine" -> (v as? Scalar)?.text?.let { if (fx.host?.setGrandDoctrine(s.tag, it) == true) ran(k) }
            "recruit_character" -> ((v as? Scalar)?.text ?: (v as? Block)?.string("character"))?.let { id ->
                val tag = s.tag
                fx.characters.recruit(tag, id)
                fx.host?.recruitCharacter(tag, id)
                ran(k)
            }
            "add_manpower" -> {
                val e = fx.host?.economy()?.eco(s.tag)
                val d = number(v, s)
                if (e != null && d != null) { e.manpower = Math.max(0.0, e.manpower + d); fx.host?.economy()?.touch(); ran(k) }
            }
            "add_research_slot" -> {
                val e = fx.host?.economy()?.eco(s.tag); val c = number(v, s)?.toInt() ?: 1
                if (e != null) { repeat(c) { e.slots.add(ResearchSlot()) }; fx.host?.economy()?.touch(); ran(k) }
            }
            "set_research_slots" -> {
                val e = fx.host?.economy()?.eco(s.tag); val c = number(v, s)?.toInt()
                if (e != null && c != null) { while (e.slots.size < c) e.slots.add(ResearchSlot()); while (e.slots.size > c && e.slots.last().tech == null) e.slots.removeAt(e.slots.size - 1); fx.host?.economy()?.touch(); ran(k) }
            }
            "add_ideas", "add_idea" -> {
                val ids = if (v is Block) v.items() else listOfNotNull((v as? Scalar)?.text)
                for (id in ids) fx.addIdea(s.tag, id)
                ran(k)
            }
            "remove_ideas", "remove_idea" -> {
                val ids = if (v is Block) v.items() else listOfNotNull((v as? Scalar)?.text)
                for (id in ids) fx.removeIdea(s.tag, id)
                ran(k)
            }
            "swap_ideas" -> {
                val b = v as? Block ?: return
                val rem = b.string("remove_idea"); val add = b.string("add_idea")
                if (rem != null) fx.removeIdea(s.tag, rem)
                if (add != null) fx.addIdea(s.tag, add)
                ran(k)
            }
            "add_timed_idea" -> {
                val b = v as? Block ?: return
                val id = b.string("idea") ?: return
                fx.addIdea(s.tag, id)
                val d = days(b)
                if (d > 0) cs(s).timedIdeas[id] = fx.today + d
                ran(k)
            }
            "add_tech_bonus" -> {
                val b = v as? Block ?: return
                val cats = b.strings("category")
                val techs = b.strings("technology")
                cs(s).techBonuses.add(TechBonus(b.double("bonus") ?: 0.0, b.int("uses") ?: 1, cats, techs, b.string("name")))
                fx.changed(); ran(k)
            }
            "set_technology" -> {
                val e = fx.host?.economy()?.eco(s.tag) ?: return
                val b = v as? Block ?: return
                for (t in b.keyed()) {
                    val id = t.key ?: continue
                    if (id == "popup" || id == "limit_to_equipment_type" || id == "limit_to_ignored") continue
                    if (data.techs.containsKey(id)) { if ((t.scalar?.asInt() ?: 1) > 0) e.researched.add(id) else e.researched.remove(id) }
                }
                fx.host?.economy()?.touch(); ran(k)
            }
            "add_equipment_to_stockpile" -> {
                val e = fx.host?.economy()?.eco(s.tag) ?: return
                val b = v as? Block ?: return
                val t = b.string("type") ?: return
                val amt = number(b.first("amount"), s) ?: return
                e.stock.merge(t, amt, Double::plus); fx.host?.economy()?.touch(); ran(k)
            }
            "add_building_construction" -> buildConstruction(v as? Block ?: return, s)
            "add_extra_state_shared_building_slots" -> {
                val st = s.state
                val c = number(v, s)?.toInt() ?: return
                if (st == null) { fx.noteUnsupported("$k (outside a state scope)"); return }
                fx.extraSlots.merge(st, c, Int::plus)
                fx.host?.economy()?.extraSlots?.merge(st, c, Int::plus)
                fx.changed(); ran(k)
            }
            "set_country_flag" -> {
                if (v is Block) { val f = v.string("flag") ?: return; fx.setFlag(s.tag, f, days(v)) } else (v as? Scalar)?.text?.let { fx.setFlag(s.tag, it) }
                ran(k)
            }
            "clr_country_flag" -> { (v as? Scalar)?.text?.let { fx.clearFlag(s.tag, it) }; ran(k) }
            "set_global_flag" -> {
                if (v is Block) { val f = v.string("flag") ?: return; fx.globalFlags.add(f); val d = days(v); if (d > 0) fx.globalFlagExpiry[f] = fx.today + d else fx.globalFlagExpiry.remove(f) }
                else (v as? Scalar)?.text?.let { fx.globalFlags.add(it); fx.globalFlagExpiry.remove(it) }
                fx.changed(); ran(k)
            }
            "clr_global_flag" -> { (v as? Scalar)?.text?.let { fx.globalFlags.remove(it); fx.globalFlagExpiry.remove(it) }; fx.changed(); ran(k) }
            "set_state_flag" -> {
                val st = s.state ?: return fx.noteUnsupported("$k (outside a state scope)")
                ((v as? Scalar)?.text ?: (v as? Block)?.string("flag"))?.let { fx.stateFlags.getOrPut(st) { LinkedHashSet() }.add(it) }
                fx.changed(); ran(k)
            }
            "clr_state_flag" -> { val st = s.state ?: return; (v as? Scalar)?.text?.let { fx.stateFlags[st]?.remove(it) }; fx.changed(); ran(k) }
            "country_event", "news_event" -> fireEvent(k, v, s)
            "declare_war_on" -> {
                val b = v as? Block ?: return
                val t = tagArg(b.first("target"), s) ?: return
                val ok = fx.host?.declareWar(s.tag, t) == true
                fx.warn("${s.tag} declares war on $t: " + if (ok) "war started" else "not possible")
                if (ok) { cs(s).wargoals.removeAll { it.target == t }; fx.changed() }
                ran(k)
            }
            "create_wargoal" -> {
                val b = v as? Block ?: return
                val t = tagArg(b.first("target"), s) ?: return
                // a target that is not a country tag (an unresolved `event_target:`) and a goal the country already holds are not recorded
                if (isTag(t) && cs(s).wargoals.none { it.target == t }) {
                    cs(s).wargoals.add(Wargoal(b.string("type") ?: "take_state", t)); fx.changed()
                    fx.warn("${s.tag} gets a war goal against $t (${b.string("type") ?: "take_state"})")
                }
                if (s.tag == fx.playerTag) fx.onNews?.invoke("War goal created against ${data.countryName(t)}")
                ran(k)
            }
            "annex_country" -> {
                val b = v as? Block
                val t = tagArg(v, s) ?: return
                val nStates = fx.host?.ownedStates(t)?.size ?: 0
                fx.host?.annex(t, s.tag, b?.bool("transfer_troops") ?: false)
                fx.tension.annexedStates(s.tag, nStates)
                fx.state(t).exists = false; fx.state(t).overlord = null
                fx.changed(); ran(k)
                fx.onActions.fire("on_annex", s.tag, t)
                if (s.tag == fx.playerTag || t == fx.playerTag) fx.onNews?.invoke("${data.countryName(s.tag)} annexed ${data.countryName(t)}")
            }
            "puppet" -> {
                val t = tagArg(v, s) ?: return
                fx.state(t).overlord = s.tag; fx.changed(); ran(k)
                fx.onActions.fire("on_puppet", t, s.tag)
                if (s.tag == fx.playerTag) fx.onNews?.invoke("${data.countryName(t)} is now your puppet")
            }
            "end_puppet" -> { (tagArg(v, s))?.let { fx.state(it).overlord = null } ?: run { cs(s).overlord = null }; fx.changed(); ran(k) }
            "transfer_state" -> {
                // `transfer_state = 784` in a country scope gives that state to the country; `TAG = { transfer_state = PREV }` with a state PREV gives that state to TAG;
                // `transfer_state = PREV` in a state scope gives this state to that country
                val text = (v as? Scalar)?.text
                val st = s.state
                val other = if (text != null && text.toDoubleOrNull() == null) fx.res.path(text, s) else null
                when {
                    other?.state != null -> { fx.transferState(other.state, s.tag); ran(k) }
                    st != null && text != null && text.toDoubleOrNull() == null -> tagArg(v, s)?.let { fx.transferState(st, it); ran(k) }
                    else -> { val id = number(v, s)?.toInt() ?: return; fx.transferState(id, s.tag); ran(k) }
                }
            }
            "complete_national_focus" -> { val id = (v as? Scalar)?.text ?: return; fx.completeFocus(s.tag, id); ran(k) }
            "add_dynamic_modifier" -> {
                val b = v as? Block ?: return
                val id = b.string("modifier") ?: return
                if (!data.dynamicModifiers.containsKey(id)) { fx.noteUnsupported("add_dynamic_modifier $id (unknown modifier)"); return }
                val d = b.int("days") ?: 0
                cs(s).dynMods[id] = if (d > 0) fx.today + d else Long.MAX_VALUE
                cs(s).modsDirty = true; fx.changed(); ran(k)
            }
            "remove_dynamic_modifier" -> {
                val id = (v as? Block)?.string("modifier") ?: return
                cs(s).dynMods.remove(id); cs(s).modsDirty = true; fx.changed(); ran(k)
            }
            "random_list" -> randomList(v as? Block ?: return, s)
            "state_event", "unit_leader_event", "operative_leader_event" -> {
                // the event goes to the owner of the state / character; ROOT inside the event is the state / character
                val me = s.ref()
                if ((k == "state_event" && me.kind != 'S') || (k != "state_event" && me.kind != 'H')) return
                val id: String; var delay = 0
                if (v is Block) { id = v.string("id") ?: return; delay = (v.double("days") ?: 0.0).toInt() + (if (v.has("random_days")) fx.rng.nextInt((v.int("random_days") ?: 1).coerceAtLeast(1)) else 0); if (delay == 0 && (v.has("hours") || v.has("random_hours"))) delay = 1 }
                else id = (v as? Scalar)?.text ?: return
                val targets = HashMap<String, Ref>(s.ctx.targets); targets["__root"] = me
                val from = s.prev ?: s.tag
                if (delay > 0) fx.scheduleEvent(id, s.tag, from, delay, false, targets) else fx.fireEvent(id, s.tag, from, targets)
                ran(k)
            }
            "create_faction", "create_faction_from_template" -> { fx.factions.create(s.tag, (v as? Scalar)?.text); fx.changed(); ran(k) }
            "add_to_faction" -> { tagArg(v, s)?.let { fx.factions.add(s.tag, it) }; fx.changed(); ran(k) }
            "remove_from_faction" -> { tagArg(v, s)?.let { fx.factions.remove(it) }; fx.changed(); ran(k) }
            "dismantle_faction" -> { fx.factions.dismantle(s.tag); fx.changed(); ran(k) }
            // only the subject relation is kept; the autonomy level itself is not simulated
            "set_autonomy" -> {
                val b = v as? Block ?: return
                val t = b.string("target") ?: return
                fx.state(t).overlord = if (b.string("autonomous_state") == "autonomy_free") null else s.tag
                fx.changed(); ran(k)
            }
            "add_popularity" -> {
                val b = v as? Block ?: return
                val ideo = b.string("ideology"); val pop = b.double("popularity")
                if (ideo != null && pop != null) fx.dip.addPopularity(s.tag, ideo, pop * 100.0)
                ran(k)
            }
            "set_popularities" -> {
                val b = v as? Block ?: return
                for (n in b.keyed()) n.scalar?.asDouble()?.let { fx.dip.setPopularity(s.tag, n.key!!, it) }
                ran(k)
            }
            "set_politics" -> {
                val b = v as? Block ?: return
                b.string("ruling_party")?.let { fx.dip.setRuling(s.tag, it) }
                ran(k)
            }
            "add_ai_strategy" -> {
                val b = v as? Block ?: return
                val t = b.string("type") ?: return
                fx.ai.addStrategy(s.tag, t, b.string("id"), b.double("value") ?: 0.0)
                ran(k)
            }
            "give_guarantee" -> { tagArg(v, s)?.let { fx.dip.grantGuarantee(s.tag, it) }; ran(k) }
            // world tension and opinions (see WorldTension, Opinions): the named threat is a source of the scope country
            "add_named_threat" -> {
                val b = v as? Block ?: return
                val t = b.double("threat") ?: return
                fx.tension.add(s.tag, b.string("name") ?: "threat", t); fx.changed(); ran(k)
            }
            "add_opinion_modifier", "reverse_add_opinion_modifier", "remove_opinion_modifier" -> {
                val b = v as? Block ?: return
                val t = tagArg(b.first("target"), s) ?: return
                val mod = b.string("modifier") ?: return
                val from = if (k == "reverse_add_opinion_modifier") t else s.tag
                val to = if (k == "reverse_add_opinion_modifier") s.tag else t
                if (k == "remove_opinion_modifier") fx.opinions.remove(from, to, mod)
                else {
                    val d = days(b)
                    fx.opinions.add(from, to, mod, days = if (d > 0) d else null)
                }
                fx.changed(); ran(k)
            }
            "set_truce" -> {
                val b = v as? Block ?: return
                val t = tagArg(b.first("target"), s) ?: return
                fx.dip.addTruce(s.tag, t, days(b).takeIf { it > 0 }); ran(k)
            }
            "diplomatic_relation" -> {
                val b = v as? Block ?: return
                val t = tagArg(b.first("country"), s) ?: return
                val on = b.bool("active") ?: true
                when (b.string("relation")) {
                    "non_aggression_pact" -> if (on) fx.dip.grantNap(s.tag, t) else fx.dip.cancelNap(s.tag, t)
                    "military_access" -> if (on) fx.dip.access.add(t to s.tag) else fx.dip.revokeAccess(t, s.tag)
                    "guarantee" -> if (on) fx.dip.grantGuarantee(s.tag, t) else fx.dip.guarantees.remove(s.tag to t)
                    else -> fx.noteIgnored("diplomatic_relation:" + b.string("relation"))
                }
                fx.changed(); ran(k)
            }
            "white_peace" -> { tagArg(v, s)?.let { fx.host?.whitePeace(s.tag, it) }; fx.changed(); ran(k) }
            in TOOLTIP_ONLY -> {}
            in IGNORED -> { fx.noteIgnored(k) }
            else -> {
                val body = data.scriptedEffects[k]
                if (body != null) { run(ScriptLib.expand(body, v), s); fx.executed++ } else fx.noteUnsupported(k)
            }
        }
    }

    /** `random_list`: each `weight = { effects }` entry; `modifier = { factor/add + triggers }` blocks inside an entry change its weight. */
    private fun randomList(b: Block, s: Scope) {
        val opts = b.entries.filter { it.key != null && it.value is Block && (it.key!!.toDoubleOrNull() != null || it.key!!.startsWith("var:")) }
        if (opts.isEmpty()) return
        val weights = opts.map { o ->
            var w = o.key!!.toDoubleOrNull() ?: fx.res.number(o.key!!, s) ?: 0.0
            for (m in (o.value as Block).blocks("modifier")) {
                val c = Block(m.entries.filter { it.key != "factor" && it.key != "add" && it.key != "tooltip" })
                if (cond.eval(c, s) != Tri.TRUE) continue
                m.double("factor")?.let { w *= it }
                m.double("add")?.let { w += it }
            }
            Math.max(0.0, w)
        }
        val total = weights.sum()
        if (total <= 0) return
        var r = fx.rng.nextDouble() * total
        for ((i, o) in opts.withIndex()) {
            r -= weights[i]
            if (r <= 0) { run(Block((o.value as Block).entries.filter { it.key != "modifier" }), s); fx.executed++; return }
        }
        run(Block((opts.last().value as Block).entries.filter { it.key != "modifier" }), s)
    }

    private fun fireEvent(k: String, v: Value, s: Scope) {
        val id: String; var delay = 0
        if (v is Block) {
            id = v.string("id") ?: return
            delay = (v.double("days") ?: 0.0).toInt() + (if (v.has("random_days")) fx.rng.nextInt((v.int("random_days") ?: 1).coerceAtLeast(1)) else 0)
            if (delay == 0 && (v.has("hours") || v.has("random_hours"))) delay = 1
        } else id = (v as? Scalar)?.text ?: return
        val from = s.prev ?: s.tag
        val targets = HashMap<String, Ref>(s.ctx.targets)
        if (delay > 0) fx.scheduleEvent(id, s.tag, from, delay, k == "news_event", targets) else fx.fireEvent(id, s.tag, from, targets)
        ran(k)
    }

    // ------------------------------------------------------------------ construction

    private fun buildConstruction(b: Block, s: Scope) {
        val sim = fx.host?.economy() ?: return
        val type = b.string("type") ?: return
        val level = b.int("level") ?: 1
        val instant = b.bool("instant_build") ?: false
        val provBlock = b.block("province")
        val provId = provBlock?.int("id") ?: (b.scalar("province")?.asInt())
        val state = if (provId != null && provBlock != null || provId != null) null else (b.int("state") ?: s.state)
        val target = if (provId != null) data.states.values.firstOrNull { provId in it.provinces }?.id else state
        if (target == null) { fx.noteUnsupported("add_building_construction (no state)"); return }
        val lv = provBlock?.int("level") ?: level
        val got = sim.addBuilding(s.tag, target, type, lv, instant, if (provId != null) provId else 0)
        fx.warn("${s.tag}: $type x$lv in state $target (${if (instant) "instant" else "queued"}): $got levels")
        fx.changed(); ran("add_building_construction")
    }

    // ------------------------------------------------------------------ scopes

    /** Handle keys that switch scope or loop. Returns true when [k] was one. */
    private fun scopeChange(k: String, v: Value, s: Scope): Boolean {
        val b = v as? Block ?: return false
        if (k == "THIS" || k == "this") { run(b, s); return true }
        val base = ScopeIter.baseOf(k)
        if (base != null && (k.startsWith("every_") || k.startsWith("random_")) && base in ScopeIter.bases) { scopeLoop(k, base, b, s); return true }
        if (!ScopeKeys.isEffectScope(k, data) && !fx.characters.has(k)) return false
        val sc = fx.res.path(k, s)
        if (sc != null) run(b, sc)
        // a scope that does not exist (an unset event target, a country that is gone) is skipped like on the PC
        return true
    }

    private val LOOP_SKIP = setOf("limit", "tooltip", "random_select_amount", "alternative_tooltip", "include_invisible")

    private fun scopeLoop(k: String, base: String, b: Block, s: Scope) {
        val cands = fx.iter.all(base, b, s) ?: run { fx.noteUnsupported(k); return }
        val limit = b.block("limit")
        val body = Block(b.entries.filter { it.key !in LOOP_SKIP })
        val ok = cands.filter { limit == null || cond.eval(limit, it) == Tri.TRUE }
        if (k.startsWith("every_")) {
            val pick = b.int("random_select_amount")
            val chosen = if (pick != null) ok.shuffled(fx.rng).take(pick) else ok
            for (sc in chosen) run(body, sc)
        } else if (ok.isNotEmpty()) run(body, ok[fx.rng.nextInt(ok.size)])
        fx.executed++
    }
}
