package io.cwmobile.air

import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameData
import io.cwmobile.data.GameDate
import io.cwmobile.navalair.AirRole
import io.cwmobile.navalair.EquipmentCatalog
import io.cwmobile.navalair.MissionStatSet
import io.cwmobile.navalair.ModuleDef
import io.cwmobile.navalair.NavalAirBuilder
import io.cwmobile.navalair.NavalAirDefines
import io.cwmobile.navalair.VariantBook
import io.cwmobile.script.Block
import io.cwmobile.script.ScriptParser
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Plane modules, per-mission stats and designs: hand-computed formulas on a small synthetic catalog, and the real game data. */
class PlaneStatsTest {
    // ------------------------------------------------------------------ synthetic catalog

    private fun frames(): Map<String, Block> {
        val text = """
            equipments = {
                x_airframe = {
                    is_archetype = yes
                    type = fighter
                    type_override = main_slot
                    allow_mission_type = training
                    air_range = 500
                    maximum_speed = 400
                    air_agility = 30
                    air_defence = 10
                    build_cost_ic = 5
                    resources = { aluminium = 2 }
                    module_slots = {
                        main_slot = { required = yes allowed_module_categories = { fighter_weapon cas_weapon nav_weapon } }
                        aux_slot = { required = no allowed_module_categories = { nav_weapon2 } }
                        engine_slot = { required = yes allowed_module_categories = { engine } }
                    }
                    module_count_limit = { category = nav_weapon count < 2 }
                    default_modules = { main_slot = empty aux_slot = empty engine_slot = eng1 }
                }
                x_airframe_1 = { archetype = x_airframe weight = 3 }
            }
        """.trimIndent()
        val top = ScriptParser.parse(text).root.block("equipments")!!
        return top.keyed().associate { it.key!! to it.block!! }
    }

    private fun mod(id: String, cat: String, add: Map<String, Double> = emptyMap(), mult: Map<String, Double> = emptyMap(), types: Set<String> = emptySet(), allow: Set<String> = emptySet(), ms: List<MissionStatSet> = emptyList()) =
        ModuleDef(id, cat, add, mult, emptyMap(), types, allow, ms)

    private fun synthetic(thrustFactor: Double = 0.5): PlaneDefs {
        val mods = listOf(
            mod("eng1", "engine", add = mapOf("thrust" to 10.0, "build_cost_ic" to 3.0, "weight" to 1.0), mult = mapOf("maximum_speed" to 0.2)),
            mod("eng2", "engine", add = mapOf("thrust" to 30.0, "build_cost_ic" to 6.0, "weight" to 1.0)),
            mod("mg", "fighter_weapon", add = mapOf("air_attack" to 10.0, "weight" to 2.0, "build_cost_ic" to 2.0), types = setOf("fighter"), allow = setOf("air_superiority", "interception")),
            mod("bomb", "cas_weapon", add = mapOf("weight" to 1.0), types = setOf("cas"), allow = setOf("cas", "naval_bomber"),
                ms = listOf(MissionStatSet(setOf("cas"), mapOf("air_ground_attack" to 6.0, "weight" to 4.0, "air_agility" to -15.0), emptyMap(), emptyMap()),
                    MissionStatSet(setOf("naval_bomber"), mapOf("naval_strike_attack" to 2.0), emptyMap(), mapOf("naval_strike_targetting" to 4.0)))),
            mod("torp", "nav_weapon", add = mapOf("weight" to 3.0), types = setOf("naval_bomber"), allow = setOf("naval_bomber", "port_strike"),
                ms = listOf(MissionStatSet(setOf("naval_bomber", "port_strike"), mapOf("naval_strike_attack" to 14.0), emptyMap(), mapOf("naval_strike_targetting" to 6.0)))),
            mod("bomb2", "nav_weapon2", add = mapOf("weight" to 1.0), types = setOf("naval_bomber"), allow = setOf("naval_bomber"),
                ms = listOf(MissionStatSet(setOf("naval_bomber"), mapOf("naval_strike_attack" to 4.0), emptyMap(), mapOf("naval_strike_targetting" to 2.0)))),
        ).associateBy { it.id }
        val cat = EquipmentCatalog.of(frames(), mods, setOf("eng1", "eng2", "mg", "bomb", "torp", "bomb2"))
        return PlaneDefs(cat, mapOf("x_airframe_1" to listOf("t1")), mapOf("eng2" to listOf("t2")), thrustFactor)
    }

