package com.network.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit

/**
 * Show on a PC: this phone's screen and sound, live, on a computer running Network. The two agree over the mesh, so any kind of link is enough
 * to begin. The PC then opens one direct Wi-Fi connection to this phone. If they share no network, this phone opens a small one of its own
 * and the PC joins it by itself. The messages and the stream format are described in the PC app's Cast.kt.
 */
@SuppressLint("MissingPermission")
object Cast {
    class Pc(val id: String, var name: String, var seen: Long)
    val pcs = mutableStateListOf<Pc>()
    /** idle · asking · linking · live */
    var state by mutableStateOf("idle")
    var status by mutableStateOf("")
    var who by mutableStateOf("")
    var ssid by mutableStateOf("")
    var pass by mutableStateOf("")
    var noSound by mutableStateOf(false)
    @Volatile var sid = ""; private set
    private var peer = ""
    @Volatile private var server: ServerSocket? = null
    @Volatile var socket: Socket? = null; private set
    private var token = ""
    private var hotspot: WifiManager.LocalOnlyHotspotReservation? = null
    /** The permission Android's own "record or cast" question gave; it is good for one session. */
    private var consent: Intent? = null
    private var consentCode = 0
    private val h = Handler(Looper.getMainLooper())
    private fun tell(op: String, extra: JSONObject = JSONObject()) = Mesh.sendData(peer, extra.put("k", "cast").put("op", op).put("sid", sid))

    /** Asks everyone in reach whether they are a PC. */
    fun look() { val t = System.currentTimeMillis(); pcs.removeAll { t - it.seen > 15_000 || !Mesh.canReach(it.id) }; Mesh.reachable().keys.forEach { Mesh.sendData(it, JSONObject().put("k", "cast").put("op", "who")) } }

    /** A "cast" message from the mesh (main thread). */
    fun onData(src: String, o: JSONObject) {
        val s = o.optString("sid")
        when (o.optString("op")) {
            "pc" -> pcs.firstOrNull { it.id == src }.let { p -> val n = o.optString("name", "PC"); val t = System.currentTimeMillis(); if (p == null) pcs.add(Pc(src, n, t)) else { p.name = n; p.seen = t } }
            "yes" -> if (s == sid && src == peer && state == "asking") open(s, "", "", addresses())
            "no" -> if (s == sid && src == peer) end(o.optString("why").ifEmpty { "$who said no" }, false)
            "cant" -> if (s == sid && src == peer && state == "linking" && hotspot == null) ownWifi(s)
            "stop" -> if (s == sid && src == peer) end("Stopped from the computer", false)
        }
    }
    fun ask(pc: Pc, code: Int, data: Intent) {
        if (state != "idle") return
        consentCode = code; consent = data; sid = UUID.randomUUID().toString().take(8); peer = pc.id; who = pc.name; state = "asking"; status = "Accept on ${pc.name}…"; ssid = ""; val s = sid
        if (!tell("offer", JSONObject().put("name", Net.myName))) { end("${pc.name} isn't connected any more", false); return }
        h.postDelayed({ if (sid == s && state == "asking") end("No answer from ${pc.name}") }, 60_000)
    }
    fun end(why: String, notify: Boolean = true) {
        if (state == "idle") return
        if (notify) tell("stop")
        state = "idle"; status = why; sid = ""; consent = null; ssid = ""
        try { server?.close() } catch (_: Exception) {}; server = null; try { socket?.close() } catch (_: Exception) {}; socket = null; try { hotspot?.close() } catch (_: Exception) {}; hotspot = null
        try { Net.app.stopService(Intent(Net.app, CastService::class.java)) } catch (_: Exception) {}; Net.updateQuiet()
    }

    private fun addresses(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList().filter { n -> n.isUp && !n.isLoopback && listOf("rmnet", "ccmni", "tun", "ppp", "dummy").none { n.name.startsWith(it) } }
            .flatMap { n -> n.inetAddresses.toList().filter { it is Inet4Address && it.isSiteLocalAddress }.map { it.hostAddress!! } }
    } catch (_: Exception) { emptyList() }

