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
 *    peer discovery running (many phones only answer service queries while they are discoverable themselves). The phone with the lower
 *    id invites the other; once the group is up both have addresses on it (192.168.49.x) and the normal Lan link connects them.
 *    Found phones are also listed in the app so a connection can be started by hand.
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
        if (!permitted(app)) return
        val m = app.getSystemService(WifiP2pManager::class.java) ?: run { state = "unavailable"; return }
        started = true; mgr = m
        openChannel()
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.action) {
                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> mgr?.requestConnectionInfo(ch) { info ->
                        val was = inGroup; inGroup = info?.groupFormed == true
                        if (inGroup && !was) { groupSince = System.currentTimeMillis(); connectingTo = null; state = "connected"; NLog.add("Wi-Fi Direct: connected (${if (info.isGroupOwner) "owner" else "member"})") }
                        if (!inGroup && was) { state = if (enabled) "ready" else "off"; NLog.add("Wi-Fi Direct: group closed") }
                        // members can always reach the owner: dial it straight away instead of waiting for a beacon or scan
                        if (inGroup && !info.isGroupOwner && !HighSpeed.busy) info.groupOwnerAddress?.hostAddress?.let { ip ->
                            h.postDelayed({ Lan.connectTo(ip) }, 1200); h.postDelayed({ if (inGroup && Net.peers.isEmpty()) Lan.connectTo(ip) }, 5000)
                        }
                        Net.ver++
                    }
                    WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                        val on = i.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                        advertised = false
                        if (!on) { state = "off"; devices.clear() } else if (enabled) { state = "ready"; h.postDelayed({ safeTick() }, 1500) }
                    }
                }
            }
        }
        val f = IntentFilter().apply { addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION); addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION) }
        try { ContextCompat.registerReceiver(app, rx, f, ContextCompat.RECEIVER_NOT_EXPORTED) } catch (_: Exception) {}
        clearLeftovers()
        state = if (enabled) "ready" else "off"
        h.postDelayed(loop, 4_000)
    }

    /** A channel plus its listeners. Android can drop the channel at any time: then we open a new one and listen again. */
    private fun openChannel() {
        val m = mgr ?: return
        ch = m.initialize(app, Looper.getMainLooper()) { ch = null; advertised = false; h.postDelayed({ openChannel() }, 3000) }
        val c = ch ?: return
        m.setDnsSdResponseListeners(c,
            { instance, type, dev -> if (type.startsWith(SERVICE) && instance.startsWith(PREFIX)) found(dev.deviceAddress, instance.removePrefix(PREFIX), null, dev.deviceName) },
            { _, rec, dev -> rec?.get("id")?.let { found(dev.deviceAddress, it, rec["name"], dev.deviceName) } })
    }

    /** Groups our own fast transfers left behind block new connections: remove them. Anything else (printers, casting) is left alone. */
    private fun clearLeftovers() {
        val m = mgr ?: return; val c = ch ?: return
        try { m.requestGroupInfo(c) { g -> if (g != null && g.networkName.startsWith("DIRECT-nw-") && !HighSpeed.busy) m.removeGroup(c, ok()) } } catch (_: Exception) {}
    }

    private fun found(addr: String, id: String, name: String?, devName: String?) {
        if (id == Net.myId || id.isEmpty()) return
        val now = System.currentTimeMillis()
        val d = devices.firstOrNull { it.addr == addr }
        if (d == null) { devices.add(Device(addr, id, name ?: devName ?: "Phone", now)); NLog.add("Wi-Fi Direct: found ${name ?: id}") }
        else { d.seen = now; if (name != null) d.name = name }
        maybeConnect(addr, id)
    }

    private val loop = object : Runnable { override fun run() {
        safeTick()
        h.postDelayed(this, if (Net.peers.isEmpty() && !inGroup) 15_000 else 90_000)
    } }
    private fun safeTick() { try { tick() } catch (e: Exception) { NLog.add("Wi-Fi Direct: ${e.message}") } }

    private fun tick() {
        val m = mgr ?: return; val c = ch ?: return
        if (!enabled) { state = "off"; return }
        if (!wifiOn(app)) { state = "off"; return }
        if (Lan.quiet || HighSpeed.busy) return
        val now = System.currentTimeMillis()
        devices.removeAll { now - it.seen > 180_000 }
        // a group that formed but never carried a link is useless (and blocks new ones): close it
        if (inGroup && Net.peers.keys.none { it.startsWith("lan:") } && now - groupSince > 45_000) { m.removeGroup(c, ok()); return }
        // an invitation nobody answered
        if (connectingTo != null && now - (lastAsk[connectingTo!!] ?: 0L) > 40_000) { m.cancelConnect(c, ok()); connectingTo = null; state = "ready" }
        if (!advertised) {
            val rec = mapOf("id" to Net.myId, "name" to Net.myName.take(40))
            m.clearLocalServices(c, ok({
                m.addLocalService(c, WifiP2pDnsSdServiceInfo.newInstance(PREFIX + Net.myId, SERVICE, rec), ok({ advertised = true }, { NLog.add("Wi-Fi Direct: can't advertise ($it)") }))
            }))
        }
        if (inGroup || connectingTo != null) return
        val alone = Net.peers.isEmpty()
        // discoverable (and searching) all the time we are alone; while connected some other way, only now and then so others can still find us
        m.discoverPeers(c, ok({
            if (!alone) return@ok
            m.clearServiceRequests(c, ok({
                m.addServiceRequest(c, WifiP2pDnsSdServiceRequest.newInstance(), ok({
                    m.discoverServices(c, ok({ state = "searching" }, { r -> NLog.add("Wi-Fi Direct: search failed ($r)") }))
                }))
            }))
        }, { r -> NLog.add("Wi-Fi Direct: discovery failed ($r)") }))
    }

    /** The lower id invites; the other side waits (Android may ask that person to accept). */
    private fun maybeConnect(addr: String, id: String) {
        if (!enabled || Lan.quiet || inGroup || Net.peers.isNotEmpty() || Net.myId > id || connectingTo != null) return
        val t = System.currentTimeMillis(); if (t - (lastAsk[addr] ?: 0L) < 90_000) return
        connect(addr)
    }

    /** Starts a connection to a found phone. Also used from the app when someone taps a device. */
    fun connect(addr: String) {
        val m = mgr ?: return; val c = ch ?: return
        if (inGroup) return
        lastAsk[addr] = System.currentTimeMillis(); connectingTo = addr; state = "connecting"
        val cfg = WifiP2pConfig().apply { deviceAddress = addr; groupOwnerIntent = 0; wps.setup = WpsInfo.PBC }
        NLog.add("Wi-Fi Direct: connecting to ${devices.firstOrNull { it.addr == addr }?.name ?: addr}")
        // searching while connecting makes many phones fail the invitation
        m.stopPeerDiscovery(c, ok({ go(m, c, cfg) }, { go(m, c, cfg) }))
    }
    private fun go(m: WifiP2pManager, c: WifiP2pManager.Channel, cfg: WifiP2pConfig) =
        m.connect(c, cfg, ok({}, { r -> NLog.add("Wi-Fi Direct: connect failed ($r)"); connectingTo = null; state = "ready" }))

    fun turn(on: Boolean) {
        enabled = on
        if (!on) {
            try { mgr?.let { m -> ch?.let { c -> if (inGroup) m.removeGroup(c, ok()); m.clearLocalServices(c, ok()); m.stopPeerDiscovery(c, ok()) } } } catch (_: Exception) {}
            advertised = false; state = "off"; devices.clear(); connectingTo = null
        } else { state = "ready"; h.post { safeTick() } }
    }
}
