package com.network.app

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.delay
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

private val Teal = Color(0xFF0F9488)

private fun speed(b: Long) = when { b < 1024 -> "$b B/s"; b < 1_048_576 -> "${b / 1024} KB/s"; else -> "%.1f MB/s".format(b / 1_048_576.0) }

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun InternetSharingScreen(back: () -> Unit) {
    var browsing by remember { mutableStateOf(false) }
    if (browsing && Tether.using != null) { SharedBrowser { browsing = false }; return }
    val online = remember { Tether.internet() != null }
    var share by rememberSaveableBool(online && Tether.using == null)
    Column(Modifier.fillMaxSize()) {
        Header("Internet sharing", "Browse with a nearby device's internet", back)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
            SegmentedButton(!share, { share = false }, SegmentedButtonDefaults.itemShape(0, 2), icon = {}) { Text("Use internet") }
            SegmentedButton(share, { share = true }, SegmentedButtonDefaults.itemShape(1, 2), icon = {}) {
                Text("Share mine"); if (Tether.guests.isNotEmpty()) { Spacer(Modifier.width(6.dp)); Badge { Text("${Tether.guests.size}") } }
            }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
            if (share) ShareSide() else UseSide { browsing = true }
        }
    }
}

@Composable private fun rememberSaveableBool(initial: Boolean) = androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(initial) }

// ------------------------------------------------------------ using someone's internet
@Composable private fun UseSide(openBrowser: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val using = Tether.using
    LaunchedEffect(using) { while (using == null) { Tether.query(); delay(4000) } }
    if (Tether.ended.isNotEmpty()) StatusStrip(Icons.Filled.Info, Tether.ended, "OK") { Tether.ended = "" }
    if (using != null) {
        Tether.tick
        val link = Tether.bestLink(using)
        Spacer(Modifier.height(12.dp))
        Panel(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Avatar(Tether.usingName, 44.dp, link != null); Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Using ${Tether.usingName}'s internet", fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Small(if (link != null) "Through ${Tether.via(link)}" else "Reconnecting…", color = if (link != null) cs.secondary else cs.error)
                    }
                }
                Spacer(Modifier.height(16.dp))
                LiveMeter(Tether.rateDown, Tether.rateUp, Tether.history, Tether.sesDown.get() + Tether.sesUp.get(), "used this session")
                if (Tether.limit > 0) {
                    val used = Tether.sesDown.get() + Tether.sesUp.get()
                    LinearProgressIndicator(progress = { (used.toFloat() / Tether.limit).coerceIn(0f, 1f) }, Modifier.fillMaxWidth().padding(top = 14.dp).height(6.dp).clip(CircleShape), color = Teal, trackColor = Teal.copy(alpha = 0.15f), drawStopIndicator = {})
                    Small("${sizeText((Tether.limit - used).coerceAtLeast(0))} left of ${sizeText(Tether.limit)}", Modifier.padding(top = 6.dp))
                }
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(openBrowser, Modifier.weight(1f).height(48.dp), colors = ButtonDefaults.buttonColors(containerColor = Teal)) {
                        Icon(Icons.Filled.Language, null, Modifier.size(20.dp)); Spacer(Modifier.width(8.dp)); Text("Open browser")
                    }
                    OutlinedButton({ Tether.stopUsing() }, Modifier.height(48.dp)) { Text("Stop") }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        val ctx = LocalContext.current
        val vpnAsk = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            if (r.resultCode == android.app.Activity.RESULT_OK) NetVpn.start(ctx)
        }
        Group {
            SettingRow(Icons.Filled.Apps, "Use in all apps", if (NetVpn.running) "Other apps are using this connection" else "Let other apps use this connection too", iconTint = Teal) {
                Switch(NetVpn.running, { on ->
                    if (!on) NetVpn.stop(ctx)
                    else { val i = NetVpn.permission(ctx); if (i == null) NetVpn.start(ctx) else vpnAsk.launch(i) }
                })
            }
            SettingRow(Icons.Filled.DataSaverOn, "Data saver", "Pages load without pictures", iconTint = Teal) { Switch(Tether.dataSaver, { Tether.setSaver(it) }) }
        }
    } else {
        Section("Nearby with internet")
        val list = Tether.hosts.values.sortedByDescending { it.seen }
        if (list.isEmpty()) Empty(Icons.Filled.Language, "No one nearby has internet", "Devices show up here when they're connected to you and online.")
        else Group {
            list.forEachIndexed { i, h ->
                if (i > 0) RowDivider(76.dp)
                val link = Tether.bestLink(h.id)
                val st = Tether.asks[h.id]
                ListRow(h.name, listOfNotNull(h.net, link?.let { "via ${Tether.via(it)}" }).joinToString(" · "), leading = { Avatar(h.name, 46.dp, true) },
                    subColor = when (st) { "declined", "busy", "offline" -> cs.error; else -> cs.onSurfaceVariant }) {
                    when {
                        st == "asking" -> Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp)); Small("Waiting") }
                        !h.open -> Small("Not sharing")
                        else -> FilledTonalButton({ Tether.ask(h.id) }) { Text(if (st == null) "Ask" else "Ask again") }
                    }
                }
                when (st) {
                    "declined" -> Small("${h.name} said no", Modifier.padding(start = 76.dp, bottom = 10.dp), color = cs.error)
                    "busy" -> Small("${h.name} isn't sharing right now", Modifier.padding(start = 76.dp, bottom = 10.dp), color = cs.error)
                    "offline" -> Small("${h.name} lost their internet", Modifier.padding(start = 76.dp, bottom = 10.dp), color = cs.error)
                }
            }
        }
    }
    UsageCard("Data you've used", Tether.usedToday(), Tether.usedMonth(), Tether.usedAll())
}

