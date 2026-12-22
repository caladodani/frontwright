package io.cwmobile.data

import io.cwmobile.script.Block

data class Ideology(val id: String, val subtypes: List<String>, val color: Rgb?, val raw: Block)

object Ideologies {
    fun load(root: DataRoot): List<Ideology> {
        val out = ArrayList<Ideology>()
        for (f in root.listFiles("common/ideologies", "txt")) {
            val ids = root.parse(f).root.block("ideologies") ?: continue
            for (n in ids.keyed()) {
                val b = n.block ?: continue
                out.add(Ideology(n.key!!, b.block("types")?.keyed()?.map { it.key!! } ?: emptyList(), Rgb.fromBlock(b.block("color")), b))
            }
        }
        return out
    }
}

/** Day-one facts about a country from history/countries. */
class CountryStart(
    val tag: String,
    val file: String,
    val capital: Int?,
    val rulingParty: String?,
    /** ideology -> popularity (percent). */
    val popularities: Map<String, Int>,
    val stability: Double?,
    val warSupport: Double?,
    val researchSlots: Int?,
    val raw: Block,
)

object CountryHistory {
    /** Limit made only of has_dlc (assumed owned) and NOT of those; any other trigger counts as not satisfied. */
    private fun limitHolds(l: Block?): Boolean {
        if (l == null) return true
        for (n in l.entries) {
            when (n.key) {
                "has_dlc" -> {}
                "NOT" -> return false
                else -> return false
            }
        }
        return true
    }

    /** Map TAG -> file, from names like `GER - Germany.txt`. */
    fun index(root: DataRoot): Map<String, java.io.File> {
        val out = LinkedHashMap<String, java.io.File>()
        for (f in root.listFiles("history/countries", "txt")) {
            val tag = f.nameWithoutExtension.substringBefore(" - ").substringBefore('-').trim()
            if (tag.isNotEmpty()) out[tag] = f
        }
        return out
    }

    /** Load one country's start state as of [date] (top-level plus dated blocks up to [date]). */
    fun load(root: DataRoot, tag: String, date: GameDate = GameDate.START_1936, idx: Map<String, java.io.File> = index(root)): CountryStart? {
        val f = idx[tag] ?: return null
        val doc = root.parse(f).root
        var capital = doc.int("capital")
        var party: String? = null
        val pops = LinkedHashMap<String, Int>()
        var stab: Double? = null
        var war: Double? = null
        var slots: Int? = null

        fun applyBlock(b: Block) {
            b.int("capital")?.let { capital = it }
            b.block("set_politics")?.string("ruling_party")?.let { party = it }
            b.block("set_popularities")?.keyed()?.forEach { n -> n.scalar?.asInt()?.let { pops[n.key!!] = it } }
            b.double("set_stability")?.let { stab = it }
            b.double("set_war_support")?.let { war = it }
            b.int("set_research_slots")?.let { slots = it }
            // IF/ELSE blocks that only test DLC ownership (the game sets starting stats this way); everything else is skipped
            for (n in b.entries) {
                if (!n.key.equals("if", ignoreCase = true)) continue
                val ib = n.block ?: continue
                if (limitHolds(ib.block("limit"))) applyBlock(Block(ib.entries.filter { !it.key.equals("else", true) && !it.key.equals("else_if", true) && it.key != "limit" }))
                else ib.entries.firstOrNull { it.key.equals("else", true) }?.block?.let { applyBlock(it) }
            }
        }
        applyBlock(doc)
        for ((d, b) in doc.dated()) {
            if (d > date) break
            applyBlock(b)
        }
        return CountryStart(tag, f.name, capital, party, pops, stab, war, slots, doc)
    }

    fun loadAll(root: DataRoot, date: GameDate = GameDate.START_1936): Map<String, CountryStart> {
        val idx = index(root)
        val list = parallelMap(idx.keys.toList()) { load(root, it, date, idx) }
        val out = LinkedHashMap<String, CountryStart>()
        for (c in list) if (c != null) out[c.tag] = c
        return out
    }
}

class BookmarkCountry(
    val tag: String,
    val ideology: String?,
    val historyKey: String?,
    val ideas: List<String>,
    val focuses: List<String>,
    val minor: Boolean,
)

class Bookmark(
    val id: String,
    val name: String?,
    val desc: String?,
    val date: GameDate?,
    val picture: String?,
    val defaultCountry: String?,
    val isDefault: Boolean,
    val countries: List<BookmarkCountry>,
)

object Bookmarks {
    fun load(root: DataRoot): List<Bookmark> {
        val out = ArrayList<Bookmark>()
        for (f in root.listFiles("common/bookmarks", "txt")) {
            val bm = root.parse(f).root.block("bookmarks") ?: continue
            for (b in bm.blocks("bookmark")) {
                val countries = ArrayList<BookmarkCountry>()
                for (n in b.entries) {
                    val k = n.key ?: continue
                    val cb = n.block ?: continue
                    // country entries are keyed by a tag, either quoted ("FRA") or bare (---)
                    if (k.length in 2..4 && (k.all { it.isUpperCase() || it.isDigit() } || k == "---")) {
                        countries.add(
                            BookmarkCountry(k, cb.string("ideology"), cb.string("history"), cb.block("ideas")?.items() ?: emptyList(), cb.block("focuses")?.items() ?: emptyList(), cb.bool("minor") ?: false),
                        )
                    }
                }
                out.add(
                    Bookmark(
                        id = f.nameWithoutExtension,
                        name = b.string("name"),
                        desc = b.string("desc"),
                        date = GameDate.parse(b.string("date")),
                        picture = b.string("picture"),
                        defaultCountry = b.string("default_country"),
                        isDefault = b.bool("default") ?: false,
                        countries = countries,
                    ),
                )
            }
        }
        return out
    }
}
