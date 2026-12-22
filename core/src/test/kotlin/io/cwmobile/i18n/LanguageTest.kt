package io.cwmobile.i18n

import io.cwmobile.data.DataRoot
import io.cwmobile.data.GameData
import io.cwmobile.data.Localisation
import io.cwmobile.game.AutosavePolicy
import io.cwmobile.game.SaveData
import io.cwmobile.gui.GuiSettings
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class LanguageTest {
    private val root = DataRoot.fromSystemProperty()

    @AfterEach fun reset() { Tr.lang = Language.ENGLISH; Settings.store = MemoryPrefs(); GuiSettings.factor = 1f; GuiSettings.autoPause = true }

    // ------------------------------------------------------------------ localisation loader and fallback

    @Test
    fun fallbackAnswersMissingKeysInEnglish() {
        val l = Localisation(mapOf("A" to "Olá", "B" to "Com \$A\$"), mapOf("A" to "Hello", "C" to "Only English"))
        assertEquals("Olá", l.display("A"))          // the chosen language wins
        assertEquals("Only English", l.display("C")) // missing: English
        assertEquals("Com Olá", l.display("B"))
        assertTrue(l.isFallback("C")); assertFalse(l.isFallback("A"))
        assertTrue(l.has("C")); assertEquals("ZZ", l.display("ZZ"))
        assertEquals(4, l.size)
    }

    @Test
    fun nestedReferenceFallsBackToo() {
        val l = Localisation(mapOf("T" to "Titulo \$X\$"), mapOf("X" to "english part"))
        assertEquals("Titulo english part", l.display("T"))
    }

    @Test
    fun missingLanguageFolderUsesWholeEnglish() {
        assumeTrue(root.isValid, "Game install not present; skipping")
        val l = Localisation.load(root, "no_such_language")
        assertEquals("english", l.language)
        assertEquals("Political Power", l.display("POLITICAL_POWER"))
    }

    @Test
    fun brazilianPortugueseFromTheInstall() {
        assumeTrue(root.isValid, "Game install not present; skipping")
        assumeTrue(root.file("localisation/braz_por").isDirectory, "no braz_por localisation; skipping")
        val pt = Localisation.load(root, "braz_por")
        assertEquals("braz_por", pt.language)
        assertEquals("Poder político", pt.display("POLITICAL_POWER"))
        assertEquals("Estabilidade", pt.display("STABILITY"))
        // accents survive the reader
        assertTrue(pt.display("MANPOWER").contains("ã"), pt.display("MANPOWER"))
        assertTrue(pt.size > 100_000, "size ${pt.size}")
        for (k in listOf("GER", "FRA", "POL", "STATE_64")) assertNotEquals(k, pt.display(k), k)
        val en = Localisation.load(root, "english")
        assertTrue(pt.fallbackSize in 0..en.size, "fallback ${pt.fallbackSize}")
        // every English key can be shown: the Portuguese texts plus the fallback answer them all
        val lacking = listOf("GER", "ENG", "POLITICAL_POWER", "START_FOCUS").filter { !pt.has(it) }
        assertEquals(emptyList(), lacking)
    }

    @Test
    fun gameDataSwitchesLanguage() {
        assumeTrue(root.isValid && root.file("localisation/braz_por").isDirectory, "no install or braz_por; skipping")
        val d = GameData(root, "english")
        assertEquals("Political Power", d.localisation.display("POLITICAL_POWER"))
        d.reloadLocalisation("braz_por")
        assertEquals("braz_por", d.language)
        assertEquals("Poder político", d.localisation.display("POLITICAL_POWER"))
        assertEquals(d.localisation.display("GER"), d.countryName("GER"))
    }

    // ------------------------------------------------------------------ engine translation table

    @Test
    fun tableHasNoDuplicatesAndKeepsPlaceholders() {
        val seen = HashSet<String>()
        for ((k, v) in TrPt.entries) {
            assertTrue(seen.add(k), "duplicate key: $k")
            if (k.contains("{}")) assertTrue(v.contains("{"), "translation of a pattern needs its placeholders: $k")
            else assertFalse(v.contains("{}"), "plain key with a placeholder in its translation: $k")
        }
    }

    @Test
    fun englishIsLeftAlone() {
        Tr.lang = Language.ENGLISH
        assertEquals("Create army", Tr.auto("Create army"))
        assertEquals("Army 3", Tr.auto("Army 3"))
    }

    @Test
    fun exactPatternSegmentAndLabelRules() {
        Tr.lang = Language.PORTUGUESE
        assertEquals("Criar exército", Tr.auto("Create army"))
        assertEquals("Exército 3", Tr.auto("Army 3"))
        assertEquals("Grupo de exércitos 2", Tr.auto("Army group 2"))
        // colour codes at both ends are kept
        assertEquals("§YPoder político§!", Tr.auto("§YPolitical power§!"))
        // a capture that is itself an engine word is translated
        assertEquals("Contra: todos", Tr.auto("Vs: all"))
        // fragments joined by spaces: each fragment is translated on its own
        assertEquals("Exército 1   30 div   Defender vs todos   suprimento 90%", Tr.auto("Army 1   30 div   Defend vs all   supply 90%"))
        // several lines
        assertEquals("Salvar\nCarregar", Tr.auto("Save\nLoad"))
        // "label: value": the label alone
        assertEquals("Estabilidade: 55%", Tr.auto("Stability: 55%"))
        // unknown text stays English (documented fallback) and game text is untouched
        assertEquals("Something nobody translated", Tr.auto("Something nobody translated"))
        assertEquals("Poder político", Tr.auto("Poder político"))
        assertEquals("EM GUERRA com Alemanha   Batalhas: 2", Tr.auto("AT WAR with Alemanha   Battles: 2"))
        assertEquals("Jogo carregado - pausado (toque em jogar, velocidade 3 salva)", Tr.fmt("Game loaded - paused (press play, speed {} saved)", 3))
    }

    @Test
    fun datesInBothLanguages() {
        val d = LocalDate.of(1936, 3, 15)
        Tr.lang = Language.ENGLISH
        assertEquals("15 Mar 1936", Tr.date(d)); assertEquals("15 March 1936", Tr.date(d, true))
        Tr.lang = Language.PORTUGUESE
        assertEquals("15 mar 1936", Tr.date(d)); assertEquals("15 de março de 1936", Tr.date(d, true))
        assertEquals("fev", Tr.month(2, false))
    }

    @Test
    fun portugueseAccentsExistInTheEngineFont() {
        // the code-built widgets use the built-in Liberation Sans 15 of libgdx; every character of the table must be a glyph of it (else UiKit.safe strips accents)
        val fnt = javaClass.classLoader.getResourceAsStream("com/badlogic/gdx/utils/lsans-15.fnt")?.bufferedReader()?.readText()
        assumeTrue(fnt != null, "font resource not on the test classpath")
        val ids = Regex("char id=(\\d+)").findAll(fnt!!).map { it.groupValues[1].toInt() }.toSet()
        val missing = TrPt.entries.flatMap { (_, v) -> v.toList() }.filter { it != '\n' && it != '§' && it.code !in ids }.toSet()
        assertTrue(missing.isEmpty(), "characters without a glyph in the built-in font: $missing")
    }

    // ------------------------------------------------------------------ settings

    @Test
    fun settingsRoundTrip() {
        val store = MemoryPrefs(); Settings.store = store
        Settings.language = Language.PORTUGUESE
        Settings.autosave = AutosaveInterval.YEARLY
        Settings.soundOn = false
        Settings.hintsSeen = true
        GuiSettings.factor = 1.3f
        GuiSettings.autoPause = false
        Settings.save()
        // a fresh process: defaults first, then load
        Settings.language = Language.ENGLISH; Settings.autosave = AutosaveInterval.OFF; Settings.soundOn = true; Settings.hintsSeen = false
        GuiSettings.factor = 1f; GuiSettings.autoPause = true
        Settings.load()
        assertEquals(Language.PORTUGUESE, Settings.language)
        assertEquals(Language.PORTUGUESE, Tr.lang, "choosing a language switches the engine strings")
        assertEquals(AutosaveInterval.YEARLY, Settings.autosave)
        assertFalse(Settings.soundOn); assertTrue(Settings.hintsSeen)
        assertEquals(1.3f, GuiSettings.factor); assertFalse(GuiSettings.autoPause)
    }

    @Test
    fun settingsDefaultsAndBadValues() {
        val store = MemoryPrefs(); Settings.store = store
        store.put("autosave", "nonsense"); store.put("uiFactor", "99"); store.put("language", "klingon")
        Settings.load()
        assertEquals(Language.ENGLISH, Settings.language)
        assertEquals(AutosaveInterval.QUARTERLY, Settings.autosave)
        assertEquals(GuiSettings.MAX, GuiSettings.factor)
        assertTrue(Settings.soundOn); assertFalse(Settings.hintsSeen)
        assertEquals(Language.PORTUGUESE, Language.fromCode("braz_por"))
        var x = AutosaveInterval.OFF
        repeat(AutosaveInterval.values().size) { x = x.next() }
        assertEquals(AutosaveInterval.OFF, x, "next() cycles through every interval")
    }

    @Test
    fun nonFiniteScaleIsIgnored() {
        val store = MemoryPrefs(); Settings.store = store
        for (bad in listOf("NaN", "Infinity", "-Infinity", "abc")) {
            store.put("uiFactor", bad); Settings.load()
            assertTrue(GuiSettings.factor.isFinite() && GuiSettings.factor in GuiSettings.MIN..GuiSettings.MAX, bad)
        }
    }

    // ------------------------------------------------------------------ autosave

    @Test
    fun autosavePolicy() {
        val p = AutosavePolicy()
        val q = AutosaveInterval.QUARTERLY
        assertFalse(p.due(q, 1000), "the first call starts the count")
        assertFalse(p.due(q, 1000 + 90))
        assertTrue(p.due(q, 1000 + 91))
        assertFalse(p.due(q, 1000 + 91 + 5), "counts from the last autosave")
        assertTrue(p.due(q, 1000 + 91 + 91))
        assertFalse(p.due(AutosaveInterval.OFF, 1_000_000))
        assertFalse(p.due(AutosaveInterval.MONTHLY, 1_000_010))
        assertTrue(p.due(AutosaveInterval.MONTHLY, 1_000_040))
        // loading an older save puts the date back: restart the count there
        p.reset(500)
        assertFalse(p.due(q, 520)); assertTrue(p.due(q, 591))
        assertFalse(p.due(q, 100), "a date before the last autosave restarts the count")
    }

    @Test
    fun saveCarriesItsWallClockTime() {
        val sv = SaveData("POR", null, 1936, 1, 2, 10.0, emptyList(), null, 0, 3, savedAt = 1234567890123L)
        assertEquals(1234567890123L, SaveData.fromJson(sv.toJson())!!.savedAt)
        assertEquals(0L, SaveData.fromJson(sv.copy(savedAt = 0).toJson())!!.savedAt)
    }

    @Test
    fun topBarTooltipAndOfferTextsAreTranslated() {
        Tr.lang = Language.PORTUGUESE
        assertEquals("§YFábricas§!\nCivis 6\nMilitares 2\nNavais 0", Tr.auto("§YFactories§!\nCivilian 6\nMilitary 2\nNaval 0"))
        assertEquals("1.5 (+0.50 por dia)", Tr.auto("1.5 (+0.50 per day)"))
        assertEquals("Grã-Bretanha convida você a entrar na facção dela.", Tr.auto("Grã-Bretanha invites you to join its faction."))
        assertEquals("EM GUERRA com Alemanha, Itália +2   Batalhas: 3", Tr.auto("AT WAR with Alemanha, Itália +2   Battles: 3"))
        Tr.lang = Language.ENGLISH
        assertEquals("AT WAR with X", Tr.auto("AT WAR with X"))
    }
}
