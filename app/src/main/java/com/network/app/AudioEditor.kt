package com.network.app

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
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) AudioEditor.convert(ctx, u) }
    Column(Modifier.fillMaxSize()) {
        Header("Audio editor", "Video to audio", back)
        Column(Modifier.padding(horizontal = 16.dp)) {
            Button({ pick.launch(arrayOf("video/*")) }, Modifier.fillMaxWidth(), enabled = !AudioEditor.busy) {
                Icon(Icons.Filled.Movie, null); Spacer(Modifier.width(8.dp)); Text("Choose a video")
            }
            if (AudioEditor.busy) { Text("Converting…", Modifier.padding(top = 12.dp)); LinearProgressIndicator(progress = { AudioEditor.progress }, Modifier.fillMaxWidth().padding(top = 8.dp)); TextButton({ AudioEditor.cancel() }) { Text("Cancel") } }
            if (AudioEditor.error.isNotEmpty()) Text(AudioEditor.error, Modifier.padding(top = 12.dp), color = cs.error)
            AudioEditor.result?.let { f ->
                Panel(Modifier.fillMaxWidth().padding(top = 16.dp)) {
                    Column(Modifier.padding(14.dp)) {
                        Text(f.name.substringAfter('_'), fontWeight = FontWeight.Bold)
                        Text(sizeText(f.length()) + if (AudioEditor.savedIn.isNotEmpty()) " · saved in ${AudioEditor.savedIn.substringBeforeLast('/')}" else " · use Share to keep a copy",
                            style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                        Row(Modifier.padding(top = 8.dp)) {
                            Button({ openFile(ctx, f.absolutePath) }) { Text("Play") }; Spacer(Modifier.width(8.dp))
                            OutlinedButton({ AudioEditor.share(ctx, f) }) { Text("Share") }
                        }
                    }
                }
            }
        }
    }
}
