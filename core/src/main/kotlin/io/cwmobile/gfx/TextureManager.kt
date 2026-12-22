package io.cwmobile.gfx

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.TextureData
import com.badlogic.gdx.utils.Disposable
import io.cwmobile.data.DataRoot
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

internal fun gfxLog(msg: String) {
    if (Gdx.app != null) Gdx.app.log("CwMobile", msg) else println("CwMobile: $msg")
}

internal fun gfxErr(msg: String, t: Throwable? = null) {
    if (Gdx.app != null) Gdx.app.error("CwMobile", msg, t) else println("CwMobile ERROR: $msg ${t ?: ""}")
}

enum class TexState { LOADING, READY, MISSING }

/**
 * Lazy texture loader for game art read from the data root at runtime.
 *
 *  - decode (and file IO) run on background threads, GL upload happens in [pump] on the GL thread;
 *  - ready textures sit in an LRU with a byte budget (GPU size, compressed size when S3TC upload is used);
 *  - entries touched in the current or previous frame are never evicted, so callers must call [tex]/[texOrNull]
 *    every frame they draw and must not keep Texture references across frames;
 *  - unknown / unreadable files yield state MISSING and a generated placeholder, never an exception.
 *
 * All public methods except the constructor must be called from the GL thread.
 */
class TextureManager(
    private val root: DataRoot,
    var budgetBytes: Long = 192L * 1024 * 1024,
    private val forceCpuDecode: Boolean = false,
    /** Mip levels larger than this are skipped when the file ships a mip chain (memory saver). */
    private val maxDimension: Int = 2048,
    workers: Int = 2,
) : Disposable {

    private class Entry(val key: String) {
        @Volatile var state = TexState.LOADING
        var texture: Texture? = null
        var bytes = 0L
        var lastFrame = 0L
        var width = 0
        var height = 0
        var file: File? = null
        var error: String? = null
    }

    private class Loaded(val key: String, val dds: DdsFile?, val pixmap: Pixmap?, val startLevel: Int, val width: Int, val height: Int, val error: String?)

    private val entries = LinkedHashMap<String, Entry>(256, 0.75f, true)
    private val pinned = HashMap<String, Texture>()
    private val done = ConcurrentLinkedQueue<Loaded>()
    private val counter = AtomicInteger()
    private val executor = Executors.newFixedThreadPool(workers, ThreadFactory { r ->
        Thread(r, "cw-tex-${counter.incrementAndGet()}").also { it.isDaemon = true; it.priority = Thread.NORM_PRIORITY - 1 }
    })

    private var frame = 0L
    var usedBytes = 0L
        private set
    var evictions = 0
        private set
    var loadedCount = 0
        private set
    var failedCount = 0
        private set

    /** True when compressed S3TC (DXT) textures can be uploaded directly. Detected lazily on the GL thread. */
    val s3tc: Boolean by lazy {
        val g = Gdx.graphics
        val ext = try { Gdx.gl.glGetString(com.badlogic.gdx.graphics.GL20.GL_EXTENSIONS) } catch (t: Throwable) { null }
        gfxLog("GL_RENDERER=${try { Gdx.gl.glGetString(com.badlogic.gdx.graphics.GL20.GL_RENDERER) } catch (t: Throwable) { "?" }}")
        gfxLog("GL extensions: ${ext?.replace(' ', ',')}")
        val has = g != null && (g.supportsExtension("GL_EXT_texture_compression_s3tc") ||
            g.supportsExtension("GL_EXT_texture_compression_dxt1") && g.supportsExtension("GL_ANGLE_texture_compression_dxt5"))
        val ok = !forceCpuDecode && has
        gfxLog("S3TC compressed textures: ${if (ok) "supported (GPU upload)" else "not used (CPU decode)"}")
        ok
    }

    private var placeholderMissing: Texture? = null
    private var placeholderPending: Texture? = null

    // ------------------------------------------------------------------ path handling

    /** Normalise a path from a .gfx/.gui file ("gfx//interface//x.dds", any case, backslashes) to a lookup key. */
    private val keyCache = HashMap<String, String>(1024)

    fun key(path: String): String = keyCache.getOrPut(path) { computeKey(path) }

    private fun computeKey(path: String): String {
        val sb = StringBuilder(path.length)
        var prevSlash = false
        for (c in path.trim()) {
            val ch = if (c == '\\') '/' else c.lowercaseChar()
            if (ch == '/') { if (!prevSlash) sb.append('/'); prevSlash = true } else { sb.append(ch); prevSlash = false }
        }
        return sb.toString().removePrefix("/")
    }

    /** Resolve to an existing file; tries the other of .dds/.tga when the named one is absent. */
    fun resolve(path: String): File? {
        if (root.dir == null) return null
        val k = key(path)
        var f = root.file(k)
        if (f.isFile) return f
        // case-sensitive filesystems: look the file up through its directory
        f = findIgnoreCase(k)
        if (f.isFile) return f
        val dot = k.lastIndexOf('.')
        val stem = if (dot >= 0) k.substring(0, dot) else k
        for (ext in listOf(".dds", ".tga", ".png")) {
            if (k.endsWith(ext)) continue
            val alt = findIgnoreCase(stem + ext)
            if (alt.isFile) return alt
        }
        return f
    }

    private fun findIgnoreCase(rel: String): File {
        var cur = root.dir ?: return File(rel)
        for (part in rel.split('/')) {
            val direct = File(cur, part)
            if (direct.exists()) { cur = direct; continue }
            val match = cur.listFiles()?.firstOrNull { it.name.equals(part, ignoreCase = true) } ?: return File(cur, part)
            cur = match
        }
        return cur
    }

    // ------------------------------------------------------------------ public lookup

    fun state(path: String): TexState = request(path).state

    /** The texture if ready (and marks it used); otherwise null (loading started or file missing). */
    fun texOrNull(path: String): Texture? {
        val e = request(path)
        return if (e.state == TexState.READY) e.texture else null
    }

    /** Ready texture, a transparent 1x1 while loading, or a checker placeholder when missing. */
    fun tex(path: String): Texture {
        val e = request(path)
        return when (e.state) {
            TexState.READY -> e.texture!!
            TexState.LOADING -> pending()
            TexState.MISSING -> missingTexture()
        }
    }

    /** Source pixel size of a ready texture (full-size, even when mips were dropped), or null. */
    fun size(path: String): Pair<Int, Int>? {
        val e = entries[key(path)] ?: return null
        return if (e.state == TexState.READY) e.width to e.height else null
    }

    /** True while at least one request is still decoding or waiting for upload. */
    fun isBusy(): Boolean = entries.values.any { it.state == TexState.LOADING }

    private fun request(path: String): Entry {
        val k = key(path)
        entries[k]?.let { it.lastFrame = frame; return it }
        val e = Entry(k)
        e.lastFrame = frame
        entries[k] = e
        val f = resolve(k)
        if (f == null || !f.isFile) {
            e.state = TexState.MISSING; e.error = "not found"; failedCount++
            if (failedCount <= 40) gfxLog("texture missing: $path")
            return e
        }
        e.file = f
        val useS3 = s3tc
        val maxDim = maxDimension
        executor.execute {
            done.add(try { decodeJob(k, f, useS3, maxDim) } catch (t: Throwable) {
                Loaded(k, null, null, 0, 0, 0, t.toString())
            })
        }
        return e
    }

    // ------------------------------------------------------------------ GL thread pump

    /** Call once per frame: uploads finished decodes (time limited) and evicts over-budget entries. */
    fun pump(maxUploadMillis: Long = 6) {
        frame++
        val start = System.nanoTime()
        while (true) {
            val l = done.poll() ?: break
            finish(l)
            if ((System.nanoTime() - start) / 1_000_000 >= maxUploadMillis) break
        }
        evict()
    }

    private fun finish(l: Loaded) {
        val e = entries[l.key] ?: run { l.pixmap?.dispose(); return }
        if (l.error != null) {
            e.state = TexState.MISSING; e.error = l.error; failedCount++
            gfxErr("texture failed: ${l.key}: ${l.error}")
            return
        }
        try {
            if (l.dds != null) {
                val data = CompressedTextureData(l.dds, l.startLevel)
                val t = Texture(data)
                val mips = l.dds.levelCount - l.startLevel
                t.setFilter(if (mips > 1) Texture.TextureFilter.MipMapLinearLinear else Texture.TextureFilter.Linear, Texture.TextureFilter.Linear)
                e.texture = t
                e.bytes = l.dds.compressedBytes(l.startLevel).toLong()
            } else {
                val pm = l.pixmap!!
                val mip = pm.width * pm.height >= 128 * 128
                val t = Texture(pm, Pixmap.Format.RGBA8888, mip)
                t.setFilter(if (mip) Texture.TextureFilter.MipMapLinearLinear else Texture.TextureFilter.Linear, Texture.TextureFilter.Linear)
                e.texture = t
                val base = pm.width.toLong() * pm.height * 4
                e.bytes = if (mip) base * 4 / 3 else base
                pm.dispose()
            }
            e.width = l.width; e.height = l.height
            e.state = TexState.READY
            usedBytes += e.bytes
            loadedCount++
        } catch (t: Throwable) {
            gfxErr("texture upload failed: ${l.key}", t)
            e.state = TexState.MISSING; e.error = t.toString(); failedCount++
            l.pixmap?.let { if (!it.isDisposed) it.dispose() }
        }
    }

    private fun evict() {
        if (usedBytes <= budgetBytes) return
        val it = entries.entries.iterator()
        while (usedBytes > budgetBytes && it.hasNext()) {
            val e = it.next().value
            if (e.state != TexState.READY || e.lastFrame >= frame - 1) continue
            e.texture?.dispose()
            usedBytes -= e.bytes
            evictions++
            it.remove()
        }
    }

    // ------------------------------------------------------------------ helpers for other subsystems

    /** Synchronously load and keep forever (until [dispose]); used for font pages. Returns null if unreadable. */
    fun pin(path: String): Texture? {
        val k = key(path)
        pinned[k]?.let { return it }
        val f = resolve(k)?.takeIf { it.isFile } ?: return null
        return try {
            val l = decodeJob(k, f, false, 4096)
            val pm = l.pixmap ?: return null
            val t = Texture(pm, Pixmap.Format.RGBA8888, false)
            t.setFilter(Texture.TextureFilter.Linear, Texture.TextureFilter.Linear)
            pm.dispose()
            pinned[k] = t
            t
        } catch (t: Throwable) {
            gfxErr("pin failed: $path", t); null
        }
    }

    /** Synchronous CPU decode of an image file (any thread). Null when missing or unsupported. */
    fun readImage(path: String): ImageData? {
        val f = resolve(path)?.takeIf { it.isFile } ?: return null
        return try { decodeFile(f) } catch (t: Throwable) { gfxErr("readImage failed: $path", t); null }
    }

    /**
     * Run [build] on a worker thread to produce a composited Pixmap and store the result as an LRU entry under [name].
     * Returns the same states as normal lookups through [texOrNull]/[tex] using [name] as the path.
     */
    fun composite(name: String, build: () -> Pixmap?) {
        val k = key(name)
        if (entries.containsKey(k)) return
        val e = Entry(k); e.lastFrame = frame; entries[k] = e
        executor.execute {
            done.add(try {
                val pm = build()
                if (pm == null) Loaded(k, null, null, 0, 0, 0, "composite source missing")
                else Loaded(k, null, pm, 0, pm.width, pm.height, null)
            } catch (t: Throwable) { Loaded(k, null, null, 0, 0, 0, t.toString()) })
        }
    }

    /** Free every texture whose normalised path starts with [prefix] (for example a screen's full-screen art when it closes). */
    fun release(prefix: String) {
        val p = key(prefix)
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            val e = it.next().value
            if (!e.key.startsWith(p)) continue
            if (e.state == TexState.READY) { e.texture?.dispose(); usedBytes -= e.bytes }
            it.remove()
        }
    }

    /**
     * Call from the app's resume: when the GL context was destroyed while paused the unmanaged textures are invalid, so every
     * entry is dropped (no GL calls on dead handles) and reloaded on demand. Placeholders are rebuilt too.
     */
    fun contextLost() {
        val probe = entries.values.firstOrNull { it.state == TexState.READY && it.texture != null } ?: return
        if (Gdx.gl.glIsTexture(probe.texture!!.textureObjectHandle)) return
        gfxLog("GL context lost: dropping ${entries.size} texture entries")
        entries.clear(); usedBytes = 0
        placeholderMissing = null; placeholderPending = null
    }

    fun stats(): String =
        "tex ready=$loadedCount used=${usedBytes / 1024 / 1024}MB/${budgetBytes / 1024 / 1024}MB evicted=$evictions missing=$failedCount s3tc=$s3tc"

    private fun pending(): Texture = placeholderPending ?: run {
        val pm = Pixmap(2, 2, Pixmap.Format.RGBA8888)
        pm.setColor(0f, 0f, 0f, 0f); pm.fill()
        Texture(pm).also { pm.dispose(); placeholderPending = it }
    }

    /** Dark/magenta 8x8 checker, generated in code. */
    fun missingTexture(): Texture = placeholderMissing ?: run {
        val pm = Pixmap(8, 8, Pixmap.Format.RGBA8888)
        for (y in 0 until 8) for (x in 0 until 8) {
            pm.drawPixel(x, y, if ((x / 4 + y / 4) % 2 == 0) 0xFF00FFFF.toInt() else 0x400040FF)
        }
        Texture(pm).also {
            pm.dispose(); it.setFilter(Texture.TextureFilter.Nearest, Texture.TextureFilter.Nearest); placeholderMissing = it
        }
    }

    override fun dispose() {
        executor.shutdownNow()
        for (e in entries.values) e.texture?.dispose()
        entries.clear()
        for (t in pinned.values) t.dispose()
        pinned.clear()
        placeholderMissing?.dispose(); placeholderPending?.dispose()
        while (true) { (done.poll() ?: break).pixmap?.dispose() }
        usedBytes = 0
    }

    // ------------------------------------------------------------------ decoding (worker threads)

    private fun decodeFile(f: File): ImageData {
        val bytes = f.readBytes()
        return if (f.extension.equals("tga", true)) TgaDecoder.decode(bytes) else DdsFile.parse(bytes).decode(0)
    }

    private fun decodeJob(k: String, f: File, useS3: Boolean, maxDim: Int): Loaded {
        val bytes = f.readBytes()
        if (f.extension.equals("dds", true)) {
            val dds = DdsFile.parse(bytes)
            // skip big top levels when a mip chain is available
            var start = 0
            while (start < dds.levelCount - 1 && maxOf(dds.levelWidth(start), dds.levelHeight(start)) > maxDim) start++
            if (dds.block != null && useS3) return Loaded(k, dds, null, start, dds.width, dds.height, null)
            val img = dds.decode(start)
            return Loaded(k, null, img.toPixmap(), 0, dds.width, dds.height, null)
        }
        val img = TgaDecoder.decode(bytes)
        return Loaded(k, null, img.toPixmap(), 0, img.width, img.height, null)
    }
}

