package io.cwmobile.data

/**
 * Lazily-loaded facade over all loaders. Each section is parsed on first access and cached,
 * so a phone only pays for what a screen needs. [preloadAll] loads everything (for timing / splash).
 */
class GameData(val root: DataRoot, language: String = "english") {

    /** Folder of `localisation/` the game text is read from (`english`, `braz_por`); change it with [reloadLocalisation]. */
    @Volatile var language: String = language
        private set

    val tags: Map<String, String> by lazy { CountryTags.load(root) }
    val countries: Map<String, CountryDef> by lazy { Countries.load(root, tags) }
    val states: Map<Int, StateDef> by lazy { States.load(root) }
    val provinces: List<ProvinceDef> by lazy { Provinces.load(root) }
    val strategicRegions: List<StrategicRegion> by lazy { StrategicRegions.load(root) }
    val focusTrees: FocusTrees by lazy { FocusLoader.load(root) }
    val ideologies: List<Ideology> by lazy { Ideologies.load(root) }
    val bookmarks: List<Bookmark> by lazy { Bookmarks.load(root) }
    val events: Map<String, EventDef> by lazy { Events.load(root) }
    val ideas: Map<String, IdeaDef> by lazy { Ideas.load(root) }
    val dynamicModifiers: Map<String, io.cwmobile.script.Block> by lazy { DynamicModifiers.load(root) }
    val scriptedEffects: Map<String, io.cwmobile.script.Block> by lazy { io.cwmobile.fx.ScriptLib.load(root, "common/scripted_effects") }
    val scriptedTriggers: Map<String, io.cwmobile.script.Block> by lazy { io.cwmobile.fx.ScriptLib.load(root, "common/scripted_triggers") }
    val buildingDefs: BuildingDefs by lazy { BuildingDefs.load(root) }
    val techs: Map<String, TechDef> by lazy { Techs.load(root) }
    val equipment: Map<String, EquipmentDef> by lazy { Military.loadEquipment(root) }
    fun oob(tag: String): CountryOob? = Military.loadOob(root, tag)
    val decisions: Decisions.Loaded by lazy { Decisions.load(root) }
    val subUnits: Map<String, SubUnitDef> by lazy { Military.loadSubUnits(root) }
    val scriptedLoc: ScriptedLoc by lazy { ScriptedLoc.load(root) }
    @Volatile private var loc: Localisation? = null

    /** All game text in the chosen language, with English for the keys that language lacks. Loaded on first use. */
    val localisation: Localisation
        get() = loc ?: synchronized(this) { loc ?: Localisation.load(root, language).also { loc = it } }

    /** Switch the game text to [folder] (a `localisation/` sub folder). Caches built from the old texts are the caller's to clear. */
    fun reloadLocalisation(folder: String) {
        // build the new texts first and swap them in at once: readers on the render thread keep the old texts meanwhile and never block
        val fresh = Localisation.load(root, folder)
        synchronized(this) { language = folder; loc = fresh }
    }

    private val historyIndex by lazy { CountryHistory.index(root) }
    private val starts = java.util.concurrent.ConcurrentHashMap<String, CountryStart>()

    /** Country start data as of [date], cached per tag and date (a 1939 bookmark used to re-parse the history file at every trigger test: 170 ms per bypass check on the phone). */
    private val datedStarts = java.util.concurrent.ConcurrentHashMap<Pair<String, GameDate>, java.util.Optional<CountryStart>>()
    fun countryStart(tag: String, date: GameDate = GameDate.START_1936): CountryStart? {
        if (date == GameDate.START_1936) starts[tag]?.let { return it }
        val c = datedStarts.getOrPut(tag to date) { java.util.Optional.ofNullable(CountryHistory.load(root, tag, date, historyIndex)) }.orElse(null) ?: return null
        if (date == GameDate.START_1936) starts[tag] = c
        return c
    }

    /** Tags that have a history/countries file (i.e. playable start data). */
    fun historyTags(): Set<String> = historyIndex.keys

    /** Display name of a country tag (localisation `TAG`), falling back to the tag. */
    fun countryName(tag: String): String = nameOverride?.invoke(tag) ?: localisation.display(tag)

    /** Names of countries made during play (civil war tags); set by the script world. */
    @Volatile var nameOverride: ((String) -> String?)? = null

    /** Force-load every section; returns elapsed milliseconds per section name. */
    fun preloadAll(): Map<String, Long> {
        val t = LinkedHashMap<String, Long>()
        fun <T> time(name: String, f: () -> T) {
            val t0 = System.nanoTime(); f(); t[name] = (System.nanoTime() - t0) / 1_000_000
        }
        time("tags") { tags }
        time("countries") { countries }
        time("provinces") { provinces }
        time("states") { states }
        time("strategicRegions") { strategicRegions }
        time("focusTrees") { focusTrees }
        time("ideologies") { ideologies }
        time("bookmarks") { bookmarks }
        time("countryStarts") { CountryHistory.loadAll(root).forEach { (k, v) -> starts[k] = v } }
        time("localisation") { localisation }
        return t
    }
}
