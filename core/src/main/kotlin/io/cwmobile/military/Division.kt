package io.cwmobile.military

import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameDate
import java.io.File

/**
 * A division on the map. [strength] and [organisation] are fractions 0..1 of the template maximum
 * (see [TemplateStats.maxStrength] / [TemplateStats.maxOrganisation]).
 */
class Division(
    val id: Int,
    var owner: String,
    var template: DivisionTemplate,
    var province: Int,
    var strength: Double,
    var organisation: Double,
    var name: String,
    val experienceFactor: Double,
    val equipmentFactor: Double,
    val officer: String?,
    val forcedVariants: List<ForcedVariant>,
) {
    /** The owner the division was created with (a reset puts it back; scripts such as a civil war can change [owner]). */
    @JvmField val startOwner: String = owner
    /** The template the division was created with (a reset puts it back). */
    @JvmField val startTemplate: DivisionTemplate = template
    /** True once the division was destroyed or disbanded (capitulation); it is no longer in any province stack. */
    var removed: Boolean = false
    /** Fractions the division was spawned with (used to reset a new game). */
    val startStrength: Double = strength
    /** Strength replenishment tops up to (the start strength for OOB divisions, 1.0 for divisions trained in game). */
    var fullStrength: Double = startStrength
    /** True for divisions trained during the game (they are not part of the start order of battle and vanish on a reset). */
    var created: Boolean = false
    /** Supply state (see [SupplySystem]): hours of carried supply left (starts at `SUPPLY_GRACE`), hours spent out of supply, current supply level 0..1. */
    @JvmField var supplyStock: Double = SupplyDefines.DEFAULT_GRACE
    @JvmField var oosHours: Double = 0.0
    @JvmField var supplyLevel: Double = 1.0
    /** Out-of-supply penalty 0..1 (ramps over `MAX_OUT_OF_SUPPLY_DAYS`) and the share of the supply shortage that hits combat once the carried supply is gone. */
    @JvmField var supplyPenalty: Double = 0.0
    @JvmField var supplyLack: Double = 0.0
    /**
     * Division experience 0..1 (it starts at the OOB's `start_experience_factor`). The level thresholds are `UNIT_EXP_LEVELS`; see [LandSystems].
     * It grows from combat hours and idle training and is lost when the template changes (`BATALION_CHANGED_EXPERIENCE_DROP`).
     */
    @JvmField var experience: Double = experienceFactor.coerceIn(0.0, 1.0)
    /** The equipment variants the division is made of (null until [LandSystems] fills it, then the country's best at the time). */
    @JvmField var loadout: Loadout? = null
    /** Cached [TemplateStats] with the key it was computed for (see [LandSystems.statsOf]). */
    @JvmField var statsCache: TemplateStats? = null
    @JvmField var statsKey: Long = Long.MIN_VALUE
    @JvmField var statsLoadout: Loadout? = null
    @JvmField var statsTemplate: DivisionTemplate? = null
    /** Casualties taken in battle since the game began (men), and combat hours fought (for the division panel). */
    @JvmField var casualties: Double = 0.0
    @JvmField var combatHours: Int = 0
    /** Dug-in levels (0 up to `UNIT_DIGIN_CAP`): grows by `UNIT_DIGIN_SPEED` a day while the division stands still, lost when it gets an order. */
    @JvmField var digIn: Double = 0.0
    /** Absolute hit points right now, given the template's stats. */
    fun hitPoints(stats: TemplateStats): Double = strength * stats.maxStrength
    override fun toString(): String = "Division#$id($owner '$name' ${template.name} @ $province)"
}

/** division_names_group lookups from common/units/names_divisions (numbered `ordered` names and `fallback_name`). */
class DivisionNames private constructor(private val groups: Map<String, Group>) {
    private class Group(val ordered: Map<Int, String>, val fallback: String?)

    fun name(group: String?, order: Int?): String? {
        val g = groups[group ?: return null] ?: return null
        if (order == null) return null
        val raw = g.ordered[order] ?: g.fallback ?: return null
        return raw.replace("%d", order.toString())
    }

    companion object {
        fun load(root: DataRoot): DivisionNames {
            val out = HashMap<String, Group>()
            for (f in root.listFiles("common/units/names_divisions", "txt")) {
                val doc = try { root.parse(f).root } catch (_: Throwable) { continue }
                for (n in doc.keyed()) {
                    val b = n.block ?: continue
                    val ordered = HashMap<Int, String>()
                    b.block("ordered")?.keyed()?.forEach { e ->
                        val k = e.key!!.toIntOrNull() ?: return@forEach
                        val v = e.scalar?.text ?: e.block?.items()?.firstOrNull() ?: return@forEach
                        ordered[k] = v
                    }
                    out[n.key!!] = Group(ordered, b.string("fallback_name"))
                }
            }
            return DivisionNames(out)
        }
    }
}

/**
 * Runtime military state: the divisions of every loaded country on a [ProvinceGraph].
 * Starting strength/organisation SIMPLIFICATION: organisation starts full; strength starts at
 * `start_equipment_factor` (1.0 when the file does not give one), because equipment fill is the only
 * starting-condition the OOB files state. The PC also fills equipment from the stockpile and may start divisions
 * at partial organisation; neither is modelled.
 */
