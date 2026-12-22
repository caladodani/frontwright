package io.cwmobile.map

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.Camera
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.math.Matrix4
import io.cwmobile.data.GameDate
import io.cwmobile.gfx.FlagSize
import io.cwmobile.gfx.GfxAssets
import io.cwmobile.gfx.RuntimeAtlas
import io.cwmobile.military.Division
import io.cwmobile.military.MilitarySave
import io.cwmobile.military.MilitaryWorld
import io.cwmobile.military.OrderManager
import io.cwmobile.military.restoreState
import io.cwmobile.military.restoreTemplates
import io.cwmobile.military.toSave
import io.cwmobile.military.ProvinceGraph
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Division counters drawn over the map. All art comes from the user's own install at runtime: the counter frame,
 * ideology corner, NATO type symbols and strength/organisation bars from interface/mapicons.gfx and subuniticons.gfx
 * (GFX_onmap_unit_counter, GFX_onmap_unit_counter_ideology, GFX_unit_<battalion>_icon_medium_white,
 * GFX_mapicon_unit_bar_*), and the country flag from gfx/flags/medium. The layout follows the game's
 * `unit_counter` window in interface/mapicons.gui (66x27 frame, flag slot at the left, symbol or count in the right box).
 *
 * Levels of detail (SIMPLIFIED: the PC groups by its own zoom steps and army/army group hierarchy, this does not):
 *  - close zoom (below [INDIVIDUAL_ZOOM]): one counter per division at its unitstacks.txt slot,
 *  - mid zoom (below [STACK_ZOOM]): one counter per province and owner at slot 0, showing the division count,
 *  - far zoom: stacks are merged per owner inside screen cells, so the marker count stays bounded.
 * Counters keep an almost constant size in screen pixels. Everything is culled to the view, grouped once when the world
 * is built, and the count text widths are cached.
 *
 * The world is built on a worker thread (province graph and OOB parse, a few seconds), the layer draws nothing until then.
 *
 * Orders (see [OrderManager] for the movement rules and their simplifications): tap a counter to select it (tap it again to
 * deselect), long-press a counter to select every division of that owner in its province, tap a land province of your
 * own country to order the selection there, or drag from a selected counter to the target. Moving divisions are drawn on their
 * own at an interpolated position and the remaining route is drawn as an arrow from the game's gfx/maparrows/default_pattern.dds.
 * Only the player's divisions can be ordered, other countries do not move.
 */
class UnitLayer(private val model: MapModel, private val assets: () -> GfxAssets?, private val cacheDir: java.io.File?) {

    enum class Filter(val label: String) { ALL("Units: all"), MINE("Units: mine"), OFF("Units: off") }

    /** One counter's worth of divisions in a province for one owner. */
    private class Group(
        val owner: String, val province: Int, val x: Float, val y: Float, val count: Int,
        val unit: String, val str: Float, val org: Float, val divs: IntArray,
        /** Intel level of the viewer for this stack (IntelLevel ordinal) and the count the counter shows (an estimate below FULL). */
        val q: Int = 3, val shown: Int = count,
    )

    private class Snapshot(
        val owners: Array<String>, val x: FloatArray, val y: FloatArray, val unit: Array<String>,
        val str: FloatArray, val org: FloatArray, val groups: Array<Group>,
        /** Position of the division inside its province stack, stack size, and how far apart its slots are in map pixels. */
        val idx: IntArray, val cnt: IntArray, val spread: FloatArray,
        /** Indices of the divisions that are walking (drawn on their own). */
        val moving: IntArray,
        /** Intel level per division (IntelLevel ordinal: 3 full, 2 medium, 1 low; own and allied divisions are 3). */
        val q: IntArray = IntArray(0),
    )

    /** What is drawn: one counter. Reused every frame. */
    private class Item {
        var owner = ""; var sx = 0f; var sy = 0f; var count = 0; var unit = ""; var str = 1f; var org = 1f; var wx = 0f; var wy = 0f
        /** Intel level of what the counter shows (3 full, 2 medium, 1 low) and the number it prints. */
        var q = 3; var shown = 0
        /** Division indices this counter stands for, and whether any is selected. */
        var mem = IntArray(4); var memN = 0; var sel = false; var oos = false
        fun reset() { memN = 0; sel = false; oos = false }
        fun add(i: Int) { if (memN == mem.size) mem = mem.copyOf(memN * 2); mem[memN++] = i }
        fun addAll(a: IntArray) { for (i in a) add(i) }
    }

    @Volatile private var snap: Snapshot? = null
    @Volatile var status: String = "units: not started"
        private set
    @Volatile private var started = false
    var filter = Filter.ALL
    private var playerTag = ""
    val player: String get() = playerTag

    // ---- orders ----
    @Volatile var world: MilitaryWorld? = null
        private set
    @Volatile var orderManager: OrderManager? = null
        private set
    /** Wars, battles, occupation (null until the unit world is built). */
    @Volatile var sim: io.cwmobile.military.WarSim? = null
        private set
    /** Fleets, transports, air bases and the Air/Sea view (the navy and air world is built after the land world; see [NavalAirLayer]). */
    val navalAir = NavalAirLayer(model, assets).also { it.landSeen = { p -> isLandSeen(p) }; it.friendlyTags = { friendlyTags() }; it.hourOfDay = { hourProvider() } }
    /** The economy (production, manpower, research, construction, training); null while the world loads or when it failed to start. */
    @Volatile var economy: io.cwmobile.economy.EconomySim? = null
        private set
    /** Equipment, technology, experience, doctrine, commander and designer systems of the land forces; null while the world loads. */
    @Volatile var land: io.cwmobile.military.LandSystems? = null
        private set
    private var startDate = GameDate.START_1936
    /** Incremented by every [start] that builds a world; a worker whose number is stale drops its result. */
    @Volatile private var buildGen = 0
    private var lastBuildNs = 0L
    private var simVersionSeen = -1
    private var worldVersionSeen = -1
    /** Called (GL thread) when the player taps a battle icon. */
    var onBattleTap: ((io.cwmobile.military.Battle) -> Unit)? = null
    /** Game day number for war start dates, supplied by the game screen. */
    var dayProvider: () -> Long = { 0L }
    /** Hour of the game clock (0..23), supplied by the game screen; the navy layer's daily step follows the calendar's midnight. */
    var hourProvider: () -> Int = { 0 }
    /** Land provinces the player's fog of war shows right now (set when the snapshot is built); the navy layer's spotting uses them for the coast. */
    @Volatile private var seenLand: BooleanArray = BooleanArray(0)
    fun isLandSeen(p: Int): Boolean = seenLand.getOrElse(p) { false }
    /** The player's side for sight purposes: itself, faction, overlord and subjects. */
    fun friendlyTags(): Set<String> = friendlySet.ifEmpty { setOf(playerTag) }
    /** Countries whose divisions the player always sees (itself, its faction, overlord and subjects); supplied by the game screen. */
    var friendlyProvider: () -> Set<String> = { setOf(playerTag) }
    private var friendlySet: Set<String> = emptySet()
    private var controlSeen = -1
    private var intelSeen = -1
    private var fogDirty = true
    private var lastFriendlyNs = 0L
    private class BattleHit(val x: Float, val y: Float, val w: Float, val h: Float, val province: Int)
    private val battleHits = ArrayList<BattleHit>()
    private var graph: ProvinceGraph? = null
    private var startProvince = IntArray(0)
    private var selMask = BooleanArray(0)
    private var snapVersion = -1
    private var pendingApply = false
    private var pendingSave: MilitarySave? = null
    /** Called on the GL thread when the selection changes. */
    var onSelectionChanged: (() -> Unit)? = null
    /** Short feedback for the player (toast). */
    var onMessage: ((String) -> Unit)? = null
    /** Screen line (x0, y0, x1, y1; y down) of a drag-to-order gesture in progress, or null. */
    var dragLine: FloatArray? = null
    private var lastOrder: List<Item> = emptyList()
    private var lastCw = 0f
    private var lastCh = 0f
    private var lastVh = 1f
    private val arrowVerts = FloatArray(20)
    private var poly = FloatArray(256)

    private val W = model.width.toFloat()
    private val H = model.height.toFloat()
    private val pool = ArrayList<Item>()
    private var used = 0
    private val clusters = HashMap<Long, Item>()
    private val ideologyFrame = HashMap<String, Int>()
    private val flagPath = HashMap<String, String?>()
    private val iconName = HashMap<String, String?>()
    private val numberWidth = HashMap<Int, Float>()
    private val layout = GlyphLayout()
    private val atlas = RuntimeAtlas(1024)
    private val spriteRegs = HashMap<String, RuntimeAtlas.Reg>()
    private val flagRegs = HashMap<String, RuntimeAtlas.Reg>()
    private val ideoRegs = HashMap<String, RuntimeAtlas.Reg>()
    private val iconRegs = HashMap<String, RuntimeAtlas.Reg>()
    private var digits: Array<RuntimeAtlas.Reg?>? = null
    private val digitOx = FloatArray(10); private val digitOy = FloatArray(10); private val digitAdv = FloatArray(10)
    private val proj = Matrix4()
    private val col = Color()
    /** Last frame's draw stats, for the debug log. */
    var lastDrawn = 0
        private set

    fun cycleFilter(): Filter { filter = Filter.values()[(filter.ordinal + 1) % Filter.values().size]; return filter }

