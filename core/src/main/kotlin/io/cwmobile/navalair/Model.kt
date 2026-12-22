package io.cwmobile.navalair

import io.cwmobile.data.StrategicRegion
import io.cwmobile.military.MapPoint
import io.cwmobile.military.ProvinceGraph

enum class ShipClass { SCREEN, CAPITAL, SUBMARINE, CARRIER, SUPPORT }

/** Stats of one ship after hull + variant modules (see [EquipmentCatalog]). Absolute game numbers, not fractions. */
class ShipStats(
    val maxStrength: Double,
    /** light and heavy gun attack and their armour piercing. */
    val lg: Double, val lgPierce: Double, val hg: Double, val hgPierce: Double,
    val torpedo: Double, val subAttack: Double, val antiAir: Double, val armor: Double,
    val speed: Double, val surfaceDetection: Double, val subDetection: Double,
    val range: Double, val dominance: Double, val manpower: Double, val reliability: Double,
    /** `carrier_size` (summed over the deck modules): air capacity is this times NAir CARRIER_SIZE_STAT_INCREMENT planes. 0 for ships without a flight deck. */
    val carrierSize: Double = 0.0,
    /** `surface_visibility` / `sub_visibility`: how easily the enemy spots the ship (spotting rate is scaled by it). */
    val surfaceVisibility: Double = 20.0, val subVisibility: Double = 4.0,
) {
    /** Rough fighting value used by the AI and the win estimate. */
    val power: Double get() = lg + hg * 1.6 + torpedo * 0.8 + subAttack * 0.3 + maxStrength * 0.15 + armor * 0.05
}

class Ship(
    val id: Int, val name: String, val definition: String, val hull: String, val versionName: String?,
    val cls: ShipClass, val stats: ShipStats, val pride: Boolean,
) {
    var strength: Double = stats.maxStrength
    val strengthFraction: Double get() = if (stats.maxStrength <= 0.0) 0.0 else (strength / stats.maxStrength).coerceIn(0.0, 1.0)
    var sunk = false
    /** GFX_unit_<definition>_icon_medium_white is the map icon in subuniticons.gfx. */
    val icon: String get() = "GFX_unit_${definition}_icon_medium_white"
}

enum class NavalMission(val label: String, val frame: Int) {
    HOLD("Hold", 0), PATROL("Patrol", 1), STRIKE_FORCE("Strike force", 2), CONVOY_RAIDING("Convoy raiding", 3),
    /** Screens that cover the convoys of their own country in the region (counted fully against raiders; other ships count a quarter). */
    CONVOY_ESCORT("Convoy escort", 1),
}

/**
 * A task force: ships that move and fight as one. [province] is a sea province, or a port (land) province while docked.
 * Movement along [route] (province ids, route[leg] is the province being left) with [progress] 0..1 along the current leg.
 */
class TaskForce(val id: Int, var owner: String, var name: String, val fleetName: String) {
    val ships = ArrayList<Ship>()
    var province: Int = 0
    var org: Double = 1.0
    var mission: NavalMission = NavalMission.HOLD
    /** Strategic region of the mission (0 = none). */
    var region: Int = 0
    var route: IntArray? = null
    var leg: Int = 0
    var progress: Double = 0.0
    var home: Int = 0
    var battleId: Int = -1
    var retreating: Boolean = false
    var speedKmh: Double = 0.0
    /** Day number of the last day it left port (for the "recently docked" repair rule). */
    var invasionId: Int = -1
    /** The ships that are not sunk; the list of the task force itself while none is (ships are only added when a fleet is built, never removed). */
    val alive: List<Ship> get() { for (s in ships) if (s.sunk) return ships.filter { !it.sunk }; return ships }
    val hasAlive: Boolean get() { for (s in ships) if (!s.sunk) return true; return false }
    val maxStrength: Double get() = ships.sumOf { it.stats.maxStrength }
    val strength: Double get() { var x = 0.0; for (s in ships) if (!s.sunk) x += s.strength; return x }
    val strengthFraction: Double get() = maxStrength.let { if (it <= 0.0) 0.0 else (strength / it).coerceIn(0.0, 1.0) }
    val isMoving: Boolean get() = route != null
    fun slowest(): Double = alive.minOfOrNull { it.stats.speed }?.coerceAtLeast(1.0) ?: 1.0
    val power: Double get() = alive.sumOf { it.stats.power * it.strengthFraction }
    val dominance: Double get() = alive.sumOf { it.stats.dominance * it.strengthFraction }
    /** Icon definition for the counter: the capital ship if any, else the first ship. */
    fun mainShip(): Ship? = alive.maxByOrNull { when (it.cls) { ShipClass.CAPITAL -> 4; ShipClass.CARRIER -> 3; ShipClass.SCREEN -> 2; ShipClass.SUBMARINE -> 1; else -> 0 } * 100000 + it.stats.maxStrength }
    fun countOf(c: ShipClass): Int = alive.count { it.cls == c }
    override fun toString() = "TF#$id($owner '$name' ${alive.size} ships @ $province)"
}

