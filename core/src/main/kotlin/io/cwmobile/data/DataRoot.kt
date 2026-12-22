package io.cwmobile.data

import io.cwmobile.script.ParseResult
import io.cwmobile.script.ScriptParser
import java.io.File

/**
 * Location of the user's own game data, resolved at runtime.
 *
 * The engine never ships game files. Each platform supplies the root:
 *  - desktop: system property / program argument `cw.dataRoot` (the install path)
 *  - android: `Context.getExternalFilesDir(null)/gamedata` (user pushes files via adb)
 */
class DataRoot(val dir: File?) {

    /** True when the directory exists and looks like a game data root. */
    val isValid: Boolean
        get() = dir != null && dir.isDirectory && missingDirs().isEmpty()

    /** Directories expected under the root that are missing (for user-facing diagnostics). */
    fun missingDirs(): List<String> =
        if (dir == null || !dir.isDirectory) REQUIRED_DIRS
        else REQUIRED_DIRS.filterNot { File(dir, it).isDirectory } +
            REQUIRED_FILES.filterNot { File(dir, it).isFile }

    /** Resolve a path relative to the root (forward slashes). */
    fun file(relative: String): File {
        val base = dir ?: throw IllegalStateException("No data root configured")
        return File(base, relative)
    }

    /** Files with extension [ext] directly inside [relDir] (or below it when [recursive]), sorted by name. */
    fun listFiles(relDir: String, ext: String, recursive: Boolean = false): List<File> {
        val d = file(relDir)
        if (!d.isDirectory) return emptyList()
        val seq = if (recursive) d.walkTopDown().filter { it.isFile } else (d.listFiles()?.asSequence()?.filter { it.isFile } ?: emptySequence())
        return seq.filter { it.extension.equals(ext, ignoreCase = true) }.sortedBy { it.name.lowercase() }.toList()
    }

    /** Parse a script file given relative to the root. Missing file yields an empty, error-free result. */
    fun parse(relative: String): ParseResult = parse(file(relative))

    fun parse(f: File): ParseResult =
        if (f.isFile) ScriptParser.parseFile(f) else ScriptParser.parse("")

    override fun toString(): String = dir?.absolutePath ?: "<unset>"

    companion object {
        const val PROPERTY = "cw.dataRoot"
        val REQUIRED_DIRS = listOf("common", "history", "map", "localisation/english")
        val REQUIRED_FILES = listOf("map/provinces.bmp", "map/definition.csv")

        /** Resolve from the `cw.dataRoot` system property, if set. */
        fun fromSystemProperty(): DataRoot =
            DataRoot(System.getProperty(PROPERTY)?.takeIf { it.isNotBlank() }?.let(::File))
    }
}
