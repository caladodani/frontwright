package io.cwmobile.navalair

import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameData
import io.cwmobile.data.GameDate
import io.cwmobile.map.MapModel
import io.cwmobile.map.ProvinceMapCache
import io.cwmobile.military.MilitaryWorld
import io.cwmobile.military.OrderManager
import io.cwmobile.military.PixelAdjacency
import io.cwmobile.military.ProvinceGraph
import io.cwmobile.military.WarBook
import io.cwmobile.military.WarSim

/** Real-data test world: the full province graph, land OOBs of [landTags], and the navy and air layer of [navalTags] (all when null). */
class NavalAirEnv(
    val root: DataRoot, val data: GameData, val model: MapModel, val graph: ProvinceGraph, val world: MilitaryWorld,
    val orders: OrderManager, val sim: WarSim, val naw: NavalAirWorld, val log: MutableList<String>,
    /** Only with `air = true`: the economy the air war is linked to (stockpile, building damage, production). */
    val eco: io.cwmobile.economy.EconomySim? = null,
) {
    var day = 1000L

    /** Advance [days] days like the game clock: land orders and the war sim in hourly steps, the navy and air layer, the calendar. */
    fun run(days: Int) {
        repeat(days) {
            repeat(24) { orders.advance(1.0 / 24.0); sim.advance(1.0 / 24.0); naw.advance(1.0 / 24.0) }
            day++
        }
    }

    companion object {
        private var shared: Triple<GameData, MapModel, ProvinceGraph>? = null
        private var sharedRes: Triple<EquipmentCatalog, StrategicMap, NavalAirDefines>? = null
        private var sharedPlanes: io.cwmobile.air.PlaneDefs? = null

        fun build(date: GameDate = GameDate.START_1936, landTags: List<String> = listOf("GER", "POL"), navalTags: Collection<String>? = null, player: String = "GER", air: Boolean = false, weather: Boolean = false): NavalAirEnv? {
            val root = DataRoot.fromSystemProperty()
            if (!root.isValid) return null
            val (data, model0, graph) = synchronized(NavalAirEnv::class.java) {
                shared ?: run {
                    val data = GameData(root)
                    val map = ProvinceMapCache.loadOrBuild(root, data.provinces, null)
                    val model = MapModel(data, map, date)
                    val blocked = data.states.values.filter { it.impassable }.flatMap { it.provinces }.toSet()
                    val graph = ProvinceGraph.build(root, data.provinces, map, null, blocked)
                    Triple(data, model, graph).also { shared = it }
                }
            }
            // each test gets a fresh territory, so ownership/control changes of earlier tests do not leak
            val map = ProvinceMapCache.loadOrBuild(root, data.provinces, null)
            val model = MapModel(data, map, date)
            val world = MilitaryWorld.create(root, graph, date, landTags)
            val om = OrderManager(world)
            val log = ArrayList<String>()
            val sim = WarSim(world, om, model, WarBook(), WarSim.combatFor(root, world) { graph.terrainName(it) }, { player }, { graph.terrainName(it) }, { "P$it" }, { it })
            om.gate = { d, to -> sim.gate(d, to) }
            om.onArrive = { d, to -> sim.onArrive(d, to) }
            sim.logger = { log.add(it) }
            val res = synchronized(NavalAirEnv::class.java) {
                sharedRes ?: run {
                    val cat = EquipmentCatalog.load(root)
                    val adj = PixelAdjacency.loadOrCompute(root, model0.provinceMap, graph.size, null)
                    val sm = StrategicMap.build(data.strategicRegions, graph, adj.pixelCount)
                    Triple(cat, sm, NavalAirDefines.load(root)).also { sharedRes = it }
                }
            }
            val ports = NavalAirBuilder.portLevels(root, date)
            val naw = NavalAirWorld(graph, res.second, res.third, model, sim.wars, { p -> ports[p] ?: 0 }, { s -> data.states[s]?.at(date)?.buildings?.get("air_base") ?: 0 }, { player })
            naw.ports = ports.filterValues { it >= 1 }.keys
            naw.attachLand(world, om, sim)
            naw.logger = { log.add(it) }
            var eco: io.cwmobile.economy.EconomySim? = null
            if (air) {
                val tags = (landTags + (navalTags ?: emptyList())).toSet().toList()
                val e = io.cwmobile.economy.EconomySim(data, io.cwmobile.economy.EconomyDefs(data), { model.stateOwner }, { model.ownerVersion }, date)
                e.playerTag = player
                e.loadStarts(tags)
                e.canDeploy = { tag, p -> model.controller(p) == tag && graph.isLand(p) }
                e.homeProvince = { tag -> model.capitalProvince(tag) }
                e.territory = model; e.wars = sim.wars; e.controlStamp = { model.controlVersion }
                e.lend.lastAiDay = 1_000_000; e.trade.lastAiDay = 1_000_000
                e.reset(world)
                sim.logistics = e
                eco = e
            }
            val env = NavalAirEnv(root, data, model, graph, world, om, sim, naw, log, eco)
            naw.dayProvider = { env.day }
            val planes = synchronized(NavalAirEnv::class.java) { sharedPlanes ?: io.cwmobile.air.PlaneDefs.load(root, data.techs, res.first, res.third).also { sharedPlanes = it } }
            val resolver = EquipmentResolver(res.first, VariantBook(root, date), planes)
            val specs = NavalAirBuilder.loadSpecs(root, date, navalTags)
            NavalAirBuilder.populate(naw, specs, resolver)
            naw.repopulate = { NavalAirBuilder.populate(naw, specs, resolver); naw.bindDesigns() }
            if (air) {
                io.cwmobile.air.AirWiring.wire(naw, planes, root, data, date, { eco }, model.height, weather) { setOf(player) }
                naw.bindDesigns()
                eco?.remapLegacyLines()  // the game does this at its next daily tick (the air layer is built on another thread)
            }
            sim.dayProvider = { env.day }
            return env
        }
    }
}
