package io.cwmobile.fx

import io.cwmobile.data.Advisor
import io.cwmobile.data.Advisors
import io.cwmobile.data.Defines
import io.cwmobile.data.dated
import io.cwmobile.game.Tri
import io.cwmobile.script.Block
import java.time.LocalDate

/** Result of asking whether a diplomatic or political action is possible: [message] explains a refusal (or the outcome), [cost] is in political power. */
class Check(val ok: Boolean, val message: String = "", val cost: Double = 0.0, val days: Int = 0)

/** A wargoal being justified by [actor] against [target]: [done] of [days] days have passed, [dailyCost] PP are paid every day. */
class Justification(val actor: String, val target: String, val type: String, val days: Int, var done: Int, val dailyCost: Double)

/** A justified wargoal: [actor] may declare war on [target] until the epoch day [expires]. */
class Goal(val actor: String, val target: String, val type: String, val expires: Long)

/** Party popularity (percent, summing to 100), the ruling party and the election schedule of one country. */
class Polity(var ruling: String?, val pops: LinkedHashMap<String, Double>, var lastElection: Long?, var frequencyMonths: Int, var elections: Boolean) {
    fun sorted(): List<Pair<String, Double>> = pops.entries.map { it.key to it.value }.sortedByDescending { it.second }
}

/** Advisor with the facts the window shows. */
class AdvisorView(val advisor: Advisor, val hired: Boolean, val available: Boolean, val reason: String, val cost: Int)

/**
 * Diplomacy and politics of the script world, driven by the game's data: NDiplomacy defines (justification cost, guarantee cost, boost
 * party popularity), common/wargoals (base cost, per-state cost, expiry), common/ideologies rules (who may declare war on the same
 * ideology, justify only against threats, guarantee other ideologies), common/characters and common/ideas advisors with the traits of
 * common/country_leader, and the `*_drift` modifiers for party popularity.
 *
 * SIMPLIFIED (not the PC rules; each is also listed in the README):
 *  - AI answers use opinion (see [Opinions]), ideology and world tension ([WorldTension]) with the game's own numbers where it has them
 *    (see [acceptsFaction], [acceptsAccess], [acceptsNap], [acceptsCall]); there is no trust value and no trade, lend-lease or volunteer relations;
 *  - truces last BASE_TRUCE_PERIOD days and block declarations, joining a war against a truce partner costs nothing (TRUCE_BREAK_COST_PP is not used);
 *  - a non-aggression pact blocks a declaration for NAP_UNBREAKABLE_MONTHS, can be cancelled after that, and expires after NAP_EXPIRY_MONTHS;
 *  - justification takes `(generate_base_cost + generate_per_state_cost) / JUSTIFY_POINTS_PER_DAY` days (at least 10), shortened by the
 *    country's `justify_war_goal_time`; it costs BASE_GENERATE_WARGOAL_DAILY_PP per day, more with every war or other justification;
 *  - the guarantor always joins the war on the side of the guaranteed country (the PC asks the guarantor);
 *  - popularity drift is `*_drift` percent points per day, the other parties lose in proportion; elections pick the most popular party;
 *  - the AI declares with a goal only when the defending side is at most 2.5 times its own size in states (stand-in for its strength check);
 *  - the AI justifies at most one war a month, and only fascist or communist countries with 8+ states against a weaker land neighbour that owns one of their core states.
 */
class Diplomacy(val fx: FxWorld) {
    private val data get() = fx.data
    private val root get() = data.root
    private fun def(name: String, d: Double) = Defines.number(root, name, d)

    // ------------------------------------------------------------------ state
    val justifying = LinkedHashMap<String, Justification>()
    val goals = ArrayList<Goal>()
    /** (guarantor, guaranteed) */
    val guarantees = LinkedHashSet<Pair<String, String>>()
    /** (grantor, receiver): the receiver's divisions may enter the grantor's land. */
    val access = LinkedHashSet<Pair<String, String>>()
    /** state -> epoch day its demilitarised zone ends (peace conference); no division may enter such a state. */
    val demilitarized = LinkedHashMap<Int, Long>()
    /** (booster, target) -> ideology being boosted */
    val boosts = LinkedHashMap<Pair<String, String>, String>()
    val polities = java.util.concurrent.ConcurrentHashMap<String, Polity>()
    var aiJustify = true
    private var lastAiMonth = -1
    /** pair key -> epoch day the truce ends */
    val truces = LinkedHashMap<String, Long>()
    /** pair key -> epoch day the pact began */
    val naps = LinkedHashMap<String, Long>()
    /** (actor, target) pairs where the actor pays to improve relations */
    val improving = LinkedHashSet<Pair<String, String>>()
    /** Questions waiting for the player (calls to arms, faction invitations, pact proposals). */
    val offers = ArrayList<Offer>()
    private var nextOfferId = 1
    /** The war goal pairs used when the war was declared through [declareWar], so the tension knows a goal existed. */
    val cbUsed = HashSet<Pair<String, String>>()
    /** AI think timers (not saved beyond the day counters). */
    val ai = AiDiplomacy(this)
    /** Bumped when truces, pacts, offers or improvements change (the panel key). */
    var relVersion = 0; private set

    fun isDemilitarized(state: Int): Boolean = demilitarized[state]?.let { it > fx.today } == true
    fun demilitarize(state: Int, days: Int) { demilitarized[state] = fx.today + days; relVersion++; fx.changed() }

    fun reset() {
        demilitarized.clear()
        justifying.clear(); goals.clear(); guarantees.clear(); access.clear(); boosts.clear(); polities.clear(); lastAiMonth = -1; advisorCache.clear(); eligibleCache.clear()
        truces.clear(); naps.clear(); improving.clear(); offers.clear(); cbUsed.clear(); nextOfferId = 1; ai.reset(); relVersion++
    }

    private fun key(a: String, t: String) = "$a|$t"
    private fun live(tag: String) = fx.host?.liveCountries()?.contains(tag) ?: fx.state(tag).exists
    private fun capitulated(tag: String) = fx.host?.capitulated(tag) == true
    private fun atWar(a: String, b: String) = fx.host?.atWarWith(a, b) == true
    private fun name(tag: String) = data.countryName(tag)
    private fun pp(tag: String) = fx.state(tag).pp
    private fun news(tag: String, msg: String) { if (tag == fx.playerTag) fx.onNews?.invoke(msg) }

    // ------------------------------------------------------------------ ideology rules
    /** A rule of the ruling ideology group of [tag] from common/ideologies (`rules = { can_x = yes }`), or [default] when the file does not say. */
    fun rule(tag: String, rule: String, default: Boolean): Boolean {
        val g = ruling(tag) ?: return default
        val ideo = data.ideologies.firstOrNull { it.id == g || g in it.subtypes } ?: return default
        return ideo.raw.block("rules")?.bool(rule) ?: default
    }

    fun group(tag: String): String? = ruling(tag)?.let { r -> data.ideologies.firstOrNull { it.id == r || r in it.subtypes }?.id ?: r }

    /**
     * A country counts as a threat (what `can_only_justify_war_on_threat_country` asks for) when it is the attacker in a war, is justifying or holds a wargoal,
     * or has generated at least [THREAT_POINTS] points of world tension (this engine's threshold; the PC compares against a scaled value).
     */
    fun isThreat(tag: String): Boolean = fx.host?.isAggressor(tag) == true || justifying.values.any { it.actor == tag } || goals.any { it.actor == tag } || fx.state(tag).wargoals.isNotEmpty() || fx.tension.threatOf(tag) >= THREAT_POINTS

    private fun related(a: String, b: String) = fx.factions.sameFaction(a, b) || fx.state(a).overlord == b || fx.state(b).overlord == a

    // ------------------------------------------------------------------ wargoals
    class GoalType(val baseCost: Double, val perState: Double, val expire: Int)

