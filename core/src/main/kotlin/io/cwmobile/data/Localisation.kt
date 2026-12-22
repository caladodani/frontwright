package io.cwmobile.data

import io.cwmobile.script.ScriptParser
import java.io.File

/**
 * Localisation from `localisation/LANGUAGE (.yml files)` (`key:0 "text"` lines).
 * Raw text is kept as written; use [display] / [clean] for UI-ready strings.
 */
class Localisation(private val map: Map<String, String>, private val fallback: Map<String, String> = emptyMap()) {

    /** Language folder these texts were read from (`english`, `braz_por`...), for display and tests. */
    var language: String = "english"
        internal set
    /** Keys the chosen language lacks that are answered from the English fallback (0 for English itself). */
    val fallbackSize: Int get() = fallback.size

    /** Evaluates `[Scope.Function]` references to plain text; installed by the GUI layer (see LocFormatter). */
    var scriptResolver: ((String) -> String?)? = null

    val size: Int get() = map.size + fallback.size
    fun has(key: String): Boolean = map.containsKey(key) || fallback.containsKey(key)

    /** Raw text exactly as in the file (escapes resolved, formatting codes intact). A key the chosen language lacks is answered in English. */
    fun raw(key: String): String? = map[key] ?: fallback[key]

    /** True when [key] is answered from the English fallback because the chosen language has no text for it. */
    fun isFallback(key: String): Boolean = !map.containsKey(key) && fallback.containsKey(key)

    /** Cleaned text for display, or [fallback] (default: the key) when missing. */
    fun display(key: String, fallback: String = key): String = raw(key)?.let { clean(it) } ?: fallback

    /** Strip formatting: colour codes (§Y, §!), icons (£name), scripted `[..]` and resolve `$key$` refs. */
    fun clean(text: String, depth: Int = 0): String {
        if (text.isEmpty()) return text
        val sb = StringBuilder(text.length)
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            when {
                c == '§' -> i += if (i + 1 < n) 2 else 1
                c == '£' -> {
                    i++
                    while (i < n && (text[i].isLetterOrDigit() || text[i] == '_' || text[i] == '|')) i++
                    if (i < n && text[i] == ' ') i++
                }
                c == '[' -> {
                    val e = text.indexOf(']', i)
                    if (e > i) scriptResolver?.invoke(text.substring(i + 1, e))?.let { sb.append(it) }
                    i = if (e < 0) n else e + 1
                }
                c == '$' -> {
                    val e = text.indexOf('$', i + 1)
                    if (e > i + 1 && depth < 5 && text.substring(i + 1, e).none { it.isWhitespace() }) {
                        val ref = text.substring(i + 1, e).substringBefore('|')
                        val r = raw(ref)
                        if (r != null) sb.append(clean(r, depth + 1))
                        i = e + 1
                    } else {
                        sb.append(c); i++
                    }
                }
                else -> { sb.append(c); i++ }
            }
        }
        return sb.toString().trim()
    }

    companion object {
        val EMPTY = Localisation(emptyMap())

        /**
         * Reads `localisation/<language>`. For a language other than English the English texts of keys the language lacks are kept as a
         * fallback (only those keys, so the extra memory is small). When the folder is missing or empty the whole of English is used,
         * so the game never shows bare keys because of a language choice.
         */
        fun load(root: DataRoot, language: String = "english"): Localisation {
            val primary = loadFolder(root, language)
            if (language == "english") return Localisation(primary).also { it.language = "english" }
            val english = loadFolder(root, "english")
            if (primary.isEmpty()) return Localisation(english).also { it.language = "english" }
            val fb = HashMap<String, String>()
            for ((k, v) in english) if (!primary.containsKey(k)) fb[k] = v
            return Localisation(primary, fb).also { it.language = language }
        }

        fun loadFolder(root: DataRoot, language: String): Map<String, String> {
            val dir = "localisation/$language"
            val files = root.listFiles(dir, "yml", recursive = true)
            val parsed = parallelMap(files) { parseFile(it) }
            val map = HashMap<String, String>(200_000)
            // files under "replace/" override everything else
            val replace = ArrayList<Map<String, String>>()
            for ((i, f) in files.withIndex()) {
                if (f.parentFile.name == "replace") replace.add(parsed[i]) else for ((k, v) in parsed[i]) map.putIfAbsent(k, v)
            }
            replace.forEach { map.putAll(it) }
            return map
        }

        fun parseFile(f: File): Map<String, String> = parse(ScriptParser.decode(f.readBytes()).first)

        fun parse(text: String): Map<String, String> {
            val out = HashMap<String, String>()
            var pos = 0
            val n = text.length
            while (pos < n) {
                var e = text.indexOf('\n', pos)
                if (e < 0) e = n
                parseLine(text, pos, e, out)
                pos = e + 1
            }
            return out
        }

        private fun parseLine(t: String, from: Int, to: Int, out: MutableMap<String, String>) {
            var s = from
            while (s < to && (t[s] == ' ' || t[s] == '\t' || t[s] == '﻿' || t[s] == '\r')) s++
            if (s >= to || t[s] == '#') return
            val colon = t.indexOf(':', s)
            if (colon < 0 || colon >= to) return
            val key = t.substring(s, colon).trim()
            if (key.isEmpty() || key.startsWith("l_")) return
            val q1 = t.indexOf('"', colon)
            if (q1 < 0 || q1 >= to) return
            // closing quote: last quote on the line (trailing comments may follow)
            var q2 = to - 1
            while (q2 > q1 && t[q2] != '"') q2--
            if (q2 <= q1) return
            out[key] = unescape(t.substring(q1 + 1, q2))
        }

        private fun unescape(s: String): String {
            if (s.indexOf('\\') < 0) return s
            val sb = StringBuilder(s.length)
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '\\' && i + 1 < s.length) {
                    when (s[i + 1]) {
                        'n' -> { sb.append('\n'); i += 2; continue }
                        '"' -> { sb.append('"'); i += 2; continue }
                        '\\' -> { sb.append('\\'); i += 2; continue }
                    }
                }
                sb.append(c); i++
            }
            return sb.toString()
        }
    }
}
