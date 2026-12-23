package com.network.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** What the studio needs from the app around it. Implemented by StudioPhone.kt on Android and StudioPc.kt on the PC. */
interface StudioHost {
    /** "phone" or "pc". The studio picks its layout from the window size, and uses this only for wording. */
    val platform: String
    /** Private folder for projects and the list of media in use. */
    val dir: File
    /** A file packed inside the app, below the "studio" folder. */
    fun asset(path: String): InputStream?
    /** Shows the file picker and waits for the answer. kind: "video", "audio", "image" or "media" (any of them). */
    fun pick(kind: String, many: Boolean): List<Picked>
    /** Opens a media reference that [pick] returned earlier (a path on the PC, a content:// address on the phone). */
    fun open(ref: String): FileInputStream
    /** Puts a finished export where the person will find it. Returns the final file and the text that says where it is. */
    fun publish(tmp: File, name: String): Pair<File, String>
    fun view(f: File)
    fun share(f: File)

    class Picked(val ref: String, val name: String, val mime: String)
}

/**
 * The studio (video editor, animation, background remover, phone screen viewer) is one web app, kept in the "studio" folder of each app and
 * built from the network-studio project. This server gives it its files, the person's media and a place to save, on this device only:
 * it listens on 127.0.0.1, and every address starts with a random key that only the app's own window is given.
 *
 * Shared by the phone and PC apps: keep both copies the same.
 */
