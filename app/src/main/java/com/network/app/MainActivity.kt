package com.network.app

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.VideoView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(s: Bundle?) {
        super.onCreate(s); enableEdgeToEdge()
        // If the app ever crashes, keep the reason and offer to copy it on the next start
        val crashFile = File(filesDir, "crash.txt")
        if (Thread.getDefaultUncaughtExceptionHandler() !is CrashSaver) Thread.setDefaultUncaughtExceptionHandler(CrashSaver(crashFile, Thread.getDefaultUncaughtExceptionHandler()))
        val crash = try { if (crashFile.exists()) crashFile.readText() else null } catch (_: Exception) { null }
        Net.init(this); Updates.load(); StatusWatch.load(this)
        if (s == null) Incoming.handle(this, intent)      // started from another app's Share / Open with
        setContent { NetTheme { Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            NeedsHost { App() }
            var report by remember { mutableStateOf(crash) }
            report?.let { r -> CrashDialog(r) { crashFile.delete(); report = null } }
        } } }
    }
    override fun onNewIntent(i: Intent) { super.onNewIntent(i); setIntent(i); Incoming.handle(this, i) }
    override fun onStart() { super.onStart(); Net.uiVisible = true; Net.kick(); NetService.refreshTypes(this) }
    override fun onResume() { super.onResume(); startNet(this); if (rootOk()) Net.exportPending() }
    override fun onStop() { Net.uiVisible = false; Net.flush(); super.onStop() }
}

private class CrashSaver(val file: File, val next: Thread.UncaughtExceptionHandler?) : Thread.UncaughtExceptionHandler {
    override fun uncaughtException(t: Thread, e: Throwable) {
        try { file.writeText("Android ${Build.VERSION.RELEASE}, ${Build.MODEL}\n" + e.stackTraceToString().take(6000)) } catch (_: Exception) {}
        next?.uncaughtException(t, e)
    }
}

@Composable private fun CrashDialog(text: String, close: () -> Unit) {
    val clip = LocalClipboardManager.current; val ctx = LocalContext.current
    AlertDialog(onDismissRequest = close, title = { Text("Network closed unexpectedly") },
        text = { Text("Sorry about that. You can copy a report to send to the developer.") },
        confirmButton = { TextButton({ clip.setText(AnnotatedString(text)); toast(ctx, "Report copied"); close() }) { Text("Copy report") } },
        dismissButton = { TextButton(close) { Text("Dismiss") } })
}

// ---------------------------------------------------------------- app shell
private data class NavTab(val label: String, val icon: ImageVector)
private val tabs = listOf(NavTab("Chats", Icons.AutoMirrored.Filled.Chat), NavTab("People", Icons.Filled.People), NavTab("Feed", Icons.AutoMirrored.Filled.Article),
    NavTab("Extras", Icons.Filled.Apps), NavTab("Me", Icons.Filled.Person))

@Composable fun App() {
    val ctx = LocalContext.current
    var name by remember { mutableStateOf(Net.myName) }
    if (name.isBlank()) { NameScreen { Net.setName(it); name = it; startNet(ctx) }; return }
    if (!Net.onboarded) { SetupScreen { Net.finishSetup(); startNet(ctx) }; return }

    var tab by rememberSaveable { mutableIntStateOf(0) }
    var chat by remember { mutableStateOf<String?>(null) }        // "g:<id>" or "u:<id>"
    var tool by remember { mutableStateOf<String?>(null) }
    var page by remember { mutableStateOf<String?>(null) }        // pages opened from Me
    BackHandler(chat != null || tool != null || page != null) { if (chat != null) chat = null else if (tool != null) tool = null else page = null }
    LaunchedEffect(Incoming.goGroup) { Incoming.goGroup?.let { chat = "g:$it"; Incoming.goGroup = null } }
    LaunchedEffect(Incoming.goTool) { Incoming.goTool?.let { chat = null; tool = it; Incoming.goTool = null } }
    Incoming.share?.let { sh -> ShareScreen(sh, { chat = "g:$it"; Incoming.share = null }) { Incoming.share = null }; return }
    Incoming.open?.let { op -> OpenAudioScreen(op, { chat = "g:$it"; Incoming.open = null }) { Incoming.open = null }; return }
    rv()
    HighSpeedPrompt()
    InternetSharePrompt()
    if (Mesh.call == null) UpdatePrompt()
    Mesh.call?.let { CallOverlay(it); return }          // a call takes the whole screen while it rings / runs

    val c = chat; val t = tool; val p = page
    when {
        c != null -> {
            val id = c.substring(2)
            if (c.startsWith("u:")) DmScreen(id) { chat = null }
            else if (Net.groups[id]?.optString("type") == "audio") AudioRoom(id) { chat = null }
            else GroupScreen(id, { chat = null }) { chat = it }
            return
        }
        t != null -> { ToolScreen(t, { chat = it }) { tool = null }; return }
        p != null -> { MePage(p) { page = null }; return }
    }
    Scaffold(containerColor = MaterialTheme.colorScheme.background, contentWindowInsets = WindowInsets(0), bottomBar = {
        NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
            tabs.forEachIndexed { i, tb ->
                NavigationBarItem(selected = tab == i, onClick = { tab = i }, label = { Text(tb.label) }, icon = {
                    rv()
                    val badge = when (i) { 0 -> Net.conversations().sumOf { Net.unread(it.key) }; 4 -> Net.incoming.size + Updates.entries.size; else -> 0 }
                    if (badge > 0) BadgedBox(badge = { Badge { Text(if (badge > 99) "99+" else "$badge") } }) { Icon(tb.icon, tb.label) } else Icon(tb.icon, tb.label)
                }, colors = NavigationBarItemDefaults.colors(indicatorColor = MaterialTheme.colorScheme.primaryContainer, selectedIconColor = MaterialTheme.colorScheme.primary))
            }
        }
    }) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (tab) {
                0 -> ChatsTab({ chat = it }) { tab = 1 }
                1 -> PeopleTab { chat = "u:$it" }
                2 -> FeedTab { chat = "u:$it" }
                3 -> ExtrasTab { if (it in setOf("editor", "anim")) StudioActivity.open(ctx, it) else if (it == "guard") com.network.app.guard.GuardActivity.open(ctx) else tool = it }
                else -> MeTab { page = it }
            }
        }
    }
}

// ---------------------------------------------------------------- first run
@Composable fun NameScreen(ok: (String) -> Unit) {
    var t by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.weight(1f))
        Image(painterResource(R.drawable.ic_logo), null, Modifier.size(96.dp).clip(RoundedCornerShape(24.dp)))
        Spacer(Modifier.height(24.dp))
        Text("Welcome to Network", style = MaterialTheme.typography.headlineSmall)
        Text("Chat, call and share with people around you. No internet needed.", Modifier.padding(top = 8.dp), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(32.dp))
        OutlinedTextField(t, { t = it }, Modifier.fillMaxWidth(), label = { Text("Your name") }, singleLine = true, shape = RoundedCornerShape(16.dp),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words))
        Spacer(Modifier.weight(1f))
        Button({ if (t.isNotBlank()) ok(t.trim()) }, Modifier.fillMaxWidth().height(52.dp), enabled = t.isNotBlank()) { Text("Continue") }
    }
}

/** Switches on what finding people needs, in one go. */
@Composable fun SetupScreen(done: () -> Unit) {
    val ctx = LocalContext.current; val gate = LocalNeeds.current; val cs = MaterialTheme.colorScheme
    val t = Needs.tick
    val left = remember(t) { Needs.unmet(ctx, Needs.core) }
    LaunchedEffect(left) { if (left.isEmpty()) done() }
    Column(Modifier.fillMaxSize().systemBarsPadding().padding(28.dp)) {
        Spacer(Modifier.weight(1f))
        Box(Modifier.size(72.dp).clip(RoundedCornerShape(22.dp)).background(cs.primaryContainer), contentAlignment = Alignment.Center) { Icon(Icons.Filled.NearMe, null, Modifier.size(36.dp), tint = cs.primary) }
        Spacer(Modifier.height(24.dp))
        Text("Find people nearby", style = MaterialTheme.typography.headlineSmall)
        Text("Network uses Bluetooth, Wi-Fi and location to connect phones directly.", Modifier.padding(top = 8.dp), color = cs.onSurfaceVariant)
        Spacer(Modifier.height(24.dp))
        Needs.core.forEach { n ->
            val ok = n !in left
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconTile(n.icon, if (ok) Online.copy(alpha = 0.14f) else cs.surfaceVariant, if (ok) Online else cs.onSurfaceVariant, 40.dp); Spacer(Modifier.width(14.dp))
                Text(when (n) { Need.NEARBY -> "Nearby devices"; Need.BLUETOOTH -> "Bluetooth"; else -> "Location" }, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                if (ok) Icon(Icons.Filled.CheckCircle, null, tint = Online)
            }
        }
        Spacer(Modifier.weight(1.4f))
        Button({ gate.ask(Needs.core, "Turn these on to find people") { done() } }, Modifier.fillMaxWidth().height(52.dp)) { Text("Turn on") }
        TextButton(done, Modifier.fillMaxWidth()) { Text("Skip for now") }
    }
}

