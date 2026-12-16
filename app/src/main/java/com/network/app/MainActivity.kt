package com.network.app

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.*
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import android.widget.VideoView
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import androidx.core.content.FileProvider
import java.io.File
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.*

class MainActivity : ComponentActivity() {
    override fun onCreate(s: Bundle?) {
        super.onCreate(s); enableEdgeToEdge()
        // If the app ever crashes, keep the reason and show it on the next start so it can be copied and reported
        val crashFile = File(filesDir, "crash.txt")
        if (Thread.getDefaultUncaughtExceptionHandler() !is CrashSaver) Thread.setDefaultUncaughtExceptionHandler(CrashSaver(crashFile, Thread.getDefaultUncaughtExceptionHandler()))
        val crash = try { if (crashFile.exists()) crashFile.readText() else null } catch (_: Exception) { null }
        Net.init(this); Updates.load()
        if (s == null) Incoming.handle(this, intent)      // started from another app's Share / Open with
        setContent { NetTheme { Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            var report by remember { mutableStateOf(crash) }
            val r = report
            if (r == null) App() else CrashScreen(r) { crashFile.delete(); report = null }
        } } }
    }
    override fun onNewIntent(i: Intent) { super.onNewIntent(i); setIntent(i); Incoming.handle(this, i) }
    override fun onStart() { super.onStart(); Net.uiVisible = true; Net.kick(); NetService.refreshTypes(this) }
    override fun onStop() { Net.uiVisible = false; Net.flush(); super.onStop() }
}

private class CrashSaver(val file: File, val next: Thread.UncaughtExceptionHandler?) : Thread.UncaughtExceptionHandler {
    override fun uncaughtException(t: Thread, e: Throwable) {
        try { file.writeText("Android ${Build.VERSION.RELEASE}, ${Build.MODEL}\n" + e.stackTraceToString().take(6000)) } catch (_: Exception) {}
        next?.uncaughtException(t, e)
    }
}

