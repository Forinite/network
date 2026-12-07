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

    fun diag() = "Bluetooth link ${if (listening) "ready" else "NOT listening"} · scans found: $found · tries: $tries" +
        if (lastError.isNotEmpty()) " · $lastError" else ""

    private fun adapter(): BluetoothAdapter? = try { app.getSystemService(BluetoothManager::class.java)?.adapter } catch (_: Exception) { null }
    private fun on() = try { adapter()?.isEnabled == true } catch (_: SecurityException) { false }
    private fun bg(f: () -> Unit) = Thread { try { f() } catch (_: Throwable) {} }.apply { isDaemon = true }.start()

    /** Call after Lan.start(). Safe to call more than once. */
    fun start(c: Context) {
        if (started) return; started = true; app = c.applicationContext
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.action == BluetoothDevice.ACTION_FOUND) {
                    val d = (if (android.os.Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                             else @Suppress("DEPRECATION") i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)) ?: return
                    if (plausible(d)) { if (seen.put(d.address, System.currentTimeMillis()) == null) found++ }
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

    // ---- incoming ----
    private fun serve() {
        while (true) {
            if (!on()) { listening = false; Thread.sleep(5000); continue }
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
            fails.remove(addr)
            Lan.attach(s.inputStream, s.outputStream, addr, "Bluetooth") { try { s.close() } catch (_: Exception) {} }
        } finally { active.remove(addr); nextTry[addr] = System.currentTimeMillis() + 20_000; try { s.close() } catch (_: Exception) {} }
    }

    // ---- outgoing ----
    private fun dialLoop() {
        Thread.sleep(6000)
        while (true) {
            try {
                if (on()) {
                    val connected = Lan.linkCount()
                    scan(if (connected == 0) 12_000L else 8_000L)
                    val ad = adapter()!!
                    val cands = LinkedHashMap<String, BluetoothDevice>()
                    ad.bondedDevices?.filter { plausible(it) }?.forEach { cands[it.address] = it }
                    val now = System.currentTimeMillis()
                    seen.entries.filter { now - it.value < 10 * 60_000 }.forEach { e -> if (!cands.containsKey(e.key)) try { cands[e.key] = ad.getRemoteDevice(e.key) } catch (_: Exception) {} }
                    for (d in cands.values) {
                        val a = d.address
                        if (a in active || now < (nextTry[a] ?: 0L)) continue
                        dial(d)
                    }
                }
            } catch (e: Throwable) { lastError = "dial: ${e.message}" }
            Thread.sleep(if (Lan.linkCount() == 0) 25_000 else 90_000)   // scan less often once something is connected (saves battery)
        }
    }

    private fun scan(ms: Long) {
        val ad = adapter() ?: return
        try { if (ad.isDiscovering) ad.cancelDiscovery(); ad.startDiscovery(); Thread.sleep(ms) } finally { try { ad.cancelDiscovery() } catch (_: Exception) {} }
    }

    private fun dial(d: BluetoothDevice) {
        val a = d.address; tries++
        try {
            adapter()?.cancelDiscovery()
            val s = d.createInsecureRfcommSocketToServiceRecord(SERVICE)
            s.connect()                                           // fails fast if that device does not run Network
            NLog.add("Bluetooth link: connected to ${d.name ?: a}")
            bg { link(s, incoming = false) }
        } catch (e: Exception) {
            val n = (fails[a] ?: 0) + 1; fails[a] = n
            nextTry[a] = System.currentTimeMillis() + minOf(10 * 60_000L, 30_000L * n)       // back off: 30 s, 60 s ... max 10 min
        }
    }

    /** Intent that asks the user to make this phone visible to Bluetooth scans for 5 minutes. */
    fun discoverableIntent(): Intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)
}
