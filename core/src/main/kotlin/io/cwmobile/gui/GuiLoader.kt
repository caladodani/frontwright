package io.cwmobile.gui

import io.cwmobile.data.DataRoot
import io.cwmobile.script.Block
import io.cwmobile.script.Node
import io.cwmobile.script.Scalar

/** Case-insensitive helpers: .gui files mix `Orientation`, `orientation`, `ORIENTATION`... */
internal fun Block.ci(key: String): Value2? {
    for (e in entries) {
        val k = e.key ?: continue
        if (k.equals(key, true)) return Value2(e.value)
    }
    return null
}

internal class Value2(val v: io.cwmobile.script.Value) {
    val scalar: String? get() = (v as? Scalar)?.text
    val block: Block? get() = v as? Block
}

internal fun Block.cs(vararg keys: String): String? {
    for (k in keys) ci(k)?.scalar?.let { return it }
    return null
}

internal fun Block.cb(key: String): Block? = ci(key)?.block

internal fun Block.cyes(key: String): Boolean = cs(key)?.let { it == "yes" || it == "true" || it == "1" } ?: false

/**
 * Parses interface .gui files into [GuiNode] trees. A library keeps parsed files; call [build] with the name of a top-level
 * window to get a fresh tree (buildable many times, e.g. for list items).
 */
class GuiLibrary(val root: DataRoot, private val formatter: LocFormatter?, private val locCtx: LocContext) {
    private val windows = HashMap<String, Pair<String, Block>>()
    private val loadedFiles = HashSet<String>()
    var errors = 0
        private set

    /** When true, windows with `drag_scroll` become [ScrollContainerNode]s (used by panels that need panning). */
    var scrollContainers = false

    /** Parse one .gui file (path relative to the data root) and register its top-level windows. Returns false if missing. */
    fun loadFile(rel: String): Boolean {
        if (!loadedFiles.add(rel)) return true
        val f = root.dir?.let { root.file(rel) }
        if (f == null || !f.isFile) return false
        val res = try { root.parse(f) } catch (t: Throwable) { errors++; return false }
        errors += res.errors.size
        val top = res.root.entries.firstOrNull { it.key.equals("guiTypes", true) }?.block ?: return true
        for (e in top.entries) {
            val key = e.key ?: continue
            val b = e.block ?: continue
            val name = b.cs("name") ?: continue
            windows[name.lowercase()] = key to b
        }
        return true
    }

    fun has(name: String) = windows.containsKey(name.lowercase())

    /** Build the top-level window [name] (loaded from any file registered so far). */
    fun build(name: String): GuiNode? {
        val (key, b) = windows[name.lowercase()] ?: return null
        return buildNode(key, b)
    }

    private fun localise(t: String): String = formatter?.key(t, locCtx) ?: t

