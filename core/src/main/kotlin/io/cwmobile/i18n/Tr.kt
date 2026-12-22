package io.cwmobile.i18n

import java.time.LocalDate
import java.util.regex.Pattern

/**
 * Translation of the engine's own UI strings (buttons the engine adds, panels, toasts, hints). These are original engine strings
 * written for this app, NOT game text: all game text (focuses, events, decisions, ideas, countries, states, the interpreted .gui windows)
 * comes from the player's own `localisation/<language>` folder, see [io.cwmobile.data.Localisation].
 *
 * Source strings are English. [auto] is the single entry point used where text reaches the screen (UiKit.safe for the Scene2D widgets,
 * RichLayout for the interpreted .gui windows, tooltips and toasts), so call sites keep writing plain English:
 *  1. a line that is an exact table key is replaced;
 *  2. otherwise a table key with `{}` placeholders is matched as a pattern and the captures are put into the translation
 *     (`{}` in the translation takes the captures in order, `{2}` picks the second one);
 *  3. otherwise the line is cut at runs of two or more spaces (the engine joins status fragments that way) and the pieces are tried;
 *  4. otherwise a `label: value` line is translated by its label alone.
 * Colour codes (`§Y`...) at the start and end of a line are kept. A string with no entry stays English (the documented fallback).
 * With [lang] English every call is a no-op.
 */
object Tr {
    @Volatile var lang: Language = Language.ENGLISH

    private class Pat(val prefix: String, val regex: Pattern, val target: String)

    @Volatile private var exact: Map<String, String> = emptyMap()
    @Volatile private var pats: List<Pat> = emptyList()
    private val cache = HashMap<String, String>()
    private var loadedFor: Language? = null

    private fun table(): Map<Language, List<Pair<String, String>>> = mapOf(Language.PORTUGUESE to TrPt.entries)

    @Synchronized private fun ensureLoaded() {
        if (loadedFor == lang) return
        synchronized(cache) { cache.clear() }
        val src = table()[lang] ?: emptyList()
        val ex = HashMap<String, String>()
        val ps = ArrayList<Pat>()
        for ((k, v) in src) {
            if (k.contains("{}")) ps.add(compile(k, v)) else ex[k] = v
        }
        // longer literal prefixes first so "Army group {}" wins over "Army {}"
        ps.sortWith(compareByDescending<Pat> { it.prefix.length }.thenByDescending { it.regex.pattern().length })
        exact = ex; pats = ps
        loadedFor = lang
    }

    private fun compile(key: String, target: String): Pat {
        val parts = key.split("{}")
        val sb = StringBuilder("^")
        for ((i, p) in parts.withIndex()) {
            if (i > 0) sb.append("((?:(?! {2})[\\s\\S])*?)")
            if (p.isNotEmpty()) sb.append(Pattern.quote(p))
        }
        sb.append('$')
        return Pat(parts[0], Pattern.compile(sb.toString(), 0), target)
    }

    private fun fill(target: String, caps: List<String>): String {
        if (!target.contains('{')) return target
        val sb = StringBuilder()
        var i = 0
        var next = 0
        while (i < target.length) {
            val c = target[i]
            if (c == '{') {
                val e = target.indexOf('}', i)
                if (e > 0) {
                    val inner = target.substring(i + 1, e)
                    val idx = if (inner.isEmpty()) next++ else (inner.toIntOrNull()?.minus(1) ?: -1)
                    if (idx in caps.indices) { sb.append(caps[idx]); i = e + 1; continue }
                }
            }
            sb.append(c); i++
        }
        return sb.toString()
    }

    /** Translate one engine string (no newline handling). */
    private fun core(s: String): String? {
        exact[s]?.let { return it }
        for (p in pats) {
            if (p.prefix.isNotEmpty() && !s.startsWith(p.prefix)) continue
            val m = p.regex.matcher(s)
            if (m.matches()) {
                val caps = ArrayList<String>(m.groupCount())
                for (g in 1..m.groupCount()) caps.add(translateCapture(m.group(g)))
                return fill(p.target, caps)
            }
        }
        return null
    }

    /** A capture that is itself an engine word ("large", "none") is translated too; anything else is kept (names, numbers). */
    private fun translateCapture(c: String): String = exact[c] ?: c

    private fun isCode(s: String, i: Int) = s[i] == '§' && i + 1 < s.length

