package io.cwmobile.economy

import io.cwmobile.data.EquipmentDef

/**
 * Default priorities for the AI countries (an engine heuristic, NOT the PC AI). Each country, staggered by its tag so the work spreads over
 * the days, every [PLAN_DAYS] days:
 *  - Production: spare military factories go to the equipment archetypes its divisions need, weighted by (units needed x IC cost) of the newest
 *    unlocked variant; a line whose archetype got a newer variant moves to it (keeping [VARIANT_CHANGE_KEEP] of the efficiency).
 *  - Research: a free slot takes the cheapest available non-doctrine technology of the earliest year (industry and infantry folders first).
 *  - Construction: while civilian factories are unused (queue below [MAX_QUEUE]) it builds an arms factory when military factories are below a
 *    third of the civilian ones, else an industrial complex, in the state with the most free slots; infrastructure when nothing has a free slot.
 *  - Recruitment: while the pool and the stockpile allow it and the army is below [ARMY_GROWTH] times its start size, it trains its most used template
 *    at its capital.
 *
 * With [EconomySim.aiHints] (the strategy layer, common/ai_strategy) the same four decisions read the data:
 *  - Production weights are multiplied by 1 + the summed `equipment_production_factor` of the equipment group (percent); air equipment with a positive
 *    factor gets a share of the factories ([AIR_SHARE] at peace, more when preparing for war or at war) split by those factors.
 *  - Research picks the researchable technology with the highest weight: its own `ai_will_do`, the research weights of the plan of the country (category
 *    names such as infantry_weapons) and `research_weight_factor` strategies (see io.cwmobile.ai.AiHintsImpl).
 *  - Construction aims for a military to civilian factory ratio of [BASE_MIL_RATIO] plus `added_military_to_civilian_factory_ratio` percent, at least
 *    [PREPARE_MIL_RATIO] when preparing for a war and [WAR_MIL_RATIO] at war; a `building_target` for industrial_complex caps the civilian factories.
 * SIMPLIFIED (engine, not the PC rules): `role_ratio`, `unit_ratio`, `template_prio`, `build_building` of special buildings, naval production and
 * the equipment market are not read.
 */
class EconomyAi(private val sim: EconomySim) {
    private val startCount = HashMap<String, Int>()

    private fun staggered(tag: String, day: Int, every: Int): Boolean = (tag.hashCode() and 0x7fffffff) % every == day % every

    private val buildCooldown = HashMap<String, Int>()

    fun daily(e: CountryEco, a: EconomySim.Agg, day: Int) {
        val t0 = System.nanoTime()
        if (e.mil > 0 && staggered(e.tag, day, PLAN_DAYS)) planProduction(e)
        io.cwmobile.Perf.slow("ecoai.production", t0)
        val t1 = System.nanoTime()
        if (staggered(e.tag, day, 3) && e.slots.any { it.tech == null }) planResearch(e)
        io.cwmobile.Perf.slow("ecoai.research", t1)
        val t2 = System.nanoTime()
        if (e.civFree > e.civUsed && e.builds.size < MAX_QUEUE && (buildCooldown[e.tag] ?: 0) <= day) {
            val before = e.builds.size
            planConstruction(e, a)
            if (e.builds.size == before) buildCooldown[e.tag] = day + 10  // nothing to build: look again in 10 days
        }
        io.cwmobile.Perf.slow("ecoai.construction", t2)
        val t3 = System.nanoTime()
        if (staggered(e.tag, day, RECRUIT_DAYS)) planRecruit(e)
        io.cwmobile.Perf.slow("ecoai.recruit", t3)
    }

    // ---------------------------------------------------------------- production

    private fun bestVariants(avail: List<EquipmentDef>): Map<String, EquipmentDef> {
        val best = HashMap<String, EquipmentDef>()
        for (q in avail) {
            val arch = q.archetype ?: q.id
            val cur = best[arch]
            if (cur == null || q.year > cur.year || (q.year == cur.year && q.id > cur.id)) best[arch] = q
        }
        return best
    }

