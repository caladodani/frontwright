package io.cwmobile.military

/** Which part of a division template a battalion type goes in. */
enum class SlotKind { REGIMENT, SUPPORT, REGIMENTAL_SUPPORT, NONE }

/** A template being edited in the designer: the three grids of the game's division designer (regiment columns, divisional support, regimental support). */
class DesignDraft(
    var name: String,
    /** (column x, row y) -> battalion id. */
    val regiments: MutableMap<Pair<Int, Int>, String> = HashMap(),
    /** Regimental support: column x -> company id (row 0). */
    val regimentalSupport: MutableMap<Int, String> = HashMap(),
    /** Divisional support: row y -> company id (column 0). */
    val support: MutableMap<Int, String> = HashMap(),
    var namesGroup: String? = null,
) {
    fun copy() = DesignDraft(name, HashMap(regiments), HashMap(regimentalSupport), HashMap(support), namesGroup)
    fun columnSize(x: Int) = regiments.keys.count { it.first == x }
    val columns: Int get() = (regiments.keys.maxOfOrNull { it.first } ?: -1) + 1
}

/**
 * The division designer rules, from `NMilitary` and the unit definitions: the grid limits (`MAX_DIVISION_BRIGADE_WIDTH` x `MAX_DIVISION_BRIGADE_HEIGHT` regiments,
 * `MAX_DIVISION_SUPPORT_*` support, `MAX_REGIMENTAL_SUPPORT_*` and `REGIMENTAL_SUPPORT_REQUIRED_BATTALIONS`), which battalions a country can use
 * (unlocked by a researched technology through `enable_subunits`, or already in one of its templates), and the army experience a change costs.
 *
 * SIMPLIFIED, not the PC rule: a column must be filled from the top and columns from the left, all battalions of a column share the `group` of the first
 * one, a regimental support company needs a column whose group is in its `allowed_battalion_groups` and at least `REGIMENTAL_SUPPORT_REQUIRED_BATTALIONS`
 * battalions. Army experience: changing an existing template costs `BASE_DIVISION_BRIGADE_CHANGE_COST` per regiment column whose battalion types changed,
 * `BASE_DIVISION_BRIGADE_GROUP_COST` per extra column, `BASE_DIVISION_SUPPORT_SLOT_COST` per extra support slot and half of that
 * (`REGIMENTAL_SUPPORT_SLOT_COST_MULTIPLIER`) per extra regimental support slot, measured against the template it replaces; a new template is measured against
 * an empty one for the slots but pays no change cost. Changed divisions lose `BATALION_CHANGED_EXPERIENCE_DROP` of their experience and half their organisation.
 */
class DivisionDesigner(private val land: LandSystems) {
    private val ld get() = land.ld
    private val world get() = land.world
    /** Tells whether a template is used by a division in training (the economy); divisions on the map are checked here. */
    var trainingUses: (String, String) -> Boolean = { _, _ -> false }

    class Result(val error: String?, val cost: Double = 0.0, val template: DivisionTemplate? = null)

    fun kindOf(unit: String): SlotKind {
        val b = world.battalions[unit] ?: return SlotKind.NONE
        if (b.id.startsWith("hq_")) return SlotKind.NONE
        val c = b.categories
        return when {
            "category_regimental_support_battalions" in c -> SlotKind.REGIMENTAL_SUPPORT
            "category_divisional_support_battalions" in c -> SlotKind.SUPPORT
            b.group in REGIMENT_GROUPS && !b.isSupport -> SlotKind.REGIMENT
            else -> SlotKind.NONE
        }
    }

    /** Battalion types [tag] may place: unlocked by its technologies or already used by one of its templates. */
    fun available(tag: String, kind: SlotKind): List<BattalionDef> {
        val researched = land.researchedOf(tag)
        val used = HashSet<String>()
        world.oob(tag)?.templates?.forEach { t -> t.allSlots.forEach { used.add(it.unit) } }
        return world.battalions.values.filter { kindOf(it.id) == kind && (it.id in used || land.defs.subunitUnlocked(it.id, researched)) }
            .sortedWith(compareByDescending<BattalionDef> { it.priority }.thenBy { it.id })
    }

    fun draftOf(t: DivisionTemplate): DesignDraft {
        val d = DesignDraft(t.name, namesGroup = t.namesGroup)
        for (s in t.regiments) d.regiments[s.x to s.y] = s.unit
        for (s in t.regimentalSupport) d.regimentalSupport[s.x] = s.unit
        for (s in t.support) d.support[s.y] = s.unit
        return d
    }

