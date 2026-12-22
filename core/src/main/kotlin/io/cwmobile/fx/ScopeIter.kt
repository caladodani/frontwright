package io.cwmobile.fx

import io.cwmobile.script.Block

/**
 * The candidates of the scope loops `every_X`, `random_X`, `any_X` and `all_X` (X = `country`, `owned_state`, `army_leader`...), shared by the
 * effect and the trigger interpreter. [bases] lists the supported X.
 *
 * SIMPLIFICATIONS (not the PC rules): `allied_country` is the members of the same faction (puppet masters and subjects are not allies);
 * `neighbor_country` uses the land borders of the owned provinces; `neighbor_state` is the land neighbours of the state in scope; `occupied_country`
 * is not supported; `unit_leader` loops go over characters with a commander role (no unit assignment).
 */
class ScopeIter(private val fx: FxWorld) {
    companion object {
        val COUNTRY_BASES = setOf("country", "other_country", "possible_country", "enemy_country", "subject_country", "allied_country", "neighbor_country", "country_with_original_tag", "home_area_neighbor_country", "faction_member")
        val STATE_BASES = setOf("owned_state", "state", "controlled_state", "owned_controlled_state", "core_state", "neighbor_state", "occupied_state", "claimed_state")
        val CHAR_BASES = setOf("character", "army_leader", "navy_leader", "unit_leader", "operative", "scientist", "corps_commander", "field_marshal", "advisor")
        val bases: Set<String> = COUNTRY_BASES + STATE_BASES + CHAR_BASES

        /** `every_owned_state` -> `owned_state`; null when [k] is not a loop key. */
        fun baseOf(k: String): String? = when {
            k.startsWith("every_") -> k.substring(6)
            k.startsWith("random_") -> k.substring(7)
            k.startsWith("any_") -> k.substring(4)
            k.startsWith("all_") -> k.substring(4)
            else -> null
        }

        fun supported(k: String): Boolean = baseOf(k)?.let { it in bases } == true
    }

    private val data get() = fx.data

    /** Every scope of kind [base] seen from [s] (before `limit`); null when [base] is not supported. */
    fun all(base: String, b: Block?, s: Scope): List<Scope>? {
        val host = fx.host
        return when (base) {
            "country" -> host?.liveCountries()?.sorted()?.map { s.country(it) } ?: emptyList()
            "other_country" -> host?.liveCountries()?.filter { it != s.tag }?.sorted()?.map { s.country(it) } ?: emptyList()
            "possible_country" -> data.tags.keys.sorted().map { s.country(it) }
            "enemy_country" -> host?.enemies(s.tag)?.sorted()?.map { s.country(it) } ?: emptyList()
            "subject_country" -> fx.allStates().filter { it.overlord == s.tag }.map { it.tag }.sorted().map { s.country(it) }
            "allied_country", "faction_member" -> fx.factions.membersOf(s.tag).filter { it != s.tag }.map { s.country(it) }
            "neighbor_country", "home_area_neighbor_country" -> host?.neighbours(s.tag)?.sorted()?.map { s.country(it) } ?: emptyList()
            "country_with_original_tag" -> {
                val ot = b?.string("original_tag_to_check") ?: s.tag
                val live = host?.liveCountries() ?: emptySet()
                (live.filter { it == ot } + fx.dynamicTagsOf(ot).filter { it in live }).distinct().map { s.country(it) }
            }
            "owned_state" -> host?.ownedStates(s.tag)?.map { s.state(it, s.tag) } ?: emptyList()
            "state" -> data.states.keys.sorted().map { s.state(it, host?.stateOwner(it)) }
            "controlled_state" -> (host?.controlledStates(s.tag) ?: emptyList()).sorted().map { s.state(it, host?.stateOwner(it)) }
            "owned_controlled_state" -> host?.ownedStates(s.tag)?.filter { host.stateController(it) == s.tag }?.map { s.state(it, s.tag) } ?: emptyList()
            "core_state" -> fx.territory.coreStates(s.tag).sorted().map { s.state(it, host?.stateOwner(it)) }
            "claimed_state" -> fx.territory.claimedStates(s.tag).sorted().map { s.state(it, host?.stateOwner(it)) }
            "neighbor_state" -> { val st = s.state ?: return emptyList(); host?.stateNeighbours(st)?.map { s.state(it, host.stateOwner(it)) } ?: emptyList() }
            "occupied_state" -> (host?.ownedStates(s.tag) ?: emptyList()).filter { host?.stateController(it) != s.tag }.sorted().map { s.state(it, s.tag) }
            "character" -> fx.characters.of(s.tag).map { s.character(it.id, s.tag) }
            "army_leader" -> chars(s) { fx.characters.isRole(it, "army_leader") }
            "corps_commander" -> chars(s) { fx.characters.hasRole(it, "corps_commander") }
            "field_marshal" -> chars(s) { fx.characters.hasRole(it, "field_marshal") }
            "navy_leader" -> chars(s) { fx.characters.hasRole(it, "navy_leader") }
            "unit_leader" -> chars(s) { fx.characters.isRole(it, "unit_leader") }
            "operative" -> chars(s) { fx.characters.hasRole(it, "operative") }
            "scientist" -> chars(s) { fx.characters.hasRole(it, "scientist") }
            "advisor" -> chars(s) { fx.characters.hasRole(it, "advisor") }
            else -> null
        }
    }

    private fun chars(s: Scope, f: (String) -> Boolean): List<Scope> = fx.characters.of(s.tag).filter { f(it.id) }.map { s.character(it.id, s.tag) }
}
