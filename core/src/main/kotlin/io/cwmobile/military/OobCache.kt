package io.cwmobile.military

import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameDate
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException

/**
 * On-disk cache (app cache dir, never the repo) of the parsed LAND order of battle (templates and divisions) of every
 * country at a date, so the roughly 4 s parse of hundreds of history files happens only once per data install.
 * The key is a fingerprint of the sizes and modification times of history/countries and history/units plus the date, so
 * changing the data (or the date) invalidates it. Fleets and air wings are not cached (the map layer does not use them).
 */
object OobCache {
    private const val MAGIC = 0x4357424F // "CWBO"
    private const val VERSION = 3  // 3: a plain `oob = "X"` line in a history file names the land OOB (Poland had none)

    fun fingerprint(root: DataRoot, date: GameDate): Long {
        var h = date.year * 10000L + date.month * 100L + date.day
        for (dir in listOf("history/countries", "history/units")) {
            val fs = root.file(dir).listFiles() ?: continue
            for (f in fs.sortedBy { it.name }) h = h * 1_000_003L + f.name.hashCode() * 31L + f.length() * 17L + f.lastModified()
        }
        return h * 31 + VERSION
    }

    private fun DataOutputStream.str(s: String?) { writeBoolean(s != null); if (s != null) writeUTF(s) }
    private fun DataInputStream.str(): String? = if (readBoolean()) readUTF() else null

    fun write(file: File, key: Long, oobs: List<Pair<String, OrderOfBattle?>>) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        DataOutputStream(tmp.outputStream().buffered(1 shl 16)).use { o ->
            o.writeInt(MAGIC); o.writeInt(VERSION); o.writeLong(key)
            val real = oobs.filter { it.second != null }
            o.writeInt(real.size)
            for ((tag, oob) in real) {
                oob!!
                o.writeUTF(tag)
                o.writeInt(oob.landFiles.size); oob.landFiles.forEach { o.writeUTF(it) }
                o.writeInt(oob.templates.size)
                for (t in oob.templates) {
                    o.writeUTF(t.name)
                    for (list in listOf(t.regiments, t.support, t.regimentalSupport)) { o.writeInt(list.size); for (sl in list) { o.writeUTF(sl.unit); o.writeInt(sl.x); o.writeInt(sl.y) } }
                    o.str(t.namesGroup); o.writeBoolean(t.isLocked); o.str(t.overrideModel); o.writeInt(t.priority ?: Int.MIN_VALUE)
                }
                o.writeInt(oob.divisions.size)
                for (d in oob.divisions) {
                    o.writeUTF(d.templateName); o.writeInt(d.location); o.str(d.givenName); o.writeInt(d.nameOrder ?: Int.MIN_VALUE)
                    o.writeDouble(d.startExperienceFactor); o.writeBoolean(d.startEquipmentFactor != null); o.writeDouble(d.startEquipmentFactor ?: 0.0)
                    o.writeInt(d.forcedVariants.size); for (v in d.forcedVariants) { o.writeUTF(v.equipment); o.str(v.owner); o.str(v.versionName) }
                    o.str(d.officer); o.writeBoolean(d.isLocked)
                }
            }
        }
        if (file.exists()) file.delete()
        if (!tmp.renameTo(file)) throw IOException("Cannot move cache into place: $file")
    }

    /** All countries' land OOBs, or null when missing, stale or unreadable. Countries without an OOB are not listed. */
    fun read(file: File, key: Long): List<Pair<String, OrderOfBattle?>>? {
        if (!file.isFile) return null
        return try {
            DataInputStream(file.inputStream().buffered(1 shl 16)).use { i ->
                if (i.readInt() != MAGIC || i.readInt() != VERSION || i.readLong() != key) return null
                val n = i.readInt()
                val out = ArrayList<Pair<String, OrderOfBattle?>>(n)
                repeat(n) {
                    val tag = i.readUTF()
                    val land = List(i.readInt()) { i.readUTF() }
                    val templates = List(i.readInt()) {
                        val name = i.readUTF()
                        val reg = List(i.readInt()) { TemplateSlot(i.readUTF(), i.readInt(), i.readInt()) }
                        val sup = List(i.readInt()) { TemplateSlot(i.readUTF(), i.readInt(), i.readInt()) }
                        val rsup = List(i.readInt()) { TemplateSlot(i.readUTF(), i.readInt(), i.readInt()) }
                        val ng = i.str(); val locked = i.readBoolean(); val om = i.str(); val pr = i.readInt()
                        DivisionTemplate(name, reg, sup, ng, locked, om, pr.takeIf { it != Int.MIN_VALUE }, rsup)
                    }
                    val divs = List(i.readInt()) {
                        val tpl = i.readUTF(); val loc = i.readInt(); val given = i.str(); val order = i.readInt()
                        val xp = i.readDouble(); val hasEq = i.readBoolean(); val eq = i.readDouble()
                        val forced = List(i.readInt()) { ForcedVariant(i.readUTF(), i.str(), i.str()) }
                        val off = i.str(); val locked = i.readBoolean()
                        DivisionSpec(tpl, loc, given, order.takeIf { it != Int.MIN_VALUE }, xp, if (hasEq) eq else null, forced, off, locked)
                    }
                    out.add(tag to OrderOfBattle(tag, land, emptyList(), emptyList(), templates, divs, emptyList(), emptyList()))
                }
                out
            }
        } catch (e: Exception) { null } catch (e: OutOfMemoryError) { null } // a corrupt length field must not crash the start
    }
}
