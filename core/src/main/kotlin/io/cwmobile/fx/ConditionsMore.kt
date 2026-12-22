package io.cwmobile.fx

import io.cwmobile.game.Tri
import io.cwmobile.script.Block
import io.cwmobile.script.Op
import io.cwmobile.script.Scalar

/**
 * The triggers added in the script coverage stage: variables and arrays, event targets, territory (cores, claims, state categories, regions,
 * continents, building levels), characters, game rules, opinions, civil wars, manpower and army size, command power and the small facts of
 * [CountryExtras]. They are registered into [Conditions.handlers].
 *
 * SIMPLIFICATIONS (not the PC rules): `is_major` is the list of non-minor countries of the start bookmark; `strength_ratio` is the ratio of the
 * division counts; `surrender_progress` is 0 (no surrender model) except for a capitulated country; `has_game_rule` uses the default option of
 * every rule; `is_assigned`, `has_navy_size` and similar military-ledger triggers are false/zero.
 */
class ConditionsMore(private val fx: FxWorld, private val c: Conditions) {
    private val data get() = fx.data
    private val res get() = fx.res
    private val ch get() = fx.characters

    private fun tri(b: Boolean) = if (b) Tri.TRUE else Tri.FALSE

    /** Compare a node's operator with a value read from the node (`> 5`, `= var`). */
    private fun numCmp(n: io.cwmobile.script.Node, actual: Double, s: Scope) = c.num(n, actual, s, false)

    private fun charId(s: Scope): String? = s.char

    private val continents: List<String> by lazy {
        try { data.root.parse("map/continent.txt").root.block("continents")?.items() ?: emptyList() } catch (_: Throwable) { emptyList() }
    }
    private val regionOfProvince: Map<Int, Int> by lazy { val m = HashMap<Int, Int>(); for (r in data.strategicRegions) for (p in r.provinces) m[p] = r.id; m }
    val rules: GameRules by lazy { GameRules(data.root) }

    private val majors: Set<String> by lazy {
        val bm = data.bookmarks.firstOrNull { it.isDefault } ?: data.bookmarks.firstOrNull()
        bm?.countries?.filter { !it.minor }?.map { it.tag }?.toSet() ?: setOf("GER", "SOV", "ENG", "FRA", "ITA", "JAP", "USA")
    }

    fun isMajor(tag: String) = tag in majors
    fun majorTags(): Set<String> = majors

    private val STATE_BUILDINGS: Set<String> by lazy { data.buildingDefs.buildings.keys }

