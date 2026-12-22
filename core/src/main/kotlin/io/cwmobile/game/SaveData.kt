package io.cwmobile.game

import com.badlogic.gdx.utils.JsonReader
import com.badlogic.gdx.utils.JsonValue
import com.badlogic.gdx.utils.JsonWriter
import io.cwmobile.economy.BuildSave
import io.cwmobile.economy.CountrySave
import io.cwmobile.economy.DeployedSave
import io.cwmobile.economy.EconomySave
import io.cwmobile.economy.LineSave
import io.cwmobile.economy.SlotSave
import io.cwmobile.economy.TrainSave
import io.cwmobile.military.BattleSave
import io.cwmobile.military.DivisionSave
import io.cwmobile.military.MilitarySave
import io.cwmobile.military.SavedOrder
import io.cwmobile.military.WarSave
import io.cwmobile.military.WarSaveState

/** Minimal persisted game state. Serialised as JSON; contains no game data. */
data class SaveData(
    val tag: String,
    val bookmarkId: String?,
    val year: Int,
    val month: Int,
    val day: Int,
    val politicalPower: Double,
    val completed: List<String>,
    val currentFocus: String?,
    val focusDays: Int,
    val speed: Int,
    val version: Int = CURRENT_VERSION,
    /** Division positions and move orders (null in saves from before orders existed). */
    val military: MilitarySave? = null,
    /** Date the scenario began as yyyy-MM-dd (null in saves from before it was stored). */
    val scenarioDate: String? = null,
    /** Scripted state (flags, ideas, completed focuses of every country, events, decisions); null in saves from before effects existed. */
    val fx: io.cwmobile.fx.FxSave? = null,
    /** Wall-clock time the file was written (epoch milliseconds, 0 in older saves): "Continue" takes the newer of the manual save and the autosave. */
    val savedAt: Long = 0L,
    /** Real seconds played (the game screen was open), for the save browser; 0 in saves from before it was kept. */
    val playSeconds: Long = 0L,
    /** Message log, ledger history, war history and game-end flags (io.cwmobile.flow); null in saves from before the game-flow stage. */
    val flow: io.cwmobile.flow.FlowSave? = null,
) {
    fun toJson(): String {
        val sw = java.io.StringWriter()
        val w = com.badlogic.gdx.utils.Json(JsonWriter.OutputType.json)
        w.setWriter(sw)
        w.writeObjectStart()
        w.writeValue("version", version)
        w.writeValue("tag", tag)
        w.writeValue("bookmark", bookmarkId)
        w.writeValue("year", year)
        w.writeValue("month", month)
        w.writeValue("day", day)
        w.writeValue("politicalPower", politicalPower)
        w.writeValue("completed", completed.toTypedArray(), Array<String>::class.java, String::class.java)
        w.writeValue("currentFocus", currentFocus)
        w.writeValue("focusDays", focusDays)
        w.writeValue("speed", speed)
        w.writeValue("scenarioDate", scenarioDate)
        w.writeValue("savedAt", savedAt)
        w.writeValue("playSeconds", playSeconds)
        flow?.write(w)
        fx?.write(w)
        military?.let { m ->
            w.writeObjectStart("military")
            // divisions that left their start province: [id, province, id, province, ...]
            w.writeArrayStart("moved")
            for ((id, p) in m.moved) { w.writeValue(id); w.writeValue(p) }
            w.writeArrayEnd()
            w.writeArrayStart("orders")
            for (o in m.orders) {
                w.writeObjectStart()
                w.writeValue("id", o.divisionId); w.writeValue("leg", o.leg); w.writeValue("progress", o.progress); w.writeValue("speed", o.speedKmh)
                w.writeArrayStart("path"); for (p in o.path) w.writeValue(p); w.writeArrayEnd()
                w.writeObjectEnd()
            }
            w.writeArrayEnd()
            m.war?.let { writeWar(w, it) }
            m.economy?.let { writeEconomy(w, it) }
            m.land?.let { writeLand(w, it) }
            m.navalAir?.let { w.writeValue("navalAir", it) }
            w.writeObjectEnd()
        }
        w.writeObjectEnd()
        return sw.toString()
    }

    private fun writeEconomy(w: com.badlogic.gdx.utils.Json, s: EconomySave) {
        w.writeObjectStart("economy")
        w.writeValue("day", s.day); w.writeValue("nextJobId", s.nextJobId)
        s.ext?.let { w.writeValue("ext", it) }
        w.writeArrayStart("countries")
        for (c in s.countries) {
            w.writeObjectStart()
            w.writeValue("tag", c.tag); w.writeValue("manpower", c.manpower); w.writeValue("nextLine", c.nextLineId)
            w.writeArrayStart("stock"); for ((k, v) in c.stock) { w.writeValue(k); w.writeValue(v) }; w.writeArrayEnd()
            w.writeArrayStart("researched"); for (t in c.researched) w.writeValue(t); w.writeArrayEnd()
            w.writeArrayStart("lines")
            for (l in c.lines) { w.writeObjectStart(); w.writeValue("id", l.id); w.writeValue("eq", l.equipment); w.writeValue("f", l.factories); w.writeValue("p", l.progress); w.writeValue("e", l.efficiency); w.writeValue("m", l.made); w.writeObjectEnd() }
            w.writeArrayEnd()
            w.writeArrayStart("slots")
            for (l in c.slots) { w.writeObjectStart(); w.writeValue("tech", l.tech); w.writeValue("p", l.progress); w.writeValue("s", l.saved); w.writeValue("bo", l.boost); w.writeObjectEnd() }
            w.writeArrayEnd()
            w.writeArrayStart("builds")
            for (b in c.builds) { w.writeObjectStart(); w.writeValue("id", b.id); w.writeValue("b", b.building); w.writeValue("st", b.state); w.writeValue("pr", b.province); w.writeValue("c", b.cost); w.writeValue("p", b.progress); w.writeObjectEnd() }
            w.writeArrayEnd()
            w.writeArrayStart("training")
            for (t in c.training) { w.writeObjectStart(); w.writeValue("id", t.id); w.writeValue("t", t.template); w.writeValue("pr", t.province); w.writeValue("tot", t.total); w.writeValue("left", t.left); w.writeValue("mp", t.manpower); w.writeObjectEnd() }
            w.writeArrayEnd()
            w.writeObjectEnd()
        }
        w.writeArrayEnd()
        w.writeArrayStart("stateBuildings"); for ((a, b, n) in s.stateBuildings) { w.writeValue(a); w.writeValue(b); w.writeValue(n) }; w.writeArrayEnd()
        w.writeArrayStart("provinceBuildings"); for ((a, b, n) in s.provinceBuildings) { w.writeValue(a); w.writeValue(b); w.writeValue(n) }; w.writeArrayEnd()
        w.writeArrayStart("deployed")
        for (d in s.deployed) { w.writeObjectStart(); w.writeValue("id", d.id); w.writeValue("owner", d.owner); w.writeValue("t", d.template); w.writeValue("pr", d.province); w.writeObjectEnd() }
        w.writeArrayEnd()
        w.writeObjectEnd()
    }

    private fun writeStrings(w: com.badlogic.gdx.utils.Json, name: String, l: List<String>) { w.writeArrayStart(name); for (x in l) w.writeValue(x); w.writeArrayEnd() }

    private fun writeLand(w: com.badlogic.gdx.utils.Json, s: io.cwmobile.military.LandSave) {
        w.writeObjectStart("land")
        w.writeArrayStart("countries")
        for (c in s.countries) {
            w.writeObjectStart()
            w.writeValue("tag", c.tag); w.writeValue("xp", c.xp); w.writeValue("earned", c.earned); w.writeValue("spent", c.spent); w.writeValue("grand", c.grand)
            w.writeValue("ptac", c.preferredTactic); w.writeValue("elost", c.equipLost); w.writeValue("eret", c.equipReturned); w.writeValue("aitpl", c.aiTemplate); w.writeValue("ainext", c.aiNext)
            w.writeArrayStart("picks"); for ((t, sub, m) in c.picks) { w.writeValue(t); w.writeValue(sub); w.writeValue(m) }; w.writeArrayEnd()
            writeStrings(w, "deleted", c.deleted)
            w.writeArrayStart("templates")
            for (t in c.templates) {
                w.writeObjectStart(); w.writeValue("name", t.name); w.writeValue("names", t.namesGroup)
                writeStrings(w, "reg", t.regiments); writeStrings(w, "rsup", t.regimentalSupport); writeStrings(w, "sup", t.support)
                w.writeObjectEnd()
            }
            w.writeArrayEnd()
            w.writeArrayStart("commanders")
            for (k in c.commanders) {
                w.writeObjectStart(); w.writeValue("id", k.id); w.writeValue("lvl", k.level); w.writeValue("xp", k.xp)
                w.writeValue("a", k.attack); w.writeValue("d", k.defense); w.writeValue("p", k.planning); w.writeValue("l", k.logistics); w.writeValue("army", k.army); w.writeValue("grp", k.group)
                w.writeObjectEnd()
            }
            w.writeArrayEnd()
            w.writeObjectEnd()
        }
        w.writeArrayEnd()
        w.writeArrayStart("divisions")
        for (d in s.divisions) {
            w.writeObjectStart(); w.writeValue("id", d.id); w.writeValue("xp", d.experience); w.writeValue("cas", d.casualties); w.writeValue("hrs", d.hours); w.writeValue("tpl", d.template); w.writeValue("dig", d.digIn)
            writeStrings(w, "lo", d.loadout)
            w.writeObjectEnd()
        }
        w.writeArrayEnd()
        w.writeObjectEnd()
    }

    private fun writeWar(w: com.badlogic.gdx.utils.Json, s: WarSaveState) {
        w.writeObjectStart("war")
        w.writeValue("nextBattleId", s.nextBattleId)
        w.writeArrayStart("wars")
        for (x in s.wars) {
            w.writeObjectStart()
            w.writeValue("id", x.id); w.writeValue("attacker", x.attacker); w.writeValue("defender", x.defender); w.writeValue("start", x.startDay)
            w.writeValue("attackers", x.attackers.toTypedArray(), Array<String>::class.java, String::class.java)
            w.writeValue("defenders", x.defenders.toTypedArray(), Array<String>::class.java, String::class.java)
            w.writeObjectEnd()
        }
        w.writeArrayEnd()
        w.writeValue("capitulated", s.capitulated.toTypedArray(), Array<String>::class.java, String::class.java)
        // province, controller, province, controller...
        w.writeArrayStart("controllers")
        for ((p, c) in s.controllers) { w.writeValue(p); w.writeValue(c) }
        w.writeArrayEnd()
        w.writeArrayStart("stateOwners")
        for ((p, c) in s.stateOwners) { w.writeValue(p); w.writeValue(c) }
        w.writeArrayEnd()
        w.writeArrayStart("armies")
        for (a in s.armies) {
            w.writeObjectStart()
            w.writeValue("id", a.id); w.writeValue("name", a.name); w.writeValue("owner", a.owner); w.writeValue("mode", a.mode); w.writeValue("enemy", a.enemy); w.writeValue("objective", a.objective); w.writeValue("leader", a.leader); w.writeValue("planning", a.planning)
            w.writeArrayStart("divs"); for (d in a.divisions) w.writeValue(d); w.writeArrayEnd()
            w.writeObjectEnd()
        }
        w.writeArrayEnd()
        w.writeArrayStart("groups")
        for (g in s.groups) {
            w.writeObjectStart()
            w.writeValue("id", g.id); w.writeValue("name", g.name); w.writeValue("owner", g.owner); w.writeValue("leader", g.leader)
            w.writeArrayStart("armies"); for (a in g.armies) w.writeValue(a); w.writeArrayEnd()
            w.writeObjectEnd()
        }
        w.writeArrayEnd()
        w.writeArrayStart("divisions")
        for (d in s.divisions) {
            w.writeObjectStart()
            w.writeValue("id", d.id); w.writeValue("str", d.strength); w.writeValue("org", d.organisation); w.writeValue("removed", d.removed); w.writeValue("stock", d.supplyStock); w.writeValue("oos", d.oosHours); d.owner?.let { w.writeValue("owner", it) }
            w.writeObjectEnd()
        }
        w.writeArrayEnd()
        w.writeArrayStart("battles")
        for (b in s.battles) {
            w.writeObjectStart()
            w.writeValue("id", b.id); w.writeValue("province", b.province); w.writeValue("seed", b.seed); w.writeValue("hours", b.hours)
            w.writeArrayStart("attackers"); for (i in b.attackers) w.writeValue(i); w.writeArrayEnd()
            w.writeArrayStart("defenders"); for (i in b.defenders) w.writeValue(i); w.writeArrayEnd()
            w.writeArrayStart("origins"); for (i in b.origins) w.writeValue(i); w.writeArrayEnd()
            w.writeValue("phase", b.phase); w.writeValue("tacA", b.tacticA); w.writeValue("tacAx", b.tacticAx); w.writeValue("tacD", b.tacticD); w.writeValue("tacDx", b.tacticDx); w.writeValue("swap", b.nextSwap)
            w.writeArrayStart("frontA"); for (i in b.frontA) w.writeValue(i); w.writeArrayEnd()
            w.writeArrayStart("frontD"); for (i in b.frontD) w.writeValue(i); w.writeArrayEnd()
            w.writeObjectEnd()
        }
        w.writeArrayEnd()
        // name, value pairs
        w.writeArrayStart("manpowerUsed"); for ((k, v) in s.manpowerUsed) { w.writeValue(k); w.writeValue(v) }; w.writeArrayEnd()
        w.writeArrayStart("peaceOffers"); for ((k, v) in s.peaceOffers) { w.writeValue(k); w.writeValue(v) }; w.writeArrayEnd()
        w.writeArrayStart("peaceCooldown"); for ((k, v) in s.peaceCooldown) { w.writeValue(k); w.writeValue(v) }; w.writeArrayEnd()
        w.writeArrayStart("contribution"); for ((k, v) in s.contribution) { w.writeValue(k); w.writeValue(v) }; w.writeArrayEnd()
        w.writeObjectEnd()
    }

    companion object {
        private fun pairs(v: JsonValue?): List<Pair<String, JsonValue>> {
            val out = ArrayList<Pair<String, JsonValue>>()
            if (v != null) { var i = 0; while (i + 1 < v.size) { out.add(v.get(i).asString() to v.get(i + 1)); i += 2 } }
            return out
        }

        private fun ints(v: JsonValue?): IntArray = v?.let { a -> IntArray(a.size) { a.get(it).asInt() } } ?: IntArray(0)
        private fun strings(v: JsonValue?): List<String> = v?.map { it.asString() } ?: emptyList()

        private fun triples(v: JsonValue?): List<Triple<Int, String, Int>> {
            val out = ArrayList<Triple<Int, String, Int>>()
            if (v != null) { var i = 0; while (i + 2 < v.size) { out.add(Triple(v.get(i).asInt(), v.get(i + 1).asString(), v.get(i + 2).asInt())); i += 3 } }
            return out
        }

        internal fun readLand(m: JsonValue): io.cwmobile.military.LandSave {
            val cs = ArrayList<io.cwmobile.military.LandCountrySave>()
            m.get("countries")?.forEach { c ->
                val picks = ArrayList<Triple<String, String, Double>>()
                c.get("picks")?.let { a -> var i = 0; while (i + 2 < a.size) { picks.add(Triple(a.get(i).asString(), a.get(i + 1).asString(), a.get(i + 2).asDouble())); i += 3 } }
                cs.add(io.cwmobile.military.LandCountrySave(
                    c.getString("tag"), c.getDouble("xp", 0.0), c.getDouble("earned", 0.0), c.getDouble("spent", 0.0), c.getString("grand", null), picks,
                    c.get("templates")?.map { t -> io.cwmobile.military.TemplateSave(t.getString("name"), t.getString("names", null), strings(t.get("reg")), strings(t.get("rsup")), strings(t.get("sup"))) } ?: emptyList(),
                    strings(c.get("deleted")),
                    c.get("commanders")?.map { k -> io.cwmobile.military.CommanderSave(k.getString("id"), k.getInt("lvl", 1), k.getDouble("xp", 0.0), k.getInt("a", 1), k.getInt("d", 1), k.getInt("p", 1), k.getInt("l", 1), k.getInt("army", 0), k.getInt("grp", 0)) } ?: emptyList(),
                    c.getString("ptac", null), c.getDouble("elost", 0.0), c.getDouble("eret", 0.0), c.getString("aitpl", null), c.getInt("ainext", 0),
                ))
            }
            val ds = m.get("divisions")?.map { d -> io.cwmobile.military.DivisionLandSave(d.getInt("id"), d.getDouble("xp", 0.0), strings(d.get("lo")), d.getDouble("cas", 0.0), d.getInt("hrs", 0), d.getString("tpl", null), d.getDouble("dig", 0.0)) } ?: emptyList()
            return io.cwmobile.military.LandSave(cs, ds)
        }

        internal fun readEconomy(m: JsonValue): EconomySave {
            val cs = ArrayList<CountrySave>()
            m.get("countries")?.forEach { c ->
                val stock = LinkedHashMap<String, Double>()
                pairs(c.get("stock")).forEach { stock[it.first] = it.second.asDouble() }
                cs.add(CountrySave(
                    c.getString("tag"), c.getDouble("manpower", 0.0), stock,
                    c.get("lines")?.map { l -> LineSave(l.getInt("id"), l.getString("eq"), l.getInt("f"), l.getDouble("p", 0.0), l.getDouble("e", 10.0), l.getDouble("m", 0.0)) } ?: emptyList(),
                    strings(c.get("researched")),
                    c.get("slots")?.map { l -> SlotSave(l.getString("tech", null), l.getDouble("p", 0.0), l.getDouble("s", 0.0), l.getDouble("bo", 0.0)) } ?: emptyList(),
                    c.get("builds")?.map { b -> BuildSave(b.getInt("id"), b.getString("b"), b.getInt("st"), b.getInt("pr", 0), b.getDouble("c", 1.0), b.getDouble("p", 0.0)) } ?: emptyList(),
                    c.get("training")?.map { t -> TrainSave(t.getInt("id"), t.getString("t"), t.getInt("pr"), t.getDouble("tot", 1.0), t.getDouble("left", 0.0), t.getDouble("mp", 0.0)) } ?: emptyList(),
                    c.getInt("nextLine", 1),
                ))
            }
            return EconomySave(cs, triples(m.get("stateBuildings")), triples(m.get("provinceBuildings")),
                m.get("deployed")?.map { d -> DeployedSave(d.getInt("id"), d.getString("owner"), d.getString("t"), d.getInt("pr")) } ?: emptyList(),
                m.getInt("nextJobId", 1), m.getInt("day", 0), m.getString("ext", null))
        }

        internal fun readWar(m: JsonValue): WarSaveState {
            val wars = ArrayList<WarSave>()
            m.get("wars")?.forEach { o ->
                wars.add(WarSave(o.getInt("id"), o.getString("attacker"), o.getString("defender"), o.getLong("start", 0L), strings(o.get("attackers")), strings(o.get("defenders"))))
            }
            val ctrl = LinkedHashMap<Int, String>()
            m.get("controllers")?.let { a -> var i = 0; while (i + 1 < a.size) { ctrl[a.get(i).asInt()] = a.get(i + 1).asString(); i += 2 } }
            val owners = LinkedHashMap<Int, String>()
            m.get("stateOwners")?.let { a -> var i = 0; while (i + 1 < a.size) { owners[a.get(i).asInt()] = a.get(i + 1).asString(); i += 2 } }
            val divs = ArrayList<DivisionSave>()
            m.get("divisions")?.forEach { o -> divs.add(DivisionSave(o.getInt("id"), o.getDouble("str", 1.0), o.getDouble("org", 1.0), o.getBoolean("removed", false), o.getDouble("stock", io.cwmobile.military.SupplyDefines.DEFAULT_GRACE), o.getDouble("oos", 0.0), o.getString("owner", null))) }
            val bs = ArrayList<BattleSave>()
            m.get("battles")?.forEach { o -> bs.add(BattleSave(o.getInt("id"), o.getInt("province"), o.getLong("seed", 0L), o.getInt("hours", 0), ints(o.get("attackers")), ints(o.get("defenders")), ints(o.get("origins")),
                o.getString("phase", ""), o.getString("tacA", null), o.getBoolean("tacAx", false), o.getString("tacD", null), o.getBoolean("tacDx", false), o.getInt("swap", 0), ints(o.get("frontA")), ints(o.get("frontD")))) }
            val armies = ArrayList<io.cwmobile.military.ArmySave>()
            m.get("armies")?.forEach { o -> armies.add(io.cwmobile.military.ArmySave(o.getInt("id"), o.getString("name", "Army"), o.getString("owner", ""), ints(o.get("divs")), o.getString("mode", "IDLE"), o.getString("enemy", null), o.getInt("objective", -1), o.getString("leader", null), o.getDouble("planning", 0.0))) }
            return WarSaveState(wars, strings(m.get("capitulated")), ctrl, owners, divs, bs, m.getInt("nextBattleId", 1),
                pairs(m.get("manpowerUsed")).associate { it.first to it.second.asDouble() },
                pairs(m.get("peaceOffers")).associate { it.first to it.second.asLong() },
                pairs(m.get("peaceCooldown")).associate { it.first to it.second.asLong() }, armies,
                pairs(m.get("contribution")).associate { it.first to it.second.asDouble() },
                m.get("groups")?.map { o -> io.cwmobile.military.GroupSave(o.getInt("id"), o.getString("name", "Army Group"), o.getString("owner", ""), ints(o.get("armies")), o.getString("leader", null)) } ?: emptyList())
        }

        /** Version written by this build. Version 1 saves (no flow state, no play time) and unknown newer ones still load: every section is optional. */
        const val CURRENT_VERSION = 2

        /** Reads a section; a damaged section is dropped (null) instead of failing the whole load, [failed] collects its name. */
        private fun <T> section(failed: MutableList<String>, name: String, f: () -> T?): T? = try { f() } catch (e: Exception) { failed.add(name); null }

        /**
         * Parse a save. Robust against old and damaged files: only the player's tag and the date are required; the script world,
         * the military state and the flow state are each read on their own, so a damaged section loses only itself (the world then
         * starts from the scenario for it). Returns null when the text is not a save at all.
         */
        fun fromJson(text: String): SaveData? = fromJsonReport(text)?.first

        /** Like [fromJson] with the names of the sections that were damaged and dropped. */
        fun fromJsonReport(text: String): Pair<SaveData, List<String>>? = try {
            val r: JsonValue = JsonReader().parse(text)
            val failed = ArrayList<String>()
            val sv = SaveData(
                tag = r.getString("tag"),
                bookmarkId = r.getString("bookmark", null),
                year = r.getInt("year"), month = r.getInt("month"), day = r.getInt("day"),
                politicalPower = r.getDouble("politicalPower", 0.0),
                completed = r.get("completed")?.let { a -> a.map { it.asString() } } ?: emptyList(),
                currentFocus = r.getString("currentFocus", null),
                focusDays = r.getInt("focusDays", 0),
                speed = r.getInt("speed", 0),
                version = r.getInt("version", 1),
                scenarioDate = r.getString("scenarioDate", null),
                savedAt = r.getLong("savedAt", 0L),
                playSeconds = r.getLong("playSeconds", 0L),
                flow = section(failed, "flow") { r.get("flow")?.let { io.cwmobile.flow.FlowSave.read(it) } },
                fx = section(failed, "fx") { r.get("fx")?.let { io.cwmobile.fx.FxSave.read(it) } },
                military = section(failed, "military") {
                    r.get("military")?.let { m ->
                        val moved = LinkedHashMap<Int, Int>()
                        m.get("moved")?.let { a -> var i = 0; while (i + 1 < a.size) { moved[a.get(i).asInt()] = a.get(i + 1).asInt(); i += 2 } }
                        val orders = ArrayList<SavedOrder>()
                        m.get("orders")?.forEach { o ->
                            val path = o.get("path")?.let { a -> IntArray(a.size) { a.get(it).asInt() } } ?: return@forEach
                            orders.add(SavedOrder(o.getInt("id"), path, o.getInt("leg", 0), o.getDouble("progress", 0.0), o.getDouble("speed", 4.0)))
                        }
                        // the war, economy, land and navy parts are separate too: a damaged one is dropped alone
                        MilitarySave(moved, orders, section(failed, "war") { m.get("war")?.let { readWar(it) } }, section(failed, "economy") { m.get("economy")?.let { readEconomy(it) } },
                            section(failed, "land") { m.get("land")?.let { readLand(it) } }, m.getString("navalAir", null))
                    }
                },
            )
            sv to failed
        } catch (e: Exception) {
            null
        }
    }
}
