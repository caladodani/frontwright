package io.cwmobile.data

import io.cwmobile.script.Block

/** [law]: the category is a law category (adding an idea replaces the one in the same category); [slot]: advisor slot (replaces the idea in the same slot). */
class IdeaDef(val id: String, val category: String, val picture: String, val hidden: Boolean, val modifier: Block? = null, val law: Boolean = false, val slot: String? = null, val raw: Block? = null)

/** common/ideas: id -> category and picture (sprite is GFX_idea_<picture>). */
object Ideas {
    fun load(root: DataRoot): Map<String, IdeaDef> {
        val out = HashMap<String, IdeaDef>()
        for (f in root.listFiles("common/ideas", "txt")) {
            val top = try { root.parse(f).root.block("ideas") } catch (_: Throwable) { null } ?: continue
            for (cat in top.keyed()) {
                val cb = cat.block ?: continue
                val isLaw = cb.bool("law") ?: false
                for (n in cb.keyed()) {
                    val b: Block = n.block ?: continue
                    val id = n.key!!
                    out[id] = IdeaDef(id, cat.key!!, b.string("picture") ?: id, b.bool("hidden") ?: false, b.block("modifier"), isLaw, b.string("slot"), b)
                }
            }
        }
        return out
    }
}

/** Politics facts for a country at a date: ideas it has and its leader portrait sprite. */
object Politics {
    fun ideasOf(data: GameData, tag: String, date: GameDate): List<String> {
        val start = data.countryStart(tag, date) ?: return emptyList()
        val out = ArrayList<String>()
        fun take(b: Block) {
            for (n in b.entries) {
                if (n.key != "add_ideas") continue
                val v = n.value
                if (v is Block) out.addAll(v.items()) else scalarText(n)?.let { out.add(it) }
            }
        }
        take(start.raw)
        for ((d, b) in start.raw.dated()) { if (d > date) break; take(b) }
        return out
    }

    /** Portrait sprite name of the ruling leader, or null. */
    fun leaderPortrait(data: GameData, tag: String, date: GameDate, rulingParty: String?): String? {
        val start = data.countryStart(tag, date) ?: return null
        val subtypes = data.ideologies.firstOrNull { it.id == rulingParty }?.subtypes ?: emptyList()
        val rec = ArrayList<String>(start.raw.strings("recruit_character"))
        for ((d, b) in start.raw.dated()) { if (d > date) break; rec.addAll(b.strings("recruit_character")) }
        val chars = data.root.parse("common/characters/$tag.txt").root.block("characters") ?: return null
        var fallback: String? = null
        for (id in rec) {
            val c = chars.block(id) ?: continue
            val pic = c.block("portraits")?.block("civilian")?.string("large") ?: continue
            for (l in c.blocks("country_leader")) {
                if (l.string("ideology") in subtypes) return pic
                if (fallback == null) fallback = pic
            }
        }
        return fallback
    }
}

/** common/dynamic_modifiers: name -> modifier block (applied by `add_dynamic_modifier`). */
object DynamicModifiers {
    fun load(root: DataRoot): Map<String, Block> {
        val out = HashMap<String, Block>()
        for (f in root.listFiles("common/dynamic_modifiers", "txt")) {
            val doc = try { root.parse(f).root } catch (_: Throwable) { continue }
            for (n in doc.keyed()) { val b = n.block ?: continue; out[n.key!!] = b }
        }
        return out
    }
}
