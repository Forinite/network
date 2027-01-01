package com.network.app

import android.annotation.SuppressLint
import android.net.Uri
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.FontWeight
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import kotlin.random.Random

/**
 * High speed transfer, phone to phone. The offer and the answer travel over the mesh; the files travel over one direct TCP connection.
 * The sender opens a private Wi-Fi Direct group (5 GHz where the phone allows it, Android 10+) and the receiver joins it with the
 * name and password from the offer. If that isn't possible, a shared Wi-Fi / hotspot is used instead. If neither works (Wi-Fi off,
 * or no Wi-Fi connection could be made), the files go over the direct link the two devices already have: Bluetooth or Nearby.
 */
@SuppressLint("MissingPermission")
object HighSpeed {
    @Volatile var busy = false
        private set
    var status by mutableStateOf("")
    /** An app update is moving over Wi-Fi right now. */
    var fast by mutableStateOf(false)
        private set
    class Offer(val from: String, val name: String, val sid: String, val files: Int, val bytes: Long, val chat: Boolean, val update: Int,
        val gid: String = "", val fids: List<String> = emptyList(), val skip: JSONArray = JSONArray())
    var offer by mutableStateOf<Offer?>(null)
    private class Item(val uri: Uri, val name: String, val size: Long)
    private var items = listOf<Item>()
    private var sid = ""
    private var peer = ""
    private var sending = false
    private var started = false
    private var chat = false
    private var update = 0
    private var peerName = ""
    private var gid = ""                        // set while a group's files are moving
    private var fids = listOf<String>()
    private var skip = JSONArray()              // members the sender is serving itself: don't pass the file on to them
    /** Smaller than this, the link we already have is quicker than setting up Wi-Fi Direct. */
    const val FAST_MIN = 1L * 1024 * 1024

    // ------------------------------------------------------------ group files: one member after another
    private class Job(val to: String, val gid: String, val recs: MutableList<JSONObject>)
    private val queue = ArrayList<Job>()
    private var job: Job? = null
    private val held = HashSet<String>()        // "member|fid": queued or moving here, so not offered over the slow link too
    fun holds(member: String, fid: String) = "$member|$fid" in held

    /** Main thread. */
    fun queueGroup(to: String, rec: JSONObject) {
        held.add("$to|${rec.getString("fid")}")
        val g = rec.getString("g")
        (queue.firstOrNull { it.to == to && it.gid == g } ?: Job(to, g, mutableListOf()).also { queue.add(it) }).recs.add(rec)
        later()
    }
    private val nextJob = Runnable { next() }
    private fun later() { h.removeCallbacks(nextJob); h.postDelayed(nextJob, 1500) }     // lets the last group close and picked files gather
    private fun next() {
        if (queue.isEmpty()) return
        // wait: a new Wi-Fi Direct group would cut off files still moving on the current links
        if (busy || offer != null || Net.moving()) { later(); return }
        val j = queue.removeAt(0)
        if (!Net.near(j.to)) { release(j); later(); return }        // they get it when they next connect
        val list = j.recs.map { val f = File(it.getString("path")); Item(Uri.fromFile(f), it.getString("name"), f.length()) }
        val others = JSONArray((queue.filter { it.gid == j.gid }.map { it.to } + j.to).distinct())
        job = j
        offerItems(j.to, list, false, 0, j.gid, j.recs.map { it.getString("fid") }, others)
    }
    private fun release(j: Job) = j.recs.forEach { held.remove("${j.to}|${it.getString("fid")}") }
    /** The files are going over the existing Bluetooth / Nearby link instead of Wi-Fi. */
    @Volatile var viaBt = false
        private set
    private var btLeft = 0
    private val btGot = ArrayList<Pair<String, File>>()
    @Volatile private var server: ServerSocket? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var inOurGroup = false
    private var mgr: WifiP2pManager? = null
    private var ch: WifiP2pManager.Channel? = null
    private val h = Handler(Looper.getMainLooper())

