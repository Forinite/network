package com.network.app

import android.app.Activity
import android.graphics.Bitmap
import android.net.Uri
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.min

private val Pink = Color(0xFFDB2777)

@Composable fun BgRemoverScreen(back: () -> Unit) {
    val ctx = LocalContext.current
    val phase = BgRemover.phase
    // keep the screen awake while the phone is working, so the job isn't slowed down or paused
    val busy = phase == "splitting" || phase == "smoothing" || phase == "exporting"
    DisposableEffect(busy) {
        val w = (ctx as? Activity)?.window
        if (busy) w?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { w?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    when (phase) {
        "splitting", "smoothing" -> Working(back)
        "ready", "exporting", "done" -> if (BgRemover.job != null) Touchup(back) else Setup(back)
        else -> Setup(back)
    }
}

// ------------------------------------------------------------ 1 · choose
@Composable private fun Setup(back: () -> Unit) {
    val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme
    var uri by remember { mutableStateOf<Uri?>(null) }
    var meta by remember { mutableStateOf<Triple<String, Boolean, Long>?>(null) }
    var people by remember { mutableStateOf(true) }
    var fps by remember { mutableIntStateOf(15) }
    var side by remember { mutableIntStateOf(720) }
    var smooth by remember { mutableStateOf(true) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) { uri = u; meta = null } }
    LaunchedEffect(uri) { uri?.let { u -> meta = withContext(Dispatchers.IO) { BgRemover.info(ctx, u) } } }
    val m = meta
    val thumb by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, uri) {
        value = uri?.let { u -> withContext(Dispatchers.IO) {
            try {
                if (ctx.contentResolver.getType(u)?.startsWith("video/") == true)
                    android.media.MediaMetadataRetriever().run { setDataSource(ctx, u); val f = getFrameAtTime(0, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC); release(); f?.let { Bitmap.createScaledBitmap(it, 640, 640 * it.height / max(1, it.width), true) }?.asImageBitmap() }
                else ctx.contentResolver.openInputStream(u)?.use { android.graphics.BitmapFactory.decodeStream(it, null, android.graphics.BitmapFactory.Options().apply { inSampleSize = 4 }) }?.asImageBitmap()
            } catch (_: Throwable) { null }
        } }
    }
    Column(Modifier.fillMaxSize()) {
        Header("Background remover", "For pictures and videos", back)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            // the chosen video, or a big target to choose one
            Surface(onClick = { pick.launch(arrayOf("video/*", "image/*")) }, shape = RoundedCornerShape(20.dp), color = cs.surface,
                border = BorderStroke(1.dp, cs.outlineVariant), modifier = Modifier.fillMaxWidth().height(220.dp)) {
                val t = thumb
                if (t != null && m != null) Box {
                    Image(t, Modifier.fillMaxSize())
                    Row(Modifier.align(Alignment.BottomStart).fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.6f)))).padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(m.first, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (m.second && m.third > 0) Text("%d:%02d".format(m.third / 60000, m.third / 1000 % 60), color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.bodySmall)
                        }
                        Surface(shape = CircleShape, color = Color.White.copy(alpha = 0.22f)) { Text("Change", Modifier.padding(horizontal = 12.dp, vertical = 6.dp), color = Color.White, style = MaterialTheme.typography.labelLarge) }
                    }
                } else Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    IconTile(Icons.Filled.VideoLibrary, Pink.copy(alpha = 0.12f), Pink, 64.dp)
                    Spacer(Modifier.height(12.dp))
                    Text("Choose a video or photo", style = MaterialTheme.typography.titleMedium)
                }
            }
            Section("What's in front")
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ModeCard(Icons.Filled.Person, "People", "Fastest, best for people", people, Modifier.weight(1f)) { people = true }
                ModeCard(Icons.Filled.Category, "Anything", "Objects, pets, products", !people, Modifier.weight(1f)) { people = false }
            }
            if (m?.second != false) {
                Section("Frames per second")
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(10, 15, 24, 30, 0).forEach { f -> FilterChip(fps == f, { fps = f }, label = { Text(if (f == 0) "Original" else "$f") }) }
                }
                m?.third?.takeIf { it > 0 }?.let { d ->
                    val n = if (fps == 0) null else (d / 1000.0 * fps).toInt()
                    Small(if (n != null) "About $n frames. Fewer frames finish sooner." else "Every frame of the video. Slowest, smoothest.", Modifier.padding(top = 6.dp, start = 4.dp))
                }
            }
            Section("Quality")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(480 to "Fast", 720 to "HD", 1080 to "Full HD").forEach { (s, l) -> FilterChip(side == s, { side = s }, label = { Text(l) }) }
            }
            if (m?.second != false) {
                Spacer(Modifier.height(12.dp))
                Group {
                    SettingRow(Icons.Filled.Animation, "Steady edges", "Reduces flicker between frames", iconTint = Pink) { Switch(smooth, { smooth = it }) }
                }
            }
            if (BgRemover.error.isNotEmpty()) Text(BgRemover.error, Modifier.padding(top = 16.dp), color = cs.error)
            Spacer(Modifier.height(16.dp))
        }
        Surface(color = cs.surface) {
            Button({ uri?.let { BgRemover.start(ctx, it, if (m?.second == true) fps else 0, people, side, smooth) } },
                Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp).height(52.dp), enabled = uri != null && m != null) {
                Icon(Icons.Filled.AutoFixHigh, null); Spacer(Modifier.width(8.dp)); Text("Remove background")
            }
        }
    }
}

