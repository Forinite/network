package com.network.app

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.aware.*
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.NetworkInterface

/**
 * Wi-Fi Aware (Neighbor Awareness Networking): phones find each other and open a direct Wi-Fi link, with no router, no hotspot and
 * no "accept" prompt, and without leaving the Wi-Fi network they are on (Wi-Fi Direct often has to).
 *
 * Every phone publishes a "networkapp" service carrying its id and also subscribes to it. When the phone with the lower id finds
 * another one it sends a short hello, and both ask Android for a data path to each other (the lower id as initiator, the other as
 * responder, listening on the usual TCP port). Once it is up the initiator dials the other's address on it and the normal Lan link
 * runs over it, ranked as Wi-Fi, so it also takes over from a slower Bluetooth link to the same person.
 *
 * Needs Android 10+, a phone whose Wi-Fi chip supports it (most recent Pixels and Samsungs do, many cheaper phones don't), Wi-Fi on
 * (it doesn't have to be connected to anything) and, before Android 13, Location on.
 */
@SuppressLint("MissingPermission")
object Aware {
    private const val SERVICE = "networkapp"
    private const val PASS = "network-aware-link-1"        // encrypts the data path; both ends must use the same
    private const val HELLO = "hi|"

    private lateinit var app: Context
    private val h = Handler(Looper.getMainLooper())
    private var started = false
    private var session: WifiAwareSession? = null
    private var pub: PublishDiscoverySession? = null
    private var sub: SubscribeDiscoverySession? = null
    private var attaching = false
    /** "unsupported" | "off" (Wi-Fi off / not available right now) | "ready" | "linked" */
    @Volatile var state = "off"
        private set
    private class Path(val cb: ConnectivityManager.NetworkCallback, val since: Long, val initiator: Boolean) { @Volatile var network: Network? = null }
    private val paths = HashMap<String, Path>()                 // device id -> data path asked for (main thread only)
    private val asked = HashMap<String, Long>()
    private val found = HashMap<String, Long>()
    private var msgId = 1

