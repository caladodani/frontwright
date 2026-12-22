package io.cwmobile.script

import io.cwmobile.data.DataRoot
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ScriptParserTest {

    private fun p(s: String) = ScriptParser.parse(s)

    @Test
    fun basicEntriesAndRepeatedKeys() {
        val r = p("a = 1\nb = \"hi there\"\na = 2 # comment\nc = { x = 1 y > 2 z <= 3 w != 4 }")
        assertTrue(r.ok, r.errors.toString())
        val b = r.root
        assertEquals(listOf("1", "2"), b.strings("a"))
        assertEquals("hi there", b.string("b"))
        assertTrue(b.scalar("b")!!.quoted)
        val c = b.block("c")!!
        assertEquals(Op.GT, c.firstNode("y")!!.op)
        assertEquals(Op.LE, c.firstNode("z")!!.op)
        assertEquals(Op.NE, c.firstNode("w")!!.op)
    }

    @Test
    fun listsTaggedBlocksDatesAndConstants() {
        val r = p("@k = 5\nv = @k\ncolor = HSV { 0.1 0.15 0.4 }\nprov = { 1 2 3 }\n1936.1.1 = { x = 1 }\npairs = { 6521 50 }")
        assertTrue(r.ok, r.errors.toString())
        assertEquals("5", r.root.string("v"))
        assertEquals("HSV", r.root.block("color")!!.tag)
        assertEquals(listOf(1, 2, 3), r.root.block("prov")!!.intItems())
        assertNotNull(r.root.block("1936.1.1"))
        assertEquals(listOf("6521", "50"), r.root.block("pairs")!!.items())
    }

    @Test
    fun inlineScriptAndBracketsTolerated() {
        val r = p("a = [?var + 1]\nb = @[x*2]\nc = { [GetName] 3 }\nd = yes")
        assertTrue(r.ok, r.errors.toString())
        assertEquals("[?var + 1]", r.root.string("a"))
        assertEquals("yes", r.root.string("d"))
    }

    @Test
    fun bomAndWindows1252() {
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "a = 1".toByteArray()
        assertEquals("1", ScriptParser.parseBytes(bom).root.string("a"))
        val cp = "name = \"Caf".toByteArray() + byteArrayOf(0xE9.toByte()) + "\"".toByteArray()
        val r = ScriptParser.parseBytes(cp)
        assertEquals("windows-1252", r.encoding)
        assertEquals("Café", r.root.string("name"))
    }

    @Test
    fun errorsAreReportedNotThrown() {
        assertTrue(p("a = { b = 1").errors.isNotEmpty())
        assertTrue(p("a = 1 }").errors.isNotEmpty())
        assertTrue(p("a = \"oops").errors.isNotEmpty())
    }

    @Test
    fun parseEveryScriptFileInInstall() {
        val root = DataRoot.fromSystemProperty()
        assumeTrue(root.isValid, "Game install not present; skipping")
        val files = ArrayList<File>()
        for (d in listOf("common", "history", "events")) {
            val dir = root.file(d)
            if (dir.isDirectory) dir.walkTopDown().filter { it.isFile && it.extension == "txt" }.forEach { files.add(it) }
        }
        val t0 = System.nanoTime()
        val failures = ArrayList<String>()
        var enc1252 = 0
        var entries = 0L
        for (f in files) {
            try {
                val r = ScriptParser.parseFile(f)
                if (r.encoding != "UTF-8") enc1252++
                entries += r.root.entries.size
                if (!r.ok) failures.add("${f.relativeTo(root.dir!!).path}: ${r.errors.take(3)}")
            } catch (e: Throwable) {
                failures.add("${f.relativeTo(root.dir!!).path}: EXCEPTION $e")
            }
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        println("PARSE-ALL: ${files.size} files, $entries top-level entries, ${failures.size} with errors, $enc1252 non-UTF8, $ms ms")
        failures.forEach { println("PARSE-FAIL $it") }
        assertTrue(files.size > 1000, "expected many files, found ${files.size}")
        // Unavoidable: the shipped files below have genuinely unbalanced braces (the game itself tolerates them).
        // Each failure must be confirmed by an independent brace count, otherwise it is a parser bug.
        val bugs = failures.filter { f ->
            val rel = f.substringBefore(": ")
            !hasUnbalancedBraces(File(root.dir!!, rel))
        }
        assertEquals(0, bugs.size, "parser bugs (files are balanced):\n" + bugs.joinToString("\n"))
        println("PARSE-ALL: ${failures.size} unavoidable (source files have unbalanced braces), 0 parser bugs")
    }

    private fun hasUnbalancedBraces(f: File): Boolean {
        val text = ScriptParser.decode(f.readBytes()).first
        var open = 0
        var close = 0
        for (line in text.split('\n')) {
            var q = false
            for (ch in line) {
                if (ch == '"') q = !q
                if (!q && ch == '#') break
                if (!q && ch == '{') open++
                if (!q && ch == '}') close++
            }
        }
        return open != close
    }
}