object StudioServer {
    private lateinit var host: StudioHost
    @Volatile private var socket: ServerSocket? = null
    private val key = ByteArray(18).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "studio").apply { isDaemon = true } }
    private val outs = ConcurrentHashMap<String, Out>()
    private val finished = ConcurrentHashMap<String, File>()
    /** Extra addresses added by other parts of the app (the screen viewer uses this). First part of the path -> handler. */
    val routes = ConcurrentHashMap<String, (Req, Res) -> Unit>()

    private class Out(val file: File, val raf: RandomAccessFile, val name: String)
    class Req(val method: String, val path: List<String>, val query: Map<String, String>, val headers: Map<String, String>, val body: InputStream, val length: Long)

    @Synchronized fun start(h: StudioHost): Int {
        socket?.let { if (!it.isClosed) return it.localPort }
        host = h; h.dir.mkdirs()
        File(h.dir, "out").deleteRecursively()                        // half-finished exports from a session that was closed
        val s = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")); socket = s
        pool.execute { while (!s.isClosed) { val c = try { s.accept() } catch (_: Exception) { break }; pool.execute { serve(c) } } }
        return s.localPort
    }
    /** Address of one of the studio's screens: "editor", "anim", "bg" or "cast". */
    fun url(h: StudioHost, screen: String) = "http://127.0.0.1:${start(h)}/$key/app/index.html#/$screen"

    // ---------------------------------------------------------------- HTTP
    class Res(private val out: OutputStream, private val head: Boolean) {
        var sent = false; private set
        private val extra = StringBuilder()
        fun header(k: String, v: String) { extra.append(k).append(": ").append(v.replace("\r", "").replace("\n", "")).append("\r\n") }
        /** length -1: unknown, sent in pieces until [end] (a live stream). */
        fun begin(code: Int, type: String, length: Long): OutputStream {
            sent = true
            val word = when (code) { 200 -> "OK"; 206 -> "Partial Content"; 204 -> "No Content"; 404 -> "Not Found"; 403 -> "Forbidden"; 416 -> "Range Not Satisfiable"; else -> "Error" }
            val len = if (length >= 0) "Content-Length: $length\r\n" else "Transfer-Encoding: chunked\r\n"
            // the two Cross-Origin lines let the page use several processor cores for background removal
            out.write(("HTTP/1.1 $code $word\r\nContent-Type: $type\r\n$len${extra}Cache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\n" +
                "Cross-Origin-Opener-Policy: same-origin\r\nCross-Origin-Embedder-Policy: require-corp\r\nCross-Origin-Resource-Policy: same-origin\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
            return if (head) object : OutputStream() { override fun write(b: Int) {}; override fun write(b: ByteArray, o: Int, l: Int) {} } else out
        }
        fun json(o: Any, code: Int = 200) { val b = o.toString().toByteArray(); begin(code, "application/json", b.size.toLong()).write(b) }
        /** One piece of a stream started with length -1. */
        fun piece(b: ByteArray, off: Int = 0, len: Int = b.size - off) {
            if (len <= 0) return
            out.write((Integer.toHexString(len) + "\r\n").toByteArray()); out.write(b, off, len); out.write(CRLF); out.flush()
        }
        fun end() { out.write("0\r\n\r\n".toByteArray()); out.flush() }
        fun flush() = out.flush()
        private companion object { val CRLF = "\r\n".toByteArray() }
    }

    private class Limited(val i: InputStream, var left: Long) : InputStream() {
        override fun read(): Int { if (left <= 0) return -1; val b = i.read(); if (b >= 0) left--; return b }
        override fun read(b: ByteArray, o: Int, l: Int): Int { if (left <= 0) return -1; val n = i.read(b, o, minOf(l.toLong(), left).toInt()); if (n > 0) left -= n; return n }
    }

    private fun line(i: InputStream): String? {
        val b = StringBuilder()
        while (true) { val c = i.read(); if (c < 0) return if (b.isEmpty()) null else b.toString(); if (c == 10) return b.toString().trimEnd('\r'); b.append(c.toChar()); if (b.length > 16384) return null }
    }
    private fun dec(s: String) = try { URLDecoder.decode(s, "UTF-8") } catch (_: Exception) { s }

    private fun serve(c: Socket) {
        try {
            c.tcpNoDelay = true; c.soTimeout = 120_000
            val inp = BufferedInputStream(c.getInputStream(), 65536); val out = BufferedOutputStream(c.getOutputStream(), 65536)
            while (true) {
                val first = line(inp)?.split(' ') ?: return
                if (first.size < 2) return
                val h = HashMap<String, String>()
                while (true) { val l = line(inp) ?: return; if (l.isEmpty()) break; h[l.substringBefore(':').trim().lowercase()] = l.substringAfter(':').trim() }
                val body = Limited(inp, h["content-length"]?.toLongOrNull() ?: 0L)
                val target = first[1]
                val path = target.substringBefore('?').split('/').filter { it.isNotEmpty() }.map { dec(it.replace("+", "%2B")) }
                val q = target.substringAfter('?', "").split('&').filter { it.contains('=') }.associate { dec(it.substringBefore('=')) to dec(it.substringAfter('=')) }
                val res = Res(out, first[0] == "HEAD")
                val local = h["host"].orEmpty().substringBeforeLast(':') in setOf("127.0.0.1", "localhost")
                try {
                    if (!local || path.firstOrNull() != key) res.json(JSONObject().put("error", "No access"), 403)
                    else route(Req(first[0], path.drop(1), q, h, body, body.left), res)
                } catch (e: Exception) { if (res.sent) return; res.json(JSONObject().put("error", e.message ?: e.javaClass.simpleName), 500) }
                while (body.left > 0) if (body.skip(body.left) <= 0 && body.read() < 0) return
                out.flush()
                if (h["connection"].equals("close", true)) return
            }
        } catch (_: Exception) {} finally { try { c.close() } catch (_: Exception) {} }
    }

    private val types = mapOf("html" to "text/html; charset=utf-8", "js" to "text/javascript; charset=utf-8", "mjs" to "text/javascript; charset=utf-8", "css" to "text/css; charset=utf-8",
        "json" to "application/json", "wasm" to "application/wasm", "svg" to "image/svg+xml", "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "webp" to "image/webp", "gif" to "image/gif",
        "avif" to "image/avif", "bmp" to "image/bmp", "mp4" to "video/mp4", "m4v" to "video/mp4", "mov" to "video/quicktime", "webm" to "video/webm", "mkv" to "video/x-matroska", "3gp" to "video/3gpp",
        "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "aac" to "audio/aac", "wav" to "audio/wav", "ogg" to "audio/ogg", "opus" to "audio/ogg", "flac" to "audio/flac", "woff2" to "font/woff2")
    fun mimeOf(name: String) = types[name.substringAfterLast('.', "").lowercase()] ?: "application/octet-stream"

    // ---------------------------------------------------------------- addresses
    private fun route(r: Req, res: Res) {
        when (val where = r.path.firstOrNull()) {
            "app" -> {
                val p = r.path.drop(1).joinToString("/")
                val s = if (r.path.any { it == ".." }) null else host.asset(p)
                if (s == null) res.json(JSONObject().put("error", "Not found"), 404)
                else s.use { val b = it.readBytes(); res.begin(200, mimeOf(p), b.size.toLong()).write(b) }
            }
            "info" -> res.json(JSONObject().put("platform", host.platform))
            "pick" -> res.json(JSONArray(host.pick(r.query["kind"] ?: "media", r.query["many"] == "1").map { remember(it) }))
            "import" -> res.json(import(r))
            "media" -> media(r.path.getOrElse(1) { "" }, r, res)
            "projects" -> projects(r, res)
            "model" -> model(r, res)
            "out" -> output(r, res)
            "view", "share" -> { val f = finished[r.query["id"]]; if (f != null) { if (where == "view") host.view(f) else host.share(f) }; res.json(JSONObject().put("ok", f != null)) }
            else -> (routes[where] ?: throw IllegalArgumentException("Unknown address"))(r, res)
        }
    }

    // ---------------------------------------------------------------- media the person has picked
    private val index get() = File(host.dir, "media.json")
    @Synchronized private fun readIndex() = try { JSONObject(index.readText()) } catch (_: Exception) { JSONObject() }
    private fun remember(p: StudioHost.Picked): JSONObject = synchronized(this) {
        val all = readIndex()
        val id = all.keys().asSequence().firstOrNull { all.getJSONObject(it).optString("ref") == p.ref } ?: UUID.randomUUID().toString().take(13)
        val o = JSONObject().put("ref", p.ref).put("name", p.name).put("mime", p.mime)
        all.put(id, o); write(index, all.toString())
        JSONObject().put("id", id).put("name", p.name).put("mime", p.mime)
    }
    private fun write(f: File, text: String) { val t = File(f.path + ".tmp"); t.writeText(text); if (!t.renameTo(f)) { t.copyTo(f, true); t.delete() } }
    fun safeName(n: String) = n.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ").trim(' ', '.').ifEmpty { "file" }.takeLast(100)

    /** A file dropped onto the window, or a picture made inside the studio. It is kept in the studio's own folder. */
    private fun import(r: Req): JSONObject {
        val name = safeName(r.query["name"] ?: "file"); val d = File(host.dir, "media").apply { mkdirs() }
        val f = File(d, UUID.randomUUID().toString().take(8) + "_" + name)
        f.outputStream().use { r.body.copyTo(it, 1 shl 17) }
        return remember(StudioHost.Picked(f.absolutePath, name, r.query["mime"] ?: mimeOf(name)))
    }

    private fun media(id: String, r: Req, res: Res) {
        val m = readIndex().optJSONObject(id) ?: return res.json(JSONObject().put("error", "Unknown file"), 404)
        val ref = m.getString("ref")
        val s = try { if (ref.startsWith("/") || ref.getOrNull(1) == ':' || ref.startsWith("\\\\")) FileInputStream(ref) else host.open(ref) }
            catch (_: Exception) { return res.json(JSONObject().put("error", "missing"), 404) }
        s.use {
            val ch = s.channel; val size = ch.size()
            val rg = r.headers["range"]?.removePrefix("bytes=")?.substringBefore(',')
            var from = 0L; var to = size - 1
            if (rg != null) {
                val a = rg.substringBefore('-').toLongOrNull(); val b = rg.substringAfter('-', "").toLongOrNull()
                if (a == null) from = maxOf(0, size - (b ?: 0)) else { from = a; if (b != null) to = minOf(b, size - 1) }
                if (from >= size || to < from) { res.header("Content-Range", "bytes */$size"); return res.json(JSONObject(), 416) }
                res.header("Content-Range", "bytes $from-$to/$size")
            }
            res.header("Accept-Ranges", "bytes")
            val out = res.begin(if (rg != null) 206 else 200, m.optString("mime").ifEmpty { mimeOf(m.optString("name")) }, to - from + 1)
            if (r.method == "HEAD") return
            val buf = ByteBuffer.allocate(1 shl 17); var pos = from
            while (pos <= to) {
                buf.clear(); buf.limit(minOf(buf.capacity().toLong(), to - pos + 1).toInt())
                val n = ch.read(buf, pos); if (n <= 0) throw java.io.EOFException()
                out.write(buf.array(), 0, n); pos += n
            }
        }
    }

    // ---------------------------------------------------------------- the optional high-detail model for background removal (IS-Net, free, Apache-2.0)
    private const val MODEL = "https://github.com/danielgatis/rembg/releases/download/v0.0.0/isnet-general-use.onnx"
    private const val MODEL_SHA = "60920e99c45464f2ba57bee2ad08c919a52bbf852739e96947fbb4358c0d964a"
    @Volatile private var fetching = -1.0
    @Volatile private var fetchError = ""
    private fun model(r: Req, res: Res) {
        val f = File(host.dir, "models/isnet.onnx")
        if (r.path.getOrNull(1) == "file") {
            if (!f.exists()) return res.json(JSONObject().put("error", "Not downloaded"), 404)
            val o = res.begin(200, "application/octet-stream", f.length()); f.inputStream().use { it.copyTo(o, 1 shl 17) }; return
        }
        if (r.method == "POST" && !f.exists() && fetching < 0) { fetching = 0.0; fetchError = ""; pool.execute { fetchModel(f) } }
        res.json(JSONObject().put("ready", f.exists()).put("part", fetching).put("error", fetchError))
    }
    private fun fetchModel(f: File) {
        val t = File(f.path + ".part")
        try {
            f.parentFile?.mkdirs(); val c = java.net.URL(MODEL).openConnection().apply { connectTimeout = 20_000; readTimeout = 30_000 }
            val total = c.contentLengthLong; val h = java.security.MessageDigest.getInstance("SHA-256"); val b = ByteArray(1 shl 17); var n = 0L
            c.getInputStream().use { i -> t.outputStream().use { o -> while (true) { val k = i.read(b); if (k < 0) break; o.write(b, 0, k); h.update(b, 0, k); n += k; if (total > 0) fetching = n.toDouble() / total } } }
            if (h.digest().joinToString("") { "%02x".format(it) } != MODEL_SHA) throw java.io.IOException("The download arrived damaged. Try again")
            if (!t.renameTo(f)) throw java.io.IOException("Couldn't save the model")
        } catch (e: Exception) { t.delete(); fetchError = if (e is java.io.IOException && e.message?.startsWith("The download") == true) e.message!! else "Couldn't download it. Check the internet connection" } finally { fetching = -1.0 }
    }

    // ---------------------------------------------------------------- projects: one JSON file each
    private fun projects(r: Req, res: Res) {
        val d = File(host.dir, "projects").apply { mkdirs() }
        val id = r.path.getOrNull(1)
        if (id == null) {
            val l = (d.listFiles { f -> f.name.endsWith(".json") } ?: emptyArray()).sortedByDescending { it.lastModified() }.mapNotNull { f ->
                try { val o = JSONObject(f.readText()); JSONObject().put("id", f.nameWithoutExtension).put("name", o.optString("name")).put("app", o.optString("app")).put("thumb", o.optString("thumb")).put("dur", o.optDouble("dur", 0.0)).put("updated", f.lastModified()) }
                catch (_: Exception) { null }
            }
            return res.json(JSONArray(l))
        }
        if (!Regex("[A-Za-z0-9_-]{1,40}").matches(id)) throw IllegalArgumentException("Bad name")
        val f = File(d, "$id.json")
        when (r.method) {
            "GET" -> if (f.exists()) res.json(f.readText()) else res.json(JSONObject().put("error", "No such project"), 404)
            "PUT" -> { val t = r.body.readBytes().toString(Charsets.UTF_8); JSONObject(t); write(f, t); res.json(JSONObject().put("ok", true)) }
            "DELETE" -> { f.delete(); res.json(JSONObject().put("ok", true)) }
        }
    }

    // ---------------------------------------------------------------- exports: written piece by piece, so a long video never sits in memory
    private fun output(r: Req, res: Res) {
        val id = r.path.getOrNull(1)
        if (id == null) {
            val d = File(host.dir, "out").apply { mkdirs() }; val n = UUID.randomUUID().toString().take(8)
            val f = File(d, "$n.part"); outs[n] = Out(f, RandomAccessFile(f, "rw"), safeName(r.query["name"] ?: "video.mp4"))
            return res.json(JSONObject().put("id", n).put("free", d.usableSpace))
        }
        val o = outs[id] ?: throw IllegalArgumentException("That export has ended")
        when {
            r.method == "DELETE" -> { outs.remove(id); o.raf.close(); o.file.delete(); res.json(JSONObject().put("ok", true)) }
            r.path.getOrNull(2) == "done" -> {
                outs.remove(id); o.raf.close()
                val (file, text) = host.publish(o.file, o.name); finished[id] = file
                val m = remember(StudioHost.Picked(file.absolutePath, o.name, mimeOf(o.name)))
                res.json(JSONObject().put("id", id).put("where", text).put("media", m))
            }
            else -> {
                val at = r.query["at"]?.toLongOrNull() ?: 0L; val buf = ByteArray(1 shl 17)
                synchronized(o) { o.raf.seek(at); while (true) { val n = r.body.read(buf); if (n < 0) break; o.raf.write(buf, 0, n) } }
                res.json(JSONObject().put("ok", true))
            }
        }
    }
}