// ------------------------------------------------------------ sharing this phone's internet
@Composable private fun ShareSide() {
    val cs = MaterialTheme.colorScheme
    Tether.tick
    var net by remember { mutableStateOf(Tether.internet()) }
    LaunchedEffect(Unit) { while (true) { net = Tether.internet(); delay(3000) } }
    Spacer(Modifier.height(12.dp))
    Group {
        SettingRow(if (net != null) Icons.Filled.Language else Icons.Filled.CloudOff, if (net != null) "Your internet: $net" else "This phone is offline",
            if (net != null) null else "Connect to Wi-Fi or mobile data to share", iconTint = if (net != null) Teal else cs.error) {}
        RowDivider()
        SettingRow(Icons.Filled.PersonAdd, "Let nearby devices ask", "You choose who can use it", iconTint = Teal) { Switch(Tether.allowRequests, { Tether.setAllow(it) }) }
    }
    if (Tether.guests.isNotEmpty()) {
        Spacer(Modifier.height(12.dp))
        Panel(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) { LiveMeter(Tether.rateShared, null, Tether.sharedHistory, Tether.sharedToday(), "shared today") }
        }
    }
    Section("Using your internet")
    if (Tether.guests.isEmpty()) Empty(Icons.Filled.Devices, "No one yet", "When someone nearby asks, you decide whether to let them.")
    else Group {
        Tether.guests.values.toList().forEachIndexed { i, g ->
            if (i > 0) RowDivider(76.dp)
            val link = Tether.bestLink(g.id)
            ListRow(g.name, listOf(if (link != null) "via ${Tether.via(link)}" else "Not connected", speed(g.rate),
                sizeText(g.used()) + if (g.limit > 0) " of ${sizeText(g.limit)}" else "").joinToString(" · "), leading = { Avatar(g.name, 46.dp, link != null) }) {
                TextButton({ Tether.stopGuest(g.id) }) { Text("Stop", color = cs.error) }
            }
        }
    }
    UsageCard("Data you've shared", Tether.sharedToday(), Tether.sharedMonth(), Tether.sharedAll())
}

// ------------------------------------------------------------ pieces
/** Big live speed, a one-minute graph and a running total. */
@Composable private fun LiveMeter(down: Long, up: Long?, hist: List<Long>, total: Long, totalLabel: String) {
    val cs = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.Bottom) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.ArrowDownward, null, Modifier.size(18.dp), tint = Teal)
                Text(speed(down), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            }
            if (up != null) Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.ArrowUpward, null, Modifier.size(14.dp), tint = cs.onSurfaceVariant); Small(speed(up))
            }
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(sizeText(total), style = MaterialTheme.typography.titleMedium)
            Small(totalLabel)
        }
    }
    Spark(hist, Modifier.fillMaxWidth().height(56.dp).padding(top = 10.dp))
}

@Composable private fun Spark(values: List<Long>, modifier: Modifier) {
    val grid = MaterialTheme.colorScheme.outlineVariant
    Canvas(modifier) {
        drawLine(grid, Offset(0f, size.height), Offset(size.width, size.height), 1f)
        if (values.size < 2) return@Canvas
        val n = 60; val peak = (values.maxOrNull() ?: 1L).coerceAtLeast(1024L).toFloat()
        val dx = size.width / (n - 1); val start = n - values.size
        val p = Path(); val fill = Path()
        values.forEachIndexed { i, v ->
            val x = (start + i) * dx; val y = size.height - (v / peak) * (size.height - 4f)
            if (i == 0) { p.moveTo(x, y); fill.moveTo(x, size.height); fill.lineTo(x, y) } else { p.lineTo(x, y); fill.lineTo(x, y) }
        }
        fill.lineTo((start + values.size - 1) * dx, size.height); fill.close()
        drawPath(fill, Brush.verticalGradient(listOf(Teal.copy(alpha = 0.28f), Teal.copy(alpha = 0f))))
        drawPath(p, Teal, style = Stroke(width = 2.5f, cap = StrokeCap.Round))
    }
}

