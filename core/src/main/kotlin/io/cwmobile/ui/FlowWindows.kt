package io.cwmobile.ui

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Table
import io.cwmobile.flow.CountryRow
import io.cwmobile.flow.MessageLog
import io.cwmobile.flow.MsgKind
import io.cwmobile.flow.Outcome
import io.cwmobile.i18n.Tr
import java.time.LocalDate
import java.util.Locale

/** The message log: every toast and news line of this game with its date, filterable by kind (original engine feature). */
class LogWindow(
    kit: UiKit, stage: Stage,
    private val log: () -> MessageLog,
    private val openPanel: (String) -> Unit,
) : ModalWindow(kit, stage, "Message log", "Close") {
    private var filter: MsgKind? = null
    private var showSystem = false

    init { maxWidthUnits(760f) }

    fun show() { log().markRead(); if (isOpen) rebuild() else open() }

    override fun build() {
        val s = kit.s
        val bar = Table()
        bar.left()
        fun chip(text: String, kind: MsgKind?) {
            val b = kit.button(text, toggle = true) { filter = kind; rebuild() }
            b.isChecked = filter == kind
            bar.add(b).minHeight(kit.touchMin).padRight(4f * s)
        }
        chip("All", null)
        for (k in MsgKind.values()) if (k != MsgKind.SYSTEM) chip(k.title, k)
        val sys = kit.button("System", toggle = true) { showSystem = !showSystem; rebuild() }
        sys.isChecked = showSystem
        bar.add(sys).minHeight(kit.touchMin)
        body.add(FlowWidgets.scrollRow(kit, bar)).growX().minWidth(0f).padBottom(6f * s).row()
        val entries = log().newestFirst(filter).filter { showSystem || filter == MsgKind.SYSTEM || it.kind != MsgKind.SYSTEM }
        if (entries.isEmpty()) body.add(kit.label("No messages yet.", "small")).left().row()
        for (e in entries.take(200)) {
            val row = Table()
            row.pad(3f * s, 4f * s, 3f * s, 4f * s)
            row.add(kit.label(try { Tr.date(LocalDate.ofEpochDay(e.epochDay)) } catch (_: Exception) { "?" }, "small")).width(110f * s).top().left().padRight(8f * s)
            val tint = when (e.kind) { MsgKind.WAR -> Color(1f, 0.6f, 0.55f, 1f); MsgKind.DIPLOMACY -> Color(0.65f, 0.8f, 1f, 1f); else -> Color.WHITE }
            row.add(FlowWidgets.colored(kit, kit.safe(e.text) + (if (e.count > 1) "  x" + e.count else ""), tint, wrap = true)).growX().left()
            body.add(row).growX().padBottom(1f * s).row()
        }
    }
}

/**
 * The game-end window: defeat (capitulated or annexed), the end date, or world conquest, with a summary of the game and the ways on:
 * continue as another country, keep playing or watching, or go to the main menu.
 */
class EndWindow(
    kit: UiKit, stage: Stage,
    private val countryName: () -> String,
    private val summary: () -> List<Pair<String, String>>,
    private val flagOf: () -> Texture?,
    private val onContinueAs: () -> Unit,
    private val onKeepGoing: () -> Unit,
    private val onMainMenu: () -> Unit,
) : ModalWindow(kit, stage, "Game over", "") {
    var outcome = Outcome.NONE
        private set

    override val hasCloseButton: Boolean get() = false

    override fun title(): String = when (outcome) {
        Outcome.CAPITULATED, Outcome.ANNEXED -> "Defeat"
        Outcome.WORLD_CONQUEST -> "Victory"
        else -> "End of the game"
    }

    init { maxWidthUnits(640f) }

    fun show(o: Outcome) { outcome = o; if (isOpen) rebuild() else open() }

    override fun build() {
        val s = kit.s
        val defeat = outcome == Outcome.CAPITULATED || outcome == Outcome.ANNEXED
        val color = if (defeat) Color(1f, 0.55f, 0.5f, 1f) else kit.gold
        val head = Table()
        head.add(FlowWidgets.flag { flagOf() }).size(64f * s, 42f * s).padRight(12f * s)
        val t = Table()
        t.add(FlowWidgets.colored(kit, kit.safe(countryName()), Color.WHITE)).left().row()
        t.add(FlowWidgets.colored(kit, Tr.t(outcome.title), color, wrap = true)).left().growX().row()
        head.add(t).growX().left()
        body.add(head).growX().padBottom(10f * s).row()
        note(when (outcome) {
            Outcome.CAPITULATED -> "The war is lost: no peace conference is left that could give the country its land back."
            Outcome.ANNEXED -> "The country owns no land any more."
            Outcome.END_DATE -> "The game's end date has come. The world goes on if you want to keep playing."
            Outcome.WORLD_CONQUEST -> "Every other independent country is in your faction, a subject of yours or has capitulated."
            Outcome.NONE -> ""
        })
        for ((k, v) in summary()) {
            val r = Table()
            r.add(kit.label(k, "small")).left().expandX().padRight(10f * s)
            r.add(kit.label(v)).right()
            body.add(r).growX().padBottom(3f * s).row()
        }
    }

    override fun footer(): com.badlogic.gdx.scenes.scene2d.Actor {
        val s = kit.s
        val defeat = outcome == Outcome.CAPITULATED || outcome == Outcome.ANNEXED
        val buttons = Table()
        val pad = 6f * s
        if (defeat) {
            kit.cellMin(buttons.add(kit.button("Play another country") { onContinueAs() }), 0f).growX().uniformX().padRight(pad)
            kit.cellMin(buttons.add(kit.button("Keep watching") { close(); onKeepGoing() }), 0f).growX().uniformX().padRight(pad)
        } else {
            kit.cellMin(buttons.add(kit.button("Keep playing") { close(); onKeepGoing() }), 0f).growX().uniformX().padRight(pad)
        }
        kit.cellMin(buttons.add(kit.button("Main menu") { onMainMenu() }), 0f).growX().uniformX()
        return buttons
    }
}

/** Pick the country to go on with after a defeat: those that still own land, the faction mates first. */
class CountryChooser(
    kit: UiKit, stage: Stage,
    private val candidates: () -> List<CountryRow>,
    private val countryName: (String) -> String,
    private val flagOf: (String) -> Texture?,
    private val onPick: (String) -> Unit,
) : ModalWindow(kit, stage, "Continue as another country", "Back") {
    init { maxWidthUnits(700f) }

    fun show() { if (isOpen) rebuild() else open() }

    override fun build() {
        val s = kit.s
        note("Pick the country to play. The world stays as it is: its armies, factories and wars carry on, and your old country is run by the computer.")
        val list = candidates()
        if (list.isEmpty()) body.add(kit.label("No country is left to play.", "small")).left().row()
        for (r in list.take(60)) {
            val row = Table()
            row.background = kit.tint(kit.panelLight)
            row.pad(5f * s)
            row.add(FlowWidgets.flag { flagOf(r.tag) }).size(48f * s, 32f * s).padRight(8f * s)
            val info = Table()
            info.add(kit.label(kit.safe(countryName(r.tag)))).left().row()
            info.add(kit.label(String.format(Locale.US, "%d states, %d divisions, industry %d/%d/%d", r.states, r.divisions, r.civ, r.mil, r.dock), "small")).left().row()
            info.left()
            row.add(info).growX().left()
            kit.cellMin(row.add(kit.button("Play") { onPick(r.tag) }), 90f).padLeft(8f * s)
            body.add(row).growX().padBottom(4f * s).row()
        }
    }
}
