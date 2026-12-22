package io.cwmobile.military

/**
 * The AI improving its division templates with the designer rules ([DivisionDesigner]) and its technologies. An engine heuristic, NOT the PC AI:
 *  - Every [REDESIGN_DAYS] days (spread over the countries by their tag) a country with an army looks at the template most of its divisions use (the base).
 *  - Hill climbing over the designer moves: swap a column's battalion type for another of the same group the country can build (not special forces, not
 *    military police, no horse cavalry for a column that is not cavalry already), add a battalion to a column, add a column, put a regimental support
 *    company on a column, put a division support company in a free or existing slot. Every candidate obeys the designer rules ([DivisionDesigner.whyNot])
 *    and is rated with the same stats the designer shows ([LandSystems.templateStats], the best equipment the country can build with its technologies).
 *  - A candidate must stay within [BUDGET_IC] of the base's equipment cost (IC), [BUDGET_MANPOWER] of its manpower and [MAX_WIDTH] combat width, and the army
 *    experience it costs (the designer's [DivisionDesigner.xpCost] against the base) must be affordable above [XP_RESERVE].
 *  - The result is saved as a NEW template (the old one stays, as the PC AI does not rebuild its fielded divisions either) when it scores at least
 *    [MIN_GAIN] better than the base; the country trains it from then on (the economy AI asks [LandCountry.aiTemplate]).
 *  - The search is a time-sliced job ([start], [work]): the game calls it with a few milliseconds a day and a job takes some days, so no frame stalls.
 *    [redesign] runs one to the end (tests).
 *  - Score: see [score]; the weights are this engine's own choice.
 */
class TemplateAi(private val land: LandSystems) {
    val designer = DivisionDesigner(land)

    class Outcome(val template: DivisionTemplate, val from: DivisionTemplate, val gain: Double, val xp: Double, val evals: Int, val steps: List<String>)

    /**
     * How good a division is for the AI: firepower and defence weighed by toughness (hit points x organisation), per square root of the combat width and of the
     * equipment cost (IC), times a composition bonus: an artillery share up to 25 percent of the battalions, and a small bonus for each useful support company
     * (engineer, recon, signal, field hospital, logistics, maintenance for armour, anti-air, anti-tank). The weights are this engine's own choice.
     */
    fun score(s: TemplateStats, t: DivisionTemplate? = null): Double {
        val fire = s.softAttack + 0.7 * s.hardAttack
        val strength = fire + 1.1 * s.defense + 0.45 * s.breakthrough + 0.25 * s.piercing + 0.3 * s.armor
        val toughness = Math.sqrt(s.maxStrength.coerceAtLeast(1.0) * s.maxOrganisation.coerceAtLeast(1.0))
        val raw = strength * (0.5 + toughness / 50.0) * (1.0 + 0.01 * Math.min(s.speedKmh, 12.0)) / Math.sqrt(Math.max(1.0, s.combatWidth.toDouble())) / Math.pow(Math.max(100.0, s.icCost), 0.45)
        return raw * (1.0 + (if (t == null) 0.0 else composition(t)))
    }

    private fun composition(t: DivisionTemplate): Double {
        val b = land.world.battalions
        val regs = t.regiments.size.coerceAtLeast(1)
        var art = 0; var armor = 0
        for (s in t.allSlots) {
            val c = b[s.unit]?.categories ?: continue
            if ("category_artillery" in c) art++
        }
        for (s in t.regiments) if ("category_armor" in (b[s.unit]?.categories ?: emptySet())) armor++
        var bonus = Math.min(art.toDouble() / regs, 0.25)
        val armorShare = armor.toDouble() / regs
        val seen = HashSet<String>()
        for (s in t.support + t.regimentalSupport) {
            if (!seen.add(s.unit)) continue
            bonus += SUPPORT_BONUS[s.unit] ?: 0.0
            if (s.unit == "maintenance_company" && armorShare >= 0.3) bonus += 0.03
        }
        return bonus
    }

