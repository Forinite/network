package com.network.app

import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.TreeMap
import java.util.UUID
import kotlin.random.Random

/** What the mesh needs from the app (implemented by Net on Android and Core on the PC). */
interface MeshHost {
    val myId: String
    val myName: String
    /** Live links: link id -> "deviceId|name". Only called on the main thread. */
    fun meshLinks(): Map<String, String>
    fun meshSendJson(link: String, o: JSONObject)
    fun meshSendBin(link: String, b: ByteArray)
    fun runMain(r: () -> Unit)
    fun meshLater(ms: Long, r: () -> Unit)
    /** Something the UI shows changed (redraw). */
    fun meshChanged()
    /** A setting changed (the "Make calls ring" option): save it. */
    fun meshSave()
    /** True if an incoming call may be answered without asking (the microphone can be used right now). */
    fun canAutoAnswer(): Boolean
    fun callAudio(): CallAudio
    /** The call started, changed state or ended: ringtone, notification, keeping the microphone alive in the background. */
    fun callStateChanged(c: Mesh.Call?)
    /** A message that is not a call arrived through the mesh, addressed to this device (e.g. a private message from someone several hops away). */
    fun meshData(src: String, o: JSONObject) {}
    /** Voice started / stopped passing through this device (own call or relaying): pause radio searching, keep the CPU awake. */
    fun meshBusy(on: Boolean) {}
    /** Higher = better link for voice, when two devices are linked in more than one way. */
    fun linkScore(link: String): Int = 0
    /** This app's version number, told to others so they can offer to update. 0 = don't take part. */
    val appVersion: Int get() = 0
    fun peerVersion(id: String, name: String, version: Int) {}
}

/** Microphone and speaker for a call: 16 kHz, mono, 16-bit. */
interface CallAudio {
    /** Starts the microphone. [onFrame] gets exactly Mesh.FRAME samples at a time, on a background thread. False if it can't be used. */
    fun startMic(onFrame: (ShortArray) -> Unit): Boolean
    fun stopMic()
    fun openSpeaker(): Boolean
    /** Blocks until the samples are queued, which paces the playback loop. */
    fun play(pcm: ShortArray)
    fun closeSpeaker()
    /** Loudspeaker on / off (phones). */
    fun setLoud(on: Boolean) {}
}

/**
 * Mesh layer shared by the phone and PC apps.
 *
 * Presence: every device floods a small "mp" beacon every 8 s (hop limit 8). Each device remembers, for every other device it hears,
 * which of its own links the beacon arrived on first: that link is the next hop towards that device. So two people can reach each other
 * even when they are only connected through other people's phones or PCs.
 *
 * Unicast ("mu"): a message for one device goes to the next hop only; if the route is unknown it is flooded (with duplicate suppression).
 *
 * Calls: signalling travels as unicast messages; the voice is 4-bit ADPCM, one 64 ms block (1025 samples at 16 kHz, 516 bytes) per
 * packet, routed the same way as a binary packet:
 *   0x56 | hops left:1 | call id:4 | seq:4 | dst length:1 | dst | src length:1 | src | ADPCM block
 * About 8 KB/s each way, which Bluetooth, Wi-Fi and Nearby connections all carry easily, including through a few relays.
 */
object Mesh {
    const val RATE = 16000
    const val FRAME = Adpcm.S                 // 1025 samples = 64 ms at 16 kHz
    /** Offer the 8-bit µ-law voice format (twice the data of ADPCM, clearer). Set false to always use 4-bit ADPCM. */
    const val CLEAR_VOICE = true
    private const val TTL = 8
    private const val VOICE: Byte = 0x56
    private lateinit var host: MeshHost
    private var started = false

    // ---------------------------------------------------------------- presence and routing (main thread only)
    class Peer(val id: String, var name: String, @Volatile var via: String, var hops: Int, @Volatile var seen: Long)
    private val reach = java.util.concurrent.ConcurrentHashMap<String, Peer>()
    /** Copy of the live links that the voice threads may read. */
    @Volatile private var links: Map<String, String> = emptyMap()
    @Volatile private var lastVoice = 0L
    private var wasBusy = false
    private var lastReach = emptySet<String>()
    private val seenMid = LinkedHashSet<String>()
    private val seenVoice = LinkedHashSet<String>()

    /** "Make calls ring": on = an incoming call rings and waits for Answer; off = it connects as soon as the other person calls. */
    @Volatile var ringIncoming = true

    private fun now() = System.currentTimeMillis()

    fun start(h: MeshHost) {
        if (started) return; started = true; host = h
        h.meshLater(1500) { beat() }
        h.meshLater(1000) { watch() }
    }

