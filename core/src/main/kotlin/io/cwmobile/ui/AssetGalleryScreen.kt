package io.cwmobile.ui

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.InputAdapter
import com.badlogic.gdx.ScreenAdapter
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.utils.Align
import io.cwmobile.CwMobileGame
import io.cwmobile.gfx.FlagSize
import io.cwmobile.gfx.SpriteKind
import io.cwmobile.gfx.TexState

/**
 * Temporary debug screen: draws real sprites, flags, a 9-slice window, a progress bar and every main font straight from
 * the data root, so the asset pipeline can be checked visually on a device. Drag to scroll, back/escape or tap the
 * top-left corner to leave.
 */
class AssetGalleryScreen(private val app: CwMobileGame) : ScreenAdapter() {
    private val assets = app.assets
    private val kit = app.kit
    private val batch = SpriteBatch()
    private val cam = OrthographicCamera()
    private val ui: Float = (Gdx.graphics.height / 900f).coerceAtLeast(0.8f)
    private var scroll = 0f
    private var contentHeight = 0f
    private var time = 0f
    private var downY = 0f
    private var dragged = false

    private val fontNames = listOf(
        "hoi_16mbs", "hoi_18mbs", "hoi_20b", "hoi_20bs", "hoi_24header", "hoi_30header", "hoi_36header",
        "Main_16", "hoi4_typewriter16", "vic_18", "hoi_22tech", "hoi_33", "hoi_18",
    )
    private val sample = "Germany 1936 - Wehrmacht ÄÖÜß éñ Żółć Привет"

    private val input = object : InputAdapter() {
        override fun touchDown(x: Int, y: Int, p: Int, b: Int): Boolean { downY = y.toFloat(); dragged = false; return true }
        override fun touchDragged(x: Int, y: Int, p: Int): Boolean {
            scroll -= (y - downY); downY = y.toFloat(); dragged = true
            scroll = scroll.coerceIn(0f, maxOf(0f, contentHeight - Gdx.graphics.height))
            return true
        }
        override fun touchUp(x: Int, y: Int, p: Int, b: Int): Boolean {
            if (!dragged && x < 260 * ui && y < 90 * ui) back()
            return true
        }
        override fun scrolled(amountX: Float, amountY: Float): Boolean {
            scroll = (scroll + amountY * 60f).coerceIn(0f, maxOf(0f, contentHeight - Gdx.graphics.height)); return true
        }
        override fun keyDown(keycode: Int): Boolean {
            if (keycode == Input.Keys.BACK || keycode == Input.Keys.ESCAPE) { Gdx.app.postRunnable { back() }; return true }
            return false
        }
    }

    private fun back() {
        app.screen = if (app.data != null) createFrontend(app) else LoadingScreen(app)
    }

    override fun show() {
        Gdx.input.setCatchKey(Input.Keys.BACK, true)
        Gdx.input.inputProcessor = input
        System.getProperty("cw.gallery.scroll")?.toFloatOrNull()?.let { scroll = it }
    }

    override fun resize(width: Int, height: Int) {
        cam.setToOrtho(false, width.toFloat(), height.toFloat())
    }

