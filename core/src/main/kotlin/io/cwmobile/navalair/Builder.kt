package io.cwmobile.navalair

import io.cwmobile.data.CountryHistory
import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameDate
import io.cwmobile.data.parallelMap
import io.cwmobile.military.AirBaseSpec
import io.cwmobile.military.FleetSpec
import io.cwmobile.military.OobLoader
import io.cwmobile.script.Block

/** The naval and air OOB of one country as parsed from `history/units`, plus its starting convoys. */
class NavalAirSpec(val tag: String, val fleets: List<FleetSpec>, val air: List<AirBaseSpec>, val convoys: Int)

/**
 * Reads the navy and air part of the order of battle at runtime and builds task forces and air wings from it. Ships and planes get their
 * stats from [EquipmentResolver]. Fleets in the OOB are only a grouping: the task forces ([io.cwmobile.military.TaskForceSpec]) become
 * map units; a fleet's `naval_base` is the home port of its task forces.
 */
object NavalAirBuilder {

    /** Parse the OOB files named by [tag]'s history at [date]. Null when the country has no naval, no air OOB and no convoys. */
    fun loadSpec(root: DataRoot, tag: String, date: GameDate): NavalAirSpec? {
        val r = OobLoader.refs(root, tag, date)
        val fleets = ArrayList<FleetSpec>(); val air = ArrayList<AirBaseSpec>()
        fun parse(name: String?): Block? = name?.let { n -> root.file("history/units/$n.txt").takeIf { it.isFile }?.let { f -> try { root.parse(f).root } catch (_: Throwable) { null } } }
        parse(r.naval)?.let { doc -> doc.blocks("units").forEach { fleets.addAll(OobLoader.parseFleets(it)) } }
        parse(r.air)?.let { doc -> doc.blocks("air_wings").forEach { air.addAll(OobLoader.parseAir(it)) } }
        val convoys = convoysOf(root, tag, date)
        if (fleets.isEmpty() && air.isEmpty() && convoys <= 0) return null
        return NavalAirSpec(tag, fleets, air, convoys)
    }

    /** `set_convoys` of the country history (the last one up to [date] wins). */
    fun convoysOf(root: DataRoot, tag: String, date: GameDate): Int {
        val f = CountryHistory.index(root)[tag] ?: return 0
        val text = try { f.readText(Charsets.UTF_8) } catch (_: Exception) { return 0 }
        if (!text.contains("set_convoys")) return 0
        val doc = try { root.parse(f).root } catch (_: Throwable) { return 0 }
        var n = 0
        doc.int("set_convoys")?.let { n = it }
        val dated = doc.entries.mapNotNull { e -> val d = GameDate.parse(e.key); val b = e.block; if (d != null && b != null) d to b else null }.sortedBy { it.first }
        for ((d, b) in dated) { if (d > date) break; b.int("set_convoys")?.let { n = it } }
        return n
    }

    fun loadSpecs(root: DataRoot, date: GameDate, tags: Collection<String>? = null): List<NavalAirSpec> {
        val list = (tags ?: CountryHistory.index(root).keys).toList()
        return parallelMap(list) { t -> try { loadSpec(root, t, date) } catch (_: Throwable) { null } }.filterNotNull()
    }

    /** Naval base levels of provinces at [date] from `history/states` (`buildings = { <province> = { naval_base = n } }`, also in dated blocks). */
    fun portLevels(root: DataRoot, date: GameDate): Map<Int, Int> {
        val files = root.listFiles("history/states", "txt")
        val parts = parallelMap(files) { f ->
            val out = HashMap<Int, Int>()
            val text = try { f.readText(Charsets.UTF_8) } catch (_: Exception) { "" }
            if (text.contains("naval_base")) try {
                val h = root.parse(f).root.block("state")?.block("history")
                fun read(b: Block?) { b?.block("buildings")?.keyed()?.forEach { n -> val pid = n.key!!.toIntOrNull(); val lv = n.block?.int("naval_base"); if (pid != null && lv != null) out[pid] = lv } }
                read(h)
                h?.entries?.mapNotNull { e -> val d = GameDate.parse(e.key); val b = e.block; if (d != null && b != null) d to b else null }?.sortedBy { it.first }?.forEach { (d, b) -> if (d <= date) read(b) }
            } catch (_: Throwable) { }
            out
        }
        val all = HashMap<Int, Int>()
        for (m in parts) all.putAll(m)
        return all
    }

    private fun classOf(definition: String?, type: String?): ShipClass = when (definition) {
        "destroyer", "light_cruiser", "heavy_cruiser" -> ShipClass.SCREEN
        "battle_cruiser", "battleship", "sh_battleship", "super_heavy_battleship" -> ShipClass.CAPITAL
        "carrier", "escort_carrier" -> ShipClass.CARRIER
        "submarine" -> ShipClass.SUBMARINE
        else -> when (type) {
            "screen_ship" -> ShipClass.SCREEN
            "capital_ship" -> ShipClass.CAPITAL
            "submarine" -> ShipClass.SUBMARINE
            "carrier" -> ShipClass.CARRIER
            else -> ShipClass.SUPPORT
        }
    }

    fun shipStats(m: Map<String, Double>) = ShipStats(
        maxStrength = m["max_strength"] ?: 10.0,
        lg = m["lg_attack"] ?: 0.0, lgPierce = m["lg_armor_piercing"] ?: 0.0, hg = m["hg_attack"] ?: 0.0, hgPierce = m["hg_armor_piercing"] ?: 0.0,
        torpedo = m["torpedo_attack"] ?: 0.0, subAttack = m["sub_attack"] ?: 0.0, antiAir = m["anti_air_attack"] ?: 0.0, armor = m["armor_value"] ?: 0.0,
        speed = m["naval_speed"] ?: 20.0, surfaceDetection = m["surface_detection"] ?: 0.0, subDetection = m["sub_detection"] ?: 0.0,
        range = m["naval_range"] ?: 1000.0, dominance = m["naval_dominance_factor"] ?: 0.0, manpower = m["manpower"] ?: 0.0, reliability = m["reliability"] ?: 0.8,
        carrierSize = m["carrier_size"] ?: 0.0, surfaceVisibility = m["surface_visibility"] ?: 20.0, subVisibility = m["sub_visibility"] ?: 4.0,
    )

