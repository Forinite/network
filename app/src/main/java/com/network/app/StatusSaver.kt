package com.network.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** Finds the photos and videos people have posted as WhatsApp / WhatsApp Business statuses on this phone, so they can be kept. */
object StatusSaver {
    class Item(val file: File, val video: Boolean) { val name: String get() = file.name }

    private val roots = listOf(
        "WhatsApp" to listOf("Android/media/com.whatsapp/WhatsApp/Media/.Statuses", "WhatsApp/Media/.Statuses"),
        "WhatsApp Business" to listOf("Android/media/com.whatsapp.w4b/WhatsApp Business/Media/.Statuses", "WhatsApp Business/Media/.Statuses"))
    val apps: List<String> get() = roots.map { it.first }
    private val photoExt = setOf("jpg", "jpeg", "png", "webp", "gif")
    private val videoExt = setOf("mp4", "3gp", "mkv")
    val saved = mutableStateListOf<String>()           // saved during this visit

    /** True when this phone lets us read the status folders. */
    fun allowed(c: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else ContextCompat.checkSelfPermission(c, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    /** Every place statuses can be kept, whether or not it exists yet. */
    fun folders(): List<File> = roots.flatMap { it.second }.map { File(Environment.getExternalStorageDirectory(), it) }
    fun isVideo(f: File) = f.extension.lowercase() in videoExt

    fun list(app: String): List<Item> {
        val base = Environment.getExternalStorageDirectory()
        val out = ArrayList<Item>()
        for (rel in roots.firstOrNull { it.first == app }?.second.orEmpty()) {
            val files = try { File(base, rel).listFiles() } catch (_: Exception) { null } ?: continue
            for (f in files) {
                val e = f.extension.lowercase()
                if (f.isFile && (e in photoExt || e in videoExt)) out.add(Item(f, e in videoExt))
            }
        }
        return out.sortedByDescending { it.file.lastModified() }
    }

    /** Copies the status into the Networkapp / Status saver folder. */
    fun save(i: Item): Boolean = try { Net.publicCopy(i.file, i.name, "", "Status saver").isNotEmpty().also { if (it && i.name !in saved) saved.add(i.name) } } catch (_: Exception) { false }

    /** A copy inside the app's own storage, which other apps may be given to open or share. */
    fun stage(c: Context, i: Item): File? = try {
        val f = File(File(c.filesDir, "in").apply { mkdirs() }, "${UUID.randomUUID().toString().take(8)}_${i.name}")
        i.file.inputStream().use { s -> f.outputStream().use { s.copyTo(it) } }; f
    } catch (_: Exception) { null }

    fun thumb(i: Item): Bitmap? = try {
        if (i.video) {
            val r = MediaMetadataRetriever()
            try { r.setDataSource(i.file.absolutePath); r.getFrameAtTime(0) } finally { r.release() }
        } else {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(i.file.absolutePath, o)
            var s = 1; while (o.outWidth / (s * 2) >= 360 && o.outHeight / (s * 2) >= 360) s *= 2
            BitmapFactory.decodeFile(i.file.absolutePath, BitmapFactory.Options().apply { inSampleSize = s })
        }
    } catch (_: Throwable) { null }
}

@Composable fun StatusSaverScreen(back: () -> Unit) {
    val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme
    var app by remember { mutableStateOf(StatusSaver.apps[0]) }
    var kind by remember { mutableIntStateOf(0) }               // 0 all · 1 photos · 2 videos
    var tick by remember { mutableIntStateOf(0) }
    var allowed by remember { mutableStateOf(StatusSaver.allowed(ctx)) }
    val askRead = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = StatusSaver.allowed(ctx); tick++ }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val o = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) { allowed = StatusSaver.allowed(ctx); tick++ } }
        owner.lifecycle.addObserver(o); onDispose { owner.lifecycle.removeObserver(o) }
    }
    var items by remember { mutableStateOf<List<StatusSaver.Item>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    LaunchedEffect(app, tick, allowed) {
        loaded = false
        items = if (allowed) withContext(Dispatchers.IO) { StatusSaver.list(app) } else emptyList()
        loaded = true
    }
    val shown = items.filter { kind == 0 || (kind == 1 && !it.video) || (kind == 2 && it.video) }

    Column(Modifier.fillMaxSize()) {
        Header("Status saver", null, back) {
            IconButton({ tick++ }) { Icon(Icons.Filled.Refresh, "Refresh") }
        }
        StatusWatchRow()
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatusSaver.apps.forEach { a -> FilterChip(app == a, { app = a }, { Text(a) }) }
        }
        Row(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            listOf("All", "Photos", "Videos").forEachIndexed { n, t -> FilterChip(kind == n, { kind = n }, { Text(t) }) }
            Spacer(Modifier.weight(1f))
            if (shown.isNotEmpty()) TextButton({
                val list = shown
                Thread {
                    val ok = list.count { StatusSaver.save(it) }
                    android.os.Handler(android.os.Looper.getMainLooper()).post { Toast.makeText(ctx, if (ok > 0) "Saved $ok in Networkapp / Status saver" else "Couldn't save", Toast.LENGTH_LONG).show() }
                }.start()
            }) { Text("Save all") }
        }
        when {
            !allowed -> Empty(Icons.Filled.FolderOpen, "Allow access to files", "Statuses are stored as files on this phone.") {
                Button({
                    if (Build.VERSION.SDK_INT >= 30) try { ctx.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + ctx.packageName))) } catch (_: Exception) {}
                    else askRead.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
                }) { Text("Allow") }
            }
            !loaded -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            shown.isEmpty() -> Empty(Icons.Filled.PhotoLibrary, "No statuses found",
                "View statuses in $app first, then come back.")
            else -> LazyVerticalGrid(GridCells.Fixed(3), contentPadding = PaddingValues(12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(shown, key = { it.file.absolutePath }) { StatusTile(it) }
            }
        }
    }
}

