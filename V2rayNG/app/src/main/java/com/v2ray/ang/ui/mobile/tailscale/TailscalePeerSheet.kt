package com.v2ray.ang.ui.mobile.tailscale

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.v2ray.ang.R
import com.v2ray.ang.tailscale.TailscalePeerUi

/**
 * Wraps [ModalBottomSheet], which Material3 still marks @ExperimentalMaterial3Api; the opt-in stays on
 * this function only. Re-evaluate when Material3 drops the marker from ModalBottomSheet.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PeerSheet(
    peer: TailscalePeerUi,
    isExitNode: Boolean,
    ping: PingUi?,
    nowMs: Long,
    onPing: () -> Unit,
    onToggleExitNode: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        PeerDetailContent(
            peer = peer,
            isExitNode = isExitNode,
            ping = ping,
            nowMs = nowMs,
            onPing = onPing,
            onToggleExitNode = onToggleExitNode,
        )
    }
}

@Composable
fun PeerDetailContent(
    peer: TailscalePeerUi,
    isExitNode: Boolean,
    ping: PingUi?,
    nowMs: Long,
    onPing: () -> Unit,
    onToggleExitNode: () -> Unit,
) {
    val copy = rememberCopy()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 28.dp)
    ) {
        Row(
            modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            OsAvatar(peer.os, size = 48.dp)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(text = peerDisplayName(peer), style = MaterialTheme.typography.titleLarge)
                val presence = if (peer.online) stringResource(R.string.tailscale_online)
                else lastSeenText(lastSeen(peer.lastSeenMs, nowMs))
                Text(
                    text = joinDot(presence, if (peer.online) connectionText(peer.connection).orEmpty() else ""),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (peer.online) tailscaleOnlineColor() else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        DetailRow(stringResource(R.string.tailscale_label_ipv4), peer.ipv4, mono = true, onCopy = copy)
        DetailRow(stringResource(R.string.tailscale_label_ipv6), peer.ipv6, mono = true, onCopy = copy)
        DetailRow(stringResource(R.string.tailscale_label_magicdns), peer.dnsName, mono = true, onCopy = copy)
        val system = when {
            peer.clientVersion.isBlank() -> peer.os
            peer.os.isBlank() -> stringResource(R.string.tailscale_client_version, peer.clientVersion)
            else -> joinDot(peer.os, stringResource(R.string.tailscale_client_version, peer.clientVersion))
        }
        DetailRow(stringResource(R.string.tailscale_label_system), system)
        DetailRow(stringResource(R.string.tailscale_label_subnet_routes), peer.subnetRoutes.joinToString("\n"), mono = true)

        Row(
            modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OutlinedButton(
                onClick = onPing,
                enabled = ping !is PingUi.Pending && (peer.ipv4.isNotBlank() || peer.ipv6.isNotBlank()),
                modifier = Modifier
                    .weight(1f)
                    .height(44.dp)
            ) {
                Text(stringResource(R.string.tailscale_ping))
            }
            if (peer.exitNodeCapable || isExitNode) {
                Button(
                    onClick = onToggleExitNode,
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp)
                ) {
                    Text(stringResource(if (isExitNode) R.string.tailscale_exit_node_stop else R.string.tailscale_exit_node_use))
                }
            }
        }

        if (ping != null) {
            val (text, isError) = when (ping) {
                is PingUi.Pending -> stringResource(R.string.tailscale_ping_pending) to false
                is PingUi.Done -> (if (ping.ok) ping.text else stringResource(R.string.tailscale_ping_failed, ping.text)) to !ping.ok
                is PingUi.NoReply -> stringResource(R.string.tailscale_ping_no_reply) to true
            }
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
                color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 12.dp)
            )
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String, mono: Boolean = false, onCopy: ((String) -> Unit)? = null) {
    if (value.isBlank()) return
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onCopy != null) Modifier.clickable { onCopy(value) } else Modifier)
            .padding(horizontal = 24.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                text = value,
                style = MaterialTheme.typography.bodyLarge,
                fontFamily = if (mono) MonoFamily else null
            )
        }
        if (onCopy != null) {
            Icon(
                painter = painterResource(R.drawable.ic_copy),
                contentDescription = stringResource(R.string.tailscale_copy),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}
