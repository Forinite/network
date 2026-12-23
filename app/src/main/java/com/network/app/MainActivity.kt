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

// ---------------------------------------------------------------- theme
private val LightC = lightColorScheme(
    primary = Color(0xFF16408F), onPrimary = Color.White, primaryContainer = Color(0xFFDCE6FA), onPrimaryContainer = Color(0xFF0F2A5C),
    secondary = Color(0xFF0E9F94), secondaryContainer = Color(0xFFD3F4F0), onSecondaryContainer = Color(0xFF064E48),
    background = Color(0xFFF4F6FB), surface = Color.White, surfaceVariant = Color(0xFFE9EDF5), onSurfaceVariant = Color(0xFF55627A),
    outlineVariant = Color(0xFFD7DDEA), errorContainer = Color(0xFFFFE7D6), onErrorContainer = Color(0xFF5A2A00))
private val DarkC = darkColorScheme(
    primary = Color(0xFF9DB8F5), onPrimary = Color(0xFF0F2A5C), primaryContainer = Color(0xFF1E3A78), onPrimaryContainer = Color(0xFFDCE6FA),
    secondary = Color(0xFF4FD1C5), secondaryContainer = Color(0xFF0B4A45), onSecondaryContainer = Color(0xFFD3F4F0),
    background = Color(0xFF0B1220), surface = Color(0xFF131C2E), surfaceVariant = Color(0xFF1E2940), onSurfaceVariant = Color(0xFFA7B3C9),
    outlineVariant = Color(0xFF2B3852), errorContainer = Color(0xFF4A2A10), onErrorContainer = Color(0xFFFFDCC2))

@Composable fun NetTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) DarkC else LightC,
        shapes = Shapes(small = RoundedCornerShape(10.dp), medium = RoundedCornerShape(16.dp), large = RoundedCornerShape(24.dp)), content = content)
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

// ---------------------------------------------------------------- building blocks
private val Online = Color(0xFF22C55E)
private val Away = Color(0xFF9AA5B8)
private val palette = listOf(0xFF2563EB, 0xFF0E9F94, 0xFF7C3AED, 0xFFD97706, 0xFFDB2777, 0xFF059669, 0xFF4F46E5).map { Color(it) }

@Composable fun Avatar(name: String, size: Dp = 44.dp, online: Boolean? = null) {
    val c = palette[(name.hashCode() and 0x7fffffff) % palette.size]
    Box(Modifier.size(size)) {
        Box(Modifier.fillMaxSize().clip(CircleShape).background(c), contentAlignment = Alignment.Center) {
            Text(name.trim().take(1).uppercase().ifEmpty { "?" }, color = Color.White, fontWeight = FontWeight.Bold, fontSize = (size.value * 0.4f).sp)
        }
        if (online != null) Box(Modifier.size(size / 3.2f).align(Alignment.BottomEnd).clip(CircleShape)
            .background(MaterialTheme.colorScheme.surface).padding(2.dp).clip(CircleShape).background(if (online) Online else Away))
    }
}

@Composable fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Card(modifier, shape = MaterialTheme.shapes.medium, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(0.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), content = content)
}

@Composable fun Header(title: String, sub: String? = null, back: (() -> Unit)? = null, trailing: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        if (back != null) IconButton(back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } else Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, maxLines = 1)
            if (sub != null) Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
        trailing()
    }
}

@Composable fun Section(text: String) =
    Text(text.uppercase(), Modifier.padding(start = 4.dp, top = 18.dp, bottom = 6.dp), style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)

@Composable fun Empty(icon: ImageVector, title: String, text: String) {
    Column(Modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f))
        Spacer(Modifier.height(12.dp))
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

@Composable fun NearbyChip() {
    rv(); val people = Mesh.reachable(); val n = people.size
    var show by remember { mutableStateOf(false) }
    Surface(onClick = { show = true }, shape = CircleShape, color = if (n > 0) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(if (n > 0) Online else Away)); Spacer(Modifier.width(6.dp))
            Text("$n connected", style = MaterialTheme.typography.labelMedium)
        }
    }
    if (show) AlertDialog(onDismissRequest = { show = false }, confirmButton = { TextButton({ show = false }) { Text("Close") } },
        title = { Text("$n connected device${if (n == 1) "" else "s"}") },
        text = { LazyColumn(Modifier.heightIn(max = 360.dp)) {
            items(people.entries.toList()) { (id, p) -> Column(Modifier.padding(vertical = 6.dp)) {
                Text(p.first, fontWeight = FontWeight.SemiBold)
                Text(Net.where(id), style = MaterialTheme.typography.bodySmall)
            } }
        } })
}

@Composable fun Ask(title: String, onOk: (String) -> Unit, onDismiss: () -> Unit) {
    var t by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) },
        text = { OutlinedTextField(t, { t = it }, singleLine = true, shape = RoundedCornerShape(14.dp)) },
        confirmButton = { TextButton({ if (t.isNotBlank()) onOk(t.trim()); onDismiss() }) { Text("OK") } },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } })
}

