package io.cwmobile.military

import io.cwmobile.data.DataRoot
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Doctrines, experience, combat, commanders, the designer and saves of the land systems, on the real data (skipped when the install is absent). */
class LandSystemsMoreTest {
    private val root = DataRoot.fromSystemProperty()

    private fun fx(): LandSystemsTest.Fx {
        assumeTrue(root.isValid, "Game install not present; skipping")
        val f = LandSystemsTest.shared!!
        f.land.reset(); f.techs.clear(); f.land.triggerOk = { _, _ -> true }; f.land.book = { null }
        for (d in f.world.divisions) if (d.removed) f.world.revive(d)
        for (d in f.world.divisions) { d.strength = 1.0; d.organisation = 1.0 }
        return f
    }

    private fun div(f: LandSystemsTest.Fx, tag: String, template: String) = f.world.divisionsOf(tag).first { it.template.name == template }

    // ------------------------------------------------------------------ doctrines

    @Test
    fun landDoctrinesLoadAndStartFromHistory() {
        val f = fx()
        val dd = f.land.doctrines
        assertEquals(setOf("new_mobile_warfare", "superior_firepower", "grand_battleplan", "mass_assault"), dd.grand.keys)
        assertEquals(setOf("infantry", "combat_support", "armor", "operations"), dd.tracks.keys)
        assertTrue(dd.subs.size > 20, "subs ${dd.subs.size}")
        assertEquals("new_mobile_warfare", f.land.country("GER").doctrine.grand)
        assertEquals("grand_battleplan", f.land.country("FRA").doctrine.grand)
        assertTrue(f.land.country("GER").doctrine.picks.isEmpty(), "no sub-doctrines in 1936")
        val g = dd.grand["new_mobile_warfare"]!!
        assertEquals(4, g.milestones.size)
        assertEquals(100, g.xpCost)
        assertTrue(g.mods.any { it.key == "army_speed_factor" && Math.abs(it.value - 0.10) < 1e-9 }, "grand doctrine country modifier")
    }

    @Test
    fun pickingASubDoctrineCostsExperienceAndChangesDivisionStats() {
        val f = fx()
        val d = div(f, "GER", "Infanterie-Division")
        val before = f.land.statsOf(d)
        assertEquals(4.0 * 1.10, before.speedKmh, 1e-9, "the grand doctrine's army_speed_factor applies from the start")
        assertEquals("Needs 100 army experience", f.land.pickSub("GER", "infantry", "mobile_infantry"))
        f.land.addXp("GER", 150.0)
        assertEquals(null, f.land.pickSub("GER", "infantry", "mobile_infantry"))
        assertEquals(50.0, f.land.country("GER").xp, 1e-9)
        val after = f.land.statsOf(d)
        // mobile_infantry: category_all_infantry breakthrough +10%; the grand doctrine gives army_speed_factor to the whole country
        assertTrue(after.breakthrough > before.breakthrough * 1.05, "breakthrough ${before.breakthrough} -> ${after.breakthrough}")
        assertEquals(before.speedKmh, after.speedKmh, 1e-9)
        assertEquals("Already active", f.land.pickSub("GER", "infantry", "mobile_infantry"))
    }

    @Test
    fun masteryUnlocksRewardsAndMilestones() {
        val f = fx()
        f.land.addXp("GER", 100.0)
        f.land.pickSub("GER", "infantry", "mobile_infantry")
        val lc = f.land.country("GER")
        val sub = f.land.doctrines.subs["mobile_infantry"]!!
        assertEquals(0, lc.doctrine.unlocked(f.land.doctrines, "infantry"))
        repeat(10) { f.land.daily(it.toLong() + 1, { true }) }
        val gathered = lc.doctrine.picks["infantry"]!!.mastery
        assertTrue(gathered > 0.0 && gathered <= 10 * f.land.doctrines.maxMonthlyMastery / 30.0 + 1e-9, "mastery $gathered")
        lc.doctrine.picks["infantry"]!!.mastery = 250.0
        assertEquals(2, lc.doctrine.unlocked(f.land.doctrines, "infantry"))
        val n2 = lc.doctrine.mods(f.land.doctrines).size
        lc.doctrine.picks["infantry"]!!.mastery = 100.0 * sub.rewards.size
        assertTrue(lc.doctrine.trackDone(f.land.doctrines, "infantry"))
        assertTrue(lc.doctrine.mods(f.land.doctrines).size > n2, "rewards and the milestone add modifiers")
    }