    /** Build the military world for [date] on a worker thread. Safe to call more than once; later calls are ignored. */
    /** [force] drops the built unit world even for the same scenario date (a game continued as another country needs its own player-bound economy, land systems and navy). */
    fun start(player: String, date: GameDate, force: Boolean = false) {
        playerTag = player
        if (started && date == startDate && !force) return
        // a game for another scenario date (1936 then 1939 in one app run) needs its own divisions: drop the old world
        val gen = ++buildGen
        if (started) {
            snap = null; world = null; orderManager = null; sim = null; graph = null; economy = null; land = null; navalAir.world = null
            startProvince = IntArray(0); selMask = BooleanArray(0); snapVersion = -1; simVersionSeen = -1; worldVersionSeen = -1
            lastOrder = emptyList(); pendingSave = null; pendingApply = true
        }
        startDate = date
        started = true
        status = "units: building"
        Thread({
            try {
                val t0 = System.nanoTime()
                val d = model.data
                // the OOB parse does not need the graph: run both at once
                io.cwmobile.military.MilitaryWorld.timing = { Gdx.app.log("CwMobile", "unit world: $it") }
                var pre: io.cwmobile.military.MilitaryWorld.Preloaded? = null
                var preErr: Throwable? = null
                val preThread = Thread({ try { pre = io.cwmobile.military.MilitaryWorld.preload(d.root, date, null, cacheDir, landOnly = true) } catch (t: Throwable) { preErr = t } }, "cw-unit-oob")
                preThread.start()
                val graph = ProvinceGraph.build(d.root, d.provinces, model.provinceMap, cacheDir,
                    d.states.values.filter { it.impassable }.flatMap { it.provinces }.toSet())
                graph.warm()
                val tGraph = System.nanoTime()
                preThread.join()
                preErr?.let { throw it }
                val world = MilitaryWorld.create(graph, pre!!, date, d.states.values.mapNotNull { it.at(date).owner }.toSet())
                Gdx.app.log("CwMobile", "unit world: graph done at ${(tGraph - t0) / 1_000_000} ms, joined+spawned at ${(System.nanoTime() - t0) / 1_000_000} ms")
                if (gen != buildGen) return@Thread
                this.graph = graph
                startProvince = IntArray(world.divisions.size) { world.divisions[it].province }
                selMask = BooleanArray(world.divisions.size)
                val om = OrderManager(world)
                orderManager = om
                val combat = io.cwmobile.military.WarSim.combatFor(d.root, world) { graph.terrainName(it) }
                val sim = io.cwmobile.military.WarSim(world, om, model, io.cwmobile.military.WarBook(), combat, { playerTag },
                    { graph.terrainName(it) }, { provinceName(it) }, { d.countryName(it) })
                sim.dayProvider = { dayProvider() }
                sim.frameBudgetNanos = 4_000_000L
                sim.onEvent = { msg -> onMessage?.invoke(msg) }
                sim.logger = { msg -> Gdx.app.log("CwMobile", "war: $msg") }
                om.gate = { dv, to -> sim.gate(dv, to) }
                om.onArrive = { dv, to -> sim.onArrive(dv, to) }
                try {
                    val te = System.nanoTime()
                    val eco = io.cwmobile.economy.EconomySim(d, io.cwmobile.economy.EconomyDefs(d), { model.stateOwner }, { model.ownerVersion }, date)
                    eco.importFactor = { tag -> navalAir.world?.importFactor(tag) ?: 1.0 }
                    eco.playerTag = player
                    eco.canDeploy = { tag, p -> graph.isLand(p) && model.controller(p) == tag }
                    eco.homeProvince = { tag -> model.capitalProvince(tag)?.takeIf { model.controller(it) == tag } ?: model.ownedProvinces(tag).firstOrNull { model.controller(it) == tag && graph.isLand(it) } }
                    eco.onNews = { _, msg -> onMessage?.invoke(msg) }
                    eco.logger = { msg -> Gdx.app.log("CwMobile", msg) }
                    eco.loadStarts(model.stateOwner.values.filterNotNull().toSet())
                    // occupation, trade and lend-lease need the map, the wars and the convoys
                    eco.territory = model
                    eco.wars = sim.wars
                    eco.controlStamp = { model.controlVersion }
                    val convoyStart = HashMap<String, Double>()  // the history `set_convoys` stands in until the navy and air world is built
                    eco.convoys = { t -> navalAir.world?.let { w -> (w.convoys[t]?.total ?: 0.0) * w.convoyEfficiency(t) } ?: convoyStart.getOrPut(t) { try { io.cwmobile.navalair.NavalAirBuilder.convoysOf(d.root, t, date).toDouble() } catch (_: Throwable) { 0.0 } } }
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
                    this.economy = eco
                    Gdx.app.log("CwMobile", "economy: ${eco.startTags().size} country starts loaded in ${(System.nanoTime() - te) / 1_000_000} ms")
                } catch (t: Throwable) {
                    Gdx.app.error("CwMobile", "economy failed to start", t)
                }
                try {
                    val tl = System.nanoTime()
                    val eco = this.economy
                    val land = io.cwmobile.military.LandSystems(world, io.cwmobile.military.LandDefs.load(d.root, d.techs, world.battalions, world.equipment), io.cwmobile.military.DoctrineDefs.load(d.root), io.cwmobile.military.CommanderDefs.loadCached(d.root), io.cwmobile.military.LandDefines.load(d.root))
                    land.playerTag = player
                    land.startOf = { tag -> d.countryStart(tag, date) }
                    if (eco != null) land.researchedOf = { tag -> eco.eco(tag)?.researched ?: emptySet() }
                    land.book = { sim.armies.book }
                    land.idleOf = { dv -> sim.isIdle(dv) }
                    land.upgradePerDay = { sim.upgradePerDay }
                    eco?.let { e -> land.logistics = { e }; e.onDay = { land.daily(e.day.toLong()) } }
                    land.onNews = { tag, msg -> if (tag == playerTag) onMessage?.invoke(msg) }
                    land.logger = { msg -> Gdx.app.log("CwMobile", msg) }
                    land.tacticDefs = sim.combat.tactics?.defs
                    world.land = land
                    try { land.warmUp() } catch (t: Throwable) { Gdx.app.error("CwMobile", "land warm-up failed", t) }
                    this.land = land
                    Gdx.app.log("CwMobile", "land systems: ${land.defs.modules.size} modules, ${land.doctrines.subs.size} doctrines, ${land.commanders.characters.size} commanders loaded in ${(System.nanoTime() - tl) / 1_000_000} ms")
                } catch (t: Throwable) { Gdx.app.error("CwMobile", "land systems failed to start", t) }
                try {
                    val ts = System.nanoTime()
                    sim.supply = io.cwmobile.military.SupplySystem(graph, model, io.cwmobile.military.SupplyDefines.load(d.root), io.cwmobile.military.RailNet.load(d.root), sim.wars, { playerTag }, { t -> sim.stampOf(t) }, { sim.hoursTotal })
                    sim.supply?.extraSources = { tag -> navalAir.world?.seaSupplySources(tag)?.map { io.cwmobile.military.SupplySource(it.province, false, it.scale) } ?: emptyList() }
                    sim.supply?.extraStamp = { navalAir.world?.seaSupplyVersion ?: 0 }
                    this.economy?.let { eco -> sim.supply?.let { sp -> eco.linkSupply(sp) } }
                    sim.armies.onMessage = { msg -> onMessage?.invoke(msg) }
                    model.supplyShade = { p -> supplyShade(p) }
                    Gdx.app.log("CwMobile", "supply: defines and railways loaded in ${(System.nanoTime() - ts) / 1_000_000} ms")
                } catch (t: Throwable) { Gdx.app.error("CwMobile", "supply failed to start", t) }
                this.sim = sim
                this.world = world
                navalAir.startBuild(player, date, graph, world, om, sim, { economy }, cacheDir) { gen != buildGen }
                snap = buildSnapshot(world, om)
                snapVersion = om.version
                val ms = (System.nanoTime() - t0) / 1_000_000
                status = "units: ${world.divisions.size} divisions"
                if (System.getProperty("cw.unitdump") != null) for (dv in world.divisions) if (dv.owner == player) { val ps = world.position(dv); Gdx.app.log("CwMobile", "unitdump ${dv.id} prov=${dv.province} x=${ps.x} y=${ps.y} ${dv.template.name}") }
                Gdx.app.log("CwMobile", "unit layer ready: ${world.divisions.size} divisions, ${snap?.groups?.size} stacks in $ms ms")
            } catch (t: Throwable) {
                status = "units: failed"
                Gdx.app.error("CwMobile", "unit layer failed", t)
            }
        }, "cw-unit-layer").also { it.isDaemon = true }.start()
    }

    /** Division icon rule (SIMPLIFIED): the battalion with the highest `priority` among the regiments, else among the support. */
    private val mainUnitOf = java.util.IdentityHashMap<io.cwmobile.military.DivisionTemplate, String>()
    private fun mainUnit(world: MilitaryWorld, d: io.cwmobile.military.Division): String = mainUnitOf.getOrPut(d.template) { mainUnitUncached(world, d) }

    private fun mainUnitUncached(world: MilitaryWorld, d: io.cwmobile.military.Division): String {
        val t = d.template
        fun best(list: List<io.cwmobile.military.TemplateSlot>) =
            list.mapNotNull { world.battalions[it.unit] }.maxByOrNull { it.priority }?.id
        return best(t.regiments) ?: best(t.support) ?: "infantry"
    }

    private fun buildSnapshot(world: MilitaryWorld, om: OrderManager): Snapshot {
        val g = world.graph
        val divs = world.divisions
        val n = divs.size
        // fog of war: divisions the player cannot see get no owner, so they are neither drawn nor hit-tested
        val vis = visibleProvinces(world)
        val own = vis.first; val seen = vis.second
        // intel of the viewer per province: border presence (own land 1, next to own land 0.5) combined with radar, recon and the country level (io.cwmobile.intel)
        val tq = System.nanoTime()
        val iw = navalAir.world?.intel
        val qProv = if (iw == null) IntArray(g.size) { if (seen[it]) 3 else 0 } else iw.levelsFor(playerTag, own, seen)
        seenLand = BooleanArray(g.size) { qProv[it] >= 2 }
        io.cwmobile.Perf.slow("intel.fog", tq)
        val qDiv = IntArray(n) { val d = divs[it]; if (d.removed) 0 else if (d.owner in friendlySet) 3 else qProv.getOrElse(d.province) { 0 } }
        val owners = Array(n) { val d = divs[it]; if (d.removed || qDiv[it] <= 0) "" else d.owner }
        val xs = FloatArray(n); val ys = FloatArray(n)
        val units = Array(n) { mainUnit(world, divs[it]) }
        val str = FloatArray(n) { divs[it].strength.toFloat() }
        val org = FloatArray(n) { divs[it].organisation.toFloat() }
        val indexOfId = HashMap<Int, Int>(n * 2)
        for (i in 0 until n) indexOfId[divs[i].id] = i
        val idx = IntArray(n); val cnt = IntArray(n) { 1 }; val spread = FloatArray(n)
        val movingList = ArrayList<Int>()
        for (i in 0 until n) if (!divs[i].removed && om.isMoving(divs[i].id)) movingList.add(i)
        // walking divisions do not take a slot in the stack they left or will join
        val provinces = HashSet<Int>()
        for (d in divs) if (!d.removed) provinces.add(d.province)
        class Acc(val owner: String, val province: Int, val first: Int) { var count = 0; var s = 0f; var o = 0f; val unitCount = HashMap<String, Int>(); val members = ArrayList<Int>() }
        val groups = LinkedHashMap<String, Acc>()
        for (prov in provinces) {
            val stay = world.divisionsAt(prov).filter { !om.isMoving(it.id) }.map { indexOfId[it.id]!! }
            if (stay.isEmpty()) continue
            stay.forEachIndexed { k, i -> val p = g.stackPosition(prov, k); xs[i] = p.x; ys[i] = H - p.y }
            var sp = 0f
            for (a in stay) for (b in stay) sp = max(sp, Math.hypot((xs[a] - xs[b]).toDouble(), (ys[a] - ys[b]).toDouble()).toFloat())
            stay.forEachIndexed { k, i -> idx[i] = k; cnt[i] = stay.size; spread[i] = sp }
        }
        for (i in 0 until n) {
            if (owners[i].isEmpty() || om.isMoving(divs[i].id)) continue
            val a = groups.getOrPut(owners[i] + "|" + divs[i].province) { Acc(owners[i], divs[i].province, i) }
            a.count++; a.s += str[i]; a.o += org[i]; a.members.add(i)
            a.unitCount.merge(units[i], 1, Int::plus)
        }
        for (i in movingList) {
            val o = om.orders[divs[i].id] ?: continue
            val p = om.position(o); xs[i] = p.x; ys[i] = H - p.y
        }
        val day = dayProvider()
        val list = groups.values.map { a ->
            val q = qDiv[a.first]
            val shown = if (q >= 3 || iw == null) a.count else iw.estimate(a.count, if (q == 2) io.cwmobile.intel.IntelLevel.MEDIUM else io.cwmobile.intel.IntelLevel.LOW, a.owner.hashCode() * 31 + a.province, day)
            Group(a.owner, a.province, xs[a.first], ys[a.first], a.count, a.unitCount.maxByOrNull { it.value }!!.key, a.s / a.count, a.o / a.count, a.members.toIntArray(), q, shown)
        }
        return Snapshot(owners, xs, ys, units, str, org, list.toTypedArray(), idx, cnt, spread, movingList.toIntArray(), qDiv)
    }

