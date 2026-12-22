package io.cwmobile.navalair

import com.badlogic.gdx.utils.Json
import com.badlogic.gdx.utils.JsonReader
import com.badlogic.gdx.utils.JsonValue
import com.badlogic.gdx.utils.JsonWriter

/**
 * Save state of the navy and air layer as one JSON text (stored as a string inside the military part of the save file). Task forces,
 * ships and wings are rebuilt from the order of battle first and then updated from this text by id, so only what changed is stored.
 */
object NavalAirSave {
    fun toJson(w: NavalAirWorld): String {
        w.finishDaily()  // a day cut into hourly steps is not saved half done
        val sw = java.io.StringWriter()
        val j = Json(JsonWriter.OutputType.json)
        j.setWriter(sw)
        j.writeObjectStart()
        j.writeValue("v", 1)
        j.writeArrayStart("ids"); j.writeValue(w.nextTfId); j.writeValue(w.nextShipId); j.writeValue(w.nextWingId); j.writeValue(w.nextBattleId); j.writeValue(w.nextInvasionId); j.writeArrayEnd()
        j.writeArrayStart("tfs")
        for (t in w.tfs.values) {
            j.writeObjectStart()
            j.writeValue("id", t.id); j.writeValue("owner", t.owner); j.writeValue("name", t.name)
            j.writeValue("prov", t.province); j.writeValue("org", t.org); j.writeValue("mission", t.mission.name); j.writeValue("region", t.region)
            j.writeValue("leg", t.leg); j.writeValue("progress", t.progress); j.writeValue("home", t.home); j.writeValue("speed", t.speedKmh)
            j.writeValue("battle", t.battleId); j.writeValue("ret", t.retreating); j.writeValue("inv", t.invasionId)
            t.route?.let { r -> j.writeArrayStart("route"); for (p in r) j.writeValue(p); j.writeArrayEnd() }
            j.writeArrayStart("ships")
            for (s in t.ships) if (!s.sunk) { j.writeValue(s.id); j.writeValue(s.strength) }
            j.writeArrayEnd()
            j.writeObjectEnd()
        }
        j.writeArrayEnd()
        j.writeArrayStart("wings")
        for (x in w.wings.values) {
            j.writeObjectStart()
            j.writeValue("id", x.id); j.writeValue("owner", x.owner); j.writeValue("planes", x.planes); j.writeValue("state", x.baseState)
            j.writeValue("mission", x.mission.name); j.writeValue("region", x.region); j.writeValue("eff", x.efficiency); j.writeValue("lost", x.lost); j.writeValue("kills", x.kills)
            x.designId?.let { j.writeValue("design", it) }
            if (x.created) { j.writeValue("created", true); j.writeValue("max", x.maxPlanes) }
            if (x.targetState != 0) j.writeValue("tstate", x.targetState)
            if (x.bombTarget != BombTarget.INDUSTRY) j.writeValue("btarget", x.bombTarget.name)
            j.writeObjectEnd()
        }
        j.writeArrayEnd()
        j.writeArrayStart("battles")
        for (b in w.battles.values) {
            j.writeObjectStart()
            j.writeValue("id", b.id); j.writeValue("prov", b.province); j.writeValue("seed", b.seed); j.writeValue("hours", b.hours)
            j.writeValue("sunkA", b.sunkA); j.writeValue("sunkB", b.sunkB); j.writeValue("dmgA", b.damageA); j.writeValue("dmgB", b.damageB)
            j.writeArrayStart("a"); for (t in b.sideA) j.writeValue(t.id); j.writeArrayEnd()
            j.writeArrayStart("b"); for (t in b.sideB) j.writeValue(t.id); j.writeArrayEnd()
            j.writeObjectEnd()
        }
        j.writeArrayEnd()
        j.writeArrayStart("invasions")
        for (i in w.invasions.values) {
            j.writeObjectStart()
            j.writeValue("id", i.id); j.writeValue("owner", i.owner); j.writeValue("port", i.port); j.writeValue("target", i.target)
            j.writeValue("seaStart", i.seaStart); j.writeValue("seaLanding", i.seaLanding)
            j.writeValue("prepDone", i.prepDone); j.writeValue("prepNeeded", i.prepNeeded); j.writeValue("phase", i.phase.name)
            j.writeValue("leg", i.leg); j.writeValue("progress", i.progress); j.writeValue("landingHours", i.landingHours); j.writeValue("note", i.note); j.writeValue("escort", i.escortFleet)
            j.writeArrayStart("divs"); for (d in i.divisionIds) j.writeValue(d); j.writeArrayEnd()
            j.writeArrayStart("route"); for (p in i.route) j.writeValue(p); j.writeArrayEnd()
            j.writeArrayStart("regions"); for (r in i.regionsOnRoute) j.writeValue(r); j.writeArrayEnd()
            j.writeObjectEnd()
        }
        j.writeArrayEnd()
        j.writeArrayStart("convoys")
        for ((tag, c) in w.convoys) { j.writeValue(tag); j.writeValue(c.total); j.writeValue(c.initial); j.writeValue(c.sunk); j.writeValue(c.lastSunkDay) }
        j.writeArrayEnd()
        j.writeArrayStart("clock"); j.writeValue(w.hourCarry); j.writeValue(w.hoursSinceDay); j.writeValue(w.lastDailyDay); j.writeArrayEnd()
        j.writeArrayStart("spot"); for ((v, id, p) in w.spotting.toList()) { j.writeValue(v); j.writeValue(id); j.writeValue(Math.round(p * 10.0) / 10.0) }; j.writeArrayEnd()
        j.writeArrayStart("embarked"); for ((d, i) in w.embarked) { j.writeValue(d); j.writeValue(i) }; j.writeArrayEnd()
        j.writeArrayStart("landed"); for ((d, day) in w.landedDay) { j.writeValue(d); j.writeValue(day) }; j.writeArrayEnd()
        w.designs?.let { j.writeValue("designs", it.toJson()) }
        j.writeObjectStart("airwar"); w.airWar.toJson(j); j.writeObjectEnd()
        j.writeArrayStart("intel"); for ((v, t, l) in w.intel.toList()) { j.writeValue(v); j.writeValue(t); j.writeValue(l) }; j.writeArrayEnd()
        j.writeObjectEnd()
        return sw.toString()
    }

