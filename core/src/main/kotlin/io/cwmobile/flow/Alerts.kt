package io.cwmobile.flow

import io.cwmobile.data.DataRoot

/** Alert categories of `common/alerts.txt`: HIGH alerts glow red, MEDIUM yellow, LOW have no glow (as the game's alert icons do). */
enum class AlertCategory { HIGH, MEDIUM, LOW }

/** What a tap on an alert does. [panel] ids are the ones of the game screen's panels (the top bar buttons). */
sealed class AlertAction {
    class OpenPanel(val panel: String) : AlertAction()
    /** Open the national focus tree. */
    object OpenFocus : AlertAction()
    /** Select (and centre the map on) the next division the alert is about. */
    object SelectDivision : AlertAction()
    /** Select the next province with enemy troops in it. */
    object SelectHostile : AlertAction()
}

/**
 * The alerts of the PC top area, one per condition. [key] is the alert name of `common/alerts.txt` (its category is read from the user's
 * file), [locKey] the base of the title / description texts of `localisation alerts_l_(language).yml` (`<locKey>_instant`, `<locKey>_delayed`),
 * [frame] the frame of the game's own `GFX_global_alert_icons` strip (interface/alerts.gfx) and [fallback] the category when the file is missing.
 */
enum class AlertId(val key: String, val locKey: String, val frame: Int, val fallback: AlertCategory, val title: String, val action: AlertAction) {
    NO_FOCUS("alert_select_focus", "alert_no_goal", 1, AlertCategory.LOW, "No Active Goal", AlertAction.OpenFocus),
    NO_RESEARCH("alert_no_research", "alert_no_research", 0, AlertCategory.LOW, "Research Slot Available", AlertAction.OpenPanel("tech")),
    FREE_CIV("alert_free_civilian_factories", "alert_free_civilian_factories", 7, AlertCategory.LOW, "Free Civilian Factories", AlertAction.OpenPanel("construction")),
    FREE_MIL("alert_free_military_factories", "alert_free_military_factories", 5, AlertCategory.LOW, "Free Military Factories", AlertAction.OpenPanel("production")),
    NO_PRODUCTION("alert_no_equipment_production", "alert_no_equipment_production", 41, AlertCategory.LOW, "No equipment production", AlertAction.OpenPanel("production")),
    NO_EQUIPMENT("alert_timed_activity_low_equipment", "ALERT_DIVISION_NO_EQUIPMENT", 34, AlertCategory.HIGH, "Missing Equipment Production", AlertAction.OpenPanel("production")),
    NOT_TRAINING("alert_not_training_divisions", "alert_not_training_divisions", 15, AlertCategory.LOW, "Not training divisions", AlertAction.OpenPanel("deployment")),
    DECISIONS("alert_decision_new", "alert_decision_new", 42, AlertCategory.LOW, "Decisions Available", AlertAction.OpenPanel("decisions")),
    DECISION_TIMEOUT("alert_decision_timeout", "alert_decision_timeout", 43, AlertCategory.LOW, "Events or Decisions Timeout", AlertAction.OpenPanel("decisions")),
    PICK_IDEA("alert_pick_new_idea", "alert_pick_new_idea", 9, AlertCategory.LOW, "Modify government", AlertAction.OpenPanel("politics")),
    UNASSIGNED("alert_unassigned_divisions", "alert_unassigned_divisions", 27, AlertCategory.LOW, "Unassigned divisions", AlertAction.SelectDivision),
    LOW_SUPPLY("alert_low_supply", "alert_low_supply", 10, AlertCategory.MEDIUM, "Low Supplies", AlertAction.OpenPanel("logistics")),
    VERY_LOW_SUPPLY("alert_very_low_supply", "alert_very_low_supply", 10, AlertCategory.HIGH, "Very low supplies", AlertAction.OpenPanel("logistics")),
    FEW_MANPOWER("alert_few_manpower", "alert_few_manpower", 26, AlertCategory.HIGH, "Low Manpower!", AlertAction.OpenPanel("deployment")),
    LACK_RESOURCES("alert_lack_of_resources", "alert_lack_of_resources", 66, AlertCategory.HIGH, "Lack of resources", AlertAction.OpenPanel("trade")),
    HOSTILE_TROOPS("alert_hostile_troops", "alert_hostile_troops", 2, AlertCategory.MEDIUM, "Hostile Troops", AlertAction.SelectHostile),
    AVAILABLE_WARGOAL("alert_available_wargoal", "alert_available_wargoal", 11, AlertCategory.LOW, "Available war goal", AlertAction.OpenPanel("diplomacy")),
    ENEMY_WARGOAL("alert_enemy_generate_wargoal", "alert_enemy_generate_wargoal", 12, AlertCategory.HIGH, "Justification of war goals against us", AlertAction.OpenPanel("diplomacy")),
}

/**
 * The facts the alert rules read, filled from the running game by [io.cwmobile.flow.AlertCollector] and by the tests directly.
 * Lists hold the names shown in the tooltip lines.
 */