    private fun demand(e: CountryEco): Map<String, Double> {
        val out = HashMap<String, Double>()
        val w = sim.world
        if (w != null) {
            for (d in w.divisionsOf(e.tag)) for ((arch, n) in w.needsOf(d.template)) out.merge(arch, n * d.fullStrength, Double::plus)
        }
        if (out.isEmpty()) { out["infantry_equipment"] = 60.0; out["support_equipment"] = 10.0; out["artillery_equipment"] = 10.0 }
        return out
    }

    private fun planProduction(e: CountryEco) {
        val ta = System.nanoTime()
        try { sim.airPlanner?.invoke(e) } catch (_: Throwable) { }
        io.cwmobile.Perf.slow("ecoai.airPlanner", ta)
        val best = bestVariants(sim.availableEquipment(e.tag).filter { sim.defs.categoryOf(it) != "air" })
        // move lines to a newer variant of their archetype
        for (l in e.lines.toList()) {
            val cur = sim.defs.equipment[l.equipment] ?: continue
            val b = best[cur.archetype ?: cur.id] ?: continue
            if (b.id != l.equipment && b.year > cur.year) {
                val keep = e.lines.firstOrNull { it.equipment == b.id }
                if (keep != null && keep.factories + l.factories <= sim.defs.maxMilFactoriesPerLine) { keep.factories += l.factories; e.lines.remove(l) }
                else if (keep != null) { val room = Math.max(0, sim.defs.maxMilFactoriesPerLine - keep.factories); keep.factories += room; l.factories -= room; l.efficiency *= VARIANT_CHANGE_KEEP; l.equipment = b.id; l.progress = 0.0 }
                else { l.efficiency *= VARIANT_CHANGE_KEEP; l.equipment = b.id; l.progress = 0.0 }
            }
        }
        var free = sim.freeFactories(e)
        if (free <= 0) return
        val dem = demand(e)
        val weights = LinkedHashMap<EquipmentDef, Double>()
        val hints = sim.aiHints
        for ((arch, n) in dem) {
            val v = best[arch] ?: continue
            var w = n * v.buildCostIc
            if (hints != null) w *= Math.max(0.1, 1.0 + groupFactor(hints, e.tag, v) / 100.0)
            weights[v] = w
        }
        if (hints != null && weights.isNotEmpty()) addAir(e, hints, best, weights)
        if (weights.isEmpty()) return
        val total = weights.values.sum()
        var given = 0
        for ((v, w) in weights.entries.sortedByDescending { it.value }) {
            if (free <= 0) break
            val share = Math.max(1, Math.round(w / total * free).toInt())
            val n = Math.min(share, free)
            val line = e.lines.firstOrNull { it.equipment == v.id }
            if (line != null) given += sim.changeFactories(e.tag, line.id, n)
            else if (e.lines.size < MAX_LINES) given += (sim.addLine(e.tag, v.id, n)?.factories ?: 0)
            free = sim.freeFactories(e)
        }
        // whatever is left goes to the heaviest line
        if (sim.freeFactories(e) > 0 && e.lines.isNotEmpty()) {
            val l = e.lines.filter { sim.defs.categoryOf(sim.defs.equipment[it.equipment]) != "air" }.maxByOrNull { it.factories }
            if (l != null) sim.changeFactories(e.tag, l.id, sim.freeFactories(e))
        }
    }

    // ---- strategy hints

    private fun norm(s: String): String = s.lowercase().removeSuffix("_equipment").removeSuffix("_chassis").replace(Regex("_[0-9]+$"), "")

    /** Sum of the `equipment_production_factor` entries whose id names the group of [v] (infantry, artillery, fighter, light_tank, cas...). */
    private fun groupFactor(h: AiEconomyHints, tag: String, v: EquipmentDef): Double {
        val a = norm(v.archetype ?: v.id)
        var f = 0.0
        for ((id, value) in h.targets(tag, "equipment_production_factor")) { val n = norm(id); if (n == a || (a.startsWith(n + "_") && n.length > 2)) f += value }
        return f
    }

