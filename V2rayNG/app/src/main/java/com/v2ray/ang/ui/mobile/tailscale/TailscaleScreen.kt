package com.v2ray.ang.ui.mobile.tailscale

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.v2ray.ang.R
import com.v2ray.ang.tailscale.ErrorCode
import com.v2ray.ang.tailscale.ExitNodeStatus
import com.v2ray.ang.tailscale.TailscalePeerUi
import com.v2ray.ang.ui.mobile.compose.AppDivider
import com.v2ray.ang.ui.mobile.compose.AppTopBar
import com.v2ray.ang.ui.mobile.compose.CollapsiblePreferenceGroupHeader
import com.v2ray.ang.ui.mobile.compose.ConfirmDialog
import com.v2ray.ang.ui.mobile.compose.NavigationBarsBottomPadding
import com.v2ray.ang.ui.mobile.compose.PreferenceGroupHeader
import com.v2ray.ang.ui.mobile.compose.verticalScrollbar

const val TAILSCALE_ADMIN_URL = "https://login.tailscale.com/admin/machines"

class TailscaleActions(
    val onBack: () -> Unit = {},
    val onToggle: (Boolean) -> Unit = {},
    val onRefresh: () -> Unit = {},
    val onLogin: () -> Unit = {},
    val onLoginAuthKey: (String) -> Unit = {},
    val onLogout: () -> Unit = {},
    val onSwitchAccount: () -> Unit = {},
    val onSetExitNode: (String) -> Unit = {},
    val onPing: (peerId: String, ip: String) -> Unit = { _, _ -> },
    val onClearPing: () -> Unit = {},
    val onAcceptRoutes: (Boolean) -> Unit = {},
    val onHostname: (String) -> Unit = {},
    val onControlUrl: (String) -> Unit = {},
    val onAuthKey: (String) -> Unit = {},
    val onExtraDomains: (List<String>) -> Unit = {},
    val onPorts: (socks: Int, dns: Int) -> Unit = { _, _ -> },
    val onOpenLogs: () -> Unit = {},
    val onStartV2ray: () -> Unit = {},
    val onOpenUrl: (String) -> Unit = {},
)

private enum class TailscaleDialog { HOSTNAME, CONTROL_URL, AUTH_KEY, AUTH_KEY_LOGIN, DOMAINS, PORTS, EXIT_NODE, LOGOUT, SWITCH_ACCOUNT }

