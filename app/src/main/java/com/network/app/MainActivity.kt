package com.network.app

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.*
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.platform.LocalLifecycleOwner
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.painterResource
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.*

class MainActivity : ComponentActivity() {
    override fun onCreate(s: Bundle?) {
        super.onCreate(s); Net.init(this)
        setContent { MaterialTheme { Surface(Modifier.fillMaxSize()) { App() } } }
    }
}

fun needed(): Array<String> {
    val l = mutableListOf<String>()
    if (Build.VERSION.SDK_INT >= 31) l += listOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
    l += Manifest.permission.ACCESS_COARSE_LOCATION
    l += Manifest.permission.ACCESS_FINE_LOCATION
    if (Build.VERSION.SDK_INT >= 33) l += listOf(Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.POST_NOTIFICATIONS)
    return l.toTypedArray()
}
fun missing(c: Context) = needed().filter { ContextCompat.checkSelfPermission(c, it) != PackageManager.PERMISSION_GRANTED }
fun locOn(c: Context) = LocationManagerCompat.isLocationEnabled(c.getSystemService(LocationManager::class.java))
fun wifiOn(c: Context) = try { c.applicationContext.getSystemService(android.net.wifi.WifiManager::class.java).isWifiEnabled } catch (_: Exception) { true }
fun startNet(c: Context) {
    if (missing(c).any { it != Manifest.permission.POST_NOTIFICATIONS }) return   // never start half-permitted
    try { c.startForegroundService(Intent(c, NetService::class.java)) } catch (_: Exception) {}
    try { Net.start() } catch (_: Exception) {}
}
fun fmt(t: Long): String = SimpleDateFormat("d MMM HH:mm", Locale.getDefault()).format(Date(t))
fun qr(s: String): ImageBitmap {
    val m = QRCodeWriter().encode(s, BarcodeFormat.QR_CODE, 600, 600)
    val b = Bitmap.createBitmap(600, 600, Bitmap.Config.ARGB_8888)
    for (x in 0 until 600) for (y in 0 until 600) b.setPixel(x, y, if (m[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
    return b.asImageBitmap()
}

@Composable fun App() {
    val ctx = LocalContext.current
    var name by remember { mutableStateOf(Net.myName) }
    val perms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        startNet(ctx)
    }
    LaunchedEffect(name) { if (name.isNotBlank()) perms.launch(needed()) }
    var tab by remember { mutableIntStateOf(0) }
    var group by remember { mutableStateOf<String?>(null) }
    var dm by remember { mutableStateOf<String?>(null) }
    BackHandler(group != null || dm != null) { if (dm != null) dm = null else group = null }
    if (name.isBlank()) { NameScreen { Net.setName(it); name = it }; return }
    val g = group; val d = dm
    Scaffold(bottomBar = {
        if (g == null && d == null) NavigationBar {
            listOf("Groups", "Posts", "Friends", "Inbox", "Me").forEachIndexed { i, t -> NavigationBarItem(selected = tab == i, onClick = { tab = i }, icon = {}, label = { Text(t) }) }
        }
    }) { pad ->
        Column(Modifier.padding(pad).statusBarsPadding()) {
        Banners()
        Box(Modifier.weight(1f)) {
            when {
                d != null -> DmScreen(d)
                g != null -> GroupScreen(g) { group = it }
                tab == 0 -> GroupsTab { group = it }
                tab == 1 -> PostsTab { dm = it }
                tab == 2 -> FriendsTab { dm = it }
                tab == 3 -> InboxTab { dm = it }
                else -> MeTab()
            }
        }
        }
    }
}

@Composable fun Banner(text: String, action: String, onClick: () -> Unit, action2: String? = null, onClick2: () -> Unit = {}) {
    Card(Modifier.fillMaxWidth().padding(8.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
        Column(Modifier.padding(12.dp)) {
            Text(text)
            Row { Button(onClick) { Text(action) }; if (action2 != null) TextButton(onClick2) { Text(action2) } }
        }
    }
}

@Composable fun Banners() {
    val ctx = LocalContext.current
    var bt by remember { mutableStateOf(Net.btOn()) }
    var loc by remember { mutableStateOf(locOn(ctx)) }
    var wifi by remember { mutableStateOf(wifiOn(ctx)) }
    var miss by remember { mutableStateOf(missing(ctx)) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val o = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) { bt = Net.btOn(); loc = locOn(ctx); wifi = wifiOn(ctx); miss = missing(ctx); if (miss.isEmpty()) startNet(ctx) } }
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
        if (miss.isNotEmpty()) Banner("Network needs Bluetooth, nearby-devices and notification permissions to find people.", "Grant", { req.launch(needed()) },
            "App settings") { ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ctx.packageName))) }
        if (!bt) Banner("Bluetooth is off. Network needs it to find people nearby.", "Turn on", { enable.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) })
        if (!wifi) Banner("Wi-Fi is off. Nearby connections need Wi-Fi switched on (no internet needed).", "Open Wi-Fi settings", { ctx.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) })
        if (!loc) Banner("Location is off. Android needs it on to find nearby devices.", "Open settings", { ctx.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) })
    }
}