// ---------------------------------------------------------------- chats
@Composable fun NearbyPill(onClick: () -> Unit) {
    rv(); val n = Mesh.reachable().size; val cs = MaterialTheme.colorScheme
    Pill(if (n == 0) "Nobody nearby" else "$n nearby", if (n > 0) Online else Away, if (n > 0) cs.secondaryContainer else cs.surfaceVariant, if (n > 0) cs.onSecondaryContainer else cs.onSurfaceVariant, onClick)
}

/** The single most important thing that stops Network from reaching people, with a one-tap fix. */
@Composable fun ConnectionStrip() {
    val ctx = LocalContext.current; val gate = LocalNeeds.current; Needs.tick; rv()
    val issue: Triple<ImageVector, String, Need>? = when {
        !Needs.radioPerms(ctx) -> Triple(Icons.Filled.NearMe, "Allow Network to find people", Need.NEARBY)
        !locOn(ctx) -> Triple(Icons.Filled.LocationOff, "Location is off", Need.LOCATION)
        // Nearby can often switch the radios on by itself, so these only show when nobody is reachable
        Mesh.reachable().isNotEmpty() -> null
        !Net.btOn() && !wifiUsable(ctx) -> Triple(Icons.Filled.BluetoothDisabled, "Bluetooth and Wi-Fi are off", Need.BLUETOOTH)
        !Net.btOn() -> Triple(Icons.Filled.BluetoothDisabled, "Bluetooth is off", Need.BLUETOOTH)
        else -> null
    }
    issue?.let { (ic, t, n) -> StatusStrip(ic, t, if (n == Need.NEARBY) "Allow" else "Turn on") { gate.fix(n) } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun ChatsTab(open: (String) -> Unit, findPeople: () -> Unit) {
    rv(); val cs = MaterialTheme.colorScheme
    var q by remember { mutableStateOf("") }
    var sheet by remember { mutableStateOf(false) }
    var dlg by remember { mutableStateOf<String?>(null) }
    val all = Net.conversations()
    val convs = if (q.isBlank()) all else all.filter { it.name.contains(q, true) }
    val joinable = Net.joinable()
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 96.dp)) {
            item { TabTitle("Chats") { NearbyPill(findPeople) } }
            item { ConnectionStrip() }
            if (all.size > 6) item {
                TextField(q, { q = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), placeholder = { Text("Search") }, singleLine = true,
                    leadingIcon = { Icon(Icons.Filled.Search, null) }, shape = CircleShape,
                    colors = TextFieldDefaults.colors(focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent, focusedContainerColor = cs.surfaceVariant, unfocusedContainerColor = cs.surfaceVariant))
            }
            if (all.isEmpty()) item {
                Empty(Icons.AutoMirrored.Filled.Chat, "No chats yet", "Message someone nearby or start a group.") { Button(findPeople) { Text("Find people") } }
            }
            items(convs, key = { it.key }) { cv -> ConvRow(cv) { open(cv.key) } }
            if (joinable.isNotEmpty()) {
                item { Text("Groups nearby", Modifier.padding(start = 20.dp, top = 20.dp, bottom = 4.dp), style = MaterialTheme.typography.titleSmall, color = cs.onSurfaceVariant) }
                items(joinable, key = { "j" + it.getString("id") }) { g ->
                    val id = g.getString("id")
                    ListRow(g.getString("name"), "${Net.members(id).size} members", leading = { GroupAvatar(g.getString("name"), g.optString("type") == "audio", 52.dp) }) {
                        FilledTonalButton({ Net.join(id); open("g:$id") }) { Text("Join") }
                    }
                }
            }
        }
        FloatingActionButton({ sheet = true }, Modifier.align(Alignment.BottomEnd).padding(16.dp), shape = RoundedCornerShape(20.dp),
            containerColor = cs.primary, contentColor = cs.onPrimary) { Icon(Icons.Filled.Add, "New") }
    }
    if (sheet) ModalBottomSheet({ sheet = false }, containerColor = cs.surface) {
        Column(Modifier.padding(bottom = 24.dp)) {
            Text("New", Modifier.padding(horizontal = 24.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
            SettingRow(Icons.Filled.Person, "Message someone", "People near you", { sheet = false; findPeople() })
            SettingRow(Icons.Filled.Groups, "New group", "Chat and share files together", { sheet = false; dlg = "group" }, iconTint = cs.secondary)
            SettingRow(Icons.Filled.MusicNote, "New media group", "Play audio on everyone's phone at once", { sheet = false; dlg = "audio" }, iconTint = Color(0xFF7C3AED))
        }
    }
    dlg?.let { kind -> Ask(if (kind == "audio") "Media group name" else "Group name", { Net.createGroup(it, null, if (kind == "audio") "audio" else "") }, { dlg = null }, ok = "Create") }
}

fun preview(m: JSONObject?, group: Boolean): String {
    m ?: return ""
    val mine = m.optString("from") == Net.myId
    val body = when {
        m.optString("type") == "hist" -> "Shared the chat history"
        m.has("fname") -> "📎 " + m.optString("fname")
        else -> m.optString("text")
    }
    return when { mine -> "You: $body"; group -> m.optString("fromName").substringBefore(' ') + ": " + body; else -> body }
}

@Composable fun ConvRow(cv: Net.Conv, onClick: () -> Unit) {
    rv(); val cs = MaterialTheme.colorScheme; val n = Net.unread(cv.key)
    val sub = when {
        cv.audio && Net.aus.values.any { it.optString("g") == cv.id && it.optString("state") in setOf("playing", "scheduled") } -> "Playing now"
        cv.last == null -> if (cv.audio) "Media group" else "${Net.members(cv.id).size} members"
        else -> preview(cv.last, cv.group)
    }
    ListRow(cv.name, sub, onClick, leading = { if (cv.group) GroupAvatar(cv.name.substringAfterLast("› "), cv.audio, 52.dp) else Avatar(cv.name, 52.dp, Net.online(cv.id)) },
        subColor = if (n > 0) cs.onSurface else cs.onSurfaceVariant, bold = n > 0) {
        Column(horizontalAlignment = Alignment.End) {
            if (cv.last != null) Text(ago(cv.t), style = MaterialTheme.typography.labelMedium, color = if (n > 0) cs.primary else cs.onSurfaceVariant)
            Spacer(Modifier.height(6.dp))
            if (n > 0) Badge(containerColor = cs.primary) { Text(if (n > 99) "99+" else "$n", Modifier.padding(horizontal = 3.dp)) } else Spacer(Modifier.height(16.dp))
        }
    }
}

// ---------------------------------------------------------------- chat thread
private sealed class ChatRow { class Day(val label: String) : ChatRow(); class Msg(val m: JSONObject, val first: Boolean, val last: Boolean) : ChatRow() }

@OptIn(ExperimentalFoundationApi::class)
@Composable fun ChatList(list: List<JSONObject>, modifier: Modifier, showName: Boolean) {
    val st = rememberLazyListState()
    val rows = remember(list.size, list.lastOrNull()?.optString("id")) {
        val r = ArrayList<ChatRow>(); var day = ""
        list.forEachIndexed { i, m ->
            val t = m.getLong("t"); val d = dayLabel(t)
            if (d != day) { r.add(ChatRow.Day(d)); day = d }
            val prev = list.getOrNull(i - 1); val next = list.getOrNull(i + 1)
            fun same(o: JSONObject?) = o != null && o.optString("from") == m.optString("from") && kotlin.math.abs(o.getLong("t") - t) < 5 * 60_000 && dayLabel(o.getLong("t")) == d
            r.add(ChatRow.Msg(m, !same(prev), !same(next)))
        }
        r
    }
    LaunchedEffect(rows.size) { if (rows.isNotEmpty()) st.animateScrollToItem(rows.size - 1) }
    if (list.isEmpty()) {
        Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { Text("Say hello 👋", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        return
    }
    var forward by remember { mutableStateOf<String?>(null) }
    forward?.let { t -> ForwardDialog(t) { forward = null } }
    LazyColumn(modifier.fillMaxWidth(), state = st, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
        items(rows.size) { i ->
            rv()
            when (val r = rows[i]) {
                is ChatRow.Day -> Box(Modifier.fillMaxWidth().padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceVariant) { Text(r.label, Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                is ChatRow.Msg -> Bubble(r.m, r.first, r.last, showName) { forward = it }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable private fun Bubble(m: JSONObject, first: Boolean, last: Boolean, showName: Boolean, forward: (String) -> Unit) {
    val cs = MaterialTheme.colorScheme; val clip = LocalClipboardManager.current
    if (m.optString("type") == "hist") { HistCard(m); return }
    val mine = m.optString("from") == Net.myId
    val file = m.has("fname") || m.optString("text").startsWith("📎 ")
    var menu by remember { mutableStateOf(false) }
    val big = 18.dp; val small = 6.dp
    val shape = RoundedCornerShape(topStart = if (!mine && !first) small else big, topEnd = if (mine && !first) small else big,
        bottomStart = if (!mine && last) small else big, bottomEnd = if (mine && last) small else big)
    Column(Modifier.fillMaxWidth().padding(top = if (first) 6.dp else 2.dp), horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
        if (showName && !mine && first) Text(m.optString("fromName"), Modifier.padding(start = 12.dp, bottom = 2.dp), style = MaterialTheme.typography.labelMedium, color = tint(m.optString("fromName")), fontWeight = FontWeight.SemiBold)
        Box {
            if (file) FileBubble(m, mine, shape) { menu = true }
            else Surface(shape = shape, color = if (mine) cs.primary else cs.surface, modifier = Modifier.widthIn(max = 300.dp)) {
                Column(Modifier.combinedClickable(onClick = {}, onLongClick = { menu = true }).padding(horizontal = 14.dp, vertical = 9.dp)) {
                    if (m.optBoolean("fwd")) Text("Forwarded", style = MaterialTheme.typography.labelSmall, color = (if (mine) cs.onPrimary else cs.onSurfaceVariant).copy(alpha = 0.75f))
                    Text(m.optString("text"), color = if (mine) cs.onPrimary else cs.onSurface, style = MaterialTheme.typography.bodyLarge)
                }
            }
            DropdownMenu(menu, { menu = false }) {
                if (!file) DropdownMenuItem({ Text("Copy") }, { clip.setText(AnnotatedString(m.optString("text"))); menu = false }, leadingIcon = { Icon(Icons.Filled.ContentCopy, null) })
                if (!file) DropdownMenuItem({ Text("Forward") }, { forward(m.optString("text")); menu = false }, leadingIcon = { Icon(Icons.AutoMirrored.Filled.Forward, null) })
                if (file) DropdownMenuItem({ Text("Copy name") }, { clip.setText(AnnotatedString(m.optString("fname"))); menu = false }, leadingIcon = { Icon(Icons.Filled.ContentCopy, null) })
            }
        }
        if (last) {
            val waiting = mine && m.has("sent") && !m.optBoolean("sent")
            Row(Modifier.padding(horizontal = 6.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(clock(m.getLong("t")), style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                if (mine && !file) { Spacer(Modifier.width(4.dp)); Icon(if (waiting) Icons.Filled.Schedule else Icons.Filled.Done, if (waiting) "Waiting to send" else "Sent", Modifier.size(14.dp), tint = cs.onSurfaceVariant) }
            }
        }
    }
}

/** A file in a chat: picture preview, progress while it moves, a tap to open or download. */
@OptIn(ExperimentalFoundationApi::class)
@Composable private fun FileBubble(m: JSONObject, mine: Boolean, shape: RoundedCornerShape, onLong: () -> Unit) {
    rv(); val cs = MaterialTheme.colorScheme; val ctx = LocalContext.current
    val fid = m.optString("fid")
    val name = m.optString("fname").ifEmpty { m.optString("text").removePrefix("📎 ").removeSuffix(" (offered)") }
    val path = m.optString("file").takeIf { it.isNotEmpty() && File(it).exists() } ?: Net.pathOf(fid)
    val x = Net.xferOf(fid); val xo = x?.second; val xs = xo?.optString("state"); val pct = xo?.optInt("pct") ?: 0
    val pending = Net.pendingOffers[fid]
    val size = m.optLong("size").takeIf { it > 0 } ?: pending?.optLong("size") ?: (if (path.isNotEmpty()) File(path).length() else 0L)
    val image = Net.mime(name).startsWith("image/") && path.isNotEmpty()
    val fg = if (mine) cs.onPrimary else cs.onSurface
    val sub = when {
        xs == "active" -> "${if (xo?.optBoolean("out") == true) "Sending" else "Receiving"} · $pct%"
        xs == "failed" && path.isEmpty() -> "Didn't arrive"
        pending != null -> sizeText(size) + " · tap to download"
        mine -> sizeText(size) + if (m.optBoolean("ok")) " · Sent" else ""
        path.isEmpty() -> sizeText(size) + " · waiting"
        else -> sizeText(size)
    }
    val click = { when { pending != null -> Net.acceptOffer(fid); path.isNotEmpty() -> openFile(ctx, path); else -> {} } }
    Surface(shape = shape, color = if (mine) cs.primary else cs.surface, modifier = Modifier.widthIn(max = 280.dp)) {
        Column(Modifier.combinedClickable(onClick = click, onLongClick = onLong)) {
            if (image) rememberThumb(path)?.let { Thumb(it, Modifier.width(280.dp).heightIn(max = 300.dp).aspectRatio((it.width.toFloat() / it.height).coerceIn(0.6f, 1.8f))) }
            Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(if (mine) Color.White.copy(alpha = 0.18f) else cs.primaryContainer), contentAlignment = Alignment.Center) {
                    when {
                        pending != null -> Icon(Icons.Filled.Download, "Download", tint = if (mine) fg else cs.primary)
                        xs == "active" -> CircularProgressIndicator(progress = { pct / 100f }, Modifier.size(26.dp), strokeWidth = 3.dp, color = if (mine) fg else cs.primary, trackColor = Color.Transparent)
                        else -> Icon(fileIcon(name), null, tint = if (mine) fg else cs.primary)
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f, fill = false)) {
                    Text(name, color = fg, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                    Text(sub, color = fg.copy(alpha = 0.75f), style = MaterialTheme.typography.bodySmall)
                }
                if (xs == "active") IconButton({ x?.let { Net.cancelXfer(it.first) } }, Modifier.size(36.dp)) { Icon(Icons.Filled.Close, "Cancel", tint = fg.copy(alpha = 0.8f)) }
            }
            if (xs == "active") LinearProgressIndicator(progress = { pct / 100f }, Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, bottom = 10.dp).height(3.dp).clip(CircleShape),
                color = if (mine) fg else cs.primary, trackColor = (if (mine) fg else cs.primary).copy(alpha = 0.2f), drawStopIndicator = {})
        }
    }
}

@Composable fun DmScreen(uid: String, back: () -> Unit) {
    rv(); val cs = MaterialTheme.colorScheme
    val n = Net.knownUsers()[uid] ?: Net.dmThread(uid).lastOrNull()?.optString("fromName") ?: "Someone"
    val near = Net.near(uid); val online = Net.online(uid)
    var menu by remember { mutableStateOf(false) }
    val thread = Net.dmThread(uid)
    LaunchedEffect(thread.size) { Net.markRead("u:$uid") }
    Column(Modifier.fillMaxSize()) {
        Surface(color = cs.surface) {
            Column {
                Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 4.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                    Avatar(n, 40.dp, online); Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(n, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(when { near -> "Nearby"; online -> "Through others"; else -> "Away · messages send when they're back" }, style = MaterialTheme.typography.bodySmall,
                            color = if (online) cs.secondary else cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    CallButton(uid, n)
                    Box {
                        IconButton({ menu = true }) { Icon(Icons.Filled.MoreVert, "More") }
                        DropdownMenu(menu, { menu = false }) {
                            if (Net.friends.containsKey(uid)) DropdownMenuItem({ Text("Remove friend") }, { Net.removeFriend(uid); menu = false }, leadingIcon = { Icon(Icons.Filled.PersonRemove, null) })
                            else DropdownMenuItem({ Text("Add friend") }, { Net.addFriend(uid, n); menu = false }, leadingIcon = { Icon(Icons.Filled.PersonAdd, null) })
                            if (near) DropdownMenuItem({ Text("Share my activity") }, { Net.shareHistory(uid); menu = false }, leadingIcon = { Icon(Icons.Filled.History, null) })
                        }
                    }
                }
                HorizontalDivider(color = cs.outlineVariant)
            }
        }
        ChatList(thread, Modifier.weight(1f), false)
        HighSpeedCard(Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
        InputBar("Message", { AttachButton(uid, n) }) { Net.sendDm(uid, it) }
    }
}

/** One button for files: picks the fastest way to get them there. */
@Composable fun AttachButton(uid: String, name: String) {
    val ctx = LocalContext.current; val gate = LocalNeeds.current
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { us ->
        if (us.isEmpty()) return@rememberLauncherForActivityResult
        val total = us.sumOf { u -> try { ctx.contentResolver.query(u, null, null, null, null)?.use { c -> val i = c.getColumnIndex(OpenableColumns.SIZE); if (c.moveToFirst() && i >= 0) c.getLong(i) else 0L } ?: 0L } catch (_: Exception) { 0L } }
        val near = Net.near(uid)
        val plain = { Net.sendDmFiles(uid, us) { if (it.isNotEmpty()) toast(ctx, it) } }
        when {
            HighSpeed.busy -> if (near) plain() else toast(ctx, "Another transfer is running")
            // a direct Wi-Fi link (same network or Wi-Fi Direct) is already fast; otherwise big files go through a private Wi-Fi Direct group
            near && (Lan.via("lan:$uid") == "Wi-Fi" || total < 15L * 1024 * 1024 || !wifiOn(ctx)) -> plain()
            else -> gate.ask(listOf(Need.WIFI), "Turn on Wi-Fi to send") { HighSpeed.send(uid, us, true); if (!HighSpeed.busy && HighSpeed.status.isNotEmpty()) toast(ctx, HighSpeed.status) }
        }
    }
    IconButton({ if (Net.online(uid)) pick.launch(arrayOf("*/*")) else toast(ctx, "$name isn't connected right now") }) { Icon(Icons.Filled.AttachFile, "Send a file") }
}

@Composable fun GroupScreen(gid: String, back: () -> Unit, open: (String) -> Unit) {
    rv(); val cs = MaterialTheme.colorScheme; val ctx = LocalContext.current
    var t by remember { mutableIntStateOf(0) }; var dlg by remember { mutableStateOf(false) }; var settings by remember { mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { us -> us.forEach { u -> Net.shareToGroup(gid, u) { if (it.isNotEmpty()) toast(ctx, it) } } }
    val g = Net.groups[gid] ?: return
    if (settings) { BackHandler { settings = false }; GroupSettings(gid, { settings = false }) { settings = false; back() }; return }
    val isSub = g.getString("parent").isNotEmpty()
    val mem = Net.members(gid)
    val nearby = mem.keys.count { it != Net.myId && Net.online(it) }
    val thread = Net.groupThread(gid)
    LaunchedEffect(thread.size) { Net.markRead("g:$gid") }
    Column(Modifier.fillMaxSize()) {
        Surface(color = cs.surface) {
            Column {
                Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 4.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                    GroupAvatar(g.getString("name"), false, 40.dp); Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(g.getString("name"), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${mem.size} members" + if (nearby > 0) " · $nearby nearby" else "", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                    IconButton({ settings = true }) { Icon(Icons.Filled.Settings, "Group settings") }
                }
                TabRow(t, containerColor = cs.surface, divider = { HorizontalDivider(color = cs.outlineVariant) }) {
                    listOf("Chat", "Files", "Members").forEachIndexed { i, s -> Tab(t == i, { t = i }, text = { Text(s) }) }
                }
            }
        }
        when (t) {
            0 -> { ChatList(thread, Modifier.weight(1f), true); InputBar("Message", { IconButton({ pick.launch(arrayOf("*/*")) }) { Icon(Icons.Filled.AttachFile, "Share a file") } }) { Net.sendGroupMsg(gid, it) } }
            1 -> LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp)) {
                val pend = Net.pendingOffers.values.filter { it.optString("g") == gid }.toList()
                val files = Net.gfiles.filter { it.getString("g") == gid }.reversed()
                item { Button({ pick.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth().height(48.dp)) { Icon(Icons.Filled.Add, null); Spacer(Modifier.width(8.dp)); Text("Share files") } }
                if (pend.isNotEmpty()) item { Section("Ready to download") }
                items(pend) { OfferRow(it) }
                if (files.isEmpty() && pend.isEmpty()) item { Empty(Icons.Filled.FolderOpen, "No files yet", "Files shared here reach members when they're nearby.") }
                if (files.isNotEmpty()) item { Section("Files") }
                items(files) { FileRow(it) }
            }
            else -> LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(vertical = 8.dp)) {
                items(mem.entries.sortedByDescending { Net.online(it.key) }) { (id, n) ->
                    PersonRow(id, if (id == Net.myId) "$n (you)" else n, if (id == Net.myId) "" else Net.where(id), if (id == Net.myId) null else ({ open("u:$id") })) {
                        if (id != Net.myId && !Net.friends.containsKey(id)) IconButton({ Net.addFriend(id, n) }) { Icon(Icons.Filled.PersonAdd, "Add friend", tint = cs.onSurfaceVariant) }
                    }
                }
                if (!isSub) {
                    item { Text("Subgroups", Modifier.padding(start = 20.dp, top = 20.dp, bottom = 4.dp), style = MaterialTheme.typography.titleSmall, color = cs.onSurfaceVariant) }
                    items(Net.groups.values.filter { it.getString("parent") == gid }.toList()) { s ->
                        val sid = s.getString("id"); val j = sid in Net.joined
                        ListRow(s.getString("name"), "${Net.members(sid).size} members", if (j) ({ open("g:$sid") }) else null, leading = { GroupAvatar(s.getString("name"), false, 44.dp) }) {
                            if (!j) FilledTonalButton({ Net.join(sid) }) { Text("Join") }
                        }
                    }
                    item { TextButton({ dlg = true }, Modifier.padding(horizontal = 8.dp)) { Icon(Icons.Filled.Add, null); Spacer(Modifier.width(6.dp)); Text("New subgroup") } }
                }
            }
        }
    }
    if (dlg) Ask("Subgroup name", { Net.createGroup(it, gid) }, { dlg = false }, ok = "Create")
}

@Composable fun GroupSettings(gid: String, back: () -> Unit, left: () -> Unit) {
    rv(); val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme
    var leave by remember { mutableStateOf(false) }
    val g = Net.groups[gid] ?: return
    Column(Modifier.fillMaxSize()) {
        Header(g.getString("name"), "Group settings", back)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
            Group {
                SettingRow(Icons.Filled.Download, "Download all files", if (Net.autoAccept.contains(gid)) "Every file downloads by itself" else "Files over ${sizeText(Net.AUTO_MAX)} wait for a tap") {
                    Switch(Net.autoAccept.contains(gid), { Net.setAutoAccept(gid, it) })
                }
                RowDivider()
                SettingRow(Icons.Filled.History, "Share chat history", "Members who missed messages can catch up", { toast(ctx, Net.shareGroupHistory(gid)) })
            }
            Spacer(Modifier.height(16.dp))
            Group { SettingRow(Icons.AutoMirrored.Filled.ExitToApp, "Leave group", null, { leave = true }, iconTint = cs.error) {} }
        }
    }
    if (leave) AlertDialog(onDismissRequest = { leave = false }, title = { Text("Leave ${g.getString("name")}?") }, text = { Text("You can join again later.") },
        confirmButton = { TextButton({ Net.leaveGroup(gid); leave = false; left() }) { Text("Leave", color = cs.error) } }, dismissButton = { TextButton({ leave = false }) { Text("Cancel") } })
}

@Composable fun FileRow(f: JSONObject) {
    rv(); val ctx = LocalContext.current; val name = f.getString("name"); val path = f.getString("path")
    val who = if (f.optString("by") == Net.myId) "You" else f.optString("from").ifEmpty { f.optString("byName") }
    ListRow(name, listOf(who, sizeText(File(path).length())).filter { it.isNotEmpty() }.joinToString(" · "), { openFile(ctx, path) },
        leading = { IconTile(fileIcon(name), MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.primary, 44.dp) })
}

@Composable fun OfferRow(o: JSONObject) {
    rv(); val cs = MaterialTheme.colorScheme; val name = o.optString("name")
    ListRow(name, "${o.optString("byName")} · ${sizeText(o.optLong("size"))}", leading = { IconTile(fileIcon(name), cs.primaryContainer, cs.primary, 44.dp) }) {
        IconButton({ Net.declineOffer(o.getString("fid")) }) { Icon(Icons.Filled.Close, "Dismiss", tint = cs.onSurfaceVariant) }
        FilledTonalButton({ Net.acceptOffer(o.getString("fid")) }) { Text("Get") }
    }
}

/** Transfers in progress (used by Updates and High speed transfer). */
@Composable fun Transfers() {
    rv(); val list = Net.xfers.values.toList().asReversed().take(6)
    if (list.isEmpty()) return
    Section("Transfers")
    Group {
        list.forEachIndexed { i, x ->
            if (i > 0) RowDivider(16.dp)
            val state = x.optString("state"); val pct = x.optInt("pct", 0)
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (x.optBoolean("out")) Icons.Filled.Upload else Icons.Filled.Download, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary); Spacer(Modifier.width(10.dp))
                    Text(x.optString("name"), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                    Text(when (state) { "done" -> "Done"; "failed" -> x.optString("note").ifEmpty { "Failed" }; else -> "$pct%" }, style = MaterialTheme.typography.labelMedium,
                        color = if (state == "failed") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (state == "active") LinearProgressIndicator(progress = { pct / 100f }, Modifier.fillMaxWidth().padding(top = 8.dp))
            }
        }
    }
}

@Composable fun HistCard(m: JSONObject) {
    rv(); val cs = MaterialTheme.colorScheme; val hid = m.getString("hid"); val mine = m.getString("from") == Net.myId; val st = Net.histState[hid]
    Box(Modifier.fillMaxWidth().padding(vertical = 6.dp), contentAlignment = Alignment.Center) {
        Surface(shape = MaterialTheme.shapes.medium, color = cs.surfaceVariant) {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.History, null, Modifier.size(18.dp), tint = cs.onSurfaceVariant); Spacer(Modifier.width(8.dp))
                Text(if (mine) "You shared ${m.optInt("count")} messages" else "${m.optString("fromName")} shared ${m.optInt("count")} messages", style = MaterialTheme.typography.bodySmall)
                if (!mine) when (st) {
                    "done" -> { Spacer(Modifier.width(8.dp)); Icon(Icons.Filled.Done, "Added", Modifier.size(18.dp), tint = cs.secondary) }
                    "receiving" -> { Spacer(Modifier.width(8.dp)); CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp) }
                    else -> TextButton({ Net.acceptGroupHistory(hid) }) { Text("Add") }
                }
            }
        }
    }
}

/** Where to forward a message: groups first, then people. */
@Composable fun ForwardDialog(text: String, close: () -> Unit) {
    val groups = Net.groups.values.filter { it.getString("id") in Net.joined && it.optString("type") != "audio" }
    val people = Net.knownUsers().entries.toList()
    AlertDialog(onDismissRequest = close, confirmButton = { TextButton(close) { Text("Cancel") } }, title = { Text("Forward to") },
        text = { LazyColumn(Modifier.heightIn(max = 380.dp)) {
            items(groups) { g -> Row(Modifier.fillMaxWidth().clickable { Net.sendGroupMsg(g.getString("id"), text, true); close() }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) { GroupAvatar(g.getString("name"), false, 36.dp); Spacer(Modifier.width(12.dp)); Text(g.getString("name")) } }
            items(people) { (id, n) -> Row(Modifier.fillMaxWidth().clickable { Net.sendDm(id, text, true); close() }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) { Avatar(n, 36.dp, Net.online(id)); Spacer(Modifier.width(12.dp)); Text(n) } }
            if (groups.isEmpty() && people.isEmpty()) item { Text("Nobody to forward to yet") }
        } })
}

// ---------------------------------------------------------------- people
@Composable fun PersonRow(id: String, name: String, sub: String, onClick: (() -> Unit)?, trailing: @Composable RowScope.() -> Unit = {}) {
    rv()
    ListRow(name, sub, onClick, leading = { Avatar(name, 46.dp, Net.online(id)) }, trailing = trailing)
}

@Composable fun PeopleTab(openDm: (String) -> Unit) {
    rv(); val cs = MaterialTheme.colorScheme; val ctx = LocalContext.current; val gate = LocalNeeds.current
    val vis = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { }
    val users = Net.knownUsers()
    val reach = Mesh.reachable()
    val nearby = users.keys.filter { Net.online(it) }.sortedBy { reach[it]?.second ?: 0 }
    val friends = Net.friends.keys.filter { it !in nearby }
    val met = users.keys.filter { it !in nearby && !Net.friends.containsKey(it) }.take(30)
    val wfd = WifiDirect.devices.filter { d -> !Net.online(d.id) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item { TabTitle("People") { IconButton({ gate.ask(listOf(Need.NEARBY, Need.BLUETOOTH), "Turn on Bluetooth to be found") { vis.launch(Bt.discoverableIntent()) } }) { Icon(Icons.Filled.Visibility, "Let nearby phones find me") } } }
        item { ConnectionStrip() }
        if (nearby.isEmpty() && wfd.isEmpty()) item {
            Empty(Icons.Filled.People, "Nobody nearby yet", "People with Network show up here when they're close.") {
                OutlinedButton({ gate.ask(listOf(Need.NEARBY, Need.BLUETOOTH), "Turn on Bluetooth to be found") { vis.launch(Bt.discoverableIntent()) } }) { Text("Let phones find me") }
            }
        }
        if (nearby.isNotEmpty()) {
            item { PeopleLabel("Nearby now") }
            item {
                Group(Modifier.padding(horizontal = 16.dp)) {
                    nearby.forEachIndexed { i, id ->
                        if (i > 0) RowDivider(76.dp)
                        val n = users[id] ?: "Someone"
                        PersonRow(id, n, if (Net.near(id)) "Nearby" else "Through others", { openDm(id) }) {
                            FilledTonalIconButton({ openDm(id) }) { Icon(Icons.AutoMirrored.Filled.Chat, "Message $n", Modifier.size(20.dp)) }
                            CallButton(id, n)
                        }
                    }
                }
            }
        }
        if (wfd.isNotEmpty()) {
            item { PeopleLabel("Phones over Wi-Fi Direct") }
            item {
                Group(Modifier.padding(horizontal = 16.dp)) {
                    wfd.forEachIndexed { i, d ->
                        if (i > 0) RowDivider(76.dp)
                        ListRow(d.name, if (WifiDirect.state == "connecting") "Connecting…" else "Running Network", leading = { IconTile(Icons.Filled.Wifi, cs.secondaryContainer, cs.secondary, 46.dp) }) {
                            Button({ gate.ask(Needs.direct(), "Connect over Wi-Fi Direct") { WifiDirect.connect(d.addr) } }, enabled = WifiDirect.state != "connecting") { Text("Connect") }
                        }
                    }
                }
            }
        }
        if (friends.isNotEmpty()) {
            item { PeopleLabel("Friends") }
            item {
                Group(Modifier.padding(horizontal = 16.dp)) {
                    friends.forEachIndexed { i, id -> if (i > 0) RowDivider(76.dp); PersonRow(id, Net.friends[id] ?: "Someone", "Away", { openDm(id) }) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = cs.onSurfaceVariant) } }
                }
            }
        }
        if (met.isNotEmpty()) {
            item { PeopleLabel("People you've met") }
            item {
                Group(Modifier.padding(horizontal = 16.dp)) {
                    met.forEachIndexed { i, id ->
                        if (i > 0) RowDivider(76.dp)
                        val n = users[id] ?: "Someone"
                        PersonRow(id, n, "Away", { openDm(id) }) { IconButton({ Net.addFriend(id, n) }) { Icon(Icons.Filled.PersonAdd, "Add friend", tint = cs.onSurfaceVariant) } }
                    }
                }
            }
        }
    }
}
@Composable private fun PeopleLabel(t: String) = Text(t, Modifier.padding(start = 20.dp, top = 16.dp, bottom = 8.dp), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

// ---------------------------------------------------------------- feed
@Composable fun FeedTab(dm: (String) -> Unit) {
    rv(); val cs = MaterialTheme.colorScheme
    var cf by remember { mutableStateOf<String?>(null) }; var draft by remember { mutableStateOf("") }
    val ctx = LocalContext.current
    val list = androidx.compose.foundation.lazy.rememberLazyListState()
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    var posted by remember { mutableIntStateOf(0) }
    LaunchedEffect(posted) { if (posted > 0) list.animateScrollToItem(0) }
    LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
        val changes = Net.ver   // read here, or the list isn't told that posts changed until the screen is opened again
        item { Box(Modifier.offset(x = (-16).dp)) { TabTitle("Feed") } }
        item {
            Panel(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.Top) {
                    Avatar(Net.myName, 40.dp); Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        TextField(draft, { draft = it }, Modifier.fillMaxWidth(), placeholder = { Text("Share something with people nearby") }, minLines = 2,
                            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                            colors = TextFieldDefaults.colors(focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent, focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent))
                        if (draft.isNotBlank()) Button({ Net.post(draft.trim()); draft = ""; focus.clearFocus(); posted++ }, Modifier.align(Alignment.End)) { Text("Post") }
                    }
                }
            }
        }
        if (Net.posts.isEmpty()) item { Empty(Icons.AutoMirrored.Filled.Article, "Nothing here yet", "Posts from people you meet stay here, even after they leave.") }
        items(Net.posts.values.sortedByDescending { it.getLong("t") }, key = { it.getString("id") }) { p ->
            rv()
            val by = p.getString("by"); val near = Net.online(by); val liked = Net.liked(p); val lc = Net.likeCount(p)
            val comments = p.getJSONArray("comments").objs()
            Panel(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                Column(Modifier.padding(start = 14.dp, end = 6.dp, top = 14.dp, bottom = 4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Avatar(p.getString("byName"), 40.dp, near); Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(if (by == Net.myId) "You" else p.getString("byName"), fontWeight = FontWeight.SemiBold)
                            Small(ago(p.getLong("t")))
                        }
                        if (by != Net.myId) {
                            val alert = by in Net.alerts
                            IconButton({
                                val name = p.getString("byName")
                                toast(ctx, if (!Net.toggleAlert(by)) "Alert for $name is off" else if (Net.near(by)) "$name is close now. You'll be told when they come back" else "You'll be told when $name is close")
                            }) { Icon(if (alert) Icons.Filled.NotificationsActive else Icons.Filled.NotificationsNone, if (alert) "Stop alerting me" else "Alert me when close", tint = if (alert) cs.primary else cs.onSurfaceVariant) }
                        }
                        if (by != Net.myId && !Net.friends.containsKey(by)) IconButton({ Net.addFriend(by, p.getString("byName")) }) { Icon(Icons.Filled.PersonAdd, "Add friend", tint = cs.onSurfaceVariant) }
                    }
                    Text(p.getString("text"), Modifier.padding(top = 10.dp, bottom = 6.dp, end = 8.dp), style = MaterialTheme.typography.bodyLarge)
                    if (comments.isNotEmpty()) Column(Modifier.fillMaxWidth().padding(end = 8.dp, top = 4.dp).clip(RoundedCornerShape(12.dp)).background(cs.surfaceVariant).padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        comments.forEach { c -> Text(buildAnnotatedString { withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(c.getString("name") + "  ") }; append(c.getString("text")) }, style = MaterialTheme.typography.bodyMedium) }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton({ Net.toggleLike(p.getString("id")) }) { Icon(if (liked) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder, "Like", tint = if (liked) Color(0xFFE11D48) else cs.onSurfaceVariant) }
                        if (lc > 0) Text("$lc", fontWeight = FontWeight.Medium, color = cs.onSurfaceVariant)
                        if (near && by != Net.myId) IconButton({ cf = p.getString("id") }) { Icon(Icons.Filled.ChatBubbleOutline, "Comment", tint = cs.onSurfaceVariant) }
                        Spacer(Modifier.weight(1f))
                        if (by != Net.myId) TextButton({ dm(by) }) { Text("Message") }
                    }
                }
            }
        }
    }
    cf?.let { id -> Ask("Comment", { Net.comment(id, it) }, { cf = null }, ok = "Send") }
}

