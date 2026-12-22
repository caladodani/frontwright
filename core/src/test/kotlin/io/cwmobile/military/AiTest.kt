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

/** Country AI, replenishment and white peace. The real-data tests skip when the game install is absent. */
class AiTest {
    private class W(val data: GameData, val model: MapModel, val world: MilitaryWorld, val orders: OrderManager, val sim: WarSim, val log: MutableList<String>) {
        var day = 1000L
    }

    private fun build(date: GameDate = GameDate.START_1936, tags: List<String> = listOf("GER", "CZE", "POL"), player: String = "GER"): W? {
        val root = DataRoot.fromSystemProperty()
        if (!root.isValid) return null
        val data = GameData(root)
        val map = ProvinceMapCache.loadOrBuild(root, data.provinces, null)
        val model = MapModel(data, map, date)
        val blocked = data.states.values.filter { it.impassable }.flatMap { it.provinces }.toSet()
        val graph = ProvinceGraph.build(root, data.provinces, map, null, blocked)
        val world = MilitaryWorld.create(root, graph, date, tags)
        val om = OrderManager(world)
        val log = ArrayList<String>()
        val sim = WarSim(world, om, model, WarBook(), WarSim.combatFor(root, world) { graph.terrainName(it) }, { player }, { graph.terrainName(it) }, { "P$it" }, { it })
        om.gate = { d, to -> sim.gate(d, to) }
        om.onArrive = { d, to -> sim.onArrive(d, to) }
        sim.logger = { log.add(it) }
        val w = W(data, model, world, om, sim, log)
        sim.dayProvider = { w.day }
        return w
    }

    /** Advance [days] game days like the clock does: orders and the war sim in hourly steps, the calendar day moving on. */
    private fun run(w: W, days: Int) {
        repeat(days) {
            repeat(24) { w.orders.advance(1.0 / 24.0); w.sim.advance(1.0 / 24.0) }
            w.day++
        }
    }

    private fun dist(w: W, a: Int, b: Int): Double {
        val p = w.world.graph.centre(a); val q = w.world.graph.centre(b)
        return Math.hypot((p.x - q.x).toDouble(), (p.y - q.y).toDouble())
    }

    @Test
    fun defendingAiMovesAndFightsBackAndTheTickIsCheap() {
        val w = build(); assumeTrue(w != null, "Game install not present; skipping"); w!!
        val start = w.world.divisionsOf("CZE").associate { it.id to it.province }
        assertTrue(w.sim.declareWar("GER", "CZE"))
        val prague = w.model.capitalProvince("CZE")!!
        val near = w.world.divisionsOf("GER").sortedBy { dist(w, it.province, prague) }.take(10)
        w.orders.issue(near, prague, { w.sim.canEnter("GER", it) })
        run(w, 25)
        val st = w.sim.ai.stats
        assertTrue(st.thinks > 0, "the AI thought")
        assertTrue(st.reinforces + st.attacks + st.rearMoves > 0, "the AI gave orders: $st")
        val moved = w.world.divisionsOf("CZE").count { start[it.id] != it.province }
        assertTrue(moved > 0, "some CZE division left its start province")
        assertTrue(st.nanos / st.thinks < 100_000_000L, "a think takes under 100 ms on average: $st")
        println("$st; CZE divisions moved: $moved; battles: " + w.log.count { it.startsWith("Battle") })
    }

    @Test
    fun aiTakesBackAnEmptyProvinceNextToItsDivisions() {
        val w = build(tags = listOf("GER", "CZE")); assumeTrue(w != null, "Game install not present; skipping"); w!!
        w.sim.declareWar("GER", "CZE")
        val g = w.world.graph
        val czeProv = w.world.divisionsOf("CZE").map { it.province }.toSet()
        val foothold = w.model.ownedProvinces("CZE").firstOrNull { p -> p !in czeProv && g.canEnter(p) && g.landNeighbours(p).any { it in czeProv } }
        assumeTrue(foothold != null, "no empty Czech province next to a division")
        w.model.setController(foothold!!, "GER")
        run(w, 6)
        assertEquals("CZE", w.model.controller(foothold), "CZE took its province back: ${w.sim.ai.stats}")
    }

