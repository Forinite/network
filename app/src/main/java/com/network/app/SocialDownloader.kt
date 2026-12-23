package com.network.app

import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.nio.ByteBuffer

/**
 * Saves videos from links. The work is done by dl.py (in src/main/python), which runs inside the app; the notes at its top say how it works and
 * why. The tools it uses are packed into the app when it is built, and newer ones are fetched into the app's own folder when a site
 * changes, so downloads keep working without a new version of Network.
 */
object SocialDownloader {
    class Job(val url: String, val quality: String) {
        val id = System.nanoTime().toString(36)
        /** waiting · active · done · failed */
        var state by mutableStateOf("waiting")
        var title by mutableStateOf("")
        var site by mutableStateOf(runCatching { URI(url).host.removePrefix("www.").removePrefix("m.").removePrefix("vm.") }.getOrDefault(""))
        var msg by mutableStateOf("Waiting")
        var part by mutableFloatStateOf(0f)
        var thumb by mutableStateOf<File?>(null)
        var file by mutableStateOf<File?>(null)
        var where by mutableStateOf("")
        var detail by mutableStateOf("")
        var kind by mutableStateOf("")
    }
    val jobs = mutableStateListOf<Job>()
    var tools by mutableStateOf("")                    // what the tool updater is doing; empty when it isn't running
    var version by mutableStateOf("")
    var quality by mutableStateOf("1080")
    val qualities = listOf("best" to "Best", "1080" to "1080p", "720" to "720p", "480" to "480p", "audio" to "Sound only")
    /** Sites a person can sign in to for posts that aren't public: name, sign-in page, addresses whose cookies are needed. */
    class Site(val name: String, val page: String, val home: String, val domain: String)
    val sites = listOf(Site("Instagram", "https://www.instagram.com/accounts/login/", "https://www.instagram.com", ".instagram.com"), Site("X", "https://x.com/i/flow/login", "https://x.com", ".x.com"),
        Site("Facebook", "https://m.facebook.com/login", "https://m.facebook.com", ".facebook.com"), Site("TikTok", "https://www.tiktok.com/login", "https://www.tiktok.com", ".tiktok.com"))
    var signedIn by mutableStateOf(setOf<String>())

    private lateinit var app: Context
    private val h = Handler(Looper.getMainLooper())
    private val libs get() = File(app.filesDir, "dltools").absolutePath
    private val list get() = File(app.filesDir, "downloads.json")
    private fun cookies(s: Site) = File(File(app.filesDir, "signin").apply { mkdirs() }, s.name + ".txt")
    @Volatile private var stop = false
    private var running = false

    fun load(c: Context) {
        if (::app.isInitialized) return; app = c.applicationContext
        signedIn = sites.filter { cookies(it).exists() }.map { it.name }.toSet()
        try {
            val o = JSONObject(list.readText()); quality = o.optString("quality", "1080"); val a = o.getJSONArray("jobs")
            for (i in 0 until a.length()) a.getJSONObject(i).let { x -> val f = File(x.optString("file")); if (f.exists()) jobs.add(Job(x.getString("url"), x.optString("quality")).apply { state = "done"; title = x.optString("title"); site = x.optString("site"); where = x.optString("where"); file = f; thumb = File(x.optString("thumb")).takeIf { it.isFile } }) }
        } catch (_: Exception) {}
    }
    fun save() {
        val a = JSONArray(); jobs.filter { it.state == "done" }.take(60).forEach { a.put(JSONObject().put("url", it.url).put("quality", it.quality).put("title", it.title).put("site", it.site).put("where", it.where).put("file", it.file?.path).put("thumb", it.thumb?.path ?: "")) }
        try { list.writeText(JSONObject().put("quality", quality).put("jobs", a).toString()) } catch (_: Exception) {}
    }
    fun add(text: String): Boolean {
        val links = Regex("https?://\\S+").findAll(text).map { it.value }.toList(); if (links.isEmpty()) return false
        links.forEach { u -> if (jobs.none { it.url == u && it.quality == quality && (it.state == "waiting" || it.state == "active") }) jobs.add(0, Job(u, quality)) }
        save(); next(); return true
    }
    fun retry(j: Job) { j.state = "waiting"; j.msg = "Waiting"; j.detail = ""; j.part = 0f; next() }
    fun remove(j: Job) { if (j.state == "active") { stop = true; j.msg = "Stopping…"; Thread { try { module().callAttr("cancel") } catch (_: Throwable) {} }.start() } else { jobs.remove(j); save() } }
    private fun next() {
        if (running || tools.isNotEmpty()) return
        val j = jobs.lastOrNull { it.state == "waiting" } ?: return
        running = true; stop = false; j.state = "active"; j.msg = "Getting ready…"
        Thread { run(j); h.post { running = false; save(); next() } }.start()
    }

