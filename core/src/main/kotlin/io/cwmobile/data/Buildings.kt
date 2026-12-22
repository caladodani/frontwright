package io.cwmobile.data

/** Building and state-category facts read from common/buildings and common/state_category. */
class BuildingDef(val id: String, val iconFrame: Int, val sharesSlots: Boolean, val provincial: Boolean, val baseCost: Double = 0.0, val file: String = "",
    /** `only_display_if_exists = yes`: never offered in the construction list (dams, canals, special project facilities). */
    val onlyIfExists: Boolean = false,
    /** `is_buildable = no`. */
    val notBuildable: Boolean = false,
    /** Has a `state_max` level cap (a state building) as opposed to a province one. */
    val stateMax: Boolean = false,
    /** `group_by` of the level cap: reactors, special projects and keystones are unlocked by projects, not by building. */
    val group: String? = null,
    /** `state_max` (state building) or `province_max` (provincial building) of the level cap, 0 when absent. */
    val maxLevel: Int = 0,
)

class BuildingDefs(val buildings: Map<String, BuildingDef>, val categorySlots: Map<String, Int>) {
    companion object {
        fun load(root: DataRoot): BuildingDefs {
            val bs = LinkedHashMap<String, BuildingDef>()
            for (f in root.listFiles("common/buildings", "txt")) {
                val top = root.parse(f).root.block("buildings") ?: continue
                for (n in top.keyed()) {
                    val b = n.block ?: continue
                    val cap = b.block("level_cap")
                    bs[n.key!!] = BuildingDef(n.key!!, b.int("icon_frame") ?: 1, cap?.bool("shares_slots") ?: false, cap?.int("province_max") != null, b.double("base_cost") ?: 0.0, f.name,
                        b.bool("only_display_if_exists") ?: false, b.bool("is_buildable") == false, cap?.int("state_max") != null, cap?.string("group_by"),
                        cap?.int("state_max") ?: cap?.int("province_max") ?: 0)
                }
            }
            val cats = LinkedHashMap<String, Int>()
            for (f in root.listFiles("common/state_category", "txt")) {
                val top = root.parse(f).root.block("state_categories") ?: continue
                for (n in top.keyed()) cats[n.key!!] = n.block?.int("local_building_slots") ?: 0
            }
            return BuildingDefs(bs, cats)
        }
    }
}
