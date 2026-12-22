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

/** Adversarial checks of the land systems over every country of the install at the 1936 and 1939 starts (skipped without the install). */
class LandReviewTest {
    class Fx(val data: GameData, val world: MilitaryWorld, val land: LandSystems, val techs: HashMap<String, HashSet<String>>)

    companion object {
        private val root = DataRoot.fromSystemProperty()
        private val cache = HashMap<Int, Fx?>()
        fun build(date: GameDate): Fx? = cache.getOrPut(date.year) {
            if (!root.isValid) return@getOrPut null
            val data = GameData(root)
            val map = ProvinceMapCache.loadOrBuild(root, data.provinces, null)
            val blocked = data.states.values.filter { it.impassable }.flatMap { it.provinces }.toSet()
            val graph = ProvinceGraph.build(root, data.provinces, map, null, blocked)
            val world = MilitaryWorld.create(root, graph, date, null)
            val land = LandSystems(world, LandDefs.load(root, data.techs), DoctrineDefs.load(root), CommanderDefs.loadCached(root), LandDefines.load(root))
            val techs = HashMap<String, HashSet<String>>()
            land.researchedOf = { t -> techs.getOrPut(t) { HashSet(data.countryStart(t, date)?.let { Techs.researched(it, date) } ?: emptySet()) } }
            land.startOf = { data.countryStart(it, date) }
            world.land = land
            Fx(data, world, land, techs)
        }
    }

    private fun each(body: (String, Fx) -> Unit) {
        assumeTrue(root.isValid, "Game install not present; skipping")
        for (date in listOf(GameDate.START_1936, GameDate(1939, 8, 14, 12))) body("${date.year}", build(date)!!)
    }

    @Test
    fun everyDivisionOfEveryCountryHasSaneStats() = each { y, f ->
        f.land.reset()
        var n = 0; var noGrand = HashSet<String>()
        for (d in f.world.divisions) {
            val s = f.land.statsOf(d)
            n++
            for ((k, v) in listOf("soft" to s.softAttack, "hard" to s.hardAttack, "def" to s.defense, "bt" to s.breakthrough, "org" to s.maxOrganisation, "hp" to s.maxStrength, "armor" to s.armor, "hardness" to s.hardness, "speed" to s.speedKmh, "pierce" to s.piercing, "ic" to s.icCost))
                assertTrue(v.isFinite() && v >= 0.0, "$y ${d.owner} ${d.template.name} $k=$v")
            assertTrue(s.hardness <= 1.0 + 1e-9, "$y ${d.owner} hardness ${s.hardness}")
            val lo = f.land.loadoutOf(d)
            for ((a, m) in lo.shares) assertEquals(1.0, m.values.sum(), 1e-6, "$y ${d.owner} $a loadout")
        }
        for (t in f.world.divisions.map { it.owner }.toSet()) { val lc = f.land.country(t); if (lc.doctrine.grand == null) noGrand.add(t) }
        println("$y: $n divisions ok; owners without a grand doctrine: ${noGrand.size} ${noGrand.take(12)}")
    }

    @Test
    fun extremeSpeedKeepsEverythingInRange() = each { y, f ->
        f.land.reset()
        val book = ArmyBook(); f.land.book = { book }
        for (tag in listOf("GER", "FRA", "SOV", "USA")) { val ids = f.world.divisionsOf(tag).take(6).map { it.id }; if (ids.isNotEmpty()) book.create(tag, ids)?.mode = ArmyMode.ATTACK }
        f.land.playerTag = "GER"
        val t0 = System.nanoTime()
        for (day in 1L..3000L) f.land.daily(day, { true })
        val ms = (System.nanoTime() - t0) / 1e6
        println("$y: 3000 daily ticks over ${f.world.divisions.size} divisions took $ms ms (${ms / 3000} per tick)")
        for (d in f.world.divisions) assertTrue(d.experience in 0.0..1.0, "xp ${d.experience}")
        for ((tag, lc) in f.land.countries) { assertTrue(lc.xp in 0.0..f.land.ld.maxArmyExperience + 1e-9, "$tag xp ${lc.xp}"); assertTrue(lc.xp.isFinite()) }
        for (a in book.armies.values) assertTrue(a.planning in 0.0..1.0)
        f.land.book = { null }
    }

    @Test
    fun aRecruitedCommanderSurvivesASave() = each { y, f ->
        f.land.reset()
        val ger = f.land.country("GER")
        f.land.loadCommanders(ger)
        val extra = f.land.commanders.characters.values.first { it.tag == "GER" && it.id !in ger.commanders }
        assertTrue(f.land.recruit("GER", extra.id))
        val save = f.land.toSave()
        val back = io.cwmobile.game.SaveData.fromJson(io.cwmobile.game.SaveData("GER", null, 1936, 3, 1, 0.0, emptyList(), null, 0, 1, military = MilitarySave(emptyMap(), emptyList(), null, null, save)).toJson())!!.military!!.land!!
        f.land.reset()
        f.land.restoreTemplates(back); f.land.restoreState(back)
        assertNotNull(f.land.country("GER").commanders[extra.id], "$y: the recruited commander is back after load")
    }

    @Test
    fun aCharacterWithTwoPortraitBlocksKeepsBothImages() = each { y, f ->
        val k = f.land.commanders.characters["GER_albert_kesselring"]!!
        assertNotNull(k.portraitLarge, "$y: large portrait"); assertNotNull(k.portraitSmall, "$y: small portrait")
    }

    @Test
    fun masteryGrowthDoesNotInvalidateDivisionStatsUntilARewardUnlocks() = each { y, f ->
        f.land.reset()
        f.land.playerTag = "GER"
        val lc = f.land.country("GER")
        lc.doctrine.picks.clear()
        f.land.addXp("GER", 200.0)
        assertEquals(null, f.land.pickSub("GER", "infantry", "mobile_infantry"))
        val d = f.world.divisionsOf("GER").first()
        f.land.statsOf(d)
        val stamp = lc.stamp; val dv = lc.doctrine.version; val v = f.land.version; val mv = f.land.masteryVersion
        f.land.daily(1, { true })
        assertTrue(lc.doctrine.picks["infantry"]!!.mastery > 0.0)
        assertEquals(stamp, lc.stamp, "$y: no rebuild of the modifiers") ; assertEquals(dv, lc.doctrine.version)
        assertTrue(f.land.masteryVersion > mv, "the doctrine window still hears about it")
        // the daily drill trickle of army experience does not make every open window rebuild
        assertEquals(v, f.land.version, "$y: version unchanged by a daily tick")
        // a reward that unlocks does change the modifiers
        lc.doctrine.picks["infantry"]!!.mastery = 99.9
        f.land.daily(2, { true }); f.land.daily(3, { true }); f.land.daily(4, { true })
        assertTrue(lc.doctrine.unlocked(f.land.doctrines, "infantry") >= 1)
        assertTrue(lc.stamp > stamp, "$y: the unlock rebuilt the modifiers")
    }

    @Test
    fun theLoadoutIsTheCacheOwner() = each { y, f ->
        f.land.reset()
        val d = f.world.divisionsOf("GER").first()
        val a = f.land.statsOf(d)
        assertTrue(a === f.land.statsOf(d), "cached")
        // a loadout swapped for another object with the same version number must not hit the old cache
        val lo = Loadout(); for ((arch, m) in f.land.loadoutOf(d).shares) lo.shares[arch] = LinkedHashMap(m)
        d.loadout = lo
        assertTrue(a !== f.land.statsOf(d), "$y: new loadout object, new stats")
    }
}