@Composable
fun TailscaleScreen(
    state: TailscaleScreenState,
    actions: TailscaleActions,
    nowMs: Long = System.currentTimeMillis(),
    initialAdvancedExpanded: Boolean = false,
    initialMenuExpanded: Boolean = false,
) {
    val phase = state.phase
    var dialog by rememberSaveable { mutableStateOf<TailscaleDialog?>(null) }
    var advancedExpanded by rememberSaveable { mutableStateOf(initialAdvancedExpanded) }
    var menuExpanded by remember { mutableStateOf(initialMenuExpanded) }
    var selectedPeerId by rememberSaveable { mutableStateOf<String?>(null) }
    val peers = remember(state.daemon?.peers) { sortPeers(state.daemon?.peers.orEmpty()) }
    val exitNodeId = state.daemon?.exitNodeId.orEmpty()
    val official = isOfficialControl(state.settings.controlUrl)

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            AppTopBar(
                title = stringResource(R.string.tailscale_title),
                onBackClick = actions.onBack,
                actions = {
                    if (phase != ScreenPhase.OFF) {
                        Box {
                            IconButton(onClick = { menuExpanded = true }) {
                                Icon(
                                    painterResource(R.drawable.ic_more_vert_24dp),
                                    contentDescription = stringResource(R.string.tailscale_more)
                                )
                            }
                            TailscaleMenu(
                                expanded = menuExpanded,
                                onDismiss = { menuExpanded = false },
                                showAdminConsole = official,
                                signedIn = isSignedIn(phase),
                                onRefresh = actions.onRefresh,
                                onAdminConsole = { actions.onOpenUrl(TAILSCALE_ADMIN_URL) },
                                onSwitchAccount = { dialog = TailscaleDialog.SWITCH_ACCOUNT },
                                onLogout = { dialog = TailscaleDialog.LOGOUT },
                            )
                        }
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
            item(key = "status") {
                StatusCard(
                    state = state,
                    onToggle = actions.onToggle,
                    onLogin = actions.onLogin,
                    onAuthKeyLogin = { dialog = TailscaleDialog.AUTH_KEY_LOGIN },
                    onEditPorts = { dialog = TailscaleDialog.PORTS },
                )
            }
            if (state.enabled && state.v2rayRunning == false) {
                item(key = "v2ray") { V2rayNotRunningBanner(onStart = actions.onStartV2ray) }
            }
            when (phase) {
                ScreenPhase.OFF -> offContent(
                    controlUrl = state.settings.controlUrl,
                    hostname = state.settings.hostname,
                    onControl = { dialog = TailscaleDialog.CONTROL_URL },
                    onHostname = { dialog = TailscaleDialog.HOSTNAME },
                )

                ScreenPhase.NEEDS_LOGIN -> needsLoginContent(
                    controlUrl = state.settings.controlUrl,
                    hostname = state.settings.hostname.ifBlank { state.daemon?.hostname.orEmpty() },
                    onControl = { dialog = TailscaleDialog.CONTROL_URL },
                    onHostname = { dialog = TailscaleDialog.HOSTNAME },
                )

                ScreenPhase.RUNNING -> runningContent(
                    state = state,
                    peers = peers,
                    exitNodeId = exitNodeId,
                    nowMs = nowMs,
                    onPickExitNode = { dialog = TailscaleDialog.EXIT_NODE },
                    onClearExitNode = { actions.onSetExitNode("") },
                    onPeer = {
                        actions.onClearPing()
                        selectedPeerId = it
                    },
                )

                else -> Unit
            }
            if (phase != ScreenPhase.OFF) {
                advancedContent(
                    expanded = advancedExpanded,
                    onExpandedChange = { advancedExpanded = it },
                    state = state,
                    onAcceptRoutes = actions.onAcceptRoutes,
                    onDialog = { dialog = it },
                    onOpenLogs = actions.onOpenLogs,
                )
            }
            item(key = "bottom") { Spacer(Modifier.height(24.dp)) }
        }
    }

    val selectedPeer = peers.firstOrNull { it.id == selectedPeerId }
    if (selectedPeer != null) {
        PeerSheet(
            peer = selectedPeer,
            isExitNode = selectedPeer.id == exitNodeId,
            ping = state.ping?.takeIf { it.peerId == selectedPeer.id },
            nowMs = nowMs,
            onPing = { actions.onPing(selectedPeer.id, selectedPeer.ipv4.ifBlank { selectedPeer.ipv6 }) },
            onToggleExitNode = {
                actions.onSetExitNode(if (selectedPeer.id == exitNodeId) "" else selectedPeer.id)
            },
            onDismiss = {
                selectedPeerId = null
                actions.onClearPing()
            },
        )
    }

    when (dialog) {
        TailscaleDialog.HOSTNAME -> HostnameDialog(
            initial = state.settings.hostname,
            onSave = actions.onHostname,
            onDismiss = { dialog = null },
        )

        TailscaleDialog.CONTROL_URL -> ControlUrlDialog(
            initial = state.settings.controlUrl,
            onSave = actions.onControlUrl,
            onDismiss = { dialog = null },
        )

        TailscaleDialog.AUTH_KEY -> AuthKeyDialog(
            isSet = state.settings.authKeySet,
            loginNow = false,
            onSave = actions.onAuthKey,
            onDismiss = { dialog = null },
        )

        TailscaleDialog.AUTH_KEY_LOGIN -> AuthKeyDialog(
            isSet = false,
            loginNow = true,
            onSave = actions.onLoginAuthKey,
            onDismiss = { dialog = null },
        )

        TailscaleDialog.DOMAINS -> DomainsDialog(
            initial = state.settings.extraDomains,
            onSave = actions.onExtraDomains,
            onDismiss = { dialog = null },
        )

        TailscaleDialog.PORTS -> PortsDialog(
            socks = state.settings.socksPort,
            dns = state.settings.dnsPort,
            onSave = actions.onPorts,
            onDismiss = { dialog = null },
        )

        TailscaleDialog.EXIT_NODE -> ExitNodeDialog(
            candidates = exitNodeCandidates(peers, exitNodeId),
            selectedId = exitNodeId,
            onSelected = actions.onSetExitNode,
            onDismiss = { dialog = null },
        )

        TailscaleDialog.LOGOUT -> ConfirmDialog(
            title = stringResource(R.string.tailscale_logout),
            message = stringResource(R.string.tailscale_logout_confirm),
            confirmText = stringResource(R.string.tailscale_logout),
            onConfirm = actions.onLogout,
            onDismiss = { dialog = null },
        )

        TailscaleDialog.SWITCH_ACCOUNT -> ConfirmDialog(
            title = stringResource(R.string.tailscale_switch_account),
            message = stringResource(R.string.tailscale_switch_account_confirm),
            confirmText = stringResource(R.string.tailscale_switch_account),
            onConfirm = actions.onSwitchAccount,
            onDismiss = { dialog = null },
        )

        null -> Unit
    }
}

@Composable
fun TailscaleMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    showAdminConsole: Boolean,
    signedIn: Boolean,
    onRefresh: () -> Unit,
    onAdminConsole: () -> Unit,
    onSwitchAccount: () -> Unit,
    onLogout: () -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        DropdownMenuItem(
            text = { Text(stringResource(R.string.tailscale_refresh)) },
            onClick = { onDismiss(); onRefresh() }
        )
        if (showAdminConsole) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.tailscale_admin_console)) },
                onClick = { onDismiss(); onAdminConsole() }
            )
        }
        if (signedIn) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.tailscale_switch_account)) },
                onClick = { onDismiss(); onSwitchAccount() }
            )
            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
            DropdownMenuItem(
                text = { Text(stringResource(R.string.tailscale_logout), color = MaterialTheme.colorScheme.error) },
                onClick = { onDismiss(); onLogout() }
            )
        }
    }
}

