package io.cwmobile.fx

import com.badlogic.gdx.utils.JsonValue
import io.cwmobile.data.CountryStart
import io.cwmobile.data.GameData
import io.cwmobile.data.GameDate
import io.cwmobile.script.Block

/** One role of a character: a `country_leader`, `advisor`, `corps_commander`, `field_marshal`, `navy_leader`, `operative` or `scientist` block. */
class CharRole(val kind: String, val ideology: String?, val traits: MutableList<String>, val slot: String? = null, val expire: String? = null, val stats: MutableMap<String, Int> = HashMap()) {
    fun copy() = CharRole(kind, ideology, ArrayList(traits), slot, expire, HashMap(stats))
}

/** The character of common/characters (or one made by `create_*` effects): static data plus the roles it has at the start. */
class CharDef(val id: String, val home: String, val nameKey: String, val roles: List<CharRole>, val raw: Block?)

/** What changed on a character in game. */
class CharState(val id: String) {
    var owner: String? = null
    /** Recruited characters belong to the country; others are only data. */
    var recruited = false
    var retired = false
    var dead = false
    /** Roles that exist now, keyed by kind (+ ":" + ideology for leaders). */
    val roles = LinkedHashMap<String, CharRole>()
    val flags = LinkedHashSet<String>()
    var name: String? = null
    var portrait: String? = null
    var skillAdd = 0
    val statAdd = HashMap<String, Int>()
    /** Traits added/removed by `add_trait` / `remove_trait` outside a role (applies to every role). */
    val extraTraits = ArrayList<String>()
    val removedTraits = HashSet<String>()
}

/**
 * Characters for the script: recruitment and nationality, roles (leader, advisor, commanders), traits, flags, retirement. The data comes
 * from the user's `common/characters`; the country's start recruits come from `recruit_character` in its history. Land commanders also exist
 * in [io.cwmobile.military.LandSystems]; this layer is what scripts see (the war code reads skills from its own copy, the two are only linked
 * by `recruit_character` and `retire_character`).
 *
 * SIMPLIFICATIONS (not the PC rules): the country leader is the promoted character if one was promoted, else the first recruited, not retired
 * character that has a `country_leader` role of the ruling party's ideology; there is no unit-leader assignment, no skill/XP growth for
 * scripted characters (the skill effects keep a counter only); generated characters (`create_*`) get ids `GEN_<tag>_<n>`.
 */
class Characters(private val fx: FxWorld) : Persist {
    override val key = "chars"
    private val data: GameData get() = fx.data

    private val defs: Map<String, CharDef> by lazy { load() }
    private val states = java.util.concurrent.ConcurrentHashMap<String, CharState>()
    private val byOwner = java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()
    /** Country -> promoted leader character. */
    val promoted = HashMap<String, String>()
    private var nextGen = 1
    /** Countries whose start recruits were applied (a save keeps the list so that a restored retirement is not undone). */
    private val inited = HashSet<String>()
    private val generated = HashMap<String, CharDef>()

    private fun parseRole(kind: String, b: Block): CharRole {
        val stats = HashMap<String, Int>()
        for (st in STATS) b.int(st)?.let { stats[st] = it }
        return CharRole(kind, b.string("ideology"), ArrayList(b.block("traits")?.items() ?: emptyList()), b.string("slot"), b.string("expire"), stats)
    }

    private fun load(): Map<String, CharDef> {
        val out = HashMap<String, CharDef>()
        for (f in data.root.listFiles("common/characters", "txt")) {
            val chars = try { data.root.parse(f).root.block("characters") } catch (_: Throwable) { null } ?: continue
            val home = f.name.removeSuffix(".txt")
            for (c in chars.keyed()) {
                val cb = c.block ?: continue
                val roles = ArrayList<CharRole>()
                for (k in ROLE_KEYS) for (rb in cb.blocks(k)) roles.add(parseRole(k, rb))
                out[c.key!!] = CharDef(c.key!!, home, cb.string("name") ?: c.key!!, roles, cb)
            }
        }
        return out
    }

