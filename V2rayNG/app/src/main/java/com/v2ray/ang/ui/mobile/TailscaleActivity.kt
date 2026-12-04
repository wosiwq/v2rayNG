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
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import com.v2ray.ang.AppConfig
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsChangeManager
import com.v2ray.ang.tailscale.TailscaleSettings
import com.v2ray.ang.service.TailscaleService
import com.v2ray.ang.tailscale.TailscaleManager
import com.v2ray.ang.tailscale.TailscalePeer
import com.v2ray.ang.tailscale.TailscaleStatus
import com.v2ray.ang.tailscale.TailscaleState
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class TailscaleActivity : BaseComponentActivity() {
    @Composable
    override fun ScreenContent() {
        TailscaleScreen(onBackClick = { finish() })
    }
}

private fun statusColor(state: String): Color = when (state) {
    "Running" -> Color(0xFF2E7D32)
    "NeedsLogin", "NeedsMachineAuth", "Starting" -> Color(0xFFEF6C00)
    else -> Color(0xFF757575)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TailscaleScreen(onBackClick: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var enabled by remember { mutableStateOf(TailscaleSettings.isEnabled()) }
    var status by remember { mutableStateOf<TailscaleStatus?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var showLogout by remember { mutableStateOf(false) }
    var showLogs by remember { mutableStateOf(false) }
    var logs by remember { mutableStateOf("") }
    var selectedPeer by remember { mutableStateOf<TailscalePeer?>(null) }
    var pingResult by remember { mutableStateOf<String?>(null) }
    var acceptRoutes by remember { mutableStateOf(TailscaleSettings.isAcceptRoutes()) }
    var routeAll by remember { mutableStateOf(TailscaleSettings.isRouteAll()) }
    var exitNodeId by remember { mutableStateOf(TailscaleSettings.getExitNode()) }
    var hostname by remember { mutableStateOf(TailscaleSettings.getHostname()) }
    var authKey by remember { mutableStateOf(TailscaleSettings.getAuthKey()) }
    var controlUrl by remember { mutableStateOf(TailscaleSettings.getControlUrl()) }

    suspend fun refresh() {
        val s = withContext(Dispatchers.IO) { TailscaleManager.refreshStatus(context) }
        if (s != null) status = s
        error = TailscaleManager.lastError
    }

    LaunchedEffect(Unit) {
        if (enabled && !TailscaleManager.isStarted()) {
            TailscaleService.start(context)
        }
        refresh()
    }

    LaunchedEffect(enabled) {
        while (true) {
            if (enabled) refresh()
            delay(2000)
        }
    }

    fun setEnabled(value: Boolean) {
        enabled = value
        MmkvManager.encodeSettings(TailscaleSettings.PREF_ENABLED, value)
        // Xray routing / VPN routes depend on this switch; rebuild them on return to main.
        SettingsChangeManager.makeRestartService()
        error = null
        if (value) {
            TailscaleService.start(context)
        } else {
            TailscaleService.stop(context)
            status = null
        }
    }

    fun startLogin() {
        if (busy) return
        busy = true
        scope.launch {
            val url = withContext(Dispatchers.IO) { TailscaleManager.login() }
            val target = url.ifBlank { TailscaleManager.lastStatus?.authUrl.orEmpty() }
            if (target.isNotBlank()) {
                Utils.openUri(context, target)
            }
            refresh()
            busy = false
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.tailscale_title),
                onBackClick = onBackClick,
                isLoading = busy,
                actions = {
                    IconButton(onClick = {
                        scope.launch {
                            busy = true
                            refresh()
                            busy = false
                        }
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
                error?.takeIf { it.isNotBlank() }?.let { message ->
                    item {
                        Text(
                            text = stringResource(R.string.tailscale_error, message),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                        )
                    }
                }
                item { StatusCard(status = status, busy = busy) }

                status?.authUrl?.takeIf { it.isNotBlank() }?.let { url ->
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
                        if (status?.isRunning == true) {
                            FilledTonalButton(
                                onClick = { showLogout = true },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(stringResource(R.string.tailscale_logout))
                            }
                        } else {
                            Button(
                                onClick = { startLogin() },
                                enabled = !busy,
                                modifier = Modifier.weight(1f)
                            ) {
                                if (busy) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                }
                                Text(stringResource(R.string.tailscale_login))
                            }
                        }
                    }
                }

                status?.health?.filterNot { it.contains("unstable version", ignoreCase = true) }
                    ?.takeIf { it.isNotEmpty() }?.let { health ->
                    item {
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer
                            )
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                health.forEach {
                                    Text(
                                        text = it,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                }
                            }
                        }
                    }
                }

                item {
                    val exitPeers = status?.peers?.filter { it.exitNodeOption } ?: emptyList()
                    val values = listOf("") + exitPeers.map { it.id }
                    val entries = listOf(stringResource(R.string.tailscale_exit_node_none)) +
                            exitPeers.map { it.hostName.ifBlank { it.dnsName } }
                    SettingsListItem(
                        title = stringResource(R.string.tailscale_exit_node),
                        entries = entries,
                        values = values,
                        selectedValue = exitNodeId,
                        onSelected = { id ->
                            exitNodeId = id
                            scope.launch(Dispatchers.IO) { TailscaleManager.setExitNode(id) }
                            if (routeAll) SettingsChangeManager.makeRestartService()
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
                if (status == null || (!status!!.isRunning && status!!.peers.isEmpty())) {
                    item {
                        Text(
                            text = stringResource(R.string.tailscale_login_required),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                        )
                    }
                } else if (status!!.peers.isEmpty()) {
                    item {
                        Text(
                            text = stringResource(R.string.tailscale_no_devices),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                        )
                    }
                } else {
                    items(status!!.peers, key = { it.id }) { peer ->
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
                            scope.launch(Dispatchers.IO) {
                                TailscaleManager.setAcceptRoutes(checked, context)
                            }
                        }
                    )
                }
                item {
                    SettingsSwitchItem(
                        title = stringResource(R.string.tailscale_route_all),
                        summary = stringResource(R.string.tailscale_route_all_summary),
                        checked = routeAll,
                        onCheckedChange = { checked ->
                            routeAll = checked
                            MmkvManager.encodeSettings(TailscaleSettings.PREF_ROUTE_ALL, checked)
                            SettingsChangeManager.makeRestartService()
                        }
                    )
                }
                item {
                    SettingsEditItem(
                        title = stringResource(R.string.tailscale_control_url),
                        value = controlUrl,
                        onValueChanged = { value ->
                            controlUrl = value.trim()
                            MmkvManager.encodeSettings(
                                TailscaleSettings.PREF_CONTROL_URL, controlUrl
                            )
                        }
                    )
                }
                item {
                    SettingsEditItem(
                        title = stringResource(R.string.tailscale_hostname),
                        value = hostname,
                        onValueChanged = { value ->
                            hostname = value.trim()
                            scope.launch(Dispatchers.IO) { TailscaleManager.setHostname(hostname) }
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
                            TailscaleManager.setAuthKey(authKey)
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
                                scope.launch {
                                    logs = withContext(Dispatchers.IO) { TailscaleManager.logs() }
                                }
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
                    scope.launch {
                        busy = true
                        withContext(Dispatchers.IO) { TailscaleManager.logout(context) }
                        refresh()
                        busy = false
                    }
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
        val notRunningText = stringResource(R.string.tailscale_not_running)
        AlertDialog(
            onDismissRequest = { selectedPeer = null },
            title = { Text(peer.hostName.ifBlank { peer.dnsName }) },
            text = {
                Column {
                    DetailLine(stringResource(R.string.tailscale_device_name), peer.hostName)
                    DetailLine(stringResource(R.string.tailscale_dns), peer.dnsName)
                    DetailLine(stringResource(R.string.tailscale_os), peer.os)
                    DetailLine(stringResource(R.string.tailscale_ip), peer.ips.joinToString(", "))
                    DetailLine(
                        stringResource(R.string.tailscale_account),
                        peer.loginName
                    )
                    DetailLine(
                        stringResource(R.string.tailscale_rx_tx),
                        "${formatBytes(peer.rxBytes)} / ${formatBytes(peer.txBytes)}"
                    )
                    if (peer.exitNodeOption) {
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
                    scope.launch {
                        pingResult = pendingText
                        pingResult = withContext(Dispatchers.IO) {
                            TailscaleManager.ping(peer.ips.firstOrNull() ?: peer.hostName)
                        }.ifBlank { notRunningText }
                    }
                }) { Text(stringResource(R.string.tailscale_ping)) }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        Utils.setClipboard(context, peer.ips.firstOrNull().orEmpty())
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
private fun StatusCard(status: TailscaleStatus?, busy: Boolean) {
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
                            color = if (busy) Color(0xFFEF6C00) else statusColor(status?.backendState ?: ""),
                            shape = CircleShape
                        )
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (busy) stringResource(R.string.tailscale_starting)
                    else status?.let { stringResource(it.stateLabel().resourceId()) }
                        ?: stringResource(R.string.tailscale_not_running),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.weight(1f))
                if (status?.isRunning == true) {
                    Text(
                        text = status.tailscaleIps.firstOrNull().orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (status != null) {
                Spacer(modifier = Modifier.height(8.dp))
                HorizontalDivider()
                Spacer(modifier = Modifier.height(8.dp))
                if (status.loginName.isNotBlank()) {
                    DetailLine(stringResource(R.string.tailscale_account), status.loginName)
                }
                if (status.hostName.isNotBlank()) {
                    DetailLine(stringResource(R.string.tailscale_device_name), status.hostName)
                }
                if (status.tailscaleIps.isNotEmpty()) {
                    DetailLine(
                        stringResource(R.string.tailscale_ip),
                        status.tailscaleIps.joinToString(", ")
                    )
                }
                if (status.exitNodeName.isNotBlank()) {
                    DetailLine(stringResource(R.string.tailscale_exit_node), status.exitNodeName)
                }
            }
        }
    }
}

private fun TailscaleState.resourceId(): Int = when (this) {
    TailscaleState.RUNNING -> R.string.tailscale_state_running
    TailscaleState.NEEDS_LOGIN -> R.string.tailscale_state_needs_login
    TailscaleState.NEEDS_MACHINE_AUTH -> R.string.tailscale_state_needs_machine_auth
    TailscaleState.STARTING -> R.string.tailscale_state_starting
    TailscaleState.STOPPED -> R.string.tailscale_state_stopped
    TailscaleState.UNKNOWN -> R.string.tailscale_state_unknown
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
private fun PeerRow(peer: TailscalePeer, onClick: () -> Unit) {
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
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = peer.hostName.ifBlank { peer.dnsName },
                    style = MaterialTheme.typography.bodyLarge
                )
                if (peer.exitNode) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.tailscale_exit_node_badge),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            Text(
                text = listOfNotNull(
                    peer.os.takeIf { it.isNotBlank() },
                    peer.ips.firstOrNull(),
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

@Composable
private fun formatBytes(bytes: Long): String {
    if (bytes <= 0) return "0 ${stringResource(R.string.tailscale_bytes_b)}"
    val units = arrayOf(
        stringResource(R.string.tailscale_bytes_b),
        stringResource(R.string.tailscale_bytes_kb),
        stringResource(R.string.tailscale_bytes_mb),
        stringResource(R.string.tailscale_bytes_gb),
        stringResource(R.string.tailscale_bytes_tb)
    )
    var value = bytes.toDouble()
    var index = 0
    while (value >= 1024 && index < units.lastIndex) {
        value /= 1024
        index++
    }
    return if (index == 0) "${bytes} ${units[0]}" else String.format(Locale.getDefault(), "%.1f %s", value, units[index])
}