    /**
     * Border presence for the fog of war: the divisions of [friendlySet] are always seen; other divisions are seen in full in a province controlled by a
     * friendly country or holding a friendly division, and at half intel in a land neighbour of one of those. Radar, recon and the country intel level
     * (io.cwmobile.intel.IntelWorld) add to that; the result decides whether a stack is hidden, a '?' counter, a counter with an estimated size, or exact.
     * Returns (own provinces, own plus their land neighbours).
     */
    private fun visibleProvinces(world: MilitaryWorld): Pair<BooleanArray, BooleanArray> {
        val g = world.graph
        val own = BooleanArray(g.size)
        for (p in 0 until g.size) if (g.isLand(p) && model.controller(p)?.let { it in friendlySet } == true) own[p] = true
        for (d in world.divisions) if (!d.removed && d.owner in friendlySet && d.province in own.indices) own[d.province] = true
        val seen = own.copyOf()
        for (p in own.indices) if (own[p]) for (nb in g.landNeighbours(p)) if (nb in seen.indices) seen[nb] = true
        return own to seen
    }

    private fun item(): Item { if (used == pool.size) pool.add(Item()); return pool[used++].also { it.reset() } }

    /** The live ruling party of a country (the ideology of its flag and counter frame follow elections and coups); null = the start party. Set by the game screen. */
    var ruling: (String) -> String? = { null }
    /** Changes whenever any ruling party changed; the caches of flags and frames are dropped then. */
    var rulingStamp: () -> Int = { 0 }
    private var seenRulingStamp = 0
    private fun checkRuling() {
        val st = rulingStamp()
        if (st == seenRulingStamp) return
        seenRulingStamp = st
        flagPath.clear(); ideologyFrame.clear(); flagRegs.clear()
    }
    private fun partyOf(tag: String): String? = ruling(tag) ?: model.data.countryStart(tag)?.rulingParty

    private fun flagFor(tag: String): String? = flagPath.getOrPut(tag) {
        val a = assets() ?: return@getOrPut null
        val ideo = partyOf(tag)
        a.flags.path(tag, ideo, FlagSize.MEDIUM)
    }

    private fun frameFor(tag: String): Int = ideologyFrame.getOrPut(tag) {
        val p = (partyOf(tag) ?: "").lowercase()
        when {
            "commun" in p || "soviet" in p -> 1
            "fasc" in p || "nazi" in p -> 2
            "democ" in p || "liberal" in p || "social" in p -> 0
            else -> 3
        }
    }

    private fun iconFor(a: GfxAssets, unit: String): String? = iconName.getOrPut(unit) {
        listOf("GFX_unit_${unit}_icon_medium_white", "GFX_unit_infantry_icon_medium_white").firstOrNull { a.db.sprite(it) != null }
    }

    // ---- runtime atlas helpers ----

    /** Drop the atlas (the GL context may have been lost while paused); regions are re-added on demand. */
    fun onResume() { atlas.clear(); spriteRegs.clear(); flagRegs.clear(); ideoRegs.clear(); iconRegs.clear(); digits = null }

    /** Atlas region of frame [frame] of the game's sprite [name], or null while its texture is loading. */
    private fun reg(a: GfxAssets, name: String, frame: Int, cache: HashMap<String, RuntimeAtlas.Reg> = spriteRegs, key: String = name + "#" + frame): RuntimeAtlas.Reg? {
        cache[key]?.let { return it }
        val d = a.db.sprite(name) ?: return null
        val tp = d.texture ?: return null
        val t = a.textures.texOrNull(tp) ?: return null
        val n = d.frames.coerceAtLeast(1)
        val f = frame.coerceIn(0, n - 1)
        val r = atlas.add(key, t, f.toFloat() / n, 1f, (f + 1f) / n, 0f, t.width / n, t.height) ?: return null
        cache[key] = r
        return r
    }

    private fun ideologyReg(a: GfxAssets, owner: String) = reg(a, "GFX_onmap_unit_counter_ideology", frameFor(owner), ideoRegs, "ideo#" + frameFor(owner))

    private fun iconReg(a: GfxAssets, unit: String): RuntimeAtlas.Reg? {
        val icon = iconFor(a, unit) ?: return null
        return reg(a, icon, 1, iconRegs, icon + "#1")
    }

    private fun flagReg(a: GfxAssets, owner: String): RuntimeAtlas.Reg? {
        flagRegs[owner]?.let { return it }
        val fp = flagFor(owner) ?: return null
        val t = a.textures.texOrNull(fp) ?: return null
        val r = atlas.add("flag#$owner#$fp", t, 0f, 1f, 1f, 0f, t.width, t.height) ?: return null
        flagRegs[owner] = r
        return r
    }

    /** Copy the ten digit glyphs of [font] into the atlas (once) and measure their placement. False while the font page is not ready. */
    private fun digitRegs(font: BitmapFont, atl: RuntimeAtlas): Boolean {
        if (digits != null) return true
        val oldScale = font.data.scaleX
        font.data.setScale(1f)
        val cache = font.cache
        val out = arrayOfNulls<RuntimeAtlas.Reg>(10)
        for (d in 0..9) {
            cache.clear()
            cache.addText(d.toString(), 0f, 0f)
            val v = cache.vertices
            if (cache.getLayouts().size == 0 || v.size < 20) { font.data.setScale(oldScale); return false }
            val tex = font.getRegion().texture
            digitOx[d] = v[0]; digitOy[d] = v[1]
            digitAdv[d] = font.data.getGlyph(('0' + d)).xadvance.toFloat()
            val w = Math.round(v[10] - v[0]); val h = Math.round(v[11] - v[1])
            out[d] = atl.add("digit#$d", tex, v[3], v[4], v[13], v[14], w, h) ?: run { font.data.setScale(oldScale); return false }
        }
        cache.clear()
        font.data.setScale(oldScale)
        digits = out
        return true
    }

    private fun drawCount(batch: SpriteBatch, at: com.badlogic.gdx.graphics.Texture, count: Int, cx: Float, y: Float, sc: Float) {
        val ds = digits ?: return
        val s = min(count, 99999).toString()
        var w = 0f
        for (c in s) w += digitAdv[c - '0'] * sc
        var x = cx - w / 2f
        batch.setColor(0.92f, 0.92f, 0.85f, 1f)
        for (c in s) {
            val d = c - '0'
            val r = ds[d] ?: continue
            batch.draw(at, x + digitOx[d] * sc, y + digitOy[d] * sc, r.w * sc, r.h * sc, r.u, r.v, r.u2, r.v2)
            x += digitAdv[d] * sc
        }
        batch.setColor(1f, 1f, 1f, 1f)
    }

