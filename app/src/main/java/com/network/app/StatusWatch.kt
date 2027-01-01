package com.network.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.FileObserver
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File

/**
 * While WhatsApp is in use, shows a very small preview of the status video it has just fetched or opened, with a save button.
 *
 * WhatsApp doesn't say which status is on screen, so this goes by what happens to the files in its status folder:
 *  - a video that has just been downloaded (the first time a status is seen, or a little before: WhatsApp fetches ahead);
 *  - a video that has just been opened, which is how one that is watched again can be noticed (how reliably depends on the phone).
 * The picture on the card shows which video it means, and tapping the picture steps through the other recent ones.
 */
class StatusWatchService : Service() {
    private val h = Handler(Looper.getMainLooper())
    private val wm get() = getSystemService(WindowManager::class.java)
    private val watchers = HashMap<String, FileObserver>()
    private val recent = ArrayList<File>()                   // newest first
    private val mute = HashMap<String, Long>()               // our own reading of a file also "opens" it
    private var card: View? = null
    private var latest: File? = null
    private var dismissed = ""
    private var dismissedAt = 0L
    private var pick = 0
    private var turn = 0                                     // which card a thumbnail that arrives late belongs to
    private val hide = Runnable { remove() }
    private val present = Runnable { latest?.let { offer(it) } }
    // WhatsApp makes its status folder only once a status has been seen, so keep looking for it
    private val look = object : Runnable { override fun run() { watch(); h.postDelayed(this, 30_000) } }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(7011, note(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(7011, note())
        } catch (_: Exception) { stopSelf(); return START_NOT_STICKY }
        if (i?.action == STOP) { StatusWatch.set(this, false); stopSelf(); return START_NOT_STICKY }
        Net.init(this)
        if (!StatusWatch.wanted(this) || !StatusWatch.allowed(this)) { stopSelf(); return START_NOT_STICKY }
        h.removeCallbacks(look); look.run()
        return START_STICKY
    }

    override fun onDestroy() {
        h.removeCallbacksAndMessages(null)
        watchers.values.forEach { it.stopWatching() }; watchers.clear()
        remove(); super.onDestroy()
    }

    private fun note(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("status", "Status saver button", NotificationManager.IMPORTANCE_MIN))
        val off = PendingIntent.getService(this, 2, Intent(this, StatusWatchService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "status").setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Status saver is watching").setContentText("Tap to turn off").setContentIntent(off).setOngoing(true).setShowWhen(false).build()
    }

    @Suppress("DEPRECATION")
    private fun watch() {
        for (dir in StatusSaver.folders()) {
            val path = dir.absolutePath
            if (!dir.isDirectory) { watchers.remove(path)?.stopWatching(); continue }
            if (path in watchers) continue
            val o = object : FileObserver(path, MOVED_TO or CLOSE_WRITE or OPEN) {
                override fun onEvent(event: Int, name: String?) {
                    if (name != null) h.post { noticed(File(dir, name)) }
                }
            }
            o.startWatching(); watchers[path] = o
        }
    }

    private fun noticed(f: File) {
        if (!StatusSaver.isVideo(f) || Net.uiVisible) return          // Network's own Status saver screen reads every file
        val now = System.currentTimeMillis()
        if (now < (mute[f.absolutePath] ?: 0L) || f.length() == 0L) return
        recent.remove(f); recent.add(0, f)
        while (recent.size > 12) recent.removeAt(recent.size - 1)
        latest = f
        h.removeCallbacks(present); h.postDelayed(present, 500)       // one card for a burst of events
    }

    private fun offer(f: File) {
        if (f.absolutePath == dismissed && System.currentTimeMillis() - dismissedAt < 30_000) return
        if (!overWhatsApp()) return
        pick = 0; show(f)
    }

    /** With usage access, the card only appears over WhatsApp. Without it there is no telling, so it appears anyway. */
    private fun overWhatsApp(): Boolean = try {
        val now = System.currentTimeMillis()
        val events = getSystemService(UsageStatsManager::class.java).queryEvents(now - 6 * 3_600_000L, now)
        val e = UsageEvents.Event(); var front: String? = null
        while (events.hasNextEvent()) { events.getNextEvent(e); if (e.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) front = e.packageName }
        front == null || front == "com.whatsapp" || front == "com.whatsapp.w4b"
    } catch (_: Exception) { true }

