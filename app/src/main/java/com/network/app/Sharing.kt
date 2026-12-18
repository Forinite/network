package com.network.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

/**
 * What other apps hand to Network:
 *  - "Share" (ACTION_SEND / SEND_MULTIPLE) from any app, for any file. Picking plain "Network" shows the QR for the file(s);
 *    picking one of the group shortcuts (see ShareTargets) shares straight into that group, like WhatsApp's contact row.
 *  - "Open with" (ACTION_VIEW) on an audio file: choose which audio room plays it.
 */
object Incoming {
    class Share(val uris: List<Uri>, val group: String?)
    class Open(val uri: Uri)
    const val ACTION_OPEN_GROUP = "com.network.app.OPEN_GROUP"

    var share by mutableStateOf<Share?>(null)
    var open by mutableStateOf<Open?>(null)
    var goGroup by mutableStateOf<String?>(null)

    @Suppress("DEPRECATION")
    fun handle(c: Context, i: Intent?) {
        i ?: return
        when (i.action) {
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
                val uris = ArrayList<Uri>()
                if (i.action == Intent.ACTION_SEND) {
                    (if (android.os.Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.let { uris.add(it) }
                } else {
                    (if (android.os.Build.VERSION.SDK_INT >= 33) i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) else i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM))?.let { uris.addAll(it) }
                }
                if (uris.isEmpty()) { Toast.makeText(c, "Network shares files. Nothing to send here.", Toast.LENGTH_LONG).show(); return }
                val gid = i.getStringExtra(Intent.EXTRA_SHORTCUT_ID)?.takeIf { it.startsWith("g:") }?.removePrefix("g:")
                share = Share(uris, gid)
            }
            Intent.ACTION_VIEW -> i.data?.let { open = Open(it) }
            ACTION_OPEN_GROUP -> goGroup = i.getStringExtra("gid")
            CallAlerts.ACTION -> CallAlerts.handle(i.getStringExtra("op"))
        }
    }
}

/** Publishes one sharing shortcut per joined group / audio room, so they appear in the system share sheet. */
object ShareTargets {
    const val CATEGORY = "com.network.app.category.SHARE_TARGET"
    private val h = Handler(Looper.getMainLooper())
    private val job = Runnable { publish() }
    private var sig = ""
    private val colors = listOf(0xFF2563EB, 0xFF0E9F94, 0xFF7C3AED, 0xFFD97706, 0xFFDB2777, 0xFF059669, 0xFF4F46E5)

    /** Called whenever anything changes; waits a moment so a burst of changes publishes once. */
    fun refresh() { h.removeCallbacks(job); h.postDelayed(job, 1500) }

    private fun label(g: org.json.JSONObject): String {
        val par = g.optString("parent"); val pg = if (par.isNotEmpty()) Net.groups[par] else null
        return (if (pg != null) pg.optString("name") + " › " else "") + g.optString("name") + if (g.optString("type") == "audio") " (media)" else ""
    }
    private fun avatar(name: String, audio: Boolean): IconCompat {
        val s = 128; val b = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888); val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = colors[(name.hashCode() and 0x7fffffff) % colors.size].toInt(); c.drawCircle(s / 2f, s / 2f, s / 2f, p)
        p.color = android.graphics.Color.WHITE; p.textSize = s * 0.5f; p.textAlign = Paint.Align.CENTER; p.isFakeBoldText = true
        val t = if (audio) "♪" else name.trim().take(1).uppercase().ifEmpty { "?" }
        c.drawText(t, s / 2f, s / 2f - (p.descent() + p.ascent()) / 2f, p)
        return IconCompat.createWithBitmap(b)
    }

    private fun publish() {
        try {
            val ctx = Net.app
            // most recently active first, like a chat list
            fun last(gid: String) = Net.msgs.values.filter { it.optString("g") == gid }.maxOfOrNull { it.optLong("t") } ?: Net.groups[gid]?.optLong("since") ?: 0L
            val gs = Net.joined.mapNotNull { Net.groups[it] }.sortedByDescending { last(it.getString("id")) }
                .take(maxOf(1, minOf(ShortcutManagerCompat.getMaxShortcutCountPerActivity(ctx), 8)))
            val key = gs.joinToString("|") { it.getString("id") + ":" + label(it) }
            if (key == sig) return; sig = key
            val list = gs.mapIndexed { n, g ->
                val id = g.getString("id"); val name = label(g)
                ShortcutInfoCompat.Builder(ctx, "g:$id")
                    .setShortLabel(name.take(24)).setLongLabel(name)
                    .setIcon(avatar(g.optString("name"), g.optString("type") == "audio"))
                    .setIntent(Intent(ctx, MainActivity::class.java).setAction(Incoming.ACTION_OPEN_GROUP).putExtra("gid", id))
                    .setCategories(setOf(CATEGORY)).setLongLived(true).setRank(n).build()
            }
            ShortcutManagerCompat.setDynamicShortcuts(ctx, list)
        } catch (_: Exception) {}
    }
}

private fun toast(c: Context, s: String) = Toast.makeText(c, s, Toast.LENGTH_LONG).show()

