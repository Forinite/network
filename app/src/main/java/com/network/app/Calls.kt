package com.network.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

// ---------------------------------------------------------------- microphone + speaker
@SuppressLint("MissingPermission")
object PhoneAudio : CallAudio {
    lateinit var app: Context
    @Volatile private var rec: AudioRecord? = null
    @Volatile private var track: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    @Volatile private var loud = false
    private fun am(): AudioManager? = app.getSystemService(AudioManager::class.java)

    fun micAllowed() = ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun startMic(onFrame: (ShortArray) -> Unit): Boolean {
        if (!micAllowed()) return false
        stopMic()
        return try {
            val min = AudioRecord.getMinBufferSize(Mesh.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val r = AudioRecord(MediaRecorder.AudioSource.MIC, Mesh.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, Mesh.FRAME * 8))
            if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); return false }
            // Plain microphone, no noise suppression: the voice filters are what made calls sound thin and underwater.
            // Echo cancelling is only needed (and only switched on) when the loudspeaker is in use.
            try { if (AcousticEchoCanceler.isAvailable()) aec = AcousticEchoCanceler.create(r.audioSessionId)?.apply { enabled = loud } } catch (_: Exception) {}
            r.startRecording(); rec = r
            Thread({
                val buf = ShortArray(Mesh.FRAME)
                try {
                    outer@ while (rec === r) {
                        var n = 0
                        while (n < buf.size && rec === r) { val k = r.read(buf, n, buf.size - n); if (k < 0) break@outer; n += k }
                        if (rec === r) onFrame(buf.copyOf())
                    }
                } catch (_: Exception) {}
            }, "call-mic").apply { isDaemon = true; start() }
            true
        } catch (_: Exception) { false }
    }
    override fun stopMic() {
        val r = rec; rec = null
        try { r?.stop() } catch (_: Exception) {}; try { r?.release() } catch (_: Exception) {}
        try { aec?.release() } catch (_: Exception) {}; aec = null
    }
    override fun openSpeaker(): Boolean = try {
        am()?.mode = AudioManager.MODE_IN_COMMUNICATION
        val min = AudioTrack.getMinBufferSize(Mesh.RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(Mesh.RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(maxOf(min, Mesh.RATE * 2)).setTransferMode(AudioTrack.MODE_STREAM).build()   // ~1 s: a late packet or a busy moment can't starve it
        written = 0L; t.play(); track = t; true
    } catch (_: Exception) { false }
    @Volatile private var written = 0L
    override fun play(pcm: ShortArray) {
        val t = track ?: return
        var off = 0
        while (off < pcm.size && track === t) {                       // never block for long: if the speaker is full, wait briefly and keep going
            val k = t.write(pcm, off, pcm.size - off, AudioTrack.WRITE_NON_BLOCKING)
            if (k < 0) return
            off += k; written += k
            if (off < pcm.size) Thread.sleep(5)
        }
    }
    override fun queuedMs(): Int {
        val t = track ?: return -1
        return try { ((written - (t.playbackHeadPosition.toLong() and 0xFFFFFFFFL)).coerceAtLeast(0) * 1000 / Mesh.RATE).toInt() } catch (_: Exception) { -1 }
    }
    override fun closeSpeaker() {
        val t = track; track = null
        try { t?.stop() } catch (_: Exception) {}; try { t?.release() } catch (_: Exception) {}
        try { setLoud(false); am()?.mode = AudioManager.MODE_NORMAL } catch (_: Exception) {}
    }
    @Suppress("DEPRECATION")
    override fun setLoud(on: Boolean) {
        loud = on; try { aec?.enabled = on } catch (_: Exception) {}
        try {
            val m = am() ?: return
            if (Build.VERSION.SDK_INT >= 31) {
                if (on) m.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }?.let { m.setCommunicationDevice(it) }
                else m.clearCommunicationDevice()
            } else m.isSpeakerphoneOn = on
        } catch (_: Exception) {}
    }
}

// ---------------------------------------------------------------- ringing, notification, keeping the call alive in the background
object CallAlerts {
    private const val NID = 7
    const val ACTION = "com.network.app.CALL"
    private var ring: Ringtone? = null
    private var shown: String? = null

