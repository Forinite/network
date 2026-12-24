package com.network.app

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.google.android.gms.common.api.ResolvableApiException
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.LocationSettingsRequest
import com.google.android.gms.location.Priority
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Something a feature needs switched on (or, for the hotspot, off). */
enum class Need(val title: String, val icon: ImageVector) {
    NEARBY("Allow nearby devices", Icons.Filled.NearMe),
    BLUETOOTH("Turn on Bluetooth", Icons.Filled.Bluetooth),
    WIFI("Turn on Wi-Fi", Icons.Filled.Wifi),
    LOCATION("Turn on location", Icons.Filled.LocationOn),
    MIC("Allow the microphone", Icons.Filled.Mic),
    FILES("Allow access to files", Icons.Filled.Folder),
    NO_HOTSPOT("Turn off hotspot", Icons.Filled.WifiTethering),
}

object Needs {
    /** Bumped whenever a radio or permission may have changed; read it in a composable to re-check. */
    var tick by mutableIntStateOf(0)
    private fun granted(c: Context, p: String) = ContextCompat.checkSelfPermission(c, p) == PackageManager.PERMISSION_GRANTED
    fun radioPerms(c: Context) = missing(c).none { it != Manifest.permission.POST_NOTIFICATIONS && it != Manifest.permission.WRITE_EXTERNAL_STORAGE }
    fun hotspotOn(c: Context): Boolean = try {
        val wm = c.applicationContext.getSystemService(WifiManager::class.java)
        wm.javaClass.getDeclaredMethod("isWifiApEnabled").apply { isAccessible = true }.invoke(wm) as Boolean
    } catch (_: Throwable) { false }

    fun met(c: Context, n: Need): Boolean = when (n) {
        Need.NEARBY -> radioPerms(c)
        Need.BLUETOOTH -> Net.btOn()
        Need.WIFI -> wifiOn(c)
        Need.LOCATION -> locOn(c)
        Need.MIC -> granted(c, Manifest.permission.RECORD_AUDIO)
        Need.FILES -> rootOk()
        Need.NO_HOTSPOT -> !hotspotOn(c)
    }
    fun unmet(c: Context, l: List<Need>) = l.filter { !met(c, it) }

    /** What finding people needs. */
    val core = listOf(Need.NEARBY, Need.BLUETOOTH, Need.LOCATION)
    /** What a direct Wi-Fi link (Wi-Fi Direct, fast transfers) needs on this Android version. */
    fun direct(): List<Need> = listOf(Need.NEARBY, Need.WIFI) + (if (Build.VERSION.SDK_INT < 33) listOf(Need.LOCATION) else emptyList()) + Need.NO_HOTSPOT
}

/** Ask for [needs]; [then] runs once they're all met (straight away if they already are). */
class NeedsGate(val ask: (needs: List<Need>, why: String, then: () -> Unit) -> Unit, val fix: (Need) -> Unit = {})
val LocalNeeds = staticCompositionLocalOf { NeedsGate({ _, _, then -> then() }) }

private class NeedReq(val needs: List<Need>, val why: String, val then: () -> Unit)
private var askedNearby = false
private var askedMic = false

