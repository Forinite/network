package com.network.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.util.UUID

/**
 * Downloads a video (or just its sound) from a link to YouTube, Facebook, TikTok, Instagram and the many other sites that yt-dlp understands.
 * The yt-dlp program runs inside the app; the phone needs internet for this.
 */
object SocialDownloader {
    var busy by mutableStateOf(false)
    var progress by mutableFloatStateOf(0f)
    var status by mutableStateOf("")
    var done = mutableStateListOf<File>()
    private var ready = false
    private var job: String? = null
    private val h = Handler(Looper.getMainLooper())

    private fun prepare(app: Context) {
        if (ready) return
        YoutubeDL.getInstance().init(app)
        try { FFmpeg.getInstance().init(app) } catch (_: Exception) {}           // only needed to join video and sound, or to make MP3
        ready = true
    }

    fun download(context: Context, link: String, audioOnly: Boolean) {
        if (busy) return
        val url = link.trim()
        if (!url.startsWith("http://") && !url.startsWith("https://")) { status = "Paste a link that starts with http"; return }
        val app = context.applicationContext
        busy = true; progress = 0f; status = "Getting ready…"
        val id = UUID.randomUUID().toString().take(8); job = id
        Thread {
            val tmp = File(File(app.cacheDir, "dl").apply { mkdirs() }, id).apply { mkdirs() }
            try {
                prepare(app)
                h.post { status = "Contacting the site…" }
                val r = YoutubeDLRequest(url)
                r.addOption("--no-playlist")
                r.addOption("--no-mtime")
                r.addOption("-o", tmp.absolutePath + "/%(title).80s.%(ext)s")
                if (audioOnly) { r.addOption("-x"); r.addOption("--audio-format", "mp3") }
                else { r.addOption("-f", "bv*[height<=1080]+ba/b"); r.addOption("--merge-output-format", "mp4") }
                YoutubeDL.getInstance().execute(r, id) { p, _, line ->
                    h.post { if (p >= 0f) progress = p / 100f; if (line.isNotBlank()) status = line.trim().take(90) }
                }
                val out = (tmp.listFiles() ?: emptyArray()).filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") }
                    .maxByOrNull { it.length() }
                if (out == null) { h.post { busy = false; status = "Nothing was downloaded" }; return@Thread }
                val keep = File(File(app.filesDir, "in").apply { mkdirs() }, "${id}_${out.name}")
                out.copyTo(keep, overwrite = true)
                val pub = Net.publicCopy(keep, out.name, "", "Downloads")
                h.post {
                    busy = false; progress = 1f; done.add(0, keep)
                    status = if (pub.isNotEmpty()) "Saved in ${pub.substringBeforeLast('/')}" else "Downloaded. Use Share to keep a copy"
                    Net.log("Downloaded a video from a link")
                }
            } catch (e: Throwable) {
                val cancelled = job == null
                h.post { busy = false; status = if (cancelled) "Cancelled" else "Couldn't download that: " + (e.message ?: "unknown error").lines().lastOrNull { it.isNotBlank() }.orEmpty().take(160) }
            } finally { tmp.deleteRecursively(); job = null }
        }.start()
    }

    fun cancel() { val id = job ?: return; job = null; try { YoutubeDL.getInstance().destroyProcessById(id) } catch (_: Throwable) {} }

    /** Sites change often; this fetches the newest yt-dlp so downloads keep working. */
    fun update(context: Context) {
        if (busy) return
        val app = context.applicationContext
        busy = true; status = "Updating the downloader…"
        Thread {
            try {
                prepare(app)
                val r = YoutubeDL.getInstance().updateYoutubeDL(app)
                h.post { busy = false; status = if (r?.name == "ALREADY_UP_TO_DATE") "Already the newest version" else "Downloader updated" }
            } catch (e: Throwable) { h.post { busy = false; status = "Couldn't update (is the phone online?)" } }
        }.start()
    }
}

@Composable fun SocialDownloaderScreen(back: () -> Unit) {
    val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme
    val clip = LocalClipboardManager.current
    var link by remember { mutableStateOf("") }
    var audio by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        Header("Video downloader", "From YouTube, Facebook, TikTok, Instagram and more", back)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            OutlinedTextField(link, { link = it }, Modifier.fillMaxWidth(), label = { Text("Link to the video") }, singleLine = true, enabled = !SocialDownloader.busy,
                trailingIcon = { IconButton({ clip.getText()?.text?.let { link = it } }, enabled = !SocialDownloader.busy) { Icon(Icons.Filled.ContentPaste, "Paste") } })
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(!audio, { audio = false }, { Text("Video") }, enabled = !SocialDownloader.busy)
                FilterChip(audio, { audio = true }, { Text("Sound only (MP3)") }, enabled = !SocialDownloader.busy)
            }
            if (SocialDownloader.busy) {
                LinearProgressIndicator(progress = { SocialDownloader.progress }, Modifier.fillMaxWidth().padding(top = 12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) { Text("${(SocialDownloader.progress * 100).toInt()}%"); Spacer(Modifier.weight(1f)); TextButton({ SocialDownloader.cancel() }) { Text("Cancel") } }
            } else Button({ SocialDownloader.download(ctx, link, audio) }, Modifier.fillMaxWidth().padding(top = 12.dp), enabled = link.isNotBlank()) {
                Icon(Icons.Filled.Download, null); Spacer(Modifier.width(8.dp)); Text("Download")
            }
            if (SocialDownloader.status.isNotEmpty()) Text(SocialDownloader.status, Modifier.padding(top = 8.dp), color = cs.onSurfaceVariant)
            SocialDownloader.done.forEach { f ->
                Panel(Modifier.fillMaxWidth().padding(top = 10.dp)) {
                    Column(Modifier.padding(12.dp)) {
                        Text(f.name.substringAfter('_'), fontWeight = FontWeight.Bold, maxLines = 2)
                        Row(Modifier.padding(top = 6.dp)) {
                            Button({ openFile(ctx, f.absolutePath) }) { Text("Play") }; Spacer(Modifier.width(8.dp))
                            OutlinedButton({ AudioEditor.share(ctx, f, "Share download") }) { Text("Share") }
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            OutlinedButton({ SocialDownloader.update(ctx) }, Modifier.fillMaxWidth(), enabled = !SocialDownloader.busy) { Text("Update the downloader") }
            Text("Use this for videos you made or have permission to keep. Some sites forbid downloading in their terms, and private or login-only videos won't work. If a site stops working, update the downloader above.",
                Modifier.padding(vertical = 10.dp), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        }
    }
}
