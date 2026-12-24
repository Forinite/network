package com.network.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.location.LocationManager
import android.os.Build
import android.os.Environment
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.location.LocationManagerCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

// ---------------------------------------------------------------- theme
private val LightC = lightColorScheme(
    primary = Color(0xFF2952CC), onPrimary = Color.White, primaryContainer = Color(0xFFE6ECFB), onPrimaryContainer = Color(0xFF10245E),
    secondary = Color(0xFF0E9F94), onSecondary = Color.White, secondaryContainer = Color(0xFFD9F3F0), onSecondaryContainer = Color(0xFF064E48),
    tertiary = Color(0xFFB45309), tertiaryContainer = Color(0xFFFFF1DC), onTertiaryContainer = Color(0xFF7A4600),
    background = Color(0xFFF5F6F8), onBackground = Color(0xFF0F172A), surface = Color.White, onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFEEF0F4), onSurfaceVariant = Color(0xFF5F6B7E), outline = Color(0xFFC9CED8), outlineVariant = Color(0xFFE3E6EC),
    error = Color(0xFFD92D20), errorContainer = Color(0xFFFDECEA), onErrorContainer = Color(0xFF7A1A12),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color.White, surfaceContainer = Color.White,
    surfaceContainerHigh = Color.White, surfaceContainerHighest = Color(0xFFEEF0F4))
private val DarkC = darkColorScheme(
    primary = Color(0xFF8FAEFF), onPrimary = Color(0xFF0B1F55), primaryContainer = Color(0xFF1F3A86), onPrimaryContainer = Color(0xFFDCE5FF),
    secondary = Color(0xFF4FD1C5), onSecondary = Color(0xFF003733), secondaryContainer = Color(0xFF0B4A45), onSecondaryContainer = Color(0xFFD3F4F0),
    tertiary = Color(0xFFFBBF77), tertiaryContainer = Color(0xFF3D2A0A), onTertiaryContainer = Color(0xFFFFD9A8),
    background = Color(0xFF0B0F17), onBackground = Color(0xFFE8ECF3), surface = Color(0xFF121826), onSurface = Color(0xFFE8ECF3),
    surfaceVariant = Color(0xFF1C2333), onSurfaceVariant = Color(0xFF9AA6BA), outline = Color(0xFF3A4560), outlineVariant = Color(0xFF263045),
    error = Color(0xFFFF8A80), errorContainer = Color(0xFF4A1612), onErrorContainer = Color(0xFFFFDAD5),
    surfaceContainerLowest = Color(0xFF0B0F17), surfaceContainerLow = Color(0xFF0F1420), surfaceContainer = Color(0xFF121826),
    surfaceContainerHigh = Color(0xFF182033), surfaceContainerHighest = Color(0xFF1C2333))

@Composable fun NetTheme(content: @Composable () -> Unit) {
    val base = Typography()
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) DarkC else LightC,
        typography = base.copy(
            headlineSmall = base.headlineSmall.copy(fontWeight = FontWeight.Bold),
            titleLarge = base.titleLarge.copy(fontWeight = FontWeight.SemiBold, fontSize = 20.sp),
            titleMedium = base.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            labelLarge = base.labelLarge.copy(fontWeight = FontWeight.SemiBold)),
        shapes = Shapes(small = RoundedCornerShape(10.dp), medium = RoundedCornerShape(16.dp), large = RoundedCornerShape(24.dp)), content = content)
}

val Online = Color(0xFF22C55E)
val Away = Color(0xFFA0AEC0)
private val palette = listOf(0xFF2563EB, 0xFF0E9F94, 0xFF7C3AED, 0xFFD97706, 0xFFDB2777, 0xFF059669, 0xFF4F46E5).map { Color(it) }
fun tint(name: String) = palette[(name.hashCode() and 0x7fffffff) % palette.size]

