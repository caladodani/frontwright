package io.cwmobile.ui

import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.Image
import com.badlogic.gdx.scenes.scene2d.ui.Table
import com.badlogic.gdx.scenes.scene2d.utils.TextureRegionDrawable
import io.cwmobile.data.GameData
import io.cwmobile.fx.Diplomacy

/**
 * The question a foreign country puts to the player: a call to arms of its faction or of a guaranteed country, a faction invitation or a
 * non-aggression pact. A plain code-built panel (the game has no window for these on the phone port) with the sender flag and two buttons.
 */
class OfferDialog(private val kit: UiKit, private val data: GameData, private val flag: (String) -> Texture?, private val onAnswer: (Diplomacy.Offer, Boolean) -> Unit) {
    val table = Table()
    var offer: Diplomacy.Offer? = null
        private set
    /** True while the flag of the sender has not loaded yet: the screen shows the dialog again until it has. */
    var flagPending = false
        private set

    init {
        table.touchable = Touchable.enabled
        table.background = kit.tint(kit.panel)
        table.isVisible = false
    }

    val isOpen: Boolean get() = table.isVisible

    /** A window of the screen is open above the dialog: it stays open but is not drawn through the window's translucent panel and takes no touches. */
    fun setCovered(covered: Boolean) {
        table.color.a = if (covered) 0f else 1f
        table.touchable = if (covered) Touchable.disabled else Touchable.enabled
    }

    fun show(o: Diplomacy.Offer, more: Int, stageW: Float, stageH: Float) {
        offer = o
        table.clearChildren()
        val s = kit.s
        val from = data.countryName(o.from)
        val enemy = o.enemy?.let { data.countryName(it) } ?: ""
        val (title, body, yes, no) = when (o.kind) {
            "call_faction" -> Quad("Call to arms", "$from asks you, as a member of its faction, to join its war against $enemy.\nRefusing costs you its trust.", "Join the war", "Refuse")
            "call_guarantee" -> Quad("Guarantee called in", "$from, whose independence you guarantee, is at war with $enemy and calls on you.\nRefusing ends the guarantee and $from will not forget.", "Honour it", "Refuse")
            "invite" -> Quad("Faction invitation", "$from invites you to join its faction.", "Join the faction", "Decline")
            "request" -> Quad("Request to join", "$from asks to join your faction.", "Accept", "Decline")
            "nap" -> Quad("Non-aggression pact", "$from proposes a non-aggression pact. Neither side can declare war on the other for a year.", "Sign", "Decline")
            else -> Quad("Question", "$from asks something of you.", "Yes", "No")
        }
        val head = Table()
        val ft = flag(o.from)
        flagPending = ft == null
        ft?.let { t -> head.add(Image(TextureRegionDrawable(com.badlogic.gdx.graphics.g2d.TextureRegion(t)))).size(54f * s, 36f * s).padRight(10f * s) }
        head.add(kit.label(title, "title"))
        table.add(head).padTop(8f * s).row()
        val msg = kit.label(body, "default", wrap = true)
        table.add(msg).width(Math.min(stageW * 0.5f, 520f * s)).pad(8f * s).row()
        if (more > 0) table.add(kit.label("$more more question(s) wait", "small")).row()
        val btns = Table()
        btns.add(kit.button(yes, 120f) { onAnswer(o, true) }).padRight(10f * s)
        btns.add(kit.button(no, 120f) { onAnswer(o, false) })
        table.add(btns).pad(8f * s).row()
        table.isVisible = true
        table.pack()
        table.setPosition((stageW - table.width) / 2f, (stageH - table.height) / 2f)
    }

    fun close() { table.isVisible = false; offer = null }

    private data class Quad(val a: String, val b: String, val c: String, val d: String)
}
