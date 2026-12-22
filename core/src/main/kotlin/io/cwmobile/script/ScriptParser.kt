package io.cwmobile.script

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Tokenizer + recursive-descent parser for Clausewitz/Jomini script.
 *
 * Lenient: errors are recorded in [ParseResult.errors] and parsing continues,
 * so a single odd construct never loses a whole file.
 */
class ScriptParser private constructor(private val s: CharSequence) {

    private var pos = 0
    private var line = 1
    private val errors = ArrayList<ParseError>()
    private val constants = HashMap<String, String>()
    private val pool = HashMap<String, String>()

    private fun err(msg: String) {
        if (errors.size < 200) errors.add(ParseError(line, msg))
    }

    private fun intern(t: String): String = pool.getOrPut(t) { t }

    /** Skip whitespace, BOM, comments and stray separators. */
    private fun skipWs() {
        val n = s.length
        while (pos < n) {
            val c = s[pos]
            when {
                c == '\n' -> { line++; pos++ }
                c == ' ' || c == '\t' || c == '\r' || c == '﻿' || c == ' ' || c == ';' || c == ',' -> pos++
                c == '#' -> { while (pos < n && s[pos] != '\n') pos++ }
                c.code < 32 -> pos++
                else -> return
            }
        }
    }

    private fun isScalarEnd(c: Char, next: Char): Boolean = when (c) {
        ' ', '\t', '\r', '\n', '{', '}', '=', '<', '>', '#', '"', ';' -> true
        '!', '?' -> next == '='
        else -> false
    }

    private class Tok(val text: String, val quoted: Boolean)

    private fun readQuoted(): String {
        // pos at opening quote
        val startLine = line
        pos++
        val sb = StringBuilder()
        val n = s.length
        while (pos < n) {
            val c = s[pos]
            if (c == '"') { pos++; return sb.toString() }
            if (c == '\\' && pos + 1 < n && (s[pos + 1] == '"' || s[pos + 1] == '\\')) {
                sb.append(s[pos + 1]); pos += 2; continue
            }
            if (c == '\n') line++
            sb.append(c); pos++
        }
        errors.add(ParseError(startLine, "unterminated string"))
        return sb.toString()
    }

    private fun readScalar(): String {
        val start = pos
        val n = s.length
        while (pos < n) {
            val c = s[pos]
            if (c == '[') {
                // inline script / expression: consume through matching ']'
                var depth = 0
                while (pos < n) {
                    val d = s[pos]
                    if (d == '[') depth++
                    else if (d == ']') { depth--; if (depth == 0) { pos++; break } }
                    else if (d == '\n') break
                    pos++
                }
                continue
            }
            if (isScalarEnd(c, if (pos + 1 < n) s[pos + 1] else ' ')) break
            pos++
        }
        return s.subSequence(start, pos).toString()
    }

    private fun readToken(): Tok? {
        if (pos >= s.length) return null
        if (s[pos] == '"') return Tok(readQuoted(), true)
        val t = readScalar()
        return if (t.isEmpty()) null else Tok(t, false)
    }

    private fun readOp(): Op? {
        if (pos >= s.length) return null
        val c = s[pos]
        val next = if (pos + 1 < s.length) s[pos + 1] else ' '
        val op: Op = when (c) {
            '=' -> if (next == '=') { pos += 2; return Op.EQEQ } else Op.EQ
            '<' -> if (next == '=') { pos += 2; return Op.LE } else Op.LT
            '>' -> if (next == '=') { pos += 2; return Op.GE } else Op.GT
            '!' -> if (next == '=') { pos += 2; return Op.NE } else return null
            '?' -> if (next == '=') { pos += 2; return Op.EQQ } else return null
            else -> return null
        }
        pos++
        return op
    }

    private fun parseBlock(tag: String?): Block {
        // pos is just after '{'
        val list = parseEntries(top = false)
        return Block(list, tag)
    }

    private fun parseEntries(top: Boolean): List<Node> {
        val out = ArrayList<Node>()
        while (true) {
            skipWs()
            if (pos >= s.length) {
                if (!top) err("unexpected end of file: missing '}'")
                return out
            }
            val c = s[pos]
            if (c == '}') {
                pos++
                if (top) { err("unmatched '}'"); continue }
                return out
            }
            val startLine = line
            if (c == '{') {
                pos++
                out.add(Node(null, Op.EQ, parseBlock(null), startLine))
                continue
            }
            val key = readToken()
            if (key == null) {
                // stray operator character with no key
                val op = readOp()
                if (op == null) { err("unexpected character '${s[pos]}'"); pos++; continue }
                skipWs()
                val v = parseValue()
                if (v != null) out.add(Node(null, op, v, startLine))
                continue
            }
            skipWs()
            val op = readOp()
            if (op != null) {
                skipWs()
                val v = parseValue()
                if (v == null) { err("missing value for '${key.text}'"); continue }
                val k = intern(key.text)
                if (top && !key.quoted && k.length > 1 && k[0] == '@' && k[1] != '[' && v is Scalar) {
                    constants[k] = v.text
                }
                out.add(Node(k, op, v, startLine))
            } else if (pos < s.length && s[pos] == '{' && !key.quoted) {
                pos++
                out.add(Node(intern(key.text), Op.EQ, parseBlock(null), startLine))
            } else {
                out.add(Node(null, Op.EQ, makeScalar(key), startLine))
            }
        }
    }

    private fun makeScalar(t: Tok): Scalar {
        if (!t.quoted && t.text.length > 1 && t.text[0] == '@') {
            val r = constants[t.text]
            if (r != null) return Scalar(r, false)
        }
        return Scalar(t.text, t.quoted)
    }

    private fun parseValue(): Value? {
        if (pos >= s.length) return null
        val c = s[pos]
        if (c == '{') { pos++; return parseBlock(null) }
        if (c == '}') return null
        val t = readToken()
        if (t == null) {
            // unexpected operator char where a value should be
            err("unexpected character '${s[pos]}' where value expected")
            pos++
            return null
        }
        if (!t.quoted) {
            val save = pos
            val saveLine = line
            skipWs()
            if (pos < s.length && s[pos] == '{') { pos++; return parseBlock(t.text) }
            pos = save; line = saveLine
        }
        return makeScalar(t)
    }

    companion object {
        private val CP1252: Charset = try {
            Charset.forName("windows-1252")
        } catch (e: Exception) {
            Charsets.ISO_8859_1
        }

        fun parse(text: CharSequence, encoding: String = "UTF-8"): ParseResult {
            val p = ScriptParser(text)
            val list = p.parseEntries(top = true)
            return ParseResult(Block(list), p.errors, p.constants, encoding)
        }

        /** Decode bytes: UTF-8 (BOM optional), falling back to windows-1252 when invalid. Returns (text, encoding). */
        fun decode(bytes: ByteArray): Pair<String, String> {
            var off = 0
            if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) off = 3
            return try {
                val dec = Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                dec.decode(ByteBuffer.wrap(bytes, off, bytes.size - off)).toString() to "UTF-8"
            } catch (e: CharacterCodingException) {
                String(bytes, off, bytes.size - off, CP1252) to "windows-1252"
            }
        }

        fun parseBytes(bytes: ByteArray): ParseResult {
            val (text, enc) = decode(bytes)
            return parse(text, enc)
        }

        fun parseFile(file: File): ParseResult = parseBytes(file.readBytes())
    }
}
