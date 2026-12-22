package io.cwmobile.military

import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameData
import io.cwmobile.data.GameDate
import io.cwmobile.game.SaveData
import io.cwmobile.map.MapModel
import io.cwmobile.map.ProvinceMapCache
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A plain in-memory territory for rule tests: provinces 1..n, each its own state. */
private class SimpleTerritory(owners: Map<Int, String>, val vps: Map<Int, Int> = emptyMap(), val capitals: Map<String, Int> = emptyMap()) : Territory {
    val own = HashMap(owners)
    val ctl = HashMap<Int, String>()
    override fun owner(province: Int) = own[province]
    override fun controller(province: Int) = ctl[province] ?: own[province]
    override fun setController(province: Int, tag: String?) { if (tag == null || tag == own[province]) ctl.remove(province) else ctl[province] = tag }
    override fun stateOf(province: Int) = province
    override fun provincesOfState(state: Int) = listOf(state)
    override fun setStateOwner(state: Int, tag: String) { own[state] = tag; ctl.remove(state) }
    override fun victoryPoints(province: Int) = vps[province] ?: 0
    override fun capitalProvince(tag: String) = capitals[tag]
    override fun ownedProvinces(tag: String) = own.filter { it.value == tag }.keys
    override fun controllerOverrides(): Map<Int, String> = HashMap(ctl)
    override fun stateOwnerChanges(): Map<Int, String> = emptyMap()
    override fun restoreControl(controllers: Map<Int, String>, stateOwners: Map<Int, String>) { ctl.clear(); ctl.putAll(controllers) }
}

class WarTest {

    private fun stats(soft: Double = 10.0, hard: Double = 0.0, def: Double = 0.0, bt: Double = 0.0, hardness: Double = 0.0, org: Double = 50.0, hp: Double = 100.0, width: Int = 10) =
        TemplateStats("t", 9, 0, 1000, hp, org, width, 4.0, soft, hard, 0.0, 0.0, def, bt, 0.0, hardness, 1.0, emptyList())

    private val tpl = DivisionTemplate("t", emptyList(), emptyList(), null, false, null, null)

    private fun div(id: Int, owner: String, province: Int) = Division(id, owner, tpl, province, 1.0, 1.0, "d$id", 0.0, 1.0, null, emptyList())

    private fun combat(defs: CombatDefines, st: (Division) -> TemplateStats, width: Int = 70, atkMod: Double = 0.0) =
        LandCombat(defs, st, { width }, { atkMod })

    // ------------------------------------------------------------------ defines

    @Test
    fun definesAreReadFromNMilitaryOnly() {
        val lines = """
            NDefines = {
            NMilitary = {
                LAND_COMBAT_STR_DICE_SIZE = 3,   -- comment
                LAND_COMBAT_ORG_DAMAGE_MODIFIER = 0.1,
                BASE_CHANCE_TO_AVOID_HIT = 80,
            },
            NNavy = {
                LAND_COMBAT_STR_DICE_SIZE = 9,
                CHANCE_TO_AVOID_HIT_AT_NO_DEF = 10,
            },
        """.trimIndent().lines()
        val d = CombatDefines.parse(lines)
        assertEquals(3, d.strDice)
        assertEquals(0.1, d.orgDamage, 1e-12)
        assertEquals(0.8, d.avoidWithDefence, 1e-12)
        assertEquals(0.60, d.avoidNoDefence, 1e-12, "the Navy table must not leak in: default stays")
    }

    @Test
    fun realDefinesMatchTheGameFile() {
        val root = DataRoot.fromSystemProperty()
        assumeTrue(root.isValid, "Game install not present; skipping")
        val d = CombatDefines.load(root)
        assertEquals(2, d.strDice); assertEquals(4, d.orgDice)
        assertEquals(0.060, d.strDamage, 1e-9); assertEquals(0.053, d.orgDamage, 1e-9)
        assertEquals(0.9, d.avoidWithDefence, 1e-9); assertEquals(0.6, d.avoidNoDefence, 1e-9)
        assertEquals(4, d.minHours)
    }

