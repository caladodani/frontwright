package io.cwmobile.game

import com.badlogic.gdx.utils.Json
import com.badlogic.gdx.utils.JsonReader
import com.badlogic.gdx.utils.JsonValue
import com.badlogic.gdx.utils.JsonWriter
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** The kinds of save slot. Manual slots carry the player's own names, the others are written by the game. */
enum class SlotKind(val prefix: String, val title: String) {
    MANUAL("manual", "Saved game"), AUTO("auto", "Autosave"), QUICK("quick", "Quick save"), SESSION("session", "Last session");

    companion object {
        fun ofId(id: String): SlotKind = values().firstOrNull { id.startsWith(it.prefix + "_") || id == it.prefix } ?: MANUAL
    }
}

/**
 * What the browser shows of a save without reading the whole file (the sidecar `.meta` file). [ok] is false for a file that
 * is not a save any more (damaged); [savedAt] is epoch milliseconds, [playSeconds] real time played.
 */
class SlotMeta(
    val id: String, val kind: SlotKind, val name: String, val tag: String, val year: Int, val month: Int, val day: Int,
    val savedAt: Long, val playSeconds: Long, val bookmark: String?, val version: Int, val bytes: Long, val ok: Boolean,
) {
    /** What the browser calls the slot: autosaves are numbered by their place in the rotation (1 = newest). */
    val displayName: String get() = when (kind) {
        SlotKind.AUTO -> "Autosave " + id.substringAfter('_', "").ifEmpty { "1" }
        SlotKind.QUICK -> "Quick save"
        SlotKind.SESSION -> "Last session"
        SlotKind.MANUAL -> name
    }
    val gameDate: java.time.LocalDate? get() = try { java.time.LocalDate.of(year, month, day) } catch (_: Exception) { null }
}

/** Where the slot files live. [FileSlotIO] in the app and the tests; the interface keeps the slot rules free of the file system. */
interface SlotIO {
    /** Base names of the data files (`name.json`). */
    fun ids(): List<String>
    fun read(id: String, ext: String): String?
    fun write(id: String, ext: String, text: String)
    fun delete(id: String, ext: String)
    fun move(from: String, to: String, ext: String)
    fun size(id: String, ext: String): Long
}

/** Slot files in one directory. Writes go to a temporary file first and are then moved over the old file, so a crash never leaves half a save. */
class FileSlotIO(val dir: File) : SlotIO {
    init { dir.mkdirs() }
    private fun f(id: String, ext: String) = File(dir, "$id.$ext")
    override fun ids(): List<String> = dir.listFiles { x -> x.isFile && x.name.endsWith(".json") }?.map { it.name.removeSuffix(".json") }?.sorted() ?: emptyList()
    override fun read(id: String, ext: String): String? = try { f(id, ext).takeIf { it.isFile }?.readText(Charsets.UTF_8) } catch (_: Exception) { null }
    override fun write(id: String, ext: String, text: String) {
        val target = f(id, ext)
        val tmp = File(dir, "$id.$ext.tmp")
        tmp.writeText(text, Charsets.UTF_8)
        try { Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE) }
        catch (_: Exception) { Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING) }
    }
    override fun delete(id: String, ext: String) { f(id, ext).delete() }
    override fun move(from: String, to: String, ext: String) {
        val a = f(from, ext); if (!a.isFile) return
        try { Files.move(a.toPath(), f(to, ext).toPath(), StandardCopyOption.REPLACE_EXISTING) } catch (_: Exception) { }
    }
    override fun size(id: String, ext: String): Long = f(id, ext).let { if (it.isFile) it.length() else 0L }
}

/**
 * Named save slots: any number of manual saves, a rolling set of autosaves (`auto_1` is the newest, [autoKeep] are kept; the
 * oldest falls off), one quick save and the session save the game writes when it is left. Engine design (the PC game uses its
 * own save folder and its own autosave counts); no ironman rules are enforced, the rotation only keeps older autosaves to go back to.
 * The public calls are synchronized: the autosave rotates and writes on a worker thread while the menus list and load slots.
 */
