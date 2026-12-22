package io.cwmobile.fx

import io.cwmobile.economy.EconomySim

/** A reference to a game entity kept in event targets, arrays and variables: 'C' country (id = tag), 'S' state (id = state id), 'H' character (id = character id). */
data class Ref(val kind: Char, val id: String) {
    fun encode() = "$kind:$id"
    companion object {
        fun decode(t: String): Ref? = if (t.length > 2 && t[1] == ':' && t[0] in "CSH") Ref(t[0], t.substring(2)) else null
    }
}

/** What one top level run of script (a focus reward, an event option, a decision...) shares between all its scopes: temporary variables and local event targets. */
class RunCtx {
    val temps = HashMap<String, Double>()
    val targets = HashMap<String, Ref>()
    /** Names of temp arrays are kept in [arrays] with the "temp:" prefix. */
    val arrays = HashMap<String, MutableList<String>>()
    var loopBreak = false
    var steps = 0
}

/**
 * The scope an effect or trigger runs in. [tag] is the country in scope (the owner when a state is in scope), [state] the state id
 * when a state scope is active, [char] the character id when a character scope is active, [root] the country the whole script started
 * for, [from] the country that sent an event or the enclosing country scope, [prev] the country scope this one was entered from.
 * [prevScope] / [fromScope] / [rootScope] are the same links as whole scopes (so `PREV.PREV`, `FROM.FROM` and `ROOT.owner` work); when a
 * caller only gave the strings they are built on demand. [ctx] is shared by every scope of one run.
 */
class Scope(
    val tag: String, val root: String = tag, val from: String? = null, val state: Int? = null, val prev: String? = null,
    val char: String? = null, val ctx: RunCtx = RunCtx(),
    private val prevLink: Scope? = null, private val fromLink: Scope? = null, private val rootLink: Scope? = null,
) {
    fun country(t: String) = Scope(t, root, from, null, tag, null, ctx, this, fromLink, rootLink ?: rootScope)
    fun state(id: Int, owner: String?) = Scope(owner ?: tag, root, from, id, tag, null, ctx, this, fromLink, rootLink ?: rootScope)
    fun character(id: String, owner: String?) = Scope(owner ?: tag, root, from, null, tag, id, ctx, this, fromLink, rootLink ?: rootScope)
    /** The scope this one was entered from (a country scope built from [prev] when only the string is known). */
    val prevScope: Scope? get() = prevLink ?: prev?.let { Scope(it, root, from, null, null, null, ctx) }
    val fromScope: Scope? get() = fromLink ?: from?.let { Scope(it, root, null, null, null, null, ctx) }
    /** True for the scope of a state or unit leader event: ROOT is the state / character itself. */
    var rootIsThis = false
    val rootScope: Scope get() = if (rootIsThis) this else rootLink ?: if (root == tag && state == null && char == null) this else Scope(root, root, from, null, null, null, ctx)
    /** The same scope with FROM set to [f] (a decision's target: a country or a state). */
    fun withFrom(f: Scope) = Scope(tag, root, f.tag, state, prev, char, ctx, prevLink, f, rootLink)
    /** The same scope with another run context (events fired from an effect start a fresh run). */
    fun fresh() = Scope(tag, root, from, state, prev, char, RunCtx(), prevLink, fromLink, rootLink)
    fun ref(): Ref = when { char != null -> Ref('H', char); state != null -> Ref('S', state.toString()); else -> Ref('C', tag) }
    override fun toString() = "Scope($tag${if (state != null) "/state $state" else ""}${if (char != null) "/char $char" else ""}, root=$root)"
}

/** A pending `add_tech_bonus`: the next [uses] researches matching [categories] / [techs] get [bonus] extra speed. */
class TechBonus(val bonus: Double, var uses: Int, val categories: List<String>, val techs: List<String>, val name: String?)

/** A wargoal created by `create_wargoal` (recorded; the war simulation does not need one to declare war). */
class Wargoal(val type: String, val target: String)

/** Per-country scripted state. The player's [completed] set is the session's own set. */
class CState(val tag: String) {
    var pp = 0.0
    /** Stability and war support are base + [stabAdd] + the `*_factor` of the ideas, clamped to 0..1. */
    var stabBase = 0.5
    var wsBase = 0.1
    var stabAdd = 0.0
    var wsAdd = 0.0
    var exists = true
    val ideas = LinkedHashSet<String>()
    val flags = LinkedHashSet<String>()
    /** Flag -> epoch day it expires (flags set with `days`). */
    val flagExpiry = HashMap<String, Long>()
    var completed = LinkedHashSet<String>()
    /** Current focus and its progress for AI countries (the player's live in the session). */
    var focus: String? = null
    var focusDays = 0
    /** Epoch day the AI focus code last ran for this country (it catches up when a day's time budget ran out). */
    var aiDay = Long.MIN_VALUE
    val vars = HashMap<String, Double>()
    var overlord: String? = null
    /** Idea -> epoch day it is removed (`add_timed_idea`). */
    val timedIdeas = LinkedHashMap<String, Long>()
    /** Dynamic modifier -> epoch day it ends (Long.MAX_VALUE when permanent). */
    val dynMods = LinkedHashMap<String, Long>()
    val techBonuses = ArrayList<TechBonus>()
    val wargoals = ArrayList<Wargoal>()
    /** Cached sum of the numeric modifiers of ideas, dynamic modifiers and active decisions. */
    var mods: Map<String, Double> = emptyMap()
    var modsDirty = true
    /** Epoch day the AI looks for a focus again (not saved). */
    var nextPick = Long.MIN_VALUE
}