    /**
     * Draw the counters for [cam]. [batch] must not be inside begin(). Screen space: x/y in pixels, y up.
     * [uiScale] scales the 66x27 counter to the device (about 1.0 at 1440 px of screen height).
     */
    fun draw(batch: SpriteBatch, cam: Camera, zoom: Float, wrapX: Boolean, fonts: io.cwmobile.gfx.FontRegistry?) {
        if (snap == null) return
        applyPending()
        val s = current() ?: return
        if (filter == Filter.OFF) return
        val a = assets() ?: return
        if (!a.ready) return
        val vw = cam.viewportWidth; val vh = cam.viewportHeight
        val ui = vh / 1440f
        // the counter shrinks a little when zoomed far out so the merged markers do not cover the map
        val farShrink = (1f - 0.25f * ((zoom - STACK_ZOOM) / 1.0f).coerceIn(0f, 1f))
        val cs = (CLOSE_SCALE * ui * farShrink).coerceAtLeast(0.6f)
        val cw = 66f * cs; val ch = 27f * cs
        val mine = filter == Filter.MINE

        used = 0
        val kMin = if (wrapX) floor(((cam.position.x - vw * zoom / 2f) / W).toDouble()).toInt() else 0
        val kMax = if (wrapX) floor(((cam.position.x + vw * zoom / 2f) / W).toDouble()).toInt() else 0
        val inv = 1f / zoom
        val padX = cw; val padY = ch * 2f
        drawFronts(batch, cam, zoom, a, cs, vw, vh, kMin, kMax, fonts)
        drawArrows(batch, cam, zoom, a, cs, vw, vh, kMin, kMax)
        // zoomed far out: no counters at all (cleaner strategic view, saves the cluster pass); battles stay visible
        if (zoom > HIDE_ZOOM) {
            used = 0; lastDrawn = 0; lastOrder = emptyList()
            drawBattles(batch, cam, zoom, a, cs, vw, vh, kMin, kMax, fonts); return
        }

        if (zoom > STACK_ZOOM) clusters.clear()
        val cell = cw * 1.15f
        for (k in kMin..kMax) {
            val ox = k * W
            fun emit(owner: String, wx: Float, wy0: Float, count: Int, unit: String, st: Float, og: Float, fan: Float = 0f, div: Int = -1, divs: IntArray? = null, q: Int = 3, shown: Int = count) {
                if (owner.isEmpty() || mine && owner != playerTag) return
                val sx = (wx + ox - cam.position.x) * inv + vw / 2f
                val sy = (wy0 - cam.position.y) * inv + vh / 2f + fan
                if (sx < -padX || sx > vw + padX || sy < -padY || sy > vh + padY) return
                if (zoom > STACK_ZOOM) {
                    val key = (owner.hashCode().toLong() shl 40) xor ((floor(sx / cell).toLong() and 0xFFFFF) shl 20) xor (floor(sy / cell).toLong() and 0xFFFFF)
                    val it = clusters[key]
                    if (it == null) {
                        val n = item(); n.owner = owner; n.sx = sx; n.sy = sy; n.count = count; n.unit = unit; n.str = st * count; n.org = og * count; n.q = q; n.shown = shown
                        if (div >= 0) n.add(div) else if (divs != null) n.addAll(divs)
                        clusters[key] = n
                    } else {
                        val t = it.count + count
                        it.sx = (it.sx * it.count + sx * count) / t; it.sy = (it.sy * it.count + sy * count) / t
                        it.str += st * count; it.org += og * count; it.count = t; it.shown += shown; it.q = Math.min(it.q, q)
                        if (div >= 0) it.add(div) else if (divs != null) it.addAll(divs)
                    }
                } else {
                    val n = item(); n.owner = owner; n.sx = sx; n.sy = sy; n.count = count; n.unit = unit; n.str = st; n.org = og; n.q = q; n.shown = shown
                    if (div >= 0) n.add(div) else if (divs != null) n.addAll(divs)
                }
            }
            if (zoom < INDIVIDUAL_ZOOM) {
                for (i in s.owners.indices) {
                    // slots of one province can be under a map pixel apart: fan the counters out until they do not overlap
                    val need = ch * 1.08f
                    val spread = s.spread[i] * inv
                    val fan = if (s.cnt[i] > 1) ((s.cnt[i] - 1) / 2f - s.idx[i]) * need * (1f - (spread / (need * s.cnt[i])).coerceIn(0f, 1f)) else 0f
                    emit(s.owners[i], s.x[i], s.y[i], 1, s.unit[i], s.str[i], s.org[i], fan, i, null, s.q.getOrElse(i) { 3 })
                }
            } else {
                for (g in s.groups) emit(g.owner, g.x, g.y, g.count, g.unit, g.str, g.org, 0f, -1, g.divs, g.q, g.shown)
                for (i in s.moving) emit(s.owners[i], s.x[i], s.y[i], 1, s.unit[i], s.str[i], s.org[i], 0f, i, null, s.q.getOrElse(i) { 3 })
            }
        }
        if (used == 0) { lastDrawn = 0; lastOrder = emptyList(); drawLabelsPass(batch, cam, zoom, cs, vw, vh, kMin, kMax, fonts); drawBattles(batch, cam, zoom, a, cs, vw, vh, kMin, kMax, fonts); return }
        // far: clusters averaged their bars over the member count; normalise
        if (zoom > STACK_ZOOM) for (i in 0 until used) { val it = pool[i]; it.str /= it.count; it.org /= it.count }

        // lower counters on screen are drawn last so they overlap the ones behind them
        val order = pool.subList(0, used).sortedByDescending { it.sy }
        val sm = selMask
        val wd = world
        for (i in 0 until used) {
            val it = pool[i]
            for (k in 0 until it.memN) if (it.mem[k] < sm.size && sm[it.mem[k]]) { it.sel = true; break }
            // out-of-supply warning, player divisions only
            if (wd != null && it.owner == playerTag) for (k in 0 until it.memN) { val d = wd.divisions.getOrNull(it.mem[k]); if (d != null && d.oosHours > 0.0 && d.supplyLevel < 0.999) { it.oos = true; break } }
        }

        // Resolve every atlas region BEFORE the batch run starts: filling the atlas switches framebuffers, which must not
        // happen while the batch holds unflushed counters.
        val atl = atlas
        val font = fonts?.font("hoi_16mbs") ?: fonts?.font("Main_14")
        val frameR = reg(a, "GFX_onmap_unit_counter", 0)
        val selR = reg(a, "GFX_onmap_unit_counter_selected", 0)
        val overlayR = reg(a, "GFX_onmap_unit_counter_overlay", 0)
        val orgR = reg(a, "GFX_mapicon_unit_bar_org", 0)
        val strR = reg(a, "GFX_mapicon_unit_bar_str", 0)
        val lowR = reg(a, "GFX_mapicon_low_supply", 0)
        val digitsOk = font != null && digitRegs(font, atl)
        checkRuling()
        for (it in order) { ideologyReg(a, it.owner); flagReg(a, it.owner); if (it.count == 1) iconReg(a, it.unit) }

        proj.setToOrtho2D(0f, 0f, vw, vh)
        batch.projectionMatrix = proj
        batch.begin()
        batch.color = Color.WHITE
        // PC offsets the counter upward from the stack position when zoomed in so it does not hide the province
        val lift = if (zoom < INDIVIDUAL_ZOOM) ch * 0.55f else 0f
        for (it in order) { it.sy += lift - ch / 2f; it.sx -= cw / 2f } // now the lower-left corner of the frame
        // All counter parts come from one runtime atlas (RuntimeAtlas, built in GPU memory from the user's own textures), so
        // each counter is drawn completely (frame, flag, bars, symbol, count) in z-order inside ONE texture run: where two
        // counters overlap, the later one hides the earlier one properly and the batch never flushes on a texture switch.
        lastOrder = order; lastCw = cw; lastCh = ch; lastVh = vh
        val at = atl.texture
        if (frameR != null && at != null) {
            for (it in order) {
                fun put(r: RuntimeAtlas.Reg?, x: Float, y: Float, w: Float, h: Float) {
                    if (r == null || w <= 0f) return
                    batch.draw(at, it.sx + x * cs, it.sy + (27f - y - h) * cs, w * cs, h * cs, r.u, r.v, r.u2, r.v2)
                }
                put(frameR, 0f, 0f, 66f, 27f)
                // selection highlight: the game's own selected-frame sprite (68x28) over the counter frame
                if (it.sel) put(selR, -1f, -0.5f, 68f, 28f)
                put(ideologyReg(a, it.owner), 37f, 0f, 28f, 27f)
                put(overlayR, 3f, 3f, 30f, 20f)
                put(flagReg(a, it.owner), 4f, 4f, 28f, 18f)
                // strength and organisation bars across the bottom of the flag slot (the sprites are flat colour strips)
                // an enemy seen only at LOW intel shows no bars, a '?' for the type and an estimate of the stack size
                if (it.q >= 2) {
                    put(orgR, 5f, 15.5f, 26f * it.org.coerceIn(0f, 1f), 2f)
                    put(strR, 5f, 18f, 26f * it.str.coerceIn(0f, 1f), 2f)
                }
                // right box: NATO type symbol for a single division, the division count for a stack
                if (it.count == 1) { if (it.q >= 2) put(iconReg(a, it.unit), 34f, 7f, 24f, 12f) }
                else if (digitsOk && font != null) drawCount(batch, at, it.shown, it.sx + 45.5f * cs, it.sy + (27f - 6.5f) * cs - 0.5f * cs, 15f * cs / font.data.lineHeight)
                if (it.oos && lowR != null) {
                    // the game's low supply icon above the counter's left corner (keeps its own aspect, 14 counter pixels high)
                    val ih = 14f; val iw = ih * lowR.w / lowR.h.coerceAtLeast(1)
                    put(lowR, -3f, -ih + 3f, iw, ih)
                }
            }
        }
        batch.end()
        drawUncertain(batch, order, font, cs)
        lastDrawn = used
        drawLabelsPass(batch, cam, zoom, cs, vw, vh, kMin, kMax, fonts)
        drawBattles(batch, cam, zoom, a, cs, vw, vh, kMin, kMax, fonts)
    }

    private val qGlyphs = com.badlogic.gdx.graphics.g2d.GlyphLayout()

    /** The '?' and '~' marks of stacks the viewer sees at LOW or MEDIUM intel: a '?' in place of the type symbol, '?' / '~' beside an estimated size. */
    private fun drawUncertain(batch: SpriteBatch, order: List<Item>, font: com.badlogic.gdx.graphics.g2d.BitmapFont?, cs: Float) {
        if (font == null || order.none { it.q < 3 }) return
        batch.begin()
        val old = font.data.scaleX
        fun mark(t: String, cx: Float, cy: Float, px: Float, c: Color) {
            font.data.setScale(px / font.data.lineHeight * old)
            font.color = c
            qGlyphs.setText(font, t)
            font.draw(batch, t, cx - qGlyphs.width / 2f, cy + qGlyphs.height / 2f)
        }
        val warm = Color(1f, 0.85f, 0.45f, 1f)
        for (it in order) {
            if (it.q >= 3) continue
            val cx = it.sx + 46f * cs; val cy = it.sy + 13.5f * cs
            if (it.count == 1) { if (it.q <= 1) mark("?", cx, cy, 15f * cs, warm) }
            else if (it.q <= 1) mark("?", it.sx + 58f * cs, it.sy + 20f * cs, 11f * cs, warm)
            else mark("~", it.sx + 34f * cs, it.sy + 20f * cs, 11f * cs, warm)
        }
        font.data.setScale(old); font.color = Color.WHITE
        batch.end()
    }

    /** Battle markers (the game's own land combat map icon) between the attackers and the contested province, with the player's win chance. */
    private fun drawBattles(batch: SpriteBatch, cam: Camera, zoom: Float, a: GfxAssets, cs: Float, vw: Float, vh: Float, kMin: Int, kMax: Int, fonts: io.cwmobile.gfx.FontRegistry?) {
        battleHits.clear()
        val sm = sim ?: return
        val g = graph ?: return
        if (sm.battles.isEmpty()) return
        val bg = reg(a, "GFX_mapicon_land_combat", 0) ?: return
        val frame = reg(a, "GFX_mapicon_land_combat_frame", 1)
        val font = fonts?.font("hoi_16mbs") ?: fonts?.font("Main_14")
        val digitsOk = font != null && digitRegs(font, atlas)
        val at = atlas.texture ?: return
        val inv = 1f / zoom
        proj.setToOrtho2D(0f, 0f, vw, vh)
        batch.projectionMatrix = proj
        batch.begin()
        batch.color = Color.WHITE
        val iw = 35f * cs * 1.15f; val ih = 34f * cs * 1.15f
        for (b in sm.battles.values) {
            val t = g.centre(b.province)
            var ax = t.x; var ay = t.y
            val o = b.attackers.firstOrNull()?.let { b.origin[it.id] ?: it.province }
            if (o != null) { val c = g.centre(o); ax = (t.x + c.x) / 2f; ay = (t.y + c.y) / 2f }
            val mine = b.attackers.any { it.owner == playerTag }
            val chance = if (mine || b.defenders.none { it.owner == playerTag }) b.attackerWinChance else 1.0 - b.attackerWinChance
            for (k in kMin..kMax) {
                val sx = (ax + k * W - cam.position.x) * inv + vw / 2f
                val sy = ((H - ay) - cam.position.y) * inv + vh / 2f + ih * 0.6f
                if (sx < -iw || sx > vw + iw || sy < -ih || sy > vh + ih) continue
                batch.draw(at, sx - iw / 2f, sy - ih / 2f, iw, ih, bg.u, bg.v, bg.u2, bg.v2)
                if (frame != null) batch.draw(at, sx - iw / 2f, sy - ih / 2f, iw, ih, frame.u, frame.v, frame.u2, frame.v2)
                if (digitsOk && font != null) drawCount(batch, at, Math.round(chance * 100).toInt(), sx, sy - ih * 0.28f, 14f * cs / font.data.lineHeight)
                battleHits.add(BattleHit(sx - iw / 2f, sy - ih / 2f, iw, ih, b.province))
            }
        }
        batch.end()
        if (battleHits.isNotEmpty() && System.getProperty("cw.dumpBattles") != null && System.nanoTime() - lastBattleDump > 1_000_000_000L) {
            lastBattleDump = System.nanoTime()
            Gdx.app.log("CwMobile", "battleicons: " + battleHits.joinToString(" ") { "p${it.province}@${(it.x + it.w / 2).toInt()},${(vh - it.y - it.h / 2).toInt()}" })
        }
    }
    private var lastBattleDump = 0L

