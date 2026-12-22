package io.cwmobile.fx

import com.badlogic.gdx.utils.Json
import com.badlogic.gdx.utils.JsonValue

class FxTechBonusSave(val bonus: Double, val uses: Int, val categories: List<String>, val techs: List<String>, val name: String?)

class FxCountrySave(
    val tag: String, val pp: Double, val stabAdd: Double, val wsAdd: Double, val exists: Boolean,
    val ideas: List<String>, val flags: List<String>, val flagExpiry: List<Pair<String, Long>>, val completed: List<String>,
    val focus: String?, val focusDays: Int, val vars: List<Pair<String, Double>>, val overlord: String?,
    val timedIdeas: List<Pair<String, Long>>, val dynMods: List<Pair<String, Long>>, val permMods: List<String>,
    val techBonuses: List<FxTechBonusSave>, val wargoals: List<Pair<String, String>>,
)

class FxSchedSave(val id: String, val tag: String, val from: String?, val due: Long, val news: Boolean, val targets: List<String> = emptyList())

/** Everything the script interpreter needs in a save. Absent in old saves (then the scenario start state is used). */
class FxSave(
    val countries: List<FxCountrySave>,
    val globalFlags: List<String>,
    val stateFlags: List<Pair<Int, String>>,
    val fired: List<String>,
    val scheduled: List<FxSchedSave>,
    val active: List<Pair<String, Long>>,
    val decisionOnce: List<String>,
    val decisionCooldown: List<Pair<String, Long>>,
    val extraSlots: List<Pair<Int, Int>>,
    /** Live events shown or queued for the player and not answered yet (due is unused). */
    val pending: List<FxSchedSave> = emptyList(),
    /** (name, leader, members) of every faction; null in saves from before factions (history is used then). */
    val factions: List<Triple<String?, String, List<String>>>? = null,
    /** Diplomacy and politics state as a JSON string (see [Diplomacy.serialize]); null in older saves. */
    val dip: String? = null,
    /** The parts of [FxWorld.persisted] as one JSON text (variables, characters, territory, missions...); null in older saves. */
    val ext: String? = null,
) {
    /**
     * The same world for a game that continues as [tag]: the decisions the old player had taken or running and the events waiting for the old player
     * belong to him alone (the script world keeps those lists for the human only), so they are dropped; events waiting for [tag] stay.
     */
    fun forNewPlayer(tag: String) = FxSave(countries, globalFlags, stateFlags, fired, scheduled, emptyList(), emptyList(), emptyList(), extraSlots, pending.filter { it.tag == tag }, factions, dip)

    fun write(w: Json) {
        fun strs(name: String, l: List<String>) { w.writeArrayStart(name); for (s in l) w.writeValue(s); w.writeArrayEnd() }
        fun pairsL(name: String, l: List<Pair<String, Long>>) { w.writeArrayStart(name); for ((a, b) in l) { w.writeValue(a); w.writeValue(b) }; w.writeArrayEnd() }
        w.writeObjectStart("fx")
        w.writeArrayStart("countries")
        for (c in countries) {
            w.writeObjectStart()
            w.writeValue("tag", c.tag); w.writeValue("pp", c.pp); w.writeValue("stab", c.stabAdd); w.writeValue("ws", c.wsAdd); w.writeValue("exists", c.exists)
            strs("ideas", c.ideas); strs("flags", c.flags); pairsL("flagExpiry", c.flagExpiry); strs("completed", c.completed)
            w.writeValue("focus", c.focus); w.writeValue("focusDays", c.focusDays)
            w.writeArrayStart("vars"); for ((k, v) in c.vars) { w.writeValue(k); w.writeValue(v) }; w.writeArrayEnd()
            w.writeValue("overlord", c.overlord)
            pairsL("timedIdeas", c.timedIdeas); pairsL("dynMods", c.dynMods); strs("permMods", c.permMods)
            w.writeArrayStart("techBonuses")
            for (b in c.techBonuses) { w.writeObjectStart(); w.writeValue("b", b.bonus); w.writeValue("u", b.uses); strs("cat", b.categories); strs("tech", b.techs); w.writeValue("name", b.name); w.writeObjectEnd() }
            w.writeArrayEnd()
            w.writeArrayStart("wargoals"); for ((t, tg) in c.wargoals) { w.writeValue(t); w.writeValue(tg) }; w.writeArrayEnd()
            w.writeObjectEnd()
        }
        w.writeArrayEnd()
        strs("globalFlags", globalFlags)
        w.writeArrayStart("stateFlags"); for ((s, f) in stateFlags) { w.writeValue(s); w.writeValue(f) }; w.writeArrayEnd()
        strs("fired", fired)
        w.writeArrayStart("scheduled")
        for (e in scheduled) { w.writeObjectStart(); w.writeValue("id", e.id); w.writeValue("tag", e.tag); w.writeValue("from", e.from); w.writeValue("due", e.due); w.writeValue("news", e.news); strs("tg", e.targets); w.writeObjectEnd() }
        w.writeArrayEnd()
        if (factions != null) {
            w.writeArrayStart("factions")
            for ((n, l, ms) in factions) { w.writeObjectStart(); w.writeValue("name", n); w.writeValue("leader", l); strs("members", ms); w.writeObjectEnd() }
            w.writeArrayEnd()
        }
        if (dip != null) w.writeValue("dip", dip)
        if (ext != null) w.writeValue("ext", ext)
        pairsL("active", active)
        strs("decisionOnce", decisionOnce)
        pairsL("decisionCooldown", decisionCooldown)
        w.writeArrayStart("extraSlots"); for ((s, n) in extraSlots) { w.writeValue(s); w.writeValue(n) }; w.writeArrayEnd()
        w.writeArrayStart("pending")
        for (e in pending) { w.writeObjectStart(); w.writeValue("id", e.id); w.writeValue("tag", e.tag); w.writeValue("from", e.from); strs("tg", e.targets); w.writeObjectEnd() }
        w.writeArrayEnd()
        w.writeObjectEnd()
    }

    companion object {
        private fun strs(v: JsonValue?): List<String> = v?.map { it.asString() } ?: emptyList()
        private fun pairsL(v: JsonValue?): List<Pair<String, Long>> {
            val out = ArrayList<Pair<String, Long>>()
            if (v != null) { var i = 0; while (i + 1 < v.size) { out.add(v.get(i).asString() to v.get(i + 1).asLong()); i += 2 } }
            return out
        }

        fun read(m: JsonValue): FxSave {
            val cs = ArrayList<FxCountrySave>()
            m.get("countries")?.forEach { c ->
                val vars = ArrayList<Pair<String, Double>>()
                c.get("vars")?.let { a -> var i = 0; while (i + 1 < a.size) { vars.add(a.get(i).asString() to a.get(i + 1).asDouble()); i += 2 } }
                val wg = ArrayList<Pair<String, String>>()
                c.get("wargoals")?.let { a -> var i = 0; while (i + 1 < a.size) { wg.add(a.get(i).asString() to a.get(i + 1).asString()); i += 2 } }
                cs.add(FxCountrySave(
                    c.getString("tag"), c.getDouble("pp", 0.0), c.getDouble("stab", 0.0), c.getDouble("ws", 0.0), c.getBoolean("exists", true),
                    strs(c.get("ideas")), strs(c.get("flags")), pairsL(c.get("flagExpiry")), strs(c.get("completed")),
                    c.getString("focus", null), c.getInt("focusDays", 0), vars, c.getString("overlord", null),
                    pairsL(c.get("timedIdeas")), pairsL(c.get("dynMods")), strs(c.get("permMods")),
                    c.get("techBonuses")?.map { b -> FxTechBonusSave(b.getDouble("b", 0.0), b.getInt("u", 1), strs(b.get("cat")), strs(b.get("tech")), b.getString("name", null)) } ?: emptyList(), wg,
                ))
            }
            val sf = ArrayList<Pair<Int, String>>()
            m.get("stateFlags")?.let { a -> var i = 0; while (i + 1 < a.size) { sf.add(a.get(i).asInt() to a.get(i + 1).asString()); i += 2 } }
            val ex = ArrayList<Pair<Int, Int>>()
            m.get("extraSlots")?.let { a -> var i = 0; while (i + 1 < a.size) { ex.add(a.get(i).asInt() to a.get(i + 1).asInt()); i += 2 } }
            return FxSave(
                cs, strs(m.get("globalFlags")), sf, strs(m.get("fired")),
                m.get("scheduled")?.map { e -> FxSchedSave(e.getString("id"), e.getString("tag"), e.getString("from", null), e.getLong("due", 0L), e.getBoolean("news", false), strs(e.get("tg"))) } ?: emptyList(),
                pairsL(m.get("active")), strs(m.get("decisionOnce")), pairsL(m.get("decisionCooldown")), ex,
                m.get("pending")?.map { e -> FxSchedSave(e.getString("id"), e.getString("tag"), e.getString("from", null), 0L, false, strs(e.get("tg"))) } ?: emptyList(),
                m.get("factions")?.map { f -> Triple(f.getString("name", null), f.getString("leader"), strs(f.get("members"))) },
                m.getString("dip", null), m.getString("ext", null),
            )
        }
    }
}