    private fun beat() { announce(); host.meshLater(8000) { beat() } }
    private fun announce() {
        if (host.myName.isBlank()) return
        flood(JSONObject().put("k", "mp").put("src", host.myId).put("name", host.myName).put("hops", 0).put("mid", newMid()).put("v", host.appVersion), null)
    }
    /** Call (on the main thread) whenever a link opens or closes. */
    fun linksChanged() {
        if (!started) return
        val before = links.keys; links = HashMap(host.meshLinks())
        if (links.keys.any { it !in before }) host.meshLater(400) { announce() }     // show up on the others without waiting 8 s
        host.meshChanged()
    }
    private fun updateBusy() {
        val c = call
        val busy = (c != null && c.state != "ended") || now() - lastVoice < 4000
        if (busy != wasBusy) { wasBusy = busy; host.meshBusy(busy) }
    }
    private fun newMid() = UUID.randomUUID().toString().take(12).also { fresh(it) }
    private fun fresh(mid: String): Boolean {
        if (mid.isEmpty() || !seenMid.add(mid)) return false
        if (seenMid.size > 4000) seenMid.remove(seenMid.first()); return true
    }
    private fun flood(o: JSONObject, except: String?) { host.meshLinks().keys.filter { it != except }.forEach { host.meshSendJson(it, o) } }

    private fun learn(src: String, name: String?, via: String, hops: Int) {
        if (src == host.myId || src.isEmpty()) return
        val t = now(); val p = reach[src]
        if (p == null) { reach[src] = Peer(src, name ?: "?", via, hops, t); host.meshChanged(); return }
        if (!name.isNullOrEmpty() && name != p.name) { p.name = name; host.meshChanged() }
        // keep the shortest path; take another one if the current link closed or went quiet
        if (hops <= p.hops || p.via == via || t - p.seen > 20_000 || !host.meshLinks().containsKey(p.via)) { p.via = via; p.hops = hops }
        p.seen = t
    }

    /** Link to use for [dst], or null if no route is known. */
    private fun nextHop(dst: String): String? {
        val links = links
        links.entries.filter { it.value.substringBefore('|') == dst }.maxByOrNull { host.linkScore(it.key) }?.let { return it.key }
        val p = reach[dst] ?: return null
        return if (links.containsKey(p.via) && now() - p.seen < 30_000) p.via else null
    }

    /** Everyone this device can reach right now, directly or through others: id -> (name, hops). */
    fun reachable(): Map<String, Pair<String, Int>> {
        if (!started) return emptyMap()          // the screen draws before the network starts
        val r = LinkedHashMap<String, Pair<String, Int>>()
        val t = now(); val links = host.meshLinks()
        reach.values.filter { t - it.seen < 25_000 && links.containsKey(it.via) }.sortedBy { it.hops }.forEach { r[it.id] = it.name to it.hops }
        links.values.forEach { v -> r[v.substringBefore('|')] = v.substringAfter('|') to 1 }
        r.remove(host.myId); return r
    }
    fun canReach(id: String) = nextHop(id) != null

    /** Handles a mesh JSON message. Returns false if it isn't one. */
    fun handle(from: String, o: JSONObject): Boolean {
        if (!links.containsKey(from)) links = HashMap(host.meshLinks())
        when (o.optString("k")) {
            "mp" -> {
                if (!fresh(o.optString("mid"))) return true
                val hops = o.optInt("hops") + 1
                learn(o.optString("src"), o.optString("name"), from, hops)
                if (o.optInt("v") > host.appVersion && host.appVersion > 0 && o.optString("src") != host.myId) host.peerVersion(o.optString("src"), o.optString("name"), o.optInt("v"))
                if (hops < TTL) flood(JSONObject(o.toString()).put("hops", hops), from)
            }
            "mu" -> {
                if (!fresh(o.optString("mid"))) return true
                val ttl = o.optInt("ttl", 1)
                learn(o.optString("src"), o.optString("name"), from, TTL - ttl + 1)
                if (o.optString("dst") == host.myId) {
                    val b = o.getJSONObject("b")
                    if (b.optString("t") == "data") { try { host.meshData(o.optString("src"), b.getJSONObject("d")) } catch (_: Exception) {} }
                    else onCallMsg(o.optString("src"), o.optString("name"), b)
                }
                else if (ttl > 1) forward(o.put("ttl", ttl - 1), from)
            }
            else -> return false
        }
        return true
    }
    private fun forward(env: JSONObject, except: String?) {
        val hop = nextHop(env.getString("dst"))
        if (hop != null && hop != except) host.meshSendJson(hop, env) else flood(env, except)
    }
    private fun sendTo(dst: String, body: JSONObject) {
        forward(JSONObject().put("k", "mu").put("dst", dst).put("src", host.myId).put("name", host.myName).put("mid", newMid()).put("ttl", TTL).put("b", body), null)
    }

