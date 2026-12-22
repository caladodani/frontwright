package io.cwmobile.map

import com.badlogic.gdx.graphics.Camera
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.math.Matrix4
import io.cwmobile.gfx.FlagSize
import io.cwmobile.gfx.GfxAssets
import io.cwmobile.navalair.AirMission
import io.cwmobile.navalair.AirWing
import io.cwmobile.navalair.Invasion
import io.cwmobile.navalair.NavalAirWorld
import io.cwmobile.navalair.NavalMission
import io.cwmobile.navalair.TaskForce
import kotlin.math.floor

/**
 * Fleets, transports, air bases and the air/sea region view, drawn over the map from the game's own art (loaded at runtime):
 * the naval counter `GFX_onmap_naval_unit_counter` with the navy overlay, ideology corner, ship type icon (`GFX_unit_<ship>_icon_medium_white`),
 * the mission icons of `GFX_onmap_mission_unit_counter_types`, the strength and organisation bars, the country flag, the air base map icon and the
 * naval combat map icon. Layout follows the `unit_counter_navy` window of interface/mapicons.gui loosely (66x33 frame); it is re-laid out, not copied.
 *
 * Input: [onTap] is called by the map view before anything else. A tap on a counter selects the task force, a tap with a pending [Cmd] gives the
 * order to the tapped province. The panels (ui/NavalAirUi) set [cmd] and read [version] to rebuild.
 */
class NavalAirLayer(private val model: MapModel, private val assets: () -> GfxAssets?) {

    enum class Cmd { NONE, MOVE, PATROL, STRIKE, RAID, AIR_SUPERIORITY, CAS, REBASE, INVADE, NAVAL_STRIKE, ESCORT, INTERCEPT, STRATEGIC_BOMB, PORT_STRIKE, RECON, PARADROP }

    /** What the Air/Sea map mode shows: who rules the air, what the viewer knows of the land, or the weather of the day. */
    enum class AirView(val label: String) { SUPERIORITY("Air superiority"), INTEL("Intel"), WEATHER("Weather") }
    var airView = AirView.SUPERIORITY
        set(v) { field = v; touch(); onShadeChanged?.invoke() }
    /** Called when the map colours must be rebuilt (the view changed). */
    var onShadeChanged: (() -> Unit)? = null
    /** Paradrop target chosen on the map for the planner in the Air panel (0 = none). */
    var paradropTarget = 0

    @Volatile var world: NavalAirWorld? = null
    var playerTag: String = ""
    /** Hooks supplied by the unit layer: the land fog of war, the player's side (faction, subjects) and the hour of the game clock. */
    var landSeen: (Int) -> Boolean = { false }
    var friendlyTags: () -> Set<String> = { setOf(playerTag) }
    var hourOfDay: () -> Int = { 0 }
    var selectedTf: Int = -1
    var selectedWing: Int = -1
    /** State id of the selected air base (air view). */
    var selectedBase: Int = -1
    var cmd: Cmd = Cmd.NONE
    var invadeDivisions: List<Int> = emptyList()
    var invadePort: Int = 0
    /** Target coast province chosen for the invasion being planned in the Navy panel (0 = none). */
    var invadeTarget: Int = 0
    /** Counters of fleets on the map (Navy button). */
    var showFleets = true
    /** Air bases and the per-region superiority badges (Air button / the Air-Sea map mode). */
    var showAir = false
    /** True while the map is in the Air/Sea mode (set by the game screen): the air badges show then too. */
    var airSeaMode = false
    var onMessage: ((String) -> Unit)? = null
    /** Bumped when the selection or a pending command changes (the panels rebuild). */
    var version = 0
        private set
    private fun touch() { version++ }

    private val W = model.width.toFloat()
    private val H = model.height.toFloat()
    private val proj = Matrix4()
    private val glyphs = GlyphLayout()
    private val white = Color(1f, 1f, 1f, 1f)

    private class Hit(val x: Float, val y: Float, val w: Float, val h: Float, val tfs: IntArray, val state: Int = -1, val battleProvince: Int = -1)
    private val hits = ArrayList<Hit>()
    private var lastVh = 1f
    private val ideoFrame = HashMap<String, Int>()
    private val flagPath = HashMap<String, String?>()

    fun clearSelection() { selectedTf = -1; selectedWing = -1; selectedBase = -1; cmd = Cmd.NONE; touch() }
    fun selectTf(id: Int) { selectedTf = id; selectedWing = -1; if (cmd != Cmd.NONE && cmd != Cmd.MOVE) cmd = Cmd.NONE; touch() }
    fun selectWing(id: Int) { selectedWing = id; selectedTf = -1; cmd = Cmd.NONE; touch() }
    fun selectBase(state: Int) { selectedBase = state; touch() }
    fun toggleCmd(c: Cmd) { cmd = if (cmd == c) Cmd.NONE else c; touch() }
    fun bump() = touch()

    fun selectedTaskForce(): TaskForce? = world?.tfs?.get(selectedTf)
    fun selectedAirWing(): AirWing? = world?.wings?.get(selectedWing)

    // ------------------------------------------------------------------ world, time, save

    @Volatile private var building = false
    private var pendingRestore = false
    private var pendingText: String? = null
    val status: String get() = status0
    @Volatile private var status0 = "navy and air: not started"

