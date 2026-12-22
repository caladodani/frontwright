package io.cwmobile.economy

import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameDate
import io.cwmobile.military.CommanderDefs
import io.cwmobile.military.DoctrineDefs
import io.cwmobile.military.LandDefines
import io.cwmobile.military.LandDefs
import io.cwmobile.military.LandSystems
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Forts from the state history and construction, equipment going back to the stockpile, and the AI training the template it designed (real data, skipped without the install). */
class CombatDepthEconomyTest {
    private val root = DataRoot.fromSystemProperty()
    private fun env(): EconomyTest.Env { assumeTrue(root.isValid, "Game install not present; skipping"); return EconomyTest.build(listOf("GER", "FIN", "FRA", "CZE"))!! }

    @Test
    fun fortLevelsAreTheHistoryPlusFinishedConstruction() {
        val e = env()
        // a province with a bunker in the 1936 state history (the Mannerheim Line, ...)
        var hist: Triple<Int, Int, Int>? = null   // state, province, level
        for (st in e.data.states.values) {
            val p = st.at(GameDate.START_1936).provinceBuildings.entries.firstOrNull { (it.value["bunker"] ?: 0) > 0 } ?: continue
            if (e.eco.hasStart(e.model.stateOwner[st.id] ?: continue)) { hist = Triple(st.id, p.key, p.value["bunker"]!!); break }
        }
        assertNotNull(hist, "a history bunker in a country with an economy")
        val (state, prov, level) = hist
        assertEquals(level, e.eco.fortLevel(prov))
        val owner = e.model.stateOwner[state]!!
        // the sim reads the same number
        e.sim.fortLevelOf = { p -> e.eco.fortLevel(p) }
        val added = e.eco.addBuilding(owner, state, "bunker", 2, true, prov)
        assertEquals(2, added)
        assertEquals(level + 2, e.eco.fortLevel(prov))
        assertEquals(level + 2, e.sim.combat.fortOf(prov), "the combat looks the level up")
        // a province without anything has none
        val bare = e.data.states.values.first { it.provinces.isNotEmpty() && it.at(GameDate.START_1936).provinceBuildings.none { (_, m) -> (m["bunker"] ?: 0) > 0 } }.provinces.first()
        assertEquals(0, e.eco.fortLevel(bare))
    }

    @Test
    fun equipmentReturnedFromBattleLandsInTheStockpile() {
        val e = env()
        val ger = e.eco.eco("GER")!!
        val before = ger.stock["infantry_equipment_1"] ?: 0.0
        e.eco.returnEquipment("GER", "infantry_equipment_1", 12.5)
        assertEquals(before + 12.5, ger.stock["infantry_equipment_1"] ?: 0.0, 1e-9)
        e.eco.returnEquipment("GER", "infantry_equipment_1", -3.0)   // nothing negative
        assertEquals(before + 12.5, ger.stock["infantry_equipment_1"] ?: 0.0, 1e-9)
    }

    private var dayNo = 0
    private fun step(e: EconomyTest.Env, days: Int) {
        repeat(days) {
            dayNo++
            e.eco.dailyTick(GameDate(1936, 1 + (dayNo / 28) % 12, 1 + dayNo % 28, 12))
            repeat(24) { e.orders.advance(1.0 / 24.0); e.sim.advance(1.0 / 24.0) }
        }
    }

    @Test
    fun theAiTrainsTheTemplateItDesigned() {
        val e = env()
        val land = LandSystems(e.world, LandDefs.load(root, e.data.techs), DoctrineDefs.load(root), CommanderDefs.loadCached(root), LandDefines.load(root))
        land.playerTag = "GER"
        land.startOf = { e.data.countryStart(it) }
        land.researchedOf = { t -> e.eco.eco(t)?.researched ?: emptySet() }
        land.book = { e.sim.armies.book }
        land.idleOf = { d -> e.sim.isIdle(d) }
        land.logistics = { e.eco }
        e.world.land = land
        val lc = land.country("FRA")
        lc.xp = 400.0
        val r = land.templateAi.redesign("FRA")
        assertNotNull(r, "the AI designed a template")
        assertEquals(r.template.name, lc.aiTemplate)
        val ger = e.eco.eco("FRA")!!
        ger.manpower = 5_000_000.0
        for (arch in listOf("infantry_equipment", "support_equipment", "artillery_equipment", "motorized_equipment", "armored_car_equipment", "anti_tank_equipment", "anti_air_equipment", "light_tank_chassis")) {
            for (v in e.eco.defs.equipment.values) if (v.archetype == arch || v.id == arch) ger.stock[v.id] = 50_000.0
        }
        val tpl = e.world.oob("FRA")!!.template(r.template.name)!!
        step(e, 21)
        val trained = ger.training.map { it.template } + e.world.divisionsOf("FRA").filter { it.created }.map { it.template.name }
        println("FRA training/trained templates: $trained (designed ${r.template.name})")
        assertTrue(r.template.name in trained, "the country trains the template it designed: $trained")
    }
}