    /** The battle whose map icon is under the screen point (pixels, y down), or null. */
    fun hitBattle(sx: Float, syDown: Float): io.cwmobile.military.Battle? {
        val sy = lastVh - syDown
        for (h in battleHits) if (sx >= h.x && sx <= h.x + h.w && sy >= h.y && sy <= h.y + h.h) return sim?.battleAt(h.province)
        return null
    }

    // ------------------------------------------------------------------ orders

    /** The snapshot for this frame: rebuilt when orders changed which divisions walk or where they stand; walking positions refreshed. */
    private fun current(): Snapshot? {
        var s = snap ?: return null
        val w = world; val om = orderManager
        if (w != null && om != null) {
            if (selMask.size != w.divisions.size) syncArrays()
            val sm = sim
            val simDirty = sm != null && (sm.version != simVersionSeen || w.version != worldVersionSeen)
            val now = System.nanoTime()
            // fog of war follows the friendly countries (faction changes) and every change of control
            if (now - lastFriendlyNs > 500_000_000L) {
                lastFriendlyNs = now
                val f = friendlyProvider()
                if (f != friendlySet) { friendlySet = f; fogDirty = true }
            }
            val intelNow = navalAir.world?.let { it.intel.version * 31 + it.airWar.version } ?: -1
            val fogStale = fogDirty || model.controlVersion != controlSeen || intelNow != intelSeen
            // a rebuild walks every province and division: at most five a second, whatever changed (the walking divisions move every frame without it)
            if ((om.version != snapVersion || simDirty || fogStale) && now - lastBuildNs > 200_000_000L || s.owners.size != w.divisions.size) {
                s = buildSnapshot(w, om); snap = s; snapVersion = om.version
                lastBuildNs = now; simVersionSeen = sm?.version ?: -1; worldVersionSeen = w.version
                controlSeen = model.controlVersion; intelSeen = intelNow; fogDirty = false
                // divisions destroyed or disbanded while selected leave the selection
                var pruned = false
                for (i in selMask.indices) if (selMask[i] && w.divisions.getOrNull(i)?.removed != false) { selMask[i] = false; pruned = true }
                if (pruned) onSelectionChanged?.invoke()
            }
            for (i in s.moving) {
                val o = om.orders[w.divisions[i].id] ?: continue
                val p = om.position(o)
                s.x[i] = p.x; s.y[i] = H - p.y
            }
        }
        return s
    }

    /** Apply a save (or reset to the start positions) once the world exists. Runs on the GL thread inside draw(). */
    private fun applyPending() {
        if (!pendingApply) return
        val w = world ?: return
        val om = orderManager ?: return
        pendingApply = false
        om.orders.clear()
        // a new game or a load starts from the start state of the territory (owners, controllers) and of the divisions
        model.applyDate(model.appliedDate)
        economy?.reset(w)  // also drops the divisions trained in the previous game, so the arrays below match the start order of battle
        syncArrays()
        sim?.reset()
        for (i in w.divisions.indices) {
            val d = w.divisions[i]
            if (d.province != startProvince[i]) w.move(d, startProvince[i])
        }
        val ms = pendingSave
        if (ms != null) {
            for ((id, prov) in ms.moved) {
                val d = om.division(id) ?: continue
                // sea provinces too: divisions embarked on a transport or landing from the sea stand in one
                if (d.province != prov && (graph?.isLand(prov) == true || graph?.isSea(prov) == true)) w.move(d, prov)
            }
            land?.restoreTemplates(ms.land)  // edited templates first: the trained divisions below look their template up by name
            economy?.restore(ms.economy)  // recreates the trained divisions before the war state is applied on top
            syncArrays()
            sim?.restore(ms.war)
            land?.restoreState(ms.land)  // after the armies exist (commanders lead armies)
            economy?.refreshAgg()  // the war save restores the state owners after the economy was restored: factory counts follow the final owners
            om.restore(ms.orders)
        } else om.restore(emptyList())
        navalAir.requestRestore(ms?.navalAir)
        pendingSave = null
        clearSelection()
    }

    /** Called when a game starts: [save] is the saved military state or null for a fresh game. Applied as soon as the world exists. */
    fun restoreState(save: MilitarySave?) { pendingSave = save; pendingApply = true }

    /** True from [restoreState] until the next draw has applied the save: the war book, the economy and the divisions are those of the replaced game meanwhile. */
    val restoring: Boolean get() = pendingApply

    /** The military state for the save file (null while the world is still being built). */
    fun saveState(): MilitarySave? {
        val w = world ?: return null
        orderManager ?: return null
        if (pendingApply) return pendingSave
        val moved = HashMap<Int, Int>()
        syncArrays()
        for (i in w.divisions.indices) if (!w.divisions[i].created && w.divisions[i].province != startProvince[i] && !w.divisions[i].removed) moved[w.divisions[i].id] = w.divisions[i].province
        fun <T> t(n: String, f: () -> T): T { val t0 = System.nanoTime(); try { return f() } finally { io.cwmobile.Perf.slow(n, t0) } }
        return MilitarySave(moved, t("save.orders") { orderManager!!.toSaved() }, t("save.war") { sim?.toSave() }, t("save.economy") { economy?.toSave() }, t("save.land") { land?.toSave() }, t("save.navalAir") { navalAir.saveText() })
    }

    /** Divisions trained in game are appended to the world: grow the per-division arrays to match. */
    private fun syncArrays() {
        val w = world ?: return
        val n = w.divisions.size
        if (selMask.size == n) return
        selMask = selMask.copyOf(n)
        val old = startProvince
        startProvince = IntArray(n) { if (it < old.size) old[it] else w.divisions[it].province }
    }

    /** One game day passed: run the economy (ignored while the world is loading or a save is being applied). */
    fun economyDay(d: GameDate) {
        if (pendingApply) return
        val e = economy ?: return
        val t0 = System.nanoTime(); e.dailyTick(d); io.cwmobile.Perf.slow("economy.daily", t0)
    }

    private var ecoSliced = false

    /** The economy part of a day in slices: start it... */
    fun economyDayBegin(d: GameDate) {
        ecoSliced = false
        if (pendingApply) return
        val e = economy ?: return
        e.dailyBegin(d); ecoSliced = true
    }

    /** ...and run it for about [budgetNanos]; true while parts are left. */
    fun economyDayStep(budgetNanos: Long): Boolean {
        if (!ecoSliced) return false
        val e = economy ?: return false
        val t0 = System.nanoTime()
        val more = e.dailyStep(budgetNanos)
        io.cwmobile.Perf.slow("economy.step", t0)
        if (!more) ecoSliced = false
        return more
    }

    /**
     * Game days passed (called every frame while the clock runs). Returns the days the world really covered: fewer than [days] when the frame budget ran
     * out, so the clock (and everything that follows it) goes slower instead of the frame rate falling.
     */
    fun advance(days: Double): Double {
        if (pendingApply) return days
        val om = orderManager ?: return days
        val sm = sim
        val h0 = sm?.hoursTotal ?: 0L
        // the war simulation may fall behind the calendar when a frame is over budget; the divisions then walk by the time it really covered
        var covered = sm?.advance(days) ?: days
        if (sm != null && sm.backlogHours >= 1.0) covered = Math.min(days, (sm.hoursTotal - h0) / 24.0)
        if (om.orders.isNotEmpty() && covered > 0.0) {
            val t0 = System.nanoTime(); val arrived = om.advance(covered); io.cwmobile.Perf.slow("orders.advance", t0)
            val mine = arrived.filter { it.owner == playerTag }
            if (mine.isNotEmpty()) onMessage?.invoke(if (mine.size == 1) "${mine[0].name} has arrived" else "${mine.size} divisions have arrived")
        }
        navalAir.advance(covered)
        return covered
    }

    val hasSelection: Boolean get() = selMask.any { it }

    fun selectedDivisions(): List<Division> {
        val w = world ?: return emptyList()
        val out = ArrayList<Division>()
        for (i in selMask.indices) if (selMask[i] && !w.divisions[i].removed) out.add(w.divisions[i])
        return out
    }

    fun select(indices: IntArray) {
        selectedArmyId = -1
        java.util.Arrays.fill(selMask, false)
        for (i in indices) if (i in selMask.indices) selMask[i] = true
        onSelectionChanged?.invoke()
    }

    fun clearSelection() {
        selectedArmyId = -1
        if (!hasSelection) { onSelectionChanged?.invoke(); return }
        java.util.Arrays.fill(selMask, false)
        onSelectionChanged?.invoke()
    }

    /** Select every division of [owner] standing in (or walking away from) [province]. */
    fun selectProvince(province: Int, owner: String) {
        val w = world ?: return
        select(w.divisions.indices.filter { !w.divisions[it].removed && w.divisions[it].province == province && w.divisions[it].owner == owner }.toIntArray())
    }

    /** Long-press on a counter: select every division of its owner in the province of its first division. */
    fun selectStackOf(members: IntArray) {
        val w = world ?: return
        val first = members.firstOrNull()?.let { w.divisions.getOrNull(it) } ?: return
        selectProvince(first.province, first.owner)
    }

    /** Select all divisions of the first selected division's province (the "select stack" button). */
    fun selectWholeStack() {
        val first = selectedDivisions().firstOrNull() ?: return
        selectProvince(first.province, first.owner)
    }

    /**
     * Divisions of the counter under the screen point (pixels, y down), or null. With [precise] (a plain tap) a point inside
     * several overlapping counters selects one only when it lands in the middle of the topmost; otherwise null, so the tap falls
     * through to the province under the finger. Engine choice, not a PC rule.
     */
    fun hit(sx: Float, syDown: Float, precise: Boolean = false): IntArray? {
        val sy = lastVh - syDown
        val xs = FloatArray(lastOrder.size) { lastOrder[it].sx }
        val ys = FloatArray(lastOrder.size) { lastOrder[it].sy }
        val k = CounterPick.choose(sx, sy, xs, ys, lastCw, lastCh, precise)
        if (k < 0) return null
        val it = lastOrder[k]
        return if (it.memN > 0) it.mem.copyOf(it.memN) else null
    }