// ---------------------------------------------------------------- extras
/** Parts of Network itself, reached from Extras. */
private class Feature(val key: String, val title: String, val icon: ImageVector, val color: Color)
private val features = listOf(
    Feature("fast", "High speed transfer", Icons.Filled.Bolt, Color(0xFF2952CC)),
    Feature("apps", "Send apps", Icons.Filled.Apps, Color(0xFFD97706)),
    Feature("calls", "Calls", Icons.Filled.Call, Color(0xFF16A34A)),
    Feature("media", "Media group", Icons.Filled.MusicNote, Color(0xFF7C3AED)),
    Feature("web", "Share by camera", Icons.Filled.QrCode2, Color(0xFF0E9F94)),
    Feature("updates", "Updates", Icons.Filled.SystemUpdate, Color(0xFF5F6B7E)))

/** Apps that come with Network, each with its own icon. */
private class ExtraApp(val key: String, val title: String, val sub: String, val icon: Int)
private val extraApps = listOf(
    ExtraApp("editor", "Video editor", "Cut, stack, crop and animate videos, pictures and sound", R.drawable.ic_app_editor),
    ExtraApp("anim", "Animation", "Draw frame by frame, on its own or over a video", R.drawable.ic_app_anim),
    ExtraApp("bg", "Background remover", "For pictures and videos", R.drawable.ic_app_bg),
    ExtraApp("audio", "Audio editor", "Turn a video into an audio file", R.drawable.ic_app_audio),
    ExtraApp("social", "Video downloader", "Save videos from YouTube, TikTok, Instagram, X, Facebook and more", R.drawable.ic_app_download),
    ExtraApp("status", "Status saver", "Save WhatsApp and WhatsApp Business statuses", R.drawable.ic_app_status),
    ExtraApp("cast", "Show on a PC", "Play something here and watch it on your computer", R.drawable.ic_app_cast),
    ExtraApp("net", "Internet sharing", "Browse with a nearby device's internet, or share yours", R.drawable.ic_app_internet),
    ExtraApp("guard", "Data Guard", "Control which apps use mobile data", R.drawable.ic_app_guard))