/** What the script interpreter needs from the running game (implemented over the map model and the simulations). */
interface FxHost {
    fun economy(): EconomySim?
    fun declareWar(attacker: String, defender: String): Boolean
    fun annex(target: String, by: String, transferTroops: Boolean)
    fun atWar(tag: String): Boolean
    fun atWarWith(a: String, b: String): Boolean
    fun enemies(tag: String): Set<String>
    fun ownedStates(tag: String): List<Int>
    /** States [tag] controls (owned or not). */
    fun controlledStates(tag: String): List<Int> = ownedStates(tag).filter { stateController(it) == tag }
    /** Land neighbours of a state (states sharing a land border). */
    fun stateNeighbours(state: Int): List<Int> = emptyList()
    /** Set the controller of every province of [state] to [tag]. */
    fun setStateController(state: Int, tag: String) {}
    fun stateOwner(state: Int): String?
    /** Country controlling all provinces of the state (null when mixed). */
    fun stateController(state: Int): String?
    fun transferState(state: Int, to: String)
    // ---- the army: templates, units, wars joined by script (SIMPLIFIED, see EffectsMilitary)
    /** `division_template`: define (or replace) a template of [tag]. */
    fun defineTemplate(tag: String, def: io.cwmobile.script.Block): Boolean = false
    /** `delete_unit_template_and_units`: remove the template and disband (or just drop) the divisions that use it. */
    fun removeTemplate(tag: String, name: String): Boolean = false
    fun lockTemplate(tag: String, name: String, locked: Boolean): Boolean = false
    /** `add_units_to_division_template`. */
    fun extendTemplate(tag: String, def: io.cwmobile.script.Block): Boolean = false
    /** `create_unit`: [count] divisions of [template] for [tag] in [province]. Returns how many were made. */
    fun createUnits(tag: String, template: String, name: String?, count: Int, province: Int, experience: Double, equipment: Double): Int = 0
    /** `load_oob`: templates and divisions of `history/units/<file>.txt` for [tag]. */
    fun loadOob(tag: String, file: String): Boolean = false
    /** `add_to_war`: [tag] joins the war in which [ally] fights [enemy], on the side of [ally]; false when there is none. */
    fun joinWarOf(tag: String, ally: String, enemy: String): Boolean = false
    /** A land province to put units in for [state] (null when none). */
    fun provinceOfState(state: Int): Int? = null
    fun capitalProvince(tag: String): Int? = null
    /** Move the divisions of [from] that stand in [states] to [to]; returns how many moved. */
    fun transferDivisionsIn(states: Collection<Int>, from: String, to: String): Int = 0
    /** True when [tag] has a division template named [name]. */
    fun hasTemplate(tag: String, name: String): Boolean = false
    /** `transfer_units_fraction`: [fraction] of the divisions of [from] now belong to [to]. Returns how many moved. */
    fun transferFraction(from: String, to: String, fraction: Double): Int = 0
    /** Disband divisions of [tag] on request (`delete_unit`, `delete_units`). */
    fun disband(tag: String, count: Int, state: Int?): Int = 0
    /** Army experience of [tag] (0 when the land systems do not exist). */
    fun armyExperience(tag: String): Double = 0.0
    fun hasDoctrine(tag: String, id: String): Boolean = false
    /** `retire_character`: a land commander of [tag] stops serving. */
    fun retireCharacter(tag: String, id: String) {}
    fun capitulated(tag: String): Boolean
    /** All countries that own at least one state. */
    fun liveCountries(): Set<String>
    /** True when [tag] is the attacker of a running war. */
    fun isAggressor(tag: String): Boolean = false
    /** Countries owning land next to [tag]'s land. */
    fun neighbours(tag: String): Set<String> = emptySet()
    /** End the war between [a] and [b] with a white peace; false when they are not at war. */
    fun whitePeace(a: String, b: String): Boolean = false
    /**
     * Peace conference result: [transfers] gives states (state -> new owner); what is left of [loser] is handed back to it and the winners
     * stop occupying it; its capitulation ends when it still owns land.
     */
    fun settlePeace(loser: String, winners: Collection<String>, transfers: Map<Int, String>) {}
    /** Divisions of [tag] that exist (rough strength of an army, for AI decisions); 0 when unknown. */
    fun divisionCount(tag: String): Int = 0
    /** Men in the divisions of [tag] (nominal manpower of the templates, see MapHost): what `has_army_manpower` asks. 0 when unknown. */
    fun armyManpower(tag: String): Double = 0.0
    /** Pieces of equipment of archetype [archetype] bound in the divisions of [tag] (`num_equipment_in_armies`). */
    fun equipmentInArmies(tag: String, archetype: String): Double = 0.0
    /** `army_experience`: add (or take) army experience; false when the land systems do not exist yet. */
    fun addArmyExperience(tag: String, amount: Double): Boolean = false
    /** `set_grand_doctrine`: the country's land grand doctrine becomes [id]. */
    fun setGrandDoctrine(tag: String, id: String): Boolean = false
    /** `recruit_character`: the character joins the country's officer corps (land commanders only). */
    fun recruitCharacter(tag: String, id: String): Boolean = false
}

/** Event waiting for its delay ([due] is an epoch day) before it reaches [tag]. */
class SchedEvent(val id: String, val tag: String, val from: String?, val due: Long, val news: Boolean, val targets: Map<String, Ref> = emptyMap())

/** A live event the player has to answer: the window shows it, choosing option [i] runs that option's effects. */
class LiveEvent(val id: String, val tag: String, val from: String?, val targets: Map<String, Ref> = emptyMap())

/** Taken decision of the player: [until] is the epoch day it ends (0 = instant, no timer). */
class ActiveDecision(val id: String, val until: Long)
