package io.cwmobile.map

import io.cwmobile.data.GameData
import io.cwmobile.data.GameDate
import io.cwmobile.data.ProvinceDef
import io.cwmobile.data.Rgb
import java.io.File

/** Result of tapping the map. [provinceId] 0 means no valid province (unknown colour). */
data class PickResult(
    val x: Int,
    val y: Int,
    val provinceId: Int,
    val stateId: Int,
    val owner: String?,
    val province: ProvinceDef?,
)

/**
 * Map-facing view of the game world: pixel->province index, province->state, state->owner.
 * Owners are mutable so later stages (simulation) can change them and call [MapView.refresh].
 */
class MapModel(val data: GameData, val provinceMap: ProvinceMap, date: GameDate = GameDate.START_1936) : io.cwmobile.military.Territory {
    val provinces: List<ProvinceDef> = data.provinces
    val width get() = provinceMap.width
    val height get() = provinceMap.height

    /** province id -> state id (0 = none). */
    val provinceState = IntArray(provinces.size)
    private val landById: BooleanArray by lazy { val m = (provinces.maxOfOrNull { it.id } ?: 0) + 1; BooleanArray(maxOf(m, provinceState.size)).also { a -> for (p in provinces) if (p.isLand) a[p.id] = true } }

    /** state id -> owner tag. */
    val stateOwner = HashMap<Int, String?>()
    /** Array mirrors of the owner, occupier and victory point tables (the war simulation reads them millions of times; no boxing, no hashing). */
    private val ownerArr = arrayOfNulls<String>((data.states.keys.maxOrNull() ?: 0) + 1)
    private val ctlArr = arrayOfNulls<String>(provinces.size + 1)
    private val vpArr = IntArray(provinces.size + 1)

    /** Country tags in stable order; group id for a tag is index + 1. */
    val tagIndex: Map<String, Int>

    init {
        tagIndex = LinkedHashMap<String, Int>().also { m -> data.countries.keys.forEachIndexed { i, t -> m[t] = i + 1 } }
        for (s in data.states.values) for (p in s.provinces) if (p in provinceState.indices) provinceState[p] = s.id
    }

    /** Provinces held by a country other than their state's owner: province -> controller (war occupation). */
    private val controlOverride = HashMap<Int, String>()
    /** States annexed since the start date: state -> new owner. */
    private val ownerChanges = HashMap<Int, String>()
    /** province id -> victory points at the start date. */
    private val vp = HashMap<Int, Int>()
    private var startOwner = HashMap<Int, String?>()
    /** Province whose control changed since the map last refreshed its tables; read by [MapView]. */
    val dirtyControl = java.util.concurrent.ConcurrentLinkedQueue<Int>()
    /** Supply map mode: colour (RGBA8888) of a province, 0 = not shown specially; set by the unit layer once the simulation exists. */
    @Volatile var supplyShade: ((Int) -> Int)? = null
    /** Air/Sea map mode: colour (RGBA8888) of a province from naval dominance (sea) or air superiority (land); 0 = none. Set by the navy and air layer. */
    @Volatile var regionShade: ((Int) -> Int)? = null
    /** Bumped on every ownership or control change (labels and tables rebuild on it). */
    @Volatile var controlVersion = 0
        private set
    /** Bumped only when a state changes owner (country labels depend on it, occupation does not change them). */
    @Volatile var ownerVersion = 0
        private set

    init { applyDate(date) }

    /** Recompute state owners and controllers from history at [date] (this also ends every occupation and annexation). */
    /** Date last given to [applyDate]; a load re-applies it before putting the saved war state on top. */
    var appliedDate: GameDate = date
        private set
    /** Game session whose start state this model holds (a screen re-created for the same session must not wipe occupation). */
    var appliedFor: Any? = null

    fun applyDate(date: GameDate) {
        appliedDate = date
        stateOwner.clear(); controlOverride.clear(); ownerChanges.clear(); vp.clear(); startOwner = HashMap()
        java.util.Arrays.fill(ownerArr, null); java.util.Arrays.fill(ctlArr, null); java.util.Arrays.fill(vpArr, 0)
        for (s in data.states.values) {
            val snap = s.at(date)
            stateOwner[s.id] = snap.owner
            if (s.id < ownerArr.size) ownerArr[s.id] = snap.owner
            startOwner[s.id] = snap.owner
            val c = snap.controller
            if (c != null && c != snap.owner) for (p in s.provinces) { controlOverride[p] = c; if (p < ctlArr.size) ctlArr[p] = c }
            vp.putAll(snap.victoryPoints)
            for ((p, v) in snap.victoryPoints) if (p < vpArr.size) vpArr[p] = v
        }
        controlVersion++
        ownerVersion++
    }

    fun ownerOfProvince(provinceId: Int): String? {
        if (provinceId !in provinceState.indices) return null
        val s = provinceState[provinceId]
        return if (s == 0 || s >= ownerArr.size) null else ownerArr[s]
    }

