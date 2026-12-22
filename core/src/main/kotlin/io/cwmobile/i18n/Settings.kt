package io.cwmobile.i18n

import com.badlogic.gdx.Gdx
import io.cwmobile.gui.GuiSettings

/** A language the player can pick. [gameFolder] is the folder under `localisation/` of the player's own install. */
enum class Language(val code: String, val gameFolder: String, val nativeName: String) {
    ENGLISH("en", "english", "English"),
    PORTUGUESE("pt", "braz_por", "Português");

    companion object {
        fun fromCode(c: String?): Language = values().firstOrNull { it.code.equals(c, true) || it.gameFolder.equals(c, true) } ?: ENGLISH
    }
}

/** How often the game saves by itself. Measured in in-game days (not real time), see the README for this simplification. */
enum class AutosaveInterval(val code: String, val days: Int) {
    OFF("off", 0),
    MONTHLY("monthly", 30),
    QUARTERLY("quarterly", 91),
    HALF_YEARLY("halfyear", 182),
    YEARLY("yearly", 365);

    fun next(): AutosaveInterval = values()[(ordinal + 1) % values().size]

    companion object {
        fun fromCode(c: String?): AutosaveInterval = values().firstOrNull { it.code == c } ?: QUARTERLY
    }
}

/** Tiny key/value store so settings can be saved on a phone (libgdx preferences) and tested on the JVM (memory). */
interface PrefStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun flush()
}

class MemoryPrefs : PrefStore {
    val map = HashMap<String, String>()
    override fun get(key: String): String? = map[key]
    override fun put(key: String, value: String) { map[key] = value }
    override fun flush() {}
}

/** libgdx preferences (SharedPreferences on Android). Failures are ignored: settings are a convenience. */
class GdxPrefs(private val name: String = "cwmobile-settings") : PrefStore {
    private val prefs by lazy { Gdx.app.getPreferences(name) }
    override fun get(key: String): String? = try { prefs.getString(key, "").takeIf { it.isNotEmpty() } } catch (_: Throwable) { null }
    override fun put(key: String, value: String) { try { prefs.putString(key, value) } catch (_: Throwable) {} }
    override fun flush() { try { prefs.flush() } catch (_: Throwable) {} }
}

/**
 * All player settings in one place: language, UI scale, auto-pause, autosave interval, sound switch (a placeholder, the engine
 * has no audio yet) and whether the first-run hints were shown. [store] is swapped by the tests.
 */
object Settings {
    var store: PrefStore = GdxPrefs()

    var language: Language = Language.ENGLISH
        set(v) { field = v; Tr.lang = v }
    var autosave: AutosaveInterval = AutosaveInterval.QUARTERLY
    /** How many rotating autosave files are kept (1..5); the newest is auto_1. Engine choice (the PC keeps a rolling set of autosaves too, the count is its own). */
    var autosaveKeep: Int = 3
    /** Placeholder: nothing plays sound yet, the switch is saved so the future audio layer can read it. */
    var soundOn: Boolean = true
    var hintsSeen: Boolean = false

    /** Device language to start with when nothing is saved: Portuguese devices start in Portuguese. */
    fun defaultLanguage(): Language = if (java.util.Locale.getDefault().language.equals("pt", true)) Language.PORTUGUESE else Language.ENGLISH

    fun load() {
        val s = store
        language = s.get("language")?.let { Language.fromCode(it) } ?: defaultLanguage()
        System.getProperty("cw.lang")?.let { language = Language.fromCode(it) }
        autosave = AutosaveInterval.fromCode(s.get("autosave"))
        autosaveKeep = (s.get("autosaveKeep")?.toIntOrNull() ?: 3).coerceIn(1, 5)
        soundOn = s.get("soundOn")?.let { it == "true" } ?: true
        hintsSeen = s.get("hintsSeen") == "true"
        GuiSettings.autoPause = s.get("autoPause")?.let { it == "true" } ?: true
        GuiSettings.factor = s.get("uiFactor")?.toFloatOrNull()?.takeIf { it.isFinite() } ?: 1f
        System.getProperty("cw.uiScale")?.toFloatOrNull()?.takeIf { it.isFinite() }?.let { GuiSettings.factor = it }
        if (System.getProperty("cw.hints") != null) hintsSeen = System.getProperty("cw.hints") == "seen"
    }

    fun save() {
        val s = store
        s.put("language", language.code)
        s.put("autosave", autosave.code)
        s.put("autosaveKeep", autosaveKeep.toString())
        s.put("soundOn", soundOn.toString())
        s.put("hintsSeen", hintsSeen.toString())
        s.put("autoPause", GuiSettings.autoPause.toString())
        s.put("uiFactor", GuiSettings.factor.toString())
        s.flush()
    }
}
