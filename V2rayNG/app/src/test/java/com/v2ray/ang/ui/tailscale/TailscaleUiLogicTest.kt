package com.v2ray.ang.ui.tailscale

import com.v2ray.ang.tailscale.Phase
import com.v2ray.ang.tailscale.TailscalePeerUi
import com.v2ray.ang.tailscale.TailscaleUiState
import com.v2ray.ang.ui.mobile.tailscale.LastSeen
import com.v2ray.ang.ui.mobile.tailscale.LogLevel
import com.v2ray.ang.ui.mobile.tailscale.OsKind
import com.v2ray.ang.ui.mobile.tailscale.PeerConnection
import com.v2ray.ang.ui.mobile.tailscale.ScreenPhase
import com.v2ray.ang.ui.mobile.tailscale.DaemonStateAction
import com.v2ray.ang.ui.mobile.tailscale.customControlLabel
import com.v2ray.ang.ui.mobile.tailscale.daemonStateAction
import com.v2ray.ang.ui.mobile.tailscale.exitNodeCandidates
import com.v2ray.ang.ui.mobile.tailscale.filterLogs
import com.v2ray.ang.ui.mobile.tailscale.isDaemonAlive
import com.v2ray.ang.ui.mobile.tailscale.isOfficialControl
import com.v2ray.ang.ui.mobile.tailscale.lastSeen
import com.v2ray.ang.ui.mobile.tailscale.needsCoreRestartHint
import com.v2ray.ang.ui.mobile.tailscale.normalizeControlUrl
import com.v2ray.ang.ui.mobile.tailscale.onlineCount
import com.v2ray.ang.ui.mobile.tailscale.osKind
import com.v2ray.ang.ui.mobile.tailscale.parseDomainLines
import com.v2ray.ang.ui.mobile.tailscale.parseLogLine
import com.v2ray.ang.ui.mobile.tailscale.parseLogs
import com.v2ray.ang.ui.mobile.tailscale.parsePorts
import com.v2ray.ang.ui.mobile.tailscale.peerConnection
import com.v2ray.ang.ui.mobile.tailscale.peerDisplayName
import com.v2ray.ang.ui.mobile.tailscale.screenPhase
import com.v2ray.ang.ui.mobile.tailscale.sortPeers
import com.v2ray.ang.ui.mobile.tailscale.shouldReloadCoreWhenDaemonUnavailable
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TailscaleUiLogicTest {

    private fun peer(
        id: String,
        name: String,
        online: Boolean,
        exit: Boolean = false,
        dnsName: String = "",
    ) = TailscalePeerUi(
        id = id, name = name, dnsName = dnsName, os = "linux", ipv4 = "100.64.0.$id", ipv6 = "",
        online = online, lastSeenMs = 0, exitNodeCapable = exit, subnetRoutes = emptyList(),
        connection = "", clientVersion = "",
    )

    @Test
    fun screenPhaseFollowsSwitchThenDaemon() {
        assertEquals(ScreenPhase.OFF, screenPhase(false, TailscaleUiState(Phase.RUNNING)))
        assertEquals(ScreenPhase.STARTING, screenPhase(true, null))
        assertEquals(ScreenPhase.STARTING, screenPhase(true, TailscaleUiState(Phase.OFF)))
        assertEquals(ScreenPhase.NEEDS_LOGIN, screenPhase(true, TailscaleUiState(Phase.NEEDS_LOGIN)))
        assertEquals(ScreenPhase.RUNNING, screenPhase(true, TailscaleUiState(Phase.RUNNING)))
        assertEquals(ScreenPhase.ERROR, screenPhase(true, TailscaleUiState(Phase.ERROR)))
    }

    @Test
    fun daemonAliveOnlyWithNonOffState() {
        assertFalse(isDaemonAlive(null))
        assertFalse(isDaemonAlive(TailscaleUiState(Phase.OFF)))
        assertTrue(isDaemonAlive(TailscaleUiState(Phase.STARTING)))
    }

    @Test
    fun reloadsCoreOnlyForEnabledCoreSettingsWhenDaemonIsUnavailable() {
        assertTrue(shouldReloadCoreWhenDaemonUnavailable(true, true, true, Phase.ERROR))
        assertFalse(shouldReloadCoreWhenDaemonUnavailable(false, true, true, Phase.ERROR))
        assertFalse(shouldReloadCoreWhenDaemonUnavailable(true, false, true, Phase.ERROR))
        assertFalse(shouldReloadCoreWhenDaemonUnavailable(true, true, false, Phase.ERROR))
        assertFalse(shouldReloadCoreWhenDaemonUnavailable(true, true, true, Phase.RUNNING))
    }

    @Test
    fun sortsOnlineFirstThenByName() {
        val sorted = sortPeers(
            listOf(
                peer("1", "zeta", online = true),
                peer("2", "Alpha", online = false),
                peer("3", "beta", online = true),
                peer("4", "", online = true, dnsName = "gamma.tail.ts.net"),
            )
        )
        assertEquals(listOf("beta", "gamma", "zeta", "Alpha"), sorted.map(::peerDisplayName))
        assertEquals(3, onlineCount(sorted))
    }

    @Test
    fun exitCandidatesKeepSelectedNodeEvenIfNotCapable() {
        val peers = listOf(
            peer("1", "nas", online = true, exit = true),
            peer("2", "laptop", online = true),
            peer("3", "router", online = false, exit = true),
        )
        assertEquals(listOf("1", "3"), exitNodeCandidates(peers, "").map { it.id })
        assertEquals(listOf("2", "1", "3"), exitNodeCandidates(peers, "2").map { it.id })
    }

    @Test
    fun lastSeenBuckets() {
        val now = 1_000_000_000_000L
        val minute = 60_000L
        assertEquals(LastSeen.Unknown, lastSeen(0, now))
        assertEquals(LastSeen.JustNow, lastSeen(now - 30_000, now))
        assertEquals(LastSeen.JustNow, lastSeen(now + minute, now))
        assertEquals(LastSeen.Minutes(5), lastSeen(now - 5 * minute, now))
        assertEquals(LastSeen.Hours(2), lastSeen(now - 125 * minute, now))
        assertEquals(LastSeen.Days(3), lastSeen(now - 3 * 24 * 60 * minute, now))
        assertEquals(LastSeen.Months(2), lastSeen(now - 62 * 24 * 60 * minute, now))
        assertEquals(LastSeen.Years(1), lastSeen(now - 400L * 24 * 60 * minute, now))
    }

    @Test
    fun parsesConnection() {
        assertEquals(PeerConnection.Direct, peerConnection("direct"))
        assertEquals(PeerConnection.Relay("tok"), peerConnection("relay:tok"))
        assertEquals(PeerConnection.Relay(""), peerConnection("relay"))
        assertEquals(PeerConnection.Unknown, peerConnection(""))
    }

    @Test
    fun mapsOs() {
        assertEquals(OsKind.MAC, osKind("macOS"))
        assertEquals(OsKind.IOS, osKind("iOS"))
        assertEquals(OsKind.ANDROID, osKind("android"))
        assertEquals(OsKind.WINDOWS, osKind("windows"))
        assertEquals(OsKind.OTHER, osKind("freebsd"))
    }

    @Test
    fun controlServerDisplay() {
        assertTrue(isOfficialControl(""))
        assertTrue(isOfficialControl("https://controlplane.tailscale.com"))
        assertTrue(isOfficialControl("https://login.tailscale.com/"))
        assertNull(customControlLabel(""))
        assertEquals("hs.example.com", customControlLabel("https://hs.example.com"))
        assertEquals("hs.example.com:8443", customControlLabel("https://hs.example.com:8443/"))
        assertFalse(isOfficialControl("https://hs.example.com"))
    }

    @Test
    fun normalizesControlUrl() {
        assertEquals("", normalizeControlUrl("   "))
        assertEquals("https://hs.example.com", normalizeControlUrl(" https://hs.example.com/ "))
        assertNull(normalizeControlUrl("hs.example.com"))
        assertNull(normalizeControlUrl("ftp://hs.example.com"))
    }

    @Test
    fun parsesDomainLines() {
        assertEquals(
            listOf("domain:corp.example", "full:a.lan", "domain:b.lan"),
            parseDomainLines(" corp.example\nfull:a.lan, b.lan\n\ncorp.example ")
        )
    }

    @Test
    fun validatesPorts() {
        assertEquals(11808 to 15353, parsePorts("11808", " 15353 "))
        assertNull(parsePorts("53", "15353"))
        assertNull(parsePorts("70000", "15353"))
        assertNull(parsePorts("15353", "15353"))
        assertNull(parsePorts("", "15353"))
    }

    @Test
    fun parsesLogLines() {
        val plain = parseLogLine("2026/12/04 23:41:02 socks5: listening on 127.0.0.1:11808")
        assertEquals("23:41:02", plain.time)
        assertEquals(LogLevel.INFO, plain.level)
        assertEquals("socks5: listening on 127.0.0.1:11808", plain.message)

        val tagged = parseLogLine("2026/12/04 23:41:05.123456 W magicsock: no UDP path")
        assertEquals("23:41:05", tagged.time)
        assertEquals(LogLevel.WARN, tagged.level)
        assertEquals("magicsock: no UDP path", tagged.message)

        assertEquals(LogLevel.ERROR, parseLogLine("[E] dial failed").level)
        assertEquals(LogLevel.ERROR, parseLogLine("socks5: dial 100.70.2.115:3389 failed: i/o timeout").level)
        assertEquals(LogLevel.WARN, parseLogLine("health: warning: no DERP home").level)
        assertEquals("", parseLogLine("no timestamp here").time)
    }

    @Test
    fun filtersWarningsAndErrors() {
        val lines = parseLogs("a ok\n\nW b\nE c\n")
        assertEquals(3, lines.size)
        assertEquals(listOf("b", "c"), filterLogs(lines, warningsOnly = true).map { it.message })
        assertEquals(3, filterLogs(lines, warningsOnly = false).size)
    }

    @Test
    fun offAfterFailedStartKeepsErrorOtherwiseRestarts() {
        assertEquals(DaemonStateAction.KEEP_ERROR, daemonStateAction(Phase.ERROR, Phase.OFF))
        assertEquals(DaemonStateAction.RESTART, daemonStateAction(Phase.RUNNING, Phase.OFF))
        assertEquals(DaemonStateAction.RESTART, daemonStateAction(null, Phase.OFF))
        assertEquals(DaemonStateAction.APPLY, daemonStateAction(Phase.ERROR, Phase.ERROR))
        assertEquals(DaemonStateAction.APPLY, daemonStateAction(Phase.ERROR, Phase.STARTING))
    }

    @Test
    fun coreRestartHintUnlessDaemonIsUp() {
        assertFalse(needsCoreRestartHint(sentToDaemon = true, phase = Phase.RUNNING))
        assertFalse(needsCoreRestartHint(sentToDaemon = true, phase = Phase.NEEDS_LOGIN))
        assertTrue(needsCoreRestartHint(sentToDaemon = true, phase = Phase.ERROR))
        assertTrue(needsCoreRestartHint(sentToDaemon = false, phase = null))
    }
}