    fun def(id: String): CharDef? = defs[id] ?: generated[id]
    fun has(id: String): Boolean = def(id) != null
    fun displayName(id: String): String = states[id]?.name ?: def(id)?.nameKey?.let { data.localisation.display(it) } ?: id

    fun state(id: String): CharState = states.getOrPut(id) {
        val st = CharState(id)
        def(id)?.let { d -> for (r in d.roles) st.roles[roleKey(r.kind, r.ideology)] = r.copy() }
        st
    }
    fun peek(id: String): CharState? = states[id]

    private fun roleKey(kind: String, ideology: String?) = if (ideology != null && kind == "country_leader") "$kind:$ideology" else kind

    fun ownerOf(id: String): String? = states[id]?.owner

    // ------------------------------------------------------------------ recruitment at the start

    /** Called when the country state is built: its `recruit_character` lines of the history up to the scenario date. */
    fun initFor(tag: String, start: CountryStart?, date: GameDate) {
        synchronized(inited) { if (!inited.add(tag)) return }
        if (start == null) return
        try { for (id in io.cwmobile.military.CommanderDefs.recruited(start, date)) recruit(tag, id) } catch (_: Throwable) { }
    }

    fun recruit(tag: String, id: String): Boolean {
        if (def(id) == null) return false
        val st = state(id)
        if (st.recruited && st.owner == tag && !st.retired) return false
        st.recruited = true; st.retired = false; st.dead = false
        setOwner(st, tag)
        fx.changed()
        return true
    }

    private fun setOwner(st: CharState, tag: String) {
        st.owner?.let { byOwner[it]?.remove(st.id) }
        st.owner = tag
        byOwner.getOrPut(tag) { java.util.Collections.synchronizedSet(LinkedHashSet()) }.add(st.id)
    }

    fun setNationality(id: String, tag: String) { if (def(id) == null) return; val st = state(id); setOwner(st, tag); st.recruited = true; fx.changed() }

    /** Characters that belong to [tag] now (recruited and not retired or dead). */
    fun of(tag: String, includeRetired: Boolean = false): List<CharState> =
        (byOwner[tag]?.let { synchronized(it) { it.toList() } } ?: emptyList()).mapNotNull { states[it] }.filter { it.recruited && !it.dead && (includeRetired || !it.retired) }

    fun hasCharacter(tag: String, id: String): Boolean { val st = states[id] ?: return false; return st.owner == tag && st.recruited && !st.dead && !st.retired }

    // ------------------------------------------------------------------ roles and traits

    fun rolesOf(id: String): Collection<CharRole> = states[id]?.takeIf { !it.retired && !it.dead }?.roles?.values ?: emptyList()

    fun hasRole(id: String, kind: String): Boolean = rolesOf(id).any { it.kind == kind }

    /** `army_leader` = corps commander or field marshal, `unit_leader` = army or navy leader. */
    fun isRole(id: String, what: String): Boolean = when (what) {
        "army_leader" -> hasRole(id, "corps_commander") || hasRole(id, "field_marshal")
        "navy_leader" -> hasRole(id, "navy_leader")
        "unit_leader" -> hasRole(id, "corps_commander") || hasRole(id, "field_marshal") || hasRole(id, "navy_leader")
        else -> hasRole(id, what)
    }

    fun traitsOf(id: String): List<String> {
        val st = states[id] ?: return def(id)?.roles?.flatMap { it.traits } ?: emptyList()
        return (st.roles.values.flatMap { it.traits } + st.extraTraits).filter { it !in st.removedTraits }
    }

    fun addTrait(id: String, trait: String, kind: String? = null) {
        val st = state(id)
        st.removedTraits.remove(trait)
        val role = st.roles.values.firstOrNull { kind == null || it.kind == kind || (kind == "army_leader" && (it.kind == "corps_commander" || it.kind == "field_marshal")) }
        if (role != null) { if (trait !in role.traits) role.traits.add(trait) } else if (trait !in st.extraTraits) st.extraTraits.add(trait)
        fx.changed()
    }

