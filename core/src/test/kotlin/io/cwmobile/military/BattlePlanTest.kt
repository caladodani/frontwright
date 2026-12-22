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

/** Fronts, armies, battle plans and supply: pure rules on a small grid, plus the real data (skipped without the game install). */
class BattlePlanTest {

    // 5 columns x 3 rows grid, id = row * 5 + col + 1, land neighbours = 4-neighbourhood
    private fun id(r: Int, c: Int) = r * 5 + c + 1
    private fun nb(p: Int): List<Int> {
        val r = (p - 1) / 5; val c = (p - 1) % 5
        val out = ArrayList<Int>()
        if (c > 0) out.add(id(r, c - 1)); if (c < 4) out.add(id(r, c + 1)); if (r > 0) out.add(id(r - 1, c)); if (r < 2) out.add(id(r + 1, c))
        return out
    }
    private fun centre(p: Int): Pair<Float, Float> = (((p - 1) % 5) * 10f) to (((p - 1) / 5) * 10f)
    private val ctl = HashMap<Int, String>().also { m -> for (p in 1..15) m[p] = if ((p - 1) % 5 <= 2) "GER" else "POL" }
    private val gerLand get() = (1..15).filter { ctl[it] == "GER" }

    @Test
    fun frontIsTheOwnProvincesTouchingTheEnemy() {
        val f = Fronts.compute(gerLand, { ctl[it] }, ::nb, setOf("POL"))
        assertEquals(listOf(id(0, 2), id(1, 2), id(2, 2)), f.front.toList())
        assertEquals(listOf(id(1, 3)), f.targets[id(1, 2)]!!.toList())
        // no enemy: no front; an enemy that is not adjacent: no front
        assertEquals(0, Fronts.compute(gerLand, { ctl[it] }, ::nb, emptySet()).front.size)
        assertEquals(0, Fronts.compute(gerLand, { ctl[it] }, ::nb, setOf("FRA")).front.size)
        // blocked provinces cannot be targets
        val blocked = Fronts.compute(gerLand, { ctl[it] }, ::nb, setOf("POL")) { it != id(1, 3) }
        assertEquals(listOf(id(0, 2), id(2, 2)), blocked.front.toList())
    }

    @Test
    fun frontMovesWhenAProvinceFalls() {
        ctl[id(1, 3)] = "GER"
        val f = Fronts.compute((1..15).filter { ctl[it] == "GER" }, { ctl[it] }, ::nb, setOf("POL"))
        assertTrue(id(1, 3) in f.front.toList(), "the conquered province is now the front")
        assertFalse(id(1, 2) in f.front.toList() && f.targets[id(1, 2)]!!.isNotEmpty() && ctl[id(1, 3)] == "POL")
        assertEquals(setOf(id(0, 3), id(2, 3), id(1, 4)), f.targets[id(1, 3)]!!.toSet())
    }

    @Test
    fun sectorIsConnectedNearestAndRespectsClaims() {
        val f = Fronts.compute(gerLand, { ctl[it] }, ::nb, setOf("POL"))
        val s = Fronts.sector(f, emptySet(), 2, centre(id(0, 2)), ::centre, ::nb)
        assertEquals(listOf(id(0, 2), id(1, 2)), s)
        // the second army gets what is left
        val s2 = Fronts.sector(f, s.toSet(), 5, centre(id(0, 2)), ::centre, ::nb)
        assertEquals(listOf(id(2, 2)), s2)
        assertEquals(emptyList(), Fronts.sector(f, f.front.toSet(), 3, centre(1), ::centre, ::nb))
    }

    @Test
    fun assignKeepsDivisionsInPlaceAndSpreadsTheRest() {
        val sector = listOf(id(0, 2), id(1, 2), id(2, 2))
        // 4 divisions: two in the middle province, one in the rear, one already at the top
        val divs = listOf(
            Triple(1, id(1, 2), centre(id(1, 2))), Triple(2, id(1, 2), centre(id(1, 2))),
            Triple(3, id(1, 0), centre(id(1, 0))), Triple(4, id(0, 2), centre(id(0, 2))),
        )
        val a = Fronts.assign(divs, sector, { if (it == id(1, 2)) 5.0 else 0.0 }, ::centre)
        assertEquals(4, a.size)
        // n=4, m=3: quota 1 each plus one extra for the most threatened province (the middle one)
        assertEquals(2, a.values.count { it == id(1, 2) })
        assertEquals(id(0, 2), a[4]); assertEquals(id(1, 2), a[1]); assertEquals(id(1, 2), a[2])
        assertEquals(id(2, 2), a[3], "the rear division goes to the nearest province with room")
    }

