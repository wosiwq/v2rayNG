package com.v2ray.ang.tailscale

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TailscaleStatusParseTest {

    private val runningJson = """
        {
          "backendState": "Running",
          "authUrl": "",
          "errMessage": "",
          "loginFinished": false,
          "hostname": "phone",
          "account": "me@example.com",
          "tailnet": "tail1234.ts.net",
          "selfIpv4": "100.64.0.1",
          "selfIpv6": "fd7a:115c:a1e0::1",
          "magicDnsSuffix": "tail1234.ts.net.",
          "exitNodeId": "n-exit",
          "exitNodeOnline": true,
          "health": ["warn one"],
          "subnetRoutes": ["192.168.50.0/24", "0.0.0.0/0"],
          "version": "1.106.4",
          "peers": [
            {
              "id": "n-offline",
              "name": "Zeta",
              "dnsName": "zeta.tail1234.ts.net.",
              "os": "linux",
              "ipv4": "100.64.0.9",
              "ipv6": "",
              "online": false,
              "lastSeenMs": 1764547200000,
              "exitNodeCapable": false,
              "subnetRoutes": ["192.168.50.0/24", "::/0"],
              "connection": "",
              "clientVersion": "1.90.0"
            },
            {
              "id": "n-exit",
              "name": "exit-box",
              "dnsName": "exit-box.tail1234.ts.net.",
              "os": "linux",
              "ipv4": "100.64.0.2",
              "ipv6": "fd7a:115c:a1e0::2",
              "online": true,
              "lastSeenMs": 0,
              "exitNodeCapable": true,
              "subnetRoutes": [],
              "connection": "relay:tok",
              "clientVersion": "1.92.1"
            },
            {
              "id": "n-alpha",
              "name": "alpha",
              "dnsName": "alpha.tail1234.ts.net.",
              "os": "macos",
              "ipv4": "100.64.0.3",
              "ipv6": "",
              "online": true,
              "lastSeenMs": 0,
              "exitNodeCapable": false,
              "subnetRoutes": ["10.10.0.0/16"],
              "connection": "direct",
              "clientVersion": "1.94.0"
            }
          ]
        }
    """.trimIndent()

    @Test
    fun parsesSnapshotAndMapsToUiState() {
        val snap = TailscaleStatusParser.parseSnapshot(runningJson)
        val ui = TailscaleStatusParser.toUiState(snap, desiredExitNodeId = "n-exit")

        assertEquals(Phase.RUNNING, ui.phase)
        assertEquals(ErrorCode.NONE, ui.error)
        assertNull(ui.authUrl)
        assertEquals("phone", ui.hostname)
        assertEquals("me@example.com", ui.account)
        assertEquals("tail1234.ts.net", ui.tailnet)
        assertEquals("100.64.0.1", ui.selfIpv4)
        assertEquals("fd7a:115c:a1e0::1", ui.selfIpv6)
        assertEquals("tail1234.ts.net", ui.magicDnsSuffix)
        assertEquals("n-exit", ui.exitNodeId)
        assertEquals(ExitNodeStatus.ONLINE, ui.exitNodeStatus)
        assertEquals("1.106.4", ui.version)
        assertEquals(listOf("alpha", "exit-box", "Zeta"), ui.peers.map { it.name })

        val exit = ui.peers.single { it.id == "n-exit" }
        assertEquals("exit-box.tail1234.ts.net", exit.dnsName)
        assertTrue(exit.exitNodeCapable)
        assertEquals("relay:tok", exit.connection)
        assertEquals("1.92.1", exit.clientVersion)

        val zeta = ui.peers.single { it.id == "n-offline" }
        assertFalse(zeta.online)
        assertEquals(1764547200000L, zeta.lastSeenMs)
        assertEquals(listOf("192.168.50.0/24"), zeta.subnetRoutes)
    }

    @Test
    fun exitNodeStatusReflectsSelectionAndAvailability() {
        val snap = TailscaleStatusParser.parseSnapshot(runningJson)

        assertEquals(
            ExitNodeStatus.NONE,
            TailscaleStatusParser.toUiState(snap, desiredExitNodeId = "").exitNodeStatus,
        )
        assertEquals(
            ExitNodeStatus.ONLINE,
            TailscaleStatusParser.toUiState(snap, desiredExitNodeId = "n-exit").exitNodeStatus,
        )
        assertEquals(
            ExitNodeStatus.UNAVAILABLE,
            TailscaleStatusParser.toUiState(snap, desiredExitNodeId = "n-other").exitNodeStatus,
        )
        assertEquals(
            ExitNodeStatus.UNAVAILABLE,
            TailscaleStatusParser.toUiState(snap.copy(exitNodeOnline = false), desiredExitNodeId = "n-exit").exitNodeStatus,
        )
        assertEquals(
            ExitNodeStatus.UNAVAILABLE,
            TailscaleStatusParser.toUiState(snap.copy(backendState = "Starting"), desiredExitNodeId = "n-exit").exitNodeStatus,
        )
    }

    @Test
    fun extractsAutoDomainsAndAcceptedRoutes() {
        val snap = TailscaleStatusParser.parseSnapshot(runningJson)

        val domains = TailscaleStatusParser.extractAutoDomains(snap)
        assertTrue("domain:tail1234.ts.net" in domains)
        assertTrue("full:phone" in domains)
        assertFalse("full:alpha.tail1234.ts.net" in domains)
        assertFalse("full:exit-box.tail1234.ts.net" in domains)
        assertFalse("full:zeta.tail1234.ts.net" in domains)
        assertTrue("full:alpha" in domains)
        assertTrue("full:exit-box" in domains)
        assertTrue("full:zeta" in domains)

        assertEquals(
            listOf("10.10.0.0/16", "192.168.50.0/24"),
            TailscaleStatusParser.extractAcceptedRoutes(snap, acceptRoutes = true),
        )
        assertEquals(
            emptyList<String>(),
            TailscaleStatusParser.extractAcceptedRoutes(snap, acceptRoutes = false),
        )
    }

    @Test
    fun extractAutoDomainsKeepsExternalDnsAndFiltersMagicDnsSuffixCaseInsensitively() {
        val snap = TailscaleStatusParser.parseSnapshot(runningJson).copy(
            magicDnsSuffix = "Tail1234.TS.Net",
            peers = listOf(
                TailscalePeerUi(
                    id = "p-same",
                    name = "NAS",
                    dnsName = "NAS.TAIL1234.TS.NET.",
                    os = "linux",
                    ipv4 = "100.64.0.10",
                    ipv6 = "",
                    online = true,
                    lastSeenMs = 0,
                    exitNodeCapable = false,
                    subnetRoutes = emptyList(),
                    connection = "direct",
                    clientVersion = "",
                ),
                TailscalePeerUi(
                    id = "p-ext",
                    name = "shared",
                    dnsName = "shared.other.example.",
                    os = "linux",
                    ipv4 = "100.64.0.11",
                    ipv6 = "",
                    online = true,
                    lastSeenMs = 0,
                    exitNodeCapable = false,
                    subnetRoutes = emptyList(),
                    connection = "direct",
                    clientVersion = "",
                ),
            ),
        )

        val domains = TailscaleStatusParser.extractAutoDomains(snap)
        assertTrue("domain:tail1234.ts.net" in domains)
        assertTrue("full:nas" in domains)
        assertFalse("full:nas.tail1234.ts.net" in domains)
        assertTrue("full:shared" in domains)
        assertTrue("full:shared.other.example" in domains)

        val noSuffixDomains = TailscaleStatusParser.extractAutoDomains(snap.copy(magicDnsSuffix = ""))
        assertTrue("full:nas.tail1234.ts.net" in noSuffixDomains)
        assertTrue("full:shared.other.example" in noSuffixDomains)
    }

    @Test
    fun extractAutoDomainsUsesMagicDnsLabelForShortName() {
        val snap = TailscaleStatusParser.parseSnapshot(runningJson).copy(
            magicDnsSuffix = "tailnet.internal",
            peers = listOf(
                TailscalePeerUi(
                    id = "p-mac",
                    name = "jhs's MacBook Pro",
                    dnsName = "jhss-macbook-pro.tailnet.internal.",
                    os = "macOS",
                    ipv4 = "100.64.0.2",
                    ipv6 = "",
                    online = true,
                    lastSeenMs = 0,
                    exitNodeCapable = false,
                    subnetRoutes = emptyList(),
                    connection = "direct",
                    clientVersion = "",
                ),
            ),
        )

        val domains = TailscaleStatusParser.extractAutoDomains(snap)
        assertTrue("full:jhss-macbook-pro" in domains)
        assertFalse(domains.any { it.contains("macbook pro", ignoreCase = true) })
    }

    @Test
    fun needsLoginKeepsAuthUrlAndRedactsErrors() {
        val snap = TailscaleStatusParser.parseSnapshot(
            """{"backendState":"NeedsLogin","authUrl":"https://login.tailscale.com/a/secret123","errMessage":"auth failed with tskey-auth-abc123"}"""
        )
        val ui = TailscaleStatusParser.toUiState(snap, desiredExitNodeId = "")

        assertEquals(Phase.NEEDS_LOGIN, ui.phase)
        assertEquals("https://login.tailscale.com/a/secret123", ui.authUrl)
        assertEquals(ErrorCode.LOGIN_FAILED, ui.error)
        assertFalse(ui.errorDetail.contains("abc123"))
        assertTrue(ui.errorDetail.contains("tskey-[redacted]"))
    }

    @Test
    fun routingDataWaitsForNetmapWhileStarting() {
        val noState = TailscaleStatusParser.parseSnapshot("""{"backendState":"NoState"}""")
        assertFalse(TailscaleStatusParser.hasRoutingData(noState))
        val starting = TailscaleStatusParser.parseSnapshot("""{"backendState":"Starting"}""")
        assertFalse(TailscaleStatusParser.hasRoutingData(starting))
        assertTrue(TailscaleStatusParser.hasRoutingData(starting.copy(selfIpv4 = "100.64.0.12")))
        val running = TailscaleStatusParser.parseSnapshot(runningJson)
        assertTrue(TailscaleStatusParser.hasRoutingData(running))
        val needsLogin = TailscaleStatusParser.parseSnapshot("""{"backendState":"NeedsLogin"}""")
        assertTrue(TailscaleStatusParser.hasRoutingData(needsLogin))
    }

    @Test
    fun autoDomainsSkipOsHostnameBeforeLogin() {
        val notLoggedIn = TailscaleStatusParser.parseSnapshot("""{"backendState":"NeedsLogin","hostname":"localhost"}""")
        assertTrue(TailscaleStatusParser.extractAutoDomains(notLoggedIn).isEmpty())
        val running = TailscaleStatusParser.parseSnapshot(runningJson)
        assertTrue("full:phone" in TailscaleStatusParser.extractAutoDomains(running))
    }

    @Test
    fun hostnameBeforeLoginUsesConfiguredName() {
        val snap = TailscaleStatusParser.parseSnapshot("""{"backendState":"NeedsLogin","hostname":"localhost"}""")
        assertEquals("Pixel 9", TailscaleStatusParser.toUiState(snap, "", fallbackHostname = "Pixel 9").hostname)
        assertEquals("localhost", TailscaleStatusParser.toUiState(snap, "").hostname)
        val registered = snap.copy(backendState = "Running", selfIpv4 = "100.64.0.7", hostname = "pixel-9")
        assertEquals("pixel-9", TailscaleStatusParser.toUiState(registered, "", fallbackHostname = "Pixel 9").hostname)
    }

    @Test
    fun classifiesErrorsCorrectly() {
        assertEquals(
            ErrorCode.PORT_IN_USE,
            TailscaleStatusParser.classifyErrorMessage("port_in_use: socks 127.0.0.1:11808: bind: address already in use"),
        )
        assertEquals(
            ErrorCode.PORT_IN_USE,
            TailscaleStatusParser.classifyErrorMessage("listen tcp 127.0.0.1:15353: bind: address already in use"),
        )
        assertEquals(
            ErrorCode.CONTROL_UNREACHABLE,
            TailscaleStatusParser.classifyErrorMessage("dial control: lookup headscale.invalid: no such host"),
        )
        assertEquals(
            ErrorCode.LOGIN_FAILED,
            TailscaleStatusParser.classifyErrorMessage("invalid auth key", duringLogin = true),
        )
        assertEquals(
            ErrorCode.START_FAILED,
            TailscaleStatusParser.classifyErrorMessage("unexpected state dir error"),
        )
    }

    @Test
    fun diffSettingsComputesMinimalActions() {
        val base = AppliedTailscaleSettings(
            hostname = "phone",
            controlUrl = "",
            socksPort = 11808,
            dnsPort = 15353,
            acceptRoutes = true,
            exitNodeId = "",
            extraDomains = listOf("domain:corp.example"),
        )

        val noChange = TailscaleStatusParser.diffSettings(base, base)
        assertFalse(noChange.restartBridge)
        assertFalse(noChange.updateHostname)
        assertFalse(noChange.rebindSocks)
        assertFalse(noChange.rebindDns)
        assertFalse(noChange.updateAcceptRoutes)
        assertFalse(noChange.updateExitNode)
        assertFalse(noChange.reloadCore)

        val portChange = TailscaleStatusParser.diffSettings(base, base.copy(socksPort = 11809))
        assertFalse(portChange.restartBridge)
        assertTrue(portChange.rebindSocks)
        assertFalse(portChange.rebindDns)
        assertTrue(portChange.reloadCore)

        val controlChange = TailscaleStatusParser.diffSettings(base, base.copy(controlUrl = "https://hs.example"))
        assertTrue(controlChange.restartBridge)
        assertFalse(controlChange.rebindSocks)
        assertTrue(controlChange.reloadCore)

        val extraDomainChange = TailscaleStatusParser.diffSettings(
            base,
            base.copy(extraDomains = listOf("domain:corp.example", "domain:lab.local")),
        )
        assertFalse(extraDomainChange.restartBridge)
        assertTrue(extraDomainChange.reloadCore)

        val exitSwitchBetweenTwoNodes = TailscaleStatusParser.diffSettings(
            base.copy(exitNodeId = "n-1"),
            base.copy(exitNodeId = "n-2"),
        )
        assertTrue(exitSwitchBetweenTwoNodes.updateExitNode)
        assertFalse(exitSwitchBetweenTwoNodes.reloadCore)

        val exitEnabled = TailscaleStatusParser.diffSettings(base, base.copy(exitNodeId = "n-1"))
        assertTrue(exitEnabled.updateExitNode)
        assertTrue(exitEnabled.reloadCore)
    }

    @Test
    fun malformedJsonHandledSafely() {
        val empty = TailscaleStatusParser.parseSnapshot("{}")
        assertEquals("Stopped", empty.backendState)
        assertTrue(empty.peers.isEmpty())

        val odd = TailscaleStatusParser.parseSnapshot(
            """{"backendState":null,"peers":["bad",{"id":"","name":"skip"},{"id":"p1","name":null,"subnetRoutes":["0.0.0.0/0","10.0.0.0/8"]}]}"""
        )
        assertEquals("Stopped", odd.backendState)
        assertEquals(1, odd.peers.size)
        assertEquals("p1", odd.peers[0].id)
        assertEquals(listOf("10.0.0.0/8"), odd.peers[0].subnetRoutes)

        assertThrows(RuntimeException::class.java) { TailscaleStatusParser.parseSnapshot("") }
        assertThrows(RuntimeException::class.java) { TailscaleStatusParser.parseSnapshot("[]") }
    }
}
