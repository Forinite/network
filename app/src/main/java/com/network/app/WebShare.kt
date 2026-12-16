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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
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
    var opened by mutableStateOf(false)          // their browser has loaded the page
    var downloading by mutableIntStateOf(0)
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
        running = true; step2 = false; opened = false; downloading = 0; status = "Starting…"; val s = ++session; Net.updateQuiet()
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
            val wantsIcon = path.last() == "icon.png" || path.last() == "favicon.ico"
            val item = if (path.size >= 2 && path[0] == token) path[1].toIntOrNull()?.let { list.getOrNull(it) } else null
            when {
                wantsIcon -> { val b = iconPng; reply("200 OK", "image/png", b.size.toLong(), "Cache-Control: max-age=3600\r\n"); if (!head) out.write(b) }
                path.size == 1 && path[0] == token -> {
                    val b = page(token, list).toByteArray(); reply("200 OK", "text/html; charset=utf-8", b.size.toLong()); if (!head) out.write(b)
                    h.post { opened = true; if (url != null) status = "They've opened the page" }
                }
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

    private val iconPng: ByteArray by lazy {
        val d = androidx.core.content.ContextCompat.getDrawable(Net.app, R.drawable.ic_logo)!!
        val b = android.graphics.Bitmap.createBitmap(256, 256, android.graphics.Bitmap.Config.ARGB_8888)
        d.setBounds(0, 0, 256, 256); d.draw(android.graphics.Canvas(b))
        java.io.ByteArrayOutputStream().also { b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private fun send(item: Item, start: Long, out: OutputStream) {
        h.post { downloading++ }
        active.incrementAndGet()
        try {
            item.open().use { i ->
                var skip = start
                while (skip > 0) { val n = i.skip(skip); if (n <= 0) return; skip -= n }
                i.copyTo(out, 1 shl 17)
            }
            h.post { downloads++ }
        } finally { active.decrementAndGet(); h.post { downloading-- } }
    }

    private fun page(token: String, list: List<Item>): String {
        fun html(t: String) = t.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
        val app = list.indexOfFirst { it.name == "Network.apk" }
        val rows = list.mapIndexedNotNull { i, it ->
            if (i == app) null else "<a class=file href=\"/$token/$i\" download><span><b>${html(it.name)}</b><small>${sizeText(it.size)}</small></span><i>↓</i></a>"
        }.joinToString("")
        val install = if (app < 0) "" else
            "<a class=btn id=get href=\"/$token/$app\" download>Install Network</a>" +
            "<p class=mut id=nota hidden>Network is an Android app. Open this page on an Android phone to install it.</p>" +
            "<div class=card id=how hidden><ol><li>Open the file that just downloaded (tap <b>Open</b> on the download notice)</li><li>Tap <b>Install</b>. If your phone asks, allow installs from this browser</li></ol></div>"
        val files = if (rows.isEmpty()) "" else "<div class=card>$rows</div>"
        return """<!doctype html><html lang=en><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1"><meta name=theme-color content="#008069">
<title>Network</title><link rel=icon href="/$token/icon.png"><link rel=apple-touch-icon href="/$token/icon.png">
<style>
:root{--bg:#fff;--fg:#111b21;--mut:#667781;--card:#f0f2f5;--g:#008069;--on:#fff}
@media(prefers-color-scheme:dark){:root{--bg:#000;--fg:#e9edef;--mut:#8e9ba3;--card:#1a1a1a;--g:#25d366;--on:#00210f}}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--fg);font:16px/1.45 system-ui,sans-serif;display:flex;justify-content:center;padding:36px 20px}
main{width:100%;max-width:420px}.hero{text-align:center;margin-bottom:26px}
.hero img{width:104px;height:104px;border-radius:24px;box-shadow:0 6px 22px #0003}
h1{margin:16px 0 2px;font-size:28px}.mut{color:var(--mut)}.hero p{margin:0}
.btn{display:block;text-align:center;background:var(--g);color:var(--on);border-radius:999px;padding:17px;font-weight:700;font-size:18px;text-decoration:none;margin:14px 0}
.card{background:var(--card);border-radius:18px;padding:6px 18px;margin:14px 0}.card ol{padding-left:20px;margin:12px 0}.card li{margin:8px 0}
.file{display:flex;justify-content:space-between;align-items:center;gap:12px;padding:14px 0;color:inherit;text-decoration:none;border-bottom:1px solid #8883}
.file:last-child{border:0}.file b{word-break:break-all}.file small{display:block;color:var(--mut)}.file i{font-style:normal;color:var(--g);font-size:22px}
</style>
<main><div class=hero><img src="/$token/icon.png" alt=""><h1>Network</h1><p class=mut>From ${html(Net.myName)}</p></div>
$install$files</main>
<script>
var g=document.getElementById('get');
if(g){if(!/android/i.test(navigator.userAgent)){g.style.display='none';document.getElementById('nota').hidden=false}
else g.addEventListener('click',function(){setTimeout(function(){document.getElementById('how').hidden=false},500)})}
</script>"""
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
    var hint by remember { mutableStateOf(false) }
    // if their browser hasn't opened the page a little while after step 2 appears, say what usually fixes it
    LaunchedEffect(WebShare.step2, WebShare.running) { hint = false; if (WebShare.running && WebShare.step2) { kotlinx.coroutines.delay(12_000); if (!WebShare.opened) hint = true } }
    Column(Modifier.fillMaxSize()) {
        Header("Share with a phone camera", null, back)
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (!WebShare.running) {
                Section("Share")
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(withApp, { withApp = !withApp }, { Text("Network app") }, leadingIcon = { Icon(Icons.Filled.Android, null, Modifier.size(18.dp)) })
                    AssistChip({ pick.launch(arrayOf("*/*")) }, { Text(if (files.isEmpty()) "Add files" else "${files.size} file${if (files.size == 1) "" else "s"}") }, leadingIcon = { Icon(Icons.Filled.AttachFile, null, Modifier.size(18.dp)) })
                }
                Section("Who")
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(!WebShare.many, { WebShare.many = false }, { Text("One person") })
                    FilterChip(WebShare.many, { WebShare.many = true }, { Text("Many people") })
                }
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Already on the same Wi-Fi", Modifier.weight(1f)); Switch(WebShare.sameWifi, { WebShare.sameWifi = it })
                }
                Button({ WebShare.start(files, withApp) }, Modifier.fillMaxWidth().height(52.dp).padding(top = 0.dp), enabled = withApp || files.isNotEmpty(), shape = CircleShape) { Text("Start") }
            }
            if (WebShare.status.isNotEmpty() && !(WebShare.running && WebShare.url != null)) Text(WebShare.status, Modifier.padding(top = 12.dp), color = cs.onSurfaceVariant)
            val link = WebShare.url
            if (WebShare.running && link != null) {
                val wifi = WebShare.wifiQr
                val first = wifi != null && !WebShare.step2
                Text(if (first) "Step 1 of 2" else if (wifi != null) "Step 2 of 2" else "Scan to open", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.labelLarge, color = cs.primary, fontWeight = FontWeight.Bold)
                Text(if (first) "Scan to join my Wi-Fi" else "Scan to get it", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                QrBox(if (first) wifi!! else link)
                if (first) {
                    Text("${WebShare.ssid}  ·  ${WebShare.pass}", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    if (WebShare.many) Button({ WebShare.step2 = true }, Modifier.padding(top = 12.dp), shape = CircleShape) { Text("Everyone's in. Next") }
                    else { Text("Waiting for them to join…", Modifier.padding(top = 12.dp), color = cs.onSurfaceVariant); TextButton({ WebShare.step2 = true }) { Text("Skip") } }
                } else {
                    Text(when { WebShare.downloading > 0 -> "Downloading…"; WebShare.downloads > 0 -> "${WebShare.downloads} download${if (WebShare.downloads == 1) "" else "s"} done"; WebShare.opened -> "Page opened"; else -> WebShare.status.ifEmpty { "Waiting…" } },
                        Modifier.padding(top = 8.dp), color = cs.onSurfaceVariant)
                    if (hint && !WebShare.opened) Panel(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                        Column(Modifier.padding(14.dp)) {
                            Text("Not opening?", fontWeight = FontWeight.SemiBold)
                            Text("On their phone: tap Stay connected if it asks, or turn off mobile data for a moment.", style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                        }
                    }
                    if (wifi != null) TextButton({ WebShare.step2 = false }) { Text("Back") }
                }
            }
            if (WebShare.running) OutlinedButton({ WebShare.stop() }, Modifier.padding(vertical = 16.dp)) { Text("Stop sharing") }
        }
    }
}
