package com.network.app

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.effect.Crop
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** A piece of the source video, in milliseconds. The list of pieces, in order, is the edited video. */
/** [cl], [ct], [cr], [cb] are the kept part of the picture (left, top, right, bottom) as fractions from 0 to 1. */
data class Clip(val from: Long, val to: Long, val cl: Float = 0f, val ct: Float = 0f, val cr: Float = 1f, val cb: Float = 1f) { val length get() = to - from }

/** Trim, split and rearrange one video. The source file is never changed; Export writes a new one. */
object VideoEditor {
    var uri by mutableStateOf<Uri?>(null)
    var stem = "video"
    var duration = 0L
    var vw = 0; var vh = 0                                   // picture size as it is shown (after rotation)
    // Each piece has its own crop box. The box can be dragged by its edges and corners; these shapes are just quick starting points.
    val cropShapes = listOf("1:1", "9:16", "16:9", "4:5", "3:4")
    var cropEditing by mutableStateOf(false)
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
            var w = 0; var hh = 0
            val d = try {
                r.setDataSource(c, u)
                w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                hh = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                if (rot == 90 || rot == 270) { val t = w; w = hh; hh = t }
                r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L
            } finally { r.release() }
            vw = w; vh = hh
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
        change(clips.toMutableList().apply { this[i] = c.copy(to = c.from + off); add(i + 1, c.copy(from = c.from + off)) }, i + 1)
    }
    fun move(by: Int) {
        val j = selected + by
        if (j !in clips.indices) return
        change(clips.toMutableList().apply { val x = removeAt(selected); add(j, x) }, j)
    }
    fun delete() { if (clips.size > 1) change(clips.filterIndexed { i, _ -> i != selected }, selected) }
    fun trim(from: Long, to: Long) {
        if (to - from < SHORTEST) return
        val new = clips[selected].copy(from = from, to = to)
        if (new != clips[selected]) change(clips.toMutableList().apply { this[selected] = new }, selected)
    }

    /** The part of the picture that is kept: left, top, right, bottom as fractions. Null when the whole picture is kept. */
    fun cropBox(c: Clip?): FloatArray? {
        if (c == null || vw <= 0 || vh <= 0) return null
        if (c.cl <= 0.001f && c.ct <= 0.001f && c.cr >= 0.999f && c.cb >= 0.999f) return null
        return floatArrayOf(c.cl, c.ct, c.cr, c.cb)
    }
    /** Starts the crop box as the largest box of a given shape, centred (one undo step). */
    fun cropShape(shape: String) {
        val c = clips.getOrNull(selected) ?: return
        if (vw <= 0 || vh <= 0) return
        val (a, b) = shape.split(":").map { it.toFloat() }
        val want = a / b; val have = vw.toFloat() / vh
        val (w, h) = if (want < have) (want / have) to 1f else 1f to (have / want)
        change(clips.toMutableList().apply { this[selected] = c.copy(cl = (1f - w) / 2, ct = (1f - h) / 2, cr = (1f + w) / 2, cb = (1f + h) / 2) }, selected)
    }
    fun cropReset() { val c = clips.getOrNull(selected) ?: return; if (cropBox(c) != null) change(clips.toMutableList().apply { this[selected] = c.copy(cl = 0f, ct = 0f, cr = 1f, cb = 1f) }, selected) }
    /** Remembers the state before a drag on the crop box, so Undo goes back to it. */
    fun cropEditStart() { history = (history + listOf(clips)).takeLast(50) }
    /** Moves the crop box of the selected piece while it is being dragged. */
    fun cropSet(l: Float, t: Float, r: Float, b: Float) {
        val c = clips.getOrNull(selected) ?: return
        clips = clips.toMutableList().apply { this[selected] = c.copy(cl = l, ct = t, cr = r, cb = b) }; result = null
    }
    private fun cropEffects(c: Clip): List<Effect> {
        val k = cropBox(c) ?: return emptyList()
        return listOf(Crop(-1f + 2f * k[0], -1f + 2f * k[2], 1f - 2f * k[3], 1f - 2f * k[1]))      // left, right, bottom, top in -1..1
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
            val pieces = clips.map { EditedMediaItem.Builder(item(u, it)).setEffects(Effects(emptyList(), cropEffects(it))).build() }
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
        Header("Video editor", "Timeline, trim, split, rearrange, crop", back)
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
    LaunchedEffect(clips.map { it.from to it.to }) { player.setMediaItems(clips.map { VideoEditor.item(u, it) }); player.prepare(); seek(head.coerceAtMost(total)) }
    LaunchedEffect(clips) {
        while (true) {
            playing = player.isPlaying
            if (playing && !dragging) head = clips.take(player.currentMediaItemIndex).sumOf { it.length } + player.currentPosition
            delay(100)
        }
    }
    LaunchedEffect(VideoEditor.busy) { if (VideoEditor.busy) player.pause() }

    val thumbs = rememberThumbs(u, VideoEditor.duration)
    Box(Modifier.fillMaxWidth().height(230.dp).padding(top = 8.dp)) {
        AndroidView({ c -> PlayerView(c).apply { useController = false; this.player = player } }, Modifier.fillMaxSize())
        CropOverlay(clips.getOrNull(if (VideoEditor.cropEditing) VideoEditor.selected else VideoEditor.locate(head).first), VideoEditor.cropEditing && !VideoEditor.busy)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton({ if (player.isPlaying) player.pause() else { if (head >= total - 100) seek(0); player.play() } }) {
            Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, "Play or pause")
        }
        Text("${clock(head)} / ${clock(total)}")
        Spacer(Modifier.weight(1f))
        TextButton({ VideoEditor.undo() }, enabled = VideoEditor.canUndo && !VideoEditor.busy) { Text("Undo") }
    }
    Timeline(thumbs, head, { t -> dragging = true; player.pause(); seek(t) }, { dragging = false }, { player.pause() })
    Text("Drag along the strip to move through the video. Drag the ends of the selected piece to cut it shorter.", Modifier.padding(top = 4.dp),
        style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        FilledTonalButton({ player.pause(); VideoEditor.split(head) }, enabled = !VideoEditor.busy) { Icon(Icons.Filled.ContentCut, null); Spacer(Modifier.width(6.dp)); Text("Split") }
        IconButton({ VideoEditor.move(-1) }, enabled = VideoEditor.selected > 0 && !VideoEditor.busy) { Icon(Icons.Filled.ArrowBack, "Move piece earlier") }
        IconButton({ VideoEditor.move(1) }, enabled = VideoEditor.selected < clips.lastIndex && !VideoEditor.busy) { Icon(Icons.Filled.ArrowForward, "Move piece later") }
        IconButton({ VideoEditor.delete() }, enabled = clips.size > 1 && !VideoEditor.busy) { Icon(Icons.Filled.Delete, "Delete piece") }
    }
    val piece = clips.getOrNull(VideoEditor.selected) ?: return
    var range by remember(piece, VideoEditor.selected) { mutableStateOf(piece.from.toFloat()..piece.to.toFloat()) }
    Text("Fine trim of piece ${VideoEditor.selected + 1}: ${clock(range.start.toLong())} to ${clock(range.endInclusive.toLong())} of the original (can also lengthen it)", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall)
    RangeSlider(range, { range = it }, valueRange = 0f..VideoEditor.duration.toFloat(), enabled = !VideoEditor.busy,
        onValueChangeFinished = { player.pause(); VideoEditor.trim(range.start.toLong(), range.endInclusive.toLong()) })
    if (VideoEditor.vw > 0) {
        Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Crop piece ${VideoEditor.selected + 1} (only this piece)", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            FilterChip(VideoEditor.cropEditing, { player.pause(); VideoEditor.cropEditing = !VideoEditor.cropEditing }, { Text(if (VideoEditor.cropEditing) "Editing" else "Edit crop") }, enabled = !VideoEditor.busy)
        }
        if (VideoEditor.cropEditing) {
            Text("Drag the edges or corners of the white box over the picture. Drag inside it to move it.", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                VideoEditor.cropShapes.forEach { m -> AssistChip({ if (!VideoEditor.busy) VideoEditor.cropShape(m) }, { Text(m) }) }
                AssistChip({ if (!VideoEditor.busy) VideoEditor.cropReset() }, { Text("Reset") }, enabled = VideoEditor.cropBox(piece) != null)
            }
        }
        if (VideoEditor.cropBox(piece) != null) Text("Pieces cropped to different shapes may show with bars when exported together.", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
    }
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

