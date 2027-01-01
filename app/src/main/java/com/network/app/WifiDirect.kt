package com.network.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat

/**
 * Wi-Fi only connections.
 *
 * 1. Same Wi-Fi network (router or hotspot): the Lan link does the work. Here we hold a multicast lock (otherwise many phones drop the
 *    broadcast "beacons" Lan uses to find people) and a Wi-Fi lock so the link isn't put to sleep with the screen off.
 * 2. No shared network, no Bluetooth: Wi-Fi Direct. Every phone advertises a small "_networkapp" service. Phones search for it with
 *    peer discovery running (many phones only answer service queries while they are discoverable themselves).
 *
 *    Connecting is automatic (Android 10+): an ordinary Wi-Fi Direct invitation makes Android ask the other person to accept, but
 *    joining a group by its name and password asks nobody. So one phone opens a group whose name and password follow from its Network
 *    id, and the others join it. Phones tell each other what they can do and whether they are hosting ([caps]) in the Bluetooth LE
 *    beacon and in the Wi-Fi Direct service record. The lowest id hosts; if it doesn't, another phone does after a while.
 *    The password only keeps unrelated devices out: anyone running Network can work it out, as with every other Network link.
 *
 *    Phones that can't do that (Android 9 and older, or an older Network) still get an invitation from the lower id.
 *    Once a group is up everyone has an address on it (192.168.49.x) and the normal Lan link connects them.
 */
@SuppressLint("MissingPermission")
object WifiDirect {
    private const val SERVICE = "_networkapp._tcp"
    private const val PREFIX = "Network-"
    private lateinit var app: Context
    private val h = Handler(Looper.getMainLooper())
    private var started = false
    private var mgr: WifiP2pManager? = null
    private var ch: WifiP2pManager.Channel? = null
    private var mlock: WifiManager.MulticastLock? = null
    private var wlock: WifiManager.WifiLock? = null
    @Volatile var enabled = true            // setting: Me → Wi-Fi Direct
    /** "off" | "ready" | "searching" | "connecting" | "connected" | "unavailable" */
    var state by mutableStateOf("off")
        private set
    class Device(val addr: String, val id: String, var name: String, var seen: Long)
    /** Phones running Network found over Wi-Fi Direct. */
    val devices = mutableStateListOf<Device>()
    var inGroup by mutableStateOf(false)
        private set
    private var advertised = false
    private var connectingTo: String? = null
    private val lastAsk = HashMap<String, Long>()
    private var groupSince = 0L

    // ---- automatic groups (main thread only) ----
    const val CAP_GROUP = 1                 // can host or join an automatic group right now
    const val CAP_HOSTING = 2               // has its group open: join it
    const val CAP_AWARE = 4                 // can link over Wi-Fi Aware, which is tried first
    const val CAP_AUTO = 8                  // knows automatic groups, even if it is busy in another group now
    private const val AUTO = "DIRECT-na-"
    private class Near(var first: Long) { var caps = 0; var seen = 0L; var fails = 0; var next = 0L }
    private val near = HashMap<String, Near>()                  // device id -> what it told us about itself
    private var hosting = false
    private var creating = false
    private var joining: String? = null
    private var member: String? = null                          // whose automatic group we are in
    private var hostNext = 0L
    private var hostFails = 0
    private var lastUseful = 0L                                 // last time the group carried a link
    private var prefix = ""                                     // address range of the current group
    private var advCaps = -1

    fun holdLocks(c: Context) {
        try {
            val wm = c.applicationContext.getSystemService(WifiManager::class.java) ?: return
            if (mlock == null) mlock = wm.createMulticastLock("network-beacons").apply { setReferenceCounted(false); acquire() }
            @Suppress("DEPRECATION")
            if (wlock == null) wlock = wm.createWifiLock(if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF, "network-link")
                .apply { setReferenceCounted(false); acquire() }
        } catch (e: Exception) { NLog.add("Wi-Fi: couldn't hold locks: ${e.message}") }
    }

    fun permitted(c: Context): Boolean {
        val p = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION
        return ContextCompat.checkSelfPermission(c, p) == PackageManager.PERMISSION_GRANTED
    }

    private fun ok(then: () -> Unit = {}, fail: (Int) -> Unit = {}) = object : WifiP2pManager.ActionListener {
        override fun onSuccess() = then()
        override fun onFailure(r: Int) = fail(r)
    }