    private fun addAir(e: CountryEco, h: AiEconomyHints, best: Map<String, EquipmentDef>, weights: LinkedHashMap<EquipmentDef, Double>) {
        if (e.mil < AIR_MIN_FACTORIES) return
        val air = ArrayList<Pair<EquipmentDef, Double>>()
        for (v in best.values) {
            if (sim.defs.categoryOf(v) != "air" || weights.containsKey(v)) continue
            val f = groupFactor(h, e.tag, v)
            if (f > 0.0) air.add(v to f)
        }
        if (air.isEmpty()) return
        val land = weights.values.sum()
        val share = AIR_SHARE + 0.05 * h.warState(e.tag) + Math.max(0.0, Math.min(0.15, h.value(e.tag, "air_factory_balance") / 1000.0))
        val sumF = air.sumOf { it.second }
        for ((v, f) in air) weights[v] = land * share / (1.0 - share) * f / sumF
    }

    // ---------------------------------------------------------------- research

    private val folderRank = listOf("industry_folder", "infantry_folder", "support_folder", "artillery_folder", "nsb_armour_folder", "electronics_folder")

    /** Non-doctrine technologies in the order the AI wants them: earliest year, then folder priority, then cheapest. */
    private val techOrder: List<io.cwmobile.data.TechDef> by lazy {
        sim.data.techs.values.filter { !it.doctrine }.sortedWith(compareBy({ it.startYear }, { folderRank.indexOf(it.folder).let { i -> if (i < 0) 99 else i } }, { it.cost }, { it.id }))
    }

    private fun planResearch(e: CountryEco) {
        val year = sim.date().year
        val hints = sim.aiHints
        if (hints != null) {
            var best: io.cwmobile.data.TechDef? = null; var bw = 0.0
            for (t in techOrder) {
                if (t.startYear > year + 1) break
                if (!sim.canResearch(e.tag, t.id)) continue
                val w = hints.techWeight(e.tag, t)
                if (w > bw) { bw = w; best = t }
            }
            if (best != null) { sim.startResearch(e.tag, best.id); return }
        }
        for (t in techOrder) {
            if (t.startYear > year + 1) break
            if (sim.canResearch(e.tag, t.id)) { sim.startResearch(e.tag, t.id); return }
        }
    }

    // ---------------------------------------------------------------- construction

    /** Military factories wanted per civilian factory (1/3 without the strategy layer). */
    fun targetMilRatio(e: CountryEco): Double {
        val h = sim.aiHints ?: return 1.0 / 3.0
        var r = BASE_MIL_RATIO + h.value(e.tag, "added_military_to_civilian_factory_ratio") / 100.0
        when (h.warState(e.tag)) { 2 -> r = Math.max(r, WAR_MIL_RATIO); 1 -> r = Math.max(r, PREPARE_MIL_RATIO) }
        return Math.max(0.1, r)
    }

    private fun planConstruction(e: CountryEco, a: EconomySim.Agg) {
        val h = sim.aiHints
        val wantMil = if (h == null) e.mil * 3 < e.civ else e.mil < targetMilRatio(e) * e.civ
        val civCap = h?.value(e.tag, "building_target", "industrial_complex")?.takeIf { it > 0.0 }
        val building = when {
            sim.buildingAvailable(e.tag, "arms_factory") && wantMil -> "arms_factory"
            sim.buildingAvailable(e.tag, "industrial_complex") && (civCap == null || e.civ < civCap) -> "industrial_complex"
            sim.buildingAvailable(e.tag, "arms_factory") && h != null -> "arms_factory"
            else -> "infrastructure"
        }
        var bestState = -1; var bestFree = 0
        for (s in a.states) {
            val f = sim.freeSlots(e, s)
            if (f > bestFree) { bestFree = f; bestState = s }
        }
        if (bestState >= 0) { sim.startBuild(e.tag, bestState, building); return }
        for (s in a.states) if (sim.level(s, "infrastructure") < 5) { if (sim.startBuild(e.tag, s, "infrastructure") != null) return }
    }