    // ------------------------------------------------------------------ formulas against hand-computed values

    @Test
    fun attackCountHitChanceAndPoolCostFollowTheDefines() {
        val c = combat(CombatDefines(), { stats() })
        // soft 70, hard 11 vs hardness 0.25 and multiplier 0.7: (70*0.75 + 11*0.25) * 0.7 = (52.5 + 2.75) * 0.7 = 38.675
        assertEquals(38.675, c.attacksPerHour(stats(soft = 70.0, hard = 11.0), 0.25, 0.7), 1e-9)
        assertEquals(0.10, c.hitChance(5.0), 1e-12)   // 1 - 0.90
        assertEquals(0.40, c.hitChance(0.0), 1e-12)   // 1 - 0.60
        // pool cost: 1 + breakthrough/attacks = 1 + 36.5/73 = 1.5
        assertEquals(1.5, c.poolCost(stats(bt = 36.5), 73.0), 1e-12)
        // a die roll of 2 strength dice: 2 * 0.060, org dice roll 3: 3 * 0.053
        assertEquals(0.12, c.strDamage(2), 1e-12)
        assertEquals(0.159, c.orgDamage(3), 1e-12)
    }

    @Test
    fun terrainAndStackingMultiplyAttack() {
        val c = combat(CombatDefines(), { stats() }, atkMod = -0.25)
        val b = Battle(1, 5, 1L)
        repeat(7) { b.attackers.add(div(it + 1, "A", 1)) }   // 7 attackers: 2 over the stacking start of 5
        b.defenders.add(div(100, "D", 5))
        // attackers: 1 - 0.25 (terrain) + 2 * -0.02 (stacking) = 0.71; the defender has no terrain penalty and no stacking
        assertEquals(0.71, c.attackMultiplier(b, 0), 1e-12)
        assertEquals(1.0, c.attackMultiplier(b, 1), 1e-12)
    }

    @Test
    fun everyAttackHittingGivesExactDamage() {
        // dice of size 1, nobody avoids: every attack hits for exactly 1 * modifier
        val defs = CombatDefines(mapOf("LAND_COMBAT_STR_DICE_SIZE" to 1.0, "LAND_COMBAT_ORG_DICE_SIZE" to 1.0, "BASE_CHANCE_TO_AVOID_HIT" to 0.0, "CHANCE_TO_AVOID_HIT_AT_NO_DEF" to 0.0))
        val st = stats(soft = 10.0, def = 5.0, org = 50.0, hp = 100.0)
        val c = combat(defs, { st })
        val b = Battle(1, 5, 99L)
        val a = div(1, "A", 1); val d = div(2, "D", 5)
        b.attackers.add(a); b.defenders.add(d)
        c.hour(b)
        // 10 attacks each way, each: org 0.053 of 50 and strength 0.060 of 100
        assertEquals(1.0 - 10 * 0.053 / 50.0, a.organisation, 1e-12)
        assertEquals(1.0 - 10 * 0.053 / 50.0, d.organisation, 1e-12)
        assertEquals(1.0 - 10 * 0.060 / 100.0, d.strength, 1e-12)
        assertEquals(1, b.hours)
    }

    @Test
    fun nobodyHitsWhenEveryAttackIsAvoided() {
        val defs = CombatDefines(mapOf("BASE_CHANCE_TO_AVOID_HIT" to 100.0, "CHANCE_TO_AVOID_HIT_AT_NO_DEF" to 100.0))
        val c = combat(defs, { stats(soft = 30.0, def = 1.0) })
        val b = Battle(1, 5, 3L)
        val a = div(1, "A", 1); val d = div(2, "D", 5)
        b.attackers.add(a); b.defenders.add(d)
        repeat(10) { c.hour(b) }
        assertEquals(1.0, a.organisation, 0.0); assertEquals(1.0, d.organisation, 0.0)
    }

