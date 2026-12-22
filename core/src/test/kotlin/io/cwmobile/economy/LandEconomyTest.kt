package io.cwmobile.economy

import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameDate
import io.cwmobile.military.CommanderDefs
import io.cwmobile.military.DivisionDesigner
import io.cwmobile.military.DoctrineDefs
import io.cwmobile.military.LandDefines
import io.cwmobile.military.LandDefs
import io.cwmobile.military.LandSystems
import io.cwmobile.military.SlotKind
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The land systems wired to the economy and the war simulation, on the real data (skipped without the install). */
class LandEconomyTest {
    private val root = DataRoot.fromSystemProperty()

    private class Setup(val env: EconomyTest.Env, val land: LandSystems)

    private fun build(): Setup? {
        val e = EconomyTest.build(listOf("GER", "FRA", "CZE")) ?: return null
        val land = LandSystems(e.world, LandDefs.load(root, e.data.techs), DoctrineDefs.load(root), CommanderDefs.loadCached(root), LandDefines.load(root))
        land.playerTag = "GER"
        land.startOf = { e.data.countryStart(it) }
        land.researchedOf = { t -> e.eco.eco(t)?.researched ?: emptySet() }
        land.book = { e.sim.armies.book }
        land.idleOf = { d -> e.sim.isIdle(d) }
        land.logistics = { e.eco }
        land.upgradePerDay = { e.sim.upgradePerDay }
        e.eco.onDay = { land.daily(e.eco.day.toLong()) }
        e.world.land = land
        return Setup(e, land)
    }

    private var dayNo = 0
    private fun step(s: Setup, days: Int) {
        repeat(days) {
            dayNo++
            s.env.eco.dailyTick(GameDate(1936, 1 + (dayNo / 28) % 12, 1 + dayNo % 28, 12))
            repeat(24) { s.env.orders.advance(1.0 / 24.0); s.env.sim.advance(1.0 / 24.0) }
        }
    }

    private fun fresh(): Setup? {
        val s = build() ?: return null
        return s
    }

    @Test
    fun aTrainedDivisionCarriesWhatCameFromTheStockpileAndDeploysWithTrainingExperience() {
        val s = fresh(); assumeTrue(s != null, "Game install not present; skipping"); s!!
        val e = s.env
        val ger = e.eco.eco("GER")!!
        step(s, 40)
        val tpl = e.eco.templates("GER").first { e.world.needsOf(it).containsKey("infantry_equipment") && it.regiments.all { r -> r.unit == "infantry" } }
        val cap = e.model.capitalProvince("GER")!!
        val j = e.eco.recruit("GER", tpl.name, cap)
        assertNotNull(j, e.eco.lastError)
        step(s, Math.ceil(j.total).toInt() - 1)
        var guard = 0
        while (e.world.divisionsOf("GER").none { it.created } && guard++ < 100) step(s, 1)
        val d = e.world.divisionsOf("GER").first { it.created }
        val lo = s.land.loadoutOf(d)
        val used = lo.shares["infantry_equipment"]!!.keys
        assertTrue(used.all { it.startsWith("infantry_equipment") }, "variants $used")
        assertEquals(s.land.ld.expLevels[s.land.ld.deployTrainingMaxLevel - 1], d.experience, s.land.ld.expPerTrainingDay * 2, "deploys at the deploy training level (plus at most a day of drill)")
        assertEquals(1, s.land.levelOf(d.experience))
        println("trained ${d.name}: loadout ${lo.encode()} experience ${d.experience}")
    }

