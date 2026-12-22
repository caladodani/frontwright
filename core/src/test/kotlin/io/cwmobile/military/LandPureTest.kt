package io.cwmobile.military

import io.cwmobile.data.TechMod
import io.cwmobile.data.Techs
import io.cwmobile.gui.ModText
import io.cwmobile.script.ScriptParser
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Logic that needs no game data: hand-computed values for the loadout mix, the define parser, the modifier parser, the doctrine arithmetic and the stat formulas. */
class LandPureTest {
    @Test
    fun reinforcementsMixEquipmentAsAWeightedAverage() {
        val lo = Loadout()
        lo.single("rifle", "rifle_1")
        // half the division is equipped (present 0.5), 0.25 of a full division arrives as rifle_2: new weights are (0.5 x 1 : 0.25) / 0.75
        lo.add("rifle", "rifle_2", 0.25, 0.5)
        assertEquals(2.0 / 3.0, lo.shares["rifle"]!!["rifle_1"]!!, 1e-9)
        assertEquals(1.0 / 3.0, lo.shares["rifle"]!!["rifle_2"]!!, 1e-9)
        assertEquals(1.0, lo.shares["rifle"]!!.values.sum(), 1e-9)
        // an upgrade moves weight from the old variant to the new one, never more than the old one has
        val moved = lo.swap("rifle", "rifle_3", 0.9, { it == "rifle_1" })
        assertEquals(2.0 / 3.0, moved, 1e-9)
        assertEquals(1.0, lo.shares["rifle"]!!.values.sum(), 1e-9)
        assertTrue(lo.shares["rifle"]!!["rifle_1"] == null)
        // encode / decode round trip
        val back = Loadout.decode(lo.encode())
        assertEquals(lo.shares, back.shares)
        assertEquals(0.0, Loadout().otherShare("x", "y"), 1e-12)
    }

    @Test
    fun defineParserKeepsTablesApartAndReadsLists() {
        val lua = """
            NMilitary = {
                UNIT_EXP_LEVELS = { 0.1, 0.3, 0.75, 0.9 },
                FIELD_EXPERIENCE_SCALE = 0.0008,
                PIERCING_THRESHOLDS = {
                    1.00,
                    0.75, -- a comment
                    0.50,
                },
                BASE_DIVISION_BRIGADE_GROUP_COST = 20,
            },
            NNavy = {
                FIELD_EXPERIENCE_SCALE = 0.075,
            },
            NDoctrines = {
                DEFAULT_REWARD_MASTERY = 100.0,
            },
        """.trimIndent().lines()
        val nums = HashMap<String, Double>(); val lists = HashMap<String, List<Double>>()
        LandDefines.parse(lua.map { if (it.startsWith(" ") || it.startsWith("N") || it.startsWith("}")) it else it }, nums, lists)
        // the real files start a table at column 0; indent-insensitive for keys inside it
        val ld = LandDefines(nums, lists)
        assertEquals(listOf(0.1, 0.3, 0.75, 0.9), ld.expLevels)
        assertEquals(0.0008, ld.fieldExpScale, 1e-12, "the navy value of the same name must not win")
        assertEquals(listOf(1.0, 0.75, 0.5), ld.piercingThresholds)
        assertEquals(20.0, ld.columnCost, 1e-9)
        assertEquals(100.0, ld.rewardMastery, 1e-9)
        // missing keys fall back to the install defaults
        assertEquals(5, LandDefines().maxBrigadeWidth)
    }

    @Test
    fun technologyAndDoctrineModifierBlocksBecomeScopedMods() {
        val doc = ScriptParser.parse("""
            infantry_weapons2 = {
                research_cost = 1.5
                start_year = 1938
                category_light_infantry = { soft_attack = 0.05 }
                infantry = { max_organisation = 2 }
                army_org_factor = 0.1
                enable_equipments = { rifle_2 }
                folder = { name = x position = { x = 0 y = 1 } }
            }
        """.trimIndent()).root.block("infantry_weapons2")!!
        val mods = Techs.modsOf(doc)
        assertEquals(setOf("category_light_infantry|soft_attack|0.05", "infantry|max_organisation|2.0", "|army_org_factor|0.1"), mods.map { "${it.scope}|${it.key}|${it.value}" }.toSet())
    }

    @Test
    fun doctrineStateUnlocksRewardsByMastery() {
        val g = GrandDoctrine("g", "G", 100, listOf("infantry"), listOf(TechMod("", "army_speed_factor", 0.1)), listOf(listOf(TechMod("", "land_reinforce_rate", 0.02))))
        val s = SubDoctrine("s", listOf("infantry"), "S", 100, listOf(TechMod("category_all_infantry", "breakthrough", 0.1)),
            listOf(DoctrineReward("r1", listOf(TechMod("", "a", 1.0)), null), DoctrineReward("r2", listOf(TechMod("", "b", 1.0)), 50.0)), emptySet(), emptySet(), null)
        val defs = DoctrineDefs(mapOf("g" to g), mapOf("s" to s), emptyMap(), 100.0, 40.0, 0.1, 100000.0)
        val st = DoctrineState()
        st.grand = "g"
        assertEquals("Needs 100 army experience", st.whyNot(defs, "infantry", "s", 99.0))
        assertEquals(null, st.whyNot(defs, "infantry", "s", 100.0))
        st.picks["infantry"] = DoctrinePick("s", 99.0)
        assertEquals(0, st.unlocked(defs, "infantry"))
        st.picks["infantry"]!!.mastery = 100.0
        assertEquals(1, st.unlocked(defs, "infantry"))
        assertEquals(setOf("army_speed_factor", "breakthrough", "a"), st.mods(defs).map { it.key }.toSet())
        st.picks["infantry"]!!.mastery = 150.0   // 100 for r1, 50 for r2
        assertTrue(st.trackDone(defs, "infantry"))
        assertEquals(setOf("army_speed_factor", "breakthrough", "a", "b", "land_reinforce_rate"), st.mods(defs).map { it.key }.toSet(), "the milestone of the grand doctrine comes with the finished track")
        assertEquals("Already active", st.whyNot(defs, "infantry", "s", 500.0))
    }