// ---------------------------------------------------------------- helpers
fun needed(): Array<String> {
    val l = mutableListOf<String>()
    if (Build.VERSION.SDK_INT >= 31) l += listOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
    if (Build.VERSION.SDK_INT <= 28) l += Manifest.permission.WRITE_EXTERNAL_STORAGE
    l += Manifest.permission.ACCESS_COARSE_LOCATION
    l += Manifest.permission.ACCESS_FINE_LOCATION
    if (Build.VERSION.SDK_INT >= 33) l += listOf(Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.POST_NOTIFICATIONS)
    return l.toTypedArray()
}
fun missing(c: Context) = needed().filter { ContextCompat.checkSelfPermission(c, it) != PackageManager.PERMISSION_GRANTED }
fun locOn(c: Context) = try { LocationManagerCompat.isLocationEnabled(c.getSystemService(LocationManager::class.java)) } catch (_: Exception) { true }
fun wifiOn(c: Context) = try { c.applicationContext.getSystemService(android.net.wifi.WifiManager::class.java).isWifiEnabled } catch (_: Exception) { true }
/** The Wi-Fi link starts even without permissions; Bluetooth / Nearby join in once they're allowed (Net.start checks). */
fun startNet(c: Context) {
    if (Net.myName.isBlank()) return
    try { c.startForegroundService(Intent(c, NetService::class.java)) } catch (_: Exception) {}
    try { Net.start() } catch (_: Exception) {}
}
fun rootOk() = Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()
/** Read inside a composable so it re-draws whenever Net changes. */
@Composable inline fun rv(): Int = Net.ver
fun fmt(t: Long): String = SimpleDateFormat("d MMM HH:mm", Locale.getDefault()).format(Date(t))
fun clock(t: Long): String = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(t))
fun ago(t: Long): String {
    val d = System.currentTimeMillis() - t
    return when { d < 60_000 -> "now"; d < 3_600_000 -> "${d / 60_000}m"; d < 86_400_000 -> clock(t); d < 7 * 86_400_000L -> SimpleDateFormat("EEE", Locale.getDefault()).format(Date(t)); else -> SimpleDateFormat("d MMM", Locale.getDefault()).format(Date(t)) }
}
fun dayLabel(t: Long): String {
    val c = Calendar.getInstance(); val now = Calendar.getInstance(); c.timeInMillis = t
    fun same(a: Calendar, b: Calendar) = a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
    if (same(c, now)) return "Today"
    now.add(Calendar.DAY_OF_YEAR, -1); if (same(c, now)) return "Yesterday"
    return SimpleDateFormat("EEEE, d MMMM", Locale.getDefault()).format(Date(t))
}
fun qr(s: String): ImageBitmap {
    val m = QRCodeWriter().encode(s, BarcodeFormat.QR_CODE, 600, 600)
    val b = Bitmap.createBitmap(600, 600, Bitmap.Config.ARGB_8888)
    for (x in 0 until 600) for (y in 0 until 600) b.setPixel(x, y, if (m[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
    return b.asImageBitmap()
}
fun sizeText(b: Long) = when { b < 1024 -> "$b B"; b < 1_048_576 -> "${b / 1024} KB"; b < 1_073_741_824 -> "%.1f MB".format(b / 1_048_576.0); else -> "%.2f GB".format(b / 1_073_741_824.0) }
fun openFile(ctx: Context, path: String) {
    try {
        val f = File(path); val u = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", f)
        ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, Net.mime(f.name.substringAfter('_')))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: Exception) { Toast.makeText(ctx, "No app can open this file", Toast.LENGTH_SHORT).show() }
}
fun toast(c: Context, s: String) = Toast.makeText(c, s, Toast.LENGTH_SHORT).show()
fun fileIcon(name: String): ImageVector {
    val m = Net.mime(name)
    return when {
        m.startsWith("image/") -> Icons.Filled.Image
        m.startsWith("video/") -> Icons.Filled.Movie
        m.startsWith("audio/") -> Icons.Filled.MusicNote
        m == "application/pdf" -> Icons.Filled.PictureAsPdf
        name.endsWith(".apk", true) -> Icons.Filled.Android
        m.contains("zip") || m.contains("compressed") -> Icons.Filled.FolderZip
        else -> Icons.Filled.Description
    }
}
/** A small picture of an image file, decoded off the main thread. */
@Composable fun rememberThumb(path: String?, px: Int = 640): ImageBitmap? {
    val b by produceState<ImageBitmap?>(null, path) {
        value = if (path.isNullOrEmpty()) null else withContext(Dispatchers.IO) {
            try {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(path, o)
                var s = 1; while (o.outWidth / (s * 2) >= px && o.outHeight / (s * 2) >= px / 2) s *= 2
                BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = s })?.asImageBitmap()
            } catch (_: Throwable) { null }
        }
    }
    return b
}

