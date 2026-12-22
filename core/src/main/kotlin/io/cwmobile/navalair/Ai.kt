package io.cwmobile.navalair

import io.cwmobile.military.Division

/**
 * Basic AI for fleets and air wings of countries at war (not the player). SIMPLIFIED, nothing like the PC's mission planner:
 *  - every third day per country, task forces below half strength sail home to repair; idle ones get a mission by composition:
 *    mostly submarines raid convoys off the enemy coast nearest to them; screens cover the convoys of their own country (convoy escort) while
 *    convoys were sunk in the last 20 days; task forces with capital ships or carriers form a strike force and CONTEST the sea: first the sea
 *    region that blocks its own planned invasion, then the region of the nearest enemy task force they have identified and outgun, else
 *    their home coast; the rest patrol the home coast;
 *  - every fifth day per country, wings are re-assigned: fighters fly air superiority and CAS wings close air support over the regions where the
 *    country's divisions are fighting, within range (fighters fall back to regions where enemy wings fly, then to the capital region); naval
 *    bombers (land based and on carriers) fly naval strikes over the region with the most enemy task forces they have identified within range;
 *    nothing is planned for peace time;
 *  - naval invasions (every fifth day per country, one plan at a time): see [planInvasion]. The AI only invades a coast on ANOTHER landmass than
 *    the port it sails from (the land AI handles everything reachable on foot), with divisions that are not on a front, against an enemy port
 *    that is weakly held (the divisions' rating is at least 1.2 times the defenders'), when every sea region on the route is under its naval
 *    superiority at planning time. The divisions walk to the port (the land AI leaves them alone while they gather and wait), then the usual 60
 *    day preparation runs (it also needs superiority every day) and the strongest armed task force escorts the transports. A plan that waits
 *    more than 40 days for superiority, or whose divisions do not gather within 40 days, is dropped.
 */
class NavalAirAi(private val w: NavalAirWorld) {

    /** Divisions walking to the port of a planned invasion. Not saved: after a load the AI starts the gathering again. */
    private class Gather(val port: Int, val target: Int, val ids: List<Int>, val since: Long, var reissued: Boolean = false)
    private val gathers = HashMap<String, Gather>()
    /** Days a plan is allowed to wait for naval superiority before the AI drops it. */
    private val waited = HashMap<Int, Int>()
    /** Task forces on their way to the port of a planned invasion to escort it (tf id -> invasion id): the mission planner leaves them alone. Not saved. */
    private val escortsOnTheWay = HashMap<Int, Int>()

    fun reset() { gathers.clear(); waited.clear(); escortsOnTheWay.clear() }

    /** True for a division held back for an invasion of its country (the land AI must not move it). */
    fun reserved(d: Division): Boolean {
        if (gathers.values.any { d.id in it.ids }) return true
        if (w.embarked.containsKey(d.id)) return true
        return w.invasions.values.any { it.phase == Invasion.Phase.PREPARING && d.id in it.divisionIds }
    }

    fun daily(day: Long) {
        val tags = HashSet<String>()
        for (t in w.tfs.values) tags.add(t.owner)
        for (x in w.wings.values) tags.add(x.owner)
        val me = w.player()
        for (tag in tags) {
            if (tag == me || !w.wars.isAtWar(tag) || tag in w.wars.capitulated) continue
            val phase = Math.floorMod(tag.hashCode(), 15)
            if (Math.floorMod(day, 3L).toInt() == phase % 3) navy(tag, day)
            if (Math.floorMod(day, 5L).toInt() == phase % 5) air(tag)
            if (Math.floorMod(day, 5L).toInt() == (phase + 2) % 5 && w.tfs.values.any { it.owner == tag }) invasions(tag, day)
        }
        // plans of capitulated or peaceful owners vanish
        gathers.keys.retainAll { it !in w.wars.capitulated && w.wars.isAtWar(it) }
    }

    // ------------------------------------------------------------------ navy

    private fun homeSeaRegion(tf: TaskForce): Int {
        val port = if (w.graph.isLand(tf.home)) tf.home else tf.province
        val seas = if (w.graph.isLand(port)) w.graph.coastalSeas(port) else listOf(port)
        return seas.firstOrNull()?.let { w.strategic.regionOf(it) } ?: 0
    }

