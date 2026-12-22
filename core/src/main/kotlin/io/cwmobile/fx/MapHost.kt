package io.cwmobile.fx

import io.cwmobile.economy.EconomySim
import io.cwmobile.map.MapModel
import io.cwmobile.military.WarSim

/** [FxHost] over the map model and the simulations (which may still be loading: the suppliers then return null). */
class MapHost(private val model: MapModel, private val eco: () -> EconomySim?, private val warSim: () -> WarSim?, private val land: () -> io.cwmobile.military.LandSystems? = { null }) : FxHost {
    override fun addArmyExperience(tag: String, amount: Double): Boolean = land()?.let { it.addXp(tag, amount); true } ?: false
    override fun setGrandDoctrine(tag: String, id: String): Boolean = land()?.setGrand(tag, id) ?: false
    override fun recruitCharacter(tag: String, id: String): Boolean = land()?.recruit(tag, id) ?: false

    override fun armyExperience(tag: String): Double = land()?.country(tag)?.xp ?: 0.0
    override fun hasDoctrine(tag: String, id: String): Boolean = land()?.country(tag)?.doctrine?.let { d -> d.grand == id || d.picks.values.any { it.sub == id } } == true
    override fun retireCharacter(tag: String, id: String) { land()?.retire(tag, id) }

    // ------------------------------------------------------------------ army effects (SIMPLIFIED: see EffectsMilitary)

    private fun slotCopy(t: io.cwmobile.military.DivisionTemplate, locked: Boolean = t.isLocked, reg: List<io.cwmobile.military.TemplateSlot> = t.regiments, sup: List<io.cwmobile.military.TemplateSlot> = t.support, rsup: List<io.cwmobile.military.TemplateSlot> = t.regimentalSupport) =
        io.cwmobile.military.DivisionTemplate(t.name, reg, sup, t.namesGroup, locked, t.overrideModel, t.priority, rsup)

    private fun swapTemplate(tag: String, old: io.cwmobile.military.DivisionTemplate, new: io.cwmobile.military.DivisionTemplate) {
        val w = warSim()?.world ?: return
        w.ensureOob(tag).putTemplate(new)
        for (dv in w.divisionsOf(tag)) if (dv.template === old) { dv.template = new; dv.statsCache = null; dv.statsKey = Long.MIN_VALUE }
        w.version++
    }

    override fun defineTemplate(tag: String, def: io.cwmobile.script.Block): Boolean {
        val w = warSim()?.world ?: return false
        val t = io.cwmobile.military.OobLoader.parseTemplate(def)
        if (t.name == "?") return false
        val oob = w.ensureOob(tag)
        val old = oob.template(t.name)
        if (old != null) swapTemplate(tag, old, t) else oob.putTemplate(t)
        w.land?.country(tag)?.let { it.customTemplates.add(t.name); it.deletedTemplates.remove(t.name) }
        return true
    }

    override fun removeTemplate(tag: String, name: String): Boolean {
        val w = warSim()?.world ?: return false
        val oob = w.oob(tag) ?: return false
        val t = oob.template(name) ?: return false
        for (d in w.divisionsOf(tag).filter { it.template === t }) w.remove(d)
        oob.removeTemplate(name)
        w.land?.country(tag)?.let { lc -> if (oob.isOriginal(t)) lc.deletedTemplates.add(name) else lc.customTemplates.remove(name) }
        w.version++
        return true
    }

    override fun lockTemplate(tag: String, name: String, locked: Boolean): Boolean {
        val w = warSim()?.world ?: return false
        val t = w.oob(tag)?.template(name) ?: return false
        swapTemplate(tag, t, slotCopy(t, locked = locked))
        w.land?.country(tag)?.customTemplates?.add(name)
        return true
    }

    override fun extendTemplate(tag: String, def: io.cwmobile.script.Block): Boolean {
        val w = warSim()?.world ?: return false
        val t = w.oob(tag)?.template(def.string("template_name") ?: return false) ?: return false
        fun add(cur: List<io.cwmobile.military.TemplateSlot>, b: io.cwmobile.script.Block?): List<io.cwmobile.military.TemplateSlot> {
            if (b == null) return cur
            val out = ArrayList(cur)
            for (n in b.keyed()) { val col = n.scalar?.asInt() ?: continue; val row = out.count { it.x == col }; out.add(io.cwmobile.military.TemplateSlot(n.key!!, col, row)) }
            return out
        }
        val nt = slotCopy(t, reg = add(t.regiments, def.block("regiments")), sup = add(t.support, def.block("support")), rsup = add(t.regimentalSupport, def.block("regimental_support")))
        swapTemplate(tag, t, nt)
        w_land(tag)?.customTemplates?.add(t.name)
        return true
    }

    private fun w_land(tag: String) = warSim()?.world?.land?.country(tag)