    private fun module(): PyObject = synchronized(this) {
        if (!Python.isStarted()) Python.start(AndroidPlatform(app))
        Python.getInstance().getModule("dl")
    }
    /** Shows what dl.py reports while [work] runs. */
    private fun <T> watching(py: PyObject, tell: (JSONObject) -> Unit, work: () -> T): T {
        var on = true
        Thread { while (on) { try { val o = JSONObject(py.callAttr("progress").toString()); h.post { if (on) tell(o) } } catch (_: Exception) {}; Thread.sleep(300) } }.start()
        try { return work() } finally { on = false }
    }

    fun updateTools() {
        if (tools.isNotEmpty() || running) return
        tools = "Starting…"
        Thread {
            val r = try { val py = module(); watching(py, { o -> if (tools.isNotEmpty()) tools = o.optString("msg").ifEmpty { tools } }) { JSONObject(py.callAttr("update", libs).toString()) } } catch (e: Throwable) { JSONObject().put("error", e.message ?: "It didn't work") }
            h.post { tools = ""; if (!r.has("error")) version = r.optString("version"); android.widget.Toast.makeText(app, r.optString("error").ifEmpty { "The download tools are up to date" }, android.widget.Toast.LENGTH_LONG).show(); next() }
        }.start()
    }

    private fun run(j: Job) {
        val tmp = File(File(app.cacheDir, "dl").apply { mkdirs() }, j.id).apply { mkdirs() }
        try {
            val py = module(); py.callAttr("use_phone_js")
            val site = sites.firstOrNull { s -> j.site.endsWith(s.domain.trimStart('.')) || (s.name == "X" && j.site.endsWith("twitter.com")) }?.takeIf { cookies(it).exists() }
            val r = watching(py, { o -> if (j.state == "active" && !stop) { j.part = o.optDouble("p", 0.0).toFloat(); if (o.optString("msg").isNotEmpty()) j.msg = o.optString("msg"); if (o.optString("title").isNotEmpty()) j.title = o.optString("title"); o.optString("thumb").takeIf { it.isNotEmpty() }?.let { j.thumb = File(it) } } }) {
                JSONObject(py.callAttr("run", j.url, tmp.absolutePath, j.quality, libs, if (site != null) JSONObject().put("file", cookies(site).absolutePath).toString() else "").toString())
            }
            if (r.has("error")) return fail(j, r)
            val title = StudioServer.safeName(r.optString("title").ifBlank { "video" }); val a = r.getJSONArray("files"); val files = (0 until a.length()).map { File(a.getString(it)) }
            h.post { j.msg = "Saving…"; j.part = 0.98f }
            val out = if (r.optBoolean("mux") && files.size == 2) listOf(File(tmp, "joined.mp4").also { mux(files[0], files[1], it) }) else files
            var first: File? = null; var where = ""
            out.forEachIndexed { n, f ->
                val name = title + (if (out.size > 1) " ${n + 1}" else "") + "." + f.extension; val keep = File(File(app.filesDir, "in").apply { mkdirs() }, "${j.id}_$name"); f.copyTo(keep, overwrite = true)
                val pub = Net.publicCopy(keep, name, "", "Downloads"); if (first == null) { first = keep; where = if (pub.isEmpty()) "Use Share to keep a copy" else pub.substringBeforeLast('/') } else if (pub.isNotEmpty()) keep.delete()
            }
            val th = File(r.optString("thumb")).takeIf { it.isFile }?.let { t -> File(File(app.filesDir, "thumbs").apply { mkdirs() }, j.id).also { t.copyTo(it, true) } }
            h.post { j.title = title; j.file = first; j.where = where; j.thumb = th; j.part = 1f; j.state = "done"; Net.log("Downloaded “$title”") }
        } catch (e: Throwable) { fail(j, JSONObject().put("error", if (stop) "Cancelled" else (e.message ?: e.javaClass.simpleName).lines().last { it.isNotBlank() }.take(200)).put("kind", if (stop) "cancel" else "other")) }
        finally { tmp.deleteRecursively() }
    }
    private fun fail(j: Job, r: JSONObject) { h.post { j.thumb = null; if (r.optString("kind") == "cancel") jobs.remove(j) else { j.state = "failed"; j.msg = r.getString("error"); j.kind = r.optString("kind"); j.detail = r.optString("detail") } } }

