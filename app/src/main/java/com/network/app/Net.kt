package com.network.app

import android.Manifest
import android.app.*
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.os.Environment
import android.content.Context
import android.content.Intent
import android.bluetooth.BluetoothManager
import android.content.ContentValues
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import android.media.MediaPlayer
import java.util.concurrent.ConcurrentHashMap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import android.os.Handler
import android.os.Looper
import com.google.android.gms.common.api.ApiException
import android.provider.OpenableColumns
import androidx.compose.runtime.*
import androidx.core.app.NotificationCompat
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.*
import org.json.*
import java.io.File
import java.util.UUID

fun JSONArray.objs() = (0 until length()).map { getJSONObject(it) }
private fun w(k: String, d: JSONObject) = JSONObject().put("k", k).put("d", d)

object Net : LanHost, MeshHost {
    private const val SID = "com.network.app.v1"
    lateinit var app: Context
    private lateinit var cc: ConnectionsClient
    var ver by mutableIntStateOf(0)
    override var myId = ""; override var myName = ""
    val groups = LinkedHashMap<String, JSONObject>()
    val joined = mutableSetOf<String>()
    val posts = LinkedHashMap<String, JSONObject>()
    val msgs = LinkedHashMap<String, JSONObject>()
    val history = LinkedHashMap<String, JSONObject>()
    val friends = LinkedHashMap<String, String>()   // deviceId -> last known name
    val incoming = mutableListOf<JSONObject>()
    val received = mutableListOf<JSONObject>()
    val peers = HashMap<String, String>()          // endpointId -> "deviceId|name"
    private val pendingConn = HashMap<String, String>()
    val gfiles = mutableListOf<JSONObject>()          // group files we hold and can offer to members {fid,g,name,path,by,byName}
    val qrShares = LinkedHashMap<String, JSONObject>() // files shared with the Network via QR {fid,name,path}
    val xfers = LinkedHashMap<Long, JSONObject>()      // live + finished transfers for the UI
    private val offers = HashMap<String, JSONObject>()
    private val pidFid = HashMap<Long, String>()
    private val tmpOut = HashMap<String, File>()
    private val wanted = mutableSetOf<String>()
    private val pendingReq = mutableListOf<Pair<String, String>>()
    private val filePay = HashMap<Long, Payload>()
    private var inited = false; private var started = false

