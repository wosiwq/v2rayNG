package com.v2ray.ang.ui.mobile

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.v2ray.ang.R
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsChangeManager
import com.v2ray.ang.tailscale.ErrorCode
import com.v2ray.ang.tailscale.Phase
import com.v2ray.ang.tailscale.TailscaleIpc
import com.v2ray.ang.tailscale.TailscaleIpc.Command
import com.v2ray.ang.tailscale.TailscalePeerUi
import com.v2ray.ang.tailscale.TailscaleSettings
import com.v2ray.ang.tailscale.TailscaleUiState
import com.v2ray.ang.ui.mobile.base.BaseComponentActivity
import com.v2ray.ang.ui.mobile.compose.AppTopBar
import com.v2ray.ang.ui.mobile.compose.ItemDivider
import com.v2ray.ang.ui.mobile.compose.NavigationBarsBottomPadding
import com.v2ray.ang.ui.mobile.compose.PreferenceGroupHeader
import com.v2ray.ang.ui.mobile.compose.SettingsEditItem
import com.v2ray.ang.ui.mobile.compose.SettingsListItem
import com.v2ray.ang.ui.mobile.compose.SettingsMenuItem
import com.v2ray.ang.ui.mobile.compose.SettingsSwitchItem
import com.v2ray.ang.ui.mobile.compose.verticalScrollbar
import com.v2ray.ang.util.Utils
import java.util.UUID

class TailscaleActivity : BaseComponentActivity() {
    @Composable
    override fun ScreenContent() {
        TailscaleScreen(onBackClick = { finish() })
    }
}