    // ---- io.cwmobile.military.Territory ----

    override fun owner(province: Int): String? = ownerOfProvince(province)
    override fun controller(province: Int): String? = (if (province >= 0 && province < ctlArr.size) ctlArr[province] else null) ?: ownerOfProvince(province)
    /** Controller of [province] only when it differs from the owner (the occupier), else null. */
    fun occupierOf(province: Int): String? = controlOverride[province]?.takeIf { it != ownerOfProvince(province) }

    override fun setController(province: Int, tag: String?) {
        val owner = ownerOfProvince(province)
        if (tag == null || tag == owner) { controlOverride.remove(province); if (province < ctlArr.size) ctlArr[province] = null } else { controlOverride[province] = tag; if (province < ctlArr.size) ctlArr[province] = tag }
        dirtyControl.add(province)
        controlVersion++
    }

    override fun stateOf(province: Int): Int = provinceState.getOrElse(province) { 0 }
    override fun provincesOfState(state: Int): List<Int> = data.states[state]?.provinces ?: emptyList()

    override fun setStateOwner(state: Int, tag: String) {
        stateOwner[state] = tag
        if (state < ownerArr.size) ownerArr[state] = tag
        if (startOwner[state] == tag) ownerChanges.remove(state) else ownerChanges[state] = tag
        for (p in provincesOfState(state)) { controlOverride.remove(p); if (p < ctlArr.size) ctlArr[p] = null; dirtyControl.add(p) }
        controlVersion++
        ownerVersion++
    }

    override fun victoryPoints(province: Int): Int = if (province >= 0 && province < vpArr.size) vpArr[province] else 0

    private val capitals = HashMap<String, Int?>()
    override fun capitalProvince(tag: String): Int? = capitals.getOrPut(tag) {
        val st = data.countryStart(tag)?.capital ?: return@getOrPut null
        val provs = data.states[st]?.provinces ?: return@getOrPut null
        provs.maxByOrNull { vp[it] ?: 0 }
    }

    /** Owned land per country, valid for one [ownerVersion] (the lists must not be changed by the caller). */
    private val ownedCache = HashMap<String, List<Int>>()
    private var ownedCacheVersion = -1

    @Synchronized override fun ownedProvinces(tag: String): Collection<Int> {
        if (ownedCacheVersion != ownerVersion) { ownedCache.clear(); ownedCacheVersion = ownerVersion }
        ownedCache[tag]?.let { return it }
        // walk the states of the owner (about a thousand states) instead of every province of the map: the AI asks this every think
        val out = ArrayList<Int>()
        for ((st, o) in stateOwner) if (o == tag) data.states[st]?.provinces?.forEach { p -> if (p >= 0 && p < provinceState.size && provinceState[p] == st && landById[p]) out.add(p) }
        ownedCache[tag] = out
        return out
    }

    override fun occupiedBy(tag: String): Collection<Int> {
        val out = ArrayList<Int>()
        for ((p, c) in controlOverride) if (c == tag && ownerOfProvince(p) != tag) out.add(p)
        return out
    }

    override fun controllerOverrides(): Map<Int, String> = HashMap(controlOverride.filter { (p, c) -> c != ownerOfProvince(p) })
    override fun stateOwnerChanges(): Map<Int, String> = HashMap(ownerChanges)

    override fun manpower(tag: String): Long {
        var sum = 0L
        for ((st, o) in stateOwner) if (o == tag) sum += data.states[st]?.manpower ?: 0
        return sum
    }

    override fun restoreControl(controllers: Map<Int, String>, stateOwners: Map<Int, String>) {
        for ((st, o) in stateOwners) { stateOwner[st] = o; ownerChanges[st] = o; if (st < ownerArr.size) ownerArr[st] = o }
        for ((p, c) in controllers) { controlOverride[p] = c; if (p < ctlArr.size) ctlArr[p] = c }
        controlVersion++
        ownerVersion++
        dirtyControl.add(0) // 0 = everything
    }

    fun countryColor(tag: String?): Rgb? = tag?.let { data.countries[it]?.color }

    /** Resolve a map pixel (top-down image coordinates, x wraps) to ids. */
    fun pick(px: Int, py: Int): PickResult? {
        if (py < 0 || py >= height) return null
        val x = Math.floorMod(px, width)
        val id = provinceMap.at(x, py)
        if (id == 0) return PickResult(x, py, 0, 0, null, null)
        val st = provinceState.getOrElse(id) { 0 }
        return PickResult(x, py, id, st, if (st == 0) null else stateOwner[st], provinces.getOrNull(id))
    }

    companion object {
        /** Load GameData parts + province index (using [cacheDir] when given). Blocking; run off the GL thread. */
        fun load(data: GameData, cacheDir: File?, date: GameDate = GameDate.START_1936): MapModel {
            val pm = ProvinceMapCache.loadOrBuild(data.root, data.provinces, cacheDir)
            return MapModel(data, pm, date)
        }
    }
}