@Composable private fun Image(img: androidx.compose.ui.graphics.ImageBitmap, modifier: Modifier) = Thumb(img, modifier)

@Composable private fun ModeCard(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, sub: String, on: Boolean, modifier: Modifier, click: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Surface(onClick = click, modifier = modifier, shape = RoundedCornerShape(16.dp), color = if (on) cs.primaryContainer else cs.surface,
        border = BorderStroke(if (on) 2.dp else 1.dp, if (on) cs.primary else cs.outlineVariant)) {
        Column(Modifier.padding(14.dp)) {
            Icon(icon, null, tint = if (on) cs.primary else cs.onSurfaceVariant)
            Spacer(Modifier.height(10.dp))
            Text(title, fontWeight = FontWeight.SemiBold)
            Small(sub)
        }
    }
}

// ------------------------------------------------------------ 2 · working
@Composable private fun Working(back: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val total = max(1, BgRemover.total); val done = BgRemover.masked; val split = BgRemover.split
    val smoothing = BgRemover.phase == "smoothing"
    BackHandler { back() }      // it carries on in the background; coming back shows the progress again
    Column(Modifier.fillMaxSize()) {
        Header("Background remover", "For pictures and videos", back)
        Column(Modifier.weight(1f).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Box(contentAlignment = Alignment.Center) {
                CircularProgressIndicator(progress = { if (smoothing) 1f else done / total.toFloat() }, Modifier.size(168.dp), strokeWidth = 10.dp, color = Pink, trackColor = Pink.copy(alpha = 0.12f), strokeCap = StrokeCap.Round)
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(if (smoothing) "…" else "${(done * 100 / total).coerceIn(0, 100)}%", style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
                    Small(if (smoothing) "Steadying edges" else "$done of $total frames")
                }
            }
            Spacer(Modifier.height(32.dp))
            Group {
                Step("Splitting into frames", split >= total || smoothing, split > 0 && split < total)
                RowDivider(56.dp)
                Step("Removing background · ${BgRemover.workers} at a time", done >= total || smoothing, done in 1 until total)
                if (BgRemover.job?.video == true) { RowDivider(56.dp); Step("Steadying edges", false, smoothing) }
            }
            Small("You can leave this screen. It keeps going.", Modifier.padding(top = 16.dp))
        }
        OutlinedButton({ BgRemover.cancel() }, Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp).height(48.dp)) { Text("Cancel") }
    }
}

