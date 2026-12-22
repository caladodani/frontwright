package io.cwmobile.android

import android.os.Bundle
import com.badlogic.gdx.backends.android.AndroidApplication
import com.badlogic.gdx.backends.android.AndroidApplicationConfiguration
import io.cwmobile.CwMobileGame
import io.cwmobile.data.DataRoot
import java.io.File

/**
 * Android entry point.
 * Game data is NOT bundled: the user pushes their own files to
 *   <externalFilesDir>/gamedata   (e.g. /sdcard/Android/data/io.cwmobile/files/gamedata)
 * via `adb push`. No storage permission is required for this app-specific dir.
 */
class AndroidLauncher : AndroidApplication() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val base = getExternalFilesDir(null) ?: filesDir
        val dataDir = File(base, "gamedata")
        if (!dataDir.exists()) dataDir.mkdirs()

        // Debug launch extras: adb shell am start -n io.cwmobile/.android.AndroidLauncher --es screen gallery --ez cpu true
        intent?.extras?.let { x ->
            x.getString("screen")?.let { System.setProperty("cw.screen", it) }
            x.getString("country")?.let { System.setProperty("cw.country", it) }
            if (x.containsKey("uiscale")) System.setProperty("cw.uiScale", x.getFloat("uiscale").toString())
            if (x.containsKey("speed")) System.setProperty("cw.speed", x.getInt("speed").toString())
            if (x.containsKey("texbudget")) System.setProperty("cw.texBudgetMB", x.getInt("texbudget").toString())
            if (x.getBoolean("cpu", false)) System.setProperty("cw.cpuDecode", "1")
            for (k in listOf("mode", "panel", "event", "focusSelect", "dumpGui", "linkFrame", "techFolder", "techScroll", "hook", "bookmark", "milcheck", "units", "unitdump", "glprof", "memlog", "nocache", "war", "moveto", "dumpBattles", "openbattle", "ecoscript", "fxscript", "armyscript", "navscript", "sample", "perfacc", "autoevents")) x.getString(k)?.let { System.setProperty("cw.$k", it) }
            for ((k, p) in listOf("zoom" to "cw.zoom", "cx" to "cw.centerX", "cy" to "cw.centerY")) if (x.containsKey(k)) System.setProperty(p, x.getFloat(k).toString())
            for ((k, p) in listOf("pickx" to "cw.pickX", "picky" to "cw.pickY")) if (x.containsKey(k)) System.setProperty(p, x.getInt(k).toString())
            if (x.containsKey("scroll")) System.setProperty("cw.gallery.scroll", x.getFloat("scroll").toString())
        }

        val config = AndroidApplicationConfiguration().apply {
            useImmersiveMode = true
            useGL30 = true
            useAccelerometer = false
            useCompass = false
        }
        initialize(CwMobileGame(DataRoot(dataDir), File(cacheDir, "map")), config)
    }
}
