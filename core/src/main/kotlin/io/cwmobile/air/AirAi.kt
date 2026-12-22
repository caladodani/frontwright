package io.cwmobile.air

import io.cwmobile.economy.CountryEco
import io.cwmobile.economy.EconomySim
import io.cwmobile.navalair.AirMission
import io.cwmobile.navalair.AirRole
import io.cwmobile.navalair.NavalAirWorld

/**
 * What the AI does with aircraft, an engine heuristic and NOT the PC AI:
 *  - Designs: for every airframe family a country can build on, when a newer airframe or newly researched modules let [PlaneDesigns.autoDesign] beat the
 *    best design it has by [DESIGN_MARGIN], it makes a new design ("Fighter 3") and from then on builds that.
 *  - Production: [AIR_SHARE] of the military factories (at war [AIR_SHARE_WAR]) go to the aircraft its wings need, split over the roles by the planes it flies
 *    in each role; a line of an older design moves to the best design of its role.
 *  - Wings: every [WING_DAYS] days a wing swaps to a better design of its role when the stockpile holds enough planes of it, and leftover stock of a
 *    design becomes a new wing of [NEW_WING_SIZE] planes at the air base with the most room.
 *  - Missions are given in [io.cwmobile.navalair.NavalAirAi].
 */
class AirAi(private val w: NavalAirWorld) {
    private val signature = HashMap<String, String>()
    private val families = listOf(
        "small_plane_airframe" to AirRole.FIGHTER, "small_plane_cas_airframe" to AirRole.CAS, "medium_plane_airframe" to AirRole.TACTICAL,
        "small_plane_naval_bomber_airframe" to AirRole.NAVAL, "large_plane_airframe" to AirRole.STRATEGIC,
    )
    private val carrierFamilies = listOf(
        "cv_small_plane_airframe" to AirRole.FIGHTER, "cv_small_plane_naval_bomber_airframe" to AirRole.NAVAL, "cv_small_plane_cas_airframe" to AirRole.CAS,
    )

    private fun roleName(r: AirRole) = when (r) { AirRole.FIGHTER -> "Fighter"; AirRole.CAS -> "CAS"; AirRole.TACTICAL -> "Tactical bomber"; AirRole.NAVAL -> "Naval bomber"; AirRole.STRATEGIC -> "Strategic bomber"; AirRole.RECON -> "Scout"; AirRole.OTHER -> "Plane" }

    /** Make the designs [tag] is missing (cheap when nothing was researched since the last call). */
    fun refreshDesigns(tag: String, withCarrier: Boolean) {
        val ds = w.designs ?: return
        val res = ds.researchedOf(tag)
        val sig = res.size.toString() + (if (withCarrier) "c" else "")
        if (signature[tag] == sig) return
        signature[tag] = sig
        for ((arch, role) in families + (if (withCarrier) carrierFamilies else emptyList())) {
            val frame = ds.newestAirframe(tag, arch) ?: continue
            val fit = ds.autoDesign(tag, frame, role)
            if (fit.isEmpty()) continue
            val set = ds.defs.compute(frame, ds.fitWithDefaults(frame, fit))
            if (set.role != role || set.errors.isNotEmpty()) continue
            val cur = ds.bestFor(tag, role, ds.defs.airframe(frame)?.carrier == true)
            val curScore = cur?.let { ds.scoreOf(ds.statsOf(it), role) }
            val sameFrame = cur != null && cur.airframe == frame
            val better = cur == null || !sameFrame || (curScore != null && ds.scoreOf(set, role) > curScore * DESIGN_MARGIN + 1.0)
            if (!better) continue
            if (ds.of(tag).any { it.airframe == frame && ds.fitWithDefaults(frame, it.modules) == ds.fitWithDefaults(frame, fit) }) continue
            ds.create(tag, ds.freeName(tag, roleName(role)), frame, fit)
        }
    }

    private fun hasCarrierWings(tag: String) = w.wings.values.any { it.owner == tag && it.onCarrier }

