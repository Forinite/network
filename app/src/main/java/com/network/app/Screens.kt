package com.network.app

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.platform.LocalLifecycleOwner
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.Locale

/** One open screen on top of the four tabs. */
data class Dest(val kind: String, val arg: String = "")

/** Which messages have been seen, for the unread counters. */
object Reads {
    private val p get() = Net.app.getSharedPreferences("reads", Context.MODE_PRIVATE)
    private fun start(): Long = p.getLong("start", 0L).let { if (it != 0L) it else System.currentTimeMillis().also { n -> p.edit().putLong("start", n).apply() } }
    fun last(key: String) = p.getLong(key, start())
    fun mark(key: String) { p.edit().putLong(key, System.currentTimeMillis()).apply() }
    fun unread(key: String, list: List<JSONObject>): Int {
        val seen = last(key)
        return list.count { it.optString("type") != "hist" && it.optString("from") != Net.myId && it.optLong("t") > seen }
    }
    fun total(): Int =
        Net.groups.values.filter { it.getString("id") in Net.joined && it.optString("type") != "audio" }.sumOf { unread("g:" + it.getString("id"), Net.groupThread(it.getString("id"))) } +
            Net.knownUsers().keys.sumOf { unread("d:$it", Net.dmThread(it)) }
}

/** Sends files to one person the best way available: fast Wi-Fi when possible, otherwise over the link already in use. */
fun sendToPerson(ctx: Context, uid: String, uris: List<Uri>) {
    if (!Net.online(uid)) { Toast.makeText(ctx, "They're away right now", Toast.LENGTH_SHORT).show(); return }
    HighSpeed.send(uid, uris, true, if (Net.near(uid)) ({ Net.sendDmFiles(uid, uris) { } }) else null)
    Toast.makeText(ctx, "Waiting for them to accept", Toast.LENGTH_SHORT).show()
}

// ---------------------------------------------------------------- app shell
@Composable fun App() {
    val ctx = LocalContext.current
    var name by remember { mutableStateOf(Net.myName) }
    val perms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { startNet(ctx) }
    LaunchedEffect(name) { if (name.isNotBlank()) perms.launch(needed()) }
    var tab by remember { mutableIntStateOf(0) }
    var stack by remember { mutableStateOf(listOf<Dest>()) }
    BackHandler(stack.isNotEmpty()) { stack = stack.dropLast(1) }
    BackHandler(stack.isEmpty() && tab != 0) { tab = 0 }
    if (name.isBlank()) { NameScreen { Net.setName(it); name = it }; return }
    LaunchedEffect(Incoming.goGroup) { Incoming.goGroup?.let { stack = listOf(Dest("group", it)); Incoming.goGroup = null } }
    Incoming.share?.let { sh -> ShareScreen(sh, { d -> stack = listOf(d); Incoming.share = null }) { Incoming.share = null }; return }
    Incoming.open?.let { op -> OpenAudioScreen(op, { stack = listOf(Dest("group", it)); Incoming.open = null }) { Incoming.open = null }; return }
    val v = Net.ver
    HighSpeedPrompt()
    if (Mesh.call == null) UpdatePrompt()
    Mesh.call?.let { CallOverlay(it); return }          // a call takes the whole screen while it rings / runs
    val top = stack.lastOrNull()
    val push = { d: Dest -> stack = stack + d }
    val pop = { stack = stack.dropLast(1) }
    Scaffold(containerColor = MaterialTheme.colorScheme.background, bottomBar = { if (top == null) NavBar(tab) { tab = it } }) { pad ->
        Column(Modifier.padding(pad).consumeWindowInsets(pad)) {
            if (top == null) Banners()
            Box(Modifier.weight(1f)) {
                if (top == null) when (tab) {
                    0 -> ChatsTab(push)
                    1 -> PostsTab { push(Dest("dm", it)) }
                    2 -> CallsTab()
                    else -> MoreTab(push)
                } else when (top.kind) {
                    "dm" -> DmScreen(top.arg, pop)
                    "group" -> if (Net.groups[top.arg]?.optString("type") == "audio") AudioRoom(top.arg, pop) else GroupChat(top.arg, pop, push)
                    "groupinfo" -> GroupInfo(top.arg, { stack = stack.dropLast(2) }, pop, push)
                    "people" -> PeopleScreen(pop, push)
                    "files" -> FilesScreen(pop)
                    "settings" -> SettingsScreen(pop, push)
                    "history" -> HistoryScreen(pop)
                    "media" -> MediaGroups(pop, push)
                    "web" -> WebShareScreen(pop)
                    "qr" -> QrShareScreen(pop)
                    "updates" -> UpdatesScreen(pop)
                    "audioed" -> AudioEditorScreen(pop)
                    "videoed" -> VideoEditorScreen(pop)
                    else -> {}
                }
            }
        }
    }
}