/** Shown when the person picked Network (or a group row) in another app's share sheet. */
@Composable fun ShareScreen(sh: Incoming.Share, openGroup: (String) -> Unit, done: () -> Unit) {
    val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme
    BackHandler { done() }
    val codes = remember { mutableStateListOf<Triple<String, String, ImageBitmap>>() }   // fid, name, QR
    val scan = rememberLauncherForActivityResult(ScanContract()) { r -> r.contents?.let { toast(ctx, Net.collect(it)) } }
    var handled by remember { mutableStateOf(false) }
    val target = sh.group?.let { Net.groups[it] }?.takeIf { sh.group in Net.joined }

    fun toGroup(gid: String) {
        val g = Net.groups[gid] ?: return
        if (g.optString("type") == "audio") {
            val u = sh.uris.first(); val video = ctx.contentResolver.getType(u)?.startsWith("video/") == true
            Net.audioStart(gid, u, true, video, false) { toast(ctx, it) }
        } else sh.uris.forEach { Net.shareToGroup(gid, it) { m -> toast(ctx, m) } }
        openGroup(gid)
    }

    LaunchedEffect(Unit) {
        if (handled) return@LaunchedEffect; handled = true
        if (target != null) { toGroup(target.getString("id")); return@LaunchedEffect }
        // default target: put the file(s) on the Network and show ONE QR code for all of them
        Net.shareWithNetwork(sh.uris) { s ->
            if (s.isEmpty()) toast(ctx, "Couldn't read ${if (sh.uris.size == 1) "that file" else "those files"}")
            else {
                val fids = s.substringAfterLast('/').split(',')
                val label = if (fids.size == 1) Net.qrShares[fids[0]]?.optString("name") ?: "file" else "${fids.size} files: " + fids.joinToString(", ") { Net.qrShares[it]?.optString("name") ?: "file" }
                codes.add(Triple(fids[0], label, qr(s)))
            }
        }
    }
    if (target != null) return   // already forwarded to the group

    Column(Modifier.fillMaxSize()) {
        Header("Share with Network", "${sh.uris.size} file(s)", done)
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp)) {
            if (codes.isEmpty()) item { Text("Preparing…", color = cs.onSurfaceVariant) }
            items(codes.toList(), key = { it.first }) { (_, name, img) ->
                Panel(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
                    Column(Modifier.padding(14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(name, fontWeight = FontWeight.Bold, maxLines = 2)
                        Image(img, "QR code", Modifier.padding(top = 10.dp).fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(12.dp)))
                        Text("Ask the other person to open Network → Me → Scan QR. One scan gets every file. Keep this app open until they have them.",
                            Modifier.padding(top = 10.dp), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                }
            }
            item {
                OutlinedButton({ scan.launch(ScanOptions().setOrientationLocked(false).setBeepEnabled(false).setPrompt("Scan a Network QR code")) }, Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.QrCodeScanner, null); Spacer(Modifier.width(8.dp)); Text("Scan a QR code instead")
                }
                val mine = Net.groups.values.filter { it.getString("id") in Net.joined }
                if (mine.isNotEmpty()) Section("Or send to a group")
                mine.forEach { g ->
                    val gid = g.getString("id")
                    Panel(Modifier.fillMaxWidth().padding(vertical = 3.dp).clickable {
                        codes.forEach { Net.stopQrSet(it.first) }; toGroup(gid)
                    }) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Avatar(g.optString("name"), 36.dp); Spacer(Modifier.width(12.dp))
                            Text(g.optString("name") + if (g.optString("type") == "audio") " · media group" else "", fontWeight = FontWeight.SemiBold, maxLines = 1)
                        }
                    }
                }
                Button({ done() }, Modifier.fillMaxWidth().padding(top = 16.dp)) { Text("Done") }
            }
        }
    }
}

/** "Open with → Network" on an audio file: pick the audio room that should play it for everyone. */
@Composable fun OpenAudioScreen(op: Incoming.Open, openGroup: (String) -> Unit, done: () -> Unit) {
    val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme; val v = Net.ver
    BackHandler { done() }
    var dlg by remember { mutableStateOf(false) }
    val rooms = Net.groups.values.filter { it.optString("type") == "audio" && it.getString("id") in Net.joined }
    val fileName = remember(op.uri) {
        var n = op.uri.lastPathSegment ?: "audio"
        try { ctx.contentResolver.query(op.uri, null, null, null, null)?.use { c -> if (c.moveToFirst()) { val i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME); if (i >= 0) n = c.getString(i) } } } catch (_: Exception) {}
        n
    }
    Column(Modifier.fillMaxSize()) {
        Header("Play in a media group", fileName, done)
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp)) {
            if (rooms.isEmpty()) item { Empty(Icons.Filled.MusicNote, "No media group yet", "Create one, and ask the others to join it. Then open the audio again.") }
            items(rooms, key = { it.getString("id") }) { g ->
                val gid = g.getString("id"); val here = Net.presentOthers(gid).size
                Panel(Modifier.fillMaxWidth().padding(vertical = 3.dp).clickable {
                    Net.audioStart(gid, op.uri, true, false, false) { toast(ctx, it) }; openGroup(gid)
                }) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.MusicNote, null, tint = cs.primary); Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(g.optString("name"), fontWeight = FontWeight.SemiBold, maxLines = 1)
                            Text(if (here > 0) "$here other(s) here now" else "Nobody else here right now", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                        }
                    }
                }
            }
            item {
                OutlinedButton({ dlg = true }, Modifier.fillMaxWidth().padding(top = 10.dp)) { Icon(Icons.Filled.Add, null); Spacer(Modifier.width(8.dp)); Text("New media group") }
                TextButton({ done() }, Modifier.fillMaxWidth()) { Text("Cancel") }
            }
        }
    }
    if (dlg) Ask("Media group name", { Net.createGroup(it, null, "audio") }, { dlg = false })
}
