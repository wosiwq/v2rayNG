package com.v2ray.ang.ui.mobile.tailscale

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.v2ray.ang.R
import com.v2ray.ang.extension.toast
import com.v2ray.ang.ui.mobile.compose.LocalDarkTheme
import com.v2ray.ang.util.Utils

/** Semantic colors outside the Material scheme: dynamic color can make tertiary/secondary any hue. */
@Composable
fun tailscaleOnlineColor(): Color = if (LocalDarkTheme.current) Color(0xFF7DD3A0) else Color(0xFF2E7D4F)

@Composable
fun tailscaleWarningColor(): Color = if (LocalDarkTheme.current) Color(0xFFFFB95C) else Color(0xFF8A5A00)

val MonoFamily = FontFamily.Monospace

@Composable
fun StatusDot(color: Color, size: Dp = 10.dp) {
    Box(
        modifier = Modifier
            .size(size)
            .background(color, CircleShape)
    )
}

@Composable
fun OsAvatar(os: String, size: Dp = 40.dp) {
    Box(
        modifier = Modifier
            .size(size)
            .background(MaterialTheme.colorScheme.secondaryContainer, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = osLabel(os),
            style = if (size > 40.dp) MaterialTheme.typography.labelLarge else MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            maxLines = 1
        )
    }
}

@Composable
fun osLabel(os: String): String = when (osKind(os)) {
    OsKind.LINUX -> stringResource(R.string.tailscale_os_short_linux)
    OsKind.MAC -> stringResource(R.string.tailscale_os_short_mac)
    OsKind.WINDOWS -> stringResource(R.string.tailscale_os_short_windows)
    OsKind.IOS -> stringResource(R.string.tailscale_os_short_ios)
    OsKind.ANDROID -> stringResource(R.string.tailscale_os_short_android)
    OsKind.OTHER -> os.trim().take(4).ifEmpty { stringResource(R.string.tailscale_os_short_other) }
}

@Composable
fun Tag(text: String, container: Color, content: Color) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = content,
        maxLines = 1,
        modifier = Modifier
            .background(container, RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 2.dp)
    )
}

@Composable
fun lastSeenText(value: LastSeen): String = when (value) {
    LastSeen.Unknown -> stringResource(R.string.tailscale_offline)
    LastSeen.JustNow -> stringResource(R.string.tailscale_last_seen_just_now)
    is LastSeen.Minutes -> pluralStringResource(R.plurals.tailscale_last_seen_minutes, value.n, value.n)
    is LastSeen.Hours -> pluralStringResource(R.plurals.tailscale_last_seen_hours, value.n, value.n)
    is LastSeen.Days -> pluralStringResource(R.plurals.tailscale_last_seen_days, value.n, value.n)
    is LastSeen.Months -> pluralStringResource(R.plurals.tailscale_last_seen_months, value.n, value.n)
    is LastSeen.Years -> pluralStringResource(R.plurals.tailscale_last_seen_years, value.n, value.n)
}

@Composable
fun connectionText(connection: String): String? = when (val c = peerConnection(connection)) {
    PeerConnection.Unknown -> null
    PeerConnection.Direct -> stringResource(R.string.tailscale_conn_direct)
    is PeerConnection.Relay -> if (c.region.isEmpty()) stringResource(R.string.tailscale_conn_relay)
    else stringResource(R.string.tailscale_conn_relay_region, c.region)
}

@Composable
fun joinDot(first: String, second: String): String = when {
    first.isBlank() -> second
    second.isBlank() -> first
    else -> stringResource(R.string.tailscale_join_dot, first, second)
}

@Composable
fun rememberCopy(): (String) -> Unit {
    val context = LocalContext.current
    return { text ->
        Utils.setClipboard(context, text)
        context.toast(R.string.tailscale_copied)
    }
}

@Composable
fun ChevronIcon(expanded: Boolean? = null) {
    Icon(
        painter = painterResource(R.drawable.ic_expand_more_24dp),
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .size(24.dp)
            .rotate(
                when (expanded) {
                    null -> -90f
                    true -> 180f
                    false -> 0f
                }
            )
    )
}

@Composable
fun TailscaleSwitch(checked: Boolean, onCheckedChange: ((Boolean) -> Unit)?, description: String, enabled: Boolean = true) {
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        enabled = enabled,
        modifier = Modifier.semantics { contentDescription = description },
        colors = SwitchDefaults.colors(
            checkedThumbColor = MaterialTheme.colorScheme.onSecondary,
            checkedTrackColor = MaterialTheme.colorScheme.secondary
        )
    )
}

/** Settings row whose summary sits under the title and an optional value or control sits at the end. */
@Composable
fun TailscaleItem(
    title: String,
    summary: String? = null,
    value: String? = null,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
) {
    val alpha = if (enabled) 1f else 0.38f
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(enabled = enabled, onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha)
            )
            if (!summary.isNullOrEmpty()) {
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = alpha)
                )
            }
        }
        if (!value.isNullOrEmpty()) {
            Text(
                text = value,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary.copy(alpha = alpha),
                maxLines = 1
            )
        }
        trailing?.invoke()
    }
}