/** Switch for the small save button that appears over WhatsApp (see StatusWatch). */
@Composable private fun StatusWatchRow() {
    val ctx = LocalContext.current
    var waiting by remember { mutableStateOf(false) }         // sent to Android's settings to allow the overlay
    var back by remember { mutableIntStateOf(0) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val o = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) back++ }
        owner.lifecycle.addObserver(o); onDispose { owner.lifecycle.removeObserver(o) }
    }
    LaunchedEffect(back) { if (waiting && Settings.canDrawOverlays(ctx)) { waiting = false; StatusWatch.set(ctx, true) } else StatusWatch.load(ctx) }
    val on = back >= 0 && StatusWatch.on && StatusWatch.allowed(ctx)
    Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Save button over WhatsApp")
                Text("Shows a small preview of a status video with a save button", style = MaterialTheme.typography.bodySmall)
            }
            Switch(on, { v ->
                if (!v) StatusWatch.set(ctx, false)
                else if (!StatusSaver.allowed(ctx)) Toast.makeText(ctx, "Allow access to files first", Toast.LENGTH_SHORT).show()
                else if (Settings.canDrawOverlays(ctx)) StatusWatch.set(ctx, true)
                else { waiting = true; CopyWatch.askPermission(ctx) }
            })
        }
        if (on) TextButton({ try { ctx.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) } catch (_: Exception) {} }) { Text("Allow usage access so it only shows over WhatsApp") }
    }
}

@Composable private fun StatusTile(i: StatusSaver.Item) {
    val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme
    val bmp by produceState<Bitmap?>(null, i) { value = withContext(Dispatchers.IO) { StatusSaver.thumb(i) } }
    val done = i.name in StatusSaver.saved
    Box(Modifier.aspectRatio(0.75f).clip(RoundedCornerShape(10.dp)).background(cs.surfaceVariant).clickable {
        Thread {
            val f = StatusSaver.stage(ctx, i)
            android.os.Handler(android.os.Looper.getMainLooper()).post { if (f != null) openFile(ctx, f.absolutePath) else Toast.makeText(ctx, "Couldn't open that", Toast.LENGTH_SHORT).show() }
        }.start()
    }) {
        bmp?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        if (i.video) Icon(Icons.Filled.PlayCircle, null, Modifier.align(Alignment.Center).size(36.dp), tint = Color.White)
        Row(Modifier.align(Alignment.BottomEnd).padding(4.dp)) {
            Box(Modifier.size(34.dp).clip(RoundedCornerShape(17.dp)).background(Color.Black.copy(alpha = 0.55f)).clickable {
                Thread {
                    val f = StatusSaver.stage(ctx, i)
                    android.os.Handler(android.os.Looper.getMainLooper()).post { if (f != null) AudioEditor.share(ctx, f, "Share status") }
                }.start()
            }, contentAlignment = Alignment.Center) { Icon(Icons.Filled.Share, "Share", Modifier.size(18.dp), tint = Color.White) }
            Spacer(Modifier.width(4.dp))
            Box(Modifier.size(34.dp).clip(RoundedCornerShape(17.dp)).background(Color.Black.copy(alpha = 0.55f)).clickable {
                Thread {
                    val ok = StatusSaver.save(i)
                    android.os.Handler(android.os.Looper.getMainLooper()).post { Toast.makeText(ctx, if (ok) "Saved in Networkapp / Status saver" else "Couldn't save", Toast.LENGTH_SHORT).show() }
                }.start()
            }, contentAlignment = Alignment.Center) { Icon(if (done) Icons.Filled.CheckCircle else Icons.Filled.Download, "Save", Modifier.size(18.dp), tint = Color.White) }
        }
    }
}