    @Test
    fun statFormulaMatchesAHandComputedDivision() {
        val inf = BattalionDef("inf", "infantry", false, true, 2.0, 1000.0, 25.0, 60.0, null, 0.06, 90.0, mapOf("rifle" to 100), emptyMap(),
            categories = setOf("category_all_infantry", "category_front_line"))
        val tank = BattalionDef("tnk", "armor", false, true, 2.0, 500.0, 10.0, 10.0, null, 0.1, 120.0, mapOf("chassis" to 60), emptyMap(), categories = setOf("category_all_armor"))
        val eng = BattalionDef("eng", "support", true, true, 0.0, 200.0, 0.5, 20.0, null, 0.05, 90.0, mapOf("support_eq" to 10), mapOf("soft_attack" to -0.5), categories = setOf("category_support_battalions"))
        val calc = LandStatCalc(mapOf("inf" to inf, "tnk" to tank, "eng" to eng))
        val rifle = EquipmentStats("rifle_1", "rifle", 1936, mapOf("soft_attack" to 6.0, "defense" to 22.0, "ap_attack" to 4.0, "armor_value" to 0.0, "hardness" to 0.0))
        val chassis = EquipmentStats("c1", "chassis", 1936, mapOf("soft_attack" to 20.0, "hard_attack" to 10.0, "ap_attack" to 40.0, "armor_value" to 30.0, "hardness" to 0.8, "maximum_speed" to 8.0, "build_cost_ic" to 10.0))
        val support = EquipmentStats("s1", "support_eq", 1936, mapOf("soft_attack" to 2.0, "build_cost_ic" to 4.0))
        val vars = mapOf("rifle" to rifle, "chassis" to chassis, "support_eq" to support)
        val t = DivisionTemplate("T", listOf(TemplateSlot("inf", 0, 0), TemplateSlot("inf", 0, 1), TemplateSlot("tnk", 1, 0)), listOf(TemplateSlot("eng", 0, 0)), null, false, null, null)
        val ctx = LandContext({ vars[it] }, listOf(TechMod("category_all_infantry", "soft_attack", 0.10), TechMod("inf", "max_organisation", 5.0)), mapOf("army_attack_factor" to 0.2))
        val s = calc.compute(t, ctx)
        // soft: 2 x 6 x (1 + 0.10 tech + 0.2 country) + 20 x 1.2 + (2 x -0.5 + 0.2 ... support: 2 x (1 - 0.5 + 0.2)) = 15.6 + 24 + 1.4
        assertEquals(15.6 + 24.0 + 1.4, s.softAttack, 1e-9)
        assertEquals(2 * 22.0, s.defense, 1e-9)
        assertEquals(2 * 1000.0 + 500.0 + 200.0, s.manpower.toDouble(), 1e-9)
        assertEquals(2 * 25.0 + 10.0 + 0.5, s.maxStrength, 1e-9)
        // organisation: average of (60 + 5), (60 + 5), 10, 20
        assertEquals((65.0 + 65.0 + 10.0 + 20.0) / 4.0, s.maxOrganisation, 1e-9)
        // armour: battalions are inf (0), inf (0), tank (30): 0.4 x 30 + 0.6 x 10 = 18; piercing: infantry 4 each, tank 40: 0.4 x 40 + 0.6 x 16 = 25.6
        assertEquals(18.0, s.armor, 1e-9)
        assertEquals(25.6, s.piercing, 1e-9)
        assertEquals(8.0 * 0.0 + 4.0, s.speedKmh, 1e-9, "the infantry is the slowest")
        // hardness: manpower weighted (0 x 1000 x 2 + 0.8 x 500 + 0 x 200) / 2700
        assertEquals(0.8 * 500.0 / 2700.0, s.hardness, 1e-9)
        assertEquals(2, s.columns)
        assertEquals(120.0, s.trainingDays, 1e-9)
    }

    @Test
    fun modifierTextIsReadable() {
        assertEquals("+10% Soft attack  (All infantry)", ModText.line(TechMod("category_all_infantry", "soft_attack", 0.10)))
        assertEquals("+5 Max organisation  (Infantry)", ModText.line(TechMod("infantry", "max_organisation", 5.0)))
        assertEquals("-1% Supply consumption  (Cavalry)", ModText.line(TechMod("category_cavalry", "supply_consumption", -0.01)))
        assertEquals(1, ModText.lines(listOf(TechMod("", "a", 0.1), TechMod("", "a", 0.1))).size, "the same modifier is merged")
    }
}
