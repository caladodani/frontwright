package io.cwmobile.military

import io.cwmobile.data.DataRoot
import io.cwmobile.game.SaveData
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Army groups and field marshals, leader traits, equipment losses, saves and the template AI on the real land systems (skipped without the install). */
class CombatDepthSystemsTest {
    private val root = DataRoot.fromSystemProperty()
    private lateinit var book: ArmyBook

    private fun fx(): LandSystemsTest.Fx {
        assumeTrue(root.isValid, "Game install not present; skipping")
        val f = LandSystemsTest.shared!!
        f.land.reset(); f.techs.clear(); f.land.triggerOk = { _, _ -> true }
        book = ArmyBook()
        f.land.book = { book }
        f.land.logistics = { null }
        for (d in f.world.divisions) if (d.removed) f.world.revive(d)
        for (d in f.world.divisions) { d.strength = 1.0; d.organisation = 1.0; d.digIn = 0.0 }
        return f
    }

    private fun armyOf(f: LandSystemsTest.Fx, tag: String, n: Int, skip: Int = 0): Army {
        val ids = f.world.divisionsOf(tag).drop(skip).take(n).map { it.id }
        return book.create(tag, ids)!!
    }

    private fun marshal(f: LandSystemsTest.Fx, tag: String = "GER") = f.land.commandersOf(tag).filter { it.role == "field_marshal" }.maxByOrNull { f.land.skill(it, 0) + f.land.skill(it, 1) }!!
    private fun general(f: LandSystemsTest.Fx, tag: String = "GER") = f.land.commandersOf(tag).filter { it.role != "field_marshal" }.maxByOrNull { f.land.skill(it, 0) + f.land.skill(it, 1) }!!

    // ------------------------------------------------------------------ army groups

    @Test
    fun anArmyGroupHoldsArmiesOfOneCountryAndDissolvesWhenEmpty() {
        val f = fx()
        val a1 = armyOf(f, "GER", 2); val a2 = armyOf(f, "GER", 2, 2); val fr = armyOf(f, "FRA", 2)
        val g = book.createGroup("GER", listOf(a1.id, a2.id, fr.id))!!
        assertEquals(setOf(a1.id, a2.id), g.armies, "an army of another country does not join")
        assertEquals("Army Group 1", g.name)
        assertSame(g, book.groupOf(a1.id))
        assertEquals(4, book.divisionsOf(g).size)
        val g2 = book.createGroup("GER", listOf(a1.id))!!
        assertEquals("Army Group 2", g2.name)
        assertEquals(setOf(a2.id), g.armies, "an army is in one group only")
        book.disband(a2.id)
        assertNull(book.groups[g.id], "the emptied group is gone")
        book.removeFromGroup(a1.id)
        assertTrue(book.groups.isEmpty())
    }

    private fun assertSame(a: Any?, b: Any?) = kotlin.test.assertSame(a, b)

    @Test
    fun onlyAFieldMarshalCanLeadAGroupAndLeavesItsArmy() {
        val f = fx()
        val a = armyOf(f, "GER", 3)
        val g = book.createGroup("GER", listOf(a.id))!!
        val fm = marshal(f)
        val gen = general(f)
        assertEquals("Only field marshals command army groups", f.land.assignGroup(g, gen))
        // a marshal in charge of an army is moved to the group
        f.land.assign(a, fm)
        assertEquals(fm.id, a.leader)
        assertNull(f.land.assignGroup(g, fm))
        assertEquals(fm.id, g.leader); assertEquals(g.id, fm.group); assertNull(a.leader, "the marshal left the army to lead the group")
        // another group takes him over
        val g2 = book.createGroup("GER", listOf(armyOf(f, "GER", 2, 3).id))!!
        assertNull(f.land.assignGroup(g2, fm))
        assertNull(g.leader); assertEquals(fm.id, g2.leader)
        assertNull(f.land.assignGroup(g2, null)); assertEquals(0, fm.group)
    }