    fun templateOf(d: DesignDraft, base: DivisionTemplate? = null): DivisionTemplate {
        val reg = d.regiments.entries.sortedWith(compareBy({ it.key.first }, { it.key.second })).map { TemplateSlot(it.value, it.key.first, it.key.second) }
        val rs = d.regimentalSupport.entries.sortedBy { it.key }.map { TemplateSlot(it.value, it.key, 0) }
        val sp = d.support.entries.sortedBy { it.key }.map { TemplateSlot(it.value, 0, it.key) }
        return DivisionTemplate(d.name, reg, sp, d.namesGroup ?: base?.namesGroup, base?.isLocked ?: false, base?.overrideModel, base?.priority, rs)
    }

    /** Group of a regiment column (the group of its battalions), or null for an empty column. */
    fun columnGroup(d: DesignDraft, x: Int): String? = d.regiments.entries.firstOrNull { it.key.first == x }?.value?.let { world.battalions[it]?.group }

    /** Why [unit] cannot go in the slot, or null when it can. Rows and columns must be next to filled ones ([place] keeps them packed). */
    fun whyNot(tag: String, d: DesignDraft, kind: SlotKind, x: Int, y: Int, unit: String, avail: Set<String>? = null): String? {
        val def = world.battalions[unit] ?: return "Unknown unit"
        if (kindOf(unit) != kind) return "Does not fit this slot"
        if (!(unit in (avail ?: available(tag, kind).map { it.id }.toSet()))) return "Not researched"
        when (kind) {
            SlotKind.REGIMENT -> {
                if (x >= ld.maxBrigadeWidth || y >= ld.maxBrigadeHeight) return "Outside the grid"
                if (x > d.columns) return "Fill the columns from the left"
                if (y > d.columnSize(x)) return "Fill the column from the top"
                val others = d.regiments.filter { it.key.first == x && it.key.second != y }.values
                val g = others.firstOrNull()?.let { world.battalions[it]?.group }
                if (g != null && g != def.group) return "A column holds one kind of battalion ($g)"
            }
            SlotKind.SUPPORT -> {
                if (y >= ld.maxSupportHeight || x >= ld.maxSupportWidth) return "Outside the grid"
                if (y > d.support.size) return "Fill the support slots from the top"
            }
            SlotKind.REGIMENTAL_SUPPORT -> {
                if (x >= ld.maxRegSupportWidth) return "Outside the grid"
                val need = ld.regSupportRequired.firstOrNull()?.toInt() ?: 3
                if (d.columnSize(x) < need) return "Needs $need battalions in the column"
                val g = columnGroup(d, x)
                if (def.allowedGroups.isNotEmpty() && g != null && g !in def.allowedGroups) return "Not for $g columns"
            }
            SlotKind.NONE -> return "Does not fit any slot"
        }
        return null
    }

    /** Put [unit] in the slot, keeping the grids packed; returns an error or null. */
    fun place(tag: String, d: DesignDraft, kind: SlotKind, x: Int, y: Int, unit: String, avail: Set<String>? = null): String? {
        whyNot(tag, d, kind, x, y, unit, avail)?.let { return it }
        when (kind) {
            SlotKind.REGIMENT -> d.regiments[x to y] = unit
            SlotKind.SUPPORT -> d.support[y] = unit
            SlotKind.REGIMENTAL_SUPPORT -> d.regimentalSupport[x] = unit
            SlotKind.NONE -> {}
        }
        return null
    }

    /** Empty a slot and close the gap (the rows below move up, an empty column closes, regimental support of a column that got too small goes). */
    fun clear(d: DesignDraft, kind: SlotKind, x: Int, y: Int) {
        when (kind) {
            SlotKind.REGIMENT -> {
                if (d.regiments.remove(x to y) == null) return
                var r = y + 1
                while (d.regiments.containsKey(x to r)) { d.regiments[x to r - 1] = d.regiments.remove(x to r)!!; r++ }
                if (d.columnSize(x) == 0) {
                    d.regimentalSupport.remove(x)
                    for (cx in x + 1..d.columns + 1) {
                        for (cy in 0 until ld.maxBrigadeHeight) d.regiments.remove(cx to cy)?.let { u -> d.regiments[cx - 1 to cy] = u }
                        d.regimentalSupport.remove(cx)?.let { u -> d.regimentalSupport[cx - 1] = u }
                    }
                } else {
                    val need = ld.regSupportRequired.firstOrNull()?.toInt() ?: 3
                    if (d.columnSize(x) < need) d.regimentalSupport.remove(x)
                }
            }
            SlotKind.SUPPORT -> {
                if (d.support.remove(y) == null) return
                var r = y + 1
                while (d.support.containsKey(r)) { d.support[r - 1] = d.support.remove(r)!!; r++ }
            }
            SlotKind.REGIMENTAL_SUPPORT -> d.regimentalSupport.remove(x)
            SlotKind.NONE -> {}
        }
    }