    fun buildNode(key0: String, b: Block): GuiNode? {
        val key = key0.lowercase()
        val name = b.cs("name") ?: ""
        val node: GuiNode = when (key) {
            "containerwindowtype", "windowtype", "dropdownboxtype", "expandedwindow" -> (if (scrollContainers && b.ci("drag_scroll") != null) ScrollContainerNode("container", name) else ContainerNode("container", name)).also { c ->
                c.background = b.cb("background")?.let { bg -> bg.cs("quadTextureSprite", "spriteType") }
                    ?: b.cs("background", "backGround")?.takeIf { it.isNotEmpty() }
            }
            "icontype" -> IconNode(name).also { i ->
                i.sprite = b.cs("spriteType", "quadTextureSprite")
                i.rawFrame = b.cs("frame")?.toIntOrNull() ?: 0
                i.frame = (i.rawFrame - 1).coerceAtLeast(0)
                i.scale = b.cs("scale")?.toFloatOrNull() ?: 1f
            }
            "buttontype", "guibuttontype", "checkboxtype", "expandbutton" -> ButtonNode(name).also { n ->
                n.sprite = b.cs("quadTextureSprite", "spriteType")
                n.checkbox = key == "checkboxtype"
                n.scale = b.cs("scale")?.toFloatOrNull() ?: 1f
                n.font = b.cs("buttonFont") ?: b.cs("font")
                b.cs("buttonText")?.takeIf { it.isNotEmpty() }?.let { n.text = it; n.textMarkup = localise(it) }
            }
            "instanttextboxtype", "textboxtype", "editboxtype" -> TextNode(name).also { t ->
                t.font = b.cs("font")
                val raw = b.cs("text")
                if (raw != null) t.markup = localise(raw)
                t.align = when (b.cs("format")?.lowercase()) { "center", "centre" -> 1; "right" -> 2; else -> 0 }
                t.valign = when (b.cs("vertical_alignment")?.lowercase()) { "center", "centre" -> 1; "bottom", "center_down" -> 2; else -> 0 }
                t.maxW = b.cs("maxWidth")?.toFloatOrNull() ?: 0f
                t.maxH = b.cs("maxHeight")?.toFloatOrNull() ?: 0f
                t.fixedSize = b.cyes("fixedsize")
                t.wrap = key != "instanttextboxtype"
                b.cb("borderSize")?.let { bs -> t.borderX = bs.cs("x")?.toFloatOrNull() ?: 0f; t.borderY = bs.cs("y")?.toFloatOrNull() ?: 0f }
                if (key == "editboxtype") t.backgroundSprite = b.cs("quadTextureSprite")
            }
            "gridboxtype" -> GridNode(name).also { g ->
                b.cb("slotsize")?.let { s -> g.slotW = dim(s, "width", "x")?.v ?: 0f; g.slotH = dim(s, "height", "y")?.v ?: 0f }
                g.maxPerRow = (b.cs("max_slots_horizontal")?.toIntOrNull() ?: if (b.cyes("add_horizontal")) 100 else 1).coerceAtLeast(1)
                g.format = Anchor.parse(b.cs("format"))
            }
            "listboxtype", "smoothlistboxtype" -> ListNode("list", name).also { l -> l.spacing = b.cs("spacing")?.toFloatOrNull() ?: 0f }
            "overlappingelementsboxtype" -> ListNode("overlap", name).also { l ->
                l.horizontal = true; l.spacing = b.cs("spacing")?.toFloatOrNull() ?: 0f
            }
            "scrollbartype", "extendedscrollbartype" -> ScrollbarNode(key, name).also { s ->
                s.slider = b.cs("slider"); s.track = b.cs("track")
            }
            "positiontype" -> PositionNode(name)
            else -> return null
        }
        applyCommon(node, b)
        for (e: Node in b.entries) {
            val k = e.key ?: continue
            val cb = e.block ?: continue
            val c = buildNode(k, cb) ?: continue
            node.add(c)
        }
        return node
    }

    private fun dim(b: Block, vararg keys: String): Dim? {
        for (k in keys) b.cs(k)?.let { s -> Dim.parse(s.replace("%%", "%"))?.let { return it } }
        return null
    }

    private fun applyCommon(n: GuiNode, b: Block) {
        b.cb("position")?.let { p -> n.x = p.cs("x")?.toFloatOrNull() ?: 0f; n.y = p.cs("y")?.toFloatOrNull() ?: 0f }
        b.cb("size")?.let { s -> n.wDim = dim(s, "width", "x"); n.hDim = dim(s, "height", "y") }
        if (n is TextNode) {
            if (n.wDim == null && n.maxW > 0f) n.wDim = Dim(n.maxW, false)
            if (n.hDim == null && n.maxH > 0f) n.hDim = Dim(n.maxH, false)
        }
        n.orient = Anchor.parse(b.cs("orientation"))
        n.origo = Anchor.parse(b.cs("origo"))
        // `centerPosition = yes`: the position is the CENTRE of the element, not its top-left corner
        if (b.cs("centerposition")?.lowercase() == "yes" && b.cs("origo") == null) n.origo = Anchor.CENTER
        n.clipping = if (n is ListNode || n is ScrollContainerNode) true else b.cyes("clipping")
        n.alwaysTransparent = b.cyes("alwaystransparent")
        n.tooltip = b.cs("pdx_tooltip", "tooltip")?.takeIf { it.isNotEmpty() }
        n.shortcut = b.cs("shortcut")
    }
}