    /** True when the screen point is on a counter that contains a selected division. */
    fun hitSelected(sx: Float, syDown: Float): Boolean = hit(sx, syDown)?.any { it in selMask.indices && selMask[it] } == true

    /** A tap on a counter standing for [members]: select it, or deselect when it is exactly the selection. */
    fun tapCounter(members: IntArray) {
        // own divisions selected and the tapped counter belongs to a country at war with us: that is an attack order
        val w = world; val sm = sim
        val first = members.firstOrNull()?.let { w?.divisions?.getOrNull(it) }
        if (w != null && sm != null && first != null && hasSelection && selectedDivisions().all { it.owner == playerTag } &&
            sm.wars.atWar(playerTag, first.owner) && !first.removed) {
            issueMove(first.province); return
        }
        val all = members.all { it in selMask.indices && selMask[it] }
        val count = selMask.count { it }
        if (all && count == members.size) clearSelection() else select(members)
    }

    /** A tap on the map (province [provinceId], 0 = nothing) while units are selected. */
    fun tapMap(provinceId: Int) {
        val g = graph ?: return
        val sel = selectedDivisions()
        if (provinceId == 0 || !g.isLand(provinceId)) { clearSelection(); return }
        val om = orderManager
        if (sel.all { it.province == provinceId && om?.isMoving(it.id) != true }) { clearSelection(); return }
        issueMove(provinceId)
    }

    /** Order the selection to [target]. Gives feedback through [onMessage]. */
    fun issueMove(target: Int) {
        val g = graph ?: return
        val om = orderManager ?: return
        val sel = selectedDivisions()
        if (sel.isEmpty()) return
        if (sel.any { it.owner != playerTag }) { onMessage?.invoke("You can only give orders to your own divisions"); return }
        if (selectedArmyId >= 0) { armyTap(target); return }
        // a manual order takes a division out of its army (the army would pull it back to its post)
        sim?.armies?.book?.let { b ->
            val inArmy = sel.filter { b.armyOf(it.id) != null }
            if (inArmy.isNotEmpty()) { inArmy.forEach { b.detach(it.id) }; onMessage?.invoke("${inArmy.size} division(s) left their army") }
        }
        if (!g.isLand(target)) { onMessage?.invoke("Divisions cannot move there"); return }
        val sm = sim
        val canEnter: (Int) -> Boolean = { p -> sm?.canEnter(playerTag, p) ?: (model.ownerOfProvince(p) == playerTag) }
        if (!canEnter(target)) { onMessage?.invoke("Cannot enter ${provinceName(target)}: it is not yours and you are not at war with its controller"); return }
        val failed = ArrayList<Division>()
        val n = om.issue(sel, target, canEnter, failed)
        val where = provinceName(target)
        when {
            n > 0 -> {
                val eta = sel.mapNotNull { om.orders[it.id] }.maxOfOrNull { om.etaDays(it) } ?: 0.0
                onMessage?.invoke("Moving ${if (n == 1) sel[0].name else "$n divisions"} to $where, about ${Math.ceil(eta).toInt()} days" + if (failed.isNotEmpty()) " (${failed.size} without a route)" else "")
            }
            failed.isNotEmpty() -> onMessage?.invoke("No land route (your territory and enemy territory only)")
        }
    }

    /** Name of a province for messages: its victory point city when it has one, else its state name and the province id. */
    fun provinceName(province: Int): String {
        val loc = model.data.localisation
        val city = loc.display("VICTORY_POINTS_$province", "")
        if (city.isNotEmpty()) return city
        val st = model.provinceState.getOrElse(province) { 0 }
        return if (st != 0) loc.display("STATE_$st") + " (" + province + ")" else "province $province"
    }

    /** Debug: order the [count] player divisions nearest to [target] to move there (desktop/adb tests). */
    fun debugOrder(target: Int, count: Int) {
        val w = world ?: return
        val g = graph ?: return
        val c = g.centre(target)
        val mine = w.divisionsOf(playerTag).filter { !orderManager!!.isMoving(it.id) }
            .sortedBy { val p = g.centre(it.province); Math.hypot((p.x - c.x).toDouble(), (p.y - c.y).toDouble()) }.take(count)
        select(mine.map { it.id - 1 }.filter { it in w.divisions.indices && w.divisions[it].id == it + 1 }.toIntArray())
        issueMove(target)
    }

    /** Cancel the orders of the selected divisions. Returns true when any order was cancelled. */
    fun cancelOrders(): Boolean {
        val om = orderManager ?: return false
        var any = false
        for (d in selectedDivisions()) if (om.cancel(d.id)) any = true
        if (any) onMessage?.invoke("Orders cancelled")
        return any
    }

    /** True when any selected division has an order. */
    fun selectionHasOrders(): Boolean = orderManager?.let { om -> selectedDivisions().any { om.isMoving(it.id) } } == true

    // ---- armies, fronts, supply ----

    /** Id of the army the player selected (its divisions are selected too), or -1. */
    @Volatile var selectedArmyId = -1
        private set

    fun supplyGraceHours(): Double = sim?.supply?.defs?.graceHours ?: io.cwmobile.military.SupplyDefines.DEFAULT_GRACE
    fun playerArmies(): List<io.cwmobile.military.Army> = sim?.armies?.book?.of(playerTag) ?: emptyList()
    fun selectedArmy(): io.cwmobile.military.Army? = if (selectedArmyId < 0) null else sim?.armies?.book?.armies?.get(selectedArmyId)

    /** Make an army of the selected divisions (all must be the player's). */
    fun createArmy(): io.cwmobile.military.Army? {
        val sm = sim ?: return null
        val sel = selectedDivisions()
        if (sel.isEmpty() || sel.any { it.owner != playerTag }) { onMessage?.invoke("Select your own divisions first"); return null }
        val a = sm.armies.book.create(playerTag, sel.map { it.id }) ?: return null
        onMessage?.invoke("${a.name} created with ${a.divisions.size} divisions")
        selectArmy(a.id)
        return a
    }

    /** Select an army: its divisions become the selection. */
    fun selectArmy(id: Int) {
        val w = world ?: return
        val a = sim?.armies?.book?.armies?.get(id) ?: return
        syncArrays()
        val idx = a.divisions.mapNotNull { did -> w.divisions.indexOfFirst { it.id == did }.takeIf { it >= 0 } }.toIntArray()
        select(idx)
        selectedArmyId = id
        onSelectionChanged?.invoke()
    }

    /** Set the plan of the selected army. */
    fun armyPlan(mode: io.cwmobile.military.ArmyMode, objective: Int = -1) {
        val a = selectedArmy() ?: return
        val sm = sim ?: return
        if (mode != io.cwmobile.military.ArmyMode.IDLE && sm.armies.enemiesOf(a).isEmpty()) {
            onMessage?.invoke(if (sm.wars.enemiesOf(a.owner).isEmpty()) "You are not at war: declare war first (diplomacy panel)" else "No enemy of that kind: choose another")
            return
        }
        if (mode == io.cwmobile.military.ArmyMode.IDLE) { val om = orderManager; if (om != null) for (id in a.divisions) om.cancel(id) }
        sm.armies.setMode(a, mode, objective)
        onMessage?.invoke(when (mode) {
            io.cwmobile.military.ArmyMode.IDLE -> "${a.name}: stopped"
            io.cwmobile.military.ArmyMode.DEFEND -> "${a.name}: holding the front" + (a.enemy?.let { " against ${model.data.countryName(it)}" } ?: "")
            io.cwmobile.military.ArmyMode.ATTACK -> "${a.name}: offensive" + (if (objective > 0) " towards ${provinceName(objective)}" else " along the whole front")
        })
        frontStamp++
    }

    /** Cycle the enemy of the selected army: every enemy, then each country at war with the player. */
    fun armyCycleEnemy() {
        val a = selectedArmy() ?: return
        val sm = sim ?: return
        val enemies = sm.wars.enemiesOf(a.owner).sorted()
        val order = listOf<String?>(null) + enemies
        val next = order[(order.indexOf(a.enemy).coerceAtLeast(0) + 1) % order.size]
        a.enemy = next
        a.settled = false; a.lastStamp = -1
        sm.armies.book.bump()
        if (a.mode != io.cwmobile.military.ArmyMode.IDLE) sm.armies.replan(a)
        onMessage?.invoke("${a.name}: front against " + (next?.let { model.data.countryName(it) } ?: "all enemies"))
    }

    fun playerGroups(): List<io.cwmobile.military.ArmyGroup> = sim?.armies?.book?.groupsOf(playerTag) ?: emptyList()

    /**
     * Put the selected army in an army group: the first group of the player with room (fewer armies than its marshal commands, or the game's
     * `FIELD_MARSHAL_ARMIES_CAP` without a marshal), else a new group. Selecting it again leaves the group.
     */
    fun armyGroupToggle() {
        val a = selectedArmy() ?: return
        val book = sim?.armies?.book ?: return
        val cur = book.groupOf(a.id)
        if (cur != null) { book.removeFromGroup(a.id); onMessage?.invoke("${a.name} left ${cur.name}"); return }
        val l = land
        val target = book.groupsOf(playerTag).firstOrNull { g -> g.armies.size < (g.leader?.let { id -> l?.country(playerTag)?.commanders?.get(id)?.let { c -> l.groupCap(c) } } ?: (l?.ld?.fieldMarshalArmiesCap ?: 5)) }
        if (target != null) { book.addToGroup(target, a.id); onMessage?.invoke("${a.name} joined ${target.name}") }
        else book.createGroup(playerTag, listOf(a.id))?.let { onMessage?.invoke("${a.name} formed ${it.name}: put a field marshal in charge (Commander window)") }
    }

    fun disbandArmy() {
        val a = selectedArmy() ?: return
        sim?.armies?.book?.disband(a.id)
        onMessage?.invoke("${a.name} disbanded")
        clearSelection()
    }

    /** A tap on [target] with an army selected: an enemy province becomes the objective of an offensive. */
    private fun armyTap(target: Int) {
        val sm = sim ?: return
        val c = model.controller(target)
        if (c != null && sm.wars.atWar(playerTag, c)) armyPlan(io.cwmobile.military.ArmyMode.ATTACK, target)
        else onMessage?.invoke("Army selected: tap or drag onto enemy land to start an offensive, or use the front buttons")
    }

    /** Version that changes when the fronts may look different (cheap check for the chain cache). */
    private var frontStamp = 0
    private class Chain(val pts: FloatArray, val face: FloatArray)
    private class ChainSet(val sector: IntArray, val facing: Map<Int, IntArray>, val chains: List<Chain>)
    private val chainCache = HashMap<Int, ChainSet>()

