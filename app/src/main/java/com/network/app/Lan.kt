package com.network.app

import org.json.JSONObject
import java.io.*
import java.net.*
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** What the transport needs from the app (implemented by Net on Android and Core on the PC). */
interface LanHost {
    val myId: String
    val myName: String
    val tmpDir: File
    fun runMain(r: () -> Unit)
    fun lanUp(link: String, who: String)
    fun lanDown(link: String)
    fun lanJson(link: String, o: JSONObject)
    fun lanProgress(pid: Long, bytes: Long)
    fun lanBin(link: String, data: ByteArray)
}

/**
 * Local-network transport shared by the phone and PC apps.
 * Discovery: a UDP broadcast beacon every 3 s. Link: one TCP connection per pair of devices.
 * Frames: [type:1][length:4][payload]. type 0 = JSON message, type 1 = file chunk ([transfer id:8][bytes]), type 2 = binary audio packet.
 */
object Lan {
    const val TCP = 47631
    const val UDP = 47632
    lateinit var host: LanHost
    private val links = ConcurrentHashMap<String, DataOutputStream>()
    private val pools = ConcurrentHashMap<String, ExecutorService>()
    private val rx = ConcurrentHashMap<Long, OutputStream>()
    private val rxBytes = ConcurrentHashMap<Long, Long>()
    private val dialing = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var started = false
    // diagnostics shown in the apps' Connection panel
    @Volatile var listening = false
    @Volatile var udpOk = false
    @Volatile var beacons = 0
    @Volatile var lastBeacon = ""
    @Volatile var scans = 0
    @Volatile var lastError = ""
    private val linkIp = ConcurrentHashMap<String, String>()
    private val linkVia = ConcurrentHashMap<String, String>()   // link -> "Wi-Fi" | "Bluetooth"
    fun via(link: String): String = linkVia[link] ?: ""
    fun linkCount() = links.size
    private val heard = ConcurrentHashMap.newKeySet<String>()
    fun diag() = "TCP ${if (listening) "ready" else "NOT listening"} · UDP ${if (udpOk) "ready" else "NOT listening"} · " +
        "beacons heard: $beacons${if (lastBeacon.isNotEmpty()) " (last from $lastBeacon)" else ""} · scans: $scans · links: ${links.size}" +
        if (lastError.isNotEmpty()) " · $lastError" else ""

    fun start(h: LanHost) {
        if (started) return; started = true; host = h
        bg { serve() }; bg { listen() }; bg { beacon() }; bg { scanLoop() }
    }
    private fun bg(f: () -> Unit) = Thread { try { f() } catch (_: Exception) {} }.apply { isDaemon = true }.start()

    fun connectTo(ip: String, port: Int = TCP) {
        if (!started) return
        bg { val s = Socket(); s.connect(InetSocketAddress(ip, port), 4000); session(s) }
    }

    fun sendJson(link: String, o: JSONObject) {
        val d = links[link] ?: return
        pools.getOrPut(link) { Executors.newSingleThreadExecutor { r -> Thread(r).apply { isDaemon = true } } }.execute {
            try { frame(d, 0, o.toString().toByteArray(Charsets.UTF_8)) } catch (_: Exception) { try { d.close() } catch (_: Exception) {} }
        }
    }
    fun sendBin(link: String, data: ByteArray) {
        val d = links[link] ?: return
        pools.getOrPut(link) { Executors.newSingleThreadExecutor { r -> Thread(r).apply { isDaemon = true } } }.execute {
            try { frame(d, 2, data) } catch (_: Exception) { try { d.close() } catch (_: Exception) {} }
        }
    }
    /** Blocking; call from a background thread. */
    fun sendChunk(link: String, pid: Long, data: ByteArray, n: Int) {
        val d = links[link] ?: throw IOException("link closed")
        val b = ByteArray(8 + n); ByteBuffer.wrap(b).putLong(pid); System.arraycopy(data, 0, b, 8, n)
        frame(d, 1, b)
    }
    private fun frame(d: DataOutputStream, type: Int, b: ByteArray) = synchronized(d) { d.writeByte(type); d.writeInt(b.size); d.write(b); d.flush() }