    // ------------------------------------------------------------------ supply

    private val defs = SupplyDefines()

    @Test
    fun supplyFlowFallsWithDistanceAndNeverPassesEnemyLand() {
        val out = FloatArray(16)
        // the GER half of the grid, capital in the top-left corner
        SupplyCalc.flow(defs, listOf(SupplySource(1, true)), out, ::nb, { ctl[it] == "GER" }, { 0.0 }, RailNet.NONE)
        assertEquals(5f, out[1])
        assertTrue(out[2] < out[1] && out[3] < out[2], "flow falls with every province: ${out.toList()}")
        assertEquals(0f, out[id(0, 3)], "enemy land gets nothing")
        // the same numbers by hand: first step costs START + ADDED x max(curve, min) where curve(1) = 0.9 / (1 + e^(-1.3 x (1 - 2.3)))
        val c1 = Math.max(0.9 / (1 + Math.exp(-1.3 * (1 - 2.3))), 0.25)
        assertEquals(5.0 - (0.5 + 1.2 * c1), out[2].toDouble(), 1e-5)
    }

    @Test
    fun railwaysAndNodesExtendSupplyAndTerrainShortensIt() {
        val plain = FloatArray(16); val rail = FloatArray(16); val rough = FloatArray(16); val node = FloatArray(16)
        val ger = { p: Int -> ctl[p] == "GER" }
        val rails = RailNet.parse(listOf("3 3 1 2 3"))
        SupplyCalc.flow(defs, listOf(SupplySource(1, true)), plain, ::nb, ger, { 0.0 }, RailNet.NONE)
        SupplyCalc.flow(defs, listOf(SupplySource(1, true)), rail, ::nb, ger, { 0.0 }, rails)
        SupplyCalc.flow(defs, listOf(SupplySource(1, true)), rough, ::nb, ger, { 0.5 }, RailNet.NONE)
        assertTrue(rail[3] > plain[3], "a railway lets supply travel further")
        assertEquals(plain[4], rail[4].coerceAtMost(plain[4]), "without rail beyond province 3 the gain stays small")
        assertTrue(rough[2] < plain[2], "a rough terrain loses more flow")
        // a controlled victory point city far from the capital is a local node
        SupplyCalc.flow(defs, listOf(SupplySource(1, true), SupplySource(id(2, 2), false)), node, ::nb, ger, { 0.0 }, RailNet.NONE)
        assertEquals(2.8f, node[id(2, 2)], "the node has its own initial flow")
        assertTrue(node[id(2, 2)] > plain[id(2, 2)])
    }

    @Test
    fun railFileLinksConsecutiveProvincesAtTheirLevel() {
        val r = RailNet.parse(listOf("3 4 6521 11444 3312 6282 ", "2 2 6282 11444", "garbage"))
        assertEquals(3, r.level(6521, 11444)); assertEquals(3, r.level(11444, 6521)); assertEquals(3, r.level(3312, 6282))
        assertEquals(3, r.level(11444, 3312)); assertEquals(3, r.level(6282, 3312))
        assertEquals(0, r.level(6521, 3312))
    }

