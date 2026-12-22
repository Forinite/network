package com.network.app

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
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
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID

/**
 * Saves a video from a link. The work is done by `dl.py` (in src/main/python), which runs inside the app: pytubefix for YouTube,
 * yt-dlp for TikTok, gallery-dl for X, instaloader for one Instagram post, and requests with page reading for Facebook.
 * It picks the tool from the link, and tries yt-dlp if that tool fails. Once the app is built nothing else needs installing.
 */
object SocialDownloader {
    var busy by mutableStateOf(false)
    var progress by mutableFloatStateOf(0f)
    var status by mutableStateOf("")
    var done = mutableStateListOf<File>()
    private val h = Handler(Looper.getMainLooper())
    @Volatile private var cancelled = false

    private fun module(app: Context) = run {
        if (!Python.isStarted()) Python.start(AndroidPlatform(app))
        Python.getInstance().getModule("dl")
    }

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
            val buf = ByteBuffer.allocate(2 shl 20); val info = MediaCodec.BufferInfo()
            for ((e, t) in tracks) while (true) {
                val n = e.readSampleData(buf, 0); if (n < 0) break
                info.set(0, n, e.sampleTime, if (e.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                m.writeSampleData(t, buf, info); e.advance()
            }
            m.stop()
        } finally { try { m.release() } catch (_: Exception) {}; ex.forEach { try { it.release() } catch (_: Exception) {} } }
    }

    fun download(context: Context, link: String, audioOnly: Boolean) {
        if (busy) return
        val url = link.trim()
        if (!url.startsWith("http://") && !url.startsWith("https://")) { status = "Paste a link that starts with http"; return }
        val app = context.applicationContext
        busy = true; cancelled = false; progress = 0f; status = "Getting ready…"
        val id = UUID.randomUUID().toString().take(8)
        Thread {
            val tmp = File(File(app.cacheDir, "dl").apply { mkdirs() }, id).apply { mkdirs() }
            var watching = true
            try {
                val py = module(app)
                Thread {                                                    // shows what dl.py reports while it works
                    while (watching) {
                        try {
                            val (p, msg) = py.callAttr("progress").toString().split("|", limit = 2).let { it[0].toFloat() to it.getOrElse(1) { "" } }
                            h.post { if (busy) { progress = p; if (msg.isNotBlank()) status = msg } }
                        } catch (_: Exception) {}
                        try { Thread.sleep(400) } catch (_: InterruptedException) { return@Thread }
                    }
                }.start()
                val res = JSONObject(py.callAttr("run", url, tmp.absolutePath, audioOnly).toString())
                watching = false
                if (res.has("error")) { val e = res.getString("error"); h.post { busy = false; status = if (cancelled) "Cancelled" else e }; return@Thread }
                val title = res.optString("title", "video").ifBlank { "video" }
                val arr = res.getJSONArray("files"); val files = (0 until arr.length()).map { File(arr.getString(it)) }
                h.post { status = "Saving…" }
                val result: File; val name: String
                if (res.optBoolean("mux") && files.size >= 2) {
                    result = File(tmp, "joined.mp4"); mux(files[0], files[1], result); name = "$title.mp4"
                } else { result = files[0]; name = if (files.size == 1) "$title.${result.extension}".replace(Regex("\\.+"), ".") else result.name }
                val keep = File(File(app.filesDir, "in").apply { mkdirs() }, "${id}_$name")
                result.copyTo(keep, overwrite = true)
                val pub = Net.publicCopy(keep, name, "", "Downloads")
                // a post with several pictures: keep the rest too
                if (files.size > 1 && !res.optBoolean("mux")) files.drop(1).forEach { f -> try { Net.publicCopy(f, f.name, "", "Downloads") } catch (_: Exception) {} }
                h.post {
                    busy = false; progress = 1f; done.add(0, keep)
                    status = if (pub.isNotEmpty()) "Saved in ${pub.substringBeforeLast('/')}" else "Downloaded. Use Share to keep a copy"
                    Net.log("Downloaded a video from a link")
                }
            } catch (e: Throwable) {
                h.post { busy = false; status = if (cancelled) "Cancelled" else "Couldn't download that (" + (e.message ?: e.javaClass.simpleName).lines().lastOrNull { it.isNotBlank() }.orEmpty().take(160) + ")" }
            } finally { watching = false; tmp.deleteRecursively() }
        }.start()
    }

    fun cancel() {
        cancelled = true
        Thread { try { Python.getInstance().getModule("dl").callAttr("cancel") } catch (_: Throwable) {} }.start()
    }
}

@Composable fun SocialDownloaderScreen(back: () -> Unit) {
    val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme
    val clip = LocalClipboardManager.current
    var link by remember { mutableStateOf("") }
    var audio by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        Header("Video downloader", "YouTube, TikTok, X, Instagram, Facebook", back)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            OutlinedTextField(link, { link = it }, Modifier.fillMaxWidth(), label = { Text("Link to the video") }, singleLine = true, enabled = !SocialDownloader.busy,
                trailingIcon = { IconButton({ clip.getText()?.text?.let { link = it } }, enabled = !SocialDownloader.busy) { Icon(Icons.Filled.ContentPaste, "Paste") } })
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(!audio, { audio = false }, { Text("Video") }, enabled = !SocialDownloader.busy)
                FilterChip(audio, { audio = true }, { Text("Sound only") }, enabled = !SocialDownloader.busy)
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
            Text("Works with public posts from YouTube, TikTok, X, Instagram (one post or reel) and Facebook. Private or login-only posts won't work, and a site can stop working when it changes how it serves video. Use this for videos you made or have permission to keep: some sites forbid downloading in their terms.",
                Modifier.padding(vertical = 10.dp), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        }
    }
}