    // ------------------------------------------------------------------ experience and combat

    @Test
    fun experienceLevelsFollowTheDefines() {
        val f = fx()
        assertEquals(listOf(0.1, 0.3, 0.75, 0.9), f.land.ld.expLevels)
        assertEquals(0, f.land.levelOf(0.05)); assertEquals(1, f.land.levelOf(0.1)); assertEquals(2, f.land.levelOf(0.3)); assertEquals(4, f.land.levelOf(0.95))
        assertEquals("Regular", f.land.levelName(2))
    }

    @Test
    fun piercingThresholdsFollowTheDefinesAndArmourOutclasses() {
        val f = fx()
        val c = WarSim.combatFor(root, f.world) { null }
        c.landOf = { f.land }
        val inf = f.land.statsOf(div(f, "GER", "Infanterie-Division"))
        val pz = f.land.statsOf(div(f, "GER", "Panzer-Division"))
        assertEquals(1.0, c.pierceFactor(pz, inf), 1e-9, "no armour: full damage")
        val ratio = inf.piercing / pz.armor
        assertTrue(ratio < 0.5, "rifles ($ratio) cannot hurt tank armour")
        assertEquals(0.5, c.pierceFactor(inf, pz), 1e-9, "last threshold: 50 percent")
        assertTrue(c.outclasses(pz, inf) && !c.outclasses(inf, pz))
        // the thresholds of the install: ratio >= 1 -> 1.0, >= 0.75 -> 0.8, >= 0.5 -> 0.65
        val strong = pz.copy(piercing = pz.armor * 1.2); val mid = pz.copy(piercing = pz.armor * 0.8); val weak = pz.copy(piercing = pz.armor * 0.55)
        assertEquals(1.0, c.pierceFactor(strong, pz), 1e-9); assertEquals(0.8, c.pierceFactor(mid, pz), 1e-9); assertEquals(0.65, c.pierceFactor(weak, pz), 1e-9)
    }

    @Test
    fun battleHoursGiveExperienceArmyExperienceAndCasualties() {
        val f = fx()
        val c = WarSim.combatFor(root, f.world) { null }
        c.landOf = { f.land }
        val a = div(f, "GER", "Panzer-Division"); val d = f.world.divisionsOf("ITA").first()
        val b = Battle(1, d.province, 77L)
        b.attackers.add(a); b.defenders.add(d)
        val xp0 = a.experience; val army0 = f.land.country("GER").xp
        var hours = 0
        while (hours < 30 && !c.isOver(b)) {
            val res = c.hour(b)
            f.land.onCombatHour(res.fought, res.casualties)
            hours++
        }
        assertTrue(hours > 5)
        assertEquals(xp0 + hours * f.land.ld.expPerCombatHour, a.experience, 1e-9)
        assertEquals(hours, a.combatHours)
        assertTrue(a.casualties + d.casualties > 0.0, "men were lost")
        val gained = f.land.country("GER").xp - army0
        assertTrue(gained > 0.0 && gained <= f.land.ld.fieldExpMaxPerDay + 1e-9, "army experience $gained")
    }