    fun start(c: Context) {
        if (started) return
        app = c.applicationContext
        if (!permitted(app) || Hotspot.on) return               // Net calls this again when the hotspot goes off
        val m = app.getSystemService(WifiP2pManager::class.java) ?: run { state = "unavailable"; return }
        started = true; mgr = m
        openChannel()
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.action) {
                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> mgr?.requestConnectionInfo(ch) { info ->
                        val was = inGroup; inGroup = info?.groupFormed == true
                        if (inGroup) prefix = info.groupOwnerAddress?.hostAddress?.let { it.substringBeforeLast('.') + "." } ?: ""
                        if (inGroup && !was) {
                            lastUseful = System.currentTimeMillis()
                            if (!info.isGroupOwner) { member = joining; joining = null }
                        }
                        if (!inGroup && was) { hosting = false; member = null; prefix = "" }
                        if (inGroup != was) announce()
                        if (inGroup && !was) { groupSince = System.currentTimeMillis(); connectingTo = null; state = "connected"; NLog.add("Wi-Fi Direct: connected (${if (info.isGroupOwner) "owner" else "member"})") }
                        if (!inGroup && was) { state = if (enabled) "ready" else "off"; NLog.add("Wi-Fi Direct: group closed") }
                        // members can always reach the owner: dial it straight away instead of waiting for a beacon or scan
                        if (inGroup && !info.isGroupOwner && !HighSpeed.busy) info.groupOwnerAddress?.hostAddress?.let { ip ->
                            if (!was) for (ms in listOf(1200L, 3000L, 6000L, 12_000L)) h.postDelayed({ if (inGroup && !groupLinked()) Lan.connectTo(ip) }, ms)
                        }
                        Net.ver++
                    }
                    WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                        val on = i.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                        advertised = false; creating = false; joining = null
                        if (!on) { state = "off"; devices.clear(); hosting = false; announce() } else if (enabled) { state = "ready"; h.postDelayed({ safeTick() }, 1500) }
                    }
                }
            }
        }
        val f = IntentFilter().apply { addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION); addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION) }
        try { ContextCompat.registerReceiver(app, rx, f, ContextCompat.RECEIVER_NOT_EXPORTED) } catch (_: Exception) {}
        clearLeftovers()
        state = if (enabled) "ready" else "off"
        h.postDelayed(loop, 4_000)
        h.postDelayed(autoLoop, 6_000)
        announce()
    }

    /** A channel plus its listeners. Android can drop the channel at any time: then we open a new one and listen again. */
    private fun openChannel() {
        val m = mgr ?: return
        if (Hotspot.on) { h.postDelayed({ if (ch == null) openChannel() }, 15_000); return }
        ch = m.initialize(app, Looper.getMainLooper()) { ch = null; advertised = false; h.postDelayed({ openChannel() }, 3000) }
        val c = ch ?: return
        m.setDnsSdResponseListeners(c,
            { instance, type, dev -> if (type.startsWith(SERVICE) && instance.startsWith(PREFIX)) found(dev.deviceAddress, instance.removePrefix(PREFIX), null, dev.deviceName) },
            { _, rec, dev -> rec?.get("id")?.let { id -> rec["c"]?.toIntOrNull()?.let { heard(id, it) }; found(dev.deviceAddress, id, rec["name"], dev.deviceName) } })
    }

    /** Groups our own fast transfers left behind block new connections: remove them. Anything else (printers, casting) is left alone. */
    private fun clearLeftovers() = Radio.direct(app, { removeLeftovers() })
    private fun removeLeftovers() {
        val m = mgr ?: return; val c = ch ?: return
        try { m.requestGroupInfo(c) { g -> if (g != null && (g.networkName.startsWith("DIRECT-nw-") || g.networkName.startsWith(AUTO)) && !HighSpeed.busy && !hosting) m.removeGroup(c, ok()) } } catch (_: Exception) {}
    }

    private fun found(addr: String, id: String, name: String?, devName: String?) {
        if (id == Net.myId || id.isEmpty()) return
        val now = System.currentTimeMillis()
        val d = devices.firstOrNull { it.addr == addr }
        if (d == null) { devices.add(Device(addr, id, name ?: devName ?: "Phone", now)); NLog.add("Wi-Fi Direct: found ${name ?: id}") }
        else { d.seen = now; if (name != null) d.name = name }
        // the service name arrives just before the record that says what the phone can do: wait for it before sending an invitation
        h.postDelayed({ maybeConnect(addr, id) }, 4000)
    }

    // ------------------------------------------------------------ connecting by itself
    /** What this phone can do right now, for the beacon and the service record. */
    fun caps(): Int {
        if (!started || !enabled || !wifiOn(app) || Hotspot.on) return 0
        val group = Build.VERSION.SDK_INT >= 29 && mgr != null && (!inGroup || hosting)
        return (if (Build.VERSION.SDK_INT >= 29) CAP_AUTO else 0) or (if (group) CAP_GROUP else 0) or (if (group && hosting) CAP_HOSTING else 0) or (if (awareOn()) CAP_AWARE else 0)
    }
    private fun awareOn() = Aware.state == "ready" || Aware.state == "linked"
    /** Tell the others that something in [caps] changed. */
    private fun announce() { h.post { Ble.keep(); safeTick() } }
    private fun wifiLinked(id: String) = Lan.via("lan:$id") == "Wi-Fi"
    private fun groupLinked() = prefix.isNotEmpty() && Net.peers.keys.any { Lan.via(it) == "Wi-Fi" && Lan.ip(it).startsWith(prefix) }
    /** The group is open but nobody has joined yet. */
    fun waiting() = hosting && !groupLinked()
    private fun netName(id: String) = AUTO + id
    private fun netPass(id: String) = java.security.MessageDigest.getInstance("SHA-256").digest("network-auto|$id".toByteArray())
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }.take(16)

    /** A phone near us said what it can do (Bluetooth LE beacon or service record). */
    fun heard(id: String, caps: Int) {
        if (id.isEmpty() || id == Net.myId) return
        val now = System.currentTimeMillis()
        val n = near.getOrPut(id) { Near(now) }
        if (now - n.seen > 120_000) { n.first = now; n.fails = 0; n.next = 0 }
        n.caps = caps; n.seen = now
        if (started) auto()
    }

    private val autoLoop = object : Runnable { override fun run() { auto(); h.postDelayed(this, 10_000) } }
    private fun auto() {
        if (!enabled || !wifiOn(app) || Hotspot.on || System.currentTimeMillis() < searchNext) return
        Radio.direct(app, { try { decide() } catch (e: Exception) { NLog.add("Wi-Fi Direct: ${e.message}") } })
    }
    private var searchFails = 0
    private var searchNext = 0L
    private fun searchFailed() { searchFails++; searchNext = System.currentTimeMillis() + (15_000L shl minOf(searchFails, 5)) }

    private fun decide() {
        val m = mgr ?: return; val c = ch ?: return
        if (Build.VERSION.SDK_INT < 29 || !enabled || !wifiOn(app) || Hotspot.on || Lan.quiet || HighSpeed.busy) return
        val now = System.currentTimeMillis()
        near.forEach { (id, n) -> if (wifiLinked(id)) { n.first = now; n.fails = 0 } }
        if (inGroup) {
            if (!hosting && member == null) return                                      // not an automatic group: see tick()
            if (groupLinked()) { lastUseful = now; hostFails = 0; return }
            // two phones opened a group at the same time: the higher id gives way and joins the other one
            val other = hosting && near.any { (id, n) -> id < Net.myId && now - n.seen < 20_000 && now >= n.next && n.caps and CAP_HOSTING != 0 && !wifiLinked(id) }
            if (other || now - lastUseful > 75_000) {
                if (!other) { if (hosting) hostFailed() else member?.let { joinFailed(it) } }
                NLog.add("Wi-Fi Direct: closing our unused group"); m.removeGroup(c, ok())
            }
            return
        }
        // a replaced link would cut a file in half, so nothing changes while files are moving
        if (creating || joining != null || connectingTo != null || Net.moving()) return
        val want = near.filter { (id, n) ->
            val linked = Net.near(id)
            // give the easier ways a moment first: the same Wi-Fi network, then Wi-Fi Aware
            val grace = if (awareOn() && n.caps and CAP_AWARE != 0) 45_000L else if (linked) 15_000L else 6_000L
            now - n.seen < 90_000 && n.caps and CAP_GROUP != 0 && !wifiLinked(id) && now - n.first >= grace &&
                !(Aware.state == "linked" && linked)                                    // a group can end Wi-Fi Aware links to others
        }
        if (want.isEmpty()) return
        val host = want.filter { it.value.caps and CAP_HOSTING != 0 && now >= it.value.next }.keys.minOrNull()
        val first = want.keys.minOrNull()!!
        if (host != null) join(host)
        else if (now >= hostNext && (Net.myId < first || now - want.getValue(first).first > 35_000L + (0..10_000).random())) host()
    }

    private fun hostFailed() { hostFails++; hostNext = System.currentTimeMillis() + minOf(600_000L, 15_000L shl minOf(hostFails, 6)) + (0..10_000).random() }
    private fun joinFailed(id: String) { near[id]?.let { it.fails++; it.next = System.currentTimeMillis() + minOf(600_000L, 10_000L shl minOf(it.fails, 6)) } }

    /** Opens our group. Nobody has to accept anything: the others know its name and password from our id. */
    private fun host() {
        val m = mgr ?: return; val c = ch ?: return
        if (Build.VERSION.SDK_INT < 29) return
        creating = true
        val cfg = WifiP2pConfig.Builder().setNetworkName(netName(Net.myId)).setPassphrase(netPass(Net.myId))
            .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_AUTO).enablePersistentMode(false).build()
        val create: () -> Unit = {
            if (Lan.quiet || HighSpeed.busy || Hotspot.on || !creating) creating = false
            else m.createGroup(c, cfg, ok({
                creating = false; hosting = true; lastUseful = System.currentTimeMillis()
                NLog.add("Wi-Fi Direct: opened a group for phones nearby"); announce()
            }, { r -> creating = false; hostFailed(); NLog.add("Wi-Fi Direct: couldn't open a group ($r)") }))
        }
        m.requestGroupInfo(c) { g -> if (g != null) { creating = false; hostFailed() } else m.stopPeerDiscovery(c, ok(create) { create() }) }
    }

    /** Joins the group another phone opened, by name and password. */
    private fun join(id: String) {
        val m = mgr ?: return; val c = ch ?: return
        if (Build.VERSION.SDK_INT < 29) return
        joining = id; state = "connecting"
        NLog.add("Wi-Fi Direct: joining ${Net.friends[id] ?: id}")
        val cfg = WifiP2pConfig.Builder().setNetworkName(netName(id)).setPassphrase(netPass(id)).enablePersistentMode(false).build()
        val go = {
            if (joining == id) m.connect(c, cfg, ok({}, { r -> if (joining == id) { joining = null; state = "ready"; joinFailed(id); NLog.add("Wi-Fi Direct: join failed ($r)") } }))
        }
        m.stopPeerDiscovery(c, ok(go) { go() })
        val fails = near[id]?.fails
        h.postDelayed({
            if (joining == id && !inGroup && near[id]?.fails == fails) {
                m.cancelConnect(c, ok()); joining = null; state = "ready"; joinFailed(id); NLog.add("Wi-Fi Direct: couldn't join ${Net.friends[id] ?: id}, trying again later")
            }
        }, 35_000)
    }

    /** Fast transfers and web sharing need the Wi-Fi Direct radio for a group of their own: let go of an automatic one first. */
    fun release(then: () -> Unit) {
        val m = mgr; val c = ch
        if (m == null || c == null) { then(); return }
        creating = false
        if (joining != null) { joining = null; state = "ready"; m.cancelConnect(c, ok({ h.postDelayed(then, 500) }, { then() })); return }
        if (!hosting && member == null) { then(); return }
        m.removeGroup(c, ok({ h.postDelayed(then, 800) }, { then() }))
    }

    private val loop = object : Runnable { override fun run() {
        safeTick()
        h.postDelayed(this, if (Net.peers.isEmpty() && !inGroup) 15_000 else 90_000)
    } }
    private fun safeTick() {
        if (!enabled || !wifiOn(app) || Hotspot.on) { try { tick() } catch (_: Exception) {}; return }     // only updates the state
        if (System.currentTimeMillis() < searchNext) return
        Radio.direct(app, { try { tick() } catch (e: Exception) { NLog.add("Wi-Fi Direct: ${e.message}") } }, { state = "ready" })
    }

    private fun tick() {
        val m = mgr ?: return; val c = ch ?: return
        if (!enabled) { state = "off"; return }
        if (!wifiOn(app)) { state = "off"; return }
        if (Hotspot.on) return
        if (Lan.quiet || HighSpeed.busy) return
        val now = System.currentTimeMillis()
        devices.removeAll { now - it.seen > 180_000 }
        // a group that formed but never carried a link is useless (and blocks new ones): close it
        if (inGroup && !hosting && member == null && Net.peers.keys.none { it.startsWith("lan:") } && now - groupSince > 45_000) { m.removeGroup(c, ok()); return }
        // an invitation nobody answered
        if (connectingTo != null && now - (lastAsk[connectingTo!!] ?: 0L) > 40_000) { m.cancelConnect(c, ok()); connectingTo = null; state = "ready" }
        val mine = caps()
        if (!advertised || advCaps != mine) {
            advCaps = mine
            val rec = mapOf("id" to Net.myId, "name" to Net.myName.take(40), "c" to mine.toString())
            m.clearLocalServices(c, ok({
                m.addLocalService(c, WifiP2pDnsSdServiceInfo.newInstance(PREFIX + Net.myId, SERVICE, rec), ok({ advertised = true }, { NLog.add("Wi-Fi Direct: can't advertise ($it)") }))
            }))
        }
        if (inGroup || connectingTo != null || creating || joining != null) return
        val alone = Net.peers.isEmpty()
        // discoverable (and searching) all the time we are alone; while connected some other way, only now and then so others can still find us
        m.discoverPeers(c, ok({
            searchFails = 0
            if (!alone) return@ok
            m.clearServiceRequests(c, ok({
                m.addServiceRequest(c, WifiP2pDnsSdServiceRequest.newInstance(), ok({
                    m.discoverServices(c, ok({ state = "searching" }, { r -> NLog.add("Wi-Fi Direct: search failed ($r)") }))
                }))
            }))
        }, { r -> searchFailed(); NLog.add("Wi-Fi Direct: discovery failed ($r)") }))
    }

    /** Phones that can use an automatic group don't need an invitation, unless that keeps failing. */
    private fun automatic(id: String) = Build.VERSION.SDK_INT >= 29 && near[id]?.let { it.caps and CAP_AUTO != 0 && it.fails + hostFails < 3 } == true

    /** The lower id invites; the other side waits (Android may ask that person to accept). */
    private fun maybeConnect(addr: String, id: String) {
        if (!enabled || Hotspot.on || Lan.quiet || inGroup || creating || joining != null || Net.peers.isNotEmpty() || Net.myId > id || connectingTo != null) return
        if (automatic(id)) return
        val t = System.currentTimeMillis(); if (t < searchNext || t - (lastAsk[addr] ?: 0L) < 90_000) return
        Radio.direct(app, { if (!Lan.quiet && Net.peers.isEmpty()) connect(addr) })
    }

    /** Starts a connection to a found phone. Also used from the app when someone taps a device. */
    fun connect(addr: String) {
        val m = mgr ?: return; val c = ch ?: return
        if (inGroup || creating || joining != null || Hotspot.on) return
        val id = devices.firstOrNull { it.addr == addr }?.id
        if (id != null && automatic(id) && near[id]!!.caps and CAP_GROUP != 0) { if (near[id]!!.caps and CAP_HOSTING != 0) join(id) else host(); return }
        lastAsk[addr] = System.currentTimeMillis(); connectingTo = addr; state = "connecting"
        val cfg = WifiP2pConfig().apply { deviceAddress = addr; groupOwnerIntent = 0; wps.setup = WpsInfo.PBC }
        NLog.add("Wi-Fi Direct: connecting to ${devices.firstOrNull { it.addr == addr }?.name ?: addr}")
        // searching while connecting makes many phones fail the invitation
        m.stopPeerDiscovery(c, ok({ go(m, c, cfg) }, { go(m, c, cfg) }))
    }
    private fun go(m: WifiP2pManager, c: WifiP2pManager.Channel, cfg: WifiP2pConfig) =
        m.connect(c, cfg, ok({}, { r -> NLog.add("Wi-Fi Direct: connect failed ($r)"); connectingTo = null; state = "ready" }))

    /** The hotspot went on or off: with it on, nothing here asks Android for the Wi-Fi Direct radio (see [Hotspot]). */
    fun hotspot() {
        if (!started) return
        creating = false; joining = null; connectingTo = null; searchFails = 0; searchNext = 0
        if (Hotspot.on) devices.clear() else { advertised = false; hostNext = 0; hostFails = 0; if (enabled) state = "ready" }
        announce()
    }

    fun turn(on: Boolean) {
        enabled = on
        if (!on) {
            if (!Hotspot.on) try { mgr?.let { m -> ch?.let { c -> if (inGroup) m.removeGroup(c, ok()); m.clearLocalServices(c, ok()); m.stopPeerDiscovery(c, ok()) } } } catch (_: Exception) {}
            advertised = false; state = "off"; devices.clear(); connectingTo = null; joining = null; creating = false
        } else { state = "ready"; hostNext = 0; hostFails = 0; near.values.forEach { it.next = 0; it.fails = 0 } }
        if (started) announce()
    }
}