/**
 * Uploads the compressed mip chain of a [DdsFile] with glCompressedTexImage2D. The file bytes are dropped right after the
 * upload (the data is unmanaged), so a loaded texture costs GPU memory only and not a second copy on the Java heap.
 * After a GL context loss the [TextureManager] reloads such textures lazily ([TextureManager.contextLost]).
 */
class CompressedTextureData(dds: DdsFile, private val startLevel: Int) : TextureData {
    private var dds: DdsFile? = dds
    private val w = dds.levelWidth(startLevel)
    private val h = dds.levelHeight(startLevel)
    override fun getType() = TextureData.TextureDataType.Custom
    override fun isPrepared() = true
    override fun prepare() {}
    override fun consumePixmap(): Pixmap = throw UnsupportedOperationException()
    override fun disposePixmap() = false
    override fun consumeCustomData(target: Int) {
        val d = dds ?: return
        val fmt = d.block!!.glInternal
        for (l in startLevel until d.levelCount) {
            Gdx.gl.glCompressedTexImage2D(
                target, l - startLevel, fmt, d.levelWidth(l), d.levelHeight(l), 0, d.levelSize(l), d.levelBuffer(l),
            )
        }
        dds = null
    }
    override fun getWidth() = w
    override fun getHeight() = h
    override fun getFormat(): Pixmap.Format = Pixmap.Format.RGBA8888
    override fun useMipMaps() = false
    override fun isManaged() = false
}