    @Test
    fun woundedDivisionsReplenishFromTheManpowerPoolInOwnTerritoryOnly() {
        val w = build(); assumeTrue(w != null, "Game install not present; skipping"); w!!
        w.sim.declareWar("GER", "CZE")
        val d = w.world.divisionsOf("CZE").first { w.model.controller(it.province) == "CZE" }
        d.strength = d.startStrength * 0.4
        val before = d.strength
        val poolBefore = w.sim.manpowerLeft("CZE")
        assertTrue(poolBefore > 1000.0 && poolBefore.isFinite(), "CZE pool $poolBefore")
        run(w, 10)
        assertTrue(d.strength > before + 0.1, "replenished from $before to ${d.strength}")
        assertTrue(d.strength <= d.startStrength + 1e-9, "never above the start strength")
        assertTrue(w.sim.manpowerLeft("CZE") < poolBefore, "manpower was spent")
        assertTrue(w.sim.toSave().manpowerUsed.getValue("CZE") > 0.0)
    }

    @Test
    fun divisionsOutsideTheirOwnTerritoryDoNotReplenish() {
        val w = build(); assumeTrue(w != null, "Game install not present; skipping"); w!!
        w.sim.ai.enabled = false
        w.sim.declareWar("GER", "CZE")
        val d = w.world.divisionsOf("GER").first()
        w.world.move(d, w.model.capitalProvince("CZE")!!)
        d.strength = 0.5
        run(w, 6)
        assertEquals(0.5, d.strength, 1e-9, "no supply in enemy land")
    }

    @Test
    fun whitePeaceHandsLandBackAndMovesDivisionsOut() {
        val w = build(); assumeTrue(w != null, "Game install not present; skipping"); w!!
        assertTrue(w.sim.declareWar("GER", "CZE"))
        val prague = w.model.capitalProvince("CZE")!!
        val refused = w.sim.proposeWhitePeace("GER", "CZE")
        assertFalse(refused.accepted, refused.message)
        assertTrue(w.sim.wars.atWar("GER", "CZE"))
        for (p in w.model.ownedProvinces("CZE").toList().take(60)) w.model.setController(p, "GER")
        assertTrue(w.sim.ai.lossLevel("CZE") >= CountryAi.ACCEPT_LOSS, "loss ${w.sim.ai.lossLevel("CZE")}")
        val gerDiv = w.world.divisionsOf("GER").first()
        w.world.move(gerDiv, prague)
        val r = w.sim.proposeWhitePeace("GER", "CZE")
        assertTrue(r.accepted, r.message)
        assertFalse(w.sim.wars.atWar("GER", "CZE"))
        assertTrue(w.model.ownedProvinces("CZE").all { w.model.controller(it) == "CZE" }, "occupied land returned")
        assertTrue(gerDiv.province != prague || w.model.controller(gerDiv.province) == "GER", "the German division left Czech land")
        assertFalse(w.sim.canEnter("GER", prague), "peace closes the border again")
    }

    @Test
    fun anAiThatIsLosingBadlyOffersPeaceAndTheOfferIsAccepted() {
        val w = build(); assumeTrue(w != null, "Game install not present; skipping"); w!!
        w.sim.declareWar("GER", "CZE")
        for (p in w.model.ownedProvinces("CZE").toList().take(80)) w.model.setController(p, "GER")
        val msgs = ArrayList<String>(); w.sim.onEvent = { msgs.add(it) }
        run(w, 2)
        val over = !w.sim.wars.atWar("GER", "CZE")
        assertTrue(w.sim.peaceOffers.containsKey("CZE") || over, "offer or capitulation: $msgs loss=${w.sim.ai.lossLevel("CZE")}")
        if (!over) {
            assertTrue(w.sim.toSave().peaceOffers.containsKey("CZE"), "the offer is in the save")
            assertTrue(w.sim.acceptPeaceOffer("GER", "CZE"))
            assertFalse(w.sim.wars.atWar("GER", "CZE"))
            assertFalse(w.sim.peaceOffers.containsKey("CZE"))
        }
    }