    /** Joins a picture-only MP4 and a sound-only M4A into one MP4 without re-encoding. */
    private fun mux(video: File, audio: File, out: File) {
        val m = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val ex = listOf(video, audio).map { f -> MediaExtractor().apply { setDataSource(f.absolutePath) } }
        try {
            val tracks = ArrayList<Pair<MediaExtractor, Int>>()
            ex.forEachIndexed { n, e ->
                for (i in 0 until e.trackCount) {
                    val f = e.getTrackFormat(i); val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (mime.startsWith(if (n == 0) "video/" else "audio/")) { e.selectTrack(i); tracks.add(e to m.addTrack(f)); break }
                }
            }
            if (tracks.size < 2) throw IllegalStateException("Couldn't join the picture and sound")
            m.start()
            val buf = ByteBuffer.allocate(4 shl 20); val info = MediaCodec.BufferInfo()
            // picture and sound by turns, so the file plays smoothly even before it has fully loaded
            val live = tracks.toMutableList()
            while (live.isNotEmpty()) {
                val (e, t) = live.minByOrNull { it.first.sampleTime }!!
                val n = e.readSampleData(buf, 0); if (n < 0) { live.removeAll { it.first === e }; continue }
                info.set(0, n, e.sampleTime, if (e.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                m.writeSampleData(t, buf, info); if (!e.advance()) live.removeAll { it.first === e }
            }
            m.stop()
        } finally { try { m.release() } catch (_: Exception) {}; ex.forEach { try { it.release() } catch (_: Exception) {} } }
    }

    // ---------------------------------------------------------------- signing in (only for posts that aren't public)
    /** Keeps the sign-in for one site in a file that only this app can read. */
    fun keepSignIn(s: Site): Boolean {
        val c = CookieManager.getInstance().getCookie(s.home).orEmpty().split("; ").filter { it.contains('=') }; if (c.none { it.substringBefore('=') in setOf("sessionid", "auth_token", "c_user", "sid_tt") }) return false
        cookies(s).writeText("# Netscape HTTP Cookie File\n" + c.joinToString("") { "${s.domain}\tTRUE\t/\tTRUE\t0\t${it.substringBefore('=')}\t${it.substringAfter('=')}\n" }); signedIn = signedIn + s.name; return true
    }
    fun signOut(s: Site) {
        cookies(s).delete(); signedIn = signedIn - s.name; val m = CookieManager.getInstance()
        m.getCookie(s.home).orEmpty().split("; ").forEach { c -> for (d in listOf(s.domain, "")) m.setCookie(s.home, "${c.substringBefore('=')}=; Max-Age=0; Path=/" + if (d.isEmpty()) "" else "; Domain=$d") }; m.flush()
    }
}

@Composable private fun rememberPicture(f: File?): ImageBitmap? {
    var b by remember(f) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(f) { if (f != null) b = withContext(Dispatchers.IO) { runCatching { BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = 2 })?.asImageBitmap() }.getOrNull() } }
    return b
}