/** Small pictures taken along the video, for the timeline. They fill in a few at a time while the editor is already usable. */
@Composable private fun rememberThumbs(u: Uri, duration: Long): List<Bitmap?> {
    val ctx = LocalContext.current; val n = 48
    var list by remember(u) { mutableStateOf<List<Bitmap?>>(List(n) { null }) }
    LaunchedEffect(u) {
        withContext(Dispatchers.IO) {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(ctx, u)
                val got = arrayOfNulls<Bitmap>(n)
                for (k in 0 until n) {
                    val t = (duration * (k + 0.5) / n).toLong() * 1000L
                    val f = try { r.getFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) } catch (_: Exception) { null }
                    got[k] = f?.let { b -> val h = 96; val w = (b.width * h / b.height.coerceAtLeast(1)).coerceAtLeast(1); if (b.height > h) Bitmap.createScaledBitmap(b, w, h, true) else b }
                    if (k % 6 == 5 || k == n - 1) { val snap = got.toList(); withContext(Dispatchers.Main) { list = snap } }
                }
            } catch (_: Exception) {} finally { try { r.release() } catch (_: Exception) {} }
        }
    }
    return list
}

/** Darkens what the crop will remove. While [editable], the box has handles on its edges and corners that can be dragged. */
@Composable private fun CropOverlay(c: Clip?, editable: Boolean) {
    val vw = VideoEditor.vw.toFloat(); val vh = VideoEditor.vh.toFloat()
    if (vw <= 0f || vh <= 0f || c == null) return
    val k = VideoEditor.cropBox(c) ?: (if (editable) floatArrayOf(0f, 0f, 1f, 1f) else return)
    var size by remember { mutableStateOf(IntSize(1, 1)) }
    val touch = with(LocalDensity.current) { 30.dp.toPx() }
    // where the picture sits inside this area (it is shown fitted)
    fun fit(): FloatArray { val s = minOf(size.width / vw, size.height / vh); val w = vw * s; val h = vh * s; return floatArrayOf((size.width - w) / 2f, (size.height - h) / 2f, w, h) }
    var grab by remember { mutableIntStateOf(0) }        // 1 left, 2 top, 4 right, 8 bottom, 16 whole box
    val mod = Modifier.fillMaxSize().onSizeChanged { size = it }.let { m ->
        if (!editable) m else m.pointerInput(editable) {
            detectDragGestures(
                onDragStart = { p ->
                    val f = fit(); val b = VideoEditor.cropBox(VideoEditor.clips.getOrNull(VideoEditor.selected)) ?: floatArrayOf(0f, 0f, 1f, 1f)
                    val l = f[0] + b[0] * f[2]; val t = f[1] + b[1] * f[3]; val r = f[0] + b[2] * f[2]; val bt = f[1] + b[3] * f[3]
                    var g = 0
                    val inY = p.y > t - touch && p.y < bt + touch; val inX = p.x > l - touch && p.x < r + touch
                    if (inY && Math.abs(p.x - l) < touch) g = g or 1
                    if (inY && Math.abs(p.x - r) < touch) g = g or 4
                    if (inX && Math.abs(p.y - t) < touch) g = g or 2
                    if (inX && Math.abs(p.y - bt) < touch) g = g or 8
                    if (g == 0 && p.x in l..r && p.y in t..bt) g = 16
                    grab = g; if (g != 0) VideoEditor.cropEditStart()
                },
                onDragEnd = { grab = 0 }, onDragCancel = { grab = 0 }
            ) { change, d ->
                if (grab != 0) {
                    change.consume()
                    val f = fit(); val dx = d.x / f[2]; val dy = d.y / f[3]
                    val b = VideoEditor.cropBox(VideoEditor.clips.getOrNull(VideoEditor.selected)) ?: floatArrayOf(0f, 0f, 1f, 1f)
                    var l = b[0]; var t = b[1]; var r = b[2]; var bt = b[3]; val gap = 0.1f
                    if (grab == 16) {
                        val w = r - l; val h = bt - t
                        l = (l + dx).coerceIn(0f, 1f - w); t = (t + dy).coerceIn(0f, 1f - h); r = l + w; bt = t + h
                    } else {
                        if (grab and 1 != 0) l = (l + dx).coerceIn(0f, r - gap)
                        if (grab and 4 != 0) r = (r + dx).coerceIn(l + gap, 1f)
                        if (grab and 2 != 0) t = (t + dy).coerceIn(0f, bt - gap)
                        if (grab and 8 != 0) bt = (bt + dy).coerceIn(t + gap, 1f)
                    }
                    VideoEditor.cropSet(l, t, r, bt)
                }
            }
        }
    }
    Canvas(mod) {
        val f = fit(); val x0 = f[0]; val y0 = f[1]; val w = f[2]; val h = f[3]
        val l = x0 + k[0] * w; val t = y0 + k[1] * h; val r = x0 + k[2] * w; val b = y0 + k[3] * h
        val dim = Color.Black.copy(alpha = 0.6f)
        drawRect(dim, Offset(x0, y0), Size(l - x0, h))
        drawRect(dim, Offset(r, y0), Size(x0 + w - r, h))
        drawRect(dim, Offset(l, y0), Size(r - l, t - y0))
        drawRect(dim, Offset(l, b), Size(r - l, y0 + h - b))
        drawRect(Color.White, Offset(l, t), Size(r - l, b - t), style = Stroke(3f))
        if (editable) {
            val third = Color.White.copy(alpha = 0.35f)                             // rule-of-thirds guide lines
            for (n in 1..2) { drawLine(third, Offset(l + (r - l) * n / 3f, t), Offset(l + (r - l) * n / 3f, b), 1.5f); drawLine(third, Offset(l, t + (b - t) * n / 3f), Offset(r, t + (b - t) * n / 3f), 1.5f) }
            val hs = 11f; val mx = (l + r) / 2f; val my = (t + b) / 2f
            for ((px, py) in listOf(l to t, r to t, l to b, r to b, mx to t, mx to b, l to my, r to my)) drawCircle(Color.White, hs, Offset(px, py))
        }
    }
}