    private fun store() = File(app.filesDir, "net.json")
    fun init(c: Context) {
        if (inited) return; inited = true; app = c.applicationContext
        cc = Nearby.getConnectionsClient(app); PhoneAudio.app = app; Tether.init(app)
        myId = UUID.randomUUID().toString().take(8)
        try {
            val o = JSONObject(try { store().readText() } catch (e: Exception) { File(store().parentFile, "net.json.tmp").readText() })
            myId = o.getString("id"); myName = o.optString("name")
            o.getJSONArray("groups").objs().forEach { groups[it.getString("id")] = it }
            val j = o.getJSONArray("joined"); for (i in 0 until j.length()) joined.add(j.getString(i))
            o.getJSONArray("posts").objs().forEach { posts[it.getString("id")] = it }
            o.getJSONArray("msgs").objs().forEach { msgs[it.getString("id")] = it }
            o.getJSONArray("history").objs().forEach { history[it.getString("id")] = it }
            o.optJSONArray("friends")?.objs()?.forEach { friends[it.getString("id")] = it.getString("name") }
            incoming.addAll(o.getJSONArray("incoming").objs())
            received.addAll(o.getJSONArray("received").objs())
            o.optJSONArray("gfiles")?.objs()?.let { gfiles.addAll(it) }
            o.optJSONArray("qr")?.objs()?.forEach { qrShares[it.getString("fid")] = it }
            fun strs(k: String) = o.optJSONArray(k)?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
            autoAccept.addAll(strs("auto")); alerts.addAll(strs("alerts")); declined.addAll(strs("declined")); histShared.addAll(strs("hshared"))
            o.optJSONObject("hstate")?.let { hs -> hs.keys().forEach { histState[it] = hs.getString(it) } }
            Mesh.ringIncoming = o.optBoolean("ring", true); WifiDirect.enabled = o.optBoolean("wfd", true); onboarded = o.optBoolean("onb")
            o.optJSONObject("read")?.let { r -> r.keys().forEach { lastRead[it] = r.getLong(it) } }
        } catch (_: Exception) {}
    }
    // Saving: the JSON is built on the main thread (the data lives there) at most every ~1 s, written on a background thread to a temp file
    // and renamed over the real one, so a crash or a full disk in the middle can never leave a half-written (= lost) data file.
    private var savePending = false
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r).apply { isDaemon = true } }
    private val saveJob = Runnable { flush() }
    private fun save() { if (savePending) return; savePending = true; h.postDelayed(saveJob, 1000) }
    /** Writes now if a save is waiting (called when the app leaves the screen). */
    fun flush() {
        if (!savePending) return; savePending = false; h.removeCallbacks(saveJob)
        val txt = try { buildJson() } catch (_: Exception) { return }
        writer.execute { try {
            val f = store(); val t = File(f.parentFile, f.name + ".tmp")
            t.writeText(txt); if (!t.renameTo(f)) { f.delete(); t.renameTo(f) }
        } catch (_: Exception) {} }
    }
    private fun buildJson(): String =
        JSONObject().put("id", myId).put("name", myName)
            .put("groups", JSONArray(groups.values.toList())).put("joined", JSONArray(joined.toList()))
            .put("posts", JSONArray(posts.values.toList())).put("msgs", JSONArray(msgs.values.toList()))
            .put("history", JSONArray(history.values.toList())).put("incoming", JSONArray(incoming))
            .put("received", JSONArray(received)).put("gfiles", JSONArray(gfiles)).put("qr", JSONArray(qrShares.values.toList()))
            .put("auto", JSONArray(autoAccept.toList())).put("declined", JSONArray(declined.toList())).put("hshared", JSONArray(histShared.toList())).put("hstate", JSONObject(histState as Map<*, *>))
            .put("alerts", JSONArray(alerts.toList())).put("ring", Mesh.ringIncoming).put("wfd", WifiDirect.enabled).put("onb", onboarded).put("read", JSONObject(lastRead as Map<*, *>))
            .put("friends", JSONArray(friends.map { JSONObject().put("id", it.key).put("name", it.value) })).toString()
    private fun touch() { ver++; save(); ShareTargets.refresh() }
    /** First-run setup (name, then switching things on) has been shown. */
    var onboarded by mutableStateOf(false)
    fun finishSetup() { onboarded = true; touch() }

    // ---------- conversations: one list for groups and private chats ----------
    val lastRead = HashMap<String, Long>()       // "g:<id>" / "u:<id>" -> time read up to
    class Conv(val key: String, val id: String, val group: Boolean, val audio: Boolean, val name: String, val last: JSONObject?, val t: Long)
    fun thread(key: String) = if (key.startsWith("g:")) groupThread(key.substring(2)) else dmThread(key.substring(2))
    fun unread(key: String): Int { val r = lastRead[key] ?: 0L; return thread(key).count { it.getLong("t") > r && it.optString("from") != myId } }
    fun markRead(key: String) {
        val t = thread(key).lastOrNull()?.getLong("t") ?: return
        if ((lastRead[key] ?: 0L) < t) { lastRead[key] = t; touch() }
    }
    fun conversations(): List<Conv> {
        val l = ArrayList<Conv>()
        joined.mapNotNull { groups[it] }.forEach { g ->
            val id = g.getString("id"); val th = groupThread(id); val par = groups[g.optString("parent")]
            val name = (if (par != null) par.getString("name") + " › " else "") + g.getString("name")
            l.add(Conv("g:$id", id, true, g.optString("type") == "audio", name, th.lastOrNull(), th.lastOrNull()?.getLong("t") ?: g.optLong("since")))
        }
        val users = knownUsers()
        msgs.values.filter { it.optString("g").isEmpty() }.map { if (it.optString("from") == myId) it.optString("to") else it.optString("from") }.toSet().forEach { u ->
            val th = dmThread(u); if (th.isNotEmpty()) l.add(Conv("u:$u", u, false, false, users[u] ?: th.last().optString("fromName", "Someone"), th.last(), th.last().getLong("t")))
        }
        return l.sortedByDescending { it.t }
    }
    /** Groups people around us made that we haven't joined. */
    fun joinable() = groups.values.filter { it.getString("id") !in joined && it.getString("parent").isEmpty() && members(it.getString("id")).keys.any { m -> online(m) } }
    fun setName(n: String) { myName = n; touch() }
    /** Change display name; the unique id stays the same so friends still recognise you. */
    fun rename(n: String) {
        myName = n; touch()
        joined.toList().forEach { gid -> groups[gid]?.let { g -> setMember(g, true); bcast(w("g", g)) } }   // show the new name in my groups
        if (started) { cc.stopAdvertising(); startAdv() }
    }
    fun addFriend(id: String, name: String) { friends[id] = name; log("Added friend $name"); touch() }
    fun removeFriend(id: String) { friends.remove(id); touch() }

    // ---------- networking ----------
    var status by mutableStateOf("Not started")
    val seen = HashMap<String, String>()
    private var advOk = false
    private val h = Handler(Looper.getMainLooper())
    fun btOn() = app.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
    private fun already(e: Exception, code: Int) = (e as? ApiException)?.statusCode == code

    private var radios = false
    private var discOk = false
    private var ticks = 0
    private var hinted = false
    /** True while a Network screen is visible (Android only allows some radio work while it is, unless the service has the right type). */
    @Volatile var uiVisible = false

    /**
     * The Wi-Fi link, the mesh and calls need no runtime permission, so they start straight away: Network works over Wi-Fi alone,
     * with Bluetooth off or its permissions refused. The Bluetooth / Nearby radios start once their permissions are granted.
     */
    fun start() {
        if (myName.isBlank()) return
        if (!started) {
            started = true
            Hotspot.start(app)
            WifiDirect.holdLocks(app)
            Lan.start(this)   // Wi-Fi / hotspot link, also used to talk to the PC app
            Mesh.start(this)  // routes messages and calls through other people's devices
            startAudioLoops(); h.postDelayed(tick, 30000)
        }
        startRadios()
    }
    private fun radiosAllowed() = missing(app).none { it != Manifest.permission.POST_NOTIFICATIONS && it != Manifest.permission.WRITE_EXTERNAL_STORAGE }
    private fun startRadios() {
        WifiDirect.start(app)                 // only needs the nearby-devices permission; safe to call again
        Aware.start(app)                      // Wi-Fi Aware: same permission; does nothing on phones without it
        if (radios || !radiosAllowed()) return; radios = true
        Bt.start(app)     // Bluetooth link: reaches phones and PCs that are not on the same Wi-Fi
        Ble.start(app)    // Bluetooth LE beacon + background search (keeps listening with the Bluetooth toggle off where Android allows)
        startAdv(); startDisc()
    }
    /** The hotspot went on or off: Wi-Fi Direct and Aware step aside or come back, and Nearby is told whether it may touch the Wi-Fi. */
    fun hotspotChanged() {
        WifiDirect.hotspot(); Aware.hotspot()
        if (!Hotspot.on) { WifiDirect.start(app); Aware.start(app) }
        if (!Lan.quiet) restart()
        ver++
    }
    fun restart() {
        if (!started || !radios) return
        try { cc.stopAdvertising(); cc.stopDiscovery() } catch (_: Exception) {}
        advOk = false; discOk = false; startAdv(); startDisc()
    }
    /** Network came on screen: retry a search that Android blocked while it was in the background. */
    // No "is Bluetooth on" checks here on purpose: Google's Nearby service can switch the radios on by itself when it is asked to search,
    // so it keeps being asked even while the Bluetooth and Wi-Fi toggles are off.
    fun kick() { Bt.kick(); if (radios) Ble.keep(); if (radios && (!discOk || !advOk)) restart() }
    /** A Network beacon was heard but there is no link: refresh Nearby's search (it can turn Bluetooth / Wi-Fi on by itself). */
    fun searchAgain() {
        if (!radios || Lan.quiet || connecting()) return
        try { cc.stopDiscovery() } catch (_: Exception) {}
        discOk = false; startDisc(); Bt.kick()
    }
    // Watchdog: retries advertising / searching only if they failed, and refreshes the search every 2 minutes so people are re-found.
    // (It used to stop and restart the search every 30 s, which cut off searches that were working.)
    private val tick = object : Runnable { override fun run() {
        if (radios && !Lan.quiet) {
            if (!advOk) startAdv()
            if (!discOk || ++ticks % 4 == 0) { try { cc.stopDiscovery() } catch (_: Exception) {}; startDisc() }
        }
        if (radios) Ble.keep()
        h.postDelayed(this, 30000)
    } }
    private fun startAdv() {
        cc.startAdvertising("$myId|$myName", SID, connLife, AdvertisingOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).apply { if (Hotspot.on || Radio.taken) setConnectionType(ConnectionType.NON_DISRUPTIVE) }.build())
            .addOnSuccessListener { advOk = true; status = "Searching for people nearby"; NLog.add("Bluetooth: advertising started"); ver++ }
            .addOnFailureListener { if (already(it, ConnectionsStatusCodes.STATUS_ALREADY_ADVERTISING)) advOk = true else { advOk = false; status = "Can't be found: ${it.message}"; NLog.add("Bluetooth: advertising FAILED: ${it.message}"); ver++ } }
    }
    private fun startDisc() {
        if (Lan.quiet) return
        cc.startDiscovery(SID, discCb, DiscoveryOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build())
            .addOnSuccessListener { discOk = true; NLog.add("Bluetooth: searching started") }
            .addOnFailureListener {
                if (already(it, ConnectionsStatusCodes.STATUS_ALREADY_DISCOVERING)) { discOk = true; return@addOnFailureListener }
                discOk = false; status = "Can't search: ${it.message}"; NLog.add("Bluetooth: search FAILED: ${it.message}" + if (uiVisible) "" else " (Network is in the background)"); ver++
                if (it.message?.contains("LOCATION") == true && !hinted) {
                    hinted = true
                    NLog.add("Hint: Android is refusing location to Network. Open Network so it can restart the search, and check that Location permission is 'Allow while using' with 'Use precise location' on.")
                    NetService.refreshTypes(app)
                }
            }
    }
    private val discCb = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(id: String, i: DiscoveredEndpointInfo) {
            val rid = i.endpointName.substringBefore('|'); seen[id] = i.endpointName; ver++
            NLog.add("Bluetooth: found ${i.endpointName}")
            if (rid == myId) return
            // lower id connects at once; the other side waits and only connects if that did not happen
            h.postDelayed({ if (seen.containsKey(id) && peerEp(rid) == null && !pendingConn.containsKey(id)) request(id) }, if (myId < rid) 0L else 2500L)
        }
        override fun onEndpointLost(id: String) { seen.remove(id); ver++ }
    }
    private fun request(id: String) {
        NLog.add("Bluetooth: connecting to ${seen[id]}"); lastRequest = System.currentTimeMillis()
        cc.requestConnection("$myId|$myName", id, connLife, ConnectionOptions.Builder().apply { if (Hotspot.on || Radio.taken) setConnectionType(ConnectionType.NON_DISRUPTIVE) }.build()).addOnFailureListener { status = "Connect failed: ${it.message}"; NLog.add("Bluetooth: connect request FAILED: ${it.message}"); ver++; retry(id) }
    }
    private fun retry(id: String) {      // try again soon while the device is still around: 2 s, 4 s, 8 s ... at most 30 s
        val n0 = (retries[id] ?: 0) + 1; retries[id] = n0
        h.postDelayed({
            val n = seen[id] ?: return@postDelayed
            if (peerEp(n.substringBefore('|')) == null && !pendingConn.containsKey(id)) request(id)
        }, minOf(30_000L, 1000L shl minOf(n0, 5)))
    }
    private val connLife = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(id: String, i: ConnectionInfo) { pendingConn[id] = i.endpointName; lastInit = System.currentTimeMillis(); NLog.add("Bluetooth: connection started with ${i.endpointName}"); cc.acceptConnection(id, payCb) }
        override fun onConnectionResult(id: String, r: ConnectionResolution) {
            val nm = pendingConn.remove(id)
            if (r.status.isSuccess) { retries.remove(id); NLog.add("Bluetooth: connected to $nm"); peers[id] = nm ?: "?|?"; status = "Connected to ${peers.size} device(s)"; Mesh.linksChanged(); onConnected(id); touch() }
            else { status = "Connection failed (${r.status.statusCode})"; NLog.add("Bluetooth: connection failed, code ${r.status.statusCode}"); ver++; retry(id) }
        }
        override fun onDisconnected(id: String) { NLog.add("Bluetooth: disconnected ${peers[id]}"); Tether.linkDown(id); left(id); peers.remove(id); pendingConn.remove(id); Mesh.linksChanged(); touch() }
    }
    /** Nearby is in the middle of connecting to someone. */
    fun connecting(): Boolean {
        val now = System.currentTimeMillis()
        return now - lastRequest < 8000 || (pendingConn.isNotEmpty() && now - lastInit < 30_000)
    }
    @Volatile private var lastRequest = 0L
    @Volatile private var lastInit = 0L
    private val retries = HashMap<String, Int>()
    /** The fastest direct link to that device (Wi-Fi / Wi-Fi Direct, then Nearby, then Bluetooth). */
    fun peerEp(deviceId: String) = peers.entries.filter { it.value.startsWith("$deviceId|") }.maxByOrNull { linkScore(it.key) }?.key
    fun near(deviceId: String) = deviceId == myId || peerEp(deviceId) != null
    /** Files are on their way: a link must not be swapped for a faster one now. */
    fun moving() = xfers.values.any { it.optString("state") == "active" }
    /** Connected in any way, directly or through other devices. */
    fun online(deviceId: String) = near(deviceId) || Mesh.reachable().containsKey(deviceId)
    fun where(deviceId: String): String {
        if (near(deviceId)) return "Connected"
        val hops = Mesh.reachable()[deviceId]?.second ?: return "Away"
        return "Connected through ${maxOf(1, hops - 1)} other${if (hops > 2) "s" else ""}"
    }
    private fun send(id: String, o: JSONObject) {
        if (id.startsWith("lan:")) Lan.sendJson(id, o) else cc.sendPayload(id, Payload.fromBytes(o.toString().toByteArray()))
    }
    /** For features that talk to one directly linked device (internet sharing). */
    fun sendJsonTo(link: String, o: JSONObject) = send(link, o)
    fun sendBinTo(link: String, b: ByteArray) = sendBin(link, b)
    private fun bcast(o: JSONObject, except: String? = null) = peers.keys.filter { it != except }.forEach { send(it, o) }

    private fun onConnected(ep: String) {
        val pid = peers[ep]!!.substringBefore('|')
        // a second link to someone already here, or a link that dropped for a moment, is not them "coming close" again
        val arrived = peers.values.count { it.startsWith("$pid|") } == 1 && System.currentTimeMillis() - (lastNear[pid] ?: 0L) > 5 * 60_000
        val alerted = arrived && pid in alerts
        if (alerted) { val n = peers[ep]!!.substringAfter('|'); notify("$n is close", "You asked to be told when they are nearby"); log("$n came close") }
        if (friends.containsKey(pid)) {
            val pn = peers[ep]!!.substringAfter('|'); friends[pid] = pn
            if (!alerted) notify("Friend nearby", "$pn is in range"); log("Friend $pn came in range")
        }
        groups.values.forEach { send(ep, w("g", it)) }
        posts.values.forEach { send(ep, w("p", it)) }
        msgs.values.toList().forEach { m ->
            val g = m.optString("g")
            if ((g.isNotEmpty() && g in joined) || (m.optString("to") == pid && m.optString("from") == myId)) {
                send(ep, w("m", m)); if (g.isEmpty()) m.put("sent", true)
            }
        }
        gfiles.toList().forEach { if (pid in members(it.getString("g"))) offerRec(ep, it) }
        audioOnConnect(ep, pid)
        pendingReq.filter { it.first == pid }.forEach { send(ep, JSONObject().put("k", "fr").put("fid", it.second)); pendingReq.remove(it) }
    }

    private val payCb = object : PayloadCallback() {
        override fun onPayloadReceived(ep: String, p: Payload) {
            if (p.type == Payload.Type.BYTES) {
                val bb = p.asBytes()!!
                if (bb.isNotEmpty() && bb[0] == 0x54.toByte()) Tether.onBin(ep, bb)
                else if (bb.isNotEmpty() && (bb[0] == 0x41.toByte() || bb[0] == 0x56.toByte())) handleBin(ep, bb) else { try { handle(ep, JSONObject(String(bb))) } catch (_: Exception) {} }
            }
            else if (p.type == Payload.Type.FILE) {
                filePay[p.id] = p
                xfers[p.id] = JSONObject().put("name", pidFid[p.id]?.let { offers[it]?.optString("name") } ?: "file").put("fid", pidFid[p.id] ?: "")
                    .put("out", false).put("total", 0L).put("done", 0L).put("state", "active"); ver++
            }
        }
        override fun onPayloadTransferUpdate(ep: String, u: PayloadTransferUpdate) {
            val x = xfers[u.payloadId]
            if (x != null) {
                if (x.optString("name") == "file") pidFid[u.payloadId]?.let { f -> offers[f]?.let { x.put("name", it.optString("name")) } }
                if (x.optString("fid").isEmpty()) pidFid[u.payloadId]?.let { x.put("fid", it) }
                x.put("done", u.bytesTransferred).put("total", u.totalBytes)
                val pct = if (u.totalBytes > 0) (u.bytesTransferred * 100 / u.totalBytes).toInt() else 0
                val failed = u.status == PayloadTransferUpdate.Status.FAILURE || u.status == PayloadTransferUpdate.Status.CANCELED
                if (failed) x.put("state", "failed")
                if (u.status == PayloadTransferUpdate.Status.SUCCESS && x.getBoolean("out")) { x.put("state", "done"); markFileDone(x.optString("fid")) }
                if (pct != x.optInt("pct", -1) || u.status != PayloadTransferUpdate.Status.IN_PROGRESS) { x.put("pct", pct); ver++ }
            }
            if (u.status == PayloadTransferUpdate.Status.SUCCESS) filePay.remove(u.payloadId)?.let { finishFile(it) }
            if (u.status == PayloadTransferUpdate.Status.FAILURE || u.status == PayloadTransferUpdate.Status.CANCELED) {
                filePay.remove(u.payloadId); pidFid.remove(u.payloadId)?.let { offers.remove(it) }
            }
        }
    }

    private fun handle(from: String, o: JSONObject) {
        if (o.optString("k").startsWith("ns")) { Tether.handle(from, o); return }      // internet sharing
        if (o.optString("k") == "bta") { Bt.remember(o.optString("bt")); return }      // a PC's Bluetooth address: dial it directly when Wi-Fi isn't shared
        when (o.getString("k")) {
            "g" -> if (mergeGroup(o.getJSONObject("d"))) bcast(o, from)
            "p" -> if (mergePost(o.getJSONObject("d"))) bcast(o, from)
            "c" -> {
                val p = posts[o.getString("pid")] ?: return
                if (addComment(p, o.getJSONObject("d"))) { bcast(o, from); touch() }
            }
            "l" -> {
                val p = posts[o.getString("pid")] ?: return
                if (mergeLike(p, o.getString("u"), o.getJSONObject("d"))) { bcast(o, from); touch() }
            }
            "m" -> {
                val m = o.getJSONObject("d"); val id = m.getString("id"); val g = m.optString("g")
                if (msgs.containsKey(id)) return
                if (g.isNotEmpty()) { if (g !in joined) return; bcast(o, from) } else if (m.optString("to") != myId) return
                msgs[id] = m; touch()
                notify(m.optString("fromName") + (if (g.isNotEmpty()) " · " + groups[g]?.optString("name") else ""), m.getString("text"))
            }
            "fo" -> {   // someone offers us a file: accept only what we want, and only once
                val fid = o.getString("fid"); val g = o.optString("g"); val kind = o.getString("kind")
                if (kind == "hsb") {                                           // high speed transfer going over Bluetooth / Nearby: only the one we accepted
                    if (!offers.containsKey(fid) && HighSpeed.expectsBt(o.optString("by"), o.optString("sid"))) { offers[fid] = o; send(from, JSONObject().put("k", "fa").put("fid", fid)) }
                    return
                }
                if (kind == "dm") {                                            // a private file: accepted straight away, shown in the chat
                    if (fid !in declined && !haveFid(fid) && !offers.containsKey(fid)) {
                        offers[fid] = o; send(from, JSONObject().put("k", "fa").put("fid", fid))
                        val by = o.optString("by")
                        if (msgs.values.none { it.optString("fid") == fid }) fileMsg(by, false, o.optString("name"), o.optLong("size"), fid, "")
                    }
                    return
                }
                val ok = !offers.containsKey(fid) && when {
                    kind == "hf" -> true
                    g.isNotEmpty() -> g in joined && !haveFid(fid)
                    else -> fid in wanted && !haveFid(fid)
                }
                if (ok) {
                    if (g.isNotEmpty() && kind == "f" && g !in autoAccept && fid !in wanted && o.optLong("size") > AUTO_MAX) {   // big file: ask first
                        if (fid !in declined) {
                            val fresh = !pendingOffers.containsKey(fid); pendingOffers[fid] = o.put("from", from)
                            if (fresh) notify(groups[g]?.optString("name") ?: "File", "${o.optString("byName")} shared ${o.optString("name")} (${sizeText(o.optLong("size"))})")
                            touch()
                        }
                    } else { offers[fid] = o; send(from, JSONObject().put("k", "fa").put("fid", fid)) }
                }
            }
            "fa" -> sendFileTo(from, o.getString("fid"))
            "fp" -> {
                val pid = o.getLong("pid"); val fid = o.getString("fid"); pidFid[pid] = fid
                if (from.startsWith("lan:")) { xfers[pid] = JSONObject().put("name", offers[fid]?.optString("name") ?: "file").put("fid", fid).put("out", false)
                    .put("total", offers[fid]?.optLong("size") ?: 0L).put("done", 0L).put("state", "active").put("pct", 0).put("ep", from); ver++ }
            }
            "fe" -> finishLan(o.getLong("pid"))
            "fx" -> dropXfer(o.getLong("pid"))
            "ap", "as", "an", "aa", "ago", "astop", "at1", "at2" -> handleAudio(from, o)
            "ghr", "ghm" -> handleGroupHistory(from, o)
            "fr" -> { val fid = o.getString("fid"); if (qrShares.containsKey(fid)) fileFor(fid)?.let { offer(from, fid, "f", "", nameOf(fid), it.length()) } }
            "mp", "mu" -> Mesh.handle(from, o)
        }
    }

    // ---------- groups ----------
    fun members(gid: String): Map<String, String> {
        val m = groups[gid]?.getJSONObject("members") ?: return emptyMap()
        return m.keys().asSequence().associateWith { m.getString(it) }
    }

    // ---------- messages ----------
    fun sendGroupMsg(gid: String, text: String, fwd: Boolean = false) {
        val m = JSONObject().put("id", UUID.randomUUID().toString()).put("g", gid).put("from", myId).put("fromName", myName)
            .put("text", text).put("t", System.currentTimeMillis())
        if (fwd) m.put("fwd", true)
        msgs[m.getString("id")] = m; bcast(w("m", m)); touch()
    }
    /** Private message; kept and delivered later if the person is out of range. */
    fun sendDm(to: String, text: String, fwd: Boolean = false) {
        val m = JSONObject().put("id", UUID.randomUUID().toString()).put("to", to).put("from", myId).put("fromName", myName)
            .put("text", text).put("t", System.currentTimeMillis()).put("sent", false)
        if (fwd) m.put("fwd", true)
        msgs[m.getString("id")] = m
        val ep = peerEp(to)
        if (ep != null) { send(ep, w("m", m)); m.put("sent", true) }
        else Mesh.sendData(to, w("m", m))            // reachable through other people's devices: relayed; "sent" is set when they confirm
        touch()
    }
    /** Private messages that were not confirmed yet: send again whenever the person has become reachable (directly or through others). */
    private fun dmRetry() {
        var ch = false
        msgs.values.filter { it.optString("g").isEmpty() && it.optString("from") == myId && !it.optBoolean("sent") }.forEach { m ->
            val to = m.optString("to"); val ep = peerEp(to)
            if (ep != null) { send(ep, w("m", m)); m.put("sent", true); ch = true } else Mesh.sendData(to, w("m", m))
        }
        if (ch) touch()
        postLater(20_000) { dmRetry() }
    }
    fun dmThread(other: String) = msgs.values.filter {
        it.optString("g").isEmpty() && ((it.optString("from") == myId && it.optString("to") == other) || (it.optString("from") == other && it.optString("to") == myId))
    }.sortedBy { it.getLong("t") }
    fun groupThread(gid: String) = msgs.values.filter { it.optString("g") == gid }.sortedBy { it.getLong("t") }
    fun knownUsers(): Map<String, String> {
        val r = LinkedHashMap<String, String>()
        r.putAll(friends)
        groups.values.forEach { g -> val m = g.getJSONObject("members"); m.keys().forEach { r[it] = m.getString(it) } }
        posts.values.forEach { r[it.getString("by")] = it.getString("byName") }
        msgs.values.forEach { if (it.optString("to") == myId) r[it.getString("from")] = it.getString("fromName") }
        peers.values.forEach { r[it.substringBefore('|')] = it.substringAfter('|') }   // freshest names win
        Mesh.reachable().forEach { (id, p) -> r[id] = p.first }
        r.remove(myId); return r
    }

    // ---------- posts ----------
    /** People to tell the user about when they come into range. */
    val alerts = mutableSetOf<String>()
    private val lastNear = HashMap<String, Long>()
    private fun left(link: String) { peers[link]?.let { lastNear[it.substringBefore('|')] = System.currentTimeMillis() } }
    /** Returns whether the alert is now on. */
    fun toggleAlert(id: String): Boolean { val on = alerts.add(id); if (!on) alerts.remove(id); touch(); return on }

    private fun mergePost(d: JSONObject): Boolean {
        val id = d.getString("id"); val ex = posts[id]
        if (ex == null) { posts[id] = d; touch(); return true }
        var ch = false; d.getJSONArray("comments").objs().forEach { if (addComment(ex, it)) ch = true }
        d.optJSONObject("likes")?.let { dl -> dl.keys().forEach { u -> if (mergeLike(ex, u, dl.getJSONObject(u))) ch = true } }
        if (ch) touch(); return ch
    }
    private fun addComment(p: JSONObject, c: JSONObject): Boolean {
        val a = p.getJSONArray("comments")
        if (a.objs().any { it.getString("id") == c.getString("id") }) return false
        a.put(c); return true
    }
    private fun likes(p: JSONObject): JSONObject = p.optJSONObject("likes") ?: JSONObject().also { p.put("likes", it) }
    private fun mergeLike(p: JSONObject, u: String, e: JSONObject): Boolean {
        val ex = likes(p).optJSONObject(u)
        if (ex == null || e.getLong("t") > ex.getLong("t")) { likes(p).put(u, e); return true }
        return false
    }
    private fun likeNames(p: JSONObject) = likes(p).keys().asSequence().map { likes(p).getJSONObject(it) }.filter { it.optBoolean("on") }.map { it.optString("n") }.toList()
    fun likeCount(p: JSONObject) = likeNames(p).size
    fun likers(p: JSONObject) = likeNames(p).joinToString(", ")
    fun liked(p: JSONObject) = likes(p).optJSONObject(myId)?.optBoolean("on") == true
    fun toggleLike(pid: String) {
        val p = posts[pid] ?: return
        val on = !liked(p)
        val e = JSONObject().put("n", myName).put("on", on).put("t", System.currentTimeMillis())
        likes(p).put(myId, e)
        bcast(JSONObject().put("k", "l").put("pid", pid).put("u", myId).put("d", e))
        log(if (on) "Liked a post" else "Removed a like"); touch()
    }
    fun post(text: String) {
        val p = JSONObject().put("id", UUID.randomUUID().toString()).put("by", myId).put("byName", myName)
            .put("text", text).put("t", System.currentTimeMillis()).put("comments", JSONArray()).put("likes", JSONObject())
        posts[p.getString("id")] = p; log("Published a post"); bcast(w("p", p)); touch()
    }
    fun comment(pid: String, text: String) {
        val p = posts[pid] ?: return
        val c = JSONObject().put("id", UUID.randomUUID().toString()).put("by", myId).put("name", myName).put("text", text).put("t", System.currentTimeMillis())
        addComment(p, c); bcast(JSONObject().put("k", "c").put("pid", pid).put("d", c)); log("Commented on a post"); touch()
    }

    // ---------- files ----------
    // Protocol: offer (fo) -> accept (fa) -> pid announcement (fp) -> file payload. Nothing is sent that the receiver did not accept.
    private fun newFid() = UUID.randomUUID().toString().take(8)
    fun mime(name: String) = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
    private fun haveFid(fid: String) = received.any { it.optString("fid") == fid } || gfiles.any { it.getString("fid") == fid }
    private fun fileFor(fid: String): File? {
        val p = gfiles.firstOrNull { it.getString("fid") == fid }?.getString("path") ?: qrShares[fid]?.getString("path")
        return (p?.let { File(it) } ?: tmpOut[fid] ?: dmOut[fid]?.first)?.takeIf { it.exists() }
    }
    private fun nameOf(fid: String) = fileFor(fid)?.name?.substringAfter('_') ?: "file"
    /** QR text for a share: every file shared together (same "set") goes in ONE code: network://<owner>/<fid>,<fid>,... */
    fun qrText(fid: String): String {
        val set = qrShares[fid]?.optString("set").orEmpty()
        val fids = if (set.isEmpty()) listOf(fid) else qrShares.values.filter { it.optString("set") == set }.map { it.getString("fid") }
        return "network://$myId/" + fids.ifEmpty { listOf(fid) }.joinToString(",")
    }
    /** Files shared together, as lists of records (for the "Shared with Network" list). */
    fun qrSets(): List<List<JSONObject>> = qrShares.values.groupBy { it.optString("set").ifEmpty { it.getString("fid") } }.values.toList()

    private fun copyIn(uri: Uri, fid: String, given: String? = null): File {
        var name = given ?: "file"
        if (given == null) app.contentResolver.query(uri, null, null, null, null)?.use {
            if (it.moveToFirst()) { val i = it.getColumnIndex(OpenableColumns.DISPLAY_NAME); if (i >= 0) name = it.getString(i) }
        }
        val f = File(File(app.filesDir, "out").apply { mkdirs() }, "${fid}_${name.replace('/', '_')}")
        app.contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { i.copyTo(it) } }
        return f
    }
    private fun offer(ep: String, fid: String, kind: String, g: String, name: String, size: Long) =
        send(ep, JSONObject().put("k", "fo").put("fid", fid).put("kind", kind).put("g", g).put("name", name).put("size", size).put("by", myId).put("byName", myName))
    private fun offerRec(ep: String, r: JSONObject) {
        val pid = peers[ep]?.substringBefore('|') ?: return
        if (HighSpeed.holds(pid, r.getString("fid"))) return
        val skip = r.optJSONArray("skip")
        if (skip != null && System.currentTimeMillis() < r.optLong("skipUntil") && (0 until skip.length()).any { skip.getString(it) == pid }) return
        send(ep, JSONObject().put("k", "fo").put("fid", r.getString("fid")).put("kind", if (r.optBoolean("au")) "au" else "f")
        .put("g", r.getString("g")).put("name", r.getString("name")).put("size", File(r.getString("path")).length()).put("by", r.optString("by", myId)).put("byName", r.optString("byName", myName)))
    }
    /** A fast transfer to [to] didn't work out: offer the files the ordinary way. */
    fun offerAgain(to: String, recs: List<JSONObject>) { val ep = peerEp(to) ?: return; recs.forEach { offerRec(ep, it) } }
    fun fileDelivered(fid: String) = markFileDone(fid)
    /** A group file that came in over a fast transfer. */
    fun addGroupReceived(fid: String, name: String, f: File, g: String, by: String, byName: String, skip: JSONArray) {
        if (haveFid(fid)) { f.delete(); return }
        Thread {
            val pub = publicCopy(f, name, g)
            h.post {
                received.add(JSONObject().put("fid", fid).put("name", name).put("path", f.absolutePath).put("from", byName).put("g", g).put("pub", pub))
                val rec = JSONObject().put("fid", fid).put("g", g).put("name", name).put("path", f.absolutePath).put("by", by).put("byName", byName)
                    .put("skip", skip).put("skipUntil", System.currentTimeMillis() + 15 * 60_000)
                gfiles.add(rec); pendingOffers.remove(fid); offerToMembers(rec)
                log("Received file \"$name\""); touch()
            }
        }.start()
    }
    private fun offerToMembers(rec: JSONObject): Int {
        val mem = members(rec.getString("g")).keys; var n = 0
        peers.forEach { (ep, v) ->
            if (v.substringBefore('|') in mem) { offerRec(ep, rec); n++ }
        }
        return n
    }
    private fun sendFileTo(ep: String, fid: String) {
        val f = fileFor(fid) ?: return; val pid = peers[ep]?.substringBefore('|') ?: return
        dmOut[fid]?.let { if (it.second != pid) return }                   // a private file only goes to its person
        val g = gfiles.firstOrNull { it.getString("fid") == fid }
        if (g != null && pid !in members(g.getString("g"))) return          // group files only go to group members
        if (ep.startsWith("lan:")) { sendFileLan(ep, fid, f); return }
        val p = try { Payload.fromFile(f) } catch (_: Exception) { return }
        send(ep, JSONObject().put("k", "fp").put("fid", fid).put("pid", p.id))
        xfers[p.id] = JSONObject().put("name", nameOf(fid)).put("fid", fid).put("out", true).put("total", f.length()).put("done", 0L).put("state", "active").put("ep", ep)
        cc.sendPayload(ep, p); ver++
    }

    private val dmOut = HashMap<String, Pair<File, String>>()
    /** High speed transfer's Bluetooth / Nearby route: offers the files over the fastest direct link to [to]. */
    fun sendHsFiles(to: String, sid: String, uris: List<Uri>, names: List<String>, update: Int, chat: Boolean, done: (Boolean) -> Unit) {
        Thread {
            val files = ArrayList<Pair<String, File>>()
            uris.forEachIndexed { i, u -> val fid = newFid(); try { files.add(fid to copyIn(u, fid, names.getOrNull(i))) } catch (_: Exception) {} }
            h.post {
                val ep = peerEp(to)
                if (ep == null || files.size < uris.size) { files.forEach { it.second.delete() }; done(false); return@post }
                files.forEach { (fid, f) ->
                    dmOut[fid] = f to to
                    send(ep, JSONObject().put("k", "fo").put("fid", fid).put("kind", "hsb").put("g", "").put("name", f.name.substringAfter('_')).put("size", f.length())
                        .put("by", myId).put("byName", myName).put("sid", sid).put("upd", update).put("chat", chat))
                }
                done(true)
            }
        }.start()
    }
    /** Offers files to one person over the link we already have (works with the PC app and over Bluetooth). */
    fun sendDmFiles(to: String, uris: List<Uri>, onDone: (String) -> Unit) {
        Thread {
            val done = ArrayList<Pair<String, File>>()
            uris.forEach { u -> val fid = newFid(); try { done.add(fid to copyIn(u, fid)) } catch (_: Exception) {} }
            h.post {
                val ep = peerEp(to)
                if (ep == null || done.isEmpty()) { onDone(if (done.isEmpty()) "Couldn't read that file" else "Not connected right now"); return@post }
                done.forEach { (fid, f) ->
                    val name = f.name.substringAfter('_'); dmOut[fid] = f to to
                    offer(ep, fid, "dm", "", name, f.length()); fileMsg(to, true, name, f.length(), fid, f.absolutePath)
                }
                onDone("")
            }
        }.start()
    }
    /** A line in the private chat for a file. Local only: it is never sent or retried. */
    fun addFileNote(peer: String, mine: Boolean, name: String, path: String) = fileMsg(peer, mine, name, if (path.isEmpty()) 0L else File(path).length(), "", path, true)
    /** Files that go to group members automatically; bigger ones wait for a tap (unless the group downloads everything). */
    const val AUTO_MAX = 25L * 1024 * 1024
    fun fileMsg(peer: String, mine: Boolean, name: String, size: Long, fid: String, path: String, ok: Boolean = false): JSONObject {
        val m = JSONObject().put("id", UUID.randomUUID().toString()).put("to", if (mine) peer else myId).put("from", if (mine) myId else peer)
            .put("fromName", if (mine) myName else knownUsers()[peer] ?: "Someone").put("text", "📎 $name").put("t", System.currentTimeMillis()).put("sent", true)
            .put("fname", name).put("size", size)
        if (fid.isNotEmpty()) m.put("fid", fid)
        if (path.isNotEmpty()) m.put("file", path)
        if (ok) m.put("ok", true)
        msgs[m.getString("id")] = m; touch(); return m
    }
    /** The sender's copy reached the other side. */
    private fun markFileDone(fid: String) {
        if (fid.isEmpty()) return
        msgs.values.filter { it.optString("fid") == fid && it.optString("from") == myId }.forEach { it.put("ok", true) }; touch()
    }
    /** Where a file with this id is on this phone ("" if we don't have it). */
    fun pathOf(fid: String): String = if (fid.isEmpty()) "" else
        (received.firstOrNull { it.optString("fid") == fid }?.optString("path") ?: gfiles.firstOrNull { it.optString("fid") == fid }?.optString("path")
            ?: qrShares[fid]?.optString("path") ?: "").takeIf { it.isNotEmpty() && File(it).exists() } ?: ""
    /** The newest transfer of this file, if any. */
    fun xferOf(fid: String): Pair<Long, JSONObject>? = if (fid.isEmpty()) null else xfers.entries.lastOrNull { it.value.optString("fid") == fid }?.toPair()
    /** Share to a group: offered now to members in range, and to the rest whenever they connect later. */
    fun shareToGroup(gid: String, uri: Uri, onDone: (String) -> Unit) {
        val fid = newFid()
        Thread {
            try {
                val f = copyIn(uri, fid)
                h.post {
                    val rec = JSONObject().put("fid", fid).put("g", gid).put("name", f.name.substringAfter('_')).put("path", f.absolutePath).put("by", myId).put("byName", myName)
                    gfiles.add(rec); log("Shared file \"${rec.getString("name")}\" with \"${groups[gid]?.optString("name")}\"")
                    val m = JSONObject().put("id", UUID.randomUUID().toString()).put("g", gid).put("from", myId).put("fromName", myName)
                        .put("text", "📎 ${rec.getString("name")}").put("t", System.currentTimeMillis()).put("fid", fid).put("fname", rec.getString("name")).put("size", f.length())
                    msgs[m.getString("id")] = m; bcast(w("m", m)); touch()
                    // big files for people we only reach slowly go over Wi-Fi Direct, one person after another
                    if (wifiUsable(app) && f.length() >= HighSpeed.FAST_MIN)
                        members(gid).keys.filter { it != myId && near(it) && Lan.via("lan:$it") != "Wi-Fi" }.forEach { HighSpeed.queueGroup(it, rec) }
                    offerToMembers(rec); onDone("")
                }
            } catch (_: Exception) { h.post { onDone("Couldn't read that file") } }
        }.start()
    }
    /**
     * Share with Network: all the picked files get ONE QR code. Returns its text to the callback (empty if nothing could be read).
     * Stays valid until stopped.
     */
    fun shareWithNetwork(uris: List<Uri>, onDone: (String) -> Unit) {
        if (uris.isEmpty()) { onDone(""); return }
        val fids = uris.map { newFid() }; val set = fids.first()
        Thread {
            val done = ArrayList<Pair<String, File>>()
            uris.forEachIndexed { i, u -> try { done.add(fids[i] to copyIn(u, fids[i])) } catch (_: Exception) {} }
            h.post {
                if (done.isEmpty()) { onDone(""); return@post }
                done.forEach { (fid, f) -> qrShares[fid] = JSONObject().put("fid", fid).put("name", f.name.substringAfter('_')).put("path", f.absolutePath).put("set", set) }
                log(if (done.size == 1) "Shared \"${done[0].second.name.substringAfter('_')}\" with the Network" else "Shared ${done.size} files with the Network")
                touch(); onDone(qrText(done[0].first))
            }
        }.start()
    }
    fun shareWithNetwork(uri: Uri, onDone: (String) -> Unit) = shareWithNetwork(listOf(uri), onDone)
    fun stopQr(fid: String) { qrShares.remove(fid)?.let { File(it.getString("path")).delete() }; touch() }
    /** Stops sharing every file that was shared together with [fid]. */
    fun stopQrSet(fid: String) {
        val set = qrShares[fid]?.optString("set").orEmpty()
        val all = if (set.isEmpty()) listOf(fid) else qrShares.values.filter { it.optString("set") == set }.map { it.getString("fid") }
        all.forEach { f -> qrShares.remove(f)?.let { File(it.getString("path")).delete() } }; touch()
    }
    fun collect(qr: String): String {
        if (qr.trim().startsWith("network://link?")) return link(qr.trim())
        val m = Regex("network://([^/\\s]+)/(\\S+)").find(qr.trim()) ?: return "Not a Network QR code"
        val (owner, list) = m.destructured
        val fids = list.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val need = fids.filter { !haveFid(it) }
        if (need.isEmpty()) return if (fids.size == 1) "You already have this file" else "You already have these files"
        val ep = peerEp(owner)
        need.forEach { fid ->
            wanted.add(fid)
            if (ep != null) send(ep, JSONObject().put("k", "fr").put("fid", fid)) else if (pendingReq.none { it.first == owner && it.second == fid }) pendingReq.add(owner to fid)
        }
        val what = if (need.size == 1) "the file" else "${need.size} files"
        return if (ep != null) "Requested $what. Keep both devices close until it finishes" else "Owner not connected yet. Stay close: ${if (need.size == 1) "it" else "they"} will start automatically"
    }

    /**
     * A PC's "Pair with a phone" code: network://link?id=…&name=…&bt=AA:BB:…&ip=a,b. Its Bluetooth address is kept, so this phone
     * dials it directly from now on (no pairing, no scan), and its network addresses are tried right away in case Wi-Fi is shared.
     */
    private fun link(qr: String): String {
        val q = qr.substringAfter('?').split('&').mapNotNull { p -> p.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to java.net.URLDecoder.decode(it[1], "UTF-8") } }.toMap()
        val name = q["name"].orEmpty().ifEmpty { "the PC" }
        val bt = q["bt"].orEmpty()
        if (q["id"].isNullOrEmpty() && bt.isEmpty()) return "Not a Network QR code"
        if (q["id"]?.let { near(it) } == true) return "Already connected to $name"
        if (bt.isNotEmpty()) Bt.remember(bt)
        q["ip"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { Lan.connectTo(it) }
        return if (bt.isNotEmpty()) "Connecting to $name. Keep Bluetooth on" else "Connecting to $name"
    }

    private fun finishFile(p: Payload, tries: Int = 0) {
        val fid = pidFid[p.id]; val off = fid?.let { offers[it] }
        if (off == null) {   // the "fp" announcement can lag behind the file: wait for it
            if (tries < 20) h.postDelayed({ finishFile(p, tries + 1) }, 500) else { xfers[p.id]?.put("state", "failed"); ver++ }
            return
        }
        val f = p.asFile() ?: return
        val dst = File(File(app.filesDir, "in").apply { mkdirs() }, "${off.getString("fid")}_${off.optString("name", "file")}")
        Thread {
            val ok = try {
                val ins = f.asUri()?.let { app.contentResolver.openInputStream(it) } ?: f.asJavaFile()!!.inputStream()
                ins.use { i -> dst.outputStream().use { i.copyTo(it) } }; true
            } catch (_: Exception) { false }
            h.post { completeFile(p.id, off, dst, ok) }
        }.start()
    }
    private fun completeFile(pid: Long, off: JSONObject, dst: File, ok: Boolean) {
        val fid = off.getString("fid"); offers.remove(fid); pidFid.remove(pid)
        if (off.optString("kind") == "hsb") { xfers[pid]?.put("state", if (ok) "done" else "failed"); ver++; HighSpeed.btFile(off, dst, ok); return }
        if (!ok) { xfers[pid]?.put("state", "failed"); ver++; return }
        val name = off.optString("name"); val g = off.optString("g")
        if (off.getString("kind") == "hf") {
            try { incoming.add(JSONObject().put("id", UUID.randomUUID().toString()).put("from", off.optString("byName")).put("entries", JSONArray(dst.readText()))) } catch (_: Exception) {}
            dst.delete(); notify("History received", "${off.optString("byName")} shared their history with you")
        } else if (!haveFid(fid)) {
            val pub = publicCopy(dst, name, g)
            received.add(JSONObject().put("fid", fid).put("name", name).put("path", dst.absolutePath).put("from", off.optString("byName")).put("g", g).put("pub", pub))
            if (g.isNotEmpty()) {   // keep it so we can pass it on to group members who missed it
                val rec = JSONObject().put("fid", fid).put("g", g).put("name", name).put("path", dst.absolutePath).put("by", off.optString("by")).put("byName", off.optString("byName"))
                gfiles.add(rec); offerToMembers(rec)
            }
            if (off.getString("kind") == "dm") {
                val m = msgs.values.firstOrNull { it.optString("fid") == fid && it.optString("from") != myId }
                if (m != null) m.put("file", dst.absolutePath).put("ok", true) else fileMsg(off.optString("by"), false, name, dst.length(), fid, dst.absolutePath, true)
            }
            log("Received file \"$name\""); notify(off.optString("byName").ifEmpty { "File received" }, "📎 $name")
        }
        xfers[pid]?.put("state", "done"); touch()
    }
    // ---- where received files live: /Networkapp/<Group>/<Subgroup>/ (needs All-files access), else Download/Networkapp/... ----
    private fun safe(n: String) = n.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().trim('.').ifEmpty { "Group" }
    fun groupPath(gid: String): String {
        val g = groups[gid] ?: return "Group"
        val par = g.optString("parent"); val pg = if (par.isNotEmpty()) groups[par] else null
        return (if (pg != null) safe(pg.getString("name")) + "/" else "") + safe(g.getString("name"))
    }
    fun rootAccess(): Boolean = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else Build.VERSION.SDK_INT <= 28 && app.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    /** Copies a received file into a folder people can browse. Returns the display path, or "" if it couldn't. */
    fun publicCopy(src: File, name: String, g: String, folder: String? = null): String {
        val sub = folder ?: if (g.isEmpty()) "Shared" else groupPath(g)
        val fname = safe(name)
        try {
            if (rootAccess()) {
                val dir = File(Environment.getExternalStorageDirectory(), "Networkapp/$sub").apply { mkdirs() }
                var dst = File(dir, fname); var n = 1
                val stem = fname.substringBeforeLast('.', fname); val ext = if (fname.contains('.')) "." + fname.substringAfterLast('.') else ""
                while (dst.exists()) { dst = File(dir, "$stem ($n)$ext"); n++ }
                src.inputStream().use { i -> dst.outputStream().use { i.copyTo(it) } }
                MediaScannerConnection.scanFile(app, arrayOf(dst.absolutePath), null, null)
                return "/Networkapp/$sub/${dst.name}"
            }
            if (Build.VERSION.SDK_INT >= 29) {
                val cv = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fname); put(MediaStore.Downloads.RELATIVE_PATH, "Download/Networkapp/$sub"); put(MediaStore.Downloads.MIME_TYPE, mime(fname))
                }
                val u = app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)!!
                app.contentResolver.openOutputStream(u)!!.use { o -> src.inputStream().use { it.copyTo(o) } }
                return "/Download/Networkapp/$sub/$fname"
            }
        } catch (_: Exception) {}
        return ""
    }
    /** After All-files access is granted, move earlier copies out of Downloads into /Networkapp. */
    fun exportPending() {
        if (!rootAccess()) return
        var ch = false
        received.forEach { r ->
            val pub = r.optString("pub")
            if ((pub.startsWith("/Download/") || pub.isEmpty()) && File(r.optString("path")).exists()) {
                val np = publicCopy(File(r.getString("path")), r.getString("name"), r.optString("g"))
                if (np.isNotEmpty()) { r.put("pub", np); ch = true }
            }
        }
        if (ch) touch()
    }
    // ---------- groups: membership that supports leaving ----------
    // "ms" maps device -> {name, on, t}; the newest change wins when copies of the group merge. "members" is derived from it for the UI.
    private fun ensureMs(g: JSONObject): JSONObject {
        g.optJSONObject("ms")?.let { return it }
        val ms = JSONObject(); val m = g.optJSONObject("members") ?: JSONObject()
        m.keys().forEach { ms.put(it, JSONObject().put("n", m.getString(it)).put("on", true).put("t", 0L)) }
        g.put("ms", ms); return ms
    }
    private fun rebuildMembers(g: JSONObject) {
        val ms = ensureMs(g); val m = JSONObject()
        ms.keys().forEach { val e = ms.getJSONObject(it); if (e.optBoolean("on")) m.put(it, e.optString("n")) }
        g.put("members", m)
    }
    private fun setMember(g: JSONObject, on: Boolean) {
        ensureMs(g).put(myId, JSONObject().put("n", myName).put("on", on).put("t", System.currentTimeMillis())); rebuildMembers(g)
    }
    private fun mergeGroup(d: JSONObject): Boolean {
        val id = d.getString("id"); val ex = groups[id]
        if (ex == null) { ensureMs(d); rebuildMembers(d); groups[id] = d; touch(); return true }
        val before = ex.toString(); val a = ensureMs(ex); val b = ensureMs(d)
        b.keys().forEach { u -> val e = b.getJSONObject(u); val cur = a.optJSONObject(u); if (cur == null || e.optLong("t") > cur.optLong("t")) a.put(u, e) }
        if (d.getLong("since") < ex.getLong("since")) { ex.put("since", d.getLong("since")); ex.put("by", d.getString("by")) }
        rebuildMembers(ex)
        val ch = ex.toString() != before; if (ch) touch(); return ch
    }
    fun createGroup(name: String, parent: String?, type: String = "") {
        val id = UUID.randomUUID().toString().take(8)
        val g = JSONObject().put("id", id).put("name", name).put("parent", parent ?: "").put("type", type).put("since", System.currentTimeMillis()).put("by", myId)
        setMember(g, true)
        groups[id] = g; joined.add(id); log("Created ${if (type == "audio") "audio room" else if (parent == null) "group" else "subgroup"} \"$name\""); bcast(w("g", g)); touch()
    }
    fun join(id: String) {
        val g = groups[id] ?: return; setMember(g, true); joined.add(id)
        log("Joined \"${g.getString("name")}\""); bcast(w("g", g)); touch()
    }
    /** Leaves the group (and its subgroups). The others see you disappear from the member list. */
    fun leaveGroup(id: String) {
        val g = groups[id] ?: return
        groups.values.filter { it.optString("parent") == id && it.getString("id") in joined }.map { it.getString("id") }.forEach { leaveGroup(it) }
        setMember(g, false); joined.remove(id); autoAccept.remove(id)
        pendingOffers.entries.removeAll { it.value.optString("g") == id }
        log("Left \"${g.getString("name")}\""); bcast(w("g", g)); touch()
    }

    // ---------- group settings: accepting files, sharing the group's history ----------
    val autoAccept = mutableSetOf<String>()
    private val declined = mutableSetOf<String>()
    val pendingOffers = LinkedHashMap<String, JSONObject>()        // files offered in groups, waiting for Accept / Decline
    private val histShared = mutableSetOf<String>()                // history packages I announced
    val histState = HashMap<String, String>()                      // history id -> "receiving" | "done"
    private val histSeqs = HashMap<String, MutableSet<Int>>()

    fun setAutoAccept(gid: String, on: Boolean) {
        if (on) { autoAccept.add(gid); pendingOffers.values.filter { it.optString("g") == gid }.map { it.getString("fid") }.forEach { acceptOffer(it) } }
        else autoAccept.remove(gid)
        touch()
    }
    fun acceptOffer(fid: String) {
        val o = pendingOffers.remove(fid) ?: return
        wanted.add(fid); val from = o.optString("from")
        if (peers.containsKey(from)) { offers[fid] = o; send(from, JSONObject().put("k", "fa").put("fid", fid)) }   // otherwise it is accepted when offered again
        touch()
    }
    fun declineOffer(fid: String) { pendingOffers.remove(fid); declined.add(fid); touch() }

    /** Announces my copy of the group's chat history in the group. Members who accept receive what I have. */
    fun shareGroupHistory(gid: String): String {
        val count = msgs.values.count { it.optString("g") == gid && it.optString("type") != "hist" }
        if (count == 0) return "This group has no messages to share yet"
        val hid = newFid(); histShared.add(hid)
        val m = JSONObject().put("id", UUID.randomUUID().toString()).put("g", gid).put("from", myId).put("fromName", myName).put("type", "hist")
            .put("hid", hid).put("count", count).put("text", "shared the group's history ($count messages)").put("t", System.currentTimeMillis())
        msgs[m.getString("id")] = m; bcast(w("m", m)); log("Shared the history of \"${groups[gid]?.optString("name")}\""); touch()
        return "Shared. Members can accept it from the group chat"
    }
    fun acceptGroupHistory(hid: String) {
        val m = msgs.values.firstOrNull { it.optString("hid") == hid } ?: return
        histState[hid] = "receiving"
        flood(JSONObject().put("k", "ghr").put("hid", hid).put("g", m.getString("g")).put("to", m.getString("from")).put("from", myId)); touch()
    }
    private fun handleGroupHistory(from: String, o: JSONObject) {
        if (!once(o)) return
        val to = o.getString("to"); val hid = o.getString("hid"); val gid = o.getString("g")
        if (to != myId) { bcast(o, from); return }                    // not for me: pass it on
        if (o.getString("k") == "ghr") {                               // a member accepted: send them what I have, in batches
            if (hid !in histShared) return
            val all = msgs.values.filter { it.optString("g") == gid && it.optString("type") != "hist" }.sortedBy { it.getLong("t") }.takeLast(3000)
            val batches = ArrayList<JSONArray>(); var cur = JSONArray(); var size = 0
            for (m in all) { val sz = m.toString().length; if (size + sz > 20_000 && cur.length() > 0) { batches.add(cur); cur = JSONArray(); size = 0 }; cur.put(m); size += sz }
            batches.add(cur)
            val req = o.getString("from")
            batches.forEachIndexed { i, arr -> postLater(i * 150L + 10) { flood(JSONObject().put("k", "ghm").put("to", req).put("hid", hid).put("g", gid).put("seq", i).put("total", batches.size).put("msgs", arr)) } }
        } else {                                                       // a batch of the history for me
            if (gid in joined) o.getJSONArray("msgs").objs().forEach { if (!msgs.containsKey(it.getString("id"))) msgs[it.getString("id")] = it }
            val s = histSeqs.getOrPut(hid) { mutableSetOf() }; s.add(o.getInt("seq"))
            if (s.size >= o.getInt("total")) { histState[hid] = "done"; log("Received a group history"); notify("History received", "Added to \"${groups[gid]?.optString("name")}\"") }
            touch()
        }
    }

    // ---------- synchronized audio rooms (progressive streaming) ----------
    // The starter converts the audio to small ADPCM blocks and streams them in packets. The first part (10% or 1 MB, whichever is less)
    // goes out first; every device confirms it; then the starter sets a start time >= 16 s away and floods it. The rest of the audio keeps
    // streaming (and is relayed / re-requested if a packet is missed) into the same buffer that playback reads from, so there are no breaks.
    private const val LEAD_MS = 16_000L
    val presence = HashMap<String, HashMap<String, Pair<String, Long>>>()   // room -> device -> (name, last seen)
    val aus = LinkedHashMap<String, JSONObject>()                          // audio sessions by id
    val auTargets = HashMap<String, Map<String, String>>()
    val auAcks = HashMap<String, MutableMap<String, String>>()
    private val streams = HashMap<String, AStream>()
    private val streamsBySid = HashMap<Int, AStream>()
    private val hdrs = HashMap<String, JSONObject>()
    private val lastCmd = HashMap<String, JSONObject>()
    private val pendingCmd = HashMap<String, JSONObject>()
    private val stalled = HashMap<String, Int>()
    private val auOff = ConcurrentHashMap<String, Long>()                  // starter id -> (starter clock - my clock)
    private val auRtt = ConcurrentHashMap<String, Long>()
    private val auStop: MutableSet<String> = ConcurrentHashMap.newKeySet<String>()
    private val seenMid = LinkedHashSet<String>()
    private var loopsOn = false

    private fun startAudioLoops() {
        if (loopsOn) return; loopsOn = true
        audDir().listFiles()?.forEach { it.delete() }
        postLater(2000) { beatTick() }; postLater(2500) { pullTick() }; postLater(20_000) { dmRetry() }
    }
    private fun beatTick() {
        joined.filter { groups[it]?.optString("type") == "audio" }.forEach { g -> flood(JSONObject().put("k", "ap").put("g", g).put("id", myId).put("name", myName)) }
        postLater(5000) { beatTick() }
    }
    /** Every 1.5 s: if a stream stalled, ask neighbours for the first missing block (repairs gaps, serves late joiners and relay chains). */
    private val reapAt = HashMap<String, Long>()
    private fun pullTick() {
        val t = System.currentTimeMillis()
        for ((fid, st) in streams.toMap()) {          // free the file of a stream that finished or was stopped (30 s later, in case someone still asks for blocks)
            val state = aus[fid]?.optString("state")
            if (state == "stopped" || state == "done" || state == "error") {
                val at = reapAt.getOrPut(fid) { t }
                if (t - at > 30_000) { streams.remove(fid); streamsBySid.remove(st.sid); reapAt.remove(fid); st.close(); try { File(audDir(), "$fid.apcm").delete() } catch (_: Exception) {} }
            } else reapAt.remove(fid)
        }
        for ((fid, st) in streams.toMap()) {
            val au = aus[fid] ?: continue
            if (au.optBoolean("mine") || st.have >= st.total || fid in auStop) continue
            val from = st.firstMissingFrom(st.playIdx)
            if (from < st.total && stalled[fid] == from) peers.keys.forEach { send(it, JSONObject().put("k", "an").put("fid", fid).put("i", from)) }
            stalled[fid] = from
        }
        postLater(1500) { pullTick() }
    }
    private fun once(o: JSONObject): Boolean {
        val m = o.optString("mid"); if (m.isEmpty()) return true
        if (!seenMid.add(m)) return false
        if (seenMid.size > 3000) seenMid.remove(seenMid.first()); return true
    }
    private fun flood(o: JSONObject) { val m = UUID.randomUUID().toString().take(10); o.put("mid", m); seenMid.add(m); bcast(o) }
    private fun bcastBin(b: ByteArray, except: String?) = peers.keys.filter { it != except }.forEach { sendBin(it, b) }
    fun presentOthers(g: String): Map<String, String> {
        val now = System.currentTimeMillis()
        return presence[g]?.filter { it.key != myId && now - it.value.second < 15_000 }?.mapValues { it.value.first } ?: emptyMap()
    }
    fun startLocal(au: JSONObject): Long { val by = au.optString("by"); return au.optLong("at") - (if (by == myId) 0L else auOff[by] ?: 0L) }
    /** Length of a session in ms (0 while it is not known yet). */
    fun durationMs(au: JSONObject): Long { val r = au.optInt("rate"); val t = au.optInt("total"); return if (r <= 0 || t <= 0) 0L else t.toLong() * Adpcm.S * 1000L / r }
    fun syncInfo(by: String): String = auRtt[by]?.let { "Clock synced (±${it / 2 + 1} ms)" } ?: "Syncing clock…"

    private fun syncWith(sender: String, rounds: Int) {
        var n = 0
        fun tick() {
            if (n++ >= rounds) return
            flood(JSONObject().put("k", "at1").put("to", sender).put("from", myId).put("t0", System.currentTimeMillis()))
            postLater(700) { tick() }
        }
        postMain { tick() }
    }

    private fun handleAudio(from: String, o: JSONObject) {
        when (o.getString("k")) {
            "ap" -> if (once(o)) {
                val g = o.getString("g"); val id = o.getString("id")
                if (id != myId) { val m = presence.getOrPut(g) { HashMap() }; val fresh = !m.containsKey(id); m[id] = o.getString("name") to System.currentTimeMillis(); if (fresh) ver++ }
                bcast(o, from)
            }
            "as" -> if (once(o)) {   // a stream was announced: get ready to receive it
                val fid = o.getString("fid"); val g = o.getString("g")
                if (g in joined && !streams.containsKey(fid) && o.getString("by") != myId) {
                    val st = AStream(fid, o.getInt("rate"), o.getInt("ch"), o.getInt("total"), o.getInt("head"), File(audDir(), "$fid.apcm"))
                    streams[fid] = st; streamsBySid[st.sid] = st; hdrs[fid] = o
                    aus[fid] = JSONObject().put("fid", fid).put("g", g).put("name", o.getString("name")).put("by", o.getString("by")).put("byName", o.optString("byName"))
                        .put("mine", false).put("video", o.optBoolean("video")).put("state", "receiving").put("at", 0L).put("pct", 0)
                        .put("rate", o.getInt("rate")).put("total", o.getInt("total"))
                    syncWith(o.getString("by"), 8); ver++
                }
                bcast(o, from)
            }
            "an" -> {   // a neighbour asks for blocks starting at i
                val st = streams[o.getString("fid")] ?: return
                val i = o.getInt("i"); if (!st.has(i)) return
                var n = 1; while (n < st.maxBlocks() && st.has(i + n)) n++
                st.pack(i, n)?.let { sendBin(from, it) }
            }
            "aa" -> if (once(o)) { val fid = o.getString("fid"); auAcks.getOrPut(fid) { mutableMapOf() }[o.getString("id")] = o.getString("name"); maybeSchedule(fid); ver++; bcast(o, from) }
            "ago" -> if (once(o)) { onPlayCmd(o); bcast(o, from) }
            "astop" -> if (once(o)) { stopAudio(o.getString("fid")); bcast(o, from) }
            "at1" -> if (once(o)) {
                if (o.getString("to") == myId) flood(JSONObject().put("k", "at2").put("to", o.getString("from")).put("t0", o.getLong("t0")).put("ts", System.currentTimeMillis()).put("by", myId))
                else bcast(o, from)
            }
            "at2" -> if (once(o)) {
                if (o.getString("to") == myId) {
                    val t3 = System.currentTimeMillis(); val rtt = t3 - o.getLong("t0"); val s = o.getString("by")
                    if (rtt < (auRtt[s] ?: Long.MAX_VALUE)) { auRtt[s] = rtt; auOff[s] = o.getLong("ts") - (o.getLong("t0") + t3) / 2; ver++ }
                } else bcast(o, from)
            }
        }
    }

    /** A packet of audio blocks arrived (from the starter, a relay, or in answer to a request). */
    fun handleBin(from: String, b: ByteArray) {
        if (b.isNotEmpty() && b[0] == 0x56.toByte()) { Mesh.handleBin(from, b); return }     // call audio
        if (b.size < 11 || b[0] != 0x41.toByte()) return
        val bb = ByteBuffer.wrap(b); bb.get()
        val sid = bb.int; val first = bb.int; val count = bb.short.toInt() and 0xFFFF
        val st = streamsBySid[sid] ?: return
        var fresh = 0
        for (k in 0 until count) {
            val off = 11 + k * st.blockBytes; if (off + st.blockBytes > b.size) break
            if (st.put(first + k, b.copyOfRange(off, off + st.blockBytes))) fresh++
        }
        if (fresh > 0) { bcastBin(b, from); checkHead(st) }
    }
    private fun checkHead(st: AStream) {
        val fid = st.fid; val au = aus[fid] ?: return
        val pct = if (st.total > 0) st.have * 100 / st.total else 0
        var changed = pct != au.optInt("pct", -1); au.put("pct", pct)
        if (!st.acked && st.contig >= minOf(st.head, st.total)) {
            st.acked = true
            if (au.optString("state") == "receiving") au.put("state", "ready")
            flood(JSONObject().put("k", "aa").put("fid", fid).put("g", au.getString("g")).put("id", myId).put("name", myName))
            notify("Audio ready", "\"${au.getString("name")}\" from ${au.optString("byName")} will start soon")
            pendingCmd.remove(fid)?.let { onPlayCmd(it) }; changed = true
        }
        if (changed) ver++
    }
    /** Introduce a newly connected neighbour to the sessions we know about. */
    private fun audioOnConnect(ep: String, pid: String) {
        hdrs.forEach { (fid, hd) ->
            if (pid in members(hd.getString("g")) && aus[fid]?.optString("state") !in listOf("stopped", "done", "error")) { send(ep, hd); lastCmd[fid]?.let { send(ep, it) } }
        }
    }

    private fun announce(fid: String, gid: String, st: AStream) {
        val au = aus[fid] ?: return
        val hdr = JSONObject().put("k", "as").put("fid", fid).put("g", gid).put("name", au.getString("name")).put("by", myId).put("byName", myName)
            .put("rate", st.rate).put("ch", st.ch).put("total", st.total).put("head", st.head).put("video", au.optBoolean("video"))
        hdrs[fid] = hdr; au.put("state", "sending").put("total", st.total).put("head", st.head).put("rate", st.rate)
        flood(hdr); pump(fid, st); ver++
    }
    /** Pushes packets to directly connected members: the first part at full speed, the rest at about twice real time. */
    private fun pump(fid: String, st: AStream) {
        var ptr = 0
        fun tick() {
            val au = aus[fid] ?: return
            if (fid in auStop || ptr >= st.total) return
            val n = minOf(st.maxBlocks(), st.total - ptr)
            if (st.contig >= ptr + n) {
                val pk = st.pack(ptr, n)
                if (pk != null) { val mem = members(au.getString("g")).keys; peers.forEach { (ep, v) -> if (v.substringBefore('|') in mem) sendBin(ep, pk) } }
                ptr += n
                val pct = ptr * 100 / st.total; if (pct != au.optInt("sentPct", -1)) { au.put("sentPct", pct); ver++ }
                postLater(if (ptr <= st.head) 4L else (n * st.msPerBlock / 2).toLong()) { tick() }
            } else postLater(40) { tick() }
        }
        postMain { tick() }
    }

    private fun maybeSchedule(fid: String) {
        val au = aus[fid] ?: return
        if (!au.optBoolean("mine") || au.optString("state") != "sending") return
        val t = auTargets[fid] ?: return
        if (auAcks[fid]?.keys?.containsAll(t.keys) == true) scheduleAudio(fid)
    }
    fun audioGoNow(fid: String) = scheduleAudio(fid)
    private fun scheduleAudio(fid: String) {
        val au = aus[fid] ?: return; if (au.optString("state") != "sending") return
        val at = System.currentTimeMillis() + LEAD_MS
        au.put("state", "scheduled").put("at", at)
        val cmd = JSONObject().put("k", "ago").put("fid", fid).put("g", au.getString("g")).put("by", myId).put("at", at)
        lastCmd[fid] = cmd; flood(cmd)
        log("Scheduled \"${au.getString("name")}\" to play for everyone in the room")
        if (au.optBoolean("here") && !au.optBoolean("video")) playLocal(fid, myId)      // a video plays itself on this device
        touch()
    }
    private fun onPlayCmd(o: JSONObject) {
        val fid = o.getString("fid"); val au = aus[fid]
        if (au == null) { pendingCmd[fid] = o; return }
        if (au.optString("state") == "stopped") return
        lastCmd[fid] = o
        au.put("at", o.getLong("at")).put("by", o.getString("by")).put("state", "scheduled"); ver++
        syncWith(o.getString("by"), 4)
        playLocal(fid, o.getString("by"))
    }
    fun audioStopAll(fid: String) {
        val au = aus[fid] ?: return
        stopAudio(fid); flood(JSONObject().put("k", "astop").put("fid", fid).put("g", au.getString("g"))); touch()
    }
    private fun stopAudio(fid: String) { auStop.add(fid); pendingCmd.remove(fid); aus[fid]?.put("state", "stopped"); ver++ }

    // ---- Android: platform pieces ----
    private fun sendBin(id: String, b: ByteArray) { if (id.startsWith("lan:")) Lan.sendBin(id, b) else cc.sendPayload(id, Payload.fromBytes(b)) }
    private fun postMain(r: () -> Unit) { h.post { r() } }
    private fun postLater(ms: Long, r: () -> Unit) { h.postDelayed({ r() }, ms) }
    private fun audDir() = File(app.filesDir, "aud").apply { mkdirs() }

    /** [video] = the picked file is a video: its audio is extracted and streamed, the video itself plays only on this phone. */
    fun audioStart(gid: String, uri: Uri, here: Boolean, video: Boolean, low: Boolean, onMsg: (String) -> Unit) {
        val targets = presentOthers(gid)
        if (targets.isEmpty()) { onMsg("Nobody else is in this room right now"); return }
        val fid = newFid(); var name = if (video) "video" else "audio"
        app.contentResolver.query(uri, null, null, null, null)?.use {
            if (it.moveToFirst()) { val i = it.getColumnIndex(OpenableColumns.DISPLAY_NAME); if (i >= 0) name = it.getString(i) }
        }
        aus[fid] = JSONObject().put("fid", fid).put("g", gid).put("name", name).put("by", myId).put("byName", myName).put("mine", true).put("here", here)
            .put("video", video).put("state", "preparing").put("at", 0L).put("pct", 0).apply { if (video) put("uri", uri.toString()) }
        auTargets[fid] = targets; auAcks[fid] = mutableMapOf()
        log("Started ${if (video) "video" else "audio"} \"$name\" in \"${groups[gid]?.optString("name")}\""); touch()
        Thread { encodeFrom(uri, fid, gid, low, onMsg) }.start()
    }

    /** Decodes the file's audio track and turns it into ADPCM blocks as it goes; the announcement goes out as soon as the format is known. */
    private fun encodeFrom(uri: Uri, fid: String, gid: String, low: Boolean, onMsg: (String) -> Unit) {
        val ex = MediaExtractor(); var codec: MediaCodec? = null
        fun fail(m: String) { postMain { aus[fid]?.put("state", "error")?.put("err", m); ver++; onMsg(m) } }
        try {
            ex.setDataSource(app, uri, null)
            var tr = -1
            for (i in 0 until ex.trackCount) if (ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { tr = i; break }
            if (tr < 0) { fail("That file has no audio"); return }
            ex.selectTrack(tr); val fmt = ex.getTrackFormat(tr)
            val durUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
            if (durUs <= 0) { fail("Can't read the length of that file"); return }
            codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(fmt, null, null, 0); codec.start()
            val info = MediaCodec.BufferInfo()
            var st: AStream? = null; var inCh = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT); var sch = 2
            var buf = ShortArray(Adpcm.S * 2 * 4); var n = 0; var block = 0
            var inDone = false; var outDone = false
            fun begin(rate: Int) {
                sch = if (low) 1 else minOf(inCh, 2)
                val total = Math.ceil(durUs / 1e6 * rate / Adpcm.S).toInt().coerceAtLeast(1)
                val head = minOf(Math.ceil(total * 0.10).toInt(), 1_000_000 / (sch * Adpcm.CH_BYTES)).coerceIn(1, total)   // 10% or 1 MB, whichever is less
                val s = AStream(fid, rate, sch, total, head, File(audDir(), "$fid.apcm")); st = s
                buf = ShortArray(Adpcm.S * sch * 2)
                postMain { streams[fid] = s; streamsBySid[s.sid] = s; announce(fid, gid, s) }
            }
            fun add(sh: ShortArray) {
                val frames = sh.size / inCh
                if (n + frames * sch > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, n + frames * sch))
                for (f in 0 until frames) {
                    if (sch == 1) { var sum = 0; for (c in 0 until inCh) sum += sh[f * inCh + c]; buf[n++] = (sum / inCh).toShort() }
                    else { buf[n++] = sh[f * inCh]; buf[n++] = sh[f * inCh + 1] }
                }
                val bs = Adpcm.S * sch; var off = 0
                while (n - off >= bs) { st?.put(block++, Adpcm.encodeBlock(buf.copyOfRange(off, off + bs), sch)); off += bs }
                if (off > 0) { System.arraycopy(buf, off, buf, 0, n - off); n -= off }
            }
            while (!outDone && fid !in auStop) {
                if (!inDone) {
                    val ii = codec.dequeueInputBuffer(10_000)
                    if (ii >= 0) {
                        val ib = codec.getInputBuffer(ii)!!; val sz = ex.readSampleData(ib, 0)
                        if (sz < 0) { codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                        else { codec.queueInputBuffer(ii, 0, sz, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 10_000)
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = codec.outputFormat; inCh = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    if (st == null) begin(of.getInteger(MediaFormat.KEY_SAMPLE_RATE))
                } else if (oi >= 0) {
                    if (st == null) { val of = codec.outputFormat; inCh = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT); begin(of.getInteger(MediaFormat.KEY_SAMPLE_RATE)) }
                    val ob = codec.getOutputBuffer(oi)!!
                    ob.position(info.offset); ob.limit(info.offset + info.size)
                    val sb = ob.order(ByteOrder.nativeOrder()).asShortBuffer(); val sh = ShortArray(sb.remaining()); sb.get(sh)
                    add(sh); codec.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                }
            }
            if (fid in auStop) return
            val s = st ?: run { fail("Couldn't decode that file"); return }
            val bs = Adpcm.S * sch
            if (n > 0) { val last = ShortArray(bs); System.arraycopy(buf, 0, last, 0, n); s.put(block++, Adpcm.encodeBlock(last, sch)); n = 0 }
            val zero = ShortArray(bs); while (block < s.total) s.put(block++, Adpcm.encodeBlock(zero, sch))   // pad to the announced length
        } catch (e: Exception) { fail("Couldn't read that audio: ${e.message}") }
        finally { try { codec?.stop(); codec?.release() } catch (_: Exception) {}; try { ex.release() } catch (_: Exception) {} }
    }

    private fun playLocal(fid: String, by: String) {
        auStop.remove(fid); val st = streams[fid] ?: return
        Thread { try { engine(fid, by, st) } catch (_: Exception) { postMain { aus[fid]?.put("state", "error")?.put("err", "Playback failed"); ver++ } } }.start()
    }
    /**
     * Plays the stream gaplessly: the first ~0.4 s is written into the AudioTrack before the start time, play() is called at the exact
     * start time (in this phone's clock), then blocks are decoded and appended as they are needed. A missing block becomes silence of
     * the same length so the timeline stays locked to the other devices.
     */
    private fun engine(fid: String, by: String, st: AStream) {
        fun target() = (aus[fid]?.optLong("at") ?: 0L) - (if (by == myId) 0L else auOff[by] ?: 0L)
        val ch = st.ch; val rate = st.rate
        val mask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val buf = maxOf(AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT), rate * ch * 2)
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(mask).build())
            .setBufferSizeInBytes(buf).setTransferMode(AudioTrack.MODE_STREAM).build()
        try {
            val t0 = System.currentTimeMillis()
            while (st.contig < minOf(st.head, st.total) && fid !in auStop && System.currentTimeMillis() - t0 < 180_000) Thread.sleep(100)
            if (fid in auStop) return
            var idx = 0; val late0 = System.currentTimeMillis() - target()
            if (late0 > 0) idx = (late0 / st.msPerBlock).toInt()          // started late: join in at the right place
            val first = idx
            fun write(i: Int) {
                var blk = st.get(i); var w = 0
                while (blk == null && w < 400 && fid !in auStop) { Thread.sleep(20); w += 20; blk = st.get(i) }   // give a late packet a moment
                val pcm = if (blk != null) Adpcm.decodeBlock(blk, ch) else ShortArray(Adpcm.S * ch)
                track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
            }
            val pre = (400 / st.msPerBlock).toInt() + 1
            for (k in 0 until pre) { if (idx < st.total) { write(idx); idx++ } }
            while (fid !in auStop) { val d = target() - System.currentTimeMillis(); if (d <= 0) break; Thread.sleep(if (d > 100) minOf(d - 50, 200L) else 1L) }
            if (fid in auStop) return
            track.play(); postMain { aus[fid]?.put("state", "playing"); ver++ }
            var checks = 0
            while (idx < st.total && fid !in auStop) {
                write(idx); idx++; st.playIdx = idx
                if (++checks % 40 == 0) {   // stay locked to real time: skip ahead if we fell behind
                    val expected = System.currentTimeMillis() - target() + first * st.msPerBlock
                    val played = first * st.msPerBlock + track.playbackHeadPosition * 1000.0 / rate
                    val lag = expected - played
                    if (lag > 300) idx += (lag / st.msPerBlock).toInt()
                }
            }
            val end = System.currentTimeMillis() + 4000
            while (fid !in auStop && System.currentTimeMillis() < end && track.playbackHeadPosition < (idx - first) * Adpcm.S) Thread.sleep(50)
            if (fid !in auStop) postMain { aus[fid]?.put("state", "done"); ver++ }
        } finally { try { track.stop() } catch (_: Exception) {}; track.release() }
    }

    // ---- local-network (Wi-Fi / PC) file transfer ----
    override val tmpDir: File get() = File(app.cacheDir, "lan").apply { mkdirs() }
    override fun runMain(r: () -> Unit) { h.post { r() } }
    override fun lanUp(link: String, who: String) { peers[link] = who; status = "Connected to ${peers.size} device(s)"; Mesh.linksChanged(); onConnected(link); touch() }
    override fun lanDown(link: String) {
        left(link)
        // a file cut off by the link closing won't finish: don't leave it "active" for ever
        xfers.values.forEach { if (it.optString("ep") == link && it.optString("state") == "active") it.put("state", "failed") }
        Tether.linkDown(link); peers.remove(link); Mesh.linksChanged(); touch()
    }
    override fun lanJson(link: String, o: JSONObject) { try { handle(link, o) } catch (_: Exception) {} }
    override fun lanProgress(pid: Long, bytes: Long) {
        xfers[pid]?.let { x -> val t = x.optLong("total"); x.put("done", bytes); if (t > 0) x.put("pct", (bytes * 100 / t).toInt()); ver++ }
    }
    override fun lanBin(link: String, data: ByteArray) { handleBin(link, data) }
    override fun lanVoice(link: String, data: ByteArray) { if (data[0] == 0x54.toByte()) Tether.onBin(link, data) else Mesh.handleBin(link, data) }
    override fun linkScore(link: String) = when { !link.startsWith("lan:") -> 1; Lan.via(link) == "Wi-Fi" -> 2; else -> 0 }
    fun connectIp(ip: String) { Lan.connectTo(ip.trim()) }
    private fun sendFileLan(ep: String, fid: String, f: File) {
        val pid = Math.abs(UUID.randomUUID().mostSignificantBits)
        send(ep, JSONObject().put("k", "fp").put("fid", fid).put("pid", pid))
        val x = JSONObject().put("name", nameOf(fid)).put("fid", fid).put("out", true).put("total", f.length()).put("done", 0L).put("state", "active").put("pct", 0).put("ep", ep)
        xfers[pid] = x; ver++
        Thread {
            var ok = true
            try {
                f.inputStream().use { ins ->
                    val buf = ByteArray(65536); var sent = 0L; var last = -1
                    while (true) {
                        val n = ins.read(buf); if (n <= 0) break
                        if (pid in cancelled) { ok = false; break }
                        Lan.sendChunk(ep, pid, buf, n); sent += n
                        val pct = if (f.length() > 0) (sent * 100 / f.length()).toInt() else 100
                        if (pct != last) { last = pct; val s2 = sent; h.post { x.put("done", s2).put("pct", pct); ver++ } }
                    }
                }
            } catch (_: Exception) { ok = false }
            if (ok) Lan.sendJson(ep, JSONObject().put("k", "fe").put("pid", pid))
            h.post { x.put("state", if (ok) "done" else "failed"); if (ok) markFileDone(fid); ver++ }
        }.start()
    }
    private fun finishLan(pid: Long) {
        val fid = pidFid[pid] ?: return; val off = offers[fid] ?: return
        val part = File(tmpDir, "$pid.part")
        val dst = File(File(app.filesDir, "in").apply { mkdirs() }, "${off.getString("fid")}_${off.optString("name", "file")}")
        Thread {
            val ok = try { if (!part.renameTo(dst)) { part.inputStream().use { i -> dst.outputStream().use { i.copyTo(it) } }; part.delete() }; true } catch (_: Exception) { false }
            h.post { completeFile(pid, off, dst, ok) }
        }.start()
    }
    fun addReceived(fid: String, name: String, path: String, from: String, pub: String) {
        received.add(JSONObject().put("fid", fid).put("name", name).put("path", path).put("from", from).put("g", "").put("pub", pub))
        log("Received file \"$name\""); touch()
        if (AppShare.isApp(name)) AppShare.arrived()
    }
    private val cancelled: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
    fun cancelXfer(pid: Long) {
        val x = xfers[pid] ?: return
        if (x.optString("state") != "active") return
        if (x.optBoolean("hs")) { HighSpeed.cancel(); return }
        val ep = x.optString("ep")
        if (ep.startsWith("lan:")) send(ep, JSONObject().put("k", "fx").put("pid", pid)) else cc.cancelPayload(pid)
        pidFid[pid]?.let { declined.add(it); wanted.remove(it) }
        dropXfer(pid)
    }
    private fun dropXfer(pid: Long) {
        cancelled.add(pid)
        xfers[pid]?.put("state", "failed")?.put("note", "Cancelled")
        pidFid.remove(pid)?.let { offers.remove(it) }; filePay.remove(pid)
        File(tmpDir, "$pid.part").delete(); ver++
    }
    fun clearXfers() { xfers.entries.removeAll { it.value.optString("state") != "active" }; ver++ }

    // ---------- mesh + calls (see Mesh.kt) ----------
    override fun meshLinks(): Map<String, String> = peers
    override fun meshSendJson(link: String, o: JSONObject) = send(link, o)
    override fun meshSendBin(link: String, b: ByteArray) = sendBin(link, b)
    override fun meshLater(ms: Long, r: () -> Unit) = postLater(ms, r)
    override fun meshChanged() { ver++ }
    override val appVersion: Int get() = Updates.version()
    override fun peerVersion(id: String, name: String, version: Int) = Updates.seen(id, name, version)
    private var voiceBusy = false
    private var wake: android.os.PowerManager.WakeLock? = null
    override fun meshBusy(on: Boolean) { voiceBusy = on; updateQuiet() }
    /** Calls and high speed transfers: stop searching (it steals radio time) and keep the CPU awake with the screen off. */
    fun updateQuiet() {
        val on = voiceBusy || HighSpeed.busy || WebShare.running || Cast.state == "live"
        if (on == Lan.quiet) return
        Lan.quiet = on
        try {
            if (wake == null) wake = app.getSystemService(android.os.PowerManager::class.java).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "network:live").apply { setReferenceCounted(false) }
            if (on) wake?.acquire(2 * 60 * 60_000L) else wake?.release()
        } catch (_: Exception) {}
        if (on) {
            try { cc.stopDiscovery() } catch (_: Exception) {}
            try { app.getSystemService(BluetoothManager::class.java)?.adapter?.cancelDiscovery() } catch (_: SecurityException) {}
        } else if (radios) startDisc()
    }
    override fun meshSave() { save() }
    override fun meshData(src: String, o: JSONObject) {
        when (o.optString("k")) {
            "m" -> {   // a private message relayed to me: store it and confirm, so the sender stops retrying
                val m = o.getJSONObject("d")
                if (m.optString("g").isEmpty() && m.optString("to") == myId) { handle(src, o); Mesh.sendData(src, JSONObject().put("k", "mack").put("id", m.getString("id"))) }
            }
            "hs" -> HighSpeed.onData(src, o)
            "cast" -> Cast.onData(src, o)
            "upd" -> Updates.onData(src, o)
            "mack" -> msgs[o.getString("id")]?.let { if (!it.optBoolean("sent")) { it.put("sent", true); touch() } }
        }
    }
    override fun canAutoAnswer() = PhoneAudio.micAllowed()
    override fun callAudio(): CallAudio = PhoneAudio
    override fun callStateChanged(c: Mesh.Call?) {
        if (c != null && c.state == "ended" && c.reason == "Missed call") { log("Missed call from ${c.peerName}"); notify("Missed call", c.peerName) }
        if (c != null && c.state == "active" && c.startedAt > 0 && System.currentTimeMillis() - c.startedAt < 1500) log("Call with ${c.peerName}")
        CallAlerts.update(c)
    }

    // ---------- history ----------
    fun log(text: String) { val id = UUID.randomUUID().toString(); history[id] = JSONObject().put("id", id).put("t", System.currentTimeMillis()).put("text", text); ver++ }
    fun sortedHistory() = history.values.sortedBy { it.getLong("t") }
    fun historyJson() = JSONArray(sortedHistory()).toString(1)
    fun loadHistory(json: String) { history.clear(); JSONArray(json).objs().forEach { history[it.getString("id")] = it }; touch() }
    fun clearHistory() { history.clear(); touch() }
    fun shareHistory(to: String) {
        val ep = peerEp(to) ?: return
        val fid = newFid(); val f = File(File(app.filesDir, "out").apply { mkdirs() }, "${fid}_history.json")
        f.writeText(JSONArray(sortedHistory()).toString()); tmpOut[fid] = f
        offer(ep, fid, "hf", "", "history.json", f.length()); log("Shared my history with ${peers[ep]?.substringAfter('|')}"); touch()
    }
    fun acceptHistory(id: String) {
        val h = incoming.firstOrNull { it.getString("id") == id } ?: return
        h.getJSONArray("entries").objs().forEach { if (!history.containsKey(it.getString("id"))) history[it.getString("id")] = it }
        incoming.remove(h); touch()
    }
    fun rejectHistory(id: String) { incoming.removeAll { it.getString("id") == id }; touch() }

    fun notify(title: String, text: String) {
        val nm = app.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("msg", "Messages", NotificationManager.IMPORTANCE_HIGH))
        val pi = PendingIntent.getActivity(app, 0, Intent(app, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        nm.notify((System.nanoTime() % 100000).toInt() + 10, NotificationCompat.Builder(app, "msg")
            .setSmallIcon(android.R.drawable.stat_notify_chat).setContentTitle(title).setContentText(text)
            .setDefaults(Notification.DEFAULT_ALL).setAutoCancel(true).setContentIntent(pi).build())
    }
}
