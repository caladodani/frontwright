package io.cwmobile.ui

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.ScreenAdapter
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Image
import com.badlogic.gdx.scenes.scene2d.ui.ScrollPane
import com.badlogic.gdx.scenes.scene2d.ui.Table
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener
import com.badlogic.gdx.scenes.scene2d.utils.ClickListener
import com.badlogic.gdx.utils.Align
import com.badlogic.gdx.utils.viewport.ScreenViewport
import io.cwmobile.CwMobileGame
import io.cwmobile.data.Bookmark
import io.cwmobile.game.CountryInfo
import io.cwmobile.game.GameSession

/** Bookmark + country selection. */
class SelectScreen(private val app: CwMobileGame) : ScreenAdapter() {
    private val kit = app.kit
    private val data = app.data!!
    private val stage = Stage(ScreenViewport())

    private class Entry(val tag: String, val name: String, val rgb: Int, val major: Boolean)

    private var bookmark: Bookmark? = data.bookmarks.firstOrNull { it.isDefault } ?: data.bookmarks.firstOrNull()
    private var selected: String? = bookmark?.defaultCountry
    private var query = ""

    private val listTable = Table()
    private val detail = Table()
    private val bookmarkRow = Table()
    private val startButton = kit.button("Start") { startNew() }
    private val allEntries: List<Entry>

    init {
        allEntries = data.historyTags().filter { it in data.countries }.map { tag ->
            val c = data.countries[tag]!!
            Entry(tag, data.countryName(tag), c.color.packed, false)
        }.sortedBy { it.name.lowercase() }
        buildUi()
        refreshBookmarks()
        refreshList()
        refreshDetail()
        autoStartIfRequested()
    }

    private fun majors(): List<String> = bookmark?.countries?.map { it.tag }?.filter { it in data.countries } ?: emptyList()

    private fun buildUi() {
        val s = kit.s
        val root = Table()
        root.setFillParent(true)
        root.background = kit.tint(kit.bg)
        root.pad(12f * s)

        // left column: search + list
        val left = Table()
        left.add(kit.label("Choose a country", "title")).left().padBottom(8f * s).row()
        val search = TextField("", kit.skin)
        search.messageText = "Search name or tag"
        search.addListener(object : ChangeListener() {
            override fun changed(event: ChangeEvent?, actor: com.badlogic.gdx.scenes.scene2d.Actor?) {
                query = search.text.trim().lowercase()
                refreshList()
            }
        })
        left.add(search).growX().height(kit.s * 44f).padBottom(8f * s).row()
        val scroll = ScrollPane(listTable, kit.skin)
        scroll.setScrollingDisabled(true, false)
        scroll.setFadeScrollBars(false)
        scroll.setOverscroll(false, false)
        left.add(scroll).grow()

        // right column: bookmarks + details + start
        val right = Table()
        right.top()
        right.add(kit.label("Start date", "small")).left().row()
        right.add(bookmarkRow).left().padBottom(10f * s).row()
        detail.pad(12f * s)
        detail.background = kit.tint(kit.panel)
        detail.top().left()
        right.add(detail).grow().padBottom(10f * s).row()
        val buttons = Table()
        if (app.hasSave()) buttons.add(kit.button("Continue saved game") { continueSaved() }).height(52f * s).padRight(10f * s)
        buttons.add(kit.button("Asset gallery (debug)") { app.screen = AssetGalleryScreen(app) }).height(52f * s).padRight(10f * s)
        buttons.add(startButton).height(52f * s).minWidth(180f * s)
        right.add(buttons).right()

        root.add(left).width(stage.width.coerceAtLeast(1f) * 0.40f).growY().padRight(12f * s)
        root.add(right).grow()
        stage.addActor(root)
        this.root = root
        this.leftCell = root.getCell(left)
    }

    private lateinit var root: Table
    private lateinit var leftCell: com.badlogic.gdx.scenes.scene2d.ui.Cell<*>

    private fun refreshBookmarks() {
        bookmarkRow.clear()
        for (b in data.bookmarks) {
            val name = data.localisation.display(b.name ?: b.id) + (b.date?.let { "  ${it.year}.${it.month}.${it.day}" } ?: "")
            val btn = kit.button(name, toggle = true) {}
            btn.isChecked = b === bookmark
            btn.clearListeners()
            btn.addListener(object : ClickListener() {
                override fun clicked(event: InputEvent?, x: Float, y: Float) {
                    bookmark = b
                    selected = b.defaultCountry ?: selected
                    refreshBookmarks(); refreshList(); refreshDetail()
                }
            })
            bookmarkRow.add(btn).padRight(8f * kit.s).height(kit.s * 44f)
        }
    }

    private fun refreshList() {
        listTable.clear()
        listTable.top().left()
        val q = query
        val majorSet = majors()
        fun matches(e: Entry) = q.isEmpty() || e.name.lowercase().contains(q) || e.tag.lowercase().contains(q)
        val seen = HashSet<String>()
        val rows = ArrayList<Entry>()
        for (t in majorSet) {
            val e = allEntries.firstOrNull { it.tag == t } ?: data.countries[t]?.let { Entry(t, data.countryName(t), it.color.packed, true) } ?: continue
            if (matches(e) && seen.add(t)) rows.add(Entry(e.tag, e.name, e.rgb, true))
        }
        for (e in allEntries) if (matches(e) && seen.add(e.tag)) rows.add(e)
        var shownDivider = false
        for (e in rows) {
            if (!e.major && !shownDivider && rows.any { it.major }) {
                listTable.add(kit.label("All countries", "small")).left().padTop(8f * kit.s).padBottom(2f * kit.s).row()
                shownDivider = true
            }
            listTable.add(row(e)).growX().minHeight(kit.s * 44f).padBottom(3f * kit.s).row()
        }
        if (rows.isEmpty()) listTable.add(kit.label("No country matches", "small")).pad(8f * kit.s)
    }

