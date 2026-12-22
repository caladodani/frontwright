package io.cwmobile

import com.badlogic.gdx.Gdx

/** Debug profiler (`--es sample 1`): samples the stack of the render thread every few ms and logs the hottest io.cwmobile methods (self, call stacks and inclusive) every 20 s. */
object Sampler {
    fun start(target: Thread) {
        val self = HashMap<String, Int>(); val incl = HashMap<String, Int>(); val stacks = HashMap<String, Int>()
        var n = 0; var last = System.nanoTime()
        Thread({
            while (true) {
                try { Thread.sleep(3) } catch (_: InterruptedException) { return@Thread }
                val st = target.stackTrace
                if (st.isEmpty()) continue
                n++
                var first = true
                val seen = HashSet<String>()
                val sig = StringBuilder(); var c = 0
                for (f in st) {
                    if (!f.className.startsWith("io.cwmobile")) continue
                    val short = f.className.removePrefix("io.cwmobile.")
                    val k = short + "." + f.methodName + ":" + f.lineNumber
                    val km = short + "." + f.methodName
                    if (first) { self.merge(k, 1, Int::plus); first = false }
                    if (c++ < 6) sig.append(short.substringAfterLast('.')).append('.').append(f.methodName).append(':').append(f.lineNumber).append(" < ")
                    if (seen.add(km)) incl.merge(km, 1, Int::plus)
                }
                stacks.merge(sig.toString(), 1, Int::plus)
                if (System.nanoTime() - last > 20_000_000_000L) {
                    last = System.nanoTime()
                    val sb = StringBuilder("sample n=$n\n self:")
                    self.entries.sortedByDescending { it.value }.take(14).forEach { sb.append("\n  ").append(it.value).append(' ').append(it.key) }
                    sb.append("\n stacks:")
                    stacks.entries.sortedByDescending { it.value }.take(30).forEach { sb.append("\n  ").append(it.value).append(' ').append(it.key) }
                    sb.append("\n incl:")
                    incl.entries.sortedByDescending { it.value }.take(160).forEach { sb.append("\n  ").append(it.value).append(' ').append(it.key) }
                    Gdx.app.log("CwMobile", sb.toString())
                    self.clear(); incl.clear(); stacks.clear(); n = 0
                }
            }
        }, "cw-sampler").also { it.isDaemon = true }.start()
    }
}