    val goalTypes: Map<String, GoalType> by lazy {
        val out = HashMap<String, GoalType>()
        for (f in root.listFiles("common/wargoals", "txt")) {
            val top = try { root.parse(f).root.block("wargoal_types") } catch (_: Throwable) { null } ?: continue
            for (n in top.keyed()) { val b = n.block ?: continue; out[n.key!!] = GoalType(b.double("generate_base_cost") ?: 200.0, b.double("generate_per_state_cost") ?: 50.0, b.int("expire") ?: 60) }
        }
        out
    }

    fun hasWargoal(actor: String, target: String): Boolean = goals.any { it.actor == actor && it.target == target } || fx.state(actor).wargoals.any { it.target == target }
    fun isJustifying(actor: String, target: String) = justifying.containsKey(key(actor, target))
    fun justification(actor: String, target: String): Justification? = justifying[key(actor, target)]
    fun goalExpiry(actor: String, target: String): Long? = goals.firstOrNull { it.actor == actor && it.target == target }?.expires

    /** Days and daily PP a justification of [actor] against [target] would take. */
    fun justifyTerms(actor: String, target: String, type: String = "take_state"): Pair<Int, Double> {
        val t = goalTypes[type] ?: GoalType(200.0, 50.0, 60)
        val minDays = (def("MIN_WARGOAL_JUSTIFY_COST", 2.0) * 5).toInt()
        val shorten = (1.0 + fx.mod(actor, "justify_war_goal_time")).coerceIn(0.1, 2.0)
        val days = Math.max(minDays, Math.ceil((t.baseCost + t.perState) / JUSTIFY_POINTS_PER_DAY * shorten).toInt())
        val busy = (fx.host?.enemies(actor)?.size ?: 0) + justifying.values.count { it.actor == actor }
        // WARGOAL_WORLD_TENSION_REDUCTION: the cost falls linearly with world tension (-50 percent at 100 percent)
        val daily = def("BASE_GENERATE_WARGOAL_DAILY_PP", 0.2) * (1.0 + def("WARGOAL_PER_JUSTIFY_AND_WAR_COST_FACTOR", 1.5) * busy) * (1.0 + def("WARGOAL_WORLD_TENSION_REDUCTION", -0.5) * fx.tension.fraction())
        return days to daily
    }

    /** Common conditions of every hostile action by [actor] against [target]; null when fine. */
    private fun hostileBlock(actor: String, target: String): String? = when {
        actor == target -> "Not against yourself."
        !live(actor) -> "${name(actor)} no longer exists."
        !live(target) -> "${name(target)} no longer exists."
        capitulated(target) -> "${name(target)} has capitulated."
        atWar(actor, target) -> "Already at war with ${name(target)}."
        fx.factions.sameFaction(actor, target) -> "${name(target)} is in your faction."
        related(actor, target) -> "${name(target)} is your overlord or subject."
        hasTruce(actor, target) -> "A truce with ${name(target)} holds for ${truceLeft(actor, target)} more days."
        hasNap(actor, target) -> "You have a non-aggression pact with ${name(target)}" + (if (napBreakable(actor, target)) ": cancel it first." else " that cannot be broken yet.")
        group(actor) != null && group(actor) == group(target) && !rule(actor, "can_declare_war_on_same_ideology", true) -> "Your ideology does not allow war on a country of the same ideology."
        else -> null
    }

    fun canJustify(actor: String, target: String): Check {
        hostileBlock(actor, target)?.let { return Check(false, it) }
        if (isJustifying(actor, target)) return Check(false, "Already justifying a war goal against ${name(target)}.")
        if (hasWargoal(actor, target)) return Check(false, "You already hold a war goal against ${name(target)}.")
        if (rule(actor, "can_only_justify_war_on_threat_country", false) && !isThreat(target)) return Check(false, "Your ideology only allows justifying war against a threat (${name(target)} is not at war or preparing one).")
        val (days, daily) = justifyTerms(actor, target)
        if (pp(actor) < daily) return Check(false, "Not enough political power (%.1f per day).".format(daily), daily, days)
        return Check(true, "", daily, days)
    }

    fun startJustify(actor: String, target: String): Check {
        val c = canJustify(actor, target)
        if (!c.ok) return c
        justifying[key(actor, target)] = Justification(actor, target, "take_state", c.days, 0, c.cost)
        fx.opinions.add(target, actor, "justifying_war_goal")
        fx.changed()
        news(actor, "Justifying a war goal against ${name(target)}: ${c.days} days")
        return Check(true, "Justifying a war goal against ${name(target)}: ${c.days} days.", c.cost, c.days)
    }

    fun cancelJustify(actor: String, target: String) { if (justifying.remove(key(actor, target)) != null) fx.changed() }

    /** Grant a wargoal at once (scripted `create_wargoal` and tests). */
    fun grantGoal(actor: String, target: String, type: String = "take_state") {
        goals.removeAll { it.actor == actor && it.target == target }
        goals.add(Goal(actor, target, type, fx.today + (goalTypes[type]?.expire ?: 60)))
        fx.changed()
    }

    fun canDeclare(actor: String, target: String): Check {
        hostileBlock(actor, target)?.let { return Check(false, it) }
        if (fx.host == null) return Check(false, "The military world is still loading.")
        if (hasWargoal(actor, target)) return Check(true)
        if (fx.host?.atWar(actor) == true) return Check(true, "Allowed without a war goal because you are already at war.")
        return Check(false, "A war goal against ${name(target)} is needed. Justify one first.")
    }

    fun declareWar(actor: String, target: String): Check {
        val c = canDeclare(actor, target)
        if (!c.ok) return c
        if (hasWargoal(actor, target)) cbUsed.add(actor to target)
        val ok = fx.host?.declareWar(actor, target) == true
        cbUsed.remove(actor to target)
        if (!ok) return Check(false, "The war could not be declared.")
        goals.removeAll { it.actor == actor && it.target == target }
        fx.state(actor).wargoals.removeAll { it.target == target }
        justifying.remove(key(actor, target))
        guarantees.remove(actor to target)
        access.remove(actor to target); access.remove(target to actor)
        fx.changed()
        return Check(true, "War declared on ${name(target)}.")
    }

    // ------------------------------------------------------------------ guarantees
    fun guaranteesOf(guarantor: String): List<String> = guarantees.filter { it.first == guarantor }.map { it.second }
    fun guarantorsOf(target: String): List<String> = guarantees.filter { it.second == target }.map { it.first }
    fun isGuaranteedBy(target: String, guarantor: String) = (guarantor to target) in guarantees

    fun guaranteeCost(actor: String): Double = def("GUARANTEE_COST", 15.0) * (1 + guaranteesOf(actor).size)

    fun canGuarantee(actor: String, target: String): Check {
        when {
            actor == target -> return Check(false, "Not yourself.")
            !live(target) -> return Check(false, "${name(target)} no longer exists.")
            capitulated(target) -> return Check(false, "${name(target)} has capitulated.")
            isGuaranteedBy(target, actor) -> return Check(false, "You already guarantee ${name(target)}.")
            atWar(actor, target) -> return Check(false, "You are at war with ${name(target)}.")
            fx.factions.sameFaction(actor, target) -> return Check(false, "${name(target)} is in your faction.")
            related(actor, target) -> return Check(false, "${name(target)} is your overlord or subject.")
            group(actor) != group(target) && !rule(actor, "can_guarantee_other_ideologies", false) -> return Check(false, "Your ideology does not guarantee countries of another ideology.")
        }
        val cost = guaranteeCost(actor)
        if (pp(actor) < cost) return Check(false, "Not enough political power (%.0f).".format(cost), cost)
        return Check(true, "", cost)
    }

    fun guarantee(actor: String, target: String): Check {
        val c = canGuarantee(actor, target)
        if (!c.ok) return c
        fx.state(actor).pp -= c.cost
        guarantees.add(actor to target)
        fx.tension.guaranteed(actor)
        fx.changed()
        return Check(true, "You now guarantee the independence of ${name(target)}.", c.cost)
    }

    /** Scripted `give_guarantee`: no cost and no ideology rule. */
    fun grantGuarantee(actor: String, target: String) { if (actor != target) { guarantees.add(actor to target); fx.changed() } }