    @Test fun statsAddModulesMultiplyAndAgilityFromThrust() {
        val d = synthetic()
        val af = d.airframe("x_airframe_1")
        assertNotNull(af)
        val st = d.compute("x_airframe_1", mapOf("main_slot" to "mg", "engine_slot" to "eng1"))
        assertTrue(st.ok, st.errors.toString())
        val p = st.forMission("air_superiority")
        assertEquals(10.0, p["air_attack"]!!, 1e-9)
        assertEquals(400.0 * 1.2, p["maximum_speed"]!!, 1e-9)                       // engine multiplies speed
        assertEquals(3.0 + 2.0 + 1.0, p["weight"]!!, 1e-9)                            // hull weight (3) + mg (2) + engine (1)
        assertEquals(5.0 + 2.0 + 3.0, p["build_cost_ic"]!!, 1e-9)                    // hull 5 + mg 2 + engine 3
        // thrust 10 over weight 6: agility 30 + 0.5 x 4
        assertEquals(30.0 + 0.5 * (10.0 - 6.0), p["air_agility"]!!, 1e-9)
        assertEquals(AirRole.FIGHTER, st.role)
        assertEquals(mapOf("aluminium" to 2), st.resources)
        // a stronger engine: more thrust, the agility bonus follows the formula and the define
        val fast = d.compute("x_airframe_1", mapOf("main_slot" to "mg", "engine_slot" to "eng2")).forMission("air_superiority")
        assertEquals(30.0 + 0.5 * (30.0 - 6.0), fast["air_agility"]!!, 1e-9)
        val d2 = synthetic(0.0)
        assertEquals(30.0, d2.compute("x_airframe_1", mapOf("main_slot" to "mg", "engine_slot" to "eng2")).forMission("air_superiority")["air_agility"]!!, 1e-9)
    }

    @Test fun missionStatsApplyOnlyToTheirMission() {
        val d = synthetic()
        val st = d.compute("x_airframe_1", mapOf("main_slot" to "bomb", "engine_slot" to "eng1"))
        assertEquals(AirRole.CAS, st.role)
        val cas = st.forMission("cas")
        assertEquals(6.0, cas["air_ground_attack"]!!, 1e-9)
        assertEquals(3.0 + 1.0 + 1.0 + 4.0, cas["weight"]!!, 1e-9)                    // the mission adds 4 weight
        assertTrue((cas["air_agility"] ?: 0.0) < 30.0, "bomb load costs agility on a CAS mission")
        val nav = st.forMission("naval_bomber")
        assertEquals(2.0, nav["naval_strike_attack"]!!, 1e-9)
        assertEquals(4.0, nav["naval_strike_targetting"]!!, 1e-9)                      // an add_average_stats of one module is its own value
        assertNull(nav["air_ground_attack"], "CAS stats do not leak into a naval mission")
        assertFalse(st.can("air_superiority"))
        assertTrue(st.can("cas") && st.can("training"))
    }

    @Test fun onlyTheBestNavalArmamentCategoryCounts() {
        val d = synthetic()
        // torpedo (nav_weapon, 14) in the main slot, a bomb rack of another category (nav_weapon2, 4) in the aux slot
        val st = d.compute("x_airframe_1", mapOf("main_slot" to "torp", "aux_slot" to "bomb2", "engine_slot" to "eng1"))
        assertTrue(st.ok, st.errors.toString())
        val nav = st.forMission("naval_bomber")
        assertEquals(14.0, nav["naval_strike_attack"]!!, 1e-9)                         // USE_SINGLE_NAVAL_ARMAMENT_CATEGORY: not 18
        assertEquals(6.0, nav["naval_strike_targetting"]!!, 1e-9)
        assertEquals(AirRole.NAVAL, st.role)
    }

    @Test fun designRulesAreChecked() {
        val d = synthetic()
        assertNull(d.check("x_airframe_1", mapOf("main_slot" to "mg", "engine_slot" to "eng1"), setOf("t1")))
        assertNotNull(d.check("x_airframe_1", mapOf("main_slot" to "mg", "engine_slot" to "eng1"), emptySet()), "airframe needs its technology")
        assertNotNull(d.check("x_airframe_1", mapOf("main_slot" to "mg", "engine_slot" to "eng2"), setOf("t1")), "the engine needs its technology")
        assertNull(d.check("x_airframe_1", mapOf("main_slot" to "mg", "engine_slot" to "eng2"), setOf("t1", "t2")))
        assertNotNull(d.check("x_airframe_1", mapOf("main_slot" to "empty", "engine_slot" to "eng1"), null), "a required slot must be filled")
        assertNotNull(d.check("x_airframe_1", mapOf("main_slot" to "eng1", "engine_slot" to "eng1"), null), "a module must fit the slot's categories")
        assertNotNull(d.check("x_airframe_1", mapOf("main_slot" to "mg", "engine_slot" to "nosuch"), null), "unknown module")
        assertNotNull(d.check("nosuch", emptyMap(), null))
    }

