package io.cwmobile.desktop

import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import io.cwmobile.CwMobileGame
import io.cwmobile.data.DataRoot
import java.io.File

/**
 * Desktop launcher for fast iteration.
 * Data root: first program argument, else the `cw.dataRoot` system property.
 */
fun main(args: Array<String>) {
    val dataRoot = args.firstOrNull()?.let { DataRoot(File(it)) } ?: DataRoot.fromSystemProperty()

    val config = Lwjgl3ApplicationConfiguration().apply {
        setTitle(CwMobileGame.TITLE)
        // -Pcw.window=1560x720 tries a phone shaped window (half of 3120x1440; together with -Pcw.density=1.6 the dp sizes match the phone)
        val wh = System.getProperty("cw.window")?.split('x')?.mapNotNull { it.trim().toIntOrNull() }
        if (wh != null && wh.size == 2) setWindowedMode(wh[0], wh[1]) else setWindowedMode(1280, 720)
        useVsync(true)
        setForegroundFPS(60)
    }
    // Preprocessed map index cache; override with -Dcw.cacheDir=<dir>.
    val cacheDir = File(System.getProperty("cw.cacheDir") ?: ".cwcache")
    Lwjgl3Application(CwMobileGame(dataRoot, cacheDir), config)
}