    fun revokeGuarantee(actor: String, target: String): Check {
        if (!isGuaranteedBy(target, actor)) return Check(false, "You do not guarantee ${name(target)}.")
        val cost = def("REVOKE_GUARANTEE_COST", 15.0)
        if (pp(actor) < cost) return Check(false, "Not enough political power (%.0f).".format(cost), cost)
        fx.state(actor).pp -= cost
        guarantees.remove(actor to target); fx.changed()
        return Check(true, "Guarantee of ${name(target)} withdrawn.", cost)
    }

    /** Guarantors of [defender] that follow it into a war (see the class comment). */
    fun guarantorsJoining(defender: String): List<String> = guarantorsOf(defender).filter { live(it) && !capitulated(it) }

    // ------------------------------------------------------------------ factions
    private fun isMajor(tag: String) = fx.peace.rules.isMajor(tag)

    /** A faction name from the ruling ideology `dynamic_faction_names` (localisation keys), the first one no faction uses yet. */
    fun factionNameFor(tag: String): String? {
        val g = ruling(tag) ?: return null
        val ideo = data.ideologies.firstOrNull { it.id == g || g in it.subtypes } ?: return null
        val names = ideo.raw.block("dynamic_faction_names")?.entries?.mapNotNull { (it.value as? io.cwmobile.script.Scalar)?.text } ?: return null
        val used = fx.factions.all().mapNotNull { it.name }.toSet()
        return names.firstOrNull { it !in used } ?: names.firstOrNull()
    }

    /** Can [actor] found a faction? The world tension must reach the `join_faction_tension` of its government (halved at war, see [WorldTension.joinFactionLimit]). */
    fun canCreateFaction(actor: String): Check {
        if (!live(actor)) return Check(false, "${name(actor)} no longer exists.")
        if (fx.factions.factionOf(actor) != null) return Check(false, "${name(actor)} is already in a faction.")
        if (fx.state(actor).overlord != null) return Check(false, "A subject cannot found a faction.")
        val lim = fx.tension.joinFactionLimit(actor, fx.host?.atWar(actor) == true)
        if (fx.tension.fraction() + 1e-9 < lim) return Check(false, "World tension is %.0f%%; a government of this kind founds a faction at %.0f%%.".format(fx.tension.value(), lim * 100))
        return Check(true, "")
    }

    fun createFaction(actor: String): Check {
        val c = canCreateFaction(actor)
        if (!c.ok) return c
        val nm = factionNameFor(actor)
        fx.factions.create(actor, nm)
        fx.tension.factionJoined(actor)
        fx.changed(); relVersion++
        news(actor, "${name(actor)} founded a faction")
        return Check(true, "Faction founded.")
    }

    /** Percentage score of a country when it is asked to join the faction of [leader]; positive accepts. The parts are returned for the tooltip. */
    fun factionDesire(candidate: String, leader: String, asker: String? = null): Pair<Double, List<String>> {
        val parts = ArrayList<String>()
        var score = 0.0
        val op = fx.opinions.opinion(candidate, leader)
        score += op; parts.add("opinion of ${name(leader)} %+.0f".format(op))
        val gc = group(candidate); val gl = group(leader)
        if (gc != null && gl != null) {
            if (gc == gl) { if (isMajor(leader)) { val b = def("DIPLOMACY_FACTION_SAME_IDEOLOGY_MAJOR", 10.0); score += b; parts.add("same ideology as a major %+.0f".format(b)) } }
            else if (gc == "neutrality") { val b = -def("DIPLOMACY_FACTION_NEUTRALITY_PENALTY", 50.0); score += b; parts.add("neutral government %+.0f".format(b)) }
            else { val b = -def("DIPLOMACY_FACTION_WRONG_IDEOLOGY_PENALTY", 60.0); score += b; parts.add("different ideology %+.0f".format(b)) }
        }
        val t = fx.tension.value() * def("DIPLOMACY_FACTION_GLOBAL_TENSION_FACTOR", 0.2)
        if (t != 0.0) { score += t; parts.add("world tension %+.0f".format(t)) }
        val f = fx.factions.factionOf(leader)
        val enemiesOfFaction = f?.members?.flatMap { m -> fx.host?.enemies(m) ?: emptySet() }?.toSet() ?: emptySet()
        val common = fx.host?.enemies(candidate)?.any { it in enemiesOfFaction } == true
        if (common) { val b = def("DIPLOMACY_FACTION_WAR_WANTS_HELP", 50.0); score += b; parts.add("fights the same enemy %+.0f".format(b)) }
        else if (enemiesOfFaction.isNotEmpty()) { val b = def("DIPLOMACY_FACTION_WAR_RELUCTANCE", -50.0); score += b; parts.add("not in the faction war %+.0f".format(b)) }
        if (asker != null && asker == fx.playerTag) { val b = def("DIPLOMACY_FACTION_PLAYER_JOIN", 20.0); score += b; parts.add("asked by a player %+.0f".format(b)) }
        return score to parts
    }

    /**
     * Would [candidate] join the faction of [leader]? Needs: not at war with a member, not another overlord subject, world tension at the
     * `join_faction_tension` of its government (JOIN_FACTION_LIMIT_CHANGE_AT_WAR when at war), the leader ideology at IDEOLOGY_JOIN_FACTION_MIN_LEVEL
     * of the candidate people (unless it fights a common enemy), and a positive [factionDesire].
     */
    fun acceptsFaction(candidate: String, leader: String, asker: String? = null): Check {
        val f = fx.factions.factionOf(leader) ?: return Check(false, "${name(leader)} is not in a faction.")
        if (fx.factions.factionOf(candidate) != null) return Check(false, "${name(candidate)} is already in a faction.")
        if (!live(candidate)) return Check(false, "${name(candidate)} no longer exists.")
        if (f.members.any { atWar(candidate, it) }) return Check(false, "${name(candidate)} is at war with a faction member.")
        val ov = fx.state(candidate).overlord
        if (ov != null && ov !in f.members) return Check(false, "${name(candidate)} serves another overlord.")
        val lim = fx.tension.joinFactionLimit(candidate, fx.host?.atWar(candidate) == true)
        if (fx.tension.fraction() + 1e-9 < lim) return Check(false, "${name(candidate)} will not join a faction yet: world tension is %.0f%%, its government needs %.0f%%.".format(fx.tension.value(), lim * 100))
        val enemiesOfFaction = f.members.flatMap { m -> fx.host?.enemies(m) ?: emptySet() }.toSet()
        val common = fx.host?.enemies(candidate)?.any { it in enemiesOfFaction } == true
        val gl = group(leader)
        val pol = polity(candidate)
        if (!common && gl != null && pol != null) {
            val subs = data.ideologies.firstOrNull { it.id == gl }?.subtypes ?: emptyList()
            val support = pol.pops.entries.filter { (k, _) -> k == gl || k in subs }.sumOf { it.value }
            if (support < def("IDEOLOGY_JOIN_FACTION_MIN_LEVEL", 0.3) * 100.0) return Check(false, "${name(candidate)} refuses: too few of its people support the ideology of the faction.")
        }
        val (score, parts) = factionDesire(candidate, leader, asker)
        return if (score >= 0.0) Check(true, "${name(candidate)} agrees (%+.0f: ".format(score) + parts.joinToString(", ") + ").")
        else Check(false, "${name(candidate)} refuses (%+.0f: ".format(score) + parts.joinToString(", ") + ").")
    }

    /** [actor], a faction leader, invites [target]. */
    fun invite(actor: String, target: String): Check {
        val f = fx.factions.factionOf(actor) ?: return Check(false, "You are not in a faction.")
        if (f.leader != actor) return Check(false, "Only the faction leader can invite.")
        if (target == fx.playerTag) return Check(false, "That is you.")
        val c = acceptsFaction(target, actor, actor)
        if (!c.ok) return c
        fx.factions.add(actor, target); fx.tension.factionJoined(target); fx.changed(); relVersion++
        return Check(true, "${name(target)} joins your faction. ${c.message}")
    }

