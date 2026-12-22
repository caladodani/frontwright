package io.cwmobile.flow

import com.badlogic.gdx.utils.Json
import com.badlogic.gdx.utils.JsonValue
import io.cwmobile.military.War
import io.cwmobile.military.WarBook

/**
 * One monthly sample of the player's country for the ledger graphs. Engine feature: the PC game keeps no such history in its
 * ledger; the numbers come from the engine's own simulation.
 */
class LedgerSample(
    val epochDay: Long, val divisions: Int, val manpower: Long, val civ: Int, val mil: Int, val dock: Int,
    val states: Int, val casualties: Double, val techs: Int, val atWar: Boolean,
)

/** Monthly samples of the player's country, oldest first, at most [capacity] (30 years). */
class LedgerHistory(val capacity: Int = 360) {
    val samples = ArrayList<LedgerSample>()
    var version = 0; private set

    /** Take [s] when it is the first sample or at least 28 days after the last one. Returns true when it was stored. */
    fun offer(s: LedgerSample): Boolean {
        val last = samples.lastOrNull()
        if (last != null && s.epochDay - last.epochDay < MIN_GAP_DAYS) {
            // a loaded older game: a sample from before the last one means the history belongs to another timeline
            if (s.epochDay < last.epochDay) { samples.removeAll { it.epochDay >= s.epochDay }; samples.add(s); version++; return true }
            return false
        }
        samples.add(s)
        while (samples.size > capacity) samples.removeAt(0)
        version++
        return true
    }

    fun clear() { samples.clear(); version++ }
    fun restore(list: List<LedgerSample>) { samples.clear(); samples.addAll(list.takeLast(capacity)); version++ }

    companion object { const val MIN_GAP_DAYS = 28L }
}

/** A war that ran (or runs) in the world. [result] is "running", "attackers won", "defenders won" or "white peace". */
class WarRecord(
    val id: Int, val startDay: Long, var endDay: Long, val attackers: LinkedHashSet<String>, val defenders: LinkedHashSet<String>, var result: String,
) {
    val running get() = endDay < 0
    fun involves(tag: String) = tag in attackers || tag in defenders
    fun sideOf(tag: String) = if (tag in attackers) 0 else if (tag in defenders) 1 else -1
}

/**
 * History of wars for the ledger, kept by polling the [WarBook] once a day: a war that left the book has ended, and the side whose
 * countries all capitulated lost it. SIMPLIFIED: the PC has war results and scores per war; this engine only knows who capitulated.
 */
class WarHistory {
    val records = ArrayList<WarRecord>()
    var version = 0; private set

    fun poll(book: WarBook, epochDay: Long) {
        val live = HashMap<Int, War>()
        for (w in book.wars) live[w.id] = w
        for (w in book.wars) {
            val r = records.firstOrNull { it.id == w.id && it.running && it.startDay == w.startDay }
            if (r == null) {
                records.add(WarRecord(w.id, w.startDay, -1L, LinkedHashSet(w.attackers), LinkedHashSet(w.defenders), "running")); version++
            } else {
                // countries that joined later (and the ones that left by capitulating stay listed)
                if (r.attackers.addAll(w.attackers) or r.defenders.addAll(w.defenders)) version++
            }
        }
        for (r in records) {
            if (!r.running) continue
            val w = live[r.id]
            if (w != null && w.startDay == r.startDay) continue
            r.endDay = epochDay
            val aLost = r.attackers.all { it in book.capitulated }
            val dLost = r.defenders.all { it in book.capitulated }
            r.result = if (dLost && !aLost) "attackers won" else if (aLost && !dLost) "defenders won" else "white peace"
            version++
        }
    }

    fun clear() { records.clear(); version++ }
    fun restore(list: List<WarRecord>) { records.clear(); records.addAll(list); version++ }

    /** "won", "lost", "white peace" or "running" for [tag]; null when [tag] was not in the war. */
    fun outcomeFor(r: WarRecord, tag: String): String? {
        val s = r.sideOf(tag)
        if (s < 0) return null
        return when (r.result) {
            "running" -> "running"
            "attackers won" -> if (s == 0) "won" else "lost"
            "defenders won" -> if (s == 1) "won" else "lost"
            else -> "white peace"
        }
    }
}

/** What the game-end screens have shown already (so they appear once, and "keep playing" is remembered). */
class EndState {
    var defeatShown = false
    var victoryShown = false
    var conquestShown = false
    /** The player capitulated and chose to go on watching/playing the capitulated country. */
    var defeatContinued = false
    fun reset() { defeatShown = false; victoryShown = false; conquestShown = false; defeatContinued = false }
}

/**
 * Everything of the game-flow track that has to survive a save: message log, ledger history, war history and the game-end flags.
 * [toSave] / [restore] go through [FlowSave]; old saves without it leave the state empty.
 */
class FlowState {
    val log = MessageLog()
    val history = LedgerHistory()
    val wars = WarHistory()
    val end = EndState()

