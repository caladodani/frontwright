package io.cwmobile.fx

import io.cwmobile.economy.EconomyTest
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.time.LocalDate
import kotlin.test.assertTrue

/** The coverage report over the user's real install (skipped without it). Writes `core/build/script-coverage.txt` and prints the top 50 unsupported lists. */
class ScriptCoverageTest {
    private fun world(): Pair<EconomyTest.Env, FxWorld>? {
        val e = EconomyTest.shared() ?: return null
        e.sim.listener = null; e.sim.reset(); e.model.applyDate(e.date); e.eco.reset(e.world)
        val fx = FxWorld(e.data, "GER") { e.date }
        fx.host = MapHost(e.model, { e.eco }, { e.sim })
        fx.setDate(LocalDate.of(1936, 1, 1))
        return e to fx
    }

    @Test
    fun coverageReport() {
        val w = world(); assumeTrue(w != null, "Game install not present; skipping"); val (e, fx) = w!!
        val cov = ScriptCoverage(e.data, fx)
        val t0 = System.currentTimeMillis()
        cov.walkAll()
        val text = cov.report(50)
        File("build").mkdirs()
        File("build/script-coverage.txt").writeText(text)
        println(text)
        println("COVERAGE walk took ${System.currentTimeMillis() - t0} ms")
        assertTrue(cov.executedShare("MAJ") > 0.0)
        // the stage target: at least 90% of the effect occurrences of focus rewards, events and decisions run, for each of the seven majors
        for (t in listOf("GER", "SOV", "ENG", "FRA", "ITA", "JAP", "USA")) assertTrue(cov.executedShare(t) >= 0.90, "$t executed share ${cov.executedShare(t)}")
    }
}