@Composable private fun Step(t: String, done: Boolean, active: Boolean) {
    val cs = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
            when {
                done -> Icon(Icons.Filled.CheckCircle, null, tint = Online)
                active -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.5.dp, color = Pink)
                else -> Box(Modifier.size(18.dp).border(2.dp, cs.outlineVariant, CircleShape))
            }
        }
        Spacer(Modifier.width(16.dp))
        Text(t, color = if (done || active) cs.onSurface else cs.onSurfaceVariant, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
    }
}

// ------------------------------------------------------------ 3 · touch up & save
/** One frame open for brushing: the picture, its mask, and what's on screen (picture with the mask as alpha). */
private class Open(val j: BgRemover.Job, val i: Int) {
    val px = IntArray(j.w * j.h)
    val mask: ByteArray = BgRemover.readMask(j, i)
    val view: Bitmap = Bitmap.createBitmap(j.w, j.h, Bitmap.Config.ARGB_8888)
    val image = view.asImageBitmap()
    val undo = ArrayDeque<ByteArray>(); val redo = ArrayDeque<ByteArray>()
    val strokes = ArrayList<BgRemover.Stroke>()
    var dirty = false
    init {
        BgRemover.readFrame(j, i)?.let { b -> val s = if (b.width == j.w && b.height == j.h) b else Bitmap.createScaledBitmap(b, j.w, j.h, true); s.getPixels(px, 0, j.w, 0, 0, j.w, j.h); if (s !== b) s.recycle(); b.recycle() }
    }
    /** [ghost]: show what was removed faintly, so it's clear what can be brought back. */
    fun render(l: Int = 0, t: Int = 0, r: Int = j.w - 1, b: Int = j.h - 1, ghost: Boolean, before: Boolean) {
        val w = r - l + 1; val h = b - t + 1; if (w <= 0 || h <= 0) return
        val row = IntArray(w * h)
        for (y in 0 until h) { val o = (t + y) * j.w + l; for (x in 0 until w) {
            val a = if (before) 255 else (mask[o + x].toInt() and 255).let { if (ghost) max(it, 70) else it }
            row[y * w + x] = (px[o + x] and 0xFFFFFF) or (a shl 24)
        } }
        view.setPixels(row, 0, w, l, t, w, h)
    }
    fun snapshot() { undo.addLast(mask.copyOf()); if (undo.size > 25) undo.removeFirst(); redo.clear() }
    fun undo(): Boolean { val m = undo.removeLastOrNull() ?: return false; redo.addLast(mask.copyOf()); m.copyInto(mask); strokes.removeLastOrNull(); dirty = true; return true }
    /** Drops the stroke in progress (a second finger turned it into a zoom). */
    fun revert() { undo.removeLastOrNull()?.copyInto(mask) }
    fun redo(): Boolean { val m = redo.removeLastOrNull() ?: return false; undo.addLast(mask.copyOf()); m.copyInto(mask); dirty = true; return true }
    fun save() { if (dirty) { BgRemover.writeMask(j, i, mask); dirty = false; BgRemover.edited[i] = true } }
}

