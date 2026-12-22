package io.cwmobile.fx

import io.cwmobile.data.DataRoot
import io.cwmobile.economy.EconomyTest
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.time.LocalDate
import kotlin.test.assertTrue

/** The dynamic measurement: every major's script content played in a scratch world (writes `core/build/script-playthrough.txt`; skipped without the install). */
class ScriptPlaythroughTest {
    @Test
    fun majorsPlayTheirScriptWithoutExceptions() {
        assumeTrue(DataRoot.fromSystemProperty().isValid, "Game install not present; skipping")
        val majors = ScriptCoverage.MAJORS
        val plays = ArrayList<ScriptCoverage.Play>()
        // one world of the 1936 start with the armies and economies of the countries that matter; it is put back to the start before each major
        val e = EconomyTest.build(listOf("GER", "SOV", "ENG", "FRA", "ITA", "JAP", "USA", "POL", "CZE", "CHI", "SPR")) ?: return
        var last: FxWorld? = null
        for (tag in majors) {
            e.sim.listener = null; e.sim.reset(); e.world.removeCreated(); e.model.applyDate(e.date); e.eco.reset(e.world)
            val fx = FxWorld(e.data, tag) { e.date }
            fx.host = MapHost(e.model, { e.eco }, { e.sim }, { e.world.land })
            fx.setDate(LocalDate.of(1936, 1, 1))
            e.eco.modifiers = { fx.mods(it) }
            fx.syncEconomyAll()
            fx.script.startupDone = true
            fx.preload(e.model.stateOwner.values.filterNotNull().toSet())
            plays.add(ScriptCoverage(e.data, fx).playthrough(tag))
            last = fx
        }
        val text = ScriptCoverage(e.data, last!!).playReport(plays)
        File("build").mkdirs()
        File("build/script-playthrough.txt").writeText(text)
        println(text)
        assertTrue(plays.all { it.attemptedTotal > 0 })
    }
}
