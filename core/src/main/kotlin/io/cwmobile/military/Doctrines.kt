package io.cwmobile.military

import io.cwmobile.data.CountryStart
import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameDate
import io.cwmobile.data.TechMod
import io.cwmobile.data.Techs
import io.cwmobile.script.Block

/** One track of a grand doctrine (`common/doctrines/tracks`): infantry, combat support, armor, operations. */
class DoctrineTrack(
    val id: String, val name: String?, val masteryMultiplier: Double, val categories: Set<String>, val subUnits: Set<String>,
    /** Sprites of the game's doctrine window: track background, milestone icon and its decoration. */
    val background: String? = null, val icon: String? = null, val iconFrame: String? = null,
)

/** A reward of a sub-doctrine: it unlocks when the track has gathered enough mastery. */
class DoctrineReward(val id: String, val mods: List<TechMod>, val mastery: Double?, val tactics: List<String> = emptyList())

/** A land sub-doctrine (`common/doctrines/subdoctrines/land`): chosen for a track by paying army experience. */
class SubDoctrine(
    val id: String, val tracks: List<String>, val name: String?, val xpCost: Int,
    /** Effects that apply as soon as it is active. */
    val mods: List<TechMod>,
    /** Rewards in file order; each unlocks after `DEFAULT_REWARD_MASTERY` (or its own `mastery`) more mastery. */
    val rewards: List<DoctrineReward>,
    val masteryCategories: Set<String>, val masterySubUnits: Set<String>, val masteryMultiplier: Double?,
    val description: String? = null, val icon: String? = null,
    /** False for variants the game only shows without some DLC (the data has `visible = { NOT = { has_dlc = ... } }`; all DLCs are assumed owned). */
    val visible: Boolean = true,
    /** `enable_tactic` of the sub-doctrine (usable as soon as it is active). */
    val tactics: List<String> = emptyList(),
)

/** A land grand doctrine (`common/doctrines/grand_doctrines/land_grand_doctrines.txt`). */
class GrandDoctrine(
    val id: String, val name: String?, val xpCost: Int, val tracks: List<String>,
    val mods: List<TechMod>,
    /** One block of effects per track (same order as [tracks]), granted when that track is completed. */
    val milestones: List<List<TechMod>>,
    val description: String? = null, val icon: String? = null,
    /** `enable_tactic` of the grand doctrine itself and of each milestone (same order as [milestones]). */
    val tactics: List<String> = emptyList(), val milestoneTactics: List<List<String>> = emptyList(),
)