    @Test
    fun aiStateSurvivesTheJsonRoundTrip() {
        val ws = WarSaveState(listOf(WarSave(1, "GER", "CZE", 5L, listOf("GER"), listOf("CZE"))), emptyList(), emptyMap(), emptyMap(), emptyList(), emptyList(), 1,
            mapOf("CZE" to 12345.5), mapOf("CZE" to 77L), mapOf("CZE" to 99L))
        val sd = SaveData("GER", null, 1936, 3, 1, 0.0, emptyList(), null, 0, 3, military = MilitarySave(emptyMap(), emptyList(), ws))
        val back = assertNotNull(SaveData.fromJson(sd.toJson())).military!!.war!!
        assertEquals(12345.5, back.manpowerUsed["CZE"]!!, 1e-9)
        assertEquals(77L, back.peaceOffers["CZE"]); assertEquals(99L, back.peaceCooldown["CZE"])
    }

    @Test
    fun savesWithoutAiFieldsStillLoad() {
        val ws = WarSaveState(emptyList(), emptyList(), emptyMap(), emptyMap(), emptyList(), emptyList(), 1)
        val sd = SaveData("GER", null, 1936, 3, 1, 0.0, emptyList(), null, 0, 3, military = MilitarySave(emptyMap(), emptyList(), ws))
        val json = sd.toJson().replace(Regex(",?\"manpowerUsed\":\\[[^\\]]*\\]"), "").replace(Regex(",?\"peaceOffers\":\\[[^\\]]*\\]"), "").replace(Regex(",?\"peaceCooldown\":\\[[^\\]]*\\]"), "")
        assertFalse(json.contains("peaceOffers"))
        val back = assertNotNull(SaveData.fromJson(json)).military!!.war!!
        assertTrue(back.manpowerUsed.isEmpty() && back.peaceOffers.isEmpty())
    }

    @Test
    fun definesGiveTheReplenishmentChunkAndTheStalemateTime() {
        val root = DataRoot.fromSystemProperty()
        assumeTrue(root.isValid, "Game install not present; skipping")
        val d = CombatDefines.load(root)
        assertEquals(0.1, d.reinforceChunk, 1e-9)
        assertEquals(90, d.stalemateDays)
    }

    @Test
    fun ownedProvincesMatchesStateOwnershipAndFrontCacheFollowsControl() {
        val w = build(tags = listOf("GER", "CZE")); assumeTrue(w != null, "Game install not present; skipping"); w!!
        val owned = w.model.ownedProvinces("CZE")
        assertTrue(owned.size > 10 && owned.toSet().size == owned.size, "no duplicates, ${owned.size} provinces")
        assertTrue(owned.all { w.world.graph.isLand(it) && w.model.owner(it) == "CZE" })
        w.sim.declareWar("GER", "CZE")
        val before = w.sim.controlStamp
        w.sim.ai.think("CZE"); w.sim.ai.think("CZE")  // second think uses the cached border
        val p = owned.first { w.world.graph.canEnter(it) }
        w.model.setController(p, "GER")
        w.sim.ai.think("CZE")
        assertEquals(before, w.sim.controlStamp)  // a direct territory edit is not a sim event; the AI never crashes on it
    }

    @Test
    fun aiGermanyConquersAiPolandWithArmiesInPlausibleTime() {
        // frozen budget clock: the wall-time limits never trigger, so the result does not depend on machine load
        SimClock.frozen = true
        try { germanyConquersPoland() } finally { SimClock.frozen = false }
    }