    fun removeTrait(id: String, trait: String) {
        val st = state(id)
        for (r in st.roles.values) r.traits.remove(trait)
        st.extraTraits.remove(trait)
        fx.changed()
    }

    fun addRole(id: String, role: CharRole) {
        val st = state(id)
        st.roles[roleKey(role.kind, role.ideology)] = role
        fx.changed()
    }

    fun removeRole(id: String, kind: String, ideology: String? = null) {
        val st = state(id)
        st.roles.keys.filter { it == roleKey(kind, ideology) || (ideology == null && (it == kind || it.startsWith("$kind:"))) }.forEach { st.roles.remove(it) }
        fx.changed()
    }

    fun retire(id: String) { val st = state(id); st.retired = true; promoted.entries.removeAll { it.value == id }; fx.changed() }
    fun kill(id: String) { val st = state(id); st.dead = true; st.retired = true; promoted.entries.removeAll { it.value == id }; fx.changed() }

    /** A skill of the character: the highest of its roles (the `skill` also grows with `add_skill_level`). */
    fun statOf(id: String, stat: String): Double {
        val st = states[id] ?: return def(id)?.roles?.maxOfOrNull { it.stats[stat] ?: 0 }?.toDouble() ?: 0.0
        val base = st.roles.values.maxOfOrNull { it.stats[stat] ?: 0 } ?: 0
        return (base + (if (stat == "skill") st.skillAdd else st.statAdd[stat] ?: 0)).toDouble()
    }

    fun addStat(id: String, stat: String, n: Int) { val st = state(id); if (stat == "skill") st.skillAdd += n else st.statAdd.merge(stat, n, Int::plus); fx.changed() }

    fun setFlag(id: String, flag: String) { if (state(id).flags.add(flag)) fx.changed() }
    fun clearFlag(id: String, flag: String) { if (state(id).flags.remove(flag)) fx.changed() }
    fun hasFlag(id: String, flag: String) = states[id]?.flags?.contains(flag) == true

    // ------------------------------------------------------------------ the country leader

    /** The ruling ideology group ids of [tag] (`fascism` -> its subtypes) the leader role must match. */
    private fun rulingIdeologies(tag: String): Set<String> {
        val p = fx.dip.ruling(tag) ?: return emptySet()
        val ideo = data.ideologies.firstOrNull { it.id == p || p in it.subtypes }
        return if (ideo != null) HashSet<String>(ideo.subtypes).also { it.add(ideo.id); it.add(p) } else setOf(p)
    }

    /** The ideology ids that belong to the ideology group [group] (the group itself and its subtypes). */
    fun ideologyIds(group: String): Set<String> {
        val ideo = data.ideologies.firstOrNull { it.id == group || group in it.subtypes }
        return if (ideo != null) HashSet<String>(ideo.subtypes).also { it.add(ideo.id); it.add(group) } else setOf(group)
    }

    fun leaderRole(id: String, tag: String): CharRole? {
        val ideos = rulingIdeologies(tag)
        return rolesOf(id).firstOrNull { it.kind == "country_leader" && it.ideology in ideos }
    }

    /** The current country leader of [tag] (see the class comment for the rule). */
    fun leaderOf(tag: String): CharState? {
        promoted[tag]?.let { id -> val st = states[id]; if (st != null && st.owner == tag && !st.retired && leaderRole(id, tag) != null) return st }
        return of(tag).firstOrNull { leaderRole(it.id, tag) != null }
    }

    fun promote(tag: String, id: String): Boolean {
        val st = states[id] ?: return false
        if (st.owner != tag) setOwner(st, tag)
        st.recruited = true
        promoted[tag] = id
        fx.changed()
        return true
    }

    /** `promote_leader = yes` in a country scope: the country's best leader of the ruling ideology takes over. */
    fun promoteBest(tag: String): Boolean {
        val ideos = rulingIdeologies(tag)
        val c = of(tag).lastOrNull { st -> st.roles.values.any { it.kind == "country_leader" && it.ideology in ideos } } ?: return false
        promoted[tag] = c.id; fx.changed(); return true
    }