    /** Sea regions along the coast of the countries [tag] is at war with. */
    private fun enemyCoastRegions(tag: String): List<Int> {
        val out = LinkedHashSet<Int>()
        for (p in w.ports) {
            val c = w.territory.controller(p) ?: continue
            if (!w.atWar(tag, c)) continue
            for (s in w.graph.coastalSeas(p)) { val r = w.strategic.regionOf(s); if (r != 0) out.add(r) }
        }
        return out.toList()
    }

    /** Sea regions along [tag]'s own coast (where its convoys sail). */
    private fun ownCoastRegions(tag: String): List<Int> {
        val out = LinkedHashSet<Int>()
        for (p in w.ports) {
            if (w.territory.controller(p) != tag) continue
            for (s in w.graph.coastalSeas(p)) { val r = w.strategic.regionOf(s); if (r != 0) out.add(r) }
        }
        return out.toList()
    }

    /** The first region of the route of a waiting invasion of [tag] where it has no naval superiority, or 0. */
    private fun blockedRegion(tag: String): Int {
        for (inv in w.invasionsOf(tag)) {
            if (inv.phase != Invasion.Phase.PREPARING) continue
            inv.regionsOnRoute.firstOrNull { !w.hasSuperiority(it, tag) }?.let { return it }
        }
        return 0
    }

    private fun navy(tag: String, day: Long) {
        val mine = w.tfsOf(tag)
        if (mine.isEmpty()) return
        val enemyTfs = w.tfs.values.filter { it.alive.isNotEmpty() && w.atWar(tag, it.owner) && !w.graph.isLand(it.province) && w.identified(tag, it) }
        val coast = enemyCoastRegions(tag)
        val blocked = blockedRegion(tag)
        val cs = w.convoys[tag]
        val escortNeeded = cs != null && cs.lastSunkDay >= day - 20
        val ownCoast = if (escortNeeded) ownCoastRegions(tag) else emptyList()
        // the own-coast region where an identified enemy raider sits, else the one with the most of our ports
        val raidedRegion = ownCoast.firstOrNull { r -> enemyTfs.any { w.strategic.regionOf(it.province) == r } } ?: ownCoast.firstOrNull()
        var escorts = mine.count { it.mission == NavalMission.CONVOY_ESCORT }
        escortsOnTheWay.entries.removeAll { (id, inv) -> w.tfs[id] == null || w.invasions[inv]?.phase != Invasion.Phase.PREPARING }
        for (t in mine) {
            if (t.battleId >= 0 || t.invasionId >= 0 || t.retreating || t.id in escortsOnTheWay) continue
            val docked = w.isDocked(t)
            if (t.strengthFraction < 0.5) {
                if (!docked && t.route == null) {
                    val p = w.nearestPorts(tag, t.province, 1).firstOrNull()
                    if (p != null) w.moveTo(t, p)
                }
                continue
            }
            if (docked && t.strengthFraction < 0.9) continue
            val idleOnMission = t.mission != NavalMission.HOLD && !docked
            val subs = t.countOf(ShipClass.SUBMARINE); val all = t.alive.size
            val capitals = t.countOf(ShipClass.CAPITAL) + t.countOf(ShipClass.CARRIER)
            val here = if (docked) t.home.takeIf { w.graph.isLand(it) } ?: t.province else t.province
            // a strike force (capital ships / carriers) that is not yet at the blocked region of its own invasion goes there
            if (blocked != 0 && capitals > 0 && t.mission == NavalMission.STRIKE_FORCE && t.region != blocked && !docked && t.route == null) {
                if (w.setMission(t, NavalMission.STRIKE_FORCE, blocked) == null) continue
            }
            val screensHere = t.countOf(ShipClass.SCREEN)
            // convoys were sunk lately: a home patrol of screens turns into a convoy escort of the raided coast
            if (escortNeeded && raidedRegion != null && t.mission == NavalMission.PATROL && capitals == 0 && screensHere * 10 >= all * 5 && escorts < 3 && !docked) {
                if (w.setMission(t, NavalMission.CONVOY_ESCORT, raidedRegion) == null) { escorts++; continue }
            }
            if (idleOnMission) continue
            if (all > 0 && subs * 10 >= all * 7) {
                val region = coast.filter { w.strategic.region(it)?.seaProvinces?.isNotEmpty() == true }
                    .minByOrNull { r -> w.strategic.region(r)!!.let { rg -> w.px(here, rg.anchor) } }
                if (region != null) { w.setMission(t, NavalMission.CONVOY_RAIDING, region); continue }
            }
            val screens = t.countOf(ShipClass.SCREEN)
            if (escortNeeded && raidedRegion != null && capitals == 0 && screens * 10 >= all * 5 && escorts < 3) {
                if (w.setMission(t, NavalMission.CONVOY_ESCORT, raidedRegion) == null) { escorts++; continue }
            }
            if (capitals > 0) {
                val target = enemyTfs.filter { it.power < t.power * 2.0 }.minByOrNull { w.px(here, it.province) }
                val region = if (blocked != 0) blocked else target?.let { w.strategic.regionOf(it.province) }?.takeIf { it != 0 && w.strategic.region(it)?.isSea == true } ?: homeSeaRegion(t)
                if (region != 0 && w.setMission(t, NavalMission.STRIKE_FORCE, region) == null) continue
            }
            val home = homeSeaRegion(t)
            if (home != 0) w.setMission(t, NavalMission.PATROL, home)
        }
    }

