package io.cwmobile.data

import io.cwmobile.script.Block
import io.cwmobile.script.Scalar

/**
 * A hireable advisor read from the game's own data: either a character with an `advisor = { ... }` block (common/characters/TAG.txt)
 * or an idea of the `political_advisor` category in common/ideas. [traits] name entries of common/country_leader (their numeric
 * lines are the modifiers, e.g. `fascism_drift = 0.1`); [modifier] holds extra modifiers written on the idea itself.
 */
class Advisor(
    val id: String, val tag: String, val nameKey: String, val slot: String, val cost: Int?, val traits: List<String>,
    val sprites: List<String>, val allowed: Block?, val visible: Block?, val available: Block?, val modifier: Block?,
)

object Advisors {
    /** common/country_leader trait name -> its block. */
    fun traits(root: DataRoot): Map<String, Block> {
        val out = HashMap<String, Block>()
        for (f in root.listFiles("common/country_leader", "txt")) {
            val top = try { root.parse(f).root.block("leader_traits") } catch (_: Throwable) { null } ?: continue
            for (n in top.keyed()) { val b = n.block ?: continue; out[n.key!!] = b }
        }
        return out
    }

    /** Lines of a trait or idea block that are plain numbers (modifiers); `sprite` and friends are not. */
    private val NOT_MODIFIERS = setOf("sprite", "random", "cost", "removal_cost", "level", "id", "xp", "skill")

    fun numericModifiers(b: Block?, out: MutableMap<String, Double>) {
        if (b == null) return
        for (n in b.entries) {
            val k = n.key ?: continue
            if (k in NOT_MODIFIERS) continue
            val d = (n.value as? Scalar)?.asDouble() ?: continue
            out.merge(k, d, Double::plus)
        }
        b.block("modifier")?.let { numericModifiers(it, out) }
    }

    /** Every advisor defined for [tag] (not yet filtered by allowed / visible / available). */
    fun forCountry(data: GameData, tag: String): List<Advisor> {
        val out = ArrayList<Advisor>()
        val file = data.root.file("common/characters/$tag.txt")
        if (file.isFile) {
            val chars = try { data.root.parse(file).root.block("characters") } catch (_: Throwable) { null }
            for (c in chars?.keyed() ?: emptyList()) {
                val cb = c.block ?: continue
                val pl = cb.block("portraits")
                for (adv in cb.blocks("advisor")) {
                    val slot = adv.string("slot") ?: continue
                    val token = adv.string("idea_token") ?: c.key!!
                    val sprites = listOfNotNull(
                        "GFX_idea_$token", pl?.block("civilian")?.string("small"), pl?.block("civilian")?.string("large"), pl?.block("army")?.string("small"),
                    )
                    out.add(Advisor(token, tag, cb.string("name") ?: c.key!!, slot, adv.int("cost"), adv.block("traits")?.items() ?: emptyList(),
                        sprites, adv.block("allowed"), adv.block("visible"), adv.block("available"), null))
                }
            }
        }
        for (d in data.ideas.values) {
            if (d.category != "political_advisor") continue
            val raw = d.raw ?: continue
            // generic and country-specific advisor ideas name their country in `allowed`; the check is made by the caller with the trigger evaluator
            out.add(Advisor(d.id, tag, d.id, "political_advisor", raw.int("cost"), raw.block("traits")?.items() ?: emptyList(),
                listOf("GFX_idea_${d.picture}", "GFX_idea_${d.id}"), raw.block("allowed"), raw.block("visible"), raw.block("available"), d.modifier))
        }
        return out
    }
}
