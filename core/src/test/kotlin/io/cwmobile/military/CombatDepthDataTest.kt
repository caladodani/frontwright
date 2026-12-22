package io.cwmobile.military

import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameData
import io.cwmobile.data.GameDate
import io.cwmobile.data.Techs
import io.cwmobile.map.MapModel
import io.cwmobile.map.ProvinceMapCache
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.util.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Combat depth against the real install: the tactics file, doctrine unlocks, rivers, forts, unit terrain and a real war (skipped without the data). */
class CombatDepthDataTest {
    private val root = DataRoot.fromSystemProperty()
    private fun need() = assumeTrue(root.isValid, "Game install not present; skipping")

    private val defs by lazy { TacticDefs.load(root) }

    private fun ctx(attacker: Boolean, phase: String = "", skill: Int = 0, adv: Int = 0, traits: Set<String> = emptySet(), enabled: Set<String> = emptySet(), hardness: Double = 0.2,
                    full: Boolean = false, reserves: Boolean = false, art: Double = 0.0, terrain: String? = "plains", river: Boolean = false, tag: String = "GER", vp: Int = 0, units: Set<String> = emptySet()) =
        TacticCtx(attacker, phase, skill, adv, traits, hardness, full, reserves, art, terrain, river, tag, enabled, vp, units)

    private fun ids(l: List<Pair<TacticDef, Double>>) = l.map { it.first.id }.toSet()

    // ------------------------------------------------------------------ the file

    @Test
    fun theTacticsFileParsesWithItsPhasesAndPictures() {
        need()
        assertTrue(defs.tactics.size >= 50, "tactics: ${defs.tactics.size}")
        assertEquals(listOf("close_combat", "tactical_withdrawal", "seize_bridge", "hold_bridge", "street_fighting"), defs.phases)
        val atk = defs["tactic_basic_attack"]!!
        assertTrue(atk.isAttacker); assertEquals(4.0, atk.baseFactor, 1e-9); assertEquals("attack", atk.picture); assertEquals("tactic_counterattack", atk.counteredBy)
        assertEquals(0.05, atk.attacker, 1e-9)
        val assault = defs["tactic_assault"]!!
        assertEquals("close_combat", assault.phase); assertEquals(0.25, assault.attacker, 1e-9)
        assertEquals("", defs["tactic_cc_withdraw"]!!.phase, "phase = no goes back to the standard phase")
        assertEquals("close_combat", defs["tactic_cc_attack"]!!.displayPhase)
        assertFalse(defs["tactic_blitz"]!!.active)
        assertEquals(0.5, defs["tactic_encirclement"]!!.combatWidth, 1e-9)
        assertEquals(-0.1, defs["tactic_urban_defense"]!!.attackerOrgDamage, 1e-9)
        // every picture exists in the install
        for (t in defs.tactics.values) assertTrue(root.file(t.iconPath).isFile, "${t.id}: missing ${t.iconPath}")
    }

    @Test
    fun everyTriggerOfTheFileIsUnderstood() {
        need()
        TacticTriggers.unknown.clear()
        val rng = Random(7)
        repeat(300) {
            val phases = listOf("") + defs.phases
            val c = ctx(rng.nextBoolean(), phases[rng.nextInt(phases.size)], rng.nextInt(6), rng.nextInt(5) - 2, setOf("trickster", "panzer_leader", "defensive_doctrine").filter { rng.nextBoolean() }.toSet(),
                defs.tactics.keys.filter { rng.nextBoolean() }.toSet(), rng.nextDouble(), rng.nextBoolean(), rng.nextBoolean(), rng.nextDouble() * 0.3, listOf("urban", "plains", "forest")[rng.nextInt(3)], rng.nextBoolean(),
                listOf("GER", "JAP", "SOV", "CZE")[rng.nextInt(4)], rng.nextInt(10), setOf("engineer", "light_flame_tank").filter { rng.nextBoolean() }.toSet())
            for (t in defs.tactics.values) { TacticTriggers.holds(t.trigger, c); TacticTriggers.weight(t, c) }
        }
        assertTrue(TacticTriggers.unknown.isEmpty(), "unknown triggers: ${TacticTriggers.unknown}")
    }

    // ------------------------------------------------------------------ eligibility and picks

