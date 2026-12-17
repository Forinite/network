package com.network.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

/** One QR code for the picked files: everyone who scans it with Network gets them, until sharing is stopped. */
@Composable fun QrShareScreen(back: () -> Unit) {
    val v = Net.ver; val cs = MaterialTheme.colorScheme
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val ctx = LocalContext.current
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) { busy = true; error = ""; Net.shareWithNetwork(uris) { r -> busy = false; if (r.isEmpty()) error = "Couldn't read those files" } }
    }
    val scan = rememberLauncherForActivityResult(ScanContract()) { res ->
        res.contents?.let { Toast.makeText(ctx, Net.collect(it), Toast.LENGTH_LONG).show() }
    }
    Column(Modifier.fillMaxSize()) {
        Header("Share by QR", null, back)
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            val _v = Net.ver
            item {
                Button({ pick.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth(), enabled = !busy) { Text(if (busy) "Preparing…" else "Choose files to share") }
                OutlinedButton({ scan.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setPrompt("Scan a Network QR code").setBeepEnabled(false).setOrientationLocked(false)) }, Modifier.fillMaxWidth()) { Text("Scan to receive") }
                if (error.isNotEmpty()) Text(error, color = cs.error)
            }
            items(Net.qrSets().asReversed(), key = { it.first().getString("fid") }) { set ->
                val fid = set.first().getString("fid")
                val img = remember(fid, set.size) { qr(Net.qrText(fid)) }
                Panel(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(set.joinToString(", ") { it.getString("name") }, fontWeight = FontWeight.SemiBold, maxLines = 2)
                        Image(img, "QR code", Modifier.padding(vertical = 8.dp).size(260.dp).background(Color.White).padding(8.dp))
                        Text("Everyone scans this with Network's scanner", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                        TextButton({ Net.stopQrSet(fid) }) { Text("Stop sharing") }
                    }
                }
            }
        }
    }
}
