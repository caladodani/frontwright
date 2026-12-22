package io.cwmobile.data

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LoadersTest {

    private val root = DataRoot.fromSystemProperty()

    private fun needInstall() = assumeTrue(root.isValid, "Game install not present; skipping")

    @Test
    fun localisationParsingAndCleaning() {
        val m = Localisation.parse("\uFEFFl_english:\n A_B:0 \"Hello §Yworld§! £icon x\" # c\n C: \"Say \\\"hi\\\"\\nnow\"\n D:1 \"\$A_B\$ [Root.GetName]!\"\n")
        val l = Localisation(m)
        assertEquals("Hello world x", l.display("A_B"))
        assertEquals("Say \"hi\"\nnow", l.raw("C"))
        assertEquals("Hello world x !", l.display("D"))
        assertEquals("MISSING", l.display("MISSING"))
    }

    @Test
    fun dateAndColor() {
        assertEquals(GameDate(1936, 1, 1, 12), GameDate.parse("1936.1.1.12"))
        assertTrue(GameDate.parse("1939.9.1")!! > GameDate.parse("1936.1.1")!!)
        assertEquals(null, GameDate.parse("abc"))
        assertEquals(Rgb(255, 0, 0), Rgb.hsv(0.0, 1.0, 1.0))
    }

    @Test
    fun spotChecksAgainstInstall() {
        needInstall()
        val d = GameData(root)

        val ger = d.countryStart("GER")
        assertNotNull(ger)
        assertEquals(64, ger.capital, "GER capital")
        assertEquals("fascism", ger.rulingParty)
        assertEquals(40, ger.popularities["fascism"])

        val s64 = d.states[64]
        assertNotNull(s64)
        assertEquals("GER", s64.owner, "state 64 owner")
        assertTrue("PRE" in s64.cores && "GER" in s64.cores)
        assertEquals("megalopolis", s64.category)
        assertEquals(7265029, s64.manpower)
        assertEquals(4, s64.buildings["infrastructure"])
        assertEquals(10, s64.at(GameDate(1939, 1, 1)).buildings["arms_factory"])
        assertTrue(6521 in s64.provinces)
        assertEquals(50, s64.victoryPoints[6521])
        assertTrue(d.states.size > 1000, "states=${d.states.size}")

        assertEquals("countries/Germany.txt", d.tags["GER"])
        assertEquals(Rgb(138, 155, 116), d.countries["GER"]!!.colorUi)
        assertEquals("western_european_gfx", d.countries["GER"]!!.graphicalCulture)

        val p = d.provinces
        assertTrue(p.size > 10000, "provinces=${p.size}")
        assertEquals("land", p[2].type)
        assertEquals("sea", p[4].type)
        assertTrue(d.strategicRegions.size > 50)

        val tree = d.focusTrees.forCountry("GER")
        assertNotNull(tree)
        assertEquals("german_focus", tree.id)
        println("GER focus tree: ${tree.size} focuses")
        assertTrue(tree.size > 100, "GER focuses=${tree.size}")
        val f = tree["GER_currency_reforms"]
        assertNotNull(f)
        assertEquals("GER_prioritize_economic_growth", f.relativePositionId)
        assertEquals(listOf(listOf("GER_prioritize_economic_growth")), f.prerequisites)
        assertEquals(-3 + 45, tree.position(f).first)
        assertEquals(listOf("GER_the_four_year_plan"), tree["GER_prioritize_economic_growth"]!!.mutuallyExclusive)
        assertEquals(5.0, f.cost)
        assertEquals("GFX_focus_generic_currency_reforms", f.icon)

        val ideo = d.ideologies.map { it.id }
        assertTrue(ideo.containsAll(listOf("democratic", "communism", "fascism", "neutrality")), "$ideo")
        assertTrue(d.ideologies.first { it.id == "democratic" }.subtypes.contains("liberalism"))

        val bm = d.bookmarks.first { it.isDefault }
        assertEquals("GER", bm.defaultCountry)
        assertEquals(1936, bm.date!!.year)
        assertTrue(bm.countries.any { it.tag == "FRA" })

        assertEquals("Germany", d.countryName("GER"))
        assertTrue(d.localisation.size > 100_000, "loc=${d.localisation.size}")
    }

    @Test
    fun fullLoadTime() {
        needInstall()
        val t0 = System.nanoTime()
        val d = GameData(root)
        val per = d.preloadAll()
        val ms = (System.nanoTime() - t0) / 1_000_000
        println("LOAD-ALL: $ms ms total; per section ms: $per")
        println("LOAD-ALL: tags=${d.tags.size} countries=${d.countries.size} states=${d.states.size} provinces=${d.provinces.size} " +
            "regions=${d.strategicRegions.size} focusTrees=${d.focusTrees.trees.size} focuses=${d.focusTrees.trees.sumOf { it.size }} " +
            "ideologies=${d.ideologies.size} bookmarks=${d.bookmarks.size} loc=${d.localisation.size}")
        assertTrue(ms < 60_000, "full load took $ms ms")
    }
}
