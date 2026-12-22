package io.cwmobile.military

import io.cwmobile.data.DataRoot
import io.cwmobile.script.Block
import io.cwmobile.script.Node
import io.cwmobile.script.Op
import java.util.Random

/**
 * One combat tactic of `common/combat_tactics.txt`. The numbers are the file's own:
 * [attacker] / [defender] change the damage the attacking / defending side deals, [combatWidth] the combat width of the battle
 * (a fraction, 0.5 = 50 percent wider), [attackerOrgDamage] / [defenderOrgDamage] the organisation damage that side deals,
 * [attackerSpeed] the speed of the attackers (shown, not simulated). [phase] is the phase the battle moves to when the tactic is used
 * (null = unchanged, "" = back to the standard phase); [displayPhase] is the phase the tactic belongs to.
 */
class TacticDef(
    val id: String,
    val isAttacker: Boolean,
    val trigger: Block?,
    /** `active = yes`: usable without being enabled by a doctrine (`enable_tactic`). Absent counts as yes. */
    val active: Boolean,
    val onlyShowFor: String?,
    val baseFactor: Double,
    /** The `modifier = { add/factor = x <conditions> }` blocks of `base`. */
    val baseMods: List<Block>,
    val picture: String,
    val counteredBy: String?,
    val phase: String?,
    val displayPhase: String?,
    val combatWidth: Double,
    val attacker: Double,
    val defender: Double,
    val attackerSpeed: Double,
    val attackerOrgDamage: Double,
    val defenderOrgDamage: Double,
) {
    /** Path of the tactic's icon in the user's install (`gfx/interface/landcombat/tactics/<picture>.dds`). */
    val iconPath: String get() = "gfx/interface/landcombat/tactics/$picture.dds"
}

/** The tactics and phases of the install. */
class TacticDefs(val tactics: Map<String, TacticDef>, val phases: List<String>) {
    operator fun get(id: String?): TacticDef? = if (id == null) null else tactics[id]

    companion object {
        fun load(root: DataRoot): TacticDefs {
            val doc = try { root.parse("common/combat_tactics.txt").root } catch (_: Throwable) { return TacticDefs(emptyMap(), emptyList()) }
            val phases = doc.block("phases")?.items() ?: emptyList()
            val out = LinkedHashMap<String, TacticDef>()
            for (n in doc.keyed()) {
                val id = n.key ?: continue
                if (!id.startsWith("tactic_")) continue
                val b = n.block ?: continue
                val base = b.block("base")
                val phaseNode = b.scalar("phase")?.text?.let { if (it == "no") "" else it }
                out[id] = TacticDef(
                    id, b.bool("is_attacker") ?: false, b.block("trigger"), b.bool("active") ?: true, b.string("only_show_for"),
                    base?.double("factor") ?: 1.0, base?.blocks("modifier") ?: emptyList(), b.string("picture") ?: "attack", b.string("countered_by"),
                    phaseNode, b.string("display_phase"), b.double("combat_width") ?: 0.0, b.double("attacker") ?: 0.0, b.double("defender") ?: 0.0,
                    b.double("attacker_movement_speed") ?: 0.0, b.double("attacker_org_damage_modifier") ?: 0.0, b.double("defender_org_damage_modifier") ?: 0.0,
                )
            }
            return TacticDefs(out, phases)
        }
    }
}

/**
 * What the triggers of a tactic can ask about one side of a battle (the scope is the side's commander and its country).
 * [skill] is the commander's level, [skillAdvantage] its level minus the enemy commander's level.
 */
class TacticCtx(
    val isAttacker: Boolean,
    val phase: String,
    val skill: Int,
    val skillAdvantage: Int,
    val traits: Set<String>,
    val hardness: Double,
    val frontageFull: Boolean,
    val hasReserves: Boolean,
    val artilleryRatio: Double,
    val terrain: String?,
    val riverCrossing: Boolean,
    val tag: String,
    /** Tactics the country has enabled (doctrines); `has_tactic` looks here. */
    val enabled: Set<String>,
    val provinceVp: Int,
    val unitTypes: Set<String>,
)

/** Evaluates the trigger language of `combat_tactics.txt` (only the triggers that file uses; anything else counts as false and is recorded in [unknown]). */
object TacticTriggers {
    val unknown = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun cmp(op: Op, a: Double, b: Double): Boolean = when (op) {
        Op.GT -> a > b + 1e-9
        Op.LT -> a < b - 1e-9
        Op.GE -> a >= b - 1e-9
        Op.LE -> a <= b + 1e-9
        Op.NE -> Math.abs(a - b) > 1e-9
        else -> Math.abs(a - b) <= 1e-9
    }