    // ------------------------------------------------------------------ real data

    private fun root(): DataRoot { val r = DataRoot.fromSystemProperty(); assumeTrue(r.isValid, "no game data"); return r }

    companion object {
        private var shared: Triple<GameData, EquipmentCatalog, PlaneDefs>? = null
        fun real(): Triple<GameData, EquipmentCatalog, PlaneDefs>? {
            val root = DataRoot.fromSystemProperty()
            if (!root.isValid) return null
            return synchronized(PlaneStatsTest::class.java) {
                shared ?: run {
                    val gd = GameData(root); val cat = EquipmentCatalog.load(root)
                    Triple(gd, cat, PlaneDefs.load(root, gd.techs, cat, NavalAirDefines.load(root))).also { shared = it }
                }
            }
        }
    }

    @Test fun realAirframesAndModulesLoad() {
        val (gd, _, defs) = real() ?: return assumeTrue(false, "no game data")
        assertTrue(defs.modules.size > 60, "plane modules: ${defs.modules.size}")
        assertTrue(defs.airframes.size >= 40, "airframes: ${defs.airframes.size}")
        for (id in listOf("small_plane_airframe_1", "small_plane_cas_airframe_0", "medium_plane_airframe_2", "large_plane_airframe_1", "cv_small_plane_naval_bomber_airframe_0", "medium_plane_scout_plane_airframe_1"))
            assertNotNull(defs.airframe(id), "airframe $id")
        val sa = defs.airframe("small_plane_airframe_1")!!
        assertTrue(sa.slots.any { it.name == "fixed_main_weapon_slot" && it.required }, "main weapon slot is required")
        assertTrue(sa.slots.any { it.name == "engine_type_slot" && "plane_engine_type" in it.categories })
        assertEquals(1936, sa.year)
        // tech gating comes from the technologies
        assertFalse(defs.moduleUnlocked("heavy_bomb_locks", emptySet()))
        assertTrue(defs.airframeUnlocked("small_plane_airframe_0", gd.techs.keys))
    }

    @Test fun bombBaysFollowTheMission() {
        val (_, _, defs) = real() ?: return assumeTrue(false, "no game data")
        val fit = mapOf("fixed_main_weapon_slot" to "medium_bomb_bay", "engine_type_slot" to "engine_1_2x")
        val st = defs.compute("medium_plane_airframe_1", fit)
        assertTrue(st.ok, st.errors.toString())
        assertEquals(AirRole.TACTICAL, st.role)
        assertEquals(6.0, st.forMission("cas")["air_ground_attack"] ?: 0.0, 1e-9)
        assertEquals(6.0, st.forMission("strategic_bomber")["air_bombing"] ?: 0.0, 1e-9)
        assertTrue((st.forMission("port_strike")["naval_strike_attack"] ?: 0.0) >= 6.0)
        assertEquals(0.0, st.forMission("cas")["air_bombing"] ?: 0.0, 1e-9)
        // the bomb load makes the plane heavier and less agile than the bare airframe
        val bare = defs.compute("medium_plane_airframe_1", mapOf("engine_type_slot" to "engine_1_2x", "fixed_main_weapon_slot" to "empty"))
        assertTrue((st.forMission("cas")["weight"] ?: 0.0) > (bare.base["weight"] ?: 0.0))
    }

    @Test fun weaponModuleDecidesTheRole() {
        val (_, _, defs) = real() ?: return assumeTrue(false, "no game data")
        fun role(frame: String, main: String, engine: String = "engine_1_1x") = defs.compute(frame, mapOf("fixed_main_weapon_slot" to main, "engine_type_slot" to engine)).role
        assertEquals(AirRole.FIGHTER, role("small_plane_airframe_1", "light_mg_2x"))
        assertEquals(AirRole.CAS, role("small_plane_cas_airframe_1", "bomb_locks"))
        assertEquals(AirRole.RECON, role("medium_plane_airframe_1", "recon_camera", "engine_1_2x"))
        assertEquals(AirRole.STRATEGIC, role("large_plane_airframe_1", "large_bomb_bay", "engine_1_4x"))
        assertEquals(AirRole.NAVAL, role("small_plane_naval_bomber_airframe_1", "torpedo_mounting"))
    }