enum class AirRole(val label: String) {
    FIGHTER("Fighters"), CAS("Close air support"), TACTICAL("Tactical bombers"), NAVAL("Naval bombers"), STRATEGIC("Strategic bombers"), OTHER("Transport"), RECON("Recon planes")
}

enum class AirMission(val label: String, val frame: Int, val token: String) {
    NONE("Rest", 0, ""), AIR_SUPERIORITY("Air superiority", 0, "air_superiority"), CAS("Close air support", 1, "cas"),
    /** Naval bombers (land based or on a carrier) strike the enemy task forces they can see in the region. */
    NAVAL_STRIKE("Naval strike", 2, "naval_bomber"),
    /** Fighters that wait for enemy missions in the region and engage the ones they detect (no contribution to superiority). */
    INTERCEPT("Interception", 0, "interception"),
    /** Bombers damage the buildings of an enemy state in the region (factories, infrastructure) or the planes on its airfields. */
    STRATEGIC_BOMB("Strategic bombing", 3, "strategic_bomber"),
    /** Bombers hit the enemy ships lying in the ports of the region. */
    PORT_STRIKE("Port strike", 2, "port_strike"),
    /** Scouts raise the intel the owner has of the region (land and sea). */
    RECON("Reconnaissance", 4, "recon"),
}

/** What a strategic bombing wing aims at. */
enum class BombTarget(val label: String) { INDUSTRY("Industry"), INFRASTRUCTURE("Infrastructure"), AIRFIELD("Airfields") }

/**
 * One air wing: [planes] aircraft of one design (airframe [airframe] with the modules of the variant [versionName]) at an air base in [baseState].
 * The numbers come from the design's [stats] for the mission the wing is built for (see io.cwmobile.air.PlaneStatSet); a wing of a legacy
 * equipment without module slots (transports) has only the hull numbers.
 */
class AirWing(
    val id: Int, var owner: String, val name: String, var airframe: String, var versionName: String?, val role: AirRole,
    var planes: Int, var maxPlanes: Int,
    var attack: Double, var defence: Double, var agility: Double, var speed: Double, var range: Double,
    var baseState: Int,
    /** `naval_strike_attack` and `naval_strike_targetting` of the design, `surface_detection` of a 100-plane wing (spotting). */
    var navalAttack: Double = 0.0, var navalTargeting: Double = 0.0, var detection: Double = 0.0,
) {
    /** Id of the carrier ship this wing is embarked on (-1: it flies from the air base of [baseState]). */
    var carrierShip: Int = -1
    val onCarrier: Boolean get() = carrierShip >= 0
    var mission: AirMission = AirMission.NONE
    var region: Int = 0
    /** Mission efficiency 0..1: dips when the region changes and recovers daily. */
    var efficiency: Double = 1.0
    var lost: Int = 0
    /** Planes shot down in air combat (kills). */
    var kills: Int = 0
    /** The resolved design (null for legacy equipment). */
    var stats: io.cwmobile.air.PlaneStatSet? = null
    /** Id of the design in [io.cwmobile.air.PlaneDesigns] (the equipment id that production builds and the stockpile holds), or null for a wing of the order of battle. */
    var designId: String? = null
    /** `air_ground_attack` of the CAS mission, `air_bombing` of the strategic bombing mission, `naval_strike_attack` of a port strike. */
    var groundAttack: Double = 0.0
    var bombing: Double = 0.0
    var portAttack: Double = 0.0
    var reliability: Double = 0.8
    /** Per plane fuel use is not simulated; [fuel] keeps the design's `fuel_consumption` for the panels. */
    var fuel: Double = 0.0
    /** Day number (calendar) the wing last flew a sortie; a wing flies at most one sortie round a day. */
    var lastFlown: Long = Long.MIN_VALUE
    /** Planes of the wing that took part in the last mission (panels). */
    var lastSortie: Int = 0
    /** Strategic bombing: the state to bomb (0 = the best target of the region) and what to aim at. */
    var targetState: Int = 0
    var bombTarget: BombTarget = BombTarget.INDUSTRY
    /** True for a wing made in the game from the stockpile (the order of battle does not list it, so the save keeps all of it). */
    var created: Boolean = false
    val strengthFraction: Double get() = if (maxPlanes <= 0) 0.0 else (planes.toDouble() / maxPlanes).coerceIn(0.0, 1.0)
    /** Air power of one plane for the superiority contest: gun attack plus a share of defence and agility. SIMPLIFIED, not the PC formula. */
    val powerPerPlane: Double get() = attack + defence * 0.3 + agility * 0.05
    /** Strike strength of one plane against the ground for CAS (design `air_ground_attack`, else its `air_attack`). */
    val casAttack: Double get() = if (groundAttack > 0.0) groundAttack else attack

    /** Take the numbers of [set] (the stats of the mission the wing is built for, plus the mission specific ones). */
    fun applyStats(set: io.cwmobile.air.PlaneStatSet) {
        stats = set
        val p = set.primary
        attack = p["air_attack"] ?: 0.0; defence = p["air_defence"] ?: 0.0; agility = p["air_agility"] ?: 0.0
        speed = p["maximum_speed"] ?: 0.0; range = p["air_range"] ?: 400.0; detection = p["surface_detection"] ?: 0.0
        reliability = p["reliability"] ?: 0.8; fuel = p["fuel_consumption"] ?: 0.0
        groundAttack = set.forMission("cas")["air_ground_attack"] ?: 0.0
        bombing = set.forMission("strategic_bomber")["air_bombing"] ?: 0.0
        val nb = if (set.can("naval_bomber")) set.forMission("naval_bomber") else set.forMission("port_strike")
        navalAttack = if (set.can("naval_bomber") || set.can("port_strike")) nb["naval_strike_attack"] ?: 0.0 else 0.0
        navalTargeting = if (set.can("naval_bomber") || set.can("port_strike")) nb["naval_strike_targetting"] ?: 0.0 else 0.0
        portAttack = if (set.can("port_strike")) set.forMission("port_strike")["naval_strike_attack"] ?: 0.0 else 0.0
    }

    override fun toString() = "AirWing#$id($owner $airframe x$planes @ state $baseState)"
}