private fun phaseColor(phase: Phase): Color = when (phase) {
    Phase.RUNNING -> Color(0xFF2E7D32)
    Phase.NEEDS_LOGIN, Phase.NEEDS_MACHINE_AUTH, Phase.STARTING -> Color(0xFFEF6C00)
    else -> Color(0xFF757575)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TailscaleScreen(onBackClick: () -> Unit) {
    val context = LocalContext.current

    var enabled by remember { mutableStateOf(TailscaleSettings.isEnabled()) }
    var state by remember { mutableStateOf<TailscaleUiState?>(null) }
    var showLogout by remember { mutableStateOf(false) }
    var showLogs by remember { mutableStateOf(false) }
    var logs by remember { mutableStateOf("") }
    var selectedPeer by remember { mutableStateOf<TailscalePeerUi?>(null) }
    var pingResult by remember { mutableStateOf<String?>(null) }
    var pendingPingId by remember { mutableStateOf<String?>(null) }
    var pendingLogsId by remember { mutableStateOf<String?>(null) }
    var acceptRoutes by remember { mutableStateOf(TailscaleSettings.isAcceptRoutes()) }
    var exitNodeId by remember { mutableStateOf(TailscaleSettings.getExitNode()) }
    var hostname by remember { mutableStateOf(TailscaleSettings.getHostname()) }
    var authKey by remember { mutableStateOf(TailscaleSettings.getAuthKey()) }
    var controlUrl by remember { mutableStateOf(TailscaleSettings.getControlUrl()) }

    DisposableEffect(context) {
        val receiver = TailscaleIpc.registerEventReceiver(
            ctx = context,
            onState = { next -> state = next },
            onPing = { requestId, _, text ->
                if (requestId == pendingPingId) pingResult = text
            },
            onLogs = { requestId, text ->
                if (requestId == pendingLogsId) logs = text
            },
        )
        onDispose { TailscaleIpc.unregisterEventReceiver(context, receiver) }
    }

    LaunchedEffect(Unit) {
        if (enabled) {
            TailscaleIpc.sendCommand(context, Command.Start)
            TailscaleIpc.sendCommand(context, Command.RequestState)
        }
    }

    fun setEnabled(value: Boolean) {
        enabled = value
        MmkvManager.encodeSettings(TailscaleSettings.PREF_ENABLED, value)
        SettingsChangeManager.makeRestartService()
        if (value) {
            TailscaleIpc.sendCommand(context, Command.Start)
        } else {
            TailscaleIpc.sendCommand(context, Command.Stop)
            state = null
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.tailscale_title),
                onBackClick = onBackClick,
                actions = {
                    IconButton(onClick = {
                        if (enabled) TailscaleIpc.sendCommand(context, Command.RequestState)
                    }) {
                        Icon(
                            painterResource(R.drawable.ic_restore_24dp),
                            contentDescription = stringResource(R.string.tailscale_refresh)
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        val listState = rememberLazyListState()
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScrollbar(listState),
            contentPadding = NavigationBarsBottomPadding()
        ) {
            item {
                SettingsSwitchItem(
                    title = stringResource(R.string.tailscale_enable),
                    summary = stringResource(R.string.tailscale_enable_summary),
                    checked = enabled,
                    onCheckedChange = { setEnabled(it) }
                )
            }

            if (!enabled) {
                item {
                    Text(
                        text = stringResource(R.string.tailscale_disabled_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }
            } else {
                item {
                    Text(
                        text = stringResource(R.string.tailscale_running_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                    )
                }
                state?.takeIf { it.error != ErrorCode.NONE && it.errorDetail.isNotBlank() }?.let { errState ->
                    item {
                        Text(
                            text = stringResource(R.string.tailscale_error, errState.errorDetail),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                        )
                    }
                }
                item { StatusCard(state = state) }

                state?.authUrl?.takeIf { it.isNotBlank() }?.let { url ->
                    item {
                        SettingsMenuItem(
                            title = stringResource(R.string.tailscale_open_login),
                            subtitle = stringResource(R.string.tailscale_login_hint),
                            onClick = { Utils.openUri(context, url) }
                        )
                    }
                }

                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (state?.phase == Phase.RUNNING) {
                            FilledTonalButton(
                                onClick = { showLogout = true },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(stringResource(R.string.tailscale_logout))
                            }
                        } else {
                            Button(
                                onClick = { TailscaleIpc.sendCommand(context, Command.LoginInteractive) },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(stringResource(R.string.tailscale_login))
                            }
                        }
                    }
                }

                item {
                    val exitPeers = state?.peers?.filter { it.exitNodeCapable } ?: emptyList()
                    val values = listOf("") + exitPeers.map { it.id }
                    val entries = listOf(stringResource(R.string.tailscale_exit_node_none)) +
                        exitPeers.map { it.name.ifBlank { it.dnsName } }
                    SettingsListItem(
                        title = stringResource(R.string.tailscale_exit_node),
                        entries = entries,
                        values = values,
                        selectedValue = exitNodeId,
                        onSelected = { id ->
                            exitNodeId = id
                            TailscaleIpc.sendCommand(context, Command.SetExitNode(id))
                            SettingsChangeManager.makeRestartService()
                        }
                    )
                }
                item {
                    Text(
                        text = stringResource(R.string.tailscale_exit_node_summary),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                    )
                }

                item { PreferenceGroupHeader(title = stringResource(R.string.tailscale_devices)) }
                val peers = state?.peers.orEmpty()
                if (state == null || (state?.phase != Phase.RUNNING && peers.isEmpty())) {
                    item {
                        Text(
                            text = stringResource(R.string.tailscale_login_required),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                        )
                    }
                } else if (peers.isEmpty()) {
                    item {
                        Text(
                            text = stringResource(R.string.tailscale_no_devices),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                        )
                    }
                } else {
                    items(peers, key = { it.id }) { peer ->
                        PeerRow(peer = peer, onClick = {
                            selectedPeer = peer
                            pingResult = null
                        })
                        ItemDivider()
                    }
                }

                item { PreferenceGroupHeader(title = stringResource(R.string.tailscale_advanced)) }
                item {
                    SettingsSwitchItem(
                        title = stringResource(R.string.tailscale_accept_routes),
                        summary = stringResource(R.string.tailscale_accept_routes_summary),
                        checked = acceptRoutes,
                        onCheckedChange = { checked ->
                            acceptRoutes = checked
                            MmkvManager.encodeSettings(TailscaleSettings.PREF_ACCEPT_ROUTES, checked)
                            TailscaleIpc.sendCommand(context, Command.ApplySettings)
                        }
                    )
                }
                item {
                    SettingsEditItem(
                        title = stringResource(R.string.tailscale_control_url),
                        value = controlUrl,
                        onValueChanged = { value ->
                            controlUrl = value.trim()
                            MmkvManager.encodeSettings(TailscaleSettings.PREF_CONTROL_URL, controlUrl)
                            TailscaleIpc.sendCommand(context, Command.ApplySettings)
                        }
                    )
                }
                item {
                    SettingsEditItem(
                        title = stringResource(R.string.tailscale_hostname),
                        value = hostname,
                        onValueChanged = { value ->
                            hostname = value.trim()
                            MmkvManager.encodeSettings(TailscaleSettings.PREF_HOSTNAME, hostname)
                            TailscaleIpc.sendCommand(context, Command.ApplySettings)
                        }
                    )
                }
                item {
                    SettingsEditItem(
                        title = stringResource(R.string.tailscale_auth_key),
                        value = authKey,
                        isPassword = true,
                        onValueChanged = { value ->
                            authKey = value.trim()
                            MmkvManager.encodeSettings(TailscaleSettings.PREF_AUTH_KEY, authKey)
                            if (authKey.isNotEmpty()) {
                                TailscaleIpc.sendCommand(context, Command.LoginAuthKey(authKey))
                            }
                        }
                    )
                }
                item {
                    SettingsMenuItem(
                        title = stringResource(R.string.tailscale_logs),
                        subtitle = if (showLogs) null else stringResource(R.string.tailscale_details),
                        onClick = {
                            showLogs = !showLogs
                            if (showLogs) {
                                val reqId = UUID.randomUUID().toString()
                                pendingLogsId = reqId
                                TailscaleIpc.sendCommand(context, Command.RequestLogs(reqId))
                            }
                        }
                    )
                }
                if (showLogs) {
                    item {
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant
                            )
                        ) {
                            Text(
                                text = logs.ifBlank { stringResource(R.string.tailscale_empty) },
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace
                                ),
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                    }
                }
                item { Spacer(modifier = Modifier.height(24.dp)) }
            }
        }
    }

    if (showLogout) {
        AlertDialog(
            onDismissRequest = { showLogout = false },
            title = { Text(stringResource(R.string.tailscale_logout)) },
            text = { Text(stringResource(R.string.tailscale_sign_out_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    showLogout = false
                    TailscaleIpc.sendCommand(context, Command.Logout)
                }) { Text(stringResource(R.string.tailscale_logout)) }
            },
            dismissButton = {
                TextButton(onClick = { showLogout = false }) {
                    Text(stringResource(R.string.tailscale_cancel))
                }
            }
        )
    }

    selectedPeer?.let { peer ->
        val pendingText = stringResource(R.string.tailscale_pending)
        val primaryIp = peer.ipv4.ifBlank { peer.ipv6 }
        AlertDialog(
            onDismissRequest = { selectedPeer = null },
            title = { Text(peer.name.ifBlank { peer.dnsName }) },
            text = {
                Column {
                    DetailLine(stringResource(R.string.tailscale_device_name), peer.name)
                    DetailLine(stringResource(R.string.tailscale_dns), peer.dnsName)
                    DetailLine(stringResource(R.string.tailscale_os), peer.os)
                    DetailLine(
                        stringResource(R.string.tailscale_ip),
                        listOf(peer.ipv4, peer.ipv6).filter { it.isNotBlank() }.joinToString(", ")
                    )
                    if (peer.exitNodeCapable) {
                        DetailLine(
                            stringResource(R.string.tailscale_exit_node),
                            stringResource(R.string.tailscale_yes)
                        )
                    }
                    pingResult?.let {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(it, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val target = primaryIp.ifBlank { peer.name }
                    if (target.isNotBlank()) {
                        val reqId = UUID.randomUUID().toString()
                        pendingPingId = reqId
                        pingResult = pendingText
                        TailscaleIpc.sendCommand(context, Command.Ping(target, reqId))
                    }
                }) { Text(stringResource(R.string.tailscale_ping)) }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        Utils.setClipboard(context, primaryIp)
                    }) { Text(stringResource(R.string.tailscale_copy)) }
                    TextButton(onClick = { selectedPeer = null }) {
                        Text(stringResource(R.string.tailscale_cancel))
                    }
                }
            }
        )
    }
}

@Composable
private fun StatusCard(state: TailscaleUiState?) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .background(
                            color = state?.let { phaseColor(it.phase) } ?: Color(0xFF757575),
                            shape = CircleShape
                        )
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = state?.let { stringResource(it.phase.resourceId()) }
                        ?: stringResource(R.string.tailscale_not_running),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.weight(1f))
                if (state?.phase == Phase.RUNNING) {
                    Text(
                        text = state.selfIpv4.ifBlank { state.selfIpv6 },
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (state != null) {
                Spacer(modifier = Modifier.height(8.dp))
                HorizontalDivider()
                Spacer(modifier = Modifier.height(8.dp))
                if (state.account.isNotBlank()) {
                    DetailLine(stringResource(R.string.tailscale_account), state.account)
                }
                if (state.hostname.isNotBlank()) {
                    DetailLine(stringResource(R.string.tailscale_device_name), state.hostname)
                }
                val selfIps = listOf(state.selfIpv4, state.selfIpv6).filter { it.isNotBlank() }
                if (selfIps.isNotEmpty()) {
                    DetailLine(stringResource(R.string.tailscale_ip), selfIps.joinToString(", "))
                }
            }
        }
    }
}