@Composable fun NameScreen(ok: (String) -> Unit) {
    var t by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
        Image(painterResource(R.drawable.ic_logo), null, Modifier.size(96.dp).padding(bottom = 12.dp))
        Text("Welcome to Network", style = MaterialTheme.typography.headlineMedium)
        Text("Pick a display name that nearby people will see.")
        OutlinedTextField(t, { t = it }, Modifier.fillMaxWidth().padding(vertical = 12.dp), singleLine = true)
        Button({ if (t.isNotBlank()) ok(t.trim()) }) { Text("Continue") }
    }
}

@Composable fun Ask(title: String, onOk: (String) -> Unit, onDismiss: () -> Unit) {
    var t by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = { OutlinedTextField(t, { t = it }) },
        confirmButton = { TextButton({ if (t.isNotBlank()) onOk(t.trim()); onDismiss() }) { Text("OK") } },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } })
}

@Composable fun InputBar(hint: String, send: (String) -> Unit) {
    var t by remember { mutableStateOf("") }
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(t, { t = it }, Modifier.weight(1f), placeholder = { Text(hint) })
        Spacer(Modifier.width(8.dp))
        Button({ if (t.isNotBlank()) { send(t.trim()); t = "" } }) { Text("Send") }
    }
}

@Composable fun ChatList(list: List<JSONObject>, modifier: Modifier) {
    LazyColumn(modifier) {
        items(list, key = { it.getString("id") }) { m ->
            val mine = m.getString("from") == Net.myId
            Column(Modifier.padding(vertical = 4.dp).fillMaxWidth(), horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
                Text((if (mine) "You" else m.getString("fromName")) + " · " + fmt(m.getLong("t")) +
                    (if (mine && m.has("sent") && !m.getBoolean("sent")) " · scheduled" else ""), style = MaterialTheme.typography.labelSmall)
                Text(m.getString("text"))
            }
        }
    }
}

@Composable fun GroupRow(g: JSONObject, sub: Boolean, open: (String) -> Unit) {
    val id = g.getString("id"); val j = id in Net.joined
    val by = g.getJSONObject("members").optString(g.getString("by"), "?")
    Row(Modifier.fillMaxWidth().padding(start = if (sub) 24.dp else 0.dp, top = 6.dp).clickable(enabled = j) { open(id) }, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text((if (sub) "↳ " else "") + g.getString("name"), fontWeight = FontWeight.Bold)
            Text("${g.getJSONObject("members").length()} members · broadcast by $by", style = MaterialTheme.typography.bodySmall)
        }
        if (j) TextButton({ open(id) }) { Text("Open") } else Button({ Net.join(id) }) { Text("Join") }
    }
}

@Composable fun GroupsTab(open: (String) -> Unit) {
    val v = Net.ver; var dlg by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(R.drawable.ic_logo), null, Modifier.size(40.dp)); Spacer(Modifier.width(10.dp))
            Text("Network", style = MaterialTheme.typography.headlineMedium)
        }
        Text("${Net.seen.size} seen · ${Net.peers.size} connected · ${Net.status}", style = MaterialTheme.typography.bodySmall)
        Button({ dlg = true }, Modifier.padding(vertical = 8.dp)) { Text("Create group") }
        val tops = Net.groups.values.filter { it.getString("parent").isEmpty() }
        LazyColumn {
            tops.forEach { g ->
                item(g.getString("id")) { GroupRow(g, false, open) }
                Net.groups.values.filter { it.getString("parent") == g.getString("id") }.forEach { s -> item(s.getString("id")) { GroupRow(s, true, open) } }
            }
        }
    }
    if (dlg) Ask("Group name", { Net.createGroup(it, null) }, { dlg = false })
}