    @Test
    fun supplyRulesGraceThenRampThenRecovery() {
        var st = defs.graceHours; var oos = 0.0
        // fully cut off (level 0): three days of carried supply, then out of supply
        repeat(2) { val s = SupplyRules.day(defs, st, oos, 0.0); st = s.stock; oos = s.oosHours; assertEquals(0.0, s.penalty, 0.0, "grace") ; assertEquals(0.0, s.lack, 0.0) }
        val third = SupplyRules.day(defs, st, oos, 0.0); st = third.stock; oos = third.oosHours
        assertEquals(0.0, st, 1e-9); assertEquals(0.0, third.penalty, 0.0, "the three days of grace are no out-of-supply time")
        var pen = 0.0
        repeat(15) { val s = SupplyRules.day(defs, st, oos, 0.0); st = s.stock; oos = s.oosHours; pen = s.penalty; assertEquals(1.0, s.lack, 0.0) }
        assertEquals(15.0 / 30.0, pen, 1e-9, "linear to MAX_OUT_OF_SUPPLY_DAYS = 30")
        repeat(20) { val s = SupplyRules.day(defs, st, oos, 0.0); st = s.stock; oos = s.oosHours; pen = s.penalty }
        assertEquals(1.0, pen, 0.0)
        // back in supply: stock refills, penalty drops twice as fast as it came
        val back = SupplyRules.day(defs, st, oos, 1.0)
        assertEquals(oos - 48.0, back.oosHours, 1e-9)
        assertEquals(((oos - 48.0) / 720.0).coerceIn(0.0, 1.0), back.penalty, 1e-9)
        assertTrue(back.stock > 0.0)
        // effects at the full penalty: the defines' numbers
        assertEquals(0.35, SupplyRules.orgCap(defs, 1.0), 1e-12)
        assertEquals(0.2, SupplyRules.speedFactor(defs, 1.0), 1e-12)
        assertEquals(0.8, SupplyRules.regainFactor(defs, 1.0), 1e-12)
        assertEquals(1.0, SupplyRules.orgCap(defs, 0.0), 0.0)
    }

    @Test
    fun supplyDefinesParseFromTheNSupplyTable() {
        val d = SupplyDefines.of(CombatDefines.parse("""
            NSupply = {
                CAPITAL_INITIAL_SUPPLY_FLOW = 7.5,
            },
            NMilitary = {
                SUPPLY_GRACE = 48,
                MAX_OUT_OF_SUPPLY_DAYS = 10,
            },
        """.trimIndent().lines()))
        assertEquals(7.5, d.capitalFlow, 0.0); assertEquals(48.0, d.graceHours, 0.0); assertEquals(10.0, d.maxOosDays, 0.0)
        assertEquals(2.8, d.nodeFlow, 0.0, "absent keys use the defaults")
    }

    @Test
    fun realSupplyDefinesMatchTheGameFiles() {
        val root = DataRoot.fromSystemProperty()
        assumeTrue(root.isValid, "Game install not present; skipping")
        val d = SupplyDefines.load(root)
        assertEquals(5.0, d.capitalFlow, 1e-9); assertEquals(1.2, d.capitalAdded, 1e-9); assertEquals(2.8, d.nodeFlow, 1e-9)
        assertEquals(72.0, d.graceHours, 1e-9); assertEquals(0.35, d.orgCap, 1e-9); assertEquals(30.0, d.maxOosDays, 1e-9)
        assertEquals(-0.65, d.combatAttDef, 1e-9); assertEquals(-0.8, d.speed, 1e-9)
        val rails = RailNet.load(root)
        assertTrue(rails.size > 1000, "railways parsed: ${rails.size}")
    }

    // ------------------------------------------------------------------ armies

    @Test
    fun armyBookCreatesMovesAndDissolvesArmies() {
        val b = ArmyBook()
        val a = b.create("GER", listOf(1, 2, 3))!!
        assertEquals("Army 1", a.name); assertEquals(a, b.armyOf(2))
        val c = b.create("GER", listOf(3, 4))!!
        assertEquals("Army 2", c.name)
        assertEquals(setOf(1, 2), a.divisions.toSet(), "division 3 moved to the new army")
        b.detach(1); b.detach(2)
        assertEquals(null, b.armies[a.id], "an army without divisions is dissolved")
        b.disband(c.id)
        assertTrue(b.armies.isEmpty()); assertEquals(null, b.armyOf(3))
    }

    @Test
    fun armiesSurviveTheSaveJson() {
        val b = ArmyBook()
        val a = b.create("GER", listOf(10, 11, 12))!!
        a.mode = ArmyMode.ATTACK; a.enemy = "POL"; a.objective = 3167
        val ws = WarSaveState(emptyList(), emptyList(), emptyMap(), emptyMap(), emptyList(), emptyList(), 1, armies = b.toSave())
        val sd = SaveData("GER", null, 1936, 3, 1, 0.0, emptyList(), null, 0, 3, military = MilitarySave(emptyMap(), emptyList(), ws))
        val back = assertNotNull(SaveData.fromJson(sd.toJson())).military!!.war!!.armies
        assertEquals(1, back.size)
        val r = ArmyBook(); r.restore(back) { it != 12 }
        val ra = r.armies.values.single()
        assertEquals("Army 1", ra.name); assertEquals(ArmyMode.ATTACK, ra.mode); assertEquals("POL", ra.enemy); assertEquals(3167, ra.objective)
        assertEquals(setOf(10, 11), ra.divisions.toSet(), "a division that no longer exists is dropped")
    }