class SaveSlots(private val io: SlotIO, var autoKeep: Int = 3, private val clock: () -> Long = { System.currentTimeMillis() }) {

    // ------------------------------------------------------------------ listing

    /** All slots, newest first. A slot without a sidecar (a save from an older build) is read once and gets one. */
    @Synchronized fun list(): List<SlotMeta> = io.ids().mapNotNull { metaOf(it) }.sortedWith(compareByDescending<SlotMeta> { it.savedAt }.thenBy { it.id })

    /** The slot Continue opens: the newest readable one. */
    @Synchronized fun latest(): SlotMeta? = list().firstOrNull { it.ok }

    @Synchronized fun metaOf(id: String): SlotMeta? {
        io.read(id, "meta")?.let { parseMeta(id, it)?.let { m -> return m } }
        // no (or an unreadable) sidecar: read the save itself once
        val text = io.read(id, "json") ?: return null
        val bytes = io.size(id, "json")
        val kind = SlotKind.ofId(id)
        val sv = SaveData.fromJson(text)
        val m = if (sv == null) SlotMeta(id, kind, prettyId(id), "", 0, 0, 0, 0L, 0L, null, 0, bytes, false)
        else SlotMeta(id, kind, prettyId(id), sv.tag, sv.year, sv.month, sv.day, sv.savedAt, sv.playSeconds, sv.bookmarkId, sv.version, bytes, true)
        try { io.write(id, "meta", metaJson(m)) } catch (_: Exception) { }
        return m
    }

    // ------------------------------------------------------------------ writing

    /** Save under a name the player picked. [overwrite] is the id of the slot being replaced (null = a new slot; a name already in use gets a number). */
    @Synchronized fun saveManual(name: String, s: SaveData, overwrite: String? = null): SlotMeta {
        val clean = name.trim().ifEmpty { "Save" }.take(MAX_NAME)
        val id = overwrite?.takeIf { SlotKind.ofId(it) == SlotKind.MANUAL } ?: freshId(clean)
        return write(id, SlotKind.MANUAL, clean, s)
    }

    @Synchronized fun quickSave(s: SaveData): SlotMeta = write("quick_1", SlotKind.QUICK, "Quick save", s)

    /** The save the game makes itself when it is left or paused by the platform. */
    @Synchronized fun sessionSave(s: SaveData): SlotMeta = write("session_1", SlotKind.SESSION, "Last session", s)

    /** Rotate the autosaves (`auto_1` -> `auto_2` ...) and write the new one as `auto_1`. */
    @Synchronized fun autoSave(s: SaveData): SlotMeta {
        val keep = autoKeep.coerceIn(1, 9)
        for (i in 1..9) if (i > keep) deleteFiles("auto_$i")
        for (i in keep - 1 downTo 1) { io.move("auto_$i", "auto_${i + 1}", "json"); io.move("auto_$i", "auto_${i + 1}", "meta") }
        return write("auto_1", SlotKind.AUTO, "Autosave", s)
    }

    private fun write(id: String, kind: SlotKind, name: String, s: SaveData): SlotMeta {
        val stamped = if (s.savedAt == 0L) s.copy(savedAt = clock()) else s
        val text = stamped.toJson()
        io.write(id, "json", text)
        val m = SlotMeta(id, kind, name, stamped.tag, stamped.year, stamped.month, stamped.day, stamped.savedAt, stamped.playSeconds, stamped.bookmarkId, stamped.version, text.toByteArray(Charsets.UTF_8).size.toLong(), true)
        io.write(id, "meta", metaJson(m))
        return m
    }

