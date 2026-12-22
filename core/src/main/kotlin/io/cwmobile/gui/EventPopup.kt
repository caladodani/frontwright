package io.cwmobile.gui

import io.cwmobile.data.EventDef
import io.cwmobile.data.GameData

/**
 * Presents events with interface/eventwindow.gui. Events opened with [open] / [enqueue] (the event browser, start events) are view only.
 * Events fired by the game ([fire]) are live: choosing an option runs that option's effects through the script world [fx].
 */
class EventPopup(
    private val view: GuiView,
    private val lib: GuiLibrary,
    private val data: GameData,
    private val playerTag: () -> String,
    private val toast: (String) -> Unit,
) {
    val ok: Boolean = lib.loadFile("interface/eventwindow.gui") && lib.has("EventWindow")
    private val queue = ArrayDeque<String>()
    private val liveQueue = HashMap<String, io.cwmobile.fx.LiveEvent>()
    private var live: io.cwmobile.fx.LiveEvent? = null
    /** Script world that runs the effects of live events. */
    var fx: io.cwmobile.fx.FxWorld? = null
    /** Called when a live event window opens (the game pauses). */
    var onLiveShown: (() -> Unit)? = null
    /** Called when the last event window was closed and none waits (the game resumes if an event paused it). */
    var onIdle: (() -> Unit)? = null
    private var current: GuiNode? = null
    var currentId: String? = null
        private set
    val isOpen get() = current != null
    /** Hidden while the in-game menu is open (the menu is a stage actor and would be drawn beneath this window). */
    var hidden = false
        set(v) { field = v; current?.visible = !v }
    /** A live event waits for an answer (back and minimize do not dismiss it). */
    val isLive get() = live != null
    val pending get() = queue.size

    /** Live events on screen or waiting, in the order they will be answered (for saves). */
    fun pendingLive(): List<io.cwmobile.fx.LiveEvent> = listOfNotNull(live) + queue.mapNotNull { liveQueue[it] }

    /** Drop everything shown or waiting (after loading a save). */
    fun clearAll() { queue.clear(); liveQueue.clear(); close(false) }

    fun enqueue(ids: List<String>) { queue.addAll(ids); if (current == null) next() }

    /** Show a live event of the game; its option effects run when the player chooses. */
    fun fire(ev: io.cwmobile.fx.LiveEvent) {
        val key = "live:" + ev.id + ":" + System.nanoTime()
        liveQueue[key] = ev
        queue.addLast(key)
        if (current == null) next()
    }

    fun open(id: String) {
        // a live event the player has not answered yet is not lost when a view-only event is opened over it: it comes back afterwards
        val lv = live
        queue.addFirst(id)
        if (lv != null) { val key = "live:" + lv.id + ":" + System.nanoTime(); liveQueue[key] = lv; queue.add(1, key) }
        if (current != null) close(false)
        next()
    }

    fun close(showNext: Boolean = true) {
        current?.let { view.remove(it) }
        current = null; currentId = null; live = null
        if (showNext) next()
    }

    /** Title and description of a live event as the window would show them (plain text), for the log of automatic runs. */
    fun describe(ev: io.cwmobile.fx.LiveEvent): String {
        val def = data.events[ev.id] ?: return ev.id
        val f = view.ctx.formatter ?: return ev.id
        view.ctx.locCtx.fx = fx
        view.ctx.locCtx.setEvent(ev.tag, ev.from, ev.targets)
        val tk = fx?.eventTitleKey(def, ev.tag, ev.from, ev.targets) ?: def.title
        val dk = fx?.eventDescKey(def, ev.tag, ev.from, ev.targets) ?: def.desc
        val pic = fx?.eventPicture(def, ev.tag, ev.from, ev.targets) ?: def.picture
        val title = tk?.let { io.cwmobile.gui.LocFormatter.plain(f.key(it, view.ctx.locCtx)) } ?: ""
        val desc = dk?.let { io.cwmobile.gui.LocFormatter.plain(f.key(it, view.ctx.locCtx)).replace("\n", " ") } ?: ""
        val opts = (fx?.visibleOptions(ev.id, ev.tag, ev.from) ?: def.options.indices.toList()).joinToString(" / ") { i -> def.options[i].name?.let { n -> io.cwmobile.gui.LocFormatter.plain(f.key(n, view.ctx.locCtx)) } ?: "?" }
        return "${ev.id} [${ev.tag} from ${ev.from}] pic=$pic TITLE: $title DESC: ${desc.take(220)} OPTIONS: ${opts.take(200)}"
    }

    private fun next() {
        while (queue.isNotEmpty()) {
            val key = queue.removeFirst()
            val lv = liveQueue.remove(key)
            val id = lv?.id ?: key
            val def = data.events[id]
            if (def == null) { toast("Event $id not found"); continue }
            live = lv
            build(def)
            if (lv != null) onLiveShown?.invoke()
            return
        }
        onIdle?.invoke()
    }

    private fun fmt(key: String?, fallback: String = ""): String {
        if (key == null) return fallback
        val f = view.ctx.formatter ?: return data.localisation.display(key, key)
        // ROOT / THIS are the country the event is for, FROM the sender; the event targets the sender saved are known to the text
        val lv = live
        view.ctx.locCtx.fx = fx
        view.ctx.locCtx.setEvent(lv?.tag ?: playerTag(), lv?.from, lv?.targets ?: emptyMap())
        return f.key(key, view.ctx.locCtx)
    }

    private fun build(def: EventDef) {
        val news = def.type == "news_event" && lib.has("EventWindow_News")
        val root = lib.build(if (news) "EventWindow_News" else "EventWindow") ?: return
        root.center()
        val lvNow = live
        val tTag = lvNow?.tag ?: playerTag()
        val titleKey = fx?.eventTitleKey(def, tTag, lvNow?.from, lvNow?.targets ?: emptyMap()) ?: def.title
        val descKey = fx?.eventDescKey(def, tTag, lvNow?.from, lvNow?.targets ?: emptyMap()) ?: def.desc
        root.setText("Title", fmt(titleKey, def.id))
        val desc = root.find("Description") as? TextNode
        desc?.setText(fmt(descKey, ""))
        desc?.fixedSize = true
        val pic = fx?.eventPicture(def, tTag, lvNow?.from, lvNow?.targets ?: emptyMap()) ?: def.picture
        root.icon("event_picture")?.apply {
            if (pic != null && view.ctx.assets.db.sprite(pic) != null) sprite = pic
        }
        // a live event must be answered (closing it would drop its effects); view-only events can be dismissed
        if (live == null) root.button("btn_minimize")?.onClick = { close() }
        root.hideAll("btn_minimize_unused")

        val ctx = view.ctx
        val maxH = ctx.guiH - 24f
        if (!news) {
            val mid = root.find("midsection")
            val bottom = root.find("bottom_Window")
            if (mid != null && bottom != null && desc != null) {
                val natural = desc.layoutFor(ctx)?.height ?: 100f
                val optH = 47f * def.options.size.coerceAtLeast(1).coerceAtMost(8) + 30f
                val bottomH = maxOf(206f, optH + 40f)
                val midH = natural.coerceIn(60f, maxOf(60f, maxH - 121f - bottomH)) + 20f
                mid.hDim = Dim(midH, false)
                bottom.y = 121f + midH
                bottom.hDim = Dim(bottomH, false)
                root.hDim = Dim(121f + midH + bottomH, false)
                // description scrolls when it does not fit
                val list = ListNode("list", "desc_list")
                list.x = 31f; list.y = 8f; list.wDim = Dim(515f, false); list.hDim = Dim(midH - 12f, false)
                mid.children.remove(desc)
                desc.x = 0f; desc.y = 0f
                list.add(desc)
                mid.add(list)
            }
        }
        if (news) {
            // the file places the option grid at a fixed y that lands on top of the article: stack it below the text and grow the paper
            val bottom = root.find("bottom_Window")
            if (bottom != null && desc != null) {
                val natural = (desc.layoutFor(ctx)?.height ?: 100f).coerceAtMost(maxH)
                val optH = 47f * def.options.size.coerceAtLeast(1)
                val h = maxOf(595f, 121f + 170f + natural + 24f + optH + 40f).coerceAtMost(maxH)
                root.hDim = Dim(h, false)
                bottom.y = h - optH - 40f
            }
        }
        root.hideAll("bottom_window_end")

        val grid = root.find("options_grid")
        grid?.clearItems()
        val lv = live
        // a live event offers the options whose own trigger holds; a view-only one lists them all
        val shown: List<Int> = if (lv != null) (fx?.visibleOptions(def.id, lv.tag, lv.from) ?: def.options.indices.toList()).ifEmpty { def.options.indices.toList() } else def.options.indices.toList()
        val names: List<Pair<Int, io.cwmobile.data.EventOption>> = if (def.options.isEmpty()) listOf(-1 to io.cwmobile.data.EventOption(null)) else shown.map { it to def.options[it] }
        for ((idx, o) in names) {
            val e = lib.build("event_option_entry") ?: continue
            e.setText("Name", fmt(o.name, "Continue"))
            (e.find("Name") as? TextNode)?.apply { this.maxW = 280f; this.maxH = 44f; fixedSize = true; wDim = Dim(280f, false); hDim = Dim(44f, false); x = 10f }
            e.backgroundButton { if (lv != null && idx >= 0) fx?.chooseOption(lv, idx); close() }
            grid?.add(e)
        }
        current = root
        root.visible = !hidden
        currentId = def.id
        view.add(root)
    }
}

/** Make a container clickable (it has a background so it is hittable). */
fun GuiNode.backgroundButton(click: () -> Unit) { onClick = click }
