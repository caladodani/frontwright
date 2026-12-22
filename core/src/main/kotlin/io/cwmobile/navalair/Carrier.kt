package io.cwmobile.navalair

import java.util.Random

/**
 * Carrier air groups and naval strikes (SIMPLIFIED, none of it is the PC rule; the numbers come from the game's NAir defines and the airframe
 * and ship equipment files).
 *
 *  - Capacity: a carrier holds `carrier_size` (summed over its deck modules) x `CARRIER_SIZE_STAT_INCREMENT` planes. The `history/units` air OOB
 *    names air groups after ships ("HMS Furious" = { cv_... }); a group whose ship exists is embarked on it, planes above the deck space stay
 *    ashore (the group is cut). Embarked wings move with the carrier, cannot rebase, and are lost with it.
 *  - Missions of an embarked wing (air superiority, naval strike) must lie within the airframe `air_range` of the carrier's province at the time
 *    they are given; a carrier that sails away from its region drops the mission (checked daily).
 *  - Naval strike (mission [AirMission.NAVAL_STRIKE], naval bombers only): once a day each wing flies [SORTIES_PER_DAY] sorties (the day divided by
 *    twice HOURS_DELAY_AFTER_EACH_COMBAT) with half of its planes at an enemy task force of the region that the owner has IDENTIFIED (see [Spotting]).
 *    Per sortie: the share of planes that find a target is `naval_strike_targetting x NAVAL_STRIKE_TARGETTING_TO_AMOUNT / 10`; the target's
 *    anti-air (`anti_air_attack` over 15 more) shoots down planes; enemy fighters on air superiority over the region add to that and cut the
 *    hits; damage is hits x `naval_strike_attack` x NAVAL_STRIKE_DAMAGE_TO_STR x [STRIKE_DAMAGE_SCALE] (0.3, this engine's tuning), spread
 *    over the ships by size, and organisation falls by NAVAL_STRIKE_DAMAGE_TO_ORG times that damage over the task force's strength.
 *  - Carriers in a naval battle: every CARRIER_HOURS_DELAY_AFTER_EACH_COMBAT hours the naval bomber wings of each carrier strike the enemy ships of
 *    the battle in the same way; the fighters on the enemy side's carriers defend with CARRIER_PERCENTAGE_DEFEND of their planes. The define
 *    NAVAL_STRIKE_CARRIER_MULTIPLIER (12) is NOT applied: the faster sortie rate stands in for it.
 *  - Not modelled: port strikes, torpedo/dive bomber differences, escort fighters of land strikes, fuel, weather, night, plane experience, carrier
 *    deck damage (a damaged carrier keeps its full group until it sinks), naval patrol and recon missions.
 */
const val SORTIES_PER_DAY = 3
const val STRIKE_READY_SHARE = 0.5
const val STRIKE_DAMAGE_SCALE = 0.3
const val STRIKE_TARGETING_DIV = 10.0
const val STRIKE_AA_HALF = 15.0

/** Task force carrying [ship], or null. */
fun NavalAirWorld.tfOfShip(shipId: Int): TaskForce? {
    for (t in tfs.values) for (s in t.ships) if (s.id == shipId) return t
    return null
}

fun NavalAirWorld.shipById(shipId: Int): Ship? = tfOfShip(shipId)?.ships?.firstOrNull { it.id == shipId }

/** Planes a carrier ship holds with all decks (stat `carrier_size` x CARRIER_SIZE_STAT_INCREMENT). */
fun NavalAirWorld.carrierCapacity(ship: Ship): Int = Math.round(ship.stats.carrierSize * defs.carrierSizeIncrement).toInt()

fun NavalAirWorld.carrierWings(shipId: Int): List<AirWing> = wings.values.filter { it.carrierShip == shipId }
fun NavalAirWorld.carrierPlanes(shipId: Int): Int = carrierWings(shipId).sumOf { it.planes }

/** The task force a carrier-based wing is with (null when the wing flies from land, or its carrier is gone). */
fun NavalAirWorld.carrierOf(w: AirWing): TaskForce? = if (w.carrierShip < 0) null else tfOfShip(w.carrierShip)