/** All land doctrine data of the install. */
class DoctrineDefs(
    val grand: Map<String, GrandDoctrine>, val subs: Map<String, SubDoctrine>, val tracks: Map<String, DoctrineTrack>,
    val rewardMastery: Double, val maxMonthlyMastery: Double, val trainingMasteryFactor: Double, val baseMasteryManpower: Double,
) {
    /** Sub-doctrines that can be picked for [track]. */
    fun subsOf(track: String): List<SubDoctrine> = subs.values.filter { track in it.tracks && it.visible }

    companion object {
        fun load(root: DataRoot): DoctrineDefs {
            val tracks = LinkedHashMap<String, DoctrineTrack>()
            for (f in root.listFiles("common/doctrines/tracks", "txt")) {
                if (!f.name.startsWith("land")) continue
                val doc = try { root.parse(f).root } catch (_: Throwable) { continue }
                for (n in doc.keyed()) {
                    val b = n.block ?: continue
                    val m = b.block("mastery")
                    tracks[n.key!!] = DoctrineTrack(n.key!!, b.string("name"), m?.double("multiplier") ?: 1.0, m?.block("categories")?.items()?.toSet() ?: emptySet(), m?.block("sub_units")?.items()?.toSet() ?: emptySet(),
                        b.string("background"), b.string("icon"), b.string("icon_frame"))
                }
            }
            val grand = LinkedHashMap<String, GrandDoctrine>()
            for (f in root.listFiles("common/doctrines/grand_doctrines", "txt")) {
                if (!f.name.startsWith("land")) continue
                val doc = try { root.parse(f).root } catch (_: Throwable) { continue }
                for (n in doc.keyed()) {
                    val b = n.block ?: continue
                    if (b.string("folder") != "land") continue
                    val ms = b.block("milestones")?.entries?.mapNotNull { e -> (e.value as? Block)?.let { Techs.modsOf(it, Techs.DOCTRINE_STRUCTURAL) } } ?: emptyList()
                    val mt = b.block("milestones")?.entries?.mapNotNull { e -> (e.value as? Block)?.strings("enable_tactic") } ?: emptyList()
                    grand[n.key!!] = GrandDoctrine(n.key!!, b.string("name"), b.int("xp_cost") ?: 100, b.block("tracks")?.items() ?: emptyList(), Techs.modsOf(b, Techs.DOCTRINE_STRUCTURAL), ms, b.string("description"), b.string("icon"), b.strings("enable_tactic"), mt)
                }
            }
            val subs = LinkedHashMap<String, SubDoctrine>()
            for (f in root.listFiles("common/doctrines/subdoctrines/land", "txt")) {
                val doc = try { root.parse(f).root } catch (_: Throwable) { continue }
                for (n in doc.keyed()) {
                    val b = n.block ?: continue
                    val tr = b.string("track")?.let { listOf(it) } ?: b.block("track")?.items() ?: continue
                    val rewards = b.block("rewards")?.keyed()?.mapNotNull { r ->
                        val rb = r.block ?: return@mapNotNull null
                        DoctrineReward(r.key!!, Techs.modsOf(rb, Techs.DOCTRINE_STRUCTURAL), rb.double("mastery"), rb.strings("enable_tactic"))
                    } ?: emptyList()
                    val m = b.block("mastery")
                    subs[n.key!!] = SubDoctrine(
                        n.key!!, tr, b.string("name"), b.int("xp_cost") ?: 100, Techs.modsOf(b, Techs.DOCTRINE_STRUCTURAL), rewards,
                        m?.block("categories")?.items()?.toSet() ?: emptySet(), m?.block("sub_units")?.items()?.toSet() ?: emptySet(), m?.double("multiplier"),
                        b.string("description"), b.string("icon"), OobLoader.limitHolds(b.block("visible")) { true }, b.strings("enable_tactic"),
                    )
                }
            }
            val ld = LandDefines.load(root)
            return DoctrineDefs(grand, subs, tracks, ld.rewardMastery, ld.maxMonthlyMastery, ld.trainingMasteryFactor, ld.masteryManpower)
        }
    }
}

/** A sub-doctrine a country picked for a track, and the mastery it gathered since. */
class DoctrinePick(val sub: String, var mastery: Double)

/** The land doctrine of one country: at most one grand doctrine, one sub-doctrine per track. */
class DoctrineState {
    var grand: String? = null
    val picks = LinkedHashMap<String, DoctrinePick>()
    var version = 0

    fun clear() { grand = null; picks.clear(); version++ }

    /** Number of rewards of the pick in [track] that have unlocked, given the doctrine data. */
    fun unlocked(defs: DoctrineDefs, track: String): Int {
        val p = picks[track] ?: return 0
        val s = defs.subs[p.sub] ?: return 0
        var left = p.mastery
        var n = 0
        for (r in s.rewards) { val need = r.mastery ?: defs.rewardMastery; if (left + 1e-9 >= need) { left -= need; n++ } else break }
        return n
    }

    /** True when every reward of [track]'s pick has unlocked (the grand doctrine's milestone for the track then applies). */
    fun trackDone(defs: DoctrineDefs, track: String): Boolean {
        val s = picks[track]?.let { defs.subs[it.sub] } ?: return false
        return s.rewards.isNotEmpty() && unlocked(defs, track) >= s.rewards.size
    }

