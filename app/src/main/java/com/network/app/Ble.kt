package com.network.app

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Bluetooth LE: a small "Network is here" beacon, a background search for it, and a link over it.
 *
 * - Beacon: every phone advertises a tiny packet holding its device id and the number of a Bluetooth LE channel it listens on.
 *   Unlike classic Bluetooth, nobody has to make their phone "discoverable" or pair it first.
 * - Search: a filtered scan handed to Android with a PendingIntent. Android runs it in the Bluetooth chip and wakes Network when a
 *   beacon is heard, even with the app in the background or its process gone. With "Bluetooth scanning" on (Settings → Location →
 *   Location services), Android keeps running it while the Bluetooth toggle is OFF too.
 * - Link: with Bluetooth on, the lower id opens the LE channel (L2CAP, Android 10+) and the usual framed protocol runs over it (Lan.attach).
 *   With Bluetooth off nothing can be sent or advertised (Android allows only listening), so hearing someone asks Google's Nearby
 *   service to search again: it can switch the radios on by itself.
 */
@SuppressLint("MissingPermission")
object Ble {
    /** Not the classic Bluetooth service id: this one only marks the beacon. */
    val SVC: ParcelUuid = ParcelUuid(UUID.fromString("8f1d4c2b-5b3e-4a67-9c10-7e2b4d8a1f33"))
    private const val ACTION = "com.network.app.BLE_SEEN"
    private const val VER: Byte = 1

    private lateinit var app: Context
    private val h = Handler(Looper.getMainLooper())
    @Volatile private var started = false
    @Volatile private var psm = 0
    private var server: BluetoothServerSocket? = null
    private var advPsm = -1                     // the channel number the running beacon carries; -1 = not advertising
    @Volatile var scanning = false
        private set
    @Volatile var lastError = ""
    /** Device id -> when its beacon was last heard (also while our Bluetooth is off). */
    val heard = ConcurrentHashMap<String, Long>()
    private val nextDial = ConcurrentHashMap<String, Long>()
    private val fails = ConcurrentHashMap<String, Int>()
    private val active = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var lastWake = 0L

    fun diag() = "Bluetooth LE: ${if (scanning) "background search on" else "search off"} · beacon ${if (advPsm >= 0) "on" else "off"}" +
        " · LE channel ${if (psm > 0) psm.toString() else "closed"} · heard: ${heard.size}" +
        (if (!scanAlways()) " · Bluetooth scanning (Location settings) is off, so the search stops when Bluetooth is off" else "") +
        if (lastError.isNotEmpty()) " · $lastError" else ""

    /** People running Network whose beacon was heard in the last 2 minutes. */
    fun nearCount(): Int { val now = System.currentTimeMillis(); return heard.values.count { now - it < 120_000 } }