@Composable private fun NavBar(tab: Int, set: (Int) -> Unit) {
    rv(); val cs = MaterialTheme.colorScheme
    val unread = Reads.total(); val updates = Updates.entries.size
    NavigationBar(containerColor = cs.background, tonalElevation = 0.dp) {
        listOf(Triple("Chats", Icons.Filled.Chat, unread), Triple("Posts", Icons.AutoMirrored.Filled.Article, 0), Triple("Calls", Icons.Filled.Call, 0), Triple("More", Icons.Filled.MoreHoriz, updates))
            .forEachIndexed { i, (label, icon, badge) ->
                NavigationBarItem(selected = tab == i, onClick = { set(i) }, label = { Text(label) }, icon = {
                    if (badge > 0) BadgedBox(badge = { Badge(containerColor = cs.primary, contentColor = cs.onPrimary) { if (i == 0) Text("$badge") } }) { Icon(icon, label) } else Icon(icon, label)
                })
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
        val o = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) { bt = Net.btOn(); loc = locOn(ctx); wifi = wifiOn(ctx); if (rootOk()) Net.exportPending(); miss = missing(ctx); startNet(ctx); Net.kick() } }
        owner.lifecycle.addObserver(o); onDispose { owner.lifecycle.removeObserver(o) }
    }
    DisposableEffect(Unit) {
        val r = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { bt = Net.btOn() } }
        ContextCompat.registerReceiver(ctx, r, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { ctx.unregisterReceiver(r) }
    }
    val enable = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { bt = Net.btOn() }
    val req = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { miss = missing(ctx); startNet(ctx) }
    // one prompt at a time, the most important first
    val b: Triple<String, String, () -> Unit>? = when {
        miss.isNotEmpty() -> Triple<String, String, () -> Unit>("Allow permissions to find people nearby", "Allow", { req.launch(needed()) })
        !loc -> Triple<String, String, () -> Unit>("Turn on Location to find people nearby", "Turn on", { ctx.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) })
        !bt && !wifi -> Triple<String, String, () -> Unit>("Turn on Wi-Fi or Bluetooth to connect", "Wi-Fi", { ctx.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) })
        !wifi -> Triple<String, String, () -> Unit>("Wi-Fi is off", "Turn on", { ctx.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) })
        !bt -> Triple<String, String, () -> Unit>("Bluetooth is off", "Turn on", { enable.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) })
        else -> null
    }
    if (b != null) Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.secondaryContainer) {
        Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(b.first, Modifier.weight(1f).padding(vertical = 10.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
            TextButton(b.third) { Text(b.second, fontWeight = FontWeight.Bold) }
        }
    }
}

@Composable fun NameScreen(ok: (String) -> Unit) {
    var t by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Image(painterResource(R.drawable.ic_logo), null, Modifier.size(96.dp))
        Spacer(Modifier.height(16.dp))
        Text("Network", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(36.dp))
        OutlinedTextField(t, { t = it }, Modifier.fillMaxWidth(), label = { Text("Your name") }, singleLine = true, shape = RoundedCornerShape(14.dp))
        Spacer(Modifier.height(20.dp))
        Button({ if (t.isNotBlank()) ok(t.trim()) }, Modifier.fillMaxWidth().height(52.dp), enabled = t.isNotBlank(), shape = CircleShape) { Text("Continue") }
    }
}

// ---------------------------------------------------------------- chats
private class ChatItem(val kind: String, val id: String, val title: String, val last: String, val t: Long, val unread: Int, val online: Boolean?)

private fun lastLine(m: JSONObject?, group: Boolean): String {
    m ?: return ""
    if (m.optString("type") == "hist") return "Chat history shared"
    val t = m.optString("text"); val mine = m.optString("from") == Net.myId
    return if (mine) "You: $t" else if (group) m.optString("fromName") + ": " + t else t
}

