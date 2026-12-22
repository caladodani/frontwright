package io.cwmobile.ai

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

class ProbeTest {
    /** [AiWorld] freezes the AI time budget clock; give it back so the other tests keep their time budgets. */
    @org.junit.jupiter.api.AfterEach fun unfreezeClock() { io.cwmobile.military.SimClock.frozen = false }

    @Test
    fun probe() {
        val days = System.getenv("CW_PROBE_DAYS")?.toIntOrNull() ?: 0
        assumeTrue(days > 0, "probe off")
        val t0 = System.nanoTime()
        val start = System.getenv("CW_PROBE_START")?.split('-')?.map { it.toInt() }
        val w = AiWorld.build(if (start != null) io.cwmobile.data.GameDate(start[0], start[1], start[2], 12) else io.cwmobile.data.GameDate.START_1936); assumeTrue(w != null); w!!
        System.getenv("CW_PROBE_GOAL")?.split(',')?.forEach { g -> val (a, b) = g.split(':'); w.fx.dip.grantGoal(a, b) }
        val verboseFrom = System.getenv("CW_PROBE_VERBOSE_FROM")?.let { java.time.LocalDate.parse(it) }
        System.getenv("CW_PROBE_GUAR")?.split(',')?.forEach { g -> val (a, b) = g.split(':'); w.fx.dip.grantGuarantee(a, b) }
        val track = (System.getenv("CW_PROBE_TRACK") ?: "").split(',').filter { it.isNotEmpty() }
        w.logAll = true
        val watch = (System.getenv("CW_PROBE_TAGS") ?: "GER,ITA,JAP,SOV,ENG,FRA,USA,POL,CZE").split(',')
        println("PROBE built in ${(System.nanoTime() - t0) / 1_000_000} ms, ${w.world.divisions.size} divisions")
        var lastWars = emptySet<String>()
        var logPos = 0
        var lastLive = w.fx.host!!.liveCountries()
        for (d in 0 until days) {
            w.step()
            while (logPos < w.log.size) {
                val l = w.log[logPos++]
                if (verboseFrom != null && !w.today.isBefore(verboseFrom) && (l.contains("ai plan") || l.contains("taken by") || l.contains("capitul") || l.contains("peace") || l.contains("armies:") || l.contains("war:") || l.contains("conference") || l.contains("Battle for"))) println("PROBE ${w.today} V $l")
                if (watch.any { l.startsWith("fx: $it completed focus") || (System.getenv("CW_PROBE_STARTS") != null && l.startsWith("fx: $it starts focus")) } || l.contains("declares war") || l.contains("war goal") || l.contains("ai dip: ") && (l.contains("faction") || l.contains("guarantee")) || l.contains("ai war:")) println("PROBE ${w.today} $l")
            }
            val cur = w.sim.wars.wars.map { "$it(+${it.attackers.size - 1}/${it.defenders.size - 1})" }.toSet()
            for (n in cur - lastWars) { println("PROBE ${w.today} new $n"); w.log.takeLast(6).forEach { println("PROBE    log: $it") } }
            for (n in lastWars - cur) println("PROBE ${w.today} ended $n")
            lastWars = cur
            val live = w.fx.host!!.liveCountries()
            for (g in lastLive - live) println("PROBE ${w.today} country gone: $g")
            lastLive = live
            if (track.isNotEmpty() && d % 10 == 9) println("PROBE ${w.today} track: " + track.joinToString { t -> "$t divs=${w.fx.host!!.divisionCount(t)} states=${w.fx.host!!.ownedStates(t).size} cap=${w.fx.host!!.capitulated(t)}" } + " battles=${w.sim.battles.size}")
            if (d % 180 == 179) { println("PROBE ${w.today} ${w.costReport()}"); println("PROBE   sections: ${w.sectionReport()}") }
        }
        println("PROBE factions: " + w.fx.factions.all().joinToString { "${it.name}:${it.leader}${it.members}" })
        println("PROBE ai timed events by id: " + w.fx.aiTimedEventCounts.entries.sortedByDescending { it.value }.take(25).joinToString { "${it.key}=${it.value}" })
        println("PROBE ai decisions: taken ${w.fx.aiDec.taken} missions ${w.fx.aiDec.missionsStarted} timeouts ${w.fx.aiDec.timeouts}; " + w.fx.aiDec.takenById.entries.sortedByDescending { it.value }.take(25).joinToString { "${it.key}=${it.value}" })
        println("PROBE unsupported triggers: " + w.fx.unsupportedTriggers.entries.sortedByDescending { it.value }.take(30).joinToString { "${it.key}=${it.value}" })
        println("PROBE unsupported effects: " + w.fx.unsupportedEffects.entries.sortedByDescending { it.value }.take(30).joinToString { "${it.key}=${it.value}" })
        println("PROBE done ${(System.nanoTime() - t0) / 1_000_000} ms; timed events for AI ${w.fx.aiTimedEvents}")
    }
}