    @Test
    fun theStandardPhaseOffersTheBasicTacticsAndTheSkillGatedOnesOnlyWithSkill() {
        need()
        val ts = TacticSystem(defs, 12, 0.35)
        val a0 = ids(ts.eligible(ctx(true)))
        assertTrue("tactic_basic_attack" in a0)
        assertFalse("tactic_assault" in a0, "needs artillery")
        assertFalse("tactic_blitz" in a0, "needs to be enabled")
        assertTrue("tactic_shock" in a0)
        val d0 = ids(ts.eligible(ctx(false)))
        assertTrue("tactic_basic_defend" in d0)
        assertFalse("tactic_counterattack" in d0, "needs skill advantage")
        assertTrue("tactic_counterattack" in ids(ts.eligible(ctx(false, adv = 1, skill = 2))))
        assertTrue("tactic_assault" in ids(ts.eligible(ctx(true, art = 0.2))))
        // enabled by a doctrine: blitz needs hardness above 0.5 and a skilled or panzer commander
        assertFalse("tactic_blitz" in ids(ts.eligible(ctx(true, hardness = 0.7, skill = 3))), "not enabled")
        assertTrue("tactic_blitz" in ids(ts.eligible(ctx(true, hardness = 0.7, skill = 3, enabled = setOf("tactic_blitz")))))
        assertFalse("tactic_blitz" in ids(ts.eligible(ctx(true, hardness = 0.3, skill = 3, enabled = setOf("tactic_blitz")))), "soft division: no blitz")
        // the nation-bound ones
        assertTrue("tactic_banzai_charge" in ids(ts.eligible(ctx(true, tag = "JAP"))))
        assertFalse("tactic_banzai_charge" in ids(ts.eligible(ctx(true, tag = "GER"))))
        // the commander's trait adds weight: panzer experts weigh double for encirclement
        val enc = defs["tactic_encirclement"]!!
        assertEquals(4.0, TacticTriggers.weight(enc, ctx(true)), 1e-9)
        assertEquals(8.0, TacticTriggers.weight(enc, ctx(true, traits = setOf("panzer_expert"))), 1e-9)
        // urban assault penalty: factor 0.2 outside cities
        assertEquals(2.0 * 0.2, TacticTriggers.weight(defs["tactic_assault"]!!, ctx(true, art = 0.2)), 1e-9)
        assertEquals(2.0, TacticTriggers.weight(defs["tactic_assault"]!!, ctx(true, art = 0.2, terrain = "urban")), 1e-9)
    }

    @Test
    fun aPhaseLimitsThePickToItsOwnTactics() {
        need()
        val ts = TacticSystem(defs, 12, 0.35)
        val cc = ids(ts.eligible(ctx(true, phase = "close_combat")))
        assertEquals(setOf("tactic_cc_attack", "tactic_cc_storm", "tactic_cc_withdraw"), cc)
        val ccd = ids(ts.eligible(ctx(false, phase = "close_combat")))
        assertEquals(setOf("tactic_cc_defend", "tactic_cc_local_strong_point"), ccd)
        // seize bridge needs a river crossing and a skilled commander
        assertFalse("tactic_seize_bridge" in ids(ts.eligible(ctx(true, skill = 4))))
        assertTrue("tactic_seize_bridge" in ids(ts.eligible(ctx(true, skill = 4, river = true))))
    }

    @Test
    fun picksAreDeterministicAndCountersAreMarked() {
        need()
        val ts = TacticSystem(defs, 12, 0.35)
        val a = ctx(true); val d = ctx(false)
        val p1 = ts.pick(a, d, 0, TacticSystem.rng(5)); val p2 = ts.pick(a, d, 0, TacticSystem.rng(5))
        assertEquals(p1.first?.id, p2.first?.id); assertEquals(p1.second?.id, p2.second?.id)
        // basic attack is countered by the counterattack
        var countered = 0; var seen = 0
        for (seed in 0L until 400L) {
            val (pa, pd) = ts.pick(ctx(true), ctx(false, adv = 1, skill = 2), -1, TacticSystem.rng(seed))
            if (pa?.id == "tactic_basic_attack" && pd?.id == "tactic_counterattack") { seen++; assertTrue(pa.countered); assertFalse(pd.countered); countered++ }
        }
        assertTrue(seen > 20, "the pair came up $seen times")
        // the commander with the advantage finds the counter more often: with advantage 2 (70 percent) the counterattack is picked against basic attack nearly always
        var counters = 0; var basic = 0
        for (seed in 0L until 600L) {
            val (pa, pd) = ts.pick(ctx(true), ctx(false, adv = 2, skill = 3), -2, TacticSystem.rng(seed))
            if (pa?.id == "tactic_basic_attack") { basic++; if (pd?.id == "tactic_counterattack") counters++ }
        }
        assertTrue(basic > 50 && counters.toDouble() / basic > 0.6, "counter picked $counters of $basic")
    }