    @Test fun betterModulesGiveBetterStats() {
        val (_, _, defs) = real() ?: return assumeTrue(false, "no game data")
        val a = defs.compute("small_plane_airframe_1", mapOf("fixed_main_weapon_slot" to "light_mg_2x", "engine_type_slot" to "engine_1_1x")).forMission("air_superiority")
        val b = defs.compute("small_plane_airframe_1", mapOf("fixed_main_weapon_slot" to "light_mg_4x", "engine_type_slot" to "engine_2_1x")).forMission("air_superiority")
        assertTrue(b["air_attack"]!! > a["air_attack"]!!, "four machine guns hit harder than two")
        assertEquals(a["maximum_speed"]!! * 1.2, b["maximum_speed"]!!, 1e-6)           // engine_2_1x multiplies speed by 1 + 0.20
        assertTrue(b["build_cost_ic"]!! > a["build_cost_ic"]!!, "and cost more")
    }

    @Test fun everyStartWingGetsItsVariantsStats() {
        val (_, cat, defs) = real() ?: return assumeTrue(false, "no game data")
        val root = root()
        var checked = 0
        for (date in listOf(GameDate.START_1936, GameDate(1939, 8, 14, 12))) {
            val vb = VariantBook(root, date)
            for (tag in listOf("GER", "ENG", "SOV", "USA", "JAP", "ITA", "FRA", "POL")) {
                val sp = NavalAirBuilder.loadSpec(root, tag, date) ?: continue
                for (b in sp.air) for (e in b.wings) {
                    if (!defs.isAirframe(e.airframe)) continue
                    val v = vb.find(tag, e.versionName, e.airframe)
                    val fit = v?.modules ?: cat.defaultModules(e.airframe)
                    val st = defs.compute(e.airframe, fit)
                    // a few variants of the history leave a required slot empty (the game does not validate them)
                    assertTrue(st.errors.none { !it.endsWith("needs a module") }, "$date $tag ${e.versionName} on ${e.airframe}: ${st.errors}")
                    val p = st.primary
                    assertTrue((p["maximum_speed"] ?: 0.0) > 0.0 && (p["air_range"] ?: 0.0) > 0.0, "$tag ${e.versionName}: speed/range")
                    when (NavalAirBuilder.roleOf(cat, e.airframe)) {
                        AirRole.NAVAL -> if (v != null) assertTrue((st.forMission("naval_bomber")["naval_strike_attack"] ?: 0.0) >= 5.0, "$tag ${e.versionName} has a strike weapon")
                        AirRole.STRATEGIC -> if (v != null) assertTrue((st.forMission("strategic_bomber")["air_bombing"] ?: 0.0) > 0.0, "$tag ${e.versionName} drops bombs")
                        else -> {}
                    }
                    checked++
                }
            }
        }
        assertTrue(checked > 40, "wings checked: $checked")
    }

    @Test fun variantsOfOneAirframeDiffer() {
        val (_, cat, defs) = real() ?: return assumeTrue(false, "no game data")
        val root = root()
        val vb = VariantBook(root, GameDate(1939, 8, 14, 12))
        // the fighters of 1939 differ: not all the same attack / agility / speed
        val seen = HashSet<String>()
        for (tag in listOf("GER", "ENG", "FRA", "SOV", "USA", "ITA", "JAP", "POL")) {
            val sp = NavalAirBuilder.loadSpec(root, tag, GameDate(1939, 8, 14, 12)) ?: continue
            for (b in sp.air) for (e in b.wings) if (defs.isAirframe(e.airframe) && NavalAirBuilder.roleOf(cat, e.airframe) == AirRole.FIGHTER) {
                val st = defs.compute(e.airframe, vb.find(tag, e.versionName, e.airframe)?.modules ?: cat.defaultModules(e.airframe)).primary
                seen.add("${st["air_attack"]}|${st["air_agility"]}|${st["maximum_speed"]}")
            }
        }
        assertTrue(seen.size >= 5, "fighter designs of 1939 are not all alike: $seen")
    }

    // ------------------------------------------------------------------ designs

