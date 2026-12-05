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

object Net : LanHost {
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
        cc = Nearby.getConnectionsClient(app)
        myId = UUID.randomUUID().toString().take(8)
        try {
            val o = JSONObject(store().readText())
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
        } catch (_: Exception) {}
    }
    private fun save() { try {
        store().writeText(JSONObject().put("id", myId).put("name", myName)
            .put("groups", JSONArray(groups.values.toList())).put("joined", JSONArray(joined.toList()))
            .put("posts", JSONArray(posts.values.toList())).put("msgs", JSONArray(msgs.values.toList()))
            .put("history", JSONArray(history.values.toList())).put("incoming", JSONArray(incoming))
            .put("received", JSONArray(received)).put("gfiles", JSONArray(gfiles)).put("qr", JSONArray(qrShares.values.toList()))
            .put("friends", JSONArray(friends.map { JSONObject().put("id", it.key).put("name", it.value) })).toString())
    } catch (_: Exception) {} }
    private fun touch() { ver++; save() }
    fun setName(n: String) { myName = n; touch() }
    /** Change display name; the unique id stays the same so friends still recognise you. */
    fun rename(n: String) {
        myName = n; touch()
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

    fun start() {
        if (started || myName.isBlank()) return; started = true
        Lan.start(this)   // Wi-Fi / hotspot link, also used to talk to the PC app
        startAdv(); startDisc(); h.postDelayed(tick, 30000)
    }
    fun restart() {
        if (!started) return
        try { cc.stopAdvertising(); cc.stopDiscovery() } catch (_: Exception) {}
        advOk = false; startAdv(); startDisc()
    }
    // Watchdog: retries advertising if it failed and refreshes discovery so people are re-found after disconnects.
    private val tick = object : Runnable { override fun run() {
        if (btOn()) { if (!advOk) startAdv(); try { cc.stopDiscovery() } catch (_: Exception) {}; startDisc() }
        h.postDelayed(this, 30000)
    } }
    private fun startAdv() {
        cc.startAdvertising("$myId|$myName", SID, connLife, AdvertisingOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build())
            .addOnSuccessListener { advOk = true; status = "Searching for people nearby"; ver++ }
            .addOnFailureListener { if (already(it, ConnectionsStatusCodes.STATUS_ALREADY_ADVERTISING)) advOk = true else { advOk = false; status = "Can't be found: ${it.message}"; ver++ } }
    }
    private fun startDisc() {
        cc.startDiscovery(SID, discCb, DiscoveryOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build())
            .addOnFailureListener { if (!already(it, ConnectionsStatusCodes.STATUS_ALREADY_DISCOVERING)) { status = "Can't search: ${it.message}"; ver++ } }
    }
    private val discCb = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(id: String, i: DiscoveredEndpointInfo) {
            val rid = i.endpointName.substringBefore('|'); seen[id] = i.endpointName; ver++
            if (rid == myId) return
            // lower id connects at once; the other side waits and only connects if that did not happen
            h.postDelayed({ if (seen.containsKey(id) && peerEp(rid) == null && !pendingConn.containsKey(id)) request(id) }, if (myId < rid) 0L else 8000L)
        }
        override fun onEndpointLost(id: String) { seen.remove(id); ver++ }
    }
    private fun request(id: String) {
        cc.requestConnection("$myId|$myName", id, connLife).addOnFailureListener { status = "Connect failed: ${it.message}"; ver++ }
    }
    private val connLife = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(id: String, i: ConnectionInfo) { pendingConn[id] = i.endpointName; cc.acceptConnection(id, payCb) }
        override fun onConnectionResult(id: String, r: ConnectionResolution) {
            val nm = pendingConn.remove(id)
            if (r.status.isSuccess) { peers[id] = nm ?: "?|?"; status = "Connected to ${peers.size} device(s)"; onConnected(id); touch() }
            else { status = "Connection failed (${r.status.statusCode})"; ver++ }
        }
        override fun onDisconnected(id: String) { peers.remove(id); pendingConn.remove(id); touch() }
    }
    fun peerEp(deviceId: String) = peers.entries.firstOrNull { it.value.startsWith("$deviceId|") }?.key
    fun near(deviceId: String) = deviceId == myId || peerEp(deviceId) != null
    private fun send(id: String, o: JSONObject) {
        if (id.startsWith("lan:")) Lan.sendJson(id, o) else cc.sendPayload(id, Payload.fromBytes(o.toString().toByteArray()))
    }
    private fun bcast(o: JSONObject, except: String? = null) = peers.keys.filter { it != except }.forEach { send(it, o) }

    private fun onConnected(ep: String) {
        val pid = peers[ep]!!.substringBefore('|')
        if (friends.containsKey(pid)) {
            val pn = peers[ep]!!.substringAfter('|'); friends[pid] = pn
            notify("Friend nearby", "$pn is in range"); log("Friend $pn came in range")
        }
        groups.values.forEach { send(ep, w("g", it)) }
        posts.values.forEach { send(ep, w("p", it)) }
        msgs.values.toList().forEach { m ->
            val g = m.optString("g")
            if ((g.isNotEmpty() && g in joined) || (m.optString("to") == pid && m.optString("from") == myId)) {
                send(ep, w("m", m)); if (g.isEmpty()) m.put("sent", true)
            }
        }
        gfiles.toList().forEach { if (pid in members(it.getString("g"))) offer(ep, it.getString("fid"), "f", it.getString("g"), it.getString("name"), File(it.getString("path")).length()) }
        pendingReq.filter { it.first == pid }.forEach { send(ep, JSONObject().put("k", "fr").put("fid", it.second)); pendingReq.remove(it) }
    }

    private val payCb = object : PayloadCallback() {
        override fun onPayloadReceived(ep: String, p: Payload) {
            if (p.type == Payload.Type.BYTES) { try { handle(ep, JSONObject(String(p.asBytes()!!))) } catch (_: Exception) {} }
            else if (p.type == Payload.Type.FILE) {
                filePay[p.id] = p
                xfers[p.id] = JSONObject().put("name", pidFid[p.id]?.let { offers[it]?.optString("name") } ?: "file")
                    .put("out", false).put("total", 0L).put("done", 0L).put("state", "active"); ver++
            }
        }
        override fun onPayloadTransferUpdate(ep: String, u: PayloadTransferUpdate) {
            val x = xfers[u.payloadId]
            if (x != null) {
                if (x.optString("name") == "file") pidFid[u.payloadId]?.let { f -> offers[f]?.let { x.put("name", it.optString("name")) } }
                x.put("done", u.bytesTransferred).put("total", u.totalBytes)
                val pct = if (u.totalBytes > 0) (u.bytesTransferred * 100 / u.totalBytes).toInt() else 0
                val failed = u.status == PayloadTransferUpdate.Status.FAILURE || u.status == PayloadTransferUpdate.Status.CANCELED
                if (failed) x.put("state", "failed")
                if (u.status == PayloadTransferUpdate.Status.SUCCESS && x.getBoolean("out")) x.put("state", "done")
                if (pct != x.optInt("pct", -1) || u.status != PayloadTransferUpdate.Status.IN_PROGRESS) { x.put("pct", pct); ver++ }
            }
            if (u.status == PayloadTransferUpdate.Status.SUCCESS) filePay.remove(u.payloadId)?.let { finishFile(it) }
            if (u.status == PayloadTransferUpdate.Status.FAILURE || u.status == PayloadTransferUpdate.Status.CANCELED) {
                filePay.remove(u.payloadId); pidFid.remove(u.payloadId)?.let { offers.remove(it) }
            }
        }
    }

    private fun handle(from: String, o: JSONObject) {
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
                val ok = !offers.containsKey(fid) && when {
                    kind == "hf" -> true
                    g.isNotEmpty() -> g in joined && !haveFid(fid)
                    else -> fid in wanted && !haveFid(fid)
                }
                if (ok) { offers[fid] = o; send(from, JSONObject().put("k", "fa").put("fid", fid)) }
            }
            "fa" -> sendFileTo(from, o.getString("fid"))
            "fp" -> {
                val pid = o.getLong("pid"); val fid = o.getString("fid"); pidFid[pid] = fid
                if (from.startsWith("lan:")) { xfers[pid] = JSONObject().put("name", offers[fid]?.optString("name") ?: "file").put("out", false)
                    .put("total", offers[fid]?.optLong("size") ?: 0L).put("done", 0L).put("state", "active").put("pct", 0); ver++ }
            }
            "fe" -> finishLan(o.getLong("pid"))
            "fr" -> { val fid = o.getString("fid"); if (qrShares.containsKey(fid)) fileFor(fid)?.let { offer(from, fid, "f", "", nameOf(fid), it.length()) } }
        }
    }

    // ---------- groups ----------
    private fun mergeGroup(d: JSONObject): Boolean {
        val id = d.getString("id"); val ex = groups[id]
        if (ex == null) { groups[id] = d; touch(); return true }
        val before = ex.toString(); val m = ex.getJSONObject("members"); val dm = d.getJSONObject("members")
        dm.keys().forEach { if (!m.has(it)) m.put(it, dm.get(it)) }
        if (d.getLong("since") < ex.getLong("since")) { ex.put("since", d.getLong("since")); ex.put("by", d.getString("by")) }
        val ch = ex.toString() != before; if (ch) touch(); return ch
    }
    fun createGroup(name: String, parent: String?) {
        val id = UUID.randomUUID().toString().take(8)
        val g = JSONObject().put("id", id).put("name", name).put("parent", parent ?: "").put("since", System.currentTimeMillis())
            .put("by", myId).put("members", JSONObject().put(myId, myName))
        groups[id] = g; joined.add(id); log("Created ${if (parent == null) "group" else "subgroup"} \"$name\""); bcast(w("g", g)); touch()
    }
    fun join(id: String) {
        val g = groups[id] ?: return; g.getJSONObject("members").put(myId, myName); joined.add(id)
        log("Joined \"${g.getString("name")}\""); bcast(w("g", g)); touch()
    }
    fun members(gid: String): Map<String, String> {
        val m = groups[gid]?.getJSONObject("members") ?: return emptyMap()
        return m.keys().asSequence().associateWith { m.getString(it) }
    }

    // ---------- messages ----------
    fun sendGroupMsg(gid: String, text: String) {
        val m = JSONObject().put("id", UUID.randomUUID().toString()).put("g", gid).put("from", myId).put("fromName", myName)
            .put("text", text).put("t", System.currentTimeMillis())
        msgs[m.getString("id")] = m; bcast(w("m", m)); touch()
    }
    /** Private message; kept and delivered later if the person is out of range. */
    fun sendDm(to: String, text: String) {
        val m = JSONObject().put("id", UUID.randomUUID().toString()).put("to", to).put("from", myId).put("fromName", myName)
            .put("text", text).put("t", System.currentTimeMillis()).put("sent", false)
        msgs[m.getString("id")] = m
        peerEp(to)?.let { send(it, w("m", m)); m.put("sent", true) }
        touch()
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
        r.remove(myId); return r
    }

    // ---------- posts ----------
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
        return (p?.let { File(it) } ?: tmpOut[fid])?.takeIf { it.exists() }
    }
    private fun nameOf(fid: String) = fileFor(fid)?.name?.substringAfter('_') ?: "file"
    fun qrText(fid: String) = "network://$myId/$fid"

    private fun copyIn(uri: Uri, fid: String): File {
        var name = "file"
        app.contentResolver.query(uri, null, null, null, null)?.use {
            if (it.moveToFirst()) { val i = it.getColumnIndex(OpenableColumns.DISPLAY_NAME); if (i >= 0) name = it.getString(i) }
        }
        val f = File(File(app.filesDir, "out").apply { mkdirs() }, "${fid}_${name.replace('/', '_')}")
        app.contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { i.copyTo(it) } }
        return f
    }
    private fun offer(ep: String, fid: String, kind: String, g: String, name: String, size: Long) =
        send(ep, JSONObject().put("k", "fo").put("fid", fid).put("kind", kind).put("g", g).put("name", name).put("size", size).put("by", myId).put("byName", myName))
    private fun offerToMembers(rec: JSONObject): Int {
        val mem = members(rec.getString("g")).keys; var n = 0
        peers.forEach { (ep, v) ->
            if (v.substringBefore('|') in mem) { offer(ep, rec.getString("fid"), "f", rec.getString("g"), rec.getString("name"), File(rec.getString("path")).length()); n++ }
        }
        return n
    }
    private fun sendFileTo(ep: String, fid: String) {
        val f = fileFor(fid) ?: return; val pid = peers[ep]?.substringBefore('|') ?: return
        val g = gfiles.firstOrNull { it.getString("fid") == fid }
        if (g != null && pid !in members(g.getString("g"))) return          // group files only go to group members
        if (ep.startsWith("lan:")) { sendFileLan(ep, fid, f); return }
        val p = try { Payload.fromFile(f) } catch (_: Exception) { return }
        send(ep, JSONObject().put("k", "fp").put("fid", fid).put("pid", p.id))
        xfers[p.id] = JSONObject().put("name", nameOf(fid)).put("out", true).put("total", f.length()).put("done", 0L).put("state", "active")
        cc.sendPayload(ep, p); ver++
    }

    /** Share to a group: offered now to members in range, and to the rest whenever they connect later. */
    fun shareToGroup(gid: String, uri: Uri, onDone: (String) -> Unit) {
        val fid = newFid()
        Thread {
            try {
                val f = copyIn(uri, fid)
                h.post {
                    val rec = JSONObject().put("fid", fid).put("g", gid).put("name", f.name.substringAfter('_')).put("path", f.absolutePath).put("by", myId).put("byName", myName)
                    gfiles.add(rec); log("Shared file \"${rec.getString("name")}\" with \"${groups[gid]?.optString("name")}\""); touch()
                    val n = offerToMembers(rec)
                    onDone(if (n > 0) "Sending to $n member(s) in range. Others get it when they come in range." else "Saved. No group members in range right now; it will send when they connect.")
                }
            } catch (_: Exception) { h.post { onDone("Couldn't read that file") } }
        }.start()
    }
    /** Share with Network: returns the QR text to the callback (empty on failure). Stays valid until stopQr(). */
    fun shareWithNetwork(uri: Uri, onDone: (String) -> Unit) {
        val fid = newFid()
        Thread {
            try {
                val f = copyIn(uri, fid)
                h.post {
                    qrShares[fid] = JSONObject().put("fid", fid).put("name", f.name.substringAfter('_')).put("path", f.absolutePath)
                    log("Shared \"${f.name.substringAfter('_')}\" with the Network"); touch(); onDone(qrText(fid))
                }
            } catch (_: Exception) { h.post { onDone("") } }
        }.start()
    }
    fun stopQr(fid: String) { qrShares.remove(fid)?.let { File(it.getString("path")).delete() }; touch() }
    fun collect(qr: String): String {
        val m = Regex("network://([^/]+)/(.+)").matchEntire(qr) ?: return "Not a Network QR code"
        val (owner, fid) = m.destructured
        if (haveFid(fid)) return "You already have this file"
        wanted.add(fid)
        val ep = peerEp(owner)
        return if (ep != null) { send(ep, JSONObject().put("k", "fr").put("fid", fid)); "Requested. Keep both phones close until it finishes" }
        else { pendingReq.add(owner to fid); "Owner not connected yet. Stay close and it will start automatically" }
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
            log("Received file \"$name\""); notify("File received", if (pub.isNotEmpty()) "$name · saved in ${pub.substringBeforeLast('/')}" else name)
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
    private fun publicCopy(src: File, name: String, g: String): String {
        val sub = if (g.isEmpty()) "Shared" else groupPath(g)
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
    // ---- local-network (Wi-Fi / PC) file transfer ----
    override val tmpDir: File get() = File(app.cacheDir, "lan").apply { mkdirs() }
    override fun runMain(r: () -> Unit) { h.post { r() } }
    override fun lanUp(link: String, who: String) { peers[link] = who; status = "Connected to ${peers.size} device(s)"; onConnected(link); touch() }
    override fun lanDown(link: String) { peers.remove(link); touch() }
    override fun lanJson(link: String, o: JSONObject) { try { handle(link, o) } catch (_: Exception) {} }
    override fun lanProgress(pid: Long, bytes: Long) {
        xfers[pid]?.let { x -> val t = x.optLong("total"); x.put("done", bytes); if (t > 0) x.put("pct", (bytes * 100 / t).toInt()); ver++ }
    }
    fun connectIp(ip: String) { Lan.connectTo(ip.trim()) }
    private fun sendFileLan(ep: String, fid: String, f: File) {
        val pid = Math.abs(UUID.randomUUID().mostSignificantBits)
        send(ep, JSONObject().put("k", "fp").put("fid", fid).put("pid", pid))
        val x = JSONObject().put("name", nameOf(fid)).put("out", true).put("total", f.length()).put("done", 0L).put("state", "active").put("pct", 0)
        xfers[pid] = x; ver++
        Thread {
            var ok = true
            try {
                f.inputStream().use { ins ->
                    val buf = ByteArray(65536); var sent = 0L; var last = -1
                    while (true) {
                        val n = ins.read(buf); if (n <= 0) break
                        Lan.sendChunk(ep, pid, buf, n); sent += n
                        val pct = if (f.length() > 0) (sent * 100 / f.length()).toInt() else 100
                        if (pct != last) { last = pct; val s2 = sent; h.post { x.put("done", s2).put("pct", pct); ver++ } }
                    }
                }
            } catch (_: Exception) { ok = false }
            if (ok) Lan.sendJson(ep, JSONObject().put("k", "fe").put("pid", pid))
            h.post { x.put("state", if (ok) "done" else "failed"); ver++ }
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
    fun clearXfers() { xfers.entries.removeAll { it.value.optString("state") != "active" }; ver++ }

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