@Composable fun ExtrasTab(open: (String) -> Unit) {
    rv(); val cs = MaterialTheme.colorScheme
    val reach = Mesh.reachable().size
    fun sub(k: String) = when (k) {
        "fast" -> "Send big files straight to another phone over Wi-Fi"
        "apps" -> "Send installed apps"
        "calls" -> if (reach > 0) "$reach ${if (reach == 1) "person" else "people"} you can call now" else "Talk to anyone connected, even through others"
        "media" -> "Play audio on everyone's phone at once"
        "web" -> "Give the app or files to any phone with a QR code"
        else -> if (Updates.entries.isEmpty()) "You're up to date" else "${Updates.entries.size} newer version${if (Updates.entries.size == 1) "" else "s"} waiting"
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
        item { Box(Modifier.offset(x = (-16).dp)) { TabTitle("Extras") } }
        item { Section("Built in") }
        item {
            Group {
                features.forEachIndexed { i, f ->
                    if (i > 0) RowDivider()
                    SettingRow(f.icon, f.title, sub(f.key), { open(f.key) }, iconTint = f.color) {
                        if (f.key == "updates" && Updates.entries.isNotEmpty()) Badge { Text("${Updates.entries.size}") }
                        else Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = cs.onSurfaceVariant)
                    }
                }
            }
        }
        item { Section("Apps") }
        item {
            Group {
                extraApps.forEachIndexed { i, a ->
                    if (i > 0) RowDivider(84.dp)
                    Row(Modifier.fillMaxWidth().clickable { open(a.key) }.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Image(painterResource(a.icon), null, Modifier.size(54.dp))
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(a.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(a.sub, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        Spacer(Modifier.width(10.dp))
                        FilledTonalButton({ open(a.key) }, contentPadding = PaddingValues(horizontal = 18.dp), modifier = Modifier.height(36.dp)) { Text("Open") }
                    }
                }
            }
        }
    }
}

@Composable fun ToolScreen(key: String, openChat: (String) -> Unit, back: () -> Unit) {
    when (key) {
        "media" -> AudioTab({ openChat("g:$it") }, back)
        "calls" -> CallsScreen(back)
        "apps" -> AppShareScreen(back)
        "fast" -> HighSpeedScreen(back)
        "web" -> WebShareScreen(back)
        "updates" -> UpdatesScreen(back)
        "audio" -> AudioEditorScreen(back)
        "cast" -> CastScreen(back)
        "status" -> StatusSaverScreen(back)
        "social" -> SocialDownloaderScreen(back)
        "bg" -> BgRemoverScreen(back)
        "net" -> InternetSharingScreen(back)
        else -> back()
    }
}

// ---------------------------------------------------------------- me
@Composable fun MeTab(open: (String) -> Unit) {
    rv(); val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme; val gate = LocalNeeds.current; Needs.tick
    var rn by remember { mutableStateOf(false) }; var ipDlg by remember { mutableStateOf(false) }
    val vis = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { }
    val bt = Net.btOn(); val wifi = wifiOn(ctx)
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
        item { Box(Modifier.offset(x = (-16).dp)) { TabTitle("Me") } }
        item {
            Group {
                Row(Modifier.clickable { rn = true }.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Avatar(Net.myName, 60.dp); Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(Net.myName, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Small(if (Needs.radioPerms(ctx) && (bt || wifi)) "Visible to people nearby" else "Not visible right now")
                    }
                    FilledTonalIconButton({ rn = true }) { Icon(Icons.Filled.Edit, "Change name", Modifier.size(20.dp)) }
                }
            }
        }
        item { Section("Connections") }
        item {
            Group {
                SettingRow(if (bt) Icons.Filled.Bluetooth else Icons.Filled.BluetoothDisabled, "Bluetooth", if (bt) "On" else "Off") {
                    if (bt) Icon(Icons.Filled.CheckCircle, "On", tint = Online) else Button({ gate.fix(Need.BLUETOOTH) }, contentPadding = PaddingValues(horizontal = 16.dp)) { Text("Turn on") }
                }
                RowDivider()
                SettingRow(if (wifi) Icons.Filled.Wifi else Icons.Filled.WifiOff, "Wi-Fi", if (wifi) "On" else if (Hotspot.on) "Your hotspot is on, and Network uses that" else "Off · faster transfers need it") {
                    if (wifi || Hotspot.on) Icon(Icons.Filled.CheckCircle, "On", tint = Online) else Button({ gate.fix(Need.WIFI) }, contentPadding = PaddingValues(horizontal = 16.dp)) { Text("Turn on") }
                }
                RowDivider()
                SettingRow(Icons.Filled.WifiTethering, "Wi-Fi Direct", when {
                    !WifiDirect.enabled -> "Off"
                    Hotspot.on -> "Resting while your hotspot is on"
                    WifiDirect.waiting() -> "Connecting to phones nearby…"
                    WifiDirect.inGroup -> "Connected"
                    !wifi -> "Needs Wi-Fi"
                    WifiDirect.state == "connecting" -> "Connecting…"
                    WifiDirect.devices.isNotEmpty() -> "${WifiDirect.devices.size} phone${if (WifiDirect.devices.size == 1) "" else "s"} found"
                    WifiDirect.state == "unavailable" -> "Not supported on this phone"
                    else -> "Connects phones with no shared Wi-Fi"
                }, iconTint = cs.secondary) {
                    Switch(WifiDirect.enabled, { on ->
                        if (on) gate.ask(Needs.direct(), "Wi-Fi Direct needs these") { WifiDirect.turn(true); startNet(ctx); Net.ver++ } else { WifiDirect.turn(false); Net.ver++ }
                    })
                }
                RowDivider()
                // Bluetooth LE beacon + Wi-Fi Aware: what keeps finding people while Network is closed or the toggles are off
                val awareOn = Aware.state == "ready" || Aware.state == "linked"
                val found = listOfNotNull(if (Ble.scanning) "Bluetooth LE" else null, if (awareOn) "Wi-Fi Aware" else null)
                val near = Ble.nearCount()
                val what = found.joinToString(" + ")
                SettingRow(Icons.Filled.Radar, "Background search", when {
                    found.isEmpty() && !bt && !Ble.scanAlways() -> "Off while Bluetooth is off · turn on Bluetooth scanning in Location settings"
                    found.isEmpty() -> "Off"
                    near > 0 -> "$what · $near ${if (near == 1) "person" else "people"} running Network nearby"
                    Ble.scanAlways() -> "$what · keeps listening with Bluetooth off"
                    else -> "$what · stops when Bluetooth is off unless Bluetooth scanning is on in Location settings"
                }, iconTint = cs.secondary) {
                    if (!Ble.scanAlways())
                        TextButton({ try { ctx.startActivity(Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)) } catch (_: Exception) {} }) { Text("Settings") }
                }
                RowDivider()
                SettingRow(Icons.Filled.Visibility, "Let nearby phones find me", "Visible over Bluetooth for 5 minutes",
                    { gate.ask(listOf(Need.NEARBY, Need.BLUETOOTH), "Turn on Bluetooth to be found") { vis.launch(Bt.discoverableIntent()) } })
                RowDivider()
                SettingRow(Icons.Filled.Computer, "Connect to a computer", "Same Wi-Fi connects by itself; or enter its address", { ipDlg = true }, iconTint = Color(0xFF0369A1))
            }
        }
        item { Section("Files") }
        item {
            Group {
                SettingRow(Icons.Filled.Folder, "Received files", if (Net.received.isEmpty()) null else "${Net.received.size}", { open("received") }, iconTint = Color(0xFFD97706))
                RowDivider()
                SettingRow(Icons.Filled.QrCode2, "Share or scan a QR code", null, { open("qr") }, iconTint = cs.secondary)
                if (!rootOk()) {
                    RowDivider()
                    SettingRow(Icons.Filled.FolderOpen, "Save files to a Networkapp folder", "Otherwise they go to Download", null, iconTint = Color(0xFFD97706)) {
                        TextButton({ gate.fix(Need.FILES) }) { Text("Allow") }
                    }
                }
            }
        }
        item { Section("More") }
        item {
            Group {
                SettingRow(Icons.Filled.NotificationsActive, "Ring for calls", if (Mesh.ringIncoming) "Calls ring until you answer" else "Calls connect straight away", iconTint = Color(0xFF16A34A)) {
                    Switch(Mesh.ringIncoming, { Mesh.setRing(it) })
                }
                RowDivider()
                SettingRow(Icons.Filled.History, "Activity", if (Net.incoming.isNotEmpty()) "${Net.incoming.size} new" else null, { open("activity") }, iconTint = cs.onSurfaceVariant)
                RowDivider()
                SettingRow(Icons.Filled.SystemUpdate, "Updates", if (Updates.entries.isNotEmpty()) "New version available" else "Version 1.${Updates.version()}", { open("updates") }, iconTint = cs.onSurfaceVariant)
            }
        }
    }
    if (ipDlg) Ask("Computer's address", { Net.connectIp(it); toast(ctx, "Connecting…") }, { ipDlg = false }, hint = "e.g. 192.168.1.20", ok = "Connect")
    if (rn) Ask("Your name", { Net.rename(it) }, { rn = false }, initial = Net.myName, ok = "Save")
}