    fun reset() { log.clear(); history.clear(); wars.clear(); end.reset() }

    fun toSave() = FlowSave(
        log.entries.map { LogSave(it.epochDay, it.kind.code, it.text, it.panel, it.count) },
        history.samples.toList(),
        wars.records.map { WarRecordSave(it.id, it.startDay, it.endDay, it.attackers.toList(), it.defenders.toList(), it.result) },
        end.defeatShown, end.victoryShown, end.conquestShown, end.defeatContinued,
    )

    fun restore(s: FlowSave?) {
        reset()
        if (s == null) return
        log.restore(s.log.map { LogEntry(it.day, MsgKind.fromCode(it.kind), it.text, it.panel, it.count) })
        history.restore(s.history)
        wars.restore(s.wars.map { WarRecord(it.id, it.start, it.end, LinkedHashSet(it.attackers), LinkedHashSet(it.defenders), it.result) })
        end.defeatShown = s.defeatShown; end.victoryShown = s.victoryShown; end.conquestShown = s.conquestShown; end.defeatContinued = s.defeatContinued
    }
}

class LogSave(val day: Long, val kind: String, val text: String, val panel: String?, val count: Int)
class WarRecordSave(val id: Int, val start: Long, val end: Long, val attackers: List<String>, val defenders: List<String>, val result: String)

/** The persisted form of [FlowState] (a "flow" object in the save file). */
class FlowSave(
    val log: List<LogSave>, val history: List<LedgerSample>, val wars: List<WarRecordSave>,
    val defeatShown: Boolean, val victoryShown: Boolean, val conquestShown: Boolean, val defeatContinued: Boolean,
) {
    fun write(w: Json) {
        w.writeObjectStart("flow")
        w.writeArrayStart("log")
        for (e in log) { w.writeObjectStart(); w.writeValue("d", e.day); w.writeValue("k", e.kind); w.writeValue("t", e.text); w.writeValue("p", e.panel); w.writeValue("n", e.count); w.writeObjectEnd() }
        w.writeArrayEnd()
        w.writeArrayStart("history")
        for (s in history) {
            w.writeObjectStart()
            w.writeValue("d", s.epochDay); w.writeValue("div", s.divisions); w.writeValue("mp", s.manpower); w.writeValue("civ", s.civ); w.writeValue("mil", s.mil); w.writeValue("dock", s.dock)
            w.writeValue("st", s.states); w.writeValue("cas", s.casualties); w.writeValue("tech", s.techs); w.writeValue("war", s.atWar)
            w.writeObjectEnd()
        }
        w.writeArrayEnd()
        w.writeArrayStart("wars")
        for (r in wars) {
            w.writeObjectStart()
            w.writeValue("id", r.id); w.writeValue("s", r.start); w.writeValue("e", r.end); w.writeValue("res", r.result)
            w.writeArrayStart("a"); for (t in r.attackers) w.writeValue(t); w.writeArrayEnd()
            w.writeArrayStart("d"); for (t in r.defenders) w.writeValue(t); w.writeArrayEnd()
            w.writeObjectEnd()
        }
        w.writeArrayEnd()
        w.writeValue("defeatShown", defeatShown); w.writeValue("victoryShown", victoryShown); w.writeValue("conquestShown", conquestShown); w.writeValue("defeatContinued", defeatContinued)
        w.writeObjectEnd()
    }

    companion object {
        private fun strings(v: JsonValue?): List<String> = v?.map { it.asString() } ?: emptyList()

        /** Reads one entry at a time: a damaged entry is skipped instead of losing the whole log. */
        fun read(m: JsonValue): FlowSave {
            val log = ArrayList<LogSave>()
            m.get("log")?.forEach { e -> try { log.add(LogSave(e.getLong("d", 0L), e.getString("k", "system"), e.getString("t"), e.getString("p", null), e.getInt("n", 1))) } catch (_: Exception) { } }
            val hist = ArrayList<LedgerSample>()
            m.get("history")?.forEach { s ->
                try { hist.add(LedgerSample(s.getLong("d"), s.getInt("div", 0), s.getLong("mp", 0L), s.getInt("civ", 0), s.getInt("mil", 0), s.getInt("dock", 0), s.getInt("st", 0), s.getDouble("cas", 0.0), s.getInt("tech", 0), s.getBoolean("war", false))) } catch (_: Exception) { }
            }
            val wars = ArrayList<WarRecordSave>()
            m.get("wars")?.forEach { r -> try { wars.add(WarRecordSave(r.getInt("id"), r.getLong("s", 0L), r.getLong("e", -1L), strings(r.get("a")), strings(r.get("d")), r.getString("res", "white peace"))) } catch (_: Exception) { } }
            return FlowSave(log, hist, wars, m.getBoolean("defeatShown", false), m.getBoolean("victoryShown", false), m.getBoolean("conquestShown", false), m.getBoolean("defeatContinued", false))
        }
    }
}