    override fun createUnits(tag: String, template: String, name: String?, count: Int, province: Int, experience: Double, equipment: Double): Int {
        val w = warSim()?.world ?: return 0
        val t = w.oob(tag)?.template(template) ?: return 0
        var n = 0
        repeat(count) { w.spawnNew(tag, t, province, equipment.coerceIn(0.0, 1.0), name = name, experienceFactor = experience); n++ }
        return n
    }

    override fun loadOob(tag: String, file: String): Boolean {
        val w = warSim()?.world ?: return false
        val root = model.data.root
        val f = root.file("history/units/" + (if (file.endsWith(".txt")) file else "$file.txt")).takeIf { it.isFile } ?: return false
        val doc = try { root.parse(f).root } catch (_: Throwable) { return false }
        for (tb in doc.blocks("division_template")) defineTemplate(tag, tb)
        for (u in doc.blocks("units")) for (db in u.blocks("division")) {
            val spec = io.cwmobile.military.OobLoader.parseDivision(db) ?: continue
            createUnits(tag, spec.templateName, spec.givenName, 1, spec.location, spec.startExperienceFactor, spec.startEquipmentFactor ?: 1.0)
        }
        return true
    }

    override fun joinWarOf(tag: String, ally: String, enemy: String): Boolean {
        val sim = warSim() ?: return false
        val war = sim.wars.wars.firstOrNull { it.involves(ally) && it.involves(enemy) && it.sideOf(ally) != it.sideOf(enemy) } ?: return false
        return sim.joinWar(tag, war, war.sideOf(ally) == 0)
    }

    override fun provinceOfState(state: Int): Int? {
        val g = warSim()?.world?.graph ?: return model.provincesOfState(state).firstOrNull()
        val provs = model.provincesOfState(state).filter { g.isLand(it) }
        return provs.maxByOrNull { model.victoryPoints(it) } ?: provs.firstOrNull()
    }

    override fun capitalProvince(tag: String): Int? = model.capitalProvince(tag)

    override fun transferDivisionsIn(states: Collection<Int>, from: String, to: String): Int {
        val w = warSim()?.world ?: return 0
        val set = states.toHashSet()
        var n = 0
        for (d in w.divisionsOf(from)) if (model.stateOf(d.province) in set) { d.owner = to; n++ }
        if (n > 0) { w.version++; warSim()?.let { it.orders.bump() } }
        return n
    }

    override fun hasTemplate(tag: String, name: String): Boolean = warSim()?.world?.oob(tag)?.template(name) != null

    override fun transferFraction(from: String, to: String, fraction: Double): Int {
        val w = warSim()?.world ?: return 0
        val mine = w.divisionsOf(from)
        val n = Math.round(mine.size * fraction.coerceIn(0.0, 1.0)).toInt()
        // the divisions that stand nearest to the border of the receiver are not known here: a fixed shuffled order picks them
        for (d in mine.shuffled(java.util.Random(from.hashCode().toLong() xor to.hashCode().toLong())).take(n)) d.owner = to
        if (n > 0) { w.version++; warSim()?.orders?.bump() }
        return n
    }

    override fun disband(tag: String, count: Int, state: Int?): Int {
        val w = warSim()?.world ?: return 0
        var n = 0
        for (d in w.divisionsOf(tag).filter { state == null || model.stateOf(it.province) == state }) { if (n >= count) break; w.remove(d); n++ }
        return n
    }

    private val stateNeighbourCache = HashMap<Int, List<Int>>()
    override fun stateNeighbours(state: Int): List<Int> = stateNeighbourCache.getOrPut(state) {
        val g = warSim()?.world?.graph ?: return emptyList()
        val out = LinkedHashSet<Int>()
        for (p in model.provincesOfState(state)) for (n in g.landNeighbours(p)) { val st = model.stateOf(n); if (st != 0 && st != state) out.add(st) }
        out.toList()
    }

    override fun setStateController(state: Int, tag: String) {
        for (p in model.provincesOfState(state)) model.setController(p, tag)
        warSim()?.let { it.onControlRefresh(state) }
    }

    private var liveStamp = -1
    private var live: Set<String> = emptySet()

    override fun economy(): EconomySim? = eco()

    override fun declareWar(attacker: String, defender: String): Boolean = warSim()?.declareWar(attacker, defender) ?: false

    override fun annex(target: String, by: String, transferTroops: Boolean) {
        val sim = warSim()
        if (sim != null) sim.annexCountry(target, by, transferTroops)
        else for ((st, o) in model.stateOwner.entries.toList()) if (o == target) model.setStateOwner(st, by)
    }

    override fun atWar(tag: String): Boolean = warSim()?.wars?.isAtWar(tag) ?: false
    override fun atWarWith(a: String, b: String): Boolean = warSim()?.wars?.atWar(a, b) ?: false
    override fun enemies(tag: String): Set<String> = warSim()?.wars?.enemiesOf(tag) ?: emptySet()

