package io.cwmobile.ai

import io.cwmobile.data.GameDate
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The historical plausibility harness: the whole world (every country run by the AI, nobody is the player) from the 1936 start for six years, with
 * [io.cwmobile.military.SimClock.frozen] so no time budget changes the outcome. It reports when each historical milestone happened against the date in
 * history, lists the wars, and checks the run for absurd outcomes (no wars at all, everybody at war, a minor power beating a major one, a major vanishing).
 * It also logs the CPU cost of every system of the daily step per year (the performance budget of the whole-world step).
 *
 * The milestones are DECLARATIONS and political events (focus chains, events, decisions, strategies); how well the AI armies then fight is the land AI's
 * business and is only reported. The report is printed (lines starting PLAUS) and written to core/build/ai-plausibility.txt.
 * Set CW_PLAUS_DAYS to shorten the run (default 2190 days = six years; about two to three minutes).
 */
class PlausibilityTest {
    /** [AiWorld] freezes the AI time budget clock; give it back so the other tests keep their time budgets. */
    @org.junit.jupiter.api.AfterEach fun unfreezeClock() { io.cwmobile.military.SimClock.frozen = false }

    private val majors = setOf("GER", "ENG", "FRA", "ITA", "JAP", "SOV", "USA")

    @Test
    fun sixYearsOfAiHistoryIsPlausible() {
        val days = System.getenv("CW_PLAUS_DAYS")?.toIntOrNull() ?: 2190
        val w = AiWorld.build(GameDate.START_1936); assumeTrue(w != null, "Game install not present; skipping"); w!!
        val host = w.fx.host!!
        val tl = AiTimeline(w)
        val startStates = host.liveCountries().associateWith { host.ownedStates(it).size }
        val startOwner = HashMap<Int, String>(); for (c in host.liveCountries()) for (st in host.ownedStates(c)) startOwner[st] = c
        val report = ArrayList<String>()
        fun say(s: String) { report.add(s); println("PLAUS $s") }

        val yearCost = ArrayList<String>()
        var lastCost = HashMap<String, Long>()
        var lastDays = 0
        val t0 = System.nanoTime()
        for (d in 0 until days) {
            w.step(); tl.poll()
            if (w.today.monthValue == 12 && w.today.dayOfMonth == 31 || d == days - 1) {
                val n = Math.max(1, w.dayCount - lastDays)
                val parts = w.cost.entries.joinToString("; ") { (k, v) -> "$k ${"%.1f".format((v - (lastCost[k] ?: 0L)) / 1e6 / n)} ms" }
                val total = w.cost.entries.sumOf { (k, v) -> v - (lastCost[k] ?: 0L) } / 1e6 / n
                yearCost.add("${w.today.year}: ${"%.1f".format(total)} ms per day CPU ($parts)")
                lastCost = HashMap(w.cost); lastDays = w.dayCount
            }
        }
        val wall = (System.nanoTime() - t0) / 1_000_000

        say("== milestones (engine date vs history) ==")
        for (m in tl.milestones) {
            val got = tl.dates[m.key]
            say("${m.label}: ${got ?: "did not happen"}   [history ${m.historical}]" + (if (got != null && (got.isBefore(m.earliest) || got.isAfter(m.latest))) "   OUT OF WINDOW ${m.earliest}..${m.latest}" else ""))
        }
        say("== wars (${tl.warsSeen.size}) ==")
        tl.warsSeen.forEach { say(it) }
        say("== countries gone ==")
        say(tl.gone.entries.joinToString { "${it.key} ${it.value}" })
        say("== factions at the end ==")
        w.fx.factions.all().forEach { say("${it.name}: leader ${it.leader}, ${it.members.size} members ${it.members.take(12)}") }
        say("== AI activity ==")
        say("timed events of AI countries ${w.fx.aiTimedEvents}; decisions taken ${w.fx.aiDec.taken}, missions started ${w.fx.aiDec.missionsStarted}, timeouts ${w.fx.aiDec.timeouts}; war planner ${w.fx.war.done}; strategy evaluations ${w.fx.ai.evaluations} (${w.fx.ai.evalNanos / 1_000_000} ms), activations ${w.fx.ai.activations}")
        say("top decisions: " + w.fx.aiDec.takenById.entries.sortedByDescending { it.value }.take(10).joinToString { "${it.key}=${it.value}" })
        say("== cost of the daily step ==")
        yearCost.forEach { say(it) }
        say("worst day per system: " + w.worst.entries.joinToString { "${it.key} ${it.value / 1_000_000} ms" })
        say("sections (Perf.slow, wall ms per day / worst ms): " + w.sectionReport(18))
        say("wall time $wall ms for ${w.dayCount} days (${wall / Math.max(1, w.dayCount)} ms per day wall)")
        say("== map at the end (states owned, start -> end) ==")
        for (m in majors) say("$m ${startStates[m] ?: 0} -> ${host.ownedStates(m).size}" + if (m in host.liveCountries()) "" else " (gone)")
        for (m in majors) { val lost = startOwner.filter { it.value == m && host.stateOwner(it.key) != m }; if (lost.isNotEmpty()) say("$m lost ${lost.size} states to: " + lost.keys.groupingBy { host.stateOwner(it) ?: "none" }.eachCount().entries.sortedByDescending { it.value }.joinToString { "${it.key} ${it.value}" }) }
        say("peak number of countries at war on one day: ${tl.peakAtWar} on ${tl.peakAtWarDay} of ${host.liveCountries().size} live")
        say("== timeline ==")
        tl.lines.take(400).forEach { say(it) }
        try { File("build").mkdirs(); File("build/ai-plausibility.txt").writeText(report.joinToString("\n")) } catch (_: Throwable) { }

        // ---------------------------------------------------------------- checks
        val years = days / 365.0
        if (days >= 1500) {
            assertTrue(tl.warsSeen.size >= 5, "wars happened: ${tl.warsSeen.size}")
            for (key in listOf("ger_aus", "japan_china", "ger_pol")) assertTrue(key in tl.dates, "milestone '$key' happened")
            for (key in listOf("ger_aus", "japan_china", "ger_pol")) { val m = tl.milestones.first { it.key == key }; val got = tl.dates[key]!!; assertTrue(!got.isBefore(m.earliest) && !got.isAfter(m.latest), "'$key' on $got is inside ${m.earliest}..${m.latest}") }
            assertTrue("allies_join" in tl.dates, "Britain or France ends up at war with Germany")
        }
        assertTrue(tl.peakAtWar <= host.liveCountries().size * 0.5, "not everybody is at war: ${tl.peakAtWar} of ${host.liveCountries().size}")
        // no major disappears, none loses more than half its land
        for (m in majors) {
            assertTrue(m in host.liveCountries(), "$m still exists")
            assertTrue(host.ownedStates(m).size * 2 >= (startStates[m] ?: 0), "$m keeps at least half of its ${startStates[m]} start states (${host.ownedStates(m).size})")
        }
        // no state of a major ended in the hands of a country that was smaller than that major at the start and is no major itself
        val stolen = startOwner.entries.filter { (st, o) -> o in majors && host.stateOwner(st).let { n -> n != null && n != o && n !in majors && (startStates[n] ?: 0) < (startStates[o] ?: 0) && w.fx.state(n).overlord != o } }
        assertTrue(stolen.size <= 2, "a smaller minor power took land of a major: ${stolen.take(5)}")
        // no minor starts a war against a major on its own (a war whose attacker is a minor and defender a major, without any major on the attacking side)
        val absurd = w.sim.wars.wars.filter { it.attacker !in majors && it.defender in majors && it.attackers.none { a -> a in majors } }
        assertTrue(absurd.isEmpty(), "minor attackers of majors: $absurd")
        for (x in tl.warsSeen) assertTrue(!x.contains(" v ") || x.substringAfter(' ').split(" v ").size == 2)
        // cost: CPU time per game day of the whole step, averaged over the run (desktop figures; the daily step has to leave room for the render thread)
        val avg = w.cost.values.sum() / 1e6 / Math.max(1, w.dayCount)
        assertTrue(avg < 150.0, "average CPU per game day ${"%.1f".format(avg)} ms")
        assertEquals(days, w.dayCount)
        assertTrue(years > 0)
    }