    /**
     * Build the navy and air world on a worker thread (equipment catalog, defines, strategic regions, ports, the naval and air OOB of every
     * country at [date]); [economy] supplies the live building levels. The world appears in [world] when it is done.
     */
    fun startBuild(
        player: String, date: io.cwmobile.data.GameDate, graph: io.cwmobile.military.ProvinceGraph, land: io.cwmobile.military.MilitaryWorld,
        om: io.cwmobile.military.OrderManager, sim: io.cwmobile.military.WarSim, economy: () -> io.cwmobile.economy.EconomySim?, cacheDir: java.io.File?, stale: () -> Boolean,
    ) {
        playerTag = player
        world = null
        building = true
        status0 = "navy and air: building"
        Thread({
            try {
                val t0 = System.nanoTime()
                val d = model.data
                val root = d.root
                val defs = io.cwmobile.navalair.NavalAirDefines.load(root)
                val catalog = io.cwmobile.navalair.EquipmentCatalog.load(root)
                val adj = io.cwmobile.military.PixelAdjacency.loadOrCompute(root, model.provinceMap, graph.size, cacheDir)
                val strategic = io.cwmobile.navalair.StrategicMap.build(d.strategicRegions, graph, adj.pixelCount)
                val ports = io.cwmobile.navalair.NavalAirBuilder.portLevels(root, date)
                val specs = io.cwmobile.navalair.NavalAirBuilder.loadSpecs(root, date)
                val planeDefs = io.cwmobile.air.PlaneDefs.load(root, d.techs, catalog, defs)
                val resolver = io.cwmobile.navalair.EquipmentResolver(catalog, io.cwmobile.navalair.VariantBook(root, date), planeDefs)
                val w = NavalAirWorld(
                    graph, strategic, defs, model, sim.wars,
                    { p -> (ports[p] ?: 0) + (economy()?.provinceLevel(p, "naval_base") ?: 0) },
                    { st -> economy()?.level(st, "air_base") ?: (d.states[st]?.at(date)?.buildings?.get("air_base") ?: 0) },
                    { playerTag },
                )
                w.ports = ports.filterValues { it >= 1 }.keys
                w.attachLand(land, om, sim)
                w.regionNamer = { key -> d.localisation.display(key, key) }
                w.onEvent = { msg -> onMessage?.invoke(msg) }
                w.logger = { msg -> com.badlogic.gdx.Gdx.app.log("CwMobile", "navy/air: $msg") }
                w.dayProvider = { sim.dayProvider() }
                w.hourOfDay = { hourOfDay() }
                w.alliance = { a, b -> val f = friendlyTags(); a in f && b in f }
                w.spotting.landSeen = { p -> landSeen(p) }
                io.cwmobile.air.AirWiring.wire(w, planeDefs, root, d, date, economy, model.height) { friendlyTags() }
                w.alignClock()
                w.repopulate = { io.cwmobile.navalair.NavalAirBuilder.populate(w, specs, resolver) }
                val (nTf, nWing, nShip) = io.cwmobile.navalair.NavalAirBuilder.populate(w, specs, resolver)
                w.bindDesigns()
                if (stale()) return@Thread
                w.recompute()
                world = w
                // the premade aircraft designs of every country are read in the background (each is a history file to parse the first time the AI asks for it)
                Thread({ w.designs?.preload(d.countries.keys.sorted()) }, "cw-designs").also { it.isDaemon = true; it.priority = Thread.MIN_PRIORITY }.start()
                model.regionShade = { p -> regionShade(p) }
                status0 = "navy and air: $nTf task forces, $nShip ships, $nWing wings"
                com.badlogic.gdx.Gdx.app.log("CwMobile", "navy and air ready: $nTf task forces, $nShip ships, $nWing wings, ${strategic.regions.size} regions, ${w.ports.size} ports in ${(System.nanoTime() - t0) / 1_000_000} ms")
            } catch (t: Throwable) {
                status0 = "navy and air: failed"
                com.badlogic.gdx.Gdx.app.error("CwMobile", "navy and air failed", t)
            } finally { building = false }
        }, "cw-navair").also { it.isDaemon = true }.start()
    }

    /** A new game or a load: the next frame (once the world exists) resets to the order of battle and applies [text] if given. */
    fun requestRestore(text: String?) { pendingText = text; pendingRestore = true; selectedTf = -1; selectedWing = -1; cmd = Cmd.NONE; touch() }

    fun applyPending() {
        if (!pendingRestore) return
        val w = world ?: return
        pendingRestore = false
        w.resetToStart()
        pendingText?.let { if (!io.cwmobile.navalair.NavalAirSave.restore(w, it)) com.badlogic.gdx.Gdx.app.log("CwMobile", "navy/air: save text could not be read") }
        pendingText = null
        w.afterRestore()
        touch()
    }

    /** Game days passed (the clock calls this every frame). */
    fun advance(days: Double) {
        applyPending()
        val w = world ?: return
        w.frameBudgetNanos = 2_000_000L
        w.advance(days)
    }

    /** Save text of the navy and air state, or the text still waiting to be applied. */
    fun saveText(): String? {
        if (pendingRestore) return pendingText
        val w = world ?: return null
        return io.cwmobile.navalair.NavalAirSave.toJson(w)
    }

    // ------------------------------------------------------------------ input

    /** A tap at screen point ([sx], [syDown]) on [provinceId] (0 = none). Returns true when the layer used it. */
    fun onTap(sx: Float, syDown: Float, provinceId: Int): Boolean {
        val w = world ?: return false
        // pending order first: it applies to the tapped province wherever it is
        if (cmd != Cmd.NONE) {
            if (cmd == Cmd.INVADE) return tapInvade(w, provinceId)
            if (provinceId == 0) { onMessage?.invoke("Tap a province"); return true }
            val msg = applyCmd(w, provinceId)
            if (msg != null) onMessage?.invoke(msg)
            return true
        }
        val sy = lastVh - syDown
        // topmost counter under the finger
        for (i in hits.indices.reversed()) {
            val h = hits[i]
            if (sx >= h.x && sx <= h.x + h.w && sy >= h.y && sy <= h.y + h.h) {
                if (h.battleProvince >= 0) { battleMessage(w, h.battleProvince); return true }
                if (h.state >= 0) { selectBase(h.state); return true }
                if (h.tfs.isNotEmpty()) {
                    // tapping a group again cycles through its task forces
                    val idx = h.tfs.indexOf(selectedTf)
                    selectTf(h.tfs[(idx + 1) % h.tfs.size])
                    return true
                }
            }
        }
        return false
    }

    private fun battleMessage(w: NavalAirWorld, province: Int) {
        val b = w.battles[province] ?: return
        onMessage?.invoke("Naval battle at ${w.seaName(province)}: ${b.sideA.sumOf { it.alive.size }} ships against ${b.sideB.sumOf { it.alive.size }}, hour ${b.hours}, sunk ${b.sunkA}/${b.sunkB}")
    }

    private fun tapInvade(w: NavalAirWorld, province: Int): Boolean {
        if (province == 0) { onMessage?.invoke("Tap the enemy coast to invade"); return true }
        // the target is only chosen here; the Navy panel's Plan button starts the preparation
        if (!w.graph.isLand(province) || w.graph.coastalSeas(province).isEmpty()) { onMessage?.invoke("Tap a coastal province of the enemy"); return true }
        val c = w.territory.controller(province)
        if (c == null || !w.atWar(playerTag, c)) { onMessage?.invoke("The target must be held by a country you are at war with"); return true }
        invadeTarget = province; cmd = Cmd.NONE; touch()
        onMessage?.invoke("Invasion target set")
        return true
    }

