package io.cwmobile.flow

/**
 * Message log: every toast and news line of the running game with its date, so a message that faded away can be read again.
 *
 * Original engine feature (the PC game has a message settings screen and on-map reports, not a plain history list). The kind of a
 * line is guessed from its text ([MsgKind.classify]) because the engine's many message sources only hand over a string.
 * Pure logic, no I/O; saved in [FlowSave].
 */
enum class MsgKind(val code: String, val title: String) {
    WAR("war", "War"), DIPLOMACY("diplomacy", "Diplomacy"), EVENT("event", "Events"), ECONOMY("economy", "Economy"),
    POLITICS("politics", "Politics"), SYSTEM("system", "System");

    companion object {
        fun fromCode(c: String?): MsgKind = values().firstOrNull { it.code == c } ?: SYSTEM

        /** Keyword classification of a message line. SIMPLIFIED: it only looks at the English engine texts and a few game words. */
        fun classify(text: String): MsgKind {
            val t = text.lowercase()
            return when {
                listOf("battle", "capitulat", "retreat", "taken by", "declared war", "war on", "at war", "division", "peace", "attack", "conquer", "surrender").any { t.contains(it) } -> WAR
                listOf("faction", "alliance", "pact", "truce", "guarantee", "volunteer", "puppet", "embargo", "relations", "diplomat", "call to arms", "offer").any { t.contains(it) } -> DIPLOMACY
                listOf("focus", "stability", "war support", "law", "advisor", "election", "government", "party", "political").any { t.contains(it) } -> POLITICS
                listOf("factory", "factories", "production", "research", "tech", "construction", "trade", "manpower", "equipment", "resource", "deployed", "training").any { t.contains(it) } -> ECONOMY
                listOf("event", "decision").any { t.contains(it) } -> EVENT
                else -> SYSTEM
            }
        }
    }
}

/** One line of the log: [epochDay] is the game date, [panel] the panel a tap on the line may open (null = none). */
class LogEntry(val epochDay: Long, val kind: MsgKind, val text: String, val panel: String? = null, var count: Int = 1)

class MessageLog(val capacity: Int = 300) {
    private val items = ArrayList<LogEntry>()
    /** Entries added since the log was last read (the badge on the top bar). */
    var unread = 0
        private set
    /** Bumped on every change so a window knows when to rebuild. */
    var version = 0
        private set

    val entries: List<LogEntry> get() = items

    /**
     * Add a line. The same text again on the same day only raises the count of the last entry (a message the sim repeats every
     * hour does not flood the log). Blank text is ignored. The oldest lines go when [capacity] is exceeded.
     */
    fun add(epochDay: Long, text: String, kind: MsgKind = MsgKind.classify(text), panel: String? = null) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val last = items.lastOrNull()
        if (last != null && last.epochDay == epochDay && last.text == clean) { last.count++; version++; return }
        items.add(LogEntry(epochDay, kind, clean, panel))
        while (items.size > capacity) items.removeAt(0)
        unread++
        version++
    }

    fun markRead() { if (unread != 0) { unread = 0; version++ } }

    fun clear() { items.clear(); unread = 0; version++ }

    /** Newest first, optionally only one [kind]. */
    fun newestFirst(kind: MsgKind? = null): List<LogEntry> = items.asReversed().filter { kind == null || it.kind == kind }

    fun restore(list: List<LogEntry>) {
        items.clear(); items.addAll(list.takeLast(capacity)); unread = 0; version++
    }
}