    @Test
    fun effectsAddUpAndACounteredTacticDoesNothing() {
        need()
        val ts = TacticSystem(defs, 12, 0.35)
        val e = ts.effects(TacticPick("tactic_assault", false), TacticPick("tactic_basic_defend", false))
        // attacker: assault +0.25 and defend +0 on the attacker; defender: basic_defend 0.05 defender
        assertEquals(1.25, e.attDamage, 1e-9); assertEquals(1.05, e.defDamage, 1e-9); assertEquals("close_combat", e.phase)
        val c = ts.effects(TacticPick("tactic_assault", true), TacticPick("tactic_counterattack", false))
        assertEquals(1.0, c.attDamage, 1e-9, "countered assault: no bonus"); assertEquals(1.25, c.defDamage, 1e-9); assertNull(c.phase, "and no phase change")
        val w = ts.effects(TacticPick("tactic_encirclement", false), null)
        assertEquals(0.5, w.width, 1e-9)
        val sf = ts.effects(TacticPick("tactic_sf_storm", false), TacticPick("tactic_urban_defense", false))
        assertEquals(-0.05, sf.defOrg, 1e-9, "street fighting: the storming side's defender_org_damage_modifier")
        assertEquals("street_fighting", sf.phase)
    }

    // ------------------------------------------------------------------ doctrines unlock tactics

    @Test
    fun doctrinesEnableTheirTactics() {
        need()
        val dd = DoctrineDefs.load(root)
        assertTrue("tactic_unexpected_thrust" in dd.grand["new_mobile_warfare"]!!.tactics)
        assertTrue(dd.grand.values.any { it.milestoneTactics.any { m -> m.isNotEmpty() } })
        assertTrue("tactic_overwhelming_fire" in dd.subs["mobile_infantry"]!!.tactics)
        val st = DoctrineState()
        st.grand = "new_mobile_warfare"
        assertTrue("tactic_unexpected_thrust" in st.tactics(dd))
        assertFalse("tactic_overwhelming_fire" in st.tactics(dd))
        st.picks["infantry"] = DoctrinePick("mobile_infantry", 0.0)
        assertTrue("tactic_overwhelming_fire" in st.tactics(dd))
    }

    // ------------------------------------------------------------------ forts, rivers, unit terrain

    private class Fx(val data: GameData, val graph: ProvinceGraph, val model: MapModel, val world: MilitaryWorld)

    private fun fx(tags: List<String> = listOf("GER", "CZE", "POL")): Fx {
        val date = GameDate.START_1936
        val data = GameData(root)
        val map = ProvinceMapCache.loadOrBuild(root, data.provinces, null)
        val model = MapModel(data, map, date)
        val blocked = data.states.values.filter { it.impassable }.flatMap { it.provinces }.toSet()
        val graph = ProvinceGraph.build(root, data.provinces, map, null, blocked)
        return Fx(data, graph, model, MilitaryWorld.create(root, graph, date, tags))
    }

    private val shared by lazy { fx() }

    @Test
    fun riversBetweenProvincesComeFromRiversBmp() {
        need()
        val g = shared.graph
        val r = g.rivers
        println("river borders: ${r.size}, large ${r.large()}")
        assertTrue(r.size in 800..30000, "plausible number of river borders: ${r.size}")
        assertTrue(r.large() in 20..r.size / 2, "large rivers: ${r.large()}")
        // every river border is a pair of neighbouring land provinces (or a coast), never a pair far apart
        var land = 0; var crossing = 0
        for (p in 0 until g.size) if (g.isLand(p)) for (n in g.landNeighbours(p)) if (n > p) { land++; if (g.riverBetween(p, n) > 0) crossing++ }
        println("land borders $land, with a river $crossing")
        assertTrue(crossing > land / 50 && crossing < land * 0.7, "share of land borders with rivers: $crossing / $land")
        // symmetric
        for (p in 0 until g.size) if (g.isLand(p)) for (n in g.landNeighbours(p)) assertEquals(g.riverBetween(p, n), g.riverBetween(n, p))
    }

    @Test
    fun startingFortsComeFromTheStateHistory() {
        need()
        val data = shared.data
        var levels = 0; var provs = 0
        for (st in data.states.values) {
            val snap = st.at(GameDate.START_1936)
            for ((p, m) in snap.provinceBuildings) { val b = m["bunker"] ?: 0; if (b > 0) { provs++; levels += b; assertTrue(p in st.provinces, "bunker province $p belongs to state ${st.id}") } }
        }
        println("land forts at 1936: $provs provinces, $levels levels")
        assertTrue(provs in 10..400, "provinces with a bunker: $provs")
        assertTrue(levels >= provs)
    }