private fun Phase.resourceId(): Int = when (this) {
    Phase.RUNNING -> R.string.tailscale_state_running
    Phase.NEEDS_LOGIN -> R.string.tailscale_state_needs_login
    Phase.NEEDS_MACHINE_AUTH -> R.string.tailscale_state_needs_machine_auth
    Phase.STARTING -> R.string.tailscale_state_starting
    Phase.OFF, Phase.STOPPING -> R.string.tailscale_state_stopped
    Phase.ERROR -> R.string.tailscale_state_unknown
}

@Composable
private fun DetailLine(label: String, value: String) {
    if (value.isBlank()) return
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(104.dp)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun PeerRow(peer: TailscalePeerUi, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(9.dp)
                .background(
                    color = if (peer.online) Color(0xFF2E7D32) else Color(0xFF9E9E9E),
                    shape = CircleShape
                )
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = peer.name.ifBlank { peer.dnsName },
                style = MaterialTheme.typography.bodyLarge
            )
            Text(
                text = listOfNotNull(
                    peer.os.takeIf { it.isNotBlank() },
                    peer.ipv4.ifBlank { peer.ipv6 }.takeIf { it.isNotBlank() },
                    if (peer.online) stringResource(R.string.tailscale_online)
                    else stringResource(R.string.tailscale_offline)
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Icon(
            painter = painterResource(R.drawable.ic_expand_more_24dp),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp)
        )
    }
}