    private fun line(l: String): String {
        if (l.isBlank()) return l
        var a = 0
        while (a < l.length && (isCode(l, a) || l[a] == ' ')) a += if (l[a] == '§') 2 else 1
        var b = l.length
        while (b > a && ((b >= 2 && l[b - 2] == '§') || l[b - 1] == ' ' )) b -= if (l[b - 1] == ' ') 1 else 2
        if (b <= a) return l
        val lead = l.substring(0, a); val body = l.substring(a, b); val tail = l.substring(b)
        core(body)?.let { return lead + it + tail }
        // fragments joined by two or more spaces
        if (body.contains("  ")) {
            val sb = StringBuilder(); var any = false
            val m = Pattern.compile(" {2,}").matcher(body)
            var last = 0
            while (m.find()) {
                val seg = body.substring(last, m.start())
                val t = segment(seg); if (t != null) any = true
                sb.append(t ?: seg).append(m.group()); last = m.end()
            }
            val seg = body.substring(last); val t = segment(seg); if (t != null) any = true
            sb.append(t ?: seg)
            if (any) return lead + sb + tail
        }
        segment(body)?.let { return lead + it + tail }
        return l
    }

    private fun segment(seg: String): String? {
        val t = seg.trim()
        if (t.isEmpty()) return null
        var a = 0
        while (a < seg.length && (seg[a] == ' ' || isCode(seg, a))) a += if (seg[a] == '§') 2 else 1
        core(t)?.let { return it }
        // "Label: value" -> translate the label only
        val c = t.indexOf(": ")
        if (c in 1..40) {
            val lab = exact[t.substring(0, c)]
            if (lab != null) return lab + t.substring(c)
        }
        return null
    }

    /** Engine text (possibly with colour codes and newlines) in the current language; the input itself when there is no entry. */
    fun auto(s: String): String {
        if (lang == Language.ENGLISH || s.isEmpty()) return s
        ensureLoaded()
        synchronized(cache) {
            cache[s]?.let { return it }
            val out = if (s.indexOf('\n') < 0) line(s) else s.split('\n').joinToString("\n") { line(it) }
            if (cache.size > 4000) cache.clear()
            cache[s] = out
            return out
        }
    }

    /** Fill the `{}` of an English template with [args] in order, then translate the result (the table patterns take the values back out). */
    fun fmt(template: String, vararg args: Any?): String {
        var out = template
        for (a in args) { val i = out.indexOf("{}"); if (i < 0) break; out = out.substring(0, i) + a + out.substring(i + 2) }
        return auto(out)
    }

    /** Same as [auto], reads better where the text is plainly an engine string. */
    fun t(s: String): String = auto(s)

    /** True when [s] has a Portuguese entry (used by the coverage test). */
    fun has(s: String): Boolean { ensureLoadedFor(Language.PORTUGUESE); return auto(s) != s }

    private fun ensureLoadedFor(l: Language) { if (lang != l) { val old = lang; lang = l; try { ensureLoaded() } finally { lang = old } } else ensureLoaded() }

    /** Run [f] with the language set to [l] (tests and tools). */
    fun <T> with(l: Language, f: () -> T): T { val old = lang; lang = l; try { return f() } finally { lang = old } }

    // ------------------------------------------------------------------ dates

    private val MONTHS_EN = arrayOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")
    private val MONTHS_PT = arrayOf("janeiro", "fevereiro", "março", "abril", "maio", "junho", "julho", "agosto", "setembro", "outubro", "novembro", "dezembro")
    private val SHORT_PT = arrayOf("jan", "fev", "mar", "abr", "mai", "jun", "jul", "ago", "set", "out", "nov", "dez")

    /** Month name for month 1..12, full or three letters, in the current language. */
    fun month(m: Int, full: Boolean): String {
        val i = (m - 1).coerceIn(0, 11)
        return if (lang == Language.PORTUGUESE) (if (full) MONTHS_PT[i] else SHORT_PT[i]) else (if (full) MONTHS_EN[i] else MONTHS_EN[i].substring(0, 3))
    }

    /** `15 Jan 1936` / `15 jan 1936`, or the full month with `de` in Portuguese (`15 de janeiro de 1936`). */
    fun date(d: LocalDate, full: Boolean = false): String =
        if (lang == Language.PORTUGUESE && full) "${d.dayOfMonth} de ${month(d.monthValue, true)} de ${d.year}"
        else "${d.dayOfMonth} ${month(d.monthValue, full)} ${d.year}"
}
