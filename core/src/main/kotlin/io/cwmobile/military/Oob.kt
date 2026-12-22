package io.cwmobile.military

import io.cwmobile.data.CountryHistory
import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameDate
import io.cwmobile.script.Block
import io.cwmobile.script.Scalar
import java.io.File

/*
 * Order-of-battle data model parsed at runtime from the user's own history/units files.
 * Nothing here is copied from the game; it only reads the files under the configured data root.
 */

/** A regiment/support slot: sub-unit id placed on the template grid. */
data class TemplateSlot(val unit: String, val x: Int, val y: Int)

class DivisionTemplate(
    val name: String,
    val regiments: List<TemplateSlot>,
    val support: List<TemplateSlot>,
    val namesGroup: String?,
    val isLocked: Boolean,
    val overrideModel: String?,
    val priority: Int?,
    /** `regimental_support`: companies attached to a regiment column (x = column, y = 0). */
    val regimentalSupport: List<TemplateSlot> = emptyList(),
) {
    /** Every battalion/company in the template (regiments first, then regimental support, then division support). */
    val allSlots: List<TemplateSlot> get() = regiments + regimentalSupport + support

    /** A new template with the same name, names group and flags but other slots (the designer saves like this; old divisions keep the old object until [LandSystems] swaps them). */
    fun withSlots(name: String = this.name, regiments: List<TemplateSlot>, regimentalSupport: List<TemplateSlot>, support: List<TemplateSlot>) =
        DivisionTemplate(name, regiments, support, namesGroup, isLocked, overrideModel, priority, regimentalSupport)
}

data class ForcedVariant(val equipment: String, val owner: String?, val versionName: String?)

/** One `division = { ... }` of a units block, before it becomes a runtime [Division]. */
class DivisionSpec(
    val templateName: String,
    val location: Int,
    /** Explicit `division_name = { name = "..." }`. */
    val givenName: String?,
    /** `division_name = { is_name_ordered = yes name_order = N }`. */
    val nameOrder: Int?,
    val startExperienceFactor: Double,
    /** null when absent in the file. */
    val startEquipmentFactor: Double?,
    val forcedVariants: List<ForcedVariant>,
    val officer: String?,
    val isLocked: Boolean,
)

class ShipSpec(
    val name: String?,
    val definition: String?,
    val hull: String?,
    val versionName: String?,
    val experience: Double,
    val prideOfTheFleet: Boolean,
)

class TaskForceSpec(val name: String?, val location: Int, val ships: List<ShipSpec>)
class FleetSpec(val name: String?, val navalBase: Int?, val taskForces: List<TaskForceSpec>)

class AirWingEntry(val airframe: String, val owner: String?, val amount: Int, val versionName: String?, val wingName: String?)

/** Air wings are keyed by *state* id in the OOB files. */
class AirBaseSpec(val stateId: Int, val wings: List<AirWingEntry>, /** Ship name of an air group embarked on a carrier (then [stateId] is -1). */ val carrier: String? = null)

/**
 * Everything one set_oob / set_naval_oob / set_air_oob name resolves to. Navy and air are only
 * recorded (no simulation yet). The files carry no army or army group structure, so none is modelled;
 * [divisions] keeps file order.
 */
class OrderOfBattle(
    val tag: String,
    val landFiles: List<String>,
    val navalFiles: List<String>,
    val airFiles: List<String>,
    templates: List<DivisionTemplate>,
    val divisions: List<DivisionSpec>,
    val fleets: List<FleetSpec>,
    val airBases: List<AirBaseSpec>,
) {
    private val templateList = ArrayList(templates)
    private val originalTemplates = templates.toList()
    /** Throw away every designer change: the templates the history files gave. */
    fun resetTemplates() { templateList.clear(); templateList.addAll(originalTemplates) }
    fun isOriginal(t: DivisionTemplate) = originalTemplates.any { it === t }
    /** The country's division templates; the designer adds, replaces and removes entries (see [LandSystems]). */
    val templates: List<DivisionTemplate> get() = templateList
    fun template(name: String): DivisionTemplate? = templateList.firstOrNull { it.name == name }

    /** Put [t] in place of the template of the same name, or add it. Returns the replaced template. */
    fun putTemplate(t: DivisionTemplate): DivisionTemplate? {
        val i = templateList.indexOfFirst { it.name == t.name }
        if (i >= 0) { val old = templateList[i]; templateList[i] = t; return old }
        templateList.add(t)
        return null
    }

    fun removeTemplate(name: String): Boolean = templateList.removeAll { it.name == name }
}