@Composable fun MePage(key: String, back: () -> Unit) {
    when (key) {
        "received" -> ReceivedScreen(back)
        "qr" -> QrScreen(back)
        "activity" -> ActivityScreen(back)
        "updates" -> UpdatesScreen(back)
        else -> back()
    }
}

@Composable fun ReceivedScreen(back: () -> Unit) {
    rv()
    val list = Net.received.toList().asReversed()
    Column(Modifier.fillMaxSize()) {
        Header("Received files", if (rootOk()) "Saved in /Networkapp" else "Saved in Download/Networkapp", back)
        if (list.isEmpty()) Empty(Icons.Filled.Folder, "No files yet", "Files people send you show up here.")
        LazyColumn(contentPadding = PaddingValues(vertical = 4.dp)) { items(list) { FileRow(it) } }
    }
}

@Composable fun QrScreen(back: () -> Unit) {
    rv(); val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme
    var qrImg by remember { mutableStateOf<ImageBitmap?>(null) }; var qrCount by remember { mutableIntStateOf(1) }
    val share = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { us -> if (us.isNotEmpty()) Net.shareWithNetwork(us) { s -> if (s.isEmpty()) toast(ctx, "Couldn't read those files") else { qrImg = qr(s); qrCount = s.substringAfterLast('/').split(',').size } } }
    val scan = rememberLauncherForActivityResult(ScanContract()) { r -> r.contents?.let { toast(ctx, Net.collect(it)) } }
    Column(Modifier.fillMaxSize()) {
        Header("QR codes", null, back)
        LazyColumn(contentPadding = PaddingValues(16.dp)) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button({ share.launch(arrayOf("*/*")) }, Modifier.weight(1f).height(52.dp)) { Icon(Icons.Filled.QrCode2, null); Spacer(Modifier.width(8.dp)); Text("Share files") }
                    OutlinedButton({ scan.launch(ScanOptions().setOrientationLocked(false).setBeepEnabled(false).setPrompt("Scan a Network QR code")) }, Modifier.weight(1f).height(52.dp)) {
                        Icon(Icons.Filled.QrCodeScanner, null); Spacer(Modifier.width(8.dp)); Text("Scan")
                    }
                }
            }
            if (Net.qrShares.isNotEmpty()) item { Section("Sharing now") }
            items(Net.qrSets()) { set ->
                val first = set.first().getString("fid")
                ListRow(if (set.size == 1) set[0].getString("name") else "${set.size} files", if (set.size > 1) set.joinToString(", ") { it.getString("name") } else null,
                    leading = { IconTile(Icons.Filled.QrCode2, cs.secondaryContainer, cs.secondary, 40.dp) }) {
                    IconButton({ qrImg = qr(Net.qrText(first)); qrCount = set.size }) { Icon(Icons.Filled.QrCode, "Show code") }
                    IconButton({ Net.stopQrSet(first) }) { Icon(Icons.Filled.Close, "Stop sharing") }
                }
            }
            item { Transfers() }
        }
    }
    qrImg?.let { img ->
        AlertDialog(onDismissRequest = { qrImg = null }, confirmButton = { TextButton({ qrImg = null }) { Text("Done") } },
            title = { Text(if (qrCount > 1) "$qrCount files" else "Scan to get the file") },
            text = { Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Image(img, "QR code", Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(12.dp)))
                Small("Scan from Network → Me → QR codes. Keep Network open until it's done.", Modifier.padding(top = 10.dp))
            } })
    }
}

