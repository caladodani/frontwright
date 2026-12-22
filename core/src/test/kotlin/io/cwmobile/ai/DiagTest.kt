package io.cwmobile.ai

import io.cwmobile.game.FocusStatus
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/** Dumps why plan focuses are not taken at a date (CW_DIAG_DAYS, CW_DIAG_TAGS). */
class DiagTest {
    /** [AiWorld] freezes the AI time budget clock; give it back so the other tests keep their time budgets. */
    @org.junit.jupiter.api.AfterEach fun unfreezeClock() { io.cwmobile.military.SimClock.frozen = false }

    @Test
    fun diag() {
        val days = System.getenv("CW_DIAG_DAYS")?.toIntOrNull() ?: 0
        assumeTrue(days > 0, "diag off")
        val w = AiWorld.build(); assumeTrue(w != null); w!!
        w.run(days)
        val fx = w.fx
        println("DIAG date ${w.today}")
        for (t in (System.getenv("CW_DIAG_TAGS") ?: "GER").split(',')) {
            val layout = fx.layoutFor(t) ?: continue
            val plan = fx.ai.planOf(t)
            val cs = fx.state(t)
            println("DIAG $t plan=${plan?.name} current=${cs.focus} completed=${cs.completed.size} factories=${fx.host!!.economy()?.eco(t)?.let { "${it.civ}/${it.mil}" }} divs=${fx.host!!.divisionCount(t)}")
            for (f in plan?.focuses ?: emptyList()) {
                val n = layout.get(f) ?: continue
                val st = layout.status(n.focus, cs.completed, null)
                if (st == FocusStatus.COMPLETED) continue
                println("DIAG   $f status=$st fx=${fx.focusStatus(t, layout, n, cs.completed, null)} avail=${fx.focusAvailable(t, n.focus)} w=${"%.1f".format(fx.aiWeight(n.focus, t))}" + (if (st == FocusStatus.LOCKED) " prereq=${n.focus.prerequisites}" else ""))
            }
        }
        System.getenv("CW_DIAG_FOCUS")?.let { fid ->
            val t = (System.getenv("CW_DIAG_TAGS") ?: "GER").split(',')[0]
            val n = fx.layoutFor(t)?.get(fid)
            println("DIAG focus $fid: status=${n?.let { fx.focusStatus(t, fx.layoutFor(t)!!, it, fx.state(t).completed, null) }} availTrig=${n?.let { fx.focusAvailable(t, it.focus) }} prereq=${n?.focus?.prerequisites} weight=${n?.let { fx.aiWeight(it.focus, t) }} raw=${n?.focus?.raw?.block("ai_will_do")?.entries?.joinToString { "${it.key}=${it.value}" }} date=${fx.date}")
        }
        val h = fx.host!!
        println("DIAG GER neighbours ${h.neighbours("GER")} manpower ${h.armyManpower("GER")} divs ${h.divisionCount("GER")} enemies ${h.enemies("GER")} POL states ${h.ownedStates("POL").size} live POL ${"POL" in h.liveCountries()}")
        val gd = fx.host!!.let { _ -> w.world.divisionsOf("GER") }
        println("DIAG GER divisions avg strength ${"%.2f".format(gd.map { it.strength }.average())} avg template manpower ${"%.0f".format(gd.map { w.world.statsOf(it.template).manpower.toDouble() }.average())} templates ${gd.groupingBy { it.template.name }.eachCount()}")
        println("DIAG unsupported triggers: " + fx.unsupportedTriggers.entries.sortedByDescending { it.value }.take(40).joinToString { "${it.key}=${it.value}" })
        println("DIAG unsupported effects: " + fx.unsupportedEffects.entries.sortedByDescending { it.value }.take(40).joinToString { "${it.key}=${it.value}" })
    }
}

class OobDiagTest {
    @Test
    fun oob() {
        assumeTrue(System.getenv("CW_OOB") != null, "off")
        val w = AiWorld.build(); assumeTrue(w != null); w!!
        val by = w.world.divisions.filter { !it.removed }.groupingBy { it.owner }.eachCount().entries.sortedByDescending { it.value }
        println("OOB " + by.joinToString { "${it.key}=${it.value}" })
        println("OOB POL templates: " + (w.world.oob("POL")?.templates?.map { it.name }))
    }
}
