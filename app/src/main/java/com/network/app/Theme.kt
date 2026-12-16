package com.network.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// ---------------------------------------------------------------- colours: green accent, black in dark mode
private val LightC = lightColorScheme(
    primary = Color(0xFF008069), onPrimary = Color.White,
    primaryContainer = Color(0xFFD9FDD3), onPrimaryContainer = Color(0xFF0B3D2E),
    secondary = Color(0xFF00A884), onSecondary = Color.White,
    secondaryContainer = Color(0xFFD9FDD3), onSecondaryContainer = Color(0xFF0B3D2E),
    tertiary = Color(0xFF00A884), onTertiary = Color.White,
    background = Color.White, onBackground = Color(0xFF111B21),
    surface = Color.White, onSurface = Color(0xFF111B21),
    surfaceVariant = Color(0xFFF0F2F5), onSurfaceVariant = Color(0xFF667781),
    surfaceTint = Color.White, outline = Color(0xFF8696A0), outlineVariant = Color(0xFFE9EDEF),
    surfaceBright = Color.White, surfaceDim = Color(0xFFF0F2F5),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color.White, surfaceContainer = Color.White,
    surfaceContainerHigh = Color(0xFFF7F8FA), surfaceContainerHighest = Color(0xFFF0F2F5),
    error = Color(0xFFD93025), errorContainer = Color(0xFFFDE7E5), onErrorContainer = Color(0xFF5C100B))

private val DarkC = darkColorScheme(
    primary = Color(0xFF25D366), onPrimary = Color(0xFF00210F),
    primaryContainer = Color(0xFF005C4B), onPrimaryContainer = Color(0xFFE9EDEF),
    secondary = Color(0xFF25D366), onSecondary = Color(0xFF00210F),
    secondaryContainer = Color(0xFF0E3B2C), onSecondaryContainer = Color(0xFFD9FDD3),
    tertiary = Color(0xFF25D366), onTertiary = Color(0xFF00210F),
    background = Color.Black, onBackground = Color(0xFFE9EDEF),
    surface = Color.Black, onSurface = Color(0xFFE9EDEF),
    surfaceVariant = Color(0xFF1A1A1A), onSurfaceVariant = Color(0xFF8E9BA3),
    surfaceTint = Color.Black, outline = Color(0xFF5E6B73), outlineVariant = Color(0xFF242424),
    surfaceBright = Color(0xFF1A1A1A), surfaceDim = Color.Black,
    surfaceContainerLowest = Color.Black, surfaceContainerLow = Color(0xFF0B0B0B), surfaceContainer = Color(0xFF111111),
    surfaceContainerHigh = Color(0xFF1A1A1A), surfaceContainerHighest = Color(0xFF222222),
    error = Color(0xFFFF6B60), errorContainer = Color(0xFF3A1512), onErrorContainer = Color(0xFFFFDAD6))

@Composable fun NetTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) DarkC else LightC,
        shapes = Shapes(small = RoundedCornerShape(10.dp), medium = RoundedCornerShape(16.dp), large = RoundedCornerShape(24.dp)), content = content)
}

@Composable fun chatBackground() = if (isSystemInDarkTheme()) Color(0xFF0B0B0B) else Color(0xFFEFEAE2)
@Composable fun incomingBubble() = if (isSystemInDarkTheme()) Color(0xFF1F1F1F) else Color.White

val OnlineGreen = Color(0xFF25D366)
private val AwayGrey = Color(0xFF8E9BA3)
val avatarColors = listOf(0xFF1F9D8B, 0xFF4F8EF7, 0xFF8E6CEF, 0xFFE0903A, 0xFFD6567F, 0xFF3FAE6A, 0xFF5C6BC0).map { Color(it) }
fun nameColor(name: String) = avatarColors[(name.hashCode() and 0x7fffffff) % avatarColors.size]

// ---------------------------------------------------------------- building blocks
@Composable fun Avatar(name: String, size: Dp = 48.dp, online: Boolean? = null) {
    Box(Modifier.size(size)) {
        Box(Modifier.fillMaxSize().clip(CircleShape).background(nameColor(name)), contentAlignment = Alignment.Center) {
            Text(name.trim().take(1).uppercase().ifEmpty { "?" }, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = (size.value * 0.42f).sp)
        }
        if (online != null) Box(Modifier.size(size / 3.4f).align(Alignment.BottomEnd).clip(CircleShape)
            .background(MaterialTheme.colorScheme.background).padding(2.dp).clip(CircleShape).background(if (online) OnlineGreen else AwayGrey))
    }
}

@Composable fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier, shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceVariant) { Column(content = content) }
}

@Composable fun Header(title: String, sub: String? = null, back: (() -> Unit)? = null, trailing: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (back != null) IconButton(back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } else Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sub != null) Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
        trailing()
    }
}

@Composable fun Section(text: String) =
    Text(text, Modifier.padding(start = 16.dp, top = 20.dp, bottom = 6.dp), style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)

@Composable fun Empty(icon: ImageVector, title: String, text: String = "") {
    Column(Modifier.fillMaxWidth().padding(40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f))
        Spacer(Modifier.height(12.dp))
        Text(title, style = MaterialTheme.typography.titleMedium)
        if (text.isNotEmpty()) Text(text, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

/** A plain settings-style row: icon, title, optional second line, optional control on the right. */
@Composable fun ListRow(icon: ImageVector, title: String, sub: String? = null, danger: Boolean = false, onClick: (() -> Unit)? = null, trailing: @Composable RowScope.() -> Unit = {}) {
    val cs = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable { onClick() } else Modifier).padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(24.dp), tint = if (danger) cs.error else cs.onSurfaceVariant); Spacer(Modifier.width(24.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = if (danger) cs.error else cs.onSurface)
            if (sub != null) Text(sub, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        }
        trailing()
    }
}

@Composable fun Ask(title: String, onOk: (String) -> Unit, onDismiss: () -> Unit) {
    var t by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) },
        text = { OutlinedTextField(t, { t = it }, singleLine = true, shape = RoundedCornerShape(14.dp)) },
        confirmButton = { TextButton({ if (t.isNotBlank()) onOk(t.trim()); onDismiss() }) { Text("OK") } },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } })
}
