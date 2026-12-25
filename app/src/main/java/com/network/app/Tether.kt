package com.network.app

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.*
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.*
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

/**
 * Internet sharing: a device without internet browses through a nearby device that has it, over whatever direct link the two
 * already have (Wi-Fi or a hotspot, Wi-Fi Direct, Nearby, Bluetooth). No hotspot or Wi-Fi network has to be set up for it.
 *
 * The device using the internet (the guest) runs a small HTTP proxy on 127.0.0.1 for the built-in browser. Every connection the
 * browser makes becomes a stream to the sharing device (the host), which opens the real connection on its own internet and
 * relays the bytes. Streams are flow-controlled, so a slow link (Bluetooth) never piles up memory, and many run side by side.
 * The host has to agree to each guest first, can set a data limit, and can stop at any time. Both sides count data live.
 *
 * Binary frames (first byte 0x54): [0x54][op][stream id:4][payload]. The op's top bit is set on frames sent by the host.
 * Control messages are JSON: nsq (who has internet?), nsi (answer), nsr (request), nsa (answer to it), nsx (stop).
 */
object Tether {
    private const val TAG: Byte = 0x54
    private const val OPEN = 1; private const val OK = 2; private const val FAIL = 3; private const val DATA = 4
    private const val CLOSE = 5; private const val ACK = 6; private const val RST = 7; private const val DNS = 8
    private const val FROM_HOST = 0x80
    private const val WINDOW = 768 * 1024L          // bytes a stream may have in flight before it waits for the other side
    private const val ACK_EVERY = 64 * 1024
    private val EOF = ByteArray(0)

    private val main = Handler(Looper.getMainLooper())
    private fun ui(r: () -> Unit) { if (Looper.myLooper() == Looper.getMainLooper()) r() else main.post(r) }
    private fun bg(name: String, f: () -> Unit) = Thread({ try { f() } catch (_: Throwable) {} }, name).apply { isDaemon = true; start() }
    private lateinit var app: Context
    private lateinit var prefs: SharedPreferences
    @Volatile private var inited = false

    fun init(c: Context) {
        if (inited) return; inited = true
        app = c.applicationContext; prefs = app.getSharedPreferences("netshare", 0)
        allowRequests = prefs.getBoolean("allow", true); dataSaver = prefs.getBoolean("saver", false)
        bg("tether-tick") { while (true) { Thread.sleep(1000); tick() } }
    }

    // ------------------------------------------------------------ state the screens read
    /** Host: whether nearby devices may ask to use this phone's internet. */
    var allowRequests by mutableStateOf(true)
        private set
    fun setAllow(on: Boolean) { allowRequests = on; prefs.edit().putBoolean("allow", on).apply(); if (!on) requests.clear() }
    /** Guest: browser loads no pictures, to save data. */
    var dataSaver by mutableStateOf(false)
        private set
    fun setSaver(on: Boolean) { dataSaver = on; prefs.edit().putBoolean("saver", on).apply() }

    class Guest(val id: String, val name: String, val limit: Long) {
        val toGuest = AtomicLong(); val fromGuest = AtomicLong()
        fun used() = toGuest.get() + fromGuest.get()
        fun over() = limit > 0 && used() >= limit
        var rate by mutableLongStateOf(0L); internal var last = 0L; @Volatile internal var stopping = false
    }
    /** Host: devices allowed to use this phone's internet, by device id. */
    val guests = mutableStateMapOf<String, Guest>()
    class Request(val id: String, val name: String)
    /** Host: requests waiting for an answer. */
    val requests = mutableStateListOf<Request>()

    class Host(val id: String, val name: String, val net: String, val open: Boolean, val seen: Long)
    /** Guest: nearby devices that said they have internet. */
    val hosts = mutableStateMapOf<String, Host>()
    /** Guest: id -> "asking" | "declined" | "busy" | "offline" */
    val asks = mutableStateMapOf<String, String>()
    /** Guest: the device whose internet is in use. */
    var using by mutableStateOf<String?>(null)
        private set
    var usingName by mutableStateOf("")
        private set
    var limit by mutableLongStateOf(0L)
        private set
    /** Guest: why the last session ended, shown once. */
    var ended by mutableStateOf("")

