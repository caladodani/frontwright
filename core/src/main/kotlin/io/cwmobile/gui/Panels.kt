package io.cwmobile.gui

import io.cwmobile.data.GameData
import io.cwmobile.game.GameSession
import io.cwmobile.map.MapModel

/** Everything a feature panel needs from the running game. */
class PanelEnv(
    val view: GuiView,
    val lib: GuiLibrary,
    val data: GameData,
    val session: GameSession,
    val model: MapModel,
    val toast: (String) -> Unit,
    val close: () -> Unit,
    val openCountry: (String) -> Unit,
    /** The war simulation (null while the unit world is still being built). */
    val war: () -> io.cwmobile.military.WarSim? = { null },
    /** The economy simulation (null while the unit world is still being built). */
    val economy: () -> io.cwmobile.economy.EconomySim? = { null },
    /** The land systems (designer, doctrines, commanders, experience); null while the unit world is still being built. */
    val land: () -> io.cwmobile.military.LandSystems? = { null },
    /** Open another feature panel by id (for example the doctrine window from the officers window). */
    val open: (String) -> Unit = {},
    /** The navy and air world (aircraft designs, wings, intel); null until it is built. */
    val air: () -> io.cwmobile.navalair.NavalAirWorld? = { null },
)

/**
 * A full-screen feature panel built from one window of a game .gui file. The tree is built lazily on first [show];
 * if the file or window is missing the panel reports itself unavailable and the caller shows a toast instead.
 */
abstract class GuiPanel(protected val env: PanelEnv, val id: String, private val file: String, private val window: String) {
    var root: GuiNode? = null
        private set
    private var tried = false
    val shown get() = root?.visible == true
    protected val data get() = env.data
    protected val session get() = env.session
    protected val loc get() = env.data.localisation

    /** Names of nodes to hide because the phone port does not need or support them. */
    protected open val hidden: List<String> = emptyList()

    /** Build windows with drag_scroll as pannable containers. */
    protected open val scrolling: Boolean = false

    /** Build [root]; return false when the .gui is not available. */
    fun ensure(): Boolean {
        if (root != null) return true
        if (tried) return false
        tried = true
        try {
            if (!env.lib.loadFile(file)) return false
            env.lib.scrollContainers = scrolling
            val r = try { env.lib.build(window) } finally { env.lib.scrollContainers = false } ?: return false
            root = r
            r.hideAll(*hidden.toTypedArray())
            r.visible = false
            env.view.add(r)
            // anything without a handler says so rather than doing nothing
            r.walk { n -> if (n is ButtonNode && n.onClick == null && n.name.isNotEmpty()) n.onClick = { env.toast(pretty(n.name) + ": not available yet") } }
            for (n in listOf("close_button", "close", "back_button", "exit_button")) r.button(n)?.onClick = { env.close() }
            r.center()
            r.fitWindow = true
            build(r)
            if (System.getProperty("cw.dumpGui") != null) r.walk { n ->
                val extra = if (n is TextNode) " text='${n.markup}'" else if (n is IconNode) " sprite=${n.sprite}" else ""
                com.badlogic.gdx.Gdx.app.log("CwDump", "$id ${n.javaClass.simpleName} ${n.name} x=${n.x} y=${n.y} vis=${n.visible}$extra")
            }
            return true
        } catch (t: Throwable) {
            com.badlogic.gdx.Gdx.app.error("CwMobile", "Panel $id failed", t)
            root = null
            return false
        }
    }

    /** One-time bindings after the tree is built. */
    protected open fun build(r: GuiNode) {}

    /** Refresh data bindings; called on every show and then occasionally. */
    open fun refresh() {}

    fun show(): Boolean {
        if (!ensure()) return false
        root?.visible = true
        refresh()
        return true
    }

    /** Extra top-level windows that belong to this panel (side lists, pickers); hidden with it. A child outside its parent box would not get taps. */
    protected val extras = ArrayList<GuiNode>()

    protected fun addExtra(n: GuiNode) { env.view.add(n); extras.add(n) }
    protected fun removeExtra(n: GuiNode) { env.view.remove(n); extras.remove(n) }

    open fun hide() { root?.visible = false; for (x in extras) x.visible = false }

    /** Called every frame while shown. */
    open fun tick(delta: Float) {}

    protected fun pretty(n: String) = n.removeSuffix("_button").replace('_', ' ').replaceFirstChar { it.uppercase() }

    protected fun lc(key: String, fallback: String = key) = loc.display(key, fallback)
}

/**
 * Opens a window of a .gui exactly as the game lays it out, with no data bound. Used for the panels that are placeholders:
 * the optional [note] is drawn along the bottom edge so it is clear that nothing here can be changed yet.
 */
class PlainPanel(env: PanelEnv, id: String, file: String, window: String, override val hidden: List<String> = emptyList(), private val note: String? = null, private val noteOnTop: Boolean = false) :
    GuiPanel(env, id, file, window) {
    override fun build(r: GuiNode) {
        if (note == null) return
        val t = TextNode("cw_read_only_note")
        t.font = "hoi_18mbs"; t.markup = "§Y$note§!"; t.align = 1; t.wrap = true; t.fixedSize = true
        t.orient = Anchor.CENTER_DOWN; t.origo = Anchor.CENTER_DOWN
        t.maxW = 460f; t.maxH = 44f; t.wDim = Dim(460f, false); t.hDim = Dim(44f, false)
        t.y = -10f
        if (noteOnTop) { t.orient = Anchor.UPPER_LEFT; t.origo = Anchor.UPPER_LEFT; t.x = 12f; t.y = 50f; t.maxW = 300f; t.wDim = Dim(300f, false) }
        r.add(t)
    }
}
