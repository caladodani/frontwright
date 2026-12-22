package io.cwmobile.military

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pure rule tests of the combat depth stage (fronts and reserves, forts, rivers, dig-in, terrain, tactics effects, air, equipment): hand-computed, no game data. */
class CombatDepthTest {
    private fun stats(soft: Double = 10.0, hard: Double = 0.0, def: Double = 5.0, bt: Double = 0.0, org: Double = 50.0, hp: Double = 100.0, width: Int = 10) =
        TemplateStats("t", 9, 0, 1000, hp, org, width, 4.0, soft, hard, 0.0, 0.0, def, bt, 0.0, 0.0, 1.0, emptyList())

    private val tpl = DivisionTemplate("t", emptyList(), emptyList(), null, false, null, null)
    private fun div(id: Int, owner: String, province: Int) = Division(id, owner, tpl, province, 1.0, 1.0, "d$id", 0.0, 1.0, null, emptyList())

    private fun combat(vals: Map<String, Double> = emptyMap(), width: Int = 30, atkMod: Double = 0.0, st: (Division) -> TemplateStats = { stats() }) =
        LandCombat(CombatDefines(vals), st, { width }, { atkMod })

    private fun battle(c: LandCombat, na: Int, nd: Int, origin: (Int) -> Int = { 100 + it }): Battle {
        val b = Battle(1, 5, 42L)
        for (i in 1..na) { val d = div(i, "A", origin(i)); b.attackers.add(d); b.origin[d.id] = d.province }
        for (i in 1..nd) b.defenders.add(div(100 + i, "D", 5))
        return b
    }

    // ------------------------------------------------------------------ front line and reserves

    @Test
    fun fillsTheWidthAndKeepsTheRestInReserve() {
        val c = combat(width = 30)
        val b = battle(c, 6, 6)
        c.refillFront(b, 0, null); c.refillFront(b, 1, null)
        assertEquals(3, b.frontA.size, "30 width / 10 per division")
        assertEquals(3, c.reserves(b, 0).size)
        assertEquals(listOf(1, 2, 3), b.frontA.map { it.id }, "order kept")
    }

    @Test
    fun aFreeSlotIsTakenByAReserveWithTheReinforceChance() {
        // chance 1.0: the reserve enters at once; chance 0: it never does (the front is not empty)
        val sure = combat(mapOf("REINFORCE_CHANCE" to 1.0), width = 30)
        val b = battle(sure, 6, 6)
        sure.refillFront(b, 0, null)
        b.frontA[0].organisation = 0.0   // broke
        sure.refillFront(b, 0, TacticSystem.rng(1))
        assertEquals(3, b.frontA.size)
        assertTrue(b.frontA.any { it.id == 4 }, "reserve 4 stepped up")

        val never = combat(mapOf("REINFORCE_CHANCE" to 0.0), width = 30)
        val b2 = battle(never, 6, 6)
        never.refillFront(b2, 0, null)
        b2.frontA[0].organisation = 0.0
        never.refillFront(b2, 0, TacticSystem.rng(1))
        assertEquals(2, b2.frontA.size, "no chance, no replacement")
        // an empty front always fills
        for (d in b2.frontA) d.organisation = 0.0
        never.refillFront(b2, 0, TacticSystem.rng(1))
        assertEquals(listOf(4, 5, 6), b2.frontA.map { it.id }, "the reserve fills an empty front at once")
    }

    @Test
    fun reinforceChanceGrowsWithSpeedAboveInfantry() {
        val slow = combat(mapOf("REINFORCE_CHANCE" to 0.02, "SPEED_REINFORCEMENT_BONUS" to 0.01), st = { stats() })   // speed 4 km/h = infantry
        val d = div(1, "A", 1)
        assertEquals(0.02, slow.reinforceChance(d), 1e-12)
        val fast = combat(mapOf("REINFORCE_CHANCE" to 0.02, "SPEED_REINFORCEMENT_BONUS" to 0.01), st = { TemplateStats("t", 9, 0, 1000, 100.0, 50.0, 10, 12.0, 10.0, 0.0, 0.0, 0.0, 5.0, 0.0, 0.0, 0.0, 1.0, emptyList()) })
        // 12 km/h = 200 percent above infantry: +0.01 x 2
        assertEquals(0.04, fast.reinforceChance(d), 1e-12)
    }

    @Test
    fun theTacticWidthChangesTheFrontSize() {
        val c = combat(width = 30)
        val b = battle(c, 6, 6)
        b.widthMod = 0.5   // +50 percent: 45 width
        assertEquals(45, c.effectiveWidth(b))
        c.refillFront(b, 0, null)
        assertEquals(4, b.frontA.size)
        b.widthMod = -0.25
        assertEquals(23, c.effectiveWidth(b))
    }

    // ------------------------------------------------------------------ forts, rivers, dig-in, flanking, unit terrain