    private fun serve() {
        val ss = ServerSocket()
        try { ss.reuseAddress = true; ss.bind(InetSocketAddress(TCP)); listening = true; NLog.add("Wi-Fi: listening on TCP $TCP") } catch (e: Exception) { lastError = "port $TCP busy: ${e.message}"; NLog.add("Wi-Fi: " + lastError); return }
        while (true) { val s = ss.accept(); bg { session(s) } }
    }

    private fun beacon() {
        val sock = DatagramSocket().apply { broadcast = true }
        while (true) {
            val b = JSONObject().put("app", "networkapp").put("id", host.myId).put("name", host.myName).put("port", TCP).toString().toByteArray()
            val targets = mutableSetOf<InetAddress>()
            try {
                NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { ni ->
                    if (ni.isUp && !ni.isLoopback) ni.interfaceAddresses.forEach { ia -> ia.broadcast?.let { targets.add(it) } }
                }
            } catch (_: Exception) {}
            try { targets.add(InetAddress.getByName("255.255.255.255")) } catch (_: Exception) {}
            targets.forEach { try { sock.send(DatagramPacket(b, b.size, it, UDP)) } catch (_: Exception) {} }
            Thread.sleep(3000)
        }
    }

    private fun listen() {
        val sock = DatagramSocket(null)
        try { sock.reuseAddress = true; sock.bind(InetSocketAddress(UDP)); udpOk = true; NLog.add("Wi-Fi: listening for announcements on UDP $UDP") } catch (e: Exception) { lastError = "UDP $UDP busy: ${e.message}"; NLog.add("Wi-Fi: " + lastError); return }
        val buf = ByteArray(2048)
        while (true) {
            val p = DatagramPacket(buf, buf.size); sock.receive(p)
            try {
                val o = JSONObject(String(p.data, 0, p.length))
                if (o.optString("app") != "networkapp") continue
                val rid = o.getString("id"); if (rid == host.myId) continue
                val ip = p.address.hostAddress ?: continue
                beacons++; lastBeacon = ip; if (heard.add(rid)) NLog.add("Wi-Fi: heard ${o.optString("name")} at $ip")
                if (links.containsKey("lan:$rid") || !dialing.add(rid)) continue
                val port = o.optInt("port", TCP)
                bg {
                    try {
                        if (host.myId > rid) Thread.sleep(5000)      // lower id dials first; the other only if that did not happen
                        if (!links.containsKey("lan:$rid")) { val s = Socket(); s.connect(InetSocketAddress(ip, port), 3000); session(s) }
                    } finally { dialing.remove(rid) }
                }
            } catch (_: Exception) {}
        }
    }

    /**
     * Fallback when broadcasts are blocked (Windows firewall, some routers): try the TCP port on every address of the local /24.
     * Only one side has to succeed, so it still works if the other side's firewall blocks incoming connections.
     */
    private fun scanLoop() {
        Thread.sleep(4000)
        while (true) {
            try { scan() } catch (_: Exception) {}
            scans++
            Thread.sleep(if (links.isEmpty()) 10_000 else 60_000)
        }
    }
    private fun scan() {
        val mine = HashSet<String>(); val prefixes = LinkedHashSet<String>()
        NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { ni ->
            val n = ni.name.lowercase()
            if (ni.isUp && !ni.isLoopback && !n.startsWith("rmnet") && !n.startsWith("ccmni") && !n.startsWith("tun") && !n.startsWith("ppp") && !n.startsWith("dummy"))
                ni.interfaceAddresses.forEach { ia ->
                    val a = ia.address
                    if (a is Inet4Address && a.isSiteLocalAddress) { mine.add(a.hostAddress!!); prefixes.add(a.hostAddress!!.substringBeforeLast('.') + ".") }
                }
        }
        val taken = linkIp.values.toSet()
        val pool = Executors.newFixedThreadPool(48) { r -> Thread(r).apply { isDaemon = true } }
        for (pre in prefixes.take(4)) for (i in 1..254) {
            val ip = pre + i
            if (ip in mine || ip in taken) continue
            pool.execute { try { val s = Socket(); s.connect(InetSocketAddress(ip, TCP), 400); NLog.add("Wi-Fi: scan reached $ip"); bg { session(s) } } catch (_: Exception) {} }
        }
        pool.shutdown(); pool.awaitTermination(40, TimeUnit.SECONDS)
    }

