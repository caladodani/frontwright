package io.cwmobile.gfx

import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.utils.Array as GdxArray
import com.badlogic.gdx.utils.Disposable
import io.cwmobile.data.DataRoot

class BmChar(
    val id: Int, val x: Int, val y: Int, val width: Int, val height: Int,
    val xoffset: Int, val yoffset: Int, val xadvance: Int, val page: Int,
)

/** Parsed BMFont *text* descriptor (the format used by gfx/fonts .fnt files). */
class BmFontFile(
    val face: String,
    val size: Int,
    val lineHeight: Int,
    val base: Int,
    val scaleW: Int,
    val scaleH: Int,
    val pages: Map<Int, String>,
    val chars: List<BmChar>,
    val kerning: List<Triple<Int, Int, Int>>,
) {
    companion object {
        /** Tokenise "key=value key2="quoted value" ..." */
        private fun fields(line: String): Map<String, String> {
            val m = HashMap<String, String>()
            var i = 0
            val n = line.length
            while (i < n) {
                while (i < n && line[i].isWhitespace()) i++
                val ks = i
                while (i < n && line[i] != '=' && !line[i].isWhitespace()) i++
                if (i >= n || line[i] != '=') continue
                val key = line.substring(ks, i)
                i++
                val value: String
                if (i < n && line[i] == '"') {
                    val e = line.indexOf('"', i + 1).let { if (it < 0) n else it }
                    value = line.substring(i + 1, e)
                    i = e + 1
                } else {
                    val vs = i
                    while (i < n && !line[i].isWhitespace()) i++
                    value = line.substring(vs, i)
                }
                m[key] = value
            }
            return m
        }

        fun parse(text: String): BmFontFile {
            var face = ""; var size = 0; var lineHeight = 0; var base = 0; var sw = 256; var sh = 256
            val pages = LinkedHashMap<Int, String>()
            val chars = ArrayList<BmChar>(512)
            val kern = ArrayList<Triple<Int, Int, Int>>()
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty()) continue
                val sp = line.indexOf(' ')
                val tag = if (sp < 0) line else line.substring(0, sp)
                when (tag) {
                    "info" -> fields(line).let { face = it["face"] ?: ""; size = Math.abs(it["size"]?.toIntOrNull() ?: 0) }
                    "common" -> fields(line).let {
                        lineHeight = it["lineHeight"]?.toIntOrNull() ?: 0
                        base = it["base"]?.toIntOrNull() ?: 0
                        sw = it["scaleW"]?.toIntOrNull() ?: 256
                        sh = it["scaleH"]?.toIntOrNull() ?: 256
                    }
                    "page" -> fields(line).let { pages[it["id"]?.toIntOrNull() ?: pages.size] = it["file"] ?: "" }
                    "char" -> fields(line).let { f ->
                        fun v(k: String) = f[k]?.toIntOrNull() ?: 0
                        chars.add(BmChar(v("id"), v("x"), v("y"), v("width"), v("height"), v("xoffset"), v("yoffset"), v("xadvance"), v("page")))
                    }
                    "kerning" -> fields(line).let { f ->
                        val a = f["first"]?.toIntOrNull(); val b = f["second"]?.toIntOrNull(); val amt = f["amount"]?.toIntOrNull()
                        if (a != null && b != null && amt != null) kern.add(Triple(a, b, amt))
                    }
                }
            }
            if (lineHeight == 0) lineHeight = size
            return BmFontFile(face, size, lineHeight, base, sw, sh, pages, chars, kern)
        }
    }
}

/**
 * Builds LibGDX [BitmapFont]s from the game's bitmap fonts, named like the `bitmapfont` entries of core.gfx
 * (hoi_16mbs, hoi_18mbs, hoi_36header, Main_16, ...). Pages are loaded through [TextureManager.pin] (CPU decode),
 * several font files of one definition are merged so Cyrillic etc. fall back to the second file.
 * GL thread only.
 */