    /** Waits for the PC on every network this phone is on, and tells the PC where to find it. */
    private fun open(s: String, name: String, key: String, ips: List<String>) {
        state = "linking"; status = "Connecting to $who…"
        val ss = server ?: try { ServerSocket(0) } catch (_: Exception) { end("Couldn't open a connection"); return }
        if (server == null) {
            server = ss; token = UUID.randomUUID().toString()
            Thread {
                try {
                    while (true) {
                        val c = ss.accept(); c.soTimeout = 8000; val ok = try { DataInputStream(c.getInputStream()).readUTF() == token } catch (_: Exception) { false }
                        if (!ok) { try { c.close() } catch (_: Exception) {}; continue }
                        c.soTimeout = 0; c.tcpNoDelay = true; h.post { if (sid == s && state == "linking") begin(c) else try { c.close() } catch (_: Exception) {} }; break
                    }
                } catch (_: Exception) {}
            }.start()
        }
        tell("go", JSONObject().put("port", ss.localPort).put("token", token).put("ips", JSONArray(ips)).put("ssid", name).put("pass", key))
        h.postDelayed({ if (sid == s && state == "linking" && (name.isNotEmpty() || hotspot == null)) end("$who couldn't connect") }, if (name.isEmpty()) 45_000 else 130_000)
    }
    /** No shared network: open one. The PC joins it with the name and password it gets over the mesh. */
    private fun ownWifi(s: String) {
        status = "Opening a Wi-Fi link for $who…"; val before = addresses().toSet()
        fun failed() { if (sid == s) end("Couldn't open a Wi-Fi link. Connect both to the same Wi-Fi, or turn on this phone's hotspot and connect the PC to it, then try again") }
        try {
            Net.app.getSystemService(WifiManager::class.java).startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                @Suppress("DEPRECATION")
                override fun onStarted(r: WifiManager.LocalOnlyHotspotReservation) {
                    if (sid != s) { r.close(); return }
                    hotspot = r
                    if (Build.VERSION.SDK_INT >= 30) { ssid = r.softApConfiguration.ssid ?: ""; pass = r.softApConfiguration.passphrase ?: "" } else { ssid = r.wifiConfiguration?.SSID ?: ""; pass = r.wifiConfiguration?.preSharedKey ?: "" }
                    h.postDelayed({ if (sid == s) { val now = addresses(); open(s, ssid, pass, now.filter { it !in before } + now.filter { it in before }) } }, 1500)
                }
                override fun onFailed(reason: Int) = failed()
            }, h)
        } catch (_: Exception) { failed() }
    }
    private fun begin(c: Socket) {
        socket = c; state = "live"; status = ""; ssid = ""; Net.updateQuiet()
        val i = Intent(Net.app, CastService::class.java).putExtra("code", consentCode).putExtra("data", consent)
        try { Net.app.startForegroundService(i) } catch (_: Exception) { end("Android didn't allow screen sharing just now. Keep Network open and try again") }
        Net.log("Showing this screen on $who")
    }
}

