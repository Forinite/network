package com.network.app

import android.app.*
import android.bluetooth.BluetoothAdapter
import android.content.*
import androidx.core.content.ContextCompat
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

class NetService : Service() {
    private var rx: BroadcastReceiver? = null
    override fun onCreate() {
        super.onCreate(); Net.init(this)
        rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                    BluetoothAdapter.STATE_OFF -> Net.notify("Bluetooth is off", "Turn it on so Network can find people nearby")
                    BluetoothAdapter.STATE_ON -> Net.restart()
                }
            }
        }
        ContextCompat.registerReceiver(this, rx!!, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
    }
    override fun onDestroy() { rx?.let { unregisterReceiver(it) }; super.onDestroy() }
    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, f: Int, s: Int): Int {
        Net.init(this)
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("svc", "Network running", NotificationManager.IMPORTANCE_LOW))
        val n = NotificationCompat.Builder(this, "svc").setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Network is connected").setContentText("Listening for nearby people").setOngoing(true).build()
        ServiceCompat.startForeground(this, 1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        Net.start()
        return START_STICKY
    }
}