@Composable fun SocialDownloaderScreen(back: () -> Unit) {
    val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme; val D = SocialDownloader
    var link by remember { mutableStateOf("") }; var wrong by remember { mutableStateOf(false) }; var options by remember { mutableStateOf(false) }; var sign by remember { mutableStateOf<SocialDownloader.Site?>(null) }
    remember { D.load(ctx); true }
    sign?.let { s -> SignIn(s) { sign = null }; return }
    fun paste(): String = try { ctx.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty() } catch (_: Exception) { "" }
    fun go() { if (D.add(link)) { link = ""; wrong = false } else wrong = true }
    Column(Modifier.fillMaxSize()) {
        Header("Video downloader", null, back) { IconButton({ options = !options }) { Icon(Icons.Filled.Tune, "Options", tint = if (options) cs.primary else cs.onSurfaceVariant) } }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
            item {
                TextField(link, { link = it; wrong = false }, Modifier.fillMaxWidth(), placeholder = { Text("Paste a link") }, singleLine = true, isError = wrong, shape = RoundedCornerShape(14.dp),
                    leadingIcon = { Icon(Icons.Filled.Link, null) }, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onGo = { go() }),
                    trailingIcon = { if (link.isEmpty()) TextButton({ link = paste().trim() }) { Text("Paste") } else IconButton({ link = "" }) { Icon(Icons.Filled.Close, "Clear") } },
                    colors = TextFieldDefaults.colors(focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent, errorIndicatorColor = Color.Transparent, focusedContainerColor = cs.surfaceVariant, unfocusedContainerColor = cs.surfaceVariant))
                if (wrong) Text("That isn't a link. Copy the address of the video or post", Modifier.padding(start = 4.dp, top = 6.dp), color = cs.error, style = MaterialTheme.typography.bodySmall)
                Row(Modifier.padding(top = 10.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) { D.qualities.forEach { (v, l) -> FilterChip(D.quality == v, { D.quality = v; D.save() }, { Text(l) }) } }
                Button({ go() }, Modifier.fillMaxWidth().padding(top = 10.dp).height(52.dp), enabled = link.isNotBlank(), shape = RoundedCornerShape(14.dp)) { Icon(Icons.Filled.Download, null); Spacer(Modifier.width(8.dp)); Text("Download") }
                if (options) Panel(Modifier.fillMaxWidth().padding(top = 14.dp)) {
                    Column(Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Download tools", fontWeight = FontWeight.SemiBold)
                                Text(D.tools.ifEmpty { "They update by themselves when a site changes. If one still stops working, update them here" }, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                            }
                            Spacer(Modifier.width(12.dp)); if (D.tools.isEmpty()) OutlinedButton({ D.updateTools() }, enabled = D.jobs.none { it.state == "active" }) { Text("Update") } else CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                        }
                        Text("Posts that aren't public", Modifier.padding(top = 16.dp), fontWeight = FontWeight.SemiBold)
                        Text("Public videos don't need this. For the rest, sign in to the site here. The sign-in stays on this phone.", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                        D.sites.forEach { s -> Row(verticalAlignment = Alignment.CenterVertically) { Text(s.name, Modifier.weight(1f)); if (s.name in D.signedIn) TextButton({ D.signOut(s) }) { Text("Sign out") } else TextButton({ sign = s }) { Text("Sign in") } } }
                    }
                }
                if (D.jobs.isEmpty()) Column(Modifier.fillMaxWidth().padding(top = 56.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Filled.VideoLibrary, null, Modifier.size(44.dp), tint = cs.onSurfaceVariant.copy(alpha = 0.5f)); Spacer(Modifier.height(12.dp))
                    Text("YouTube, TikTok, Instagram, X, Facebook and many other sites", color = cs.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    Text("Only save videos you made or have permission to keep.", Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                } else Spacer(Modifier.height(14.dp))
            }
            items(D.jobs, key = { it.id }) { j -> JobCard(j) { sign = D.sites.firstOrNull { s -> j.site.endsWith(s.domain.trimStart('.')) } } }
        }
    }
}

@Composable private fun JobCard(j: SocialDownloader.Job, signIn: () -> Unit) {
    val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme; val pic = rememberPicture(j.thumb); var more by remember { mutableStateOf(false) }
    Panel(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
        Row(Modifier.fillMaxWidth().then(if (j.state == "done") Modifier.clickable { j.file?.let { openFile(ctx, it.absolutePath) } } else Modifier).padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(104.dp, 64.dp).clip(RoundedCornerShape(8.dp)).background(cs.surfaceVariant), contentAlignment = Alignment.Center) {
                if (pic != null) Image(pic, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) else Icon(if (j.quality == "audio") Icons.Filled.MusicNote else Icons.Filled.Movie, null, tint = cs.onSurfaceVariant.copy(alpha = 0.6f))
            }
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(j.title.ifEmpty { j.url }, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                Text(when (j.state) { "done" -> listOf(j.site, j.file?.let { sizeText(it.length()) } ?: "").filter { it.isNotEmpty() }.joinToString(" · "); "failed" -> j.msg; "active" -> "${j.msg}  ${(j.part * 100).toInt()}%"; else -> "${j.site} · ${j.msg}" },
                    Modifier.padding(top = 2.dp), style = MaterialTheme.typography.bodySmall, color = if (j.state == "failed") cs.error else cs.onSurfaceVariant)
                if (j.state == "active") LinearProgressIndicator({ j.part }, Modifier.fillMaxWidth().padding(top = 8.dp).height(4.dp).clip(RoundedCornerShape(2.dp)), trackColor = cs.outlineVariant, gapSize = 0.dp, drawStopIndicator = {})
            }
            when (j.state) {
                "done" -> IconButton({ j.file?.let { AudioEditor.share(ctx, it, "Share download") } }) { Icon(Icons.Filled.Share, "Share") }
                "failed" -> IconButton({ SocialDownloader.retry(j) }) { Icon(Icons.Filled.Refresh, "Try again") }
                else -> IconButton({ SocialDownloader.remove(j) }) { Icon(Icons.Filled.Close, "Cancel") }
            }
        }
        if (j.state == "failed" || j.state == "done") Row(Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (j.state == "done") Text(j.where, Modifier.weight(1f).padding(start = 8.dp), style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            else { if (j.kind == "login" && SocialDownloader.sites.any { s -> j.site.endsWith(s.domain.trimStart('.')) && s.name !in SocialDownloader.signedIn }) TextButton(signIn) { Text("Sign in") }; if (j.detail.isNotEmpty()) TextButton({ more = !more }) { Text("Details") }; Spacer(Modifier.weight(1f)) }
            TextButton({ SocialDownloader.remove(j) }) { Text("Remove") }
        }
        if (more && j.state == "failed") SelectionContainer { Text(j.detail, Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp), style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant) }
    }
}