    private fun applyCmd(w: NavalAirWorld, province: Int): String? {
        val tf = w.tfs[selectedTf]
        val wing = w.wings[selectedWing]
        return when (cmd) {
            Cmd.MOVE -> if (tf == null) null else (w.moveTo(tf, province) ?: "${tf.name} sails to ${w.seaName(province)}, about ${Math.ceil(w.etaDays(tf)).toInt()} days").also { if (it.contains("sails")) cmd = Cmd.NONE; touch() }
            Cmd.PATROL, Cmd.STRIKE, Cmd.RAID, Cmd.ESCORT -> {
                if (tf == null) return null
                val region = w.strategic.regionOf(province)
                val m = when (cmd) { Cmd.PATROL -> NavalMission.PATROL; Cmd.STRIKE -> NavalMission.STRIKE_FORCE; Cmd.ESCORT -> NavalMission.CONVOY_ESCORT; else -> NavalMission.CONVOY_RAIDING }
                val err = w.setMission(tf, m, region)
                if (err != null) err else { cmd = Cmd.NONE; touch(); "${tf.name}: ${m.label} in ${w.seaName(province)}" }
            }
            Cmd.PARADROP -> {
                if (!w.graph.isLand(province)) return "Tap a land province"
                paradropTarget = province; cmd = Cmd.NONE; touch()
                "Paradrop target set"
            }
            Cmd.AIR_SUPERIORITY, Cmd.CAS, Cmd.NAVAL_STRIKE, Cmd.INTERCEPT, Cmd.STRATEGIC_BOMB, Cmd.PORT_STRIKE, Cmd.RECON -> {
                if (wing == null) return null
                val region = w.strategic.regionOf(province)
                val m = when (cmd) {
                    Cmd.AIR_SUPERIORITY -> AirMission.AIR_SUPERIORITY; Cmd.NAVAL_STRIKE -> AirMission.NAVAL_STRIKE; Cmd.INTERCEPT -> AirMission.INTERCEPT
                    Cmd.STRATEGIC_BOMB -> AirMission.STRATEGIC_BOMB; Cmd.PORT_STRIKE -> AirMission.PORT_STRIKE; Cmd.RECON -> AirMission.RECON; else -> AirMission.CAS
                }
                val err = w.assignAir(wing, m, region)
                if (err != null) err else { cmd = Cmd.NONE; touch(); "${wing.name}: ${m.label} over region $region" }
            }
            Cmd.REBASE -> {
                if (wing == null) return null
                val st = model.stateOf(province)
                val err = if (st == 0) "Tap a state with an air base" else w.rebase(wing, st)
                if (err != null) err else { cmd = Cmd.NONE; touch(); "${wing.name} rebased" }
            }
            else -> null
        }
    }

    // ------------------------------------------------------------------ drawing

    private fun ideologyFrame(tag: String): Int = ideoFrame.getOrPut(tag) {
        val p = (model.data.countryStart(tag)?.rulingParty ?: "").lowercase()
        when {
            "commun" in p || "soviet" in p -> 1
            "fasc" in p || "nazi" in p -> 2
            "democ" in p || "liberal" in p || "social" in p -> 0
            else -> 3
        }
    }

    private fun flagTex(a: GfxAssets, tag: String): Texture? {
        val p = flagPath.getOrPut(tag) { a.flags.path(tag, model.data.countryStart(tag)?.rulingParty, FlagSize.MEDIUM) } ?: return null
        return a.textures.texOrNull(p)
    }

    /** Draw frame [frame] of the game's sprite [name] with its lower-left corner at ([x], [y]); size is [w] x [h] or the natural size times [sc]. */
    private fun sprite(batch: SpriteBatch, a: GfxAssets, name: String, frame: Int, x: Float, y: Float, w: Float = -1f, h: Float = -1f, sc: Float = 1f): Boolean {
        val d = a.db.sprite(name) ?: return false
        val tp = d.texture ?: return false
        val t = a.textures.texOrNull(tp) ?: return false
        val n = d.frames.coerceAtLeast(1)
        val f = frame.coerceIn(0, n - 1)
        val dw = if (w >= 0f) w else t.width / n * sc
        val dh = if (h >= 0f) h else t.height * sc
        batch.draw(t, x, y, dw, dh, f.toFloat() / n, 1f, (f + 1f) / n, 0f)
        return true
    }

    private fun text(batch: SpriteBatch, font: BitmapFont, s: String, cx: Float, baseY: Float, px: Float, color: Color = white) {
        val old = font.data.scaleX
        val k = px / font.data.lineHeight * old
        font.data.setScale(k)
        font.color = color
        glyphs.setText(font, s)
        font.draw(batch, s, cx - glyphs.width / 2f, baseY)
        font.data.setScale(old)
        font.color = Color.WHITE
    }

    private class Group(val owner: String, val province: Int, val tfs: ArrayList<TaskForce> = ArrayList(), var moving: TaskForce? = null)

    private fun mapPos(w: NavalAirWorld, tf: TaskForce): FloatArray {
        val r = tf.route
        val g = w.graph
        if (r != null && tf.progress > 0.0 && tf.leg + 1 < r.size) {
            val a = g.centre(r[tf.leg]); val b = g.centre(r[tf.leg + 1])
            val t = tf.progress.toFloat()
            return floatArrayOf(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)
        }
        val c = if (g.isLand(tf.province)) g.centre(tf.province) else g.stackPosition(tf.province, 0)
        return floatArrayOf(c.x, c.y)
    }

    private val seenCache = HashMap<Int, Boolean>()
    private var seenVersion = -1
    private var seenAt = 0L

    private fun visible(w: NavalAirWorld, tf: TaskForce): Boolean {
        if (w.friendly(playerTag, tf.owner)) return true
        val now = System.nanoTime()
        if (w.version != seenVersion && now - seenAt > 400_000_000L) { seenCache.clear(); seenVersion = w.version; seenAt = now }
        return seenCache.getOrPut(tf.id) { w.spotted(playerTag, tf) }
    }

    /** Spotted but not identified: the counter shows a question mark instead of the ship numbers. */
    private fun identifiedByPlayer(w: NavalAirWorld, tf: TaskForce): Boolean = w.friendly(playerTag, tf.owner) || w.identified(playerTag, tf)