    // live counters
    val sesDown = AtomicLong(); val sesUp = AtomicLong()
    private val pendingUsed = AtomicLong(); private val pendingShared = AtomicLong(); private val sharedNow = AtomicLong()
    var rateDown by mutableLongStateOf(0L)
        private set
    var rateUp by mutableLongStateOf(0L)
        private set
    var rateShared by mutableLongStateOf(0L)
        private set
    /** Bytes per second over the last minute (guest: down + up; host: everything shared). */
    val history = mutableStateListOf<Long>()
    val sharedHistory = mutableStateListOf<Long>()
    /** Bumped every second while anything is moving, so screens re-read the counters. */
    var tick by mutableIntStateOf(0)
        private set
    private var lastDown = 0L; private var lastUp = 0L; private var lastShared = 0L; private var flushIn = 5

    private fun tick() {
        val d = sesDown.get(); val u = sesUp.get(); val s = sharedNow.get()
        val rd = d - lastDown; val ru = u - lastUp; val rs = s - lastShared
        lastDown = d; lastUp = u; lastShared = s
        val rates = guests.values.toList().map { g -> val t = g.used(); val r = t - g.last; g.last = t; g to r }
        val active = using != null || guests.isNotEmpty() || rd + ru + rs > 0 || rateDown + rateUp + rateShared > 0
        if (active) ui {
            rateDown = rd; rateUp = ru; rateShared = rs
            history.add(rd + ru); if (history.size > 60) history.removeAt(0)
            sharedHistory.add(rs); if (sharedHistory.size > 60) sharedHistory.removeAt(0)
            rates.forEach { (g, r) -> g.rate = r }
            tick++
        }
        if (--flushIn <= 0) { flushIn = 5; flushUsage() }
    }