@Composable fun ActivityScreen(back: () -> Unit) {
    rv(); val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme; var del by remember { mutableStateOf(false) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { u -> u?.let { ctx.contentResolver.openOutputStream(it)?.use { o -> o.write(Net.historyJson().toByteArray()) } } }
    val load = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> u?.let { try { Net.loadHistory(ctx.contentResolver.openInputStream(it)!!.bufferedReader().readText()) } catch (_: Exception) { toast(ctx, "That isn't an activity file") } } }
    var menu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        Header("Activity", null, back) {
            Box {
                IconButton({ menu = true }) { Icon(Icons.Filled.MoreVert, "More") }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem({ Text("Save a copy") }, { menu = false; save.launch("network-activity.json") })
                    DropdownMenuItem({ Text("Load a copy") }, { menu = false; load.launch(arrayOf("*/*")) })
                    DropdownMenuItem({ Text("Clear") }, { menu = false; del = true })
                }
            }
        }
        LazyColumn(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
            items(Net.incoming.toList()) { h ->
                Panel(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("${h.getString("from")} shared their activity", fontWeight = FontWeight.SemiBold)
                            Small("${h.getJSONArray("entries").length()} entries")
                        }
                        TextButton({ Net.rejectHistory(h.getString("id")) }) { Text("Ignore") }
                        Button({ Net.acceptHistory(h.getString("id")) }) { Text("Add") }
                    }
                }
            }
            if (Net.history.isEmpty()) item { Empty(Icons.Filled.History, "No activity yet") }
            items(Net.sortedHistory().asReversed(), key = { it.getString("id") }) {
                Row(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                    Text(it.getString("text"), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Small(fmt(it.getLong("t")), Modifier.padding(start = 12.dp))
                }
                HorizontalDivider(color = cs.outlineVariant)
            }
        }
    }
    if (del) AlertDialog(onDismissRequest = { del = false }, title = { Text("Clear activity?") }, text = { Text("This can't be undone.") },
        confirmButton = { TextButton({ Net.clearHistory(); del = false }) { Text("Clear", color = cs.error) } }, dismissButton = { TextButton({ del = false }) { Text("Cancel") } })
}