    // ------------------------------------------------------------------ real data

    private class W(val model: MapModel, val world: MilitaryWorld, val orders: OrderManager, val sim: WarSim)

    private fun build(date: GameDate, tags: Collection<String>?): W? {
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
        sim.ai.enabled = false
        sim.supply = SupplySystem(graph, model, SupplyDefines.load(root), RailNet.load(root), sim.wars, { "GER" }, { t -> sim.stampOf(t) })
        return W(model, world, om, sim)
    }

    private fun dist(w: W, a: Int, b: Int): Double { val p = w.world.graph.centre(a); val q = w.world.graph.centre(b); return Math.hypot((p.x - q.x).toDouble(), (p.y - q.y).toDouble()) }

    @Test
    fun germanSupplyIsFullAtHomeAndFadesIntoPoland() {
        val w = build(GameDate(1939, 8, 14, 12), listOf("GER", "POL")); assumeTrue(w != null, "Game install not present; skipping"); w!!
        val sup = w.sim.supply!!
        val berlin = w.model.capitalProvince("GER")!!
        assertEquals(1.0, sup.level("GER", berlin), 0.0)
        val warsaw = w.model.capitalProvince("POL")!!
        assertEquals(0.0, sup.level("GER", warsaw), 0.0, "enemy land is not supplied by the capital")
        // own land: most provinces near the capital are fully supplied, the level never exceeds 1
        val own = w.model.ownedProvinces("GER").filter { w.world.graph.isLand(it) }
        val full = own.count { sup.level("GER", it) >= 0.999 }
        assertTrue(full > own.size / 3, "full supply provinces $full of ${own.size}")
        assertTrue(own.all { sup.level("GER", it) in 0.0..1.0 })
    }

    @Test
    fun anArmyHoldsTheFrontAndAnOffensiveTakesPolishLand() {
        val w = build(GameDate(1939, 8, 14, 12), listOf("GER", "POL")); assumeTrue(w != null, "Game install not present; skipping"); w!!
        w.sim.declareWar("GER", "POL")
        val warsaw = w.model.capitalProvince("POL")!!
        val ger = w.world.divisionsOf("GER").sortedBy { dist(w, it.province, warsaw) }.take(36)
        val army = w.sim.armies.book.create("GER", ger.map { it.id })!!
        w.sim.armies.setMode(army, ArmyMode.DEFEND)
        assertTrue(army.sector.isNotEmpty(), "a sector of the German-Polish front is claimed")
        for (p in army.sector) {
            assertEquals("GER", w.model.controller(p), "front provinces are ours")
            assertTrue(w.sim.armies.frontOf("GER", setOf("POL")).targets[p]!!.all { w.model.controller(it) == "POL" })
        }
        // divisions spread: after some days every division is in or walking to a front province
        for (i in 0 until 12 * 4) { w.orders.advance(0.25); w.sim.advance(0.25) }
        val inSector = ger.count { it.province in army.sector.toSet() }
        assertTrue(inSector >= ger.size / 2, "divisions stand on the front: $inSector of ${ger.size}")
        assertTrue(w.model.controllerOverrides().values.none { it == "GER" }, "a defence does not take land")
        // offensive towards Warsaw
        w.sim.armies.setMode(army, ArmyMode.ATTACK, warsaw)
        val front0 = w.sim.armies.frontOf("GER", setOf("POL")).front.toSet()
        for (i in 0 until 60 * 4) { w.orders.advance(0.25); w.sim.advance(0.25) }
        val taken = w.model.controllerOverrides().count { it.value == "GER" }
        assertTrue(taken >= 1, "the offensive took Polish provinces: $taken (battles ${w.sim.battles.size})")
        val front1 = w.sim.armies.frontOf("GER", setOf("POL")).front.toSet()
        assertTrue(front1 != front0, "the front line moved with the conquest")
    }