@Composable private fun CrashScreen(text: String, go: () -> Unit) {
    val clip = LocalClipboardManager.current
    Column(Modifier.fillMaxSize().systemBarsPadding().padding(20.dp)) {
        Text("Network stopped last time", style = MaterialTheme.typography.titleLarge)
        Text(text, Modifier.weight(1f).padding(vertical = 12.dp).verticalScroll(rememberScrollState()), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
        Row {
            Button({ clip.setText(AnnotatedString(text)) }) { Text("Copy") }; Spacer(Modifier.width(8.dp))
            OutlinedButton(go) { Text("Continue") }
        }
    }
}

// ---------------------------------------------------------------- helpers
fun needed(): Array<String> {
    val l = mutableListOf<String>()
    if (Build.VERSION.SDK_INT >= 31) l += listOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
    if (Build.VERSION.SDK_INT <= 28) l += Manifest.permission.WRITE_EXTERNAL_STORAGE
    l += Manifest.permission.ACCESS_COARSE_LOCATION
    l += Manifest.permission.ACCESS_FINE_LOCATION
    if (Build.VERSION.SDK_INT >= 33) l += listOf(Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.POST_NOTIFICATIONS)
    return l.toTypedArray()
}
fun missing(c: Context) = needed().filter { ContextCompat.checkSelfPermission(c, it) != PackageManager.PERMISSION_GRANTED }
fun locOn(c: Context) = LocationManagerCompat.isLocationEnabled(c.getSystemService(LocationManager::class.java))
fun wifiOn(c: Context) = try { c.applicationContext.getSystemService(android.net.wifi.WifiManager::class.java).isWifiEnabled } catch (_: Exception) { true }
/** The Wi-Fi link starts even without permissions (so Wi-Fi only works); Bluetooth / Nearby join in once they're allowed (Net.start checks). */
fun startNet(c: Context) {
    if (Net.myName.isBlank()) return
    try { c.startForegroundService(Intent(c, NetService::class.java)) } catch (_: Exception) {}
    try { Net.start() } catch (_: Exception) {}
}
fun rootOk() = Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()
/** Read inside a composable so it re-draws whenever Net changes (rows skipped by Compose would otherwise show stale data). */
@Composable inline fun rv(): Int = Net.ver
fun fmt(t: Long): String = SimpleDateFormat("d MMM HH:mm", Locale.getDefault()).format(Date(t))
fun ago(t: Long): String {
    val d = System.currentTimeMillis() - t
    return when { d < 60_000 -> "now"; d < 3_600_000 -> "${d / 60_000}m"; d < 86_400_000 -> "${d / 3_600_000}h"; else -> fmt(t) }
}
fun qr(s: String): ImageBitmap {
    val m = QRCodeWriter().encode(s, BarcodeFormat.QR_CODE, 600, 600)
    val b = Bitmap.createBitmap(600, 600, Bitmap.Config.ARGB_8888)
    for (x in 0 until 600) for (y in 0 until 600) b.setPixel(x, y, if (m[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
    return b.asImageBitmap()
}

fun sizeText(b: Long) = when { b < 1024 -> "$b B"; b < 1_048_576 -> "${b / 1024} KB"; else -> "%.1f MB".format(b / 1_048_576.0) }
fun openFile(ctx: Context, path: String) {
    try {
        val f = File(path); val u = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", f)
        ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, Net.mime(f.name.substringAfter('_')))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: Exception) { Toast.makeText(ctx, "No app can open this file", Toast.LENGTH_SHORT).show() }
}

@Composable fun FileRow(f: JSONObject) {
    rv(); val ctx = LocalContext.current
    val who = if (f.optString("by") == Net.myId) "Shared by you" else f.optString("from").ifEmpty { f.optString("byName") }.let { if (it.isEmpty()) "" else "From $it" }
    Panel(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.InsertDriveFile, null, tint = MaterialTheme.colorScheme.primary); Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(f.getString("name"), fontWeight = FontWeight.SemiBold, maxLines = 1)
                Text(listOf(who, sizeText(File(f.getString("path")).length())).filter { it.isNotEmpty() }.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (f.optString("pub").isNotEmpty()) Text("Saved in ${f.getString("pub").substringBeforeLast('/')}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
            }
            IconButton({ openFile(ctx, f.getString("path")) }) { Icon(Icons.AutoMirrored.Filled.OpenInNew, "Open") }
        }
    }
}

@Composable fun Transfers() {
    val v = Net.ver; val list = Net.xfers.values.toList().asReversed().take(8)
    if (list.isEmpty()) return
    Section("Transfers")
    list.forEach { x ->
        val state = x.optString("state"); val out = x.getBoolean("out"); val pct = x.optInt("pct", 0)
        Panel(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
            Column(Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (out) Icons.Filled.Upload else Icons.Filled.Download, null, tint = MaterialTheme.colorScheme.primary); Spacer(Modifier.width(10.dp))
                    Text(x.optString("name"), Modifier.weight(1f), maxLines = 1, fontWeight = FontWeight.SemiBold)
                    if (state == "active") IconButton({ Net.xfers.entries.firstOrNull { it.value === x }?.let { Net.cancelXfer(it.key) } }) { Icon(Icons.Filled.Close, "Cancel") }
                    Text(when (state) { "done" -> "Done"; "failed" -> "Failed"; else -> "$pct%" } + x.optString("note").let { if (it.isEmpty()) "" else " · $it" }, style = MaterialTheme.typography.labelMedium,
                        color = if (state == "failed") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (state == "active") LinearProgressIndicator(progress = { pct / 100f }, Modifier.fillMaxWidth().padding(top = 8.dp))
            }
        }
    }
    TextButton({ Net.clearXfers() }) { Text("Clear finished") }
}

@Composable fun AudioRoom(gid: String, back: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(250); tick++ } }
    // Read both here: the whole room is rebuilt on every change AND four times a second, so nothing on it can stay stale
    // (people leaving, countdowns, buffering and playback progress change without any announcement).
    val v = Net.ver; val liveTick = tick
    var here by remember { mutableStateOf(true) }
    var low by remember { mutableStateOf(false) }
    var leaveDlg by remember { mutableStateOf(false) }
    val ctx = LocalContext.current
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) Net.audioStart(gid, u, here, false, low) { Toast.makeText(ctx, it, Toast.LENGTH_LONG).show() } }
    val pickVideo = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) Net.audioStart(gid, u, here, true, low) { Toast.makeText(ctx, it, Toast.LENGTH_LONG).show() } }
    val g = Net.groups[gid] ?: return
    val others = Net.presentOthers(gid)
    val cur = Net.aus.values.lastOrNull { it.optString("g") == gid }
    Column(Modifier.fillMaxSize()) {
        Header(g.getString("name"), "${others.size + 1} here now", back)
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp)) {
            val _lv = Net.ver; val _lt = liveTick
            item {
                Panel(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp)) {
                        Text("People here", fontWeight = FontWeight.Bold)
                        Text((listOf("You") + others.values).joinToString(", "), Modifier.padding(top = 4.dp), color = cs.onSurfaceVariant)
                        if (!Net.joined.contains(gid)) Text("Join this media group first.", Modifier.padding(top = 4.dp), color = cs.error)
                    }
                }
                Button({ pick.launch(arrayOf("audio/*")) }, Modifier.fillMaxWidth().padding(top = 12.dp).height(52.dp), enabled = Net.joined.contains(gid)) {
                    Icon(Icons.Filled.MusicNote, null); Spacer(Modifier.width(8.dp)); Text("Choose audio & play for everyone")
                }
                OutlinedButton({ pickVideo.launch(arrayOf("video/*")) }, Modifier.fillMaxWidth().padding(top = 8.dp), enabled = Net.joined.contains(gid)) {
                    Icon(Icons.Filled.Movie, null); Spacer(Modifier.width(8.dp)); Text("Play a video")
                }
                Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Switch(here, { here = it }); Spacer(Modifier.width(10.dp)); Text("Also play on this device")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(low, { low = it }); Spacer(Modifier.width(10.dp)); Text("Data saver (mono)")
                }
            }
            if (cur != null) item { AudioCard(cur, liveTick) }
            item { Transfers() }
            item {
                OutlinedButton({ leaveDlg = true }, Modifier.fillMaxWidth().padding(top = 20.dp), colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.error)) {
                    Icon(Icons.AutoMirrored.Filled.ExitToApp, null); Spacer(Modifier.width(8.dp)); Text("Leave this media group")
                }
                if (leaveDlg) AlertDialog(onDismissRequest = { leaveDlg = false }, title = { Text("Leave this media group?") }, text = { Text("You can join again later.") },
                    confirmButton = { TextButton({ Net.leaveGroup(gid); leaveDlg = false; back() }) { Text("Leave") } }, dismissButton = { TextButton({ leaveDlg = false }) { Text("Cancel") } })
            }
        }
    }
}