    @Test
    fun armourMakesAHugeDifferenceInBattle() {
        val f = fx()
        val pz = div(f, "GER", "Panzer-Division")
        val inf = f.world.divisionsOf("ITA").first { it.template.regiments.any { r -> r.unit == "infantry" } }
        fun fight(att: Division, def: Division, withLand: Boolean): Pair<Double, Double> {
            att.strength = 1.0; att.organisation = 1.0; def.strength = 1.0; def.organisation = 1.0
            val b = Battle(5, def.province, 5L); b.attackers.add(att); b.defenders.add(def)
            val cc = WarSim.combatFor(root, f.world) { null }
            cc.landOf = if (withLand) ({ f.land }) else ({ null })
            repeat(3) { cc.hour(b) }
            return (1.0 - att.organisation) to (1.0 - def.organisation)
        }
        val (attLoss, defLoss) = fight(pz, inf, true)
        val (attLoss0, defLoss0) = fight(pz, inf, false)
        println("tank attack: tanks lost org $attLoss, infantry $defLoss | without armour rules: $attLoss0, $defLoss0")
        assertTrue(defLoss > defLoss0, "armour rules hurt the defender more")
        assertTrue(attLoss < defLoss / 5, "the tanks lose far less organisation than the infantry they attack")
    }

    // ------------------------------------------------------------------ commanders

    @Test
    fun commandersLoadWithSkillsAndVisibility() {
        val f = fx()
        val cd = f.land.commanders
        assertTrue(cd.characters.size > 200, "characters ${cd.characters.size}")
        val rommel = cd.characters["GER_erwin_rommel"]!!
        assertEquals("corps_commander", rommel.role)
        assertEquals(listOf(5, 3, 3, 2), listOf(rommel.attack, rommel.defense, rommel.planning, rommel.logistics))
        assertEquals(4, rommel.skill)
        assertNotNull(rommel.visible, "Rommel is hidden until a focus is done")
        assertEquals("GFX_portrait_GER_erwin_rommel", rommel.portraitLarge)
        assertEquals(0.125, cd.skills.offence("corps_commander", 5), 1e-9)
        assertEquals(0.075, cd.skills.defence("corps_commander", 3), 1e-9)
        f.land.triggerOk = { _, b -> b == null }  // only commanders without a visible condition
        val ger = f.land.commandersOf("GER")
        assertTrue(ger.any { it.id == "GER_gerd_von_rundstedt" }, "Rundstedt is there from the start")
        assertTrue(ger.none { it.id == "GER_erwin_rommel" }, "Rommel is not visible in 1936")
        f.land.triggerOk = { _, _ -> true }
        f.land.loadCommanders(f.land.country("GER"))
        assertTrue(f.land.commandersOf("GER").any { it.id == "GER_erwin_rommel" })
    }

    @Test
    fun aCommanderAddsAttackAndDefenceToItsArmyAndGainsLevels() {
        val f = fx()
        val book = ArmyBook()
        f.land.book = { book }
        val divs = f.world.divisionsOf("GER").take(5)
        val army = book.create("GER", divs.map { it.id })!!
        val cmd = f.land.commandersOf("GER").first { it.id == "GER_erwin_rommel" }
        val levelOnly = 0.03 * f.land.levelOf(divs[0].experience)
        assertEquals(levelOnly, f.land.bonusOf(divs[0]).attack, 1e-9, "no commander yet: only the experience level")
        f.land.assign(army, cmd)
        assertEquals(cmd.id, army.leader)
        val b = f.land.bonusOf(divs[0])
        val exp = f.land.commanders.skills.offence("corps_commander", f.land.skill(cmd, 0))
        assertEquals(exp + levelOnly, b.attack, 1e-9)
        assertTrue(b.attack > 0.1 && b.defence > 0.05, "attack ${b.attack} defence ${b.defence}")
        assertEquals(cmd.id, b.commander?.id)
        val army2 = book.create("GER", listOf(f.world.divisionsOf("GER")[6].id))!!
        f.land.assign(army2, cmd)
        assertEquals(null, army.leader); assertEquals(cmd.id, army2.leader)
        val lvl = cmd.level; val pts = cmd.attack + cmd.defense + cmd.planning + cmd.logistics
        f.land.giveCommanderXp(cmd, f.land.commanders.skills.costOfLevel("corps_commander", lvl + 1) + 1.0)
        assertEquals(lvl + 1, cmd.level)
        assertEquals(pts + f.land.ld.commanderLevelUpStats, cmd.attack + cmd.defense + cmd.planning + cmd.logistics)
    }