@Composable fun ConnectedPill(onClick: () -> Unit) {
    rv(); val n = Mesh.reachable().size; val cs = MaterialTheme.colorScheme
    Surface(onClick = onClick, shape = CircleShape, color = if (n > 0) cs.secondaryContainer else cs.surfaceVariant) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(if (n > 0) OnlineGreen else cs.outline)); Spacer(Modifier.width(7.dp))
            Text(if (n == 0) "No one connected" else "$n connected", style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable fun ChatsTab(open: (Dest) -> Unit) {
    val v = Net.ver; val cs = MaterialTheme.colorScheme
    val chats = ArrayList<ChatItem>()
    Net.groups.values.filter { it.getString("id") in Net.joined && it.optString("type") != "audio" }.forEach { g ->
        val gid = g.getString("id"); val th = Net.groupThread(gid); val last = th.lastOrNull()
        val parent = g.optString("parent")
        val title = (if (parent.isNotEmpty()) (Net.groups[parent]?.optString("name") ?: "") + " › " else "") + g.getString("name")
        chats += ChatItem("group", gid, title, lastLine(last, true), last?.optLong("t") ?: 0L, Reads.unread("g:$gid", th), null)
    }
    Net.knownUsers().forEach { (id, n) ->
        val th = Net.dmThread(id)
        if (th.isNotEmpty()) chats += ChatItem("dm", id, n, lastLine(th.last(), false), th.last().getLong("t"), Reads.unread("d:$id", th), Net.online(id))
    }
    chats.sortByDescending { it.t }
    val nearby = Net.groups.values.filter { it.getString("id") !in Net.joined && it.optString("type") != "audio" }
    val active = Net.xfers.values.filter { it.optString("state") == "active" }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(contentPadding = PaddingValues(bottom = 96.dp)) {
            item {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 14.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Network", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = cs.primary, modifier = Modifier.weight(1f))
                    ConnectedPill { open(Dest("people")) }
                }
                if (active.isNotEmpty()) Surface(onClick = { open(Dest("files")) }, Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), shape = RoundedCornerShape(14.dp), color = cs.surfaceVariant) {
                    Column(Modifier.padding(12.dp)) {
                        Text(if (active.size == 1) "1 transfer in progress" else "${active.size} transfers in progress", style = MaterialTheme.typography.bodyMedium)
                        LinearProgressIndicator(progress = { active.sumOf { it.optInt("pct") } / (100f * active.size) }, Modifier.fillMaxWidth().padding(top = 8.dp))
                    }
                }
            }
            items(Net.incoming.toList()) { h ->
                Panel(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                    Column(Modifier.padding(14.dp)) {
                        Text("${h.getString("from")} shared their history", fontWeight = FontWeight.SemiBold)
                        Row(Modifier.padding(top = 6.dp)) {
                            Button({ Net.acceptHistory(h.getString("id")) }) { Text("Accept") }; Spacer(Modifier.width(8.dp))
                            OutlinedButton({ Net.rejectHistory(h.getString("id")) }) { Text("Reject") }
                        }
                    }
                }
            }
            if (nearby.isNotEmpty()) {
                item { Section("Groups nearby") }
                items(nearby, key = { "n" + it.getString("id") }) { g ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Avatar(g.getString("name"), 44.dp); Spacer(Modifier.width(14.dp))
                        Text(g.getString("name"), Modifier.weight(1f), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        FilledTonalButton({ Net.join(g.getString("id")) }) { Text("Join") }
                    }
                }
                if (chats.isNotEmpty()) item { Section("Chats") }
            }
            if (chats.isEmpty() && nearby.isEmpty()) item { Empty(Icons.Filled.Chat, "No chats yet") }
            items(chats, key = { it.kind + ":" + it.id }) { c ->
                rv()
                Row(Modifier.fillMaxWidth().clickable { open(Dest(if (c.kind == "dm") "dm" else "group", c.id)) }.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Avatar(c.title, 54.dp, c.online); Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(c.title, style = MaterialTheme.typography.titleMedium, fontWeight = if (c.unread > 0) FontWeight.Bold else FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(c.last.ifEmpty { "No messages yet" }, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Spacer(Modifier.width(8.dp))
                    Column(horizontalAlignment = Alignment.End) {
                        if (c.t > 0) Text(chatTime(c.t), style = MaterialTheme.typography.labelSmall, color = if (c.unread > 0) cs.primary else cs.onSurfaceVariant)
                        if (c.unread > 0) Badge(Modifier.padding(top = 4.dp), containerColor = cs.primary, contentColor = cs.onPrimary) { Text("${c.unread}") }
                    }
                }
            }
        }
        FloatingActionButton({ open(Dest("people")) }, Modifier.align(Alignment.BottomEnd).padding(16.dp), containerColor = cs.primary, contentColor = cs.onPrimary) { Icon(Icons.Filled.AddComment, "New chat") }
    }
}

