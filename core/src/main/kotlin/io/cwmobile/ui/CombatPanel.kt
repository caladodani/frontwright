package io.cwmobile.ui

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.Image
import com.badlogic.gdx.scenes.scene2d.ui.Table
import com.badlogic.gdx.scenes.scene2d.utils.TextureRegionDrawable
import io.cwmobile.data.GameData
import io.cwmobile.military.Battle
import io.cwmobile.military.Division
import io.cwmobile.military.WarSim
import java.util.Locale

/**
 * Battle window opened by tapping a battle icon on the map: both sides with country flag, front/reserve counts, average
 * organisation and strength, per-division bars, hours fought, terrain and combat width, and the attacker's win chance estimate
 * ([io.cwmobile.military.LandCombat.winChance], a UI estimate, not a PC number). It also shows the phase, the tactic each side uses (the game's
 * own tactic icons, with the countered mark), combat width, fort level, river crossing, dig-in, flanking and the air situation (superiority and CAS planes).
 * The game's own landcombat.gui window is not used: it needs the PC's wide layout; this is a plain code-built panel with the game's flags.
 */
class CombatPanel(
    private val kit: UiKit, private val data: GameData, private val flag: (String) -> Texture?, private val onClose: () -> Unit,
    /** Texture of a path in the user's install (the tactic icons of `gfx/interface/landcombat/tactics`); null while loading. */
    private val tex: (String) -> Texture? = { null },
) {
    /** The window: a frame around a scroll pane holding [content] (the window may be taller than the screen). */
    val table = Table()
    private val content = Table()
    private val scroll = com.badlogic.gdx.scenes.scene2d.ui.ScrollPane(content, com.badlogic.gdx.scenes.scene2d.ui.ScrollPane.ScrollPaneStyle())
    var battleProvince = -1
        private set
    private var acc = 0f
    private var panelW = 300f

    init {
        table.touchable = Touchable.enabled
        table.background = kit.tint(kit.panel)
        table.isVisible = false
        scroll.setScrollingDisabled(true, false)
        scroll.setOverscroll(false, false)
        table.add(scroll).grow()
    }

    val isOpen: Boolean get() = table.isVisible

    fun show(b: Battle, sim: WarSim, stageW: Float, stageH: Float) {
        battleProvince = b.province
        table.isVisible = true
        panelW = Math.min(stageW * 0.34f, 340f * kit.s)
        rebuild(b, sim)
        place(stageW, stageH)
    }

    fun place(stageW: Float, stageH: Float) {
        val s = kit.s
        val w = Math.min(stageW * 0.34f, 340f * s)
        panelW = w
        content.width = w
        content.pack()
        // stay below the PAUSED banner (GameScreen puts its bottom edge 140*s under the stage top) and the war label above it
        val top = stageH - 144f * s
        val h = Math.min(content.height, Math.min(stageH * 0.80f, top))
        table.setSize(w, h)
        table.invalidate()
        table.validate()
        table.setPosition(stageW - w - 8f * s, Math.max(0f, (top - h) / 2f))
    }

    fun close() { table.isVisible = false; battleProvince = -1 }

    /** Re-read the battle a few times per second while open. */
    fun tick(delta: Float, sim: WarSim?, stageW: Float, stageH: Float) {
        if (!table.isVisible) return
        acc += delta
        if (acc < 0.25f) return
        acc = 0f
        val b = sim?.battleAt(battleProvince)
        if (b == null || sim == null) {
            // the battle ended: say so once and keep the window until closed
            if (table.userObject != "ended") {
                table.userObject = "ended"
                content.add(kit.label("The battle has ended.", "title")).colspan(2).padTop(6f * kit.s).row()
                place(stageW, stageH)
            }
            return
        }
        rebuild(b, sim)
        place(stageW, stageH)
    }

    private fun rebuild(b: Battle, sim: WarSim) {
        table.userObject = null
        content.clearChildren()
        val s = kit.s
        val inner = panelW - 20f * s
        content.pad(10f * s)
        val st = data.states[sim.territory.stateOf(b.province)]
        val loc = data.localisation
        val place = st?.let { loc.display(it.name ?: "STATE_${it.id}", "State ${it.id}") } ?: "Province ${b.province}"
        val head = Table()
        head.add(kit.label("Battle for $place", "default", wrap = true)).width(inner - 54f * s).left()
        kit.cellMin(head.add(kit.button("X") { onClose() }), 44f).width(44f * s)
        content.add(head).colspan(2).width(inner).padBottom(6f * s).row()

        val chance = b.attackerWinChance
        content.add(kit.label(String.format(Locale.US, "Attacker win chance %d%% (estimate, not a PC value)", Math.round(chance * 100)), "small", wrap = true)).colspan(2).width(inner).left().row()
        content.add(bar(chance.toFloat(), inner, Color(0.78f, 0.35f, 0.25f, 1f), Color(0.25f, 0.45f, 0.75f, 1f))).colspan(2).width(inner).height(10f * s).padBottom(5f * s).row()

        val terrain = sim.terrainOf(b.province)
        val width = if (b.width > 0) b.width else sim.combat.effectiveWidth(b)
        val hours = b.hours
        content.add(kit.label("Terrain: ${terrain?.let { loc.display(it, it) } ?: "?"}   Width: $width   Fought: ${hours / 24}d ${hours % 24}h\nPhase: " + (if (b.phase.isEmpty()) "standard" else loc.display(b.phase, b.phase)), "small", wrap = true)).colspan(2).width(inner).left().padBottom(4f * s).row()
        situation(b, sim, inner)
        tacticsRow(b, sim, inner)

        val att = b.attackers.filter { !it.removed }
        val def = b.defenders.filter { !it.removed }
        val colW = inner / 2f - 4f * s
        content.add(sideTable("ATTACKER", att, b, sim, colW)).width(colW).top().padRight(8f * s)
        content.add(sideTable("DEFENDER", def, b, sim, colW)).width(colW).top().row()

    }

    /** Phase, fort, river, flank, dig-in and air lines. */
    private fun situation(b: Battle, sim: WarSim, inner: Float) {
        val s = kit.s
        val loc = data.localisation
        val lines = ArrayList<String>()
        val cd = sim.combat.defs
        if (b.fort > 0) lines.add(String.format(Locale.US, "Fort level %d: attackers %+d%% attack", b.fort, Math.round(cd.fortPenalty * b.fort * 100)))
        if (b.river > 0) lines.add(String.format(Locale.US, "River crossing (%s): attackers %+d%%", if (b.river == 2) "large" else "small", Math.round((if (b.river == 2) cd.riverPenaltyLarge else cd.riverPenalty) * 100)))
        if (b.flanked) lines.add("Defenders flanked from ${cd.flankedProvinces}+ provinces")
        if (b.digInAvg >= 0.05) lines.add(String.format(Locale.US, "Defenders dug in %.1f (+%d%% attack and defence)", b.digInAvg, Math.round(cd.digInFactor * b.digInAvg * 100)))
        val a = b.airA; val d = b.airD
        if (a != null || d != null) {
            fun air(r: io.cwmobile.military.AirReport?) = if (r == null) "-" else String.format(Locale.US, "air %+d%%, CAS %d (%d in action)", Math.round(r.superiority * 100), Math.round(r.casPlanes), Math.round(r.engaged))
            lines.add("Attackers: " + air(a) + "\nDefenders: " + air(d))
        }
        for (l in lines) content.add(kit.label(l, "small", wrap = true)).colspan(2).width(inner).left().row()
        content.add().height(4f * s).row()
    }

    /** The tactic of each side with its icon (the game's own picture) and what it does. */
    private fun tacticsRow(b: Battle, sim: WarSim, inner: Float) {
        val ts = sim.combat.tactics ?: return
        val s = kit.s
        val colW = inner / 2f - 4f * s
        for (side in 0..1) {
            val pick = b.tacticOf(side)
            val def = ts.defs[pick?.id]
            val cell = Table()
            val icon = def?.let { tex(it.iconPath) } ?: tex("gfx/interface/landcombat/tactics/no_tactic.dds")
            val iconBox = com.badlogic.gdx.scenes.scene2d.ui.Stack()
            if (icon != null) iconBox.add(Image(TextureRegionDrawable(com.badlogic.gdx.graphics.g2d.TextureRegion(icon))))
            if (pick?.countered == true) tex("gfx/interface/landcombat/tactics/countered_tactic_overlay.dds")?.let { iconBox.add(Image(TextureRegionDrawable(com.badlogic.gdx.graphics.g2d.TextureRegion(it)))) }
            cell.add(iconBox).size(44f * s, 44f * s).padRight(5f * s).top()
            val txt = Table()
            val name = if (def == null) "No tactic" else data.localisation.display(def.id, def.id)
            txt.add(kit.label(name, "small", wrap = true)).width(colW - 54f * s).left().row()
            if (def != null) {
                val eff = String.format(Locale.US, "dmg A %+d%% D %+d%%", Math.round(def.attacker * 100), Math.round(def.defender * 100)) +
                    (if (def.combatWidth != 0.0) String.format(Locale.US, ", width %+d%%", Math.round(def.combatWidth * 100)) else "")
                txt.add(kit.label(if (pick!!.countered) "COUNTERED, no effect" else eff, "small", wrap = true)).width(colW - 54f * s).left().row()
            }
            cell.add(txt).top()
            content.add(cell).width(colW).left().padRight(if (side == 0) 8f * s else 0f).padBottom(4f * s)
        }
        content.row()
    }

    private fun sideTable(title: String, divs: List<Division>, b: Battle, sim: WarSim, w: Float): Table {
        val s = kit.s
        val t = Table()
        val tag = divs.firstOrNull()?.owner
        val head = Table()
        val tex = tag?.let { flag(it) }
        if (tex != null) head.add(Image(TextureRegionDrawable(com.badlogic.gdx.graphics.g2d.TextureRegion(tex)))).size(36f * s, 24f * s).padRight(6f * s)
        head.add(kit.label(title, "small")).left()
        t.add(head).left().row()
        if (tag != null) t.add(kit.label(data.countryName(tag), "default", wrap = true)).width(w).left().row()
        val front = sim.combat.frontLine(divs, sim.combat.widthOf(b.province))
        val side = if (title == "ATTACKER") 0 else 1
        val onFront = b.frontOf(side).count { !it.removed && it.strength > 0.0 }.let { if (it == 0) front.size else it }
        t.add(kit.label("${divs.size} division${if (divs.size == 1) "" else "s"}: $onFront on the front, ${Math.max(0, divs.size - onFront)} in reserve", "small", wrap = true)).width(w).left().padBottom(4f * s).row()
        if (divs.isNotEmpty()) {
            val org = divs.map { it.organisation }.average().toFloat()
            val str = divs.map { it.strength }.average().toFloat()
            t.add(kit.label(String.format(Locale.US, "Organisation %d%%", Math.round(org * 100)), "small")).left().row()
            t.add(bar(org, w, Color(0.35f, 0.65f, 0.95f, 1f), Color(0.04f, 0.05f, 0.07f, 1f))).width(w).height(8f * s).padBottom(3f * s).row()
            t.add(kit.label(String.format(Locale.US, "Strength %d%%", Math.round(str * 100)), "small")).left().row()
            t.add(bar(str, w, Color(0.45f, 0.8f, 0.4f, 1f), Color(0.04f, 0.05f, 0.07f, 1f))).width(w).height(8f * s).padBottom(4f * s).row()
            for (d in divs.take(6)) {
                t.add(kit.label(String.format(Locale.US, "%s O%d S%d", d.name.take(9), Math.round(d.organisation * 100), Math.round(d.strength * 100)), "small")).width(w).left().row()
            }
            if (divs.size > 6) t.add(kit.label("... and ${divs.size - 6} more", "small")).left().row()
        }
        return t
    }

    /** A horizontal bar: [frac] of the width in [fill], the rest in [back]. */
    private fun bar(frac: Float, w: Float, fill: Color, back: Color): Table {
        val t = Table()
        val f = frac.coerceIn(0f, 1f)
        t.add(Image(kit.tint(fill))).width(Math.max(0.5f, w * f)).growY()
        t.add(Image(kit.tint(back))).width(Math.max(0.5f, w * (1f - f))).growY()
        return t
    }
}
