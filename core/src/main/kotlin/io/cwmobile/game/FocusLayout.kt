package io.cwmobile.game

import io.cwmobile.data.Focus
import io.cwmobile.data.FocusTree
import io.cwmobile.data.FocusTrees
import kotlin.math.ceil

enum class FocusStatus { COMPLETED, IN_PROGRESS, AVAILABLE, LOCKED, EXCLUDED }

/** A focus with its resolved absolute grid position. */
class FocusNode(val focus: Focus, val gx: Int, val gy: Int) {
    val id: String get() = focus.id
}

/** A link between two focuses. [or] is true when the prerequisite is one of several alternatives. */
class FocusEdge(val from: FocusNode, val to: FocusNode, val or: Boolean)

/**
 * Grid layout + rules for one focus tree. Shared focuses referenced by the tree are included.
 * Positions follow relative_position_id chains; the grid is normalised so the minimum x/y is 0.
 */
class FocusLayout(val tree: FocusTree, trees: FocusTrees?) {
    val nodes: List<FocusNode>
    val edges: List<FocusEdge>
    val exclusivePairs: List<Pair<FocusNode, FocusNode>>
    private val byId = HashMap<String, FocusNode>()
    private val excl = HashMap<String, MutableSet<String>>()
    val maxX: Int
    val maxY: Int

    init {
        val all = LinkedHashMap<String, Focus>()
        tree.focuses.forEach { all[it.id] = it }
        trees?.let { t -> tree.sharedRefs.forEach { r -> t.shared[r]?.let { all.putIfAbsent(r, it) } } }
        val lookup: (String) -> Focus? = { all[it] }
        val raw = all.values.map { f -> f to tree.position(f, lookup) }
        val minX = raw.minOfOrNull { it.second.first } ?: 0
        val minY = raw.minOfOrNull { it.second.second } ?: 0
        nodes = raw.map { (f, p) -> FocusNode(f, p.first - minX, p.second - minY) }
        nodes.forEach { byId[it.id] = it }
        maxX = nodes.maxOfOrNull { it.gx } ?: 0
        maxY = nodes.maxOfOrNull { it.gy } ?: 0

        val e = ArrayList<FocusEdge>()
        for (n in nodes) for (group in n.focus.prerequisites) {
            val or = group.size > 1
            for (pid in group) byId[pid]?.let { e.add(FocusEdge(it, n, or)) }
        }
        edges = e

        for (n in nodes) for (o in n.focus.mutuallyExclusive) {
            excl.getOrPut(n.id) { HashSet() }.add(o)
            excl.getOrPut(o) { HashSet() }.add(n.id)
        }
        val pairs = ArrayList<Pair<FocusNode, FocusNode>>()
        val seen = HashSet<String>()
        for ((a, set) in excl) for (b in set) {
            val na = byId[a] ?: continue
            val nb = byId[b] ?: continue
            val key = if (a < b) "$a|$b" else "$b|$a"
            if (seen.add(key)) pairs.add(na to nb)
        }
        exclusivePairs = pairs
    }

    operator fun get(id: String): FocusNode? = byId[id]

    /** Days a focus needs: cost (weeks) * 7. */
    fun daysFor(f: Focus): Int = ceil(f.cost * 7.0).toInt().coerceAtLeast(1)

    fun exclusiveWith(id: String): Set<String> = excl[id] ?: emptySet()

    fun status(f: Focus, completed: Set<String>, current: String?): FocusStatus {
        if (f.id in completed) return FocusStatus.COMPLETED
        if (f.id == current) return FocusStatus.IN_PROGRESS
        if (exclusiveWith(f.id).any { it in completed }) return FocusStatus.EXCLUDED
        val ok = f.prerequisites.all { group -> group.isEmpty() || group.any { it in completed } }
        return if (ok) FocusStatus.AVAILABLE else FocusStatus.LOCKED
    }
}