    fun register() {
        // ---- variables, arrays, event targets
        c.reg("has_variable") { n, s -> val t = (n.value as? Scalar)?.text ?: (n.value as? Block)?.string("var"); if (t == null) Tri.UNKNOWN else tri(res.exists(t, s)) }
        c.reg("is_in_array") { n, s ->
            val b = n.value as? Block ?: return@reg Tri.UNKNOWN
            val (arr, valueV) = if (b.has("array")) b.string("array")!! to b.first("value")
            else b.entries.firstOrNull { it.key != null && it.key != "index" }?.let { it.key!! to it.value } ?: return@reg Tri.UNKNOWN
            val key = res.arrayKey(arr, s) ?: return@reg Tri.FALSE
            val a = res.array(key, s, false) ?: return@reg Tri.FALSE
            val text = (valueV as? Scalar)?.text ?: return@reg Tri.UNKNOWN
            val enc = res.encodeElement(text, s) ?: return@reg Tri.FALSE
            tri(enc in a || a.any { it.toDoubleOrNull() != null && enc.toDoubleOrNull() != null && Math.abs(it.toDouble() - enc.toDouble()) < 1e-9 })
        }
        c.reg("has_event_target") { n, s -> val t = (n.value as? Scalar)?.text ?: return@reg Tri.UNKNOWN; tri(fx.eventTarget(t, s) != null) }
        c.reg("has_global_event_target") { n, s -> val t = (n.value as? Scalar)?.text ?: return@reg Tri.UNKNOWN; tri(fx.script.globalTargets.containsKey(t)) }
        c.reg("exists") { n, s ->
            val t = (n.value as? Scalar)?.text ?: return@reg Tri.UNKNOWN
            if (t == "yes" || t == "no") return@reg Tri.UNKNOWN
            val tag = c.tagOf(n.value, s) ?: return@reg Tri.FALSE
            val live = fx.host?.liveCountries()
            tri(if (live != null) tag in live else fx.state(tag).exists)
        }
        c.reg("country_exists") { n, s -> c.entry(io.cwmobile.script.Node("exists", n.op, n.value, n.line), s) }

        // ---- flags with a value / date: `has_country_flag = { flag = x value > 2 days > 5 }`
        for (k in listOf("has_country_flag", "has_global_flag", "has_state_flag")) c.reg(k) { n, s ->
            val v = n.value
            val flag = (v as? Scalar)?.text ?: (v as? Block)?.string("flag") ?: return@reg Tri.UNKNOWN
            val exists = when (k) {
                "has_global_flag" -> flag in fx.globalFlags
                "has_state_flag" -> { val st = s.state ?: return@reg Tri.UNKNOWN; fx.stateFlags[st]?.contains(flag) == true }
                else -> fx.hasFlag(s.tag, flag)
            }
            if (!exists) return@reg Tri.FALSE
            val b = v as? Block ?: return@reg Tri.TRUE
            val key = when (k) { "has_global_flag" -> "G|$flag"; "has_state_flag" -> "S:${s.state}|$flag"; else -> "C:${s.tag}|$flag" }
            for (node in b.entries) {
                val kk = node.key ?: continue
                val ok = when (kk) {
                    "value" -> c.num(node, fx.script.flagVal[key] ?: 1.0, s, false) == Tri.TRUE
                    "days" -> c.num(node, (fx.today - (fx.script.flagDay[key] ?: fx.today)).toDouble(), s, false) == Tri.TRUE
                    "date" -> { val d = io.cwmobile.data.GameDate.parse((node.value as? Scalar)?.text); if (d == null) true else { val ld = java.time.LocalDate.of(d.year, d.month.coerceIn(1, 12), d.day.coerceIn(1, 28)); val set = java.time.LocalDate.ofEpochDay(fx.script.flagDay[key] ?: fx.today); c.cmp(node.op, set.toEpochDay().toDouble(), ld.toEpochDay().toDouble()) } }
                    else -> true
                }
                if (!ok) return@reg Tri.FALSE
            }
            Tri.TRUE
        }

        // ---- game rules and facts of the world
        c.reg("has_game_rule") { n, _ ->
            val b = n.value as? Block ?: return@reg Tri.UNKNOWN
            val rule = b.string("rule") ?: return@reg Tri.UNKNOWN
            val opt = b.string("option") ?: return@reg Tri.UNKNOWN
            val d = rules.optionOf(rule) ?: return@reg Tri.FALSE
            tri(d == opt)
        }
        c.reg("is_major") { n, s -> c.fact(isMajor(s.tag), n.value) }
        c.reg("has_war_with_major") { n, s -> c.fact(fx.host?.enemies(s.tag)?.any { isMajor(it) } == true, n.value) }
        c.reg("has_civil_war") { n, s -> c.fact(fx.civilWars.active(s.tag), n.value) }
        c.reg("is_government_in_exile") { n, s -> c.fact(false, n.value) }
        c.reg("has_subject") { n, s ->
            // `has_subject = yes` any subject; `has_subject = TAG` (or a scope such as ROOT) that country is a subject of this one (the decision DEN_demand_communist_ban relies on it)
            val txt = (n.value as? io.cwmobile.script.Scalar)?.text
            if (txt == null || (n.value as io.cwmobile.script.Scalar).asBool() != null) c.fact(fx.allStates().any { it.exists && it.overlord == s.tag }, n.value)
            else { val t = c.tagOf(n.value, s) ?: return@reg Tri.UNKNOWN; tri(fx.state(t).overlord == s.tag) }
        }
        c.reg("num_subjects") { n, s -> numCmp(n, fx.allStates().count { it.overlord == s.tag }.toDouble(), s) }
        c.reg("num_faction_members") { n, s -> numCmp(n, fx.factions.membersOf(s.tag).size.toDouble(), s) }
        c.reg("is_in_array_scope") { _, _ -> Tri.UNKNOWN }
        c.reg("has_offensive_war_with") { n, s -> val t = c.tagOf(n.value, s) ?: return@reg Tri.UNKNOWN; tri(fx.host?.atWarWith(s.tag, t) == true && fx.host?.isAggressor(s.tag) == true) }
        c.reg("has_defensive_war_with") { n, s -> val t = c.tagOf(n.value, s) ?: return@reg Tri.UNKNOWN; tri(fx.host?.atWarWith(s.tag, t) == true && fx.host?.isAggressor(t) == true) }
        c.reg("has_offensive_war", "has_defensive_war") { n, s ->
            val wars = fx.host?.atWar(s.tag) == true
            val agg = fx.host?.isAggressor(s.tag) == true
            c.fact(wars && (if (n.key == "has_offensive_war") agg else !agg), n.value)
        }
        c.reg("num_divisions") { n, s -> numCmp(n, (fx.host?.divisionCount(s.tag) ?: 0).toDouble(), s) }
        c.reg("has_army_size") { n, s -> val b = n.value as? Block ?: return@reg Tri.UNKNOWN; val sz = b.nodes("size").firstOrNull() ?: return@reg Tri.UNKNOWN; numCmp(sz, (fx.host?.divisionCount(s.tag) ?: 0).toDouble(), s) }
        c.reg("has_army_manpower") { n, s -> val b = n.value as? Block ?: return@reg Tri.UNKNOWN; val sz = b.nodes("size").firstOrNull() ?: return@reg Tri.UNKNOWN; numCmp(sz, (fx.host?.divisionCount(s.tag) ?: 0) * 10000.0, s) }
        c.reg("has_manpower") { n, s -> numCmp(n, fx.host?.economy()?.eco(s.tag)?.manpower ?: 0.0, s) }
        c.reg("command_power") { n, s -> numCmp(n, fx.extras.commandPower[s.tag] ?: 0.0, s) }
        c.reg("has_army_experience") { n, s -> numCmp(n, fx.host?.armyExperience(s.tag) ?: 0.0, s) }
        c.reg("has_navy_experience", "has_air_experience", "has_navy_size", "has_deployed_air_force_size", "naval_strength_comparison", "naval_strength_ratio", "has_fuel", "fuel_ratio", "stockpile_ratio",
            "has_army_ledger", "has_navy_ledger", "has_air_ledger", "ships_in_state_ports", "ships_in_area", "divisions_in_state", "army_manpower_in_state", "casualties_inflicted_by",
            "days_since_last_strategic_bombing", "fighting_army_strength_ratio", "ai_irrationality", "war_length_with") { _, _ -> Tri.FALSE }
        c.reg("strength_ratio") { n, s ->
            val b = n.value as? Block ?: return@reg Tri.UNKNOWN
            val other = c.tagOf(b.first("tag"), s) ?: return@reg Tri.UNKNOWN
            val mine = (fx.host?.divisionCount(s.tag) ?: 0).toDouble(); val theirs = (fx.host?.divisionCount(other) ?: 0).toDouble()
            val ratio = if (theirs <= 0.0) (if (mine > 0) 99.0 else 1.0) else mine / theirs
            val rn = b.nodes("ratio").firstOrNull() ?: return@reg Tri.UNKNOWN
            numCmp(rn, ratio, s)
        }
        c.reg("surrender_progress") { n, s -> numCmp(n, if (fx.host?.capitulated(s.tag) == true) 1.0 else 0.0, s) }
        c.reg("threat") { n, s -> numCmp(n, fx.tension.threatOf(s.tag) / 100.0, s) }
        c.reg("has_added_tension_amount") { n, s -> numCmp(n, fx.tension.threatOf(s.tag) / 100.0, s) }
        c.reg("has_opinion") { n, s ->
            val b = n.value as? Block ?: return@reg Tri.UNKNOWN
            val t = c.tagOf(b.first("target"), s) ?: return@reg Tri.UNKNOWN
            val vn = b.nodes("value").firstOrNull() ?: return@reg Tri.UNKNOWN
            numCmp(vn, fx.opinions.opinion(s.tag, t), s)
        }
        c.reg("has_opinion_modifier") { n, s ->
            val b = n.value as? Block ?: return@reg Tri.UNKNOWN
            val t = c.tagOf(b.first("target"), s) ?: return@reg Tri.UNKNOWN
            tri(fx.opinions.has(s.tag, t, b.string("modifier") ?: return@reg Tri.UNKNOWN))
        }
        c.reg("has_cosmetic_tag") { n, s -> val t = (n.value as? Scalar)?.text ?: return@reg Tri.UNKNOWN; tri(fx.extras.cosmeticTag[s.tag] == t) }
        c.reg("is_in_tech_sharing_group") { n, s -> val t = (n.value as? Scalar)?.text ?: return@reg Tri.UNKNOWN; tri(fx.extras.techGroups[s.tag]?.contains(t) == true) }
        c.reg("has_rule") { n, s -> val t = (n.value as? Scalar)?.text ?: return@reg Tri.UNKNOWN; tri(fx.extras.rules[s.tag]?.get(t) == true) }
        c.reg("has_focus_tree") { n, s -> val t = (n.value as? Scalar)?.text ?: return@reg Tri.UNKNOWN; tri(fx.data.focusTrees.forCountry(s.tag)?.id == t) }
        c.reg("focus_progress") { n, s ->
            val b = n.value as? Block ?: return@reg Tri.UNKNOWN
            val f = b.string("focus") ?: return@reg Tri.UNKNOWN
            val cur = if (s.tag == fx.playerTag) fx.currentFocusOfPlayer() else fx.state(s.tag).focus
            val prog = if (cur == f) fx.focusProgress(s.tag) else if (f in fx.state(s.tag).completed) 1.0 else 0.0
            val pn = b.nodes("progress").firstOrNull() ?: return@reg Tri.UNKNOWN
            numCmp(pn, prog, s)
        }
        c.reg("has_shine_effect_on_focus") { n, s -> val f = (n.value as? Scalar)?.text ?: return@reg Tri.UNKNOWN; tri(fx.extras.shine[s.tag]?.contains(f) == true) }
        c.reg("has_idea_with_trait") { n, s -> val t = (n.value as? Scalar)?.text ?: return@reg Tri.UNKNOWN; tri(fx.state(s.tag).ideas.any { id -> data.ideas[id]?.raw?.block("traits")?.items()?.contains(t) == true }) }
        c.reg("amount_taken_ideas") { n, s -> numCmp(n, fx.state(s.tag).ideas.size.toDouble(), s) }
        c.reg("amount_research_slots", "original_research_slots") { n, s -> numCmp(n, (fx.host?.economy()?.eco(s.tag)?.slots?.size ?: 0).toDouble(), s) }
        c.reg("is_researching_technology") { n, s -> val t = (n.value as? Scalar)?.text ?: return@reg Tri.UNKNOWN; tri(fx.host?.economy()?.eco(s.tag)?.slots?.any { it.tech == t } == true) }
        c.reg("num_of_civilian_factories_available_for_projects") { n, s -> numCmp(n, (fx.host?.economy()?.eco(s.tag)?.civFree ?: 0).toDouble(), s) }
        c.reg("num_of_controlled_factories") { n, s -> numCmp(n, ((fx.host?.economy()?.eco(s.tag)?.let { it.civ + it.mil }) ?: 0).toDouble(), s) }
        c.reg("ic_ratio") { _, _ -> Tri.FALSE }
        c.reg("is_special_project_completed", "is_special_project_being_researched", "has_done_agency_upgrade", "agency_upgrade_number", "has_intelligence_agency", "has_mio_trait",
            "is_embargoing", "has_attache_from", "is_border_conflict", "has_border_war_with", "has_border_war_between", "has_army_leader_with_trait") { _, _ -> Tri.FALSE }
        c.reg("has_doctrine") { n, s -> val t = (n.value as? Scalar)?.text ?: return@reg Tri.UNKNOWN; tri(fx.host?.hasDoctrine(s.tag, t) == true) }
        c.reg("has_equipment") { n, s ->
            val b = n.value as? Block ?: return@reg Tri.UNKNOWN
            val e = fx.host?.economy()?.eco(s.tag) ?: return@reg Tri.UNKNOWN
            val node = b.entries.firstOrNull { it.key != null && it.key != "limit" } ?: return@reg Tri.UNKNOWN
            // `has_equipment = { infantry_equipment > 100 }` counts the stockpile of the equipment (all variants of the archetype by prefix)
            val total = e.stock.entries.filter { it.key == node.key || it.key.startsWith(node.key + "_") }.sumOf { it.value }
            numCmp(node, total, s)
        }
        c.reg("has_resources_amount") { n, s ->
            val b = n.value as? Block ?: return@reg Tri.UNKNOWN
            val r = b.string("resource") ?: return@reg Tri.UNKNOWN
            val amt = b.nodes("amount").firstOrNull() ?: return@reg Tri.UNKNOWN
            val state = b.int("state")
            val have = if (state != null) data.states[state]?.resources?.get(r) ?: 0.0 else fx.host?.ownedStates(s.tag)?.sumOf { data.states[it]?.resources?.get(r) ?: 0.0 } ?: 0.0
            numCmp(amt, have, s)
        }
        c.reg("compare_autonomy_progress_ratio", "has_autonomy_state") { _, _ -> Tri.FALSE }
        c.reg("is_demilitarized_zone") { n, s -> c.fact(s.state?.let { it in fx.extras.demilitarized } == true, n.value) }
        c.reg("power_balance_value") { n, s ->
            val b = n.value as? Block ?: return@reg Tri.UNKNOWN
            val id = b.string("id") ?: return@reg Tri.UNKNOWN
            val vn = b.nodes("value").firstOrNull() ?: return@reg Tri.UNKNOWN
            numCmp(vn, fx.extras.balance[id] ?: 0.0, s)
        }
        c.reg("is_tutorial", "is_ironman") { n, _ -> c.fact(false, n.value) }
        c.reg("can_declare_war_on") { n, s -> val t = c.tagOf(n.value, s) ?: return@reg Tri.UNKNOWN; tri(t != s.tag && fx.host?.atWarWith(s.tag, t) != true && !fx.dip.hasTruce(s.tag, t)) }
        c.reg("has_template") { n, s -> val t = (n.value as? Scalar)?.text ?: return@reg Tri.UNKNOWN; tri(fx.host?.hasTemplate(s.tag, t) == true) }
        c.reg("has_legitimacy") { n, s -> numCmp(n, fx.extras.legitimacy[s.tag] ?: 0.0, s) }
        c.reg("political_power_growth", "political_power_daily") { n, s -> numCmp(n, fx.ppGain(s.tag), s) }
        c.reg("has_elections") { n, s -> c.fact(fx.dip.polity(s.tag)?.elections == true, n.value) }
        c.reg("difficulty") { n, s -> numCmp(n, 1.0, s) }
        c.reg("is_island_state") { n, s ->
            val st = s.state ?: return@reg Tri.UNKNOWN
            val host = fx.host ?: return@reg Tri.UNKNOWN
            c.fact(host.stateNeighbours(st).isEmpty(), n.value)
        }
        c.reg("num_researched_technologies") { n, s -> numCmp(n, (fx.host?.economy()?.eco(s.tag)?.researched?.size ?: 0).toDouble(), s) }
        c.reg("has_ideology_group") { n, s -> val g = (n.value as? Scalar)?.text ?: return@reg Tri.UNKNOWN; tri(fx.dip.ruling(s.tag)?.let { r -> ch.ideologyIds(g).contains(r) || r == g } == true) }
        c.reg("is_political_advisor") { n, s -> val id = charId(s) ?: return@reg Tri.FALSE; c.fact(ch.rolesOf(id).any { it.kind == "advisor" && it.slot == "political_advisor" }, n.value) }
        c.reg("is_embargoed_by", "compare_autonomy_state", "is_hosting_exile", "is_exiled_in", "is_leading_army", "has_annex_war_goal", "faction_influence_ratio", "alliance_strength_ratio",
            "is_power_balance_side_active", "power_balance_weekly_change", "is_power_balance_in_range", "has_power_balance", "faction_manifest_fulfillment", "division_has_majority_template", "division_has_battalion_in_template",
            "divisions_in_border_state", "has_allowed_idea_with_traits", "is_military_industrial_organization", "has_faction_template", "has_resources_rights", "has_border_war") { n, s -> if (n.value is Scalar && (n.value as Scalar).asBool() != null) c.fact(false, n.value) else Tri.FALSE }
        c.reg("has_resources_in_country") { n, s ->
            val b = n.value as? Block ?: return@reg Tri.UNKNOWN
            val r = b.string("resource") ?: return@reg Tri.UNKNOWN
            val amt = b.nodes("amount").firstOrNull() ?: return@reg Tri.UNKNOWN
            numCmp(amt, fx.host?.ownedStates(s.tag)?.sumOf { (data.states[it]?.resources?.get(r) ?: 0.0) + (fx.extras.stateResources[it]?.get(r) ?: 0.0) } ?: 0.0, s)
        }
        c.reg("has_resources_in_collection") { _, _ -> Tri.FALSE }
        c.reg("any_war_score", "all_claimant", "any_state_in", "any_country_division", "any_country_with_core", "any_state_of", "any_of", "any_other_country_with_original_tag_of") { _, _ -> Tri.FALSE }
        // arrays of scopes: any_of_scopes = { array = global.x <triggers> } (one scope per element)
        for (k in listOf("any_of_scopes", "all_of_scopes")) c.reg(k) { n, s ->
            val b = n.value as? Block ?: return@reg Tri.UNKNOWN
            val key = res.arrayKey(b.string("array") ?: return@reg Tri.UNKNOWN, s) ?: return@reg Tri.FALSE
            val arr = res.array(key, s, false)?.toList() ?: emptyList()
            val body = Block(b.entries.filter { it.key != "array" && it.key != "tooltip" && it.key != "value" && it.key != "index" })
            var unknown = false
            val all = k == "all_of_scopes"
            for (e in arr) {
                val sc = res.ref(Ref.decode(e), s) ?: continue
                when (c.eval(body, sc)) {
                    Tri.TRUE -> if (!all) return@reg Tri.TRUE
                    Tri.FALSE -> if (all) return@reg Tri.FALSE
                    else -> unknown = true
                }
            }
            if (unknown) Tri.UNKNOWN else tri(all)
        }
        c.reg("has_power_balance_modifier") { n, s ->
            val b = n.value as? Block ?: return@reg Tri.UNKNOWN
            tri(fx.extras.balanceModifiers[b.string("id")]?.contains(b.string("modifier")) == true)
        }
        c.reg("has_any_power_balance") { n, s -> c.fact(fx.extras.balance.isNotEmpty(), n.value) }

        // ---- ideology popularity as a trigger: `fascism > 0.3`

        // ---- states
        c.reg("is_claimed_by") { n, s -> val st = s.state ?: return@reg Tri.UNKNOWN; val t = c.tagOf(n.value, s) ?: return@reg Tri.UNKNOWN; tri(fx.territory.isClaimed(st, t)) }
        c.reg("is_core_of") { n, s -> val st = s.state ?: return@reg Tri.UNKNOWN; val t = c.tagOf(n.value, s) ?: return@reg Tri.UNKNOWN; tri(fx.territory.isCore(st, t)) }
        c.reg("is_owned_by") { n, s -> val st = s.state ?: return@reg Tri.UNKNOWN; val t = c.tagOf(n.value, s) ?: return@reg Tri.UNKNOWN; tri(fx.host?.stateOwner(st) == t) }
        c.reg("has_state_category", "is_state_category") { n, s -> val st = s.state ?: return@reg Tri.UNKNOWN; tri(fx.territory.categoryOf(st) == (n.value as? Scalar)?.text) }
        c.reg("is_capital") { n, s -> val st = s.state ?: return@reg Tri.UNKNOWN; c.fact(fx.capitalOf(fx.host?.stateOwner(st) ?: s.tag) == st, n.value) }
        c.reg("region") { n, s -> val st = s.state ?: return@reg Tri.UNKNOWN; val want = res.number(n.value, s)?.toInt() ?: return@reg Tri.UNKNOWN; tri(regionOf(st) == want) }
        c.reg("is_on_continent") { n, s ->
            val t = (n.value as? Scalar)?.text ?: return@reg Tri.UNKNOWN
            val st = s.state ?: fx.capitalOf(s.tag) ?: return@reg Tri.UNKNOWN
            tri(continentOf(st) == t)
        }
        c.reg("is_coastal") { n, s -> val st = s.state ?: return@reg Tri.UNKNOWN; c.fact(data.states[st]?.provinces?.any { data.provinces.getOrNull(it)?.coastal == true } == true, n.value) }
        c.reg("impassable") { n, s -> val st = s.state ?: return@reg Tri.UNKNOWN; c.fact(data.states[st]?.impassable == true, n.value) }
        c.reg("is_in_home_area") { n, s ->
            val st = s.state ?: return@reg Tri.UNKNOWN
            // the home area is approximated by the states the country cores or the connected owned land: here the cores of the owner
            c.fact(fx.host?.stateOwner(st)?.let { fx.territory.isCore(st, it) } == true, n.value)
        }
        c.reg("is_neighbor_of") { n, s ->
            val t = c.tagOf(n.value, s) ?: return@reg Tri.UNKNOWN
            if (s.state != null) { val o = fx.host?.stateOwner(s.state); return@reg tri(fx.host?.stateNeighbours(s.state)?.any { fx.host?.stateOwner(it) == t } == true && o != t) }
            tri(fx.host?.neighbours(s.tag)?.contains(t) == true)
        }
        c.reg("state_population") { n, s -> val st = s.state ?: return@reg Tri.UNKNOWN; numCmp(n, (data.states[st]?.manpower ?: 0).toDouble(), s) }
        c.reg("resistance", "compliance") { n, s ->
            val st = s.state ?: return@reg Tri.UNKNOWN
            numCmp(n, (if (n.key == "resistance") fx.territory.resistance[st] else fx.territory.compliance[st]) ?: 0.0, s)
        }
        c.reg("has_resistance") { n, s -> val st = s.state ?: return@reg Tri.UNKNOWN; c.fact((fx.territory.resistance[st] ?: 0.0) > 0.0, n.value) }
        c.reg("controls_province") { n, s ->
            val p = (n.value as? Scalar)?.asInt() ?: return@reg Tri.UNKNOWN
            val st = data.states.values.firstOrNull { p in it.provinces }?.id ?: return@reg Tri.FALSE
            tri(fx.host?.stateController(st) == s.tag)
        }
        c.reg("distance_to", "supply_node", "can_build_railway", "any_province_building_level", "can_construct_building", "is_in_array_state") { _, _ -> Tri.FALSE }
        c.reg("infrastructure") { n, s -> val st = s.state ?: return@reg Tri.UNKNOWN; val sim = fx.host?.economy() ?: return@reg Tri.UNKNOWN; numCmp(n, sim.level(st, "infrastructure").toDouble(), s) }

        // ---- characters
        c.reg("has_character") { n, s ->
            val id = (n.value as? Scalar)?.text ?: (n.value as? Block)?.string("character") ?: return@reg Tri.UNKNOWN
            tri(ch.hasCharacter(s.tag, id))
        }
        c.reg("has_country_leader") { n, s ->
            val v = n.value
            if (v is Scalar) return@reg tri(ch.leaderOf(s.tag)?.id == v.text)
            val b = v as? Block ?: return@reg Tri.UNKNOWN
            tri(ch.hasCountryLeader(s.tag, b.string("character") ?: b.string("id"), b.string("ideology"), b.bool("ruling_only") ?: false))
        }
        c.reg("has_country_leader_with_trait") { n, s -> val t = (n.value as? Scalar)?.text ?: return@reg Tri.UNKNOWN; tri(ch.leaderOf(s.tag)?.let { l -> ch.traitsOf(l.id).contains(t) } == true) }
        c.reg("has_country_leader_ideology") { n, s -> val t = (n.value as? Scalar)?.text ?: return@reg Tri.UNKNOWN; tri(ch.leaderOf(s.tag)?.let { l -> ch.leaderRole(l.id, s.tag)?.ideology == t } == true) }
        c.reg("has_trait") { n, s ->
            val id = charId(s) ?: return@reg Tri.FALSE
            val t = (n.value as? Scalar)?.text ?: (n.value as? Block)?.string("trait") ?: return@reg Tri.UNKNOWN
            tri(t in ch.traitsOf(id))
        }
        c.reg("has_character_flag") { n, s -> val id = charId(s) ?: return@reg Tri.FALSE; val f = (n.value as? Scalar)?.text ?: (n.value as? Block)?.string("flag") ?: return@reg Tri.UNKNOWN; tri(ch.hasFlag(id, f)) }
        c.reg("has_unit_leader_flag") { n, s -> val id = charId(s) ?: return@reg Tri.FALSE; val f = (n.value as? Scalar)?.text ?: return@reg Tri.UNKNOWN; tri(ch.hasFlag(id, "ul:$f")) }
        c.reg("is_character") { n, s -> val id = charId(s) ?: return@reg Tri.FALSE; tri(id == (n.value as? Scalar)?.text) }
        c.reg("is_country_leader") { n, s -> val id = charId(s) ?: return@reg Tri.FALSE; c.fact(ch.leaderOf(s.tag)?.id == id, n.value) }
        c.reg("is_field_marshal") { n, s -> val id = charId(s) ?: return@reg Tri.FALSE; c.fact(ch.hasRole(id, "field_marshal"), n.value) }
        c.reg("is_corps_commander") { n, s -> val id = charId(s) ?: return@reg Tri.FALSE; c.fact(ch.hasRole(id, "corps_commander"), n.value) }
        c.reg("is_navy_leader") { n, s -> val id = charId(s) ?: return@reg Tri.FALSE; c.fact(ch.hasRole(id, "navy_leader"), n.value) }
        c.reg("is_army_leader") { n, s -> val id = charId(s) ?: return@reg Tri.FALSE; c.fact(ch.isRole(id, "army_leader"), n.value) }
        c.reg("is_unit_leader") { n, s -> val id = charId(s) ?: return@reg Tri.FALSE; c.fact(ch.isRole(id, "unit_leader"), n.value) }
        c.reg("is_advisor") { n, s -> val id = charId(s) ?: return@reg Tri.FALSE; c.fact(ch.hasRole(id, "advisor"), n.value) }
        c.reg("is_operative") { n, s -> val id = charId(s) ?: return@reg Tri.FALSE; c.fact(ch.hasRole(id, "operative"), n.value) }
        c.reg("is_scientist") { n, s -> val id = charId(s) ?: return@reg Tri.FALSE; c.fact(ch.hasRole(id, "scientist"), n.value) }
        c.reg("is_assigned", "is_character_slot", "is_hired_as_advisor") { n, s -> c.fact(false, n.value) }
        c.reg("can_be_country_leader") { n, s -> val id = charId(s) ?: return@reg Tri.FALSE; c.fact(ch.rolesOf(id).any { it.kind == "country_leader" }, n.value) }
        c.reg("has_id") { n, s -> val id = charId(s) ?: return@reg Tri.FALSE; tri(ch.def(id)?.raw?.block("country_leader")?.string("id") == (n.value as? Scalar)?.text) }
        for (stat in listOf("skill", "attack_skill", "defense_skill", "planning_skill", "logistics_skill", "maneuvering_skill", "coordination_skill")) c.reg(stat) { n, s ->
            val id = charId(s) ?: return@reg Tri.FALSE
            numCmp(n, ch.statOf(id, stat), s)
        }
        c.reg("has_scientist_level") { _, _ -> Tri.FALSE }
        c.reg("is_in_array_char") { _, _ -> Tri.UNKNOWN }
        c.reg("is_unit_leader_flag") { _, _ -> Tri.FALSE }
        // the data writes a few trigger names with a capital letter; the PC game reads trigger names without case
        for ((bad, good) in listOf("has_Character" to "has_character", "has_War_with" to "has_war_with", "is_Subject" to "is_subject", "has_DLC" to "has_dlc"))
            c.reg(bad) { n, s -> c.entry(io.cwmobile.script.Node(good, n.op, n.value, n.line), s) }
        c.reg("owner_is") { _, _ -> Tri.UNKNOWN }
    }