    /** [actor] asks to join the faction of [target]. */
    fun askToJoin(actor: String, target: String): Check {
        val f = fx.factions.factionOf(target) ?: return Check(false, "${name(target)} is not in a faction.")
        val c = acceptsFaction(actor, f.leader, actor)
        if (!c.ok) return Check(false, c.message.replace(name(actor), "You"))
        fx.factions.add(f.leader, actor); fx.tension.factionJoined(actor); fx.changed(); relVersion++
        return Check(true, "You join the faction of ${name(f.leader)}.")
    }

    /** Leave the faction of [tag]; the leader thinks less of a member that walks out (`faction_traitor`). */
    fun leaveFaction(tag: String): Check {
        val f = fx.factions.factionOf(tag) ?: return Check(false, "Not in a faction.")
        val leader = f.leader
        fx.factions.remove(tag); fx.changed(); relVersion++
        if (leader != tag) fx.opinions.add(leader, tag, "faction_traitor")
        return Check(true, "You left the faction.")
    }

    /** The faction leader removes [target]; the target dislikes it by BASE_NEGATIVE_OPINION_AFTER_BEING_KICKED, fading by the weekly decay define. */
    fun kick(actor: String, target: String): Check {
        val f = fx.factions.factionOf(actor) ?: return Check(false, "You are not in a faction.")
        if (f.leader != actor || target !in f.members || target == actor) return Check(false, "Not possible.")
        fx.factions.remove(target); fx.changed(); relVersion++
        fx.opinions.add(target, actor, "faction_kicked", value = -def("BASE_NEGATIVE_OPINION_AFTER_BEING_KICKED", 20.0), days = 180, decayPerDay = def("DECAY_RATE_OF_NEGATIVE_OPINION_AFTER_BEING_KICKED", 1.0) / 7.0)
        return Check(true, "${name(target)} was removed from the faction.")
    }

    // ------------------------------------------------------------------ truces, pacts, relations
    private fun pairKey(a: String, b: String) = if (a < b) "$a|$b" else "$b|$a"

    fun hasTruce(a: String, b: String): Boolean = truces[pairKey(a, b)]?.let { it > fx.today } ?: false
    fun truceLeft(a: String, b: String): Long = truces[pairKey(a, b)]?.let { Math.max(0L, it - fx.today) } ?: 0L
    fun addTruce(a: String, b: String, days: Int? = null) {
        if (a == b) return
        truces[pairKey(a, b)] = fx.today + (days ?: def("BASE_TRUCE_PERIOD", 180.0).toInt()); relVersion++; fx.changed()
    }

    fun hasNap(a: String, b: String): Boolean = naps.containsKey(pairKey(a, b))
    fun napBreakable(a: String, b: String): Boolean {
        val start = naps[pairKey(a, b)] ?: return false
        return fx.today >= java.time.LocalDate.ofEpochDay(start).plusMonths(def("NAP_UNBREAKABLE_MONTHS", 12.0).toLong()).toEpochDay()
    }
    fun grantNap(a: String, b: String) { naps[pairKey(a, b)] = fx.today; relVersion++; fx.changed() }
    fun cancelNap(a: String, b: String): Boolean { val r = naps.remove(pairKey(a, b)) != null; if (r) { relVersion++; fx.changed() }; return r }

    /** Would [target] sign a non-aggression pact with [actor]? Needs a non-negative opinion and none of the actor wars against its friends. */
    fun acceptsNap(target: String, actor: String): Check {
        if (!live(target)) return Check(false, "${name(target)} no longer exists.")
        if (hasNap(actor, target)) return Check(false, "You already have a pact with ${name(target)}.")
        if (atWar(actor, target)) return Check(false, "At war.")
        val friends = HashSet<String>(fx.factions.membersOf(target)); friends.add(target)
        if (friends.any { f -> fx.host?.enemies(actor)?.contains(f) == true }) return Check(false, "${name(target)} or its friends are at war with you.")
        if (fx.opinions.holdsCores(actor, target)) return Check(false, "${name(target)} refuses: you hold its core land.")
        val op = fx.opinions.opinion(target, actor)
        val need = 0.0 - (if (group(target) == group(actor)) 10.0 else 0.0)
        return if (op >= need) Check(true, "${name(target)} agrees (opinion %+.0f).".format(op)) else Check(false, "${name(target)} refuses: its opinion of you is %+.0f.".format(op))
    }

    fun proposeNap(actor: String, target: String): Check {
        if (actor == target) return Check(false, "Not yourself.")
        val c = acceptsNap(target, actor)
        if (!c.ok) return c
        grantNap(actor, target)
        return Check(true, "Non-aggression pact with ${name(target)} signed. ${c.message}")
    }

    fun breakNap(actor: String, target: String): Check {
        if (!hasNap(actor, target)) return Check(false, "No pact.")
        if (!napBreakable(actor, target)) return Check(false, "The pact cannot be broken for ${def("NAP_UNBREAKABLE_MONTHS", 12.0).toInt()} months.")
        cancelNap(actor, target)
        fx.opinions.add(target, actor, "betrayed_alliance", days = 365)
        return Check(true, "Pact cancelled.")
    }

    // improve relations
    fun isImproving(actor: String, target: String) = (actor to target) in improving
    fun improveCost() = def("BASE_IMPROVE_RELATION_COST", 10.0)
    fun improveUpkeep(actor: String, target: String) = if (group(actor) == group(target)) def("BASE_IMPROVE_RELATION_SAME_IDEOLOGY_GROUP_MAINTAIN_COST", 0.2) else def("BASE_IMPROVE_RELATION_DIFFERENT_IDEOLOGY_GROUP_MAINTAIN_COST", 0.4)

    fun toggleImprove(actor: String, target: String): Check {
        if (isImproving(actor, target)) { improving.remove(actor to target); relVersion++; fx.changed(); return Check(true, "Stopped improving relations with ${name(target)}.") }
        if (actor == target || !live(target) || atWar(actor, target)) return Check(false, "Not possible.")
        if (pp(actor) < improveCost()) return Check(false, "Not enough political power (%.0f).".format(improveCost()), improveCost())
        fx.state(actor).pp -= improveCost()
        improving.add(actor to target); relVersion++; fx.changed()
        return Check(true, "Improving relations with ${name(target)}: %.1f PP per day.".format(improveUpkeep(actor, target)), improveCost())
    }

    // ------------------------------------------------------------------ calls to arms and offers
    /** A question for the player: a call to arms, a faction invitation, a request to join his faction or a pact proposal. [kind]: call_faction, call_guarantee, invite, request, nap. */
    class Offer(val id: Int, val kind: String, val from: String, val to: String, val enemy: String?, val warId: Int, val attackerSide: Boolean, val day: Long)

    fun offersFor(tag: String) = offers.filter { it.to == tag }

    fun addOffer(kind: String, from: String, to: String, enemy: String?, warId: Int, attackerSide: Boolean): Offer {
        offers.removeAll { it.kind == kind && it.from == from && it.to == to && it.warId == warId }
        val o = Offer(nextOfferId++, kind, from, to, enemy, warId, attackerSide, fx.today)
        offers.add(o); relVersion++; fx.changed()
        return o
    }

