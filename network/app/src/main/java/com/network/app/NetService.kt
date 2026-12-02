package com.network.app

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

class NetService : Service() {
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