@Composable fun InputBar(hint: String, attach: (@Composable () -> Unit)? = null, send: (String) -> Unit) {
    var t by remember { mutableStateOf("") }
    Surface(shadowElevation = 8.dp, color = MaterialTheme.colorScheme.surface) {
        Row(Modifier.fillMaxWidth().imePadding().padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            attach?.invoke()
            OutlinedTextField(t, { t = it }, Modifier.weight(1f), placeholder = { Text(hint, maxLines = 1) }, shape = RoundedCornerShape(24.dp), maxLines = 4)
            Spacer(Modifier.width(8.dp))
            FilledIconButton({ if (t.isNotBlank()) { send(t.trim()); t = "" } }, enabled = t.isNotBlank()) { Icon(Icons.AutoMirrored.Filled.Send, "Send") }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable fun ChatList(list: List<JSONObject>, modifier: Modifier, showName: Boolean) {
    val st = rememberLazyListState()
    LaunchedEffect(list.size) { if (list.isNotEmpty()) st.animateScrollToItem(list.size - 1) }
    if (list.isEmpty()) {
        Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { Text("No messages yet. Say hello 👋", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        return
    }
    val cs = MaterialTheme.colorScheme
    val clip = LocalClipboardManager.current
    val ctx = LocalContext.current
    var forward by remember { mutableStateOf<String?>(null) }
    forward?.let { t -> ForwardDialog(t) { forward = null } }
    LazyColumn(modifier.fillMaxWidth(), state = st, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val _lv = Net.ver
        items(list, key = { it.getString("id") }) { m ->
            rv()
            if (m.optString("type") == "hist") { HistCard(m); return@items }
            val mine = m.getString("from") == Net.myId
            Column(Modifier.fillMaxWidth(), horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
                Surface(shape = RoundedCornerShape(18.dp, 18.dp, if (mine) 4.dp else 18.dp, if (mine) 18.dp else 4.dp),
                    color = if (mine) cs.primary else cs.surface, shadowElevation = if (mine) 0.dp else 1.dp, modifier = Modifier.widthIn(max = 290.dp)) {
                    var menu by remember { mutableStateOf(false) }
                    DropdownMenu(menu, { menu = false }) {
                        DropdownMenuItem({ Text("Copy") }, { clip.setText(AnnotatedString(m.getString("text"))); menu = false }, leadingIcon = { Icon(Icons.Filled.ContentCopy, null) })
                        DropdownMenuItem({ Text("Forward") }, { forward = m.getString("text"); menu = false }, leadingIcon = { Icon(Icons.AutoMirrored.Filled.Send, null) })
                    }
                    Column(Modifier.combinedClickable(onClick = { m.optString("file").let { if (it.isNotEmpty()) openFile(ctx, it) } }, onLongClick = { menu = true }).padding(horizontal = 12.dp, vertical = 8.dp)) {
                        if (showName && !mine) Text(m.getString("fromName"), style = MaterialTheme.typography.labelMedium, color = cs.secondary, fontWeight = FontWeight.Bold)
                        if (m.optBoolean("fwd")) Text("↪ Forwarded", style = MaterialTheme.typography.labelSmall, color = (if (mine) cs.onPrimary else cs.onSurface).copy(alpha = 0.6f))
                        Text(m.getString("text"), color = if (mine) cs.onPrimary else cs.onSurface)
                    }
                }
                val pending = mine && m.has("sent") && !m.getBoolean("sent")
                Text(ago(m.getLong("t")) + if (pending) " · scheduled" else "", Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
            }
        }
    }
}

// ---------------------------------------------------------------- app shell
@Composable fun App() {
    val ctx = LocalContext.current
    var name by remember { mutableStateOf(Net.myName) }
    val perms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { startNet(ctx) }
    LaunchedEffect(name) { if (name.isNotBlank()) perms.launch(needed()) }
    var tab by remember { mutableIntStateOf(0) }
    var group by remember { mutableStateOf<String?>(null) }
    var dm by remember { mutableStateOf<String?>(null) }
    var extra by remember { mutableStateOf<String?>(null) }      // which Extras screen is open
    BackHandler(group != null || dm != null || (tab == 3 && extra != null)) { if (dm != null) dm = null else if (group != null) group = null else extra = null }
    if (name.isBlank()) { NameScreen { Net.setName(it); name = it }; return }
    LaunchedEffect(Incoming.goGroup) { Incoming.goGroup?.let { group = it; dm = null; Incoming.goGroup = null } }
    Incoming.share?.let { sh -> ShareScreen(sh, { group = it; dm = null; Incoming.share = null }) { Incoming.share = null }; return }
    Incoming.open?.let { op -> OpenAudioScreen(op, { group = it; dm = null; Incoming.open = null }) { Incoming.open = null }; return }
    val g = group; val d = dm; val v = Net.ver
    HighSpeedPrompt()
    if (Mesh.call == null) UpdatePrompt()
    Mesh.call?.let { CallOverlay(it); return }          // a call takes the whole screen while it rings / runs
    Scaffold(containerColor = MaterialTheme.colorScheme.background, bottomBar = {
        if (g == null && d == null) NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
            // Friends and the Audio tab (now "Media group") moved into Extras
            val items = listOf("Groups" to Icons.Filled.Groups, "Posts" to Icons.AutoMirrored.Filled.Article,
                "Inbox" to Icons.Filled.Mail, "Extras" to Icons.Filled.Apps, "Me" to Icons.Filled.Person)
            items.forEachIndexed { i, (t, ic) ->
                NavigationBarItem(selected = tab == i, onClick = { if (tab == i && i == 3) extra = null; tab = i }, label = { Text(t) }, icon = {
                    rv()
                    if (i == 2 && Net.incoming.isNotEmpty()) BadgedBox(badge = { Badge { Text("${Net.incoming.size}") } }) { Icon(ic, t) } else Icon(ic, t)
                })
            }
        }
    }) { pad ->
        Column(Modifier.padding(pad).consumeWindowInsets(pad)) {
            Banners()
            Box(Modifier.weight(1f)) {
                when {
                    d != null -> DmScreen(d) { dm = null }
                    g != null -> if (Net.groups[g]?.optString("type") == "audio") AudioRoom(g) { group = null } else GroupScreen(g, { group = null }) { group = it }
                    tab == 0 -> GroupsTab { group = it }
                    tab == 1 -> PostsTab { dm = it }
                    tab == 2 -> InboxTab { dm = it }
                    tab == 3 -> when (extra) {
                        "media" -> AudioTab({ group = it }) { extra = null }
                        "calls" -> CallsScreen { extra = null }
                        "friends" -> FriendsTab({ dm = it }) { extra = null }
                        "fast" -> HighSpeedScreen { extra = null }
                        "web" -> WebShareScreen { extra = null }
                        "updates" -> UpdatesScreen { extra = null }
                        "audio" -> AudioEditorScreen { extra = null }
                        "cast" -> CastScreen { extra = null }
                        "status" -> StatusSaverScreen { extra = null }
                        "social" -> SocialDownloaderScreen { extra = null }
                        else -> ExtrasTab { if (it in setOf("editor", "anim", "bg")) StudioActivity.open(ctx, it) else extra = it }
                    }
                    else -> MeTab()
                }
            }
        }
    }
}

@Composable fun Banner(text: String, action: String, onClick: () -> Unit, action2: String? = null, onClick2: () -> Unit = {}) {
    val cs = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), shape = MaterialTheme.shapes.medium, color = cs.errorContainer) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Warning, null, tint = cs.onErrorContainer); Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(text, color = cs.onErrorContainer, style = MaterialTheme.typography.bodyMedium)
                Row { TextButton(onClick) { Text(action, fontWeight = FontWeight.Bold) }; if (action2 != null) TextButton(onClick2) { Text(action2) } }
            }
        }
    }
}

