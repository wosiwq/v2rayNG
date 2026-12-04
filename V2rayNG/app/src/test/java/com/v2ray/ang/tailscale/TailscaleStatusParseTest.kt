package com.v2ray.ang.tailscale

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TailscaleStatusParseTest {

    private val runningJson = """
        {
          "BackendState": "Running",
          "AuthURL": "",
          "TailscaleIPs": ["100.64.0.1", "fd7a:115c:a1e0::1"],
          "Health": ["warn one", "warn two"],
          "CurrentTailnet": {"MagicDNSSuffix": "tail1234.ts.net"},
          "Self": {
            "ID": "self-id",
            "HostName": "phone",
            "DNSName": "phone.tail1234.ts.net.",
            "UserID": 42
          },
          "ExitNodeStatus": {"ID": "n-exit"},
          "Peer": {
            "nodekey:aaa": {
              "ID": "n-offline",
              "HostName": "Zeta",
              "DNSName": "zeta.tail1234.ts.net.",
              "OS": "linux",
              "TailscaleIPs": ["100.64.0.9"],
              "Online": false,
              "UserID": 42,
              "LastSeen": "2026-12-01T00:00:00Z",
              "PrimaryRoutes": ["192.168.50.0/24"],
              "AllowedIPs": ["100.64.0.9/32", "192.168.50.0/24"]
            },
            "nodekey:bbb": {
              "ID": "n-exit",
              "HostName": "exit-box",
              "DNSName": "exit-box.tail1234.ts.net.",
              "OS": "linux",
              "TailscaleIPs": ["100.64.0.2", "fd7a:115c:a1e0::2"],
              "Online": true,
              "Active": true,
              "ExitNode": true,
              "ExitNodeOption": true,
              "RxBytes": 1234567890123,
              "TxBytes": 42,
              "Relay": "tok",
              "UserID": 7
            },
            "nodekey:ccc": {
              "HostName": "alpha",
              "DNSName": "alpha.tail1234.ts.net.",
              "Online": true,
              "Expired": true,
              "TailscaleIPs": ["100.64.0.3"],
              "UserID": 42
            }
          },
          "User": {
            "42": {"LoginName": "me@example.com", "DisplayName": "Me", "ProfilePicURL": "https://pic/me"},
            "7": {"LoginName": "other@example.com", "DisplayName": "Other"}
          }
        }
    """.trimIndent()

    @Test
    fun parsesSelfAndBackendState() {
        val s = TailscaleStatus.parse(runningJson)

        assertEquals("Running", s.backendState)
        assertTrue(s.isRunning)
        assertFalse(s.needsLogin)
        assertFalse(s.isStopped)
        assertEquals(TailscaleState.RUNNING, s.stateLabel())
        assertEquals(listOf("100.64.0.1", "fd7a:115c:a1e0::1"), s.tailscaleIps)
        assertEquals("tail1234.ts.net", s.magicDnsSuffix)
        assertEquals("phone", s.hostName)
        assertEquals("phone.tail1234.ts.net", s.dnsName)
        assertEquals("me@example.com", s.loginName)
        assertEquals("Me", s.displayName)
        assertEquals("https://pic/me", s.profilePicUrl)
        assertEquals(listOf("warn one", "warn two"), s.health)
        assertEquals(listOf("192.168.50.0/24"), s.subnetRoutes)
    }

    @Test
    fun parsesPeersSortedOnlineFirstThenHostName() {
        val s = TailscaleStatus.parse(runningJson)

        assertEquals(listOf("alpha", "exit-box", "Zeta"), s.peers.map { it.hostName })
    }

    @Test
    fun parsesPeerFields() {
        val s = TailscaleStatus.parse(runningJson)
        val exit = s.peers.single { it.hostName == "exit-box" }

        assertEquals("n-exit", exit.id)
        assertEquals("exit-box.tail1234.ts.net", exit.dnsName)
        assertEquals("linux", exit.os)
        assertEquals(listOf("100.64.0.2", "fd7a:115c:a1e0::2"), exit.ips)
        assertTrue(exit.online)
        assertTrue(exit.active)
        assertTrue(exit.exitNode)
        assertTrue(exit.exitNodeOption)
        assertEquals(1234567890123L, exit.rxBytes)
        assertEquals(42L, exit.txBytes)
        assertEquals("tok", exit.relay)
        assertEquals("other@example.com", exit.loginName)
    }

    @Test
    fun peerIdFallsBackToMapKeyAndMissingFieldsDefault() {
        val s = TailscaleStatus.parse(runningJson)
        val alpha = s.peers.single { it.hostName == "alpha" }

        assertEquals("nodekey:ccc", alpha.id)
        assertTrue(alpha.expired)
        assertFalse(alpha.exitNode)
        assertFalse(alpha.active)
        assertEquals(0L, alpha.rxBytes)
        assertEquals("", alpha.relay)
        assertEquals("", alpha.lastSeen)

        val zeta = s.peers.single { it.hostName == "Zeta" }
        assertFalse(zeta.online)
        assertEquals("2026-12-01T00:00:00Z", zeta.lastSeen)
    }

    @Test
    fun parsesExitNode() {
        val s = TailscaleStatus.parse(runningJson)

        assertEquals("n-exit", s.exitNodeId)
        assertEquals("exit-box", s.exitNodeName)
    }

    @Test
    fun noExitNodeWhenAbsent() {
        val s = TailscaleStatus.parse("""{"BackendState":"Running","Peer":{"k":{"HostName":"a","Online":true}}}""")

        assertEquals("", s.exitNodeId)
        assertEquals("", s.exitNodeName)
    }

    @Test
    fun needsLoginStateWithAuthUrl() {
        val s = TailscaleStatus.parse("""{"BackendState":"NeedsLogin","AuthURL":"https://login.tailscale.com/a/xyz"}""")

        assertTrue(s.needsLogin)
        assertFalse(s.isRunning)
        assertEquals("https://login.tailscale.com/a/xyz", s.authUrl)
        assertEquals(TailscaleState.NEEDS_LOGIN, s.stateLabel())
    }

    @Test
    fun magicDnsSuffixFallsBackToTopLevel() {
        val s = TailscaleStatus.parse("""{"BackendState":"Running","MagicDNSSuffix":"top.ts.net"}""")

        assertEquals("top.ts.net", s.magicDnsSuffix)
    }

    @Test
    fun emptyObjectDefaultsToStopped() {
        val s = TailscaleStatus.parse("{}")

        assertEquals("Stopped", s.backendState)
        assertTrue(s.isStopped)
        assertTrue(s.peers.isEmpty())
        assertTrue(s.tailscaleIps.isEmpty())
        assertEquals("", s.hostName)
        assertEquals("", s.loginName)
    }

    @Test
    fun nullAndWrongTypedFieldsDoNotCrash() {
        val s = TailscaleStatus.parse(
            """{"BackendState":null,"TailscaleIPs":"oops","Self":null,"Peer":{"a":"notobject","b":{"HostName":null,"TailscaleIPs":[null,"100.64.0.5"]}},"User":[],"Health":null}"""
        )

        assertEquals("Stopped", s.backendState)
        assertTrue(s.tailscaleIps.isEmpty())
        assertEquals(1, s.peers.size)
        assertEquals("b", s.peers[0].id)
        assertEquals(listOf("100.64.0.5"), s.peers[0].ips)
    }

    @Test
    fun blankInputThrows() {
        // parse() does not guard against non-object input; callers must catch.
        assertThrows(RuntimeException::class.java) { TailscaleStatus.parse("") }
    }

    @Test
    fun truncatedJsonThrows() {
        assertThrows(RuntimeException::class.java) { TailscaleStatus.parse("""{"BackendState":"Run""") }
    }

    @Test
    fun nonObjectJsonThrows() {
        assertThrows(RuntimeException::class.java) { TailscaleStatus.parse("[]") }
    }
}