private fun mmss(ms: Long): String { val s = ms / 1000; return "%d:%02d".format(s / 60, s % 60) }

@Composable fun AudioCard(au: JSONObject, tick: Int) {
    val cs = MaterialTheme.colorScheme; val fid = au.getString("fid"); val state = au.optString("state"); val mine = au.optBoolean("mine")
    val left = Net.startLocal(au) - System.currentTimeMillis()
    Panel(Modifier.fillMaxWidth().padding(top = 14.dp)) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(if (au.optBoolean("video")) Icons.Filled.Movie else Icons.Filled.GraphicEq, null, tint = cs.primary); Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(au.getString("name"), fontWeight = FontWeight.Bold, maxLines = 1)
                    Text((if (mine) "You started this" else "From ${au.optString("byName")}") + if (au.optBoolean("video")) " · video, audio only here" else "",
                        style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                }
            }
            if (mine && au.optBoolean("video") && au.optBoolean("here") && state != "error") { Spacer(Modifier.height(12.dp)); VideoSurface(au) }
            Spacer(Modifier.height(12.dp))
            val heading = when {
                state == "error" -> au.optString("err", "Can't play this file")
                state == "stopped" -> "Stopped"
                state == "done" -> "Finished"
                state == "preparing" -> "Preparing the audio…"
                state == "sending" -> "Sending the first part…"
                state == "receiving" -> "Receiving the first part… ${au.optInt("pct")}%"
                state == "ready" -> "Ready. Waiting for the start"
                state == "scheduled" && left > 0 -> "Starts in ${(left + 999) / 1000} s"
                state == "scheduled" && mine && !au.optBoolean("here", true) -> "Playing on the other devices"
                else -> "Playing"
            }
            Text(heading, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = if (state == "error") cs.error else cs.primary)
            val dur = Net.durationMs(au)
            if (dur > 0 && (state == "playing" || state == "done" || (state == "scheduled" && left <= 0))) {   // live playback position
                val el = if (state == "done") dur else (System.currentTimeMillis() - Net.startLocal(au)).coerceIn(0L, dur)
                LinearProgressIndicator(progress = { el / dur.toFloat() }, Modifier.fillMaxWidth().padding(top = 10.dp))
                Row(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                    Text(mmss(el), style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant); Spacer(Modifier.weight(1f))
                    Text(mmss(dur), style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                }
            }
            if (!mine && state == "receiving") LinearProgressIndicator(progress = { au.optInt("pct") / 100f }, Modifier.fillMaxWidth().padding(top = 10.dp))
            if (mine && state == "sending") {
                val targets = Net.auTargets[fid].orEmpty(); val acks = Net.auAcks[fid].orEmpty()
                val ready = targets.keys.count { it in acks }
                Text("$ready of ${targets.size} devices have the first part", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyMedium)
                LinearProgressIndicator(progress = { if (targets.isEmpty()) 0f else ready / targets.size.toFloat() }, Modifier.fillMaxWidth().padding(vertical = 8.dp))
                targets.forEach { (id, n) ->
                    Row(Modifier.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (id in acks) Icons.Filled.CheckCircle else Icons.Filled.HourglassEmpty, null, Modifier.size(18.dp), tint = if (id in acks) Color(0xFF22C55E) else cs.onSurfaceVariant)
                        Spacer(Modifier.width(8.dp)); Text(n); Spacer(Modifier.weight(1f))
                        Text(if (id in acks) "has it" else "receiving…", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                    }
                }
                Row(Modifier.padding(top = 10.dp)) {
                    Button({ Net.audioGoNow(fid) }, enabled = acks.isNotEmpty()) { Text("Start with ready devices") }
                    Spacer(Modifier.width(8.dp)); TextButton({ Net.audioStopAll(fid) }) { Text("Cancel") }
                }
            }
            if (mine && (state == "scheduled" || state == "playing") && au.optInt("sentPct", 100) < 100)
                Text("Streaming the rest to the others: ${au.optInt("sentPct")}%", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            if (!mine && (state == "ready" || state == "scheduled" || state == "playing") && au.optInt("pct") < 100)
                Text("Buffered: ${au.optInt("pct")}%", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            if (state == "scheduled" || state == "playing")
                OutlinedButton({ Net.audioStopAll(fid) }, Modifier.padding(top = 12.dp)) { Icon(Icons.Filled.Stop, null); Spacer(Modifier.width(8.dp)); Text("Stop for everyone") }
            if (!mine && (state == "ready" || state == "scheduled"))
                Text(Net.syncInfo(au.optString("by")), Modifier.padding(top = 8.dp), style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
        }
    }
}

@Composable fun VideoSurface(au: JSONObject) {
    val uri = remember(au.optString("uri")) { Uri.parse(au.optString("uri")) }
    var ready by remember { mutableStateOf(false) }
    var view by remember { mutableStateOf<VideoView?>(null) }
    val state = au.optString("state")
    AndroidView(factory = { c -> VideoView(c).apply { setVideoURI(uri); setOnPreparedListener { seekTo(1); ready = true } } },
        update = { view = it }, modifier = Modifier.fillMaxWidth().aspectRatio(16 / 9f).clip(RoundedCornerShape(12.dp)))
    LaunchedEffect(ready, state) {
        val vw = view ?: return@LaunchedEffect
        if (!ready) return@LaunchedEffect
        if (state == "stopped") { vw.pause(); return@LaunchedEffect }
        if (state == "scheduled") {   // the video starts at the shared start time, together with the other devices' audio
            val start = Net.startLocal(au)
            while (System.currentTimeMillis() < start - 3) delay(2)
            val late = System.currentTimeMillis() - start
            if (late > 150) vw.seekTo(late.toInt())
            vw.start()
        }
    }
    DisposableEffect(Unit) { onDispose { view?.stopPlayback() } }
}

// ---------------------------------------------------------------- group settings, offers, history, log
@Composable fun HistCard(m: JSONObject) {
    rv(); val cs = MaterialTheme.colorScheme; val hid = m.getString("hid"); val mine = m.getString("from") == Net.myId; val st = Net.histState[hid]
    Panel(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.History, null, tint = cs.primary); Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(if (mine) "You shared the group's history" else "${m.optString("fromName")} shared the group's history", fontWeight = FontWeight.SemiBold)
                Text("${m.optInt("count")} messages · ${ago(m.getLong("t"))}", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            }
            if (!mine) when (st) {
                "done" -> Text("Received", color = cs.secondary, style = MaterialTheme.typography.labelMedium)
                "receiving" -> Text("Receiving…", style = MaterialTheme.typography.labelMedium)
                else -> Button({ Net.acceptGroupHistory(hid) }) { Text("Accept") }
            }
        }
    }
}