    /**
     * Would [callee] answer the call of [caller] to join the war against [enemy]? Score: half the opinion of the caller, +30 for a faction
     * call, +60 for honouring a guarantee, + the tension factor, -20 when the enemy shares its ideology, NOT_READY_FOR_WAR_BASE when the enemy
     * side is more than 2.5 times its own in states and FRONT_IS_DANGEROUS when it borders the enemy and is outnumbered in divisions.
     */
    fun acceptsCall(callee: String, caller: String, enemy: String, guarantee: Boolean): Pair<Boolean, String> {
        val host = fx.host ?: return false to "no world"
        val parts = ArrayList<String>()
        var score = 0.0
        val op = fx.opinions.opinion(callee, caller) * 0.5
        score += op; parts.add("opinion %+.0f".format(op))
        if (guarantee) { score += 60.0; parts.add("guarantee +60") } else { score += 30.0; parts.add("faction +30") }
        val t = fx.tension.value() * def("DIPLOMACY_FACTION_GLOBAL_TENSION_FACTOR", 0.2); score += t; parts.add("tension %+.0f".format(t))
        if (group(callee) != null && group(callee) == group(enemy)) { score -= 20.0; parts.add("enemy shares its ideology -20") }
        if (host.atWar(callee)) { score -= 30.0; parts.add("already at war -30") }
        val mySide = (fx.factions.membersOf(caller) + caller + callee).toSet()
        val mine = mySide.sumOf { host.ownedStates(it).size }
        val theirs = (fx.factions.membersOf(enemy) + enemy).toSet().sumOf { host.ownedStates(it).size }
        if (theirs > mine * 2.5) { val b = def("NOT_READY_FOR_WAR_BASE", -50.0); score += b; parts.add("not ready %+.0f".format(b)) }
        if (host.neighbours(callee).contains(enemy) && host.divisionCount(enemy) > 2 * Math.max(1, host.divisionCount(callee) + host.divisionCount(caller))) { val b = def("FRONT_IS_DANGEROUS", -100.0); score += b; parts.add("front is dangerous %+.0f".format(b)) }
        return (score >= 0.0) to ("score %+.0f: ".format(score) + parts.joinToString(", "))
    }

    /** Consequences of a refused call: the caller (or the guaranteed country) thinks less of the callee. */
    fun refusedCall(callee: String, caller: String, guarantee: Boolean) {
        if (guarantee) { guarantees.remove(callee to caller); fx.opinions.add(caller, callee, "betrayed_guarantee") }
        else fx.opinions.add(caller, callee, "betrayed_alliance", days = 365)
        relVersion++; fx.changed()
    }

    /** The war began: the leader of each side calls its faction, and the guarantors of the defender are called; [join] puts a country on a side. */
    fun callsToArms(war: io.cwmobile.military.War, join: (String, Boolean) -> Unit) {
        fx.host ?: return
        fun consider(callee: String, caller: String, enemy: String, guarantee: Boolean, attackerSide: Boolean) {
            if (callee == caller || !live(callee) || capitulated(callee) || war.involves(callee)) return
            if (atWar(callee, caller)) return
            val ovl = fx.state(callee).overlord
            if (ovl != null && ovl != caller) return
            if (callee == fx.playerTag) { addOffer(if (guarantee) "call_guarantee" else "call_faction", caller, callee, enemy, war.id, attackerSide); return }
            val (ok, why) = acceptsCall(callee, caller, enemy, guarantee)
            fx.logger?.invoke("call: ${callee} ${if (ok) "joins" else "refuses"} ${caller} against ${enemy}: $why")
            if (ok) join(callee, attackerSide) else refusedCall(callee, caller, guarantee)
        }
        val att = war.attacker; val dfn = war.defender
        val fa = fx.factions.factionOf(att)
        if (fa != null && fa.leader == att) for (m in fa.members.toList()) consider(m, att, dfn, false, true)
        val fd = fx.factions.factionOf(dfn)
        if (fd != null) for (m in fd.members.toList()) consider(m, dfn, att, false, false)
        for (g in guarantorsOf(dfn)) consider(g, dfn, att, true, false)
    }

    /** The answer of the player to an [Offer]; [join] puts him into a war (war id, attacker side). */
    fun answer(o: Offer, accept: Boolean, join: (String, Int, Boolean) -> Unit = { _, _, _ -> }): Check {
        if (!offers.remove(o)) return Check(false, "That question has lapsed.")
        relVersion++; fx.changed()
        return when (o.kind) {
            "call_faction", "call_guarantee" -> {
                if (accept) { join(o.to, o.warId, o.attackerSide); Check(true, "You joined the war against ${name(o.enemy ?: "")}.") }
                else { refusedCall(o.to, o.from, o.kind == "call_guarantee"); Check(true, "You refused the call of ${name(o.from)}.") }
            }
            "invite" -> {
                if (accept) { val c = acceptsFactionForPlayer(o.to, o.from); if (c.ok) { fx.factions.add(o.from, o.to); fx.tension.factionJoined(o.to); fx.changed(); Check(true, "You joined the faction of ${name(o.from)}.") } else c }
                else { fx.opinions.add(o.from, o.to, "refused_invite", value = -10.0, days = 180); Check(true, "Invitation declined.") }
            }
            "nap" -> {
                if (accept) { grantNap(o.from, o.to); Check(true, "Non-aggression pact with ${name(o.from)} signed.") }
                else Check(true, "Proposal declined.")
            }
            "request" -> {
                if (accept) {
                    val f = fx.factions.factionOf(o.to)
                    if (f == null || f.leader != o.to) Check(false, "You no longer lead a faction.")
                    else if (fx.factions.factionOf(o.from) != null) Check(false, "${name(o.from)} joined another faction.")
                    else { fx.factions.add(o.to, o.from); fx.tension.factionJoined(o.from); fx.changed(); Check(true, "${name(o.from)} joined your faction.") }
                } else Check(true, "Request declined.")
            }
            else -> Check(false, "Unknown.")
        }
    }

    /** The player may join a faction he is invited to as long as no rule forbids it (not at war with a member, not in a faction). */
    private fun acceptsFactionForPlayer(player: String, leader: String): Check {
        val f = fx.factions.factionOf(leader) ?: return Check(false, "The faction no longer exists.")
        if (fx.factions.factionOf(player) != null) return Check(false, "You are already in a faction.")
        if (f.members.any { atWar(player, it) }) return Check(false, "You are at war with a member.")
        return Check(true)
    }

    // ------------------------------------------------------------------ military access
    /** True when divisions of [receiver] may enter land controlled by [grantor]: granted access, one faction, or the receiver is the grantor's overlord. */
    fun hasAccess(receiver: String, grantor: String): Boolean {
        if (receiver == grantor || atWar(receiver, grantor)) return false
        return (grantor to receiver) in access || fx.factions.sameFaction(receiver, grantor) || fx.state(grantor).overlord == receiver
    }

    /**
     * Would [grantor] let [receiver] in? Refused when at war or when the grantor fights a friend of the receiver. Otherwise the score is the
     * grantor opinion of the receiver, +15 for the same ruling ideology group (-15 for another), +30 against a common enemy, +25 with a
     * non-aggression pact (the NAP acceptance bonus of the defines), and the grantor needs at least +20.
     */
    fun acceptsAccess(grantor: String, receiver: String): Check {
        if (!live(grantor)) return Check(false, "${name(grantor)} no longer exists.")
        if (atWar(grantor, receiver)) return Check(false, "At war.")
        if ((grantor to receiver) in access) return Check(false, "${name(grantor)} already gives you military access.")
        val friends = HashSet<String>(fx.factions.membersOf(receiver)); friends.add(receiver)
        if (friends.any { atWar(grantor, it) }) return Check(false, "${name(grantor)} is at war with a friend of yours.")
        val op = fx.opinions.opinion(grantor, receiver)
        var score = op
        val parts = arrayListOf("opinion %+.0f".format(op))
        if (group(grantor) == group(receiver)) { score += 15.0; parts.add("same ideology +15") } else { score -= 15.0; parts.add("other ideology -15") }
        val common = fx.host?.enemies(grantor)?.any { e -> friends.any { atWar(it, e) } } == true
        if (common) { score += 30.0; parts.add("common enemy +30") }
        if (hasNap(grantor, receiver)) { val b = def("MARKET_ACCESS_ACCEPTANCE_NON_AGGRESSION_PACT", 25.0); score += b; parts.add("pact %+.0f".format(b)) }
        return if (score >= 20.0) Check(true, "${name(grantor)} agrees (%+.0f: ".format(score) + parts.joinToString(", ") + ").")
        else Check(false, "${name(grantor)} refuses (%+.0f of the 20 needed: ".format(score) + parts.joinToString(", ") + ").")
    }