    // owned and controlled states per country, rebuilt when the owners or controllers change (scripts ask for them in every trigger loop)
    private var ownedVer = -1
    private val ownedMap = HashMap<String, MutableList<Int>>()
    private var ctlOwnerVer = -1; private var ctlVer = -1
    private val ctlCache = HashMap<Int, String?>()
    private val controlledMap = HashMap<String, MutableList<Int>>()
    private var controlledBuilt = false

    @Synchronized
    override fun ownedStates(tag: String): List<Int> {
        if (ownedVer != model.ownerVersion) {
            ownedMap.clear()
            for ((st, o) in model.stateOwner) if (o != null) ownedMap.getOrPut(o) { ArrayList() }.add(st)
            ownedVer = model.ownerVersion
        }
        return ownedMap[tag] ?: emptyList()
    }

    override fun stateOwner(state: Int): String? = model.stateOwner[state]

    @Synchronized
    private fun checkControlCache() {
        if (ctlOwnerVer != model.ownerVersion || ctlVer != model.controlVersion) {
            ctlCache.clear(); controlledMap.clear(); controlledBuilt = false
            ctlOwnerVer = model.ownerVersion; ctlVer = model.controlVersion
        }
    }

    @Synchronized
    override fun stateController(state: Int): String? {
        checkControlCache()
        if (ctlCache.containsKey(state)) return ctlCache[state]
        val provs = model.provincesOfState(state)
        var best: String? = null
        if (provs.isEmpty()) best = model.stateOwner[state]
        else {
            var n = 0
            val counts = HashMap<String?, Int>()
            for (p in provs) { val c = model.controller(p) ?: model.stateOwner[state]; counts.merge(c, 1, Int::plus) }
            for ((c, k) in counts) if (k > n) { n = k; best = c }
        }
        ctlCache[state] = best
        return best
    }

    @Synchronized
    override fun controlledStates(tag: String): List<Int> {
        checkControlCache()
        if (!controlledBuilt) {
            for (st in model.stateOwner.keys) stateController(st)?.let { controlledMap.getOrPut(it) { ArrayList() }.add(st) }
            controlledBuilt = true
        }
        return controlledMap[tag] ?: emptyList()
    }

    override fun transferState(state: Int, to: String) { model.setStateOwner(state, to) }
    override fun isAggressor(tag: String): Boolean = warSim()?.wars?.wars?.any { tag in it.attackers } ?: false

    private val neighbourCache = HashMap<String, Pair<Int, Set<String>>>()
    override fun neighbours(tag: String): Set<String> {
        val sim = warSim() ?: return emptySet()
        neighbourCache[tag]?.let { if (it.first == model.ownerVersion) return it.second }
        val out = LinkedHashSet<String>()
        val g = sim.world.graph
        for (p in sim.territory.ownedProvinces(tag)) for (n in g.landNeighbours(p)) sim.territory.owner(n)?.let { o -> if (o != tag) out.add(o) }
        neighbourCache[tag] = model.ownerVersion to out
        return out
    }

    override fun whitePeace(a: String, b: String): Boolean = warSim()?.whitePeace(a, b) ?: false
    override fun settlePeace(loser: String, winners: Collection<String>, transfers: Map<Int, String>) {
        val sim = warSim()
        if (sim != null) sim.settlePeace(loser, winners, transfers) else for ((st, o) in transfers) model.setStateOwner(st, o)
    }
    private val armyCache = HashMap<String, Triple<Long, Double, Map<String, Double>>>()
    private fun armyOf(tag: String): Triple<Long, Double, Map<String, Double>> {
        val sim = warSim() ?: return Triple(-1L, 0.0, emptyMap())
        val key = sim.hoursTotal / 24
        armyCache[tag]?.let { if (it.first == key) return it }
        var men = 0.0; val eq = HashMap<String, Double>()
        for (d in sim.world.divisionsOf(tag)) {
            // SIMPLIFIED (engine): the nominal manpower of the template; the engine strength of a division mixes lost men with missing equipment and
            // is only 0.4 to 0.6 for a wartime army, which kept the PC Barbarossa focus (has_army_manpower > 1.2M) out of reach
            men += sim.world.statsOf(d.template).manpower
            for ((a, n) in sim.world.needsOf(d.template)) eq.merge(a, n * d.strength, Double::plus)
        }
        return Triple(key, men, eq).also { armyCache[tag] = it }
    }
    override fun armyManpower(tag: String): Double = armyOf(tag).second
    override fun equipmentInArmies(tag: String, archetype: String): Double = armyOf(tag).third[archetype] ?: 0.0

    override fun divisionCount(tag: String): Int = warSim()?.world?.divisionsOf(tag)?.size ?: 0

    override fun capitulated(tag: String): Boolean = warSim()?.wars?.capitulated?.contains(tag) ?: false

    override fun liveCountries(): Set<String> {
        if (liveStamp != model.ownerVersion) { liveStamp = model.ownerVersion; live = model.stateOwner.values.filterNotNull().toSet() }
        return live
    }
}