    /** Sends app data (not a call) to [dst] through the mesh. False if no route is known right now. */
    fun sendData(dst: String, d: JSONObject): Boolean {
        if (dst == host.myId || !canReach(dst)) return false
        sendTo(dst, JSONObject().put("t", "data").put("d", d)); return true
    }

    /** Handles a binary voice packet (any thread). Returns false if it isn't one. */
    fun handleBin(from: String, b: ByteArray): Boolean {
        if (b.size < 13 || b[0] != VOICE) return false
        try {
            val bb = ByteBuffer.wrap(b); bb.get(); val ttl = bb.get().toInt() and 0xFF
            val cid = bb.int; val seq = bb.int
            val dst = String(ByteArray(bb.get().toInt() and 0xFF).also { bb.get(it) }, Charsets.UTF_8)
            val src = String(ByteArray(bb.get().toInt() and 0xFF).also { bb.get(it) }, Charsets.UTF_8)
            val key = "$src:$cid:$seq"                       // both sides of a call use the same call id and count from 0
            synchronized(seenVoice) {
                if (!seenVoice.add(key)) return true
                if (seenVoice.size > 600) seenVoice.remove(seenVoice.first())
            }
            lastVoice = now()
            if (dst == host.myId) { val pl = ByteArray(bb.remaining()); bb.get(pl); onVoice(src, cid, seq, pl) }
            else if (ttl > 1) {
                val c = b.copyOf(); c[1] = (ttl - 1).toByte()
                val hop = nextHop(dst)
                if (hop != null && hop != from) host.meshSendBin(hop, c) else links.keys.filter { it != from }.forEach { host.meshSendBin(it, c) }
            }
        } catch (_: Exception) {}
        return true
    }

    // ---------------------------------------------------------------- calls
    class Call(val cid: Int, val peer: String, var peerName: String, val outgoing: Boolean) {
        /** calling (we dialled, waiting) · ringing (their phone rings) · incoming (ours rings) · active · ended */
        @Volatile var state = if (outgoing) "calling" else "incoming"
        var startedAt = 0L
        var reason = ""
        @Volatile var muted = false
        @Volatile var loud = false
        @Volatile var lastHeard = 0L
        @Volatile var micOk = true
        var autoAnswered = false
        /** The other side understands the clearer 8-bit voice format (flag "q" in inv/acc). Older apps don't send it and keep getting ADPCM. */
        @Volatile var wide = false
    }
    @Volatile var call: Call? = null
        private set
    private val jb = TreeMap<Int, ByteArray>()            // jitter buffer: seq -> ADPCM block
    @Volatile private var txSeq = 0

    private fun changed(c: Call?) { host.meshChanged(); host.callStateChanged(c) }

    /** Starts a call. Returns "" if it started, otherwise why it couldn't. */
    fun startCall(peer: String, name: String): String {
        val cur = call
        if (cur != null && cur.state != "ended") return "You're already in a call"
        if (peer == host.myId) return "That's you"
        if (!canReach(peer)) return "$name isn't connected right now, not even through other people"
        val c = Call(Random.nextInt(), peer, name, true); call = c
        synchronized(jb) { jb.clear() }
        sendTo(peer, JSONObject().put("t", "inv").put("cid", c.cid).put("q", if (CLEAR_VOICE) 1 else 0))
        changed(c)
        host.meshLater(45_000) { if (call === c && (c.state == "calling" || c.state == "ringing")) { sendTo(peer, bye(c)); end(c, "No answer") } }
        return ""
    }
    fun answer() { val c = call ?: return; if (c.state != "incoming") return; sendTo(c.peer, JSONObject().put("t", "acc").put("cid", c.cid).put("q", if (CLEAR_VOICE) 1 else 0)); activate(c) }
    fun decline() { val c = call ?: return; if (c.state != "incoming") return; sendTo(c.peer, JSONObject().put("t", "rej").put("cid", c.cid)); end(c, "Declined") }
    fun hangUp() { val c = call ?: return; if (c.state == "ended") return; sendTo(c.peer, bye(c)); end(c, if (c.state == "active") "Call ended" else "Cancelled") }
    fun setMuted(on: Boolean) { call?.muted = on; host.meshChanged() }
    fun setLoud(on: Boolean) { val c = call ?: return; c.loud = on; try { host.callAudio().setLoud(on) } catch (_: Exception) {}; host.meshChanged() }
    fun setRing(on: Boolean) { ringIncoming = on; host.meshSave(); host.meshChanged() }
    private fun bye(c: Call) = JSONObject().put("t", "bye").put("cid", c.cid)

