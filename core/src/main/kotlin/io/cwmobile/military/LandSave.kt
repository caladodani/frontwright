package io.cwmobile.military

/** A template the player or the AI created or changed. Slots are `unit,x,y`. */
class TemplateSave(val name: String, val namesGroup: String?, val regiments: List<String>, val regimentalSupport: List<String>, val support: List<String>)

class CommanderSave(val id: String, val level: Int, val xp: Double, val attack: Int, val defense: Int, val planning: Int, val logistics: Int, val army: Int, val group: Int = 0)

class LandCountrySave(
    val tag: String, val xp: Double, val earned: Double, val spent: Double,
    val grand: String?, val picks: List<Triple<String, String, Double>>,
    val templates: List<TemplateSave>, val deleted: List<String>,
    val commanders: List<CommanderSave>,
    /** Combat depth: the country's preferred tactic, equipment destroyed / returned to the stockpile in battle, the AI's chosen template and the day of its next redesign. */
    val preferredTactic: String? = null, val equipLost: Double = 0.0, val equipReturned: Double = 0.0, val aiTemplate: String? = null, val aiNext: Int = 0,
)

/** Per-division state the war save does not carry: experience, equipment mix, casualties, and the template when it was edited. */
class DivisionLandSave(val id: Int, val experience: Double, val loadout: List<String>, val casualties: Double, val hours: Int, val template: String?, val digIn: Double = 0.0)

/** Everything the land systems keep in a save; absent in older saves (then a game starts with the data's defaults). */
class LandSave(val countries: List<LandCountrySave>, val divisions: List<DivisionLandSave>)

private fun slotText(s: TemplateSlot) = "${s.unit},${s.x},${s.y}"
private fun slotOf(t: String): TemplateSlot? { val p = t.split(','); return if (p.size == 3) TemplateSlot(p[0], p[1].toIntOrNull() ?: return null, p[2].toIntOrNull() ?: return null) else null }

fun LandSystems.toSave(): LandSave {
    val cs = ArrayList<LandCountrySave>()
    for ((tag, lc) in countries) {
        val oob = world.oob(tag)
        val tpls = lc.customTemplates.mapNotNull { n -> oob?.template(n) }.map { t ->
            TemplateSave(t.name, t.namesGroup, t.regiments.map(::slotText), t.regimentalSupport.map(::slotText), t.support.map(::slotText))
        }
        // commanders the history recruits come back on their own; any other one (the `recruit_character` effect) must be saved with its id
        val fromHistory = startOf(tag)?.let { CommanderDefs.recruited(it, world.date).toSet() } ?: emptySet()
        cs.add(LandCountrySave(
            tag, lc.xp, lc.earned, lc.spent, lc.doctrine.grand, lc.doctrine.picks.map { (t, p) -> Triple(t, p.sub, p.mastery) },
            tpls, lc.deletedTemplates.toList(),
            lc.commanders.values.filter { it.id !in fromHistory || it.level != it.def.skill || it.xp > 0.0 || it.army != 0 || it.group != 0 || it.attack != it.def.attack || it.defense != it.def.defense || it.planning != it.def.planning || it.logistics != it.def.logistics }
                .map { CommanderSave(it.id, it.level, it.xp, it.attack, it.defense, it.planning, it.logistics, it.army, it.group) },
            lc.preferredTactic, lc.equipLost, lc.equipReturned, lc.aiTemplate, lc.aiNext,
        ))
    }
    val ds = ArrayList<DivisionLandSave>()
    for (d in world.divisions) {
        val edited = d.template !== d.startTemplate
        if (d.removed && !edited) continue
        val xpChanged = Math.abs(d.experience - d.experienceFactor.coerceIn(0.0, 1.0)) > 1e-9
        if (!xpChanged && d.loadout == null && !edited && d.casualties == 0.0 && d.combatHours == 0 && !d.created && d.digIn == 0.0) continue
        ds.add(DivisionLandSave(d.id, d.experience, d.loadout?.encode() ?: emptyList(), d.casualties, d.combatHours, if (edited) d.template.name else null, d.digIn))
    }
    return LandSave(cs, ds)
}

/** Put the saved designer changes back (call before the trained divisions are re-created: they look their template up by name). */
fun LandSystems.restoreTemplates(s: LandSave?) {
    if (s == null) return
    for (c in s.countries) {
        val oob = world.oob(c.tag) ?: world.ensureOob(c.tag)
        val lc = country(c.tag)
        oob.resetTemplates()
        lc.customTemplates.clear(); lc.deletedTemplates.clear()
        for (n in c.deleted) { oob.removeTemplate(n); lc.deletedTemplates.add(n) }
        for (t in c.templates) {
            val old = oob.template(t.name)
            oob.putTemplate(DivisionTemplate(
                t.name, t.regiments.mapNotNull(::slotOf), t.support.mapNotNull(::slotOf), t.namesGroup ?: old?.namesGroup, old?.isLocked ?: false, old?.overrideModel, old?.priority,
                t.regimentalSupport.mapNotNull(::slotOf),
            ))
            lc.customTemplates.add(t.name)
        }
    }
}

/** Put the experience, equipment, doctrine and commander state back (call after the war save, so the armies exist). */
fun LandSystems.restoreState(s: LandSave?) {
    if (s == null) return
    templateAi.clear()
    for (c in s.countries) {
        val lc = country(c.tag)
        lc.xp = c.xp; lc.earned = c.earned; lc.spent = c.spent
        lc.preferredTactic = c.preferredTactic; lc.equipLost = c.equipLost; lc.equipReturned = c.equipReturned; lc.aiTemplate = c.aiTemplate; lc.aiNext = c.aiNext
        lc.doctrine.clear()
        lc.doctrine.grand = c.grand
        for ((track, sub, mastery) in c.picks) lc.doctrine.picks[track] = DoctrinePick(sub, mastery)
        lc.doctrine.version++
        lc.signature = Long.MIN_VALUE
        loadCommanders(lc)
        for (cm in c.commanders) {
            val k = lc.commanders[cm.id] ?: commanders.characters[cm.id]?.let { def -> Commander(def).also { it.visible = triggerOk(lc.tag, def.visible); lc.commanders[cm.id] = it } } ?: continue
            k.level = cm.level; k.xp = cm.xp; k.attack = cm.attack; k.defense = cm.defense; k.planning = cm.planning; k.logistics = cm.logistics; k.army = cm.army; k.group = cm.group
        }
        refresh(lc)
    }
    val byId = HashMap<Int, Division>().also { m -> world.divisions.forEach { m[it.id] = it } }
    for (ds in s.divisions) {
        val d = byId[ds.id] ?: continue
        d.experience = ds.experience; d.casualties = ds.casualties; d.combatHours = ds.hours; d.digIn = ds.digIn
        if (ds.loadout.isNotEmpty()) d.loadout = Loadout.decode(ds.loadout)
        ds.template?.let { n -> world.oob(d.owner)?.template(n)?.let { d.template = it } }
        d.statsCache = null; d.statsKey = Long.MIN_VALUE
    }
    version++
}