    fun draw(batch: SpriteBatch, cam: Camera, zoom: Float, wrapX: Boolean, fonts: io.cwmobile.gfx.FontRegistry?) {
        hits.clear()
        val w = world ?: return
        val a = assets() ?: return
        if (!a.ready) return
        if (!showFleets && !showAir && selectedTf < 0) return
        val vw = cam.viewportWidth; val vh = cam.viewportHeight
        lastVh = vh
        val ui = vh / 1440f
        val farShrink = 1f - 0.25f * ((zoom - 0.45f) / 1.0f).coerceIn(0f, 1f)
        val cs = (1.9f * ui * farShrink).coerceAtLeast(0.6f)
        val cw = 66f * cs; val ch = 33f * cs
        val inv = 1f / zoom
        val kMin = if (wrapX) floor(((cam.position.x - vw * zoom / 2f) / W).toDouble()).toInt() else 0
        val kMax = if (wrapX) floor(((cam.position.x + vw * zoom / 2f) / W).toDouble()).toInt() else 0
        val font = fonts?.font("hoi_16mbs") ?: fonts?.font("Main_14")
        proj.setToOrtho2D(0f, 0f, vw, vh)
        batch.projectionMatrix = proj
        batch.begin()
        batch.color = Color.WHITE
        val g = w.graph
        fun sx(wx: Float, k: Int) = (wx + k * W - cam.position.x) * inv + vw / 2f
        fun sy(wyTop: Float) = ((H - wyTop) - cam.position.y) * inv + vh / 2f

        if (showAir || airSeaMode) { val ta = System.nanoTime(); drawAir(batch, w, a, font, cs, vw, vh, kMin, kMax, ::sx, ::sy, inv); io.cwmobile.Perf.slow("air.draw", ta) }

        if (zoom <= HIDE_ZOOM) {
            if (showFleets || selectedTf >= 0) drawRoutes(batch, w, a, cs, vw, vh, kMin, kMax, ::sx, ::sy)
            if (showFleets) {
                // group parked task forces of one owner per province; moving ones stand alone
                val groups = LinkedHashMap<Long, Group>()
                val list = ArrayList<Group>()
                for (tf in w.tfs.values) {
                    if (tf.alive.isEmpty() || !visible(w, tf)) continue
                    if (tf.invasionId >= 0 && w.invasions[tf.invasionId]?.let { it.phase == Invasion.Phase.SAILING || it.phase == Invasion.Phase.LANDING } == true) continue
                    if (tf.isMoving && tf.progress > 0.0) { list.add(Group(tf.owner, tf.province, arrayListOf(tf), tf)); continue }
                    val key = (tf.owner.hashCode().toLong() shl 32) xor tf.province.toLong()
                    groups.getOrPut(key) { Group(tf.owner, tf.province).also { list.add(it) } }.tfs.add(tf)
                }
                // stack counters of different owners in one province
                val perProv = HashMap<Int, Int>()
                val drawn = ArrayList<Triple<Group, Float, Float>>()
                for (gr in list) {
                    val idx = if (gr.moving != null) 0 else perProv.merge(gr.province, 1, Int::plus)!! - 1
                    val land = g.isLand(gr.province)
                    val pos = gr.moving?.let { mapPos(w, it) } ?: run { val c = if (land) g.centre(gr.province) else g.stackPosition(gr.province, 0); floatArrayOf(c.x, c.y) }
                    for (k in kMin..kMax) {
                        val px = sx(pos[0], k); val py = sy(pos[1])
                        if (px < -cw || px > vw + cw || py < -ch * 2 || py > vh + ch * 2) continue
                        // docked task forces sit below the land counters of the port; each further owner stacks downwards
                        val ox = if (land) cw * 0.55f else 0f
                        val oy = (if (land) -ch * 1.25f else ch * 0.1f) - idx * ch * 1.08f
                        drawn.add(Triple(gr, px - cw / 2f + ox, py + oy - ch / 2f))
                    }
                }
                // lower counters last so they overlap the ones behind them
                drawn.sortByDescending { it.third }
                for ((gr, x, y) in drawn) drawNavalCounter(batch, a, font, gr, x, y, cs)
                drawInvasions(batch, w, a, font, cs, vw, vh, kMin, kMax, ::sx, ::sy)
                drawBattles(batch, w, a, font, cs, vw, vh, kMin, kMax, ::sx, ::sy)
            }
        }
        batch.end()
    }

    private fun drawNavalCounter(batch: SpriteBatch, a: GfxAssets, font: BitmapFont?, gr: Group, x: Float, y: Float, cs: Float) {
        val w = world ?: return
        val first = gr.tfs.first()
        val ships = gr.tfs.sumOf { it.alive.size }
        val capitals = gr.tfs.sumOf { it.countOf(io.cwmobile.navalair.ShipClass.CAPITAL) + it.countOf(io.cwmobile.navalair.ShipClass.CARRIER) }
        val str = (gr.tfs.sumOf { it.strength } / Math.max(1.0, gr.tfs.sumOf { it.maxStrength })).toFloat()
        val org = (gr.tfs.sumOf { it.org } / gr.tfs.size).toFloat()
        val selected = gr.tfs.any { it.id == selectedTf }
        val main = gr.tfs.mapNotNull { it.mainShip() }.maxByOrNull { it.stats.maxStrength }
        // frame, selection
        sprite(batch, a, "GFX_onmap_naval_unit_counter", 0, x, y, 66f * cs, 33f * cs)
        if (selected) sprite(batch, a, "GFX_onmap_mission_unit_counter_selected", 0, x - cs, y - cs, 68f * cs, 35f * cs)
        // left box: flag, navy overlay, ship type
        flagTex(a, gr.owner)?.let { t -> batch.draw(t, x + 4f * cs, y + 8f * cs, 28f * cs, 18f * cs) }
        sprite(batch, a, "GFX_onmap_unit_counter_overlay_navy", 0, x + 3f * cs, y + 8f * cs, 30f * cs, 20f * cs)
        if (main != null) {
            val d = a.db.sprite(main.icon)
            val t = d?.texture?.let { a.textures.texOrNull(it) }
            if (t != null) batch.draw(t, x + 6f * cs, y + 11f * cs, 26f * cs, 14f * cs)
        }
        // ideology corner, mission icon
        sprite(batch, a, "GFX_onmap_unit_counter_ideology", ideologyFrame(gr.owner), x + 37f * cs, y + 3f * cs, 28f * cs, 27f * cs)
        val moving = gr.tfs.any { it.isMoving }
        val mf = first.mission.frame
        if (first.mission != NavalMission.HOLD || moving) sprite(batch, a, "GFX_onmap_mission_unit_counter_types", mf, x + 54f * cs, y + 20f * cs, 11f * cs, 11f * cs)
        // bars under the left box (strength, organisation)
        sprite(batch, a, "GFX_mapicon_unit_bar_org", 0, x + 5f * cs, y + 5.5f * cs, 26f * cs * org.coerceIn(0f, 1f), 2f * cs)
        sprite(batch, a, "GFX_mapicon_unit_bar_str", 0, x + 5f * cs, y + 3f * cs, 26f * cs * str.coerceIn(0f, 1f), 2f * cs)
        // numbers: ships, and capital ships when there are some
        if (font != null) {
            val known = gr.tfs.all { identifiedByPlayer(w, it) }
            text(batch, font, if (known) ships.toString() else "?", x + 49f * cs, y + 13f * cs, 13f * cs)
            if (capitals > 0 && known) text(batch, font, capitals.toString(), x + 49f * cs, y + 27f * cs, 10f * cs, Color(1f, 0.9f, 0.5f, 1f))
        }
        val ids = IntArray(gr.tfs.size) { gr.tfs[it].id }
        hits.add(Hit(x, y, 66f * cs, 33f * cs, ids))
        @Suppress("UNUSED_VARIABLE") val u = w
    }

