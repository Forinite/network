package com.network.app

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.*
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import androidx.compose.runtime.*
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.Segmenter
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.io.File
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import java.util.concurrent.*
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Background remover for videos and pictures.
 *
 * A video is split into frames at the frame rate the person picks (the phone's own decoder does this), and the frames go to a pool of
 * workers, one per spare CPU core, that cut the background out at the same time. Each frame is kept as a JPEG plus a compressed alpha
 * mask, so they can be touched up one by one (erase / restore brushes). Exporting composites every frame in parallel and feeds them,
 * in order, to the phone's video encoder; the original sound is copied across.
 */
object BgRemover {
    class Job(val dir: File, val src: Uri, val name: String, val video: Boolean, val w: Int, val h: Int, var fps: Double, var count: Int, val people: Boolean)

    var job by mutableStateOf<Job?>(null)
    /** idle · splitting · smoothing · ready · exporting · done · error */
    var phase by mutableStateOf("idle")
    var total by mutableIntStateOf(0)
    var split by mutableIntStateOf(0)
    var masked by mutableIntStateOf(0)
    var exported by mutableIntStateOf(0)
    var error by mutableStateOf("")
    var savedAt by mutableStateOf("")
    var outFile by mutableStateOf<File?>(null)
    val edited = mutableStateMapOf<Int, Boolean>()
    val workers = (Runtime.getRuntime().availableProcessors() - 1).coerceIn(2, 6)
    @Volatile private var cancel = false
    @Volatile private var token = Any()      // the job that's current; an older one still winding down sees it isn't and stops
    private val main = Handler(Looper.getMainLooper())
    private fun ui(r: () -> Unit) = main.post(r)

    fun frameFile(j: Job, i: Int) = File(j.dir, "f%05d.jpg".format(i))
    fun maskFile(j: Job, i: Int) = File(j.dir, "m%05d.z".format(i))

    // ------------------------------------------------------------ masks on disk (deflated: masks are mostly 0 and 255, so they shrink a lot)
    fun readMask(j: Job, i: Int): ByteArray {
        val a = ByteArray(j.w * j.h)
        try { InflaterInputStream(maskFile(j, i).inputStream().buffered()).use { s -> var o = 0; while (o < a.size) { val n = s.read(a, o, a.size - o); if (n < 0) break; o += n } } }
        catch (_: Exception) { a.fill(-1) }
        return a
    }
    fun writeMask(j: Job, i: Int, m: ByteArray, f: File = maskFile(j, i)) {
        val t = File(f.path + ".tmp")
        DeflaterOutputStream(t.outputStream().buffered(), Deflater(Deflater.BEST_SPEED)).use { it.write(m) }
        if (!t.renameTo(f)) { f.delete(); t.renameTo(f) }
    }
    fun readFrame(j: Job, i: Int): Bitmap? = try { BitmapFactory.decodeFile(frameFile(j, i).path, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }) } catch (_: Throwable) { null }

    // ------------------------------------------------------------ segmentation
    private interface Seg { fun mask(b: Bitmap): ByteArray; fun close() {} }

    private class People : Seg {
        val client: Segmenter = Segmentation.getClient(SelfieSegmenterOptions.Builder().setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE).enableRawSizeMask().build())
        override fun mask(b: Bitmap): ByteArray {
            val m = Tasks.await(client.process(InputImage.fromBitmap(b, 0)), 30, TimeUnit.SECONDS)
            val buf: ByteBuffer = m.buffer; buf.rewind()
            val f = FloatArray(m.width * m.height); buf.asFloatBuffer().get(f)
            return toAlpha(f, m.width, m.height, b.width, b.height, 0.25f, 0.75f)
        }
        override fun close() { try { client.close() } catch (_: Exception) {} }
    }

    private object U2 {
        val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }
        @Volatile private var s: OrtSession? = null
        fun session(c: Context, threads: Int): OrtSession = s ?: synchronized(this) {
            s ?: env.createSession(c.assets.open("studio/u2netp.onnx").use { it.readBytes() },
                OrtSession.SessionOptions().apply { setIntraOpNumThreads(threads); setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT) }).also { s = it }
        }
    }
    private class Objects(val c: Context) : Seg {
        val sess = U2.session(c, max(1, Runtime.getRuntime().availableProcessors() / workers))
        val inName = sess.inputNames.first()
        override fun mask(b: Bitmap): ByteArray {
            val n = 320
            val sm = Bitmap.createScaledBitmap(b, n, n, true)
            val px = IntArray(n * n); sm.getPixels(px, 0, n, 0, 0, n, n); if (sm !== b) sm.recycle()
            val fb = FloatBuffer.allocate(3 * n * n)
            val mean = floatArrayOf(0.485f, 0.456f, 0.406f); val std = floatArrayOf(0.229f, 0.224f, 0.225f)
            for (ch in 0 until 3) for (i in 0 until n * n) {
                val v = (px[i] shr (16 - ch * 8)) and 0xFF
                fb.put((v / 255f - mean[ch]) / std[ch])
            }
            fb.rewind()
            val out = OnnxTensor.createTensor(U2.env, fb, longArrayOf(1, 3, n.toLong(), n.toLong())).use { t ->
                sess.run(mapOf(inName to t)).use { r ->
                    @Suppress("UNCHECKED_CAST") val v = r.get(0).value as Array<Array<Array<FloatArray>>>
                    val p = FloatArray(n * n); for (y in 0 until n) System.arraycopy(v[0][0][y], 0, p, y * n, n); p
                }
            }
            var lo = Float.MAX_VALUE; var hi = -Float.MAX_VALUE; for (x in out) { if (x < lo) lo = x; if (x > hi) hi = x }
            val span = max(1e-6f, hi - lo); for (i in out.indices) out[i] = (out[i] - lo) / span
            return toAlpha(out, n, n, b.width, b.height, 0.3f, 0.7f)
        }
    }

    /** Scales a confidence map up to the frame (bilinear) and turns it into alpha with a soft but tight edge between [lo] and [hi]. */
    private fun toAlpha(f: FloatArray, mw: Int, mh: Int, w: Int, h: Int, lo: Float, hi: Float): ByteArray {
        val a = ByteArray(w * h); val inv = 1f / (hi - lo)
        for (y in 0 until h) {
            val fy = ((y + 0.5f) * mh / h - 0.5f).coerceIn(0f, (mh - 1).toFloat()); val y0 = fy.toInt(); val y1 = min(y0 + 1, mh - 1); val ty = fy - y0
            for (x in 0 until w) {
                val fx = ((x + 0.5f) * mw / w - 0.5f).coerceIn(0f, (mw - 1).toFloat()); val x0 = fx.toInt(); val x1 = min(x0 + 1, mw - 1); val tx = fx - x0
                val v = (f[y0 * mw + x0] * (1 - tx) + f[y0 * mw + x1] * tx) * (1 - ty) + (f[y1 * mw + x0] * (1 - tx) + f[y1 * mw + x1] * tx) * ty
                val t = ((v - lo) * inv).coerceIn(0f, 1f); val s = t * t * (3 - 2 * t)
                a[y * w + x] = (s * 255 + 0.5f).toInt().toByte()
            }
        }
        return a
    }

    // ------------------------------------------------------------ start
    fun info(c: Context, u: Uri): Triple<String, Boolean, Long> {
        var name = "video"
        try { c.contentResolver.query(u, null, null, null, null)?.use { if (it.moveToFirst()) { val i = it.getColumnIndex(OpenableColumns.DISPLAY_NAME); if (i >= 0) name = it.getString(i) } } } catch (_: Exception) {}
        val video = c.contentResolver.getType(u)?.startsWith("video/") ?: Net.mime(name).startsWith("video/")
        var dur = 0L
        if (video) try { MediaMetadataRetriever().apply { setDataSource(c, u) }.let { r -> dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L; r.release() } } catch (_: Exception) {}
        return Triple(name, video, dur)
    }

    /** [fps] 0 = keep every frame. [maxSide] = longest side of the working frames. */
    fun start(c: Context, u: Uri, fps: Int, people: Boolean, maxSide: Int, smooth: Boolean) {
        if (phase == "splitting" || phase == "smoothing" || phase == "exporting") return
        val app = c.applicationContext
        cancel = false; error = ""; savedAt = ""; outFile = null; split = 0; masked = 0; exported = 0; edited.clear(); total = 0
        File(app.cacheDir, "bg").deleteRecursively()
        val dir = File(app.cacheDir, "bg/" + System.currentTimeMillis()).apply { mkdirs() }
        phase = "splitting"
        val me = Any(); token = me
        fun dead() = cancel || token !== me
        fun post(r: () -> Unit) = ui { if (token === me) r() }
        Thread {
            val pool = Executors.newFixedThreadPool(workers)
            val local = ThreadLocal<Seg>()
            val made = ConcurrentLinkedQueue<Seg>()
            fun seg(): Seg = local.get() ?: (if (people) People() else Objects(app)).also { local.set(it); made.add(it) }
            val inflight = Semaphore(workers * 2)
            val failed = java.util.concurrent.atomic.AtomicReference<String?>(null)
            try {
                val (name, video, _) = info(app, u)
                var jobRef: Job? = null
                fun submit(j: Job, i: Int, b: Bitmap) {
                    inflight.acquire()
                    pool.execute {
                        try {
                            if (!dead()) {
                                frameFile(j, i).outputStream().buffered().use { b.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                                writeMask(j, i, seg().mask(b))
                                post { masked++ }
                            }
                        } catch (e: Throwable) { failed.compareAndSet(null, e.message ?: e.javaClass.simpleName) }
                        finally { b.recycle(); inflight.release() }
                    }
                }
                if (!video) {
                    val b = loadPicture(app, u, maxSide) ?: throw IllegalStateException("Couldn't open that picture")
                    val j = Job(dir, u, name, false, b.width, b.height, 0.0, 1, people); jobRef = j
                    post { total = 1; split = 1; job = j }
                    submit(j, 0, b)
                } else {
                    var n = 0
                    val res = decode(app, u, fps, maxSide, { w, h, est -> val j = Job(dir, u, name, true, w, h, 0.0, 0, people); jobRef = j; post { total = est; job = j } }) { b ->
                        val j = jobRef!!; submit(j, n, b); n++; val k = n; post { split = k; if (k > total) total = k }
                        !dead() && failed.get() == null
                    }
                    val j = jobRef ?: throw IllegalStateException("That video has no picture")
                    j.count = n; j.fps = res
                    if (n == 0) throw IllegalStateException("Couldn't read frames from that video")
                    post { total = n }
                }
                pool.shutdown(); pool.awaitTermination(1, TimeUnit.DAYS)
                failed.get()?.let { throw IllegalStateException(it) }
                if (dead()) { post { phase = "idle"; job = null }; return@Thread }
                val j = jobRef!!
                if (smooth && j.video && j.count > 2) { post { phase = "smoothing" }; smoothMasks(j) }
                post { phase = "ready" }
            } catch (e: Throwable) {
                                post { error = friendly(e); phase = "error" }
            } finally { pool.shutdownNow(); made.forEach { it.close() } }
        }.start()
    }
    fun cancel() { cancel = true; if (phase != "exporting") { phase = "idle"; job = null } }
    fun reset() { cancel = true; phase = "idle"; job = null; error = "" }

    private fun friendly(e: Throwable): String {
        val m = e.message.orEmpty()
        return when {
            e is OutOfMemoryError -> "The phone ran out of memory. Try a lower quality"
            m.contains("Couldn't") || m.contains("has no") -> m
            else -> "Something went wrong. Try a lower quality or frame rate"
        }
    }

    private fun loadPicture(c: Context, u: Uri, maxSide: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        c.contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, o) }
        var s = 1; while (max(o.outWidth, o.outHeight) / (s * 2) >= maxSide) s *= 2
        val b = c.contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = s }) } ?: return null
        val sc = min(1f, maxSide.toFloat() / max(b.width, b.height))
        val w = even((b.width * sc).roundToInt()); val h = even((b.height * sc).roundToInt())
        val r = Bitmap.createScaledBitmap(b, w, h, true); if (r !== b) b.recycle()
        return if (r.config == Bitmap.Config.ARGB_8888) r else r.copy(Bitmap.Config.ARGB_8888, false)
    }
    private fun even(v: Int) = max(2, v and 1.inv())
    private fun mult16(v: Int) = max(16, (v + 8) / 16 * 16)

    /** Lessens flicker: each mask is mixed with its neighbours (1:2:1). Done in parallel, written beside the old ones, then swapped in. */
    private fun smoothMasks(j: Job) {
        val pool = Executors.newFixedThreadPool(workers)
        for (i in 0 until j.count) pool.execute {
            if (cancel) return@execute
            val a = readMask(j, max(0, i - 1)); val b = readMask(j, i); val c = readMask(j, min(j.count - 1, i + 1))
            for (k in b.indices) b[k] = (((a[k].toInt() and 255) + 2 * (b[k].toInt() and 255) + (c[k].toInt() and 255) + 2) shr 2).toByte()
            writeMask(j, i, b, File(j.dir, "s%05d.z".format(i)))
        }
        pool.shutdown(); pool.awaitTermination(1, TimeUnit.DAYS)
        for (i in 0 until j.count) { val s = File(j.dir, "s%05d.z".format(i)); if (s.exists()) { val m = maskFile(j, i); m.delete(); s.renameTo(m) } }
    }

    // ------------------------------------------------------------ splitting a video into frames
    /**
     * Decodes the video and hands a frame to [frame] every 1/[fps] s (every frame if [fps] is 0). Frames are scaled so the longest side is
     * at most [maxSide], rounded to sizes every encoder accepts, and turned upright. Returns the frame rate of what was handed out.
     */
    private fun decode(c: Context, u: Uri, fps: Int, maxSide: Int, ready: (Int, Int, Int) -> Unit, frame: (Bitmap) -> Boolean): Double {
        val ex = MediaExtractor(); ex.setDataSource(c, u, null)
        var tr = -1
        for (i in 0 until ex.trackCount) if (ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) { tr = i; break }
        if (tr < 0) { ex.release(); throw IllegalStateException("That video has no picture") }
        ex.selectTrack(tr)
        val fmt = ex.getTrackFormat(tr)
        val sw = fmt.getInteger(MediaFormat.KEY_WIDTH); val sh = fmt.getInteger(MediaFormat.KEY_HEIGHT)
        val rot = if (fmt.containsKey(MediaFormat.KEY_ROTATION)) fmt.getInteger(MediaFormat.KEY_ROTATION) else 0
        val durUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
        val srcFps = if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) try { fmt.getInteger(MediaFormat.KEY_FRAME_RATE).toDouble() } catch (_: Exception) { fmt.getFloat(MediaFormat.KEY_FRAME_RATE).toDouble() } else 30.0
        val sc = min(1f, maxSide.toFloat() / max(sw, sh))
        val tw = mult16((sw * sc).roundToInt()); val th = mult16((sh * sc).roundToInt())
        val upright = rot == 90 || rot == 270
        val est = max(1, (durUs / 1e6 * (if (fps > 0) fps.toDouble() else srcFps)).roundToInt())
        ready(if (upright) th else tw, if (upright) tw else th, est)
        val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        codec.configure(fmt, null, null, 0); codec.start()
        val info = MediaCodec.BufferInfo()
        val step = if (fps > 0) 1_000_000.0 / fps else 0.0
        var next = 0.0; var kept = 0; var firstPts = -1L; var lastPts = 0L
        var inDone = false; var outDone = false; var go = true
        var mmr: MediaMetadataRetriever? = null
        try {
            while (!outDone && go && !cancel) {
                if (!inDone) {
                    val ii = codec.dequeueInputBuffer(10_000)
                    if (ii >= 0) {
                        val sz = ex.readSampleData(codec.getInputBuffer(ii)!!, 0)
                        if (sz < 0) { codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                        else { codec.queueInputBuffer(ii, 0, sz, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 10_000)
                if (oi >= 0) {
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                    val pts = info.presentationTimeUs
                    if (info.size > 0) {
                        if (firstPts < 0) firstPts = pts
                        val rel = (pts - firstPts).toDouble()
                        if (step == 0.0 || rel + 1000 >= next) {
                            if (step > 0) { while (next <= rel + 1000) next += step }
                            var b: Bitmap? = try { codec.getOutputImage(oi)?.let { img -> try { yuvToBitmap(img, tw, th) } finally { img.close() } } } catch (_: Exception) { null }
                            if (b == null) {     // some decoders don't give the picture this way: fall back to the slow path for this frame
                                if (mmr == null) mmr = MediaMetadataRetriever().apply { setDataSource(c, u) }
                                b = mmr?.getFrameAtTime(pts, MediaMetadataRetriever.OPTION_CLOSEST)?.let { f -> Bitmap.createScaledBitmap(f, if (upright) th else tw, if (upright) tw else th, true).also { if (it !== f) f.recycle() } }
                            } else if (rot != 0) {
                                val r = Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(rot.toFloat()) }, true); if (r !== b) b.recycle(); b = r
                            }
                            if (b != null) { kept++; lastPts = pts; go = frame(b) }
                        }
                    }
                    codec.releaseOutputBuffer(oi, false)
                }
            }
        } finally {
            try { codec.stop() } catch (_: Exception) {}; codec.release(); ex.release(); try { mmr?.release() } catch (_: Exception) {}
        }
        return if (fps > 0) fps.toDouble() else if (kept > 1 && lastPts > firstPts) (kept - 1) * 1e6 / (lastPts - firstPts) else srcFps
    }

    /** YUV 4:2:0 picture from the decoder to an RGB bitmap of [tw] x [th] (sampled straight from the source, so no second scaling step). */
    private fun yuvToBitmap(img: Image, tw: Int, th: Int): Bitmap {
        val crop = img.cropRect; val cw = crop.width(); val ch = crop.height()
        val yP = img.planes[0]; val uP = img.planes[1]; val vP = img.planes[2]
        val yB = yP.buffer; val uB = uP.buffer; val vB = vP.buffer
        val yA = ByteArray(yB.remaining()).also { yB.get(it) }; val uA = ByteArray(uB.remaining()).also { uB.get(it) }; val vA = ByteArray(vB.remaining()).also { vB.get(it) }
        val yr = yP.rowStride; val ur = uP.rowStride; val vr = vP.rowStride; val up = uP.pixelStride; val vp = vP.pixelStride
        val px = IntArray(tw * th)
        val xs = IntArray(tw) { crop.left + it * cw / tw }
        for (y in 0 until th) {
            val sy = crop.top + y * ch / th; val yo = sy * yr; val uo = (sy shr 1) * ur; val vo = (sy shr 1) * vr; val ro = y * tw
            for (x in 0 until tw) {
                val sx = xs[x]
                val yy = ((yA.getOrElse(yo + sx) { 16.toByte() }.toInt() and 255) - 16).coerceAtLeast(0) * 298
                val u = (uA.getOrElse(uo + (sx shr 1) * up) { (-128).toByte() }.toInt() and 255) - 128
                val v = (vA.getOrElse(vo + (sx shr 1) * vp) { (-128).toByte() }.toInt() and 255) - 128
                val r = ((yy + 409 * v + 128) shr 8).coerceIn(0, 255)
                val g = ((yy - 100 * u - 208 * v + 128) shr 8).coerceIn(0, 255)
                val b = ((yy + 516 * u + 128) shr 8).coerceIn(0, 255)
                px[ro + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(px, tw, th, Bitmap.Config.ARGB_8888)
    }

    // ------------------------------------------------------------ joining back up
    /** What goes behind the cut-out. */
    enum class Back(val label: String) { GREEN("Green screen"), WHITE("White"), BLACK("Black"), BLUR("Blurred"), CLEAR("Transparent") }

    /** Frame [i] with its background replaced, as ARGB pixels (transparent where cut out when [b] is CLEAR). */
    fun composite(j: Job, i: Int, b: Back): IntArray? {
        val f = readFrame(j, i) ?: return null
        val w = j.w; val h = j.h
        val src = if (f.width == w && f.height == h) f else Bitmap.createScaledBitmap(f, w, h, true)
        val px = IntArray(w * h); src.getPixels(px, 0, w, 0, 0, w, h)
        var bg: IntArray? = null
        if (b == Back.BLUR) {
            val small = Bitmap.createScaledBitmap(src, max(1, w / 24), max(1, h / 24), true); val big = Bitmap.createScaledBitmap(small, w, h, true)
            bg = IntArray(w * h); big.getPixels(bg, 0, w, 0, 0, w, h); small.recycle(); big.recycle()
        }
        if (src !== f) src.recycle(); f.recycle()
        val m = readMask(j, i)
        val solid = when (b) { Back.GREEN -> 0xFF00B140.toInt(); Back.WHITE -> -1; Back.BLACK -> 0xFF000000.toInt(); else -> 0 }
        for (k in px.indices) {
            val a = m[k].toInt() and 255
            if (b == Back.CLEAR) { px[k] = (px[k] and 0xFFFFFF) or (a shl 24); continue }
            if (a == 255) continue
            val o = bg?.get(k) ?: solid; val p = px[k]
            val r = (((p shr 16) and 255) * a + ((o shr 16) and 255) * (255 - a)) / 255
            val g = (((p shr 8) and 255) * a + ((o shr 8) and 255) * (255 - a)) / 255
            val bb = ((p and 255) * a + (o and 255) * (255 - a)) / 255
            px[k] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bb
        }
        return px
    }

    fun export(c: Context, b: Back) {
        val j = job ?: return
        if (phase == "exporting") return
        val app = c.applicationContext
        cancel = false; exported = 0; savedAt = ""; outFile = null; error = ""; phase = "exporting"
        Thread {
            try {
                val stem = j.name.substringBeforeLast('.').ifEmpty { "video" } + " (no background)"
                val out = when {
                    !j.video -> File(j.dir, "$stem.png").also { f ->
                        val px = composite(j, 0, b) ?: throw IllegalStateException("Couldn't read the picture")
                        Bitmap.createBitmap(px, j.w, j.h, Bitmap.Config.ARGB_8888).let { bm -> f.outputStream().use { bm.compress(Bitmap.CompressFormat.PNG, 100, it) }; bm.recycle() }
                        ui { exported = 1 }
                    }
                    b == Back.CLEAR -> File(j.dir, "$stem.zip").also { pngZip(j, it) }
                    else -> File(j.dir, "$stem.mp4").also { encode(app, j, b, it) }
                }
                if (cancel) { ui { phase = "ready" }; return@Thread }
                val pub = Net.publicCopy(out, out.name, "", "Background remover")
                ui { outFile = out; savedAt = pub; phase = "done" }
            } catch (e: Throwable) { ui { error = friendly(e); phase = "ready" } }
        }.start()
    }
    fun stopExport() { cancel = true }

    /** Runs [make] for every frame on the worker pool, a few frames ahead, and hands the results to [use] strictly in order. */
    private fun <T> ordered(n: Int, make: (Int) -> T, use: (Int, T) -> Unit) {
        val pool = Executors.newFixedThreadPool(workers)
        try {
            val ahead = workers * 2; val q = ArrayDeque<Future<T>>()
            var next = 0
            while (next < min(n, ahead)) { val k = next++; q.add(pool.submit(Callable { make(k) })) }
            for (i in 0 until n) {
                if (cancel) break
                val v = q.removeFirst().get()
                if (next < n) { val k = next++; q.add(pool.submit(Callable { make(k) })) }
                use(i, v)
            }
        } finally { pool.shutdownNow() }
    }

    private fun pngZip(j: Job, f: File) {
        ZipOutputStream(f.outputStream().buffered()).use { z ->
            z.setLevel(Deflater.NO_COMPRESSION)      // PNGs are compressed already
            ordered(j.count, { i ->
                val px = composite(j, i, Back.CLEAR) ?: IntArray(j.w * j.h)
                val bm = Bitmap.createBitmap(px, j.w, j.h, Bitmap.Config.ARGB_8888)
                val bo = java.io.ByteArrayOutputStream(); bm.compress(Bitmap.CompressFormat.PNG, 100, bo); bm.recycle(); bo.toByteArray()
            }) { i, bytes -> z.putNextEntry(ZipEntry("frame_%05d.png".format(i + 1))); z.write(bytes); z.closeEntry(); ui { exported = i + 1 } }
        }
    }

    /** ARGB to I420 (BT.601), chroma from each 2x2 block's average. */
    private fun i420(px: IntArray, w: Int, h: Int): ByteArray {
        val out = ByteArray(w * h * 3 / 2); val uo = w * h; val vo = uo + uo / 4; val cw = w / 2
        for (y in 0 until h) { val r0 = y * w; for (x in 0 until w) { val p = px[r0 + x]; val r = (p shr 16) and 255; val g = (p shr 8) and 255; val b = p and 255
            out[r0 + x] = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).toByte() } }
        for (y in 0 until h / 2) for (x in 0 until cw) {
            var r = 0; var g = 0; var b = 0
            for (dy in 0..1) for (dx in 0..1) { val p = px[(y * 2 + dy) * w + x * 2 + dx]; r += (p shr 16) and 255; g += (p shr 8) and 255; b += p and 255 }
            r = r shr 2; g = g shr 2; b = b shr 2
            out[uo + y * cw + x] = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).toByte()
            out[vo + y * cw + x] = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).toByte()
        }
        return out
    }

    private fun encode(c: Context, j: Job, b: Back, f: File) {
        val w = j.w; val h = j.h; val fps = j.fps.coerceIn(1.0, 60.0)
        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, (w.toLong() * h * fps * 0.18).toInt().coerceIn(1_000_000, 20_000_000))
            setInteger(MediaFormat.KEY_FRAME_RATE, fps.roundToInt().coerceAtLeast(1))
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            if (android.os.Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        }
        val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(fmt) ?: throw IllegalStateException("Couldn't make a video this size. Try a lower quality")
        val enc = MediaCodec.createByCodecName(name)
        enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); enc.start()
        val mux = MediaMuxer(f.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        // the original sound, if the phone can put it in an MP4
        val aex = MediaExtractor(); var aTrack = -1; var aSrc = -1
        try {
            aex.setDataSource(c, j.src, null)
            for (i in 0 until aex.trackCount) if (aex.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { aSrc = i; break }
            if (aSrc >= 0) aTrack = try { mux.addTrack(aex.getTrackFormat(aSrc)) } catch (_: Exception) { -1 }
        } catch (_: Exception) {}
        var vTrack = -1; var started = false
        val info = MediaCodec.BufferInfo()
        val step = 1_000_000.0 / fps
        var outCount = 0L
        fun drain(end: Boolean) {
            var idle = 0
            while (true) {
                val oi = enc.dequeueOutputBuffer(info, if (end) 10_000 else 0)
                when {
                    oi == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!end || ++idle > 300) return
                    oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { vTrack = mux.addTrack(enc.outputFormat); mux.start(); started = true }
                    oi >= 0 -> {
                        val buf = enc.getOutputBuffer(oi)!!
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                        if (info.size > 0 && started) {
                            info.presentationTimeUs = (outCount * step).toLong(); outCount++      // frames come out in the order they went in
                            buf.position(info.offset); buf.limit(info.offset + info.size); mux.writeSampleData(vTrack, buf, info)
                        }
                        enc.releaseOutputBuffer(oi, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    }
                }
            }
        }
        try {
            ordered(j.count, { i -> i420(composite(j, i, b) ?: IntArray(w * h), w, h) }) { i, yuv ->
                var ii = -1
                while (ii < 0) { ii = enc.dequeueInputBuffer(10_000); if (ii < 0) drain(false) }
                val img = enc.getInputImage(ii)
                if (img != null) { putI420(img, yuv, w, h); img.close() } else enc.getInputBuffer(ii)!!.put(yuv)
                enc.queueInputBuffer(ii, 0, yuv.size, (i * step).toLong(), 0)
                drain(false)
                ui { exported = i + 1 }
            }
            var ii = -1; while (ii < 0) { ii = enc.dequeueInputBuffer(10_000); if (ii < 0) drain(false) }
            enc.queueInputBuffer(ii, 0, 0, (j.count * step).toLong(), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drain(true)
            if (started && aTrack >= 0 && !cancel) {
                aex.selectTrack(aSrc)
                val buf = ByteBuffer.allocate(1 shl 20); val ai = MediaCodec.BufferInfo(); val endUs = (j.count * step).toLong()
                while (true) {
                    val n = aex.readSampleData(buf, 0); if (n < 0) break
                    val t = aex.sampleTime; if (t > endUs) break
                    ai.set(0, n, t, if (aex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    mux.writeSampleData(aTrack, buf, ai); aex.advance()
                }
            }
        } finally {
            try { enc.stop() } catch (_: Exception) {}; enc.release()
            try { if (started) mux.stop() } catch (_: Exception) {}; try { mux.release() } catch (_: Exception) {}
            aex.release()
        }
        if (!started) throw IllegalStateException("Couldn't make the video")
    }

    private fun putI420(img: Image, yuv: ByteArray, w: Int, h: Int) {
        val p = img.planes
        val yb = p[0].buffer; val yr = p[0].rowStride
        for (y in 0 until h) { yb.position(y * yr); yb.put(yuv, y * w, w) }
        val cw = w / 2; val chh = h / 2; val uo = w * h; val vo = uo + uo / 4
        for ((pi, off) in listOf(1 to uo, 2 to vo)) {
            val b = p[pi].buffer; val rs = p[pi].rowStride; val ps = p[pi].pixelStride
            for (y in 0 until chh) {
                if (ps == 1) { b.position(y * rs); b.put(yuv, off + y * cw, cw) }
                else for (x in 0 until cw) { val at = y * rs + x * ps; if (at < b.limit()) b.put(at, yuv[off + y * cw + x]) }
            }
        }
    }

    // ------------------------------------------------------------ touch-up brushes
    /** Erase (lower alpha) or restore (raise it) in a soft round brush, between two points so fast strokes stay continuous. Returns the touched box. */
    fun brush(m: ByteArray, w: Int, h: Int, x0: Float, y0: Float, x1: Float, y1: Float, r: Float, erase: Boolean): IntArray {
        val dx = x1 - x0; val dy = y1 - y0; val len = sqrt(dx * dx + dy * dy)
        val steps = max(1, (len / (r * 0.3f)).toInt())
        var l = w; var t = h; var rr = 0; var bb = 0
        for (s in 0..steps) {
            val cx = x0 + dx * s / steps; val cy = y0 + dy * s / steps
            val xa = max(0, (cx - r).toInt()); val xb = min(w - 1, (cx + r).toInt()); val ya = max(0, (cy - r).toInt()); val yb = min(h - 1, (cy + r).toInt())
            if (xa > xb || ya > yb) continue
            l = min(l, xa); t = min(t, ya); rr = max(rr, xb); bb = max(bb, yb)
            val inner = r * 0.55f
            for (y in ya..yb) for (x in xa..xb) {
                val d = sqrt((x - cx) * (x - cx) + (y - cy) * (y - cy)); if (d > r) continue
                val k = if (d <= inner) 1f else 1f - (d - inner) / (r - inner)
                val i = y * w + x; val a = m[i].toInt() and 255
                val na = if (erase) (a * (1f - k)).toInt() else (a + (255 - a) * k).toInt()
                m[i] = (if (erase) min(a, na) else max(a, na)).toByte()
            }
        }
        return intArrayOf(l, t, rr, bb)
    }

    /** A stroke kept so it can be repeated on the following frames. */
    class Stroke(val pts: List<Pair<Float, Float>>, val r: Float, val erase: Boolean)
    fun replay(j: Job, from: Int, count: Int, strokes: List<Stroke>, done: () -> Unit) {
        if (strokes.isEmpty()) { done(); return }
        Thread {
            val pool = Executors.newFixedThreadPool(workers)
            for (i in from until min(j.count, from + count)) pool.execute {
                val m = readMask(j, i)
                strokes.forEach { s -> var p = s.pts.first(); s.pts.forEach { q -> brush(m, j.w, j.h, p.first, p.second, q.first, q.second, s.r, s.erase); p = q } }
                writeMask(j, i, m); ui { edited[i] = true }
            }
            pool.shutdown(); pool.awaitTermination(1, TimeUnit.HOURS); ui(done)
        }.start()
    }
}