@Composable fun Banners() {
    val ctx = LocalContext.current
    var bt by remember { mutableStateOf(Net.btOn()) }
    var loc by remember { mutableStateOf(locOn(ctx)) }
    var wifi by remember { mutableStateOf(wifiOn(ctx)) }
    var miss by remember { mutableStateOf(missing(ctx)) }
    var files by remember { mutableStateOf(rootOk()) }
    var later by remember { mutableStateOf(false) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val o = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) { bt = Net.btOn(); loc = locOn(ctx); wifi = wifiOn(ctx); files = rootOk(); if (files) Net.exportPending(); miss = missing(ctx); startNet(ctx); Net.kick() } }
        owner.lifecycle.addObserver(o); onDispose { owner.lifecycle.removeObserver(o) }
    }
    DisposableEffect(Unit) {
        val r = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { bt = Net.btOn() } }
        ContextCompat.registerReceiver(ctx, r, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { ctx.unregisterReceiver(r) }
    }
    val enable = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { bt = Net.btOn() }
    val req = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { miss = missing(ctx); startNet(ctx) }
    Column {
        if (miss.isNotEmpty()) Banner("Network works over Wi-Fi now. To also find people over Bluetooth it needs the nearby-devices, location and notification permissions.", "Grant", { req.launch(needed()) },
            "App settings") { ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ctx.packageName))) }
        if (!files && !later) Banner("Allow “All files access” so received files are saved to /Networkapp on your phone. Without it they go to Download/Networkapp.", "Allow",
            { ctx.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + ctx.packageName))) }, "Later") { later = true }
        if (!bt && wifi) Banner("Bluetooth is off. Network keeps working with people on the same Wi-Fi (or over Wi-Fi Direct). Turn it on to reach everyone else.", "Turn on", { enable.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) })
        if (!bt && !wifi) Banner("Bluetooth and Wi-Fi are both off, so Network can't reach anyone.", "Turn on Bluetooth", { enable.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) },
            "Wi-Fi settings") { ctx.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
        if (!wifi && bt) Banner("Wi-Fi is off. Nearby connections are faster with Wi-Fi on (no internet needed).", "Open Wi-Fi settings", { ctx.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) })
        if (!loc) Banner("Location is off. Android needs it on to find nearby devices.", "Open settings", { ctx.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) })
    }
}

