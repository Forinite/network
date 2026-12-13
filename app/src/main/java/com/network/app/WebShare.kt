package com.network.app

import android.annotation.SuppressLint
import android.net.Uri
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.random.Random

/**
 * Sharing with a phone that only has its camera. This phone opens its own Wi-Fi (a Wi-Fi Direct group, which any phone can join as
 * ordinary Wi-Fi) and runs a tiny web server. QR 1 joins the Wi-Fi, QR 2 opens the download page in the browser.
 */
@SuppressLint("MissingPermission")
object WebShare {
    private class Item(val name: String, val size: Long, val type: String, val open: () -> InputStream)
    var running by mutableStateOf(false)
        private set
    var status by mutableStateOf("")
    var wifiQr by mutableStateOf<String?>(null)
    var url by mutableStateOf<String?>(null)
    var ssid by mutableStateOf("")
    var pass by mutableStateOf("")
    var downloads by mutableIntStateOf(0)
    var step2 by mutableStateOf(false)
    var many by mutableStateOf(false)            // default: one person, step 2 appears by itself
    var sameWifi by mutableStateOf(false)
    private var items = listOf<Item>()
    private var server: ServerSocket? = null
    private val clients = java.util.Collections.synchronizedSet(HashSet<Socket>())
    private val active = AtomicInteger()
    private var mgr: WifiP2pManager? = null
    private var ch: WifiP2pManager.Channel? = null
    private var madeGroup = false
    private var hotspot: WifiManager.LocalOnlyHotspotReservation? = null
    private var session = 0
    private val h = Handler(Looper.getMainLooper())