    fun requestAccess(receiver: String, grantor: String): Check {
        if (receiver == grantor) return Check(false, "Not yourself.")
        val c = acceptsAccess(grantor, receiver)
        if (!c.ok) return c
        access.add(grantor to receiver); fx.changed()
        return Check(true, "${name(grantor)} gives you military access.")
    }

    fun revokeAccess(a: String, b: String): Boolean {
        val r = access.remove(a to b) or access.remove(b to a)
        if (r) fx.changed()
        return r
    }

    // ------------------------------------------------------------------ party popularity boost
    fun boostCost(): Double = def("BASE_BOOST_PARTY_POPULARITY_DAILY_PP", 0.25)
    fun isBoosting(actor: String, target: String) = boosts.containsKey(actor to target)
    fun toggleBoost(actor: String, target: String): Check {
        if (isBoosting(actor, target)) { boosts.remove(actor to target); fx.changed(); return Check(true, "Stopped boosting a party in ${name(target)}.") }
        if (actor == target || !live(target) || atWar(actor, target)) return Check(false, "Not possible.")
        val ideo = group(actor) ?: return Check(false, "No ruling party.")
        polity(target)  // the drift only runs for countries whose politics are loaded
        if (pp(actor) < boostCost()) return Check(false, "Not enough political power.", boostCost())
        boosts[actor to target] = ideo; fx.changed()
        return Check(true, "Boosting the $ideo party in ${name(target)} for %.2f PP per day.".format(boostCost()), boostCost())
    }

    // ------------------------------------------------------------------ politics
    private fun dateOfScript(s: String?): Long? = s?.let { v -> val p = v.trim('"').split('.').mapNotNull { it.toIntOrNull() }; if (p.size >= 3) try { LocalDate.of(p[0], p[1], p[2]).toEpochDay() } catch (_: Exception) { null } else null }

    fun polity(tag: String): Polity? {
        polities[tag]?.let { return it }
        val sd = fx.scenarioDate()
        val start = data.countryStart(tag, sd) ?: return null
        val pops = LinkedHashMap<String, Double>()
        for ((k, v) in start.popularities) pops[k] = v.toDouble()
        var last: Long? = null; var freq = 48; var allowed = false
        fun take(b: Block) {
            b.block("set_politics")?.let { sp ->
                sp.string("last_election")?.let { last = dateOfScript(it) ?: last }
                sp.int("election_frequency")?.let { freq = it }
                sp.bool("elections_allowed")?.let { allowed = it }
            }
        }
        take(start.raw)
        for ((d, b) in start.raw.dated()) { if (d > sd) break; take(b) }
        val p = Polity(start.rulingParty, pops, last, freq, allowed)
        return polities.putIfAbsent(tag, p) ?: p
    }

    fun ruling(tag: String): String? = polity(tag)?.ruling

    /** A civil war: [newTag] gets a polity ruled by [rebel] (all popularity), [orig] takes [origRuling] when given. */
    fun splitPolity(orig: String, newTag: String, rebel: String, origRuling: String?) {
        val po = polity(orig)
        val pops = LinkedHashMap<String, Double>()
        for (k in (po?.pops?.keys ?: emptySet<String>())) pops[k] = 0.0
        pops[rebel] = 100.0
        polities[newTag] = Polity(rebel, pops, null, 48, false)
        if (origRuling != null && po != null) { po.ruling = origRuling; po.pops[origRuling] = Math.max(po.pops[origRuling] ?: 0.0, 60.0); normalize(po) }
        fx.state(newTag).modsDirty = true; fx.state(orig).modsDirty = true
        politicsVersion++; fx.changed()
    }

    fun addPopularity(tag: String, ideology: String, points: Double) {
        val p = polity(tag) ?: return
        p.pops[ideology] = Math.max(0.0, (p.pops[ideology] ?: 0.0) + points)
        normalize(p); fx.changed()
    }

    fun setPopularity(tag: String, ideology: String, percent: Double) {
        val p = polity(tag) ?: return
        val v = percent.coerceIn(0.0, 100.0)
        // the other parties share what is left in proportion to what they had
        val others = p.pops.filterKeys { it != ideology }
        val t = others.values.sum()
        for ((k, o) in others) p.pops[k] = if (t > 1e-9) o * (100.0 - v) / t else (100.0 - v) / Math.max(1, others.size)
        p.pops[ideology] = v
        fx.changed()
    }

    /** Bumped whenever a ruling party changes (election, coup, forced government): flags and counter frames follow it. */
    var politicsVersion = 0; private set

    fun setRuling(tag: String, party: String) {
        val p = polity(tag) ?: return
        val changed = p.ruling != party
        p.ruling = party; fx.state(tag).modsDirty = true; politicsVersion++; fx.changed()
        if (changed) { fx.onActions.fire("on_ruling_party_change", tag); fx.onActions.fire("on_government_change", tag) }
    }

    private fun normalize(p: Polity) {
        val t = p.pops.values.sum()
        if (t <= 1e-9) return
        for (k in p.pops.keys.toList()) p.pops[k] = p.pops[k]!! * 100.0 / t
    }

    /** Daily change of a party in [tag]: the `<ideology>_drift` modifiers (percent points per day) and boosts by other countries. */
    fun driftOf(tag: String, ideology: String): Double {
        var d = fx.mod(tag, "${ideology}_drift")
        for ((k, ideo) in boosts) if (k.second == tag && ideo == ideology) d += def("BASE_BOOST_PARTY_POPULARITY_DAILY_DRIFT", 0.1)
        return d
    }

    fun dailyPolitics() {
        for (tag in polities.keys.toList()) {
            val p = polities[tag] ?: continue
            var any = false
            val deltas = HashMap<String, Double>()
            for (i in data.ideologies) { val d = driftOf(tag, i.id); if (d != 0.0) { deltas[i.id] = d; any = true } }
            if (!any) continue
            for ((i, d) in deltas) p.pops[i] = Math.max(0.0, (p.pops[i] ?: 0.0) + d)
            normalize(p)
        }
        // elections: the most popular party rules (suspended while the country is at war, as the shipped history suspends them by event)
        val today = fx.today
        for ((tag, p) in polities) {
            if (!p.elections || fx.host?.atWar(tag) == true) continue
            val last = p.lastElection ?: continue
            if (today < LocalDate.ofEpochDay(last).plusMonths(p.frequencyMonths.toLong()).toEpochDay()) continue
            p.lastElection = today
            val winner = p.pops.maxByOrNull { it.value }?.key ?: continue
            fx.onActions.fire("on_new_term_election", tag)
            if (winner != p.ruling) {
                p.ruling = winner
                fx.state(tag).modsDirty = true
                politicsVersion++
                fx.onActions.fire("on_ruling_party_change", tag); fx.onActions.fire("on_government_change", tag)
                news(tag, "Election: the ${data.localisation.display(winner)} party wins")
            } else news(tag, "Election: the ${data.localisation.display(winner)} party stays in power")
            fx.changed()
        }
    }

    // ------------------------------------------------------------------ advisors
    private val advisorCache = java.util.concurrent.ConcurrentHashMap<String, List<Advisor>>()
    private val traitDefs: Map<String, Block> by lazy { Advisors.traits(root) }

    fun advisorsOf(tag: String): List<Advisor> = advisorCache.getOrPut(tag) { try { Advisors.forCountry(data, tag) } catch (_: Throwable) { emptyList() } }

    /** Parse the advisor lists of [tags] ahead of time (worker thread). */
    fun preload(tags: Collection<String>) {
        traitDefs
        io.cwmobile.data.parallelMap(tags.toList()) { t -> advisorsOf(t); 0 }
        for (t in tags) try { polity(t) } catch (_: Throwable) { }
    }

    fun slotCapacity(slot: String): Int = when (slot) {
        "political_advisor" -> def("POLITICAL_ADVISOR_SLOTS_IN_MENU", 3.0).toInt()
        "high_command" -> 3
        else -> 1
    }

    fun advisorCost(a: Advisor): Int = a.cost ?: (if (a.slot == "political_advisor") def("DEFAULT_PP_COST_FOR_POLITICAL_ADVISOR", 150.0) else def("DEFAULT_PP_COST_FOR_MILITARY_ADVISOR", 50.0)).toInt()

