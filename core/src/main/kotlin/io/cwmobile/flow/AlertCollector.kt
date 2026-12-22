package io.cwmobile.flow

import io.cwmobile.economy.EconomySim
import io.cwmobile.fx.FxWorld
import io.cwmobile.game.FocusStatus
import io.cwmobile.game.GameSession
import io.cwmobile.military.WarSim

/**
 * Fills [AlertFacts] from the running game for the player's country. It reads the simulation; it changes nothing. Cheap enough to run
 * every game day or two (a division scan, the focus and decision availability checks), see the perf notes in the README.
 */
class AlertCollector(
    private val session: GameSession,
    private val economy: () -> EconomySim?,
    private val sim: () -> WarSim?,
) {
    /** Divisions standing in a province where an enemy troop stands in land the player controls, as province ids in scan order (for the "select next" action). */
    var hostileProvinces: List<Int> = emptyList(); private set
    /** Ids of the player's divisions that belong to no army, in id order (for the "select next unassigned division" action). */
    var unassigned: List<Int> = emptyList(); private set

    private var scanFacts: AlertFacts? = null
    private var scanList: List<io.cwmobile.data.DecisionDef> = emptyList()
    private var scanAt = 0
    private var scanNames = ArrayList<String>()

    /** True while the decision scan of the last [collect] is not finished. */
    val scanning: Boolean get() = scanFacts != null

    /**
     * Continue the decision scan for at most [budgetNanos]. When it is done the available decisions are put into the facts of the last
     * [collect] and that object is returned; null while there is more to do.
     */
    fun advanceDecisions(budgetNanos: Long): AlertFacts? {
        val f = scanFacts ?: return null
        val t0 = System.nanoTime()
        val fx = session.fx
        val loc = session.data.localisation
        while (scanAt < scanList.size) {
            val d = scanList[scanAt++]
            // odd data in one decision's scripts must not end the scan (or the frame): that decision just does not count
            try {
                if (!(d.targeted || d.mission || d.id.contains("debug", true)) && fx.decisionVisible(d) && fx.decisionAvailability(d) == FxWorld.Avail.YES) scanNames.add(loc.display(d.id, d.id))
            } catch (_: Exception) { }
            if (System.nanoTime() - t0 > budgetNanos) return null
        }
        f.decisions = scanNames
        scanFacts = null
        return f
    }

    /** The facts that are cheap to read, at once; the decisions follow through [advanceDecisions]. */
    fun collect(): AlertFacts {
        val f = AlertFacts()
        val t0 = System.nanoTime()
        val me = session.playerTag
        val fx = session.fx
        // focus
        val layout = session.layout
        f.hasFocusTree = layout != null
        f.focusActive = session.currentFocus != null
        if (layout != null && !f.focusActive) f.focusAvailable = layout.nodes.any { session.focusStatus(it) == FocusStatus.AVAILABLE }
        // economy
        val eco = economy()?.eco(me)
        if (eco != null) {
            f.freeResearchSlots = eco.slots.count { it.tech == null }
            f.freeCiv = Math.max(0, Math.max(0, eco.civFree - Math.ceil(eco.tradePaid).toInt() - eco.repairFactories + Math.floor(eco.tradeGained).toInt()) - eco.civUsed)
            f.militaryFactories = eco.mil
            f.freeMil = Math.max(0, eco.mil - eco.used())
            f.productionLines = eco.lines.size
            f.shortageArchetype = eco.shortage
            f.queuedWaiting = eco.training.count { it.waiting }
            f.trainingJobs = eco.training.size
            f.manpower = eco.manpower
            f.resourceDeficits = eco.deficit.filter { it.value >= 1.0 }.keys.map { fx.data.localisation.display(it, it) }.sorted()
        } else f.manpower = -1.0
        // units
        val sm = sim()
        if (sm != null) {
            f.atWar = sm.wars.isAtWar(me)
            val mine = sm.world.divisionsOf(me)
            val book = sm.armies.book
            val un = ArrayList<Int>()
            var lacking = 0; var low = 0; var veryLow = 0
            for (d in mine) {
                if (book.armyOf(d.id) == null) un.add(d.id)
                if (d.strength < d.fullStrength - 0.1) lacking++
                if (d.supplyPenalty > 0.0) veryLow++ else if (d.supplyLevel < LOW_SUPPLY_LEVEL) low++
            }
            unassigned = un
            f.unassignedDivisions = un.size
            f.divisionsLackingEquipment = lacking
            f.lowSupplyDivisions = low; f.veryLowSupplyDivisions = veryLow
            // enemy divisions standing in land the player controls
            val enemies = sm.wars.enemiesOf(me)
            val hostile = LinkedHashSet<Int>()
            if (enemies.isNotEmpty()) for (d in sm.world.divisions) {
                if (d.removed || d.owner !in enemies) continue
                if (sm.territory.controller(d.province) == me) hostile.add(d.province)
            }
            hostileProvinces = hostile.toList()
            f.hostileProvinces = hostile.size
        }
        io.cwmobile.Perf.slow("alerts.units", t0)
        // decisions: their availability is the costly part (every visible decision runs trigger scripts), so the scan is sliced over frames, see [advanceDecisions]
        val loc = session.data.localisation
        f.decisionsTimeout = fx.active.values.mapNotNull { a ->
            val left = (a.until - fx.today).toInt()
            if (left in 0..AlertFacts.TIMEOUT_DAYS) loc.display(a.id, a.id) to left else null
        }
        scanFacts = f
        scanList = session.data.decisions.decisions
        scanAt = 0
        scanNames = ArrayList()
        val t2 = System.nanoTime()
        // politics: a law that can be changed or an advisor that can be hired with the political power at hand
        val pp = fx.politicalPower
        val choices = ArrayList<String>()
        for (cat in fx.laws.categories) {
            if (fx.laws.options(me, cat).any { !it.current && it.available && it.cost <= pp }) choices.add(loc.display(cat, cat.replace('_', ' ')))
        }
        if (pp >= MIN_ADVISOR_PP) {
            val pool = fx.dip.advisorPool(me)
            val slots = pool.filter { it.available && !it.hired && it.cost <= pp }.groupBy { it.advisor.slot }
            for ((slot, views) in slots) {
                if (pool.count { it.hired && it.advisor.slot == slot } < fx.dip.slotCapacity(slot)) choices.add(loc.display(slot, slot.replace('_', ' ')) + " (" + views.size + ")")
            }
        }
        f.ideaChoices = choices
        io.cwmobile.Perf.slow("alerts.politics", t2)
        // diplomacy
        val dip = fx.dip
        f.availableWargoals = (dip.goals.filter { it.actor == me }.map { it.target } + fx.state(me).wargoals.map { it.target }).distinct().map { session.data.countryName(it) }
        f.enemyWargoals = dip.justifying.values.filter { it.target == me }.map { session.data.countryName(it.actor) }
        return f
    }

    companion object {
        /** ENGINE value: a division below this supply level (0..1) counts as low on supplies (the PC alert has its own limit in the code). */
        const val LOW_SUPPLY_LEVEL = 0.75
        /** ENGINE value: advisors are only looked for above this political power, since the pool scan is the costly part. */
        const val MIN_ADVISOR_PP = 50.0
    }
}