    @Test
    fun aCommanderMakesItsDivisionsFightBetter() {
        val f = fx()
        val book = ArmyBook(); f.land.book = { book }
        val a = div(f, "GER", "Panzer-Division"); val d = f.world.divisionsOf("ITA").first { it.template.regiments.any { r -> r.unit == "infantry" } }
        val army = book.create("GER", listOf(a.id))!!
        fun fight(): Double {
            a.strength = 1.0; a.organisation = 1.0; d.strength = 1.0; d.organisation = 1.0
            val b = Battle(9, d.province, 9L); b.attackers.add(a); b.defenders.add(d)
            val cc = WarSim.combatFor(root, f.world) { null }
            cc.landOf = { f.land }
            repeat(10) { cc.hour(b) }
            return 1.0 - d.organisation
        }
        val without = fight()
        f.land.assign(army, f.land.commandersOf("GER").first { it.id == "GER_erwin_rommel" })
        val with = fight()
        assertTrue(with >= without, "attack skill 5 gives +12.5 percent attack: org lost $without -> $with")
    }

    @Test
    fun theAiGivesFreeArmiesTheirBestCommanders() {
        val f = fx()
        val book = ArmyBook()
        f.land.book = { book }
        for (i in 0 until 3) book.create("GER", listOf(f.world.divisionsOf("GER")[i].id))
        f.land.autoAssign("GER")
        val leaders = book.of("GER").mapNotNull { it.leader }
        assertEquals(3, leaders.size); assertEquals(3, leaders.toSet().size, "each commander leads one army")
    }

    // ------------------------------------------------------------------ designer

    @Test
    fun startingTemplatesAreValidInTheDesigner() {
        val f = fx()
        val ds = DivisionDesigner(f.land)
        var n = 0; val bad = ArrayList<String>()
        for (tag in listOf("GER", "FRA", "SOV", "ITA")) for (t in f.world.oob(tag)!!.templates) {
            val d = DesignDraft(t.name)
            for (s in t.regiments.sortedWith(compareBy({ it.x }, { it.y }))) ds.place(tag, d, SlotKind.REGIMENT, s.x, s.y, s.unit)?.let { bad.add("$tag ${t.name} ${s.unit}@${s.x},${s.y}: $it") }
            for (s in t.regimentalSupport) ds.place(tag, d, SlotKind.REGIMENTAL_SUPPORT, s.x, 0, s.unit)?.let { bad.add("$tag ${t.name} ${s.unit} regsup: $it") }
            for (s in t.support.sortedBy { it.y }) ds.place(tag, d, SlotKind.SUPPORT, 0, s.y, s.unit)?.let { bad.add("$tag ${t.name} ${s.unit} support: $it") }
            n++
        }
        assertTrue(n > 20)
        println("designer accepts $n templates, rejects ${bad.size}: ${bad.take(8)}")
        assertTrue(bad.size <= n / 10, "templates the designer rejects (${bad.size} of $n): " + bad.take(8))
    }