@Composable private fun Touchup(back: () -> Unit) {
    val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme; val density = LocalDensity.current
    val j = BgRemover.job ?: return
    var frame by remember(j) { mutableIntStateOf(0) }
    var erase by remember { mutableStateOf(true) }
    var brushDp by remember { mutableFloatStateOf(36f) }     // brush diameter, dp on screen
    var before by remember { mutableStateOf(false) }
    var zoom by remember(j) { mutableFloatStateOf(1f) }; var pan by remember(j) { mutableStateOf(Offset.Zero) }
    var ver by remember { mutableIntStateOf(0) }
    var showSave by remember { mutableStateOf(false) }
    var leave by remember { mutableStateOf(false) }
    var repeating by remember { mutableStateOf(false) }
    var cursor by remember { mutableStateOf<Offset?>(null) }
    val open by produceState<Open?>(null, j, frame) {
        val prev = value; value = null
        value = withContext(Dispatchers.IO) { prev?.save(); Open(j, frame).also { it.render(ghost = !erase, before = false) } }
    }
    LaunchedEffect(erase, before, open) { open?.let { withContext(Dispatchers.Default) { it.render(ghost = !erase, before = before) }; ver++ } }
    DisposableEffect(Unit) { onDispose { val o = open; if (o != null) Thread { o.save() }.start() } }
    BackHandler { leave = true }
    val checker = remember { checkerBrush() }
    Column(Modifier.fillMaxSize().background(Color(0xFF111318))) {
        // top bar, dark so the picture stands out
        Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 4.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton({ leave = true }) { Icon(Icons.Filled.Close, "Close", tint = Color.White) }
            Column(Modifier.weight(1f)) {
                Text("Touch up", color = Color.White, style = MaterialTheme.typography.titleMedium)
                if (j.video) Text("Frame ${frame + 1} of ${j.count}", color = Color.White.copy(alpha = 0.6f), style = MaterialTheme.typography.bodySmall)
            }
            IconButton({ open?.let { if (it.undo()) { it.render(ghost = !erase, before = before); ver++ } } }, enabled = open?.undo?.isNotEmpty() == true && ver >= 0) {
                Icon(Icons.AutoMirrored.Filled.Undo, "Undo", tint = Color.White.copy(alpha = if (open?.undo?.isNotEmpty() == true) 1f else 0.35f))
            }
            IconButton({ open?.let { if (it.redo()) { it.render(ghost = !erase, before = before); ver++ } } }, enabled = open?.redo?.isNotEmpty() == true && ver >= 0) {
                Icon(Icons.AutoMirrored.Filled.Redo, "Redo", tint = Color.White.copy(alpha = if (open?.redo?.isNotEmpty() == true) 1f else 0.35f))
            }
            Button({ open?.let { o -> Thread { o.save() }.start() }; showSave = true }, Modifier.padding(end = 8.dp), colors = ButtonDefaults.buttonColors(containerColor = Pink)) { Text("Save") }
        }
        // the picture: one finger brushes, two fingers zoom and move
        Box(Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(0.dp))) {
            val o = open
            if (o == null) CircularProgressIndicator(Modifier.align(Alignment.Center), color = Pink)
            else Canvas(Modifier.fillMaxSize().pointerInput(o, erase, brushDp, before) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val fit = min(this.size.width / j.w.toFloat(), this.size.height / j.h.toFloat())
                    fun toImg(p: Offset): Offset {
                        val s = fit * zoom
                        val left = (this.size.width - j.w * s) / 2 + pan.x; val top = (this.size.height - j.h * s) / 2 + pan.y
                        return Offset((p.x - left) / s, (p.y - top) / s)
                    }
                    var last = toImg(down.position); var started = false; var drawing = !before; var moved = false
                    val pts = ArrayList<Pair<Float, Float>>()
                    val r = with(density) { (brushDp / 2).dp.toPx() } / (fit * zoom)
                    fun paint(a: Offset, b: Offset) {
                        val box = BgRemover.brush(o.mask, j.w, j.h, a.x, a.y, b.x, b.y, r, erase)
                        o.render(box[0], box[1], box[2], box[3], ghost = !erase, before = false); o.dirty = true; ver++
                    }
                    cursor = down.position
                    while (true) {
                        val ev = awaitPointerEvent()
                        val pressed = ev.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        if (pressed.size >= 2) {
                            if (started) { o.revert(); o.render(ghost = !erase, before = before); started = false; ver++ }    // a second finger means zoom, not paint
                            drawing = false; cursor = null
                            val z = ev.calculateZoom(); val c = ev.calculateCentroid(); val p = ev.calculatePan()
                            val nz = (zoom * z).coerceIn(1f, 8f); val k = nz / zoom
                            val mid = Offset(this.size.width / 2f, this.size.height / 2f)
                            pan = (pan + p) + (c - mid - pan) * (1 - k); zoom = nz
                            if (zoom == 1f) pan = Offset.Zero
                            ev.changes.forEach { it.consume() }
                        } else if (drawing) {
                            val ch = pressed[0]; val p = toImg(ch.position); cursor = ch.position
                            if (!started) { o.snapshot(); started = true; pts.add(last.x to last.y) }
                            paint(last, p); pts.add(p.x to p.y); last = p; moved = true
                            ch.consume()
                        }
                    }
                    if (drawing && !started) { o.snapshot(); paint(last, last); pts.add(last.x to last.y); started = true }   // a tap paints a dot
                    if (started) o.strokes.add(BgRemover.Stroke(pts, r, erase))
                    cursor = null
                }
            }) {
                ver.let { }
                val fit = min(size.width / j.w, size.height / j.h); val s = fit * zoom
                val w = j.w * s; val h = j.h * s
                val left = (size.width - w) / 2 + pan.x; val top = (size.height - h) / 2 + pan.y
                drawRect(checker, Offset(left, top), Size(w, h))
                drawImage(o.image, IntOffset.Zero, IntSize(j.w, j.h), IntOffset(left.toInt(), top.toInt()), IntSize(w.toInt(), h.toInt()), filterQuality = FilterQuality.Medium)
                cursor?.let { c -> val rr = with(density) { (brushDp / 2).dp.toPx() }
                    drawCircle(Color.White, rr, c, style = Stroke(2f)); drawCircle(Color.Black.copy(alpha = 0.4f), rr + 1.5f, c, style = Stroke(1f)) }
            }
            // before / after, hold to compare
            Surface(shape = CircleShape, color = Color.Black.copy(alpha = 0.55f), modifier = Modifier.align(Alignment.TopEnd).padding(12.dp)
                .pointerInput(Unit) { awaitEachGesture { awaitFirstDown(); before = true; do { val e = awaitPointerEvent() } while (e.changes.any { it.pressed }); before = false } }) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Compare, null, Modifier.size(16.dp), tint = Color.White); Spacer(Modifier.width(6.dp))
                    Text(if (before) "Original" else "Hold to compare", color = Color.White, style = MaterialTheme.typography.labelMedium)
                }
            }
            if (zoom > 1f) Surface(onClick = { zoom = 1f; pan = Offset.Zero }, shape = CircleShape, color = Color.Black.copy(alpha = 0.55f), modifier = Modifier.align(Alignment.TopStart).padding(12.dp)) {
                Text("${(zoom * 100).toInt()}% · Fit", Modifier.padding(horizontal = 12.dp, vertical = 7.dp), color = Color.White, style = MaterialTheme.typography.labelMedium)
            }
            if (repeating) LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.BottomCenter), color = Pink)
        }
        // tools
        Surface(color = cs.surface, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)) {
            Column(Modifier.navigationBarsPadding().padding(top = 14.dp, bottom = 10.dp)) {
                Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ToolButton(Icons.Filled.CleaningServices, "Erase", erase, Modifier.weight(1f)) { erase = true }
                    ToolButton(Icons.Filled.Brush, "Restore", !erase, Modifier.weight(1f)) { erase = false }
                }
                Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) { Box(Modifier.size((brushDp / 4 + 4).dp).clip(CircleShape).background(cs.onSurfaceVariant)) }
                    Slider(brushDp, { brushDp = it }, Modifier.weight(1f).padding(horizontal = 8.dp), valueRange = 8f..120f,
                        colors = SliderDefaults.colors(thumbColor = Pink, activeTrackColor = Pink))
                    Text("${brushDp.toInt()}", Modifier.width(32.dp), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                }
                if (j.video) {
                    val st = rememberLazyListState()
                    LaunchedEffect(frame) { st.animateScrollToItem(max(0, frame - 3)) }
                    LazyRow(state = st, contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(j.count) { i ->
                            val t = rememberThumb(BgRemover.frameFile(j, i).path, 96)
                            val sel = i == frame
                            Box(Modifier.size(48.dp, 64.dp).clip(RoundedCornerShape(8.dp)).background(cs.surfaceVariant)
                                .border(if (sel) 2.5.dp else 0.dp, if (sel) Pink else Color.Transparent, RoundedCornerShape(8.dp)).clickable { frame = i }) {
                                t?.let { Thumb(it, Modifier.fillMaxSize()) }
                                if (BgRemover.edited[i] == true) Box(Modifier.align(Alignment.TopEnd).padding(4.dp).size(8.dp).clip(CircleShape).background(Pink))
                            }
                        }
                    }
                    Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton({ if (frame > 0) frame-- }, enabled = frame > 0) { Icon(Icons.Filled.ChevronLeft, "Previous frame") }
                        IconButton({ if (frame < j.count - 1) frame++ }, enabled = frame < j.count - 1) { Icon(Icons.Filled.ChevronRight, "Next frame") }
                        Spacer(Modifier.weight(1f))
                        val o = open
                        TextButton({
                            if (o == null) return@TextButton
                            repeating = true; val strokes = o.strokes.toList(); o.save()
                            BgRemover.replay(j, frame + 1, 10, strokes) { repeating = false; toast(ctx, "Done on the next ${min(10, j.count - frame - 1)} frames") }
                        }, enabled = o != null && o.strokes.isNotEmpty() && frame < j.count - 1 && !repeating && ver >= 0) {
                            Icon(Icons.Filled.DynamicFeed, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Repeat on next 10")
                        }
                    }
                }
            }
        }
    }
    if (showSave) SaveSheet(j) { showSave = false }
    if (leave) AlertDialog(onDismissRequest = { leave = false }, title = { Text("Leave without saving?") }, text = { Text("Your work here will be lost.") },
        confirmButton = { TextButton({ leave = false; BgRemover.reset(); back() }) { Text("Leave", color = cs.error) } },
        dismissButton = { TextButton({ leave = false }) { Text("Keep editing") } })
}