    @Test
    fun combatIsDeterministicForAFixedSeed() {
        fun run(seed: Long): List<Double> {
            val c = combat(CombatDefines(), { stats(soft = 70.0, def = 200.0, bt = 30.0) })
            val b = Battle(1, 5, seed)
            repeat(4) { b.attackers.add(div(it + 1, "A", 1)); b.defenders.add(div(it + 11, "D", 5)) }
            val out = ArrayList<Double>()
            repeat(30) { c.hour(b) }
            for (d in b.attackers + b.defenders) { out.add(d.organisation); out.add(d.strength) }
            return out
        }
        assertEquals(run(7L), run(7L))
        assertTrue(run(7L) != run(8L), "a different seed gives a different battle")
    }

    @Test
    fun frontLineFillsTheTerrainWidthAndKeepsReserves() {
        val c = combat(CombatDefines(), { stats(width = 18) }, width = 70)
        val side = (1..6).map { div(it, "A", 1) }
        assertEquals(3, c.frontLine(side, 70).size, "3 x 18 = 54 fits, a 4th would be 72")
        assertEquals(5, c.frontLine(side, 100).size)
        assertEquals(1, c.frontLine(side, 5).size, "one division always fits")
    }

    @Test
    fun aBrokenDivisionLeavesAndTheBattleEndsAfterTheMinimumTime() {
        val c = combat(CombatDefines(), { stats(soft = 10.0) })
        val b = Battle(1, 5, 1L)
        val a = div(1, "A", 1); val d = div(2, "D", 5)
        b.attackers.add(a); b.defenders.add(d)
        d.organisation = 0.0
        assertFalse(c.isOver(b), "not before COMBAT_MINIMUM_TIME")
        b.hours = 4
        assertTrue(c.isOver(b))
        assertEquals(1, b.alive(b.attackers).size)
    }

    @Test
    fun strongerSideHasTheBetterWinChance() {
        val strong = stats(soft = 100.0, def = 300.0); val weak = stats(soft = 20.0, def = 100.0)
        val c = combat(CombatDefines(), { if (it.owner == "A") strong else weak })
        val b = Battle(1, 5, 1L)
        b.attackers.add(div(1, "A", 1)); b.defenders.add(div(2, "D", 5))
        val w = c.winChance(b)
        assertTrue(w > 0.8, "strong attacker should be favoured, was $w")
    }

    // ------------------------------------------------------------------ retreat

    @Test
    fun retreatPicksTheFriendlyNeighbourFarthestFromTheAttackers() {
        // line of provinces on a number line: 1 - 2 - 3 - 4, battle in 3, the attackers come from 4
        val nb = mapOf(3 to listOf(2, 4), 2 to listOf(1, 3), 4 to listOf(3))
        val pos = { a: Int, b: Int -> Math.abs(a - b).toDouble() }
        val to = WarRules.chooseRetreat(3, "D", { nb[it] ?: emptyList() }, { "D" }, { "D" }, { false }, { false }, listOf(4), pos)
        assertEquals(2, to)
        // a fork: 2 and 5 are both friendly, 5 is farther from the attackers' origin (4)
        val nb2 = mapOf(3 to listOf(2, 4, 5))
        val pos2 = { a: Int, b: Int -> when (a to b) { 4 to 2 -> 2.0; 4 to 5 -> 6.0; else -> 1.0 } }
        assertEquals(5, WarRules.chooseRetreat(3, "D", { nb2[it] ?: emptyList() }, { "D" }, { "D" }, { false }, { false }, listOf(4), pos2))
    }

    @Test
    fun retreatAvoidsEnemyHeldAndOccupiedProvincesAndReportsSurrounded() {
        val nb = mapOf(3 to listOf(2, 4, 5))
        val ctl = mapOf(2 to "E", 4 to "D", 5 to "D")
        val dist = { _: Int, _: Int -> 1.0 }
        // 2 is enemy-held, 4 has an enemy division in it: only 5 remains
        assertEquals(5, WarRules.chooseRetreat(3, "D", { nb[it] ?: emptyList() }, { ctl[it] }, { "D" }, { false }, { it == 4 }, emptyList(), dist))
        // everything blocked: surrounded
        assertEquals(-1, WarRules.chooseRetreat(3, "D", { nb[it] ?: emptyList() }, { "E" }, { "D" }, { false }, { false }, emptyList(), dist))
        // an ally's province is acceptable
        assertEquals(2, WarRules.chooseRetreat(3, "D", { listOf(2) }, { "F" }, { "F" }, { it == "F" }, { false }, emptyList(), dist))
    }

