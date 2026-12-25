package com.network.app

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Bluetooth (classic RFCOMM) link, so devices that are NOT on the same Wi-Fi can still find each other.
 * It speaks the same framed protocol as the Wi-Fi link (see Lan.attach), so groups, chat, files and audio rooms all work over it.
 * This is also the only way the PC app can be reached without a shared network, because Google's Nearby Connections (used between
 * phones) can't be used from a PC.
 *
 * Finding people: paired devices are tried first; every so often a short Bluetooth scan also looks for unpaired ones.
 * An unpaired device is only visible to a scan while it is "discoverable" (Me tab -> Bluetooth visibility).
 */
@SuppressLint("MissingPermission")
object Bt {
    /** Same value on the PC app. */
    val SERVICE: UUID = UUID.fromString("8f1d4c2a-5b3e-4a67-9c10-7e2b4d8a1f33")
    private const val NAME = "Network"

    @Volatile var listening = false
    @Volatile var lastError = ""
    @Volatile var tries = 0
    @Volatile var found = 0
    @Volatile private var started = false
    private lateinit var app: Context
    private val active = ConcurrentHashMap.newKeySet<String>()            // addresses with a live link
    private val nextTry = ConcurrentHashMap<String, Long>()               // address -> earliest time to dial again
    private val seen = ConcurrentHashMap<String, Long>()                  // addresses heard in a scan -> time
    private val fails = ConcurrentHashMap<String, Int>()

    /** Everything Bluetooth has heard around us (phones, PCs, headphones, watches, tags...), whether or not it runs Network. */
    class Sight(val addr: String, var name: String, var kind: String, var rssi: Int, var first: Long, var last: Long, var count: Int, var ble: Boolean)
    private val sights = ConcurrentHashMap<String, Sight>()
    private var loggedThisMinute = 0
    private var minuteStart = 0L

    private fun kindOf(major: Int?): String = when (major) {
        BluetoothClass.Device.Major.PHONE -> "phone"
        BluetoothClass.Device.Major.COMPUTER -> "computer"
        BluetoothClass.Device.Major.AUDIO_VIDEO -> "audio"
        BluetoothClass.Device.Major.PERIPHERAL -> "input device"
        BluetoothClass.Device.Major.WEARABLE -> "wearable"
        BluetoothClass.Device.Major.HEALTH -> "health"
        BluetoothClass.Device.Major.IMAGING -> "printer/camera"
        BluetoothClass.Device.Major.TOY -> "toy"
        BluetoothClass.Device.Major.NETWORKING -> "network"
        null -> "unknown"
        else -> "other"
    }

    /** Remember a device that was heard; log it the first time (at most 25 new ones a minute so the log stays readable). */
    private fun sighted(addr: String, name: String?, major: Int?, rssi: Int, ble: Boolean) {
        val now = System.currentTimeMillis()
        val old = sights[addr]
        if (old == null) {
            val sg = Sight(addr, name ?: "", if (ble && major == null) "BLE device" else kindOf(major), rssi, now, now, 1, ble)
            sights[addr] = sg; found = sights.size
            if (now - minuteStart > 60_000) { minuteStart = now; loggedThisMinute = 0 }
            if (loggedThisMinute++ < 25) NLog.add("Bluetooth saw: ${if (sg.name.isNotEmpty()) sg.name else "(no name)"} [$addr] ${sg.kind}${if (rssi > -200) ", $rssi dBm" else ""}${if (ble) " (BLE)" else ""}")
        } else {
            old.last = now; old.count++; if (rssi > -200) old.rssi = rssi
            if (!name.isNullOrEmpty() && old.name.isEmpty()) { old.name = name; old.kind = if (major != null) kindOf(major) else old.kind }
            if (!ble) old.ble = false
        }
    }

    /** Devices heard in the last 5 minutes, strongest first, for the connection log. */
    fun nearbyText(): String {
        val now = System.currentTimeMillis()
        val l = sights.values.filter { now - it.last < 5 * 60_000 }.sortedByDescending { it.rssi }
        if (l.isEmpty()) return "Bluetooth nearby: nothing heard yet (needs the scan to run; screen on helps)"
        val sb = StringBuilder("Bluetooth nearby: ${l.size} device${if (l.size == 1) "" else "s"} heard in the last 5 min")
        l.take(12).forEach { sb.append("\n  • ").append(if (it.name.isNotEmpty()) it.name else "(no name)").append(" [").append(it.addr).append("] ").append(it.kind)
            if (it.rssi > -200) sb.append(", ").append(it.rssi).append(" dBm"); sb.append(", ").append((now - it.last) / 1000).append(" s ago") }
        if (l.size > 12) sb.append("\n  … and ${l.size - 12} more")
        return sb.toString()
    }

    @Volatile var paired = 0
    @Volatile var lastDial = ""