    private fun germanyConquersPoland() {
        val w = build(date = GameDate(1939, 8, 25), tags = listOf("GER", "POL"), player = "NONE"); assumeTrue(w != null, "Game install not present; skipping"); w!!
        assertTrue(w.sim.declareWar("GER", "POL"))
        val before = w.model.ownedProvinces("POL").count { w.model.controller(it) != "POL" }
        var maxTaken = 0
        var days = 0; var worst = 0L; var total = 0L; var hours = 0
        while (days < 120 && "POL" !in w.sim.wars.capitulated) {
            repeat(24) {
                val t = System.nanoTime(); w.orders.advance(1.0 / 24.0); w.sim.advance(1.0 / 24.0)
                val e = System.nanoTime() - t; total += e; hours++; if (e > worst) worst = e
            }
            w.day++; days++
            maxTaken = maxOf(maxTaken, w.model.ownedProvinces("POL").count { w.model.controller(it) != "POL" } - before)
            if (days == 5) {
                val ws = w.sim.toSave()
                val sd = SaveData("GER", null, 1939, 8, 30, 0.0, emptyList(), null, 0, 3, military = MilitarySave(emptyMap(), emptyList(), ws))
                val back = assertNotNull(SaveData.fromJson(sd.toJson())).military!!.war!!
                assertEquals(w.sim.armies.book.armies.size, back.armies.size, "armies survive the save")
                val r = ArmyBook(); r.restore(back.armies) { id -> w.orders.division(id) != null }
                assertEquals(w.sim.armies.book.armies.values.sumOf { it.divisions.size }, r.armies.values.sumOf { it.divisions.size })
                w.sim.restore(back)  // the sim resumes with the same armies and keeps fighting
                assertEquals(ws.armies.size, w.sim.armies.book.armies.size)
            }
            if (days % 10 == 0) {
                val g = w.world.divisionsOf("GER"); val b = w.sim.armies.book
                val off = b.armies.values.firstOrNull { it.name == "AI Offensive" && it.divisions.isNotEmpty() && w.world.divisionsOf("GER").any { d -> d.id in it.divisions } }
                val ds = g.filter { off != null && it.id in off.divisions }
                println("DIAG day $days atWar=${w.sim.wars.atWar("GER","POL")} GER=${g.size} offArmy=${ds.size} moving=${ds.count { w.orders.isMoving(it.id) }} battle=${ds.count { w.sim.battleOf(it) != null }} lowOrg=${ds.count { it.organisation < 0.5 }} lowStr=${ds.count { it.strength < 0.35 }} supplyLack=${ds.count { it.supplyLack > 0.0 }} sector=${off?.sector?.size} status=${off?.status} POLdivs=${w.world.divisionsOf("POL").size}")
            }
        }
        val taken = w.model.ownedProvinces("POL").count { w.model.controller(it) != "POL" } - before
        println("AIWAR GER-POL: capitulated=${"POL" in w.sim.wars.capitulated} after $days days, taken=$taken, maxTaken=$maxTaken, armies=${w.sim.armies.book.armies.size}, avg hour ${total / hours / 1_000_000.0} ms, worst ${worst / 1_000_000.0} ms")
        println(w.sim.ai.stats); w.log.filter { it.startsWith("ai") || it.startsWith("armies") }.takeLast(40).forEach { println("LOG $it") }; w.sim.ai.plans.forEach { println("plan ${it.key}: ${it.value}") }
        assertTrue(w.sim.armies.book.armies.values.any { it.name.startsWith("AI") }, "AI formed armies")
        assertTrue(maxTaken > 0, "Germany gained ground")
        assertTrue("POL" in w.sim.wars.capitulated, "Poland capitulated within 120 days (days=$days, maxTaken=$maxTaken)")
        assertTrue(days in 30..90, "plausible duration: $days days")
    }
}