    private fun adapter(): BluetoothAdapter? = try { app.getSystemService(BluetoothManager::class.java)?.adapter } catch (_: Exception) { null }
    private fun on() = try { adapter()?.isEnabled == true } catch (_: SecurityException) { false }
    /** Android lets apps scan for Bluetooth LE with the Bluetooth toggle off ("Bluetooth scanning" in Location settings). */
    // BluetoothAdapter.isBleScanAlwaysAvailable() is hidden from apps; the switch itself is a global setting any app may read
    fun scanAlways() = try { android.provider.Settings.Global.getInt(app.contentResolver, "ble_scan_always_enabled", 0) == 1 } catch (_: Exception) { false }
    private fun allowed(): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        return listOf(android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_CONNECT, android.Manifest.permission.BLUETOOTH_ADVERTISE)
            .all { app.checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED }
    }
    private fun bg(f: () -> Unit) = Thread { try { f() } catch (_: Throwable) {} }.apply { isDaemon = true }.start()

    fun start(c: Context) {
        if (started) return; started = true; app = c.applicationContext
        val rx = object : BroadcastReceiver() {
            // when the toggle goes off Android may drop the scan and passes through the "LE only" state: register it again after that
            override fun onReceive(c: Context, i: Intent) { h.postDelayed({ refresh() }, 1500) }
        }
        try { ContextCompat.registerReceiver(app, rx, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED) } catch (_: Exception) {}
        refresh()
    }

    /** Brings the search, the LE channel and the beacon in line with the Bluetooth state. Safe to call any time. */
    fun refresh() {
        if (!started || !allowed()) return
        try { scan() } catch (e: Exception) { lastError = "scan: ${e.message}" }
        if (on()) {
            if (Build.VERSION.SDK_INT >= 29 && server == null) openServer()
            advertise()
        } else {
            stopAdvertising(); closeServer()
        }
    }

    /** Watchdog (every 30 s): restarts only what isn't running. */
    fun keep() {
        if (!started || !allowed()) return
        if (!scanning) try { scan() } catch (_: Exception) {}
        if (on()) { if (Build.VERSION.SDK_INT >= 29 && server == null) openServer(); advertise() }     // advertise() does nothing if the beacon is current
    }

    // ---- background search ----
    private fun pending(): PendingIntent = PendingIntent.getBroadcast(app, 7, Intent(app, BleSeen::class.java).setAction(ACTION),
        PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0))   // Android adds the results to it

    private fun scan() {
        val le = try { adapter()?.bluetoothLeScanner } catch (_: Exception) { null }   // null while Bluetooth is off and LE scanning isn't allowed
        if (le == null) { if (scanning) NLog.add("Bluetooth LE: background search stopped (Bluetooth off and Bluetooth scanning off)"); scanning = false; return }
        val pi = pending()
        try { le.stopScan(pi) } catch (_: Exception) {}
        val filter = ScanFilter.Builder().setServiceData(SVC, ByteArray(0)).build()        // any beacon of ours, whatever it holds
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES).build()
        val r = le.startScan(listOf(filter), settings, pi)
        scanning = r == 0
        if (r != 0) lastError = "background search refused ($r)"
        else NLog.add("Bluetooth LE: background search on" + if (!on()) " (Bluetooth is off: listening only)" else "")
    }

    /** Called by [BleSeen] with what the chip heard. Runs on the main thread. */
    fun onResults(c: Context, results: List<ScanResult>) {
        if (!started) { Net.init(c); startNet(c); if (!started) start(c) }
        val now = System.currentTimeMillis()
        for (r in results) {
            val d = r.scanRecord?.getServiceData(SVC) ?: continue
            if (d.size < 7 || d[0] != VER) continue
            val p = ((d[1].toInt() and 0xff) shl 8) or (d[2].toInt() and 0xff)
            val id = (3 until 7).joinToString("") { "%02x".format(d[it].toInt() and 0xff) }
            if (id == Net.myId) continue
            val before = heard.put(id, now)
            if (before == null || now - before > 10 * 60_000) NLog.add("Bluetooth LE: heard ${Net.friends[id] ?: id} (${r.rssi} dBm)" + if (!on()) " with Bluetooth off" else "")
            if (Net.near(id)) continue
            if (on() && p > 0 && Build.VERSION.SDK_INT >= 29) maybeDial(r.device, p, id)
            else if (now - lastWake > 60_000) {
                // Bluetooth is off here (or the other phone has no LE channel): ask Nearby to look again. It can turn the radios on itself.
                lastWake = now; NLog.add("Bluetooth LE: someone running Network is near, asking Nearby to search again"); Net.searchAgain()
            }
        }
    }

    // ---- link ----
    private fun maybeDial(dev: BluetoothDevice, p: Int, id: String) {
        val now = System.currentTimeMillis()
        if (Lan.quiet || id in active || now < (nextDial[id] ?: 0L)) return
        nextDial[id] = now + 15_000
        // lower id dials at once; the other only if that hasn't happened a few seconds later
        val wait = if (Net.myId < id) 0L else 4000L
        h.postDelayed({ if (!Net.near(id) && id !in active) bg { dial(dev, p, id) } }, wait)
    }

    private fun dial(dev: BluetoothDevice, p: Int, id: String) {
        if (Build.VERSION.SDK_INT < 29 || !active.add(id)) return
        try {
            val s = dev.createInsecureL2capChannel(p)
            try { adapter()?.cancelDiscovery() } catch (_: Exception) {}
            s.connect()
            fails.remove(id); NLog.add("Bluetooth LE: linked with ${Net.friends[id] ?: id}")
            Lan.attach(s.inputStream, s.outputStream, dev.address, "Bluetooth", close = { try { s.close() } catch (_: Exception) {} }, outgoing = true)
        } catch (e: Exception) {
            val n = (fails[id] ?: 0) + 1; fails[id] = n
            nextDial[id] = System.currentTimeMillis() + minOf(120_000L, 15_000L * n)
            if (n <= 2 || n % 5 == 0) NLog.add("Bluetooth LE: couldn't link with ${Net.friends[id] ?: id} (try $n): ${e.message ?: e.javaClass.simpleName}")
        } finally { active.remove(id) }
    }

    private fun openServer() {
        if (Build.VERSION.SDK_INT < 29) return
        val ss = try { adapter()?.listenUsingInsecureL2capChannel() } catch (e: Exception) { lastError = "LE channel: ${e.message}"; null } ?: return
        server = ss; psm = ss.psm
        NLog.add("Bluetooth LE: listening on channel $psm")
        bg {
            try {
                while (true) {
                    val s = ss.accept()
                    bg {
                        try { Lan.attach(s.inputStream, s.outputStream, s.remoteDevice?.address ?: "?", "Bluetooth", close = { try { s.close() } catch (_: Exception) {} }) }
                        finally { try { s.close() } catch (_: Exception) {} }
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { ss.close() } catch (_: Exception) {}
                // closed by Bluetooth going off, or failed: let refresh() open a new one (with a new number) when Bluetooth is back
                h.post { if (server === ss) { server = null; psm = 0; if (on()) h.postDelayed({ refresh() }, 3000) } }
            }
        }
    }
    private fun closeServer() { val s = server ?: return; server = null; psm = 0; try { s.close() } catch (_: Exception) {} }

    // ---- beacon ----
    private val advCb = object : AdvertiseCallback() {
        override fun onStartSuccess(s: AdvertiseSettings?) { NLog.add("Bluetooth LE: beacon on") }
        override fun onStartFailure(e: Int) {
            if (e == AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED) return
            advPsm = -1; lastError = "beacon failed ($e)"; NLog.add("Bluetooth LE: beacon failed ($e)")
        }
    }

    private fun payload(): ByteArray? {
        val id = Net.myId
        if (id.length != 8 || id.any { Character.digit(it, 16) < 0 }) return null        // ids are 8 hex digits: sent as 4 bytes
        val b = ByteArray(7); b[0] = VER; b[1] = (psm shr 8).toByte(); b[2] = psm.toByte()
        for (i in 0 until 4) b[3 + i] = id.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        return b
    }

    private fun advertise() {
        if (advPsm == psm) return
        val adv = try { adapter()?.bluetoothLeAdvertiser } catch (_: Exception) { null } ?: run { lastError = "this phone can't send a Bluetooth LE beacon"; return }
        val data = payload() ?: return
        try { if (advPsm >= 0) adv.stopAdvertising(advCb) } catch (_: Exception) {}
        val settings = AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM).setConnectable(true).setTimeout(0).build()
        // flags (3) + service data with the 128-bit id (1 + 1 + 16 + 7) = 29 of the 31 bytes a beacon can carry
        val ad = AdvertiseData.Builder().setIncludeDeviceName(false).setIncludeTxPowerLevel(false).addServiceData(SVC, data).build()
        try { adv.startAdvertising(settings, ad, advCb); advPsm = psm } catch (e: Exception) { lastError = "beacon: ${e.message}" }
    }
    private fun stopAdvertising() {
        if (advPsm < 0) return; advPsm = -1
        try { adapter()?.bluetoothLeAdvertiser?.stopAdvertising(advCb) } catch (_: Exception) {}
    }
}

/** Receives the background Bluetooth LE search results (declared in the manifest so it works with Network closed). */
class BleSeen : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val l: List<ScanResult> = (if (Build.VERSION.SDK_INT >= 33) i.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT, ScanResult::class.java)
            else @Suppress("DEPRECATION") i.getParcelableArrayListExtra<ScanResult>(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT)) ?: return
        try { Ble.onResults(c, l) } catch (_: Exception) {}
    }
}
