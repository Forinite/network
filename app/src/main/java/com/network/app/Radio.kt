package com.network.app

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Asks Android, without showing anything, whether using Wi-Fi Direct or Wi-Fi Aware would shut down something that
 * isn't ours (a hotspot, Quick Share, screen mirroring...). Doing it anyway makes the phone ask "turn off ...?".
 * Background searching only goes ahead when nothing else would be shut down. Android 13+; older versions can't be asked.
 */
object Radio {
    /** The last answer for Wi-Fi Direct was "something else is using it". */
    @Volatile var taken = false
        private set

    fun direct(c: Context, free: () -> Unit, busy: () -> Unit = {}) {
        if (Build.VERSION.SDK_INT < 33) free()
        else ask(c, WifiManager.WIFI_INTERFACE_TYPE_DIRECT, "Wi-Fi Direct", { taken = false; free() }, { taken = true; busy() })
    }
    fun aware(c: Context, free: () -> Unit, busy: () -> Unit = {}) {
        if (Build.VERSION.SDK_INT < 33) free() else ask(c, WifiManager.WIFI_INTERFACE_TYPE_AWARE, "Wi-Fi Aware", free, busy)
    }

    private val waiting = HashSet<String>()      // what we already logged, so the log isn't filled every few seconds

    @androidx.annotation.RequiresApi(33)
    private fun ask(c: Context, type: Int, what: String, free: () -> Unit, busy: () -> Unit) {
        try {
            val app = c.applicationContext
            app.getSystemService(WifiManager::class.java).reportCreateInterfaceImpact(type, false, ContextCompat.getMainExecutor(app)) { can, impacts ->
                // replacing one of our own (Aware for Direct, say) never prompts
                if (can && impacts.all { i -> i.packages.isNotEmpty() && i.packages.all { it == app.packageName } }) { waiting.remove(what); free() }
                else { if (waiting.add(what)) NLog.add("$what: waiting, the Wi-Fi radio is in use"); busy() }
            }
        } catch (_: Exception) { free() }
    }
}