/**
 * The edit as a filmstrip: each piece is as wide as it is long, filled with pictures from its part of the video. Drag on the strip to move
 * the playhead, tap a piece to select it, and drag the yellow ends of the selected piece inwards to cut it.
 */
@Composable private fun Timeline(thumbs: List<Bitmap?>, head: Long, scrub: (Long) -> Unit, scrubEnd: () -> Unit, pause: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val clips = VideoEditor.clips; val total = VideoEditor.total.coerceAtLeast(1)
    var width by remember { mutableIntStateOf(1) }
    fun at(x: Float): Long = (x / width.coerceAtLeast(1) * total).toLong().coerceIn(0, total)
    fun pick(t: Long) { VideoEditor.selected = VideoEditor.locate(t).first }
    Box(Modifier.fillMaxWidth().padding(top = 4.dp).height(72.dp).onSizeChanged { width = it.width }
        .pointerInput(total) { detectTapGestures { o -> val t = at(o.x); pick(t); scrub(t); scrubEnd() } }
        .pointerInput(total) { detectHorizontalDragGestures(onDragEnd = { scrubEnd() }, onDragCancel = { scrubEnd() }) { change, _ -> change.consume(); val t = at(change.position.x); pick(t); scrub(t) } }) {
        Row(Modifier.fillMaxSize()) {
            clips.forEachIndexed { i, c ->
                val on = i == VideoEditor.selected
                Box(Modifier.weight(c.length.toFloat().coerceAtLeast(total / 40f)).fillMaxHeight().padding(horizontal = 1.dp).clipToBounds()
                    .then(if (on) Modifier.border(2.dp, cs.primary) else Modifier)) {
                    Canvas(Modifier.fillMaxSize()) {
                        val th = size.height.toInt(); val tw = (th * 16 / 9f).coerceAtLeast(1f)
                        val count = Math.ceil((size.width / tw).toDouble()).toInt().coerceAtLeast(1)
                        val each = size.width / count
                        for (k in 0 until count) {
                            val time = c.from + c.length * (k + 0.5f) / count
                            val bmp = thumbs.getOrNull((time * thumbs.size / VideoEditor.duration.coerceAtLeast(1)).toInt().coerceIn(0, thumbs.size - 1))
                            if (bmp != null) drawImage(bmp.asImageBitmap(), srcOffset = IntOffset.Zero, srcSize = IntSize(bmp.width, bmp.height),
                                dstOffset = IntOffset((k * each).toInt(), 0), dstSize = IntSize(each.toInt() + 1, th))
                            else drawRect(Color.DarkGray, Offset(k * each, 0f), Size(each + 1f, size.height))
                        }
                    }
                    if (on && !VideoEditor.busy) TrimHandles(c) { pause() }
                    Text("${i + 1}", Modifier.align(Alignment.TopStart).padding(3.dp).background(Color.Black.copy(alpha = 0.55f)).padding(horizontal = 4.dp),
                        color = Color.White, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        val x = (head.coerceIn(0, total).toFloat() / total * width).toInt()
        Box(Modifier.offset { IntOffset(x - 1, 0) }.width(3.dp).fillMaxHeight().background(Color.White))
    }
}

/** The two yellow ends of the selected piece. Dragging one inwards dims the part that will be cut; letting go applies it. */
@Composable private fun BoxScope.TrimHandles(c: Clip, pause: () -> Unit) {
    var w by remember { mutableIntStateOf(1) }
    var a by remember(c) { mutableFloatStateOf(0f) }          // cut from the start, as a fraction of the piece
    var z by remember(c) { mutableFloatStateOf(1f) }          // where the piece now ends
    val minGap = (200f / c.length.coerceAtLeast(1)).coerceAtMost(0.5f)
    val gold = Color(0xFFFFC107)
    fun commit() { VideoEditor.trim(c.from + (a * c.length).toLong(), c.from + (z * c.length).toLong()) }
    Box(Modifier.matchParentSize().onSizeChanged { w = it.width }) {
        Canvas(Modifier.fillMaxSize()) {
            drawRect(Color.Black.copy(alpha = 0.65f), Offset(0f, 0f), Size(a * size.width, size.height))
            drawRect(Color.Black.copy(alpha = 0.65f), Offset(z * size.width, 0f), Size((1f - z) * size.width, size.height))
        }
        Box(Modifier.align(Alignment.CenterStart).offset { IntOffset((a * w).toInt(), 0) }.width(18.dp).fillMaxHeight().background(gold)
            .pointerInput(c) { detectHorizontalDragGestures(onDragStart = { pause() }, onDragEnd = { commit() }, onDragCancel = { a = 0f; z = 1f }) { ch, dx -> ch.consume(); a = (a + dx / w.coerceAtLeast(1)).coerceIn(0f, z - minGap) } })
        Box(Modifier.align(Alignment.CenterStart).offset { IntOffset((z * w).toInt() - 18.dp.roundToPx(), 0) }.width(18.dp).fillMaxHeight().background(gold)
            .pointerInput(c) { detectHorizontalDragGestures(onDragStart = { pause() }, onDragEnd = { commit() }, onDragCancel = { a = 0f; z = 1f }) { ch, dx -> ch.consume(); z = (z + dx / w.coerceAtLeast(1)).coerceIn(a + minGap, 1f) } })
    }
}