@Composable
private fun StatusCard(
    state: TailscaleScreenState,
    onToggle: (Boolean) -> Unit,
    onLogin: () -> Unit,
    onAuthKeyLogin: () -> Unit,
    onEditPorts: () -> Unit,
) {
    val phase = state.phase
    val daemon = state.daemon
    val hostname = daemon?.hostname.orEmpty().ifBlank { state.settings.hostname }
    val (dotColor, title) = when (phase) {
        ScreenPhase.OFF -> MaterialTheme.colorScheme.outline to stringResource(R.string.tailscale_phase_off)
        ScreenPhase.STARTING -> tailscaleWarningColor() to stringResource(R.string.tailscale_phase_starting)
        ScreenPhase.NEEDS_LOGIN -> tailscaleWarningColor() to stringResource(R.string.tailscale_phase_needs_login)
        ScreenPhase.NEEDS_MACHINE_AUTH -> tailscaleWarningColor() to stringResource(R.string.tailscale_phase_needs_machine_auth)
        ScreenPhase.RUNNING -> tailscaleOnlineColor() to stringResource(R.string.tailscale_phase_running)
        ScreenPhase.STOPPING -> MaterialTheme.colorScheme.outline to stringResource(R.string.tailscale_phase_stopping)
        ScreenPhase.ERROR -> MaterialTheme.colorScheme.error to stringResource(R.string.tailscale_phase_error)
    }
    val subtitle = when (phase) {
        ScreenPhase.OFF -> stringResource(R.string.tailscale_off_summary)
        ScreenPhase.NEEDS_LOGIN -> joinDot(hostname, stringResource(R.string.tailscale_needs_login_summary))
        ScreenPhase.NEEDS_MACHINE_AUTH -> joinDot(hostname, stringResource(R.string.tailscale_needs_machine_auth_summary))
        ScreenPhase.RUNNING -> joinDot(hostname, daemon?.account.orEmpty())
        else -> hostname
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusDot(dotColor)
                        Spacer(Modifier.width(8.dp))
                        Text(text = title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                    }
                    if (subtitle.isNotBlank()) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                TailscaleSwitch(
                    checked = state.enabled,
                    onCheckedChange = onToggle,
                    description = stringResource(R.string.tailscale_enable)
                )
            }

            val ip = daemon?.selfIpv4.orEmpty().ifBlank { daemon?.selfIpv6.orEmpty() }
            if (phase == ScreenPhase.RUNNING && ip.isNotBlank()) {
                IpChip(ip)
            }

            if (phase == ScreenPhase.NEEDS_LOGIN) {
                Button(
                    onClick = onLogin,
                    enabled = !state.loginPending,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                ) {
                    if (state.loginPending) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(stringResource(R.string.tailscale_login_browser))
                }
                TextButton(onClick = onAuthKeyLogin, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.tailscale_login_auth_key))
                }
            }

            if (phase != ScreenPhase.OFF && daemon != null && daemon.error != ErrorCode.NONE) {
                ErrorBlock(error = daemon.error, detail = daemon.errorDetail, onEditPorts = onEditPorts)
            }
        }
    }
}