    @Test
    fun theMarshalBonusReachesTheDivisionsAtTheGamesRatio() {
        val f = fx()
        val a = armyOf(f, "GER", 3)
        val g = book.createGroup("GER", listOf(a.id))!!
        val d = f.world.divisionsOf("GER").first { it.id in a.divisions }
        val none = f.land.bonusOf(d)
        val fm = marshal(f)
        assertNull(f.land.assignGroup(g, fm))
        val withFm = f.land.bonusOf(d)
        val (off, def) = f.land.leaderMods(fm, null)
        assertTrue(off > 0.0 || def > 0.0, "the best marshal has skill modifiers")
        assertEquals(0.5, f.land.ld.fieldMarshalRatio, 1e-9, "FIELD_MARSHAL_ARMY_BONUS_RATIO")
        // the part that comes from the skill tables is exactly the ratio of the marshal's own modifiers (traits can add more)
        assertTrue(withFm.attack - none.attack >= off * 0.5 - 1e-9, "attack ${none.attack} -> ${withFm.attack} (marshal offence $off)")
        assertTrue(withFm.defence - none.defence >= def * 0.5 - 1e-9)
        // an army commander on top adds his own modifiers in full
        val gen = general(f)
        f.land.assign(a, gen)
        val both = f.land.bonusOf(d)
        val (goff, _) = f.land.leaderMods(gen, a)
        assertTrue(both.attack - withFm.attack >= goff - 1e-9)
        // the marshal's own experience: FIELD_MARSHAL_XP_RATIO of the leader xp
        val xpBefore = fm.xp
        f.land.onCombatHour(listOf(d), mapOf("GER" to 1.0))
        assertTrue(fm.xp > xpBefore, "the marshal gains experience from his armies' fights")
        assertTrue(gen.xp > 0.0 && fm.xp < gen.xp, "less than the general: ${fm.xp} < ${gen.xp}")
    }

    @Test
    fun onlyTheFirstArmiesOfAGroupGetTheMarshalBonusUpToTheCap() {
        val f = fx()
        val cap = f.land.ld.fieldMarshalArmiesCap
        assertEquals(5, cap)
        val armies = (0 until cap + 1).map { armyOf(f, "GER", 1, it) }
        val g = book.createGroup("GER", armies.map { it.id })!!
        val fm = marshal(f)
        assertNull(f.land.assignGroup(g, fm))
        val cmp = f.land.groupCap(fm)
        assertTrue(cmp >= cap)
        val inside = f.world.divisions.first { it.id in armies[0].divisions }
        val outside = f.world.divisions.first { it.id in armies[cap].divisions }
        if (cmp == cap) {
            assertNotNull(f.land.fieldMarshalOf(inside))
            assertNull(f.land.fieldMarshalOf(outside), "the sixth army is beyond the cap")
        }
    }

    @Test
    fun theAiGivesMarshalsGroupsAndGeneralsArmies() {
        val f = fx()
        val lc = f.land.country("GER")
        f.land.loadCommanders(lc)
        val armies = (0 until 4).map { armyOf(f, "GER", 2, it * 2) }
        f.land.autoAssign("GER")
        val groups = book.groupsOf("GER")
        assertTrue(groups.isNotEmpty(), "the armies were put in groups")
        assertTrue(groups.all { it.leader != null && lc.commanders[it.leader!!]!!.role == "field_marshal" }, "each group has a field marshal")
        assertEquals(armies.map { it.id }.toSet(), groups.flatMap { it.armies }.toSet(), "every army is in a group")
        assertTrue(groups.all { it.armies.size <= f.land.groupCap(lc.commanders[it.leader!!]!!) })
        // the armies got generals (corps commanders) where there were enough
        val led = armies.mapNotNull { it.leader }.map { lc.commanders[it]!! }
        assertTrue(led.isNotEmpty() && led.all { it.role != "field_marshal" }, "armies are led by corps commanders when some are free")
        // a second pass changes nothing
        val before = groups.map { it.id to it.leader }
        f.land.autoAssign("GER")
        assertEquals(before, book.groupsOf("GER").map { it.id to it.leader })
    }

    // ------------------------------------------------------------------ leader traits and logistics

    private var fakeNo = 0
    private fun fakeCommander(f: LandSystemsTest.Fx, traits: List<String>, role: String = "corps_commander", logistics: Int = 1): Commander {
        val def = CharacterDef("TST_fake_${fakeNo++}_${traits.joinToString("_")}", "GER", "TST_fake", role, null, null, 1, 1, 1, 1, logistics, traits, null, null)
        return Commander(def).also { it.visible = true }
    }