/** File names a country's history points at for a date. */
class OobRefs(val land: String?, val naval: String?, val air: String?)

object OobLoader {

    /**
     * Evaluate a `limit` block made of has_dlc / NOT / OR / AND only. Anything else counts as false.
     * [ownsDlc] defaults to "owns everything", matching what the existing country loader assumes.
     */
    internal fun limitHolds(l: Block?, ownsDlc: (String) -> Boolean): Boolean {
        if (l == null) return true
        for (n in l.entries) {
            val ok = when (n.key?.lowercase()) {
                "has_dlc" -> ownsDlc(n.scalar?.text ?: "")
                "not" -> n.block?.let { !limitHolds(it, ownsDlc) } ?: false
                "or" -> n.block?.entries?.any { limitHolds(Block(listOf(it)), ownsDlc) } ?: false
                "and" -> n.block?.let { limitHolds(it, ownsDlc) } ?: false
                "always" -> n.scalar?.asBool() ?: false
                else -> false
            }
            if (!ok) return false
        }
        return true
    }

    /** Walk a block, flattening if/else_if/else chains whose limits are DLC-only; calls [visit] for plain scalar entries. */
    private fun walk(b: Block, ownsDlc: (String) -> Boolean, visit: (String, Scalar) -> Unit) {
        var chainTaken = false
        for (n in b.entries) {
            val key = n.key ?: continue
            when (key.lowercase()) {
                "if" -> {
                    val ib = n.block ?: continue
                    if (limitHolds(ib.block("limit"), ownsDlc)) {
                        chainTaken = true
                        walk(Block(ib.entries.filter { it.key != "limit" && it.key?.lowercase() != "else" && it.key?.lowercase() != "else_if" }), ownsDlc, visit)
                    } else {
                        chainTaken = false
                        // `else` written inside the if block (the form used by country history files)
                        ib.nodes("else").firstOrNull()?.block?.let { chainTaken = true; walk(it, ownsDlc, visit) }
                    }
                }
                "else_if" -> if (!chainTaken) {
                    val ib = n.block ?: continue
                    if (limitHolds(ib.block("limit"), ownsDlc)) { chainTaken = true; walk(Block(ib.entries.filter { it.key != "limit" }), ownsDlc, visit) }
                }
                "else" -> if (!chainTaken) { n.block?.let { walk(it, ownsDlc, visit) }; chainTaken = true }
                else -> n.scalar?.let { visit(key, it) }
            }
        }
    }

    /** Which OOB files [tag]'s history selects at [date]: the last set_oob / set_naval_oob / set_air_oob wins. */
    fun refs(root: DataRoot, tag: String, date: GameDate = GameDate.START_1936, ownsDlc: (String) -> Boolean = { true }): OobRefs {
        val f = CountryHistory.index(root)[tag] ?: return OobRefs(null, null, null)
        // cheap exact pre-filter: the keys can only be found if they appear literally, so most small countries skip the full parse
        val text = try { f.readText(Charsets.UTF_8) } catch (_: Exception) { null }
        if (text != null && !text.contains("oob")) return OobRefs(null, null, null)
        val doc = root.parse(f).root
        var land: String? = null
        var naval: String? = null
        var air: String? = null
        fun apply(b: Block) = walk(b, ownsDlc) { k, v ->
            when (k) {
                // a plain `oob = "POL_1936"` at the top of a history file (Poland and others) names the land OOB like set_oob
                "set_oob", "oob" -> land = v.text
                "set_naval_oob" -> naval = v.text
                "set_air_oob" -> air = v.text
            }
        }
        apply(doc)
        for ((d, b) in dated(doc)) {
            if (d > date) break
            apply(b)
        }
        return OobRefs(land, naval, air)
    }

    private fun dated(doc: Block): List<Pair<GameDate, Block>> =
        doc.entries.mapNotNull { n ->
            val d = GameDate.parse(n.key)
            val b = n.block
            if (d != null && b != null) d to b else null
        }.sortedBy { it.first }

    internal fun slots(b: Block?): List<TemplateSlot> =
        b?.keyed()?.mapNotNull { n ->
            val p = n.block ?: return@mapNotNull null
            TemplateSlot(n.key!!, p.int("x") ?: 0, p.int("y") ?: 0)
        } ?: emptyList()

