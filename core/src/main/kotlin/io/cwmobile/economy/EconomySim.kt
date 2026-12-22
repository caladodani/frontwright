package io.cwmobile.economy

import io.cwmobile.data.CountryOob
import io.cwmobile.data.EquipmentDef
import io.cwmobile.data.GameData
import io.cwmobile.data.GameDate
import io.cwmobile.data.TechDef
import io.cwmobile.data.dated
import io.cwmobile.data.Techs
import io.cwmobile.military.DivisionTemplate
import io.cwmobile.military.Logistics
import io.cwmobile.military.MilitaryWorld

/** Static, immutable start facts of a country's economy at the scenario date (parsed once, off the render thread). */
class StartEco(
    val tag: String,
    val lines: List<io.cwmobile.data.ProductionLineDef>,
    val stock: Map<String, Int>,
    val researched: Set<String>,
    val slots: Int,
    val conscription: Double,
    val consumer: Double,
)

/**
 * The economy of every country, run once a game day. Rules come from the user's data where a value exists (see [EconomyDefs]); every
 * simplification is listed here and in the README. None of this is claimed to be the PC rule unless it says it uses a game value.
 *
 *  - Production: a line has N military factories; each makes `POWERED_FACTORY_SPEED_MIL x efficiency` IC a day (energy is not modelled).
 *    Units come out when the accumulated IC reaches the equipment's `build_cost_ic`; they go to the national stockpile. Efficiency starts at
 *    `BASE_FACTORY_START_EFFICIENCY_FACTOR`, blends toward it when factories are added, and grows toward `BASE_FACTORY_MAX_EFFICIENCY_FACTOR`
 *    by `BASE_FACTORY_EFFICIENCY_GAIN` x [EconomyDefs.EFFICIENCY_GROWTH_SCALE] x (cap - eff)/cap points a day (this growth curve is the engine's,
 *    not the PC curve). Missing resources (owned states' production only, no trade) slow a line down, never below [EconomyDefs.MIN_RESOURCE_FACTOR].
 *    No factory output modifiers, no energy, no licences, no dockyard (naval) lines.
 *  - Manpower: pool += population x conscription law x `POPULATION_YEARLY_GROWTH_BASE` / 365 a day. Population is the sum of `manpower` of the
 *    states the country owns. The start pool is recruitable population minus the manpower in the field (floored at a share of it).
 *  - Research: each slot gives 1 research point a day; a technology costs `research_cost x BASE_TECH_COST x (1 + years ahead x BASE_YEAR_AHEAD_PENALTY_FACTOR)`.
 *    An empty slot saves up to `BASE_RESEARCH_POINTS_SAVED`. Completing a technology unlocks its equipment and buildings; modifiers and bonuses are not applied.
 *  - Construction: civilian factories not taken by consumer goods work on the queue (up to `MAX_CIV_FACTORIES_PER_LINE` each) at `POWERED_FACTORY_SPEED` IC a day.
 *    A level costs the building's `base_cost`; no infrastructure discount. Shared buildings need a free state slot (`local_building_slots` of the state category).
 *  - Training: a division takes the longest `training_time` of its battalions, costs the template's manpower at once, and takes its equipment from the
 *    stockpile when it deploys (once at least [EconomyDefs.MIN_DEPLOY_FILL] of the equipment is there).
 *  - Replenishment is [draw]: equipment (newest variant first) and manpower for the divisions of the war simulation.
 *  - AI countries run the same rules with the default priorities of [EconomyAi].
 */