    /** Chains of front provinces of [a], drawn as lines along the border: provinces are linked when they touch or face the same enemy province. */
    private fun chainsOf(a: io.cwmobile.military.Army): List<Chain> {
        chainCache[a.id]?.let { if (it.sector === a.sector && it.facing === a.facing) return it.chains }
        val g = graph ?: return emptyList()
        val provs = a.sector.toList()
        val facing = a.facing
        fun linked(p: Int, q: Int): Boolean {
            if (q in g.landNeighbours(p)) return true
            val fp = facing[p] ?: return false; val fq = facing[q] ?: return false
            return fp.any { it in fq }
        }
        fun dist(p: Int, q: Int): Double { val a1 = g.centre(p); val b1 = g.centre(q); return Math.hypot((a1.x - b1.x).toDouble(), (a1.y - b1.y).toDouble()) }
        val visited = HashSet<Int>()
        val chains = ArrayList<Chain>()
        for (s in provs) {
            if (!visited.add(s)) continue
            val seq = ArrayDeque<Int>(); seq.addLast(s)
            for (dir in 0..1) {
                var cur = s
                while (true) {
                    val nx = provs.filter { it !in visited && linked(cur, it) }.minByOrNull { dist(cur, it) } ?: break
                    visited.add(nx)
                    if (dir == 0) seq.addLast(nx) else seq.addFirst(nx)
                    cur = nx
                }
            }
            val pts = FloatArray(seq.size * 2); val face = FloatArray(seq.size * 2)
            seq.forEachIndexed { i, p ->
                val c = g.centre(p)
                val ts = facing[p] ?: IntArray(0)
                var fx = 0f; var fy = 0f
                for (t in ts) { val tc = g.centre(t); fx += tc.x - c.x; fy += tc.y - c.y }
                if (ts.isNotEmpty()) { fx /= ts.size; fy /= ts.size }
                pts[i * 2] = c.x + fx * 0.45f; pts[i * 2 + 1] = c.y + fy * 0.45f
                val l = Math.hypot(fx.toDouble(), fy.toDouble()).toFloat().coerceAtLeast(1e-3f)
                face[i * 2] = fx / l; face[i * 2 + 1] = fy / l
            }
            chains.add(Chain(pts, face))
        }
        chainCache[a.id] = ChainSet(a.sector, a.facing, chains)
        if (chainCache.size > 64) chainCache.keys.retainAll(sim?.armies?.book?.armies?.keys ?: emptySet())
        return chains
    }

    private val tileVerts = FloatArray(20)

    /**
     * The player's front lines: the game's own gfx/maparrows/defensive_line.dds (hold) and offensive_line.dds (attack) tiled along the border between
     * the front provinces and the enemy provinces they face, with the top of the tile towards the enemy, plus a move arrow to the objective of an offensive.
     */
    private fun drawFronts(batch: SpriteBatch, cam: Camera, zoom: Float, a: GfxAssets, cs: Float, vw: Float, vh: Float, kMin: Int, kMax: Int, fonts: io.cwmobile.gfx.FontRegistry?) {
        val sm = sim ?: return
        val armies = sm.armies.book.of(playerTag).filter { it.mode != io.cwmobile.military.ArmyMode.IDLE && it.sector.isNotEmpty() }
        if (armies.isEmpty()) return
        val defTex = a.textures.texOrNull("gfx/maparrows/defensive_line.dds")
        val offTex = a.textures.texOrNull("gfx/maparrows/offensive_line.dds")
        val arrowTex = a.textures.texOrNull("gfx/maparrows/default_pattern.dds")
        val g = graph ?: return
        val inv = 1f / zoom
        proj.setToOrtho2D(0f, 0f, vw, vh)
        batch.projectionMatrix = proj
        batch.begin()
        batch.color = Color.WHITE
        val v = tileVerts
        for (army in armies) {
            val attack = army.mode == io.cwmobile.military.ArmyMode.ATTACK
            val tex = (if (attack) offTex else defTex) ?: continue
            val sel = army.id == selectedArmyId
            val col = if (attack) Color.toFloatBits(1f, 0.42f, 0.32f, if (sel) 1f else 0.85f) else Color.toFloatBits(0.45f, 0.78f, 1f, if (sel) 1f else 0.85f)
            val hs = (if (sel) 16f else 13f) * cs            // strip height in screen pixels
            val tileLen = hs * tex.width / tex.height.toFloat()
            for (ch in chainsOf(army)) {
                val n = ch.pts.size / 2
                for (k in kMin..kMax) {
                    fun sx(i: Int) = (ch.pts[i * 2] + k * W - cam.position.x) * inv + vw / 2f
                    fun sy(i: Int) = ((H - ch.pts[i * 2 + 1]) - cam.position.y) * inv + vh / 2f
                    // which side of the chain the enemy is on: the tile top goes there
                    var side = 0f
                    for (i in 0 until n) {
                        val j = if (i + 1 < n) i + 1 else i - 1
                        if (j < 0) continue
                        val dx = sx(j) - sx(i); val dy = sy(j) - sy(i)
                        val sgn = if (j > i) 1f else -1f
                        val nxx = -dy * sgn; val nyy = dx * sgn
                        side += nxx * ch.face[i * 2] + nyy * (-ch.face[i * 2 + 1])
                    }
                    val sgn = if (side >= 0f) 1f else -1f
                    if (n == 1) {
                        // a single province: a short piece across the facing direction
                        val fx = ch.face[0]; val fy = -ch.face[1]
                        val px = -fy; val py = fx
                        val cx = sx(0); val cy = sy(0)
                        if (cx < -tileLen * 2 || cx > vw + tileLen * 2 || cy < -tileLen * 2 || cy > vh + tileLen * 2) continue
                        tile(batch, tex, v, cx - px * tileLen * 0.6f, cy - py * tileLen * 0.6f, cx + px * tileLen * 0.6f, cy + py * tileLen * 0.6f, px, py, hs / 2f, sgn, col, 1.2f)
                        continue
                    }
                    for (i in 0 until n - 1) {
                        val x0 = sx(i); val y0 = sy(i); val x1 = sx(i + 1); val y1 = sy(i + 1)
                        if (Math.max(x0, x1) < -tileLen * 2 || Math.min(x0, x1) > vw + tileLen * 2 || Math.max(y0, y1) < -tileLen * 2 || Math.min(y0, y1) > vh + tileLen * 2) continue
                        val len = Math.hypot((x1 - x0).toDouble(), (y1 - y0).toDouble()).toFloat()
                        if (len < 1f || len > vw * 4f) continue
                        val dx = (x1 - x0) / len; val dy = (y1 - y0) / len
                        val tiles = Math.max(1, Math.round(len / tileLen))
                        val tl = len / tiles
                        for (t in 0 until tiles) tile(batch, tex, v, x0 + dx * tl * t, y0 + dy * tl * t, x0 + dx * tl * (t + 1), y0 + dy * tl * (t + 1), dx, dy, hs / 2f, sgn, col, 1f)
                    }
                }
            }
            if (attack && army.objective > 0 && arrowTex != null) {
                // arrow from the middle of the front to the objective
                var mx = 0f; var my = 0f
                for (p in army.sector) { val c = g.centre(p); mx += c.x; my += c.y }
                mx /= army.sector.size; my /= army.sector.size
                val oc = g.centre(army.objective)
                for (k in kMin..kMax) {
                    arrowPts[0] = (mx + k * W - cam.position.x) * inv + vw / 2f; arrowPts[1] = ((H - my) - cam.position.y) * inv + vh / 2f
                    arrowPts[2] = (oc.x + k * W - cam.position.x) * inv + vw / 2f; arrowPts[3] = ((H - oc.y) - cam.position.y) * inv + vh / 2f
                    arrow(batch, arrowTex, arrowPts, 2, 11f * cs, Color.toFloatBits(1f, 0.35f, 0.25f, 0.85f))
                }
            }
        }
        batch.end()
    }

    private fun drawLabelsPass(batch: SpriteBatch, cam: Camera, zoom: Float, cs: Float, vw: Float, vh: Float, kMin: Int, kMax: Int, fonts: io.cwmobile.gfx.FontRegistry?) {
        val sm = sim ?: return
        val armies = sm.armies.book.of(playerTag).filter { it.mode != io.cwmobile.military.ArmyMode.IDLE && it.sector.isNotEmpty() }
        if (armies.isNotEmpty()) drawArmyLabels(batch, armies, cam, zoom, cs, vw, vh, kMin, kMax, fonts)
    }
    private val labelLayout = GlyphLayout()
    private val shadowLayout = GlyphLayout()
    private val labelYellow = Color(1f, 0.95f, 0.5f, 1f)
    /** Army names at the middle of the longest chain of each player front (game font, one text batch, only armies on screen). */
    private fun drawArmyLabels(batch: SpriteBatch, armies: List<io.cwmobile.military.Army>, cam: Camera, zoom: Float, cs: Float, vw: Float, vh: Float, kMin: Int, kMax: Int, fonts: io.cwmobile.gfx.FontRegistry?) {
        val font = fonts?.font("hoi_16mbs") ?: fonts?.font("Main_14") ?: return
        val inv = 1f / zoom
        val old = font.data.scaleX
        font.data.setScale(cs * 0.95f * 16f / (font.data.lineHeight / old).coerceAtLeast(1f))
        batch.begin()
        batch.color = Color.WHITE
        for (army in armies) {
            val ch = chainsOf(army).maxByOrNull { it.pts.size } ?: continue
            val n = ch.pts.size / 2
            if (n == 0) continue
            val m = n / 2
            labelLayout.setText(font, army.name, if (army.id == selectedArmyId) labelYellow else Color.WHITE, 0f, com.badlogic.gdx.utils.Align.left, false)
            shadowLayout.setText(font, army.name, Color.BLACK, 0f, com.badlogic.gdx.utils.Align.left, false)
            for (k in kMin..kMax) {
                val x = (ch.pts[m * 2] + k * W - cam.position.x) * inv + vw / 2f
                val y = ((H - ch.pts[m * 2 + 1]) - cam.position.y) * inv + vh / 2f
                if (x < -200f || x > vw + 200f || y < -50f || y > vh + 50f) continue
                val tx = x - labelLayout.width / 2f; val ty = y + labelLayout.height / 2f
                font.draw(batch, shadowLayout, tx + 1.5f, ty - 1.5f)
                font.draw(batch, labelLayout, tx, ty)
            }
        }
        batch.end()
        font.data.setScale(old)
    }