class MilitaryWorld(val graph: ProvinceGraph, val battalions: Map<String, BattalionDef>, val equipment: Map<String, EquipmentStats>, val date: GameDate) {
    val calc = TemplateStatCalculator(battalions, equipment, date.year)
    private val all = ArrayList<Division>()
    private val byProvince = HashMap<Int, MutableList<Division>>()
    private val oobs = LinkedHashMap<String, OrderOfBattle>()
    private var nextId = 1
    /** The deep land systems (equipment variants, technologies, experience, doctrines, commanders, designer); null in tests that do not need them. */
    var land: LandSystems? = null
    private val statCache = HashMap<DivisionTemplate, TemplateStats>()
    private val needCache = HashMap<DivisionTemplate, Map<String, Int>>()
    /** Division names, kept for divisions trained in game. */
    var names: DivisionNames? = null
    /** Called after a division was added at run time (the order manager registers it). */
    var onSpawn: ((Division) -> Unit)? = null
    private var startNextId = -1

    val divisions: List<Division> get() = all
    fun oob(tag: String): OrderOfBattle? = oobs[tag]

    /** The order of battle of [tag]; a country that had none (a civil war tag, a country made by script) gets an empty one. */
    fun ensureOob(tag: String): OrderOfBattle = oobs.getOrPut(tag) { OrderOfBattle(tag, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList()) }
    fun divisionsOf(tag: String): List<Division> = all.filter { it.owner == tag && !it.removed }
    fun divisionsAt(province: Int): List<Division> = byProvince[province] ?: emptyList()

    fun statsOf(t: DivisionTemplate): TemplateStats = statCache.getOrPut(t) { calc.compute(t) }
    fun statsOf(d: Division): TemplateStats = land?.statsOf(d) ?: statsOf(d.template)

    /** Every order of battle (for resetting designer changes). */
    fun allOobs(): Collection<OrderOfBattle> = oobs.values

    /** Equipment a full division of [t] needs, by equipment archetype (the sum of the `need` of every battalion and company). */
    fun needsOf(t: DivisionTemplate): Map<String, Int> = needCache.getOrPut(t) {
        val m = HashMap<String, Int>()
        for (s in t.allSlots) battalions[s.unit]?.need?.forEach { (k, v) -> m.merge(k, v, Int::plus) }
        m
    }

    /** Days a division of [t] trains: the longest `training_time` of its battalions (common/units). */
    fun trainingDaysOf(t: DivisionTemplate): Double =
        Math.max(1.0, t.allSlots.maxOfOrNull { battalions[it.unit]?.trainingTime ?: 0.0 } ?: 0.0)

    /** Add a division trained in game: owner [tag], [tpl] at [province] with the given strength (fraction of full). Organisation starts full. */
    fun spawnNew(tag: String, tpl: DivisionTemplate, province: Int, strength: Double, id: Int? = null, name: String? = null, organisation: Double = 1.0, experienceFactor: Double = 0.0): Division {
        if (startNextId < 0) startNextId = nextId
        val grp = tpl.namesGroup
        var order = all.count { it.owner == tag && it.template.namesGroup == grp } + 1
        val taken = all.filter { it.owner == tag }.map { it.name }.toHashSet()
        var nm = name ?: (names?.name(grp, order) ?: "${tpl.name} #$order")
        // a name group whose fallback has no %d gives the same name for every number: after a few tries the template name and the number are used
        var tries = 0
        while (name == null && nm in taken) { order++; nm = (if (tries++ < 40) names?.name(grp, order) else null) ?: "${tpl.name} #$order" }
        val did = id ?: nextId++
        if (id != null) nextId = Math.max(nextId, id + 1)
        val d = Division(did, tag, tpl, province, strength, organisation, nm, experienceFactor, strength, null, emptyList())
        d.fullStrength = 1.0
        d.created = true
        all.add(d)
        byProvince.getOrPut(province) { ArrayList() }.add(d)
        version++
        onSpawn?.invoke(d)
        return d
    }

    /** Drop every division trained in game (a reset or a load puts the start order of battle back). */
    fun removeCreated() {
        if (all.none { it.created }) return
        for (d in all.filter { it.created }) byProvince[d.province]?.remove(d)
        all.removeAll { it.created }
        if (startNextId >= 0) nextId = startNextId
        version++
    }

    /** Divisions whose OOB location is not a land province of the graph (data problems; they are still spawned). */
    val invalidLocations: List<Division> get() = all.filter { !graph.isLand(it.province) }

