package com.network.app

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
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
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.UUID

/**
 * Saves a video from a link. Nothing is installed or downloaded besides the video itself: each site has its own small reader below, and
 * [pick] chooses the right one from the link. A site that can't be read says so instead of guessing.
 */
object SocialDownloader {
    var busy by mutableStateOf(false)
    var progress by mutableFloatStateOf(0f)
    var status by mutableStateOf("")
    var done = mutableStateListOf<File>()
    @Volatile private var cancelled = false
    private val h = Handler(Looper.getMainLooper())
    private const val BROWSER = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"

    class Fail(msg: String) : Exception(msg)
    /** One downloadable stream. [size] is 0 when unknown. */
    class Src(val url: String, val ext: String, val size: Long = 0, val headers: Map<String, String> = emptyMap())
    /** What a site reader found: a title, and either one file with sound, or a picture-only [video] with a separate [audio] to join. */
    class Plan(val title: String, val video: Src?, val audio: Src? = null)

    // ---------------------------------------------------------------- network helpers
    private class Resp(val code: Int, val body: String, val cookies: String, val url: String)

    private fun open(url: String, method: String = "GET", headers: Map<String, String> = emptyMap(), body: String? = null): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method; c.connectTimeout = 15000; c.readTimeout = 30000; c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", BROWSER); c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        if (body != null) { c.doOutput = true; c.outputStream.use { it.write(body.toByteArray()) } }
        return c
    }
    private fun text(url: String, method: String = "GET", headers: Map<String, String> = emptyMap(), body: String? = null): Resp {
        val c = open(url, method, headers, body)
        try {
            val code = c.responseCode
            val stream = if (code in 200..399) c.inputStream else c.errorStream
            val t = stream?.bufferedReader()?.use { it.readText() } ?: ""
            val ck = (c.headerFields["Set-Cookie"] ?: emptyList()).joinToString("; ") { it.substringBefore(';') }
            return Resp(code, t, ck, c.url.toString())
        } finally { c.disconnect() }
    }
    /** Turns a piece of text lifted out of a web page's code (with \/ and \u0026 in it) into a plain link. */
    private fun unescape(s: String): String = try { JSONObject("{\"v\":\"$s\"}").getString("v") } catch (_: Exception) { s.replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&") }
    private fun clean(t: String) = t.replace(Regex("[\\\\/:*?\"<>|\\n\\r]"), " ").trim().take(80).ifEmpty { "video" }

    // ---------------------------------------------------------------- the site readers
    private fun youtube(link: String, audioOnly: Boolean): Plan {
        val u = Uri.parse(link); val host = u.host.orEmpty()
        val id = when {
            host.contains("youtu.be") -> u.pathSegments.firstOrNull()
            u.getQueryParameter("v") != null -> u.getQueryParameter("v")
            else -> u.pathSegments.getOrNull(1).takeIf { u.pathSegments.firstOrNull() in setOf("shorts", "live", "embed", "v") }
        }?.take(11) ?: throw Fail("That doesn't look like a YouTube video link")
        val ver = "1.60.19"
        val ctx = JSONObject().put("client", JSONObject().put("clientName", "ANDROID_VR").put("clientVersion", ver).put("deviceMake", "Oculus").put("deviceModel", "Quest 3")
            .put("osName", "Android").put("osVersion", "12L").put("androidSdkVersion", 32).put("hl", "en").put("gl", "US"))
        val body = JSONObject().put("context", ctx).put("videoId", id).put("contentCheckOk", true).put("racyCheckOk", true).toString()
        val r = text("https://www.youtube.com/youtubei/v1/player?prettyPrint=false", "POST", mapOf(
            "Content-Type" to "application/json", "X-YouTube-Client-Name" to "28", "X-YouTube-Client-Version" to ver,
            "User-Agent" to "com.google.android.apps.youtube.vr.oculus/$ver (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"), body)
        if (r.code != 200) throw Fail("YouTube didn't answer (${r.code})")
        val j = JSONObject(r.body)
        val st = j.optJSONObject("playabilityStatus")?.optString("status").orEmpty()
        if (st != "OK") throw Fail("YouTube won't play this one (" + (j.optJSONObject("playabilityStatus")?.optString("reason").orEmpty().ifEmpty { st }) + ")")
        val title = clean(j.optJSONObject("videoDetails")?.optString("title").orEmpty())
        val sd = j.optJSONObject("streamingData") ?: throw Fail("YouTube gave no video streams for this link")
        class F(val o: JSONObject) { val mime = o.optString("mimeType"); val url = o.optString("url"); val size = o.optString("contentLength").toLongOrNull() ?: 0L
            val h = o.optInt("height"); val rate = o.optInt("bitrate") }
        val all = ArrayList<F>()
        for (key in listOf("formats", "adaptiveFormats")) { val a = sd.optJSONArray(key) ?: continue; for (i in 0 until a.length()) all.add(F(a.getJSONObject(i))) }
        val usable = all.filter { it.url.isNotEmpty() }                 // streams that need unscrambling are left out
        if (usable.isEmpty()) throw Fail("YouTube only offered protected streams for this video")
        fun src(f: F, ext: String) = Src(f.url, ext, f.size)
        val audio = usable.filter { it.mime.startsWith("audio/mp4") }.maxByOrNull { it.rate }
        if (audioOnly) return Plan(title, src(audio ?: throw Fail("No sound-only stream found"), "m4a"))
        val withSound = usable.filter { it.mime.startsWith("video/mp4") && it.mime.contains("mp4a") }.filter { it.h <= 1080 }.maxByOrNull { it.h }
        val picture = usable.filter { it.mime.startsWith("video/mp4") && it.mime.contains("avc1") && !it.mime.contains("mp4a") && it.h <= 1080 }.maxByOrNull { it.h }
        if (picture != null && audio != null && (withSound == null || picture.h > withSound.h)) return Plan(title, src(picture, "mp4"), src(audio, "m4a"))
        if (withSound != null) return Plan(title, src(withSound, "mp4"))
        throw Fail("No MP4 stream found for this video")
    }

    private fun tiktok(link: String): Plan {
        val r = text(link, headers = mapOf("Referer" to "https://www.tiktok.com/"))
        val m = Regex("""<script id="__UNIVERSAL_DATA_FOR_REHYDRATION__"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL).find(r.body)
            ?: throw Fail("TikTok didn't show this video (it may be private, removed, or the page changed)")
        val item = JSONObject(m.groupValues[1]).optJSONObject("__DEFAULT_SCOPE__")?.optJSONObject("webapp.video-detail")?.optJSONObject("itemInfo")?.optJSONObject("itemStruct")
            ?: throw Fail("Couldn't find the video on that TikTok page")
        val v = item.optJSONObject("video") ?: throw Fail("That TikTok post has no video")
        val url = v.optString("downloadAddr").ifEmpty { v.optString("playAddr") }.ifEmpty { throw Fail("TikTok gave no video link") }
        val title = clean(item.optString("desc").ifEmpty { "tiktok" })
        return Plan(title, Src(url, "mp4", 0, mapOf("Referer" to "https://www.tiktok.com/", "Cookie" to r.cookies)))
    }

    private fun facebook(link: String): Plan {
        val r = text(link, headers = mapOf("Sec-Fetch-Mode" to "navigate"))
        for (key in listOf("browser_native_hd_url", "playable_url_quality_hd", "hd_src", "browser_native_sd_url", "playable_url", "sd_src")) {
            val m = Regex("\"$key\"\\s*:\\s*\"(https:[^\"]+)\"").find(r.body) ?: Regex("$key:\"(https:[^\"]+)\"").find(r.body) ?: continue
            val title = Regex("<title[^>]*>(.*?)</title>", RegexOption.DOT_MATCHES_ALL).find(r.body)?.groupValues?.get(1).orEmpty()
            return Plan(clean(title.ifEmpty { "facebook video" }), Src(unescape(m.groupValues[1]), "mp4", 0, mapOf("Referer" to "https://www.facebook.com/")))
        }
        throw Fail("Facebook didn't give out this video. Only public videos can be saved, and Facebook sometimes asks for a login first")
    }

    private fun instagram(link: String): Plan {
        val seg = Uri.parse(link).pathSegments
        val i = seg.indexOfFirst { it in setOf("p", "reel", "reels", "tv") }
        val code = seg.getOrNull(i + 1)?.takeIf { i >= 0 } ?: throw Fail("That doesn't look like an Instagram post or reel link")
        val r = text("https://www.instagram.com/p/$code/embed/captioned/")
        val m = Regex("\\\\?\"video_url\\\\?\"\\s*:\\s*\\\\?\"(.*?)\\\\?\"[,}]").find(r.body)?.let { unescape(it.groupValues[1].replace("\\\\", "\\")) }
            ?: Regex("<video[^>]+src=\"([^\"]+)\"").find(r.body)?.groupValues?.get(1)?.replace("&amp;", "&")
            ?: throw Fail("No video found in that post (it may be a photo, private, or Instagram asks for a login)")
        return Plan("instagram_$code", Src(m, "mp4", 0, mapOf("Referer" to "https://www.instagram.com/")))
    }

    /** Chooses the reader for a link. Null when the site isn't one we can read. */
    private fun pick(link: String): ((Boolean) -> Plan)? {
        val host = try { Uri.parse(link).host.orEmpty().lowercase() } catch (_: Exception) { "" }
        fun has(vararg d: String) = d.any { host == it || host.endsWith(".$it") }
        return when {
            has("youtube.com", "youtu.be", "youtube-nocookie.com") -> { a -> youtube(link, a) }
            has("tiktok.com") -> { _ -> tiktok(link) }
            has("facebook.com", "fb.watch", "fb.com") -> { _ -> facebook(link) }
            has("instagram.com", "instagr.am") -> { _ -> instagram(link) }
            else -> null
        }
    }

    // ---------------------------------------------------------------- downloading
    private fun fetch(s: Src, dest: File, onBytes: (Long) -> Unit) {
        dest.outputStream().use { out ->
            val buf = ByteArray(64 * 1024)
            var pos = 0L
            // known size: ask for it in 4 MB slices (YouTube refuses one huge request); unknown: one request
            while (true) {
                if (cancelled) throw IOException("Cancelled")
                val ranged = s.size > 0
                val end = if (ranged) minOf(pos + 4_000_000L, s.size) - 1 else -1
                val c = open(s.url, headers = s.headers + (if (ranged) mapOf("Range" to "bytes=$pos-$end") else emptyMap()))
                try {
                    val code = c.responseCode
                    if (code != 200 && code != 206) throw Fail("The site refused the download ($code)")
                    c.inputStream.use { i ->
                        while (true) {
                            if (cancelled) throw IOException("Cancelled")
                            val n = i.read(buf); if (n < 0) break
                            out.write(buf, 0, n); pos += n; onBytes(n.toLong())
                        }
                    }
                } finally { c.disconnect() }
                if (!ranged || pos >= s.size) break
            }
        }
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
            if (tracks.size < 2) throw Fail("Couldn't join the picture and sound")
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
        val reader = pick(url)
        if (reader == null) { status = "That site isn't supported. This works with YouTube, TikTok, Facebook and Instagram links"; return }
        val app = context.applicationContext
        busy = true; cancelled = false; progress = 0f; status = "Looking up the video…"
        val id = UUID.randomUUID().toString().take(8)
        Thread {
            val tmp = File(File(app.cacheDir, "dl").apply { mkdirs() }, id).apply { mkdirs() }
            try {
                val plan = reader(audioOnly)
                val parts = listOfNotNull(plan.video, plan.audio)
                val total = parts.sumOf { it.size }
                var got = 0L
                val files = parts.mapIndexed { n, s ->
                    h.post { status = if (parts.size == 2) (if (n == 0) "Downloading the picture…" else "Downloading the sound…") else "Downloading…" }
                    File(tmp, "part$n.${s.ext}").also { f -> fetch(s, f) { b -> got += b; if (total > 0) h.post { progress = (got.toFloat() / total).coerceAtMost(0.98f) } } }
                }
                val ext = if (plan.video != null && plan.audio == null) plan.video.ext else if (parts.size == 2) "mp4" else "mp4"
                val finalName = "${plan.title}.$ext"
                val result = File(tmp, "result.$ext")
                if (files.size == 2) { h.post { status = "Joining picture and sound…" }; mux(files[0], files[1], result) } else files[0].copyTo(result, overwrite = true)
                val keep = File(File(app.filesDir, "in").apply { mkdirs() }, "${id}_$finalName")
                result.copyTo(keep, overwrite = true)
                val pub = Net.publicCopy(keep, finalName, "", "Downloads")
                h.post {
                    busy = false; progress = 1f; done.add(0, keep)
                    status = if (pub.isNotEmpty()) "Saved in ${pub.substringBeforeLast('/')}" else "Downloaded. Use Share to keep a copy"
                    Net.log("Downloaded a video from a link")
                }
            } catch (e: Throwable) {
                val msg = if (cancelled) "Cancelled" else if (e is Fail) e.message.orEmpty() else if (e is java.net.UnknownHostException || e is java.net.SocketTimeoutException) "Couldn't reach the site. Is the phone online?" else "Couldn't download that (" + (e.message ?: e.javaClass.simpleName).take(120) + ")"
                h.post { busy = false; status = msg }
            } finally { tmp.deleteRecursively() }
        }.start()
    }

    fun cancel() { cancelled = true }
}

@Composable fun SocialDownloaderScreen(back: () -> Unit) {
    val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme
    val clip = LocalClipboardManager.current
    var link by remember { mutableStateOf("") }
    var audio by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        Header("Video downloader", "YouTube, TikTok, Facebook, Instagram", back)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            OutlinedTextField(link, { link = it }, Modifier.fillMaxWidth(), label = { Text("Link to the video") }, singleLine = true, enabled = !SocialDownloader.busy,
                trailingIcon = { IconButton({ clip.getText()?.text?.let { link = it } }, enabled = !SocialDownloader.busy) { Icon(Icons.Filled.ContentPaste, "Paste") } })
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(!audio, { audio = false }, { Text("Video") }, enabled = !SocialDownloader.busy)
                FilterChip(audio, { audio = true }, { Text("Sound only (YouTube)") }, enabled = !SocialDownloader.busy)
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
            Text("Works with public videos from YouTube, TikTok, Facebook and Instagram. Private or login-only videos won't work, and a site can stop working when it changes how it serves video. Use this for videos you made or have permission to keep: some sites forbid downloading in their terms. \"Sound only\" is available for YouTube; for other sites you get the video, and the Audio editor can turn it into sound.",
                Modifier.padding(vertical = 10.dp), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        }
    }
}