/** Province a wing flies from: the carrier's province or the province of its air base. */
fun NavalAirWorld.wingProvince(w: AirWing): Int = carrierOf(w)?.province ?: airBaseProvince(w.baseState)

/** Is the carrier alive and able to host its wings. */
private fun NavalAirWorld.carrierAlive(w: AirWing): Boolean {
    val t = carrierOf(w) ?: return false
    return t.ships.any { it.id == w.carrierShip && !it.sunk }
}

/** A carrier ship went down: its air group goes with it. */
internal fun NavalAirWorld.onShipLost(s: Ship, tf: TaskForce) {
    if (s.cls != ShipClass.CARRIER) return
    val gone = carrierWings(s.id)
    if (gone.isEmpty()) return
    val n = gone.sumOf { it.planes }
    for (x in gone) wings.remove(x.id)
    news(listOf(tf.owner), "$n aircraft were lost with ${s.name}")
}

/**
 * One strike sortie of [planes] aircraft of wing [x] against [target]; [cover] 0..1 is the strength of the defending fighters.
 * Returns the strength damage done. Mutates the target's ships, the wing's planes and the sunk ships.
 */
internal fun NavalAirWorld.strikeSortie(x: AirWing, planes: Double, target: TaskForce, cover: Double, rng: Random, attack: Double = x.navalAttack): Double {
    if (planes < 1.0 || target.alive.isEmpty()) return 0.0
    val d = defs
    val find = (x.navalTargeting * d.strikeTargeting / STRIKE_TARGETING_DIV).coerceIn(0.02, 0.9)
    val aa = target.alive.sumOf { it.stats.antiAir * it.strengthFraction }
    val loss = ((aa / (aa + STRIKE_AA_HALF)) * 0.5 * (1.0 + cover)).coerceIn(0.0, 0.8) * (0.7 + 0.6 * rng.nextDouble())
    val shot = planes * loss
    val hits = (planes - shot) * find * (1.0 - 0.6 * cover)
    val damage = hits * attack * d.strikeDamageStr * STRIKE_DAMAGE_SCALE
    // planes lost
    var n = Math.floor(shot).toInt(); if (rng.nextDouble() < shot - n) n++
    n = Math.min(n, x.planes)
    if (n > 0) { x.planes -= n; x.lost += n }
    if (damage <= 0.0) return 0.0
    // spread over the surface ships by size in a few packets
    val ships = target.alive
    val total = ships.sumOf { it.stats.maxStrength.coerceAtLeast(1.0) }
    val packets = Math.min(6, Math.max(1, ships.size * 2))
    var dealt = 0.0
    val sunk = ArrayList<Ship>()
    for (k in 0 until packets) {
        var r = rng.nextDouble() * total
        var pick = ships.last()
        for (s in ships) { r -= s.stats.maxStrength.coerceAtLeast(1.0); if (r <= 0.0) { pick = s; break } }
        if (pick.sunk) continue
        val dmg = damage / packets
        val before = pick.strength
        pick.strength = Math.max(0.0, pick.strength - dmg)
        dealt += before - pick.strength
        if (pick.strength <= 1e-9) { pick.sunk = true; pick.strength = 0.0; sunk.add(pick) }
    }
    if (dealt > 0.0) logger?.invoke("naval strike: ${x.name} (${x.owner}, ${if (x.onCarrier) "carrier" else "land"}) hit ${target.name}: ${"%.1f".format(dealt)} strength, ${n} planes lost")
    target.org = Math.max(0.0, target.org - dealt * d.strikeDamageOrg / Math.max(1.0, target.maxStrength) * NavalAirWorld.ORG_PER_STRENGTH)
    x.kills += sunk.size
    for (s in sunk) {
        news(listOf(target.owner, x.owner), "${s.name} (${target.name}) was sunk by aircraft of ${x.owner}")
        onShipLost(s, target)
    }
    if (target.alive.isEmpty()) removeTf(target)
    bump()
    return dealt
}

/** Strike cover over [region] for [victim]'s task forces: how much the enemy air superiority there protects its target (0..1). */
private fun NavalAirWorld.coverOver(region: Int, striker: String): Double {
    val s = superiority(region, striker)
    return if (s < 0.0) -s else 0.0
}

