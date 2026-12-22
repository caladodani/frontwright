package io.cwmobile.military

import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameData
import io.cwmobile.data.GameDate
import io.cwmobile.data.Techs
import io.cwmobile.map.ProvinceMapCache
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Deep land systems against the real data (skipped when the install is absent). */
class LandSystemsTest {
    class Fx(val data: GameData, val world: MilitaryWorld, val land: LandSystems, val techs: HashMap<String, HashSet<String>>)

    companion object {
        private val root = DataRoot.fromSystemProperty()
        val shared: Fx? by lazy { build() }

        fun build(tags: List<String> = listOf("GER", "FRA", "SOV", "ITA")): Fx? {
            if (!root.isValid) return null
            val data = GameData(root)
            val map = ProvinceMapCache.loadOrBuild(root, data.provinces, null)
            val blocked = data.states.values.filter { it.impassable }.flatMap { it.provinces }.toSet()
            val graph = ProvinceGraph.build(root, data.provinces, map, null, blocked)
            val world = MilitaryWorld.create(root, graph, GameDate.START_1936, tags)
            val land = LandSystems(world, LandDefs.load(root, data.techs), DoctrineDefs.load(root), CommanderDefs.loadCached(root), LandDefines.load(root))
            val techs = HashMap<String, HashSet<String>>()
            land.researchedOf = { t -> techs.getOrPut(t) { HashSet(data.countryStart(t)?.let { Techs.researched(it, GameDate.START_1936) } ?: emptySet()) } }
            land.startOf = { data.countryStart(it) }
            world.land = land
            return Fx(data, world, land, techs)
        }
    }

    private fun fx(): Fx { assumeTrue(root.isValid, "Game install not present; skipping"); return shared!! }

    private fun div(f: Fx, tag: String, template: String) = f.world.divisionsOf(tag).first { it.template.name == template }

    @Test
    fun divisionStatsComeFromItsEquipmentVariants() {
        val f = fx()
        val d = div(f, "GER", "Infanterie-Division")
        val lo = f.land.loadoutOf(d)
        assertEquals("infantry_equipment_1", lo.shares["infantry_equipment"]?.keys?.single())
        val s0 = f.land.statsOf(d)
        assertTrue(s0.softAttack > 0 && s0.defense > 0 && s0.piercing > 0)
        println("GER inf: soft ${s0.softAttack} hard ${s0.hardAttack} def ${s0.defense} bt ${s0.breakthrough} ap ${s0.piercing} org ${s0.maxOrganisation} hp ${s0.maxStrength} ic ${s0.icCost} need ${s0.equipNeed}")
        val pz = div(f, "GER", "Panzer-Division")
        val sp = f.land.statsOf(pz)
        println("GER pz: soft ${sp.softAttack} hard ${sp.hardAttack} def ${sp.defense} bt ${sp.breakthrough} ap ${sp.piercing} armor ${sp.armor} hardness ${sp.hardness} speed ${sp.speedKmh} ic ${sp.icCost}")
        assertTrue(sp.armor > 0 && sp.hardness > 0 && sp.hardness < 0.9)
        assertTrue(sp.icCost > s0.icCost)
    }

    @Test
    fun researchingTechnologyChangesTheNewEquipmentButNotTheFieldedOne() {
        val f = fx()
        val d = div(f, "FRA", f.world.oob("FRA")!!.templates.first { t -> t.regiments.any { it.unit == "infantry" } }.name)
        val before = f.land.statsOf(d)
        // research improved_infantry_weapons (infantry_equipment_2): a division in the field keeps its rifles ...
        f.techs["FRA"]!!.addAll(listOf("infantry_weapons2", "improved_infantry_weapons"))
        val lc = f.land.country("FRA")
        f.land.refresh(lc)
        val after = f.land.statsOf(d)
        assertEquals(before.softAttack + 0.0, after.softAttack, 1e-6 + before.softAttack * 0.06, "fielded equipment is unchanged (only the infantry_weapons2 +5% modifier applies)")
        // ... but a division of the same template built now would carry the new variant
        assertEquals("infantry_equipment_2", f.land.bestVariantId("FRA", "infantry_equipment"))
        val fresh = f.land.templateStats("FRA", d.template)
        assertTrue(fresh.softAttack > after.softAttack * 1.2, "new rifles ${fresh.softAttack} vs fielded ${after.softAttack}")
        // reinforcements bring the new variant in: the mix moves toward it
        d.strength = 0.5
        f.land.reinforced(d, 0.5, mapOf("infantry_equipment" to mapOf("infantry_equipment_2" to f.world.needsOf(d.template)["infantry_equipment"]!! * 0.4)), f.world.needsOf(d.template))
        val mix = f.land.loadoutOf(d).shares["infantry_equipment"]!!
        assertTrue(mix["infantry_equipment_2"]!! > 0.15 && mix["infantry_equipment_1"]!! > 0.5, "mix $mix")
        val mixed = f.land.statsOf(d)
        assertTrue(mixed.softAttack > after.softAttack && mixed.softAttack < fresh.softAttack)
        f.techs["FRA"]!!.removeAll(listOf("infantry_weapons2", "improved_infantry_weapons"))
        f.land.refresh(lc)
    }

    @Test
    fun techModifiersApplyByCategory() {
        val f = fx()
        val t = f.data.techs["infantry_weapons2"]!!
        assertTrue(t.mods.any { it.scope == "category_light_infantry" && it.key == "soft_attack" && Math.abs(it.value - 0.05) < 1e-9 })
    }
}
