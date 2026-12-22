package io.cwmobile.ai

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

class ScanTest {
    /** [AiWorld] freezes the AI time budget clock; give it back so the other tests keep their time budgets. */
    @org.junit.jupiter.api.AfterEach fun unfreezeClock() { io.cwmobile.military.SimClock.frozen = false }

    @Test
    fun scan() {
        assumeTrue(System.getenv("CW_SCAN") != null, "scan off")
        val w = AiWorld.build(); assumeTrue(w != null); w!!
        val fx = w.fx
        val live = fx.host!!.liveCountries().sorted()
        val t0 = System.nanoTime()
        for (t in live) fx.ai.evaluate(t)
        for (t in live) fx.ai.evaluate(t)
        fx.ai.profile = HashMap()
        val t1 = System.nanoTime()
        for (t in live) fx.ai.evaluate(t)
        println("SCAN second round ${(System.nanoTime() - t1) / 1_000_000} ms; top: " + fx.ai.profile!!.entries.sortedByDescending { it.value }.take(25).joinToString { "${it.key}=${it.value / 1_000_000}" })
        println("SCAN evaluated ${live.size} countries in ${(System.nanoTime() - t0) / 1_000_000} ms; data: ${fx.ai.data.strategies.size} strategies, ${fx.ai.data.plans.size} plans")
        for (t in listOf("GER", "ITA", "JAP", "SOV", "ENG", "FRA", "USA", "POL", "CHI", "CZE", "SPR", "FIN")) {
            println("SCAN $t plan=${fx.ai.plan[t]} active=${fx.ai.active[t]?.size} : ${fx.ai.active[t]?.take(40)}")
        }
        for (pl in fx.ai.data.plans.filter { it.allowed != null && io.cwmobile.data.Triggers.tagMatch(it.allowed, "ITA") == true }) {
            val sc = io.cwmobile.fx.Scope("ITA")
            println("SCAN ITAplan w=${fx.ai.weightOf(pl.weight, "ITA")} ${pl.name} allowed=${fx.conditions.eval(pl.allowed, sc)} enable=${fx.conditions.eval(pl.enable, sc)} abort=${fx.conditions.eval(pl.abort, sc)}")
        }
        for (t in listOf("ENG", "GER", "FRA", "ITA", "JAP", "SOV")) {
            val layout = fx.layoutFor(t) ?: continue
            val plan = fx.ai.planOf(t)
            val avail = layout.nodes.filter { fx.focusStatus(t, layout, it, fx.state(t).completed, null) == io.cwmobile.game.FocusStatus.AVAILABLE }
            println("SCAN $t avail focuses: " + avail.joinToString { "${it.id}[w=${"%.1f".format(fx.aiWeight(it.focus, t))},i=${plan?.focusIndex?.get(it.id)}]" })
            val first = plan?.focuses?.take(6) ?: emptyList()
            for (f in first) { val n = layout.get(f); println("SCAN   $t plan focus $f: node=${n != null} status=${n?.let { fx.focusStatus(t, layout, it, fx.state(t).completed, null) }} availableTrig=${n?.let { fx.focusAvailable(t, it.focus) }}") }
        }
        println("SCAN unsupported triggers: " + fx.unsupportedTriggers.entries.sortedByDescending { it.value }.joinToString { "${it.key}=${it.value}" })
        println("SCAN plans enabled: " + live.count { fx.ai.plan[it] != null } + " countries")
    }
}