    private val arrowPts = FloatArray(512)
    private var poly = FloatArray(256)
    private val verts = FloatArray(20)

    private fun drawRoutes(batch: SpriteBatch, w: NavalAirWorld, a: GfxAssets, cs: Float, vw: Float, vh: Float, kMin: Int, kMax: Int, sx0: (Float, Int) -> Float, sy0: (Float) -> Float) {
        val tex = a.textures.texOrNull("gfx/maparrows/default_pattern.dds") ?: return
        val g = w.graph
        val tf = w.tfs[selectedTf]
        val list = ArrayList<TaskForce>()
        if (tf != null) list.add(tf)
        else for (t in w.tfs.values) if (t.owner == playerTag && t.isMoving && t.alive.isNotEmpty() && showFleets) list.add(t)
        for (t in list) {
            val r = t.route ?: continue
            val sel = t.id == selectedTf
            for (k in kMin..kMax) {
                var n = 0
                val p = mapPos(w, t)
                arrowPts[n * 2] = sx0(p[0], k); arrowPts[n * 2 + 1] = sy0(p[1]); n++
                for (i in t.leg + 1 until r.size) { if (n >= 250) break; val c = g.centre(r[i]); arrowPts[n * 2] = sx0(c.x, k); arrowPts[n * 2 + 1] = sy0(c.y); n++ }
                arrow(batch, tex, arrowPts, n, 9f * cs, if (sel) Color.toFloatBits(0.55f, 0.85f, 1f, 0.95f) else Color.toFloatBits(0.5f, 0.7f, 0.9f, 0.7f))
            }
        }
        // the mission region of the selected task force
        if (tf != null && tf.mission != NavalMission.HOLD) {
            val rg = w.strategic.region(tf.region)
            if (rg != null) {
                val c = g.centre(rg.anchor)
                for (k in kMin..kMax) sprite(batch, a, "GFX_onmap_mission_unit_counter_types", tf.mission.frame, sx0(c.x, k) - 12f * cs, sy0(c.y) - 12f * cs, 24f * cs, 24f * cs)
            }
        }
        // a planned or running invasion of the player: arrow from the port along the sea route to the target
        for (inv in w.invasionsOf(playerTag)) {
            for (k in kMin..kMax) {
                var n = 0
                fun add(p: Int) { val c = g.centre(p); arrowPts[n * 2] = sx0(c.x, k); arrowPts[n * 2 + 1] = sy0(c.y); n++ }
                add(inv.port); for (p in inv.route) { if (n >= 240) break; add(p) }; add(inv.target)
                arrow(batch, tex, arrowPts, n, 8f * cs, Color.toFloatBits(1f, 0.75f, 0.35f, 0.85f))
            }
        }
    }

    private fun drawInvasions(batch: SpriteBatch, w: NavalAirWorld, a: GfxAssets, font: BitmapFont?, cs: Float, vw: Float, vh: Float, kMin: Int, kMax: Int, sx0: (Float, Int) -> Float, sy0: (Float) -> Float) {
        val g = w.graph
        for (inv in w.invasions.values) {
            if (inv.phase != Invasion.Phase.SAILING && inv.phase != Invasion.Phase.LANDING) continue
            if (!w.friendly(playerTag, inv.owner) && w.escortsOf(inv).isEmpty() && !w.tfs.values.any { w.friendly(playerTag, it.owner) && it.province == inv.transitProvince }) continue
            val rt = inv.route
            val i = inv.leg.coerceIn(0, rt.size - 1)
            val c0 = g.centre(rt[i])
            var x = c0.x; var y = c0.y
            if (inv.phase == Invasion.Phase.SAILING && i + 1 < rt.size) { val c1 = g.centre(rt[i + 1]); val t = inv.progress.toFloat(); x = c0.x + (c1.x - c0.x) * t; y = c0.y + (c1.y - c0.y) * t }
            val cw = 66f * cs; val ch = 33f * cs
            for (k in kMin..kMax) {
                val px = sx0(x, k); val py = sy0(y)
                if (px < -cw || px > vw + cw || py < -ch || py > vh + ch) continue
                val bx = px - cw / 2f; val by = py - ch / 2f + ch * 0.9f
                sprite(batch, a, "GFX_onmap_naval_unit_counter", 0, bx, by, cw, ch)
                flagTex(a, inv.owner)?.let { t -> batch.draw(t, bx + 4f * cs, by + 8f * cs, 28f * cs, 18f * cs) }
                sprite(batch, a, "GFX_onmap_unit_counter_overlay_navy", 0, bx + 3f * cs, by + 8f * cs, 30f * cs, 20f * cs)
                val d = a.db.sprite("GFX_unit_transport_icon_medium_white")
                val t = d?.texture?.let { a.textures.texOrNull(it) }
                if (t != null) batch.draw(t, bx + 6f * cs, by + 11f * cs, 26f * cs, 14f * cs)
                sprite(batch, a, "GFX_onmap_unit_counter_ideology", ideologyFrame(inv.owner), bx + 37f * cs, by + 3f * cs, 28f * cs, 27f * cs)
                if (font != null) text(batch, font, "${inv.divisionIds.size}", bx + 49f * cs, by + 13f * cs, 13f * cs)
            }
        }
    }