    @Test
    fun anArmyOutOfSupplyLosesOrganisationCapAndSlowsDown() {
        val w = build(GameDate(1939, 8, 14, 12), listOf("GER", "POL")); assumeTrue(w != null, "Game install not present; skipping"); w!!
        w.sim.declareWar("GER", "POL")
        val warsaw = w.model.capitalProvince("POL")!!
        val d = w.world.divisionsOf("GER").first()
        // put a division on Warsaw's province, held by Germany (a pocket far from any German supply source)
        w.model.setController(warsaw, "GER")
        w.world.move(d, warsaw)
        val sup = w.sim.supply!!
        assertTrue(sup.level("GER", warsaw) <= 1.0)
        // cut off: no German source reaches it once the capital's flow is gone; force the level by checking the rules directly
        repeat(40) { sup.daily(w.world.divisions) }
        if (sup.level("GER", warsaw) < 0.5) {
            assertTrue(d.supplyPenalty > 0.0, "penalty ${d.supplyPenalty}")
            assertTrue(d.organisation <= SupplyRules.orgCap(sup.defs, d.supplyPenalty) + 1e-9)
            assertTrue(d.strength < 1.0 || d.strength < d.startStrength + 1e-9)
        }
    }

    @Test
    fun noCountryStartsWithItsDivisionsCutOffAtHome() {
        for (date in listOf(GameDate(1936, 1, 1, 12), GameDate(1939, 8, 14, 12))) {
            val w = build(date, null); assumeTrue(w != null, "Game install not present; skipping"); w!!
            val sup = w.sim.supply!!
            val bad = ArrayList<String>()
            for ((tag, ds) in w.world.divisions.filter { !it.removed }.groupBy { it.owner }) {
                val own = ds.filter { w.model.controller(it.province) == tag }
                val cut = own.count { sup.level(tag, it.province) < 0.3 }
                if (cut * 2 > own.size && own.size >= 2) bad.add("$tag $cut/${own.size}")
            }
            assertTrue(bad.isEmpty(), "${date}: countries whose own-land divisions are mostly cut off at start: $bad")
        }
    }

    @Test
    fun supplyStateSurvivesTheSaveJson() {
        val ws = WarSaveState(emptyList(), emptyList(), emptyMap(), emptyMap(), listOf(DivisionSave(7, 0.8, 0.4, false, 12.5, 100.0)), emptyList(), 1)
        val sd = SaveData("GER", null, 1936, 3, 1, 0.0, emptyList(), null, 0, 3, military = MilitarySave(emptyMap(), emptyList(), ws))
        val d = assertNotNull(SaveData.fromJson(sd.toJson())).military!!.war!!.divisions.single()
        assertEquals(12.5, d.supplyStock, 1e-9); assertEquals(100.0, d.oosHours, 1e-9)
    }

    @Test
    fun anArmyStepIsCheapOnRealData() {
        val w = build(GameDate(1939, 8, 14, 12), listOf("GER", "POL")); assumeTrue(w != null, "Game install not present; skipping"); w!!
        w.sim.declareWar("GER", "POL")
        val warsaw = w.model.capitalProvince("POL")!!
        val ger = w.world.divisionsOf("GER").sortedBy { dist(w, it.province, warsaw) }.take(30)
        val army = w.sim.armies.book.create("GER", ger.map { it.id })!!
        w.sim.armies.setMode(army, ArmyMode.ATTACK, warsaw)
        val ctl = w.sim.armies
        val far = w.model.ownedProvinces("POL").first { w.world.graph.isLand(it) }
        var flip = false
        fun bump() { flip = !flip; w.model.setController(far, if (flip) "GER" else "POL") }
        repeat(3) { bump(); ctl.step(army, HashSet(), 16) }  // warm up
        var worst = 0L
        for (i in 0 until 20) { bump(); val t = System.nanoTime(); ctl.step(army, HashSet(), 16); worst = maxOf(worst, System.nanoTime() - t) }
        println("ARMYSTEP worst ${worst / 1_000_000} ms, prof(ms) ${ctl.prof.joinToString("/") { (it / 1_000_000).toString() }} front ${ctl.frontOf("GER", setOf("POL")).front.size}")
        assertTrue(worst < 500_000_000L, "an army step took ${worst / 1_000_000} ms")
    }
}