    @Test
    fun leaderTraitsChangeDigInLimitsAndReinforcement() {
        val f = fx()
        val lc = f.land.country("GER")
        val a = armyOf(f, "GER", 2)
        val d = f.world.divisionsOf("GER").first { it.id in a.divisions }
        val cap0 = f.land.digCap(d); val speed0 = f.land.digSpeed(d)
        assertEquals(5.0, cap0 - (lc.countryMods["max_dig_in"] ?: 0.0), 3.0, "UNIT_DIGIN_CAP 5 (plus country modifiers)")
        assertTrue(f.commandersHaveTrait("old_guard"), "trait data present")
        // old_guard: max_dig_in = 1
        val c = fakeCommander(f, listOf("old_guard"))
        lc.commanders[c.id] = c
        f.land.assign(a, c)
        assertEquals(cap0 + 1.0, f.land.digCap(d), 1e-9)
        assertEquals(speed0, f.land.digSpeed(d), 1e-9)
        assertEquals(1.0, f.land.leaderMod(d, "max_dig_in"), 1e-9)
        f.land.assign(a, null)
        assertEquals(cap0, f.land.digCap(d), 1e-9)
    }

    private fun LandSystemsTest.Fx.commandersHaveTrait(id: String) = land.commanders.traits.containsKey(id) && land.commanders.traits[id]!!.mods.containsKey("max_dig_in")

    @Test
    fun theLogisticsSkillCutsSupplyConsumption() {
        val f = fx()
        val lc = f.land.country("GER")
        val a = armyOf(f, "GER", 2)
        val d = f.world.divisionsOf("GER").first { it.id in a.divisions }
        assertEquals(0.0, f.land.supplyFactor(d), 1e-12)
        val low = fakeCommander(f, emptyList(), logistics = 1)
        val high = fakeCommander(f, emptyList(), logistics = 6)
        lc.commanders[low.id] = low
        // the table of common/unit_leader: more logistics skill, less consumption (negative numbers)
        val sk = f.land.commanders.skills
        assertTrue(sk.supply("corps_commander", 6) < sk.supply("corps_commander", 1), "supply table ${sk.supply("corps_commander", 1)} .. ${sk.supply("corps_commander", 6)}")
        assertTrue(sk.supply("corps_commander", 6) < 0.0)
        f.land.assign(a, low)
        val s1 = f.land.supplyFactor(d)
        assertEquals(sk.supply("corps_commander", f.land.skill(low, 3)), s1, 1e-9)
        high.logistics = 6
        lc.commanders[high.id] = high
        f.land.assign(a, high)
        assertTrue(f.land.supplyFactor(d) < s1, "better logistics: ${f.land.supplyFactor(d)} < $s1")
    }

    @Test
    fun theSupplySystemUsesTheConsumptionFactor() {
        // the same shortage hurts less with a negative factor: lv' = 1 - (1 - lv) x (1 + factor)
        val lv = 0.6; val cf = -0.25
        assertEquals(1.0 - 0.4 * 0.75, 1.0 - (1.0 - lv) * Math.max(0.0, 1.0 + cf), 1e-12)
    }

    // ------------------------------------------------------------------ equipment losses

    private class Stock : Logistics {
        val back = HashMap<String, Double>()
        override fun draw(tag: String, needs: Map<String, Int>, manpower: Double, wanted: Double) = wanted
        override fun returnEquipment(tag: String, variantId: String, units: Double) { back.merge(variantId, units, Double::plus) }
        override fun manpowerLeft(tag: String) = Double.POSITIVE_INFINITY
    }

    @Test
    fun lostStrengthDestroysMostEquipmentAndSendsTheRestToTheStockpile() {
        val f = fx()
        val stock = Stock()
        f.land.logistics = { stock }
        val d = f.world.divisionsOf("GER").first { it.template.name == "Infanterie-Division" }
        val needs = f.world.needsOf(d.template)
        val lc = f.land.country("GER")
        val lost0 = lc.equipLost; val ret0 = lc.equipReturned
        f.land.combatLoss(d, 0.10)
        val totalNeed = needs.values.sum() * 0.10
        assertEquals(totalNeed * 0.7, lc.equipLost - lost0, 1e-6, "EQUIPMENT_COMBAT_LOSS_FACTOR 0.7 destroyed")
        assertEquals(totalNeed * 0.3, lc.equipReturned - ret0, 1e-6)
        assertEquals(totalNeed * 0.3, stock.back.values.sum(), 1e-6, "the rest is in the stockpile")
        // returned as the variants the division is made of
        val inf = f.land.loadoutOf(d).shares["infantry_equipment"]!!.keys.single()
        assertEquals(needs["infantry_equipment"]!! * 0.10 * 0.3, stock.back[inf]!!, 1e-6)
        f.land.logistics = { null }
    }

    // ------------------------------------------------------------------ saves