    /** The template most of [tag] divisions use (ties: the one with the most regiments, then by name). */
    fun baseOf(tag: String): DivisionTemplate? {
        val counts = HashMap<DivisionTemplate, Int>()
        for (d in land.world.divisionsOf(tag)) if (d.template.regiments.isNotEmpty()) counts.merge(d.template, 1, Int::plus)
        return counts.entries.maxWithOrNull(compareBy({ it.value }, { it.key.regiments.size }, { it.key.name }))?.key
    }

    /** Battalions the AI never designs with: special forces and the military police (occupation troops, not for the front). */
    private fun isSpecial(id: String) = land.world.battalions[id]?.categories?.contains("category_special_forces") == true || id.contains("military_police")

    /** Battalions [tag] can place, per slot kind (computed once per job). */
    private fun availableSets(tag: String): Map<SlotKind, List<BattalionDef>> =
        mapOf(SlotKind.REGIMENT to designer.available(tag, SlotKind.REGIMENT), SlotKind.REGIMENTAL_SUPPORT to designer.available(tag, SlotKind.REGIMENTAL_SUPPORT), SlotKind.SUPPORT to designer.available(tag, SlotKind.SUPPORT))

    /** The designer moves on [d]: a list of (label, new draft). [av] are the available battalions per slot kind. */
    internal fun moves(tag: String, d: DesignDraft, av: Map<SlotKind, List<BattalionDef>> = availableSets(tag)): List<Pair<String, DesignDraft>> {
        val out = ArrayList<Pair<String, DesignDraft>>()
        val ld = land.ld
        val regs = av[SlotKind.REGIMENT]!!.filter { !isSpecial(it.id) }
        val rsup = av[SlotKind.REGIMENTAL_SUPPORT]!!
        val sup = av[SlotKind.SUPPORT]!!.filter { !isSpecial(it.id) }
        val ids = av.mapValues { e -> e.value.map { it.id }.toSet() }
        fun tryPlace(label: String, edit: (DesignDraft) -> String?) {
            val c = d.copy()
            if (edit(c) == null) out.add(label to c)
        }
        fun place(c: DesignDraft, kind: SlotKind, x: Int, y: Int, unit: String) = designer.place(tag, c, kind, x, y, unit, ids[kind])
        // swap the battalion type of a column (same group) -- every cell of it
        for (x in 0 until d.columns) {
            val cur = d.regiments[x to 0] ?: continue
            val g = land.world.battalions[cur]?.group
            for (t in regs) {
                if (t.id == cur || t.group != g) continue
                if (t.id.contains("cavalry") && !cur.contains("cavalry")) continue   // the AI does not turn a column into horse cavalry
                tryPlace("column ${x + 1}: ${cur} -> ${t.id}") { c ->
                    var e: String? = null
                    for (y in 0 until d.columnSize(x)) { e = place(c, SlotKind.REGIMENT, x, y, t.id); if (e != null) break }
                    e
                }
            }
            // one more battalion of the same type
            if (d.columnSize(x) < ld.maxBrigadeHeight) tryPlace("column ${x + 1}: +${cur}") { c -> place(c, SlotKind.REGIMENT, x, d.columnSize(x), cur) }
        }
        // a new column of the size of the last one
        if (d.columns in 1 until ld.maxBrigadeWidth) {
            val h = d.columnSize(d.columns - 1).coerceAtLeast(1)
            for (t in regs) {
                if (t.id.contains("cavalry")) continue
                tryPlace("new column of ${t.id}") { c ->
                    var e: String? = null
                    for (y in 0 until h) { e = place(c, SlotKind.REGIMENT, d.columns, y, t.id); if (e != null) break }
                    e
                }
            }
        }
        // regimental support on a column
        for (x in 0 until d.columns) for (t in rsup) {
            if (d.regimentalSupport[x] == t.id) continue
            tryPlace("column ${x + 1}: support ${t.id}") { c -> place(c, SlotKind.REGIMENTAL_SUPPORT, x, 0, t.id) }
        }
        // divisional support: replace a slot or use the next free one
        for (y in 0..Math.min(d.support.size, ld.maxSupportHeight - 1)) for (t in sup) {
            if (d.support[y] == t.id || d.support.values.contains(t.id)) continue
            tryPlace("support ${y + 1}: ${t.id}") { c -> place(c, SlotKind.SUPPORT, 0, y, t.id) }
        }
        return out
    }