    // ------------------------------------------------------------------ air

    /** Enemy-held regions of the countries [tag] is at war with, with the industry in them (arms factories, complexes, dockyards), richest first: targets of strategic bombing. */
    private fun bombingRegions(tag: String): List<Int> {
        val value = HashMap<Int, Double>()
        for (rg in w.strategic.regions.values) {
            if (rg.landProvinces.isEmpty()) continue
            val states = w.airWar.bombableStates(tag, rg.id)
            if (states.isEmpty()) continue
            val v = states.sumOf { st -> listOf("arms_factory", "industrial_complex", "dockyard").sumOf { w.airWar.buildingLevel(st, it) } + w.airWar.buildingLevel(st, "infrastructure") * 0.2 }
            if (v > 0.0) value[rg.id] = v
        }
        return value.entries.sortedByDescending { it.value }.map { it.key }
    }

    /** Regions with an enemy fleet in port, the biggest first (targets of port strikes). */
    private fun dockedTargets(tag: String): List<Int> {
        val out = LinkedHashMap<Int, Int>()
        for (e in w.tfs.values) if (e.alive.isNotEmpty() && w.atWar(tag, e.owner) && w.graph.isLand(e.province) && w.identified(tag, e)) {
            val r = w.strategic.regionOf(e.province); if (r != 0) out.merge(r, e.alive.size, Int::plus)
        }
        return out.entries.sortedByDescending { it.value }.map { it.key }
    }