    private fun drawBattles(batch: SpriteBatch, w: NavalAirWorld, a: GfxAssets, font: BitmapFont?, cs: Float, vw: Float, vh: Float, kMin: Int, kMax: Int, sx0: (Float, Int) -> Float, sy0: (Float) -> Float) {
        if (w.battles.isEmpty()) return
        val g = w.graph
        for (b in w.battles.values) {
            val me = (b.sideA + b.sideB).any { w.friendly(playerTag, it.owner) }
            if (!me && !(b.sideA + b.sideB).any { visible(w, it) }) continue
            val c = g.stackPosition(b.province, 0)
            val iw = 35f * cs * 1.15f; val ih = 34f * cs * 1.15f
            for (k in kMin..kMax) {
                val px = sx0(c.x, k); val py = sy0(c.y) + ih * 0.1f
                if (px < -iw || px > vw + iw || py < -ih || py > vh + ih) continue
                sprite(batch, a, "GFX_mapicon_naval_combat", 0, px - iw / 2f, py - ih / 2f, iw, ih)
                if (font != null) text(batch, font, "${b.sideA.sumOf { it.alive.size }}-${b.sideB.sumOf { it.alive.size }}", px, py - ih * 0.6f, 12f * cs)
                hits.add(Hit(px - iw / 2f, py - ih / 2f, iw, ih, IntArray(0), battleProvince = b.province))
            }
        }
    }

    private fun drawAir(batch: SpriteBatch, w: NavalAirWorld, a: GfxAssets, font: BitmapFont?, cs: Float, vw: Float, vh: Float, kMin: Int, kMax: Int, sx0: (Float, Int) -> Float, sy0: (Float) -> Float, inv: Float) {
        val g = w.graph
        if (airSeaMode && airView == AirView.INTEL) drawRadars(batch, w, a, font, cs, vw, vh, kMin, kMax, sx0, sy0, inv)
        if (airSeaMode && airView == AirView.WEATHER) drawWeather(batch, w, a, font, cs, vw, vh, kMin, kMax, sx0, sy0)
        // air bases of the player's side that hold wings
        val states = w.wings.values.filter { it.planes > 0 && !it.onCarrier && w.friendly(playerTag, it.owner) }.groupBy { it.baseState }
        for ((st, ws) in states) {
            val p = w.airBaseProvince(st)
            if (p == 0) continue
            val c = g.centre(p)
            val iw = 30f * cs; val ih = 30f * cs
            for (k in kMin..kMax) {
                val px = sx0(c.x, k); val py = sy0(c.y)
                if (px < -iw || px > vw + iw || py < -ih || py > vh + ih) continue
                val bx = px - iw / 2f; val by = py + ch(cs) * 0.0f
                sprite(batch, a, "GFX_mapicon_air_base", 0, bx, by, iw, ih)
                if (font != null) text(batch, font, ws.sumOf { it.planes }.toString(), px, by - 2f * cs, 12f * cs, if (st == selectedBase) Color(1f, 0.9f, 0.4f, 1f) else white)
                hits.add(Hit(bx, by - 14f * cs, iw, ih + 14f * cs, IntArray(0), state = st))
            }
        }
        // per-region badges (air superiority view): the balance of the air over every region where wings fly, from the player's side
        if (!airSeaMode || airView == AirView.SUPERIORITY) for (ra in w.airRegions()) {
            val rg = w.strategic.region(ra) ?: continue
            val sup = w.superiority(ra, playerTag)
            val air = w.airOf(ra)
            val mine = air?.power?.entries?.sumOf { if (w.friendly(playerTag, it.key)) it.value else 0.0 } ?: 0.0
            val theirs = air?.power?.entries?.sumOf { if (!w.friendly(playerTag, it.key)) it.value else 0.0 } ?: 0.0
            val cas = air?.casPlanes?.entries?.sumOf { if (w.friendly(playerTag, it.key)) it.value else 0.0 } ?: 0.0
            val col = if (sup > 0.05) Color(0.55f, 1f, 0.55f, 1f) else if (sup < -0.05) Color(1f, 0.5f, 0.45f, 1f) else Color(0.9f, 0.9f, 0.8f, 1f)
            for (k in kMin..kMax) {
                val px = sx0(rg.centre.x, k); val py = sy0(rg.centre.y)
                if (px < -90f || px > vw + 90f || py < -40f || py > vh + 40f) continue
                val bw = 120f * cs; val bh = 34f * cs
                sprite(batch, a, "GFX_mapicon_air_mission_bg", 0, px - bw / 2f, py - bh / 2f, bw, bh)
                if (font != null) text(batch, font, "Air ${if (sup >= 0) "+" else ""}${Math.round(sup * 100)}%" + if (cas > 0) " CAS" else "", px, py + 10f * cs, 15f * cs, col)
                if (font != null && airSeaMode && (mine > 0 || theirs > 0)) text(batch, font, "${Math.round(mine)} : ${Math.round(theirs)}", px, py - 6f * cs, 12f * cs, Color(0.9f, 0.9f, 0.9f, 1f))
            }
        }
        if (airSeaMode) drawLegend(batch, w, a, font, cs, vw)
    }

    /** Radar rings and the recon regions of the player's side (Intel view). */
    private fun drawRadars(batch: SpriteBatch, w: NavalAirWorld, a: GfxAssets, font: BitmapFont?, cs: Float, vw: Float, vh: Float, kMin: Int, kMax: Int, sx0: (Float, Int) -> Float, sy0: (Float) -> Float, inv: Float) {
        val ring = Color(0.55f, 0.95f, 1f, 0.85f)
        for (r in w.intel.radars()) {
            if (!w.friendly(playerTag, r.owner)) continue
            for (k in kMin..kMax) {
                val px = sx0(r.x, k); val py = sy0(r.y)
                val rad = r.range * inv
                if (px + rad < 0f || px - rad > vw || py + rad < 0f || py - rad > vh) continue
                ring(batch, px, py, rad, Math.max(1.5f, 2f * cs), ring)
                sprite(batch, a, "GFX_radar_efficiency_icon", 0, px - 10f * cs, py - 10f * cs, 20f * cs, 20f * cs)
            }
        }
        for (rg in w.strategic.regions.values) {
            val cov = w.airWar.reconOf(playerTag, rg.id)
            if (cov <= 0.0) continue
            for (k in kMin..kMax) {
                val px = sx0(rg.centre.x, k); val py = sy0(rg.centre.y)
                if (px < -60f || px > vw + 60f || py < -30f || py > vh + 30f) continue
                if (font != null) text(batch, font, "Recon ${Math.round(cov * 100)}%", px, py + 5f * cs, 11f * cs, Color(0.7f, 1f, 0.8f, 1f))
            }
        }
    }