    private fun onCallMsg(src: String, name: String, b: JSONObject) {
        val cid = b.optInt("cid"); val c = call
        when (b.optString("t")) {
            "inv" -> {
                if (c != null && c.cid == cid) return                                   // duplicate
                if (c != null && c.state != "ended") { sendTo(src, JSONObject().put("t", "busy").put("cid", cid)); return }
                val n = Call(cid, src, name.ifEmpty { "Someone" }, false); call = n; n.wide = b.optInt("q") == 1
                synchronized(jb) { jb.clear() }
                if (!ringIncoming && host.canAutoAnswer()) { n.autoAnswered = true; sendTo(src, JSONObject().put("t", "acc").put("cid", cid).put("q", if (CLEAR_VOICE) 1 else 0)); activate(n); return }
                sendTo(src, JSONObject().put("t", "ring").put("cid", cid))
                changed(n)
                host.meshLater(45_000) { if (call === n && n.state == "incoming") end(n, "Missed call") }
            }
            "ring" -> if (c != null && c.cid == cid && c.state == "calling") { c.state = "ringing"; changed(c) }
            "acc" -> if (c != null && c.cid == cid && c.outgoing && (c.state == "calling" || c.state == "ringing")) { c.wide = b.optInt("q") == 1; activate(c) }
            "rej" -> if (c != null && c.cid == cid) end(c, "Declined")
            "busy" -> if (c != null && c.cid == cid) end(c, "Busy: they're in another call")
            "bye" -> if (c != null && c.cid == cid) end(c, if (c.state == "active") "Call ended" else if (c.outgoing) "Call ended" else "Missed call")
        }
    }

    private fun onVoice(src: String, cid: Int, seq: Int, block: ByteArray) {
        val c = call ?: return
        if (c.cid != cid || c.peer != src || c.state == "ended") return
        if (c.outgoing && (c.state == "calling" || c.state == "ringing")) host.runMain { activate(c) }   // their "accept" was lost: voice means they answered
        if (c.state != "active") return
        c.lastHeard = now()
        if (block.size == FRAME) c.wide = true                                 // they send the clear format, so they can take it too
        synchronized(jb) { jb[seq] = block }
    }

    private fun activate(c: Call) {
        if (c.state == "active" || c.state == "ended") return
        c.state = "active"; c.startedAt = now(); c.lastHeard = now(); txSeq = 0
        val audio = host.callAudio()
        Thread({ player(c, audio) }, "call-play").apply { isDaemon = true; start() }
        c.micOk = try {
            audio.startMic { pcm -> if (call === c && c.state == "active") { sendVoice(c, pack(c, if (c.muted) ShortArray(FRAME) else pcm)) } }          // sent straight from the mic thread: a busy screen can't delay the voice
        } catch (_: Exception) { false }
        if (!c.micOk) startSilence(c)          // keep the link alive so they still hear that we're here (and we hear them)
        changed(c); updateBusy()
    }
    /** Without a microphone, still send silent blocks so the other side knows the call is alive. */
    private fun startSilence(c: Call) {
        val blk = pack(c, ShortArray(FRAME))
        fun tick() { if (call === c && c.state == "active") { sendVoice(c, blk); host.meshLater(64) { tick() } } }
        tick()
    }
    /**
     * 8-bit µ-law (what phone lines use) when the other side can read it: 16 kHz, 1025 bytes a block, and unlike the 4-bit ADPCM it has no
     * hiss and no restart click every 64 ms. Otherwise the old 4-bit ADPCM (516 bytes). The two are told apart by block size.
     */
    private fun pack(c: Call, pcm: ShortArray): ByteArray = if (c.wide) Ulaw.encode(pcm) else Adpcm.encodeBlock(pcm, 1)
    private fun unpack(b: ByteArray): ShortArray = if (b.size == FRAME) Ulaw.decode(b) else Adpcm.decodeBlock(b, 1)

    private fun sendVoice(c: Call, blk: ByteArray) {
        if (c.state != "active") return
        val d = c.peer.toByteArray(Charsets.UTF_8); val s = host.myId.toByteArray(Charsets.UTF_8)
        val out = ByteBuffer.allocate(12 + d.size + s.size + blk.size)
        out.put(VOICE); out.put(TTL.toByte()); out.putInt(c.cid); out.putInt(txSeq++)
        out.put(d.size.toByte()); out.put(d); out.put(s.size.toByte()); out.put(s); out.put(blk)
        val pkt = out.array()
        val hop = nextHop(c.peer)
        if (hop != null) host.meshSendBin(hop, pkt) else links.keys.forEach { host.meshSendBin(it, pkt) }
    }

