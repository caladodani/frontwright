package io.cwmobile.military

import io.cwmobile.data.CountryStart
import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameDate
import io.cwmobile.script.Block

/** `common/unit_leader` skill tables: the modifier a commander of a type gets per skill level (1-based; index 0 is level 0 = nothing). */
class SkillTables(
    /** type (`corps_commander` / `field_marshal`) -> `offence` per attack skill level. */
    val offence: Map<String, List<Double>>,
    val defence: Map<String, List<Double>>,
    /** `planning_speed` / `max_planning` per planning skill level. */
    val planningSpeed: Map<String, List<Double>>,
    val maxPlanning: Map<String, List<Double>>,
    /** `supply_consumption_factor` per logistics skill level (negative = less). */
    val supply: Map<String, List<Double>>,
    /** Experience a commander needs to reach each overall level (`cost` of `00_skills.txt`), index 0 = level 1. */
    val levelCost: Map<String, List<Double>>,
) {
    private fun at(m: Map<String, List<Double>>, type: String, level: Int): Double {
        val l = m[type] ?: m["corps_commander"] ?: return 0.0
        if (level <= 0) return 0.0
        return l.getOrElse(level - 1) { l.lastOrNull() ?: 0.0 }
    }
    fun offence(type: String, attackSkill: Int) = at(offence, type, attackSkill)
    fun defence(type: String, defenseSkill: Int) = at(defence, type, defenseSkill)
    fun planningSpeed(type: String, planning: Int) = at(planningSpeed, type, planning)
    fun maxPlanning(type: String, planning: Int) = at(maxPlanning, type, planning)
    fun supply(type: String, logistics: Int) = at(supply, type, logistics)
    fun costOfLevel(type: String, level: Int): Double { val l = levelCost[type] ?: levelCost["corps_commander"] ?: return Double.MAX_VALUE; return l.getOrElse(level - 1) { Double.MAX_VALUE } }
    val maxLevel: Int get() = (levelCost["corps_commander"]?.size ?: 0)
}

/** A unit leader trait (the trait files of `common/unit_leader`): skill points and the numeric modifiers the engine can apply. */
class LeaderTrait(val id: String, val attack: Int, val defense: Int, val planning: Int, val logistics: Int, val mods: Map<String, Double>)

/** One land commander role of a character (`corps_commander = {...}` or `field_marshal = {...}`). */
class CharacterDef(
    val id: String, val tag: String, val nameKey: String, val role: String,
    val portraitLarge: String?, val portraitSmall: String?,
    val skill: Int, val attack: Int, val defense: Int, val planning: Int, val logistics: Int,
    val traits: List<String>, val visible: Block?, val legacyId: Int?,
)

/** All land commanders of the install and their skill data. */
class CommanderDefs(val skills: SkillTables, val traits: Map<String, LeaderTrait>, val characters: Map<String, CharacterDef>) {
    val byTag: Map<String, List<CharacterDef>> by lazy { characters.values.groupBy { it.tag } }

