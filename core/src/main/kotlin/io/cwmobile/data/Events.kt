package io.cwmobile.data

import io.cwmobile.script.Block

class EventOption(val name: String?, val raw: Block? = null)

class EventDef(
    val id: String,
    val type: String,
    val title: String?,
    val desc: String?,
    val picture: String?,
    val options: List<EventOption>,
    val hidden: Boolean,
    /** Event `trigger` block (null when absent): evaluated by [Events.startEvents] against the player country. */
    val trigger: Block? = null,
    val triggeredOnly: Boolean = false,
    val fireOnlyOnce: Boolean = false,
    /** The whole event block (immediate, options with their effects, mean_time_to_happen) for the effect interpreter. */
    val raw: Block? = null,
)

/** The events folder, parsed lazily. Only presentation fields are read; effects are never executed. */
object Events {
    private val TYPES = setOf("country_event", "news_event", "state_event", "unit_leader_event", "operative_leader_event")

    /** `title = key`, or `title = { text = key trigger = ... }` -> first key. */
    private fun firstText(b: Block, key: String, inner: String = "text"): String? {
        for (n in b.entries) {
            if (n.key != key) continue
            val v = n.value
            if (v is Block) { v.blocks(key).firstOrNull(); v.string(inner)?.let { return it }; v.entries.firstNotNullOfOrNull { (it.value as? Block)?.string(inner) }?.let { return it } }
            else scalarText(n)?.let { return it }
        }
        return null
    }

    fun load(root: DataRoot): Map<String, EventDef> {
        val out = LinkedHashMap<String, EventDef>()
        for (f in root.listFiles("events", "txt")) {
            val doc = try { root.parse(f).root } catch (_: Throwable) { continue }
            for (n in doc.entries) {
                val t = n.key ?: continue
                if (t !in TYPES) continue
                val b = n.block ?: continue
                val id = b.string("id") ?: continue
                out[id] = EventDef(
                    id, t, firstText(b, "title"), firstText(b, "desc"), firstText(b, "picture", "picture"),
                    b.blocks("option").map { EventOption(it.string("name"), it) }, b.bool("hidden") ?: false,
                    b.block("trigger"), b.bool("is_triggered_only") ?: false, b.bool("fire_only_once") ?: false, b,
                )
            }
        }
        return out
    }

    /**
     * Events plausible at game start for [tag]. Walks `on_startup` effects and the dated history blocks, following the scope
     * the way the game does: a block scoped to another country tag is skipped, `if` limits are evaluated for the player
     * (a false limit takes the else branch), `every_country`/`random_country` limits must not be false for the player, and
     * `every_other_country` style scopes are skipped. Finally an event's own `trigger` must not evaluate false for the
     * player; unknown triggers are kept. `is_triggered_only` and `fire_only_once` do not exclude an event at start (nothing
     * has fired yet), but hidden events and events that do not exist are dropped by the caller.
     */
    fun startEvents(root: DataRoot, data: GameData, tag: String, date: GameDate): List<String> {
        val ids = LinkedHashSet<String>()
        val ctx = io.cwmobile.game.TriggerCtx(data, tag, date)
        val ALL = setOf("every_country", "random_country", "every_country_with_original_tag")
        val OTHER = setOf("every_other_country", "random_other_country", "every_neighbor_country", "random_neighbor_country", "every_enemy_country", "every_subject_country", "random_subject_country", "every_allied_country", "random_allied_country", "every_state", "random_state", "every_owned_state", "random_owned_state", "every_unit_leader", "random_unit_leader", "every_army_leader", "every_character", "random_character", "every_navy_leader", "random_navy_leader", "every_neighbor_state", "random_neighbor_state", "every_controlled_state", "random_controlled_state", "every_core_state", "random_core_state")
        fun limitOk(b: Block): Boolean = io.cwmobile.game.TriggerEval.evalBlock(b.block("limit"), ctx) != io.cwmobile.game.Tri.FALSE
        fun addEvent(id: String?) { if (id != null) ids.add(id) }
        fun scan(b: Block) {
            for (n in b.entries) {
                val k = n.key ?: continue
                val v = n.value
                if (k in TYPES) {
                    if (v is Block) addEvent(v.string("id") ?: v.items().firstOrNull()) else scalarText(n)?.let { addEvent(it) }
                    continue
                }
                if (v !is Block) continue
                when {
                    k == "limit" || k == "ai_will_do" || k == "trigger" -> {}
                    k.equals("if", true) -> {
                        if (limitOk(v)) scan(Block(v.entries.filter { !it.key.equals("else", true) && !it.key.equals("else_if", true) && it.key != "limit" }))
                        else v.entries.firstOrNull { it.key.equals("else", true) }?.block?.let { scan(it) }
                    }
                    k.equals("else", true) || k.equals("else_if", true) -> {}
                    k in ALL -> if (limitOk(v)) scan(v)
                    k in OTHER -> {}
                    k.length == 3 && k.all { it.isUpperCase() || it.isDigit() } && (data.tags.containsKey(k) || data.countries.containsKey(k)) -> if (k == tag) scan(v)
                    k.all { it.isDigit() } -> {}
                    else -> scan(v)
                }
            }
        }
        for (f in root.listFiles("common/on_actions", "txt")) {
            val doc = try { root.parse(f).root } catch (_: Throwable) { continue }
            for (oa in doc.block("on_actions")?.blocks("on_startup") ?: doc.blocks("on_startup")) scan(oa)
        }
        data.countryStart(tag, date)?.let { s ->
            for (n in s.raw.entries) {
                val d = GameDate.parse(n.key)
                if (d != null && d > date) continue
                val v = n.value as? Block ?: continue
                if (n.key in TYPES) { addEvent(v.string("id") ?: v.items().firstOrNull()) } else scan(v)
            }
        }
        // event-level filter: the event's own trigger evaluated for the player country
        return ids.filter { id ->
            val e = data.events[id] ?: return@filter true
            io.cwmobile.game.TriggerEval.evalBlock(e.trigger, ctx) != io.cwmobile.game.Tri.FALSE
        }
    }
}