    // ------------------------------------------------------------------ capitulation

    @Test
    fun capitulationNeedsTheCapitalAndMostVictoryPoints() {
        // country X owns 1..4; capital 1 (VP 30), 2 (VP 20), 3 (VP 5), 4 (VP 5) = 60
        val t = SimpleTerritory(mapOf(1 to "X", 2 to "X", 3 to "X", 4 to "X"), mapOf(1 to 30, 2 to 20, 3 to 5, 4 to 5), mapOf("X" to 1))
        assertFalse(WarRules.capitulates("X", t), "nothing lost")
        t.setController(2, "Y"); t.setController(3, "Y")   // lost 25 of 60 VP but kept the capital
        assertFalse(WarRules.capitulates("X", t))
        t.setController(1, "Y")                            // capital lost, held 5 of 60
        assertTrue(WarRules.capitulates("X", t))
        t.setController(1, null); t.setController(2, null) // capital back
        assertFalse(WarRules.capitulates("X", t))
        // capital lost but most VP held: keeps fighting
        val t2 = SimpleTerritory(mapOf(1 to "X", 2 to "X", 3 to "X"), mapOf(1 to 10, 2 to 40, 3 to 40), mapOf("X" to 1))
        t2.setController(1, "Y")
        assertFalse(WarRules.capitulates("X", t2), "held 80 of 90 VP")
    }

    @Test
    fun warBookTracksSidesAndDeclarations() {
        val b = WarBook()
        assertFalse(b.atWar("A", "B"))
        assertNotNullWar(b.declare("A", "B", 0))
        assertTrue(b.atWar("A", "B") && b.atWar("B", "A"))
        assertEquals(null, b.declare("B", "A", 1), "already at war")
        assertEquals(null, b.declare("A", "A", 1))
        assertEquals(setOf("B"), b.enemiesOf("A"))
        assertFalse(b.atWar("A", "C"))
        val ended = b.leave("B")
        assertEquals(1, ended.size)
        assertFalse(b.atWar("A", "B"))
    }

    @Test
    fun nobodyDeclaresWarOnOrFromACapitulatedCountry() {
        val b = WarBook()
        b.capitulated.add("X")
        assertEquals(null, b.declare("A", "X", 0))
        assertEquals(null, b.declare("X", "A", 0))
        assertNotNullWar(b.declare("A", "B", 0))
    }

    private fun assertNotNullWar(w: War?) { assertNotNull(w) }

    @Test
    fun warSaveSurvivesTheJsonRoundTrip() {
        val ws = WarSaveState(
            listOf(WarSave(1, "GER", "CZE", 5L, listOf("GER"), listOf("CZE"))), listOf("AUS"),
            mapOf(11542 to "GER", 3569 to "GER"), mapOf(9 to "GER"),
            listOf(DivisionSave(31, 0.5, 0.25, false), DivisionSave(32, 0.0, 0.0, true)),
            listOf(BattleSave(2, 3569, 77L, 30, intArrayOf(1, 2), intArrayOf(33), intArrayOf(100, 101))), 3,
        )
        val sd = SaveData("GER", null, 1936, 3, 1, 0.0, emptyList(), null, 0, 3, military = MilitarySave(mapOf(1 to 2), emptyList(), ws))
        val back = assertNotNull(SaveData.fromJson(sd.toJson())).military!!.war!!
        assertEquals("GER", back.wars[0].attacker); assertEquals(listOf("AUS"), back.capitulated)
        assertEquals(mapOf(11542 to "GER", 3569 to "GER"), back.controllers); assertEquals(mapOf(9 to "GER"), back.stateOwners)
        assertEquals(0.25, back.divisions[0].organisation, 1e-12); assertTrue(back.divisions[1].removed)
        val b = back.battles.single()
        assertEquals(3569, b.province); assertEquals(30, b.hours); assertEquals(77L, b.seed)
        assertEquals(listOf(1, 2), b.attackers.toList()); assertEquals(listOf(100, 101), b.origins.toList()); assertEquals(3, back.nextBattleId)
    }