    private val RESOURCES = setOf("oil", "steel", "aluminium", "tungsten", "chromium", "rubber")

    /**
     * Triggers named after data: an ideology (`fascism > 0.3`: its popularity), a building (`industrial_complex > 0`: the level in the state in scope,
     * or the sum over the country's states) or a resource (`steel > 10` in a state). Null when [n] is none of them.
     */
    fun dynamic(n: io.cwmobile.script.Node, s: Scope): Tri? {
        val k = n.key ?: return null
        if (n.value is Block) return null
        if (RESOURCES.contains(k)) { val st = s.state ?: return Tri.UNKNOWN; return numCmp(n, (data.states[st]?.resources?.get(k) ?: 0.0) + (fx.extras.stateResources[st]?.get(k) ?: 0.0), s) }
        if (data.ideologies.any { it.id == k }) { val pop = fx.dip.polity(s.tag)?.pops?.get(k) ?: 0.0; return numCmp(n, pop / 100.0, s) }
        if (STATE_BUILDINGS.contains(k)) {
            val sim = fx.host?.economy() ?: return Tri.UNKNOWN
            val st = s.state
            val lv = if (st != null) sim.level(st, k).toDouble() else (fx.host?.ownedStates(s.tag)?.sumOf { sim.level(it, k) } ?: 0).toDouble()
            return numCmp(n, lv, s)
        }
        return null
    }

    private fun regionOf(state: Int): Int? {
        val p = data.states[state]?.provinces?.firstOrNull() ?: return null
        return regionOfProvince[p]
    }

    private fun continentOf(state: Int): String? {
        val p = data.states[state]?.provinces?.firstOrNull { data.provinces.getOrNull(it)?.isLand == true } ?: return null
        val idx = data.provinces.getOrNull(p)?.continent ?: return null
        return continents.getOrNull(idx - 1)
    }
}
