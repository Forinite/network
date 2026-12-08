package com.network.app

import android.Manifest
import android.app.*
import android.bluetooth.BluetoothAdapter
import android.content.*
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/**
 * Keeps Network running in the background.
 *
 * Why the "location" type matters: Google's Nearby search (and the Bluetooth scan) count as location access. With the location permission
 * set to "While using the app", Android only allows it in the background if this service is also declared as a location service.
 * Without it the search fails with 8034 MISSING_PERMISSION_ACCESS_COARSE_LOCATION as soon as Network leaves the screen, even though
 * every permission is granted. The "microphone" type is added only while a call is running, so a call keeps working with the screen off.
 */
class NetService : Service() {
    private var rx: BroadcastReceiver? = null
    override fun onCreate() {
        super.onCreate(); Net.init(this)
        rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                    BluetoothAdapter.STATE_OFF -> Net.notify("Bluetooth is off", "Network keeps working over Wi-Fi. Turn Bluetooth on to reach people who aren't on Wi-Fi")
                    BluetoothAdapter.STATE_ON -> Net.restart()
                }
            }
        }
        ContextCompat.registerReceiver(this, rx!!, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
    }
    override fun onDestroy() { rx?.let { unregisterReceiver(it) }; if (me === this) me = null; super.onDestroy() }
    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, f: Int, s: Int): Int {
        Net.init(this); me = this
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(NotificationChannel("svc", "Network running", NotificationManager.IMPORTANCE_LOW))
        foreground()
        Net.start()
        return START_STICKY
    }

    private fun foreground() {
        val n = NotificationCompat.Builder(this, "svc").setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Network is connected").setContentText("Listening for nearby people").setOngoing(true).build()
        val want = types(this); current = want
        // Android refuses location / microphone types when Network isn't on screen at that moment: try with less, and the
        // full set is applied again the next time Network opens (MainActivity.onStart -> refreshTypes)
        val mic = if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        val tries = listOf(want, want and mic.inv(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE).distinct()
        for ((i, t) in tries.withIndex()) {
            try {
                ServiceCompat.startForeground(this, 1, n, t)
                NLog.add("Background service: ${typeNames(t)}" + if (i > 0) " (Android refused ${typeNames(want)} right now; retried when Network opens)" else "")
                if (i > 0) current = -1
                return
            } catch (_: Exception) {}
        }
    }

    companion object {
        private var me: NetService? = null
        private var current = -1

        private fun granted(c: Context, p: String) = ContextCompat.checkSelfPermission(c, p) == PackageManager.PERMISSION_GRANTED
        fun types(c: Context): Int {
            var t = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            if (Build.VERSION.SDK_INT >= 29 && (granted(c, Manifest.permission.ACCESS_COARSE_LOCATION) || granted(c, Manifest.permission.ACCESS_FINE_LOCATION)))
                t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            val inCall = Mesh.call?.let { it.state != "ended" } == true
            if (Build.VERSION.SDK_INT >= 30 && inCall && granted(c, Manifest.permission.RECORD_AUDIO))
                t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            return t
        }
        private fun typeNames(t: Int) = listOfNotNull("connected device",
            if (t and ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION != 0) "location" else null,
            if (Build.VERSION.SDK_INT >= 30 && t and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0) "microphone" else null).joinToString(" + ")

        /** Re-applies the service types (after a permission was granted, or a call started / ended). Call while the app is on screen. */
        fun refreshTypes(c: Context) {
            val s = me ?: return
            if (types(c) == current) return
            s.foreground()
        }
    }
}