    private fun air(tag: String) {
        val wings = w.wingsOf(tag)
        if (wings.isEmpty()) return
        val sim = w.sim
        // regions where this country's divisions fight
        val fightRegions = LinkedHashMap<Int, Int>()
        if (sim != null) for (b in sim.battles.values) {
            if ((b.attackers + b.defenders).none { it.owner == tag || w.friendly(tag, it.owner) }) continue
            val r = w.strategic.regionOf(b.province)
            if (r != 0) fightRegions.merge(r, b.attackers.size + b.defenders.size, Int::plus)
        }
        val enemyAirRegions = w.wings.values.filter { it.planes > 0 && it.mission != AirMission.NONE && w.atWar(tag, it.owner) }.map { it.region }.distinct()
        // regions of our own where enemy bombers, CAS or scouts fly: fighters wait there (interception)
        val threat = LinkedHashMap<Int, Int>()
        for (e in w.wings.values) {
            if (e.planes <= 0 || e.region == 0 || !w.atWar(tag, e.owner)) continue
            if (e.mission == AirMission.AIR_SUPERIORITY || e.mission == AirMission.INTERCEPT || e.mission == AirMission.NONE) continue
            val rg = w.strategic.region(e.region) ?: continue
            if (rg.landProvinces.any { p -> w.territory.controller(p)?.let { c -> w.friendly(tag, c) } == true }) threat.merge(e.region, e.planes, Int::plus)
        }
        val threatOrder = threat.entries.sortedByDescending { it.value }.map { it.key }
        val capital = w.territory.capitalProvince(tag)?.let { w.strategic.regionOf(it) } ?: 0
        // regions with enemy task forces that the country has identified (targets of naval strikes), the most ships first; invasion routes first
        val seaTargets = LinkedHashMap<Int, Int>()
        for (inv in w.invasionsOf(tag)) for (r in inv.regionsOnRoute) seaTargets.merge(r, 0, Int::plus)
        for (e in w.tfs.values) if (e.alive.isNotEmpty() && w.atWar(tag, e.owner) && !w.graph.isLand(e.province) && w.identified(tag, e)) {
            val r = w.strategic.regionOf(e.province); if (r != 0) seaTargets.merge(r, e.alive.size, Int::plus)
        }
        val seaOrder = seaTargets.entries.filter { it.value > 0 }.sortedByDescending { it.value }.map { it.key }
        val docked = dockedTargets(tag)
        val bombRegions = bombingRegions(tag)
        var fighterIndex = 0; var bomberIndex = 0
        for (x in wings) {
            val order = ArrayList<Int>()
            var mission = if (x.role == AirRole.FIGHTER) AirMission.AIR_SUPERIORITY else AirMission.CAS
            when (x.role) {
                AirRole.FIGHTER -> {
                    if (x.onCarrier) { w.carrierOf(x)?.let { t -> w.strategic.regionOf(t.province).takeIf { it != 0 }?.let { order.add(it) } } }
                    else if (threatOrder.isNotEmpty() && fighterIndex++ % 2 == 0 && w.canFly(x, AirMission.INTERCEPT)) { mission = AirMission.INTERCEPT; order.addAll(threatOrder) }
                    else { order.addAll(fightRegions.entries.sortedByDescending { it.value }.map { it.key }); order.addAll(enemyAirRegions); if (capital != 0) order.add(capital) }
                }
                AirRole.CAS -> if (!x.onCarrier) order.addAll(fightRegions.entries.sortedByDescending { it.value }.map { it.key })
                AirRole.TACTICAL -> if (!x.onCarrier) {
                    if (fightRegions.isEmpty() && bombRegions.isNotEmpty() && w.canFly(x, AirMission.STRATEGIC_BOMB)) { mission = AirMission.STRATEGIC_BOMB; order.addAll(bombRegions) }
                    else if (docked.isNotEmpty() && bomberIndex++ % 3 == 2 && w.canFly(x, AirMission.PORT_STRIKE)) { mission = AirMission.PORT_STRIKE; order.addAll(docked) }
                    else order.addAll(fightRegions.entries.sortedByDescending { it.value }.map { it.key })
                }
                AirRole.STRATEGIC -> { mission = AirMission.STRATEGIC_BOMB; order.addAll(bombRegions.drop(bomberIndex++ % 3)); order.addAll(bombRegions) }
                AirRole.NAVAL -> {
                    val carrierRegion = w.carrierOf(x)?.let { t -> w.strategic.regionOf(t.province).takeIf { it != 0 } }
                    if (carrierRegion != null) { mission = AirMission.NAVAL_STRIKE; order.add(carrierRegion); order.addAll(seaOrder) }
                    else if (docked.isNotEmpty() && w.canFly(x, AirMission.PORT_STRIKE) && (seaOrder.isEmpty() || bomberIndex++ % 2 == 0)) { mission = AirMission.PORT_STRIKE; order.addAll(docked) }
                    else { mission = AirMission.NAVAL_STRIKE; order.addAll(seaOrder) }
                }
                AirRole.RECON -> { mission = AirMission.RECON; order.addAll(fightRegions.entries.sortedByDescending { it.value }.map { it.key }); order.addAll(bombRegions) }
                else -> {}
            }
            var assigned = false
            if (x.mission == mission && x.region in order) assigned = true   // already flying one of the wanted missions: keep it (changing the region costs efficiency)
            else for (r in order) {
                if (w.assignAir(x, mission, r) == null) { assigned = true; break }
            }
            val keep = x.region in fightRegions || x.region in enemyAirRegions || x.region in seaTargets || x.region in threat || x.region in bombRegions || x.region in docked
            if (!assigned && x.mission != AirMission.NONE && !keep) w.assignAir(x, AirMission.NONE, 0)
        }
    }

    // ------------------------------------------------------------------ naval invasions

    private fun invasions(tag: String, day: Long) {
        val land = w.world ?: return
        val mine = w.invasionsOf(tag)
        if (mine.isNotEmpty()) { manageInvasion(tag, mine.first(), day); return }
        val g = gathers[tag]
        if (g != null) { advanceGather(tag, g, day); return }
        planInvasion(tag, day)
    }