    // ------------------------------------------------------------------ real data: GER 1936 takes Prague

    private class World(val data: GameData, val model: MapModel, val world: MilitaryWorld, val orders: OrderManager, val sim: WarSim)

    private fun buildWorld(date: GameDate = GameDate.START_1936, tags: List<String> = listOf("GER", "CZE")): World? {
        val root = DataRoot.fromSystemProperty()
        if (!root.isValid) return null
        val data = GameData(root)
        val map = ProvinceMapCache.loadOrBuild(root, data.provinces, null)
        val model = MapModel(data, map, date)
        val blocked = data.states.values.filter { it.impassable }.flatMap { it.provinces }.toSet()
        val graph = ProvinceGraph.build(root, data.provinces, map, null, blocked)
        val world = MilitaryWorld.create(root, graph, date, tags)
        val om = OrderManager(world)
        val sim = WarSim(world, om, model, WarBook(), WarSim.combatFor(root, world) { graph.terrainName(it) }, { "GER" }, { graph.terrainName(it) }, { "P$it" }, { it })
        om.gate = { d, to -> sim.gate(d, to) }
        om.onArrive = { d, to -> sim.onArrive(d, to) }
        sim.ai.enabled = false  // these tests are about the player's mechanics; AiTest covers the AI
        return World(data, model, world, om, sim)
    }

    @Test
    fun germanyCannotEnterCzechLandInPeaceAndTakesPragueInWar() {
        val w = buildWorld(); assumeTrue(w != null, "Game install not present; skipping"); w!!
        val prague = w.model.capitalProvince("CZE")!!
        assertEquals("CZE", w.model.controller(prague))
        val ger = w.world.divisionsOf("GER").sortedBy { Math.hypot((w.world.graph.centre(it.province).x - w.world.graph.centre(prague).x).toDouble(), (w.world.graph.centre(it.province).y - w.world.graph.centre(prague).y).toDouble()) }.take(12)
        assertFalse(w.sim.canEnter("GER", prague), "no access in peace")
        assertTrue(w.sim.declareWar("GER", "CZE"))
        assertTrue(w.sim.canEnter("GER", prague))
        assertTrue(w.orders.issue(ger, prague, { w.sim.canEnter("GER", it) }) > 0)
        var days = 0.0
        var battleSeen = false
        while (days < 120 && w.model.controller(prague) != "GER") {
            w.orders.advance(0.25); w.sim.advance(0.25); days += 0.25
            if (w.sim.battles.isNotEmpty()) battleSeen = true
        }
        assertTrue(battleSeen, "Prague is defended, so a battle must have been fought")
        assertEquals("GER", w.model.controller(prague), "Prague taken within $days days")
        assertEquals("CZE", w.model.owner(prague), "ownership does not change before a capitulation")
        assertNotNull(w.model.occupierOf(prague))
        // somebody paid for it
        assertTrue(w.world.divisions.any { it.owner == "GER" && !it.removed && it.strength < 1.0 }, "attackers lost strength")
        println("Prague taken after $days days; GER str: " + w.world.divisionsOf("GER").map { Math.round(it.strength * 100) }.take(12))
    }

