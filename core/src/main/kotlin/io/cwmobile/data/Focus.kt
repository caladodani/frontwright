package io.cwmobile.data

import io.cwmobile.script.Block
import io.cwmobile.script.Scalar

/**
 * One national focus. [raw] keeps the full script block (effects, triggers) for later stages.
 * [prerequisites] is a list of OR-groups; all groups must be satisfied.
 */
class Focus(
    val id: String,
    val x: Int,
    val y: Int,
    val relativePositionId: String?,
    val prerequisites: List<List<String>>,
    val mutuallyExclusive: List<String>,
    /** Cost in "weeks" as written; 1 week == 7 days at normal focus speed. */
    val cost: Double,
    val icon: String?,
    val raw: Block,
) {
    override fun toString(): String = "Focus($id @ $x,$y)"
}

class FocusTree(
    val id: String,
    /** Tags the tree's `country = { modifier = { add > 0; tag = X } }` selects. Empty for generic trees. */
    val tags: List<String>,
    val isDefault: Boolean,
    val focuses: List<Focus>,
    /** Ids of `shared_focus = X` references (resolved against [FocusTrees.shared]). */
    val sharedRefs: List<String>,
    val file: String,
    val raw: Block,
) {
    private val byId: Map<String, Focus> by lazy { focuses.associateBy { it.id } }
    operator fun get(id: String): Focus? = byId[id]
    val size: Int get() = focuses.size

    /** Absolute (x,y) of a focus following the relative_position_id chain (cycle-safe). Excludes shared focuses. */
    fun position(f: Focus, lookup: (String) -> Focus? = { this[it] }): Pair<Int, Int> {
        var x = f.x
        var y = f.y
        var cur = f.relativePositionId
        var guard = 0
        while (cur != null && guard++ < 64) {
            val p = lookup(cur) ?: break
            x += p.x
            y += p.y
            cur = p.relativePositionId
        }
        return x to y
    }
}

class FocusTrees(
    val trees: List<FocusTree>,
    /** Focuses declared via top-level `shared_focus` / `joint_focus`, by id. */
    val shared: Map<String, Focus>,
) {
    val byId: Map<String, FocusTree> = trees.associateBy { it.id }

    /** Tree whose country selector names [tag]; otherwise the `default = yes` tree, otherwise null. */
    fun forCountry(tag: String): FocusTree? =
        trees.firstOrNull { tag in it.tags } ?: trees.firstOrNull { it.isDefault }
}

object FocusLoader {
    fun load(root: DataRoot): FocusTrees {
        val files = root.listFiles("common/national_focus", "txt")
        val per = parallelMap(files) { f ->
            val trees = ArrayList<FocusTree>()
            val shared = ArrayList<Focus>()
            for (n in root.parse(f).root.entries) {
                val b = n.block ?: continue
                when (n.key) {
                    "focus_tree" -> trees.add(parseTree(b, f.name))
                    "shared_focus", "joint_focus" -> parseFocus(b)?.let { shared.add(it) }
                }
            }
            trees to shared
        }
        val trees = ArrayList<FocusTree>()
        val shared = LinkedHashMap<String, Focus>()
        for ((t, s) in per) {
            trees.addAll(t)
            s.forEach { shared[it.id] = it }
        }
        return FocusTrees(trees, shared)
    }

    private fun parseTree(b: Block, file: String): FocusTree {
        val focuses = b.blocks("focus").mapNotNull { parseFocus(it) }
        return FocusTree(
            id = b.string("id") ?: file,
            tags = treeTags(b.block("country")),
            isDefault = b.bool("default") ?: false,
            focuses = focuses,
            sharedRefs = b.strings("shared_focus"),
            file = file,
            raw = b,
        )
    }

    private fun treeTags(country: Block?): List<String> {
        if (country == null) return emptyList()
        val out = ArrayList<String>()
        for (m in country.blocks("modifier")) {
            val add = m.double("add") ?: 1.0
            if (add <= 0.0) continue
            collectTags(m, out)
        }
        return out
    }

    /** The tags a `modifier` of a focus tree's `country` names: directly, or inside OR / AND (the Italian tree lists ITA, RSI and RDS in an OR). */
    private fun collectTags(b: Block, out: MutableList<String>) {
        b.strings("tag").forEach { out.add(it) }
        b.strings("original_tag").forEach { out.add(it) }
        for (n in b.entries) if (n.key == "OR" || n.key == "AND") (n.value as? Block)?.let { collectTags(it, out) }
    }

    fun parseFocus(b: Block): Focus? {
        val id = b.string("id") ?: return null
        val icon = when (val v = b.first("icon")) {
            is Scalar -> v.text
            is Block -> v.string("value")
            else -> null
        }
        return Focus(
            id = id,
            x = b.int("x") ?: 0,
            y = b.int("y") ?: 0,
            relativePositionId = b.string("relative_position_id"),
            prerequisites = b.blocks("prerequisite").map { it.strings("focus") },
            mutuallyExclusive = b.blocks("mutually_exclusive").flatMap { it.strings("focus") },
            cost = b.double("cost") ?: 1.0,
            icon = icon,
            raw = b,
        )
    }
}