@Composable fun NameScreen(ok: (String) -> Unit) {
    var t by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(28.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Image(painterResource(R.drawable.ic_logo), null, Modifier.size(104.dp))
        Spacer(Modifier.height(20.dp))
        Text("Welcome to Network", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text("Connect with people around you, no internet needed.", textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(28.dp))
        OutlinedTextField(t, { t = it }, Modifier.fillMaxWidth(), label = { Text("Display name") }, singleLine = true, shape = RoundedCornerShape(16.dp))
        Text("You can change this later. Friends recognise you by a private ID, not your name.", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(20.dp))
        Button({ if (t.isNotBlank()) ok(t.trim()) }, Modifier.fillMaxWidth().height(52.dp), enabled = t.isNotBlank()) { Text("Continue") }
    }
}

// ---------------------------------------------------------------- groups
@Composable fun GroupRow(g: JSONObject, sub: Boolean, open: (String) -> Unit) {
    rv(); val id = g.getString("id"); val j = id in Net.joined
    val mem = g.getJSONObject("members"); val by = mem.optString(g.getString("by"), "?")
    Panel(Modifier.fillMaxWidth().padding(start = if (sub) 28.dp else 0.dp).padding(vertical = 4.dp)) {
        Row(Modifier.fillMaxWidth().clickable(enabled = j) { open(id) }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Avatar(g.getString("name"), if (sub) 38.dp else 46.dp); Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(g.getString("name"), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 1)
                Text("${mem.length()} members · by $by", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
            if (j) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            else FilledTonalButton({ Net.join(id) }) { Text("Join") }
        }
    }
}

@Composable fun GroupsTab(open: (String) -> Unit) {
    val v = Net.ver; var dlg by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(16.dp, 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(R.drawable.ic_logo), null, Modifier.size(40.dp)); Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("Network", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text(Net.status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
                NearbyChip()
            }
            if (Net.groups.isEmpty()) Empty(Icons.Filled.Groups, "No groups yet", "Create the first one, or wait for people nearby. Groups appear here automatically.")
            val tops = Net.groups.values.filter { it.getString("parent").isEmpty() && it.optString("type") != "audio" }
            LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 96.dp)) {
        val _lv = Net.ver
                tops.forEach { g ->
                    item(g.getString("id")) { GroupRow(g, false, open) }
                    Net.groups.values.filter { it.getString("parent") == g.getString("id") }.forEach { s -> item(s.getString("id")) { GroupRow(s, true, open) } }
                }
            }
        }
        ExtendedFloatingActionButton(onClick = { dlg = true }, modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
            icon = { Icon(Icons.Filled.Add, null) }, text = { Text("New group") })
    }
    if (dlg) Ask("Group name", { Net.createGroup(it, null) }, { dlg = false })
}

@Composable fun GroupScreen(gid: String, back: () -> Unit, open: (String) -> Unit) {
    val v = Net.ver; var t by remember { mutableIntStateOf(0) }; var dlg by remember { mutableStateOf(false) }
    val ctx = LocalContext.current
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) Net.shareToGroup(gid, u) { Toast.makeText(ctx, it, Toast.LENGTH_LONG).show() } }
    val g = Net.groups[gid] ?: return
    val isSub = g.getString("parent").isNotEmpty()
    val mem = Net.members(gid)
    val pend = Net.pendingOffers.values.count { it.optString("g") == gid }
    Column(Modifier.fillMaxSize()) {
        Header(g.getString("name"), "${mem.size} members · ${mem.keys.count { it != Net.myId && Net.online(it) }} nearby", back)
        TabRow(t, containerColor = Color.Transparent) { listOf("Chat", "Files", "Members", "Settings").forEachIndexed { i, s -> Tab(t == i, { t = i }, text = { Text(if (i == 1 && pend > 0) "$s ($pend)" else s) }) } }
        when (t) {
            0 -> { ChatList(Net.groupThread(gid), Modifier.weight(1f), true); InputBar("Message the group") { Net.sendGroupMsg(gid, it) } }
            1 -> LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp)) {
        val _lv = Net.ver
                item { FilledTonalButton({ pick.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth()) { Icon(Icons.Filled.AttachFile, null); Spacer(Modifier.width(8.dp)); Text("Share a file with this group") } }
                items(Net.pendingOffers.values.filter { it.optString("g") == gid }.toList()) { OfferRow(it) }
                item { Transfers() }
                val files = Net.gfiles.filter { it.getString("g") == gid }
                if (files.isEmpty()) item { Empty(Icons.Filled.FolderOpen, "No files yet", "Files shared in this group show up here. Members who are away get them when they come in range.") }
                items(files) { FileRow(it) }
            }
            3 -> GroupSettings(gid, back)
            else -> LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp)) {
        val _lv = Net.ver
                items(mem.entries.toList()) { (id, n) ->
                    rv()
                    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Avatar(n, 42.dp, Net.online(id)); Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(if (id == Net.myId) "$n (you)" else n, fontWeight = FontWeight.SemiBold)
                            Text(Net.where(id), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (id != Net.myId && !Net.friends.containsKey(id)) IconButton({ Net.addFriend(id, n) }) { Icon(Icons.Filled.PersonAdd, "Add friend") }
                        if (id != Net.myId && Net.near(id)) IconButton({ Net.shareHistory(id) }) { Icon(Icons.Filled.History, "Share my history") }
                    }
                }
                if (!isSub) {
                    item { Section("Subgroups") }
                    item { OutlinedButton({ dlg = true }, Modifier.fillMaxWidth()) { Icon(Icons.Filled.Add, null); Spacer(Modifier.width(8.dp)); Text("Create subgroup") } }
                    items(Net.groups.values.filter { it.getString("parent") == gid }.toList()) { GroupRow(it, false, open) }
                }
            }
        }
    }
    if (dlg) Ask("Subgroup name", { Net.createGroup(it, gid) }, { dlg = false })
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

