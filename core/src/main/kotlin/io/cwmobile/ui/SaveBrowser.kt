package io.cwmobile.ui

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Label
import com.badlogic.gdx.scenes.scene2d.ui.Table
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import io.cwmobile.game.SaveSlots
import io.cwmobile.game.SlotKind
import io.cwmobile.game.SlotMeta
import io.cwmobile.i18n.Tr
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Shared small widgets of the game-flow windows (original engine UI built from tinted rectangles and text). */
object FlowWidgets {
    fun colored(kit: UiKit, text: String, color: Color, small: Boolean = false, wrap: Boolean = false): Label {
        val l = kit.label(text, if (small) "small" else "default", wrap)
        l.style = Label.LabelStyle(l.style).also { it.fontColor = color }
        return l
    }

    /** A flag that is drawn as soon as its texture is available (flag textures load asynchronously, a list built before they arrive must not stay empty). */
    class LazyFlag(private val source: () -> Texture?) : com.badlogic.gdx.scenes.scene2d.Actor() {
        private var tex: Texture? = null
        override fun draw(batch: com.badlogic.gdx.graphics.g2d.Batch, parentAlpha: Float) {
            if (tex == null) tex = source() ?: return
            val t = tex!!
            val sc = Math.min(width / t.width, height / t.height)
            val w = t.width * sc; val h = t.height * sc
            batch.setColor(1f, 1f, 1f, parentAlpha)
            batch.draw(t, x + (width - w) / 2f, y + (height - h) / 2f, w, h)
        }
    }

    fun flag(source: () -> Texture?): LazyFlag = LazyFlag(source)

    /** A row of buttons that scrolls sideways when the window is narrower than the row (the content must never push the window wider than the screen). */
    fun scrollRow(kit: UiKit, t: Table): com.badlogic.gdx.scenes.scene2d.ui.ScrollPane {
        t.left()
        val sp = com.badlogic.gdx.scenes.scene2d.ui.ScrollPane(t, kit.skin)
        sp.setScrollingDisabled(false, true)
        sp.setFadeScrollBars(false)
        sp.setOverscroll(false, false)
        return sp
    }

    val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    fun stamp(ms: Long): String = if (ms <= 0L) "-" else STAMP.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))
}

/**
 * The save and load browser: every slot with the country flag, the game date, when it was saved and how long it was played.
 * In [Mode.SAVE] a name field makes a new slot and each manual slot can be overwritten; in [Mode.LOAD] any readable slot loads.
 * Delete asks once more (the button turns into "Sure?"). Slots that cannot be read are listed as damaged and can only be deleted.
 */
class SaveBrowser(
    kit: UiKit, stage: Stage,
    private val slots: () -> SaveSlots,
    private val countryName: (String) -> String,
    private val flagOf: (String) -> Texture?,
    /** Default text of the name field in save mode. */
    private val defaultName: () -> String,
    private val onSave: (name: String, overwriteId: String?) -> Boolean,
    /** Load a slot: returns a message for the player when it cannot be loaded, null when the game is on its way. */
    private val onLoad: (SlotMeta) -> String?,
) : ModalWindow(kit, stage, "Saved games", "Close") {
    enum class Mode { SAVE, LOAD }

    var mode = Mode.LOAD
    private var confirmDelete: String? = null
    private var field: TextField? = null
    private var typed = ""
    private var status = ""

    init { maxWidthUnits(760f) }

    override fun title(): String = if (mode == Mode.SAVE) "Save game" else "Load game"

    fun show(m: Mode) {
        mode = m; confirmDelete = null; status = ""; typed = ""
        if (isOpen) rebuild() else open()
    }

    override fun build() {
        val s = kit.s
        if (mode == Mode.SAVE) {
            val f = TextField(typed.ifEmpty { defaultName() }, kit.skin)
            f.setTextFieldListener { _, _ -> typed = f.text }
            field = f
            val t = Table()
            t.add(kit.label("Name", "small")).padRight(8f * s)
            t.add(f).growX().height(kit.touchMin)
            kit.cellMin(t.add(kit.button("Save") { doSave(null) }), 90f).padLeft(8f * s)
            body.add(t).growX().padBottom(8f * s).row()
        }
        if (status.isNotEmpty()) body.add(FlowWidgets.colored(kit, status, kit.gold, small = true, wrap = true)).growX().left().padBottom(6f * s).row()
        val list = slots().list().filter { mode == Mode.LOAD || it.kind == SlotKind.MANUAL }
        if (list.isEmpty()) {
            body.add(kit.label(if (mode == Mode.SAVE) "No saved games yet. Type a name and press Save." else "No saved games yet.", "small", wrap = true)).growX().left().row()
        }
        for (m in list) body.add(entry(m)).growX().padBottom(6f * s).row()
        note(Tr.fmt("Autosaves rotate ({} kept, set in Settings). Quick save has its own slot; the last session is saved when you leave.", io.cwmobile.i18n.Settings.autosaveKeep))
    }

    private fun entry(m: SlotMeta): Table {
        val s = kit.s
        val t = Table()
        t.background = kit.tint(kit.panelLight)
        t.pad(6f * s)
        t.add(FlowWidgets.flag { if (m.ok) flagOf(m.tag) else null }).size(48f * s, 32f * s).padRight(8f * s)
        val info = Table()
        info.add(FlowWidgets.colored(kit, kit.safe(m.displayName), if (m.ok) kit.gold else Color(1f, 0.5f, 0.45f, 1f))).left().row()
        if (m.ok) {
            val date = m.gameDate?.let { Tr.date(it) } ?: "?"
            info.add(kit.label(countryName(m.tag) + " - " + date, "default")).left().row()
            info.add(kit.label(Tr.t("Saved") + " " + FlowWidgets.stamp(m.savedAt) + "  -  " + SaveSlots.playTime(m.playSeconds), "small")).left().row()
        } else {
            info.add(kit.label("Damaged file: it cannot be loaded.", "small")).left().row()
        }
        info.left()
        t.add(info).growX().left()
        if (m.ok) {
            val label = if (mode == Mode.SAVE) "Overwrite" else "Load"
            kit.cellMin(t.add(kit.button(label) { if (mode == Mode.SAVE) doSave(m) else { status = onLoad(m) ?: ""; if (status.isNotEmpty()) rebuild() } }), 96f).padLeft(6f * s)
        }
        val sure = confirmDelete == m.id
        kit.cellMin(t.add(kit.button(if (sure) "Sure?" else "Delete") {
            if (sure) { slots().delete(m.id); confirmDelete = null; status = ""; rebuild() } else { confirmDelete = m.id; rebuild() }
        }), 80f).padLeft(6f * s)
        return t
    }

    private fun doSave(over: SlotMeta?) {
        val name = over?.name ?: (field?.text ?: typed).trim().ifEmpty { defaultName() }
        val ok = onSave(name, over?.id)
        status = if (ok) Tr.fmt("Saved as \"{}\".", name) else "Save failed."
        typed = ""
        rebuild()
    }
}
