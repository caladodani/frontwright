package io.cwmobile.ui

import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.Cell
import com.badlogic.gdx.scenes.scene2d.ui.Label
import com.badlogic.gdx.scenes.scene2d.ui.ScrollPane
import com.badlogic.gdx.scenes.scene2d.ui.Table
import com.badlogic.gdx.utils.Align
import io.cwmobile.gui.GuiSettings
import io.cwmobile.i18n.AutosaveInterval
import io.cwmobile.i18n.Language
import io.cwmobile.i18n.Settings
import java.util.Locale

/**
 * A centred window made of a title, a scrolling body and a close button, sized to the stage (so it fits a 19.5:9 phone, a 16:9 tablet
 * and a small window alike) and re-fitted by [fit] on resize. Base of the settings window and the first-run guide.
 */
open class ModalWindow(protected val kit: UiKit, protected val stage: Stage, private val titleText: String, private val closeText: String) {
    protected val root = Table()
    protected val body = Table()
    private val scroll = ScrollPane(body, kit.skin)
    private var maxW = 640f
    var isOpen = false
        private set
    var onClosed: (() -> Unit)? = null
    /** (top, bottom) stage units the window must keep free (the top bar and the bottom bar of the game screen). */
    var insets: () -> FloatArray = { floatArrayOf(0f, 0f) }

    init {
        root.background = kit.tint(kit.panel)
        scroll.setScrollingDisabled(true, false)
        scroll.setFadeScrollBars(false)
        scroll.setOverscroll(false, false)
        scroll.setForceScroll(false, false)
    }

    protected fun maxWidthUnits(w: Float) { maxW = w }

    /** The title text (override for a title that depends on the content). */
    protected open fun title(): String = titleText

    /** A fixed row under the scrolling body (replaces the Close button); null for none. Used by windows whose buttons must stay visible. */
    protected open fun footer(): Actor? = null

    /** False for windows that end with their own buttons (the game-end window). */
    protected open val hasCloseButton: Boolean get() = true

    /** Fill [body] with the content; called on every [rebuild]. */
    protected open fun build() {}

    fun open() {
        if (isOpen) return
        isOpen = true
        rebuild()
        stage.addActor(root)
        root.toFront()
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        stage.unfocusAll()
        root.remove()
        onClosed?.invoke()
    }

    /** Debug (cw.flowscroll): scroll the body to a fraction of its height. */
    fun debugScroll(percentY: Float) { scroll.layout(); scroll.setScrollPercentY(percentY); scroll.updateVisualScroll() }

    /** Rebuild the content (after a setting changed) and re-fit. */
    fun rebuild() {
        body.clearChildren()
        body.top().left()
        build()
        root.clearChildren()
        val s = kit.s
        root.pad(12f * s)
        root.add(kit.label(title(), "title")).left().padBottom(8f * s).row()
        root.add(scroll).grow().row()
        val foot = footer()
        if (foot != null) root.add(foot).growX().padTop(8f * s)
        else if (hasCloseButton) kit.cellMin(root.add(kit.button(closeText) { close() }), 160f).padTop(8f * s).center()
        fit()
    }

    /** Size to the content, never larger than the stage, and centre. */
    fun fit() {
        val s = kit.s
        val w = Math.min(stage.width * 0.94f, maxW * s)
        root.width = w
        root.invalidateHierarchy()
        root.layout()
        body.invalidateHierarchy()
        val want = root.prefHeight
        val ins = insets()
        val free = stage.height - ins[0] - ins[1]
        val h = Math.min(want, if (ins[0] + ins[1] > 0f) free - 8f * s else stage.height * 0.94f)
        root.setSize(w, h)
        // centred in the free band between the bars
        root.setPosition((stage.width - w) / 2f, ins[1] + (free - h) / 2f)
        root.validate()
    }

    protected fun row(label: String, vararg controls: Actor): Table {
        val s = kit.s
        val r = Table()
        val l = kit.label(label)
        l.wrap = true
        r.add(l).growX().left().padRight(10f * s).minWidth(0f)
        for (c in controls) kit.cellMin(r.add(c), 0f).padLeft(4f * s)
        body.add(r).growX().padBottom(8f * s).row()
        return r
    }

    protected fun note(text: String) {
        val l = kit.label(text, "small", wrap = true)
        body.add(l).growX().left().padBottom(6f * kit.s).row()
    }

    protected fun <T : Actor> Cell<T>.touch(): Cell<T> = this.minHeight(kit.touchMin)
}