// ---------------------------------------------------------------- posts
@Composable fun PostsTab(dm: (String) -> Unit) {
    val v = Net.ver; var cf by remember { mutableStateOf<String?>(null) }; var draft by remember { mutableStateOf("") }
    val cs = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize()) {
        Header("Posts", "Public updates from people around you")
        LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
        val _lv = Net.ver
            item {
                Panel(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        OutlinedTextField(draft, { draft = it }, Modifier.fillMaxWidth(), placeholder = { Text("What's happening nearby?") }, shape = RoundedCornerShape(14.dp), minLines = 2)
                        Button({ if (draft.isNotBlank()) { Net.post(draft.trim()); draft = "" } }, Modifier.align(Alignment.End).padding(top = 8.dp), enabled = draft.isNotBlank()) { Text("Post") }
                    }
                }
            }
            if (Net.posts.isEmpty()) item { Empty(Icons.AutoMirrored.Filled.Article, "No posts yet", "Posts from people you meet will collect here, even after they leave.") }
            items(Net.posts.values.sortedByDescending { it.getLong("t") }, key = { it.getString("id") }) { p ->
                rv()
                val by = p.getString("by"); val near = Net.online(by); val liked = Net.liked(p); val lc = Net.likeCount(p)
                Panel(Modifier.fillMaxWidth().padding(top = 10.dp)) {
                    Column(Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Avatar(p.getString("byName"), 40.dp, near); Spacer(Modifier.width(10.dp))
                            Column {
                                Text(p.getString("byName"), fontWeight = FontWeight.Bold)
                                Text("${ago(p.getLong("t"))} · ${if (near) "connected" else "away"}", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                            }
                        }
                        Text(p.getString("text"), Modifier.padding(top = 10.dp, bottom = 6.dp), style = MaterialTheme.typography.bodyLarge)
                        val comments = p.getJSONArray("comments").objs()
                        if (comments.isNotEmpty()) Column(Modifier.fillMaxWidth().padding(vertical = 6.dp).clip(RoundedCornerShape(12.dp)).background(cs.surfaceVariant).padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            comments.forEach { c -> Text(buildAnnotatedString { withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(c.getString("name") + "  ") }; append(c.getString("text")) }, style = MaterialTheme.typography.bodyMedium) }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton({ Net.toggleLike(p.getString("id")) }) { Icon(if (liked) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder, "Like", tint = if (liked) Color(0xFFE11D48) else cs.onSurfaceVariant) }
                            if (lc > 0) Text("$lc", fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.weight(1f))
                            if (by != Net.myId) {
                                if (near) IconButton({ cf = p.getString("id") }) { Icon(Icons.Filled.ChatBubbleOutline, "Comment", tint = cs.onSurfaceVariant) }
                                IconButton({ dm(by) }) { Icon(if (near) Icons.AutoMirrored.Filled.Send else Icons.Filled.Schedule, if (near) "Message" else "Schedule message", tint = cs.onSurfaceVariant) }
                                if (!Net.friends.containsKey(by)) IconButton({ Net.addFriend(by, p.getString("byName")) }) { Icon(Icons.Filled.PersonAdd, "Add friend", tint = cs.onSurfaceVariant) }
                            }
                        }
                        if (lc > 0) Text("Liked by ${Net.likers(p)}", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                }
            }
        }
    }
    cf?.let { id -> Ask("Add a comment", { Net.comment(id, it) }, { cf = null }) }
}

// ---------------------------------------------------------------- friends & inbox
@Composable fun PersonRow(id: String, name: String, sub: String, onClick: (() -> Unit)?, trailing: @Composable RowScope.() -> Unit = {}) {
    rv()
    Row(Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable { onClick() } else Modifier).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Avatar(name, 46.dp, Net.online(id)); Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(name, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
        trailing()
    }
}

@Composable fun FriendsTab(open: (String) -> Unit, back: (() -> Unit)? = null) {
    val v = Net.ver
    val nearby = Net.peers.values.map { it.substringBefore('|') to it.substringAfter('|') }.filter { !Net.friends.containsKey(it.first) }
    Column(Modifier.fillMaxSize()) {
        Header("Friends", "${Net.friends.keys.count { Net.online(it) }} in range", back) { NearbyChip(); Spacer(Modifier.width(8.dp)) }
        LazyColumn(contentPadding = PaddingValues(horizontal = 16.dp)) {
        val _lv = Net.ver
            if (Net.friends.isEmpty()) item { Empty(Icons.Filled.People, "No friends yet", "Add people from the list below, a group or a post. You'll get a notification when they're in range.") }
            items(Net.friends.entries.toList()) { (id, n) ->
                PersonRow(id, n, Net.where(id), { open(id) }) {
                    CallButton(id, n)
                    IconButton({ open(id) }) { Icon(Icons.AutoMirrored.Filled.Send, "Message") }
                    IconButton({ Net.removeFriend(id) }) { Icon(Icons.Filled.Close, "Remove") }
                }
            }
            if (nearby.isNotEmpty()) item { Section("Nearby people") }
            items(nearby) { (id, n) -> PersonRow(id, n, "Nearby", null) { FilledTonalButton({ Net.addFriend(id, n) }) { Text("Add") } } }
        }
    }
}