    @Test
    fun fortLevelsCutTheAttackOfTheAttackersOnly() {
        val c = combat()
        val b = battle(c, 1, 1)
        c.fortOf = { 2 }
        assertEquals(1.0 - 0.15 * 2, c.attackMultiplier(b, 0), 1e-12, "BASE_FORT_PENALTY -0.15 per level")
        assertEquals(1.0, c.attackMultiplier(b, 1), 1e-12, "the defenders are not slowed by their own fort")
    }

    @Test
    fun riverCrossingPenaltyFollowsTheRiverBetweenOriginAndTarget() {
        val c = combat()
        val b = battle(c, 3, 1) { 100 + it }   // origins 101, 102, 103
        c.riverOf = { a, _ -> when (a) { 101 -> 1; 102 -> 2; else -> 0 } }
        assertEquals(-0.3, c.riverPenalty(b, b.attackers[0]), 1e-12)
        assertEquals(-0.6, c.riverPenalty(b, b.attackers[1]), 1e-12)
        assertEquals(0.0, c.riverPenalty(b, b.attackers[2]), 1e-12)
        assertEquals(-0.3, c.divisionExtra(b, b.attackers[0], 0, null), 1e-12)
    }

    @Test
    fun digInBoostsTheDefendersByTheDigInFactor() {
        val c = combat()
        val b = battle(c, 1, 1)
        c.digOf = { 4.0 }
        // DIG_IN_FACTOR 0.02 per level
        assertEquals(0.08, c.divisionExtra(b, b.defenders[0], 1, null), 1e-12)
        assertEquals(0.08, c.divisionDefenceExtra(b, b.defenders[0], 1, null), 1e-12)
        assertEquals(0.0, c.divisionExtra(b, b.attackers[0], 0, null), 1e-12, "attackers do not dig in")
    }

    @Test
    fun flankedDefendersLoseDefenceInProportionToTheDirections() {
        val c = combat()
        val b = battle(c, 3, 1) { 100 + it }
        // 3 directions, FLANKED_PROVINCES_COUNT 3: the full MULTIPLE_COMBATS_PENALTY -0.5
        assertEquals(-0.5, c.divisionDefenceExtra(b, b.defenders[0], 1, null), 1e-12)
        val b2 = battle(c, 3, 1) { 100 }   // all from one province: no penalty
        assertEquals(0.0, c.divisionDefenceExtra(b2, b2.defenders[0], 1, null), 1e-12)
        val b3 = battle(c, 2, 1) { 100 + it }   // two directions: half of the full penalty
        assertEquals(-0.25, c.divisionDefenceExtra(b3, b3.defenders[0], 1, null), 1e-12)
    }

    @Test
    fun unitTerrainModifiersAreAveragedOverTheRegiments() {
        val inf = BattalionDef("infantry", "infantry", false, true, 2.0, 1000.0, 25.0, 60.0, null, 0.06, 90.0, emptyMap(), emptyMap(), terrainMods = mapOf("forest" to (0.1 to 0.2)))
        val tank = BattalionDef("tank", "armor", false, true, 2.0, 500.0, 25.0, 60.0, null, 0.06, 90.0, emptyMap(), emptyMap(), terrainMods = mapOf("forest" to (-0.3 to -0.1), "mountain" to (-0.5 to 0.0)))
        val c = combat()
        c.battalions = mapOf("infantry" to inf, "tank" to tank)
        val t = DivisionTemplate("mix", listOf(TemplateSlot("infantry", 0, 0), TemplateSlot("infantry", 0, 1), TemplateSlot("tank", 1, 0), TemplateSlot("tank", 1, 1)), emptyList(), null, false, null, null)
        val d = Division(9, "A", t, 1, 1.0, 1.0, "m", 0.0, 1.0, null, emptyList())
        val f = c.unitTerrain(d, "forest")
        assertEquals(-0.1, f[0], 1e-12); assertEquals(0.05, f[1], 1e-12)
        assertEquals(-0.25, c.unitTerrain(d, "mountain")[0], 1e-12)
        assertEquals(0.0, c.unitTerrain(d, "plains")[0], 1e-12)
        // it enters the division extra for both sides
        val b = Battle(1, 5, 1L); b.attackers.add(d); b.origin[d.id] = 1
        assertEquals(-0.1, c.divisionExtra(b, d, 0, "forest"), 1e-12)
        assertEquals(0.05, c.divisionDefenceExtra(b, d, 0, "forest"), 1e-12)
    }

    // ------------------------------------------------------------------ whole hours: the extras change real outcomes

    private fun duel(c: LandCombat, hours: Int = 6, fort: Boolean = false): Pair<Double, Double> {
        val b = battle(c, 3, 3) { 100 }
        c.fortOf = { if (fort) 3 else 0 }
        var a = 0.0; var d = 0.0
        repeat(hours) { val r = c.hour(b); a += r.attackerOrgLost; d += r.defenderOrgLost }
        return a to d
    }

    @Test
    fun fortsMakeTheAttackersHurtLess() {
        val plain = duel(combat(width = 30, st = { stats(soft = 30.0, def = 10.0) }))
        val forted = duel(combat(width = 30, st = { stats(soft = 30.0, def = 10.0) }), fort = true)
        assertTrue(forted.second < plain.second * 0.8, "defender org lost ${plain.second} -> ${forted.second} behind forts")
    }