/**
 * Wraps the app. Shows a small sheet listing what's off, with one button that switches each thing on in turn
 * (system dialogs where Android has them: Bluetooth, location, the Wi-Fi panel), then carries on with the action.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun NeedsHost(content: @Composable () -> Unit) {
    val ctx = LocalContext.current; val scope = rememberCoroutineScope()
    var req by remember { mutableStateOf<NeedReq?>(null) }
    var chain by remember { mutableStateOf(false) }
    var tried by remember { mutableStateOf(setOf<Need>()) }
    fun bump() { Needs.tick++ }
    fun later() { scope.launch { delay(1200); bump(); delay(2000); bump() } }

    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val o = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) bump() }
        owner.lifecycle.addObserver(o); onDispose { owner.lifecycle.removeObserver(o) }
    }
    DisposableEffect(Unit) {
        val r = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { bump(); if (i.action == BluetoothAdapter.ACTION_STATE_CHANGED) startNet(ctx) } }
        val f = IntentFilter().apply { addAction(BluetoothAdapter.ACTION_STATE_CHANGED); addAction(WifiManager.WIFI_STATE_CHANGED_ACTION); addAction(android.location.LocationManager.PROVIDERS_CHANGED_ACTION) }
        ContextCompat.registerReceiver(ctx, r, f, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { try { ctx.unregisterReceiver(r) } catch (_: Exception) {} }
    }

    val perms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { startNet(ctx); bump() }
    val one = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { bump() }
    val act = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { startNet(ctx); bump(); later() }
    val sender = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { bump(); later() }

    fun open(i: Intent, fallback: Intent? = null) {
        try { act.launch(i) } catch (_: Exception) { try { fallback?.let { act.launch(it) } } catch (_: Exception) {} }
    }
    fun appSettings() = open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ctx.packageName)))
    fun fix(n: Need) {
        tried = tried + n
        when (n) {
            Need.NEARBY -> if (askedNearby) appSettings() else { askedNearby = true; perms.launch(needed()) }
            Need.BLUETOOTH ->
                if (Build.VERSION.SDK_INT >= 31 && ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                    if (askedNearby) appSettings() else { askedNearby = true; perms.launch(needed()) }
                } else open(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            Need.WIFI ->
                if (Build.VERSION.SDK_INT < 29) {
                    @Suppress("DEPRECATION") try { ctx.applicationContext.getSystemService(WifiManager::class.java).isWifiEnabled = true } catch (_: Exception) {}
                    later()
                } else open(Intent(Settings.Panel.ACTION_WIFI), Intent(Settings.ACTION_WIFI_SETTINGS))
            Need.LOCATION -> {
                val r = LocationSettingsRequest.Builder().addLocationRequest(LocationRequest.Builder(Priority.PRIORITY_BALANCED_POWER_ACCURACY, 10_000).build()).setAlwaysShow(true).build()
                try {
                    LocationServices.getSettingsClient(ctx).checkLocationSettings(r)
                        .addOnSuccessListener { bump() }
                        .addOnFailureListener { e ->
                            if (e is ResolvableApiException) try { sender.launch(IntentSenderRequest.Builder(e.resolution).build()) } catch (_: Exception) { open(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
                            else open(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                        }
                } catch (_: Exception) { open(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
            }
            Need.MIC -> if (askedMic) appSettings() else { askedMic = true; one.launch(Manifest.permission.RECORD_AUDIO) }
            Need.FILES ->
                if (Build.VERSION.SDK_INT >= 30) open(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + ctx.packageName)), Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                else one.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            Need.NO_HOTSPOT -> open(Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings"), Intent(Settings.ACTION_WIRELESS_SETTINGS))
        }
    }

    val gate = remember {
        NeedsGate({ needs, why, then ->
            if (Needs.unmet(ctx, needs).isEmpty()) then() else { tried = emptySet(); chain = false; req = NeedReq(needs, why, then) }
        }, { n -> fix(n) })
    }
    CompositionLocalProvider(LocalNeeds provides gate) { content() }

    val r = req ?: return
    val t = Needs.tick
    val left = remember(t, r) { Needs.unmet(ctx, r.needs) }
    LaunchedEffect(left, chain) {
        if (left.isEmpty()) { req = null; chain = false; r.then(); return@LaunchedEffect }
        if (chain) { val n = left.first(); if (n !in tried) fix(n) else chain = false }
    }
    if (left.isEmpty()) return
    val cs = MaterialTheme.colorScheme
    ModalBottomSheet(onDismissRequest = { req = null; chain = false }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = cs.surface) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 24.dp)) {
            Text(r.why, style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(16.dp))
            left.forEach { n ->
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconTile(n.icon, cs.primaryContainer, cs.primary, 40.dp); Spacer(Modifier.width(14.dp))
                    Text(n.title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                    TextButton({ chain = false; fix(n) }) { Text(if (n == Need.NO_HOTSPOT) "Open" else if (n == Need.NEARBY || n == Need.MIC || n == Need.FILES) "Allow" else "Turn on") }
                }
            }
            Spacer(Modifier.height(16.dp))
            Button({ tried = emptySet(); chain = true }, Modifier.fillMaxWidth().height(52.dp)) { Text(if (left.size > 1) "Turn on all" else left.first().title) }
            TextButton({ req = null; chain = false }, Modifier.fillMaxWidth()) { Text("Not now") }
        }
    }
}