@Composable private fun ToolButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, on: Boolean, modifier: Modifier, click: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Surface(onClick = click, modifier = modifier.height(48.dp), shape = RoundedCornerShape(14.dp), color = if (on) Pink.copy(alpha = 0.12f) else cs.surfaceVariant,
        border = if (on) BorderStroke(1.5.dp, Pink) else null) {
        Row(horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(20.dp), tint = if (on) Pink else cs.onSurfaceVariant); Spacer(Modifier.width(8.dp))
            Text(label, fontWeight = FontWeight.SemiBold, color = if (on) Pink else cs.onSurface)
        }
    }
}

private fun checkerBrush(): ShaderBrush {
    val n = 24; val b = Bitmap.createBitmap(n * 2, n * 2, Bitmap.Config.ARGB_8888)
    for (y in 0 until n * 2) for (x in 0 until n * 2) b.setPixel(x, y, if ((x / n + y / n) % 2 == 0) 0xFFFFFFFF.toInt() else 0xFFE2E5EA.toInt())
    return ShaderBrush(ImageShader(b.asImageBitmap(), TileMode.Repeated, TileMode.Repeated))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun SaveSheet(j: BgRemover.Job, close: () -> Unit) {
    val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme
    var bg by remember { mutableStateOf(if (j.video) BgRemover.Back.GREEN else BgRemover.Back.CLEAR) }
    val phase = BgRemover.phase
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true, confirmValueChange = { BgRemover.phase != "exporting" })
    ModalBottomSheet({ if (BgRemover.phase != "exporting") { if (BgRemover.phase == "done") BgRemover.phase = "ready"; close() } }, sheetState = state, containerColor = cs.surface) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
            when (phase) {
                "exporting" -> {
                    Text(if (j.video) "Making your video" else "Saving", style = MaterialTheme.typography.titleLarge)
                    val n = max(1, j.count)
                    LinearProgressIndicator(progress = { BgRemover.exported / n.toFloat() }, Modifier.fillMaxWidth().padding(vertical = 16.dp).height(6.dp).clip(CircleShape), color = Pink, trackColor = Pink.copy(alpha = 0.15f))
                    Small(if (j.video) "${BgRemover.exported} of $n frames" else "")
                    TextButton({ BgRemover.stopExport() }, Modifier.align(Alignment.End)) { Text("Stop") }
                }
                "done" -> {
                    val f = BgRemover.outFile
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.CheckCircle, null, tint = Online, modifier = Modifier.size(28.dp)); Spacer(Modifier.width(10.dp))
                        Text("Saved", style = MaterialTheme.typography.titleLarge)
                    }
                    if (BgRemover.savedAt.isNotEmpty()) Small(BgRemover.savedAt, Modifier.padding(top = 4.dp))
                    Spacer(Modifier.height(20.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button({ f?.let { openFile(ctx, it.path) } }, Modifier.weight(1f).height(48.dp), enabled = f != null && !f.name.endsWith(".zip")) { Text("Open") }
                        OutlinedButton({ f?.let { AudioEditor.share(ctx, it, "Share") } }, Modifier.weight(1f).height(48.dp), enabled = f != null) { Icon(Icons.Filled.Share, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Share") }
                    }
                    TextButton({ BgRemover.reset(); close() }, Modifier.fillMaxWidth().padding(top = 8.dp)) { Text("Start another") }
                }
                else -> {
                    Text("Background", style = MaterialTheme.typography.titleLarge)
                    Spacer(Modifier.height(14.dp))
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        BgRemover.Back.entries.forEach { b -> Swatch(b, bg == b) { bg = b } }
                    }
                    Small(when {
                        bg == BgRemover.Back.CLEAR && j.video -> "Saves every frame as a see-through PNG, in a .zip"
                        bg == BgRemover.Back.CLEAR -> "PNG with a see-through background"
                        bg == BgRemover.Back.GREEN -> "Drop it onto any background in a video editor"
                        j.video -> "MP4 video with the original sound"
                        else -> "PNG picture"
                    }, Modifier.padding(top = 12.dp))
                    if (BgRemover.error.isNotEmpty()) Text(BgRemover.error, Modifier.padding(top = 8.dp), color = cs.error)
                    Button({ BgRemover.export(ctx, bg) }, Modifier.fillMaxWidth().padding(top = 20.dp).height(52.dp), colors = ButtonDefaults.buttonColors(containerColor = Pink)) {
                        Text(if (j.video) "Make video" else "Save picture")
                    }
                }
            }
        }
    }
}

@Composable private fun Swatch(b: BgRemover.Back, on: Boolean, click: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clip(RoundedCornerShape(12.dp)).clickable { click() }.padding(4.dp)) {
        val shape = RoundedCornerShape(14.dp)
        Box(Modifier.size(56.dp).clip(shape).then(when (b) {
            BgRemover.Back.GREEN -> Modifier.background(Color(0xFF00B140))
            BgRemover.Back.WHITE -> Modifier.background(Color.White)
            BgRemover.Back.BLACK -> Modifier.background(Color.Black)
            BgRemover.Back.BLUR -> Modifier.background(Brush.linearGradient(listOf(Color(0xFF94A3B8), Color(0xFFCBD5E1), Color(0xFF64748B))))
            BgRemover.Back.CLEAR -> Modifier.background(remember { checkerBrush() })
        }).border(if (on) 3.dp else 1.dp, if (on) Pink else cs.outlineVariant, shape))
        Text(b.label, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.labelMedium, color = if (on) cs.onSurface else cs.onSurfaceVariant)
    }
}