    /** One tile of a front line strip from (x0,y0) to (x1,y1) (screen, y up) with direction (dx,dy); the top of the texture is on side [sgn]. */
    private fun tile(batch: SpriteBatch, tex: com.badlogic.gdx.graphics.Texture, v: FloatArray, x0: Float, y0: Float, x1: Float, y1: Float, dx: Float, dy: Float, hw: Float, sgn: Float, color: Float, uMax: Float) {
        val nx = -dy * hw * sgn; val ny = dx * hw * sgn
        put(v, 0, x0 + nx, y0 + ny, 0f, 0f, color)
        put(v, 5, x1 + nx, y1 + ny, 1f, 0f, color)
        put(v, 10, x1 - nx, y1 - ny, 1f, 1f, color)
        put(v, 15, x0 - nx, y0 - ny, 0f, 1f, color)
        batch.draw(tex, v, 0, 20)
    }

    /** Supply map mode colour of [province] (RGBA8888), or 0 to use the political colour dimmed. Own-controlled land shows its supply level. */
    fun supplyShade(province: Int): Int {
        val sm = sim ?: return 0
        val sup = sm.supply ?: return 0
        if (model.controller(province) != playerTag) return 0
        val f = sup.flowOf(playerTag).getOrElse(province) { 0f }
        val l = f.coerceIn(0f, 1f)
        // red (cut off) through yellow to green (full supply)
        val r = if (l < 0.5f) 215 else (215 - (l - 0.5f) * 2f * 150f).toInt()
        val gr = if (l < 0.5f) (40 + l * 2f * 170f).toInt() else 200
        val b = 45
        return (r.coerceIn(0, 255) shl 24) or (gr.coerceIn(0, 255) shl 16) or (b shl 8) or 0xFF
    }

    // ---- arrows (gfx/maparrows/default_pattern.dds, the game's own move arrow art) ----

    private fun polyAdd(n: Int, x: Float, y: Float): Int {
        if ((n + 1) * 2 > poly.size) poly = poly.copyOf(poly.size * 2)
        poly[n * 2] = x; poly[n * 2 + 1] = y
        return n + 1
    }

    private fun cr(a: Float, b: Float, c: Float, d: Float, t: Float): Float {
        val t2 = t * t; val t3 = t2 * t
        return 0.5f * ((2f * b) + (-a + c) * t + (2f * a - 5f * b + 4f * c - d) * t2 + (-a + 3f * b - 3f * c + d) * t3)
    }

    /** Catmull-Rom through the control points in [pts] (x,y pairs); the smooth polyline lands in [poly], returns the point count. */
    private fun smoothPath(pts: FloatArray, count: Int, steps: Int): Int {
        var n = 0
        for (i in 0 until count - 1) {
            val p0 = maxOf(i - 1, 0); val p1 = i; val p2 = i + 1; val p3 = minOf(i + 2, count - 1)
            val upTo = if (i == count - 2) steps else steps - 1
            for (k in 0..upTo) {
                val t = k.toFloat() / steps
                n = polyAdd(n, cr(pts[p0 * 2], pts[p1 * 2], pts[p2 * 2], pts[p3 * 2], t), cr(pts[p0 * 2 + 1], pts[p1 * 2 + 1], pts[p2 * 2 + 1], pts[p3 * 2 + 1], t))
            }
        }
        return n
    }

    /** One arrow along [pts] (screen pixels, y up): body strips from the pattern texture and a head quad at the end. */
    private fun arrow(batch: SpriteBatch, tex: com.badlogic.gdx.graphics.Texture, pts: FloatArray, count: Int, bodyW: Float, color: Float) {
        if (count < 2) return
        val n = smoothPath(pts, count, 6)
        if (n < 2) return
        val s = bodyW / 36f // texture pixels to screen pixels
        val headLen = 89f * s
        var total = 0f
        for (i in 0 until n - 1) total += Math.hypot((poly[i * 2 + 2] - poly[i * 2]).toDouble(), (poly[i * 2 + 3] - poly[i * 2 + 1]).toDouble()).toFloat()
        var remaining = (total - headLen * 0.9f).coerceAtLeast(0f)
        val hw = bodyW / 2f
        val v = arrowVerts
        var hx = poly[0]; var hy = poly[1]; var hdx = 1f; var hdy = 0f
        for (i in 0 until n - 1) {
            val x0 = poly[i * 2]; val y0 = poly[i * 2 + 1]
            val len = Math.hypot((poly[i * 2 + 2] - x0).toDouble(), (poly[i * 2 + 3] - y0).toDouble()).toFloat()
            if (len < 0.001f) continue
            val dx = (poly[i * 2 + 2] - x0) / len; val dy = (poly[i * 2 + 3] - y0) / len
            val use = minOf(len, remaining)
            hdx = dx; hdy = dy
            if (use > 0f) quad(batch, tex, v, x0 - dx, y0 - dy, x0 + dx * use + dx, y0 + dy * use + dy, dx, dy, hw, color)
            remaining -= use
            hx = x0 + dx * use; hy = y0 + dy * use
            if (remaining <= 0.001f) break
        }
        // head: texture region u 158..247 of 256, v 21..107 of 128, tip along the direction of the path where the head starts
        val hwHead = 86f * s / 2f
        val nx = -hdy * hwHead; val ny = hdx * hwHead
        val tx = hx + hdx * headLen; val ty = hy + hdy * headLen
        val u0 = 158f / 256f; val u1 = 247f / 256f; val v0 = 21f / 128f; val v1 = 107f / 128f
        put(v, 0, hx + nx, hy + ny, u0, v0, color)
        put(v, 5, tx + nx, ty + ny, u1, v0, color)
        put(v, 10, tx - nx, ty - ny, u1, v1, color)
        put(v, 15, hx - nx, hy - ny, u0, v1, color)
        batch.draw(tex, v, 0, 20)
    }

    private fun put(v: FloatArray, i: Int, x: Float, y: Float, u: Float, vv: Float, color: Float) {
        v[i] = x; v[i + 1] = y; v[i + 2] = color; v[i + 3] = u; v[i + 4] = vv
    }

    private fun quad(batch: SpriteBatch, tex: com.badlogic.gdx.graphics.Texture, v: FloatArray, x0: Float, y0: Float, x1: Float, y1: Float, dx: Float, dy: Float, hw: Float, color: Float) {
        val nx = -dy * hw; val ny = dx * hw
        // body band of the pattern: rows 46..81 of 128, any column left of x=156 (uniform along the arrow)
        val u0 = 20f / 256f; val u1 = 140f / 256f; val v0 = 46f / 128f; val v1 = 82f / 128f
        put(v, 0, x0 + nx, y0 + ny, u0, v0, color)
        put(v, 5, x1 + nx, y1 + ny, u1, v0, color)
        put(v, 10, x1 - nx, y1 - ny, u1, v1, color)
        put(v, 15, x0 - nx, y0 - ny, u0, v1, color)
        batch.draw(tex, v, 0, 20)
    }

    private val arrowPts = FloatArray(512)

    /** Move arrows of the player's walking divisions (one per group moving together) and the drag preview. */
    private fun drawArrows(batch: SpriteBatch, cam: Camera, zoom: Float, a: GfxAssets, cs: Float, vw: Float, vh: Float, kMin: Int, kMax: Int) {
        val om = orderManager
        val drag = dragLine
        if ((om == null || om.orders.isEmpty()) && drag == null) return
        val tex = a.textures.texOrNull("gfx/maparrows/default_pattern.dds") ?: return
        val g = graph ?: return
        val w = world ?: return
        val inv = 1f / zoom
        val bodyW = 9f * cs
        proj.setToOrtho2D(0f, 0f, vw, vh)
        batch.projectionMatrix = proj
        batch.begin()
        batch.color = Color.WHITE
        if (om != null) {
            val seen = HashSet<Long>()
            for (o in om.orders.values) {
                val d = om.division(o.divisionId) ?: continue
                if (d.owner != playerTag) continue
                val di = d.id - 1
                val sel = di in selMask.indices && w.divisions[di].id == d.id && selMask[di]
                val p = om.position(o)
                val key = (o.destination.toLong() shl 40) xor (o.leg.toLong() shl 32) xor (Math.round(p.x).toLong() shl 16) xor Math.round(p.y).toLong()
                if (!seen.add(key) && !sel) continue
                for (k in kMin..kMax) {
                    var n = 0
                    fun add(wx: Float, wyTop: Float) {
                        arrowPts[n * 2] = (wx + k * W - cam.position.x) * inv + vw / 2f
                        arrowPts[n * 2 + 1] = ((H - wyTop) - cam.position.y) * inv + vh / 2f
                        n++
                    }
                    add(p.x, p.y)
                    for (i in o.leg + 1 until o.path.size) { if (n >= 250) break; val c = g.centre(o.path[i]); add(c.x, c.y) }
                    val col = if (sel) Color.toFloatBits(0.55f, 1f, 0.55f, 0.95f) else Color.toFloatBits(0.6f, 0.8f, 0.6f, 0.8f)
                    arrow(batch, tex, arrowPts, n, bodyW, col)
                }
            }
        }
        if (drag != null) {
            arrowPts[0] = drag[0]; arrowPts[1] = vh - drag[1]; arrowPts[2] = drag[2]; arrowPts[3] = vh - drag[3]
            arrow(batch, tex, arrowPts, 2, bodyW, Color.toFloatBits(1f, 0.95f, 0.5f, 0.9f))
        }
        batch.end()
    }

    companion object {
        /** Below this camera zoom every division gets its own counter (zoom 0.035 = 28 screen px per map pixel). */
        const val INDIVIDUAL_ZOOM = 0.10f
        /** Below this zoom counters are per province stack; above it they are merged per owner in screen cells. */
        const val STACK_ZOOM = 0.15f
        /** Above this zoom no counters are drawn or hit-tested (engine choice; the PC hides them at its strategic zoom). */
        const val HIDE_ZOOM = 0.65f
        const val CLOSE_SCALE = 1.9f
    }
}

/** Picking among drawn counters (rectangles lower-left x/y, size w/h, drawn back to front so the last one is on top). */
object CounterPick {
    /** Index of the picked counter or -1. [precise]: ambiguous points (inside 2+ counters) need the centre of the topmost one. */
    fun choose(px: Float, py: Float, xs: FloatArray, ys: FloatArray, w: Float, h: Float, precise: Boolean): Int {
        val pad = h * 0.25f
        var top = -1
        var inside = 0
        for (k in xs.indices.reversed()) {
            if (px >= xs[k] && px <= xs[k] + w && py >= ys[k] && py <= ys[k] + h) { inside++; if (top < 0) top = k }
        }
        if (precise && inside > 1) {
            val cx = xs[top] + w / 2f; val cy = ys[top] + h / 2f
            return if (Math.abs(px - cx) <= w * 0.25f && Math.abs(py - cy) <= h * 0.25f) top else -1
        }
        if (top >= 0) return top
        for (k in xs.indices.reversed()) if (px >= xs[k] - pad && px <= xs[k] + w + pad && py >= ys[k] - pad && py <= ys[k] + h + pad) return k
        return -1
    }
}
