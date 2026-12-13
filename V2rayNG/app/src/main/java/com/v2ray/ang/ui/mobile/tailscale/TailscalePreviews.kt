package com.v2ray.ang.ui.mobile.tailscale

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.v2ray.ang.tailscale.Phase
import com.v2ray.ang.tailscale.TailscalePeerUi
import com.v2ray.ang.tailscale.TailscaleUiState
import com.v2ray.ang.ui.mobile.compose.AppTheme

private const val PREVIEW_NOW = 1_800_000_000_000L
private const val DAY = 86_400_000L

private fun previewPeer(
    id: String, name: String, os: String, ip: String, online: Boolean,
    exit: Boolean = false, lastSeenMs: Long = 0, connection: String = "direct",
) = TailscalePeerUi(
    id = id, name = name, dnsName = "$name.tail1a2b3.ts.net", os = os,
    ipv4 = ip, ipv6 = "fd7a:115c:a1e0::5a01:414", online = online, lastSeenMs = lastSeenMs,
    exitNodeCapable = exit, subnetRoutes = if (name == "home-nas") listOf("192.168.50.0/24") else emptyList(),
    connection = connection, clientVersion = "1.106.4",
)

private val previewPeers = listOf(
    previewPeer("n1", "home-nas", "linux", "100.88.4.20", true, exit = true),
    previewPeer("n2", "macbook-pro", "macOS", "100.92.31.7", true),
    previewPeer("n3", "office-pc", "windows", "100.70.2.115", true, connection = "relay:tok"),
    previewPeer("n4", "router", "linux", "100.64.9.1", true, exit = true),
    previewPeer("n5", "ipad", "iOS", "100.111.40.3", false, lastSeenMs = PREVIEW_NOW - 3 * DAY),
    previewPeer("n6", "old-phone", "android", "100.77.0.58", false, lastSeenMs = PREVIEW_NOW - 62 * DAY),
)

private val runningState = TailscaleScreenState(
    enabled = true,
    v2rayRunning = false,
    daemon = TailscaleUiState(
        phase = Phase.RUNNING, hostname = "pixel-9", account = "wosiwq@github",
        selfIpv4 = "100.101.12.34", peers = previewPeers, version = "1.106.4",
    ),
)

@Composable
private fun PreviewScreen(state: TailscaleScreenState, advanced: Boolean = false, menu: Boolean = false) {
    AppTheme(darkTheme = false) {
        TailscaleScreen(state, TailscaleActions(), nowMs = PREVIEW_NOW, initialAdvancedExpanded = advanced, initialMenuExpanded = menu)
    }
}

@Preview(name = "Main", widthDp = 390, heightDp = 980)
@Composable
private fun MainPreview() = PreviewScreen(runningState)

@Preview(name = "NeedsLogin", widthDp = 390, heightDp = 844)
@Composable
private fun NeedsLoginPreview() = PreviewScreen(
    TailscaleScreenState(
        enabled = true,
        v2rayRunning = true,
        daemon = TailscaleUiState(phase = Phase.NEEDS_LOGIN, hostname = "pixel-9"),
    )
)

@Preview(name = "Off", widthDp = 390, heightDp = 844)
@Composable
private fun OffPreview() = PreviewScreen(TailscaleScreenState(enabled = false))

@Preview(name = "PeerSheet", widthDp = 390)
@Composable
private fun PeerSheetPreview() {
    AppTheme(darkTheme = false) {
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
            PeerDetailContent(
                peer = previewPeers.first(), isExitNode = false, ping = null, nowMs = PREVIEW_NOW,
                onPing = {}, onToggleExitNode = {},
            )
        }
    }
}

@Preview(name = "Advanced", widthDp = 390, heightDp = 1600)
@Composable
private fun AdvancedPreview() = PreviewScreen(runningState.copy(v2rayRunning = true), advanced = true)

@Preview(name = "Logs", widthDp = 390, heightDp = 844)
@Composable
private fun LogsPreview() {
    val text = """
        2026/12/04 23:41:02 tsbridge: start hostname=pixel-9
        2026/12/04 23:41:02 socks5: listening on 127.0.0.1:11808 (tcp+udp)
        2026/12/04 23:41:05 [W] magicsock: home-nas no UDP path yet, using DERP(tok)
        2026/12/04 23:58:40 socks5: dial 100.70.2.115:3389: i/o timeout error
    """.trimIndent()
    AppTheme(darkTheme = false) {
        TailscaleLogsScreen(
            state = TailscaleLogsState(loading = false, text = text, lines = parseLogs(text)),
            onBack = {}, onCopy = {}, onShare = {},
        )
    }
}

@Preview(name = "Menu", widthDp = 390, heightDp = 844)
@Composable
private fun MenuPreview() = PreviewScreen(runningState.copy(v2rayRunning = true), menu = true)