    fun hasCountryLeader(tag: String, id: String?, ideology: String?, rulingOnly: Boolean): Boolean {
        if (rulingOnly) {
            val l = leaderOf(tag) ?: return false
            if (id != null && l.id != id) return false
            if (ideology != null && leaderRole(l.id, tag)?.ideology != ideology) return false
            return true
        }
        return of(tag).any { st -> (id == null || st.id == id) && st.roles.values.any { it.kind == "country_leader" && (ideology == null || it.ideology == ideology) } }
    }

    // ------------------------------------------------------------------ generated characters

    fun generate(tag: String, name: String?, roles: List<CharRole>, nameKeyPrefix: String = "GEN"): String {
        val id = "${nameKeyPrefix}_${tag}_${nextGen++}"
        generated[id] = CharDef(id, tag, name ?: id, roles, null)
        val st = state(id)
        st.name = name
        st.recruited = true
        setOwner(st, tag)
        fx.changed()
        return id
    }

    // ------------------------------------------------------------------ save

    override fun reset() { states.clear(); byOwner.clear(); promoted.clear(); generated.clear(); nextGen = 1; synchronized(inited) { inited.clear() } }

    /** Only characters that differ from the start data are kept. */
    override fun save(): Any? {
        val list = ArrayList<Any?>()
        for (st in states.values) {
            val roles = st.roles.values.map { mapOf("k" to it.kind, "i" to it.ideology, "t" to it.traits, "s" to it.slot, "e" to it.expire, "st" to it.stats) }
            list.add(mapOf("id" to st.id, "o" to st.owner, "r" to st.recruited, "x" to st.retired, "d" to st.dead, "f" to st.flags.toList(), "n" to st.name, "sk" to st.skillAdd, "sa" to st.statAdd,
                "et" to st.extraTraits, "rt" to st.removedTraits.toList(), "roles" to roles, "gen" to (generated[st.id]?.let { mapOf("h" to it.home, "nk" to it.nameKey) })))
        }
        return mapOf("list" to list, "promoted" to promoted, "next" to nextGen, "inited" to synchronized(inited) { inited.toList() })
    }

    override fun load(v: JsonValue?) {
        reset()
        if (v == null) return
        nextGen = v.getInt("next", 1)
        synchronized(inited) { inited.addAll(Gen.strList(v.get("inited"))) }
        for ((t, id) in Gen.strMap(v.get("promoted"))) promoted[t] = id
        v.get("list")?.forEach { c ->
            val id = c.getString("id")
            c.get("gen")?.let { g -> generated[id] = CharDef(id, g.getString("h", ""), g.getString("nk", id), emptyList(), null) }
            val st = CharState(id)
            states[id] = st
            c.getString("o", null)?.let { setOwner(st, it) }
            st.recruited = c.getBoolean("r", false); st.retired = c.getBoolean("x", false); st.dead = c.getBoolean("d", false)
            st.flags.addAll(Gen.strList(c.get("f"))); st.name = c.getString("n", null); st.skillAdd = c.getInt("sk", 0); c.get("sa")?.forEach { st.statAdd[it.name] = it.asInt() }
            st.extraTraits.addAll(Gen.strList(c.get("et"))); st.removedTraits.addAll(Gen.strList(c.get("rt")))
            c.get("roles")?.forEach { r -> val role = CharRole(r.getString("k"), r.getString("i", null), ArrayList(Gen.strList(r.get("t"))), r.getString("s", null), r.getString("e", null), HashMap<String, Int>().also { m -> r.get("st")?.forEach { x -> m[x.name] = x.asInt() } }); st.roles[roleKey(role.kind, role.ideology)] = role }
        }
    }

    companion object {
        val STATS = listOf("skill", "attack_skill", "defense_skill", "planning_skill", "logistics_skill", "maneuvering_skill", "coordination_skill")
        val ROLE_KEYS = listOf("country_leader", "advisor", "corps_commander", "field_marshal", "navy_leader", "operative", "scientist")
    }
}