    // ---------------------------------------------------------------- jobs

    /** A redesign in progress: the search state between two calls of [work]. */
    private class Job(val tag: String, val base: DivisionTemplate, val baseStats: TemplateStats, val baseScore: Double, val av: Map<SlotKind, List<BattalionDef>>) {
        var cur: DesignDraft = DesignDraft(base.name)
        var curScore = baseScore
        var curCost = 0.0
        val steps = ArrayList<String>()
        var evals = 0
        var moves: List<Pair<String, DesignDraft>>? = null
        var idx = 0
        var best: Pair<String, DesignDraft>? = null
        var bestScore = 0.0
        var bestCost = 0.0
        var iter = 0
        var done = false
    }

    private val jobs = LinkedHashMap<String, Job>()

    /** True while [tag] has a redesign running. */
    fun busy(tag: String) = jobs.containsKey(tag)
    fun activeJobs(): List<String> = jobs.keys.toList()

    /** Begin a redesign of [tag]. False when it has no division to base one on or one is already running. */
    fun start(tag: String): Boolean {
        if (jobs.containsKey(tag)) return false
        val base = baseOf(tag) ?: return false
        val bs = land.templateStats(tag, base)
        val j = Job(tag, base, bs, score(bs, base), availableSets(tag))
        j.cur = designer.draftOf(base)
        jobs[tag] = j
        return true
    }

    /**
     * Run the job of [tag] until it is finished, [deadline] (System.nanoTime) passes or [maxEvals] more candidates were rated. Returns the saved design when the job
     * finished with a better template; null while it runs ([busy]) or when it ended without one.
     */
    fun work(tag: String, deadline: Long = Long.MAX_VALUE, maxEvals: Int = Int.MAX_VALUE): Outcome? {
        val j = jobs[tag] ?: return null
        val lc = land.country(tag)
        val bs = j.baseStats
        val budgetIc = bs.icCost * BUDGET_IC
        val budgetMp = bs.manpower * BUDGET_MANPOWER
        val widthCap = Math.max(bs.combatWidth, MAX_WIDTH)
        val xpAvail = lc.xp - XP_RESERVE
        var n = 0
        while (!j.done) {
            if (n >= maxEvals || SimClock.nanoTime() > deadline) return null
            var mv = j.moves
            if (mv == null) {
                if (j.iter >= MAX_STEPS) { j.done = true; break }
                mv = moves(tag, j.cur, j.av); j.moves = mv; j.idx = 0; j.best = null; j.bestScore = j.curScore * (1.0 + STEP_GAIN); j.bestCost = 0.0
            }
            if (j.idx < mv.size) {
                val m = mv[j.idx++]
                n++; j.evals++
                if (j.evals > MAX_EVALS) { j.done = true; break }
                val t = designer.templateOf(m.second.also { it.name = j.base.name + " AI" }, j.base)
                val s = land.templateStats(tag, t)
                if (s.icCost > budgetIc || s.manpower > budgetMp || s.combatWidth > widthCap) continue
                val cost = designer.xpCost(j.base, m.second)
                if (cost > xpAvail) continue
                val sc = score(s, t)
                if (sc > j.bestScore) { j.best = m; j.bestScore = sc; j.bestCost = cost }
            } else {
                val b = j.best
                if (b == null) { j.done = true; break }
                j.cur = b.second; j.curScore = j.bestScore; j.curCost = j.bestCost; j.steps.add(b.first)
                j.moves = null; j.iter++
            }
        }
        jobs.remove(tag)
        return finish(j, lc)
    }