    fun start(files: List<Uri>, withApp: Boolean) {
        if (running) return
        val list = ArrayList<Item>()
        if (withApp) File(Net.app.applicationInfo.sourceDir).let { f -> list.add(Item("Network.apk", f.length(), "application/vnd.android.package-archive") { f.inputStream() }) }
        for (u in files) try {
            var name = "file"
            Net.app.contentResolver.query(u, null, null, null, null)?.use { if (it.moveToFirst()) name = it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) }
            val size = Net.app.contentResolver.openFileDescriptor(u, "r")!!.use { it.statSize }
            list.add(Item(name, size, Net.mime(name)) { Net.app.contentResolver.openInputStream(u)!! })
        } catch (_: Exception) {}
        if (list.isEmpty()) { status = "Nothing to share. Pick a file or include the app"; return }
        items = list; downloads = 0; wifiQr = null; url = null; ssid = ""; pass = ""
        running = true; step2 = false; status = "Starting…"; val s = ++session; Net.updateQuiet()
        if (sameWifi) {
            val ip = wifiAddress()
            if (ip != null) serve(s, "", "", ip) else { stop(); status = "Connect to the Wi-Fi first, then try again" }
            return
        }
        h.postDelayed({ if (running && s == session && url == null) fallbackHotspot(s) }, 12_000)
        p2pGroup(s)
    }

    fun stop() {
        if (!running) return
        running = false; session++; wifiQr = null; url = null; status = ""
        try { server?.close() } catch (_: Exception) {}; server = null
        synchronized(clients) { clients.forEach { try { it.close() } catch (_: Exception) {} }; clients.clear() }
        if (madeGroup) { madeGroup = false; try { mgr?.removeGroup(ch, null) } catch (_: Exception) {} }
        try { hotspot?.close() } catch (_: Exception) {}; hotspot = null
        Net.updateQuiet()
    }

    private fun action(ok: () -> Unit, fail: () -> Unit) = object : WifiP2pManager.ActionListener {
        override fun onSuccess() = ok()
        override fun onFailure(reason: Int) = fail()
    }

    private fun p2pGroup(s: Int) {
        if (!WifiDirect.permitted(Net.app) || !wifiOn(Net.app)) { fallbackHotspot(s); return }
        if (mgr == null) mgr = Net.app.getSystemService(WifiP2pManager::class.java)
        if (ch == null) ch = mgr?.initialize(Net.app, Looper.getMainLooper(), null)
        val m = mgr; val c = ch
        if (m == null || c == null) { fallbackHotspot(s); return }
        fun ready(tries: Int) {
            if (!running || s != session || url != null) return
            m.requestGroupInfo(c) { g ->
                if (!running || s != session || url != null) return@requestGroupInfo
                val p = g?.passphrase
                if (g != null && p != null) serve(s, g.networkName, p, "192.168.49.1")
                else if (tries < 10) h.postDelayed({ ready(tries + 1) }, 700) else fallbackHotspot(s)
            }
        }
        val made = { madeGroup = true; ready(0) }
        fun create() {
            if (!running || s != session) return
            if (Build.VERSION.SDK_INT >= 29) {
                val cfg = WifiP2pConfig.Builder().setNetworkName("DIRECT-nw-Network" + Random.nextInt(10, 99))
                    .setPassphrase(UUID.randomUUID().toString().replace("-", "").take(10))
                    .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)       // every phone can see 2.4 GHz
                    .enablePersistentMode(false).build()
                m.createGroup(c, cfg, action(made) { fallbackHotspot(s) })
            } else m.createGroup(c, action(made) { fallbackHotspot(s) })
        }
        m.requestGroupInfo(c) { g ->
            if (!running || s != session) return@requestGroupInfo
            when {
                g == null -> m.stopPeerDiscovery(c, action({ create() }, { create() }))
                g.isGroupOwner -> ready(0)                                              // our group already: reuse it
                else -> m.removeGroup(c, action({ h.postDelayed({ create() }, 800) }, { fallbackHotspot(s) }))
            }
        }
    }

    private fun addresses(): List<Pair<String, String>> = try {
        NetworkInterface.getNetworkInterfaces().toList().filter { n -> n.isUp && !n.isLoopback && listOf("rmnet", "ccmni", "tun", "ppp", "dummy").none { n.name.startsWith(it) } }
            .flatMap { n -> n.inetAddresses.toList().filter { it is Inet4Address && it.isSiteLocalAddress }.map { n.name to it.hostAddress!! } }
    } catch (_: Exception) { emptyList() }

    private fun wifiAddress() = addresses().filter { it.first.startsWith("wlan") || it.first.startsWith("ap") || it.first.startsWith("swlan") }.firstOrNull()?.second

    /**
     * One-person sharing: notice when their phone has joined and move to step 2. Two checks, because phones joining as ordinary Wi-Fi
     * aren't always listed by Wi-Fi Direct: the group's client list, and pinging the small network this phone just made.
     */
    private fun watchForGuest(s: Int, ip: String) {
        val fresh = madeGroup || hotspot != null                 // a network made just now has nobody on it yet
        fun waiting() = running && s == session && !step2
        fun joined() { h.post { if (waiting()) { step2 = true; status = "They've joined. Now scan this one" } } }
        fun askGroup() {
            if (!waiting() || !madeGroup) return
            val m = mgr; val c = ch
            if (m != null && c != null) m.requestGroupInfo(c) { g -> if (g != null && g.clientList.isNotEmpty()) joined() }
            h.postDelayed({ askGroup() }, 1500)
        }
        askGroup()
        Thread {
            val prefix = ip.substringBeforeLast('.') + "."
            val pool = Executors.newFixedThreadPool(48)
            var before: Set<String>? = if (fresh) emptySet() else null
            try {
                while (waiting()) {
                    val known = before
                    val found = pool.invokeAll((1..254).map { prefix + it }.filter { it != ip }.map { a ->
                        Callable {
                            val up = waiting() && try { Runtime.getRuntime().exec(arrayOf("/system/bin/ping", "-c", "1", "-W", "1", a)).waitFor() == 0 } catch (_: Exception) { false }
                            if (up && known != null && a !in known) joined()
                            if (up) a else null
                        }
                    }).mapNotNull { it.get() }.toSet()
                    if (before == null) before = found
                    Thread.sleep(500)
                }
            } catch (_: Exception) {
            } finally { pool.shutdownNow() }
        }.start()
    }

    /** If Wi-Fi Direct won't do it: Android's local hotspot, and failing that whatever Wi-Fi this phone is already on. */
    private fun fallbackHotspot(s: Int) {
        if (!running || s != session || url != null || hotspot != null) return
        val before = addresses().map { it.second }.toSet()
        fun sameWifi() {
            if (running && s == session && url == null) {
                val ip = addresses().minByOrNull { if (it.first.startsWith("wlan") || it.first.startsWith("ap") || it.first.startsWith("swlan")) 0 else 1 }?.second
                if (ip != null) serve(s, "", "", ip)
                else { stop(); status = "Couldn't open a Wi-Fi network. Turn Wi-Fi and Location on, or turn on your hotspot, then try again" }
            }
        }
        try {
            Net.app.getSystemService(WifiManager::class.java).startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                @Suppress("DEPRECATION")
                override fun onStarted(r: WifiManager.LocalOnlyHotspotReservation) {
                    if (!running || s != session || url != null) { r.close(); return }
                    hotspot = r
                    val name: String; val key: String
                    if (Build.VERSION.SDK_INT >= 30) { name = r.softApConfiguration.ssid ?: ""; key = r.softApConfiguration.passphrase ?: "" }
                    else { name = r.wifiConfiguration?.SSID ?: ""; key = r.wifiConfiguration?.preSharedKey ?: "" }
                    h.postDelayed({
                        val ip = addresses().firstOrNull { it.second !in before }?.second ?: addresses().firstOrNull { it.first.startsWith("ap") || it.first.startsWith("swlan") || it.first.startsWith("wlan") }?.second
                        if (ip != null && running && s == session) serve(s, name, key, ip) else sameWifi()
                    }, 1500)
                }
                override fun onFailed(reason: Int) { sameWifi() }
            }, h)
        } catch (_: Exception) { sameWifi() }
    }

    private fun serve(s: Int, name: String, key: String, ip: String) {
        if (!running || s != session || url != null) return
        val ss = try { ServerSocket(8080) } catch (_: Exception) { try { ServerSocket(0) } catch (_: Exception) { stop(); status = "Couldn't start sharing"; return } }
        server = ss
        val token = UUID.randomUUID().toString().take(4)
        ssid = name; pass = key
        fun esc(t: String) = t.replace(Regex("([\\\\;,:\"])"), "\\\\$1")
        wifiQr = if (name.isEmpty()) null else "WIFI:T:WPA;S:${esc(name)};P:${esc(key)};;"
        url = "http://$ip:${ss.localPort}/$token"
        status = "Ready. Keep this screen on until they finish"
        if (name.isNotEmpty() && !many) watchForGuest(s, ip)
        val list = items
        Thread {
            while (!ss.isClosed) {
                val c = try { ss.accept() } catch (_: Exception) { break }
                Thread { handle(c, token, list) }.start()
            }
        }.start()
    }

    private fun handle(c: Socket, token: String, list: List<Item>) {
        clients.add(c)
        try {
            c.soTimeout = 30_000
            val r = BufferedReader(InputStreamReader(c.getInputStream(), Charsets.ISO_8859_1))
            val first = (r.readLine() ?: return).split(' ')
            var from = 0L
            while (true) {
                val l = r.readLine() ?: break; if (l.isEmpty()) break
                if (l.startsWith("Range:", true)) from = l.substringAfter("bytes=", "").substringBefore('-').toLongOrNull() ?: 0L
            }
            val out = c.getOutputStream()
            val path = first.getOrElse(1) { "" }.substringBefore('?').trim('/').split('/')
            val head = first[0] == "HEAD"
            fun reply(code: String, type: String, len: Long, extra: String = "") =
                out.write("HTTP/1.1 $code\r\nContent-Type: $type\r\nContent-Length: $len\r\nConnection: close\r\n$extra\r\n".toByteArray())
            val item = if (path.size >= 2 && path[0] == token) path[1].toIntOrNull()?.let { list.getOrNull(it) } else null
            when {
                path.size == 1 && path[0] == token -> { val b = page(token, list).toByteArray(); reply("200 OK", "text/html; charset=utf-8", b.size.toLong()); if (!head) out.write(b) }
                item != null -> {
                    val start = if (item.size > 0 && from in 1 until item.size) from else 0L
                    val safe = URLEncoder.encode(item.name, "UTF-8").replace("+", "%20")
                    val plain = item.name.replace('"', '_').replace('\r', '_').replace('\n', '_')
                    val disposition = "Content-Disposition: attachment; filename=\"$plain\"; filename*=UTF-8''$safe\r\nAccept-Ranges: bytes\r\n" +
                        (if (start > 0) "Content-Range: bytes $start-${item.size - 1}/${item.size}\r\n" else "")
                    reply(if (start > 0) "206 Partial Content" else "200 OK", item.type, item.size - start, disposition)
                    if (!head) send(item, start, out)
                }
                else -> reply("404 Not Found", "text/plain", 0)
            }
            out.flush()
        } catch (_: Exception) {
        } finally { clients.remove(c); try { c.close() } catch (_: Exception) {} }
    }

    private fun send(item: Item, start: Long, out: OutputStream) {
        active.incrementAndGet()
        try {
            item.open().use { i ->
                var skip = start
                while (skip > 0) { val n = i.skip(skip); if (n <= 0) return; skip -= n }
                i.copyTo(out, 1 shl 17)
            }
            h.post { downloads++ }
        } finally { active.decrementAndGet() }
    }

    private fun page(token: String, list: List<Item>): String {
        fun html(t: String) = t.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
        val rows = list.mapIndexed { i, it ->
            "<a href=\"/$token/$i\" download><b>${html(it.name)}</b><span>${sizeText(it.size)} · Download</span></a>"
        }.joinToString("")
        val help = if (list.any { it.name == "Network.apk" })
            "<p>To install Network (Android only): tap Network.apk, open the downloaded file, and allow installs from this browser when your phone asks.</p>" else ""
        return "<!doctype html><meta charset=utf-8><meta name=viewport content=\"width=device-width,initial-scale=1\"><title>Network</title>" +
            "<style>body{font-family:sans-serif;margin:20px;background:#fff;color:#111}a{display:block;border:1px solid #bbb;border-radius:14px;padding:16px;margin:12px 0;text-decoration:none;color:inherit;word-break:break-all}" +
            "span{display:block;color:#06c;margin-top:6px}@media(prefers-color-scheme:dark){body{background:#111;color:#eee}a{border-color:#444}span{color:#6bf}}</style>" +
            "<h2>Shared with you by ${html(Net.myName)}</h2>$rows$help"
    }
}

