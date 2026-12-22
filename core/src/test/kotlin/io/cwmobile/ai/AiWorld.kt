package io.cwmobile.ai

import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameData
import io.cwmobile.data.GameDate
import io.cwmobile.economy.EconomyDefs
import io.cwmobile.economy.EconomySim
import io.cwmobile.fx.FxWorld
import io.cwmobile.fx.MapHost
import io.cwmobile.fx.Scope
import io.cwmobile.game.Tri
import io.cwmobile.map.MapModel
import io.cwmobile.map.ProvinceMapCache
import io.cwmobile.military.*
import java.time.LocalDate

/**
 * Whole-world headless game for the AI tests: every country of the scenario has its divisions, the economy, the land systems, supply, the
 * script world with diplomacy and the war simulation (the navy and air layer is not part of it). Nobody is the player (tag "ZZZ"), so every
 * country is run by the AI. The order of a day follows GameSession/GameScreen: script world, economy, then 24 hourly steps of the war.
 */
class AiWorld(val root: DataRoot, val date: GameDate, withNavy: Boolean = true) {
    val data = GameData(root)
    val map = ProvinceMapCache.loadOrBuild(root, data.provinces, null)
    val model = MapModel(data, map, date)
    val graph: ProvinceGraph
    val world: MilitaryWorld
    val orders: OrderManager
    val sim: WarSim
    val eco: EconomySim
    val land: LandSystems
    val fx: FxWorld
    /** The navy and air layer (fleets, air wings, convoys, AI invasions); null when built without. */
    val naw: io.cwmobile.navalair.NavalAirWorld?
    val log = ArrayList<String>()
    var day = 1000L
    var logAll = false

    private val cpu = java.lang.management.ManagementFactory.getThreadMXBean()
    /** Cumulative CPU time of the test thread per system of the daily step (ns); CPU time keeps the numbers readable while other builds load the PC. */
    val cost = LinkedHashMap<String, Long>()
    val worst = LinkedHashMap<String, Long>()
    var dayCount = 0

    init {
        val blocked = data.states.values.filter { it.impassable }.flatMap { it.provinces }.toSet()
        graph = ProvinceGraph.build(root, data.provinces, map, null, blocked)
        graph.warm()
        world = MilitaryWorld.create(root, graph, date, null, model.stateOwner.values.filterNotNull().toSet())
        orders = OrderManager(world)
        sim = WarSim(world, orders, model, WarBook(), WarSim.combatFor(root, world) { graph.terrainName(it) }, { "ZZZ" }, { graph.terrainName(it) }, { "P$it" }, { it })
        sim.supply = SupplySystem(graph, model, SupplyDefines.load(root), RailNet.load(root), sim.wars, { "ZZZ" }, { t -> sim.stampOf(t) }, { sim.hoursTotal })
        orders.gate = { d, to -> sim.gate(d, to) }
        orders.onArrive = { d, to -> sim.onArrive(d, to) }
        sim.logger = { if (logAll) log.add(it) }
        sim.dayProvider = { day }

        eco = EconomySim(data, EconomyDefs(data), { model.stateOwner }, { model.ownerVersion }, date)
        eco.playerTag = "ZZZ"
        eco.canDeploy = { tag, p -> graph.isLand(p) && model.controller(p) == tag }
        eco.homeProvince = { tag -> model.capitalProvince(tag)?.takeIf { model.controller(it) == tag } ?: model.ownedProvinces(tag).firstOrNull { model.controller(it) == tag && graph.isLand(it) } }
        eco.loadStarts(model.stateOwner.values.filterNotNull().toSet())
        eco.territory = model
        eco.wars = sim.wars
        eco.controlStamp = { model.controlVersion }
        val adjCache = HashMap<String, Boolean>(); var adjStamp = -1
        eco.landAdjacentHook = { a, b ->
            if (adjStamp != model.ownerVersion) { adjCache.clear(); adjStamp = model.ownerVersion }
            adjCache.getOrPut(if (a < b) "$a|$b" else "$b|$a") {
                var found = false
                for (p in model.ownedProvinces(a)) {
                    if (!graph.isLand(p)) continue
                    for (n in graph.landNeighbours(p)) if (model.owner(n) == b) { found = true; break }
                    if (found) break
                }
                found
            }
        }
        sim.logistics = eco
        sim.fortLevelOf = { p -> eco.fortLevel(p) }
        eco.reset(world)
        sim.supply?.let { eco.linkSupply(it) }

        land = LandSystems(world, LandDefs.load(root, data.techs, world.battalions, world.equipment), DoctrineDefs.load(root), CommanderDefs.loadCached(root), LandDefines.load(root))
        land.playerTag = "ZZZ"
        land.startOf = { tag -> data.countryStart(tag, date) }
        land.researchedOf = { tag -> eco.eco(tag)?.researched ?: emptySet() }
        land.book = { sim.armies.book }
        land.idleOf = { dv -> sim.isIdle(dv) }
        land.upgradePerDay = { sim.upgradePerDay }
        land.logistics = { eco }
        eco.onDay = { land.daily(eco.day.toLong()) }
        land.tacticDefs = sim.combat.tactics?.defs
        world.land = land

        if (withNavy) {
            val defs = io.cwmobile.navalair.NavalAirDefines.load(root)
            val catalog = io.cwmobile.navalair.EquipmentCatalog.load(root)
            val adj = PixelAdjacency.loadOrCompute(root, map, graph.size, null)
            val strategic = io.cwmobile.navalair.StrategicMap.build(data.strategicRegions, graph, adj.pixelCount)
            val ports = io.cwmobile.navalair.NavalAirBuilder.portLevels(root, date)
            val specs = io.cwmobile.navalair.NavalAirBuilder.loadSpecs(root, date)
            val resolver = io.cwmobile.navalair.EquipmentResolver(catalog, io.cwmobile.navalair.VariantBook(root, date))
            val w = io.cwmobile.navalair.NavalAirWorld(graph, strategic, defs, model, sim.wars,
                { p -> (ports[p] ?: 0) + (eco.provinceLevel(p, "naval_base")) }, { st -> eco.level(st, "air_base") }, { "ZZZ" })
            w.ports = ports.filterValues { it >= 1 }.keys
            w.attachLand(world, orders, sim)
            w.dayProvider = { day }
            w.alignClock()
            w.repopulate = { io.cwmobile.navalair.NavalAirBuilder.populate(w, specs, resolver) }
            io.cwmobile.navalair.NavalAirBuilder.populate(w, specs, resolver)
            w.recompute()
            naw = w
            eco.importFactor = { tag -> w.importFactor(tag) }
            eco.convoys = { t -> w.convoys[t]?.let { it.total * w.convoyEfficiency(t) } ?: 0.0 }
            sim.supply?.extraSources = { tag -> w.seaSupplySources(tag).map { SupplySource(it.province, false, it.scale) } }
            sim.supply?.extraStamp = { w.seaSupplyVersion }
        } else naw = null

        fx = FxWorld(data, "ZZZ") { date }
        fx.setDate(LocalDate.of(date.year, date.month, date.day))
        fx.host = MapHost(model, { eco }, { sim }, { land })
        fx.logger = { if (logAll) log.add(it) }
        eco.modifiers = { tag -> fx.mods(tag) }
        eco.techBoost = { tag, t -> fx.claimTechBoost(tag, t) }
        eco.onReset = { fx.syncEconomyAll() }
        eco.stability = { t -> fx.stability(t) }
        eco.lawTrigger = { tag, b, occupied -> try { fx.conditions.evalLenient(b, Scope(tag, tag, occupied)) != Tri.FALSE } catch (_: Throwable) { true } }
        eco.sameFactionHook = { a, b -> fx.factions.sameFaction(a, b) }
        eco.ideologyHook = { t -> fx.dip.ruling(t)?.let { p -> data.ideologies.firstOrNull { it.id == p || p in it.subtypes }?.id } }
        eco.subjectHook = { sub, over -> fx.state(sub).overlord == over }
        land.ideaMods = { tag -> fx.mods(tag) }
        land.triggerOk = { tag, b -> try { fx.conditions.eval(b, Scope(tag)) != Tri.FALSE } catch (_: Throwable) { true } }
        naw?.alliance = { a, b -> a == b || fx.factions.sameFaction(a, b) }
        fx.bindSim(sim)
        fx.preload(model.stateOwner.values.filterNotNull().toSet())
        fx.syncEconomyAll()
    }