class Region(
    val id: Int, val name: String?, val provinces: List<Int>, val seaProvinces: List<Int>, val landProvinces: List<Int>,
    val centre: MapPoint, val pixels: Long, val anchor: Int,
) {
    val isSea: Boolean get() = seaProvinces.isNotEmpty() && seaProvinces.size * 2 >= provinces.size
    val neighbours = LinkedHashSet<Int>()
}

/** Strategic regions of map/strategicregions with their sea provinces, a centre and a neighbour graph. */
class StrategicMap(val regions: Map<Int, Region>, private val regionOfProvince: IntArray) {
    fun regionOf(province: Int): Int = regionOfProvince.getOrElse(province) { 0 }
    fun region(id: Int): Region? = regions[id]
    val seaRegions: List<Region> by lazy { regions.values.filter { it.isSea } }

    companion object {
        fun build(list: List<StrategicRegion>, graph: ProvinceGraph, pixelCount: IntArray?): StrategicMap {
            val of = IntArray(graph.size)
            for (r in list) for (p in r.provinces) if (p in of.indices) of[p] = r.id
            val out = LinkedHashMap<Int, Region>()
            for (r in list) {
                val sea = r.provinces.filter { graph.isSea(it) }
                val land = r.provinces.filter { graph.isLand(it) }
                var sx = 0.0; var sy = 0.0; var w = 0.0; var px = 0L
                for (p in r.provinces) {
                    val c = graph.pixelCentroid(p); val n = (pixelCount?.getOrNull(p) ?: 1000).toDouble()
                    sx += c.x * n; sy += c.y * n; w += n; px += n.toLong()
                }
                val centre = if (w > 0) MapPoint((sx / w).toFloat(), (sy / w).toFloat()) else MapPoint(0f, 0f)
                // the anchor is the sea province nearest the centre of the region (where a fleet on a mission sits), else any province
                val pool = if (sea.isNotEmpty()) sea else r.provinces
                val anchor = pool.minByOrNull { p -> val c = graph.centre(p); Math.hypot((c.x - centre.x).toDouble(), (c.y - centre.y).toDouble()) } ?: 0
                out[r.id] = Region(r.id, r.name, r.provinces, sea, land, centre, px, anchor)
            }
            // neighbours: any two provinces joined by an edge that belong to different regions
            for (r in out.values) for (p in r.provinces) for (e in graph.edges(p)) {
                val o = of.getOrElse(e.to) { 0 }
                if (o != 0 && o != r.id) r.neighbours.add(o)
            }
            return StrategicMap(out, of)
        }
    }
}

/** A planned naval invasion (see [NavalAirWorld.planInvasion]). */
class Invasion(
    val id: Int, val owner: String, val divisionIds: List<Int>, val port: Int, val target: Int,
    val seaStart: Int, val seaLanding: Int, val route: IntArray, val regionsOnRoute: List<Int>,
) {
    /** Days of preparation done / needed. */
    var prepDone: Double = 0.0
    var prepNeeded: Double = 60.0
    enum class Phase { PREPARING, SAILING, LANDING, DONE, FAILED }
    var phase: Phase = Phase.PREPARING
    var leg: Int = 0
    var progress: Double = 0.0
    var landingHours: Double = 0.0
    var note: String = ""
    var escortFleet: Int = -1
    val transitProvince: Int get() = if (phase == Phase.SAILING || phase == Phase.LANDING) route[leg.coerceIn(0, route.size - 1)] else port
    val moving: Boolean get() = phase == Phase.SAILING
}