@Composable
private fun IpChip(ip: String) {
    val copy = rememberCopy()
    Surface(
        onClick = { copy(ip) },
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.background,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier
                .height(36.dp)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(text = ip, style = MaterialTheme.typography.bodyMedium, fontFamily = MonoFamily)
            Icon(
                painter = painterResource(R.drawable.ic_copy),
                contentDescription = stringResource(R.string.tailscale_copy),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

@Composable
private fun ErrorBlock(error: ErrorCode, detail: String, onEditPorts: () -> Unit) {
    val message = when (error) {
        ErrorCode.PORT_IN_USE -> stringResource(R.string.tailscale_error_port_in_use)
        ErrorCode.START_FAILED -> stringResource(R.string.tailscale_error_start_failed)
        ErrorCode.LOGIN_FAILED -> stringResource(R.string.tailscale_error_login_failed)
        ErrorCode.CONTROL_UNREACHABLE -> stringResource(R.string.tailscale_error_control_unreachable)
        ErrorCode.NONE -> return
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(text = message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        if (detail.isNotBlank()) {
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (error == ErrorCode.PORT_IN_USE) {
            TextButton(onClick = onEditPorts, contentPadding = ButtonDefaults.TextButtonContentPadding) {
                Text(stringResource(R.string.tailscale_error_port_action))
            }
        }
    }
}

@Composable
private fun V2rayNotRunningBanner(onStart: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 12.dp)
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = stringResource(R.string.tailscale_v2ray_not_running),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = onStart,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.tertiary,
                    contentColor = MaterialTheme.colorScheme.onTertiary
                ),
                modifier = Modifier.height(36.dp)
            ) {
                Text(stringResource(R.string.tailscale_v2ray_start))
            }
        }
    }
}

private fun LazyListScope.offContent(
    controlUrl: String,
    hostname: String,
    onControl: () -> Unit,
    onHostname: () -> Unit,
) {
    item(key = "how") {
        Column {
            PreferenceGroupHeader(title = stringResource(R.string.tailscale_how_it_works), modifier = Modifier.padding(top = 8.dp))
            Column(
                modifier = Modifier.padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                HowStep(1, stringResource(R.string.tailscale_how_step1))
                HowStep(2, stringResource(R.string.tailscale_how_step2))
                HowStep(3, stringResource(R.string.tailscale_how_step3))
            }
        }
    }
    item(key = "before_enable") {
        Column {
            PreferenceGroupHeader(title = stringResource(R.string.tailscale_before_enable), modifier = Modifier.padding(top = 12.dp))
            TailscaleItem(
                title = stringResource(R.string.tailscale_control_url),
                summary = customControlLabel(controlUrl) ?: stringResource(R.string.tailscale_control_default),
                onClick = onControl
            )
            TailscaleItem(
                title = stringResource(R.string.tailscale_hostname),
                summary = hostname.ifBlank { stringResource(R.string.tailscale_hostname_auto) },
                onClick = onHostname
            )
        }
    }
}

@Composable
private fun HowStep(number: Int, text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(
            modifier = Modifier
                .size(24.dp)
                .background(MaterialTheme.colorScheme.secondaryContainer, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = number.toString(),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
        }
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
    }
}