    private fun time(name: String, f: () -> Unit) {
        val t0 = cpu.currentThreadCpuTime; f(); val dt = cpu.currentThreadCpuTime - t0
        cost.merge(name, dt, Long::plus)
        if (dt > (worst[name] ?: 0L)) worst[name] = dt
    }

    /** One game day, like the game clock. */
    fun step() {
        val d = fx.date.plusDays(1)
        time("fx") { fx.daily(d) }
        time("economy+land") { eco.dailyTick(GameDate(d.year, d.monthValue, d.dayOfMonth, 12)) }
        time("war") {
            repeat(24) { orders.advance(1.0 / 24.0); sim.advance(1.0 / 24.0); naw?.advance(1.0 / 24.0) }
        }
        day++; dayCount++
    }

    fun run(days: Int) { repeat(days) { step() } }
    val today: LocalDate get() = fx.date

    /** Per-section cost from the Perf.slow scopes: name -> avg ms per day, worst ms. */
    fun sectionReport(top: Int = 14): String {
        val m = io.cwmobile.Perf.acc ?: return ""
        return m.entries.sortedByDescending { it.value[0] }.take(top).joinToString("; ") { "${it.key} ${"%.1f".format(it.value[0] / 1e6 / Math.max(1, dayCount))}/${"%.0f".format(it.value[1] / 1e6)}" }
    }

    fun costReport(): String = cost.entries.joinToString("; ") { "${it.key} avg ${"%.1f".format(it.value / 1e6 / Math.max(1, dayCount))} ms, worst ${"%.0f".format((worst[it.key] ?: 0L) / 1e6)} ms" }

    companion object {
        fun build(date: GameDate = GameDate.START_1936, withNavy: Boolean = System.getenv("CW_AI_NAVY") != "0"): AiWorld? {
            val root = DataRoot.fromSystemProperty()
            if (!root.isValid) return null
            SimClock.frozen = true
            io.cwmobile.Perf.acc = java.util.concurrent.ConcurrentHashMap()
            return AiWorld(root, date, withNavy)
        }
    }
}