    fun holds(b: Block?, c: TacticCtx): Boolean = b == null || b.entries.all { node(it, c) }

    private fun yes(n: Node): Boolean = (n.value as? io.cwmobile.script.Scalar)?.asBool() ?: true

    private fun node(n: Node, c: TacticCtx): Boolean {
        val k = n.key ?: return true
        val v = n.value
        val num = (v as? io.cwmobile.script.Scalar)?.asDouble()
        val txt = (v as? io.cwmobile.script.Scalar)?.text
        return when (k) {
            "is_attacker" -> yes(n) == c.isAttacker
            "phase" -> (if (txt == "no") "" else txt) == c.phase
            "skill" -> num != null && cmp(n.op, c.skill.toDouble(), num)
            "skill_advantage" -> num != null && cmp(n.op, c.skillAdvantage.toDouble(), num)
            "has_trait" -> txt != null && txt in c.traits
            "hardness" -> num != null && cmp(n.op, c.hardness, num)
            "frontage_full" -> yes(n) == c.frontageFull
            "has_reserves" -> yes(n) == c.hasReserves
            "has_artillery_ratio" -> num != null && cmp(n.op, c.artilleryRatio, num)
            "is_fighting_in_terrain" -> txt == c.terrain
            "has_combat_modifier" -> txt == "river_crossing" && c.riverCrossing
            "tag" -> txt == c.tag
            "province_vp" -> num != null && cmp(n.op, c.provinceVp.toDouble(), num)
            "has_unit_type" -> txt != null && txt in c.unitTypes
            "always" -> yes(n)
            "tooltip" -> true
            "OR" -> (v as? Block)?.let { bl -> bl.entries.any { node(it, c) } } ?: false
            "AND" -> (v as? Block)?.let { holds(it, c) } ?: false
            "NOT" -> (v as? Block)?.let { bl -> !holds(bl, c) } ?: false
            "NOR" -> (v as? Block)?.let { bl -> bl.entries.none { node(it, c) } } ?: false
            "custom_trigger_tooltip" -> (v as? Block)?.let { holds(it, c) } ?: true
            // OWNER = { ... }: the country; the only trigger the file asks it is has_tactic
            "OWNER" -> (v as? Block)?.let { holds(it, c) } ?: false
            "has_tactic" -> txt != null && txt in c.enabled
            else -> { unknown.add(k); false }
        }
    }

    /** Weight of a tactic in the weighted random pick: `base.factor`, then each `modifier` whose conditions hold adds its `add` and/or multiplies by its `factor`. */
    fun weight(t: TacticDef, c: TacticCtx): Double {
        var w = t.baseFactor
        for (m in t.baseMods) {
            val conds = Block(m.entries.filter { it.key != "add" && it.key != "factor" })
            if (!holds(conds, c)) continue
            m.double("add")?.let { w += it }
            m.double("factor")?.let { w *= it }
        }
        return Math.max(0.0, w)
    }
}

/** The tactics a side picked in a battle and what they do. [countered]: the enemy's tactic is the one this tactic is `countered_by`, so its effects are void. */
class TacticPick(val id: String, val countered: Boolean)

/**
 * Tactic selection and effects for land battles, from `common/combat_tactics.txt`, `NMilitary` and the commanders. SIMPLIFICATIONS, not the PC rules:
 *  - Every `TACTIC_SWAP_FREQUENCEY` (12) hours, starting at the first hour, each side picks a tactic by weighted random among the tactics of its role
 *    whose trigger holds in the battle's current phase and that its country can use (`active = yes`, or enabled by a doctrine `enable_tactic`).
 *    The weight is the tactic's `base` block, times `1 + preferred weight` of a country that prefers it.
 *  - The side whose commander has the higher level picks second and, with `skill advantage x INITIATIVE_PICK_COUNTER_ADVANTAGE_FACTOR` probability,
 *    takes a tactic that counters the enemy's pick (a tactic whose id is the enemy tactic's `countered_by`) when it has one.
 *  - A tactic that is countered loses all its effects (the PC reduces them in other ways). A side without a commander has level 0.
 *  - Effects: the damage each side deals is multiplied by `1 + sum of the picked tactics' attacker/defender values`; combat width by `1 + their combat_width`;
 *    organisation damage dealt by `1 + the org damage modifiers`. `attacker_movement_speed` is shown in the window but not simulated.
 *  - A tactic with a `phase` moves the battle to that phase at once; the next picks are made in the new phase (the attacker's wins when both change it).
 */