@Composable private fun PersonItem(id: String, name: String, open: (Dest) -> Unit) {
    rv(); val friend = Net.friends.containsKey(id)
    Row(Modifier.fillMaxWidth().clickable { open(Dest("dm", id)) }.padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Avatar(name, 48.dp, Net.online(id)); Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(Net.where(id), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        CallButton(id, name)
        IconButton({ if (friend) Net.removeFriend(id) else Net.addFriend(id, name) }) {
            Icon(if (friend) Icons.Filled.Star else Icons.Filled.StarBorder, if (friend) "Remove from friends" else "Add to friends", tint = if (friend) Color(0xFFF5B301) else MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable fun PeopleScreen(back: () -> Unit, open: (Dest) -> Unit) {
    val v = Net.ver; var dlg by remember { mutableStateOf(false) }
    val reach = Mesh.reachable()
    val friends = Net.friends.entries.toList()
    val connected = reach.entries.filter { !Net.friends.containsKey(it.key) }
    val others = Net.knownUsers().entries.filter { !Net.friends.containsKey(it.key) && !reach.containsKey(it.key) }
    Column(Modifier.fillMaxSize()) {
        Header("People", "${reach.size} connected", back)
        LazyColumn {
            item {
                Row(Modifier.fillMaxWidth().clickable { dlg = true }.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(48.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary), contentAlignment = Alignment.Center) { Icon(Icons.Filled.Groups, null, tint = MaterialTheme.colorScheme.onPrimary) }
                    Spacer(Modifier.width(14.dp)); Text("New group", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                }
            }
            if (friends.isNotEmpty()) { item { Section("Friends") }; items(friends, key = { "f" + it.key }) { PersonItem(it.key, it.value, open) } }
            if (connected.isNotEmpty()) { item { Section("Connected") }; items(connected, key = { "c" + it.key }) { PersonItem(it.key, it.value.first, open) } }
            if (others.isNotEmpty()) { item { Section("Other people") }; items(others, key = { "o" + it.key }) { PersonItem(it.key, it.value, open) } }
            if (friends.isEmpty() && connected.isEmpty() && others.isEmpty()) item { Empty(Icons.Filled.People, "No one here yet") }
        }
    }
    if (dlg) Ask("Group name", { Net.createGroup(it, null); back() }, { dlg = false })
}

@Composable private fun ChatTop(title: String, sub: String, online: Boolean?, back: () -> Unit, onClick: (() -> Unit)? = null, trailing: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
        Row(Modifier.weight(1f).then(if (onClick != null) Modifier.clickable { onClick() } else Modifier).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Avatar(title, 40.dp, online); Spacer(Modifier.width(12.dp))
            Column {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
        }
        trailing()
    }
}

@Composable fun DmScreen(uid: String, back: () -> Unit) {
    val v = Net.ver; val online = Net.online(uid); val name = Net.knownUsers()[uid] ?: "Unknown"
    val thread = Net.dmThread(uid); val ctx = LocalContext.current
    LaunchedEffect(thread.size) { Reads.mark("d:$uid") }
    DisposableEffect(Unit) { onDispose { Reads.mark("d:$uid") } }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { us -> if (us.isNotEmpty()) sendToPerson(ctx, uid, us) }
    Column(Modifier.fillMaxSize()) {
        ChatTop(name, Net.where(uid), online, back) { CallButton(uid, name) }
        ChatList(thread, Modifier.weight(1f), false)
        Net.pendingOffers.values.filter { it.optString("kind") == "dm" && it.optString("by") == uid }.toList().forEach { OfferRow(it) }
        if (Net.xfers.values.any { it.optString("state") == "active" }) Column(Modifier.background(chatBackground()).padding(horizontal = 12.dp).heightIn(max = 160.dp).verticalScroll(rememberScrollState())) { Transfers() }
        InputBar(if (online) "Message" else "Message (sent when they're back)", { IconButton({ pick.launch(arrayOf("*/*")) }) { Icon(Icons.Filled.AttachFile, "Send a file") } }) { Net.sendDm(uid, it) }
    }
}

@Composable fun GroupChat(gid: String, back: () -> Unit, open: (Dest) -> Unit) {
    val v = Net.ver; val ctx = LocalContext.current
    val g = Net.groups[gid] ?: return
    val thread = Net.groupThread(gid); val mem = Net.members(gid)
    LaunchedEffect(thread.size) { Reads.mark("g:$gid") }
    DisposableEffect(Unit) { onDispose { Reads.mark("g:$gid") } }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { us -> us.forEach { Net.shareToGroup(gid, it) { m -> if (m.isNotEmpty()) Toast.makeText(ctx, m, Toast.LENGTH_LONG).show() } } }
    Column(Modifier.fillMaxSize()) {
        ChatTop(g.getString("name"), "${mem.size} members · ${mem.keys.count { it != Net.myId && Net.online(it) }} connected", null, back, { open(Dest("groupinfo", gid)) })
        ChatList(thread, Modifier.weight(1f), true)
        Net.pendingOffers.values.filter { it.optString("g") == gid }.toList().forEach { OfferRow(it) }
        if (gid in Net.joined) InputBar("Message", { IconButton({ pick.launch(arrayOf("*/*")) }) { Icon(Icons.Filled.AttachFile, "Share a file") } }) { Net.sendGroupMsg(gid, it) }
        else Button({ Net.join(gid) }, Modifier.fillMaxWidth().padding(12.dp)) { Text("Join group") }
    }
}

@Composable fun GroupInfo(gid: String, closeAll: () -> Unit, back: () -> Unit, open: (Dest) -> Unit) {
    val v = Net.ver; val cs = MaterialTheme.colorScheme; val ctx = LocalContext.current
    var sub by remember { mutableStateOf(false) }; var leave by remember { mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { us -> us.forEach { Net.shareToGroup(gid, it) { m -> if (m.isNotEmpty()) Toast.makeText(ctx, m, Toast.LENGTH_LONG).show() } } }
    val g = Net.groups[gid] ?: return
    val mem = Net.members(gid); val isSub = g.optString("parent").isNotEmpty()
    val files = Net.gfiles.filter { it.getString("g") == gid }
    Column(Modifier.fillMaxSize()) {
        Header("Group info", null, back)
        LazyColumn {
            item {
                Column(Modifier.fillMaxWidth().padding(vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Avatar(g.getString("name"), 96.dp)
                    Text(g.getString("name"), Modifier.padding(top = 12.dp), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                    Text("${mem.size} members", style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                }
            }
            item { Section("Members") }
            items(mem.entries.toList(), key = { "m" + it.key }) { (id, n) ->
                rv()
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, top = 6.dp, bottom = 6.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Avatar(n, 44.dp, Net.online(id)); Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(if (id == Net.myId) "$n (you)" else n, fontWeight = FontWeight.SemiBold)
                        Text(Net.where(id), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                    if (id != Net.myId && !Net.friends.containsKey(id)) IconButton({ Net.addFriend(id, n) }) { Icon(Icons.Filled.StarBorder, "Add to friends") }
                    if (id != Net.myId && Net.near(id)) IconButton({ Net.shareHistory(id) }) { Icon(Icons.Filled.History, "Share my history") }
                }
            }
            item { Section("Files") }
            item { ListRow(Icons.Filled.AttachFile, "Share a file", onClick = { pick.launch(arrayOf("*/*")) }) }
            items(Net.pendingOffers.values.filter { it.optString("g") == gid }.toList()) { OfferRow(it) }
            items(files) { FileRow(it) }
            if (!isSub) {
                item { Section("Subgroups") }
                item { ListRow(Icons.Filled.Add, "New subgroup", onClick = { sub = true }) }
                items(Net.groups.values.filter { it.optString("parent") == gid }.toList(), key = { "s" + it.getString("id") }) { s ->
                    Row(Modifier.fillMaxWidth().clickable { open(Dest("group", s.getString("id"))) }.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Avatar(s.getString("name"), 40.dp); Spacer(Modifier.width(14.dp)); Text(s.getString("name"), fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            item { Section("Settings") }
            item { ListRow(Icons.Filled.DownloadDone, "Accept files automatically", null, onClick = { Net.setAutoAccept(gid, !Net.autoAccept.contains(gid)) }) { Switch(Net.autoAccept.contains(gid), { Net.setAutoAccept(gid, it) }) } }
            item { ListRow(Icons.Filled.History, "Share this group's history", onClick = { Toast.makeText(ctx, Net.shareGroupHistory(gid), Toast.LENGTH_LONG).show() }) }
            item { ListRow(Icons.AutoMirrored.Filled.ExitToApp, "Leave group", danger = true, onClick = { leave = true }) }
        }
    }
    if (sub) Ask("Subgroup name", { Net.createGroup(it, gid) }, { sub = false })
    if (leave) AlertDialog(onDismissRequest = { leave = false }, title = { Text("Leave this group?") },
        confirmButton = { TextButton({ Net.leaveGroup(gid); leave = false; closeAll() }) { Text("Leave") } }, dismissButton = { TextButton({ leave = false }) { Text("Cancel") } })
}

// ---------------------------------------------------------------- messages
fun chatTime(t: Long): String = when (ChronoUnit.DAYS.between(java.time.Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault()).toLocalDate(), LocalDate.now())) {
    0L -> SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(t)); 1L -> "Yesterday"; else -> SimpleDateFormat("d/M/yy", Locale.getDefault()).format(Date(t))
}
private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
private fun dayOf(t: Long): LocalDate = java.time.Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault()).toLocalDate()
private fun dayLabel(d: LocalDate): String = when (ChronoUnit.DAYS.between(d, LocalDate.now())) {
    0L -> "Today"; 1L -> "Yesterday"; else -> SimpleDateFormat("d MMM yyyy", Locale.getDefault()).format(Date(d.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()))
}

@Composable fun InputBar(hint: String, attach: (@Composable () -> Unit)? = null, send: (String) -> Unit) {
    var t by remember { mutableStateOf("") }; val cs = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().background(chatBackground()).imePadding().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.Bottom) {
        Surface(Modifier.weight(1f), shape = RoundedCornerShape(26.dp), color = incomingBubble()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                attach?.invoke()
                TextField(t, { t = it }, Modifier.weight(1f), placeholder = { Text(hint, maxLines = 1) }, maxLines = 5,
                    colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent, disabledContainerColor = Color.Transparent,
                        focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent, disabledIndicatorColor = Color.Transparent))
            }
        }
        Spacer(Modifier.width(8.dp))
        FilledIconButton({ if (t.isNotBlank()) { send(t.trim()); t = "" } }, Modifier.size(50.dp), enabled = t.isNotBlank(),
            colors = IconButtonDefaults.filledIconButtonColors(containerColor = cs.primary, contentColor = cs.onPrimary, disabledContainerColor = cs.primary.copy(alpha = 0.45f), disabledContentColor = cs.onPrimary)) {
            Icon(Icons.AutoMirrored.Filled.Send, "Send")
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable fun ChatList(list: List<JSONObject>, modifier: Modifier, showName: Boolean) {
    val st = rememberLazyListState(); val cs = MaterialTheme.colorScheme
    LaunchedEffect(list.size) { if (list.isNotEmpty()) st.scrollToItem(list.size - 1) }
    val clip = LocalClipboardManager.current; val ctx = LocalContext.current
    var forward by remember { mutableStateOf<String?>(null) }
    forward?.let { t -> ForwardDialog(t) { forward = null } }
    Box(modifier.fillMaxWidth().background(chatBackground())) {
        if (list.isEmpty()) { Text("No messages yet", Modifier.align(Alignment.Center), color = cs.onSurfaceVariant); return@Box }
        LazyColumn(Modifier.fillMaxSize(), state = st, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            val _lv = Net.ver
            itemsIndexed(list, key = { _, m -> m.getString("id") }) { i, m ->
                rv()
                val day = dayOf(m.getLong("t"))
                if (i == 0 || day != dayOf(list[i - 1].getLong("t"))) Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                    Surface(shape = RoundedCornerShape(10.dp), color = incomingBubble()) { Text(dayLabel(day), Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant) }
                }
                if (m.optString("type") == "hist") { HistCard(m); return@itemsIndexed }
                val mine = m.getString("from") == Net.myId
                val pending = mine && m.has("sent") && !m.getBoolean("sent")
                var menu by remember { mutableStateOf(false) }
                Column(Modifier.fillMaxWidth(), horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
                    Surface(shape = RoundedCornerShape(12.dp, 12.dp, if (mine) 3.dp else 12.dp, if (mine) 12.dp else 3.dp),
                        color = if (mine) cs.primaryContainer else incomingBubble(), shadowElevation = 0.5.dp, modifier = Modifier.widthIn(max = 320.dp)) {
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem({ Text("Copy") }, { clip.setText(AnnotatedString(m.getString("text"))); menu = false }, leadingIcon = { Icon(Icons.Filled.ContentCopy, null) })
                            DropdownMenuItem({ Text("Forward") }, { forward = m.getString("text"); menu = false }, leadingIcon = { Icon(Icons.AutoMirrored.Filled.Send, null) })
                        }
                        Column(Modifier.combinedClickable(onClick = { m.optString("file").let { if (it.isNotEmpty()) openFile(ctx, it) } }, onLongClick = { menu = true }).padding(horizontal = 10.dp, vertical = 6.dp)) {
                            if (showName && !mine) Text(m.optString("fromName"), style = MaterialTheme.typography.labelMedium, color = nameColor(m.optString("fromName")), fontWeight = FontWeight.SemiBold)
                            if (m.optBoolean("fwd")) Text("Forwarded", style = MaterialTheme.typography.labelSmall, fontStyle = FontStyle.Italic, color = cs.onSurfaceVariant)
                            Text(m.getString("text"), color = cs.onSurface)
                            Row(Modifier.align(Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                                if (pending) { Icon(Icons.Filled.Schedule, "Waiting to be delivered", Modifier.size(12.dp), tint = cs.onSurfaceVariant); Spacer(Modifier.width(3.dp)) }
                                Text(timeFmt.format(Date(m.getLong("t"))), style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- posts
@Composable fun PostsTab(dm: (String) -> Unit) {
    val v = Net.ver; var cf by remember { mutableStateOf<String?>(null) }; var draft by remember { mutableStateOf("") }
    val cs = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize()) {
        Text("Posts", Modifier.padding(start = 20.dp, top = 14.dp, bottom = 10.dp), fontSize = 26.sp, fontWeight = FontWeight.Bold, color = cs.primary)
        LazyColumn {
            val _lv = Net.ver
            item {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Avatar(Net.myName, 42.dp); Spacer(Modifier.width(12.dp))
                    OutlinedTextField(draft, { draft = it }, Modifier.weight(1f), placeholder = { Text("Share an update") }, shape = RoundedCornerShape(24.dp), maxLines = 4)
                    IconButton({ if (draft.isNotBlank()) { Net.post(draft.trim()); draft = "" } }, enabled = draft.isNotBlank()) { Icon(Icons.AutoMirrored.Filled.Send, "Post", tint = if (draft.isNotBlank()) cs.primary else cs.onSurfaceVariant) }
                }
                HorizontalDivider(Modifier.padding(top = 8.dp), color = cs.outlineVariant)
            }
            if (Net.posts.isEmpty()) item { Empty(Icons.AutoMirrored.Filled.Article, "No posts yet") }
            items(Net.posts.values.sortedByDescending { it.getLong("t") }, key = { it.getString("id") }) { p ->
                rv()
                val by = p.getString("by"); val near = Net.online(by); val liked = Net.liked(p); val lc = Net.likeCount(p)
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Avatar(p.getString("byName"), 42.dp, near); Spacer(Modifier.width(12.dp))
                        Column {
                            Text(p.getString("byName"), fontWeight = FontWeight.SemiBold)
                            Text(ago(p.getLong("t")), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                        }
                    }
                    Text(p.getString("text"), Modifier.padding(top = 10.dp), style = MaterialTheme.typography.bodyLarge)
                    val comments = p.getJSONArray("comments").objs()
                    if (comments.isNotEmpty()) Column(Modifier.fillMaxWidth().padding(top = 8.dp).clip(RoundedCornerShape(12.dp)).background(cs.surfaceVariant).padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        comments.forEach { c -> Text(buildAnnotatedString { withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(c.getString("name") + "  ") }; append(c.getString("text")) }, style = MaterialTheme.typography.bodyMedium) }
                    }
                    Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton({ Net.toggleLike(p.getString("id")) }) { Icon(if (liked) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder, "Like", tint = if (liked) Color(0xFFE11D48) else cs.onSurfaceVariant) }
                        if (lc > 0) Text("$lc", fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.weight(1f))
                        if (near) IconButton({ cf = p.getString("id") }) { Icon(Icons.Filled.ChatBubbleOutline, "Comment", tint = cs.onSurfaceVariant) }
                        if (by != Net.myId) IconButton({ dm(by) }) { Icon(Icons.AutoMirrored.Filled.Send, "Message", tint = cs.onSurfaceVariant) }
                    }
                }
                HorizontalDivider(color = cs.outlineVariant)
            }
        }
    }
    cf?.let { id -> Ask("Add a comment", { Net.comment(id, it) }, { cf = null }) }
}

// ---------------------------------------------------------------- more, settings, files
@Composable fun MoreTab(open: (Dest) -> Unit) {
    val v = Net.ver; val cs = MaterialTheme.colorScheme; val updates = Updates.entries.size
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Row(Modifier.fillMaxWidth().clickable { open(Dest("settings")) }.padding(horizontal = 16.dp, vertical = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                Avatar(Net.myName, 64.dp); Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(Net.myName, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    Text("ID ${Net.myId}", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                }
                Icon(Icons.Filled.Settings, "Settings", tint = cs.onSurfaceVariant)
            }
            HorizontalDivider(color = cs.outlineVariant)
        }
        item { ListRow(Icons.Filled.QrCodeScanner, "Share by QR", "Send or scan with Network", onClick = { open(Dest("qr")) }) }
        item { ListRow(Icons.Filled.QrCode2, "Share with a phone camera", onClick = { open(Dest("web")) }) }
        item { ListRow(Icons.Filled.SystemUpdate, "Updates", if (updates > 0) "$updates new" else null, onClick = { open(Dest("updates")) }) }
        item { ListRow(Icons.Filled.FolderOpen, "Files", onClick = { open(Dest("files")) }) }
        item { Section("Tools") }
        item { ListRow(Icons.Filled.LibraryMusic, "Media groups", onClick = { open(Dest("media")) }) }
        item { ListRow(Icons.Filled.GraphicEq, "Audio editor", onClick = { open(Dest("audioed")) }) }
        item { ListRow(Icons.Filled.Movie, "Video editor", onClick = { open(Dest("videoed")) }) }
        item { HorizontalDivider(Modifier.padding(top = 8.dp), color = cs.outlineVariant) }
        item { ListRow(Icons.Filled.Settings, "Settings", onClick = { open(Dest("settings")) }) }
    }
}

@Composable fun SettingsScreen(back: () -> Unit, open: (Dest) -> Unit) {
    val v = Net.ver; val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme
    var rename by remember { mutableStateOf(false) }; var ipDlg by remember { mutableStateOf(false) }; var logDlg by remember { mutableStateOf(false) }
    val vis = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { }
    Column(Modifier.fillMaxSize()) {
        Header("Settings", null, back)
        Column(Modifier.verticalScroll(rememberScrollState())) {
            ListRow(Icons.Filled.Person, "Name", Net.myName, onClick = { rename = true })
            Section("Connections")
            ListRow(Icons.Filled.Bluetooth, "Make this phone visible", "For 5 minutes", onClick = { vis.launch(Bt.discoverableIntent()) })
            ListRow(Icons.Filled.Wifi, "Wi-Fi Direct", onClick = { WifiDirect.turn(!WifiDirect.enabled); Net.ver++ }) { Switch(WifiDirect.enabled, { WifiDirect.turn(it); Net.ver++ }) }
            ListRow(Icons.Filled.Computer, "Connect to a PC by address", onClick = { ipDlg = true })
            Section("Calls")
            ListRow(Icons.Filled.Call, "Ring on incoming calls", onClick = { Mesh.setRing(!Mesh.ringIncoming); Net.ver++ }) { Switch(Mesh.ringIncoming, { Mesh.setRing(it); Net.ver++ }) }
            Section("Storage")
            ListRow(Icons.Filled.Folder, "Save files in /Networkapp", if (rootOk()) "On" else "Off", onClick = {
                if (!rootOk()) ctx.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + ctx.packageName)))
            })
            ListRow(Icons.Filled.History, "Activity history", onClick = { open(Dest("history")) })
            Section("Advanced")
            ListRow(Icons.Filled.BugReport, "Connection log", onClick = { logDlg = true })
            ListRow(Icons.Filled.Info, "Version", "1.${Updates.version()}")
        }
    }
    if (logDlg) LogDialog { logDlg = false }
    if (ipDlg) Ask("PC address, e.g. 192.168.1.20", { Net.connectIp(it); Toast.makeText(ctx, "Connecting…", Toast.LENGTH_SHORT).show() }, { ipDlg = false })
    if (rename) Ask("Your name", { Net.rename(it) }, { rename = false })
}

@Composable fun FilesScreen(back: () -> Unit) {
    val v = Net.ver
    Column(Modifier.fillMaxSize()) {
        Header("Files", null, back)
        LazyColumn(contentPadding = PaddingValues(horizontal = 12.dp)) {
            item { Transfers() }
            if (Net.received.isEmpty()) item { Empty(Icons.Filled.FolderOpen, "No files yet") }
            items(Net.received.toList().asReversed()) { FileRow(it) }
        }
    }
}

@Composable fun HistoryScreen(back: () -> Unit) {
    val v = Net.ver; val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme
    var del by remember { mutableStateOf(false) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { u -> u?.let { ctx.contentResolver.openOutputStream(it)?.use { o -> o.write(Net.historyJson().toByteArray()) } } }
    val load = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        u?.let { try { Net.loadHistory(ctx.contentResolver.openInputStream(it)!!.bufferedReader().readText()) } catch (_: Exception) { Toast.makeText(ctx, "Invalid history file", Toast.LENGTH_SHORT).show() } } }
    Column(Modifier.fillMaxSize()) {
        Header("Activity history", null, back) {
            IconButton({ save.launch("network-history.json") }) { Icon(Icons.Filled.Save, "Save") }
            IconButton({ load.launch(arrayOf("*/*")) }) { Icon(Icons.Filled.FolderOpen, "Load") }
            IconButton({ del = true }) { Icon(Icons.Filled.DeleteOutline, "Clear") }
        }
        LazyColumn(contentPadding = PaddingValues(horizontal = 16.dp)) {
            if (Net.history.isEmpty()) item { Empty(Icons.Filled.History, "Nothing yet") }
            items(Net.sortedHistory().asReversed(), key = { it.getString("id") }) {
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                    Text(fmt(it.getLong("t")), Modifier.width(92.dp), style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                    Text(it.getString("text"), style = MaterialTheme.typography.bodyMedium)
                }
                HorizontalDivider(color = cs.outlineVariant)
            }
        }
    }
    if (del) AlertDialog(onDismissRequest = { del = false }, title = { Text("Clear history?") },
        confirmButton = { TextButton({ Net.clearHistory(); del = false }) { Text("Clear") } }, dismissButton = { TextButton({ del = false }) { Text("Cancel") } })
}

@Composable fun MediaGroups(back: () -> Unit, open: (Dest) -> Unit) {
    val v = Net.ver; var dlg by remember { mutableStateOf(false) }
    val rooms = Net.groups.values.filter { it.optString("type") == "audio" }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Header("Media groups", null, back)
            LazyColumn(contentPadding = PaddingValues(bottom = 96.dp)) {
                if (rooms.isEmpty()) item { Empty(Icons.Filled.LibraryMusic, "No media groups yet") }
                items(rooms, key = { it.getString("id") }) { g ->
                    val gid = g.getString("id"); val joined = gid in Net.joined
                    Row(Modifier.fillMaxWidth().clickable(enabled = joined) { open(Dest("group", gid)) }.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Avatar(g.getString("name"), 48.dp); Spacer(Modifier.width(14.dp))
                        Text(g.getString("name"), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        if (!joined) FilledTonalButton({ Net.join(gid) }) { Text("Join") }
                    }
                }
            }
        }
        FloatingActionButton({ dlg = true }, Modifier.align(Alignment.BottomEnd).padding(16.dp), containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary) { Icon(Icons.Filled.Add, "New media group") }
    }
    if (dlg) Ask("Media group name", { Net.createGroup(it, null, "audio") }, { dlg = false })
}