    /**
     * The weather of the day (Weather view): the game's weather icon strip at every effect position of `map/weatherpositions.txt` of a region with
     * precipitation (big spots larger), and the temperature (plus mud) at the centre of each strategic region.
     */
    private fun drawWeather(batch: SpriteBatch, w: NavalAirWorld, a: GfxAssets, font: BitmapFont?, cs: Float, vw: Float, vh: Float, kMin: Int, kMax: Int, sx0: (Float, Int) -> Float, sy0: (Float) -> Float) {
        val day = w.dayProvider()
        val ws = w.airWar.weather
        if (ws != null) for (sp in ws.spots) {
            val wx = w.airWar.weatherOf(sp.region, day) ?: continue
            if (wx.phenomenon.icon <= 0) continue
            val size = (if (sp.big) 34f else 24f) * cs
            for (k in kMin..kMax) {
                val px = sx0(sp.x, k); val py = sy0(sp.y)
                if (px < -40f || px > vw + 40f || py < -40f || py > vh + 40f) continue
                sprite(batch, a, "GFX_modifiers_weather_icons", wx.phenomenon.icon, px - size / 2f, py - size / 2f, size, size)
            }
        }
        for (rg in w.strategic.regions.values) {
            val wx = w.airWar.weatherOf(rg.id, day) ?: continue
            for (k in kMin..kMax) {
                val px = sx0(rg.centre.x, k); val py = sy0(rg.centre.y)
                if (px < -50f || px > vw + 50f || py < -40f || py > vh + 40f) continue
                if (font != null) text(batch, font, "${Math.round(wx.temperature)} C" + (if (wx.mud) " mud" else ""), px, py - 5f * cs, 14f * cs, if (wx.cold > 0) Color(0.7f, 0.85f, 1f, 1f) else if (wx.heat > 0) Color(1f, 0.75f, 0.5f, 1f) else white)
            }
        }
    }

    /** What the colours of the Air/Sea map mean, drawn in the top left corner under the top bar. */
    private fun drawLegend(batch: SpriteBatch, w: NavalAirWorld, a: GfxAssets, font: BitmapFont?, cs: Float, vw0: Float) {
        if (font == null) return
        val lines: List<Pair<String, Color>> = when (airView) {
            AirView.SUPERIORITY -> listOf(
                "Air superiority" to Color(1f, 0.9f, 0.5f, 1f), "green: your side rules the air" to Color(0.55f, 1f, 0.55f, 1f),
                "red: the enemy does" to Color(1f, 0.55f, 0.5f, 1f), "yellow: both fly, nobody wins" to Color(0.9f, 0.9f, 0.7f, 1f),
                "numbers: your air power : theirs" to Color(0.85f, 0.85f, 0.85f, 1f),
            )
            AirView.INTEL -> listOf(
                "Intel of land forces" to Color(1f, 0.9f, 0.5f, 1f), "green: you see everything" to Color(0.55f, 1f, 0.55f, 1f),
                "yellow: type known, size estimated" to Color(1f, 0.95f, 0.5f, 1f), "orange: ? counters only" to Color(1f, 0.65f, 0.35f, 1f),
                "dark: nothing known; rings = radar" to Color(0.7f, 0.7f, 0.8f, 1f),
            )
            AirView.WEATHER -> listOf(
                "Weather today" to Color(1f, 0.9f, 0.5f, 1f), "blue: rain   white: snow" to Color(0.7f, 0.85f, 1f, 1f),
                "purple: blizzard   tan: sandstorm" to Color(0.85f, 0.75f, 1f, 1f), "brown: mud" to Color(0.8f, 0.6f, 0.4f, 1f),
                "rain and snow cut air missions" to Color(0.85f, 0.85f, 0.85f, 1f),
            )
        }
        // bottom right, clear of the panels on the left and above the bottom bar
        val lh = 24f * cs
        val bw = 400f * cs; val bh = lines.size * lh + 12f * cs
        val px = vw0 - bw - 6f * cs
        val top = bh + 112f * cs
        batch.color = Color(0f, 0f, 0f, 0.62f)
        batch.draw(white(), px - 6f * cs, top - bh, bw, bh)
        batch.color = Color.WHITE
        val old = font.data.scaleX
        for ((i, l) in lines.withIndex()) {
            val sz = if (i == 0) 21f * cs else 18f * cs
            font.data.setScale(old)
            font.data.setScale(sz / font.data.lineHeight * old); font.color = l.second
            font.draw(batch, l.first, px, top - 6f * cs - i * lh)
        }
        font.data.setScale(old); font.color = Color.WHITE
    }

    private fun ch(cs: Float) = 33f * cs

    // ---- arrows (the game's gfx/maparrows/default_pattern.dds, same layout as the land move arrows)

    private fun polyAdd(n: Int, x: Float, y: Float): Int {
        if ((n + 1) * 2 > poly.size) poly = poly.copyOf(poly.size * 2)
        poly[n * 2] = x; poly[n * 2 + 1] = y
        return n + 1
    }

    private fun cr(a: Float, b: Float, c: Float, d: Float, t: Float): Float {
        val t2 = t * t; val t3 = t2 * t
        return 0.5f * ((2f * b) + (-a + c) * t + (2f * a - 5f * b + 4f * c - d) * t2 + (-a + 3f * b - 3f * c + d) * t3)
    }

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

    private fun put(v: FloatArray, i: Int, x: Float, y: Float, u: Float, vv: Float, color: Float) { v[i] = x; v[i + 1] = y; v[i + 2] = color; v[i + 3] = u; v[i + 4] = vv }

    private fun quad(batch: SpriteBatch, tex: Texture, x0: Float, y0: Float, x1: Float, y1: Float, dx: Float, dy: Float, hw: Float, color: Float) {
        val nx = -dy * hw; val ny = dx * hw
        val u0 = 20f / 256f; val u1 = 140f / 256f; val v0 = 46f / 128f; val v1 = 82f / 128f
        val v = verts
        put(v, 0, x0 + nx, y0 + ny, u0, v0, color); put(v, 5, x1 + nx, y1 + ny, u1, v0, color)
        put(v, 10, x1 - nx, y1 - ny, u1, v1, color); put(v, 15, x0 - nx, y0 - ny, u0, v1, color)
        batch.draw(tex, v, 0, 20)
    }

