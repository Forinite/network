package com.network.app

import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.BorderStroke
import android.content.Context
import android.content.Intent
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/** Audio tools. For now: take the sound out of a video. */
object AudioEditor {
    var busy by mutableStateOf(false)
    var progress by mutableFloatStateOf(0f)
    var error by mutableStateOf("")
    var result by mutableStateOf<File?>(null)
    var savedIn by mutableStateOf("")
    private val h = Handler(Looper.getMainLooper())

    @Volatile private var stop = false
    fun cancel() { stop = true }
    private fun check() { if (stop) throw Exception("Cancelled") }

    fun convert(c: Context, uri: Uri) {
        if (busy) return
        stop = false
        busy = true; progress = 0f; error = ""; result = null; savedIn = ""
        val app = c.applicationContext
        Thread {
            var out: File? = null
            try {
                var name = "video"
                app.contentResolver.query(uri, null, null, null, null)?.use { if (it.moveToFirst()) name = it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) }
                val stem = name.substringBeforeLast('.', name).replace('/', '_').take(80)
                val ex = MediaExtractor()
                try {
                    ex.setDataSource(app, uri, null)
                    val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") }
                        ?: throw Exception("That video has no sound")
                    ex.selectTrack(track)
                    val fmt = ex.getTrackFormat(track)
                    // AAC (almost every phone video) is copied as it is: fast, no quality lost. Anything else is decoded to WAV.
                    val aac = fmt.getString(MediaFormat.KEY_MIME) == "audio/mp4a-latm"
                    val f = File(File(app.filesDir, "in").apply { mkdirs() }, "${UUID.randomUUID().toString().take(8)}_$stem.${if (aac) "m4a" else "wav"}")
                    out = f
                    if (aac) copyAac(ex, fmt, f) else toWav(ex, fmt, f)
                    check()
                    val pub = Net.publicCopy(f, f.name.substringAfter('_'), "", "Audio")
                    h.post { result = f; savedIn = pub; busy = false; Net.log("Extracted audio from \"$name\"") }
                } finally { ex.release() }
            } catch (e: Exception) {
                out?.delete()
                h.post { error = e.message ?: "Couldn't convert that file"; busy = false }
            }
        }.start()
    }

    private fun report(timeUs: Long, fmt: MediaFormat) {
        val d = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
        if (d > 0) { val p = (timeUs.toFloat() / d).coerceIn(0f, 1f); h.post { progress = p } }
    }

    private fun copyAac(ex: MediaExtractor, fmt: MediaFormat, f: File) {
        val mux = MediaMuxer(f.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val t = mux.addTrack(fmt); mux.start()
            val buf = ByteBuffer.allocate(1 shl 20); val info = MediaCodec.BufferInfo(); var n = 0
            while (true) {
                check()
                val size = ex.readSampleData(buf, 0); if (size < 0) break
                info.set(0, size, ex.sampleTime, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                mux.writeSampleData(t, buf, info)
                if (++n % 200 == 0) report(ex.sampleTime, fmt)
                ex.advance()
            }
            mux.stop()
        } finally { mux.release() }
    }

    private fun toWav(ex: MediaExtractor, fmt: MediaFormat, f: File) {
        val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
        try {
            codec.configure(fmt, null, null, 0); codec.start()
            RandomAccessFile(f, "rw").use { wav ->
                wav.write(ByteArray(44))
                var rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE); var ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                var float = false; var total = 0L; var inDone = false; var n = 0
                val info = MediaCodec.BufferInfo()
                while (true) {
                    check()
                    if (!inDone) {
                        val i = codec.dequeueInputBuffer(10_000)
                        if (i >= 0) {
                            val size = ex.readSampleData(codec.getInputBuffer(i)!!, 0)
                            if (size < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                            else { codec.queueInputBuffer(i, 0, size, ex.sampleTime, 0); ex.advance() }
                        }
                    }
                    val o = codec.dequeueOutputBuffer(info, 10_000)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val of = codec.outputFormat
                        rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE); ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        float = of.containsKey(MediaFormat.KEY_PCM_ENCODING) && of.getInteger(MediaFormat.KEY_PCM_ENCODING) == 4
                    } else if (o >= 0) {
                        val b = codec.getOutputBuffer(o)!!
                        b.position(info.offset); b.limit(info.offset + info.size)
                        val bytes = if (float) {
                            val src = b.order(ByteOrder.nativeOrder()).asFloatBuffer()
                            val dst = ByteBuffer.allocate(src.remaining() * 2).order(ByteOrder.LITTLE_ENDIAN)
                            while (src.hasRemaining()) dst.putShort((src.get().coerceIn(-1f, 1f) * 32767).toInt().toShort())
                            dst.array()
                        } else ByteArray(b.remaining()).also { b.get(it) }
                        wav.write(bytes); total += bytes.size
                        if (total > 2_000_000_000L) throw Exception("That video is too long for a WAV file")
                        codec.releaseOutputBuffer(o, false)
                        if (++n % 100 == 0) report(info.presentationTimeUs, fmt)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
                val hd = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                hd.put("RIFF".toByteArray()).putInt((36 + total).toInt()).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(ch.toShort())
                    .putInt(rate).putInt(rate * ch * 2).putShort((ch * 2).toShort()).putShort(16).put("data".toByteArray()).putInt(total.toInt())
                wav.seek(0); wav.write(hd.array())
            }
        } finally { try { codec.stop() } catch (_: Exception) {}; codec.release() }
    }

    fun share(c: Context, f: File, title: String = "Share audio") {
        val u = FileProvider.getUriForFile(c, "${c.packageName}.fileprovider", f)
        c.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(Net.mime(f.name)).putExtra(Intent.EXTRA_STREAM, u)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), title))
    }
}