    internal fun parseTemplate(t: Block) = DivisionTemplate(
        t.string("name") ?: "?", slots(t.block("regiments")), slots(t.block("support")),
        t.string("division_names_group"), t.bool("is_locked") ?: false, t.string("override_model"), t.int("priority"), slots(t.block("regimental_support")),
    )

    internal fun parseDivision(d: Block): DivisionSpec? {
        val tpl = d.string("division_template") ?: return null
        val loc = d.int("location") ?: return null
        val nm = d.block("division_name")
        val forced = ArrayList<ForcedVariant>()
        d.block("force_equipment_variants")?.keyed()?.forEach { n ->
            val b = n.block ?: return@forEach
            forced.add(ForcedVariant(n.key!!, b.string("owner"), b.string("version_name")))
        }
        return DivisionSpec(
            templateName = tpl, location = loc,
            givenName = nm?.string("name"), nameOrder = if (nm?.bool("is_name_ordered") == true) nm.int("name_order") else null,
            startExperienceFactor = d.double("start_experience_factor") ?: 0.0,
            startEquipmentFactor = d.double("start_equipment_factor"),
            forcedVariants = forced, officer = d.block("officer")?.string("name"), isLocked = d.bool("is_locked") ?: false,
        )
    }

    private fun parseShip(s: Block): ShipSpec {
        val eq = s.block("equipment")?.keyed()?.firstOrNull()
        return ShipSpec(
            s.string("name"), s.string("definition"), eq?.key, eq?.block?.string("version_name"),
            s.double("start_experience_factor") ?: 0.0, s.bool("pride_of_the_fleet") ?: false,
        )
    }

    internal fun parseFleets(units: Block): List<FleetSpec> = units.blocks("fleet").map { f ->
        FleetSpec(
            f.string("name"), f.int("naval_base"),
            f.blocks("task_force").map { tf -> TaskForceSpec(tf.string("name"), tf.int("location") ?: 0, tf.blocks("ship").map(::parseShip)) },
        )
    }

    internal fun parseAir(air: Block): List<AirBaseSpec> = air.keyed().mapNotNull { n ->
        // a numeric key is a state air base; a ship name ("HMS Furious" = { cv_... }) is the air group of that carrier
        val state = n.key!!.toIntOrNull() ?: if (n.block != null && n.key!!.any { it.isLetter() }) -1 else return@mapNotNull null
        val b = n.block ?: return@mapNotNull null
        val wing = b.string("name")
        val entries = b.keyed().mapNotNull { e ->
            val eb = e.block ?: return@mapNotNull null
            if (!eb.has("amount")) return@mapNotNull null
            AirWingEntry(e.key!!, eb.string("owner"), eb.int("amount") ?: 0, eb.string("version_name"), wing)
        }
        AirBaseSpec(state, entries, if (state < 0) n.key else null)
    }

    /** Parse the OOB files named for [tag] at [date]. Null when the country references no OOB at all. */
    fun load(root: DataRoot, tag: String, date: GameDate = GameDate.START_1936, ownsDlc: (String) -> Boolean = { true }, landOnly: Boolean = false): OrderOfBattle? {
        val r0 = refs(root, tag, date, ownsDlc)
        // landOnly: the map layer only needs divisions, so the naval and air files are not even opened
        val r = if (landOnly) OobRefs(r0.land, null, null) else r0
        if (r.land == null && r.naval == null && r.air == null) return null
        val templates = ArrayList<DivisionTemplate>()
        val divisions = ArrayList<DivisionSpec>()
        val fleets = ArrayList<FleetSpec>()
        val air = ArrayList<AirBaseSpec>()
        fun read(name: String?): File? = name?.let { root.file("history/units/$it.txt").takeIf { f -> f.isFile } }
        fun parse(f: File): Block? = try { root.parse(f).root } catch (_: Throwable) { null }
        read(r.land)?.let { f ->
            parse(f)?.let { doc ->
                doc.blocks("division_template").forEach { templates.add(parseTemplate(it)) }
                doc.blocks("units").forEach { u -> u.blocks("division").mapNotNullTo(divisions, ::parseDivision) }
            }
        }
        read(r.naval)?.let { f -> parse(f)?.let { doc -> doc.blocks("units").forEach { fleets.addAll(parseFleets(it)) } } }
        read(r.air)?.let { f -> parse(f)?.let { doc -> doc.blocks("air_wings").forEach { air.addAll(parseAir(it)) } } }
        return OrderOfBattle(tag, listOfNotNull(r.land), listOfNotNull(r.naval), listOfNotNull(r.air), templates, divisions, fleets, air)
    }
}
