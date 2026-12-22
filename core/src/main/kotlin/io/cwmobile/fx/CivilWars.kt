package io.cwmobile.fx

import com.badlogic.gdx.utils.JsonValue
import io.cwmobile.script.Block
import io.cwmobile.script.Scalar

/**
 * `start_civil_war`: a part of a country breaks away under a new (dynamic) tag and fights the original.
 *
 * What it does: takes a free dynamic tag (`D01`...: `common/country_tags/zz_dynamic_countries.txt`), moves the states to it, the divisions that stand in those
 * states, the characters of the revolting ideology that have a country leader role, sets the ruling party of both (`ideology` for the rebels, `ruling_party`
 * for the original), starts a war between them and runs the effects written inside the block on the new country.
 *
 * SIMPLIFICATIONS (not the PC rules): the states are `states = { ... }` (or all), otherwise a share `size` of the owned states without the capital, picked
 * in a fixed shuffled order (the PC picks by the ideology popularity of the states); `army_ratio`, `navy_ratio`, `air_ratio` and the stockpile split are not
 * applied (only the divisions standing in the moved states move); unit leaders and scientists stay with the original country (`keep_*` is not needed);
 * the new country has no economy of its own (no factories, no research); no fleets or air wings move; the new country is named from the original and the
 * ideology. The civil war ends like any other war (peace, capitulation); `on_civil_war_end` is not fired.
 */
class CivilWars(private val fx: FxWorld) : Persist {
    override val key = "civil"
    /** original tag -> the tags that split off. */
    val splits = HashMap<String, MutableList<String>>()

    /** True while [tag] fights a country that broke away from it, or is such a country fighting its original. */
    fun active(tag: String): Boolean = splits[tag]?.any { t -> fx.host?.atWarWith(tag, t) == true } == true || splits.entries.any { (o, l) -> tag in l && fx.host?.atWarWith(tag, o) == true }

    private val NOT_EFFECTS = setOf("ideology", "ruling_party", "size", "army_ratio", "navy_ratio", "air_ratio", "states", "states_filter", "keep_all_characters", "keep_unit_leaders",
        "keep_unit_leaders_trigger", "keep_scientists_trigger", "keep_political_leader", "keep_political_party_members", "transfer_units_fraction", "inherit_technology", "inherit_politics")

    private fun freeTag(): String? {
        val live = fx.host?.liveCountries() ?: emptySet()
        val used = fx.script.dynamicTags.values.flatten().toSet()
        return fx.data.tags.keys.filter { it.length == 3 && it[0] == 'D' && it.substring(1).all { c -> c.isDigit() } }.sorted().firstOrNull { it !in live && it !in used }
    }

    fun start(orig: String, b: Block, s: Scope): String? {
        val host = fx.host ?: return null
        val ideology = b.string("ideology") ?: return null
        val tag = freeTag() ?: run { fx.warn("start_civil_war: no free dynamic tag"); return null }
        val owned = host.ownedStates(orig)
        val cap = fx.capitalOf(orig)
        val chosen: List<Int> = run {
            val st = b.block("states")
            val explicit = st?.intItems()?.filter { host.stateOwner(it) == orig }
            val all = (b.scalar("states") as? Scalar)?.text == "all"
            when {
                all -> owned
                explicit != null && explicit.isNotEmpty() -> explicit
                else -> {
                    val size = fx.res.number(b.first("size"), s)?.coerceIn(0.0, 1.0) ?: 0.5
                    val pool = owned.filter { it != cap }.sorted()
                    val n = Math.min(pool.size, Math.round(owned.size * size).toInt())
                    pool.shuffled(java.util.Random((orig.hashCode().toLong() shl 8) xor fx.today)).take(n)
                }
            }
        }
        if (chosen.isEmpty()) { fx.warn("start_civil_war in $orig: no state to give"); return null }
        // the new country
        val cs = fx.state(tag)
        cs.exists = true; cs.overlord = null
        fx.script.dynamicTags.getOrPut(orig) { ArrayList() }.add(tag)
        splits.getOrPut(orig) { ArrayList() }.add(tag)
        fx.script.dynamicNames[tag] = fx.data.countryName(orig) + " (" + fx.data.localisation.display(ideology, ideology) + ")"
        for (st in chosen) host.transferState(st, tag)
        fx.script.capitals[tag] = chosen.maxByOrNull { fx.data.states[it]?.manpower ?: 0 } ?: chosen.first()
        host.transferDivisionsIn(chosen, orig, tag)
        // politics: the rebels rule with the ideology, the original with `ruling_party`
        fx.dip.splitPolity(orig, tag, ideology, b.string("ruling_party"))
        // the leaders of the revolting ideology go over
        if (b.bool("keep_political_leader") != true) {
            val ideos = fx.characters.ideologyIds(ideology)
            for (c in fx.characters.of(orig)) if (c.roles.values.any { it.kind == "country_leader" && it.ideology in ideos }) fx.characters.setNationality(c.id, tag)
        }
        // the new country starts with the stability of the original
        cs.stabBase = fx.state(orig).stabBase; cs.wsBase = fx.state(orig).wsBase
        fx.changed()
        host.declareWar(tag, orig)
        fx.warn("civil war in $orig: $tag takes ${chosen.size} states (from ${fx.origin.ifEmpty { "decision, on_action or other" }})")
        if (orig == fx.playerTag || tag == fx.playerTag) fx.onNews?.invoke("Civil war in ${fx.data.countryName(orig)}: ${fx.data.countryName(tag)} breaks away")
        // effects written in the block run on the new country
        val body = Block(b.entries.filter { it.key != null && it.key !in NOT_EFFECTS })
        if (body.entries.isNotEmpty()) fx.effects.run(body, Scope(tag, orig, orig, null, orig))
        return tag
    }

    override fun reset() { splits.clear() }
    override fun save(): Any? = mapOf("splits" to splits, "base" to splits.values.flatten().associateWith { t -> fx.state(t).let { listOf(it.stabBase, it.wsBase) } })
    /** The rebels take the stability and war support the original had when the war began: those bases are not part of the country records of a save. */
    override fun load(v: JsonValue?) {
        reset()
        v?.get("splits")?.forEach { splits[it.name] = ArrayList(Gen.strList(it)) }
        v?.get("base")?.forEach { b -> if (b.size >= 2) fx.state(b.name).let { it.stabBase = b.get(0).asDouble(); it.wsBase = b.get(1).asDouble() } }
    }
}