/** Daily naval strikes of wings on a NAVAL_STRIKE mission. */
internal fun NavalAirWorld.navalStrikeDaily(day: Long) {
    val strikers = wings.values.filter { it.mission == AirMission.NAVAL_STRIKE && it.planes > 0 && it.region != 0 }
    if (strikers.isEmpty()) return
    for (x in strikers) {
        val rg = strategic.region(x.region) ?: continue
        val rng = Random(day * 7919L + x.id * 31L)
        val eff = x.efficiency * (if (x.onCarrier) 1.0 else capacityFactor(x.baseState)) * airWar.efficiencyFactor(x.region, day) *
            (1.0 + airWar.wxMod(x.region, day, "naval_strike")).coerceIn(0.05, 1.0)
        // the enemy task forces at sea in the region that the owner has identified; docked ships are out of reach (no port strikes)
        val targets = tfs.values.filter { e ->
            e.alive.isNotEmpty() && atWar(x.owner, e.owner) && !graph.isLand(e.province) && e.province in rg.provinces && identified(x.owner, e)
        }
        if (targets.isEmpty()) continue
        val cover = coverOver(x.region, x.owner)
        for (k in 0 until SORTIES_PER_DAY) {
            val live = targets.filter { it.alive.isNotEmpty() && tfs[it.id] != null }
            if (live.isEmpty() || x.planes <= 0) break
            // the biggest target first: it is the one the reconnaissance reports best
            val t = live.maxByOrNull { it.power }!!
            strikeSortie(x, x.planes * STRIKE_READY_SHARE * eff, t, cover, rng)
        }
    }
}

/** Hourly: carriers in a naval battle launch their naval bombers at the enemy ships of the battle (every CARRIER_HOURS_DELAY hours). */
internal fun NavalAirWorld.carrierSorties() {
    val every = defs.carrierSortieHours
    for (b in battles.values.toList()) {
        if (b.hours % every != 0 || b.hours == 0) continue
        val rng = Random(b.seed * 31L + b.hours)
        for (side in 0..1) {
            val mine = if (side == 0) b.sideA else b.sideB
            val theirs = if (side == 0) b.sideB else b.sideA
            if (mine.isEmpty() || theirs.isEmpty()) continue
            val carriers = mine.flatMap { t -> t.alive.filter { it.cls == ShipClass.CARRIER }.map { it.id } }
            if (carriers.isEmpty()) continue
            val bombers = carriers.flatMap { carrierWings(it) }.filter { it.role == AirRole.NAVAL && it.planes > 0 }
            if (bombers.isEmpty()) continue
            // the enemy's fighters on its carriers in this battle defend
            val enemyFighters = theirs.flatMap { t -> t.alive.filter { it.cls == ShipClass.CARRIER }.map { it.id } }.flatMap { carrierWings(it) }
                .filter { it.role == AirRole.FIGHTER && it.planes > 0 }.sumOf { it.planes } * defs.carrierDefendShare
            for (x in bombers) {
                val live = theirs.filter { it.alive.isNotEmpty() && tfs[it.id] != null }
                if (live.isEmpty() || x.planes <= 0) break
                val strikers = x.planes * STRIKE_READY_SHARE
                val cover = (enemyFighters / (enemyFighters + strikers + 1e-9)).coerceIn(0.0, 0.8)
                val t = live[rng.nextInt(live.size)]
                strikeSortie(x, strikers, t, cover, rng)
                // the fighters over the strikers also shoot some bombers down
                if (enemyFighters > 0.0) {
                    val kill = Math.min(x.planes.toDouble(), strikers * cover * 0.1)
                    var n = Math.floor(kill).toInt(); if (rng.nextDouble() < kill - n) n++
                    if (n > 0) { x.planes -= Math.min(n, x.planes); x.lost += n }
                }
            }
        }
    }
}

/** Daily upkeep of embarked wings: lost carriers, missions out of range. */
internal fun NavalAirWorld.carrierDaily() {
    for (x in wings.values.toList()) {
        if (!x.onCarrier) continue
        if (!carrierAlive(x)) { wings.remove(x.id); continue }
        if (x.mission != AirMission.NONE && x.region != 0 && rangeKm(x, x.region) > x.range) { x.mission = AirMission.NONE; x.region = 0 }
    }
}