    private fun tell(to: String, op: String, s: String, extra: JSONObject = JSONObject()) = Mesh.sendData(to, extra.put("k", "hs").put("op", op).put("sid", s))
    private fun begin(s: String, who: String, isSender: Boolean) { sid = s; peer = who; sending = isSender; started = false; viaBt = false; busy = true; Net.updateQuiet(); Net.ver++ }
    private fun timeout(s: String, ms: Long, why: String) = h.postDelayed({ if (busy && sid == s && !started) finish(s, why) }, ms)

    fun send(to: String, uris: List<Uri>, inChat: Boolean = false) {
        if (busy) { status = "A transfer is already running"; return }
        val list = uris.mapNotNull { u ->
            try {
                var name = "file"
                Net.app.contentResolver.query(u, null, null, null, null)?.use { if (it.moveToFirst()) name = it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) }
                val size = Net.app.contentResolver.openFileDescriptor(u, "r")!!.use { it.statSize }
                if (size < 0) null else Item(u, name, size)
            } catch (_: Exception) { null }
        }
        if (list.isEmpty()) { status = "Couldn't read those files"; return }
        offerItems(to, list, inChat, 0)
    }
    /** Sends files under names of their own (apps: on the phone they are all called base.apk). */
    fun sendNamed(to: String, files: List<Triple<Uri, String, Long>>) {
        if (busy) { status = "A transfer is already running"; return }
        offerItems(to, files.map { (u, n, s) -> Item(u, n, s) }, false, 0)
    }
    /** Sends this app itself to someone who asked for the update. */
    fun sendApp(to: String, version: Int) {
        if (busy) return
        val f = File(Net.app.applicationInfo.sourceDir)
        offerItems(to, listOf(Item(Uri.fromFile(f), "Network.apk", f.length())), false, version)
    }
    private fun offerItems(to: String, list: List<Item>, inChat: Boolean, version: Int, group: String = "", ids: List<String> = emptyList(), others: JSONArray = JSONArray()) {
        val s = UUID.randomUUID().toString().take(8)
        items = list; chat = inChat; update = version; gid = group; fids = ids; begin(s, to, true)
        val info = JSONObject().put("name", Net.myName).put("n", list.size).put("bytes", list.sumOf { it.size }).put("chat", inChat).put("update", version).put("g", group).put("fids", JSONArray(ids)).put("skip", others)
        if (!tell(to, "offer", s, info)) { finish(s, "That device isn't connected"); return }
        status = "Waiting for ${Mesh.reachable()[to]?.first ?: "them"}…"
        timeout(s, 60_000, "No answer")
    }

    /** A "hs" message from the mesh (main thread). */
    fun onData(src: String, o: JSONObject) {
        val s = o.optString("sid"); val op = o.optString("op")
        if (op == "offer") {
            if (busy || offer != null) { tell(src, "no", s); return }
            val ids = o.optJSONArray("fids")
            val of = Offer(src, o.optString("name", "Someone"), s, o.optInt("n"), o.optLong("bytes"), o.optBoolean("chat"), o.optInt("update"),
                o.optString("g"), (0 until (ids?.length() ?: 0)).map { ids!!.getString(it).filter { c -> c.isLetterOrDigit() || c == '-' } }, o.optJSONArray("skip") ?: JSONArray())
            if (of.update > 0) {            // only an update we asked for, and then without a second question
                if (Updates.expecting(src, of.update)) { offer = of; accept() } else tell(src, "no", s)
                return
            }
            // from a private chat: accepted straight away, like any other file in a chat (needs Wi-Fi on, otherwise we ask)
            if (of.chat) { offer = of; accept(); Net.notify(of.name, "Sending you ${of.files} file${if (of.files == 1) "" else "s"}"); return }
            if (of.gid.isNotEmpty()) {          // group files: same rule as before, small ones (or "download everything") start by themselves
                if (of.gid !in Net.joined) { tell(src, "no", s); return }
                if (of.bytes <= Net.AUTO_MAX || of.gid in Net.autoAccept) { offer = of; accept(); return }
            }
            offer = of; Net.notify(of.name, "Wants to send you ${of.files} file${if (of.files == 1) "" else "s"} (${sizeText(of.bytes)})")
            h.postDelayed({ if (offer === of) offer = null }, 58_000)
            return
        }
        if (op == "stop" && offer?.sid == s) { offer = null; return }
        if (!busy || s != sid || src != peer) return
        when (op) {
            "no" -> finish(s, "Declined", false)
            "stop" -> finish(s, "Cancelled", false)
            "yes" -> if (sending && !started) {
                started = true; status = "Connecting…"
                val canBt = o.optBoolean("bt") && Net.near(peer)
                when {
                    // a group file to a PC, or to a phone with Wi-Fi off, goes the ordinary group way
                    gid.isNotEmpty() && (o.optBoolean("pc") || !o.optBoolean("wifi", true)) -> finish(s, USE_LINK)
                    // no Wi-Fi on one side: go over the Bluetooth / Nearby link straight away
                    canBt && (!o.optBoolean("wifi", true) || (!wifiOn(Net.app) && addresses().isEmpty())) -> startBt(s)
                    o.optBoolean("pc") -> serve(s, "", "")      // a PC can't join a Wi-Fi Direct group: use the shared network
                    o.optBoolean("hotspot") -> serve(s, "", "") // neither can a phone running its hotspot: over that if we are on it, else Bluetooth
                    else -> host(s)
                }
            }
            "bt" -> if (sending && started && !viaBt) { if (gid.isNotEmpty()) finish(s, USE_LINK) else if (Net.near(peer)) startBt(s) else finish(s, "Couldn't connect. Turn on Wi-Fi and stay close") }
            "fin" -> if (sending && viaBt) finish(s, DONE)
            "go" -> if (!sending && !started) { started = true; status = "Connecting…"; Thread { receive(s, o) }.start() }
            "bt" -> if (!sending) { started = true; viaBt = true; status = "Receiving over Bluetooth…"; try { socket?.close() } catch (_: Exception) {}; Net.ver++ }
        }
    }
    fun accept() {
        val of = offer ?: return; offer = null
        if (busy) return
        chat = of.chat; update = of.update; peerName = of.name; gid = of.gid; fids = of.fids; skip = of.skip; begin(of.sid, of.from, false); btLeft = of.files; status = "Waiting for the sender…"
        tell(of.from, "yes", of.sid, JSONObject().put("wifi", wifiUsable(Net.app)).put("hotspot", Hotspot.on).put("bt", true)); timeout(of.sid, 45_000, "The sender didn't start")
    }
    fun decline() { offer?.let { tell(it.from, "no", it.sid) }; offer = null }
    fun cancel() { queue.forEach { release(it) }; queue.clear(); finish(sid, "Cancelled") }

    private fun finish(s: String, msg: String, notifyPeer: Boolean = true) {
        if (!busy || s != sid) return
        busy = false; fast = false; status = msg; viaBt = false; btGot.clear()
        if (update > 0 && msg != DONE) Updates.status = msg
        if (sending && chat && msg == DONE) items.forEach { Net.addFileNote(peer, true, it.name, "") }
        if (notifyPeer && msg != DONE) tell(peer, "stop", s)
        val j = job; job = null
        if (j != null) {
            release(j)
            if (msg == DONE) j.recs.forEach { Net.fileDelivered(it.getString("fid")) }
            else if (msg != "Cancelled") Net.offerAgain(j.to, j.recs)     // fall back to the slow link
        }
        if (queue.isNotEmpty()) later()
        try { server?.close() } catch (_: Exception) {}; try { socket?.close() } catch (_: Exception) {}; server = null; socket = null
        if (inOurGroup) { inOurGroup = false; try { mgr?.removeGroup(ch, null) } catch (_: Exception) {} }
        Net.updateQuiet(); Net.ver++
    }
    private const val DONE = "Transfer complete"
    private const val USE_LINK = "Sending over the current link"

    private fun p2p(): Boolean {
        if (Build.VERSION.SDK_INT < 29 || !WifiDirect.permitted(Net.app) || !wifiOn(Net.app) || Hotspot.on) return false
        if (mgr == null) mgr = Net.app.getSystemService(WifiP2pManager::class.java)
        if (ch == null) ch = mgr?.initialize(Net.app, Looper.getMainLooper(), null)
        return ch != null
    }
    private fun action(ok: () -> Unit, fail: () -> Unit) = object : WifiP2pManager.ActionListener {
        override fun onSuccess() = ok()
        override fun onFailure(reason: Int) = fail()
    }

    /** Sender: make the group (unless this phone is already in one, which is left alone), then tell the receiver where to connect. */
    private fun host(s: String) {
        if (!p2p()) { serve(s, "", ""); return }
        // an automatic group with somebody else is in the way; one that already links us to this person is used as it is
        if (Lan.via("lan:$peer") != "Wi-Fi" && Net.near(peer)) WifiDirect.release { hostGroup(s) } else hostGroup(s)
    }
    private fun hostGroup(s: String) {
        if (!busy || sid != s) return
        val name = "DIRECT-nw-" + Random.nextInt(1000, 9999); val pass = UUID.randomUUID().toString().replace("-", "").take(16)
        mgr!!.requestGroupInfo(ch) { g ->
            if (!busy || sid != s) return@requestGroupInfo
            if (g != null) { serve(s, "", ""); return@requestGroupInfo }
            fun create(band: Int, next: () -> Unit) {
                if (!busy || sid != s || Build.VERSION.SDK_INT < 29) return
                val cfg = WifiP2pConfig.Builder().setNetworkName(name).setPassphrase(pass).setGroupOperatingBand(band).enablePersistentMode(false).build()
                mgr!!.createGroup(ch!!, cfg, action({
                    if (busy && sid == s) { inOurGroup = true; h.postDelayed({ serve(s, name, pass) }, 1200) } else mgr?.removeGroup(ch, null)
                }, next))
            }
            val go = { create(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ) { create(WifiP2pConfig.GROUP_OWNER_BAND_AUTO) { serve(s, "", "") } } }
            mgr!!.stopPeerDiscovery(ch, action({ go() }, { go() }))
        }
    }

    private fun addresses(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList().filter { n -> n.isUp && !n.isLoopback && listOf("rmnet", "ccmni", "tun", "ppp", "dummy").none { n.name.startsWith(it) } }
            .flatMap { it.inetAddresses.toList() }.filter { it is Inet4Address && it.isSiteLocalAddress }.map { it.hostAddress!! }
    } catch (_: Exception) { emptyList() }

    private fun serve(s: String, ssid: String, pass: String) {
        if (!busy || sid != s) return
        val list = items
        val ss = try { ServerSocket(0) } catch (_: Exception) { finish(s, "Couldn't open a connection"); return }
        server = ss
        val token = UUID.randomUUID().toString()
        tell(peer, "go", s, JSONObject().put("port", ss.localPort).put("token", token).put("ssid", ssid).put("pass", pass).put("ips", JSONArray(addresses())))
        Thread {
            try {
                ss.soTimeout = 60_000
                val c = ss.accept(); socket = c; c.soTimeout = 30_000; c.sendBufferSize = 1 shl 20
                val din = DataInputStream(c.getInputStream()); val out = DataOutputStream(c.getOutputStream())
                if (din.readUTF() != token) throw SecurityException()
                h.post { if (busy && sid == s) fast = update > 0 }
                out.writeInt(list.size)
                val buf = ByteArray(1 shl 19)
                for (it in list) {
                    out.writeUTF(it.name); out.writeLong(it.size)
                    val m = Meter(it.name, it.size, true)
                    try {
                        Net.app.contentResolver.openInputStream(it.uri)!!.use { i ->
                            var left = it.size
                            while (left > 0) { val n = i.read(buf, 0, minOf(left, buf.size.toLong()).toInt()); if (n < 0) throw java.io.EOFException(); out.write(buf, 0, n); left -= n; m.add(n) }
                        }
                        out.flush(); m.end(true)
                    } catch (e: Exception) { m.end(false); throw e }
                }
                din.readByte()                  // the receiver has everything
                h.post { finish(s, DONE) }
            } catch (_: Exception) { h.post { if (!viaBt) finish(s, "Transfer failed. Keep Wi-Fi on and stay close") } }
        }.start()
    }

    // ------------------------------------------------------------ the Bluetooth / Nearby route
    /** Sender: offer the files over the direct link (Net's file transfer, which works over Bluetooth, Nearby and Wi-Fi alike). */
    private fun startBt(s: String) {
        if (!busy || sid != s || viaBt) return
        viaBt = true; status = "Sending over Bluetooth…"
        try { server?.close() } catch (_: Exception) {}; server = null
        if (inOurGroup) { inOurGroup = false; try { mgr?.removeGroup(ch, null) } catch (_: Exception) {} }
        tell(peer, "bt", s)
        Net.sendHsFiles(peer, s, items.map { it.uri }, items.map { it.name }, update, chat) { ok -> if (!ok) finish(s, "Couldn't reach them over Bluetooth") }
        Net.ver++
    }
    /** Receiver: whether a file offered over the link belongs to the transfer we accepted. */
    fun expectsBt(from: String, s: String) = busy && !sending && s == sid && from == peer
    /** Receiver: one file arrived (or failed) over the link. */
    fun btFile(off: JSONObject, f: File, ok: Boolean) {
        val s = off.optString("sid"); if (!expectsBt(off.optString("by"), s)) { if (!ok) f.delete(); return }
        if (!ok) { f.delete(); finish(s, "Transfer failed. Stay close"); return }
        val name = off.optString("name", "file"); val fid = off.optString("fid")
        if (update > 0) { Updates.downloaded(f, update) }
        else {
            val inChat = chat; val who = peer; val label = peerName
            Thread { val pub = Net.publicCopy(f, name, ""); h.post { Net.addReceived(fid, name, f.absolutePath, label, pub); if (inChat) Net.addFileNote(who, false, name, f.absolutePath) } }.start()
        }
        btGot.add(name to f)
        if (btGot.size >= btLeft) {
            tell(peer, "fin", s); Net.notify("High speed transfer", "Received ${btGot.size} file(s)"); finish(s, DONE)
        }
    }

    private fun dial(ip: String, port: Int): Socket? {
        val c = Socket()
        return try { c.receiveBufferSize = 1 shl 20; c.connect(InetSocketAddress(ip, port), 1500); c } catch (_: Exception) { c.close(); null }
    }

    private fun receive(s: String, o: JSONObject) {
        val port = o.getInt("port"); val ssid = o.optString("ssid")
        var c: Socket? = null
        val join = { WifiDirect.release {
            if (busy && sid == s && p2p() && Build.VERSION.SDK_INT >= 29) {
                val cfg = WifiP2pConfig.Builder().setNetworkName(ssid).setPassphrase(o.getString("pass")).enablePersistentMode(false).build()
                mgr!!.connect(ch!!, cfg, action({ inOurGroup = true }, {}))
            }
        } }
        // a transfer that started by itself (chat or group) must not make the phone ask to turn something off
        if (ssid.isNotEmpty()) h.post { if (chat || gid.isNotEmpty()) Radio.direct(Net.app, { join() }) else join() }
        val ips = o.optJSONArray("ips")
        // the private Wi-Fi Direct group is fastest; after ~3 s the shared network is tried as well, and whichever answers first is used
        if (ssid.isNotEmpty()) {
            var i = 0
            while (c == null && i++ < 25 && busy && sid == s) {
                Thread.sleep(700); c = dial("192.168.49.1", port)
                if (c == null && i >= 4 && i % 2 == 0 && ips != null) for (k in 0 until ips.length()) { val ip = ips.getString(k); if (ip.startsWith("192.168.49.")) continue; c = dial(ip, port); if (c != null) break }
            }
        }
        if (c == null && ips != null) for (i in 0 until ips.length()) { c = dial(ips.getString(i), port); if (c != null) break }
        var part: File? = null
        try {
            if (c == null && busy && sid == s && !viaBt && Net.near(peer)) {      // no Wi-Fi connection: ask for the files over Bluetooth instead
                h.post { if (busy && sid == s && !viaBt) { viaBt = true; status = "Receiving over Bluetooth…"; tell(peer, "bt", s); Net.ver++ } }
                return
            }
            if (viaBt) { c?.close(); return }
            val sock = c ?: throw java.io.IOException()
            if (!busy || sid != s) { sock.close(); return }
            socket = sock; sock.soTimeout = 30_000
            val din = DataInputStream(sock.getInputStream()); val out = DataOutputStream(sock.getOutputStream())
            out.writeUTF(o.getString("token")); out.flush()
            h.post { if (busy && sid == s) fast = update > 0 }
            val count = din.readInt(); val version = update; val group = gid; val ids = fids; val others = skip; val from = peer; val inChat = chat; val who = peer; val label = peerName; val buf = ByteArray(1 shl 19)
            val got = ArrayList<Triple<String, String, File>>()
            h.post { status = "Receiving…" }
            repeat(count) { index ->
                val name = din.readUTF().replace('/', '_').replace('\\', '_').takeLast(120); val size = din.readLong()
                val fid = ids.getOrNull(index)?.takeIf { group.isNotEmpty() } ?: UUID.randomUUID().toString().take(8)
                val f = File(File(Net.app.filesDir, "in").apply { mkdirs() }, "${fid}_$name"); part = f
                val m = Meter(name, size, false)
                try {
                    f.outputStream().use { os ->
                        var left = size
                        while (left > 0) { val n = din.read(buf, 0, minOf(left, buf.size.toLong()).toInt()); if (n < 0) throw java.io.EOFException(); os.write(buf, 0, n); left -= n; m.add(n) }
                    }
                } catch (e: Exception) { m.end(false); throw e }
                m.end(true); part = null; got.add(Triple(fid, name, f))
                // save each finished file even if a later one fails
                if (version > 0) h.post { Updates.downloaded(f, version) }
                else if (group.isNotEmpty()) h.post { Net.addGroupReceived(fid, name, f, group, from, label, others) }
                else Thread {
                    val pub = Net.publicCopy(f, name, "")
                    h.post { Net.addReceived(fid, name, f.absolutePath, label, pub); if (inChat) Net.addFileNote(who, false, name, f.absolutePath) }
                }.start()
            }
            out.writeByte(1); out.flush()
            Thread.sleep(500)
            h.post { Net.notify("High speed transfer", "Received ${got.size} file(s)"); finish(s, DONE) }
        } catch (_: Exception) {
            part?.delete()
            h.post { if (!viaBt) finish(s, "Transfer failed. Keep Wi-Fi on and stay close") }
        }
    }

    /** One row in the Transfers list, with live speed. Used from a single background thread. */
    private class Meter(name: String, val total: Long, out: Boolean) {
        private val x = JSONObject().put("name", name).put("out", out).put("total", total).put("done", 0L).put("state", "active").put("pct", 0).put("hs", true)
        private val t0 = System.currentTimeMillis()
        private var done = 0L
        private var shown = 0L
        init { val id = Random.nextLong(); h.post { Net.xfers[id] = x; Net.ver++ } }
        private fun update(state: String) {
            val d = done; val speed = "%.1f MB/s".format(d / 1_048_576.0 / (maxOf(1L, System.currentTimeMillis() - t0) / 1000.0))
            h.post { x.put("done", d).put("pct", if (total > 0) (d * 100 / total).toInt() else 100).put("note", speed).put("state", state); Net.ver++ }
        }
        fun add(n: Int) { done += n; val t = System.currentTimeMillis(); if (t - shown > 400) { shown = t; update("active") } }
        fun end(ok: Boolean) = update(if (ok) "done" else "failed")
    }
}

