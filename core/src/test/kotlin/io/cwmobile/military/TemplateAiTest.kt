package io.cwmobile.military

import io.cwmobile.data.DataRoot
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TemplateAiTest {
    private val root = DataRoot.fromSystemProperty()

    private fun fx(): LandSystemsTest.Fx {
        assumeTrue(root.isValid, "Game install not present; skipping")
        val f = LandSystemsTest.shared!!
        f.land.reset(); f.techs.clear(); f.land.triggerOk = { _, _ -> true }; f.land.book = { null }
        for (d in f.world.divisions) if (d.removed) f.world.revive(d)
        return f
    }

    @Test
    fun exploreLateTechs() {
        val f = fx()
        val all = f.data.techs.values.filter { !it.doctrine && it.startYear <= 1941 }.map { it.id }
        f.techs["GER"] = HashSet(all)
        f.land.refresh(f.land.country("GER"))
        val ai = f.land.templateAi
        for (name in listOf("Infanterie-Division", "Panzer-Division")) {
            val base = f.world.oob("GER")!!.template(name)!!
            val bs = f.land.templateStats("GER", base)
            println("== GER $name: ${base.allSlots.map { it.unit }} width ${bs.combatWidth} ic ${bs.icCost} score ${ai.score(bs, base)}")
            f.land.country("GER").xp = 500.0
            f.land.country("GER").aiNext = 0
            // the divisions of this template are the base: hide the others by making the lookup pick this template
            val r = redesignFrom(f, ai, base)
            if (r == null) println("   none") else {
                val ns = f.land.templateStats("GER", r.template)
                println("   ${r.template.name}: +${(r.gain * 100).toInt()}% evals ${r.evals} xp ${r.xp} steps ${r.steps}")
                println("   units ${r.template.allSlots.map { it.unit }} width ${ns.combatWidth} ic ${ns.icCost} manpower ${ns.manpower} score ${ai.score(ns, r.template)}")
            }
        }
        f.techs.clear()
    }

    private fun redesignFrom(f: LandSystemsTest.Fx, ai: TemplateAi, base: DivisionTemplate): TemplateAi.Outcome? {
        // make the base the most used template of GER for the test by pointing every GER division at it
        val saved = f.world.divisionsOf("GER").map { it to it.template }
        for ((d, _) in saved) d.template = base
        try { return ai.redesign("GER") } finally { for ((d, t) in saved) d.template = t }
    }

    @Test
    fun candidates() {
        val f = fx()
        val all = f.data.techs.values.filter { !it.doctrine && it.startYear <= 1941 }.map { it.id }
        f.techs["GER"] = HashSet(all)
        f.land.refresh(f.land.country("GER"))
        val ai = f.land.templateAi
        val base = f.world.oob("GER")!!.template("Infanterie-Division")!!
        val d = ai.designer.draftOf(base)
        val bs = f.land.templateStats("GER", base)
        println("== base score ${ai.score(bs, base)} ic ${bs.icCost} width ${bs.combatWidth}")
        val rows = ai.moves("GER", d).map { m -> val t = ai.designer.templateOf(m.second, base); val s = f.land.templateStats("GER", t); Triple(m.first, ai.score(s, t), s) }.sortedByDescending { it.second }
        for ((l, sc, s) in rows.take(25)) println("   %-45s score %.2f ic %.0f width %d soft %.1f def %.1f hp %.1f org %.1f".format(l, sc, s.icCost, s.combatWidth, s.softAttack, s.defense, s.maxStrength, s.maxOrganisation))
        for ((l, sc, s) in rows.filter { it.first.contains("artillery") }.take(8)) println("   ART %-41s score %.2f ic %.0f width %d soft %.1f def %.1f".format(l, sc, s.icCost, s.combatWidth, s.softAttack, s.defense))
        f.techs.clear()
    }

    @Test
    fun explore() {
        val f = fx()
        for (tag in listOf("GER", "FRA", "SOV", "ITA")) {
            val ai = f.land.templateAi
            val base = ai.baseOf(tag)!!
            val bs = f.land.templateStats(tag, base)
            println("== $tag base ${base.name}: ${base.allSlots.map { it.unit }} width ${bs.combatWidth} ic ${bs.icCost} score ${ai.score(bs, base)}")
            f.land.country(tag).xp = 400.0
            val t0 = System.nanoTime()
            val r = ai.redesign(tag)
            val ms = (System.nanoTime() - t0) / 1e6
            if (r == null) { println("   no better design (${ms} ms)"); continue }
            val ns = f.land.templateStats(tag, r.template)
            println("   ${r.template.name}: +${(r.gain * 100).toInt()}% in $ms ms, ${r.evals} evals, xp ${r.xp}; steps ${r.steps}")
            println("   units ${r.template.allSlots.map { it.unit }} width ${ns.combatWidth} ic ${ns.icCost} score ${ai.score(ns, r.template)}")
        }
    }
}
