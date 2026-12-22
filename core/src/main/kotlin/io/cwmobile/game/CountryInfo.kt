package io.cwmobile.game

import io.cwmobile.data.GameData
import io.cwmobile.data.GameDate
import io.cwmobile.data.dated

/** Display-ready facts about a country at a date. */
class CountryInfo(
    val tag: String,
    val name: String,
    val capitalState: Int?,
    val rulingParty: String?,
    val rulingPartyName: String?,
    val leader: String?,
    /** ideology id -> popularity percent, sorted descending. */
    val popularities: List<Pair<String, Int>>,
    val stability: Double?,
    val warSupport: Double?,
) {
    companion object {
        fun of(data: GameData, tag: String, date: GameDate, polity: io.cwmobile.fx.Polity? = null): CountryInfo {
            val loc = data.localisation
            val start = data.countryStart(tag, date)
            val party = polity?.ruling ?: start?.rulingParty
            val subtypes = data.ideologies.firstOrNull { it.id == party }?.subtypes ?: emptyList()
            return CountryInfo(
                tag = tag,
                name = data.countryName(tag),
                capitalState = start?.capital,
                rulingParty = party,
                rulingPartyName = party?.let { loc.display(it) },
                leader = if (start != null) findLeader(data, tag, start.raw, subtypes, date) else null,
                popularities = if (polity != null) polity.sorted().map { it.first to Math.round(it.second).toInt() } else start?.popularities?.entries?.map { it.key to it.value }?.sortedByDescending { it.second } ?: emptyList(),
                stability = startingStat(data, tag, date, start?.stability, "DEFAULT_STABILITY", "stability_factor"),
                warSupport = startingStat(data, tag, date, start?.warSupport, "DEFAULT_WAR_SUPPORT", "war_support_factor"),
            )
        }

        /**
         * Approximate starting stability / war support in 0..1: the history value (`set_stability` / `set_war_support`) or,
         * when history has none, the DEFAULT_* value from common/defines; plus the additive `stability_factor` /
         * `war_support_factor` of the ideas the country starts with. Not modelled: ruling-party popularity, tension, dynamic
         * modifiers and ideas granted inside scripted blocks. Null only when the country has no history at all.
         */
        private fun startingStat(data: GameData, tag: String, date: GameDate, history: Double?, define: String, factor: String): Double? {
            if (data.countryStart(tag, date) == null) return null
            val base = history ?: io.cwmobile.data.Defines.number(data.root, define, 0.5)
            var add = 0.0
            for (id in io.cwmobile.data.Politics.ideasOf(data, tag, date)) add += data.ideas[id]?.modifier?.double(factor) ?: 0.0
            return (base + add).coerceIn(0.0, 1.0)
        }

        private fun findLeader(
            data: GameData, tag: String, doc: io.cwmobile.script.Block, subtypes: List<String>, date: GameDate,
        ): String? {
            val recruited = ArrayList<String>()
            recruited.addAll(doc.strings("recruit_character"))
            for ((d, b) in doc.dated()) {
                if (d > date) break
                recruited.addAll(b.strings("recruit_character"))
            }
            if (recruited.isEmpty()) return null
            val chars = data.root.parse("common/characters/$tag.txt").root.block("characters") ?: return null
            var fallback: String? = null
            for (id in recruited) {
                val c = chars.block(id) ?: continue
                for (l in c.blocks("country_leader")) {
                    val ideo = l.string("ideology")
                    val name = data.localisation.display(c.string("name") ?: id, id)
                    if (ideo != null && ideo in subtypes) return name
                    if (fallback == null) fallback = name
                }
            }
            return fallback?.let { "$it (not ruling)" }
        }
    }
}