    override fun render(delta: Float) {
        time += delta
        val w = Gdx.graphics.width.toFloat()
        val h = Gdx.graphics.height.toFloat()
        if (cam.viewportWidth != w) cam.setToOrtho(false, w, h)
        Gdx.gl.glClearColor(0.10f, 0.12f, 0.15f, 1f)
        Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT)
        cam.update()
        batch.projectionMatrix = cam.combined
        batch.begin()
        drawContent(w, h)
        batch.end()
    }

    // y cursor measured from the top of the content, in screen pixels
    private var cy = 0f

    private fun top(hh: Float) = Gdx.graphics.height - (cy - scroll) - hh

    private fun heading(text: String) {
        val f = kit.fontNormal
        f.color = kit.gold
        f.draw(batch, text, 24f * ui, top(0f), 0f, Align.left, false)
        cy += f.lineHeight + 8f * ui
    }

    private fun drawContent(w: Float, h: Float) {
        cy = 16f * ui
        val s = assets.sprites
        val db = assets.db
        val tm = assets.textures

        kit.fontNormal.color = Color.WHITE
        kit.fontNormal.draw(batch, "< Back    Asset gallery (debug)", 24f * ui, top(0f))
        cy += kit.fontNormal.lineHeight + 4f * ui
        kit.fontSmall.color = kit.dim
        kit.fontSmall.draw(batch, if (assets.ready) "gfx db: ${db.spriteCount} sprites, ${db.fontNames.size} fonts, ${db.fileCount} files, parsed in ${assets.dbLoadMillis} ms"
        else "gfx db: loading...", 24f * ui, top(0f))
        cy += kit.fontSmall.lineHeight + 2f * ui
        kit.fontSmall.draw(batch, tm.stats(), 24f * ui, top(0f))
        cy += kit.fontSmall.lineHeight + 16f * ui

        if (!assets.ready) { contentHeight = cy; return }

        // ---- sprites
        heading("Sprites (spriteType)")
        val names = listOf(
            "GFX_goal_generic_production", "GFX_topbar_background", "GFX_topbar_date_overlay",
            "GFX_combatlog_atk_def", "GFX_empty_button",
        )
        var x = 24f * ui
        var rowH = 0f
        for ((i, n) in names.withIndex()) {
            val def = db.sprite(n)
            val nat = s.naturalSize(n) ?: (64f to 64f)
            var sc = ui
            if (nat.first * sc > w * 0.45f) sc = w * 0.45f / nat.first
            val dw = nat.first * sc
            val dh = nat.second * sc
            if (x + dw > w - 24f * ui) { x = 24f * ui; cy += rowH + 10f * ui; rowH = 0f }
            if (def == null) {
                kit.fontSmall.draw(batch, "$n: not in db", x, top(0f))
            } else {
                // frame sprites: animate through frames
                val frame = if (def.frames > 1) (time * 1.5f).toInt() % def.frames else 0
                s.draw(batch, n, x, top(dh), dw, dh, frame)
            }
            kit.fontSmall.color = kit.dim
            kit.fontSmall.draw(batch, n.removePrefix("GFX_").take(22), x, top(dh) - 2f)
            x += dw + 24f * ui
            rowH = maxOf(rowH, dh + kit.fontSmall.lineHeight + 4f * ui)
            if (i == names.lastIndex) cy += rowH + 16f * ui
        }

        // ---- flags
        heading("Flags (gfx/flags, medium, small)")
        x = 24f * ui
        var fh = 52f * ui * 1.4f
        for ((tag, ide) in listOf("GER" to "neutrality", "SOV" to "communism", "ENG" to "democratic", "USA" to "democratic", "FRA" to "democratic", "ITA" to "fascism")) {
            val fw = 82f * ui * 1.4f
            val p = assets.flags.path(tag, ide, FlagSize.LARGE)
            if (p != null) batch.draw(tm.tex(p), x, top(fh), fw, fh) else kit.fontSmall.draw(batch, "$tag?", x, top(0f))
            val pm = assets.flags.path(tag, ide, FlagSize.MEDIUM)
            if (pm != null) batch.draw(tm.tex(pm), x, top(fh) - 41f * ui * 1.4f - 6f, 41f * ui * 1.4f, 26f * ui * 1.4f)
            val ps = assets.flags.path(tag, ide, FlagSize.SMALL)
            if (ps != null) batch.draw(tm.tex(ps), x + 60f * ui * 1.4f, top(fh) - 41f * ui * 1.4f - 6f, 10f * ui * 1.4f, 7f * ui * 1.4f)
            x += fw + 24f * ui
        }
        cy += fh + 26f * ui * 1.4f + 40f * ui

        // ---- masked shields
        heading("Flag in shield (maskedShieldType)")
        x = 24f * ui
        for ((n, tag) in listOf("GFX_shield_medium" to "GER", "GFX_shield_medium" to "SOV", "GFX_minishield" to "ENG", "GFX_flag_small2" to "USA")) {
            val def = db.sprite(n)
            if (def == null) { x += 100f * ui; continue }
            val dw = 82f * ui * 1.6f
            val dh = 52f * ui * 1.6f
            s.draw(batch, def, x, top(dh), dw, dh, flagTag = tag, ideology = "neutrality")
            x += dw + 24f * ui
        }
        cy += 52f * ui * 1.6f + 24f * ui

        // ---- cornered tile windows
        heading("Windows (corneredTileSpriteType, 9-slice, tiled centre)")
        x = 24f * ui
        val wins = listOf("GFX_tiled_window" to (w * 0.30f to 260f * ui), "GFX_tiled_window_small_small" to (w * 0.20f to 160f * ui),
            "GFX_tiled_window_transparent" to (w * 0.22f to 200f * ui))
        var wh = 0f
        for ((n, sz) in wins) {
            s.draw(batch, n, x, top(sz.second), sz.first, sz.second, scale = ui * 0.8f)
            kit.fontSmall.color = Color.WHITE
            kit.fontSmall.draw(batch, n.removePrefix("GFX_"), x + 12f * ui, top(sz.second) + sz.second - 12f * ui)
            x += sz.first + 24f * ui
            wh = maxOf(wh, sz.second)
        }
        cy += wh + 24f * ui

        // ---- progress bars
        heading("Progress bars (progressbartype)")
        x = 24f * ui
        val pbName = db.spritesOfKind(SpriteKind.PROGRESS_BAR).firstOrNull { it.texture != null && it.texture2 != null && it.horizontal }?.name
        if (pbName != null) {
            for (p in listOf(0.25f, 0.6f, 1f)) {
                val nat = s.naturalSize(pbName) ?: (72f to 18f)
                val dw = nat.first * ui * 1.5f
                val dh = nat.second * ui * 1.5f
                s.draw(batch, pbName, x, top(dh), dw, dh, progress = p)
                x += dw + 20f * ui
            }
            kit.fontSmall.color = kit.dim
            kit.fontSmall.draw(batch, pbName, x, top(0f))
        }
        cy += 48f * ui

        // ---- fonts
        heading("Bitmap fonts (gfx/fonts)")
        val fonts = assets.fonts
        for (name in fontNames) {
            val f = fonts.font(name)
            kit.fontSmall.color = kit.dim
            kit.fontSmall.draw(batch, name, 24f * ui, top(0f))
            cy += kit.fontSmall.lineHeight
            if (f == null) {
                kit.fontSmall.color = Color(1f, 0.5f, 0.4f, 1f)
                kit.fontSmall.draw(batch, "(font files missing -> fallback)", 24f * ui, top(0f))
                cy += kit.fontSmall.lineHeight + 8f * ui
                continue
            }
            val oldScale = f.data.scaleX
            f.data.setScale(ui * 1.2f)
            f.draw(batch, sample, 24f * ui, top(0f))
            cy += f.lineHeight + 14f * ui
            f.data.setScale(oldScale)
        }
        cy += 40f * ui
        contentHeight = cy
    }

    override fun hide() {
        batch.dispose()
    }
}
