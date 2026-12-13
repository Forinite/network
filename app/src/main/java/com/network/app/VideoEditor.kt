package com.network.app

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import java.io.File
import java.util.UUID

/** A piece of the source video, in milliseconds. The list of pieces, in order, is the edited video. */
data class Clip(val from: Long, val to: Long) { val length get() = to - from }

/** Trim, split and rearrange one video. The source file is never changed; Export writes a new one. */
object VideoEditor {
    var uri by mutableStateOf<Uri?>(null)
    var stem = "video"
    var duration = 0L
    var clips by mutableStateOf<List<Clip>>(emptyList())
    var selected by mutableIntStateOf(0)
    private var history by mutableStateOf<List<List<Clip>>>(emptyList())
    var busy by mutableStateOf(false)
    var progress by mutableIntStateOf(0)
    var message by mutableStateOf("")
    var result by mutableStateOf<File?>(null)
    private var transformer: Transformer? = null
    private var output: File? = null
    private val h = Handler(Looper.getMainLooper())
    private const val SHORTEST = 200L

    fun open(c: Context, u: Uri) {
        if (busy) return
        try {
            var name = "video"
            c.contentResolver.query(u, null, null, null, null)?.use { if (it.moveToFirst()) name = it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) }
            val r = MediaMetadataRetriever()
            val d = try { r.setDataSource(c, u); r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L } finally { r.release() }
            if (d < SHORTEST) { message = "Couldn't read that video"; return }
            stem = name.substringBeforeLast('.', name).replace('/', '_').take(60)
            duration = d; clips = listOf(Clip(0, d)); selected = 0; history = emptyList(); result = null; message = ""; uri = u
        } catch (_: Exception) { message = "Couldn't read that video" }
    }

    val total get() = clips.sumOf { it.length }
    val canUndo get() = history.isNotEmpty()
    private fun change(new: List<Clip>, pick: Int) {
        history = (history + listOf(clips)).takeLast(50); clips = new; selected = pick.coerceIn(0, new.size - 1); result = null
    }
    fun undo() { val last = history.lastOrNull() ?: return; history = history.dropLast(1); clips = last; selected = selected.coerceIn(0, last.size - 1); result = null }

    /** Which piece is at [t] on the edited timeline, and how far into it. */
    fun locate(t: Long): Pair<Int, Long> {
        var left = t.coerceIn(0, total)
        clips.forEachIndexed { i, c -> if (left < c.length || i == clips.lastIndex) return i to left.coerceAtMost(c.length); left -= c.length }
        return 0 to 0L
    }
    fun split(t: Long) {
        val (i, off) = locate(t); val c = clips[i]
        if (off < SHORTEST || c.length - off < SHORTEST) { message = "Move the playhead further from the edge of the piece"; return }
        message = ""
        change(clips.toMutableList().apply { this[i] = Clip(c.from, c.from + off); add(i + 1, Clip(c.from + off, c.to)) }, i + 1)
    }
    fun move(by: Int) {
        val j = selected + by
        if (j !in clips.indices) return
        change(clips.toMutableList().apply { val x = removeAt(selected); add(j, x) }, j)
    }
    fun delete() { if (clips.size > 1) change(clips.filterIndexed { i, _ -> i != selected }, selected) }
    fun trim(from: Long, to: Long) {
        if (to - from < SHORTEST) return
        val new = Clip(from, to)
        if (new != clips[selected]) change(clips.toMutableList().apply { this[selected] = new }, selected)
    }

    fun item(u: Uri, c: Clip): MediaItem = MediaItem.Builder().setUri(u)
        .setClippingConfiguration(MediaItem.ClippingConfiguration.Builder().setStartPositionMs(c.from).setEndPositionMs(c.to).build()).build()

    fun export(context: Context) {
        val u = uri ?: return
        if (busy) return
        val app = context.applicationContext
        val f = File(File(app.filesDir, "in").apply { mkdirs() }, "${UUID.randomUUID().toString().take(8)}_${stem}_edited.mp4")
        busy = true; progress = 0; result = null; message = ""; output = f
        try {
            val pieces = clips.map { EditedMediaItem.Builder(item(u, it)).build() }
            val composition = Composition.Builder(listOf(EditedMediaItemSequence(pieces))).build()
            val t = Transformer.Builder(app).addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    transformer = null; progress = 100; message = "Saving…"
                    Thread {
                        val pub = Net.publicCopy(f, f.name.substringAfter('_'), "", "Video")
                        h.post { busy = false; result = f; message = if (pub.isNotEmpty()) "Saved in ${pub.substringBeforeLast('/')}" else "Use Share to keep a copy"; Net.log("Exported an edited video") }
                    }.start()
                }
                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    transformer = null; busy = false; f.delete(); message = "This phone couldn't export that video (${exportException.errorCodeName})"
                }
            }).build()
            transformer = t
            t.start(composition, f.absolutePath)
            watch(t)
        } catch (e: Exception) { transformer = null; busy = false; f.delete(); message = "Couldn't start the export" }
    }
    private fun watch(t: Transformer) {
        if (transformer !== t) return
        val p = ProgressHolder()
        if (t.getProgress(p) == Transformer.PROGRESS_STATE_AVAILABLE) progress = p.progress
        h.postDelayed({ watch(t) }, 400)
    }
    fun cancel() {
        val t = transformer ?: return
        transformer = null; t.cancel(); output?.delete(); busy = false; message = "Export cancelled"
    }
}

private fun clock(ms: Long) = "%d:%02d.%d".format(ms / 60000, ms / 1000 % 60, ms % 1000 / 100)