    // ---- devices known to run Network (a PC that told us its address, a QR code, an earlier link): dialled first, no pairing needed ----
    private val known: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private fun prefs() = app.getSharedPreferences("bt", 0)
    /** Remember a Bluetooth address ("5C:5F:67:A5:8E:5C") that runs Network, and look for it soon. */
    fun remember(addr: String) {
        val a = addr.trim().uppercase()
        if (!started || !BluetoothAdapter.checkBluetoothAddress(a)) return
        if (known.add(a)) prefs().edit().putStringSet("known", HashSet(known)).apply()
        nextTry.remove(a); fails.remove(a); synchronized(wake) { wake.notifyAll() }
    }
    fun diag() = "Bluetooth link ${if (listening) "ready" else "NOT listening"} · paired: $paired · scans found: $found · tries: $tries" +
        (if (lastError.isNotEmpty()) " · $lastError" else "") + (if (lastDial.isNotEmpty()) "\nLast try: $lastDial" else "") +
        (if (paired == 0 && found == 0) "\nTip: pair this phone with the other device once in the system Bluetooth settings. Paired devices are tried first and need no scan." else "")

    /** Forget the "try again later" delays (the app came to the screen, or something changed) and look again soon. */
    fun kick() { nextTry.clear(); fails.clear(); synchronized(wake) { wake.notifyAll() } }
    private val wake = Object()