@Composable private fun QrBox(text: String) {
    val img = remember(text) { qr(text) }
    Image(img, "QR code", Modifier.padding(vertical = 8.dp).size(260.dp).background(Color.White).padding(8.dp))
}

@Composable fun WebShareScreen(back: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    var withApp by remember { mutableStateOf(true) }
    var files by remember { mutableStateOf<List<Uri>>(emptyList()) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { files = it }
    Column(Modifier.fillMaxSize()) {
        Header("Share by camera", "They only need their phone camera", back)
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (!WebShare.running) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { Checkbox(withApp, { withApp = it }); Text("Include the Network app") }
                OutlinedButton({ pick.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth()) { Text(if (files.isEmpty()) "Add files" else "${files.size} file(s) chosen") }
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(!WebShare.many, { WebShare.many = false }, { Text("Share to one") })
                    FilterChip(WebShare.many, { WebShare.many = true }, { Text("Share to many") })
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Switch(WebShare.sameWifi, { WebShare.sameWifi = it }); Spacer(Modifier.width(10.dp)); Text("We're on the same Wi-Fi (one code only)")
                }
                Button({ WebShare.start(files, withApp) }, Modifier.fillMaxWidth().padding(top = 8.dp), enabled = withApp || files.isNotEmpty()) { Text("Start sharing") }
                Text("Turn Wi-Fi on first. No internet or data is used.", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            }
            if (WebShare.status.isNotEmpty()) Text(WebShare.status, Modifier.padding(top = 10.dp))
            val link = WebShare.url
            if (WebShare.running && link != null) {
                val wifi = WebShare.wifiQr
                if (wifi != null && !WebShare.step2) {
                    Text("Step 1: scan to join my Wi-Fi", fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 12.dp))
                    QrBox(wifi)
                    Text("Or join by hand: ${WebShare.ssid}\nPassword: ${WebShare.pass}", style = MaterialTheme.typography.bodySmall)
                    if (!WebShare.many) Text("The next code appears by itself once they join.", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    // one person: kept as a way out if a phone can't be detected
                    if (WebShare.many) Button({ WebShare.step2 = true }, Modifier.padding(top = 8.dp)) { Text("Everyone's joined: show step 2") }
                    else TextButton({ WebShare.step2 = true }) { Text("Not switching? Show step 2") }
                } else {
                    Text(if (wifi != null) "Step 2: scan to get the files" else "Be on the same Wi-Fi as me, then scan", fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 12.dp))
                    QrBox(link)
                    Text(link, style = MaterialTheme.typography.bodySmall)
                    Text("Page not loading? On their phone, stay connected to this Wi-Fi even if it says there's no internet, and turn mobile data off for a moment.",
                        Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    if (wifi != null) TextButton({ WebShare.step2 = false; WebShare.many = true }) { Text("Back to step 1") }
                }
                Text("Downloads completed: ${WebShare.downloads}", Modifier.padding(top = 8.dp))
            }
            if (WebShare.running) OutlinedButton({ WebShare.stop() }, Modifier.padding(vertical = 12.dp)) { Text("Stop sharing") }
        }
    }
}