    @Test
    fun newerEquipmentInTheStockpileUpgradesAnIdleDivisionOverTime() {
        val s = fresh(); assumeTrue(s != null, "Game install not present; skipping"); s!!
        val e = s.env
        val ger = e.eco.eco("GER")!!
        step(s, 3)
        val d = e.world.divisionsOf("GER").first { e.world.needsOf(it.template).containsKey("infantry_equipment") && it.template.regiments.all { r -> r.unit == "infantry" } }
        assertEquals("infantry_equipment_1", s.land.loadoutOf(d).shares["infantry_equipment"]!!.keys.single())
        val before = s.land.statsOf(d)
        // the stockpile gets the 1939 rifle (as if the technology had been researched and built)
        ger.stock["infantry_equipment_2"] = 100000.0
        ger.stock["infantry_equipment_1"] = 0.0
        e.sim.declareWar("GER", "CZE") // keeps the hourly loop running
        step(s, 60)
        val mix = s.land.loadoutOf(d).shares["infantry_equipment"]!!
        println("upgrade mix after 60 days: $mix")
        assertTrue((mix["infantry_equipment_2"] ?: 0.0) > 0.5, "the division has taken the new rifles: $mix")
        val after = s.land.statsOf(d)
        assertTrue(after.softAttack > before.softAttack * 1.2, "soft attack ${before.softAttack} -> ${after.softAttack}")
        assertTrue(ger.stockOf("infantry_equipment_1") > 0.0, "the old rifles went back to the stockpile")
    }

    @Test
    fun anEditedTemplateIsWhatTheTrainingQueueBuilds() {
        val s = fresh(); assumeTrue(s != null, "Game install not present; skipping"); s!!
        val e = s.env
        val ger = e.eco.eco("GER")!!
        step(s, 40)
        val ds = DivisionDesigner(s.land)
        ds.trainingUses = { tag, name -> e.eco.eco(tag)?.training?.any { it.template == name } == true }
        val tpl = e.eco.templates("GER").first { it.name == "Infanterie-Division" }
        val draft = ds.draftOf(tpl)
        draft.name = "Infanterie-Division (recon)"
        assertEquals(null, ds.place("GER", draft, SlotKind.SUPPORT, 0, 2, "recon"))
        val r = ds.save("GER", draft, null)
        assertEquals(null, r.error, r.error)
        val edited = e.eco.templateOf("GER", "Infanterie-Division (recon)")!!
        assertSame(r.template, edited)
        val mp = e.world.statsOf(edited).manpower
        assertTrue(mp > e.world.statsOf(tpl).manpower, "the recon company adds men")
        val pool0 = ger.manpower
        val cap = e.model.capitalProvince("GER")!!
        val j = e.eco.recruit("GER", edited.name, cap)
        assertNotNull(j, e.eco.lastError)
        assertEquals(pool0 - mp, ger.manpower, 1.0, "the pool pays the edited template's men")
        assertEquals("A division of this template is in training", ds.delete("GER", edited.name))
        step(s, Math.ceil(j.total).toInt() + 30)
        val d = e.world.divisionsOf("GER").first { it.created }
        assertSame(edited, d.template)
        assertTrue(s.land.statsOf(d).supportCompanies == 3)
    }

    @Test
    fun dailyDrillGivesArmyExperienceAndDivisionExperience() {
        val s = fresh(); assumeTrue(s != null, "Game install not present; skipping"); s!!
        val e = s.env
        s.land.country("GER")  // the player starts with START_PLAYER_XP
        val xp0 = s.land.country("GER").xp
        assertEquals(LandSystems.START_PLAYER_XP, xp0, 1e-9)
        val d = e.world.divisionsOf("GER").first()
        for (x in e.world.divisionsOf("GER")) x.experience = 0.0
        step(s, 20)
        val gained = s.land.country("GER").xp - xp0
        assertTrue(gained > 0.5 && gained <= 20 * s.land.ld.trainingMaxDailyExp + 1e-9, "army experience from drilling $gained")
        assertTrue(d.experience > 0.02 && d.experience <= s.land.ld.expLevels[s.land.ld.trainingMaxLevel - 1] + 1e-9, "division experience ${d.experience}")
    }

    @Test
    fun theAiPicksDoctrinesWithItsExperience() {
        val s = fresh(); assumeTrue(s != null, "Game install not present; skipping"); s!!
        val fra = s.land.country("FRA")
        fra.xp = 250.0
        step(s, 12)
        assertTrue(fra.doctrine.picks.isNotEmpty(), "AI picked ${fra.doctrine.picks}")
        assertTrue(fra.xp < 250.0)
    }
}