@Composable fun InboxTab(open: (String) -> Unit) {
    val v = Net.ver
    val users = Net.knownUsers()
    val threads = users.entries.filter { Net.dmThread(it.key).isNotEmpty() }.sortedByDescending { Net.dmThread(it.key).last().getLong("t") }
    val others = users.entries.filter { Net.dmThread(it.key).isEmpty() }
    Column(Modifier.fillMaxSize()) {
        Header("Inbox", "Private messages and shared histories")
        LazyColumn(contentPadding = PaddingValues(horizontal = 16.dp)) {
        val _lv = Net.ver
            items(Net.incoming.toList()) { h ->
                Panel(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Column(Modifier.padding(14.dp)) {
                        Text("${h.getString("from")} shared their history", fontWeight = FontWeight.Bold)
                        Text("${h.getJSONArray("entries").length()} entries. Accepting adds them to yours, in time order.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(Modifier.padding(top = 6.dp)) {
                            Button({ Net.acceptHistory(h.getString("id")) }) { Text("Accept") }; Spacer(Modifier.width(8.dp))
                            OutlinedButton({ Net.rejectHistory(h.getString("id")) }) { Text("Reject") }
                        }
                    }
                }
            }
            if (threads.isEmpty() && others.isEmpty() && Net.incoming.isEmpty()) item { Empty(Icons.Filled.Mail, "Nothing here yet", "Message someone from their post, a group or the Friends tab.") }
            items(threads) { (id, n) ->
                val last = Net.dmThread(id).last()
                PersonRow(id, n, last.getString("text"), { open(id) }) { Text(ago(last.getLong("t")), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            if (others.isNotEmpty()) item { Section("Start a chat") }
            items(others) { (id, n) -> PersonRow(id, n, Net.where(id), { open(id) }) }
        }
    }
}

@Composable fun DmScreen(uid: String, back: () -> Unit) {
    val v = Net.ver; val near = Net.online(uid); val n = Net.knownUsers()[uid] ?: "Unknown"
    Column(Modifier.fillMaxSize()) {
        Header(n, Net.where(uid), back) { CallButton(uid, n); Avatar(n, 38.dp, near); Spacer(Modifier.width(8.dp)) }
        if (!near) Surface(Modifier.fillMaxWidth().padding(horizontal = 12.dp), shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.secondaryContainer) {
            Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Schedule, null, tint = MaterialTheme.colorScheme.onSecondaryContainer); Spacer(Modifier.width(8.dp))
                Text("Out of range. Messages are saved and delivered when they're back.", color = MaterialTheme.colorScheme.onSecondaryContainer, style = MaterialTheme.typography.bodySmall)
            }
        }
        ChatList(Net.dmThread(uid), Modifier.weight(1f), false)
        Net.pendingOffers.values.filter { it.optString("kind") == "dm" && it.optString("by") == uid }.toList().forEach { OfferRow(it) }
        if (HighSpeed.busy) Column(Modifier.padding(horizontal = 12.dp).heightIn(max = 180.dp).verticalScroll(rememberScrollState())) { Transfers() }
        InputBar(if (near) "Message" else "Schedule a message", { AttachButton(uid) }) { Net.sendDm(uid, it) }
    }
}

@Composable fun AttachButton(uid: String) {
    val ctx = LocalContext.current; var menu by remember { mutableStateOf(false) }
    fun say(s: String) = Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show()
    val fast = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { us -> if (us.isNotEmpty()) { HighSpeed.send(uid, us, true); say(HighSpeed.status) } }
    val plain = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { us -> if (us.isNotEmpty()) Net.sendDmFiles(uid, us) { say(it) } }
    Box {
        IconButton({ menu = true }) { Icon(Icons.Filled.AttachFile, "Send a file") }
        DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem({ Text("High speed (Wi-Fi)") }, { menu = false; fast.launch(arrayOf("*/*")) }, enabled = Net.online(uid))
            DropdownMenuItem({ Text("Current connection") }, { menu = false; plain.launch(arrayOf("*/*")) }, enabled = Net.near(uid))
        }
    }
}

