package io.cwmobile.tools

import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameData
import io.cwmobile.game.FocusNames
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/** Reports focuses of the major trees whose name or description does not resolve (prints a summary; never fails). */
class FocusNameScanTest {
    @Test
    fun scanMajorTrees() {
        val root = DataRoot.fromSystemProperty()
        assumeTrue(root.isValid, "Game install not present; skipping")
        val d = GameData(root)
        val names = FocusNames(d)
        var total = 0; var badName = 0; var badDesc = 0; var oldBad = 0
        val sb = StringBuilder()
        for (tag in listOf("GER", "SOV", "USA", "ENG", "FRA", "ITA", "JAP", "CHI", "POL", "HUN")) {
            val tree = d.focusTrees.forCountry(tag) ?: continue
            for (f in tree.focuses) {
                total++
                val nm = names.name(f, tag)
                val old = d.localisation.display(f.id, f.id)
                if (old.isBlank() || old == f.id || old != nm) { oldBad++; if (oldBad <= 40) sb.append("OLD $tag ${f.id}: '$old' -> '$nm'\n") }
                if (nm.isBlank() || nm == f.id || nm.contains('[') || nm.contains('$')) { badName++; sb.append("NAME $tag ${f.id} -> '$nm'\n") }
                val ds = names.desc(f, tag)
                if (ds.contains('[') || ds.contains("\$")) { badDesc++; sb.append("DESC $tag ${f.id} -> '${ds.take(60)}'\n") }
            }
        }
        println("FOCUS SCAN total=$total unresolvedNames=$badName unresolvedDescs=$badDesc oldDifferOrUnresolved=$oldBad")
        println(sb)
    }
}