/** The settings window: language, UI scale, auto-pause, autosave interval, sound switch (placeholder) and the guide. */
class SettingsWindow(
    kit: UiKit, stage: Stage,
    private val env: Env,
) : ModalWindow(kit, stage, "Settings", "Close") {

    class Env(
        /** Switch language; the owner re-creates its screen when the new texts are read. */
        val setLanguage: (Language) -> Unit,
        /** Folder name of the language the game text is really read from (null before the data is loaded). */
        val gameTextFolder: () -> String?,
        val installHasLanguage: (Language) -> Boolean,
        val onScaleChanged: () -> Unit,
        val showGuide: () -> Unit,
    )

    private var loadingLanguage = false

    init { maxWidthUnits(680f) }

    override fun build() {
        val s = kit.s
        // language
        val en = kit.button(Language.ENGLISH.nativeName, toggle = true) { pick(Language.ENGLISH) }
        val pt = kit.button(Language.PORTUGUESE.nativeName, toggle = true) { pick(Language.PORTUGUESE) }
        en.isChecked = Settings.language == Language.ENGLISH
        pt.isChecked = Settings.language == Language.PORTUGUESE
        row("Language", en, pt)
        if (loadingLanguage) note("Loading language...")
        else {
            val l = Settings.language
            note(if (env.installHasLanguage(l)) io.cwmobile.i18n.Tr.fmt("Game text comes from your own game files (localisation/{}).", l.gameFolder)
                 else io.cwmobile.i18n.Tr.fmt("Your install has no localisation/{} folder: game text stays English.", l.gameFolder))
        }
        // UI scale
        val scaleLabel = kit.label(String.format(Locale.US, "%.2f", GuiSettings.factor))
        scaleLabel.setAlignment(Align.center)
        fun bump(d: Float) {
            GuiSettings.factor = Math.round((GuiSettings.factor + d) * 10f) / 10f
            Settings.save(); env.onScaleChanged()
            scaleLabel.setText(String.format(Locale.US, "%.2f", GuiSettings.factor))
        }
        val minus = kit.button("-") { bump(-0.1f) }
        val plus = kit.button("+") { bump(0.1f) }
        val sc = Table()
        sc.add(minus).minWidth(kit.touchMin).minHeight(kit.touchMin)
        sc.add(scaleLabel).minWidth(70f * s)
        sc.add(plus).minWidth(kit.touchMin).minHeight(kit.touchMin)
        row("UI scale", sc)
        // auto-pause
        lateinit var ap: com.badlogic.gdx.scenes.scene2d.ui.TextButton
        ap = kit.button(onOff(GuiSettings.autoPause)) { GuiSettings.autoPause = !GuiSettings.autoPause; Settings.save(); ap.setText(kit.safe(onOff(GuiSettings.autoPause))) }
        row("Auto-pause with panels", ap)
        // autosave
        lateinit var au: com.badlogic.gdx.scenes.scene2d.ui.TextButton
        au = kit.button(autosaveText(Settings.autosave)) { Settings.autosave = Settings.autosave.next(); Settings.save(); au.setText(kit.safe(autosaveText(Settings.autosave))) }
        row("Autosave", au)
        lateinit var keep: com.badlogic.gdx.scenes.scene2d.ui.TextButton
        keep = kit.button(Settings.autosaveKeep.toString()) { Settings.autosaveKeep = Settings.autosaveKeep % 5 + 1; Settings.save(); keep.setText(Settings.autosaveKeep.toString()) }
        row("Autosaves kept", keep)
        note("Autosave is counted in game time. The newest autosaves rotate (auto 1 is the newest) and stay apart from your own saves; the Load window lists them.")
        // sound (placeholder)
        lateinit var snd: com.badlogic.gdx.scenes.scene2d.ui.TextButton
        snd = kit.button(onOff(Settings.soundOn)) { Settings.soundOn = !Settings.soundOn; Settings.save(); snd.setText(kit.safe(onOff(Settings.soundOn))) }
        row("Sound", snd)
        note("Sound is a placeholder: the engine plays no audio yet.")
        // guide
        row("Quick guide", kit.button("Show the guide again") { close(); env.showGuide() })
        note("Settings are saved on this device.")
    }

    private fun pick(l: Language) {
        if (l == Settings.language && !loadingLanguage) { rebuild(); return }
        loadingLanguage = true
        rebuild()
        env.setLanguage(l)
    }

    companion object {
        fun onOff(v: Boolean) = if (v) "On" else "Off"
        fun autosaveText(a: AutosaveInterval) = when (a) {
            AutosaveInterval.OFF -> "Off"
            AutosaveInterval.MONTHLY -> "Every month"
            AutosaveInterval.QUARTERLY -> "Every 3 months"
            AutosaveInterval.HALF_YEARLY -> "Every 6 months"
            AutosaveInterval.YEARLY -> "Every year"
        }
    }
}

/** First-run hints: what pinch zoom, select/drag orders, armies and the time controls do. Original engine text, English and Portuguese. */
class GuideWindow(kit: UiKit, stage: Stage) : ModalWindow(kit, stage, "Quick guide", "Got it") {
    init {
        maxWidthUnits(720f)
        onClosed = { Settings.hintsSeen = true; Settings.save() }
    }

    override fun build() {
        val s = kit.s
        for (t in HINTS) {
            val l = kit.label(t, "default", wrap = true)
            body.add(l).growX().left().padBottom(10f * s).row()
        }
    }

    companion object {
        val HINTS = listOf(
            "Drag with one finger to move the map. Pinch with two fingers to zoom.",
            "Tap a state or province to read about it. Tap one of your division counters to select it; long-press a counter to select the whole stack.",
            "With divisions selected, tap a province to send them there, or drag from a selected counter to the target. Press Create army, then Defend, Offensive or Hold.",
            "Time: the buttons in the top bar set the speed (1 to 5) and pause. Windows you open pause the game while they are shown.",
            "Long-press a number or icon in the top bar to read what it means. Back closes the top window; Menu holds Save, Load and Settings.",
        )
    }
}