    // ------------------------------------------------------------ data usage, kept per day
    private fun day(t: Long = System.currentTimeMillis()) = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(t))
    private fun flushUsage() {
        val u = pendingUsed.getAndSet(0); val s = pendingShared.getAndSet(0)
        if (u == 0L && s == 0L) return
        val d = day()
        prefs.edit().putLong("u$d", prefs.getLong("u$d", 0) + u).putLong("s$d", prefs.getLong("s$d", 0) + s).apply()
    }
    /** [kind] 'u' = used through others, 's' = shared with others. [prefix] "" = all time, "yyyyMM" = a month, "yyyyMMdd" = a day. */
    private fun total(kind: Char, prefix: String): Long {
        val stored = prefs.all.entries.sumOf { (k, v) -> if (k.length == 9 && k[0] == kind && k.substring(1).startsWith(prefix)) (v as? Long) ?: 0L else 0L }
        return stored + (if (kind == 'u') pendingUsed.get() else pendingShared.get())
    }
    fun usedToday() = total('u', day()); fun usedMonth() = total('u', day().take(6)); fun usedAll() = total('u', "")
    fun sharedToday() = total('s', day()); fun sharedMonth() = total('s', day().take(6)); fun sharedAll() = total('s', "")
    fun clearUsage() { prefs.edit().apply { prefs.all.keys.filter { it.length == 9 && (it[0] == 'u' || it[0] == 's') }.forEach { remove(it) } }.apply() }

    // ------------------------------------------------------------ links
    private fun peersSnapshot(): Map<String, String> {
        repeat(3) { try { return HashMap(Net.peers) } catch (_: ConcurrentModificationException) {} }
        return emptyMap()
    }
    fun deviceOf(link: String): String? = peersSnapshot()[link]?.substringBefore('|')
    private fun nameOf(link: String) = peersSnapshot()[link]?.substringAfter('|') ?: "Someone"
    fun via(link: String): String = when {
        !link.startsWith("lan:") -> "Nearby"
        Lan.via(link) == "Bluetooth" -> "Bluetooth"
        Lan.ip(link).startsWith("192.168.49.") -> "Wi-Fi Direct"
        Lan.ip(link).contains("aware") -> "Wi-Fi Aware"           // fe80::…%aware_data0
        else -> "Wi-Fi"
    }
    private fun score(link: String) = when (via(link)) { "Wi-Fi", "Wi-Fi Direct", "Wi-Fi Aware" -> 3; "Nearby" -> 2; else -> 1 }
    /** The fastest direct link to a device, or null if there is none right now. */
    fun bestLink(id: String): String? = peersSnapshot().entries.filter { it.value.startsWith("$id|") }.maxByOrNull { score(it.key) }?.key
    private fun chunk(link: String) = if (link.startsWith("lan:")) 60_000 else 30_000      // Nearby takes at most 32 KB per message

    /** What this phone's internet is ("Wi-Fi", "Mobile data", ...) or null when it has none. */
    fun internet(): String? {
        val n = internetNetwork() ?: return null
        val c = cm().getNetworkCapabilities(n) ?: return "Internet"
        return when {
            c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile data"
            c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Internet"
        }
    }
    private fun cm() = app.getSystemService(ConnectivityManager::class.java)
    private fun ok(n: Network?) = n != null && cm().getNetworkCapabilities(n)?.let { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) } == true
    /** A network that really reaches the internet. The active one first; otherwise any (a phone on a Wi-Fi with no internet may still have mobile data). */
    @Suppress("DEPRECATION")
    private fun internetNetwork(): Network? = cm().activeNetwork?.takeIf { ok(it) } ?: cm().allNetworks.firstOrNull { ok(it) }

    // ------------------------------------------------------------ control messages (called by Net on the main thread)
    fun handle(from: String, o: JSONObject) {
        val id = deviceOf(from) ?: return
        when (o.optString("k")) {
            "nsq" -> Net.sendJsonTo(from, JSONObject().put("k", "nsi").put("net", internet() ?: "").put("open", allowRequests))
            "nsi" -> {
                val net = o.optString("net")
                if (net.isEmpty()) hosts.remove(id) else hosts[id] = Host(id, nameOf(from), net, o.optBoolean("open"), System.currentTimeMillis())
            }
            "nsr" -> {
                val name = o.optString("name").ifEmpty { nameOf(from) }
                when {
                    internet() == null -> Net.sendJsonTo(from, JSONObject().put("k", "nsa").put("ok", false).put("why", "offline"))
                    !allowRequests -> Net.sendJsonTo(from, JSONObject().put("k", "nsa").put("ok", false).put("why", "busy"))
                    guests.containsKey(id) -> Net.sendJsonTo(from, JSONObject().put("k", "nsa").put("ok", true).put("limit", guests[id]!!.limit))
                    requests.none { it.id == id } -> {
                        requests.add(Request(id, name))
                        if (!Net.uiVisible) Net.notify("Internet sharing", "$name wants to use your internet")
                    }
                }
            }
            "nsa" -> {
                if (o.optBoolean("ok")) {
                    asks.remove(id)
                    if (using != id) { sesDown.set(0); sesUp.set(0); lastDown = 0; lastUp = 0; history.clear() }
                    using = id; usingName = hosts[id]?.name ?: nameOf(from); limit = o.optLong("limit"); ended = ""
                    startProxy()
                } else asks[id] = o.optString("why", "declined")
            }
            "nsx" -> {
                if (o.optString("role") == "host" && using == id) {
                    endUse(if (o.optString("why") == "limit") "You've used the data limit $usingName set" else "$usingName stopped sharing")
                } else if (o.optString("role") == "guest") { guests.remove(id); closeStreams(true, id) }
            }
        }
    }

    // ------------------------------------------------------------ guest actions
    fun query() {
        val now = System.currentTimeMillis()
        hosts.values.filter { now - it.seen > 15_000 || bestLink(it.id) == null }.forEach { hosts.remove(it.id) }
        peersSnapshot().keys.forEach { Net.sendJsonTo(it, JSONObject().put("k", "nsq")) }
    }
    fun ask(id: String) {
        val l = bestLink(id) ?: return
        asks[id] = "asking"; Net.sendJsonTo(l, JSONObject().put("k", "nsr").put("name", Net.myName))
    }
    fun stopUsing() {
        val id = using ?: return
        bestLink(id)?.let { Net.sendJsonTo(it, JSONObject().put("k", "nsx").put("role", "guest")) }
        endUse("")
    }
    private fun endUse(why: String) { using = null; ended = why; closeStreams(false, null); stopProxy(); NetVpn.stop(app); flushUsage() }

    // ------------------------------------------------------------ host actions
    fun allow(r: Request, limit: Long) {
        requests.remove(r)
        guests[r.id] = Guest(r.id, r.name, limit)
        bestLink(r.id)?.let { Net.sendJsonTo(it, JSONObject().put("k", "nsa").put("ok", true).put("limit", limit)) }
    }
    fun decline(r: Request) {
        requests.remove(r)
        bestLink(r.id)?.let { Net.sendJsonTo(it, JSONObject().put("k", "nsa").put("ok", false).put("why", "declined")) }
    }
    fun stopGuest(id: String, why: String = "") {
        guests.remove(id) ?: return
        bestLink(id)?.let { Net.sendJsonTo(it, JSONObject().put("k", "nsx").put("role", "host").put("why", why)) }
        closeStreams(true, id); flushUsage()
    }

    // ------------------------------------------------------------ streams
    private class Stream(val key: String, val sid: Int, val link: String, val hostSide: Boolean, val peer: String) {
        @Volatile var sock: Socket? = null
        // instead of a socket, a stream can feed the all-apps tunnel (NetVpn)
        @Volatile var out: java.io.OutputStream? = null
        @Volatile var onHalfClose: (() -> Unit)? = null
        @Volatile var onKill: (() -> Unit)? = null
        val q = LinkedBlockingQueue<ByteArray>()
        val ready = CountDownLatch(1); @Volatile var ok = false; @Volatile var err = ""
        private val lock = Object(); private var inFlight = 0L
        @Volatile var sentEof = false; @Volatile var gotEof = false; @Volatile var drained = false; @Volatile var dead = false
        var unacked = 0
        val dir = if (hostSide) FROM_HOST else 0
        fun waitWindow(n: Int): Boolean {
            synchronized(lock) { while (!dead && inFlight + n > WINDOW) lock.wait(500); inFlight += n }
            return !dead
        }
        fun acked(n: Int) = synchronized(lock) { inFlight = max(0L, inFlight - n); lock.notifyAll() }
        fun kill() {
            if (dead) return
            dead = true; synchronized(lock) { lock.notifyAll() }; q.offer(EOF); try { sock?.close() } catch (_: Exception) {}
            try { onKill?.invoke() } catch (_: Exception) {}
        }
    }
    private val streams = ConcurrentHashMap<String, Stream>()
    private val nextSid = AtomicInteger(1)
    private fun key(hostSide: Boolean, link: String, sid: Int) = (if (hostSide) "h" else "g") + link + "/" + sid

    private fun send(link: String, op: Int, sid: Int, data: ByteArray? = null, off: Int = 0, len: Int = data?.size ?: 0) {
        val b = ByteArray(6 + len)
        b[0] = TAG; b[1] = op.toByte(); ByteBuffer.wrap(b, 2, 4).putInt(sid)
        if (data != null && len > 0) System.arraycopy(data, off, b, 6, len)
        Net.sendBinTo(link, b)
    }

    private fun count(s: Stream, n: Int, out: Boolean) {
        if (s.hostSide) {
            sharedNow.addAndGet(n.toLong()); pendingShared.addAndGet(n.toLong())
            val g = guests[s.peer] ?: return
            if (out) g.toGuest.addAndGet(n.toLong()) else g.fromGuest.addAndGet(n.toLong())
            if (g.over() && !g.stopping) { g.stopping = true; ui { stopGuest(g.id, "limit") } }
        } else {
            if (out) sesUp.addAndGet(n.toLong()) else sesDown.addAndGet(n.toLong())
            pendingUsed.addAndGet(n.toLong())
        }
    }

    /** Local socket -> the other device. */
    private fun pump(s: Stream, inp: InputStream) = bg("tether-up") {
        val buf = ByteArray(chunk(s.link))
        try {
            while (!s.dead) {
                val n = inp.read(buf); if (n < 0) break
                if (n == 0) continue
                if (!s.waitWindow(n)) break
                send(s.link, DATA or s.dir, s.sid, buf, 0, n); count(s, n, true)
            }
        } catch (_: Exception) {}
        if (!s.dead) { s.sentEof = true; send(s.link, CLOSE or s.dir, s.sid); maybeEnd(s) }
    }
    /** The other device -> local socket. */
    private fun writer(s: Stream) = bg("tether-down") {
        try {
            val out = s.out ?: s.sock!!.getOutputStream()
            while (true) {
                val b = s.q.take(); if (b === EOF) break
                out.write(b); s.unacked += b.size
                if (s.q.isEmpty()) out.flush()
                if (s.unacked >= ACK_EVERY || (s.q.isEmpty() && s.unacked > 0)) {
                    send(s.link, ACK or s.dir, s.sid, ByteBuffer.allocate(4).putInt(s.unacked).array()); s.unacked = 0
                }
            }
            out.flush()
            if (s.gotEof && !s.dead) {
                val h = s.onHalfClose
                if (h != null) h() else try { s.sock?.shutdownOutput() } catch (_: Exception) {}
                s.drained = true; maybeEnd(s)
            }
        } catch (_: Exception) {
            if (!s.dead) { send(s.link, RST or s.dir, s.sid); finish(s) }
        }
    }
    private fun maybeEnd(s: Stream) { if (s.sentEof && s.drained) finish(s) }
    private fun finish(s: Stream) { streams.remove(s.key); s.kill() }
    private fun closeStreams(hostSide: Boolean, peer: String?) {
        streams.values.filter { it.hostSide == hostSide && (peer == null || it.peer == peer) }.forEach { send(it.link, RST or it.dir, it.sid); finish(it) }
    }
    /** A link went away: its streams can't continue (the browser simply retries on the next best link). */
    fun linkDown(link: String) {
        streams.values.filter { it.link == link }.forEach { finish(it) }
        val id = deviceOf(link)
        if (id != null) ui { if (bestLink(id) == null) hosts.remove(id) }
    }

    /** Binary frames, straight from the link's reader thread (Wi-Fi / Bluetooth) or Nearby's callback. Never blocks. */
    fun onBin(link: String, b: ByteArray) {
        if (b.size < 6 || b[0] != TAG) return
        val raw = b[1].toInt() and 0xFF; val op = raw and 0x7F
        val hostSide = raw and FROM_HOST == 0          // frames from the guest belong to the host's streams, and the other way round
        val sid = ByteBuffer.wrap(b, 2, 4).int
        if (op == DNS) { if (hostSide) hostDns(link, sid, b.copyOfRange(6, b.size)) else dnsWaiting.remove(sid)?.let { countDown(b.size - 6); it(b.copyOfRange(6, b.size)) }; return }
        val s = streams[key(hostSide, link, sid)]
        when (op) {
            OPEN -> if (hostSide) hostOpen(link, sid, String(b, 6, b.size - 6, Charsets.UTF_8))
            OK -> s?.let { it.ok = true; it.ready.countDown() }
            FAIL -> s?.let { it.err = String(b, 6, b.size - 6, Charsets.UTF_8); it.ready.countDown() }
            DATA -> if (s == null) send(link, RST or (if (hostSide) FROM_HOST else 0), sid)
                    else { val d = b.copyOfRange(6, b.size); count(s, d.size, false); s.q.offer(d) }
            ACK -> if (b.size >= 10) s?.acked(ByteBuffer.wrap(b, 6, 4).int)
            CLOSE -> s?.let { it.gotEof = true; it.q.offer(EOF) }      // the writer finishes what is queued, then ends the stream
            RST -> s?.let { finish(it) }
        }
    }

    // ------------------------------------------------------------ host: opening real connections
    private fun hostOpen(link: String, sid: Int, target: String) {
        val id = deviceOf(link); val g = id?.let { guests[it] }
        if (id == null || g == null || g.over()) { send(link, FAIL or FROM_HOST, sid, "Not allowed".toByteArray()); return }
        val s = Stream(key(true, link, sid), sid, link, true, id); streams[s.key] = s
        bg("tether-open") {
            try {
                val host = target.substringBeforeLast(':').trim('[', ']'); val port = target.substringAfterLast(':').toInt()
                if (port !in 1..65535 || host.isEmpty()) throw IOException("Bad address")
                val sock = connectOut(host, port)
                if (s.dead) { sock.close(); return@bg }
                s.sock = sock
                send(link, OK or FROM_HOST, sid)
                writer(s); pump(s, sock.getInputStream())
            } catch (e: Exception) {
                streams.remove(s.key); send(link, FAIL or FROM_HOST, sid, (e.message ?: "Couldn't connect").take(200).toByteArray())
            }
        }
    }
    private fun connectOut(host: String, port: Int): Socket {
        val net = internetNetwork() ?: throw IOException("This phone is offline")
        val addrs = net.getAllByName(host).filter { allowed(it) }.sortedBy { if (it is Inet4Address) 0 else 1 }
        if (addrs.isEmpty()) throw IOException("That address can't be reached")
        var last: Exception? = null
        for (a in addrs) {
            try {
                val s = net.socketFactory.createSocket()
                s.tcpNoDelay = true; s.receiveBufferSize = 256 * 1024; s.sendBufferSize = 256 * 1024
                s.connect(InetSocketAddress(a, port), 10_000)
                return s
            } catch (e: Exception) { last = e }
        }
        throw last ?: IOException("Couldn't connect")
    }
    /** Guests reach the internet only, never this phone itself or the networks it is on. */
    private fun allowed(a: InetAddress): Boolean {
        if (a.isLoopbackAddress || a.isAnyLocalAddress || a.isLinkLocalAddress || a.isSiteLocalAddress || a.isMulticastAddress) return false
        val b = a.address
        if (a is Inet4Address && (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 64) return false      // carrier-grade NAT
        if (a is Inet6Address && (b[0].toInt() and 0xFE) == 0xFC) return false                                         // unique local
        return true
    }

    // ------------------------------------------------------------ the all-apps tunnel (NetVpn) uses these
    /**
     * Opens a connection to [target] ("ip:port") through the sharing device. Bytes from the other end are written to [out];
     * bytes to send are read from [inp] until it ends. [onHalfClose]: the other end finished sending. [onKill]: the stream is gone.
     * Returns a function that aborts the stream, or null if it couldn't be opened. Blocks while connecting.
     */
    fun openTun(target: String, out: java.io.OutputStream, inp: InputStream, onHalfClose: () -> Unit, onKill: () -> Unit): (() -> Unit)? {
        val s = try { openRemote(target) } catch (_: Exception) { return null }
        s.out = out; s.onHalfClose = onHalfClose; s.onKill = onKill
        writer(s); pump(s, inp)
        return { if (!s.dead) { send(s.link, RST or s.dir, s.sid); finish(s) } }
    }
    private val dnsWaiting = ConcurrentHashMap<Int, (ByteArray) -> Unit>()
    /** Guest: a DNS query (raw UDP payload), answered by the sharing device's own DNS. */
    fun dns(query: ByteArray, answer: (ByteArray) -> Unit) {
        val id = using ?: return; val link = bestLink(id) ?: return
        val qid = nextSid.getAndIncrement()
        dnsWaiting[qid] = answer; main.postDelayed({ dnsWaiting.remove(qid) }, 10_000)
        send(link, DNS, qid, query); sesUp.addAndGet(query.size.toLong()); pendingUsed.addAndGet(query.size.toLong())
    }
    private fun hostDns(link: String, qid: Int, query: ByteArray) {
        val id = deviceOf(link) ?: return
        if (guests[id]?.over() != false || query.size > 1500) return
        bg("tether-dns") {
            val net = internetNetwork() ?: return@bg
            val servers = (cm().getLinkProperties(net)?.dnsServers ?: emptyList()).ifEmpty { listOf(InetAddress.getByName("8.8.8.8")) }
            for (srv in servers.take(3)) {
                try {
                    DatagramSocket().use { ds ->
                        net.bindSocket(ds); ds.soTimeout = 4000
                        ds.send(DatagramPacket(query, query.size, srv, 53))
                        val buf = ByteArray(4096); val p = DatagramPacket(buf, buf.size); ds.receive(p)
                        send(link, DNS or FROM_HOST, qid, buf, 0, p.length)
                        val n = (query.size + p.length).toLong()
                        sharedNow.addAndGet(n); pendingShared.addAndGet(n); guests[id]?.toGuest?.addAndGet(n)
                    }
                    return@bg
                } catch (_: Exception) {}
            }
        }
    }
    /** Guest side DNS answers are counted here as they arrive. */
    internal fun countDown(n: Int) { sesDown.addAndGet(n.toLong()); pendingUsed.addAndGet(n.toLong()) }

    // ------------------------------------------------------------ guest: the local proxy the browser uses
    private var server: ServerSocket? = null
    @Volatile var port = 0
        private set

    @Synchronized fun startProxy(): Int {
        server?.let { if (!it.isClosed) return port }
        val ss = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1")); server = ss; port = ss.localPort
        bg("tether-proxy") { while (!ss.isClosed) { val c = try { ss.accept() } catch (_: Exception) { break }; bg("tether-client") { client(c) } } }
        return port
    }
    @Synchronized fun stopProxy() { try { server?.close() } catch (_: Exception) {}; server = null; port = 0 }

    private fun openRemote(target: String): Stream {
        val id = using ?: throw IOException("Not connected to a device with internet")
        val link = bestLink(id) ?: throw IOException("$usingName isn't connected right now")
        val sid = nextSid.getAndIncrement()
        val s = Stream(key(false, link, sid), sid, link, false, id); streams[s.key] = s
        send(link, OPEN, sid, target.toByteArray())
        if (!s.ready.await(25, TimeUnit.SECONDS) || !s.ok) { streams.remove(s.key); throw IOException(s.err.ifEmpty { "No answer from $usingName" }) }
        return s
    }

    private fun client(c: Socket) {
        try {
            c.tcpNoDelay = true
            val inp = BufferedInputStream(c.getInputStream(), 65536)
            val head = readHead(inp) ?: run { c.close(); return }
            val lines = head.split("\r\n")
            val parts = lines[0].split(" ")
            if (parts.size < 2) { c.close(); return }
            val method = parts[0]; val target = parts[1]; val ver = parts.getOrElse(2) { "HTTP/1.1" }
            val connect = method.equals("CONNECT", true)
            var first: ByteArray? = null
            val hostPort = if (connect) target else {
                val u = URL(target)
                val sb = StringBuilder("$method ${u.file.ifEmpty { "/" }} $ver\r\n")
                lines.drop(1).filter { it.isNotEmpty() && !it.startsWith("Proxy-", true) && !it.startsWith("Connection:", true) && !it.startsWith("Keep-Alive:", true) }
                    .forEach { sb.append(it).append("\r\n") }
                sb.append("Connection: close\r\n\r\n"); first = sb.toString().toByteArray(Charsets.ISO_8859_1)
                "${u.host}:${if (u.port > 0) u.port else u.defaultPort}"
            }
            val s = try { openRemote(hostPort) } catch (e: Exception) { fail(c, connect, e.message ?: "Couldn't connect"); return }
            s.sock = c
            if (connect) c.getOutputStream().apply { write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray()); flush() }
            else first?.let { if (s.waitWindow(it.size)) { send(s.link, DATA, s.sid, it); count(s, it.size, true) } }
            writer(s); pump(s, inp)
        } catch (_: Exception) { try { c.close() } catch (_: Exception) {} }
    }
    private fun readHead(inp: InputStream): String? {
        val b = java.io.ByteArrayOutputStream(); var m = 0
        while (b.size() < 65536) {
            val x = inp.read(); if (x < 0) return null
            b.write(x)
            m = when { x == '\r'.code && (m == 0 || m == 2) -> m + 1; x == '\n'.code && (m == 1 || m == 3) -> m + 1; else -> 0 }
            if (m == 4) return b.toString("ISO-8859-1")
        }
        return null
    }
    private fun fail(c: Socket, connect: Boolean, why: String) {
        try {
            val html = "<html><head><meta name=viewport content='width=device-width'></head><body style='font-family:sans-serif;padding:24px;color:#333'>" +
                "<h3>Page didn't load</h3><p>${why.replace("<", "&lt;")}</p></body></html>"
            val body = html.toByteArray()
            c.getOutputStream().apply {
                write(("HTTP/1.1 502 Bad Gateway\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${if (connect) 0 else body.size}\r\nConnection: close\r\n\r\n").toByteArray())
                if (!connect) write(body); flush()
            }
        } catch (_: Exception) {}
        try { c.close() } catch (_: Exception) {}
    }
}
