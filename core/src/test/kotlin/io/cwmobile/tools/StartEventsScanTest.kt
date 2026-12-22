package io.cwmobile.tools

import io.cwmobile.data.DataRoot
import io.cwmobile.data.Events
import io.cwmobile.data.GameData
import io.cwmobile.data.GameDate
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/** Prints the start events chosen for several countries (never fails). */
class StartEventsScanTest {
    @Test
    fun scan() {
        val root = DataRoot.fromSystemProperty()
        assumeTrue(root.isValid, "Game install not present; skipping")
        val d = GameData(root)
        for (tag in listOf("GER", "JAP", "SOV", "USA", "ENG")) {
            val ids = Events.startEvents(root, d, tag, GameDate.START_1936).filter { d.events[it]?.hidden != true }
            println("START EVENTS $tag: ${ids.size} -> $ids")
        }
    }
}

class DecisionScanTest {
    @Test
    fun scan() {
        val root = DataRoot.fromSystemProperty()
        assumeTrue(root.isValid, "Game install not present; skipping")
        val d = GameData(root)
        for (tag in listOf("GER", "SOV", "USA")) {
            val ctx = io.cwmobile.game.TriggerCtx(d, tag, GameDate.START_1936)
            val shown = d.decisions.decisions.filter { !it.targeted && !it.mission && !it.id.contains("debug") && d.decisions.categories[it.category]?.let { c -> io.cwmobile.game.TriggerEval.decisionShown(ctx, c.allowed, c.visible) } != false && io.cwmobile.game.TriggerEval.decisionShown(ctx, it.allowed, it.visible) }
            val T = io.cwmobile.data.Triggers
            val oldN = d.decisions.decisions.count { dd -> val c = d.decisions.categories[dd.category]; (c == null || (T.tagMatch(c.allowed, tag) != false && !T.looksHidden(c.visible))) && !dd.id.contains("debug", true) && T.tagMatch(dd.allowed, tag) != false && !T.looksHidden(dd.visible) && !T.looksHidden(dd.allowed) }
            println("DECISIONS OLD HEURISTIC $tag: $oldN")
            println("DECISIONS $tag: total=${d.decisions.decisions.size} shown=${shown.size} -> ${shown.map { it.id }}")
        }
    }
}