    @Test
    fun designerLimitsComeFromTheDefines() {
        val f = fx()
        val ld = f.land.ld
        assertEquals(5, ld.maxBrigadeWidth); assertEquals(5, ld.maxBrigadeHeight); assertEquals(1, ld.maxSupportWidth); assertEquals(5, ld.maxSupportHeight)
        assertEquals(5, ld.maxRegSupportWidth); assertEquals(listOf(3.0), ld.regSupportRequired)
        assertEquals(20.0, ld.columnCost, 1e-9); assertEquals(5.0, ld.columnChangeCost, 1e-9); assertEquals(10.0, ld.supportSlotCost, 1e-9)
        val ds = DivisionDesigner(f.land)
        val d = DesignDraft("T")
        assertEquals(null, ds.place("GER", d, SlotKind.REGIMENT, 0, 0, "infantry"))
        assertEquals("Fill the column from the top", ds.place("GER", d, SlotKind.REGIMENT, 0, 2, "infantry"))
        assertEquals("Fill the columns from the left", ds.place("GER", d, SlotKind.REGIMENT, 2, 0, "infantry"))
        assertTrue(ds.place("GER", d, SlotKind.REGIMENT, 0, 1, "light_armor")!!.startsWith("A column holds one kind"))
        assertEquals("Outside the grid", ds.place("GER", d, SlotKind.REGIMENT, 5, 0, "infantry"))
        assertEquals("Does not fit this slot", ds.place("GER", d, SlotKind.REGIMENT, 0, 1, "engineer"))
        assertEquals(null, ds.place("GER", d, SlotKind.REGIMENT, 0, 1, "infantry"))
        assertTrue(ds.place("GER", d, SlotKind.REGIMENTAL_SUPPORT, 0, 0, "field_guns")!!.startsWith("Needs 3"))
        ds.place("GER", d, SlotKind.REGIMENT, 0, 2, "infantry")
        assertEquals(null, ds.place("GER", d, SlotKind.REGIMENTAL_SUPPORT, 0, 0, "field_guns"))
        assertEquals(null, ds.place("GER", d, SlotKind.SUPPORT, 0, 0, "engineer"))
        assertEquals("Fill the support slots from the top", ds.place("GER", d, SlotKind.SUPPORT, 0, 3, "artillery"))
        assertEquals("Outside the grid", ds.place("GER", d, SlotKind.SUPPORT, 1, 1, "artillery"))
        assertEquals("Not researched", ds.place("GER", d, SlotKind.REGIMENT, 1, 0, "marine"))
        ds.clear(d, SlotKind.REGIMENT, 0, 0)
        assertEquals(2, d.columnSize(0)); assertTrue(d.regimentalSupport.isEmpty(), "regimental support goes with the battalions it needs")
    }

    @Test
    fun savingATemplateCostsExperienceAndSwitchesItsDivisions() {
        val f = fx()
        val ds = DivisionDesigner(f.land)
        val tpl = f.world.oob("GER")!!.template("Infanterie-Division")!!
        val dv = div(f, "GER", "Infanterie-Division")
        val draft = ds.draftOf(tpl)
        assertEquals(0.0, ds.xpCost(tpl, draft), 1e-9, "unchanged")
        draft.name = "Infanterie-Division (Test)"
        for (y in 0..2) draft.regiments.remove(0 to y)
        for (y in 0..2) assertEquals(null, ds.place("GER", draft, SlotKind.REGIMENT, 0, y, "motorized"))
        assertEquals(5.0, ds.xpCost(tpl, draft), 1e-9)
        assertEquals(null, ds.place("GER", draft, SlotKind.SUPPORT, 0, 2, "recon"))
        assertEquals(15.0, ds.xpCost(tpl, draft), 1e-9)
        val before = f.land.statsOf(dv)
        val r1 = ds.save("GER", draft, "Infanterie-Division")
        assertTrue(r1.error!!.startsWith("Needs 15 army experience"), r1.error)
        f.land.addXp("GER", 20.0)
        val r2 = ds.save("GER", draft, "Infanterie-Division")
        assertEquals(null, r2.error)
        assertEquals(5.0, f.land.country("GER").xp, 1e-9)
        assertEquals(r2.template, f.world.oob("GER")!!.template("Infanterie-Division (Test)"))
        assertEquals(null, f.world.oob("GER")!!.template("Infanterie-Division"), "renamed: the old name is gone")
        assertTrue(f.land.country("GER").deletedTemplates.contains("Infanterie-Division"))
        assertSame(r2.template, dv.template, "its divisions switch to the new template")
        val after = f.land.statsOf(dv)
        assertTrue(after.speedKmh >= before.speedKmh && after.icCost > before.icCost, "motorized costs more: ${before.icCost} -> ${after.icCost}")
        assertEquals(0.5, dv.organisation, 1e-9, "a changed division loses half its organisation")
        draft.name = "Panzer-Division"
        assertEquals("A template with that name exists", ds.save("GER", draft, "Infanterie-Division (Test)").error)
        assertEquals("Divisions use this template", ds.delete("GER", "Infanterie-Division (Test)"))
        val spare = ds.draftOf(f.world.oob("GER")!!.template("Panzer-Division")!!); spare.name = "Spare"
        f.land.addXp("GER", 100.0)
        assertEquals(null, ds.save("GER", spare, null).error)
        assertEquals(null, ds.delete("GER", "Spare"))
        assertEquals(null, f.world.oob("GER")!!.template("Spare"))
        assertEquals("Panzer-Division 2", ds.uniqueName("GER", "Panzer-Division"))
    }