    private fun finish(j: Job, lc: LandCountry): Outcome? {
        if (j.steps.isEmpty() || j.curScore < j.baseScore * (1.0 + MIN_GAIN)) return null
        val tag = j.tag
        val cur = j.cur
        // do not repeat a design the country already has
        val units = designer.templateOf(cur, j.base).allSlots.map { it.unit }.sorted()
        if (land.world.oob(tag)?.templates?.any { t -> t.allSlots.map { it.unit }.sorted() == units } == true) return null
        cur.name = designer.uniqueName(tag, j.base.name.replace(Regex(" Mk\\d+$"), "") + " Mk" + nextMark(tag, j.base))
        val r = designer.save(tag, cur, null, j.base.name)
        val t = r.template ?: return null
        lc.aiTemplate = t.name
        return Outcome(t, j.base, j.curScore / j.baseScore - 1.0, j.curCost, j.evals, j.steps.toList())
    }

    /** One redesign of [tag] to the end; returns what was saved, or null (nothing better, not enough army experience, no divisions). */
    fun redesign(tag: String, maxEvals: Int = MAX_EVALS): Outcome? {
        jobs.remove(tag)
        if (!start(tag)) return null
        return work(tag, Long.MAX_VALUE, maxEvals)
    }

    /**
     * Give the running jobs [budgetNanos] in total, round robin starting after the last one served; returns the designs that were saved. The land systems
     * call this once a game day.
     */
    fun workAll(budgetNanos: Long): List<Pair<String, Outcome>> {
        if (jobs.isEmpty()) return emptyList()
        val deadline = SimClock.nanoTime() + budgetNanos
        val out = ArrayList<Pair<String, Outcome>>()
        for (tag in jobs.keys.toList()) {
            if (SimClock.nanoTime() > deadline) break
            work(tag, deadline)?.let { out.add(tag to it) }
        }
        // the job that got the time moves to the back so that every country gets its turn
        for (tag in jobs.keys.toList().take(1)) jobs.remove(tag)?.let { jobs[tag] = it }
        return out
    }

    /** Drop all running jobs (a reset or a load). */
    fun clear() { jobs.clear() }

    private fun nextMark(tag: String, base: DivisionTemplate): Int {
        val stem = base.name.replace(Regex(" Mk\\d+$"), "")
        var n = 2
        val oob = land.world.oob(tag)
        while (oob?.template("$stem Mk$n") != null) n++
        return n
    }

    companion object {
        /** Bonus of the composition score for a support company type (this engine's choice). */
        val SUPPORT_BONUS = mapOf(
            "engineer" to 0.03, "recon" to 0.02, "signal_company" to 0.015, "field_hospital" to 0.015, "logistics_company" to 0.015, "maintenance_company" to 0.015,
            "anti_air" to 0.015, "anti_tank" to 0.02, "artillery" to 0.0, "rocket_artillery" to 0.0,
        )
        const val REDESIGN_DAYS = 30
        /** Share of the base's equipment cost, manpower, and combat width a new design may use (this engine's limits). */
        const val BUDGET_IC = 1.5
        const val BUDGET_MANPOWER = 1.35
        const val MAX_WIDTH = 30
        /** Army experience that stays in the bank. */
        const val XP_RESERVE = 25.0
        const val MAX_STEPS = 10
        /** Most candidates one redesign rates. */
        const val MAX_EVALS = 700
        /** A step must improve the score by this much, the whole design by [MIN_GAIN]. */
        const val STEP_GAIN = 0.004
        const val MIN_GAIN = 0.05
        /** Time the land systems give the redesign jobs per game day (ns): a frame is 33 ms on the phone. */
        const val DAILY_BUDGET_NANOS = 3_000_000L
    }
}
