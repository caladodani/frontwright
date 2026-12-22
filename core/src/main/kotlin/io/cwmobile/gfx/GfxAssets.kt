package io.cwmobile.gfx

import com.badlogic.gdx.utils.Disposable
import io.cwmobile.data.DataRoot
import java.util.concurrent.atomic.AtomicReference

/**
 * Entry point of the asset pipeline: texture LRU, sprite database (parsed in the background), bitmap fonts, flags.
 * Everything is read from the data root at runtime. Create on the GL thread, call [update] once per frame.
 */
class GfxAssets(val root: DataRoot, budgetMb: Int = 192, forceCpuDecode: Boolean = false) : Disposable {
    val textures = TextureManager(root, (System.getProperty("cw.texBudgetMB")?.toLongOrNull() ?: budgetMb.toLong()) * 1024L * 1024L, forceCpuDecode)
    val flags = FlagProvider(root)

    private val dbRef = AtomicReference<GfxDatabase?>(null)
    @Volatile var dbLoadMillis = 0L
        private set

    /** Sprite/font definitions; EMPTY until the background parse finishes (check [ready]). */
    val db: GfxDatabase get() = dbRef.get() ?: GfxDatabase.EMPTY
    val ready: Boolean get() = dbRef.get() != null

    private var renderer: SpriteRenderer? = null
    private var fontReg: FontRegistry? = null
    private var fontsFor: GfxDatabase? = null

    init {
        Thread({
            val t0 = System.currentTimeMillis()
            val d = try { GfxDatabase.load(root) } catch (t: Throwable) { gfxErr("gfx database failed", t); GfxDatabase.EMPTY }
            dbLoadMillis = System.currentTimeMillis() - t0
            gfxLog("gfx database: ${d.spriteCount} sprites, ${d.fontNames.size} fonts from ${d.fileCount} files in ${dbLoadMillis} ms")
            dbRef.set(d)
        }, "cw-gfx-db").also { it.isDaemon = true }.start()
    }

    /** Valid once the database is [ready]. */
    val sprites: SpriteRenderer
        get() {
            val d = db
            val r = renderer
            if (r != null && r.db === d) return r
            r?.dispose()
            return SpriteRenderer(d, textures, flags).also { renderer = it }
        }

    val fonts: FontRegistry
        get() {
            val d = db
            val r = fontReg
            if (r != null && fontsFor === d) return r
            r?.dispose()
            fontsFor = d
            return FontRegistry(root, d, textures).also { fontReg = it }
        }

    fun update() = textures.pump()

    override fun dispose() {
        renderer?.dispose()
        fontReg?.dispose()
        textures.dispose()
    }
}