    fun update(c: Mesh.Call?) {
        val app = Net.app
        val key = c?.let { "${it.cid}:${it.state}" }
        if (key == shown) return; shown = key
        val ringing = c != null && c.state == "incoming"
        if (ringing) startRing(app) else stopRing(app)
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        if (c == null || c.state == "ended") nm.cancel(NID) else nm.notify(NID, build(app, c))
        NetService.refreshTypes(app)      // adds / removes "microphone" so the call keeps working with the screen off
    }

    private fun build(app: Context, c: Mesh.Call): android.app.Notification {
        val nm: NotificationManager? = app.getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(NotificationChannel("calls", "Calls", NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) })
        fun pi(op: String, code: Int) = PendingIntent.getActivity(app, code, Intent(app, MainActivity::class.java).setAction(ACTION).putExtra("op", op)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = NotificationCompat.Builder(app, "calls").setSmallIcon(android.R.drawable.sym_call_incoming)
            .setContentTitle(c.peerName).setOngoing(true).setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX).setContentIntent(pi("open", 70))
        when (c.state) {
            "incoming" -> b.setContentText("Incoming Network call").addAction(0, "Decline", pi("decline", 71)).addAction(0, "Answer", pi("answer", 72)).setFullScreenIntent(pi("open", 73), true)
            "active" -> b.setContentText("Network call in progress").setUsesChronometer(true).setWhen(c.startedAt).addAction(0, "Hang up", pi("hangup", 74))
            else -> b.setContentText("Calling…").addAction(0, "Cancel", pi("hangup", 74))
        }
        return b.build()
    }

    private fun startRing(app: Context) {
        try { ring = RingtoneManager.getRingtone(app, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))?.apply { if (Build.VERSION.SDK_INT >= 28) isLooping = true; play() } } catch (_: Exception) {}
        try {
            val v = app.getSystemService(Vibrator::class.java)
            v?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 800, 800), 0))
        } catch (_: Exception) {}
    }
    private fun stopRing(app: Context) {
        try { ring?.stop() } catch (_: Exception) {}; ring = null
        try { app.getSystemService(Vibrator::class.java)?.cancel() } catch (_: Exception) {}
    }

    /** Buttons in the call notification come here (through MainActivity). */
    fun handle(op: String?) {
        when (op) { "answer" -> Mesh.answer(); "decline" -> Mesh.decline(); "hangup" -> Mesh.hangUp() }
    }
}

// ---------------------------------------------------------------- UI
/** Runs [action] once the microphone permission is there (asks for it first if needed). */
@Composable fun rememberMicGate(): ((() -> Unit) -> Unit) {
    val ctx = LocalContext.current
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    val req = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        val p = pending; pending = null
        if (!ok) Toast.makeText(ctx, "Without the microphone they won't hear you, but you'll hear them", Toast.LENGTH_LONG).show()
        p?.invoke()
    }
    return { action -> if (PhoneAudio.micAllowed()) action() else { pending = action; req.launch(Manifest.permission.RECORD_AUDIO) } }
}

/** Call button for a person; disabled when they can't be reached. */
@Composable fun CallButton(id: String, name: String) {
    rv(); val ctx = LocalContext.current; val gate = rememberMicGate()
    val ok = Mesh.canReach(id)
    IconButton({ gate { val m = Mesh.startCall(id, name); if (m.isNotEmpty()) Toast.makeText(ctx, m, Toast.LENGTH_LONG).show() } }, enabled = ok) {
        Icon(Icons.Filled.Call, "Call $name")
    }
}

private val Green = Color(0xFF16A34A)
private val Red = Color(0xFFDC2626)