// ---------------------------------------------------------------- building blocks
@Composable fun Avatar(name: String, size: Dp = 44.dp, online: Boolean? = null) {
    Box(Modifier.size(size)) {
        Box(Modifier.fillMaxSize().clip(CircleShape).background(tint(name)), contentAlignment = Alignment.Center) {
            Text(name.trim().take(1).uppercase().ifEmpty { "?" }, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = (size.value * 0.4f).sp)
        }
        if (online == true) Box(Modifier.size(size / 3.4f).align(Alignment.BottomEnd).clip(CircleShape)
            .background(MaterialTheme.colorScheme.surface).padding(2.dp).clip(CircleShape).background(Online))
    }
}

/** Groups are rounded squares; media rooms carry a note. */
@Composable fun GroupAvatar(name: String, audio: Boolean = false, size: Dp = 48.dp) {
    Box(Modifier.size(size).clip(RoundedCornerShape(size * 0.3f)).background(if (audio) Color(0xFF7C3AED) else tint(name)), contentAlignment = Alignment.Center) {
        if (audio) Icon(Icons.Filled.MusicNote, null, Modifier.size(size * 0.5f), tint = Color.White)
        else Text(name.trim().take(1).uppercase().ifEmpty { "#" }, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = (size.value * 0.4f).sp)
    }
}

@Composable fun IconTile(icon: ImageVector, bg: Color, fg: Color, size: Dp = 40.dp) {
    Box(Modifier.size(size).clip(RoundedCornerShape(size * 0.3f)).background(bg), contentAlignment = Alignment.Center) { Icon(icon, null, Modifier.size(size * 0.55f), tint = fg) }
}

@Composable fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Card(modifier, shape = MaterialTheme.shapes.medium, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(0.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), content = content)
}

/** Top bar for inner screens. */
@Composable fun Header(title: String, sub: String? = null, back: (() -> Unit)? = null, trailing: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().statusBarsPadding().heightIn(min = 60.dp).padding(horizontal = 4.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        if (back != null) IconButton(back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } else Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f).padding(start = 4.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sub != null) Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        trailing()
        Spacer(Modifier.width(4.dp))
    }
}

/** Big title at the top of each main tab. */
@Composable fun TabTitle(title: String, trailing: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().statusBarsPadding().padding(start = 20.dp, end = 12.dp, top = 14.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        trailing()
    }
}

@Composable fun Section(text: String) =
    Text(text, Modifier.padding(start = 4.dp, top = 20.dp, bottom = 8.dp), style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant, fontWeight = FontWeight.SemiBold)

@Composable fun Empty(icon: ImageVector, title: String, text: String? = null, action: (@Composable () -> Unit)? = null) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(72.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(34.dp), tint = MaterialTheme.colorScheme.primary)
        }
        Spacer(Modifier.height(16.dp))
        Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        if (text != null) Text(text, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        if (action != null) { Spacer(Modifier.height(16.dp)); action() }
    }
}

/** One line in a list: leading picture, title, subtitle, trailing bits. */
@Composable fun ListRow(title: String, sub: String? = null, onClick: (() -> Unit)? = null, leading: @Composable () -> Unit = {},
                        subColor: Color = MaterialTheme.colorScheme.onSurfaceVariant, bold: Boolean = false, trailing: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable { onClick() } else Modifier).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        leading(); Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!sub.isNullOrEmpty()) Text(sub, style = MaterialTheme.typography.bodyMedium, color = subColor, fontWeight = if (bold) FontWeight.Medium else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        trailing()
    }
}

/** A settings line with a tinted icon. */
@Composable fun SettingRow(icon: ImageVector, title: String, sub: String? = null, onClick: (() -> Unit)? = null, iconTint: Color = MaterialTheme.colorScheme.primary,
                           trailing: @Composable RowScope.() -> Unit = { if (onClick != null) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) }) {
    Row(Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable { onClick() } else Modifier).padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        IconTile(icon, iconTint.copy(alpha = 0.12f), iconTint, 38.dp); Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            if (!sub.isNullOrEmpty()) Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        trailing()
    }
}