// ---------------------------------------------------------------- me
@Composable fun MeTab() {
    val v = Net.ver; val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme
    var qrImg by remember { mutableStateOf<ImageBitmap?>(null) }; var qrCount by remember { mutableIntStateOf(1) }; var rn by remember { mutableStateOf(false) }; var ipDlg by remember { mutableStateOf(false) }; var logDlg by remember { mutableStateOf(false) }; var del by remember { mutableStateOf(false) }
    // pick one or several files: they all go in ONE QR code
    val share = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { us -> if (us.isNotEmpty()) Net.shareWithNetwork(us) { s -> if (s.isEmpty()) Toast.makeText(ctx, "Couldn't read those files", Toast.LENGTH_SHORT).show() else { qrImg = qr(s); qrCount = s.substringAfterLast('/').split(',').size } } }
    val scan = rememberLauncherForActivityResult(ScanContract()) { r -> r.contents?.let { Toast.makeText(ctx, Net.collect(it), Toast.LENGTH_LONG).show() } }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { u ->
        u?.let { ctx.contentResolver.openOutputStream(it)?.use { o -> o.write(Net.historyJson().toByteArray()) } } }
    val load = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        u?.let { try { Net.loadHistory(ctx.contentResolver.openInputStream(it)!!.bufferedReader().readText()) } catch (_: Exception) { Toast.makeText(ctx, "Invalid history file", Toast.LENGTH_SHORT).show() } } }
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(2000); tick++ } }
    val diag = remember(tick) { Lan.diag() }
    val vis = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
        val _lv = Net.ver
        item {
            rv()
            Panel(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Avatar(Net.myName, 60.dp); Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(Net.myName, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, maxLines = 1)
                        Text("ID ${Net.myId}", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                    IconButton({ rn = true }) { Icon(Icons.Filled.Edit, "Change name") }
                }
            }
            Section("Bluetooth")
            OutlinedButton({ vis.launch(Bt.discoverableIntent()) }, Modifier.fillMaxWidth()) { Icon(Icons.Filled.Bluetooth, null); Spacer(Modifier.width(8.dp)); Text("Let nearby devices find me (5 min)") }
            Text("Finds phones and PCs that are not on your Wi-Fi. Devices you have already paired are tried automatically; for new ones, make one of the two visible with this button.", Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            Text(Bt.diag(), Modifier.padding(top = 4.dp), style = MaterialTheme.typography.labelSmall, color = cs.secondary)
            Section("Wi-Fi only")
            Panel(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Wi-Fi Direct when there's no network", fontWeight = FontWeight.SemiBold)
                        Text("Phones with Bluetooth off and no shared Wi-Fi connect to each other directly over Wi-Fi. Android may ask the other person to accept the first time.",
                            style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                    Switch(WifiDirect.enabled, { WifiDirect.turn(it); Net.ver++ })
                }
            }
            Text(WifiDirect.diag(), Modifier.padding(top = 4.dp), style = MaterialTheme.typography.labelSmall, color = cs.secondary)
            Section("Computers")
            OutlinedButton({ ipDlg = true }, Modifier.fillMaxWidth()) { Icon(Icons.Filled.Computer, null); Spacer(Modifier.width(8.dp)); Text("Connect to a PC by address") }
            OutlinedButton({ logDlg = true }, Modifier.fillMaxWidth().padding(top = 6.dp)) { Icon(Icons.Filled.BugReport, null); Spacer(Modifier.width(8.dp)); Text("Connection log") }
            Text("PCs on the same Wi-Fi or hotspot connect automatically. Use this if yours doesn't show up.", Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            Text(diag, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.labelSmall, color = cs.secondary)
            Section("Share files")
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button({ share.launch(arrayOf("*/*")) }, Modifier.weight(1f)) { Icon(Icons.Filled.QrCode2, null); Spacer(Modifier.width(6.dp)); Text("Share files") }
                OutlinedButton({ scan.launch(ScanOptions().setOrientationLocked(false).setBeepEnabled(false).setPrompt("Scan a Network QR code")) }, Modifier.weight(1f)) {
                    Icon(Icons.Filled.QrCodeScanner, null); Spacer(Modifier.width(6.dp)); Text("Scan QR")
                }
            }
            Transfers()
            if (Net.qrShares.isNotEmpty()) Section("Shared with Network")
            Net.qrSets().forEach { set ->
                val first = set.first().getString("fid")
                Panel(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                    Row(Modifier.padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(if (set.size == 1) set[0].getString("name") else "${set.size} files", maxLines = 1, fontWeight = FontWeight.SemiBold)
                            if (set.size > 1) Text(set.joinToString(", ") { it.getString("name") }, maxLines = 1, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                        }
                        IconButton({ qrImg = qr(Net.qrText(first)); qrCount = set.size }) { Icon(Icons.Filled.QrCode2, "Show QR") }
                        IconButton({ Net.stopQrSet(first) }) { Icon(Icons.Filled.Close, "Stop sharing") }
                    }
                }
            }
            Section("History")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton({ save.launch("network-history.json") }, Modifier.weight(1f), contentPadding = PaddingValues(8.dp)) { Icon(Icons.Filled.Save, null); Spacer(Modifier.width(4.dp)); Text("Save") }
                OutlinedButton({ load.launch(arrayOf("*/*")) }, Modifier.weight(1f), contentPadding = PaddingValues(8.dp)) { Icon(Icons.Filled.FolderOpen, null); Spacer(Modifier.width(4.dp)); Text("Load") }
                OutlinedButton({ del = true }, Modifier.weight(1f), contentPadding = PaddingValues(8.dp)) { Icon(Icons.Filled.DeleteOutline, null); Spacer(Modifier.width(4.dp)); Text("Clear") }
            }
            Spacer(Modifier.height(8.dp))
            if (Net.history.isEmpty()) Empty(Icons.Filled.History, "No history", "Your activity on Network will be recorded here.")
        }
        items(Net.sortedHistory().asReversed(), key = { it.getString("id") }) {
            Row(Modifier.fillMaxWidth().padding(vertical = 7.dp)) {
                Text(fmt(it.getLong("t")), Modifier.width(92.dp), style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                Text(it.getString("text"), style = MaterialTheme.typography.bodyMedium)
            }
            HorizontalDivider(color = cs.outlineVariant)
        }
        if (Net.received.isNotEmpty()) item { Section("Received files") }
        items(Net.received.toList()) { FileRow(it) }
    }
    if (logDlg) LogDialog { logDlg = false }
    if (ipDlg) Ask("PC address, e.g. 192.168.1.20", { Net.connectIp(it); Toast.makeText(ctx, "Connecting…", Toast.LENGTH_SHORT).show() }, { ipDlg = false })
    if (rn) Ask("New display name", { Net.rename(it) }, { rn = false })
    if (del) AlertDialog(onDismissRequest = { del = false }, title = { Text("Clear history?") }, text = { Text("This removes your activity history from this phone. Save it first if you want a copy.") },
        confirmButton = { TextButton({ Net.clearHistory(); del = false }) { Text("Clear") } }, dismissButton = { TextButton({ del = false }) { Text("Cancel") } })
    qrImg?.let { img ->
        AlertDialog(onDismissRequest = { qrImg = null }, confirmButton = { TextButton({ qrImg = null }) { Text("Done") } },
            title = { Text(if (qrCount > 1) "Share $qrCount files" else "Share with Network") },
            text = { Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Image(img, "QR code", Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(12.dp)))
                Text("Anyone nearby can scan this from Me → Scan QR to receive ${if (qrCount > 1) "all $qrCount files" else "the file"}. Keep the app open until they have ${if (qrCount > 1) "them" else "it"}.", Modifier.padding(top = 10.dp), style = MaterialTheme.typography.bodySmall)
            } })
    }
}

