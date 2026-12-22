package io.cwmobile.flow

import io.cwmobile.economy.EconomySim
import io.cwmobile.military.LandSystems
import io.cwmobile.military.MilitaryWorld
import io.cwmobile.military.Territory
import io.cwmobile.military.WarBook

/**
 * One line of the ledger tables: what the engine's simulation knows about a country. All numbers come from the running simulation;
 * nothing here is a PC value (the PC's intelligence ledger shows estimates by intel level, this one shows the true state).
 */
class CountryRow(
    val tag: String,
    val divisions: Int,
    /** Divisions the country lost (destroyed, disbanded in a capitulation). */
    val lostDivisions: Int,
    /** Mean strength of the standing divisions, 0..1. */
    val avgStrength: Double,
    /** Men lost in battle by all divisions the country ever had in this game (the sum of the divisions' own counters). */
    val casualties: Double,
    val manpower: Long,
    val civ: Int, val mil: Int, val dock: Int,
    val states: Int,
    val techs: Int,
    val atWar: Boolean,
) {
    val industry: Int get() = civ + mil + dock
}

enum class RankBy(val title: String) {
    DIVISIONS("Divisions"), INDUSTRY("Industry"), MANPOWER("Manpower"), CASUALTIES("Casualties"), STATES("States"), TECHS("Technologies");

    fun value(r: CountryRow): Double = when (this) {
        DIVISIONS -> r.divisions.toDouble(); INDUSTRY -> r.industry.toDouble(); MANPOWER -> r.manpower.toDouble()
        CASUALTIES -> r.casualties; STATES -> r.states.toDouble(); TECHS -> r.techs.toDouble()
    }
}

object LedgerCalc {
    /** The [n] best countries by [by] (ties by tag), always including [tag] when it is ranked; the player's rank is returned with them. */
    fun top(rows: Collection<CountryRow>, by: RankBy, n: Int, tag: String): Pair<List<CountryRow>, Int> {
        val sorted = rows.filter { by.value(it) > 0.0 || it.tag == tag }.sortedWith(compareByDescending<CountryRow> { by.value(it) }.thenBy { it.tag })
        val rank = sorted.indexOfFirst { it.tag == tag } + 1
        val out = ArrayList(sorted.take(n))
        if (rank > n) { out.removeAt(out.size - 1); out.add(sorted[rank - 1]) }
        return out to rank
    }

    /**
     * Rows of every country that has a division, an economy or land, from the live simulation. One pass over the divisions, one over
     * the economies and one over the states: cheap enough for a window that rebuilds on demand (a few milliseconds for 1300 divisions).
     */
    fun collect(world: MilitaryWorld?, eco: EconomySim?, territory: Territory?, stateOwner: Map<Int, String?>, wars: WarBook?): List<CountryRow> {
        class Acc { var div = 0; var lost = 0; var str = 0.0; var cas = 0.0 }
        val acc = HashMap<String, Acc>()
        if (world != null) for (d in world.divisions) {
            val a = acc.getOrPut(d.owner) { Acc() }
            a.cas += d.casualties
            if (d.removed) a.lost++ else { a.div++; a.str += d.strength }
        }
        val states = HashMap<String, Int>()
        for (o in stateOwner.values) if (o != null) states.merge(o, 1, Int::plus)
        val tags = LinkedHashSet<String>()
        tags.addAll(acc.keys); eco?.countries?.keys?.let { tags.addAll(it) }; tags.addAll(states.keys)
        val out = ArrayList<CountryRow>(tags.size)
        for (t in tags) {
            val a = acc[t]; val e = eco?.eco(t)
            out.add(CountryRow(t, a?.div ?: 0, a?.lost ?: 0, if (a == null || a.div == 0) 0.0 else a.str / a.div, a?.cas ?: 0.0,
                e?.manpower?.toLong() ?: 0L, e?.civ ?: 0, e?.mil ?: 0, e?.dock ?: 0, states[t] ?: 0, e?.researched?.size ?: 0, wars?.isAtWar(t) == true))
        }
        return out
    }

    /** The sample of the player for the history graphs. */
    fun sample(epochDay: Long, r: CountryRow) =
        LedgerSample(epochDay, r.divisions, r.manpower, r.civ, r.mil, r.dock, r.states, r.casualties, r.techs, r.atWar)
}

/** What the "Military" tab shows of one country that is not a ranking: divisions by template, experience, equipment stock. */
class MilitaryDetail(
    val byTemplate: List<Pair<String, Int>>,
    val avgOrganisation: Double,
    val inBattle: Int,
    val experience: Double,
    val equipLost: Double,
    val equipReturned: Double,
    /** Equipment id -> units in the stockpile, largest first. */
    val stock: List<Pair<String, Double>>,
    val commanders: Int,
)

object MilitaryDetails {
    fun of(tag: String, world: MilitaryWorld?, eco: EconomySim?, land: LandSystems?, inBattle: (Int) -> Boolean): MilitaryDetail {
        val mine = world?.divisionsOf(tag) ?: emptyList()
        val byTpl = mine.groupingBy { it.template.name }.eachCount().entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }).map { it.key to it.value }
        val org = if (mine.isEmpty()) 0.0 else mine.sumOf { it.organisation } / mine.size
        val lc = land?.countries?.get(tag)
        val stock = eco?.eco(tag)?.stock?.entries?.filter { it.value >= 1.0 }?.sortedByDescending { it.value }?.map { it.key to it.value } ?: emptyList()
        return MilitaryDetail(byTpl, org, mine.count { inBattle(it.id) }, lc?.xp ?: 0.0, lc?.equipLost ?: 0.0, lc?.equipReturned ?: 0.0, stock, lc?.commanders?.size ?: 0)
    }
}