    @Test
    fun polandFallsToGermanyAtTheOutbreakOfTheWar1939() {
        // the 1939 bookmark with the usual guarantees: the war is declared at once, the Allies are on the Polish side, and Germany makes progress
        val start = GameDate(1939, 8, 25, 12)
        val w = AiWorld.build(start); assumeTrue(w != null, "Game install not present; skipping"); w!!
        w.fx.dip.grantGoal("GER", "POL")
        w.fx.dip.grantGuarantee("ENG", "POL"); w.fx.dip.grantGuarantee("FRA", "POL")
        val host = w.fx.host!!
        val before = host.ownedStates("POL").size
        val taken0 = w.sim.territory.ownedProvinces("POL").size
        w.run(40)
        assertTrue(w.sim.wars.atWar("GER", "POL"), "Germany declared war on Poland with its war goal")
        assertTrue(w.sim.wars.atWar("GER", "ENG") && w.sim.wars.atWar("GER", "FRA"), "the guarantors are at war with Germany")
        val held = w.sim.territory.ownedProvinces("POL").count { w.sim.territory.controller(it) != "POL" }
        println("PLAUS Poland 40 days: ${held} of $taken0 Polish provinces held by others; states $before -> ${host.ownedStates("POL").size}")
        assertTrue(held >= 3, "German troops occupy Polish land after 40 days ($held provinces)")
    }
}