    // ------------------------------------------------------------------ save and load

    @Test
    fun landStateSurvivesAJsonSaveAndLoad() {
        val f = fx()
        val ds = DivisionDesigner(f.land)
        val book = ArmyBook(); f.land.book = { book }
        f.land.addXp("GER", 300.0)
        assertEquals(null, f.land.pickSub("GER", "infantry", "mobile_infantry"))
        f.land.country("GER").doctrine.picks["infantry"]!!.mastery = 123.0
        val draft = ds.draftOf(f.world.oob("GER")!!.template("Infanterie-Division")!!); draft.name = "Saved design"
        assertEquals(null, ds.place("GER", draft, SlotKind.SUPPORT, 0, 2, "recon"))
        assertEquals(null, ds.save("GER", draft, null).error)
        val xpAfter = f.land.country("GER").xp
        val dv = div(f, "GER", "Panzer-Division")
        dv.experience = 0.42; dv.casualties = 321.0; dv.combatHours = 77
        f.land.loadoutOf(dv).add("light_tank_chassis", "light_tank_chassis_2", 0.3, 0.7)
        val army = book.create("GER", listOf(dv.id))!!
        val cmd = f.land.commandersOf("GER").first { it.id == "GER_gerd_von_rundstedt" }
        f.land.assign(army, cmd)
        f.land.giveCommanderXp(cmd, 500.0)
        val lvl = cmd.level; val xp = cmd.xp
        val save = f.land.toSave()
        val json = io.cwmobile.game.SaveData("GER", null, 1936, 3, 1, 0.0, emptyList(), null, 0, 1, military = MilitarySave(emptyMap(), emptyList(), null, null, save)).toJson()
        val back = io.cwmobile.game.SaveData.fromJson(json)!!.military!!.land!!
        f.land.reset()
        assertEquals(null, f.world.oob("GER")!!.template("Saved design"))
        assertEquals(0, f.land.country("GER").doctrine.picks.size)
        f.land.restoreTemplates(back)
        assertNotNull(f.world.oob("GER")!!.template("Saved design"))
        f.land.restoreState(back)
        val lc = f.land.country("GER")
        assertEquals(xpAfter, lc.xp, 1e-9)
        assertEquals("mobile_infantry", lc.doctrine.picks["infantry"]!!.sub)
        assertEquals(123.0, lc.doctrine.picks["infantry"]!!.mastery, 1e-9)
        assertEquals(0.42, dv.experience, 1e-9); assertEquals(321.0, dv.casualties, 1e-9); assertEquals(77, dv.combatHours)
        val mix = f.land.loadoutOf(dv).shares["light_tank_chassis"]!!
        assertEquals(0.3, mix["light_tank_chassis_2"]!!, 1e-6)
        val c2 = lc.commanders[cmd.id]!!
        assertEquals(lvl, c2.level); assertEquals(xp, c2.xp, 1e-6); assertEquals(army.id, c2.army)
        assertTrue(save.countries.first { it.tag == "GER" }.templates.any { it.name == "Saved design" })
    }

