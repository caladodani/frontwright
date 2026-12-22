package io.cwmobile.fx

import io.cwmobile.data.CountryHistory
import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameDate
import io.cwmobile.data.dated
import io.cwmobile.script.Block
import io.cwmobile.script.Scalar

/** One faction: the leader founded it, members were added by `add_to_faction`. */
class Faction(val id: Int, var name: String?, var leader: String) {
    val members = LinkedHashSet<String>().also { it.add(leader) }
}

/**
 * Basic factions and subjects (SIMPLIFIED: no faction goals, no rules, no invitations or leaving by opinion). Membership is read
 * from history/countries: `create_faction` / `create_faction_from_template` found a faction led by the file's country,
 * `add_to_faction = X` (in the scope of the country whose faction it is) adds X, and `set_autonomy = { target = X }` makes X a
 * subject of the file's country. Effects of the same names change it while the game runs.
 */
class Factions {
    private val byTag = HashMap<String, Faction>()
    private val list = ArrayList<Faction>()
    private var nextId = 1
    /** subject -> overlord */
    val overlords = LinkedHashMap<String, String>()

    fun all(): List<Faction> = list.toList()
    fun factionOf(tag: String): Faction? = byTag[tag]
    fun isLeader(tag: String) = byTag[tag]?.leader == tag
    fun sameFaction(a: String, b: String): Boolean = a == b || (byTag[a] != null && byTag[a] === byTag[b])
    fun membersOf(tag: String): Set<String> = byTag[tag]?.members ?: emptySet()

    fun copy(): Factions {
        val c = Factions()
        for (f in list) { val g = Faction(c.nextId++, f.name, f.leader); g.members.clear(); g.members.addAll(f.members); c.list.add(g); for (m in g.members) c.byTag[m] = g }
        c.overlords.putAll(overlords)
        return c
    }

    /** Rebuild from saved factions (name, leader, members). */
    fun load(saved: List<Triple<String?, String, List<String>>>) {
        for ((n, l, ms) in saved) { create(l, n); for (m in ms) if (m != l) add(l, m) }
    }

    /** [leader] founds a faction (leaving the one it was in). */
    fun create(leader: String, name: String?): Faction {
        remove(leader)
        val f = Faction(nextId++, name, leader)
        list.add(f); byTag[leader] = f
        return f
    }

    /** [member] joins the faction of [scope]. False when [scope] has none. */
    fun add(scope: String, member: String): Boolean {
        val f = byTag[scope] ?: return false
        if (byTag[member] === f) return true
        remove(member)
        f.members.add(member); byTag[member] = f
        return true
    }

    /** [tag] leaves its faction; when the leader leaves, the faction passes to the next member or ends. */
    fun remove(tag: String) {
        val f = byTag.remove(tag) ?: return
        f.members.remove(tag)
        if (f.members.isEmpty()) { list.remove(f); return }
        if (f.leader == tag) f.leader = f.members.first()
        if (f.members.size == 1) { list.remove(f); byTag.remove(f.members.first()) }
    }

    fun dismantle(tag: String) {
        val f = byTag[tag] ?: return
        for (m in f.members.toList()) byTag.remove(m)
        list.remove(f)
    }

    fun setOverlord(subject: String, overlord: String?) { if (overlord == null) overlords.remove(subject) else overlords[subject] = overlord }

    /** Countries that follow [tag] into a defensive war: its faction and every subject of those countries (and of [tag]). */
    fun defensiveHelpers(tag: String, overlordOf: (String) -> String?, subjectsOf: (String) -> Collection<String>): Set<String> {
        val out = LinkedHashSet<String>()
        fun addWithSubjects(t: String) {
            if (out.add(t)) for (s in subjectsOf(t)) out.add(s)
        }
        overlordOf(tag)?.let { o -> addWithSubjects(o); membersOf(o).forEach { addWithSubjects(it) } }
        addWithSubjects(tag)
        membersOf(tag).forEach { addWithSubjects(it) }
        out.remove(tag)
        return out
    }

    companion object {
        /** One history operation in file order: kind is create / add / autonomy. */
        class Op(val kind: String, val scope: String, val arg: String?)

        private fun dlcOnly(l: Block?): Boolean {
            if (l == null) return true
            return l.entries.all { n ->
                when (n.key) {
                    "has_dlc" -> true
                    "OR" -> n.block?.entries?.any { dlcOnly(Block(listOf(it))) } == true
                    "AND" -> dlcOnly(n.block)
                    else -> false
                }
            }
        }

        private fun tagLike(k: String) = k.length == 3 && k.all { it.isUpperCase() || it.isDigit() }

        /** Collect the operations of [b] (the body of a country history file or a dated block) for [scope]. */
        fun collect(b: Block, scope: String, out: MutableList<Op>) {
            for (n in b.entries) {
                val k = n.key ?: continue
                val v = n.value
                when {
                    k == "create_faction" -> out.add(Op("create", scope, (v as? Scalar)?.text))
                    k == "create_faction_from_template" -> out.add(Op("create", scope, (v as? Scalar)?.text))
                    k == "add_to_faction" -> (v as? Scalar)?.text?.let { out.add(Op("add", scope, it)) }
                    k == "set_autonomy" && v is Block -> {
                        val t = v.string("target"); val st = v.string("autonomous_state")
                        if (t != null && st != "autonomy_free") out.add(Op("autonomy", scope, t))
                    }
                    k == "puppet" -> (v as? Scalar)?.text?.let { out.add(Op("autonomy", scope, it)) }
                    k.equals("if", true) && v is Block -> {
                        val rest = Block(v.entries.filter { !it.key.equals("else", true) && !it.key.equals("else_if", true) && it.key != "limit" })
                        if (dlcOnly(v.block("limit"))) collect(rest, scope, out)
                        else v.entries.firstOrNull { it.key.equals("else", true) }?.block?.let { collect(it, scope, out) }
                    }
                    v is Block && tagLike(k) -> collect(v, k, out)
                }
            }
        }

        /** Apply history operations (creates first so adds in other countries' files find their faction). */
        fun fromOps(ops: List<Op>): Factions {
            val f = Factions()
            for (o in ops) if (o.kind == "create") f.create(o.scope, o.arg)
            var rest = ops.filter { it.kind == "add" }
            repeat(3) { rest = rest.filter { !f.add(it.scope, it.arg!!) } }
            for (o in ops) if (o.kind == "autonomy") f.setOverlord(o.arg!!, o.scope)
            return f
        }

        /** Read factions and subjects as of [date] from history/countries. Files that mention none of them are not parsed. */
        fun fromHistory(root: DataRoot, date: GameDate): Factions {
            val ops = ArrayList<Op>()
            val idx = CountryHistory.index(root)
            for ((tag, file) in idx) {
                val text = try { file.readText(Charsets.ISO_8859_1) } catch (_: Exception) { continue }
                if (!(text.contains("_faction") || text.contains("set_autonomy") || text.contains("puppet ="))) continue
                val doc = root.parse(file).root
                collect(doc, tag, ops)
                for ((d, b) in doc.dated()) { if (d > date) break; collect(b, tag, ops) }
            }
            return fromOps(ops)
        }
    }
}
