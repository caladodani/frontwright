package io.cwmobile.data

import io.cwmobile.script.ScriptParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Synthetic data only: no game files are used. */
class FeatureDataTest {
    private fun parse(s: String) = ScriptParser.parse(s).root

    @Test
    fun tagMatchLooksAtTagConstraintsOnly() {
        val b = parse("allowed = { OR = { original_tag = GER tag = AUS } }").block("allowed")
        assertEquals(true, Triggers.tagMatch(b, "GER"))
        assertEquals(false, Triggers.tagMatch(b, "FRA"))
        assertEquals(null, Triggers.tagMatch(parse("allowed = { always = yes }").block("allowed"), "GER"))
    }

    @Test
    fun debugAndFlagVisibilityLooksHidden() {
        assertTrue(Triggers.looksHidden(parse("v = { is_debug = yes }").block("v")))
        assertTrue(Triggers.looksHidden(parse("v = { OR = { has_country_flag = x } }").block("v")))
        assertFalse(Triggers.looksHidden(parse("v = { date > 1936.1.1 }").block("v")))
    }

    @Test
    fun researchedTechsComeFromSetTechnology() {
        val doc = parse("set_technology = { a = 1 b = 1 c = 0 }\n1938.1.1 = { set_technology = { d = 1 } }\n1940.1.1 = { set_technology = { e = 1 } }")
        val start = CountryStart("XXX", "x.txt", null, null, emptyMap(), null, null, null, doc)
        val s = Techs.researched(start, GameDate(1939, 1, 1))
        assertEquals(setOf("a", "b", "d"), s)
        assertNotNull(s)
    }
}