    /**
     * Stats of an air wing entry whose hull has no module slots (transports and other legacy equipment): the hull numbers. Airframes with module
     * slots go through [io.cwmobile.air.PlaneDefs] instead (see [populate]).
     */
    fun planeStats(resolver: EquipmentResolver, id: String, owner: String, version: String?): Map<String, Double> = resolver.stats(id, owner, version)

    /** The module set of the variant called [version] of [owner] on airframe [id] (the airframe's default modules when it is unknown). */
    fun fitOf(resolver: EquipmentResolver, id: String, owner: String, version: String?): Map<String, String> =
        resolver.variants.find(owner, version, id)?.modules ?: resolver.catalog.defaultModules(id)

    fun roleOf(catalog: EquipmentCatalog, id: String): AirRole {
        val n = id.removePrefix("cv_")
        return when {
            "transport" in n -> AirRole.OTHER
            "_cas_" in n -> AirRole.CAS
            "naval_bomber" in n -> AirRole.NAVAL
            "medium_plane_fighter" in n || "heavy_fighter" in n -> AirRole.FIGHTER
            else -> when (catalog.typeOf(id)) {
                "fighter", "interceptor" -> AirRole.FIGHTER
                "cas" -> AirRole.CAS
                "tactical_bomber" -> AirRole.TACTICAL
                "naval_bomber" -> AirRole.NAVAL
                "strategic_bomber" -> AirRole.STRATEGIC
                else -> AirRole.OTHER
            }
        }
    }

    /** Create the task forces and wings of [specs] in [w]. Returns (task forces, wings, ships). */
    fun populate(w: NavalAirWorld, specs: List<NavalAirSpec>, resolver: EquipmentResolver): Triple<Int, Int, Int> {
        var nTf = 0; var nWing = 0; var nShip = 0
        for (sp in specs) {
            if (sp.convoys > 0) w.convoys[sp.tag] = ConvoyState(sp.convoys.toDouble(), sp.convoys.toDouble())
            for (fl in sp.fleets) for (ts in fl.taskForces) {
                val tf = TaskForce(w.nextTfId++, sp.tag, ts.name ?: fl.name ?: "Task force", fl.name ?: "")
                tf.province = ts.location
                tf.home = fl.navalBase ?: ts.location
                for (s in ts.ships) {
                    val hull = s.hull ?: continue
                    val st = shipStats(resolver.stats(hull, sp.tag, s.versionName))
                    val cls = classOf(s.definition, resolver.catalog.typeOf(hull))
                    tf.ships.add(Ship(w.nextShipId++, s.name ?: hull, s.definition ?: hull, hull, s.versionName, cls, st, s.prideOfTheFleet))
                    nShip++
                }
                if (tf.ships.isEmpty()) continue
                tf.speedKmh = tf.slowest()
                w.tfs[tf.id] = tf; nTf++
            }
            for (base in sp.air) {
                // an air group named after a ship is embarked on that carrier (the first ship of that name among the owner's task forces)
                val carrierShip: Ship? = base.carrier?.let { nm -> w.tfs.values.firstOrNull { it.owner == sp.tag && it.ships.any { sh -> sh.name == nm && sh.cls == ShipClass.CARRIER } }?.ships?.firstOrNull { it.name == nm } }
                if (base.carrier != null && carrierShip == null) continue
                var room = if (carrierShip != null) Math.round(carrierShip.stats.carrierSize * w.defs.carrierSizeIncrement).toInt() - w.wings.values.filter { it.carrierShip == carrierShip.id }.sumOf { it.maxPlanes } else Int.MAX_VALUE
                for (e in base.wings) {
                    val id = e.airframe
                    if (e.amount <= 0) continue
                    val owner = e.owner ?: sp.tag
                    val pd = resolver.planes
                    val set = if (pd != null && pd.isAirframe(id)) pd.compute(id, fitOf(resolver, id, owner, e.versionName)) else null
                    val role = if (set != null && set.role != AirRole.OTHER) set.role else roleOf(resolver.catalog, id)
                    // planes above the capacity of the carrier stay on the shore: the air group is cut to the deck space (SIMPLIFIED)
                    val amount = Math.min(e.amount, room)
                    if (amount <= 0) continue
                    if (carrierShip != null) room -= amount
                    val m = if (set == null) planeStats(resolver, id, owner, e.versionName) else emptyMap()
                    val wing = AirWing(
                        w.nextWingId++, owner, e.versionName ?: id, id, e.versionName, role, amount, amount,
                        attack = m["air_attack"] ?: 0.0, defence = m["air_defence"] ?: 0.0, agility = m["air_agility"] ?: 0.0,
                        speed = m["maximum_speed"] ?: 0.0, range = m["air_range"] ?: 400.0, baseState = base.stateId,
                        navalAttack = m["naval_strike_attack"] ?: 0.0, navalTargeting = m["naval_strike_targetting"] ?: 0.0, detection = m["surface_detection"] ?: 0.0,
                    )
                    if (set != null) wing.applyStats(set)
                    if (carrierShip != null) wing.carrierShip = carrierShip.id
                    w.wings[wing.id] = wing; nWing++
                }
            }
        }
        return Triple(nTf, nWing, nShip)
    }
}