    companion object {
        private val FILES = listOf("attack" to "00_attack_skills.txt", "defense" to "00_defense_skills.txt", "planning" to "00_planning_skills.txt", "logistics" to "00_logistics_skills.txt", "skills" to "00_skills.txt")

        private fun levels(root: DataRoot, file: String, mod: (Block) -> Double?, keys: List<String>? = null): Map<String, List<Double>> {
            val out = HashMap<String, ArrayList<Double>>()
            val doc = try { root.parse("common/unit_leader/$file").root } catch (_: Throwable) { return out }
            val top = doc.entries.firstOrNull { it.block != null }?.block ?: return out
            for (n in top.keyed()) {
                if (n.key!!.toIntOrNull() == null) continue
                val b = n.block ?: continue
                val type = b.string("type") ?: continue
                if (type != "corps_commander" && type != "field_marshal") continue
                out.getOrPut(type) { ArrayList() }.add(mod(b) ?: 0.0)
            }
            return out
        }

        fun load(root: DataRoot): CommanderDefs {
            fun m(key: String) = { b: Block -> b.block("modifier")?.double(key) }
            val offence = levels(root, "00_attack_skills.txt", m("offence"))
            val defence = levels(root, "00_defense_skills.txt", m("defence"))
            val planSpeed = levels(root, "00_planning_skills.txt", m("planning_speed"))
            val maxPlan = levels(root, "00_planning_skills.txt", m("max_planning"))
            val supply = levels(root, "00_logistics_skills.txt", m("supply_consumption_factor"))
            val cost = levels(root, "00_skills.txt", { b -> b.double("cost") })
            val skills = SkillTables(offence, defence, planSpeed, maxPlan, supply, cost)
            val traits = LinkedHashMap<String, LeaderTrait>()
            for (f in root.listFiles("common/unit_leader", "txt")) {
                if (!f.name.contains("trait", true)) continue
                val doc = try { root.parse(f).root } catch (_: Throwable) { continue }
                val top = doc.block("leader_traits") ?: continue
                for (n in top.keyed()) {
                    val b = n.block ?: continue
                    val mods = LinkedHashMap<String, Double>()
                    for (k in listOf("modifier", "non_shared_modifier", "corps_commander_modifier", "field_marshal_modifier"))
                        b.block(k)?.keyed()?.forEach { e -> e.scalar?.asDouble()?.let { mods.merge(e.key!!, it, Double::plus) } }
                    traits[n.key!!] = LeaderTrait(n.key!!, b.int("attack_skill") ?: 0, b.int("defense_skill") ?: 0, b.int("planning_skill") ?: 0, b.int("logistics_skill") ?: 0, mods)
                }
            }
            val chars = LinkedHashMap<String, CharacterDef>()
            for (f in root.listFiles("common/characters", "txt")) {
                val doc = try { root.parse(f).root } catch (_: Throwable) { continue }
                val top = doc.block("characters") ?: continue
                for (n in top.keyed()) {
                    val b = n.block ?: continue
                    val role = if (b.has("corps_commander")) "corps_commander" else if (b.has("field_marshal")) "field_marshal" else continue
                    val r = b.block(role) ?: continue
                    val id = n.key!!
                    val tag = id.substringBefore('_').takeIf { it.length == 3 && it.all { c -> c.isUpperCase() || c.isDigit() } } ?: f.nameWithoutExtension
                    // a character may list several `army = { ... }` portrait blocks (one with `small`, another with `large`)
                    val pors = b.block("portraits")?.blocks("army") ?: emptyList()
                    chars[id] = CharacterDef(
                        id, tag, b.string("name") ?: id, role, pors.firstNotNullOfOrNull { it.string("large") }, pors.firstNotNullOfOrNull { it.string("small") },
                        r.int("skill") ?: 1, r.int("attack_skill") ?: 1, r.int("defense_skill") ?: 1, r.int("planning_skill") ?: 1, r.int("logistics_skill") ?: 1,
                        r.block("traits")?.items() ?: emptyList(), r.block("visible"), r.int("legacy_id"),
                    )
                }
            }
            return CommanderDefs(skills, traits, chars)
        }

        private val cache = HashMap<String, CommanderDefs>()
        fun loadCached(root: DataRoot): CommanderDefs = synchronized(cache) { cache.getOrPut(root.toString()) { load(root) } }

        /** `recruit_character` of the history (top level, DLC-only `if` blocks, dated blocks up to [date]). */
        fun recruited(start: CountryStart, date: GameDate): List<String> {
            val out = LinkedHashSet<String>()
            fun add(b: Block) {
                for (n in b.entries) {
                    when (n.key?.lowercase()) {
                        "recruit_character" -> n.scalar?.text?.let { out.add(it) }
                        "if" -> {
                            val ib = n.block ?: continue
                            if (OobLoader.limitHolds(ib.block("limit")) { true }) add(Block(ib.entries.filter { !it.key.equals("else", true) && !it.key.equals("else_if", true) && it.key != "limit" }))
                            else ib.entries.firstOrNull { it.key.equals("else", true) }?.block?.let { add(it) }
                        }
                    }
                }
            }
            add(start.raw)
            for ((d, b) in start.raw.entries.mapNotNull { e -> GameDate.parse(e.key)?.let { d -> e.block?.let { d to it } } }.sortedBy { it.first }) { if (d > date) break; add(b) }
            return out.toList()
        }
    }
}

/** A recruited commander with the state that changes in game. Skills start from the data and grow with level-ups. */
class Commander(val def: CharacterDef) {
    val id get() = def.id
    var attack = def.attack
    var defense = def.defense
    var planning = def.planning
    var logistics = def.logistics
    var level = def.skill
    var xp = 0.0
    /** True while the character is visible (its `visible` trigger holds); a hidden commander is not recruitable and cannot lead. */
    var visible = true
    /** Army id this commander leads (0 = none). */
    var army = 0
    /** Army group id this field marshal leads (0 = none). */
    var group = 0
    val role get() = def.role
}