    fun supported(c: Context) = Build.VERSION.SDK_INT >= 29 && c.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)
    private fun mgr() = app.getSystemService(WifiAwareManager::class.java)
    private fun cm() = app.getSystemService(ConnectivityManager::class.java)

    fun diag() = "Wi-Fi Aware: " + when (state) {
        "unsupported" -> "not supported on this phone"
        "off" -> "off (needs Wi-Fi on${if (Build.VERSION.SDK_INT < 33) " and Location on" else ""})"
        else -> "${if (pub != null) "visible" else "not visible"} · ${if (sub != null) "searching" else "not searching"} · found: ${found.size} · links: ${paths.values.count { it.network != null }}"
    }

    fun start(c: Context) {
        if (started) return
        app = c.applicationContext
        if (!supported(app)) { state = "unsupported"; return }
        if (!WifiDirect.permitted(app)) return                  // same permission as Wi-Fi Direct (Nearby devices / Location)
        started = true
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { if (mgr()?.isAvailable == true) attach() else lost() }
        }
        try { ContextCompat.registerReceiver(app, rx, IntentFilter(WifiAwareManager.ACTION_WIFI_AWARE_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED) } catch (_: Exception) {}
        attach()
        h.postDelayed(watch, 60_000)
    }

    private fun attach() {
        if (Build.VERSION.SDK_INT < 29) return
        val m = mgr() ?: run { state = "unsupported"; return }
        if (session != null || attaching) return
        if (!m.isAvailable) { state = "off"; return }
        attaching = true
        m.attach(object : AttachCallback() {
            override fun onAttached(s: WifiAwareSession) { attaching = false; session = s; state = "ready"; NLog.add("Wi-Fi Aware: on"); discover(s) }
            override fun onAttachFailed() { attaching = false; NLog.add("Wi-Fi Aware: couldn't start (Wi-Fi busy?), trying again soon") }
        }, h)
    }

    /** Wi-Fi went off, or Android stopped Aware (a hotspot or Wi-Fi Direct group can take the chip). */
    private fun lost() {
        if (session != null) NLog.add("Wi-Fi Aware: off")
        try { pub?.close() } catch (_: Exception) {}; try { sub?.close() } catch (_: Exception) {}; try { session?.close() } catch (_: Exception) {}
        pub = null; sub = null; session = null; attaching = false; found.clear()
        paths.keys.toList().forEach { release(it) }
        state = if (::app.isInitialized && supported(app)) "off" else "unsupported"
    }

    @RequiresApi(29)
    private fun discover(s: WifiAwareSession) {
        val info = Net.myId.toByteArray()
        s.publish(PublishConfig.Builder().setServiceName(SERVICE).setServiceSpecificInfo(info).build(), object : DiscoverySessionCallback() {
            override fun onPublishStarted(p: PublishDiscoverySession) { pub = p }
            override fun onSessionTerminated() { pub = null; NLog.add("Wi-Fi Aware: stopped being visible") }
            override fun onMessageReceived(peer: PeerHandle, msg: ByteArray) {
                val t = String(msg); if (!t.startsWith(HELLO)) return
                val rid = t.removePrefix(HELLO); if (rid == Net.myId || rid.isEmpty()) return
                found[rid] = System.currentTimeMillis()
                val p = pub ?: return
                NLog.add("Wi-Fi Aware: ${who(rid)} wants a direct link")
                request(rid, WifiAwareNetworkSpecifier.Builder(p, peer).setPskPassphrase(PASS).setPort(Lan.TCP).build(), false)
            }
        }, h)
        s.subscribe(SubscribeConfig.Builder().setServiceName(SERVICE).build(), object : DiscoverySessionCallback() {
            override fun onSubscribeStarted(p: SubscribeDiscoverySession) { sub = p; NLog.add("Wi-Fi Aware: searching") }
            override fun onSessionTerminated() { sub = null }
            override fun onServiceDiscovered(peer: PeerHandle, ssi: ByteArray?, filter: List<ByteArray>?) {
                val rid = ssi?.let { String(it) } ?: return
                if (rid == Net.myId || rid.isEmpty()) return
                if (found.put(rid, System.currentTimeMillis()) == null) NLog.add("Wi-Fi Aware: found ${who(rid)}")
                maybeLink(peer, rid)
            }
        }, h)
    }

    /** The lower id starts the link; the other waits for its hello. Skipped when there is already a Wi-Fi link to that phone. */
    @RequiresApi(29)
    private fun maybeLink(peer: PeerHandle, rid: String) {
        val s = sub ?: return
        if (Net.myId > rid || Lan.quiet || HighSpeed.busy) return
        if (Lan.via("lan:$rid") == "Wi-Fi" || paths.containsKey(rid)) return
        val now = System.currentTimeMillis(); if (now - (asked[rid] ?: 0L) < 30_000) return
        asked[rid] = now
        NLog.add("Wi-Fi Aware: linking with ${who(rid)}")
        s.sendMessage(peer, msgId++, (HELLO + Net.myId).toByteArray())
        request(rid, WifiAwareNetworkSpecifier.Builder(s, peer).setPskPassphrase(PASS).build(), true)
    }

    @RequiresApi(29)
    private fun request(rid: String, spec: WifiAwareNetworkSpecifier, initiator: Boolean) {
        release(rid)
        val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE).setNetworkSpecifier(spec).build()
        lateinit var path: Path
        val cb = object : ConnectivityManager.NetworkCallback() {
            private var dialed = false
            override fun onAvailable(n: Network) { path.network = n; h.post { state = "linked"; Net.ver++ } }
            override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) {
                if (!initiator || dialed) return
                val info = caps.transportInfo as? WifiAwareNetworkInfo ?: return
                var ip = info.peerIpv6Addr ?: return
                if (ip.scopeId == 0) cm()?.getLinkProperties(n)?.interfaceName?.let { nm ->      // a link-local address needs its interface
                    try { ip = Inet6Address.getByAddress(null, ip.address, NetworkInterface.getByName(nm)) } catch (_: Exception) {}
                }
                dialed = true
                val port = if (info.port > 0) info.port else Lan.TCP
                NLog.add("Wi-Fi Aware: direct link up, connecting")
                Lan.connectOn({ n.bindSocket(it) }, InetSocketAddress(ip, port))
            }
            override fun onLost(n: Network) { h.post { if (paths[rid]?.cb === this) { NLog.add("Wi-Fi Aware: link to ${who(rid)} ended"); release(rid) } } }
            override fun onUnavailable() { h.post { if (paths[rid]?.cb === this) { NLog.add("Wi-Fi Aware: couldn't open a link to ${who(rid)}"); paths.remove(rid); refreshState() } } }
        }
        path = Path(cb, System.currentTimeMillis(), initiator)
        paths[rid] = path
        try { cm()?.requestNetwork(req, cb, h, 30_000) } catch (e: Exception) { paths.remove(rid); NLog.add("Wi-Fi Aware: ${e.message}") }
    }

    private fun release(rid: String) {
        val p = paths.remove(rid) ?: return
        try { cm()?.unregisterNetworkCallback(p.cb) } catch (_: Exception) {}
        refreshState()
    }
    private fun refreshState() { if (session != null) state = if (paths.values.any { it.network != null }) "linked" else "ready"; Net.ver++ }

    /** Every minute: drop data paths that never carried a link (or whose link closed), and try Aware again if it failed to start. */
    private val watch = object : Runnable { override fun run() {
        try {
            val now = System.currentTimeMillis()
            paths.entries.filter { now - it.value.since > 60_000 && !Lan.linked(it.key) }.map { it.key }.forEach { release(it) }
            found.entries.removeAll { now - it.value > 10 * 60_000 }
            if (session == null) attach()
        } catch (_: Exception) {}
        h.postDelayed(this, 60_000)
    } }

    private fun who(id: String) = Net.friends[id] ?: Net.peers.values.firstOrNull { it.startsWith("$id|") }?.substringAfter('|') ?: id
}