    /** Add [oob]'s divisions for owner [tag]. [names] resolves ordered names; fall back to the template name. */
    fun spawn(tag: String, oob: OrderOfBattle, names: DivisionNames? = null) {
        oobs[tag] = oob
        val counter = HashMap<String, Int>()
        for (spec in oob.divisions) {
            val tpl = oob.template(spec.templateName) ?: continue
            val order = spec.nameOrder ?: run { val g = tpl.namesGroup ?: ""; val c = (counter[g] ?: 0) + 1; counter[g] = c; c }
            val name = spec.givenName ?: names?.name(tpl.namesGroup, order) ?: "${tpl.name} #$order"
            val eq = (spec.startEquipmentFactor ?: 1.0).coerceIn(0.0, 1.0)
            val d = Division(nextId++, tag, tpl, spec.location, eq, 1.0, name, spec.startExperienceFactor, eq, spec.officer, spec.forcedVariants)
            all.add(d)
            byProvince.getOrPut(d.province) { ArrayList() }.add(d)
        }
    }

    fun move(d: Division, province: Int) {
        byProvince[d.province]?.remove(d)
        d.province = province
        version++
        if (!d.removed) byProvince.getOrPut(province) { ArrayList() }.add(d)
    }

    /** Bumped when a division is removed or revived or its stack changes outside orders, so layers rebuild. */
    var version = 0

    /** Destroy [d]: it leaves its province stack for good (until a new game resets the world). */
    fun remove(d: Division) {
        if (d.removed) return
        d.removed = true
        byProvince[d.province]?.remove(d)
        version++
    }

    /** Back to the spawn state: alive, full organisation, spawn strength. The caller moves it to its start province. */
    fun revive(d: Division) {
        d.organisation = 1.0
        d.strength = d.startStrength
        if (d.removed) { d.removed = false; byProvince.getOrPut(d.province) { ArrayList() }.add(d) }
        version++
    }

    /** Map position of [d]: its index in the province stack picks a unitstacks slot. */
    fun position(d: Division): MapPoint {
        val idx = byProvince[d.province]?.indexOf(d)?.coerceAtLeast(0) ?: 0
        return graph.stackPosition(d.province, idx)
    }

    /** Everything [create] needs that does not depend on the province graph, so it can be loaded while the graph is built. */
    class Preloaded(val battalions: Map<String, BattalionDef>, val equipment: Map<String, EquipmentStats>, val names: DivisionNames, val oobs: List<Pair<String, OrderOfBattle?>>)

    companion object {
        /** Optional timing sink (the app logs it); set by the caller. */
        @Volatile var timing: ((String) -> Unit)? = null

        /**
         * Load unit definitions, division names and the OOBs of [tags] (all history/countries tags when null) at [date].
         * The OOB files are parsed in parallel; the unit definitions are loaded on a second thread while that runs.
         */
        fun preload(root: DataRoot, date: GameDate = GameDate.START_1936, tags: Collection<String>? = null, cacheDir: java.io.File? = null, landOnly: Boolean = false): Preloaded {
            val t0 = System.nanoTime()
            var defs: Triple<Map<String, BattalionDef>, Map<String, EquipmentStats>, DivisionNames>? = null
            val th = Thread({ defs = Triple(UnitDefs.loadBattalions(root), UnitDefs.loadEquipment(root), DivisionNames.load(root)) }, "cw-unit-defs")
            th.start()
            val cacheFile = if (cacheDir != null && tags == null && landOnly) File(cacheDir, "oob_land_v1.bin") else null
            val key = if (cacheFile != null) OobCache.fingerprint(root, date) else 0L
            var loaded: List<Pair<String, OrderOfBattle?>>? = cacheFile?.let { OobCache.read(it, key) }
            val fromCache = loaded != null
            if (loaded == null) {
                val list = (tags ?: io.cwmobile.data.CountryHistory.index(root).keys).toList()
                loaded = io.cwmobile.data.parallelMap(list) { t -> t to OobLoader.load(root, t, date, landOnly = landOnly) }
                if (cacheFile != null) try { OobCache.write(cacheFile, key, loaded) } catch (_: java.io.IOException) { /* best effort */ }
            }
            val t1 = System.nanoTime()
            th.join()
            timing?.invoke("preload: oob (${if (fromCache) "cache" else "parsed"}) ${(t1 - t0) / 1_000_000} ms, defs wait ${(System.nanoTime() - t1) / 1_000_000} ms")
            val d = defs!!
            return Preloaded(d.first, d.second, d.third, loaded!!)
        }

        /**
         * Spawn the preloaded divisions on [graph]. With [existing] (the countries that own land at [date]) the OOBs of other tags are skipped: history
         * files exist for tags that are not on the map at the start (the civil-war states of the USA, alternative countries...) and their units would
         * stand in somebody else's land.
         */
        fun create(graph: ProvinceGraph, pre: Preloaded, date: GameDate = GameDate.START_1936, existing: Collection<String>? = null): MilitaryWorld {
            val world = MilitaryWorld(graph, pre.battalions, pre.equipment, date)
            world.names = pre.names
            val ok = existing?.toHashSet()
            for ((t, o) in pre.oobs) if (o != null && (ok == null || t in ok)) world.spawn(t, o, pre.names)
            return world
        }

        /** Load the OOBs of [tags] (all history/countries tags when null) at [date] and spawn them. */
        fun create(root: DataRoot, graph: ProvinceGraph, date: GameDate = GameDate.START_1936, tags: Collection<String>? = null, existing: Collection<String>? = null): MilitaryWorld =
            create(graph, preload(root, date, tags), date, existing)
    }
}