// ---------------------------------------------------------------- media rooms
@Composable fun AudioTab(open: (String) -> Unit, back: (() -> Unit)? = null) {
    rv(); var dlg by remember { mutableStateOf(false) }
    val rooms = Net.groups.values.filter { it.optString("type") == "audio" }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Header("Media groups", "Play audio on everyone's phone at once", back)
            if (rooms.isEmpty()) Empty(Icons.Filled.MusicNote, "No media groups yet", "Create one and invite people nearby.")
            LazyColumn(contentPadding = PaddingValues(bottom = 96.dp)) {
                items(rooms, key = { it.getString("id") }) { g ->
                    val id = g.getString("id"); val j = id in Net.joined
                    ListRow(g.getString("name"), "${Net.members(id).size} members", if (j) ({ open(id) }) else null, leading = { GroupAvatar(g.getString("name"), true, 48.dp) }) {
                        if (!j) FilledTonalButton({ Net.join(id); open(id) }) { Text("Join") } else Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        ExtendedFloatingActionButton(onClick = { dlg = true }, modifier = Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(16.dp),
            icon = { Icon(Icons.Filled.Add, null) }, text = { Text("New media group") })
    }
    if (dlg) Ask("Media group name", { Net.createGroup(it, null, "audio") }, { dlg = false }, ok = "Create")
}

@Composable fun AudioRoom(gid: String, back: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(250); tick++ } }
    // the room re-draws on every change and four times a second (countdowns, buffering and playback move on their own)
    val v = Net.ver; val liveTick = tick
    var here by remember { mutableStateOf(true) }; var low by remember { mutableStateOf(false) }; var leaveDlg by remember { mutableStateOf(false) }; var opts by remember { mutableStateOf(false) }
    val ctx = LocalContext.current
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) Net.audioStart(gid, u, here, false, low) { toast(ctx, it) } }
    val pickVideo = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) Net.audioStart(gid, u, here, true, low) { toast(ctx, it) } }
    val g = Net.groups[gid] ?: return
    val others = Net.presentOthers(gid)
    val cur = Net.aus.values.lastOrNull { it.optString("g") == gid }
    val joined = Net.joined.contains(gid)
    Column(Modifier.fillMaxSize()) {
        Header(g.getString("name"), "${others.size + 1} listening", back) {
            Box {
                IconButton({ opts = true }) { Icon(Icons.Filled.MoreVert, "More") }
                DropdownMenu(opts, { opts = false }) {
                    DropdownMenuItem({ Text("Leave media group") }, { opts = false; leaveDlg = true }, leadingIcon = { Icon(Icons.AutoMirrored.Filled.ExitToApp, null) })
                }
            }
        }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp)) {
            val _lt = liveTick + v
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    (listOf(Net.myName) + others.values).take(8).forEach { Avatar(it, 40.dp) }
                }
                Small((listOf("You") + others.values).joinToString(", "), Modifier.padding(top = 8.dp))
                if (!joined) Button({ Net.join(gid) }, Modifier.fillMaxWidth().padding(top = 12.dp)) { Text("Join") }
            }
            if (cur != null) item { AudioCard(cur, liveTick) }
            item {
                Spacer(Modifier.height(16.dp))
                Button({ pick.launch(arrayOf("audio/*")) }, Modifier.fillMaxWidth().height(52.dp), enabled = joined) { Icon(Icons.Filled.MusicNote, null); Spacer(Modifier.width(8.dp)); Text("Play a song") }
                OutlinedButton({ pickVideo.launch(arrayOf("video/*")) }, Modifier.fillMaxWidth().padding(top = 8.dp).height(48.dp), enabled = joined) { Icon(Icons.Filled.Movie, null); Spacer(Modifier.width(8.dp)); Text("Play a video's sound") }
                Spacer(Modifier.height(12.dp))
                Group {
                    SettingRow(Icons.AutoMirrored.Filled.VolumeUp, "Play on this phone too", null) { Switch(here, { here = it }) }
                    RowDivider()
                    SettingRow(Icons.Filled.NetworkCheck, "Slow connection mode", "Smaller, mono sound") { Switch(low, { low = it }) }
                }
            }
        }
    }
    if (leaveDlg) AlertDialog(onDismissRequest = { leaveDlg = false }, title = { Text("Leave this media group?") }, text = { Text("You can join again later.") },
        confirmButton = { TextButton({ Net.leaveGroup(gid); leaveDlg = false; back() }) { Text("Leave", color = cs.error) } }, dismissButton = { TextButton({ leaveDlg = false }) { Text("Cancel") } })
}