// ---------------------------------------------------------------- audio rooms
@Composable fun AudioTab(open: (String) -> Unit, back: (() -> Unit)? = null) {
    val v = Net.ver; var dlg by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Header("Media group", "Play audio (or a video's sound) on every device at the same moment", back)
            val rooms = Net.groups.values.filter { it.optString("type") == "audio" }
            if (rooms.isEmpty()) Empty(Icons.Filled.MusicNote, "No media groups yet", "Create one, or wait for one to appear from people nearby.")
            LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 96.dp)) {
                val _lv = Net.ver
                items(rooms, key = { it.getString("id") }) { GroupRow(it, false, open) }
            }
        }
        ExtendedFloatingActionButton(onClick = { dlg = true }, modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
            icon = { Icon(Icons.Filled.Add, null) }, text = { Text("New media group") })
    }
    if (dlg) Ask("Media group name", { Net.createGroup(it, null, "audio") }, { dlg = false })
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
                    Icon(Icons.Filled.Movie, null); Spacer(Modifier.width(8.dp)); Text("Play a video (others hear its audio)")
                }
                Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Switch(here, { here = it }); Spacer(Modifier.width(10.dp)); Text("Also play on this device")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(low, { low = it }); Spacer(Modifier.width(10.dp)); Text("Smaller & faster (mono) for slow connections")
                }
                Text("The first part (10% or 1 MB) is sent to everyone first. When every device has it, a start time at least 15 seconds away is set, and the rest streams in while it plays.",
                    style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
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

@Composable fun GroupSettings(gid: String, back: () -> Unit) {
    rv(); val ctx = LocalContext.current
    var leave by remember { mutableStateOf(false) }; val cs = MaterialTheme.colorScheme
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
        val _lv = Net.ver
        item {
            rv()
            Panel(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Accept incoming files automatically", fontWeight = FontWeight.SemiBold)
                        Text("Off: you choose Accept or Decline for every file shared in this group.", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                    Switch(Net.autoAccept.contains(gid), { Net.setAutoAccept(gid, it) })
                }
            }
            Button({ val msg = Net.shareGroupHistory(gid); Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show() }, Modifier.fillMaxWidth().padding(top = 12.dp)) {
                Icon(Icons.Filled.History, null); Spacer(Modifier.width(8.dp)); Text("Share this group's history")
            }
            Text("Members who accept receive the chat history you have for this group, added to their own.", Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            OutlinedButton({ leave = true }, Modifier.fillMaxWidth().padding(top = 24.dp), colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.error)) {
                Icon(Icons.AutoMirrored.Filled.ExitToApp, null); Spacer(Modifier.width(8.dp)); Text("Leave group")
            }
        }
    }
    if (leave) AlertDialog(onDismissRequest = { leave = false }, title = { Text("Leave this group?") },
        text = { Text("You'll stop receiving its messages and files, and your subgroups here too. You can join again later.") },
        confirmButton = { TextButton({ Net.leaveGroup(gid); leave = false; back() }) { Text("Leave") } }, dismissButton = { TextButton({ leave = false }) { Text("Cancel") } })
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

// ---------------------------------------------------------------- extras
/** The Extras tab: features that don't need a place in the bottom bar. More can be added to the list. */
@Composable fun ExtrasTab(open: (String) -> Unit) {
    val v = Net.ver; val cs = MaterialTheme.colorScheme
    val reach = Mesh.reachable().size
    val entries = listOf(
        Triple("media", "Media group", "Play audio or a video's sound on everyone's device at once") to Icons.Filled.MusicNote,
        Triple("calls", "Calls", if (reach > 0) "$reach ${if (reach == 1) "person" else "people"} you can call right now" else "Talk to anyone connected, even through other people") to Icons.Filled.Call,
        Triple("web", "Share by camera", "Give the app or files to any phone with a QR code") to Icons.Filled.QrCode,
        Triple("updates", "Updates", if (Updates.entries.isEmpty()) "Newer versions from people you connect to" else "${Updates.entries.size} newer version(s) waiting") to Icons.Filled.SystemUpdate,
        Triple("fast", "High speed transfer", "Send big files straight to another phone over Wi-Fi") to Icons.Filled.Bolt,
        Triple("audio", "Audio editor", "Turn a video into an audio file") to Icons.Filled.ContentCut,
        Triple("editor", "Video editor", "Cut, stack, crop and animate videos, pictures and sound") to Icons.Filled.Movie,
        Triple("anim", "Animation", "Draw frame by frame, on its own or over a video") to Icons.Filled.Draw,
        Triple("bg", "Background remover", "For pictures and videos") to Icons.Filled.AutoFixHigh,
        Triple("social", "Video downloader", "Save videos from YouTube, TikTok, Instagram, X, Facebook and more") to Icons.Filled.Download,
        Triple("cast", "Show on a PC", "Play something here and watch it on your computer") to Icons.Filled.Cast,
        Triple("status", "Status saver", "Save WhatsApp and WhatsApp Business statuses") to Icons.Filled.PhotoLibrary,
        Triple("friends", "Friends", "${Net.friends.size} friend${if (Net.friends.size == 1) "" else "s"} · ${Net.friends.keys.count { Net.online(it) }} in range") to Icons.Filled.People)
    Column(Modifier.fillMaxSize()) {
        Header("Extras", "More things you can do with Network")
        LazyColumn(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
            items(entries, key = { it.first.first }) { (t, ic) ->
                val (key, title, sub) = t
                Panel(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                    Row(Modifier.fillMaxWidth().clickable { open(key) }.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(46.dp).clip(CircleShape).background(cs.primaryContainer), contentAlignment = Alignment.Center) { Icon(ic, null, tint = cs.onPrimaryContainer) }
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                            Text(sub, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 2)
                        }
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = cs.onSurfaceVariant)
                    }
                }
            }
        }
    }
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
