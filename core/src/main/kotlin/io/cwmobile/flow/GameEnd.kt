package io.cwmobile.flow

import io.cwmobile.data.DataRoot
import java.time.LocalDate

/** How the game can end for the player. */
enum class Outcome(val title: String) {
    NONE(""),
    /** The player's country capitulated and no peace conference is left that could give it back its land. */
    CAPITULATED("Your country has capitulated"),
    /** The player's country owns no land any more. */
    ANNEXED("Your country has been annexed"),
    /** The end date of the game (`NGame.END_DATE`) came. */
    END_DATE("The game has reached its end date"),
    /** Every other independent country is in the player's faction, a subject of it or has capitulated. */
    WORLD_CONQUEST("World conquest"),
}

/** What the end rules read, filled by the game screen from the simulation (and directly by the tests). */
class EndFacts(
    val date: LocalDate,
    val endDate: LocalDate?,
    val playerCapitulated: Boolean,
    val playerOwnedProvinces: Int,
    /** A peace conference with the player as the loser is open (it may still give the land back). */
    val conferenceOpen: Boolean,
    /** Other countries that still own land and have not capitulated. */
    val independentOthers: Int,
    /** Those among them that are in the player's faction, are subjects of the player's side or of the player. */
    val friendlyOthers: Int,
    /** The game is at least this old in days (a world conquest cannot be won on the first day of a tiny world). */
    val daysPlayed: Long,
)

/**
 * Game-end rules.
 *  - The end date is the game's own `NGame.END_DATE` define (1949.1.1.1 in the shipped files); the player is told and can keep playing
 *    (the PC ends the game there; letting it run on is an engine choice, see the README).
 *  - Capitulation: SIMPLIFIED: the PC lets a capitulated player go on as a government in a puppet state or in exile; this engine shows a defeat
 *    screen once the peace conference is over and the country is still capitulated, and offers to continue as another country.
 *  - World conquest: SIMPLIFIED, the PC has no in-game victory screen for it (it is an achievement): every other country that still owns land
 *    is a friend (faction, subject) of the player.
 */
object GameEndRules {
    /** `NGame.END_DATE` as a date; null when the define is missing or malformed. */
    fun endDate(root: DataRoot): LocalDate? {
        val re = Regex("""^\s*END_DATE\s*=\s*"(\d+)\.(\d+)\.(\d+)(?:\.\d+)?"\s*,""")
        try {
            for (f in root.listFiles("common/defines", "lua")) {
                var inGame = false
                for (line in f.readLines()) {
                    if (Regex("""^\s*NGame\s*=\s*\{""").containsMatchIn(line)) inGame = true
                    else if (inGame && Regex("""^\}""").containsMatchIn(line)) inGame = false
                    if (!inGame) continue
                    re.find(line)?.let { m -> return LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt().coerceIn(1, 12), m.groupValues[3].toInt().coerceIn(1, 28)) }
                }
            }
        } catch (_: Throwable) { }
        return null
    }

    /** The outcome to show now (NONE when the game goes on), by priority: annexed, capitulated, world conquest, end date. Each is reported once ([st] remembers). */
    fun check(f: EndFacts, st: EndState): Outcome {
        if (f.playerOwnedProvinces == 0 && !f.conferenceOpen && f.daysPlayed > 0 && !st.defeatShown) return Outcome.ANNEXED
        if (f.playerCapitulated && !f.conferenceOpen && !st.defeatShown && !st.defeatContinued) return Outcome.CAPITULATED
        if (!st.conquestShown && f.daysPlayed >= MIN_CONQUEST_DAYS && !f.playerCapitulated && (f.independentOthers == 0 || (f.friendlyOthers > 0 && f.friendlyOthers == f.independentOthers))) return Outcome.WORLD_CONQUEST
        if (!st.victoryShown && f.endDate != null && !f.date.isBefore(f.endDate) && !f.playerCapitulated) return Outcome.END_DATE
        return Outcome.NONE
    }

    /** Mark [o] as shown. */
    fun markShown(o: Outcome, st: EndState) {
        when (o) {
            Outcome.CAPITULATED, Outcome.ANNEXED -> st.defeatShown = true
            Outcome.END_DATE -> st.victoryShown = true
            Outcome.WORLD_CONQUEST -> st.conquestShown = true
            Outcome.NONE -> {}
        }
    }

    /** ENGINE value: no world conquest in the first month of a game. */
    const val MIN_CONQUEST_DAYS = 30L

    /**
     * Countries the player can go on with after a defeat: they still own land and have not capitulated. The player's faction mates and
     * subjects of the lost country come first, then by [CountryRow.industry] (largest first), then by tag.
     */
    fun successors(rows: Collection<CountryRow>, capitulated: Set<String>, lost: String, friends: Set<String>): List<CountryRow> =
        rows.filter { it.tag != lost && it.states > 0 && it.tag !in capitulated }
            .sortedWith(compareByDescending<CountryRow> { it.tag in friends }.thenByDescending { it.industry }.thenBy { it.tag })
}
