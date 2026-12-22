package io.cwmobile.economy

import com.badlogic.gdx.utils.Json
import com.badlogic.gdx.utils.JsonReader
import com.badlogic.gdx.utils.JsonValue
import com.badlogic.gdx.utils.JsonWriter

/** Everything the trade, occupation, building damage and lend-lease systems keep; stored as one JSON text inside the economy save. */
class EconExtSave(val trade: TradeSave?, val occupation: OccupationSave?, val damage: List<DamageSave>?, val lend: LendLeaseSave?)

object EconExtCodec {
    fun write(s: EconExtSave): String {
        val sw = java.io.StringWriter()
        val w = Json(JsonWriter.OutputType.json)
        w.setWriter(sw)
        w.writeObjectStart()
        s.trade?.let { t ->
            w.writeObjectStart("trade")
            w.writeValue("next", t.nextId); w.writeValue("ai", t.lastAiDay)
            w.writeArrayStart("deals")
            for (d in t.deals) { w.writeObjectStart(); w.writeValue("id", d.id); w.writeValue("s", d.seller); w.writeValue("b", d.buyer); w.writeValue("r", d.resource); w.writeValue("a", d.amount); w.writeValue("d", d.startDay); w.writeObjectEnd() }
            w.writeArrayEnd()
            w.writeObjectEnd()
        }
        s.occupation?.let { o ->
            w.writeObjectStart("occupation")
            w.writeArrayStart("states")
            for (x in o.states) {
                w.writeObjectStart()
                w.writeValue("st", x.state); w.writeValue("oc", x.occupier); w.writeValue("od", x.occupied); w.writeValue("own", x.owned)
                w.writeValue("res", x.resistance); w.writeValue("com", x.compliance); w.writeValue("gar", x.garrison); w.writeValue("sup", x.suppressed)
                w.writeValue("att", x.attacks); w.writeValue("pen", x.penetrated)
                w.writeArrayStart("act"); for (a in x.active) w.writeValue(a); w.writeArrayEnd()
                w.writeObjectEnd()
            }
            w.writeArrayEnd()
            w.writeArrayStart("laws"); for (l in o.laws) { w.writeObjectStart(); w.writeValue("oc", l.occupier); w.writeValue("od", l.occupied); w.writeValue("l", l.law); w.writeObjectEnd() }; w.writeArrayEnd()
            w.writeArrayStart("core"); for (c in o.coreActive) w.writeValue(c); w.writeArrayEnd()
            w.writeObjectEnd()
        }
        s.damage?.let { d ->
            w.writeArrayStart("damage")
            for (x in d) { w.writeObjectStart(); w.writeValue("st", x.state); w.writeValue("b", x.building); w.writeValue("l", x.levels); w.writeObjectEnd() }
            w.writeArrayEnd()
        }
        s.lend?.let { l ->
            w.writeObjectStart("lend")
            w.writeValue("next", l.nextId); w.writeValue("ai", l.lastAiDay)
            w.writeArrayStart("ships")
            for (x in l.shipments) {
                w.writeObjectStart(); w.writeValue("id", x.id); w.writeValue("f", x.from); w.writeValue("t", x.to); w.writeValue("e", x.equipment)
                w.writeValue("a", x.amount); w.writeValue("left", x.left); w.writeValue("sea", x.sea); w.writeValue("cv", x.convoys); w.writeObjectEnd()
            }
            w.writeArrayEnd()
            w.writeArrayStart("given"); for ((k, v) in l.given) { w.writeValue(k); w.writeValue(v) }; w.writeArrayEnd()
            w.writeArrayStart("received"); for ((k, v) in l.received) { w.writeValue(k); w.writeValue(v) }; w.writeArrayEnd()
            w.writeObjectEnd()
        }
        w.writeObjectEnd()
        return sw.toString()
    }

    private fun each(v: JsonValue?, f: (JsonValue) -> Unit) { var c = v?.child; while (c != null) { f(c); c = c.next } }
    private fun pairs(v: JsonValue?): Map<String, Double> {
        val m = LinkedHashMap<String, Double>()
        var c = v?.child
        while (c != null) { val k = c.asString(); val n = c.next ?: break; m[k] = n.asDouble(); c = n.next }
        return m
    }

    fun read(text: String?): EconExtSave? {
        if (text.isNullOrBlank()) return null
        return try {
            val r = JsonReader().parse(text)
            val trade = r.get("trade")?.let { t ->
                val deals = ArrayList<DealSave>()
                each(t.get("deals")) { d -> deals.add(DealSave(d.getInt("id"), d.getString("s"), d.getString("b"), d.getString("r"), d.getDouble("a"), d.getInt("d"))) }
                TradeSave(deals, t.getInt("next", 1), t.getInt("ai", -100))
            }
            val occ = r.get("occupation")?.let { o ->
                val st = ArrayList<OccSave>()
                each(o.get("states")) { x ->
                    val act = ArrayList<String>(); each(x.get("act")) { act.add(it.asString()) }
                    st.add(OccSave(x.getInt("st"), x.getString("oc"), x.getString("od"), x.getBoolean("own", false), x.getDouble("res"), x.getDouble("com"), x.getDouble("gar"), x.getBoolean("sup", false), act, x.getInt("att", 0), x.getInt("pen", 0)))
                }
                val laws = ArrayList<OccLawSave>(); each(o.get("laws")) { l -> laws.add(OccLawSave(l.getString("oc"), l.getString("od"), l.getString("l"))) }
                val core = ArrayList<String>(); each(o.get("core")) { core.add(it.asString()) }
                OccupationSave(st, laws, core)
            }
            val dmg = r.get("damage")?.let { d -> val l = ArrayList<DamageSave>(); each(d) { x -> l.add(DamageSave(x.getInt("st"), x.getString("b"), x.getDouble("l"))) }; l }
            val lend = r.get("lend")?.let { l ->
                val ships = ArrayList<ShipmentSave>()
                each(l.get("ships")) { x -> ships.add(ShipmentSave(x.getInt("id"), x.getString("f"), x.getString("t"), x.getString("e"), x.getDouble("a"), x.getDouble("left"), x.getBoolean("sea", false), x.getDouble("cv", 0.0))) }
                LendLeaseSave(ships, l.getInt("next", 1), pairs(l.get("given")), pairs(l.get("received")), l.getInt("ai", -100))
            }
            EconExtSave(trade, occ, dmg, lend)
        } catch (_: Throwable) { null }
    }
}