/** A card that groups setting rows with thin dividers. */
@Composable fun Group(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) { Column(content = content) }
}
@Composable fun RowDivider(start: Dp = 68.dp) = HorizontalDivider(Modifier.padding(start = start), color = MaterialTheme.colorScheme.outlineVariant)

/** One-line notice with a single action, e.g. "Bluetooth is off · Turn on". */
@Composable fun StatusStrip(icon: ImageVector, text: String, action: String, onAction: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Surface(onClick = onAction, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), shape = MaterialTheme.shapes.medium, color = cs.tertiaryContainer) {
        Row(Modifier.padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(20.dp), tint = cs.onTertiaryContainer); Spacer(Modifier.width(10.dp))
            Text(text, Modifier.weight(1f), color = cs.onTertiaryContainer, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            TextButton(onAction) { Text(action) }
        }
    }
}

@Composable fun Ask(title: String, onOk: (String) -> Unit, onDismiss: () -> Unit, initial: String = "", hint: String? = null, ok: String = "OK") {
    var t by remember { mutableStateOf(initial) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) },
        text = { OutlinedTextField(t, { t = it }, singleLine = true, shape = RoundedCornerShape(14.dp), placeholder = hint?.let { { Text(it) } },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences)) },
        confirmButton = { TextButton({ if (t.isNotBlank()) onOk(t.trim()); onDismiss() }, enabled = t.isNotBlank()) { Text(ok) } },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } })
}

@Composable fun InputBar(hint: String, attach: (@Composable () -> Unit)? = null, send: (String) -> Unit) {
    var t by remember { mutableStateOf("") }
    val cs = MaterialTheme.colorScheme
    Surface(color = cs.surface) {
        Column {
            HorizontalDivider(color = cs.outlineVariant)
            Row(Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.Bottom) {
                attach?.invoke()
                TextField(t, { t = it }, Modifier.weight(1f).heightIn(min = 48.dp), placeholder = { Text(hint, maxLines = 1) }, shape = RoundedCornerShape(24.dp), maxLines = 5,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    colors = TextFieldDefaults.colors(focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent, disabledIndicatorColor = Color.Transparent,
                        focusedContainerColor = cs.surfaceVariant, unfocusedContainerColor = cs.surfaceVariant))
                Spacer(Modifier.width(6.dp))
                FilledIconButton({ if (t.isNotBlank()) { send(t.trim()); t = "" } }, Modifier.size(48.dp), enabled = t.isNotBlank()) { Icon(Icons.AutoMirrored.Filled.Send, "Send") }
            }
        }
    }
}

/** A round, labelled action like the ones under a profile picture. */
@Composable fun ActionChip(icon: ImageVector, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Column(Modifier.clip(RoundedCornerShape(14.dp)).clickable(enabled = enabled) { onClick() }.padding(horizontal = 10.dp, vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(48.dp).clip(CircleShape).background(if (enabled) cs.primaryContainer else cs.surfaceVariant), contentAlignment = Alignment.Center) {
            Icon(icon, label, tint = if (enabled) cs.primary else cs.onSurfaceVariant.copy(alpha = 0.5f))
        }
        Text(label, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.labelMedium, color = if (enabled) cs.onSurface else cs.onSurfaceVariant)
    }
}

@Composable fun Pill(text: String, dot: Color? = null, bg: Color = MaterialTheme.colorScheme.surfaceVariant, fg: Color = MaterialTheme.colorScheme.onSurface, onClick: (() -> Unit)? = null) {
    Surface(shape = CircleShape, color = bg, onClick = onClick ?: {}, enabled = onClick != null) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (dot != null) { Box(Modifier.size(8.dp).clip(CircleShape).background(dot)); Spacer(Modifier.width(6.dp)) }
            Text(text, style = MaterialTheme.typography.labelLarge, color = fg)
        }
    }
}

@Composable fun Thumb(img: ImageBitmap, modifier: Modifier) = Image(img, null, modifier, contentScale = ContentScale.Crop)
@Composable fun Small(text: String, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.onSurfaceVariant, style: TextStyle = MaterialTheme.typography.bodySmall) =
    Text(text, modifier, style = style, color = color)