    private fun row(e: Entry): Table {
        val t = Table()
        t.background = kit.tint(if (e.tag == selected) kit.accent else kit.panelLight)
        t.add(Image(kit.tintRgb(e.rgb))).size(26f * kit.s, 26f * kit.s).pad(8f * kit.s)
        val l = kit.label(e.name + (if (e.major) "  *" else ""))
        l.setEllipsis(true)
        t.add(l).growX().left().minWidth(0f)
        t.add(kit.label(e.tag, "small")).padRight(10f * kit.s)
        t.addListener(object : ClickListener() {
            override fun clicked(event: InputEvent?, x: Float, y: Float) {
                selected = e.tag
                refreshList(); refreshDetail()
            }
        })
        return t
    }

    private fun refreshDetail() {
        detail.clear()
        val tag = selected
        if (tag == null || tag !in data.countries) {
            detail.add(kit.label("Select a country from the list.", "small"))
            startButton.isDisabled = true
            return
        }
        startButton.isDisabled = false
        startButton.setText("Play as " + kit.safe(data.countryName(tag)))
        val info = CountryInfo.of(data, tag, bookmark?.date ?: io.cwmobile.data.GameDate.START_1936)
        val c = data.countries[tag]!!
        val head = Table()
        head.add(Image(kit.tintRgb(c.color.packed))).size(44f * kit.s, 30f * kit.s).padRight(10f * kit.s)
        head.add(kit.label(info.name, "title"))
        detail.add(head).left().padBottom(8f * kit.s).row()
        detail.add(kit.label("Tag ${info.tag}", "small")).left().row()
        detail.add(kit.label("Ruling party: ${info.rulingPartyName ?: "unknown"}")).left().padTop(6f * kit.s).row()
        detail.add(kit.label("Leader: ${info.leader ?: "unknown"}")).left().row()
        if (info.stability != null) detail.add(kit.label("Stability: ${(info.stability * 100).toInt()}%   War support: ${((info.warSupport ?: 0.0) * 100).toInt()}%", "small")).left().row()
        val trees = data.focusTrees.forCountry(tag)
        detail.add(kit.label("Focus tree: ${trees?.size ?: 0} focuses", "small")).left().padBottom(6f * kit.s).row()
        detail.add(PopularityBars.build(kit, data, info, 460f * kit.s)).left().row()
    }

    private fun startNew() {
        val tag = selected ?: return
        val b = bookmark
        Gdx.app.postRunnable { app.showGame(app.newSession(tag, b)) }
    }

    private fun continueSaved() {
        val sv = app.readSave() ?: return
        val s = app.sessionFromSave(sv) ?: return
        Gdx.app.postRunnable { app.showGame(s) }
    }

    private fun autoStartIfRequested() {
        if (!app.takeDebugOnce("select")) return
        if (System.getProperty("cw.screen") == "gallery") { Gdx.app.postRunnable { app.screen = AssetGalleryScreen(app) }; return }
        System.getProperty("cw.country")?.let { tag ->
            selected = tag
            if (System.getProperty("cw.screen") != "select") Gdx.app.postRunnable { startNew() }
        }
    }

    override fun show() {
        Gdx.input.inputProcessor = stage
        Gdx.input.setCatchKey(com.badlogic.gdx.Input.Keys.BACK, true)
    }

    override fun resize(width: Int, height: Int) {
        stage.viewport.update(width, height, true)
        leftCell.width(width * 0.40f)
        root.invalidateHierarchy()
    }

    override fun render(delta: Float) {
        Gdx.gl.glClearColor(kit.bg.r, kit.bg.g, kit.bg.b, 1f)
        Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT)
        stage.act(delta)
        stage.draw()
    }

    override fun hide() {
        stage.dispose()
    }
}

/** Ideology popularity as labelled horizontal bars coloured with the ideology colour. */
object PopularityBars {
    fun build(kit: UiKit, data: io.cwmobile.data.GameData, info: CountryInfo, width: Float): Table {
        val t = Table()
        t.left()
        val total = info.popularities.sumOf { it.second }.coerceAtLeast(1)
        val labelW = width * 0.34f
        val barW = width * 0.46f
        for ((id, pct) in info.popularities) {
            val rgb = data.ideologies.firstOrNull { it.id == id }?.color?.packed ?: 0x888888
            t.add(kit.label(data.localisation.display(id), "small")).left().width(labelW)
            val bar = Table()
            bar.add(Image(kit.tintRgb(rgb))).width(((pct.toFloat() / total) * barW).coerceAtLeast(1f)).height(14f * kit.s)
            bar.add().growX()
            t.add(bar).width(barW)
            t.add(kit.label("$pct%", "small")).left().padLeft(6f * kit.s).row()
        }
        return t
    }
}