@Composable fun OfferRow(o: JSONObject) {
    rv(); val cs = MaterialTheme.colorScheme
    Panel(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(Modifier.padding(12.dp)) {
            Text("${o.optString("byName")} wants to share a file", style = MaterialTheme.typography.labelMedium, color = cs.primary)
            Text(o.optString("name"), fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(sizeText(o.optLong("size")), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            Row(Modifier.padding(top = 6.dp)) {
                Button({ Net.acceptOffer(o.getString("fid")) }) { Text("Accept") }; Spacer(Modifier.width(8.dp))
                OutlinedButton({ Net.declineOffer(o.getString("fid")) }) { Text("Decline") }
            }
        }
    }
}

@Composable fun LogDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current; val clip = LocalClipboardManager.current
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(1000); tick++ } }
    val txt = remember(tick) { "Bluetooth ${if (Net.btOn()) "on" else "OFF"} · Wi-Fi ${if (wifiOn(ctx)) "on" else "OFF"} · Location ${if (locOn(ctx)) "on" else "OFF"} · missing permissions: ${missing(ctx).joinToString { it.substringAfterLast('.') }.ifEmpty { "none" }}\n" +
        "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · Network ${if (Net.uiVisible) "on screen" else "in background"} · reachable through the mesh: ${Mesh.reachable().size}\n" +
        Lan.diag() + "\n" + Bt.diag() + "\n" + Bt.nearbyText() + "\n" + WifiDirect.diag() + "\n\n" + NLog.text() }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Connection log") },
        confirmButton = { TextButton(onDismiss) { Text("Close") } }, dismissButton = { TextButton({ clip.setText(AnnotatedString(txt)) }) { Text("Copy") } },
        text = { Box(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState())) { Text(txt, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace) } })
}

/** Where to forward a message: joined groups first, then people. */
@Composable fun ForwardDialog(text: String, close: () -> Unit) {
    val groups = Net.groups.values.filter { it.getString("id") in Net.joined && it.optString("type") != "audio" }
    val people = Net.knownUsers().entries.toList()
    AlertDialog(onDismissRequest = close, confirmButton = { TextButton(close) { Text("Cancel") } }, title = { Text("Forward to") },
        text = { LazyColumn(Modifier.heightIn(max = 360.dp)) {
            items(groups) { g -> Text("# " + g.getString("name"), Modifier.fillMaxWidth().clickable { Net.sendGroupMsg(g.getString("id"), text, true); close() }.padding(vertical = 12.dp)) }
            items(people) { (id, n) -> Text(n, Modifier.fillMaxWidth().clickable { Net.sendDm(id, text, true); close() }.padding(vertical = 12.dp)) }
            if (groups.isEmpty() && people.isEmpty()) item { Text("Nobody to forward to yet") }
        } })
}
