package io.cwmobile.military

/**
 * Who controls what. Implemented by the map model (and by a plain in-memory class in the tests). Owner is the legal owner of the
 * state a province belongs to, controller the country whose troops hold it (null/absent override = the owner).
 */
interface Territory {
    fun owner(province: Int): String?
    /** Country that currently controls [province] (the owner unless another country occupies it). */
    fun controller(province: Int): String?
    /** Occupy [province] for [tag]; passing the owner (or null) hands it back. */
    fun setController(province: Int, tag: String?)
    fun stateOf(province: Int): Int
    fun provincesOfState(state: Int): List<Int>
    /** Annex a whole state: new owner, and every province of it is controlled by the new owner. */
    fun setStateOwner(state: Int, tag: String)
    /** Victory points of a province (0 when none). */
    fun victoryPoints(province: Int): Int
    /** Province holding the capital of [tag] (its highest-VP province in the capital state), or null. */
    fun capitalProvince(tag: String): Int?
    /** Every land province legally owned by [tag]. */
    fun ownedProvinces(tag: String): Collection<Int>
    /** Provinces [tag] controls without owning them (occupied land). */
    fun occupiedBy(tag: String): Collection<Int> = controllerOverrides().filter { it.value == tag }.keys
    /** Provinces whose controller differs from their owner: province -> controller (for saves). */
    fun controllerOverrides(): Map<Int, String>
    /** States whose owner differs from the start state: state -> owner (for saves). */
    fun stateOwnerChanges(): Map<Int, String>
    /** Manpower of the states currently owned by [tag] (sum of the states' `manpower`), or -1 when unknown (then replenishment is unlimited). */
    fun manpower(tag: String): Long = -1L
    /** Re-apply saved control on top of the start state. */
    fun restoreControl(controllers: Map<Int, String>, stateOwners: Map<Int, String>)
}

/** One war. SIMPLIFIED: two sides of countries. Allies/factions are not loaded, so a war is normally attacker vs defender. */
class War(val id: Int, val attacker: String, val defender: String, val startDay: Long) {
    val attackers = LinkedHashSet<String>().also { it.add(attacker) }
    val defenders = LinkedHashSet<String>().also { it.add(defender) }
    fun sideOf(tag: String): Int = if (tag in attackers) 0 else if (tag in defenders) 1 else -1
    fun involves(tag: String) = sideOf(tag) >= 0
    override fun toString() = "War#$id($attacker v $defender)"
}

/** What the war simulation tells the diplomacy layer (world tension, truces, calls to arms, peace conferences). Every method may stay empty. */
interface WarListener {
    /** [war] was just declared (the defenders' automatic helpers are already in). */
    fun warStarted(war: War) {}
    /** [war] left the book (white peace, or a side ran out of countries). Both sides still hold the countries that were in it at the end. */
    fun warEnded(war: War) {}
    /** [tag] entered [war] on a side after the declaration (call to arms). */
    fun joined(war: War, tag: String, attackers: Boolean) {}
    /** [tag] capitulated to [winners] (country -> contribution to the war). True when a peace conference decides what happens to its land. */
    fun capitulated(tag: String, winners: Map<String, Double>): Boolean = false
    /** War score for taking [province] for the first time. */
    fun provinceScore(province: Int): Double = 0.0
    /** War score for [lossFraction] of a division strength destroyed. */
    fun damageScore(lossFraction: Double): Double = 0.0
}

/** All running wars and the countries that have capitulated. */
class WarBook {
    val wars = ArrayList<War>()
    /** Called for every war that is removed by [leave] or [makePeace]. */
    var onEnded: ((War) -> Unit)? = null
    val capitulated = LinkedHashSet<String>()
    private var nextId = 1

    fun atWar(a: String, b: String): Boolean {
        if (a == b) return false
        for (w in wars) { val sa = w.sideOf(a); val sb = w.sideOf(b); if (sa >= 0 && sb >= 0 && sa != sb) return true }
        return false
    }

    fun isAtWar(tag: String): Boolean = wars.any { it.involves(tag) }

    /** Countries [tag] is at war with. */
    fun enemiesOf(tag: String): Set<String> {
        val out = LinkedHashSet<String>()
        for (w in wars) { val s = w.sideOf(tag); if (s >= 0) out.addAll(if (s == 0) w.defenders else w.attackers) }
        return out
    }

    fun sameSide(a: String, b: String): Boolean = a == b || wars.any { w -> val sa = w.sideOf(a); sa >= 0 && sa == w.sideOf(b) }

    /**
     * Declare war. SIMPLIFIED: no war goal, justification, tension or guarantees are needed. Returns null when it is not possible
     * (same country, already at war, or the target has capitulated and has nothing left).
     */
    fun declare(attacker: String, defender: String, day: Long): War? {
        if (attacker == defender || atWar(attacker, defender)) return null
        if (attacker in capitulated || defender in capitulated) return null
        val w = War(nextId++, attacker, defender, day)
        wars.add(w)
        return w
    }

    /** Remove [tag] from every war it is in; wars that then have an empty side end. Returns the wars that ended. */
    fun leave(tag: String): List<War> {
        val ended = ArrayList<War>()
        for (w in wars.toList()) {
            w.attackers.remove(tag); w.defenders.remove(tag)
            if (w.attackers.isEmpty() || w.defenders.isEmpty()) { wars.remove(w); ended.add(w) }
        }
        for (w in ended) onEnded?.invoke(w)
        return ended
    }

    fun makePeace(a: String, b: String): Boolean {
        val ws = wars.filter { w -> w.sideOf(a) >= 0 && w.sideOf(b) >= 0 && w.sideOf(a) != w.sideOf(b) }
        wars.removeAll(ws.toSet())
        for (w in ws) onEnded?.invoke(w)
        return ws.isNotEmpty()
    }

