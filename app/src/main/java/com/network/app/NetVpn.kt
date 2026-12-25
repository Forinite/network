package com.network.app

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * Internet sharing for every app on the phone, not just Network's browser.
 *
 * Android hands a VPN app every IP packet the other apps send. Network answers those packets itself: it plays the part of each
 * website the apps talk to (a small TCP endpoint per connection), and carries the bytes through the sharing device using the same
 * streams the browser uses (Tether.openTun). DNS questions are answered by the sharing device's own DNS. Nothing goes over the
 * phone's own networks: the traffic rides the Bluetooth / Wi-Fi / Nearby link between the two devices.
 *
 * Network itself and Google Play services are left out of the tunnel, so the links between devices keep working.
 * Only IPv4 TCP and DNS are carried; other UDP (for example QUIC) is dropped and apps fall back to TCP by themselves.
 */
class NetVpn : VpnService() {
    companion object {
        private const val ADDR = "10.111.0.2"
        private const val DNS_ADDR = "10.111.0.53"
        private const val MTU = 1500
        private const val UP_MAX = 512 * 1024          // bytes from an app waiting to go out, per connection
        private const val FIN = 1; private const val SYN = 2; private const val RST = 4; private const val PSH = 8; private const val ACK = 16

        var running by mutableStateOf(false)
            private set
        @Volatile private var instance: NetVpn? = null
        private val main = Handler(Looper.getMainLooper())

        /** The system's "allow this VPN" screen, or null if it was already allowed. */
        fun permission(c: Context): Intent? = VpnService.prepare(c)
        fun start(c: Context) { try { c.startService(Intent(c, NetVpn::class.java)) } catch (_: Exception) {} }
        fun stop(@Suppress("UNUSED_PARAMETER") c: Context) { instance?.shutdown() }
    }