class AlertFacts {
    var hasFocusTree = false
    var focusAvailable = false
    var focusActive = false
    var freeResearchSlots = 0
    var freeCiv = 0
    var freeMil = 0
    var militaryFactories = 0
    var productionLines = 0
    var shortageArchetype: String? = null
    var divisionsLackingEquipment = 0
    var queuedWaiting = 0
    var trainingJobs = 0
    var manpower = 0.0
    var manpowerFloor = FEW_MANPOWER
    var atWar = false
    var decisions: List<String> = emptyList()
    var decisionsTimeout: List<Pair<String, Int>> = emptyList()
    var ideaChoices: List<String> = emptyList()
    var unassignedDivisions = 0
    var lowSupplyDivisions = 0
    var veryLowSupplyDivisions = 0
    var resourceDeficits: List<String> = emptyList()
    var hostileProvinces = 0
    var availableWargoals: List<String> = emptyList()
    var enemyWargoals: List<String> = emptyList()

    companion object {
        /** ENGINE value: the game has no number for `alert_few_manpower` in the files, so two divisions' worth of men (about 20000) stands in. */
        const val FEW_MANPOWER = 20_000.0
        /** ENGINE value: a timed decision or event within this many days of running out raises the timeout alert. */
        const val TIMEOUT_DAYS = 14
    }
}

/** One alert on the bar: how many things it is about ([count]), the lines of its tooltip and the category. */
class Alert(val id: AlertId, val category: AlertCategory, val count: Int, val lines: List<String>) {
    /** Same alert, same count: the bar only rebuilds when this changes. */
    val signature: String get() = "${id.name}:$count:${category.name}"
}

object AlertRules {
    /** Categories of `common/alerts.txt` read from the user's install; alerts the file does not name keep their [AlertId.fallback]. */
    fun loadCategories(root: DataRoot): Map<String, AlertCategory> {
        val out = HashMap<String, AlertCategory>()
        try {
            val f = root.file("common/alerts.txt")
            if (!f.isFile) return out
            val top = root.parse(f).root.block("alerts") ?: return out
            for (n in top.keyed()) {
                val c = n.block?.string("category") ?: continue
                AlertCategory.values().firstOrNull { it.name.equals(c, true) }?.let { out[n.key ?: return@let] = it }
            }
        } catch (_: Throwable) { }
        return out
    }

    /**
     * The alerts that hold for [f], most urgent first (HIGH, MEDIUM, LOW; the order of [AlertId] inside a category).
     * SIMPLIFIED rules (the PC alerts have their own conditions in the game code, only their names and categories are in the files):
     *  - no focus: the country has a focus tree, none is running and one can be started (the engine never blocks a running focus, so the PC's blocked-focus alert has no counterpart);
     *  - research slot: a slot without a technology (PC: also only when something can be researched);
     *  - free factories: civilian factories not used by construction, trade or consumer goods / military factories not used by a line;
     *  - missing equipment: the last replenishment lacked an equipment type and divisions are below full strength, or trained divisions wait for equipment;
     *  - not training: no division in training while the country has the manpower and is at peace or war alike;
     *  - low supply: divisions with a supply level under 75% but no out-of-supply penalty, very low: divisions with a penalty;
     *  - few manpower: under [AlertFacts.manpowerFloor].
     */
    fun evaluate(f: AlertFacts, categories: Map<String, AlertCategory> = emptyMap()): List<Alert> {
        val out = ArrayList<Alert>()
        fun add(id: AlertId, count: Int, lines: List<String> = emptyList()) {
            if (count > 0) out.add(Alert(id, categories[id.key] ?: id.fallback, count, lines))
        }
        if (f.hasFocusTree && !f.focusActive && f.focusAvailable) add(AlertId.NO_FOCUS, 1)
        add(AlertId.NO_RESEARCH, f.freeResearchSlots)
        add(AlertId.FREE_CIV, f.freeCiv)
        add(AlertId.FREE_MIL, f.freeMil)
        if (f.militaryFactories > 0 && f.productionLines == 0) add(AlertId.NO_PRODUCTION, 1)
        if ((f.shortageArchetype != null && f.divisionsLackingEquipment > 0) || f.queuedWaiting > 0) {
            add(AlertId.NO_EQUIPMENT, Math.max(f.divisionsLackingEquipment, f.queuedWaiting), listOfNotNull(f.shortageArchetype))
        }
        if (f.trainingJobs == 0 && f.manpower >= f.manpowerFloor) add(AlertId.NOT_TRAINING, 1)
        add(AlertId.DECISIONS, f.decisions.size, f.decisions)
        add(AlertId.DECISION_TIMEOUT, f.decisionsTimeout.size, f.decisionsTimeout.map { (n, d) -> "$n ($d)" })
        add(AlertId.PICK_IDEA, f.ideaChoices.size, f.ideaChoices)
        add(AlertId.UNASSIGNED, f.unassignedDivisions)
        add(AlertId.LOW_SUPPLY, f.lowSupplyDivisions)
        add(AlertId.VERY_LOW_SUPPLY, f.veryLowSupplyDivisions)
        if (f.manpower < f.manpowerFloor && f.manpower >= 0.0 && f.atWar) add(AlertId.FEW_MANPOWER, 1)
        add(AlertId.LACK_RESOURCES, f.resourceDeficits.size, f.resourceDeficits)
        add(AlertId.HOSTILE_TROOPS, f.hostileProvinces)
        add(AlertId.AVAILABLE_WARGOAL, f.availableWargoals.size, f.availableWargoals)
        add(AlertId.ENEMY_WARGOAL, f.enemyWargoals.size, f.enemyWargoals)
        return out.sortedWith(compareBy<Alert>({ it.category.ordinal }, { it.id.ordinal }))
    }
}
