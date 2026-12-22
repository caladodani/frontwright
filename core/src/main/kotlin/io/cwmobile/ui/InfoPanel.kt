package io.cwmobile.ui

import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.Cell
import com.badlogic.gdx.scenes.scene2d.ui.Image
import com.badlogic.gdx.scenes.scene2d.ui.ScrollPane
import com.badlogic.gdx.scenes.scene2d.ui.Table
import kotlin.math.min

/** Right-docked, scrollable info panel with a fixed content width (so wrapped labels never widen the layout). */
class InfoPanel(private val kit: UiKit) {
    val table = Table()
    private val scroll = ScrollPane(table, kit.skin)
    private lateinit var cell: Cell<*>
    private val pad = 10f * kit.s

    var width = 0f
        private set
    val isOpen: Boolean get() = width > 0f
    val contentW: Float get() = (width - 2f * pad - 12f * kit.s).coerceAtLeast(50f)

    init {
        table.touchable = Touchable.enabled
        table.background = kit.tint(kit.panel)
        table.top().left()
        scroll.setScrollingDisabled(true, false)
        scroll.setFadeScrollBars(false)
        scroll.setOverscroll(false, false)
    }

    fun attach(body: Table) {
        cell = body.add(scroll).width(0f).growY()
    }

    fun begin(stageWidth: Float) {
        table.clear()
        table.pad(pad)
        width = min(stageWidth * 0.42f, 400f * kit.s)
        cell.width(width)
        table.invalidateHierarchy()
    }

    fun resize(stageWidth: Float) {
        if (isOpen) { width = min(stageWidth * 0.42f, 400f * kit.s); cell.width(width); table.invalidateHierarchy() }
    }

    fun close() {
        width = 0f
        table.clear()
        cell.width(0f)
        table.invalidateHierarchy()
    }

    fun header(title: String, rgb: Int?, onClose: () -> Unit) {
        val h = Table()
        var used = 50f * kit.s
        if (rgb != null) { h.add(Image(kit.tintRgb(rgb))).size(34f * kit.s, 24f * kit.s).padRight(8f * kit.s); used += 42f * kit.s }
        val l = kit.label(title, "default", wrap = true)
        h.add(l).width(contentW - used).left()
        kit.cellMin(h.add(kit.button("X") { onClose() }), 44f).width(44f * kit.s)
        table.add(h).width(contentW).padBottom(8f * kit.s).row()
    }

    fun row(k: String, v: String) {
        val kw = 100f * kit.s
        val t = Table()
        t.add(kit.label(k, "small")).left().top().width(kw)
        t.add(kit.label(v, wrap = true)).width(contentW - kw).left()
        table.add(t).width(contentW).padBottom(4f * kit.s).row()
    }

    fun text(v: String, style: String = "default") {
        table.add(kit.label(v, style, wrap = true)).width(contentW).left().padBottom(4f * kit.s).row()
    }

    fun button(text: String, onClick: () -> Unit) {
        table.add(kit.button(text, onClick = onClick)).width(contentW).minHeight(48f * kit.s).padTop(6f * kit.s).padBottom(6f * kit.s).row()
    }

    fun add(a: Actor) {
        table.add(a).width(contentW).left().row()
    }
}