@Composable private fun UsageCard(title: String, today: Long, month: Long, all: Long) {
    Section(title)
    Group {
        Row(Modifier.padding(vertical = 14.dp)) {
            listOf("Today" to today, "This month" to month, "All time" to all).forEach { (l, v) ->
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(sizeText(v), style = MaterialTheme.typography.titleMedium); Small(l)
                }
            }
        }
    }
}

/** Shown anywhere in the app when someone asks to use this phone's internet. */
@Composable fun InternetSharePrompt() {
    val r = Tether.requests.firstOrNull() ?: return
    var limit by remember(r) { mutableLongStateOf(0L) }
    AlertDialog(onDismissRequest = {}, icon = { Icon(Icons.Filled.Language, null, tint = Teal) },
        title = { Text("${r.name} wants to use your internet") },
        text = {
            Column {
                Text("They'll browse through this phone${Tether.internet()?.let { " ($it)" } ?: ""}. You can stop it any time.")
                Text("Data limit", Modifier.padding(top = 16.dp, bottom = 6.dp), style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(0L to "None", 100L shl 20 to "100 MB", 500L shl 20 to "500 MB", 1L shl 30 to "1 GB").forEach { (v, l) ->
                        FilterChip(limit == v, { limit = v }, label = { Text(l) })
                    }
                }
            }
        },
        confirmButton = { TextButton({ Tether.allow(r, limit) }) { Text("Allow") } },
        dismissButton = { TextButton({ Tether.decline(r) }) { Text("Decline") } })
}

