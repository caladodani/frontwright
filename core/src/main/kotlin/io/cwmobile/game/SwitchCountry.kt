package io.cwmobile.game

/**
 * Continue the same world as another country (after the player's capitulation, or to try another country): the save of the running
 * world is re-labelled so that [newTag] is the human player. The script world, the economy, the war state and the units are all kept as
 * they are (every country has its own part of them); only the player-only fields (political power, completed focuses, focus in progress)
 * are taken from the new country's part of the script state. The previous player country is then run by the AI like any other.
 *
 * SIMPLIFIED: the message log, ledger history and war history stay those of the first country's game (they describe the world,
 * the ledger graphs restart because their numbers were the old country's).
 */
object SwitchCountry {
    /**
     * [livePp] is the political power the running world gives [newTag] right now: the script state only saves countries that changed in some other
     * way, so the pp an AI country has built up is not in the save (and would restart from its start value).
     */
    fun relabel(sv: SaveData, newTag: String, livePp: Double? = null): SaveData {
        val c = sv.fx?.countries?.firstOrNull { it.tag == newTag }
        val flow = sv.flow?.let { f -> io.cwmobile.flow.FlowSave(f.log, emptyList(), f.wars, false, false, false, false) }
        return sv.copy(
            tag = newTag,
            politicalPower = livePp ?: c?.pp ?: 0.0,
            completed = c?.completed ?: emptyList(),
            currentFocus = c?.focus,
            focusDays = c?.focusDays ?: 0,
            flow = flow,
            fx = sv.fx?.forNewPlayer(newTag),
        )
    }
}
