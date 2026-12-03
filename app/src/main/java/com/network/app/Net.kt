package com.network.app

import android.app.*
import android.content.Context
import android.content.Intent
import android.bluetooth.BluetoothManager
import android.net.Uri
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

object Net {
    private const val SID = "com.network.app.v1"
    lateinit var app: Context
    private lateinit var cc: ConnectionsClient
    var ver by mutableIntStateOf(0)
    var myId = ""; var myName = ""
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
    private val shared = HashMap<String, File>()
    private val pendingReq = mutableListOf<Pair<String, String>>()
    private val filePay = HashMap<Long, Payload>()
    private val fileMeta = HashMap<Long, JSONObject>()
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
        } catch (_: Exception) {}
    }
    private fun save() { try {
        store().writeText(JSONObject().put("id", myId).put("name", myName)
            .put("groups", JSONArray(groups.values.toList())).put("joined", JSONArray(joined.toList()))
            .put("posts", JSONArray(posts.values.toList())).put("msgs", JSONArray(msgs.values.toList()))
            .put("history", JSONArray(history.values.toList())).put("incoming", JSONArray(incoming))
            .put("received", JSONArray(received))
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
    private fun send(id: String, o: JSONObject) { cc.sendPayload(id, Payload.fromBytes(o.toString().toByteArray())) }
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
        pendingReq.filter { it.first == pid }.forEach { send(ep, JSONObject().put("k", "fr").put("fid", it.second)); pendingReq.remove(it) }
    }

    private val payCb = object : PayloadCallback() {
        override fun onPayloadReceived(ep: String, p: Payload) {
            if (p.type == Payload.Type.BYTES) { try { handle(ep, JSONObject(String(p.asBytes()!!))) } catch (_: Exception) {} }
            else if (p.type == Payload.Type.FILE) filePay[p.id] = p
        }
        override fun onPayloadTransferUpdate(ep: String, u: PayloadTransferUpdate) {
            if (u.status == PayloadTransferUpdate.Status.SUCCESS) filePay.remove(u.payloadId)?.let { finishFile(it) }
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
            "f", "hf" -> fileMeta[o.getLong("pid")] = o
            "fr" -> shared[o.getString("fid")]?.let { sendFile(listOf(from), it, JSONObject().put("k", "f").put("g", "")) }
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
    fun copyIn(uri: Uri): File {
        var name = "file"
        app.contentResolver.query(uri, null, null, null, null)?.use { if (it.moveToFirst()) name = it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) }
        val dir = File(app.cacheDir, "out").apply { mkdirs() }
        val f = File(dir, "${UUID.randomUUID().toString().take(6)}_$name")
        app.contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { i.copyTo(it) } }
        return f
    }
    private fun dispName(f: File) = f.name.substringAfter('_')
    private fun sendFile(eps: List<String>, f: File, meta: JSONObject) {
        if (eps.isEmpty()) return
        val p = Payload.fromFile(f)
        meta.put("pid", p.id).put("name", dispName(f)).put("by", myId).put("byName", myName)
        eps.forEach { send(it, meta) }; cc.sendPayload(eps, p)
    }
    fun shareToGroup(gid: String, uri: Uri) {
        val f = copyIn(uri); val mem = members(gid).keys
        sendFile(peers.filter { it.value.substringBefore('|') in mem }.keys.toList(), f, JSONObject().put("k", "f").put("g", gid))
        log("Shared file \"${dispName(f)}\" with \"${groups[gid]?.optString("name")}\""); touch()
    }
    /** Returns the text to encode in the QR code. */
    fun shareWithNetwork(uri: Uri): String {
        val f = copyIn(uri); val fid = UUID.randomUUID().toString().take(8); shared[fid] = f
        log("Shared \"${dispName(f)}\" with the Network"); touch(); return "network://$myId/$fid"
    }
    fun collect(qr: String): String {
        val m = Regex("network://([^/]+)/(.+)").matchEntire(qr) ?: return "Not a Network QR code"
        val (owner, fid) = m.destructured
        val ep = peerEp(owner)
        return if (ep != null) { send(ep, JSONObject().put("k", "fr").put("fid", fid)); "Requesting file…" }
        else { pendingReq.add(owner to fid); "Owner not in range yet. Will fetch when connected" }
    }
    private fun finishFile(p: Payload) {
        val meta = fileMeta.remove(p.id); val f = p.asFile() ?: return
        val dir = File(app.getExternalFilesDir(null), "Network").apply { mkdirs() }
        val dst = File(dir, "${p.id % 10000}_${meta?.optString("name") ?: "file"}")
        try {
            val ins = f.asUri()?.let { app.contentResolver.openInputStream(it) } ?: f.asJavaFile()!!.inputStream()
            ins.use { i -> dst.outputStream().use { i.copyTo(it) } }
        } catch (_: Exception) { return }
        if (meta?.getString("k") == "hf") {
            incoming.add(JSONObject().put("id", UUID.randomUUID().toString()).put("from", meta.optString("byName")).put("entries", JSONArray(dst.readText())))
            notify("History received", "${meta.optString("byName")} shared their history with you")
        } else {
            received.add(JSONObject().put("name", dst.name).put("path", dst.absolutePath).put("from", meta?.optString("byName") ?: "").put("g", meta?.optString("g") ?: ""))
            log("Received file \"${dst.name.substringAfter('_')}\""); notify("File received", dst.name.substringAfter('_'))
        }
        touch()
    }

    // ---------- history ----------
    fun log(text: String) { val id = UUID.randomUUID().toString(); history[id] = JSONObject().put("id", id).put("t", System.currentTimeMillis()).put("text", text); ver++ }
    fun sortedHistory() = history.values.sortedBy { it.getLong("t") }
    fun historyJson() = JSONArray(sortedHistory()).toString(1)
    fun loadHistory(json: String) { history.clear(); JSONArray(json).objs().forEach { history[it.getString("id")] = it }; touch() }
    fun clearHistory() { history.clear(); touch() }
    fun shareHistory(to: String) {
        val ep = peerEp(to) ?: return
        val f = File(File(app.cacheDir, "out").apply { mkdirs() }, "x_history.json")
        f.writeText(JSONArray(sortedHistory()).toString())
        sendFile(listOf(ep), f, JSONObject().put("k", "hf").put("g", "")); log("Shared my history with ${peers[ep]?.substringAfter('|')}"); touch()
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