private fun LazyListScope.needsLoginContent(
    controlUrl: String,
    hostname: String,
    onControl: () -> Unit,
    onHostname: () -> Unit,
) {
    item(key = "before_login") {
        Column {
            PreferenceGroupHeader(title = stringResource(R.string.tailscale_before_login), modifier = Modifier.padding(top = 8.dp))
            TailscaleItem(
                title = stringResource(R.string.tailscale_control_url),
                summary = customControlLabel(controlUrl) ?: stringResource(R.string.tailscale_control_default_login_hint),
                onClick = onControl
            )
            TailscaleItem(
                title = stringResource(R.string.tailscale_hostname),
                summary = hostname.ifBlank { stringResource(R.string.tailscale_hostname_auto) },
                onClick = onHostname
            )
            Text(
                text = stringResource(R.string.tailscale_login_footer),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp)
            )
        }
    }
}

private fun LazyListScope.runningContent(
    state: TailscaleScreenState,
    peers: List<TailscalePeerUi>,
    exitNodeId: String,
    nowMs: Long,
    onPickExitNode: () -> Unit,
    onClearExitNode: () -> Unit,
    onPeer: (String) -> Unit,
) {
    val exitPeer = peers.firstOrNull { it.id == exitNodeId }
    item(key = "exit_node") {
        Column {
            PreferenceGroupHeader(title = stringResource(R.string.tailscale_exit_node), modifier = Modifier.padding(top = 8.dp))
            TailscaleItem(
                title = when {
                    exitNodeId.isEmpty() -> stringResource(R.string.tailscale_exit_node_none)
                    exitPeer != null -> peerDisplayName(exitPeer)
                    else -> exitNodeId
                },
                summary = stringResource(
                    if (exitNodeId.isEmpty()) R.string.tailscale_exit_node_summary
                    else R.string.tailscale_exit_node_active_summary
                ),
                onClick = onPickExitNode,
                trailing = { ChevronIcon() }
            )
        }
    }
    if (exitNodeId.isNotEmpty() && state.daemon?.exitNodeStatus == ExitNodeStatus.UNAVAILABLE) {
        item(key = "exit_unavailable") {
            ExitNodeUnavailableCard(
                name = exitPeer?.let { peerDisplayName(it) } ?: exitNodeId,
                onChange = onPickExitNode,
                onStop = onClearExitNode,
            )
        }
    }
    item(key = "devices_header") {
        PreferenceGroupHeader(
            title = stringResource(R.string.tailscale_devices_header, onlineCount(peers), peers.size),
            modifier = Modifier.padding(top = 8.dp)
        )
    }
    if (peers.isEmpty()) {
        item(key = "devices_empty") {
            Text(
                text = stringResource(R.string.tailscale_devices_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
            )
        }
    } else {
        items(peers, key = { "peer_${it.id}" }) { peer ->
            PeerRow(peer = peer, isExitNode = peer.id == exitNodeId, nowMs = nowMs, onClick = { onPeer(peer.id) })
        }
    }
}

@Composable
private fun ExitNodeUnavailableCard(name: String, onChange: () -> Unit, onStop: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
    ) {
        Column(modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp)) {
            Text(
                text = stringResource(R.string.tailscale_exit_node_unavailable, name),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(end = 8.dp)
            )
            Row(modifier = Modifier.align(Alignment.End)) {
                TextButton(onClick = onStop) { Text(stringResource(R.string.tailscale_exit_node_stop)) }
                TextButton(onClick = onChange) { Text(stringResource(R.string.tailscale_exit_node_change)) }
            }
        }
    }
}