class TacticSystem(val defs: TacticDefs, val swapHours: Int, val counterFactor: Double, val preferredWeight: Double = 0.25) {
    /** Country -> tactics its doctrines enabled (set by the app: [LandSystems.enabledTactics]). */
    var enabledOf: (String) -> Set<String> = { emptySet() }
    /** Country -> its preferred tactic (null: none). */
    var preferredOf: (String) -> String? = { null }
    /** Country modifier `tactic_<id>_preferred_weight_factor` and the like. */
    var weightFactorOf: (String, String) -> Double = { _, _ -> 0.0 }

    /** Tactics a country can use as [attacker] in [ctx]'s situation, with weights. */
    fun eligible(ctx: TacticCtx): List<Pair<TacticDef, Double>> {
        val out = ArrayList<Pair<TacticDef, Double>>()
        for (t in defs.tactics.values) {
            if (t.isAttacker != ctx.isAttacker) continue
            if (t.onlyShowFor != null && t.onlyShowFor != ctx.tag) continue
            if (!t.active && t.id !in ctx.enabled) continue
            if (!TacticTriggers.holds(t.trigger, ctx)) continue
            var w = TacticTriggers.weight(t, ctx)
            if (preferredOf(ctx.tag) == t.id) w *= 1.0 + preferredWeight
            w *= Math.max(0.0, 1.0 + weightFactorOf(ctx.tag, t.id))
            if (w > 0.0) out.add(t to w)
        }
        return out
    }

    private fun weighted(list: List<Pair<TacticDef, Double>>, rng: Random): TacticDef? {
        if (list.isEmpty()) return null
        var r = rng.nextDouble() * list.sumOf { it.second }
        for ((t, w) in list) { r -= w; if (r <= 0.0) return t }
        return list.last().first
    }

    /**
     * Pick the tactics of both sides ([a] attackers, [d] defenders). [adv] is the attacker's skill minus the defender's. Returns (attacker, defender) tactics
     * with the countered flags set.
     */
    fun pick(a: TacticCtx, d: TacticCtx, adv: Int, rng: Random): Pair<TacticPick?, TacticPick?> {
        val ea = eligible(a); val ed = eligible(d)
        var ta: TacticDef?; var td: TacticDef?
        if (adv > 0) {
            td = weighted(ed, rng)
            ta = counterPick(ea, td, adv, rng) ?: weighted(ea, rng)
        } else if (adv < 0) {
            ta = weighted(ea, rng)
            td = counterPick(ed, ta, -adv, rng) ?: weighted(ed, rng)
        } else { ta = weighted(ea, rng); td = weighted(ed, rng) }
        val ac = ta != null && td != null && ta.counteredBy == td.id
        val dc = ta != null && td != null && td.counteredBy == ta.id
        return (ta?.let { TacticPick(it.id, ac) }) to (td?.let { TacticPick(it.id, dc) })
    }

    private fun counterPick(mine: List<Pair<TacticDef, Double>>, theirs: TacticDef?, advantage: Int, rng: Random): TacticDef? {
        val counter = theirs?.counteredBy ?: return null
        if (rng.nextDouble() >= Math.min(0.95, advantage * counterFactor)) return null
        return mine.firstOrNull { it.first.id == counter }?.first
    }

    companion object {
        /**
         * A random generator for [seed] whose first draws do not follow the seed (java.util.Random started with neighbouring seeds gives neighbouring first numbers,
         * and a battle seeds one per hour): the seed goes through the murmur3 finalizer first.
         */
        fun rng(seed: Long): Random {
            var z = seed
            z = (z xor (z ushr 33)) * -0xae502812aa7333L
            z = (z xor (z ushr 33)) * -0x3b314601e57a13adL
            z = z xor (z ushr 33)
            return Random(z)
        }
    }

    /** Effects of a pair of picks: damage multipliers (attackers, defenders), width fraction, org damage modifiers (attackers, defenders) and the new phase (null = unchanged). */
    class Effects(val attDamage: Double, val defDamage: Double, val width: Double, val attOrg: Double, val defOrg: Double, val phase: String?)

    fun effects(a: TacticPick?, d: TacticPick?): Effects {
        var att = 0.0; var def = 0.0; var w = 0.0; var ao = 0.0; var dorg = 0.0
        var phase: String? = null
        for (p in listOf(a, d)) {
            val t = defs[p?.id] ?: continue
            if (p!!.countered) continue
            att += t.attacker; def += t.defender; w += t.combatWidth; ao += t.attackerOrgDamage; dorg += t.defenderOrgDamage
            if (phase == null && t.phase != null) phase = t.phase
        }
        return Effects(Math.max(0.05, 1.0 + att), Math.max(0.05, 1.0 + def), w, ao, dorg, phase)
    }
}