/** Accept / decline, shown wherever you are in the app. */
@Composable fun HighSpeedPrompt() {
    val o = HighSpeed.offer ?: return
    val gate = LocalNeeds.current
    AlertDialog(onDismissRequest = {}, icon = { Icon(Icons.Filled.Bolt, null) }, title = { Text("${o.name} wants to send you files") },
        text = { Text("${o.files} file${if (o.files == 1) "" else "s"} · ${sizeText(o.bytes)}") },
        confirmButton = {
            if (wifiUsable(LocalContext.current)) TextButton({ HighSpeed.accept() }) { Text("Accept") }
            else Row {
                TextButton({ HighSpeed.accept() }) { Text("Use Bluetooth") }                       // slower, but works without Wi-Fi
                TextButton({ gate.ask(listOf(Need.WIFI), "Turn on Wi-Fi for a faster transfer") { HighSpeed.accept() } }) { Text("Turn on Wi-Fi") }
            }
        },
        dismissButton = { TextButton({ HighSpeed.decline() }) { Text("Decline") } })
}

/** Live card for a running fast transfer. */
@Composable fun HighSpeedCard(modifier: Modifier = Modifier) {
    rv(); if (!HighSpeed.busy) return
    val cs = MaterialTheme.colorScheme
    val x = Net.xfers.values.lastOrNull { it.optBoolean("hs") && it.optString("state") == "active" }
    Panel(modifier.fillMaxWidth()) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            IconTile(Icons.Filled.Bolt, cs.primaryContainer, cs.primary, 40.dp); Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(x?.optString("name") ?: HighSpeed.status, fontWeight = FontWeight.SemiBold, maxLines = 1)
                Small(if (x != null) "${x.optInt("pct")}% · ${x.optString("note")}" else HighSpeed.status)
                if (x != null) LinearProgressIndicator(progress = { x.optInt("pct") / 100f }, Modifier.fillMaxWidth().padding(top = 8.dp))
            }
            IconButton({ HighSpeed.cancel() }) { Icon(Icons.Filled.Close, "Cancel") }
        }
    }
}