    // ---------------------------------------------------------------- recruitment

    private fun planRecruit(e: CountryEco) {
        val w = sim.world ?: return
        val oob = w.oob(e.tag) ?: return
        val hints = sim.aiHints
        if (oob.templates.isEmpty() || e.training.size >= (if (hints == null) 2 else maxTraining(e))) return
        val have = w.divisionsOf(e.tag)
        val start = startCount.getOrPut(e.tag) { have.size }
        if (have.size + e.training.size >= start * (if (hints == null) ARMY_GROWTH else armyGrowth(e, hints)) + 1) return
        val counts = have.groupingBy { it.template.name }.eachCount()
        // the template the land AI designed with its technologies comes first (see TemplateAi), the most used one otherwise
        val designed = w.land?.countries?.get(e.tag)?.aiTemplate?.let { oob.template(it) }
        val tpl = designed ?: oob.templates.filter { counts.containsKey(it.name) }.maxByOrNull { counts[it.name] ?: 0 } ?: oob.templates.first()
        val mp = w.statsOf(tpl).manpower.toDouble()
        if (e.manpower < mp * 3 || sim.fillOf(e, tpl) < 0.5) return
        val prov = sim.homeProvince(e.tag) ?: return
        sim.recruit(e.tag, tpl.name, prov)
    }

    /** Divisions a country trains at once with the strategy layer: 2 plus a fifth of its military factories (engine number), at most [MAX_TRAINING]. */
    fun maxTraining(e: CountryEco): Int = (2 + e.mil / 5).coerceIn(2, MAX_TRAINING)

    private val firstDay = HashMap<String, Double>()

    /**
     * How many times its start army a country may grow to with the strategy layer: [ARMY_GROWTH] plus [GROWTH_PER_YEAR] for every year since it was
     * first looked at (so a 1936 start reaches the 100 divisions the Danzig focus asks for in 1939), plus 1 while preparing for a war and 2 at war,
     * times the `ai_wanted_divisions_factor` strategy (percent), at most [MAX_GROWTH]. Engine heuristic: the PC AI recruits as long as it has
     * manpower and equipment, and the stockpile check below does the same here.
     */
    fun armyGrowth(e: CountryEco, h: AiEconomyHints): Double {
        val d = sim.date()
        val now = d.year + (d.month - 1) / 12.0
        val years = now - firstDay.getOrPut(e.tag) { now }
        val g = ARMY_GROWTH + GROWTH_PER_YEAR * years + h.warState(e.tag)
        return Math.min(MAX_GROWTH, g * Math.max(0.5, 1.0 + h.value(e.tag, "ai_wanted_divisions_factor") / 100.0))
    }

    fun reset() { startCount.clear(); buildCooldown.clear(); firstDay.clear() }

    companion object {
        const val PLAN_DAYS = 30
        const val RECRUIT_DAYS = 7
        const val MAX_QUEUE = 3
        const val MAX_LINES = 8
        const val VARIANT_CHANGE_KEEP = 0.9
        const val ARMY_GROWTH = 1.5
        /** Military factories per civilian factory the strategy-driven AI aims for at peace, when preparing for a war, and at war (engine numbers). */
        const val BASE_MIL_RATIO = 0.33
        const val PREPARE_MIL_RATIO = 0.7
        const val WAR_MIL_RATIO = 1.2
        /** Share of the military factories that go to air equipment at peace (engine number) and the factory count below which a country builds none. */
        const val AIR_SHARE = 0.10
        const val AIR_MIN_FACTORIES = 8
        const val GROWTH_PER_YEAR = 0.7
        const val MAX_GROWTH = 6.0
        const val MAX_TRAINING = 14
    }
}