    /**
     * Adaptive jitter buffer. Starts ~0.25 s behind. The links deliver late rather than lose, so when nothing has arrived in time it waits
     * (and buffers a bit more next time) instead of skipping ahead and then throwing the late audio away. The delay shrinks again while
     * the link stays good.
     */
    private fun player(c: Call, audio: CallAudio) {
        val ok = try { audio.openSpeaker() } catch (_: Exception) { false }
        if (!ok) return
        try {
            audio.setLoud(c.loud)
            val blockMs = FRAME * 1000L / RATE
            var next = -1; var target = 4; var filling = true
            var until = 0L                       // when the audio already handed to the speaker runs out
            var good = 0; var over = 0
            var last: ShortArray? = null
            fun out(p: ShortArray) { until = maxOf(now(), until) + blockMs; audio.play(p) }
            while (call === c && c.state == "active") {
                var blk: ByteArray? = null; var empty = false
                synchronized(jb) {
                    if (next >= 0) jb.headMap(next).clear()
                    if (filling && jb.size >= target) { filling = false; next = jb.firstKey() }
                    if (!filling) {
                        if (jb.size > target + 12) { next = jb.lastKey() - target + 1; jb.headMap(next).clear() }   // far behind: jump
                        blk = jb.remove(next); empty = jb.isEmpty()
                    }
                }
                if (filling) { Thread.sleep(10); continue }
                val b = blk
                if (b == null) {
                    if (until - now() > 25) { Thread.sleep(5); continue }        // still sound queued: the packet may yet arrive
                    if (empty) { filling = true; target = minOf(target + 2, 14); good = 0 } else next++
                    last?.let { p -> out(ShortArray(p.size) { (p[it] * (1f - it.toFloat() / p.size) * 0.6f).toInt().toShort() }) }   // soft fade, no click
                    last = null
                    continue
                }
                val pcm = unpack(b); next++
                over = if (synchronized(jb) { jb.size } > target + 2) over + 1 else 0
                if (over > 20) { synchronized(jb) { jb.remove(next) }; next++; over = 0 }     // trim built-up delay gently
                if (++good > 150) { good = 0; if (target > 3) target-- }
                out(pcm); last = pcm
            }
        } catch (_: Exception) {
        } finally { try { audio.closeSpeaker() } catch (_: Exception) {} }
    }

    private fun end(c: Call, reason: String) {
        if (c.state == "ended") return
        c.state = "ended"; c.reason = reason
        try { host.callAudio().stopMic() } catch (_: Exception) {}
        changed(c)
        host.meshLater(3500) { if (call === c) { call = null; changed(null) } }
    }

    /** Every second: drop dead calls, keep the call timer moving, forget devices not heard from in a while. */
    private fun watch() {
        links = HashMap(host.meshLinks()); updateBusy()
        val ids = reachable().keys.toSet(); if (ids != lastReach) { lastReach = ids; host.meshChanged() }
        val c = call; val t = now()
        if (c != null && c.state == "active") {
            if (t - c.lastHeard > 20_000) { sendTo(c.peer, bye(c)); end(c, "Connection lost") } else host.meshChanged()
        }
        if (reach.values.removeAll { t - it.seen > 120_000 }) host.meshChanged()
        host.meshLater(1000) { watch() }
    }
}

/** G.711 µ-law: 16-bit sample <-> 1 byte. */
object Ulaw {
    fun encode(pcm: ShortArray): ByteArray {
        val o = ByteArray(pcm.size)
        for (i in pcm.indices) {
            var v = pcm[i].toInt(); val neg = v < 0
            if (neg) v = -v
            if (v > 32635) v = 32635
            v += 132
            var e = 7; var mask = 0x4000
            while (e > 0 && (v and mask) == 0) { e--; mask = mask shr 1 }
            val m = (v shr (e + 3)) and 0x0F
            o[i] = ((if (neg) 0x80 else 0) or (e shl 4) or m).inv().toByte()
        }
        return o
    }
    fun decode(b: ByteArray): ShortArray {
        val o = ShortArray(b.size)
        for (i in b.indices) {
            val u = b[i].toInt().inv() and 0xFF
            val e = (u shr 4) and 7; val m = u and 0x0F
            val v = (((m shl 3) + 132) shl e) - 132
            o[i] = (if (u and 0x80 != 0) -v else v).toShort()
        }
        return o
    }
}