    /** Escort for a preparing invasion, and giving up on one that waits too long for naval superiority. */
    private fun manageInvasion(tag: String, inv: Invasion, day: Long) {
        if (inv.phase != Invasion.Phase.PREPARING) return
        if (inv.note.startsWith("waiting")) {
            val n = (waited[inv.id] ?: 0) + 5
            waited[inv.id] = n
            if (n > WAIT_LIMIT_DAYS) { w.cancelInvasion(inv.id); w.logger?.invoke("ai $tag: invasion of ${inv.target} dropped, no naval superiority"); return }
        } else waited.remove(inv.id)  // the limit is for an uninterrupted wait, not the sum of all waits
        // the escort: the strongest armed task force that is free, brought to the port, then assigned
        val cur = inv.escortFleet.takeIf { it >= 0 }?.let { w.tfs[it] }
        if (cur != null && cur.alive.isNotEmpty() && cur.invasionId == inv.id) return
        val pool = w.tfsOf(tag).filter { it.invasionId < 0 && it.battleId < 0 && !it.retreating && it.strengthFraction >= 0.6 && it.alive.any { s -> s.cls == ShipClass.SCREEN || s.cls == ShipClass.CAPITAL || s.cls == ShipClass.CARRIER } }
        // one already on its way, else the one nearest to the port weighed by its power (it gives up its patrol)
        val best = pool.filter { it.id in escortsOnTheWay }.maxByOrNull { it.power } ?: pool.filter { it.province == inv.port && !it.isMoving }.maxByOrNull { it.power }
            ?: pool.minByOrNull { w.px(it.province, inv.port) / (1.0 + it.power) }
        if (best == null) return
        if (best.province == inv.port && !best.isMoving) { w.escortInvasion(best, inv); escortsOnTheWay.remove(best.id); w.logger?.invoke("ai $tag: ${best.name} escorts the invasion of ${inv.target}") }
        else if (!best.isMoving && best.province != inv.port) {
            w.stopMission(best)
            if (w.moveTo(best, inv.port) == null) escortsOnTheWay[best.id] = inv.id
        }
    }

    private fun advanceGather(tag: String, g: Gather, day: Long) {
        val land = w.world ?: return
        val divs = g.ids.mapNotNull { id -> land.divisions.firstOrNull { it.id == id && !it.removed } }
        val tc = w.territory.controller(g.target)
        if (divs.size < 2 || day - g.since > GATHER_LIMIT_DAYS || tc == null || !w.atWar(tag, tc) || w.territory.controller(g.port) != tag) { gathers.remove(tag); return }
        val om = w.orders ?: return
        val atPort = divs.filter { it.province == g.port && !om.isMoving(it.id) }
        if (atPort.size == divs.size) {
            gathers.remove(tag)
            val r = w.planInvasion(tag, divs.map { it.id }, g.port, g.target)
            if (r.error == null) w.logger?.invoke("ai $tag: naval invasion planned from ${g.port} to ${g.target} with ${divs.size} divisions")
            else w.logger?.invoke("ai $tag: invasion not planned: ${r.error}")
            return
        }
        // divisions that stopped short (an order failed or was interrupted) are sent again once
        val idle = divs.filter { it.province != g.port && !om.isMoving(it.id) }
        if (idle.isNotEmpty()) {
            if (g.reissued) { gathers.remove(tag); return }
            g.reissued = true
            om.issue(idle, g.port, { p -> w.territory.controller(p) == tag })
        }
    }

    private val lastScanLog = HashMap<String, Long>()
    /** Why no invasion was planned, at most once in 30 days per country (for the log). */
    private fun scanLog(tag: String, day: Long, why: String) {
        if (day - (lastScanLog[tag] ?: -100L) < 30L) return
        lastScanLog[tag] = day
        w.logger?.invoke("ai $tag: no invasion planned: $why")
    }