    fun isHired(tag: String, a: Advisor) = a.id in fx.state(tag).ideas

    /** Advisors of [tag] that pass `allowed` and `visible` (hired ones always show), with whether they can be hired now. */
    fun advisorPool(tag: String): List<AdvisorView> {
        val cs = fx.state(tag)
        val out = ArrayList<AdvisorView>()
        val used = HashMap<String, Int>()
        val all = advisorsOf(tag)
        for (a in all) if (a.id in cs.ideas) used.merge(a.slot, 1, Int::plus)
        val sc = Scope(tag)
        for (a in all) {
            val hired = a.id in cs.ideas
            if (!hired) {
                if (fx.conditions.evalLenient(a.allowed, sc) == Tri.FALSE) continue
                if (fx.conditions.evalLenient(a.visible, sc) == Tri.FALSE) continue
            }
            val cost = advisorCost(a)
            var reason = ""
            if (!hired) {
                if (fx.conditions.evalLenient(a.available, sc) == Tri.FALSE) reason = "Not available now."
                else if ((used[a.slot] ?: 0) >= slotCapacity(a.slot)) reason = "No free ${a.slot.replace('_', ' ')} slot: dismiss one first."
                else if (cs.pp < cost) reason = "Not enough political power ($cost)."
            }
            out.add(AdvisorView(a, hired, !hired && reason.isEmpty(), reason, cost))
        }
        return out
    }

    /** Advisors of [tag] whose `allowed`, `visible` and `available` do not rule them out, checked at most once every 30 game days (the AI looks at this often and the conditions are not cheap). */
    private class Eligible(val day: Long, val list: List<Advisor>)
    private val eligibleCache = HashMap<String, Eligible>()
    fun advisorsEligible(tag: String): List<Advisor> {
        eligibleCache[tag]?.let { if (fx.today - it.day in 0..29) return it.list }
        val sc = Scope(tag)
        val list = advisorsOf(tag).filter { a ->
            fx.conditions.evalLenient(a.allowed, sc) != Tri.FALSE && fx.conditions.evalLenient(a.visible, sc) != Tri.FALSE && fx.conditions.evalLenient(a.available, sc) != Tri.FALSE
        }
        eligibleCache[tag] = Eligible(fx.today, list)
        return list
    }

    /** Free slots of the advisor category [slot] of [tag]. */
    fun freeSlots(tag: String, slot: String): Int {
        val cs = fx.state(tag)
        return slotCapacity(slot) - advisorsOf(tag).count { it.slot == slot && it.id in cs.ideas }
    }

    fun hire(tag: String, id: String): Check {
        val adv = advisorsOf(tag).firstOrNull { it.id == id } ?: return Check(false, "Unknown advisor.")
        val cs = fx.state(tag)
        if (adv.id in cs.ideas) return Check(false, "Already hired.")
        val sc = Scope(tag)
        if (fx.conditions.evalLenient(adv.allowed, sc) == Tri.FALSE || fx.conditions.evalLenient(adv.visible, sc) == Tri.FALSE) return Check(false, "Unknown advisor.")
        if (fx.conditions.evalLenient(adv.available, sc) == Tri.FALSE) return Check(false, "Not available now.")
        if (freeSlots(tag, adv.slot) <= 0) return Check(false, "No free ${adv.slot.replace('_', ' ')} slot: dismiss one first.")
        val cost = advisorCost(adv)
        if (cs.pp < cost) return Check(false, "Not enough political power ($cost).")
        cs.pp -= cost
        cs.ideas.add(id); cs.modsDirty = true
        fx.syncEconomy(tag); fx.changed()
        return Check(true, "${data.localisation.display(adv.nameKey, adv.nameKey)} hired.", cost.toDouble())
    }

    fun dismiss(tag: String, id: String): Check {
        val cs = fx.state(tag)
        if (!cs.ideas.remove(id)) return Check(false, "Not hired.")
        cs.modsDirty = true; fx.syncEconomy(tag); fx.changed()
        return Check(true, "Dismissed.")
    }

    /** The numeric modifiers a hired [a] would give [tag] (traits plus its own modifier), for the AI choice. */
    fun advisorMods(a: Advisor): Map<String, Double> {
        val m = HashMap<String, Double>()
        for (t in a.traits) Advisors.numericModifiers(traitDefs[t], m)
        if (data.ideas[a.id] == null) Advisors.numericModifiers(a.modifier, m)
        return m
    }

    /** Adds the modifiers of the advisor idea or character [id] (traits of common/country_leader plus its own modifier) to [out]. */
    fun addAdvisorMods(tag: String, id: String, out: MutableMap<String, Double>) {
        val adv = advisorsOf(tag).firstOrNull { it.id == id } ?: return
        val m = HashMap<String, Double>()
        for (t in adv.traits) Advisors.numericModifiers(traitDefs[t], m)
        // the idea of a generic advisor already contributes its own `modifier` through the idea list
        if (data.ideas[id] == null) Advisors.numericModifiers(adv.modifier, m)
        for ((k, v) in m) out.merge(k, v, Double::plus)
    }

    // ------------------------------------------------------------------ daily
    fun daily() {
        val today = fx.today
        for (j in justifying.values.toList()) {
            if (!live(j.actor) || !live(j.target) || atWar(j.actor, j.target)) { justifying.remove(key(j.actor, j.target)); continue }
            val cs = fx.state(j.actor)
            if (cs.pp < j.dailyCost) continue  // paused until the power is there
            cs.pp -= j.dailyCost
            j.done++
            if (j.done >= j.days) {
                justifying.remove(key(j.actor, j.target))
                grantGoal(j.actor, j.target, j.type)
                fx.tension.justified(j.actor, j.target)
                news(j.actor, "War goal against ${name(j.target)} justified")
            }
        }
        goals.removeAll { it.expires < today || !live(it.target) }
        for (g in boosts.entries.toList()) {
            val cs = fx.state(g.key.first)
            if (cs.pp < boostCost()) { boosts.remove(g.key); continue }
            cs.pp -= boostCost()
        }
        // relations that end with a war
        guarantees.removeAll { (a, b) -> atWar(a, b) || !live(b) || !live(a) }
        access.removeAll { (a, b) -> atWar(a, b) || !live(a) }
        val tp = System.nanoTime(); dailyPolitics(); io.cwmobile.Perf.slow("dip.politics", tp)
        val tr = System.nanoTime(); fx.tension.daily(); fx.opinions.daily(); dailyRelations(); io.cwmobile.Perf.slow("dip.relations", tr)
        val ta = System.nanoTime(); ai.daily(); io.cwmobile.Perf.slow("dip.ai", ta)
        val monthKey = fx.date.monthValue + 12 * fx.date.year
        if (aiJustify && fx.date.dayOfMonth == 1 && lastAiMonth != monthKey) { lastAiMonth = monthKey; val tm = System.nanoTime(); aiMonthly(); io.cwmobile.Perf.slow("dip.aiMonthly", tm) }
    }

    /** Truces and pacts expire, improving relations costs upkeep and raises the other opinion of us. */
    private fun dailyRelations() {
        val today = fx.today
        if (truces.values.any { it <= today }) { truces.values.removeAll { it <= today }; relVersion++ }
        if (offers.any { today - it.day > OFFER_LIFE_DAYS }) { offers.removeAll { today - it.day > OFFER_LIFE_DAYS }; relVersion++ }
        if (demilitarized.values.any { it <= today }) { demilitarized.values.removeAll { it <= today }; relVersion++ }
        val expiry = def("NAP_EXPIRY_MONTHS", 48.0).toLong()
        if (naps.isNotEmpty()) {
            val gone = naps.filter { java.time.LocalDate.ofEpochDay(it.value).plusMonths(expiry).toEpochDay() <= today }.keys
            if (gone.isNotEmpty()) { naps.keys.removeAll(gone); relVersion++ }
        }
        for (p in improving.toList()) {
            val (a, t) = p
            val cs = fx.state(a)
            val up = improveUpkeep(a, t)
            if (!live(t) || atWar(a, t) || cs.pp < up) { improving.remove(p); relVersion++; continue }
            cs.pp -= up
            fx.opinions.bump(t, a, "improve_relation", IMPROVE_PER_DAY, IMPROVE_CAP)
        }
    }

