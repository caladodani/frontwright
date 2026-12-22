package io.cwmobile.air

import io.cwmobile.data.GameData
import io.cwmobile.data.GameDate
import io.cwmobile.economy.EconomySim
import io.cwmobile.navalair.NavalAirWorld

/** The links between the air war (designs, weather, radar, stockpile, building damage) and the economy; used by the game and by the tests. */
object AirWiring {
    /** Aircraft designs, weather, radar levels, the stockpile and building damage: the links between the air war and the economy. */
    fun wire(
        w: NavalAirWorld, planeDefs: PlaneDefs, root: io.cwmobile.data.DataRoot, d: GameData, date: GameDate, economy: () -> EconomySim?, mapHeight: Int,
        weather: Boolean = true, friendlyTags: () -> Set<String>,
    ): PlaneDesigns {
        val designs = PlaneDesigns(planeDefs, root)
        designs.today = { java.time.LocalDate.ofEpochDay(w.dayProvider()).let { GameDate(it.year, it.monthValue, it.dayOfMonth) } }
        designs.researchedOf = { tag -> economy()?.eco(tag)?.researched ?: emptySet() }
        w.designs = designs
        val war = w.airWar
        war.weather = if (weather) try { WeatherSystem.load(root, mapHeight) } catch (t: Throwable) { null } else null
        war.stockOf = { tag, id -> economy()?.eco(tag)?.stock?.get(id) ?: 0.0 }
        war.stockTake = { tag, id, n ->
            val e = economy()?.eco(tag)
            val have = Math.floor(e?.stock?.get(id) ?: 0.0)
            val t = Math.min(have, Math.floor(n))
            if (e != null && t > 0.0) { e.stock[id] = (e.stock[id] ?: 0.0) - t; economy()?.touch() }
            t
        }
        war.stockPut = { tag, id, n -> economy()?.eco(tag)?.let { e -> e.stock[id] = (e.stock[id] ?: 0.0) + n; economy()?.touch() } }
        war.buildingLevel = { st, b -> economy()?.effLevel(st, b)?.toInt() ?: (d.states[st]?.at(date)?.buildings?.get(b) ?: 0) }
        war.damageBuilding = { st, b, lv -> economy()?.damage?.add(st, b, lv) ?: 0.0 }
        war.isCore = { st, owner -> d.states[st]?.cores?.contains(owner) ?: true }
        war.radarCoverage = { tag, region -> w.intel.radarCoverage(tag, region) }
        w.intel.radarLevels = {
            val e = economy()
            val out = HashMap<Int, Double>()
            if (e != null) for (st in d.states.keys) { val l = e.effLevel(st, "radar_station"); if (l > 0.0) out[st] = l }
            out
        }
        w.intel.viewers = friendlyTags
        w.intel.countryTags = { d.countries.keys }
        economy()?.let { eco ->
            val ed = eco.defs
            ed.runtimeEquipment = { id -> designs.equipmentDef(id) }
            ed.runtimeDesigns = { tag -> designs.buildableOf(tag).map { designs.equipmentDef(it) } }
            ed.equipmentName = { id -> if (id.startsWith("pd:")) designs.get(id)?.name else null }
            ed.equipmentIcon = { id -> if (id.startsWith("pd:")) designs.get(id)?.icon else null }
            val planeArchetypes = planeDefs.airframes.values.map { it.archetype }.toSet()
            ed.hideEquipment = { e -> !e.id.startsWith("pd:") && (e.id in planeArchetypes || (e.archetype != null && e.archetype in planeArchetypes)) }
            ed.mapStartEquipment = { tag, e, researched -> designs.forLegacy(tag, e, researched)?.id }
            eco.airPlanner = { e -> w.airWar.ai.planProduction(eco, e) }
            eco.requestLegacyRemap()
        }
        return designs
    }
}