// ------------------------------------------------------------ the browser
@SuppressLint("SetJavaScriptEnabled")
@Composable private fun SharedBrowser(close: () -> Unit) {
    val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme; val focus = LocalFocusManager.current
    val supported = remember { WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE) }
    var proxied by remember { mutableStateOf(false) }
    var web by remember { mutableStateOf<WebView?>(null) }
    var address by remember { mutableStateOf("") }
    var progress by remember { mutableIntStateOf(0) }
    var canBack by remember { mutableStateOf(false) }; var canFwd by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    // every page this browser loads goes through the proxy, and from there through the other device's internet
    DisposableEffect(Unit) {
        val port = Tether.startProxy()
        if (supported) ProxyController.getInstance().setProxyOverride(ProxyConfig.Builder().addProxyRule("127.0.0.1:$port").build(), { it.run() }) { proxied = true }
        onDispose { if (supported) ProxyController.getInstance().clearProxyOverride({ it.run() }) {} ; web?.destroy() }
    }
    LaunchedEffect(Tether.using) { if (Tether.using == null) close() }
    BackHandler { if (web?.canGoBack() == true) web?.goBack() else close() }
    LaunchedEffect(Tether.dataSaver) { web?.settings?.blockNetworkImage = Tether.dataSaver }
    fun go(t: String) {
        val s = t.trim(); if (s.isEmpty()) return
        val url = when {
            s.startsWith("http://") || s.startsWith("https://") -> s
            !s.contains(' ') && s.contains('.') -> "https://$s"
            else -> "https://duckduckgo.com/?q=" + java.net.URLEncoder.encode(s, "UTF-8")
        }
        web?.loadUrl(url); focus.clearFocus()
    }
    Column(Modifier.fillMaxSize()) {
        Surface(color = cs.surface) {
            Column {
                Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 4.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(close) { Icon(Icons.Filled.Close, "Close browser") }
                    TextField(address, { address = it }, Modifier.weight(1f).heightIn(min = 46.dp), singleLine = true, shape = CircleShape,
                        placeholder = { Text("Search or type an address") },
                        leadingIcon = { Icon(if (address.startsWith("https://")) Icons.Filled.Lock else Icons.Filled.Search, null, Modifier.size(18.dp)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onGo = { go(address) }),
                        textStyle = MaterialTheme.typography.bodyMedium,
                        colors = TextFieldDefaults.colors(focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent, focusedContainerColor = cs.surfaceVariant, unfocusedContainerColor = cs.surfaceVariant))
                    Box {
                        IconButton({ menu = true }) { Icon(Icons.Filled.MoreVert, "More") }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem({ Text("Back") }, { web?.goBack(); menu = false }, enabled = canBack, leadingIcon = { Icon(Icons.AutoMirrored.Filled.ArrowBack, null) })
                            DropdownMenuItem({ Text("Forward") }, { web?.goForward(); menu = false }, enabled = canFwd, leadingIcon = { Icon(Icons.AutoMirrored.Filled.ArrowForward, null) })
                            DropdownMenuItem({ Text("Reload") }, { web?.reload(); menu = false }, leadingIcon = { Icon(Icons.Filled.Refresh, null) })
                            DropdownMenuItem({ Text(if (Tether.dataSaver) "Data saver: on" else "Data saver: off") }, { Tether.setSaver(!Tether.dataSaver); menu = false }, leadingIcon = { Icon(Icons.Filled.DataSaverOn, null) })
                            DropdownMenuItem({ Text("Stop using ${Tether.usingName}'s internet") }, { menu = false; Tether.stopUsing() }, leadingIcon = { Icon(Icons.Filled.LinkOff, null) })
                        }
                    }
                }
                if (progress in 1..99) LinearProgressIndicator(progress = { progress / 100f }, Modifier.fillMaxWidth().height(2.dp), color = Teal, trackColor = Color.Transparent, drawStopIndicator = {})
                else HorizontalDivider(color = cs.outlineVariant)
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                !supported -> Empty(Icons.Filled.SystemUpdate, "Update Android System WebView", "The browser needs a newer version from the Play Store.")
                !proxied -> CircularProgressIndicator(Modifier.align(Alignment.Center), color = Teal)
                else -> AndroidView(factory = { c ->
                    WebView(c).apply {
                        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                        settings.javaScriptEnabled = true; settings.domStorageEnabled = true; settings.loadWithOverviewMode = true; settings.useWideViewPort = true
                        settings.builtInZoomControls = true; settings.displayZoomControls = false; settings.blockNetworkImage = Tether.dataSaver
                        webViewClient = object : WebViewClient() {
                            override fun onPageStarted(v: WebView, url: String?, f: Bitmap?) { address = url ?: ""; canBack = v.canGoBack(); canFwd = v.canGoForward() }
                            override fun onPageFinished(v: WebView, url: String?) { address = url ?: ""; canBack = v.canGoBack(); canFwd = v.canGoForward() }
                        }
                        webChromeClient = object : WebChromeClient() { override fun onProgressChanged(v: WebView, p: Int) { progress = p } }
                        setDownloadListener { url, ua, cd, mime, _ -> download(c, url, ua, cd, mime) }
                        loadUrl("https://duckduckgo.com/"); web = this
                    }
                }, modifier = Modifier.fillMaxSize())
            }
        }
        // live data use, always in view
        Tether.tick
        Surface(color = cs.surface) {
            Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.ArrowDownward, null, Modifier.size(14.dp), tint = Teal); Small(speed(Tether.rateDown), Modifier.padding(end = 10.dp))
                Icon(Icons.Filled.ArrowUpward, null, Modifier.size(14.dp), tint = cs.onSurfaceVariant); Small(speed(Tether.rateUp))
                Spacer(Modifier.weight(1f))
                val link = Tether.using?.let { Tether.bestLink(it) }
                Small("${sizeText(Tether.sesDown.get() + Tether.sesUp.get())} · ${Tether.usingName}${link?.let { " · ${Tether.via(it)}" } ?: " · reconnecting"}", maxLines1 = true)
            }
        }
    }
}

@Composable private fun Small(text: String, modifier: Modifier = Modifier, maxLines1: Boolean) =
    Text(text, modifier, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = if (maxLines1) 1 else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis)

/** Downloads go through the same shared connection and are saved in Networkapp/Downloads. */
private fun download(c: android.content.Context, url: String, ua: String?, cd: String?, mime: String?) {
    val name = URLUtil.guessFileName(url, cd, mime)
    toast(c, "Downloading $name")
    Thread {
        val msg = try {
            val conn = URL(url).openConnection(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", Tether.startProxy()))) as HttpURLConnection
            ua?.let { conn.setRequestProperty("User-Agent", it) }
            CookieManager.getInstance().getCookie(url)?.let { conn.setRequestProperty("Cookie", it) }
            conn.connectTimeout = 30_000; conn.readTimeout = 60_000
            val f = File(c.cacheDir, "dl_$name")
            conn.inputStream.use { i -> f.outputStream().use { i.copyTo(it, 65536) } }
            val pub = Net.publicCopy(f, name, "", "Downloads"); f.delete()
            if (pub.isNotEmpty()) "Saved $name" else "Couldn't save $name"
        } catch (_: Exception) { "Download failed" }
        android.os.Handler(android.os.Looper.getMainLooper()).post { toast(c, msg) }
    }.start()
}