    private fun planInvasion(tag: String, day: Long) {
        val land = w.world ?: return
        val sim = w.sim ?: return
        val om = w.orders ?: return
        if (w.invasionsOf(tag).isNotEmpty()) return
        val enemies = w.enemiesOf(tag)
        if (enemies.isEmpty()) return
        // an armed task force of ours must exist, or there is nobody to escort
        if (w.tfsOf(tag).none { it.alive.any { s -> s.cls != ShipClass.SUPPORT } }) return
        val g = w.graph
        // free divisions: healthy, standing still in controlled land, not on a front, not already committed
        val free = land.divisionsOf(tag).filter { d ->
            !d.removed && d.strength >= 0.6 && d.organisation >= 0.6 && !om.isMoving(d.id) && sim.battleOf(d) == null && !w.embarked.containsKey(d.id) &&
                w.territory.controller(d.province) == tag && g.landNeighbours(d.province).none { n -> w.territory.controller(n)?.let { it in enemies } == true }
        }
        if (free.size < 2) { scanLog(tag, day, "only ${free.size} free divisions"); return }
        // ports of ours with a naval base that free divisions can reach on foot (same landmass), by how many stand near
        data class PortCand(val port: Int, val divs: List<Division>)
        val cands = ArrayList<PortCand>()
        val byMass = free.groupBy { w.landmassOf(it.province) }
        for (p in w.ports) {
            if (w.territory.controller(p) != tag || !w.canDock(tag, p) || w.navalBaseLevel(p) < 1) continue
            val near = (byMass[w.landmassOf(p)] ?: continue).sortedBy { w.px(it.province, p) }.filter { w.px(it.province, p) <= GATHER_RANGE_PX }
            if (near.size >= 2) cands.add(PortCand(p, near.take(w.defs.invasionDivisionCap)))
        }
        if (cands.isEmpty()) { scanLog(tag, day, "${free.size} free divisions but no port with 2+ of them near (ports with a naval base: ${w.ports.count { w.territory.controller(it) == tag }})"); return }
        val ratingOf = { d: Division -> sim.ai.rating(d) }
        // enemy ports on another landmass, weakly held, with a sea route under our superiority
        var bestScore = -1e9; var bestPort: PortCand? = null; var bestTarget = 0
        for (pc in cands.sortedByDescending { it.divs.size }.take(MAX_PORTS_CHECKED)) {
            val ours = pc.divs.sumOf(ratingOf)
            val mass = w.landmassOf(pc.port)
            val targets = w.ports.filter { t ->
                val c = w.territory.controller(t)
                c != null && c in enemies && w.landmassOf(t) != mass && w.px(pc.port, t) <= INVADE_RANGE_PX && g.coastalSeas(t).isNotEmpty()
            }
            val scored = targets.map { t ->
                val def = land.divisionsAt(t).filter { !it.removed && it.owner in enemies }.sumOf(ratingOf)
                Triple(t, def, w.territory.victoryPoints(t) * 3.0 - def / Math.max(0.1, ours) * 4.0 - w.px(pc.port, t) / 40.0)
            }.filter { it.second * 1.2 <= ours }.sortedByDescending { it.third }.take(MAX_TARGETS_CHECKED)
            for ((t, _, score) in scored) {
                if (score <= bestScore) continue
                val route = routeOf(tag, pc.port, t) ?: continue
                if (route.second.any { !w.hasSuperiority(it, tag) }) continue
                bestScore = score; bestPort = pc; bestTarget = t
            }
        }
        val pc = bestPort ?: run { scanLog(tag, day, "${cands.size} ports with divisions, no weakly held enemy port on another landmass under our naval superiority"); return }
        val ids = pc.divs.map { it.id }
        for (d in pc.divs) sim.armies.book.detach(d.id)
        val toMove = pc.divs.filter { it.province != pc.port }
        if (toMove.isNotEmpty()) om.issue(toMove, pc.port, { p -> w.territory.controller(p) == tag })
        gathers[tag] = Gather(pc.port, bestTarget, ids, day)
        w.logger?.invoke("ai $tag: gathering ${ids.size} divisions at port ${pc.port} for an invasion of $bestTarget")
        om.bump()
    }

    /** Best sea route between a port and a target coast and the strategic regions along it (same search as [NavalAirWorld.planInvasion]). */
    private fun routeOf(tag: String, port: Int, target: Int): Pair<IntArray, List<Int>>? {
        var best: IntArray? = null; var bestLen = Double.MAX_VALUE
        for (s in w.graph.coastalSeas(port).take(2)) for (l in w.graph.coastalSeas(target).take(2)) {
            val r = w.seaPath(tag, s, l) ?: continue
            val len = w.routeLength(r)
            if (len < bestLen) { bestLen = len; best = r }
        }
        val b = best ?: return null
        return b to b.map { w.strategic.regionOf(it) }.filter { it != 0 }.distinct()
    }

    companion object {
        const val WAIT_LIMIT_DAYS = 40
        const val GATHER_LIMIT_DAYS = 40L
        /** Pixel distance (about 7.1 km each) free divisions may stand from the port they gather in, and the longest invasion hop. */
        const val GATHER_RANGE_PX = 70.0
        const val INVADE_RANGE_PX = 260.0
        const val MAX_PORTS_CHECKED = 3
        const val MAX_TARGETS_CHECKED = 4
    }
}