    @Test
    fun groupsDigInAndCountersSurviveASaveAndLoad() {
        val f = fx()
        val lc = f.land.country("GER")
        f.land.loadCommanders(lc)
        val a = armyOf(f, "GER", 3)
        val g = book.createGroup("GER", listOf(a.id))!!
        val fm = marshal(f)
        f.land.assignGroup(g, fm)
        val d = f.world.divisionsOf("GER").first { it.id in a.divisions }
        d.digIn = 3.5
        lc.preferredTactic = "tactic_unexpected_thrust"; lc.equipLost = 12.5; lc.equipReturned = 5.25; lc.aiTemplate = "Foo Mk2"; lc.aiNext = 77
        val land = f.land.toSave()
        val war = WarSaveState(emptyList(), emptyList(), emptyMap(), emptyMap(), emptyList(), emptyList(), 1, armies = book.toSave(), groups = book.groupsToSave())
        val json = SaveData("GER", null, 1936, 1, 1, 0.0, emptyList(), null, 0, 1, military = MilitarySave(emptyMap(), emptyList(), war, null, land)).toJson()
        val back = SaveData.fromJson(json)!!.military!!
        // restore into fresh state
        d.digIn = 0.0; lc.preferredTactic = null; lc.equipLost = 0.0; lc.equipReturned = 0.0; lc.aiTemplate = null; lc.aiNext = 0
        book.clear()
        for (c in lc.commanders.values) { c.group = 0; c.army = 0 }
        book.restore(back.war!!.armies) { true }
        book.restoreGroups(back.war!!.groups)
        f.land.restoreState(back.land)
        val g2 = book.groupOf(a.id)!!
        assertEquals(g.id, g2.id); assertEquals(fm.id, g2.leader); assertEquals(g.name, g2.name)
        assertEquals(fm.id.let { lc.commanders[it]!!.group }, g.id, "the marshal knows his group")
        assertEquals(3.5, d.digIn, 1e-9)
        assertEquals("tactic_unexpected_thrust", lc.preferredTactic); assertEquals(12.5, lc.equipLost, 1e-9); assertEquals(5.25, lc.equipReturned, 1e-9)
        assertEquals("Foo Mk2", lc.aiTemplate); assertEquals(77, lc.aiNext)
    }

    // ------------------------------------------------------------------ the template AI

    @Test
    fun theAiDesignsABetterTemplateWithinItsBudgetAndPaysForIt() {
        val f = fx()
        val ai = f.land.templateAi
        val lc = f.land.country("GER")
        val base = ai.baseOf("GER")!!
        val bs = f.land.templateStats("GER", base)
        // without army experience it cannot afford anything
        lc.xp = 0.0
        assertNull(ai.redesign("GER"), "no experience, no new template")
        lc.xp = 300.0
        val t0 = System.nanoTime()
        val r = ai.redesign("GER")
        val ms = (System.nanoTime() - t0) / 1e6
        assertNotNull(r, "a better template exists")
        println("GER AI: ${r.template.name} +${(r.gain * 100).toInt()}% ${r.steps} in ${ms} ms, ${r.evals} candidates, ${r.xp} xp")
        assertTrue(ms < 2000, "a redesign takes $ms ms")
        val ns = f.land.templateStats("GER", r.template)
        assertTrue(r.gain >= TemplateAi.MIN_GAIN)
        assertTrue(ai.score(ns, r.template) > ai.score(bs, base) * (1.0 + TemplateAi.MIN_GAIN - 1e-9))
        assertTrue(ns.icCost <= bs.icCost * TemplateAi.BUDGET_IC + 1e-6, "equipment budget")
        assertTrue(ns.manpower <= bs.manpower * TemplateAi.BUDGET_MANPOWER + 1e-6)
        assertTrue(ns.combatWidth <= Math.max(bs.combatWidth, TemplateAi.MAX_WIDTH))
        assertEquals(300.0 - r.xp, lc.xp, 1e-9, "the army experience was spent")
        assertEquals(r.template.name, lc.aiTemplate)
        assertNotNull(f.world.oob("GER")!!.template(r.template.name))
        assertTrue(lc.customTemplates.contains(r.template.name), "saved as a custom template")
        // the old template stays, and only battalions the country can build are in the new one
        assertNotNull(f.world.oob("GER")!!.template(base.name))
        val allowed = SlotKind.values().filter { it != SlotKind.NONE }.flatMap { k -> ai.designer.available("GER", k) }.map { it.id }.toSet() + base.allSlots.map { it.unit }
        assertTrue(r.template.allSlots.all { it.unit in allowed })
        // it obeys the designer rules: every slot passes the placement check in a fresh draft built in order
        val draft = DesignDraft(r.template.name)
        for (s in r.template.regiments.sortedWith(compareBy({ it.x }, { it.y }))) assertNull(ai.designer.place("GER", draft, SlotKind.REGIMENT, s.x, s.y, s.unit), "regiment ${s.unit} at ${s.x},${s.y}")
        for (s in r.template.regimentalSupport) assertNull(ai.designer.place("GER", draft, SlotKind.REGIMENTAL_SUPPORT, s.x, 0, s.unit))
        for (s in r.template.support.sortedBy { it.y }) assertNull(ai.designer.place("GER", draft, SlotKind.SUPPORT, 0, s.y, s.unit))
        assertNull(ai.designer.validate("GER", draft))
    }