/** Full screen while a call is ringing, running or just ended. */
@Composable fun CallOverlay(c: Mesh.Call) {
    rv(); val cs = MaterialTheme.colorScheme; val gate = rememberMicGate()
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(c.state) { while (true) { kotlinx.coroutines.delay(1000); tick++ } }
    val secs = if (c.startedAt > 0) (System.currentTimeMillis() - c.startedAt) / 1000 else 0
    val hops = Mesh.reachable()[c.peer]?.second ?: 0
    Surface(Modifier.fillMaxSize(), color = cs.primaryContainer) {
        Column(Modifier.fillMaxSize().systemBarsPadding().padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.weight(1f))
            Avatar(c.peerName, 112.dp)
            Spacer(Modifier.height(18.dp))
            Text(c.peerName, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, color = cs.onPrimaryContainer)
            Text(when (c.state) {
                "calling" -> "Calling…"
                "ringing" -> "Ringing…"
                "incoming" -> "Incoming call"
                "active" -> "%d:%02d".format(secs / 60, secs % 60) + if (c.autoAnswered) " · answered automatically" else ""
                else -> c.reason
            }, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.titleMedium, color = cs.onPrimaryContainer)
            if (hops > 1 && c.state != "ended") Text("Through ${hops - 1} other device${if (hops > 2) "s" else ""}", Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = cs.onPrimaryContainer)
            if (c.state == "active" && !c.micOk) Text("Your microphone isn't available, so they can't hear you", Modifier.padding(top = 8.dp), color = cs.error, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.weight(1.2f))
            when (c.state) {
                "incoming" -> Row(horizontalArrangement = Arrangement.spacedBy(56.dp)) {
                    RoundAction(Icons.Filled.CallEnd, "Decline", Red) { Mesh.decline() }
                    RoundAction(Icons.Filled.Call, "Answer", Green) { gate { Mesh.answer() } }
                }
                "ended" -> {}
                else -> {
                    if (c.state == "active") Row(Modifier.padding(bottom = 28.dp), horizontalArrangement = Arrangement.spacedBy(36.dp)) {
                        Toggle(if (c.muted) Icons.Filled.MicOff else Icons.Filled.Mic, if (c.muted) "Unmute" else "Mute", c.muted) { Mesh.setMuted(!c.muted) }
                        Toggle(Icons.AutoMirrored.Filled.VolumeUp, "Speaker", c.loud) { Mesh.setLoud(!c.loud) }
                    }
                    RoundAction(Icons.Filled.CallEnd, if (c.state == "active") "Hang up" else "Cancel", Red) { Mesh.hangUp() }
                }
            }
            Spacer(Modifier.height(40.dp))
        }
    }
}
@Composable private fun RoundAction(icon: ImageVector, label: String, color: Color, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        FilledIconButton(onClick, Modifier.size(72.dp), colors = IconButtonDefaults.filledIconButtonColors(containerColor = color, contentColor = Color.White)) { Icon(icon, label, Modifier.size(32.dp)) }
        Text(label, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.labelLarge)
    }
}
@Composable private fun Toggle(icon: ImageVector, label: String, on: Boolean, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(60.dp).clip(CircleShape).background(if (on) cs.primary else cs.surface), contentAlignment = Alignment.Center) {
            IconButton(onClick) { Icon(icon, label, tint = if (on) cs.onPrimary else cs.onSurface) }
        }
        Text(label, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.labelMedium)
    }
}

/** Extras → Calls: everyone reachable right now (directly or through others), with a call button, and the ring option. */
@Composable fun CallsScreen(back: () -> Unit) {
    val v = Net.ver; val cs = MaterialTheme.colorScheme
    val people = Mesh.reachable()
    Column(Modifier.fillMaxSize()) {
        Header("Calls", "Talk to anyone connected, even through other people", back)
        LazyColumn(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
            item {
                Panel(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Make calls ring", fontWeight = FontWeight.SemiBold)
                            Text(if (Mesh.ringIncoming) "Incoming calls ring and wait for you to answer." else "Incoming calls connect straight away, without ringing.",
                                style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                        }
                        Switch(Mesh.ringIncoming, { Mesh.setRing(it) })
                    }
                }
                if (!Mesh.ringIncoming && !PhoneAudio.micAllowed()) Text("Allow the microphone (start any call once) so calls can connect without ringing. Until then they ring.",
                    Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall, color = cs.error)
                Section("Reachable now")
            }
            if (people.isEmpty()) item { Empty(Icons.Filled.Call, "Nobody reachable", "People appear here when they're connected to you, or to someone you're connected to.") }
            items(people.entries.toList(), key = { it.key }) { (id, p) ->
                val (name, hops) = p
                PersonRow(id, name, if (hops <= 1) "Connected directly" else "Through ${hops - 1} other device${if (hops > 2) "s" else ""}", null) { CallButton(id, name) }
            }
        }
    }
}