class EconomySim(
    val data: GameData,
    val defs: EconomyDefs,
    /** Live state -> owner map (the map model's). */
    private val owners: () -> Map<Int, String?>,
    /** Changes whenever an owner changed. */
    private val ownerStamp: () -> Int,
    val scenario: GameDate,
) : Logistics {
    val countries = LinkedHashMap<String, CountryEco>()
    private val starts = HashMap<String, StartEco>()
    var playerTag: String = ""
    var world: MilitaryWorld? = null
    /** Where a division of [tag] may deploy: true when the province is land that [tag] controls. */
    var canDeploy: (String, Int) -> Boolean = { _, _ -> true }
    /** A province of [tag] to deploy to when the chosen one is not usable (its capital if it holds it). */
    var homeProvince: (String) -> Int? = { null }
    /** News for the player (research done, division deployed, project finished). */
    var onNews: ((String, String) -> Unit)? = null
    var logger: ((String) -> Unit)? = null
    var ready = false
        private set
    /** Bumped when anything a panel shows changed. */
    var version = 0
        private set
    val ai = EconomyAi(this)

    companion object {
        /** Efficiency points a day a line loses per unit of `PRODUCTION_RESOURCE_LACK_PENALTY` while it lacks a resource (the factor 10 is this engine's choice). */
        const val LACK_EFFICIENCY_POINTS = 10.0
    }

    /** Numeric modifiers of a country (ideas, dynamic modifiers, decisions) supplied by the script world; empty when none. */
    var modifiers: (String) -> Map<String, Double> = { emptyMap() }
    /** Research speed bonus (0.5 = +50%) a technology bonus gives [techId] for [tag]; claiming it uses one of its uses. */
    var techBoost: ((String, TechDef) -> Double)? = null
    /** Called after [reset] and [restore] (the script world re-applies laws and ideas to the fresh economy). */
    var onReset: (() -> Unit)? = null
    /** Extra shared building slots per state granted by effects. */
    val extraSlots = HashMap<Int, Int>()

    // ---- hooks for the occupation, trade and lend-lease systems (set by the game screen; tests set what they need)
    /** The number rules of the new systems (NResistance, NMarket, buildings). */
    val rules = EcoRules(data.root)
    /** Owners and controllers of the map (null: no occupation is simulated). */
    var territory: io.cwmobile.military.Territory? = null
    var wars: io.cwmobile.military.WarBook? = null
    /** Changes whenever the control of a province changed. */
    var controlStamp: () -> Int = { 0 }
    /** Stability (0..1) of a country, from the script world. */
    var stability: (String) -> Double = { 0.5 }
    /** Evaluates a `visible` / `available` script of an occupation law for (occupier, occupied); true without a script world. */
    var lawTrigger: (String, io.cwmobile.script.Block, String) -> Boolean = { _, _, _ -> true }
    fun lawVisible(tag: String, b: io.cwmobile.script.Block?, occupied: String) = b == null || lawTrigger(tag, b, occupied)
    /** True when [a] and [b] share a faction; ideology group id (democratic, fascism, communism, neutrality) of a country; true when the first is a subject of the second. */
    var sameFactionHook: (String, String) -> Boolean = { _, _ -> false }
    var ideologyHook: (String) -> String? = { null }
    var subjectHook: (String, String) -> Boolean = { _, _ -> false }
    fun sameFaction(a: String, b: String) = a == b || sameFactionHook(a, b)
    fun ideologyOf(t: String) = ideologyHook(t)
    fun isSubjectOf(sub: String, over: String) = subjectHook(sub, over)
    /** True when two countries share a land border (trade and lend-lease then need no convoys). */
    var landAdjacentHook: (String, String) -> Boolean = { _, _ -> false }
    fun landAdjacent(a: String, b: String) = landAdjacentHook(a, b)
    /** Convoys of a country that can carry trade (count x efficiency). */
    var convoys: (String) -> Double = { 0.0 }
    /** A state was newly occupied (news for the player). */
    var onOccupied: ((Int, String, String) -> Unit)? = null
    fun atWarWith(a: String, b: String) = wars?.atWar(a, b) == true

    val damage = BuildingDamage(this)
    val occupation = OccupationSim(this)
    val trade = TradeBook(this)
    val lend = LendLease(this)
    private var aggDirty = false
    /** Mark the territory aggregates stale (damage, occupation numbers or laws changed). */
    fun touchAgg() { aggDirty = true }
    fun currentOwners(): Map<Int, String?> = owners()

    /** Supply multiplier of a province from the occupation of its state (resistance 75 cuts `local_supplies_for_controller`). */
    fun supplyFactor(province: Int): Double {
        val st = stateOfProvince[province] ?: return 1.0
        val o = occupation.stateOf(st) ?: return 1.0
        return Math.max(0.1, 1.0 + o.mod("local_supplies_for_controller"))
    }

    /** Connect the supply system to infrastructure and resistance (see [io.cwmobile.military.SupplySystem.infra]). */
    fun linkSupply(sp: io.cwmobile.military.SupplySystem) {
        sp.infra = { p -> infraOfProvince(p) }
        sp.localSupply = { p -> supplyFactor(p) }
        sp.salt = { damage.version * 7 + occupation.version * 3 + buildStamp }
    }

    private var nextJobId = 1
    var day = 0
        private set
    private var date: GameDate = scenario

    // building levels added by construction, on top of the start data
    private val stateAdds = HashMap<Int, HashMap<String, Int>>()
    private val provinceAdds = HashMap<Int, HashMap<String, Int>>()
    private val baseCache = HashMap<Int, Map<String, Int>>()
    private var buildStamp = 0

    // cost accounting
    var tickNanos = 0L; private set
    var ticks = 0; private set
    var maxTickNanos = 0L; private set
    /** Time of the parts of the daily tick (trade resolution, the country loop, occupation and lend-lease, the monthly AI trade), summed over all ticks, for the log. */
    private var phaseTrade = 0L; private var phaseCountries = 0L; private var phaseOccupation = 0L; private var phaseAiMonthly = 0L

    // ------------------------------------------------------------ start data

    /** Parse the start data of every country that owns land (worker thread). */
    fun loadStarts(tags: Collection<String>) {
        val list = tags.toList()
        val loaded = io.cwmobile.data.parallelMap(list) { t -> loadStart(t) }
        for (s in loaded) if (s != null) starts[s.tag] = s
    }

    private fun loadStart(tag: String): StartEco? {
        val cs = data.countryStart(tag, scenario) ?: return null
        val oob: CountryOob? = try { io.cwmobile.data.Military.loadOob(data.root, tag, scenario.year) } catch (_: Throwable) { null }
        val stock = LinkedHashMap<String, Int>()
        oob?.stockpile?.forEach { (k, v) -> stock.merge(k, v, Int::plus) }
        fun take(b: io.cwmobile.script.Block) {
            for (e in b.blocks("add_equipment_to_stockpile")) {
                val t = e.string("type") ?: continue
                stock.merge(t, e.int("amount") ?: 0, Int::plus)
            }
        }
        take(cs.raw)
        for ((d, b) in cs.raw.dated()) { if (d > scenario) break; take(b) }
        val (cons, consumer) = defs.lawsOf(tag, scenario)
        return StartEco(tag, oob?.production ?: emptyList(), stock, Techs.researched(cs, scenario), cs.researchSlots ?: defs.baseResearchSlots, cons, consumer)
    }

    fun hasStart(tag: String) = starts.containsKey(tag)

    /** Countries with start data. */
    fun startTags(): Set<String> = starts.keys

    /** Put every country back to the scenario start (a new game or the first step of a load). */
    fun reset(w: MilitaryWorld?) {
        stepAt = -1; stepDate = null; stepCountries = emptyList()
        world = w
        countries.clear(); stateAdds.clear(); provinceAdds.clear(); nextJobId = 1; day = 0; buildStamp++; ai.reset()
        damage.clear(); occupation.clear(); trade.clear(); lend.clear()
        w?.removeCreated()
        aggStamp = -1
        ensureAgg()
        for ((tag, s) in starts) {
            val a = agg[tag] ?: continue
            if (a.states.isEmpty()) continue
            countries[tag] = newEco(s, a)
        }
        ready = true
        extraSlots.clear()
        version++
        onReset?.invoke()
    }

    private fun newEco(s: StartEco, a: Agg): CountryEco {
        val e = CountryEco(s.tag)
        for ((k, v) in s.stock) e.stock[k] = v.toDouble()
        for (l in s.lines) {
            val def = defs.equipment[l.equipment] ?: continue
            // plane equipment of the old files is replaced by the country's aircraft designs (see EconomyDefs.hideEquipment)
            val id = if (defs.hideEquipment(def)) defs.mapStartEquipment(s.tag, def, s.researched) ?: continue else l.equipment
            e.lines.add(ProdLine(e.nextLineId++, id, l.factories, l.progress.coerceIn(0.0, 0.999), l.efficiency))
        }
        e.researched = HashSet(s.researched)
        repeat(s.slots.coerceIn(1, 8)) { e.slots.add(ResearchSlot()) }
        e.conscription = s.conscription; e.consumerShare = s.consumer
        applyAgg(e, a)
        val recruitable = a.pop * e.conscription
        var fielded = 0.0
        world?.let { w -> for (d in w.divisions) if (d.owner == s.tag && !d.removed) fielded += d.strength * w.statsOf(d).manpower }
        e.manpower = Math.max(recruitable - fielded, recruitable * EconomyDefs.MIN_START_POOL_SHARE)
        return e
    }

    // ------------------------------------------------------------ territory aggregates

    class Agg {
        var civ = 0; var mil = 0; var dock = 0
        var civD = 0.0; var milD = 0.0; var dockD = 0.0
        var pop = 0.0
        val res = HashMap<String, Double>()
        val states = ArrayList<Int>()
    }

    private val agg = HashMap<String, Agg>()
    private var aggStamp = -1
    private var aggBuildStamp = -1

    private fun baseBuildings(id: Int): Map<String, Int> = baseCache.getOrPut(id) { data.states[id]?.at(scenario)?.buildings ?: emptyMap() }

    /** Level of [building] in [state] now (start data plus finished construction). */
    fun level(state: Int, building: String): Int = (baseBuildings(state)[building] ?: 0) + (stateAdds[state]?.get(building) ?: 0)

    /** Working levels of [building] in [state]: the levels minus the damaged part. */
    fun effLevel(state: Int, building: String): Double = Math.max(0.0, level(state, building) - damage.of(state, building))

    /** Infrastructure level that counts for supply, resources and construction cost (damaged levels do not count). */
    fun infraOfState(state: Int): Double = effLevel(state, "infrastructure")
    fun infraOfProvince(province: Int): Double = stateOfProvince[province]?.let { infraOfState(it) } ?: 0.0

    fun provinceLevel(province: Int, building: String): Int = provinceAdds[province]?.get(building) ?: 0

    private val baseProvinceCache = HashMap<Int, Map<Int, Map<String, Int>>>()
    private val stateOfProvince: Map<Int, Int> by lazy { HashMap<Int, Int>().also { m -> for (s in data.states.values) for (p in s.provinces) m[p] = s.id } }

    /**
     * Land fort level of [province]: the `bunker` level of the state history at the scenario date plus finished bunker construction there
     * (`land_fort = 1` in common/buildings, `bunker` is the building). The fort level is capped by the terrain `buildings_max_level` in the game; the cap applies only to construction here.
     */
    fun fortLevel(province: Int): Int {
        val st = stateOfProvince[province] ?: return provinceLevel(province, "bunker")
        val base = baseProvinceCache.getOrPut(st) { data.states[st]?.at(scenario)?.provinceBuildings ?: emptyMap() }
        return (base[province]?.get("bunker") ?: 0) + provinceLevel(province, "bunker")
    }

    private fun ensureAgg() {
        val st = ownerStamp() * 31 + controlStamp()
        if (st == aggStamp && aggBuildStamp == buildStamp && !aggDirty) return
        aggStamp = st; aggBuildStamp = buildStamp; aggDirty = false
        occupation.refresh(st)
        agg.clear()
        val own = owners()
        for ((id, o) in own) {
            if (o == null) continue
            val s = data.states[id] ?: continue
            val oa = agg.getOrPut(o) { Agg() }
            oa.states.add(id)
            // who gets the output: the controller when it is not the owner (an occupation); an occupier gets a share, shaped by its law and the compliance
            val c = occupation.controllerOf(id) ?: o
            val occ = occupation.stateOf(id)
            val a = if (c != o) agg.getOrPut(c) { Agg() } else oa
            val share = if (occ != null && c != o) EcoRules.OCCUPIED_BASE_YIELD else 1.0
            val lf = 1.0 + (occ?.mod("local_factories") ?: 0.0)
            val lr = 1.0 + (occ?.mod("local_resources") ?: 0.0)
            a.civD += effLevel(id, "industrial_complex") * share * lf
            a.milD += effLevel(id, "arms_factory") * share * lf
            a.dockD += effLevel(id, "dockyard") * share * lf
            a.pop += s.manpower * (if (occ != null) occ.manpowerShare else 1.0)
            val resMult = (1.0 + rules.infraResourceBonus * effLevel(id, "infrastructure")) * share * lr
            for ((k, v) in s.resources) a.res.merge(k, v * resMult, Double::plus)
        }
        for (a in agg.values) { a.civ = Math.round(a.civD).toInt(); a.mil = Math.round(a.milD).toInt(); a.dock = Math.round(a.dockD).toInt() }
    }

    fun aggOf(tag: String): Agg? { ensureAgg(); return agg[tag] }
    fun eco(tag: String): CountryEco? = countries[tag]
    /** Mark the economy changed (a panel edited something directly). */
    fun touch() { version++ }
    fun date() = date

    /** Share of the imports that still arrive (1.0 = all): convoy losses lower it. Set by the navy layer; null in tests. */
    var importFactor: ((String) -> Double)? = null

    /** Called at the end of every daily tick (the land systems hang their own daily work on it). */
    var onDay: ((GameDate) -> Unit)? = null
    /** Strategy data for the AI countries' production, research and construction (set by the script world; null = plain defaults). */
    var aiHints: AiEconomyHints? = null

    // ------------------------------------------------------------ the daily tick

    /** Run one game day for every country. */
    fun dailyTick(d: GameDate) {
        dailyBegin(d)
        while (dailyStep(Long.MAX_VALUE)) { }
    }

    private var stepAt = -1
    private var stepDate: GameDate? = null
    private var stepT0 = 0L
    private var stepCountries: List<CountryEco> = emptyList()
    private var stepCursor = 0

    /** Start a day that [dailyStep] runs in slices (a day in progress is finished first). */
    fun dailyBegin(d: GameDate) {
        while (stepAt >= 0) dailyStep(Long.MAX_VALUE)
        if (legacyRemapPending) { legacyRemapPending = false; remapLegacyLines() }
        if (!ready) return
        stepDate = d; stepAt = 0; stepT0 = System.nanoTime()
    }

    /** True while a day is in progress. */
    val dayInProgress: Boolean get() = stepAt >= 0

    /**
     * Run parts of the day in progress until [budgetNanos] is used (a part is not cut: the countries are the fine grain). Returns true when parts are left.
     */
    fun dailyStep(budgetNanos: Long): Boolean {
        val d = stepDate ?: return false
        val t0 = System.nanoTime()
        while (stepAt >= 0) {
            when (stepAt) {
                0 -> {
                    date = d
                    day++
                    occupation.hold = false
                    val pa = System.nanoTime()
                    ensureAgg()
                    io.cwmobile.Perf.slow("eco.agg", pa)
                    val pd = System.nanoTime()
                    for (eco in countries.values) {
                        val a = agg[eco.tag]
                        if (a == null || a.states.isEmpty()) continue
                        applyAgg(eco, a)
                        computeDemand(eco)
                    }
                    io.cwmobile.Perf.slow("eco.demand", pd)
                    stepAt = 1
                }
                1 -> {
                    val tT = System.nanoTime()
                    trade.resolve()
                    io.cwmobile.Perf.slow("eco.trade", tT)
                    phaseTrade += System.nanoTime() - tT
                    stepCountries = countries.values.toList(); stepCursor = 0
                    stepAt = 2
                }
                2 -> {
                    val tC = System.nanoTime()
                    while (stepCursor < stepCountries.size) {
                        val eco = stepCountries[stepCursor++]
                        val a = agg[eco.tag]
                        if (a == null || a.states.isEmpty()) continue
                        val q0 = System.nanoTime()
                        manpowerDay(eco, a)
                        production(eco)
                        research(eco)
                        eco.repairFactories = damage.repair(eco)
                        construction(eco, a)
                        training(eco)
                        val q1 = System.nanoTime()
                        if (eco.tag != playerTag) ai.daily(eco, a, day)
                        io.cwmobile.Perf.slow("eco.ai", q1); io.cwmobile.Perf.slow("eco.country", q0)
                        if (System.nanoTime() - t0 > budgetNanos) break
                    }
                    phaseCountries += System.nanoTime() - tC
                    if (stepCursor >= stepCountries.size) { stepCountries = emptyList(); stepAt = 3 }
                }
                3 -> {
                    val tO = System.nanoTime()
                    occupation.daily(day)
                    io.cwmobile.Perf.slow("eco.occupation", tO)
                    phaseOccupation += System.nanoTime() - tO
                    stepAt = 4
                }
                4 -> {
                    val tL = System.nanoTime()
                    lend.daily()
                    io.cwmobile.Perf.slow("eco.lend", tL)
                    stepAt = 5
                }
                5 -> {
                    val tA = System.nanoTime()
                    trade.aiMonthly(day); lend.aiMonthly(day)
                    if (day % 30 == 0) occupation.aiChooseLaws(day, playerTag)
                    phaseAiMonthly += System.nanoTime() - tA
                    io.cwmobile.Perf.slow("eco.monthly", tA)
                    stepAt = 6
                }
                else -> {
                    val dt = System.nanoTime() - stepT0
                    tickNanos += dt; ticks++; if (dt > maxTickNanos) maxTickNanos = dt
                    version++
                    stepAt = -1; stepDate = null
                    val tD = System.nanoTime()
                    onDay?.invoke(d)
                    io.cwmobile.Perf.slow("eco.onDay", tD)
                    if (ticks % 10 == 0) countries[playerTag]?.let { p ->
                        logger?.invoke("eco: $playerTag pool ${p.manpower.toInt()}, stock ${p.stock.values.sum().toInt()} units, reinforcements took ${p.drawnEquipment.toInt()} equipment and ${p.drawnManpower.toInt()} men, ${p.lines.size} lines, ${p.builds.size} builds, ${p.training.size} training, research ${p.slots.count { it.tech != null }}/${p.slots.size}, ${p.researched.size} techs")
                    }
                    if (ticks % 10 == 0) logger?.invoke("eco: ${countries.size} countries, ${String.format("%.2f", tickNanos / 1e6 / ticks)} ms avg per day, ${String.format("%.2f", maxTickNanos / 1e6)} ms max (per day: trade ${String.format("%.2f", phaseTrade / 1e6 / ticks)}, countries ${String.format("%.2f", phaseCountries / 1e6 / ticks)}, occupation ${String.format("%.2f", phaseOccupation / 1e6 / ticks)}, monthly AI ${String.format("%.2f", phaseAiMonthly / 1e6 / ticks)} ms)")
                }
            }
            if (stepAt >= 0 && System.nanoTime() - t0 > budgetNanos) return true
        }
        return false
    }

    private fun applyAgg(eco: CountryEco, a: Agg) {
        eco.civ = a.civ; eco.mil = a.mil; eco.dock = a.dock; eco.population = a.pop; eco.states = a.states.size; eco.resources = a.res
        val total = a.civ + a.mil + a.dock
        eco.consumerFactories = Math.min(a.civ, Math.max(defs.minConsumerFactories, Math.round(total * Math.max(eco.consumerShare, defs.consumerFactoriesMinShare)).toInt()))
        eco.civFree = Math.max(0, eco.civ - eco.consumerFactories)
    }

    private fun manpowerDay(e: CountryEco, a: Agg) {
        val gain = a.pop * e.conscription * defs.populationGrowth / 365.0
        e.manpower += gain
        e.lastManpowerGain = gain
    }

    // ------------------------------------------------------------ production

    /** Resource units a day the production lines of [e] burn at today's efficiency. */
    private fun computeDemand(e: CountryEco) {
        val demand = HashMap<String, Double>()
        val speed = defs.milFactorySpeed
        for (l in e.lines) {
            if (l.factories <= 0) continue
            val eq = defs.equipment[l.equipment] ?: continue
            val upd = l.factories * speed * (l.efficiency / 100.0) / eq.buildCostIc
            for ((r, amt) in eq.resources) demand.merge(r, amt * upd, Double::plus)
        }
        e.resourceUse = demand
        e.importShare = importFactor?.invoke(e.tag) ?: 1.0
    }

    private fun production(e: CountryEco) {
        // factories lost to enemy hands: take them from the lowest priority lines
        var over = e.used() - e.mil
        if (over > 0) for (l in e.lines.asReversed()) { val t = Math.min(over, l.factories); l.factories -= t; over -= t; if (over <= 0) break }
        if (e.lines.isEmpty()) { e.resourceUse = emptyMap(); e.deficit = emptyMap(); e.worstResourceFactor = 1.0; return }
        val speed = defs.milFactorySpeed
        val capEff = defs.maxEfficiency
        // resource demand against what the owned states produce, plus what trade brings in and minus what it sells
        computeDemand(e)
        val demand = e.resourceUse
        val factor = HashMap<String, Double>()
        val def = HashMap<String, Double>()
        for ((r, dmd) in demand) {
            val have = (e.resources[r] ?: 0.0) + (e.imports[r] ?: 0.0) - (e.exports[r] ?: 0.0)
            factor[r] = if (dmd <= 1e-9) 1.0 else Math.min(1.0, Math.max(0.0, have) / dmd)
            if (dmd - have > 1e-6) def[r] = dmd - have
        }
        e.deficit = def
        var worst = 1.0
        val outputMult = 1.0 + (modifiers(e.tag)["industrial_capacity_factory"] ?: 0.0)
        for (l in e.lines) {
            val eq = defs.equipment[l.equipment]
            if (eq == null || l.factories <= 0) {
                l.perDay = 0.0
                if (l.factories <= 0) l.efficiency = Math.max(0.0, l.efficiency - defs.efficiencyLossUnused)
                continue
            }
            var rf = 1.0
            for (r in eq.resources.keys) rf = Math.min(rf, factor[r] ?: 1.0)
            // Imports, combined rule: real trade deals (Trade.kt, e.imports/e.exports) are already in `have` above and hold their own convoys
            // (their cost is taken when the deal is made). The MIN_RESOURCE_FACTOR floor stays the stand-in for the unmodelled rest of the
            // world's trade: land trade (LAND_IMPORT_SHARE) is always there, the sea part follows the convoy efficiency ([importFactor], navy layer).
            // So: rf = own + (max(own, floor) - own) x importFactor, where own already counts bought and sold resources.
            val own = rf
            rf = Math.max(EconomyDefs.MIN_RESOURCE_FACTOR, rf)
            rf = own + (rf - own) * (importFactor?.invoke(e.tag) ?: 1.0)
            l.resourceFactor = rf
            if (rf < worst) worst = rf
            val ic = l.factories * speed * (l.efficiency / 100.0) * rf * outputMult
            l.progress += ic / eq.buildCostIc
            val whole = Math.floor(l.progress)
            if (whole > 0) { l.progress -= whole; e.stock.merge(l.equipment, whole, Double::plus) }
            l.made += ic / eq.buildCostIc
            l.perDay = ic / eq.buildCostIc
            if (rf < 0.999) {
                // missing resources cost efficiency: PRODUCTION_RESOURCE_LACK_PENALTY per lacking share (the factor 10 points is this engine's), no growth meanwhile
                l.efficiency = Math.max(defs.startEfficiency, l.efficiency - Math.abs(defs.lackPenalty) * LACK_EFFICIENCY_POINTS * (1.0 - rf))
            } else if (l.efficiency < capEff) l.efficiency = Math.min(capEff, l.efficiency + defs.efficiencyGain * EconomyDefs.EFFICIENCY_GROWTH_SCALE * (capEff - l.efficiency) / capEff)
        }
        e.worstResourceFactor = worst
    }

    /** AI hook for aircraft: picks designs and gives air production lines their factories (set by the navy and air layer). Called before the land planning. */
    var airPlanner: ((CountryEco) -> Unit)? = null

    @Volatile private var legacyRemapPending = false

    /** Ask for [remapLegacyLines] at the next daily tick (the navy and air layer is built on another thread; the lines belong to the game thread). */
    fun requestLegacyRemap() { legacyRemapPending = true }

    /** Replace the start lines of hidden legacy plane equipment by designs (the navy and air layer calls this once its designs exist). */
    fun remapLegacyLines() {
        for (e in countries.values) {
            val s = starts[e.tag]
            for (l in e.lines.toList()) {
                val def = defs.equipment[l.equipment] ?: continue
                if (!defs.hideEquipment(def)) continue
                val id = defs.mapStartEquipment(e.tag, def, e.researched)
                if (id == null) { e.lines.remove(l); continue }
                val keep = e.lines.firstOrNull { it.equipment == id && it !== l }
                if (keep != null) { keep.factories += l.factories; e.lines.remove(l) } else { l.equipment = id; l.progress = 0.0 }
            }
            @Suppress("UNUSED_VARIABLE") val u = s
        }
        version++
    }

    /** Equipment [tag] may build now. */
    fun availableEquipment(tag: String): List<EquipmentDef> {
        val e = countries[tag] ?: return emptyList()
        return defs.available(e.researched, date) + defs.runtimeDesigns(tag)
    }

    fun freeFactories(e: CountryEco) = Math.max(0, e.mil - e.used())

    /** Add a new line for [equipment] with [factories] factories (at least 1). Returns the line or null with [lastError] set. */
    fun addLine(tag: String, equipment: String, factories: Int = 1): ProdLine? {
        val e = countries[tag] ?: return fail("no economy for $tag")
        val def = defs.equipment[equipment] ?: return fail("unknown equipment")
        if (!defs.producible(def)) return fail("cannot be built")
        if (availableEquipment(tag).none { it.id == equipment }) return fail("not researched")
        val n = Math.min(factories, freeFactories(e))
        if (n <= 0) return fail("no free military factory")
        val l = ProdLine(e.nextLineId++, equipment, n, 0.0, defs.startEfficiency)
        e.lines.add(l)
        version++
        return l
    }

    var lastError: String = ""
        private set
    private fun <T> fail(msg: String): T? { lastError = msg; return null }

    /** Change the factories of a line by [delta] (positive takes free factories, negative gives them back). Returns the change made. */
    fun changeFactories(tag: String, lineId: Int, delta: Int): Int {
        val e = countries[tag] ?: return 0
        val l = e.lines.firstOrNull { it.id == lineId } ?: return 0
        var d = delta
        if (d > 0) d = Math.min(d, Math.min(freeFactories(e), defs.maxMilFactoriesPerLine - l.factories))
        else d = -Math.min(-d, l.factories)
        if (d == 0) return 0
        if (d > 0) l.efficiency = (l.efficiency * l.factories + defs.startEfficiency * d) / (l.factories + d)
        l.factories += d
        version++
        return d
    }

    fun removeLine(tag: String, lineId: Int): Boolean {
        val e = countries[tag] ?: return false
        val ok = e.lines.removeAll { it.id == lineId }
        if (ok) version++
        return ok
    }

    // ------------------------------------------------------------ research

    fun techOf(id: String): TechDef? = data.techs[id]

    /** Can [tag] start researching [techId]: not done, not under way, prerequisites known. */
    fun canResearch(tag: String, techId: String): Boolean {
        val e = countries[tag] ?: return false
        val t = data.techs[techId] ?: return false
        if (techId in e.researched || e.slots.any { it.tech == techId }) return false
        val parentsOk = t.parents.isEmpty() || t.parents.any { it in e.researched }
        return parentsOk && t.dependencies.all { it in e.researched }
    }

    /** Start [techId] in a free slot. Returns the slot index or -1 ([lastError] says why). */
    fun startResearch(tag: String, techId: String): Int {
        val e = countries[tag] ?: run { lastError = "no economy"; return -1 }
        if (!canResearch(tag, techId)) { lastError = "not available"; return -1 }
        val i = e.slots.indexOfFirst { it.tech == null }
        if (i < 0) { lastError = "no free research slot"; return -1 }
        val s = e.slots[i]
        s.tech = techId; s.progress = s.saved; s.saved = 0.0
        s.boost = data.techs[techId]?.let { td -> techBoost?.invoke(tag, td) } ?: 0.0
        version++
        return i
    }

    fun cancelResearch(tag: String, slot: Int) {
        val s = countries[tag]?.slots?.getOrNull(slot) ?: return
        // progress is kept as saved points (up to the cap), like an empty slot
        s.saved = Math.min(defs.researchSaved, s.progress); s.tech = null; s.progress = 0.0; s.boost = 0.0
        version++
    }

    fun slotOf(tag: String, techId: String): Int = countries[tag]?.slots?.indexOfFirst { it.tech == techId } ?: -1

    fun techCost(techId: String): Double = data.techs[techId]?.let { defs.techCost(it, date) } ?: 0.0

    private fun research(e: CountryEco) {
        val speed = 1.0 + (modifiers(e.tag)["research_speed_factor"] ?: 0.0)
        for (s in e.slots) {
            val id = s.tech
            if (id == null) { s.saved = Math.min(defs.researchSaved, s.saved + 1.0); continue }
            val t = data.techs[id]
            if (t == null) { s.tech = null; continue }
            s.progress += speed * (1.0 + s.boost)
            if (s.progress >= defs.techCost(t, date)) {
                e.researched.add(id)
                s.tech = null; s.progress = 0.0; s.boost = 0.0
                if (e.tag == playerTag) onNews?.invoke(e.tag, "Research completed: ${data.localisation.display(id)}")
                version++
            }
        }
    }

    // ------------------------------------------------------------ construction

    /** Slots of [state] for shared buildings. */
    fun slotsOf(state: Int): Int = Math.min(rules.maxSharedSlots, (data.buildingDefs.categorySlots[data.states[state]?.category ?: ""] ?: 0) + (extraSlots[state] ?: 0))  // MAX_SHARED_SLOTS caps them

    fun slotsUsed(state: Int): Int {
        var n = 0
        for (d in data.buildingDefs.buildings.values) if (d.sharesSlots && !d.provincial) n += level(state, d.id)
        return n
    }

    fun slotsQueued(e: CountryEco, state: Int): Int = e.builds.count { it.state == state && data.buildingDefs.buildings[it.building]?.sharesSlots == true }

    fun freeSlots(e: CountryEco, state: Int) = Math.max(0, slotsOf(state) - slotsUsed(state) - slotsQueued(e, state))

    /** Can [tag] build [building] now (technology gate). */
    fun buildingAvailable(tag: String, building: String): Boolean {
        val e = countries[tag] ?: return false
        val techs = gatedBy[building]
        return techs == null || techs.any { it in e.researched }
    }

    private val gatedBy: Map<String, List<String>> by lazy {
        val m = HashMap<String, MutableList<String>>()
        for (t in data.techs.values) for (b in t.enablesBuildings) m.getOrPut(b) { ArrayList() }.add(t.id)
        m
    }

    /** Buildings the construction panel offers: buildable, not special, unlocked. */
    fun buildable(tag: String): List<io.cwmobile.data.BuildingDef> =
        data.buildingDefs.buildings.values.filter { d ->
            d.baseCost > 0 && !d.onlyIfExists && !d.notBuildable && d.group == null && !d.id.endsWith("_spawn") && buildingAvailable(tag, d.id)
        }

    /** Queue one level of [building] in [state] (for provincial buildings in [province]). Returns the job or null with [lastError]. */
    fun startBuild(tag: String, state: Int, building: String, province: Int = 0): BuildJob? {
        val e = countries[tag] ?: return fail("no economy")
        val def = data.buildingDefs.buildings[building] ?: return fail("unknown building")
        if (!buildingAvailable(tag, building)) return fail("not researched")
        if (owners()[state] != tag) return fail("not your state")
        val st = data.states[state] ?: return fail("unknown state")
        if (def.provincial) {
            if (province !in st.provinces) return fail("province not in the state")
            val max = if (def.maxLevel > 0) def.maxLevel else 10
            if (provinceLevel(province, building) + e.builds.count { it.province == province && it.building == building } >= max) return fail("at its maximum level")
        } else {
            val max = if (def.maxLevel > 0) def.maxLevel else 20
            if (level(state, building) + e.builds.count { it.state == state && it.building == building } >= max) return fail("at its maximum level")
            if (def.sharesSlots && freeSlots(e, state) <= 0) return fail("no free building slot")
        }
        val j = BuildJob(nextJobId++, building, state, if (def.provincial) province else 0, buildCost(def, state))
        e.builds.add(j)
        version++
        return j
    }

    /**
     * Cost of one level: `base_cost`; a shared (slot) building in a state with working infrastructure costs less: `INFRA_COST_PER_LEVEL` x
     * `INFRA_MAX_CONSTRUCTION_COST_EFFECT` per level (this engine's slope, the define is the game's maximum effect), at least 40 percent of the base.
     */
    fun buildCost(def: io.cwmobile.data.BuildingDef, state: Int): Double {
        if (!def.sharesSlots || def.provincial) return def.baseCost
        val f = 1.0 - EcoRules.INFRA_COST_PER_LEVEL * rules.infraCostEffect * infraOfState(state)
        return def.baseCost * Math.max(0.4, f)
    }

    fun cancelBuild(tag: String, jobId: Int) {
        if (countries[tag]?.builds?.removeAll { it.id == jobId } == true) version++
    }

    private fun construction(e: CountryEco, a: Agg) {
        // civilian factories not on consumer goods: imports of resources and repairs come first, traded factories from exports add to the pool
        val base = Math.max(0, e.civ - e.consumerFactories)
        e.civFree = base
        val free = Math.max(0, base - Math.ceil(e.tradePaid).toInt() - e.repairFactories + Math.floor(e.tradeGained).toInt())
        var left = free
        val speed = defs.civFactorySpeed
        val done = ArrayList<BuildJob>()
        val mods = modifiers(e.tag)
        val generalSpeed = 1.0 + (mods["production_speed_buildings_factor"] ?: 0.0)
        for (j in e.builds) {
            val n = Math.min(left, defs.maxCivFactoriesPerProject)
            j.factories = n
            left -= n
            j.progress += n * speed * Math.max(0.1, generalSpeed + (mods["production_speed_${j.building}_factor"] ?: 0.0))
            if (j.progress >= j.cost) done.add(j)
        }
        e.civUsed = free - left
        for (j in done) {
            e.builds.remove(j)
            if (j.province != 0) provinceAdds.getOrPut(j.province) { HashMap() }.merge(j.building, 1, Int::plus)
            else stateAdds.getOrPut(j.state) { HashMap() }.merge(j.building, 1, Int::plus)
            buildStamp++
            if (e.tag == playerTag) onNews?.invoke(e.tag, "Construction finished: ${data.localisation.display(j.building)} in ${data.localisation.display(data.states[j.state]?.name ?: "STATE_${j.state}")}")
        }
    }

    // ------------------------------------------------------------ training

    fun templateOf(tag: String, name: String): DivisionTemplate? = world?.oob(tag)?.template(name)

    fun templates(tag: String): List<DivisionTemplate> = world?.oob(tag)?.templates ?: emptyList()

    /** Order a division of [templateName] to be trained and deployed in [province]. Returns the job or null with [lastError]. */
    fun recruit(tag: String, templateName: String, province: Int): TrainJob? {
        val e = countries[tag] ?: return fail("no economy")
        val w = world ?: return fail("the army is still loading")
        val tpl = w.oob(tag)?.template(templateName) ?: return fail("unknown template")
        val mp = w.statsOf(tpl).manpower.toDouble()
        if (e.manpower < mp) return fail("not enough manpower (${e.manpower.toInt()} of ${mp.toInt()})")
        if (!canDeploy(tag, province)) return fail("choose a province you control")
        e.manpower -= mp
        val days = w.trainingDaysOf(tpl) * Math.max(0.2, 1.0 + (modifiers(tag)["training_time_factor"] ?: 0.0))
        val j = TrainJob(nextJobId++, templateName, province, days, days, mp)
        e.training.add(j)
        version++
        return j
    }

    fun cancelTraining(tag: String, jobId: Int) {
        val e = countries[tag] ?: return
        val j = e.training.firstOrNull { it.id == jobId } ?: return
        e.training.remove(j)
        e.manpower += j.manpower  // the recruits go home
        version++
    }

    /** Share (0..1) of a full division of [tpl] the stockpile of [e] could equip now. */
    fun fillOf(e: CountryEco, tpl: DivisionTemplate): Double {
        val w = world ?: return 0.0
        var f = 1.0
        for ((arch, n) in w.needsOf(tpl)) { if (n <= 0 || !hasVariants(arch)) continue; f = Math.min(f, availableOf(e, arch) / n) }
        return f
    }

    private fun training(e: CountryEco) {
        if (e.training.isEmpty()) return
        val w = world ?: return
        val iter = e.training.iterator()
        while (iter.hasNext()) {
            val j = iter.next()
            if (j.left > 0.0) j.left -= 1.0
            if (j.left > 0.0) continue
            val tpl = w.oob(e.tag)?.template(j.template)
            if (tpl == null) { iter.remove(); continue }
            val fill = fillOf(e, tpl)
            if (fill < EconomyDefs.MIN_DEPLOY_FILL) { j.waiting = true; continue }
            var prov = j.province
            if (!canDeploy(e.tag, prov)) prov = homeProvince(e.tag) ?: -1
            if (prov < 0 || !canDeploy(e.tag, prov)) { j.waiting = true; continue }
            val taken = HashMap<String, Map<String, Double>>()
            for ((arch, n) in w.needsOf(tpl)) taken[arch] = takeEquipment(e, arch, n * fill)
            val d = w.spawnNew(e.tag, tpl, prov, fill)
            w.land?.deployed(d, taken)
            iter.remove()
            version++
            if (e.tag == playerTag) onNews?.invoke(e.tag, "${d.name} has been trained and deployed (${(fill * 100).toInt()}% equipped)")
        }
    }

    // ------------------------------------------------------------ equipment stockpile

    private val variantsByArch: Map<String, List<String>> by lazy {
        val m = HashMap<String, MutableList<String>>()
        for (e in defs.equipment.values) if (!e.isArchetype) m.getOrPut(e.archetype ?: e.id) { ArrayList() }.add(e.id)
        for ((_, l) in m) l.sortWith(compareByDescending<String> { defs.equipment[it]?.year ?: 0 }.thenByDescending { it })
        m
    }

    fun hasVariants(arch: String) = variantsByArch.containsKey(arch)

    /** Units of equipment of archetype [arch] in the stockpile of [e] (all variants). */
    fun availableOf(e: CountryEco, arch: String): Double {
        var s = 0.0
        for ((id, n) in e.stock) if (defs.archetypeOf(id) == arch || id == arch) s += n
        return s
    }

    /** Take [amount] units of archetype [arch], newest variant first; returns what was taken by variant id. */
    fun takeEquipment(e: CountryEco, arch: String, amount: Double): Map<String, Double> {
        var left = amount
        val taken = LinkedHashMap<String, Double>()
        for (id in variantsByArch[arch] ?: return taken) {
            val have = e.stock[id] ?: continue
            if (have <= 0.0) continue
            val t = Math.min(have, left)
            e.stock[id] = have - t
            taken[id] = t
            left -= t
            if (left <= 1e-9) break
        }
        return taken
    }

    override var lastDraw: Map<String, Map<String, Double>> = emptyMap()
        private set

    /** Swap [units] of [replaced] for the newest variant of [arch] in the stockpile of [tag] that is newer than it (the list is newest first). */
    override fun upgrade(tag: String, arch: String, units: Double, replaced: String): Pair<String, Double>? {
        val e = countries[tag] ?: return null
        val list = variantsByArch[arch] ?: return null
        val at = list.indexOf(replaced).takeIf { it >= 0 } ?: return null
        val newest = list.subList(0, at).firstOrNull { (e.stock[it] ?: 0.0) >= 1.0 } ?: return null
        val got = Math.min(units, e.stock[newest] ?: 0.0)
        if (got <= 1e-9) return null
        e.stock[newest] = (e.stock[newest] ?: 0.0) - got
        e.stock[replaced] = (e.stock[replaced] ?: 0.0) + got
        version++
        return newest to got
    }

    override fun draw(tag: String, needs: Map<String, Int>, manpower: Double, wanted: Double): Double {
        val e = countries[tag] ?: return wanted
        var f = wanted
        e.shortage = null; e.manpowerShort = false
        if (manpower > 0.0) { val m = e.manpower / manpower; if (m < f) { f = m; e.manpowerShort = true } }
        for ((arch, n) in needs) {
            if (n <= 0 || !hasVariants(arch)) continue
            val r = availableOf(e, arch) / n
            if (r < f) { f = r; e.shortage = arch; e.manpowerShort = false }
        }
        if (f <= 1e-9) { lastDraw = emptyMap(); return 0.0 }
        val drawn = HashMap<String, Map<String, Double>>()
        for ((arch, n) in needs) if (n > 0 && hasVariants(arch)) { drawn[arch] = takeEquipment(e, arch, n * f); e.drawnEquipment += n * f }
        lastDraw = drawn
        e.manpower -= manpower * f
        e.drawnManpower += manpower * f
        return f
    }

    override fun returnEquipment(tag: String, variantId: String, units: Double) {
        if (units <= 0.0) return
        val e = countries[tag] ?: return
        e.stock[variantId] = (e.stock[variantId] ?: 0.0) + units
    }

    override fun manpowerLeft(tag: String): Double = countries[tag]?.manpower ?: Double.POSITIVE_INFINITY

    // ------------------------------------------------------------ save / load

    fun toSave(): EconomySave {
        val cs = countries.values.map { e ->
            CountrySave(e.tag, e.manpower, e.stock.filter { it.value > 0.0 }, e.lines.map { LineSave(it.id, it.equipment, it.factories, it.progress, it.efficiency, it.made) },
                e.researched.toList(), e.slots.map { SlotSave(it.tech, it.progress, it.saved, it.boost) },
                e.builds.map { BuildSave(it.id, it.building, it.state, it.province, it.cost, it.progress) },
                e.training.map { TrainSave(it.id, it.template, it.province, it.total, it.left, it.manpower) }, e.nextLineId)
        }
        val sb = stateAdds.flatMap { (s, m) -> m.map { (b, n) -> Triple(s, b, n) } }
        val pb = provinceAdds.flatMap { (p, m) -> m.map { (b, n) -> Triple(p, b, n) } }
        val dep = world?.divisions?.filter { it.created }?.map { DeployedSave(it.id, it.owner, it.template.name, it.province) } ?: emptyList()
        return EconomySave(cs, sb, pb, dep, nextJobId, day, EconExtCodec.write(EconExtSave(trade.toSave(), occupation.toSave(), damage.toSave(), lend.toSave())))
    }

    /** Put the economy back to the saved state. Call after [reset] (and before the war state is restored: it recreates trained divisions). */
    fun restore(s: EconomySave?) {
        if (s == null) return
        stateAdds.clear(); provinceAdds.clear()
        for ((st, b, n) in s.stateBuildings) stateAdds.getOrPut(st) { HashMap() }[b] = n
        for ((p, b, n) in s.provinceBuildings) provinceAdds.getOrPut(p) { HashMap() }[b] = n
        buildStamp++
        ensureAgg()
        for (c in s.countries) {
            val e = countries[c.tag] ?: CountryEco(c.tag).also { countries[c.tag] = it }
            e.manpower = c.manpower
            e.stock.clear(); e.stock.putAll(c.stock)
            e.lines.clear(); for (l in c.lines) e.lines.add(ProdLine(l.id, l.equipment, l.factories, l.progress, l.efficiency).also { it.made = l.made })
            e.researched = HashSet(c.researched)
            e.slots.clear(); for (sl in c.slots) e.slots.add(ResearchSlot(sl.tech, sl.progress, sl.saved).also { it.boost = sl.boost })
            if (e.slots.isEmpty()) repeat(defs.baseResearchSlots) { e.slots.add(ResearchSlot()) }
            e.builds.clear(); for (b in c.builds) e.builds.add(BuildJob(b.id, b.building, b.state, b.province, b.cost).also { it.progress = b.progress })
            e.training.clear(); for (t in c.training) e.training.add(TrainJob(t.id, t.template, t.province, t.total, t.left, t.manpower))
            e.nextLineId = c.nextLineId
            starts[c.tag]?.let { e.conscription = it.conscription; e.consumerShare = it.consumer }
        }
        val ext = EconExtCodec.read(s.ext)
        damage.restore(ext?.damage); occupation.restore(ext?.occupation); trade.restore(ext?.trade); lend.restore(ext?.lend)
        aggStamp = -1; ensureAgg()
        for (e in countries.values) agg[e.tag]?.let { applyAgg(e, it) }  // factory counts after the restored construction
        nextJobId = Math.max(nextJobId, s.nextJobId)
        day = s.day
        val w = world
        if (w != null) for (d in s.deployed) {
            val tpl = w.oob(d.owner)?.template(d.template) ?: continue
            w.spawnNew(d.owner, tpl, d.province, 1.0, d.id)
        }
        version++
        onReset?.invoke()
    }

    /** Re-read the territory (owners changed under the economy, e.g. a save restored the state owners after this one was restored). */
    fun refreshAgg() {
        occupation.hold = false
        aggStamp = -1
        ensureAgg()
        for (e in countries.values) agg[e.tag]?.let { applyAgg(e, it) }
        version++
    }

    /**
     * Add [levels] of [building] to [state] for [tag] (an effect, not the construction panel). Instant levels appear at once, others are
     * queued. Respects the maximum level and the free shared slots (the effect does not make room); returns the number of levels added.
     */
    fun addBuilding(tag: String, state: Int, building: String, levels: Int, instant: Boolean, province: Int = 0): Int {
        val e = countries[tag] ?: return 0
        val def = data.buildingDefs.buildings[building] ?: return 0
        val st = data.states[state] ?: return 0
        var added = 0
        for (i in 0 until levels) {
            if (def.provincial) {
                val p = if (province != 0) province else st.provinces.firstOrNull() ?: return added
                val max = if (def.maxLevel > 0) def.maxLevel else 10
                if (provinceLevel(p, building) + e.builds.count { it.province == p && it.building == building } >= max) return added
                if (instant) provinceAdds.getOrPut(p) { HashMap() }.merge(building, 1, Int::plus) else e.builds.add(BuildJob(nextJobId++, building, state, p, def.baseCost))
            } else {
                val max = if (def.maxLevel > 0) def.maxLevel else 20
                if (level(state, building) + e.builds.count { it.state == state && it.building == building } >= max) return added
                if (def.sharesSlots && freeSlots(e, state) <= 0) return added
                if (instant) stateAdds.getOrPut(state) { HashMap() }.merge(building, 1, Int::plus) else e.builds.add(BuildJob(nextJobId++, building, state, 0, def.baseCost))
            }
            added++
            if (instant) buildStamp++
        }
        version++
        return added
    }
}
