package io.cwmobile.military

import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameData
import io.cwmobile.data.GameDate
import io.cwmobile.data.Techs
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LandDefsTest {
    companion object {
        val root = DataRoot.fromSystemProperty()
        val data: GameData? by lazy { if (root.isValid) GameData(root) else null }
        val defs: LandDefs? by lazy { data?.let { LandDefs.load(root, it.techs) } }
        fun start(tag: String): Set<String> = Techs.researched(data!!.countryStart(tag)!!, GameDate.START_1936)
    }

    private fun need(): LandDefs { assumeTrue(root.isValid, "Game install not present; skipping"); return defs!! }

    @Test
    fun exploreSlots() {
        val d = need()
        for (b in d.battalions.values) {
            val kind = when {
                "category_regimental_support_battalions" in b.categories -> "REGSUP"
                "category_divisional_support_battalions" in b.categories -> "SUP"
                "category_front_line" in b.categories -> "REG"
                else -> "??"
            }
            println("SLOT ${b.id} $kind support=${b.isSupport} group=${b.group} cats=${b.categories.filter { it.contains("support") || it.contains("front") }}")
        }
    }

    @Test
    fun explore() {
        val d = need()
        val ger = start("GER")
        println("GER start techs: ${ger.size}")
        for (arch in d.battalions.values.flatMap { it.need.keys }.toSortedSet()) {
            val b = d.bestVariant(arch, ger, 1936)
            val s = b?.let { d.designed(it.id, ger) }
            println("$arch -> ${b?.id} modular=${d.isModular(arch)} soft=${s?.get("soft_attack")} hard=${s?.get("hard_attack")} ap=${s?.get("ap_attack")} def=${s?.get("defense")} bt=${s?.get("breakthrough")} armor=${s?.get("armor_value")} spd=${s?.get("maximum_speed")} cost=${s?.get("build_cost_ic")}")
        }
    }
}