/** Captures the screen and the sound that apps play, encodes them, and sends them to the PC until either side stops. */
class CastService : Service() {
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private val queue = LinkedBlockingDeque<Packet>()
    @Volatile private var queued = 0L
    @Volatile private var run = true
    @Volatile private var wantWhole = false
    @Volatile private var resize = false
    @Volatile private var dropped = false
    private class Packet(val kind: Int, val ts: Long, val data: ByteArray)
    private val shape = object : DisplayManager.DisplayListener { override fun onDisplayAdded(i: Int) {}; override fun onDisplayRemoved(i: Int) {}; override fun onDisplayChanged(i: Int) { if (i == Display.DEFAULT_DISPLAY && size() != current) resize = true } }
    private var current = 0 to 0

    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, f: Int, s: Int): Int {
        if (i?.action == "stop") { Cast.end("Stopped"); return START_NOT_STICKY }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(NotificationChannel("cast", "Showing the screen on a PC", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, CastService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val n: Notification = NotificationCompat.Builder(this, "cast").setSmallIcon(android.R.drawable.ic_menu_slideshow).setContentTitle("Showing your screen on ${Cast.who}").setContentText("Play anything. It appears there with its sound").setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).addAction(0, "Stop", stop).build()
        try {
            // Android wants this notification up, with the right type, before it hands over the screen
            ServiceCompat.startForeground(this, 7, n, if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0)
            @Suppress("DEPRECATION") val data: Intent? = i?.getParcelableExtra("data")
            val p = getSystemService(MediaProjectionManager::class.java).getMediaProjection(i!!.getIntExtra("code", 0), data!!) ?: throw IllegalStateException()
            projection = p
            p.registerCallback(object : MediaProjection.Callback() { override fun onStop() { if (run) Cast.end("Screen sharing was stopped") } }, Handler(Looper.getMainLooper()))
            val c = Cast.socket ?: throw IllegalStateException()
            getSystemService(DisplayManager::class.java).registerDisplayListener(shape, Handler(Looper.getMainLooper()))
            Thread({ send(c) }, "cast-send").start(); Thread({ listen(c) }, "cast-listen").start(); Thread({ picture(p) }, "cast-picture").start(); Thread({ sound(p) }, "cast-sound").start()
        } catch (e: Exception) { NLog.add("Cast: ${e.javaClass.simpleName} ${e.message}"); Cast.end("This phone couldn't share its screen") }
        return START_NOT_STICKY
    }
    override fun onDestroy() {
        run = false; queue.offer(Packet(-1, 0, ByteArray(0)))
        try { getSystemService(DisplayManager::class.java).unregisterDisplayListener(shape) } catch (_: Exception) {}
        try { display?.release() } catch (_: Exception) {}; try { projection?.stop() } catch (_: Exception) {}; super.onDestroy()
    }

    /** The screen's shape, at most 1920 on its long side and in steps every encoder accepts. */
    private fun size(): Pair<Int, Int> {
        val m = DisplayMetrics(); @Suppress("DEPRECATION") getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(m)
        val k = minOf(1f, most.toFloat() / maxOf(m.widthPixels, m.heightPixels)); fun r(v: Int) = ((v * k).toInt() / 16 * 16).coerceAtLeast(64)
        return r(m.widthPixels) to r(m.heightPixels)
    }
    private var most = 1920

    private fun put(p: Packet) {
        // the Wi-Fi is too slow right now: drop pictures (never sound) until it catches up, then continue from a whole one
        if (p.kind == 3 && (dropped || queued > 1_500_000)) { if (!dropped) { dropped = true; NLog.add("Cast: link is slow, skipping pictures") }; if (queued < 200_000) wantWhole = true; return }
        if (p.kind == 2) dropped = false
        synchronized(queue) { queued += p.data.size }; queue.offer(p)
    }
    private fun send(c: Socket) {
        try {
            val o = DataOutputStream(BufferedOutputStream(c.getOutputStream(), 1 shl 16))
            while (run) {
                val p = queue.poll(3, TimeUnit.SECONDS) ?: Packet(0, 0, ByteArray(0)); if (p.kind < 0) break
                o.writeByte(p.kind); o.writeInt(p.data.size); o.writeLong(p.ts); o.write(p.data); if (queue.isEmpty()) o.flush()
                synchronized(queue) { queued -= p.data.size }
            }
        } catch (_: Exception) {}
        if (run) Handler(Looper.getMainLooper()).post { Cast.end("The connection to ${Cast.who} was lost") }
    }
    private fun listen(c: Socket) {
        try { while (run) when (c.getInputStream().read()) { 1 -> wantWhole = true; 2, -1 -> { if (run) Handler(Looper.getMainLooper()).post { Cast.end("Stopped from the computer") }; return } } } catch (_: Exception) {}
    }

    private fun encoder(w: Int, h: Int, rate: Int): MediaCodec {
        val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface); setInteger(MediaFormat.KEY_BIT_RATE, rate); setInteger(MediaFormat.KEY_FRAME_RATE, 60); setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 4)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)                    // a still screen keeps sending
            setInteger(MediaFormat.KEY_PRIORITY, 0); if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1); if (Build.VERSION.SDK_INT >= 26) setInteger(MediaFormat.KEY_LATENCY, 1)
        }
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try { c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE) }
        catch (_: Exception) {                                                             // some encoders refuse the extra wishes: ask for the plain thing
            c.reset(); c.configure(MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply { setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface); setInteger(MediaFormat.KEY_BIT_RATE, rate); setInteger(MediaFormat.KEY_FRAME_RATE, 30); setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2) }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        return c
    }
    private fun picture(p: MediaProjection) {
        var fails = 0; var rate = 10_000_000
        while (run) {
            resize = false; val (w, h) = size(); current = w to h; var c: MediaCodec? = null
            try {
                c = encoder(w, h, rate); val surface = c.createInputSurface(); c.start()
                // Android 14 allows one virtual screen per permission, so when the phone is turned the same one is given a new shape
                val d = display; if (d == null) display = p.createVirtualDisplay("Network", w, h, resources.displayMetrics.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null) else { d.resize(w, h, resources.displayMetrics.densityDpi); d.surface = surface }
                val info = MediaCodec.BufferInfo(); var calm = System.currentTimeMillis()
                while (run && !resize) {
                    if (wantWhole) { wantWhole = false; c.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
                    val t = System.currentTimeMillis()                                      // follow the speed of the link
                    if (queued > 700_000 && t - calm > 700 && rate > 1_500_000) { rate = (rate * 0.7).toInt(); calm = t; c.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, rate) }) }
                    else if (queued < 60_000 && t - calm > 6000 && rate < 12_000_000) { rate = (rate * 1.2).toInt(); calm = t; c.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, rate) }) }
                    val i = c.dequeueOutputBuffer(info, 100_000); if (i < 0) continue
                    val b = c.getOutputBuffer(i); if (b != null && info.size > 0) { b.position(info.offset); b.limit(info.offset + info.size); val a = ByteArray(info.size); b.get(a)
                        put(Packet(if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) 1 else if (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) 2 else 3, info.presentationTimeUs, a)); fails = 0 }
                    c.releaseOutputBuffer(i, false)
                }
            } catch (e: Exception) {
                if (!run) return; NLog.add("Cast: ${e.javaClass.simpleName} at ${w}x$h"); most = 1280; if (++fails > 3) { Handler(Looper.getMainLooper()).post { Cast.end("This phone couldn't share its screen") }; return }; Thread.sleep(200)
            } finally { try { display?.surface = null } catch (_: Exception) {}; try { c?.stop() } catch (_: Exception) {}; try { c?.release() } catch (_: Exception) {} }
        }
    }
    @SuppressLint("MissingPermission")
    private fun sound(p: MediaProjection) {
        if (Build.VERSION.SDK_INT < 29 || ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) { Handler(Looper.getMainLooper()).post { Cast.noSound = true }; return }
        var r: AudioRecord? = null
        try {
            val f = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
            val cfg = AudioPlaybackCaptureConfiguration.Builder(p).addMatchingUsage(AudioAttributes.USAGE_MEDIA).addMatchingUsage(AudioAttributes.USAGE_GAME).addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
            val a = AudioRecord.Builder().setAudioFormat(f).setBufferSizeInBytes(maxOf(AudioRecord.getMinBufferSize(48000, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT), 3840 * 4)).setAudioPlaybackCaptureConfig(cfg).build(); r = a
            a.startRecording(); val b = ByteArray(3840); Handler(Looper.getMainLooper()).post { Cast.noSound = false }
            while (run) { var n = 0; while (n < b.size && run) { val k = a.read(b, n, b.size - n); if (k <= 0) throw IllegalStateException("$k"); n += k }; put(Packet(4, System.nanoTime() / 1000 - 20_000, b.copyOf())) }
        } catch (e: Exception) { if (run) { NLog.add("Cast sound: ${e.message}"); Handler(Looper.getMainLooper()).post { Cast.noSound = true } } }
        finally { try { r?.stop() } catch (_: Exception) {}; try { r?.release() } catch (_: Exception) {} }
    }
}