@Composable
private fun PeerRow(peer: TailscalePeerUi, isExitNode: Boolean, nowMs: Long, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .alpha(if (peer.online) 1f else 0.6f),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        OsAvatar(peer.os)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = peerDisplayName(peer),
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (isExitNode) {
                    Tag(
                        text = stringResource(R.string.tailscale_exit_node_in_use),
                        container = MaterialTheme.colorScheme.primary,
                        content = MaterialTheme.colorScheme.onPrimary
                    )
                } else if (peer.exitNodeCapable) {
                    Tag(
                        text = stringResource(R.string.tailscale_exit_node),
                        container = MaterialTheme.colorScheme.primaryContainer,
                        content = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
            }
            val ip = peer.ipv4.ifBlank { peer.ipv6 }
            if (ip.isNotBlank()) {
                Text(
                    text = ip,
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = MonoFamily,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }
        }
        Text(
            text = if (peer.online) stringResource(R.string.tailscale_online) else lastSeenText(lastSeen(peer.lastSeenMs, nowMs)),
            style = MaterialTheme.typography.labelMedium,
            color = if (peer.online) tailscaleOnlineColor() else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

private fun LazyListScope.advancedContent(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    state: TailscaleScreenState,
    onAcceptRoutes: (Boolean) -> Unit,
    onDialog: (TailscaleDialog) -> Unit,
    onOpenLogs: () -> Unit,
) {
    item(key = "advanced_header") {
        Column(modifier = Modifier.padding(top = 8.dp)) {
            AppDivider()
            CollapsiblePreferenceGroupHeader(
                title = stringResource(R.string.tailscale_advanced),
                expanded = expanded,
                onExpandedChange = onExpandedChange,
                modifier = Modifier.padding(top = 8.dp)
            )
            if (!expanded) {
                Text(
                    text = stringResource(R.string.tailscale_advanced_collapsed_summary),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
                )
            }
        }
    }
    if (!expanded) return
    val settings = state.settings
    item(key = "advanced_items") {
        Column {
            TailscaleItem(
                title = stringResource(R.string.tailscale_accept_routes),
                summary = stringResource(R.string.tailscale_accept_routes_summary),
                onClick = { onAcceptRoutes(!settings.acceptRoutes) },
                trailing = {
                    TailscaleSwitch(
                        checked = settings.acceptRoutes,
                        onCheckedChange = onAcceptRoutes,
                        description = stringResource(R.string.tailscale_accept_routes)
                    )
                }
            )
            TailscaleItem(
                title = stringResource(R.string.tailscale_hostname),
                summary = stringResource(R.string.tailscale_hostname_summary),
                value = settings.hostname.ifBlank { state.daemon?.hostname.orEmpty() }
                    .ifBlank { stringResource(R.string.tailscale_hostname_auto) },
                onClick = { onDialog(TailscaleDialog.HOSTNAME) }
            )
            TailscaleItem(
                title = stringResource(R.string.tailscale_control_url),
                summary = stringResource(R.string.tailscale_control_url_summary),
                value = customControlLabel(settings.controlUrl) ?: stringResource(R.string.tailscale_control_official),
                onClick = { onDialog(TailscaleDialog.CONTROL_URL) }
            )
            TailscaleItem(
                title = stringResource(R.string.tailscale_auth_key),
                summary = stringResource(R.string.tailscale_auth_key_summary),
                value = stringResource(if (settings.authKeySet) R.string.tailscale_value_set else R.string.tailscale_value_not_set),
                onClick = { onDialog(TailscaleDialog.AUTH_KEY) }
            )
            TailscaleItem(
                title = stringResource(R.string.tailscale_extra_domains),
                summary = stringResource(R.string.tailscale_extra_domains_summary),
                value = if (settings.extraDomains.isEmpty()) stringResource(R.string.tailscale_value_none_added)
                else pluralStringResource(R.plurals.tailscale_extra_domains_count, settings.extraDomains.size, settings.extraDomains.size),
                onClick = { onDialog(TailscaleDialog.DOMAINS) }
            )
            TailscaleItem(
                title = stringResource(R.string.tailscale_ports),
                summary = stringResource(R.string.tailscale_ports_summary, settings.socksPort, settings.dnsPort),
                onClick = { onDialog(TailscaleDialog.PORTS) },
                trailing = { ChevronIcon() }
            )
            TailscaleItem(
                title = stringResource(R.string.tailscale_logs),
                summary = stringResource(R.string.tailscale_logs_summary),
                onClick = onOpenLogs,
                trailing = { ChevronIcon() }
            )
        }
    }
}