    private fun adapter(): BluetoothAdapter? = try { app.getSystemService(BluetoothManager::class.java)?.adapter } catch (_: Exception) { null }
    private fun on() = try { adapter()?.isEnabled == true } catch (_: SecurityException) { false }
    private fun allowed(): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 31) return true
        val ok = listOf(android.Manifest.permission.BLUETOOTH_CONNECT, android.Manifest.permission.BLUETOOTH_SCAN).all { app.checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED }
        if (!ok) lastError = "Bluetooth permission (Nearby devices) not granted"
        return ok
    }
    private fun bg(f: () -> Unit) = Thread { try { f() } catch (_: Throwable) {} }.apply { isDaemon = true }.start()

    /** Call after Lan.start(). Safe to call more than once. */
    fun start(c: Context) {
        if (started) return; started = true; app = c.applicationContext
        try { prefs().getStringSet("known", null)?.let { known.addAll(it) } } catch (_: Exception) {}
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.action == BluetoothDevice.ACTION_FOUND) {
                    val d = (if (android.os.Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                             else @Suppress("DEPRECATION") i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)) ?: return
                    val rssi = i.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE).toInt().let { if (it == Short.MIN_VALUE.toInt()) -999 else it }
                    val major = try { d.bluetoothClass?.majorDeviceClass } catch (_: Exception) { null }
                    sighted(d.address, try { d.name } catch (_: Exception) { null } ?: i.getStringExtra(BluetoothDevice.EXTRA_NAME), major, rssi, false)
                    if (plausible(d)) seen[d.address] = System.currentTimeMillis()
                }
            }
        }
        try { ContextCompat.registerReceiver(app, rx, IntentFilter(BluetoothDevice.ACTION_FOUND), ContextCompat.RECEIVER_EXPORTED) } catch (_: Exception) {}
        bg { serve() }; bg { dialLoop() }
    }

    /** Skip headphones, watches, cars, mice... Phones and computers (and devices that don't say what they are) are worth a try. */
    private fun plausible(d: BluetoothDevice): Boolean {
        val major = try { d.bluetoothClass?.majorDeviceClass } catch (_: Exception) { null } ?: return true
        return major == BluetoothClass.Device.Major.PHONE || major == BluetoothClass.Device.Major.COMPUTER || major == BluetoothClass.Device.Major.UNCATEGORIZED || major == BluetoothClass.Device.Major.MISC
    }

    /** For devices the user has paired: try everything except audio, input devices, wearables and the like. */
    private fun useful(d: BluetoothDevice): Boolean {
        val major = try { d.bluetoothClass?.majorDeviceClass } catch (_: Exception) { null } ?: return true
        return major != BluetoothClass.Device.Major.AUDIO_VIDEO && major != BluetoothClass.Device.Major.PERIPHERAL &&
            major != BluetoothClass.Device.Major.WEARABLE && major != BluetoothClass.Device.Major.HEALTH && major != BluetoothClass.Device.Major.IMAGING
    }

    // ---- incoming ----
    private fun serve() {
        while (true) {
            if (!on() || !allowed()) { listening = false; Thread.sleep(5000); continue }
            try {
                val ss = adapter()!!.listenUsingInsecureRfcommWithServiceRecord(NAME, SERVICE)
                listening = true; lastError = ""; NLog.add("Bluetooth link: listening")
                try {
                    while (true) {
                        val s = ss.accept()
                        bg { link(s, incoming = true) }
                    }
                } finally { listening = false; try { ss.close() } catch (_: Exception) {} }
            } catch (e: Exception) { lastError = "listen: ${e.message}"; Thread.sleep(5000) }
        }
    }

    private fun link(s: BluetoothSocket, incoming: Boolean) {
        val addr = try { s.remoteDevice.address } catch (_: Exception) { "?" }
        if (!active.add(addr)) { try { s.close() } catch (_: Exception) {}; return }
        try {
            fails.remove(addr); if (addr != "?") remember(addr)
            Lan.attach(s.inputStream, s.outputStream, addr, "Bluetooth", close = { try { s.close() } catch (_: Exception) {} }, outgoing = !incoming)
        } finally { active.remove(addr); nextTry[addr] = System.currentTimeMillis() + 20_000; try { s.close() } catch (_: Exception) {} }
    }

    // ---- outgoing ----
    private fun dialLoop() {
        Thread.sleep(4000)
        while (true) {
            try {
                if (on() && allowed() && !Lan.quiet) {
                    val connected = Lan.linkCount()
                    // A Bluetooth scan ties up the radio and makes Nearby's own connections slow or fail, so skip it while Nearby is busy connecting
                    if (!Net.connecting()) scan(if (connected == 0) 10_000L else 6_000L)
                    val ad = adapter()!!
                    val cands = LinkedHashMap<String, BluetoothDevice>()
                    known.forEach { a -> try { cands[a] = ad.getRemoteDevice(a) } catch (_: Exception) {} }      // first: no scan or pairing needed
                    val bonded = ad.bondedDevices ?: emptySet()
                    paired = bonded.size
                    bonded.filter { useful(it) }.forEach { cands[it.address] = it }
                    val now = System.currentTimeMillis()
                    seen.entries.filter { now - it.value < 10 * 60_000 }.forEach { e -> if (!cands.containsKey(e.key)) try { cands[e.key] = ad.getRemoteDevice(e.key) } catch (_: Exception) {} }
                    NLog.add("Bluetooth: ${bonded.size} paired, ${seen.size} seen in scans, trying ${cands.values.count { it.address !in active && now >= (nextTry[it.address] ?: 0L) }}")
                    for (d in cands.values) {
                        val a = d.address
                        if (a in active || now < (nextTry[a] ?: 0L)) continue
                        val known = Lan.btDevice[a]
                        if (known != null && Net.near(known)) continue      // already linked some other way (Wi-Fi, Nearby)
                        if (Net.connecting()) break                          // let Nearby finish first
                        dial(d)
                    }
                }
            } catch (e: Throwable) { lastError = "dial: ${e.message}" }
            val ms = if (Lan.linkCount() == 0) 25_000L else 90_000L   // scan less often once something is connected (saves battery)
            try { synchronized(wake) { wake.wait(ms) } } catch (_: InterruptedException) {}
        }
    }

    private fun scan(ms: Long) {
        val ad = adapter() ?: return
        val le = try { ad.bluetoothLeScanner } catch (_: Exception) { null }
        val cb = object : android.bluetooth.le.ScanCallback() {
            override fun onScanResult(t: Int, r: android.bluetooth.le.ScanResult) {
                val d = r.device ?: return
                sighted(d.address, try { r.scanRecord?.deviceName ?: d.name } catch (_: Exception) { null }, try { d.bluetoothClass?.majorDeviceClass } catch (_: Exception) { null }, r.rssi, true)
            }
            override fun onScanFailed(e: Int) { lastError = "BLE scan failed ($e)" }
        }
        try {
            if (ad.isDiscovering) ad.cancelDiscovery(); ad.startDiscovery()
            try { le?.startScan(cb) } catch (e: Exception) { lastError = "BLE scan: ${e.message}" }
            Thread.sleep(ms)
        } finally {
            try { ad.cancelDiscovery() } catch (_: Exception) {}
            try { le?.stopScan(cb) } catch (_: Exception) {}
        }
    }

    private fun dial(d: BluetoothDevice) {
        val a = d.address; tries++
        try {
            adapter()?.cancelDiscovery()
            val s = d.createInsecureRfcommSocketToServiceRecord(SERVICE)
            s.connect()                                           // fails fast if that device does not run Network
            lastDial = "connected to ${d.name ?: a}"
            NLog.add("Bluetooth link: connected to ${d.name ?: a}")
            bg { link(s, incoming = false) }
        } catch (e: Exception) {
            val n = (fails[a] ?: 0) + 1; fails[a] = n
            val who = try { d.name } catch (_: Exception) { null } ?: a
            lastDial = "$who failed: ${e.message ?: e.javaClass.simpleName}"
            if (n <= 2 || n % 5 == 0) NLog.add("Bluetooth: could not connect to $who (try $n): ${e.message ?: e.javaClass.simpleName}. The other device must be running Network with Bluetooth on.")
            nextTry[a] = System.currentTimeMillis() + minOf(2 * 60_000L, 20_000L * n)       // back off: 20 s, 40 s ... max 2 min
        }
    }

    /** Intent that asks the user to make this phone visible to Bluetooth scans for 5 minutes. */
    fun discoverableIntent(): Intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)
}