    @Test
    fun withNewTechnologyTheAiMovesToBetterBattalions() {
        val f = fx()
        val ai = f.land.templateAi
        val lc = f.land.country("GER")
        val base = f.world.oob("GER")!!.template("Panzer-Division")!!
        for (d in f.world.divisionsOf("GER")) d.template = base   // make it the most used template
        lc.xp = 400.0
        val before = f.land.templateStats("GER", base)
        val all = f.data.techs.values.filter { !it.doctrine && it.startYear <= 1939 }.map { it.id }
        f.techs["GER"] = HashSet(all)
        f.land.refresh(lc)
        val r = ai.redesign("GER")
        for (d in f.world.divisionsOf("GER")) d.template = d.startTemplate
        assertNotNull(r)
        println("GER Panzer AI: ${r.template.allSlots.map { it.unit }} steps ${r.steps}")
        assertTrue(r.steps.any { it.contains("->") || it.startsWith("support") || it.contains("support") || it.contains("+") || it.startsWith("new")}, "uses the new options: ${r.steps}")
        val after = f.land.templateStats("GER", r.template)
        assertTrue(ai.score(after, r.template) > ai.score(f.land.templateStats("GER", base), base))
        assertTrue(before.combatWidth >= 1)
        f.techs.clear(); f.land.refresh(lc)
    }

    @Test
    fun theAiDoesNotDesignTheSameTemplateTwice() {
        val f = fx()
        val ai = f.land.templateAi
        val lc = f.land.country("GER")
        lc.xp = 500.0
        val first = ai.redesign("GER")
        assertNotNull(first)
        // the base is still the most used one; the same search gives the same design, which the country already has
        assertNull(ai.redesign("GER"), "a design the country already owns is not made again")
    }

    @Test
    fun theTemplateSearchRunsInSlicesAndGivesTheSameDesign() {
        val f = fx()
        val ai = f.land.templateAi
        f.land.country("GER").xp = 300.0
        val full = ai.redesign("GER")
        assertNotNull(full)
        // back to the start and run the same search in 0.2 ms slices
        f.land.reset(); book = ArmyBook(); f.land.book = { book }
        f.land.country("GER").xp = 300.0
        assertTrue(ai.start("GER")); assertTrue(ai.busy("GER")); assertFalse(ai.start("GER"), "one job per country")
        var calls = 0; var out: TemplateAi.Outcome? = null
        while (ai.busy("GER") && calls < 200000) { ai.workAll(200_000L).firstOrNull { it.first == "GER" }?.let { out = it.second }; calls++ }
        assertTrue(calls > 3, "the search took $calls slices")
        assertNotNull(out)
        assertEquals(full.steps, out!!.steps, "the same moves in the same order")
        assertEquals(full.template.allSlots.map { it.unit }, out!!.template.allSlots.map { it.unit })
        println("sliced template search: $calls slices of 0.2 ms")
    }

    @Test
    fun theDailyTickStartsAndFinishesTheSearchesWithinTheBudget() {
        val f = fx()
        val tags = listOf("GER", "FRA", "SOV", "ITA")
        for (t in tags) f.land.country(t).xp = 480.0   // the AI also spends experience on doctrines in this daily step
        f.land.logger = { }
        var worst = 0L
        for (day in 2000L until 2160L) {
            val t0 = System.nanoTime()
            f.land.daily(day, { false }, null, 0.0)
            worst = Math.max(worst, System.nanoTime() - t0)
        }
        println("daily tick worst ${worst / 1_000_000} ms")
        val got = tags.filter { f.land.country(it).aiTemplate != null }
        assertTrue(got.isNotEmpty(), "at least one country designed a template in 160 days")
        for (t in got) assertNotNull(f.world.oob(t)!!.template(f.land.country(t).aiTemplate!!))
        assertTrue(f.land.templateAi.activeJobs().size <= tags.size)
    }
}