    /** All modifiers the doctrine gives now: grand doctrine, active sub-doctrines, unlocked rewards, completed-track milestones. */
    fun mods(defs: DoctrineDefs): List<TechMod> {
        val out = ArrayList<TechMod>()
        val g = grand?.let { defs.grand[it] }
        if (g != null) out.addAll(g.mods)
        for ((track, p) in picks) {
            val s = defs.subs[p.sub] ?: continue
            out.addAll(s.mods)
            val u = unlocked(defs, track)
            for (i in 0 until u.coerceAtMost(s.rewards.size)) out.addAll(s.rewards[i].mods)
            if (g != null && trackDone(defs, track)) {
                val idx = g.tracks.indexOf(track)
                if (idx >= 0) g.milestones.getOrNull(idx)?.let { out.addAll(it) }
            }
        }
        return out
    }

    /** Tactics the doctrine enables now (`enable_tactic` of the grand doctrine, active sub-doctrines, unlocked rewards, completed-track milestones). */
    fun tactics(defs: DoctrineDefs): Set<String> {
        val out = LinkedHashSet<String>()
        val g = grand?.let { defs.grand[it] }
        if (g != null) out.addAll(g.tactics)
        for ((track, p) in picks) {
            val s = defs.subs[p.sub] ?: continue
            out.addAll(s.tactics)
            val u = unlocked(defs, track)
            for (i in 0 until u.coerceAtMost(s.rewards.size)) out.addAll(s.rewards[i].tactics)
            if (g != null && trackDone(defs, track)) { val idx = g.tracks.indexOf(track); if (idx >= 0) g.milestoneTactics.getOrNull(idx)?.let { out.addAll(it) } }
        }
        return out
    }

    /** Why [sub] cannot be picked for [track] now, or null when it can. [xp] is the country's army experience. */
    fun whyNot(defs: DoctrineDefs, track: String, sub: String, xp: Double): String? {
        val g = grand?.let { defs.grand[it] } ?: return "Choose a grand doctrine first"
        if (track !in g.tracks) return "This grand doctrine has no such track"
        val s = defs.subs[sub] ?: return "Unknown doctrine"
        if (track !in s.tracks) return "Not a doctrine of this track"
        if (picks[track]?.sub == sub) return "Already active"
        if (picks.any { it.key != track && it.value.sub == sub }) return "Already active in another track"
        if (xp + 1e-9 < s.xpCost) return "Needs ${s.xpCost} army experience"
        return null
    }
}

/** What a country's history says about its doctrines at a start date. */
class StartDoctrine(val grand: String?, val subs: Map<String, Double>)

object StartDoctrines {
    /** `set_grand_doctrine`, `set_sub_doctrine` and `add_mastery` of the history (top level, DLC-only `if` blocks, dated blocks up to [date]); only land grand doctrines count. */
    fun of(start: CountryStart, date: GameDate, defs: DoctrineDefs): StartDoctrine {
        var grand: String? = null
        val subs = LinkedHashMap<String, Double>()
        fun add(b: Block) {
            for (n in b.entries) {
                when (n.key?.lowercase()) {
                    "set_grand_doctrine" -> n.scalar?.text?.let { if (it in defs.grand) grand = it }
                    "set_sub_doctrine" -> n.scalar?.text?.let { if (it in defs.subs) subs.putIfAbsent(it, 0.0) }
                    "add_mastery" -> n.block?.let { m -> val sd = m.string("sub_doctrine"); if (sd != null && sd in subs) subs[sd] = (subs[sd] ?: 0.0) + (m.double("amount") ?: 0.0) }
                    "if" -> {
                        val ib = n.block ?: continue
                        if (OobLoader.limitHolds(ib.block("limit")) { true }) add(Block(ib.entries.filter { !it.key.equals("else", true) && !it.key.equals("else_if", true) && it.key != "limit" }))
                        else ib.entries.firstOrNull { it.key.equals("else", true) }?.block?.let { add(it) }
                    }
                }
            }
        }
        add(start.raw)
        for ((d, b) in start.raw.entries.mapNotNull { e -> GameDate.parse(e.key)?.let { d -> e.block?.let { d to it } } }.sortedBy { it.first }) { if (d > date) break; add(b) }
        return StartDoctrine(grand, subs)
    }
}