@Composable fun GroupScreen(gid: String, open: (String) -> Unit) {
    val v = Net.ver; var t by remember { mutableIntStateOf(0) }; var dlg by remember { mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) Net.shareToGroup(gid, u) }
    val g = Net.groups[gid] ?: return
    val isSub = g.getString("parent").isNotEmpty()
    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Text(g.getString("name"), style = MaterialTheme.typography.headlineSmall)
        TabRow(t) { listOf("Chat", "Files", "Members").forEachIndexed { i, s -> Tab(t == i, { t = i }) { Text(s, Modifier.padding(12.dp)) } } }
        when (t) {
            0 -> { ChatList(Net.groupThread(gid), Modifier.weight(1f)); InputBar("Message the group") { Net.sendGroupMsg(gid, it) } }
            1 -> {
                Button({ pick.launch(arrayOf("*/*")) }, Modifier.padding(vertical = 8.dp)) { Text("Share a file with this group") }
                LazyColumn { items(Net.received.filter { it.optString("g") == gid }) { Text("${it.getString("name").substringAfter('_')} · from ${it.getString("from")}\n${it.getString("path")}", Modifier.padding(vertical = 4.dp)) } }
            }
            else -> LazyColumn {
                items(Net.members(gid).entries.toList()) { (id, n) ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("$n ${if (Net.near(id)) "● nearby" else "○ away"}", Modifier.weight(1f))
                        if (id != Net.myId && !Net.friends.containsKey(id)) TextButton({ Net.addFriend(id, n) }) { Text("Add friend") }
                        if (id != Net.myId && Net.near(id)) TextButton({ Net.shareHistory(id) }) { Text("Share history") }
                    }
                }
                if (!isSub) {
                    item { Button({ dlg = true }, Modifier.padding(top = 12.dp)) { Text("Create subgroup") } }
                    items(Net.groups.values.filter { it.getString("parent") == gid }.toList()) { GroupRow(it, true, open) }
                }
            }
        }
    }
    if (dlg) Ask("Subgroup name", { Net.createGroup(it, gid) }, { dlg = false })
}

@Composable fun PostsTab(dm: (String) -> Unit) {
    val v = Net.ver; var cf by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Text("Public posts", style = MaterialTheme.typography.headlineMedium)
        InputBar("Write a public post") { Net.post(it) }
        LazyColumn {
            items(Net.posts.values.sortedByDescending { it.getLong("t") }, key = { it.getString("id") }) { p ->
                val by = p.getString("by"); val near = Net.near(by)
                Card(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                    Column(Modifier.padding(12.dp)) {
                        Text("${p.getString("byName")} · ${fmt(p.getLong("t"))} · ${if (near) "● nearby" else "○ not nearby"}", style = MaterialTheme.typography.labelMedium)
                        Text(p.getString("text"), Modifier.padding(vertical = 6.dp))
                        p.getJSONArray("comments").objs().forEach { Text("💬 ${it.getString("name")}: ${it.getString("text")}", style = MaterialTheme.typography.bodySmall) }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton({ Net.toggleLike(p.getString("id")) }) { Text((if (Net.liked(p)) "♥ " else "♡ ") + Net.likeCount(p)) }
                            if (Net.likeCount(p) > 0) Text(Net.likers(p), style = MaterialTheme.typography.bodySmall)
                        }
                        if (by != Net.myId) Row {
                            if (near) TextButton({ cf = p.getString("id") }) { Text("Comment") }
                            TextButton({ dm(by) }) { Text(if (near) "Message" else "Schedule message") }
                            if (!Net.friends.containsKey(by)) TextButton({ Net.addFriend(by, p.getString("byName")) }) { Text("Add friend") }
                        }
                    }
                }
            }
        }
    }
    cf?.let { id -> Ask("Comment", { Net.comment(id, it) }, { cf = null }) }
}

@Composable fun FriendsTab(open: (String) -> Unit) {
    val v = Net.ver
    val nearby = Net.peers.values.map { it.substringBefore('|') to it.substringAfter('|') }.filter { !Net.friends.containsKey(it.first) }
    LazyColumn(Modifier.fillMaxSize().padding(12.dp)) {
        item { Text("Friends", style = MaterialTheme.typography.headlineMedium) }
        if (Net.friends.isEmpty()) item { Text("No friends yet. Add someone from the list below, a group, or a post.") }
        items(Net.friends.entries.toList()) { (id, n) ->
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("$n ${if (Net.near(id)) "● in range" else "○ away"}", Modifier.weight(1f), fontWeight = FontWeight.Bold)
                TextButton({ open(id) }) { Text("Message") }
                TextButton({ Net.removeFriend(id) }) { Text("Remove") }
            }
        }
        item { Text("Nearby people", Modifier.padding(top = 16.dp), fontWeight = FontWeight.Bold) }
        items(nearby) { (id, n) ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(n, Modifier.weight(1f)); Button({ Net.addFriend(id, n) }) { Text("Add friend") }
            }
        }
    }
}