    /**
     * AI: every live AI country looks at its war goals and wishes once (the sweep behind the old monthly check). The rules live in
     * [io.cwmobile.ai.AiWarPlanner]; the daily AI diplomacy calls the same planner for one country at a time.
     */
    fun aiMonthly() { fx.war.sweep() }

    /** [target] owns a state that is a core of [actor] (irredentism: the only reason the AI invents for a war). */
    private fun hasClaim(actor: String, target: String, host: FxHost): Boolean = host.ownedStates(target).any { st -> actor in (data.states[st]?.cores ?: emptyList()) }

    // ------------------------------------------------------------------ save
    fun serialize(): String {
        val sw = java.io.StringWriter()
        val w = com.badlogic.gdx.utils.Json(com.badlogic.gdx.utils.JsonWriter.OutputType.json)
        w.setWriter(sw)
        w.writeObjectStart()
        w.writeArrayStart("justifying"); for (j in justifying.values) { w.writeObjectStart(); w.writeValue("a", j.actor); w.writeValue("t", j.target); w.writeValue("type", j.type); w.writeValue("days", j.days); w.writeValue("done", j.done); w.writeValue("cost", j.dailyCost); w.writeObjectEnd() }; w.writeArrayEnd()
        w.writeArrayStart("goals"); for (g in goals) { w.writeObjectStart(); w.writeValue("a", g.actor); w.writeValue("t", g.target); w.writeValue("type", g.type); w.writeValue("exp", g.expires); w.writeObjectEnd() }; w.writeArrayEnd()
        w.writeArrayStart("guarantees"); for ((a, b) in guarantees) { w.writeValue(a); w.writeValue(b) }; w.writeArrayEnd()
        w.writeArrayStart("access"); for ((a, b) in access) { w.writeValue(a); w.writeValue(b) }; w.writeArrayEnd()
        w.writeArrayStart("boosts"); for ((k, v) in boosts) { w.writeValue(k.first); w.writeValue(k.second); w.writeValue(v) }; w.writeArrayEnd()
        w.writeArrayStart("polities")
        for ((tag, p) in polities) {
            w.writeObjectStart(); w.writeValue("tag", tag); w.writeValue("ruling", p.ruling); w.writeValue("last", p.lastElection ?: Long.MIN_VALUE); w.writeValue("freq", p.frequencyMonths); w.writeValue("elections", p.elections)
            w.writeArrayStart("pops"); for ((k, v) in p.pops) { w.writeValue(k); w.writeValue(v) }; w.writeArrayEnd(); w.writeObjectEnd()
        }
        w.writeArrayEnd()
        w.writeValue("lastAiMonth", lastAiMonth)
        w.writeArrayStart("truces"); for ((k, v) in truces) { w.writeValue(k); w.writeValue(v) }; w.writeArrayEnd()
        w.writeArrayStart("naps"); for ((k, v) in naps) { w.writeValue(k); w.writeValue(v) }; w.writeArrayEnd()
        w.writeArrayStart("demil"); for ((k, v) in demilitarized) { w.writeValue(k); w.writeValue(v) }; w.writeArrayEnd()
        w.writeArrayStart("improving"); for ((a, b) in improving) { w.writeValue(a); w.writeValue(b) }; w.writeArrayEnd()
        w.writeArrayStart("offers"); for (o in offers) { w.writeObjectStart(); w.writeValue("id", o.id); w.writeValue("kind", o.kind); w.writeValue("from", o.from); w.writeValue("to", o.to); w.writeValue("enemy", o.enemy); w.writeValue("war", o.warId); w.writeValue("att", o.attackerSide); w.writeValue("day", o.day); w.writeObjectEnd() }; w.writeArrayEnd()
        w.writeValue("nextOffer", nextOfferId)
        ai.serialize(w)
        fx.ai.serialize(w)
        fx.tension.serialize(w); fx.opinions.serialize(w); fx.peace.serialize(w)
        w.writeObjectEnd()
        return sw.toString()
    }

    fun deserialize(text: String?) {
        reset()
        if (text.isNullOrEmpty()) return
        val v = com.badlogic.gdx.utils.JsonReader().parse(text)
        v.get("justifying")?.forEach { j -> justifying[key(j.getString("a"), j.getString("t"))] = Justification(j.getString("a"), j.getString("t"), j.getString("type", "take_state"), j.getInt("days"), j.getInt("done"), j.getDouble("cost")) }
        v.get("goals")?.forEach { g -> goals.add(Goal(g.getString("a"), g.getString("t"), g.getString("type", "take_state"), g.getLong("exp"))) }
        v.get("guarantees")?.let { a -> var i = 0; while (i + 1 < a.size) { guarantees.add(a.get(i).asString() to a.get(i + 1).asString()); i += 2 } }
        v.get("access")?.let { a -> var i = 0; while (i + 1 < a.size) { access.add(a.get(i).asString() to a.get(i + 1).asString()); i += 2 } }
        v.get("boosts")?.let { a -> var i = 0; while (i + 2 < a.size) { boosts[a.get(i).asString() to a.get(i + 1).asString()] = a.get(i + 2).asString(); i += 3 } }
        v.get("polities")?.forEach { p ->
            val pops = LinkedHashMap<String, Double>()
            p.get("pops")?.let { a -> var i = 0; while (i + 1 < a.size) { pops[a.get(i).asString()] = a.get(i + 1).asDouble(); i += 2 } }
            val last = p.getLong("last", Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE }
            polities[p.getString("tag")] = Polity(p.getString("ruling", null), pops, last, p.getInt("freq", 48), p.getBoolean("elections", false))
        }
        lastAiMonth = v.getInt("lastAiMonth", -1)
        politicsVersion++
        v.get("truces")?.let { a -> var i = 0; while (i + 1 < a.size) { truces[a.get(i).asString()] = a.get(i + 1).asLong(); i += 2 } }
        v.get("naps")?.let { a -> var i = 0; while (i + 1 < a.size) { naps[a.get(i).asString()] = a.get(i + 1).asLong(); i += 2 } }
        v.get("demil")?.let { a -> var i = 0; while (i + 1 < a.size) { demilitarized[a.get(i).asInt()] = a.get(i + 1).asLong(); i += 2 } }
        v.get("improving")?.let { a -> var i = 0; while (i + 1 < a.size) { improving.add(a.get(i).asString() to a.get(i + 1).asString()); i += 2 } }
        v.get("offers")?.forEach { o -> offers.add(Offer(o.getInt("id"), o.getString("kind"), o.getString("from"), o.getString("to"), o.getString("enemy", null), o.getInt("war", 0), o.getBoolean("att", false), o.getLong("day", 0L))) }
        nextOfferId = v.getInt("nextOffer", 1)
        ai.deserialize(v)
        fx.ai.deserialize(v)
        fx.tension.deserialize(v); fx.opinions.deserialize(v); fx.peace.deserialize(v)
    }

    companion object {
        /** Justification points that are done per day (this engine's rate; the PC derives time from several modifiers). */
        const val JUSTIFY_POINTS_PER_DAY = 8.0
        /** Improve relations: opinion points the other country gains per day while we pay, and the most the modifier can reach (this engine's numbers; the game's `improve_relation` modifier only has a decay). */
        const val IMPROVE_PER_DAY = 0.5
        /** World tension points a country must have generated to count as a threat for the justification rule of democracies. */
        const val THREAT_POINTS = 10.0
        const val IMPROVE_CAP = 50.0
        /** A question to the player that nobody answered lapses after this many game days (the dialog pauses the clock, so this only hits one that was hidden). Engine rule. */
        const val OFFER_LIFE_DAYS = 30L
    }
}