    fun clear() { wars.clear(); capitulated.clear(); nextId = 1 }

    fun restore(list: List<WarSave>, cap: List<String>) {
        clear()
        for (s in list) {
            val w = War(s.id, s.attacker, s.defender, s.startDay)
            w.attackers.clear(); w.attackers.addAll(s.attackers)
            w.defenders.clear(); w.defenders.addAll(s.defenders)
            wars.add(w)
            nextId = maxOf(nextId, s.id + 1)
        }
        capitulated.addAll(cap)
    }

    fun toSave(): List<WarSave> = wars.map { WarSave(it.id, it.attacker, it.defender, it.startDay, it.attackers.toList(), it.defenders.toList()) }
}

class WarSave(val id: Int, val attacker: String, val defender: String, val startDay: Long, val attackers: List<String>, val defenders: List<String>)
class DivisionSave(val id: Int, val strength: Double, val organisation: Double, val removed: Boolean, val supplyStock: Double = SupplyDefines.DEFAULT_GRACE, val oosHours: Double = 0.0, /** Only when a script gave the division to another country. */ val owner: String? = null)
class BattleSave(
    val id: Int, val province: Int, val seed: Long, val hours: Int, val attackers: IntArray, val defenders: IntArray, val origins: IntArray,
    /** Tactics state: the phase, the picked tactics (and whether each was countered), the hour of the next pick, and the divisions on the front lines. */
    val phase: String = "", val tacticA: String? = null, val tacticAx: Boolean = false, val tacticD: String? = null, val tacticDx: Boolean = false,
    val nextSwap: Int = 0, val frontA: IntArray = IntArray(0), val frontD: IntArray = IntArray(0),
)

/** War state in a save: wars, who holds which province, annexed states, divisions that differ from their start state, battles. */
class WarSaveState(
    val wars: List<WarSave>,
    val capitulated: List<String>,
    /** province id -> controller tag */
    val controllers: Map<Int, String>,
    /** state id -> owner tag, only the states that changed owner */
    val stateOwners: Map<Int, String>,
    val divisions: List<DivisionSave>,
    val battles: List<BattleSave>,
    val nextBattleId: Int,
    /** Manpower already spent on replenishing divisions, per country (see [WarSim] replenishment). */
    val manpowerUsed: Map<String, Double> = emptyMap(),
    /** Open white peace offers from AI countries to the player: AI tag -> day the offer lapses. */
    val peaceOffers: Map<String, Long> = emptyMap(),
    /** AI tag -> day before which it will not offer peace again. */
    val peaceCooldown: Map<String, Long> = emptyMap(),
    /** Armies with their battle plans (see [ArmyBook]). */
    val armies: List<ArmySave> = emptyList(),
    /** War contribution (score) "winner>victim" -> points, for the peace conference. */
    val contribution: Map<String, Double> = emptyMap(),
    /** Army groups under field marshals (see [ArmyGroup]). */
    val groups: List<GroupSave> = emptyList(),
)

/** Pure rules the simulation uses (kept free of the world so they can be unit tested). */
object WarRules {
    /**
     * Pick the province a beaten division at [from] falls back to, or -1 when it is surrounded (it is then destroyed).
     * A candidate is a land neighbour held by [tag] (or a country on its war side) with no enemy division in it and no battle. Among the
     * candidates the one farthest from the attackers' origin provinces wins, then own land, then the lowest id.
     */
    fun chooseRetreat(
        from: Int, tag: String, neighbours: (Int) -> List<Int>, controller: (Int) -> String?, owner: (Int) -> String?,
        friendly: (String?) -> Boolean, enemyDivisionsIn: (Int) -> Boolean, attackerOrigins: Collection<Int>, distance: (Int, Int) -> Double,
        blocked: (Int) -> Boolean = { false },
    ): Int {
        var best = -1
        var bestKey = doubleArrayOf(-1.0, -1.0)
        for (n in neighbours(from)) {
            if (blocked(n)) continue
            val c = controller(n)
            if (c != tag && !friendly(c)) continue
            if (enemyDivisionsIn(n)) continue
            val away = if (attackerOrigins.isEmpty()) 0.0 else attackerOrigins.minOf { distance(it, n) }
            val own = if (owner(n) == tag) 1.0 else 0.0
            val key = doubleArrayOf(away, own)
            if (best == -1 || key[0] > bestKey[0] + 1e-9 || (Math.abs(key[0] - bestKey[0]) <= 1e-9 && (key[1] > bestKey[1] || (key[1] == bestKey[1] && n < best)))) { best = n; bestKey = key }
        }
        return best
    }

    /**
     * Capitulation test (SIMPLIFIED, not the PC surrender progress which also grows over time and counts collaboration): a country
     * at war capitulates when it no longer controls its capital province and controls less than [heldShareLimit] of the victory
     * points of the provinces it owns. The share is `1 - BASE_SURRENDER_LIMIT` (0.8 occupied in the shipped defines; the code
     * used 0.5 before, which made small countries fall within two weeks).
     */
    fun capitulates(tag: String, territory: Territory, heldShareLimit: Double = 0.2): Boolean {
        val cap = territory.capitalProvince(tag) ?: return false
        if (territory.controller(cap) == tag) return false
        var total = 0; var held = 0
        for (p in territory.ownedProvinces(tag)) {
            val vp = territory.victoryPoints(p)
            if (vp <= 0) continue
            total += vp
            if (territory.controller(p) == tag) held += vp
        }
        if (total == 0) return true
        return held.toDouble() / total < heldShareLimit
    }
}
