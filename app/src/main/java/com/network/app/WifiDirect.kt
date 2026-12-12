package com.network.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

/**
 * Wi-Fi only connections.
 *
 * 1. Same Wi-Fi network (router or hotspot): the Lan link does the work. Here we hold a multicast lock (otherwise many phones drop the
 *    broadcast "beacons" Lan uses to find people) and a Wi-Fi lock so the link isn't put to sleep with the screen off.
 * 2. No shared network at all, Bluetooth off: Wi-Fi Direct. Every phone advertises a small "_networkapp" service over Wi-Fi Direct.
 *    When nothing else is connected, phones look for it; the one with the lower id asks to join the other. Once the Wi-Fi Direct group
 *    is up both phones have addresses on it (192.168.49.x) and the normal Lan link finds and connects them, so everything works as on a
 *    router. Android may ask the other person to accept the first connection.
 */
@SuppressLint("MissingPermission")
object WifiDirect {
    private const val SERVICE = "_networkapp._tcp"
    private lateinit var app: Context
    private val h = Handler(Looper.getMainLooper())
    private var started = false
    private var mgr: WifiP2pManager? = null
    private var ch: WifiP2pManager.Channel? = null
    private var mlock: WifiManager.MulticastLock? = null
    private var wlock: WifiManager.WifiLock? = null
    @Volatile var enabled = true            // setting: Me → "Wi-Fi Direct when there's no network"
    @Volatile var state = "off"
    @Volatile var found = 0
    private var inGroup = false
    private var advertised = false
    private var lastAsk = HashMap<String, Long>()
    private val names = HashMap<String, String>()      // device address -> "id|name" from the service record

    fun diag() = "Wi-Fi Direct: $state" + (if (found > 0) " · found $found" else "") + if (inGroup) " · connected" else ""

    /** Locks for the plain Wi-Fi link. Needs no runtime permission. */
    fun holdLocks(c: Context) {
        try {
            val wm = c.applicationContext.getSystemService(WifiManager::class.java) ?: return
            if (mlock == null) mlock = wm.createMulticastLock("network-beacons").apply { setReferenceCounted(false); acquire() }
            @Suppress("DEPRECATION")
            if (wlock == null) wlock = wm.createWifiLock(if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF, "network-link")
                .apply { setReferenceCounted(false); acquire() }
            NLog.add("Wi-Fi: multicast and Wi-Fi locks held")
        } catch (e: Exception) { NLog.add("Wi-Fi: couldn't hold locks: ${e.message}") }
    }

    fun permitted(c: Context): Boolean {
        val p = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION
        return ContextCompat.checkSelfPermission(c, p) == PackageManager.PERMISSION_GRANTED
    }

    fun start(c: Context) {
        if (started) return
        app = c.applicationContext
        if (!permitted(app)) { state = "needs the nearby-devices permission"; return }
        val m = app.getSystemService(WifiP2pManager::class.java) ?: run { state = "not supported on this phone"; return }
        started = true; mgr = m
        ch = m.initialize(app, Looper.getMainLooper()) { state = "channel lost"; ch = null; advertised = false; h.postDelayed({ ch = mgr?.initialize(app, Looper.getMainLooper(), null) }, 5000) }
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.action == WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION) {
                    mgr?.requestConnectionInfo(ch) { info ->
                        val was = inGroup; inGroup = info?.groupFormed == true
                        if (inGroup != was) NLog.add(if (inGroup) "Wi-Fi Direct: connected (${if (info.isGroupOwner) "group owner" else "member"}, owner ${info.groupOwnerAddress?.hostAddress})" else "Wi-Fi Direct: group closed")
                        // members can always reach the owner: dial it straight away instead of waiting for a beacon or scan
                        if (inGroup && !info.isGroupOwner && !HighSpeed.busy) info.groupOwnerAddress?.hostAddress?.let { ip -> h.postDelayed({ Lan.connectTo(ip) }, 1500) }
                    }
                } else if (i.action == WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION) {
                    val on = i.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                    if (!on) { advertised = false; state = "Wi-Fi off" }
                }
            }
        }
        val f = IntentFilter().apply { addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION); addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION) }
        try { ContextCompat.registerReceiver(app, rx, f, ContextCompat.RECEIVER_NOT_EXPORTED) } catch (_: Exception) {}
        m.setDnsSdResponseListeners(ch, { _, _, _ -> }) { _, rec, dev ->
            val id = rec?.get("id") ?: return@setDnsSdResponseListeners
            if (id == Net.myId) return@setDnsSdResponseListeners
            if (names.put(dev.deviceAddress, "$id|${rec["name"] ?: "?"}") == null) { found++; NLog.add("Wi-Fi Direct: found ${rec["name"]}") }
            maybeConnect(dev.deviceAddress, id)
        }
        state = "ready"
        h.postDelayed(loop, 15_000)
    }

    private val loop = object : Runnable { override fun run() {
        try { tick() } catch (e: Exception) { state = "error: ${e.message}" }
        h.postDelayed(this, if (Net.peers.isEmpty()) 30_000 else 120_000)
    } }

    private fun tick() {
        val m = mgr ?: return; val c = ch ?: return
        if (!enabled) { state = "off in settings"; return }
        if (Lan.quiet) return
        if (!advertised) {
            val rec = mapOf("id" to Net.myId, "name" to Net.myName.take(40))
            m.clearLocalServices(c, null)
            m.addLocalService(c, WifiP2pDnsSdServiceInfo.newInstance("Network-" + Net.myId, SERVICE, rec), object : WifiP2pManager.ActionListener {
                override fun onSuccess() { advertised = true; state = "advertising" }
                override fun onFailure(r: Int) { state = "can't advertise (code $r)" }
            })
        }
        if (Net.peers.isNotEmpty() || inGroup) return          // already connected some other way: don't disturb
        m.clearServiceRequests(c, null)
        m.addServiceRequest(c, WifiP2pDnsSdServiceRequest.newInstance(), null)
        m.discoverServices(c, object : WifiP2pManager.ActionListener {
            override fun onSuccess() { state = "searching" }
            override fun onFailure(r: Int) { state = "search failed (code $r)"; NLog.add("Wi-Fi Direct: search failed, code $r") }
        })
    }

    /** The lower id invites; the other side waits (Android may ask that person to accept). */
    private fun maybeConnect(addr: String, id: String) {
        if (!enabled || Lan.quiet || inGroup || Net.peers.isNotEmpty() || Net.myId > id) return
        val t = System.currentTimeMillis(); if (t - (lastAsk[addr] ?: 0L) < 60_000) return; lastAsk[addr] = t
        val cfg = WifiP2pConfig().apply { deviceAddress = addr; groupOwnerIntent = 0 }
        NLog.add("Wi-Fi Direct: connecting to ${names[addr]?.substringAfter('|') ?: addr}")
        mgr?.connect(ch, cfg, object : WifiP2pManager.ActionListener {
            override fun onSuccess() { state = "connecting" }
            override fun onFailure(r: Int) { NLog.add("Wi-Fi Direct: connect failed, code $r") }
        })
    }

    fun turn(on: Boolean) {
        enabled = on
        if (!on) { try { mgr?.removeGroup(ch, null); mgr?.clearLocalServices(ch, null) } catch (_: Exception) {}; advertised = false; state = "off in settings" }
    }
}
