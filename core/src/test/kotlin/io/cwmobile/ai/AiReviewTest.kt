package io.cwmobile.ai

import io.cwmobile.data.GameDate
import io.cwmobile.game.SaveData
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Review tests of the AI strategy layer: a save in the middle of a 1939 run, and a run that must not log failures of the AI parts. */
class AiReviewTest {
    @org.junit.jupiter.api.AfterEach fun unfreezeClock() { io.cwmobile.military.SimClock.frozen = false }

    @Test
    fun aSaveInTheMiddleOf1939KeepsTheAiStateAndTheRunGoesOn() {
        val w = AiWorld.build(GameDate(1939, 8, 1, 12), withNavy = false); assumeTrue(w != null, "Game install not present; skipping"); w!!
        w.logAll = true
        w.run(40)
        val fx = w.fx
        val before = fx.ai.active.filterValues { it.isNotEmpty() }.mapValues { it.value.toList() }
        val plans = HashMap(fx.ai.plan)
        val dec = fx.aiDec.active.mapValues { it.value.toMap() }.filterValues { it.isNotEmpty() }
        val once = HashSet(fx.aiDec.once)
        val s = SaveData("GER", null, 1939, 9, 10, 0.0, emptyList(), null, 0, 3, fx = fx.toSave())
        val back = SaveData.fromJson(s.toJson())!!
        fx.restore(back.fx)
        assertEquals(before, fx.ai.active.filterValues { it.isNotEmpty() }.mapValues { it.value.toList() })
        assertEquals(plans, fx.ai.plan)
        assertEquals(dec, fx.aiDec.active.mapValues { it.value.toMap() }.filterValues { it.isNotEmpty() })
        assertEquals(once, fx.aiDec.once)
        w.log.clear()
        w.run(15)
        val bad = w.log.filter { it.contains("failed") }
        assertTrue(bad.isEmpty(), "AI parts must not fail: " + bad.take(5))
    }
}