/** The site's own sign-in page. The password goes to the site only; this app keeps just the "signed in" cookie, on this phone. */
@SuppressLint("SetJavaScriptEnabled")
@Composable private fun SignIn(s: SocialDownloader.Site, close: () -> Unit) {
    val ctx = LocalContext.current; var where by remember { mutableStateOf(s.home) }; var web by remember { mutableStateOf<WebView?>(null) }
    BackHandler { if (web?.canGoBack() == true) web?.goBack() else close() }
    Column(Modifier.fillMaxSize()) {
        Header("Sign in to ${s.name}", where, close) { TextButton({ if (SocialDownloader.keepSignIn(s)) close() else android.widget.Toast.makeText(ctx, "Finish signing in first", android.widget.Toast.LENGTH_SHORT).show() }) { Text("Done") } }
        AndroidView({ c -> WebView(c).apply { settings.javaScriptEnabled = true; settings.domStorageEnabled = true; settings.allowFileAccess = false
            webViewClient = object : WebViewClient() { override fun onPageFinished(v: WebView, u: String?) { where = android.net.Uri.parse(u ?: "").host.orEmpty(); CookieManager.getInstance().flush(); if (SocialDownloader.keepSignIn(s)) close() } }
            loadUrl(s.page); web = this } }, Modifier.weight(1f).fillMaxWidth(), onRelease = { it.destroy() })
    }
}