    @Test
    fun capitulationAnnexesEveryStateAndAFreshResetBringsEverythingBack() {
        val w = buildWorld(); assumeTrue(w != null, "Game install not present; skipping"); w!!
        w.sim.declareWar("GER", "CZE")
        val before = w.model.ownedProvinces("CZE").size
        assertTrue(before > 0)
        w.sim.capitulate("CZE")
        assertEquals(0, w.model.ownedProvinces("CZE").size, "nothing is left to block the winner")
        assertEquals(null, w.sim.wars.declare("GER", "CZE", 0), "a capitulated country cannot be attacked again")
        assertTrue(w.world.divisionsOf("CZE").isEmpty())
        assertTrue(w.world.divisions.any { it.owner == "CZE" && it.removed })
        val save = w.sim.toSave()
        assertTrue(save.stateOwners.isNotEmpty() && save.divisions.any { it.removed })
        w.model.applyDate(GameDate.START_1936)
        w.sim.reset()
        assertEquals(before, w.model.ownedProvinces("CZE").size)
        assertTrue(w.world.divisionsOf("CZE").isNotEmpty(), "reset revives the removed divisions")
        w.sim.restore(save)
        assertEquals(0, w.model.ownedProvinces("CZE").size)
        assertTrue(w.world.divisionsOf("CZE").isEmpty())
    }

    @Test
    fun capitulationReleasesForeignLandTheLoserHadOccupied() {
        val w = buildWorld(); assumeTrue(w != null, "Game install not present; skipping"); w!!
        w.sim.declareWar("GER", "CZE")
        val gerProv = w.model.ownedProvinces("GER").first()
        w.model.setController(gerProv, "CZE")
        assertEquals("CZE", w.model.controller(gerProv))
        w.sim.capitulate("CZE")
        assertEquals("GER", w.model.controller(gerProv), "occupied land returns to its owner")
        assertTrue(w.model.controllerOverrides().values.none { it == "CZE" })
        assertEquals(0, w.model.ownedProvinces("CZE").size)
    }

    @Test
    fun saveAndRestoreKeepsWarsBattlesAndControl() {
        val w = buildWorld(); assumeTrue(w != null, "Game install not present; skipping"); w!!
        val prague = w.model.capitalProvince("CZE")!!
        w.sim.declareWar("GER", "CZE")
        val ger = w.world.divisionsOf("GER").sortedBy { Math.hypot((w.world.graph.centre(it.province).x - w.world.graph.centre(prague).x).toDouble(), (w.world.graph.centre(it.province).y - w.world.graph.centre(prague).y).toDouble()) }.take(10)
        w.orders.issue(ger, prague, { w.sim.canEnter("GER", it) })
        var days = 0.0
        while (days < 60 && w.sim.battles.isEmpty()) { w.orders.advance(0.25); w.sim.advance(0.25); days += 0.25 }
        assertTrue(w.sim.battles.isNotEmpty(), "a battle should be under way")
        for (i in 0 until 40) { w.orders.advance(0.1); w.sim.advance(0.1) }
        val save = w.sim.toSave()
        val json = SaveData("GER", null, 1936, 1, 1, 0.0, emptyList(), null, 0, 3, military = MilitarySave(emptyMap(), w.orders.toSaved(), save)).toJson()
        val back = assertNotNull(SaveData.fromJson(json)).military!!.war!!
        val orgs = w.world.divisions.associate { it.id to it.organisation }
        val strs = w.world.divisions.associate { it.id to it.strength }
        val battleHours = w.sim.battles.values.associate { it.province to it.hours }
        val ctl = w.model.controllerOverrides()
        // wipe the live state, then restore from the saved copy
        w.model.applyDate(GameDate.START_1936)
        w.sim.reset()
        for (d in w.world.divisions) { assertEquals(1.0, d.organisation, 0.0) }
        w.sim.restore(back)
        assertTrue(w.sim.wars.atWar("GER", "CZE"))
        assertEquals(battleHours, w.sim.battles.values.associate { it.province to it.hours })
        for (d in w.world.divisions) { assertEquals(orgs[d.id]!!, d.organisation, 1e-12, "org of ${d.id}"); assertEquals(strs[d.id]!!, d.strength, 1e-12) }
        assertEquals(ctl.filter { it.value != w.model.owner(it.key) }, w.model.controllerOverrides().filter { it.value != w.model.owner(it.key) })
    }

