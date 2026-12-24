package com.network.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import org.json.JSONObject
import java.io.File

/**
 * Newer versions of Network seen on connected devices. A version is fetched from that device only when the user asks, checked
 * (same app, same signature, really newer) and then handed to Android's own installer, which asks for confirmation.
 */
object Updates {
    class Entry(val from: String, val name: String)
    val entries = mutableStateMapOf<Int, Entry>()
    var prompt by mutableStateOf<Int?>(null)
    var status by mutableStateOf("")
    var fileTick by mutableIntStateOf(0)
    private var current = 0
    private var wantedFrom = ""
    private var wantedVersion = 0
    private var wantedAt = 0L
    private var loaded = false
    private val prefs get() = Net.app.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private fun dir() = File(Net.app.filesDir, "updates").apply { mkdirs() }
    fun apk(v: Int) = File(dir(), "$v.apk")

    fun version(): Int {
        if (current == 0) current = PackageInfoCompat.getLongVersionCode(Net.app.packageManager.getPackageInfo(Net.app.packageName, 0)).toInt()
        return current
    }

    fun load() {
        if (loaded) return
        loaded = true
        try {
            val o = JSONObject(prefs.getString("seen", "{}")!!)
            o.keys().forEach { k -> val v = k.toInt(); if (v > version()) entries[v] = Entry(o.getJSONObject(k).getString("from"), o.getJSONObject(k).getString("name")) }
            dir().listFiles()?.forEach { if ((it.nameWithoutExtension.toIntOrNull() ?: 0) <= version()) it.delete() }
        } catch (_: Exception) {}
    }
    private fun save() {
        val o = JSONObject(); entries.forEach { (v, e) -> o.put("$v", JSONObject().put("from", e.from).put("name", e.name)) }
        prefs.edit().putString("seen", o.toString()).apply()
    }

    /** A connected device says it runs version [v]. */
    fun seen(id: String, name: String, v: Int) {
        load()
        if (v <= version()) return
        val old = entries[v]
        if (old == null || (old.from != id && !Mesh.reachable().containsKey(old.from))) { entries[v] = Entry(id, name); save() }
        if (!prefs.getBoolean("asked$v", false)) {
            prefs.edit().putBoolean("asked$v", true).apply(); prompt = v
            Net.notify("Update available", "$name has a newer version of Network")
        }
    }

    fun request(v: Int) {
        val e = entries[v] ?: return
        if (HighSpeed.busy) { status = "Wait for the current transfer to finish"; return }
        wantedFrom = e.from; wantedVersion = v; wantedAt = System.currentTimeMillis()
        status = if (Mesh.sendData(e.from, JSONObject().put("k", "upd").put("v", v))) "Asking ${e.name} for version 1.$v…" else "${e.name} isn't connected right now"
    }
    fun expecting(from: String, v: Int) = from == wantedFrom && v == wantedVersion && System.currentTimeMillis() - wantedAt < 60_000

    fun onData(src: String, o: JSONObject) {
        if (o.optBoolean("no")) { if (src == wantedFrom) status = "They're busy. Try again in a moment"; return }
        if (o.optInt("v") == version() && !HighSpeed.busy) HighSpeed.sendApp(src, version())
        else Mesh.sendData(src, JSONObject().put("k", "upd").put("no", true))
    }

    /** Called (main thread) when the APK has arrived. Keeps it only if it is a genuine newer Network. */
    @Suppress("DEPRECATION")
    fun downloaded(f: File, v: Int) {
        val pm = Net.app.packageManager
        val info = pm.getPackageArchiveInfo(f.absolutePath, PackageManager.GET_SIGNATURES)
        val mine = pm.getPackageInfo(Net.app.packageName, PackageManager.GET_SIGNATURES).signatures
        val theirs = info?.signatures
        // (some phones can't read the signature of a file; Android's installer still refuses a different one)
        val genuine = info != null && info.packageName == Net.app.packageName && PackageInfoCompat.getLongVersionCode(info) > version() &&
            (theirs == null || mine == null || theirs.toSet() == mine.toSet())
        if (genuine && (f.renameTo(apk(v)) || runCatching { f.copyTo(apk(v), true); f.delete() }.isSuccess)) {
            status = "Downloaded. Tap Install"; prompt = v
        } else { f.delete(); status = "That file isn't a valid newer Network app, so it was removed" }
        fileTick++
    }

    fun install(c: Context, v: Int) {
        if (!c.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(c, "Allow Network to install updates, then tap Install again", Toast.LENGTH_LONG).show()
            c.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${c.packageName}")))
            return
        }
        Net.flush()
        val u = FileProvider.getUriForFile(c, "${c.packageName}.fileprovider", apk(v))
        c.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

@Composable fun UpdatePrompt() {
    val v = Updates.prompt ?: return
    val ctx = LocalContext.current; val e = Updates.entries[v]
    val have = Updates.fileTick >= 0 && Updates.apk(v).exists()
    AlertDialog(onDismissRequest = { Updates.prompt = null }, title = { Text("Network 1.$v is available") },
        text = { Text(if (have) "It's downloaded and ready to install." else "${e?.name ?: "A connected device"} has a newer version. Get it from them now?") },
        confirmButton = { TextButton({ Updates.prompt = null; if (have) Updates.install(ctx, v) else Updates.request(v) }) { Text(if (have) "Install" else "Update") } },
        dismissButton = { TextButton({ Updates.prompt = null }) { Text("Later") } })
}

@Composable fun UpdatesScreen(back: () -> Unit) {
    val ctx = LocalContext.current; val tick = Updates.fileTick + Net.ver
    val people = Mesh.reachable()
    Column(Modifier.fillMaxSize()) {
        Header("Updates", "This phone runs 1.${Updates.version()}", back)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            if (Updates.entries.isEmpty()) Empty(Icons.Filled.SystemUpdate, "You're up to date", "Newer versions show up here when someone nearby has one.")
            Updates.entries.entries.sortedByDescending { it.key }.forEach { (v, e) ->
                val have = tick >= 0 && Updates.apk(v).exists()
                Panel(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Column(Modifier.padding(14.dp)) {
                        Text("Version 1.$v", fontWeight = FontWeight.Bold)
                        Text(if (have) "Downloaded" else "From ${e.name} · ${if (e.from in people) "connected" else "not connected"}", style = MaterialTheme.typography.bodySmall)
                        Button({ if (have) Updates.install(ctx, v) else Updates.request(v) }, Modifier.padding(top = 8.dp), enabled = have || e.from in people) { Text(if (have) "Install" else "Update") }
                    }
                }
            }
            if (Updates.status.isNotEmpty()) Text(Updates.status, Modifier.padding(top = 8.dp))
            Transfers()
        }
    }
}
