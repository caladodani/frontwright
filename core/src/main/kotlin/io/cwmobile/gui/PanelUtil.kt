package io.cwmobile.gui

/** Small binding helpers shared by the screens that are built from .gui files. */
fun GuiNode.setText(name: String, markup: String) { (find(name) as? TextNode)?.setText(markup) }
fun GuiNode.hideAll(vararg names: String) { for (n in names) findAll(n).forEach { it.visible = false } }
fun GuiNode.button(name: String): ButtonNode? = find(name) as? ButtonNode
fun GuiNode.icon(name: String): IconNode? = find(name) as? IconNode

/** Place a top-level window against the right edge of the screen, [top] gui units from the top. */
fun GuiNode.dockRight(margin: Float, top: Float) {
    orient = Anchor.UPPER_RIGHT; origo = Anchor.UPPER_RIGHT; x = -margin; y = top
}

/** Centre a top-level window on the screen. */
fun GuiNode.center(dx: Float = 0f, dy: Float = 0f) {
    orient = Anchor.CENTER; origo = Anchor.CENTER; x = dx; y = dy
}

/** Remove all children of a list/grid so it can be refilled. */
fun GuiNode.clearItems() { children.clear() }
