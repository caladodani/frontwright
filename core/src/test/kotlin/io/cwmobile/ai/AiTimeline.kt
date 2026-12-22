package io.cwmobile.ai

import java.time.LocalDate

/**
 * Watches an [AiWorld] day by day and records the first date of each historical milestone (the plausibility harness), the wars that started and
 * ended, the countries that disappeared, and a few summary counters used to flag absurd outcomes.
 */
class AiTimeline(private val w: AiWorld) {
    class Milestone(val key: String, val label: String, val historical: String, val earliest: LocalDate, val latest: LocalDate, val check: (AiWorld) -> Boolean)

    val dates = LinkedHashMap<String, LocalDate>()
    val lines = ArrayList<String>()
    val warsSeen = ArrayList<String>()
    private var knownWars = HashSet<Int>()
    private val warStart = HashMap<Int, LocalDate>()
    private var live = w.fx.host!!.liveCountries()
    /** Largest number of live countries that were at war on one day, and the day. */
    var peakAtWar = 0; var peakAtWarDay: LocalDate? = null
    val gone = LinkedHashMap<String, LocalDate>()

    private fun owns(tag: String, vararg states: Int) = states.any { w.fx.host!!.stateOwner(it) == tag }
    private fun war(a: String, b: String) = w.sim.wars.atWar(a, b)

    val milestones: List<Milestone> = listOf(
        Milestone("ethiopia", "Italy attacks Ethiopia (any war ITA v ETH)", "1935-10 (before the 1936 start; war ongoing)", LocalDate.of(1936, 1, 1), LocalDate.of(1937, 12, 31)) { war("ITA", "ETH") },
        Milestone("anschluss", "Austria joins Germany (GER owns Vienna, state 4)", "1938-03-12", LocalDate.of(1937, 1, 1), LocalDate.of(1939, 6, 1)) { owns("GER", 4) },
        Milestone("ger_aus", "Germany takes Austria: declares war on it (GER v AUS) or Austria joins its faction or its state (the PC Anschluss is peaceful)", "1938-03-12", LocalDate.of(1937, 1, 1), LocalDate.of(1939, 6, 1)) { war("GER", "AUS") || "AUS" in w.fx.factions.membersOf("GER") || owns("GER", 4) },
        Milestone("sudeten", "Germany holds the Sudetenland (state 69 or 972)", "1938-10-01", LocalDate.of(1938, 1, 1), LocalDate.of(1939, 12, 31)) { owns("GER", 69, 972) },
        Milestone("japan_china", "Japan at war with China (JAP v CHI)", "1937-07-07", LocalDate.of(1936, 6, 1), LocalDate.of(1939, 12, 31)) { war("JAP", "CHI") },
        Milestone("ger_pol", "Germany attacks Poland (GER v POL)", "1939-09-01", LocalDate.of(1939, 1, 1), LocalDate.of(1941, 6, 22)) { war("GER", "POL") },
        Milestone("allies_join", "Britain or France at war with Germany", "1939-09-03", LocalDate.of(1939, 1, 1), LocalDate.of(1941, 12, 31)) { war("GER", "ENG") || war("GER", "FRA") },
        Milestone("winter_war", "Soviet Union attacks Finland (SOV v FIN)", "1939-11-30", LocalDate.of(1939, 1, 1), LocalDate.of(1941, 12, 31)) { war("SOV", "FIN") },
        Milestone("france_war", "Germany at war with France", "1939-09-03 (declared by France), fall 1940-06", LocalDate.of(1939, 1, 1), LocalDate.of(1941, 12, 31)) { war("GER", "FRA") },
        Milestone("barbarossa", "Germany attacks the Soviet Union (GER v SOV)", "1941-06-22", LocalDate.of(1940, 1, 1), LocalDate.of(1942, 12, 31)) { war("GER", "SOV") },
        Milestone("usa_entry", "USA at war with Japan or Germany", "1941-12-07/11", LocalDate.of(1941, 1, 1), LocalDate.of(1942, 12, 31)) { war("USA", "JAP") || war("USA", "GER") },
    )

    private fun log(msg: String) { lines.add("${w.today} $msg") }

    /** Call once a day after [AiWorld.step]. */
    fun poll() {
        val today = w.today
        for (m in milestones) if (m.key !in dates && m.check(w)) { dates[m.key] = today; log("MILESTONE ${m.label}") }
        val sim = w.sim
        val cur = sim.wars.wars.map { it.id }.toHashSet()
        for (wr in sim.wars.wars) if (knownWars.add(wr.id)) { warStart[wr.id] = today; warsSeen.add("$today ${wr.attacker} v ${wr.defender}"); log("WAR starts: ${wr.attacker} (+${wr.attackers.size - 1}) v ${wr.defender} (+${wr.defenders.size - 1})") }
        for (id in knownWars.toList()) if (id !in cur) { log("WAR #$id ends (started ${warStart[id]})"); knownWars.remove(id) }
        val nowLive = w.fx.host!!.liveCountries()
        for (g in live - nowLive) { gone[g] = today; log("COUNTRY gone: $g") }
        live = nowLive
        if (today.dayOfMonth == 1 || today.dayOfMonth == 15) {
            val atWar = nowLive.count { sim.wars.isAtWar(it) }
            if (atWar > peakAtWar) { peakAtWar = atWar; peakAtWarDay = today }
        }
    }
}