@Composable fun VideoEditorScreen(back: () -> Unit) {
    val ctx = LocalContext.current
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) VideoEditor.open(ctx, u) }
    Column(Modifier.fillMaxSize()) {
        Header("Video editor", "Trim, split and rearrange", back)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            OutlinedButton({ pick.launch(arrayOf("video/*")) }, Modifier.fillMaxWidth(), enabled = !VideoEditor.busy) {
                Icon(Icons.Filled.Movie, null); Spacer(Modifier.width(8.dp)); Text(if (VideoEditor.uri == null) "Choose a video" else "Choose another video")
            }
            val u = VideoEditor.uri
            if (u != null) key(u) { Editor(u) }
            if (VideoEditor.message.isNotEmpty()) Text(VideoEditor.message, Modifier.padding(top = 10.dp))
        }
    }
}

@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable private fun Editor(u: Uri) {
    val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme
    val clips = VideoEditor.clips; val total = VideoEditor.total
    val player = remember { ExoPlayer.Builder(ctx).build() }
    DisposableEffect(Unit) { onDispose { player.release() } }
    var head by remember { mutableLongStateOf(0L) }
    var playing by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    fun seek(t: Long) { val (i, off) = VideoEditor.locate(t); head = t; player.seekTo(i, off) }
    // the preview is a playlist of the pieces, so it shows the edit as it will be exported
    LaunchedEffect(clips) { player.setMediaItems(clips.map { VideoEditor.item(u, it) }); player.prepare(); seek(head.coerceAtMost(total)) }
    LaunchedEffect(clips) {
        while (true) {
            playing = player.isPlaying
            if (playing && !dragging) head = clips.take(player.currentMediaItemIndex).sumOf { it.length } + player.currentPosition
            delay(100)
        }
    }
    LaunchedEffect(VideoEditor.busy) { if (VideoEditor.busy) player.pause() }

    AndroidView({ c -> PlayerView(c).apply { useController = false; this.player = player } }, Modifier.fillMaxWidth().height(230.dp).padding(top = 8.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton({ if (player.isPlaying) player.pause() else { if (head >= total - 100) seek(0); player.play() } }) {
            Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, "Play or pause")
        }
        Text("${clock(head)} / ${clock(total)}")
        Spacer(Modifier.weight(1f))
        TextButton({ VideoEditor.undo() }, enabled = VideoEditor.canUndo && !VideoEditor.busy) { Text("Undo") }
    }
    Slider(head.coerceIn(0, total).toFloat(), { dragging = true; player.pause(); seek(it.toLong()) }, valueRange = 0f..total.coerceAtLeast(1).toFloat(), onValueChangeFinished = { dragging = false })
    // the timeline: tap a piece to select it
    Row(Modifier.fillMaxWidth().height(48.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        clips.forEachIndexed { i, c ->
            val on = i == VideoEditor.selected
            Box(Modifier.weight(c.length.toFloat().coerceAtLeast(total / 25f)).fillMaxHeight().background(if (on) cs.primary else cs.secondaryContainer)
                .border(1.dp, cs.outline).clickable { VideoEditor.selected = i; player.pause(); seek(clips.take(i).sumOf { it.length }) }, contentAlignment = Alignment.Center) {
                Text("${i + 1}", color = if (on) cs.onPrimary else cs.onSecondaryContainer, fontWeight = FontWeight.Bold)
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        FilledTonalButton({ player.pause(); VideoEditor.split(head) }, enabled = !VideoEditor.busy) { Icon(Icons.Filled.ContentCut, null); Spacer(Modifier.width(6.dp)); Text("Split") }
        IconButton({ VideoEditor.move(-1) }, enabled = VideoEditor.selected > 0 && !VideoEditor.busy) { Icon(Icons.Filled.ArrowBack, "Move piece earlier") }
        IconButton({ VideoEditor.move(1) }, enabled = VideoEditor.selected < clips.lastIndex && !VideoEditor.busy) { Icon(Icons.Filled.ArrowForward, "Move piece later") }
        IconButton({ VideoEditor.delete() }, enabled = clips.size > 1 && !VideoEditor.busy) { Icon(Icons.Filled.Delete, "Delete piece") }
    }
    val piece = clips.getOrNull(VideoEditor.selected) ?: return
    var range by remember(piece, VideoEditor.selected) { mutableStateOf(piece.from.toFloat()..piece.to.toFloat()) }
    Text("Trim piece ${VideoEditor.selected + 1}: ${clock(range.start.toLong())} to ${clock(range.endInclusive.toLong())} of the original", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall)
    RangeSlider(range, { range = it }, valueRange = 0f..VideoEditor.duration.toFloat(), enabled = !VideoEditor.busy,
        onValueChangeFinished = { player.pause(); VideoEditor.trim(range.start.toLong(), range.endInclusive.toLong()) })
    if (VideoEditor.busy) {
        LinearProgressIndicator(progress = { VideoEditor.progress / 100f }, Modifier.fillMaxWidth().padding(top = 8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) { Text("Exporting ${VideoEditor.progress}%"); TextButton({ VideoEditor.cancel() }) { Text("Cancel") } }
    } else Button({ player.pause(); VideoEditor.export(ctx) }, Modifier.fillMaxWidth().padding(top = 8.dp)) { Text("Export video") }
    VideoEditor.result?.let { f ->
        Row(Modifier.padding(top = 8.dp)) {
            Button({ openFile(ctx, f.absolutePath) }) { Text("Play") }; Spacer(Modifier.width(8.dp))
            OutlinedButton({ AudioEditor.share(ctx, f, "Share video") }) { Text("Share") }
        }
    }
}