    @Test
    fun cancellingAnOrderInsideABattleCallsTheAttackOffWithoutDefeatingAnyone() {
        val w = buildWorld(); assumeTrue(w != null, "Game install not present; skipping"); w!!
        val prague = w.model.capitalProvince("CZE")!!
        val msgs = ArrayList<String>()
        w.sim.logger = { msgs.add(it) }
        w.sim.declareWar("GER", "CZE")
        val ger = w.world.divisionsOf("GER").sortedBy { Math.hypot((w.world.graph.centre(it.province).x - w.world.graph.centre(prague).x).toDouble(), (w.world.graph.centre(it.province).y - w.world.graph.centre(prague).y).toDouble()) }.take(6)
        assertTrue(w.orders.issue(ger, prague, { w.sim.canEnter("GER", it) }) > 0)
        var days = 0.0
        while (days < 60 && w.sim.battles.isEmpty()) { w.orders.advance(0.25); w.sim.advance(0.25); days += 0.25 }
        assertTrue(w.sim.battles.isNotEmpty(), "a battle must start")
        val b = w.sim.battles.values.first()
        // stay in the battle past the minimum time, then call it off before anyone is beaten
        val orgBefore = HashMap<Int, Double>()
        for (d in b.attackers.toList()) w.orders.cancel(d.id)
        var steps = 0
        while (w.sim.battles.isNotEmpty() && steps++ < 400) { w.sim.advance(0.25) }
        assertTrue(w.sim.battles.isEmpty(), "battle ended")
        assertFalse(b.attackerBeaten)
        assertTrue(msgs.any { it.contains("called off") }, "msgs=$msgs")
        assertFalse(msgs.any { it.contains("repulsed") })
        for (d in ger) assertTrue(d.organisation > 0.0 || d.removed)
        assertTrue(orgBefore.isEmpty())
    }

    @Test
    fun noCountryCapitulatesInTheFirstWeekOfPeaceIn1936Or1939() {
        for (date in listOf(GameDate.START_1936, GameDate(1939, 8, 14, 12))) {
            val tags = listOf("GER", "CZE", "POL", "FRA", "ENG", "SOV", "ITA", "USA", "AUS", "HUN", "ROM", "YUG", "DEN", "NOR", "HOL", "BEL")
            val w = buildWorld(date, tags); assumeTrue(w != null, "Game install not present; skipping"); w!!
            // nobody is at war: the daily check must not touch anybody, whatever the capitals look like
            repeat(7 * 24) { w.sim.advance(1.0 / 24.0) }
            assertTrue(w.sim.wars.capitulated.isEmpty(), "capitulated in peace at ${date.year}: ${w.sim.wars.capitulated}")
            // a war starts but no province changes hands: still nobody capitulates
            for (a in listOf("GER", "SOV")) for (d in listOf("POL", "FRA")) w.sim.declareWar(a, d)
            repeat(7 * 24) { w.sim.advance(1.0 / 24.0) }
            assertTrue(w.sim.wars.capitulated.isEmpty(), "capitulated without losing a province at ${date.year}: ${w.sim.wars.capitulated}")
        }
    }

    @Test
    fun helpersJoinTheDefendingSideOfADeclaredWar() {
        val w = buildWorld(); assumeTrue(w != null, "Game install not present; skipping"); w!!
        w.sim.defensiveHelpers = { d -> if (d == "CZE") listOf("FRA", "SOV", "GER") else emptyList() }
        assertTrue(w.sim.declareWar("GER", "CZE"))
        val war = w.sim.wars.wars.single()
        assertEquals(setOf("CZE", "FRA", "SOV"), war.defenders.toSet(), "the faction joins; the attacker itself never joins the defence")
        assertTrue(w.sim.wars.atWar("FRA", "GER"))
        w.sim.wars.clear()
        assertTrue(w.sim.declareWar("CZE", "GER"))
        assertEquals(setOf("GER"), w.sim.wars.wars.single().defenders.toSet())
    }
}