    @Test
    fun tacticsMultiplyTheDamageADoes() {
        val c = combat(width = 30, st = { stats(soft = 30.0, def = 10.0) })
        val b1 = battle(c, 3, 3) { 100 }
        val b2 = battle(c, 3, 3) { 100 }
        b2.damageA = 1.5
        var plain = 0.0; var strong = 0.0
        repeat(5) { plain += c.hour(b1).defenderOrgLost; strong += c.hour(b2).defenderOrgLost }
        assertTrue(strong > plain * 1.3, "damage x1.5: $plain -> $strong")
        // same hour: identical rolls, the multiplier scales the damage exactly (no tactics system, so hour() leaves damageA alone)
        assertEquals(1.5, strong / plain, 0.01)
    }

    @Test
    fun theOrgDamageModifierOfATacticScalesOnlyOrganisation() {
        val c = combat(width = 30, st = { stats(soft = 30.0, def = 10.0) })
        val b1 = battle(c, 3, 3) { 100 }
        val b2 = battle(c, 3, 3) { 100 }
        b2.orgModA = -0.5
        val r1 = c.hour(b1); val r2 = c.hour(b2)
        assertEquals(r1.defenderStrLost, r2.defenderStrLost, 1e-12)
        assertEquals(r1.defenderOrgLost * 0.5, r2.defenderOrgLost, 1e-9)
    }

    // ------------------------------------------------------------------ air support

    @Test
    fun casPlanesAreCappedPerEnemyWidthAndShotDownUnderEnemySuperiority() {
        val c = combat(mapOf("LAND_AIR_COMBAT_MAX_PLANES_PER_ENEMY_WIDTH" to 3.0), width = 30)
        val b = battle(c, 3, 3) { 100 }
        c.refillFront(b, 0, null); c.refillFront(b, 1, null)
        c.casOf = { _, side -> if (side == 0) AirStrike(500.0, 6.0) else null }
        // three enemy divisions of width 10 = 30: at most 90 planes
        assertEquals(90.0, c.airReport(b, 0, b.frontD).engaged, 1e-9)
        assertEquals(0.0, c.airReport(b, 1, b.frontA).engaged, 1e-9, "the defenders have no planes")
        c.casOf = { _, _ -> AirStrike(50.0, 6.0) }
        c.superiorityOf = { _, _ -> -0.5 }
        assertEquals(25.0, c.airReport(b, 0, b.frontD).engaged, 1e-9, "50 planes x (1 - 0.5)")
        c.superiorityOf = { _, _ -> -2.0 }
        assertEquals(5.0, c.airReport(b, 0, b.frontD).engaged, 1e-9, "never fewer than 10 percent")
    }

    @Test
    fun closeAirSupportHurtsTheEnemyFront() {
        val st = { _: Division -> stats(soft = 0.0, def = 10.0) }   // no ground attack at all: only the planes hurt
        val c = combat(width = 30, st = st)
        c.casOf = { _, side -> if (side == 0) AirStrike(90.0, 10.0) else null }
        val b = battle(c, 3, 3) { 100 }
        var org = 0.0; var str = 0.0
        repeat(10) { val r = c.hour(b); org += r.defenderOrgLost; str += r.defenderStrLost }
        assertTrue(org > 0.0 && str > 0.0, "CAS alone does damage: org $org str $str")
        assertNotNull(b.airA); assertTrue(b.airA!!.engaged > 0.0)
        assertTrue(b.airD == null || b.airD!!.engaged == 0.0)
        // the attackers got nothing back
        assertEquals(0.0, b.attackers.sumOf { 1.0 - it.organisation }, 1e-12)
    }

    // ------------------------------------------------------------------ equipment losses

    @Test
    fun everyStrengthPointLostIsReportedForTheEquipment() {
        val c = combat(width = 30, st = { stats(soft = 30.0, def = 10.0) })
        val lost = HashMap<Int, Double>()
        c.onLoss = { d, f -> lost.merge(d.id, f, Double::plus) }
        val b = battle(c, 3, 3) { 100 }
        repeat(8) { c.hour(b) }
        val all = b.attackers + b.defenders
        for (d in all) assertEquals(1.0 - d.strength, lost[d.id] ?: 0.0, 1e-9, "${d.name}: reported loss equals the strength it lost")
        assertTrue(lost.values.sum() > 0.0)
    }

    @Test
    fun theWinChanceStillWorksWithTheNewFrontAndModifiers() {
        val c = combat(width = 30, st = { stats(soft = 30.0, def = 10.0) })
        val b = battle(c, 3, 3) { 100 }
        val even = c.winChance(b)
        c.fortOf = { 3 }
        // forts do not change the estimate by themselves unless a division is in the battle hour; the multiplier is read live
        val withFort = c.winChance(b)
        assertTrue(withFort < even, "forts lower the attacker's chance: $even -> $withFort")
        assertNull(b.tacticA)
    }
}
