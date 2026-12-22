package io.cwmobile.data

import io.cwmobile.script.Block

/** An equipment type from common/units/equipment (archetypes carry the picture, variants point at them). */
class EquipmentDef(
    val id: String,
    val archetype: String?,
    val picture: String?,
    val year: Int,
    val buildCostIc: Double,
    val resources: Map<String, Int>,
    val isArchetype: Boolean,
    val buildable: Boolean,
    val type: String?,
    val interfaceCategory: String?,
)

class ProductionLineDef(val equipment: String, val creator: String, val factories: Int, val progress: Double, val efficiency: Double)

class DivisionTemplateDef(
    val name: String,
    val regiments: List<Triple<String, Int, Int>>,
    val support: List<Triple<String, Int, Int>>,
)

/** The starting order of battle facts from history/units: templates, production lines, division counts per template. */
class CountryOob(
    val templates: List<DivisionTemplateDef>,
    val production: List<ProductionLineDef>,
    val divisionCounts: Map<String, Int>,
    val stockpile: Map<String, Int>,
)

/** A battalion type from common/units (infantry, artillery, light_armor...). */
class SubUnitDef(
    val id: String, val sprite: String, val group: String?, val combatWidth: Int, val manpower: Int, val maxStrength: Double,
    val maxOrganisation: Double, val speed: Double, val supportish: Boolean, val abbreviation: String?,
)

object Military {
    fun loadSubUnits(root: DataRoot): Map<String, SubUnitDef> {
        val out = LinkedHashMap<String, SubUnitDef>()
        for (f in root.listFiles("common/units", "txt")) {
            val top = try { root.parse(f).root.block("sub_units") } catch (_: Throwable) { null } ?: continue
            for (n in top.keyed()) {
                val b = n.block ?: continue
                out[n.key!!] = SubUnitDef(
                    n.key!!, b.string("sprite") ?: n.key!!, b.string("group"), b.int("combat_width") ?: 0, b.int("manpower") ?: 0,
                    b.double("max_strength") ?: 0.0, b.double("max_organisation") ?: 0.0, b.double("maximum_speed") ?: 4.0,
                    b.has("support") || b.block("categories")?.items()?.contains("category_support_battalions") == true || b.bool("is_support") == true,
                    b.string("abbreviation"),
                )
            }
        }
        return out
    }

    fun loadEquipment(root: DataRoot): Map<String, EquipmentDef> {
        val out = LinkedHashMap<String, EquipmentDef>()
        val pending = ArrayList<Pair<String, Block>>()
        for (f in root.listFiles("common/units/equipment", "txt")) {
            val top = try { root.parse(f).root.block("equipments") } catch (_: Throwable) { null } ?: continue
            for (n in top.keyed()) { val b = n.block ?: continue; pending.add(n.key!! to b) }
        }
        val blocks = pending.toMap()
        fun pictureOf(id: String, depth: Int = 0): String? {
            val b = blocks[id] ?: return null
            b.string("picture")?.let { return it }
            val a = b.string("archetype") ?: return null
            return if (depth < 4 && a != id) pictureOf(a, depth + 1) else null
        }
        for ((id, b) in pending) {
            val arch = b.string("archetype")
            val src = if (b.has("build_cost_ic") || arch == null) b else blocks[arch] ?: b
            out[id] = EquipmentDef(
                id, arch, pictureOf(id), b.int("year") ?: 1936, src.double("build_cost_ic") ?: 0.0,
                src.block("resources")?.keyed()?.mapNotNull { n -> n.scalar?.asInt()?.let { n.key!! to it } }?.toMap() ?: emptyMap(),
                b.bool("is_archetype") == true, (b.bool("is_buildable") ?: (b.bool("is_archetype") != true)),
                src.string("type") ?: (blocks[arch]?.string("type")), src.string("interface_category") ?: blocks[arch]?.string("interface_category"),
            )
        }
        return out
    }

    private fun slots(b: Block?): List<Triple<String, Int, Int>> =
        b?.keyed()?.mapNotNull { n -> val p = n.block ?: return@mapNotNull null; Triple(n.key!!, p.int("x") ?: 0, p.int("y") ?: 0) } ?: emptyList()

    /** [tag]'s 1936 land OOB file (the No Step Back variant is preferred for templates). */
    fun loadOob(root: DataRoot, tag: String, year: Int = 1936): CountryOob? {
        val base = root.file("history/units/${tag}_$year.txt").takeIf { it.isFile }
        val nsb = root.file("history/units/${tag}_${year}_nsb.txt").takeIf { it.isFile }
        if (base == null && nsb == null) return null
        val templates = ArrayList<DivisionTemplateDef>()
        val production = ArrayList<ProductionLineDef>()
        val counts = LinkedHashMap<String, Int>()
        val stock = LinkedHashMap<String, Int>()
        fun scan(f: java.io.File, takeTemplates: Boolean, takeRest: Boolean) {
            val doc = try { root.parse(f).root } catch (_: Throwable) { return }
            if (takeTemplates) for (t in doc.blocks("division_template")) {
                templates.add(DivisionTemplateDef(t.string("name") ?: "?", slots(t.block("regiments")), slots(t.block("support"))))
            }
            if (!takeRest) return
            doc.block("units")?.blocks("division")?.forEach { d -> d.string("division_template")?.let { counts[it] = (counts[it] ?: 0) + 1 } }
            for (ie in doc.blocks("instant_effect")) {
                for (p in ie.blocks("add_equipment_production")) {
                    val eq = p.block("equipment") ?: continue
                    production.add(ProductionLineDef(eq.string("type") ?: continue, eq.string("creator") ?: tag, p.int("requested_factories") ?: 1, p.double("progress") ?: 0.0, p.double("efficiency") ?: 50.0))
                }
                for (e in ie.blocks("add_equipment_to_stockpile")) {
                    val t = e.string("type") ?: continue
                    stock[t] = (stock[t] ?: 0) + (e.int("amount") ?: 0)
                }
            }
        }
        if (nsb != null) { scan(nsb, true, base == null); if (base != null) scan(base, false, true) } else scan(base!!, true, true)
        return CountryOob(templates, production, counts, stock)
    }
}