    private fun designs(tag: String = "GER", date: GameDate = GameDate.START_1936): Pair<PlaneDesigns, MutableSet<String>> {
        val (gd, _, defs) = real() ?: run { assumeTrue(false, "no game data"); error("unreachable") }
        val res = io.cwmobile.data.Techs.researched(gd.countryStart(tag, date)!!, date).toMutableSet()
        val ds = PlaneDesigns(defs, root())
        ds.today = { date }
        ds.researchedOf = { res }
        return ds to res
    }

    @Test fun premadeDesignsComeFromTheHistoryByDate() {
        val (ds, _) = designs("GER")
        val names = ds.of("GER").map { it.name }
        assertTrue("He 51" in names && "Do 23" in names, "1936 designs: $names")
        assertFalse("Bf 109 E" in names, "later designs wait for their date")
        val later = designs("GER", GameDate(1940, 6, 1, 12)).first.of("GER").map { it.name }
        assertTrue(later.size > names.size, "more designs by 1940: ${later.size} vs ${names.size}")
        val d = ds.of("GER").first { it.name == "He 51" }
        val st = ds.statsOf(d)
        assertEquals(AirRole.FIGHTER, st.role)
        assertTrue(ds.get(d.id) === d, "lookup by equipment id")
        val eq = ds.equipmentDef(d)
        assertEquals(d.id, eq.id)
        assertTrue(eq.buildCostIc > 5.0 && eq.buildable)
    }

    @Test fun designerCreatesChecksAndRemembers() {
        val (ds, res) = designs("GER")
        val frame = ds.newestAirframe("GER", "small_plane_airframe")!!
        val fit = mapOf("fixed_main_weapon_slot" to "light_mg_2x", "engine_type_slot" to "engine_1_1x")
        assertNotNull(ds.create("GER", "", frame, fit).error, "a name is needed")
        assertNotNull(ds.create("GER", "Bad", frame, mapOf("fixed_main_weapon_slot" to "large_bomb_bay")).error, "a bomb bay is no fighter weapon")
        assertNotNull(ds.create("GER", "Locked", frame, mapOf("fixed_main_weapon_slot" to "aircraft_cannon_2", "engine_type_slot" to "engine_1_1x")).error, "modules need their technology")
        val made = ds.create("GER", "Test fighter", frame, fit)
        assertNull(made.error)
        assertNotNull(ds.create("GER", "Test fighter", frame, fit).error, "the name is taken")
        val d = made.design!!
        assertTrue(d in ds.buildableOf("GER"))
        assertTrue(ds.of("GER").last() === d)
        // save and load
        val json = ds.toJson()
        val (ds2, _) = designs("GER")
        ds2.restore(json)
        val d2 = ds2.get(d.id)
        assertNotNull(d2)
        assertEquals(d.airframe, d2.airframe); assertEquals(d.modules, d2.modules)
        assertEquals(ds.statsOf(d).primary, ds2.statsOf(d2).primary)
        // marking a premade design obsolete is saved too
        val he = ds.of("GER").first { it.name == "He 51" }
        ds.setObsolete(he.id, true)
        val (ds3, _) = designs("GER")
        ds3.restore(ds.toJson())
        assertTrue(ds3.get(he.id)!!.obsolete)
        assertFalse(he in ds.buildableOf("GER"))
        res.clear()
        assertTrue(ds.buildableOf("GER").isEmpty(), "nothing is buildable without the airframe technologies")
    }

    @Test fun autoDesignBeatsTheDefaultsAndIsLegal() {
        val (ds, res) = designs("GER")
        for ((arch, role) in listOf("small_plane_airframe" to AirRole.FIGHTER, "small_plane_cas_airframe" to AirRole.CAS, "medium_plane_airframe" to AirRole.TACTICAL, "large_plane_airframe" to AirRole.STRATEGIC, "small_plane_naval_bomber_airframe" to AirRole.NAVAL)) {
            val frame = ds.newestAirframe("GER", arch) ?: continue
            val fit = ds.autoDesign("GER", frame, role)
            val st = ds.defs.compute(frame, ds.fitWithDefaults(frame, fit))
            assertTrue(st.errors.isEmpty(), "$frame: ${st.errors}")
            assertEquals(role, st.role, "$frame designed as $role")
            assertNull(ds.defs.check(frame, ds.fitWithDefaults(frame, fit), res), "$frame auto design is researched and legal")
            val bare = ds.defs.compute(frame, ds.fitWithDefaults(frame, emptyMap()))
            assertTrue(ds.scoreOf(st, role) > ds.scoreOf(bare, role), "$frame: the designed plane scores above the bare airframe")
        }
    }
}