    private fun session(s: Socket) {
        try { s.tcpNoDelay = true; s.keepAlive = true; s.soTimeout = 10_000 } catch (_: Exception) {}   // must say hello within 10 s
        runLink(s.getInputStream(), s.getOutputStream(), s.inetAddress?.hostAddress ?: "", "Wi-Fi", { s.soTimeout = 0 }) { try { s.close() } catch (_: Exception) {} }
    }

    /**
     * Runs the same framed protocol over any byte stream that is not a plain TCP socket (Bluetooth RFCOMM).
     * Blocks until the link closes, so call it from its own thread. [addr] is only used for logging.
     */
    fun attach(inp: InputStream, out: OutputStream, addr: String, via: String, close: () -> Unit) {
        val hello = java.util.concurrent.atomic.AtomicBoolean(false)
        Thread { try { Thread.sleep(10_000) } catch (_: Exception) {}; if (!hello.get()) close() }.apply { isDaemon = true; start() }   // no read timeout on these streams
        runLink(inp, out, addr, via, { hello.set(true) }, close)
    }

    private fun runLink(inp: InputStream, outp: OutputStream, ip: String, via: String, onHello: () -> Unit, close: () -> Unit) {
        var link: String? = null
        try {
            val din = DataInputStream(BufferedInputStream(inp, 65536))
            val dout = DataOutputStream(BufferedOutputStream(outp, 65536))
            frame(dout, 0, JSONObject().put("k", "hi").put("id", host.myId).put("name", host.myName).toString().toByteArray())
            while (true) {
                val type = din.readUnsignedByte(); val len = din.readInt()
                if (len < 0 || len > 16_000_000) break
                val buf = ByteArray(len); din.readFully(buf)
                if (type == 0) {
                    val o = JSONObject(String(buf, Charsets.UTF_8))
                    val cur = link
                    if (cur == null) {
                        if (o.optString("k") != "hi") break
                        val id = o.getString("id"); val nm = o.optString("name"); val l = "lan:$id"
                        if (id == host.myId || links.putIfAbsent(l, dout) != null) break
                        link = l; NLog.add("$via: linked with $nm ($id)"); onHello(); linkIp[l] = ip; linkVia[l] = via; host.runMain { host.lanUp(l, "$id|$nm") }
                    } else {
                        if (o.optString("k") == "fe") closeRx(o.getLong("pid"))
                        host.runMain { host.lanJson(cur, o) }
                    }
                } else if (type == 1 && link != null && len > 8) chunk(buf)
                else if (type == 2 && link != null) { val l2 = link; host.runMain { host.lanBin(l2, buf) } }
            }
        } catch (_: Exception) {
        } finally {
            link?.let { l -> NLog.add("$via: link closed $l"); links.remove(l); linkIp.remove(l); linkVia.remove(l); pools.remove(l)?.shutdown(); host.runMain { host.lanDown(l) } }
            close()
        }
    }

    private fun chunk(buf: ByteArray) {
        val pid = ByteBuffer.wrap(buf, 0, 8).long
        val os = rx.getOrPut(pid) { File(host.tmpDir, "$pid.part").also { it.parentFile?.mkdirs() }.outputStream().buffered() }
        os.write(buf, 8, buf.size - 8)
        val add = (buf.size - 8).toLong(); val n = (rxBytes[pid] ?: 0L) + add; rxBytes[pid] = n
        if (n / 262144 != (n - add) / 262144) host.runMain { host.lanProgress(pid, n) }
    }
    private fun closeRx(pid: Long) { try { rx.remove(pid)?.close() } catch (_: Exception) {}; rxBytes.remove(pid) }
}