    @Test
    fun unitTerrainModifiersAreReadFromTheUnitFiles() {
        need()
        val b = shared.world.battalions
        val lightTank = b["light_armor"] ?: b["medium_armor"]!!
        val m = lightTank.terrainMods
        println("${lightTank.id}: $m")
        assertTrue(m.isNotEmpty(), "armour has terrain modifiers")
        assertTrue(m.getValue("forest").first < 0.0 || m.getValue("mountain").first < 0.0, "tanks attack worse in rough terrain")
        assertTrue(b.values.count { it.terrainMods.isNotEmpty() } >= 10)
    }

    // ------------------------------------------------------------------ a real war

    private class W(val model: MapModel, val world: MilitaryWorld, val orders: OrderManager, val sim: WarSim, val land: LandSystems) { var day = 1000L }

    private fun war(): W {
        val date = GameDate.START_1936
        val data = GameData(root)
        val map = ProvinceMapCache.loadOrBuild(root, data.provinces, null)
        val model = MapModel(data, map, date)
        val blocked = data.states.values.filter { it.impassable }.flatMap { it.provinces }.toSet()
        val graph = ProvinceGraph.build(root, data.provinces, map, null, blocked)
        val world = MilitaryWorld.create(root, graph, date, listOf("GER", "CZE"))
        val om = OrderManager(world)
        val sim = WarSim(world, om, model, WarBook(), WarSim.combatFor(root, world) { graph.terrainName(it) }, { "GER" }, { graph.terrainName(it) }, { "P$it" }, { it })
        om.gate = { d, to -> sim.gate(d, to) }
        om.onArrive = { d, to -> sim.onArrive(d, to) }
        val land = LandSystems(world, LandDefs.load(root, data.techs, world.battalions, world.equipment), DoctrineDefs.load(root), CommanderDefs.loadCached(root), LandDefines.load(root))
        land.playerTag = "GER"
        land.startOf = { data.countryStart(it) }
        land.researchedOf = { t -> data.countryStart(t)?.let { Techs.researched(it, date) } ?: emptySet() }
        land.book = { sim.armies.book }
        land.idleOf = { d -> sim.isIdle(d) }
        world.land = land
        val w = W(model, world, om, sim, land)
        sim.dayProvider = { w.day }
        sim.ai.enabled = false   // the defenders hold their ground
        return w
    }

    private fun run(w: W, hours: Int) { repeat(hours) { w.orders.advance(1.0 / 24.0); w.sim.advance(1.0 / 24.0) } }

    private fun openBattle(w: W): Battle {
        assertTrue(w.sim.declareWar("GER", "CZE"))
        val prague = w.model.capitalProvince("CZE")!!
        val g = w.world.graph
        fun dist(a: Int) = g.centre(a).let { p -> g.centre(prague).let { q -> Math.hypot((p.x - q.x).toDouble(), (p.y - q.y).toDouble()) } }
        val near = w.world.divisionsOf("GER").sortedBy { dist(it.province) }.take(12)
        w.orders.issue(near, prague, { w.sim.canEnter("GER", it) })
        var guard = 0
        while (w.sim.battles.isEmpty() && guard++ < 24 * 40) run(w, 6)
        assertTrue(w.sim.battles.isNotEmpty(), "a battle started")
        return w.sim.battles.values.first()
    }

    @Test
    fun aRealBattlePicksTacticsEveryTwelveHoursAndFillsItsFront() {
        need()
        val w = war()
        assertNotNull(w.sim.combat.tactics, "combatFor loads the tactics")
        val b = openBattle(w)
        run(w, 1)
        assertNotNull(b.tacticA, "attackers picked a tactic in the first hour"); assertNotNull(b.tacticD)
        assertTrue(defs[b.tacticA!!.id]!!.isAttacker); assertFalse(defs[b.tacticD!!.id]!!.isAttacker)
        assertTrue(b.frontA.isNotEmpty() && b.frontD.isNotEmpty())
        assertTrue(b.width > 0)
        val seen = HashSet<Int>()
        val first = b.nextSwap
        run(w, 14)
        if (!b.finished) { assertTrue(b.nextSwap > first, "the second pick happened"); seen.add(b.nextSwap) }
        println("battle ${b.province}: ${b.tacticA?.id} vs ${b.tacticD?.id}, phase '${b.phase}', width ${b.width}, front ${b.frontA.size}/${b.frontD.size}, hours ${b.hours}")
    }