    private var tun: ParcelFileDescriptor? = null
    private var out: FileOutputStream? = null
    private val outLock = Any()
    @Volatile private var alive = false
    private val conns = ConcurrentHashMap<Long, Conn>()
    private val ipId = AtomicInteger()
    private val UEOF = ByteArray(0)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (alive) return START_STICKY
        if (Tether.using == null) { stopSelf(); return START_NOT_STICKY }
        val b = Builder().setSession("Network internet sharing").addAddress(ADDR, 32).addRoute("0.0.0.0", 0)
            .addDnsServer(DNS_ADDR).setMtu(MTU).setBlocking(true)
        try { b.addDisallowedApplication(packageName) } catch (_: Exception) {}
        try { b.addDisallowedApplication("com.google.android.gms") } catch (_: Exception) {}      // Nearby links run inside Play services
        try { b.setUnderlyingNetworks(arrayOf()) } catch (_: Exception) {}                          // carried by the device-to-device link, not a phone network
        val pfd = try { b.establish() } catch (_: Exception) { null }
        if (pfd == null) { stopSelf(); return START_NOT_STICKY }
        tun = pfd; out = FileOutputStream(pfd.fileDescriptor); alive = true; instance = this
        main.post { running = true }
        Thread({ readLoop(pfd) }, "vpn-read").apply { isDaemon = true; start() }
        Thread({ timerLoop() }, "vpn-timer").apply { isDaemon = true; start() }
        return START_STICKY
    }
    override fun onRevoke() { shutdown() }
    override fun onDestroy() { shutdown(); super.onDestroy() }

    fun shutdown() {
        if (!alive) return
        alive = false
        conns.values.toList().forEach { it.reset(sendRst = false) }; conns.clear()
        try { tun?.close() } catch (_: Exception) {}
        tun = null; out = null; instance = null
        main.post { running = false }
        stopSelf()
    }

    // ------------------------------------------------------------ packets in
    private fun readLoop(pfd: ParcelFileDescriptor) {
        val inp = FileInputStream(pfd.fileDescriptor); val buf = ByteArray(32767)
        while (alive) {
            val n = try { inp.read(buf) } catch (_: Exception) { break }
            if (n <= 0) continue
            try { packet(buf, n) } catch (_: Exception) {}
        }
    }
    private fun u16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
    private fun i32(b: ByteArray, o: Int) = (u16(b, o) shl 16) or u16(b, o + 2)

    private fun packet(b: ByteArray, n: Int) {
        if ((b[0].toInt() shr 4) and 0xF != 4 || n < 20) return
        val ihl = (b[0].toInt() and 0xF) * 4
        val total = min(u16(b, 2), n)
        if (u16(b, 6) and 0x3FFF != 0) return          // fragments: not expected inside the phone, skip
        val src = i32(b, 12); val dst = i32(b, 16)
        when (b[9].toInt() and 0xFF) {
            6 -> tcp(b, ihl, total, src, dst)
            17 -> udp(b, ihl, total, src, dst)
        }
    }

    private fun udp(b: ByteArray, ihl: Int, total: Int, src: Int, dst: Int) {
        if (total < ihl + 8) return
        val sp = u16(b, ihl); val dp = u16(b, ihl + 2)
        if (dp != 53) return
        val q = b.copyOfRange(ihl + 8, total)
        Tether.dns(q) { ans -> writeUdp(dst, 53, src, sp, ans) }
    }

    private fun tcp(b: ByteArray, ihl: Int, total: Int, src: Int, dst: Int) {
        if (total < ihl + 20) return
        val sp = u16(b, ihl); val dp = u16(b, ihl + 2)
        val seq = i32(b, ihl + 4); val ack = i32(b, ihl + 8)
        val off = ((b[ihl + 12].toInt() shr 4) and 0xF) * 4
        val flags = b[ihl + 13].toInt() and 0x3F; val win = u16(b, ihl + 14)
        val ds = ihl + off; val len = max(0, total - ds)
        val key = (sp.toLong() shl 48) or ((dst.toLong() and 0xFFFFFFFFL) shl 16) or dp.toLong()
        val c = conns[key]
        if (flags and RST != 0) { c?.reset(sendRst = false); return }
        if (flags and SYN != 0 && flags and ACK == 0) {
            if (c != null && c.state != 3) { if (c.state == 1) c.sendSynAck(); return }      // the app repeated its SYN
            if (c != null) conns.remove(key, c)
            if (!alive || conns.size > 600 || (dst == ip(DNS_ADDR))) { rawRst(dst, dp, src, sp, 0, seq + 1); return }
            var mss = 536; var ws = -1; var p = ihl + 20
            while (p < ds) {
                when (b[p].toInt() and 0xFF) {
                    0 -> p = ds
                    1 -> p++
                    else -> { val l = b[p + 1].toInt() and 0xFF; if (l < 2) { p = ds } else {
                        if (b[p].toInt() == 2 && l == 4) mss = u16(b, p + 2)
                        if (b[p].toInt() == 3 && l == 3) ws = min(14, b[p + 2].toInt() and 0xFF)
                        p += l } }
                }
            }
            val nc = Conn(key, src, sp, dst, dp, seq + 1, ws, mss, win)
            conns[key] = nc; nc.connect(); return
        }
        if (c == null) { if (len > 0) rawRst(dst, dp, src, sp, ack, seq + len); return }      // late ACKs and FINs of a finished connection are ignored
        c.segment(b, seq, ack, flags, win, ds, len)
    }

    // ------------------------------------------------------------ one app connection
    private class Seg(val seq: Int, val data: ByteArray, var sent: Long)

    private inner class Conn(val key: Long, val appIp: Int, val appPort: Int, val remIp: Int, val remPort: Int, @Volatile var rcvNext: Int,
                             val theirWs: Int, appMss: Int, synWin: Int) {
        val ourScale = if (theirWs >= 0) 7 else 0
        val theirScale = max(0, theirWs)
        val mss = min(max(appMss, 536), MTU - 40)
        val iss = Random.nextInt()
        private val lock = Object()
        var sndNext = iss; var sndUna = iss                  // guarded by lock
        @Volatile var appWin = synWin                        // the SYN's window is never scaled
        val unacked = ArrayDeque<Seg>()                      // guarded by lock
        /** 1 connecting · 2 open · 3 closed */
        @Volatile var state = 1
        val up = LinkedBlockingQueue<ByteArray>(); val upBytes = AtomicInteger()
        @Volatile var lastAdv = 65535
        @Volatile var finRcvd = false; @Volatile var finSent = false; @Volatile var finAcked = false
        var finSeq = 0; var finTime = 0L; var retries = 0
        @Volatile var abort: (() -> Unit)? = null
        @Volatile var lastActive = System.currentTimeMillis()

        fun inflight() = sndNext - sndUna
        fun window(): Int { val free = max(0, UP_MAX - upBytes.get()); return min(65535, free shr ourScale).also { lastAdv = it shl ourScale } }

        fun connect() = Thread({
            val a = Tether.openTun(ipText(remIp) + ":" + remPort, Down(), Up(), { sendFin() }, { killed() })
            if (a == null || !alive) { rawRst(remIp, remPort, appIp, appPort, 0, rcvNext); conns.remove(key); a?.invoke(); return@Thread }
            abort = a
            synchronized(lock) { sndNext = iss + 1; sndUna = iss + 1 }
            sendSynAck()
            synchronized(lock) { state = 2; lock.notifyAll() }
        }, "vpn-open").apply { isDaemon = true; start() }

        fun sendSynAck() {
            val o = if (theirWs >= 0) byteArrayOf(2, 4, (mss shr 8).toByte(), mss.toByte(), 1, 3, 3, ourScale.toByte())
                    else byteArrayOf(2, 4, (mss shr 8).toByte(), mss.toByte())
            writeTcp(remIp, remPort, appIp, appPort, SYN or ACK, iss, rcvNext, min(65535, UP_MAX), null, 0, 0, o)
        }
        fun sendAck() = writeTcp(remIp, remPort, appIp, appPort, ACK, synchronized(lock) { sndNext }, rcvNext, window())

        fun segment(b: ByteArray, seq: Int, ack: Int, flags: Int, win: Int, ds: Int, len: Int) {
            lastActive = System.currentTimeMillis()
            if (flags and ACK != 0) {
                synchronized(lock) {
                    if (ack - sndUna > 0 && ack - sndNext <= 0) {
                        sndUna = ack; retries = 0
                        while (unacked.isNotEmpty() && unacked.first().let { it.seq + it.data.size } - ack <= 0) unacked.removeFirst()
                    }
                    appWin = win shl theirScale
                    lock.notifyAll()
                }
                if (finSent && ack - (finSeq + 1) >= 0) finAcked = true
            }
            var reply = false
            if (len > 0) {
                if (state == 2 && seq == rcvNext && !finRcvd && upBytes.get() + len <= UP_MAX) {
                    up.offer(b.copyOfRange(ds, ds + len)); upBytes.addAndGet(len); rcvNext += len
                }
                reply = true                                   // in order: acknowledges it; otherwise repeats the last ack so the app resends
            }
            if (flags and FIN != 0 && !finRcvd && seq + len == rcvNext && state == 2) {
                finRcvd = true; rcvNext += 1; up.offer(UEOF); reply = true
            }
            if (reply) sendAck()
            if (finRcvd && finAcked) conns.remove(key, this)
        }

        /** The far end finished sending: pass the FIN on. */
        fun sendFin() {
            val s = synchronized(lock) { if (finSent) return; finSeq = sndNext; sndNext += 1; finSent = true; finTime = System.currentTimeMillis(); finSeq }
            writeTcp(remIp, remPort, appIp, appPort, FIN or ACK, s, rcvNext, window())
        }
        /** The stream through the other device is gone. */
        fun killed() {
            if (state == 3) return
            if (finSent && finRcvd) {                  // a clean finish: give the app a moment to acknowledge the last FIN
                state = 3; up.offer(UEOF); synchronized(lock) { lock.notifyAll() }
                main.postDelayed({ conns.remove(key, this) }, 3000); return
            }
            rawRst(remIp, remPort, appIp, appPort, synchronized(lock) { sndNext }, rcvNext)
            close()
        }
        fun reset(sendRst: Boolean) {
            if (state == 3) return
            if (sendRst) rawRst(remIp, remPort, appIp, appPort, synchronized(lock) { sndNext }, rcvNext)
            close(); abort?.invoke()
        }
        private fun close() {
            state = 3; conns.remove(key, this); up.offer(UEOF)
            synchronized(lock) { lock.notifyAll() }
        }

        /** Resends what the app hasn't acknowledged (rarely needed: nothing gets lost inside the phone unless an app's buffer is full). */
        fun timer(now: Long) {
            if (state != 2) return
            val resend = synchronized(lock) {
                val f = unacked.firstOrNull()
                if (f != null && now - f.sent > min(4000L, 400L shl min(retries, 4))) {
                    retries++; val l = unacked.take(8); l.forEach { it.sent = now }; l
                } else null
            }
            resend?.forEach { writeTcp(remIp, remPort, appIp, appPort, ACK or PSH, it.seq, rcvNext, window(), it.data, 0, it.data.size) }
            if (retries > 12) { reset(sendRst = true); return }
            if (finSent && !finAcked && unacked.isEmpty() && now - finTime > 800) { finTime = now; writeTcp(remIp, remPort, appIp, appPort, FIN or ACK, finSeq, rcvNext, window()) }
            if (now - lastActive > 10 * 60_000) reset(sendRst = true)
        }

        /** Bytes from the app, read by the stream that carries them to the other device. */
        inner class Up : InputStream() {
            private var cur: ByteArray? = null; private var pos = 0
            override fun read(): Int { val one = ByteArray(1); return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                var c = cur
                if (c == null || pos >= c.size) {
                    val x = up.take()
                    if (x === UEOF) { up.offer(UEOF); return -1 }
                    c = x; cur = x; pos = 0
                }
                val n = min(len, c.size - pos)
                System.arraycopy(c, pos, b, off, n); pos += n
                upBytes.addAndGet(-n)
                if (lastAdv < 32 * 1024 && UP_MAX - upBytes.get() >= 128 * 1024 && state == 2) sendAck()      // reopen a window that had closed
                return n
            }
        }
        /** Bytes from the far end, cut into TCP segments for the app, as fast as its window allows. */
        inner class Down : OutputStream() {
            override fun write(x: Int) = write(byteArrayOf(x.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                var p = off; val end = off + len
                while (p < end) {
                    val seg: Seg = synchronized(lock) {
                        while (state == 1 || (state == 2 && inflight() >= appWin)) lock.wait(250)
                        if (state != 2) throw IOException("closed")
                        val n = minOf(mss, appWin - inflight(), end - p)
                        val x = Seg(sndNext, b.copyOfRange(p, p + n), System.currentTimeMillis())
                        sndNext += n; unacked.addLast(x); x
                    }
                    writeTcp(remIp, remPort, appIp, appPort, ACK or PSH, seg.seq, rcvNext, window(), seg.data, 0, seg.data.size)
                    p += seg.data.size
                }
            }
        }
    }

    private fun timerLoop() {
        while (alive) {
            try { Thread.sleep(250) } catch (_: Exception) {}
            val now = System.currentTimeMillis()
            conns.values.forEach { try { it.timer(now) } catch (_: Exception) {} }
        }
    }

    // ------------------------------------------------------------ packets out
    private fun ip(s: String): Int = s.split('.').fold(0) { a, p -> (a shl 8) or p.toInt() }
    private fun ipText(v: Int) = "${(v ushr 24) and 0xFF}.${(v ushr 16) and 0xFF}.${(v ushr 8) and 0xFF}.${v and 0xFF}"
    private fun put16(b: ByteArray, o: Int, v: Int) { b[o] = (v shr 8).toByte(); b[o + 1] = v.toByte() }
    private fun put32(b: ByteArray, o: Int, v: Int) { put16(b, o, v ushr 16); put16(b, o + 2, v and 0xFFFF) }
    private fun sum(b: ByteArray, o: Int, len: Int, start: Long): Long {
        var s = start; var i = 0
        while (i + 1 < len) { s += ((b[o + i].toInt() and 0xFF) shl 8 or (b[o + i + 1].toInt() and 0xFF)).toLong(); i += 2 }
        if (i < len) s += ((b[o + i].toInt() and 0xFF) shl 8).toLong()
        return s
    }
    private fun fold(s0: Long): Int { var s = s0; while (s shr 16 != 0L) s = (s and 0xFFFF) + (s shr 16); return s.toInt().inv() and 0xFFFF }
    private fun pseudo(src: Int, dst: Int, proto: Int, len: Int): Long =
        ((src ushr 16) + (src and 0xFFFF) + (dst ushr 16) + (dst and 0xFFFF) + proto + len).toLong()
    private fun ipHeader(p: ByteArray, total: Int, proto: Int, src: Int, dst: Int) {
        p[0] = 0x45; put16(p, 2, total); put16(p, 4, ipId.incrementAndGet() and 0xFFFF); put16(p, 6, 0x4000)
        p[8] = 64; p[9] = proto.toByte(); put32(p, 12, src); put32(p, 16, dst)
        put16(p, 10, fold(sum(p, 0, 20, 0)))
    }
    private fun writeTcp(src: Int, sp: Int, dst: Int, dp: Int, flags: Int, seq: Int, ack: Int, win: Int,
                         data: ByteArray? = null, off: Int = 0, len: Int = 0, opts: ByteArray? = null) {
        val ol = opts?.size ?: 0; val tl = 20 + ol + len; val total = 20 + tl
        val p = ByteArray(total)
        ipHeader(p, total, 6, src, dst)
        put16(p, 20, sp); put16(p, 22, dp); put32(p, 24, seq); put32(p, 28, ack)
        p[32] = (((20 + ol) / 4) shl 4).toByte(); p[33] = flags.toByte(); put16(p, 34, win)
        if (opts != null) System.arraycopy(opts, 0, p, 40, ol)
        if (data != null && len > 0) System.arraycopy(data, off, p, 40 + ol, len)
        put16(p, 36, fold(sum(p, 20, tl, pseudo(src, dst, 6, tl))))
        writeTun(p)
    }
    private fun rawRst(src: Int, sp: Int, dst: Int, dp: Int, seq: Int, ack: Int) = writeTcp(src, sp, dst, dp, RST or ACK, seq, ack, 0)
    private fun writeUdp(src: Int, sp: Int, dst: Int, dp: Int, data: ByteArray) {
        val ul = 8 + data.size; val total = 20 + ul
        val p = ByteArray(total)
        ipHeader(p, total, 17, src, dst)
        put16(p, 20, sp); put16(p, 22, dp); put16(p, 24, ul)
        System.arraycopy(data, 0, p, 28, data.size)
        val c = fold(sum(p, 20, ul, pseudo(src, dst, 17, ul))); put16(p, 26, if (c == 0) 0xFFFF else c)
        writeTun(p)
    }
    private fun writeTun(p: ByteArray) { synchronized(outLock) { try { out?.write(p) } catch (_: Exception) {} } }
}