class FontRegistry(
    private val root: DataRoot,
    private val db: GfxDatabase,
    private val textures: TextureManager,
) : Disposable {
    private val cache = HashMap<String, BitmapFont?>()
    private val owned = ArrayList<BitmapFont>()

    /** Returns a shared font (do not dispose; do not change its colour permanently) or null if its files are missing. */
    fun font(name: String): BitmapFont? {
        val k = name.lowercase()
        if (cache.containsKey(k)) return cache[k]
        val f = try { build(name) } catch (t: Throwable) { gfxErr("font $name failed", t); null }
        cache[k] = f
        if (f != null) owned.add(f)
        return f
    }

    /** Default tint of the font definition as libGDX colour (RGBA). */
    fun defaultColor(name: String): com.badlogic.gdx.graphics.Color {
        val c = db.font(name)?.color ?: 0xFFFFFFFF.toInt()
        return com.badlogic.gdx.graphics.Color(c)
    }

    private fun build(name: String): BitmapFont? {
        val def = db.font(name)
        val files = def?.files ?: listOf("gfx/fonts/$name")
        val regions = GdxArray<TextureRegion>()
        val data = BitmapFont.BitmapFontData()
        var first = true
        var any = false
        for (path in files) {
            val fnt = textures.resolve("$path.fnt")?.takeIf { it.isFile } ?: continue
            val bm = BmFontFile.parse(fnt.readText(Charsets.UTF_8))
            val pageBase = regions.size
            val dir = path.substringBeforeLast('/', "")
            var ok = true
            val baseName = path.substringAfterLast('/')
            // many game .fnt files carry no page line (page = same name) or point at a "_0" file that does not exist
            val pageFiles = if (bm.pages.isEmpty()) mapOf(0 to "$baseName.dds") else bm.pages.toSortedMap()
            for ((id, file) in pageFiles) {
                val t = textures.pin("$dir/$file".trimStart('/'))
                    ?: (if (id == 0) textures.pin("$dir/$baseName.dds".trimStart('/')) else null)
                if (t == null) { ok = false; break }
                while (regions.size < pageBase + id) regions.add(TextureRegion(t))
                regions.add(TextureRegion(t))
            }
            if (!ok) continue
            any = true
            if (first) {
                first = false
                data.lineHeight = bm.lineHeight.toFloat()
                data.down = -bm.lineHeight.toFloat()
                data.ascent = 0f
                data.descent = 0f
                data.capHeight = bm.lineHeight.toFloat()
                data.xHeight = bm.lineHeight * 0.5f
                data.flipped = false
            }
            for (c in bm.chars) {
                if (c.id < 0 || c.id > 0xFFFF) continue
                if (data.getGlyph(c.id.toChar()) != null) continue
                val g = BitmapFont.Glyph()
                g.id = c.id
                g.srcX = c.x; g.srcY = c.y
                g.width = c.width; g.height = c.height
                g.xoffset = c.xoffset
                g.yoffset = -(c.height + c.yoffset)
                g.xadvance = c.xadvance
                g.page = pageBase + c.page
                data.setGlyph(c.id, g)
                // glyph rects of this file are relative to its own page size
                val r = regions.get(g.page)
                data.setGlyphRegion(g, r)
            }
            for ((a, b, amt) in bm.kerning) {
                val g = data.getGlyph(a.toChar())
                if (g != null && a <= 0xFFFF && b <= 0xFFFF) g.setKerning(b, amt)
            }
        }
        if (!any) return null
        fillMissingGlyphs(data, regions, files)
        val space = data.getGlyph(' ')
        data.spaceXadvance = space?.xadvance?.toFloat() ?: (data.lineHeight / 3f)
        val f = BitmapFont(data, regions, true)
        f.setUseIntegerPositions(true)
        f.color.set(com.badlogic.gdx.graphics.Color(def?.color ?: 0xFFFFFFFF.toInt()))
        return f
    }

    /** Latin fallback candidates: every non-CJK/Cyrillic font file in gfx/fonts, parsed lazily once. */
    private val fallbackCandidates: List<Pair<String, BmFontFile>> by lazy {
        val dir = textures.resolve("gfx/fonts")?.takeIf { it.isDirectory } ?: return@lazy emptyList()
        (dir.listFiles() ?: emptyArray()).filter { it.isFile && it.name.endsWith(".fnt") && !it.name.contains("cry", true) }
            .mapNotNull { f -> try { ("gfx/fonts/" + f.name.removeSuffix(".fnt")) to BmFontFile.parse(f.readText(Charsets.UTF_8)) } catch (_: Throwable) { null } }
    }

    /**
     * Many game fonts only carry Latin-1 (the Polish, Czech, Hungarian... letters of country and city names are missing).
     * For each missing Latin Extended letter: (1) borrow the glyph from the game font of the closest line height that has it
     * (within 30 percent, so it looks like the same size), else (2) draw the base letter without its accent (NFD).
     */
    private fun fillMissingGlyphs(data: BitmapFont.BitmapFontData, regions: GdxArray<TextureRegion>, ownFiles: List<String>) {
        val lh = data.lineHeight
        val own = ownFiles.map { it.lowercase() }.toSet()
        val borrowedPages = HashMap<String, Int>()   // fallback path -> page base in [regions]
        for (cp in 0xA1..0x24F) {
            val ch = cp.toChar()
            if (data.getGlyph(ch) != null) continue
            val src = fallbackCandidates.asSequence()
                .filter { it.first.lowercase() !in own && Math.abs(it.second.lineHeight / lh - 1f) <= 0.3f && it.second.chars.any { c -> c.id == cp } }
                .minByOrNull { Math.abs(it.second.lineHeight - lh) }
            var done = false
            if (src != null) {
                val (path, bm) = src
                val c = bm.chars.first { it.id == cp }
                val base = borrowedPages.getOrPut(path) {
                    val dir = path.substringBeforeLast('/')
                    val baseName = path.substringAfterLast('/')
                    val pf = if (bm.pages.isEmpty()) mapOf(0 to "$baseName.dds") else bm.pages.toSortedMap()
                    val b = regions.size
                    var ok = true
                    for ((id, file) in pf) {
                        val t = textures.pin("$dir/$file") ?: (if (id == 0) textures.pin("$dir/$baseName.dds") else null)
                        if (t == null) { ok = false; break }
                        while (regions.size < b + id) regions.add(TextureRegion(t))
                        regions.add(TextureRegion(t))
                    }
                    if (ok) b else -1
                }
                if (base >= 0 && base + c.page < regions.size) {
                    val g = BitmapFont.Glyph()
                    g.id = cp; g.srcX = c.x; g.srcY = c.y; g.width = c.width; g.height = c.height
                    g.xoffset = c.xoffset; g.yoffset = -(c.height + c.yoffset); g.xadvance = c.xadvance; g.page = base + c.page
                    data.setGlyph(cp, g)
                    data.setGlyphRegion(g, regions.get(g.page))
                    done = true
                }
            }
            if (!done) {
                val b = baseLetter(ch)
                val g = if (b != null) data.getGlyph(b) else null
                if (g != null) data.setGlyph(cp, g)   // shared glyph object: same bitmap, accent dropped
            }
        }
    }

    override fun dispose() {
        // pages belong to the TextureManager (pinned); fonts only reference them
        cache.clear(); owned.clear()
    }
}

/** The unaccented ASCII letter of an accented Latin letter (NFD, plus the letters that do not decompose), or null. */
fun baseLetter(ch: Char): Char? {
    when (ch) {
        'Ł' -> return 'L'; 'ł' -> return 'l'; 'Đ' -> return 'D'; 'đ' -> return 'd'
        'Ø' -> return 'O'; 'ø' -> return 'o'; 'ı' -> return 'i'; 'Ħ' -> return 'H'; 'ħ' -> return 'h'
    }
    val b = java.text.Normalizer.normalize(ch.toString(), java.text.Normalizer.Form.NFD).firstOrNull()
    return if (b != null && b.code < 0x80) b else null
}