    @Test
    fun oldSavesWithoutLandStateStillLoad() {
        val json = """{"version":1,"tag":"GER","bookmark":null,"year":1936,"month":3,"day":1,"politicalPower":10.0,"completed":[],"currentFocus":null,"focusDays":0,"speed":3,"military":{"moved":[],"orders":[]}}"""
        val s = io.cwmobile.game.SaveData.fromJson(json)
        assertNotNull(s)
        assertEquals(null, s.military!!.land)
        val f = fx()
        f.land.restoreTemplates(s.military!!.land); f.land.restoreState(s.military!!.land)
        assertTrue(f.land.country("GER").doctrine.grand != null)
    }

    @Test
    fun the1939StartCarriesSubDoctrinesAndMastery() {
        val f = fx()
        val date = io.cwmobile.data.GameDate(1939, 8, 14, 12)
        val st = f.data.countryStart("GER", date)!!
        val sd = StartDoctrines.of(st, date, f.land.doctrines)
        assertEquals("new_mobile_warfare", sd.grand)
        assertEquals(200.0, sd.subs["mobile_infantry"]!!, 1e-9)
        assertEquals(100.0, sd.subs["mission_type_tactics"]!!, 1e-9)
        assertEquals(150.0, sd.subs["mobile_recon_and_assault"]!!, 1e-9)
        // the air sub-doctrines of the same file are not land doctrines
        assertTrue("air_subdoctrine_dive_bombers" !in sd.subs)
        // and the techs of 1939 include the dated set_technology blocks
        val techs = io.cwmobile.data.Techs.researched(st, date)
        assertTrue(techs.size > 80, "GER 1939 techs ${techs.size}")
        val rec = CommanderDefs.recruited(st, date)
        assertTrue("GER_erwin_rommel" in rec && "GER_gerd_von_rundstedt" in rec, "recruited ${rec.size}")
    }

    @Test
    fun anArmyOnTheOffensivePlansAndItsAttackersHitHarder() {
        val f = fx()
        val book = ArmyBook(); f.land.book = { book }
        val divs = f.world.divisionsOf("GER").take(4)
        val army = book.create("GER", divs.map { it.id })!!
        val ld = f.land.ld
        f.land.planningDaily()
        assertEquals(0.0, army.planning, 1e-12, "an idle army does not plan")
        army.mode = ArmyMode.ATTACK
        repeat(5) { f.land.planningDaily() }
        assertEquals(5 * ld.planningGain, army.planning, 1e-9)
        val levelOnly = 0.03 * f.land.levelOf(divs[0].experience)
        assertEquals(levelOnly + army.planning, f.land.bonusOf(divs[0], attacking = true).attack, 1e-9, "attackers get the planning bonus")
        assertEquals(levelOnly, f.land.bonusOf(divs[0], attacking = false).attack, 1e-9, "defenders do not")
        repeat(40) { f.land.planningDaily() }
        assertEquals(ld.planningMax, army.planning, 1e-9, "capped at PLANNING_MAX")
        // a commander with planning skill raises the cap and the speed
        val cmd = f.land.commandersOf("GER").first { it.id == "GER_erich_von_manstein" }
        f.land.assign(army, cmd)
        repeat(40) { f.land.planningDaily() }
        val expectedCap = ld.planningMax + f.land.commanders.skills.maxPlanning(cmd.role, f.land.skill(cmd, 2))
        assertEquals(expectedCap, army.planning, 1e-9)
        army.mode = ArmyMode.DEFEND
        f.land.planningDaily()
        assertEquals(expectedCap - ld.planningDecay, army.planning, 1e-9)
    }
}