    private fun freshId(name: String): String {
        val slug = name.lowercase().map { if (it in 'a'..'z' || it in '0'..'9') it else '-' }.joinToString("").replace(Regex("-+"), "-").trim('-').take(32).ifEmpty { "save" }
        val taken = io.ids().toSet()
        // the same name replaces the slot of that name (a manual save "Before the war" saved again is the same slot)
        val same = taken.firstOrNull { it.startsWith("manual_") && metaOf(it)?.name.equals(name, true) }
        if (same != null) return same
        var id = "manual_$slug"; var n = 2
        while (id in taken) id = "manual_${slug}_${n++}"
        return id
    }

    // ------------------------------------------------------------------ reading and deleting

    /** Load a slot. [SlotResult.save] is null when the file is missing or damaged beyond use; [SlotResult.damaged] names sections that were dropped. */
    @Synchronized fun load(id: String): SlotResult {
        val text = io.read(id, "json") ?: return SlotResult(null, emptyList(), "The save file is missing.")
        val rep = SaveData.fromJsonReport(text) ?: return SlotResult(null, emptyList(), "The save file is damaged and cannot be read.")
        return SlotResult(rep.first, rep.second, null)
    }

    @Synchronized fun delete(id: String) = deleteFiles(id)

    private fun deleteFiles(id: String) { io.delete(id, "json"); io.delete(id, "meta") }

    /**
     * Take over the two single files older builds wrote (the player's save and the autosave) as slots, once: the data is moved, so
     * it cannot be imported twice. [oldManual] and [oldAuto] are the file ids in the legacy location read through [legacy].
     */
    @Synchronized fun importLegacy(legacy: SlotIO, oldManual: String, oldAuto: String) {
        for ((old, id) in listOf(oldManual to "manual_old-save", oldAuto to "auto_old")) {
            val text = legacy.read(old, "json") ?: continue
            try {
                if (id !in io.ids()) io.write(id, "json", text)
                legacy.delete(old, "json")
            } catch (_: Exception) { }
        }
    }

    companion object {
        const val MAX_NAME = 40

        private fun prettyId(id: String): String = when (SlotKind.ofId(id)) {
            SlotKind.AUTO -> "Autosave " + id.substringAfter('_', "")
            SlotKind.QUICK -> "Quick save"
            SlotKind.SESSION -> "Last session"
            SlotKind.MANUAL -> id.substringAfter('_', id).replace('-', ' ').replace('_', ' ').replaceFirstChar { it.uppercase() }
        }

        fun metaJson(m: SlotMeta): String {
            val sw = java.io.StringWriter()
            val w = Json(JsonWriter.OutputType.json)
            w.setWriter(sw)
            w.writeObjectStart()
            w.writeValue("kind", m.kind.prefix); w.writeValue("name", m.name); w.writeValue("tag", m.tag)
            w.writeValue("y", m.year); w.writeValue("m", m.month); w.writeValue("d", m.day)
            w.writeValue("at", m.savedAt); w.writeValue("play", m.playSeconds); w.writeValue("bm", m.bookmark)
            w.writeValue("ver", m.version); w.writeValue("bytes", m.bytes); w.writeValue("ok", m.ok)
            w.writeObjectEnd()
            return sw.toString()
        }

        fun parseMeta(id: String, text: String): SlotMeta? = try {
            val v: JsonValue = JsonReader().parse(text)
            SlotMeta(id, SlotKind.ofId(id), v.getString("name", id), v.getString("tag", ""), v.getInt("y", 0), v.getInt("m", 0), v.getInt("d", 0),
                v.getLong("at", 0L), v.getLong("play", 0L), v.getString("bm", null), v.getInt("ver", 1), v.getLong("bytes", 0L), v.getBoolean("ok", true))
        } catch (_: Exception) { null }

        /** "12:05" or "3 h 20 min" style play time. */
        fun playTime(seconds: Long): String {
            val h = seconds / 3600; val m = seconds % 3600 / 60
            return if (h > 0) "$h h ${m.toString().padStart(2, '0')} min" else "$m min"
        }
    }
}

/** Result of loading a slot: the save (null when unusable), the damaged sections that were dropped and a message for the player when it failed. */
class SlotResult(val save: SaveData?, val damaged: List<String>, val error: String?)