@Composable fun CastScreen(back: () -> Unit) {
    val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme; val v = Net.ver
    var target by remember { mutableStateOf<Cast.Pc?>(null) }; var film by remember { mutableStateOf<Uri?>(null) }
    LaunchedEffect(Unit) { while (true) { if (Cast.state == "idle") Cast.look(); kotlinx.coroutines.delay(4000) } }
    val screen = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r -> val t = target; val d = r.data; if (r.resultCode == Activity.RESULT_OK && d != null && t != null) Cast.ask(t, r.resultCode, d) else Cast.status = "Android needs your permission to share the screen"; target = null }
    fun capture() { screen.launch(ctx.getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent()) }
    val mic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { capture() }           // without it the picture still works, only without sound
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { film = it }
    film?.let { u ->
        BackHandler { film = null }
        AndroidView({ c -> VideoView(c).apply { setMediaController(MediaController(c).also { it.setAnchorView(this) }); setVideoURI(u); setOnPreparedListener { start() }; setOnErrorListener { _, _, _ -> film = null; Cast.status = "This phone can't play that video"; true } } }, Modifier.fillMaxSize().background(Color.Black)); return
    }
    Column(Modifier.fillMaxSize()) {
        Header("Show on a PC", null, back)
        LazyColumn(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
            if (Cast.state != "idle") item {
                Panel(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(20.dp)) {
                        Text(if (Cast.state == "live") "Showing on ${Cast.who}" else Cast.who, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        if (Cast.state == "live") {
                            Text("Open any app and play something. It appears on the computer straight away.", Modifier.padding(top = 4.dp), color = cs.onSurfaceVariant)
                            if (Cast.noSound) Text(if (Build.VERSION.SDK_INT < 29) "Sound needs Android 10 or newer. The picture works." else "No sound: Network needs the microphone permission to pass on what apps play.", Modifier.padding(top = 8.dp), color = cs.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                            Button({ pick.launch(arrayOf("video/*")) }, Modifier.fillMaxWidth().padding(top = 16.dp)) { Icon(Icons.Filled.PlayArrow, null); Spacer(Modifier.width(8.dp)); Text("Play a video from this phone") }
                        } else {
                            Text(Cast.status, Modifier.padding(top = 4.dp), color = cs.onSurfaceVariant); LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 14.dp))
                            if (Cast.ssid.isNotEmpty()) Text("If the PC doesn't join by itself, connect it to this Wi-Fi:\n${Cast.ssid}\nPassword: ${Cast.pass}", Modifier.padding(top = 14.dp), style = MaterialTheme.typography.bodyMedium)
                        }
                        OutlinedButton({ Cast.end("Stopped") }, Modifier.fillMaxWidth().padding(top = 8.dp)) { Text(if (Cast.state == "live") "Stop" else "Cancel") }
                    }
                }
            } else {
                if (Cast.status.isNotEmpty()) item { Text(Cast.status, Modifier.padding(start = 4.dp, bottom = 8.dp), color = cs.onSurfaceVariant) }
                items(Cast.pcs, key = { it.id }) { pc ->
                    Panel(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Row(Modifier.fillMaxWidth().clickable { target = pc; Cast.status = ""; if (Build.VERSION.SDK_INT >= 29 && ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) mic.launch(Manifest.permission.RECORD_AUDIO) else capture() }.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Computer, null, tint = cs.primary); Spacer(Modifier.width(16.dp)); Text(pc.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium); Icon(Icons.Filled.Cast, null, tint = cs.onSurfaceVariant)
                        }
                    }
                }
                if (Cast.pcs.isEmpty()) item { Empty(Icons.Filled.Computer, "Looking for your computer", "Open Network on the PC. It is found over the same Wi-Fi, this phone's hotspot, or Bluetooth if the two are paired.") }
                item { Text("Everything on this phone's screen is shown, including notifications. Some apps, such as Netflix, don't allow their picture or sound to be shared.", Modifier.padding(horizontal = 4.dp, vertical = 14.dp), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant) }
            }
        }
    }
}