@Composable fun AudioEditorScreen(back: () -> Unit) {
    val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme
    val amber = Color(0xFFD97706)
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) AudioEditor.convert(ctx, u) }
    Column(Modifier.fillMaxSize()) {
        Header("Audio editor", "Turn a video into an audio file", back)
        Column(Modifier.padding(horizontal = 16.dp)) {
            Surface(onClick = { if (!AudioEditor.busy) pick.launch(arrayOf("video/*")) }, shape = RoundedCornerShape(20.dp), color = cs.surface,
                border = BorderStroke(1.dp, cs.outlineVariant), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(vertical = 32.dp, horizontal = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    IconTile(Icons.Filled.Audiotrack, amber.copy(alpha = 0.12f), amber, 64.dp)
                    Spacer(Modifier.height(14.dp))
                    if (AudioEditor.busy) {
                        Text("Taking out the sound…", style = MaterialTheme.typography.titleMedium)
                        LinearProgressIndicator(progress = { AudioEditor.progress }, Modifier.fillMaxWidth().padding(top = 14.dp).height(6.dp).clip(CircleShape), color = amber, trackColor = amber.copy(alpha = 0.15f))
                        TextButton({ AudioEditor.cancel() }, Modifier.padding(top = 6.dp)) { Text("Cancel") }
                    } else {
                        Text("Choose a video", style = MaterialTheme.typography.titleMedium)
                        Text("Get its sound as an audio file", Modifier.padding(top = 2.dp), style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                    }
                }
            }
            if (AudioEditor.error.isNotEmpty()) Text(AudioEditor.error, Modifier.padding(top = 12.dp), color = cs.error)
            AudioEditor.result?.let { f ->
                Section("Ready")
                Group {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconTile(Icons.Filled.MusicNote, amber.copy(alpha = 0.12f), amber, 44.dp); Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(f.name.substringAfter('_'), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(sizeText(f.length()) + if (AudioEditor.savedIn.isNotEmpty()) " · Saved" else "", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                        }
                        IconButton({ openFile(ctx, f.absolutePath) }) { Icon(Icons.Filled.PlayArrow, "Play") }
                        IconButton({ AudioEditor.share(ctx, f) }) { Icon(Icons.Filled.Share, "Share") }
                    }
                }
            }
        }
    }
}