    fun validate(tag: String, d: DesignDraft): String? {
        if (d.name.isBlank()) return "The template needs a name"
        if (d.regiments.isEmpty()) return "Place at least one battalion"
        if (d.columns > ld.maxBrigadeWidth) return "Too many columns"
        return null
    }

    /** Army experience that saving [d] over [old] (null = a new template) costs; see the class comment for the rule. */
    fun xpCost(old: DivisionTemplate?, d: DesignDraft): Double {
        val oldD = old?.let { draftOf(it) }
        val oldCols = oldD?.columns ?: 0
        var cost = 0.0
        cost += Math.max(0, d.columns - oldCols) * ld.columnCost
        cost += Math.max(0, d.support.size - (oldD?.support?.size ?: 0)) * ld.supportSlotCost
        cost += Math.max(0, d.regimentalSupport.size - (oldD?.regimentalSupport?.size ?: 0)) * ld.supportSlotCost * ld.regSupportCostMult
        if (oldD != null) for (x in 0 until Math.min(oldCols, d.columns)) {
            fun col(dd: DesignDraft) = dd.regiments.filter { it.key.first == x }.entries.sortedBy { it.key.second }.map { it.value }
            if (col(oldD) != col(d)) cost += ld.columnChangeCost
        }
        return cost
    }

    private fun unitsOf(t: DivisionTemplate) = t.allSlots.map { it.unit }.sorted()

    /**
     * Save [d]: a new template, or [oldName]'s replaced. Costs army experience (see [xpCost]); divisions of the old template switch to the new one.
     * Returns the cost and the saved template, or an error text.
     */
    fun save(tag: String, d: DesignDraft, oldName: String?, baselineName: String? = oldName): Result {
        val oob = world.oob(tag) ?: return Result("This country has no army")
        validate(tag, d)?.let { return Result(it) }
        val old = oldName?.let { oob.template(it) }
        if (old?.isLocked == true) return Result("This template is locked")
        if (d.name != oldName && oob.template(d.name) != null) return Result("A template with that name exists")
        if (old != null && old.name != d.name && trainingUses(tag, old.name)) return Result("A division of this template is in training: it cannot be renamed yet")
        val cost = xpCost(baselineName?.let { oob.template(it) }, d)
        val lc = land.country(tag)
        if (lc.xp + 1e-9 < cost) return Result("Needs ${Math.ceil(cost).toInt()} army experience (you have ${lc.xp.toInt()})", cost)
        val t = templateOf(d, old)
        if (cost > 0.0) land.spendXp(tag, cost)
        if (old != null && old.name != t.name) {
            oob.removeTemplate(old.name)
            if (oob.isOriginal(old)) lc.deletedTemplates.add(old.name) else lc.customTemplates.remove(old.name)
        }
        oob.putTemplate(t)
        lc.customTemplates.add(t.name); lc.deletedTemplates.remove(t.name)
        if (old != null) swapDivisions(tag, old, t)
        land.version++
        return Result(null, cost, t)
    }

    private fun swapDivisions(tag: String, old: DivisionTemplate, new: DivisionTemplate) {
        val changed = unitsOf(old) != unitsOf(new)
        for (dv in world.divisionsOf(tag)) {
            if (dv.template !== old) continue
            dv.template = new
            if (changed) { dv.experience *= (1.0 - ld.templateChangeExpDrop).coerceIn(0.0, 1.0); dv.organisation *= 0.5 }
            dv.statsCache = null; dv.statsKey = Long.MIN_VALUE
        }
        world.version++
    }

    /** Delete a template nobody uses (no division, none in training). Original templates are remembered as deleted. */
    fun delete(tag: String, name: String): String? {
        val oob = world.oob(tag) ?: return "No army"
        val t = oob.template(name) ?: return "Unknown template"
        if (t.isLocked) return "This template is locked"
        if (world.divisionsOf(tag).any { it.template === t }) return "Divisions use this template"
        if (trainingUses(tag, name)) return "A division of this template is in training"
        val lc = land.country(tag)
        oob.removeTemplate(name)
        if (oob.isOriginal(t)) lc.deletedTemplates.add(name) else lc.customTemplates.remove(name)
        land.version++
        return null
    }

    /** A free name based on [base] ("Name 2", "Name 3"...). */
    fun uniqueName(tag: String, base: String): String {
        val oob = world.oob(tag)
        if (oob?.template(base) == null) return base
        val stem = base.replace(Regex(" \\d+$"), "")
        var n = 2
        while (oob.template("$stem $n") != null) n++
        return "$stem $n"
    }

    companion object {
        val REGIMENT_GROUPS = setOf("infantry", "mobile", "armor", "combat_support", "mobile_combat_support", "armor_combat_support")
    }
}