    private fun choices(): List<File> {
        val all = StatusSaver.folders().flatMap { it.listFiles()?.toList() ?: emptyList() }
            .filter { StatusSaver.isVideo(it) }.sortedByDescending { it.lastModified() }
        return (recent.filter { it.exists() } + all).distinct()
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun round(color: Int, r: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(r).toFloat() }

    private fun show(f: File) {
        remove()
        val mine = ++turn
        val picture = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = round(Color.DKGRAY, 8); clipToOutline = true; contentDescription = "Video to be saved. Tap for another" }
        val close = TextView(this).apply { text = "✕"; setTextColor(Color.WHITE); textSize = 12f; gravity = Gravity.CENTER; background = round(0xB0000000.toInt(), 11); contentDescription = "Close" }
        val frame = FrameLayout(this).apply {
            addView(picture, FrameLayout.LayoutParams(dp(52), dp(76)))
            addView(close, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.TOP or Gravity.END))
        }
        val save = ImageView(this).apply {
            setImageResource(android.R.drawable.stat_sys_download_done); setColorFilter(Color.WHITE); scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = round(0xFF2952CC.toInt(), 18); setPadding(dp(8), dp(8), dp(8), dp(8)); contentDescription = "Save this status video"
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            background = round(0xE61C2333.toInt(), 12); setPadding(dp(4), dp(4), dp(4), dp(4))
            addView(frame, LinearLayout.LayoutParams(dp(52), dp(76)))
            addView(save, LinearLayout.LayoutParams(dp(36), dp(36)).apply { topMargin = dp(4) })
        }
        close.setOnClickListener { dismissed = f.absolutePath; dismissedAt = System.currentTimeMillis(); remove() }
        picture.setOnClickListener {
            val list = choices()
            if (list.size > 1) { pick = (pick + 1) % list.size; show(list[pick]) }
        }
        save.setOnClickListener {
            save.isEnabled = false; quiet(f)
            h.removeCallbacks(hide)
            Thread {
                val ok = StatusSaver.save(StatusSaver.Item(f, true))
                h.post {
                    toast(this, if (ok) "Saved in Networkapp / Status saver" else "Couldn't save")
                    if (mine == turn) { dismissed = f.absolutePath; dismissedAt = System.currentTimeMillis(); remove() }
                }
            }.start()
        }
        val p = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
        p.gravity = Gravity.BOTTOM or Gravity.END; p.x = dp(8); p.y = dp(120)
        try { wm.addView(box, p) } catch (_: Exception) { return }
        card = box
        h.postDelayed(hide, 8_000)
        quiet(f)
        Thread {
            val b = StatusSaver.thumb(StatusSaver.Item(f, true))
            h.post { quiet(f); if (mine == turn && b != null) picture.setImageBitmap(b) }
        }.start()
    }

    private fun quiet(f: File) { mute[f.absolutePath] = System.currentTimeMillis() + 3_000 }

    private fun remove() {
        h.removeCallbacks(hide)
        val v = card ?: return; card = null
        try { wm.removeViewImmediate(v) } catch (_: Exception) {}
    }
}

private const val STOP = "stop"

object StatusWatch {
    var on by mutableStateOf(false)
        private set
    private fun prefs(c: Context) = c.getSharedPreferences("statuswatch", 0)
    fun wanted(c: Context) = prefs(c).getBoolean("on", false)
    fun allowed(c: Context) = Settings.canDrawOverlays(c) && StatusSaver.allowed(c)
    /** Remembers the switch and starts the service again if it should be running. */
    fun load(c: Context) { on = wanted(c); if (on && allowed(c)) start(c) }
    fun set(c: Context, v: Boolean) {
        on = v; prefs(c).edit().putBoolean("on", v).apply()
        if (v) start(c) else c.stopService(Intent(c, StatusWatchService::class.java))
    }
    private fun start(c: Context) { try { c.startForegroundService(Intent(c, StatusWatchService::class.java)) } catch (_: Exception) {} }
}