    /** A wing made in the game: rebuilt from its design (the order of battle does not list it). */
    private fun createdWing(w: NavalAirWorld, o: JsonValue): AirWing? {
        val ds = w.designs ?: return null
        val d = ds.get(o.getString("design", "")) ?: return null
        val st = ds.statsOf(d)
        val x = AirWing(o.getInt("id"), o.getString("owner"), d.name, d.airframe, d.name, st.role, o.getInt("planes", 1), o.getInt("max", o.getInt("planes", 1)), 0.0, 0.0, 0.0, 0.0, 400.0, o.getInt("state"))
        x.applyStats(st); x.designId = d.id; x.created = true
        w.wings[x.id] = x
        return x
    }

    private fun ints(v: JsonValue?): IntArray = v?.let { a -> IntArray(a.size) { a.get(it).asInt() } } ?: IntArray(0)

    /** Apply [text] on top of a freshly built world (task forces and wings from the order of battle). */
    fun restore(w: NavalAirWorld, text: String): Boolean {
        val r = try { JsonReader().parse(text) } catch (_: Exception) { return false }
        // the reader is lenient ("not json" parses as a string): only a JSON object with the save's version key is a save,
        // anything else must leave the freshly built world alone instead of wiping it
        if (r == null || !r.isObject || !r.has("v")) return false
        try {
            r.get("ids")?.let { a -> w.nextTfId = maxOf(w.nextTfId, a.get(0).asInt()); w.nextShipId = maxOf(w.nextShipId, a.get(1).asInt()); w.nextWingId = maxOf(w.nextWingId, a.get(2).asInt()); w.nextBattleId = a.get(3).asInt(); w.nextInvasionId = a.get(4).asInt() }
            // the designs of the countries come first: wings made in the game and converted wings refer to them
            w.designs?.restore(if (r.has("designs")) r.getString("designs", "") else null)
            val seen = HashSet<Int>()
            r.get("tfs")?.forEach { o ->
                val t = w.tfs[o.getInt("id")] ?: return@forEach
                seen.add(t.id)
                t.province = o.getInt("prov"); t.org = o.getDouble("org", 1.0)
                t.mission = try { NavalMission.valueOf(o.getString("mission", "HOLD")) } catch (_: Exception) { NavalMission.HOLD }
                t.region = o.getInt("region", 0); t.leg = o.getInt("leg", 0); t.progress = o.getDouble("progress", 0.0)
                t.home = o.getInt("home", t.home); t.speedKmh = o.getDouble("speed", t.speedKmh); t.battleId = o.getInt("battle", -1)
                t.retreating = o.getBoolean("ret", false); t.invasionId = o.getInt("inv", -1)
                t.route = o.get("route")?.let { ints(it) }?.takeIf { it.size >= 2 && t.leg in 0 until it.size - 1 }
                if (t.route == null) { t.leg = 0; t.progress = 0.0 }
                val alive = HashMap<Int, Double>()
                o.get("ships")?.let { a -> var i = 0; while (i + 1 < a.size) { alive[a.get(i).asInt()] = a.get(i + 1).asDouble(); i += 2 } }
                for (s in t.ships) {
                    val st = alive[s.id]
                    if (st == null) { s.sunk = true; s.strength = 0.0 } else { s.sunk = false; s.strength = st.coerceIn(0.0, s.stats.maxStrength) }
                }
            }
            if (r.has("tfs")) for (t in w.tfs.values.toList()) if (t.id !in seen) w.tfs.remove(t.id)
            val seenW = HashSet<Int>()
            r.get("wings")?.forEach { o ->
                val x = w.wings[o.getInt("id")] ?: (if (o.getBoolean("created", false)) createdWing(w, o) else null) ?: return@forEach
                seenW.add(x.id)
                if (o.has("max")) x.maxPlanes = o.getInt("max", x.maxPlanes)
                o.getString("design", null)?.let { id -> if (id != x.designId) w.designs?.get(id)?.let { dz -> x.airframe = dz.airframe; x.versionName = dz.name; x.applyStats(w.designs!!.statsOf(dz)); x.designId = id } }
                x.planes = o.getInt("planes", x.planes).coerceIn(0, x.maxPlanes); x.baseState = o.getInt("state", x.baseState)
                x.targetState = o.getInt("tstate", 0)
                x.bombTarget = try { BombTarget.valueOf(o.getString("btarget", "INDUSTRY")) } catch (_: Exception) { BombTarget.INDUSTRY }
                x.mission = try { AirMission.valueOf(o.getString("mission", "NONE")) } catch (_: Exception) { AirMission.NONE }
                x.region = o.getInt("region", 0); x.efficiency = o.getDouble("eff", 1.0); x.lost = o.getInt("lost", 0); x.kills = o.getInt("kills", 0)
            }
            if (r.has("wings")) for (x in w.wings.values.toList()) if (x.id !in seenW) w.wings.remove(x.id)
            w.battles.clear()
            r.get("battles")?.forEach { o ->
                val b = NavalBattle(o.getInt("id"), o.getInt("prov"), o.getLong("seed", 0L))
                b.hours = o.getInt("hours", 0); b.sunkA = o.getInt("sunkA", 0); b.sunkB = o.getInt("sunkB", 0); b.damageA = o.getDouble("dmgA", 0.0); b.damageB = o.getDouble("dmgB", 0.0)
                for (id in ints(o.get("a"))) w.tfs[id]?.let { b.sideA.add(it); it.battleId = b.id }
                for (id in ints(o.get("b"))) w.tfs[id]?.let { b.sideB.add(it); it.battleId = b.id }
                if (b.sideA.isNotEmpty() && b.sideB.isNotEmpty()) w.battles[b.province] = b
            }
            for (t in w.tfs.values) if (t.battleId >= 0 && w.battles.values.none { it.id == t.battleId }) t.battleId = -1
            w.invasions.clear()
            r.get("invasions")?.forEach { o ->
                val route = ints(o.get("route"))
                if (route.isEmpty()) return@forEach
                val i = Invasion(o.getInt("id"), o.getString("owner"), ints(o.get("divs")).toList(), o.getInt("port"), o.getInt("target"), o.getInt("seaStart"), o.getInt("seaLanding"), route, ints(o.get("regions")).toList())
                i.prepDone = o.getDouble("prepDone", 0.0); i.prepNeeded = o.getDouble("prepNeeded", 60.0)
                i.phase = try { Invasion.Phase.valueOf(o.getString("phase", "PREPARING")) } catch (_: Exception) { Invasion.Phase.FAILED }
                i.leg = o.getInt("leg", 0); i.progress = o.getDouble("progress", 0.0); i.landingHours = o.getDouble("landingHours", 0.0); i.note = o.getString("note", ""); i.escortFleet = o.getInt("escort", -1)
                w.invasions[i.id] = i
            }
            r.get("convoys")?.let { a ->
                var i = 0
                while (i + 4 < a.size) {
                    val tag = a.get(i).asString()
                    val c = ConvoyState(a.get(i + 1).asDouble(), a.get(i + 2).asDouble()); c.sunk = a.get(i + 3).asDouble(); c.lastSunkDay = a.get(i + 4).asLong()
                    w.convoys[tag] = c; i += 5
                }
            }
            val clock = r.get("clock")
            if (clock != null && clock.size >= 3) { w.hourCarry = clock.get(0).asDouble().coerceIn(0.0, 96.0); w.hoursSinceDay = clock.get(1).asInt().coerceIn(0, 1000); w.lastDailyDay = clock.get(2).asLong(); w.clearDaily() }
            else w.alignClock()  // a save from before the clock was stored: start on the calendar's hour
            val spot = ArrayList<Triple<String, Int, Double>>()
            r.get("spot")?.let { a -> var i = 0; while (i + 2 < a.size) { spot.add(Triple(a.get(i).asString(), a.get(i + 1).asInt(), a.get(i + 2).asDouble())); i += 3 } }
            w.spotting.restore(spot)
            w.embarked.clear()
            r.get("embarked")?.let { a -> var i = 0; while (i + 1 < a.size) { w.embarked[a.get(i).asInt()] = a.get(i + 1).asInt(); i += 2 } }
            w.landedDay.clear()
            r.get("landed")?.let { a -> var i = 0; while (i + 1 < a.size) { w.landedDay[a.get(i).asInt()] = a.get(i + 1).asLong(); i += 2 } }
            r.get("airwar")?.let { w.airWar.restore(it) }
            val intel = ArrayList<Triple<String, String, Double>>()
            r.get("intel")?.let { a -> var i = 0; while (i + 2 < a.size) { intel.add(Triple(a.get(i).asString(), a.get(i + 1).asString(), a.get(i + 2).asDouble())); i += 3 } }
            w.intel.restore(intel)
            w.afterRestore()
            return true
        } catch (_: Exception) { return false }
    }
}