@Composable fun InboxTab(open: (String) -> Unit) {
    val v = Net.ver
    LazyColumn(Modifier.fillMaxSize().padding(12.dp)) {
        item { Text("Inbox", style = MaterialTheme.typography.headlineMedium) }
        items(Net.incoming.toList()) { h ->
            Card(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                Column(Modifier.padding(12.dp)) {
                    Text("${h.getString("from")} shared their history (${h.getJSONArray("entries").length()} entries)")
                    Row { TextButton({ Net.acceptHistory(h.getString("id")) }) { Text("Accept") }; TextButton({ Net.rejectHistory(h.getString("id")) }) { Text("Reject") } }
                }
            }
        }
        items(Net.knownUsers().entries.toList()) { (id, n) ->
            val last = Net.dmThread(id).lastOrNull()
            Column(Modifier.fillMaxWidth().clickable { open(id) }.padding(vertical = 8.dp)) {
                Text("$n ${if (Net.near(id)) "● nearby" else "○ away"}", fontWeight = FontWeight.Bold)
                if (last != null) Text(last.getString("text"), maxLines = 1, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable fun DmScreen(uid: String) {
    val v = Net.ver; val near = Net.near(uid)
    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Text("${Net.knownUsers()[uid] ?: "Unknown"} ${if (near) "● nearby" else "○ away"}", style = MaterialTheme.typography.headlineSmall)
        ChatList(Net.dmThread(uid), Modifier.weight(1f))
        InputBar(if (near) "Private message" else "Schedule message (delivered when in range)") { Net.sendDm(uid, it) }
    }
}

@Composable fun MeTab() {
    val v = Net.ver; val ctx = LocalContext.current; var qrImg by remember { mutableStateOf<ImageBitmap?>(null) }; var rn by remember { mutableStateOf(false) }
    val share = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) qrImg = qr(Net.shareWithNetwork(u)) }
    val scan = rememberLauncherForActivityResult(ScanContract()) { r -> r.contents?.let { Toast.makeText(ctx, Net.collect(it), Toast.LENGTH_LONG).show() } }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { u ->
        u?.let { ctx.contentResolver.openOutputStream(it)?.use { o -> o.write(Net.historyJson().toByteArray()) } } }
    val load = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        u?.let { try { Net.loadHistory(ctx.contentResolver.openInputStream(it)!!.bufferedReader().readText()) } catch (_: Exception) { Toast.makeText(ctx, "Invalid history file", Toast.LENGTH_SHORT).show() } } }
    LazyColumn(Modifier.fillMaxSize().padding(12.dp)) {
        item {
            Text(Net.myName, style = MaterialTheme.typography.headlineMedium)
            TextButton({ rn = true }) { Text("Change name") }
            Text("Share files", fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 12.dp))
            Row {
                Button({ share.launch(arrayOf("*/*")) }) { Text("Share with Network") }; Spacer(Modifier.width(8.dp))
                OutlinedButton({ scan.launch(ScanOptions().setOrientationLocked(false).setBeepEnabled(false).setPrompt("Scan a Network QR code")) }) { Text("Scan QR") }
            }
            Text("History", fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 16.dp))
            Row {
                TextButton({ save.launch("network-history.json") }) { Text("Save") }
                TextButton({ load.launch(arrayOf("*/*")) }) { Text("Load") }
                TextButton({ Net.clearHistory() }) { Text("Delete") }
            }
        }
        items(Net.sortedHistory(), key = { it.getString("id") }) { Text("${fmt(it.getLong("t"))}  ${it.getString("text")}", Modifier.padding(vertical = 2.dp)) }
        item { Text("Received files", fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 16.dp)) }
        items(Net.received.toList()) { Text("${it.getString("name").substringAfter('_')}\n${it.getString("path")}", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 4.dp)) }
    }
    if (rn) Ask("New display name", { Net.rename(it) }, { rn = false })
    qrImg?.let { img ->
        AlertDialog(onDismissRequest = { qrImg = null }, confirmButton = { TextButton({ qrImg = null }) { Text("Done") } },
            title = { Text("Anyone on Network can scan this") },
            text = { Image(img, "QR code", Modifier.fillMaxWidth().aspectRatio(1f)) })
    }
}
