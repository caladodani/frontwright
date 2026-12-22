package io.cwmobile.game

import io.cwmobile.data.Focus
import io.cwmobile.data.GameData
import io.cwmobile.gui.LocContext
import io.cwmobile.gui.LocFormatter

/**
 * Localised focus names and descriptions the way the game resolves them: the key is the focus' `text =` field when it has
 * one, otherwise its id; the description is `<key>_desc`. Text goes through [LocFormatter], so nested `$KEY$` references
 * and scripted localisation (`[GetAutobahnName]`, `[Root.GetX]`) are resolved for the player country's government.
 */
class FocusNames(private val data: GameData, private val fmt: LocFormatter = LocFormatter(data.localisation)) {
    fun key(f: Focus): String = f.raw.string("text") ?: f.id

    private fun ctx(tag: String, date: java.time.LocalDate?, completed: () -> Set<String>) =
        LocContext(data, date ?: java.time.LocalDate.of(1936, 1, 1), completed = completed).also { it.scopes["Root"] = tag }

    /** Markup (colour codes kept); empty when the key does not exist. */
    fun nameMarkup(f: Focus, tag: String, date: java.time.LocalDate? = null, completed: () -> Set<String> = { emptySet() }): String {
        val raw = data.localisation.raw(key(f)) ?: return ""
        return fmt.format(raw, ctx(tag, date, completed)).trim()
    }

    /** Plain single-string name; the focus id when nothing resolves. */
    fun name(f: Focus, tag: String, date: java.time.LocalDate? = null, completed: () -> Set<String> = { emptySet() }): String {
        val s = LocFormatter.plain(nameMarkup(f, tag, date, completed)).trim()
        return s.ifBlank { f.id }
    }

    fun descMarkup(f: Focus, tag: String, date: java.time.LocalDate? = null, completed: () -> Set<String> = { emptySet() }): String {
        val raw = data.localisation.raw(key(f) + "_desc") ?: return ""
        return fmt.format(raw, ctx(tag, date, completed)).trim()
    }

    fun desc(f: Focus, tag: String): String = LocFormatter.plain(descMarkup(f, tag))
}