    /** Called by the economy AI before it plans the land equipment. */
    fun planProduction(sim: EconomySim, e: CountryEco) {
        val tag = e.tag
        if (tag == w.player()) return
        val ds = w.designs ?: return
        refreshDesigns(tag, hasCarrierWings(tag))
        val wings = w.wingsOf(tag)
        val atWar = w.wars.isAtWar(tag)
        if (wings.isEmpty()) return
        val share = if (atWar) AIR_SHARE_WAR else AIR_SHARE
        val budget = Math.min(Math.round(e.mil * share).toInt(), Math.max(0, e.mil - 2))
        if (budget <= 0) return
        // the planes it flies per role decide the split
        val weight = HashMap<Pair<AirRole, Boolean>, Double>()
        for (x in wings) if (x.role != AirRole.OTHER && x.role != AirRole.RECON) weight.merge(x.role to x.onCarrier, x.planes.toDouble(), Double::plus)
        if (weight.isEmpty()) return
        val total = weight.values.sum()
        val want = LinkedHashMap<String, Int>()   // design equipment id -> factories
        var given = 0
        for ((key, wt) in weight.entries.sortedByDescending { it.value }) {
            val d = ds.bestFor(tag, key.first, key.second) ?: ds.bestFor(tag, key.first, false) ?: continue
            val n = Math.max(1, Math.round(wt / total * budget).toInt())
            want.merge(d.id, n, Int::plus)
            given += n
        }
        // lines of designs that are not wanted any more (older designs of the same role) give their factories up
        for (l in e.lines.toList()) {
            val def = sim.defs.equipment[l.equipment] ?: continue
            if (sim.defs.categoryOf(def) != "air" || !l.equipment.startsWith("pd:")) continue
            if (l.equipment !in want) sim.removeLine(tag, l.id)
        }
        for ((id, n) in want) {
            val line = e.lines.firstOrNull { it.equipment == id }
            val free = sim.freeFactories(e)
            if (line == null) { if (free > 0) sim.addLine(tag, id, Math.min(n, free)) }
            else if (line.factories < n) sim.changeFactories(tag, line.id, Math.min(n - line.factories, free))
            else if (line.factories > n) sim.changeFactories(tag, line.id, n - line.factories)
        }
    }

    // ------------------------------------------------------------------ wings

    /** Every [WING_DAYS] days per AI country: better designs for wings, new wings from leftover stock. */
    fun daily(day: Long) {
        val ds = w.designs ?: return
        val me = w.player()
        val tags = w.wings.values.map { it.owner }.toSet()
        for (tag in tags) {
            if (tag == me) continue
            if (Math.floorMod(day + tag.hashCode(), WING_DAYS.toLong()) != 0L) continue
            if (w.wars.capitulated.contains(tag)) continue
            // conversions
            for (x in w.wingsOf(tag)) {
                val cur = x.designId ?: continue
                if (x.onCarrier || x.role == AirRole.OTHER) continue
                val best = ds.bestFor(tag, x.role, false) ?: continue
                if (best.id == cur) continue
                val bs = ds.scoreOf(ds.statsOf(best), x.role)
                val cs = ds.get(cur)?.let { ds.scoreOf(ds.statsOf(it), x.role) } ?: -1e9
                if (bs > cs * DESIGN_MARGIN + 1.0) w.airWar.convertWing(x, best.id)
            }
            // new wings from leftover stock
            for (role in listOf(AirRole.FIGHTER, AirRole.CAS, AirRole.TACTICAL, AirRole.NAVAL, AirRole.STRATEGIC)) {
                val d = ds.bestFor(tag, role, false) ?: continue
                val have = w.airWar.stockOf(tag, d.id).toInt()
                if (have < NEW_WING_SIZE) continue
                // wings below strength take the stock first (reinforce), so only what is left over makes a wing
                if (w.wingsOf(tag).any { it.designId == d.id && it.planes < it.maxPlanes }) continue
                val st = bestBase(tag, NEW_WING_SIZE) ?: continue
                w.airWar.createWing(tag, d.id, st, Math.min(have, NEW_WING_SIZE))
            }
        }
    }

    /** The state of [tag] with an air base and room for [size] more planes, preferring the most room. */
    private fun bestBase(tag: String, size: Int): Int? {
        val states = HashSet<Int>()
        for (p in w.territory.ownedProvinces(tag)) { val s = w.territory.stateOf(p); if (s != 0) states.add(s) }
        var best: Int? = null; var room = 0
        for (s in states) {
            if (w.airBaseLevel(s) < 1) continue
            val c = w.territory.controller(w.airBaseProvince(s)) ?: continue
            if (c != tag) continue
            val r = w.baseCapacity(s) - w.basePlanes(s)
            if (r >= size && r > room) { room = r; best = s }
        }
        return best
    }

    fun reset() { signature.clear() }

    companion object {
        const val AIR_SHARE = 0.12
        const val AIR_SHARE_WAR = 0.22
        const val DESIGN_MARGIN = 1.12
        const val WING_DAYS = 10
        const val NEW_WING_SIZE = 60
    }
}