@Composable fun HighSpeedScreen(back: () -> Unit) {
    val v = Net.ver; val cs = MaterialTheme.colorScheme; val gate = LocalNeeds.current
    var to by remember { mutableStateOf("") }
    val people = Mesh.reachable()
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { us -> if (us.isNotEmpty()) HighSpeed.send(to, us) }
    Column(Modifier.fillMaxSize()) {
        Header("High speed transfer", "Over Wi-Fi Direct, Wi-Fi or Bluetooth", back)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            HighSpeedCard(Modifier.padding(bottom = 8.dp))
            if (!HighSpeed.busy && HighSpeed.status.isNotEmpty()) Small(HighSpeed.status, Modifier.padding(4.dp))
            Section("Choose who gets it")
            if (people.isEmpty()) Empty(Icons.Filled.People, "Nobody connected", "People show up here when they're nearby.")
            else Group {
                people.entries.forEachIndexed { i, (id, p) ->
                    if (i > 0) RowDivider()
                    ListRow(p.first, if (p.second <= 1) "Nearby" else "Through others", { to = id }, leading = { Avatar(p.first, 40.dp, true) }) { RadioButton(to == id, { to = id }) }
                }
            }
        }
        val ctx = LocalContext.current
        // Wi-Fi is much faster, so it's asked for; someone directly connected can still be sent to over Bluetooth if Wi-Fi stays off
        Button({ if (!wifiOn(ctx) && Net.near(to)) pick.launch(arrayOf("*/*")) else gate.ask(listOf(Need.WIFI), "Turn on Wi-Fi to send fast") { pick.launch(arrayOf("*/*")) } },
            Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp).height(52.dp), enabled = !HighSpeed.busy && to in people) {
            Icon(Icons.Filled.Bolt, null); Spacer(Modifier.width(8.dp)); Text("Choose files")
        }
    }
}