    private fun arrow(batch: SpriteBatch, tex: Texture, pts: FloatArray, count: Int, bodyW: Float, color: Float) {
        if (count < 2) return
        val n = smoothPath(pts, count, 6)
        if (n < 2) return
        val s = bodyW / 36f
        val headLen = 89f * s
        var total = 0f
        for (i in 0 until n - 1) total += Math.hypot((poly[i * 2 + 2] - poly[i * 2]).toDouble(), (poly[i * 2 + 3] - poly[i * 2 + 1]).toDouble()).toFloat()
        var remaining = (total - headLen * 0.9f).coerceAtLeast(0f)
        val hw = bodyW / 2f
        var hx = poly[0]; var hy = poly[1]; var hdx = 1f; var hdy = 0f
        for (i in 0 until n - 1) {
            val x0 = poly[i * 2]; val y0 = poly[i * 2 + 1]
            val len = Math.hypot((poly[i * 2 + 2] - x0).toDouble(), (poly[i * 2 + 3] - y0).toDouble()).toFloat()
            if (len < 0.001f) continue
            val dx = (poly[i * 2 + 2] - x0) / len; val dy = (poly[i * 2 + 3] - y0) / len
            val use = minOf(len, remaining)
            hdx = dx; hdy = dy
            if (use > 0f) quad(batch, tex, x0 - dx, y0 - dy, x0 + dx * use + dx, y0 + dy * use + dy, dx, dy, hw, color)
            remaining -= use
            hx = x0 + dx * use; hy = y0 + dy * use
            if (remaining <= 0.001f) break
        }
        val hwHead = 86f * s / 2f
        val nx = -hdy * hwHead; val ny = hdx * hwHead
        val tx = hx + hdx * headLen; val ty = hy + hdy * headLen
        val u0 = 158f / 256f; val u1 = 247f / 256f; val v0 = 21f / 128f; val v1 = 107f / 128f
        val v = verts
        put(v, 0, hx + nx, hy + ny, u0, v0, color); put(v, 5, tx + nx, ty + ny, u1, v0, color)
        put(v, 10, tx - nx, ty - ny, u1, v1, color); put(v, 15, hx - nx, hy - ny, u0, v1, color)
        batch.draw(tex, v, 0, 20)
    }

    // ------------------------------------------------------------------ region colours (Air/Sea map mode)

    /** RGBA8888 for province [p] in the Air-Sea mode, by [airView]: air superiority (sea regions: naval dominance), the viewer's intel of the land, or today's weather. */
    fun regionShade(p: Int): Int {
        val w = world ?: return 0
        val region = w.strategic.regionOf(p)
        return when (airView) {
            AirView.SUPERIORITY -> superiorityShade(w, p, region)
            AirView.INTEL -> intelShade(w, p)
            AirView.WEATHER -> weatherShade(w, region)
        }
    }

    private fun rgba(r: Int, g: Int, b: Int) = (r.coerceIn(0, 255) shl 24) or (g.coerceIn(0, 255) shl 16) or (b.coerceIn(0, 255) shl 8) or 0xFF

    private fun superiorityShade(w: NavalAirWorld, p: Int, region: Int): Int {
        if (region == 0) return 0
        val sea = w.graph.isSea(p)
        val v: Double = (if (sea) w.dominanceShare(region, playerTag)?.let { (it - 0.5) * 2.0 } else w.airOf(region)?.let { w.superiority(region, playerTag) }) ?: return 0
        // green = the player's side rules the air (sea: the sea), red = the enemy, a yellow-grey where both fly and nobody wins
        val t = v.coerceIn(-1.0, 1.0).toFloat()
        val mag = Math.abs(t)
        val r = (190 + (if (t < 0) 40 else -120) * mag).toInt(); val g = (190 + (if (t > 0) 30 else -110) * mag).toInt(); val b = (80 - 20 * mag).toInt()
        return rgba(r, g, b)
    }

    private fun intelShade(w: NavalAirWorld, p: Int): Int {
        if (!w.graph.isLand(p) && !w.graph.isSea(p)) return 0
        val c = w.territory.controller(p)
        val q = when {
            c != null && w.friendly(playerTag, c) -> 3
            w.graph.isLand(p) && landSeen(p) -> maxOf(2, w.intel.quality(playerTag, p))
            else -> w.intel.quality(playerTag, p)
        }
        return when (q) {
            3 -> rgba(70, 190, 95)
            2 -> rgba(215, 205, 70)
            1 -> rgba(225, 125, 45)
            else -> if (w.graph.isLand(p)) rgba(25, 25, 40) else 0
        }
    }

    private fun weatherShade(w: NavalAirWorld, region: Int): Int {
        val wx = w.airWar.weatherOf(region, w.dayProvider()) ?: return 0
        return when (wx.phenomenon) {
            io.cwmobile.air.Phenomenon.RAIN_LIGHT -> rgba(90, 145, 215)
            io.cwmobile.air.Phenomenon.RAIN_HEAVY -> rgba(40, 70, 170)
            io.cwmobile.air.Phenomenon.SNOW -> rgba(235, 235, 248)
            io.cwmobile.air.Phenomenon.BLIZZARD -> rgba(185, 165, 235)
            io.cwmobile.air.Phenomenon.SANDSTORM -> rgba(220, 180, 105)
            io.cwmobile.air.Phenomenon.CLEAR -> if (wx.mud) rgba(125, 90, 50) else 0
        }
    }

    private var whiteTex: Texture? = null
    private fun white(): Texture = whiteTex ?: Texture(com.badlogic.gdx.graphics.Pixmap(1, 1, com.badlogic.gdx.graphics.Pixmap.Format.RGBA8888).also { it.setColor(1f, 1f, 1f, 1f); it.fill() }).also { whiteTex = it }

    /** A thin circle outline: [n] short segments around ([cx], [cy]) in screen pixels. */
    private fun ring(batch: SpriteBatch, cx: Float, cy: Float, r: Float, thick: Float, color: Color) {
        if (r < 3f) return
        val t = white()
        val n = Math.max(24, Math.min(96, (r / 5f).toInt()))
        batch.color = color
        val seg = (2.0 * Math.PI * r / n).toFloat() + 1f
        for (i in 0 until n) {
            val a = (i * 2.0 * Math.PI / n).toFloat()
            val x = cx + Math.cos(a.toDouble()).toFloat() * r; val y = cy + Math.sin(a.toDouble()).toFloat() * r
            batch.draw(t, x - seg / 2f, y - thick / 2f, seg / 2f, thick / 2f, seg, thick, 1f, 1f, Math.toDegrees(a.toDouble()).toFloat() + 90f, 0, 0, 1, 1, false, false)
        }
        batch.color = Color.WHITE
    }

    companion object {
        const val HIDE_ZOOM = 0.65f
    }
}