    @Test
    fun theBattleStateSurvivesASaveAndLoad() {
        need()
        val w = war()
        val b = openBattle(w)
        run(w, 30)
        if (w.sim.battles.isEmpty()) return
        val live = w.sim.battles.values.first()
        val state = w.sim.toSave()
        val bs = state.battles.first { it.id == live.id }
        assertEquals(live.tacticA?.id, bs.tacticA); assertEquals(live.tacticD?.id, bs.tacticD); assertEquals(live.phase, bs.phase); assertEquals(live.nextSwap, bs.nextSwap)
        assertEquals(live.frontA.map { it.id }, bs.frontA.toList())
        // through JSON
        val json = io.cwmobile.game.SaveData("GER", null, 1936, 1, 1, 0.0, emptyList(), null, 0, 1, military = MilitarySave(emptyMap(), emptyList(), state)).toJson()
        val back = io.cwmobile.game.SaveData.fromJson(json)!!.military!!.war!!
        val b2 = back.battles.first { it.id == live.id }
        assertEquals(bs.tacticA, b2.tacticA); assertEquals(bs.tacticAx, b2.tacticAx); assertEquals(bs.tacticD, b2.tacticD); assertEquals(bs.phase, b2.phase)
        assertEquals(bs.nextSwap, b2.nextSwap); assertEquals(bs.frontA.toList(), b2.frontA.toList()); assertEquals(bs.frontD.toList(), b2.frontD.toList())
        // restoring into the same world brings the tactics back
        val hours = live.hours; val ta = live.tacticA?.id; val td = live.tacticD?.id; val ph = live.phase; val ns = live.nextSwap; val fa = live.frontA.map { it.id }
        w.sim.restore(back)
        val r = w.sim.battles.values.first { it.id == live.id }
        assertEquals(hours, r.hours); assertEquals(ta, r.tacticA?.id); assertEquals(td, r.tacticD?.id); assertEquals(ph, r.phase); assertEquals(ns, r.nextSwap)
        assertEquals(fa, r.frontA.map { it.id })
        assertTrue(r.damageA > 0.0 && r.damageD > 0.0)
        assertTrue(b.hours >= 0)
    }

    @Test
    fun divisionsDigInWhileStandingStillAndLoseItWhenTheyMove() {
        need()
        val w = war()
        val d = w.world.divisionsOf("GER").first()
        assertEquals(0.0, d.digIn, 1e-12)
        val speed = w.land.digSpeed(d); val cap = w.land.digCap(d)
        assertEquals(1.0, speed, 1e-9, "UNIT_DIGIN_SPEED"); assertTrue(cap >= 5.0)
        w.sim.digDaily(); w.sim.digDaily(); w.sim.digDaily()
        assertEquals(Math.min(cap, 3 * speed), d.digIn, 1e-9, "three days of digging")
        repeat(10) { w.sim.digDaily() }
        assertEquals(cap, d.digIn, 1e-9, "capped at UNIT_DIGIN_CAP")
        // an order makes it lose everything
        val to = w.world.graph.landNeighbours(d.province).first { w.sim.canEnter("GER", it) }
        assertTrue(w.orders.issue(listOf(d), to, { true }) > 0)
        w.sim.digDaily()
        assertEquals(0.0, d.digIn, 1e-12)
        // combat reads the level
        d.digIn = 3.0
        assertEquals(3.0, w.sim.combat.digOf(d), 1e-12)
        assertEquals(0.06, w.sim.combat.defs.digInFactor * 3.0, 1e-12, "DIG_IN_FACTOR 0.02 per level")
    }

    @Test
    fun defendersKeepTheirDigInInABattleAndAttackersLoseIt() {
        need()
        val w = war()
        val b = openBattle(w)
        for (d in b.defenders) d.digIn = 4.0
        for (d in b.attackers) d.digIn = 4.0
        w.sim.digDaily()
        assertTrue(b.defenders.filter { !it.removed }.all { it.digIn == 4.0 }, "defenders in battle keep it")
        assertTrue(b.attackers.filter { !it.removed }.all { it.digIn == 0.0 }, "attackers have orders and lose it")
        val c = w.sim.combat
        run(w, 1)
        if (!b.finished) assertEquals(b.frontD.map { 4.0 }.average(), b.digInAvg, 1e-9)
        // the same battle with a fort: the attackers' multiplier falls by 15 percent a level
        val before = c.attackMultiplier(b, 0)
        w.sim.fortLevelOf = { 2 }
        assertEquals(before - 0.3, c.attackMultiplier(b, 0), 1e-9)
        w.sim.fortLevelOf = { 0 }
    }
}