private fun mmss(ms: Long): String { val s = ms / 1000; return "%d:%02d".format(s / 60, s % 60) }

@Composable fun AudioCard(au: JSONObject, tick: Int) {
    val cs = MaterialTheme.colorScheme; val fid = au.getString("fid"); val state = au.optString("state"); val mine = au.optBoolean("mine")
    val left = Net.startLocal(au) - System.currentTimeMillis()
    Panel(Modifier.fillMaxWidth().padding(top = 16.dp)) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconTile(if (au.optBoolean("video")) Icons.Filled.Movie else Icons.Filled.GraphicEq, Color(0xFF7C3AED).copy(alpha = 0.12f), Color(0xFF7C3AED), 44.dp); Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(au.getString("name"), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Small(if (mine) "Started by you" else "From ${au.optString("byName")}")
                }
            }
            if (mine && au.optBoolean("video") && au.optBoolean("here") && state != "error") { Spacer(Modifier.height(12.dp)); VideoSurface(au) }
            Spacer(Modifier.height(14.dp))
            val heading = when {
                state == "error" -> au.optString("err", "Can't play this file")
                state == "stopped" -> "Stopped"
                state == "done" -> "Finished"
                state == "preparing" -> "Getting ready…"
                state == "sending" -> "Sending to everyone…"
                state == "receiving" -> "Getting ready… ${au.optInt("pct")}%"
                state == "ready" -> "Ready"
                state == "scheduled" && left > 0 -> "Starts in ${(left + 999) / 1000}s"
                else -> "Playing"
            }
            Text(heading, style = MaterialTheme.typography.titleLarge, color = if (state == "error") cs.error else cs.onSurface)
            val dur = Net.durationMs(au)
            if (dur > 0 && (state == "playing" || state == "done" || (state == "scheduled" && left <= 0))) {
                val el = if (state == "done") dur else (System.currentTimeMillis() - Net.startLocal(au)).coerceIn(0L, dur)
                LinearProgressIndicator(progress = { el / dur.toFloat() }, Modifier.fillMaxWidth().padding(top = 12.dp))
                Row(Modifier.fillMaxWidth().padding(top = 4.dp)) { Small(mmss(el)); Spacer(Modifier.weight(1f)); Small(mmss(dur)) }
            }
            if (!mine && state == "receiving") LinearProgressIndicator(progress = { au.optInt("pct") / 100f }, Modifier.fillMaxWidth().padding(top = 10.dp))
            if (mine && state == "sending") {
                val targets = Net.auTargets[fid].orEmpty(); val acks = Net.auAcks[fid].orEmpty()
                val ready = targets.keys.count { it in acks }
                Small("$ready of ${targets.size} ready", Modifier.padding(top = 8.dp))
                LinearProgressIndicator(progress = { if (targets.isEmpty()) 0f else ready / targets.size.toFloat() }, Modifier.fillMaxWidth().padding(vertical = 8.dp))
                Row {
                    Button({ Net.audioGoNow(fid) }, enabled = acks.isNotEmpty()) { Text("Start now") }
                    Spacer(Modifier.width(8.dp)); TextButton({ Net.audioStopAll(fid) }) { Text("Cancel") }
                }
            }
            if (state == "scheduled" || state == "playing")
                OutlinedButton({ Net.audioStopAll(fid) }, Modifier.padding(top = 12.dp)) { Icon(Icons.Filled.Stop, null); Spacer(Modifier.width(8.dp)); Text("Stop for everyone") }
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
