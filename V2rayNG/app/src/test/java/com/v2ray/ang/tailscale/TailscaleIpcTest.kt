package com.v2ray.ang.tailscale

import com.v2ray.ang.tailscale.TailscaleIpc.Command
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream

class TailscaleIpcTest {

    private fun roundTrip(command: Command): Command? {
        val args = command.args()
        return Command.parse(command.name) { args[it] }
    }

    @Test
    fun everyCommandRoundTrips() {
        val commands = listOf(
            Command.Start,
            Command.Stop,
            Command.LoginInteractive,
            Command.LoginAuthKey("tskey-auth-abc"),
            Command.Logout,
            Command.SwitchAccount,
            Command.SetExitNode("nStable123"),
            Command.SetExitNode(""),
            Command.ApplySettings,
            Command.Ping("100.64.0.2", "req-1"),
            Command.RequestState,
            Command.RequestLogs("req-2"),
            Command.ClearLogs,
        )
        commands.forEach { assertEquals(it, roundTrip(it)) }
    }

    @Test
    fun rejectsUnknownOrIncompleteCommands() {
        assertNull(Command.parse(null) { null })
        assertNull(Command.parse("BOGUS") { null })
        assertNull(Command.parse(TailscaleIpc.CMD_LOGIN_AUTHKEY) { null })
        assertNull(Command.parse(TailscaleIpc.CMD_LOGIN_AUTHKEY) { " " })
        assertNull(Command.parse(TailscaleIpc.CMD_SET_EXIT_NODE) { null })
        assertNull(Command.parse(TailscaleIpc.CMD_PING) { if (it == TailscaleIpc.EXTRA_IP) "100.64.0.2" else null })
        assertNull(Command.parse(TailscaleIpc.CMD_REQUEST_LOGS) { null })
    }

    @Test
    fun redactsAuthKeys() {
        val out = TailscaleIpc.redactLogs("using key tskey-auth-kAbC123CNTRL-SeCrEt_x9 for login")
        assertFalse(out.contains("kAbC123"))
        assertFalse(out.contains("SeCrEt"))
        assertEquals("using key tskey-[redacted] for login", out)
    }

    @Test
    fun redactsLoginUrlTokens() {
        val text = """
            To authenticate, visit: https://login.tailscale.com/a/1a2b3c4d5e6f
            AuthURL is "https://hs.example.com:8080/a/xyz/extra?x=1"
            headscale https://hs.example.com/register/mkey:abcdef
            control https://login.tailscale.com/admin/machines stays
        """.trimIndent()
        val out = TailscaleIpc.redactLogs(text)
        assertTrue(out.contains("https://login.tailscale.com/a/[redacted]"))
        assertTrue(out.contains("\"https://hs.example.com:8080/a/[redacted]\""))
        assertTrue(out.contains("https://hs.example.com/register/[redacted]"))
        assertTrue(out.contains("https://login.tailscale.com/admin/machines stays"))
        assertFalse(out.contains("1a2b3c4d5e6f"))
        assertFalse(out.contains("xyz"))
        assertFalse(out.contains("mkey:abcdef"))
        assertEquals(out, TailscaleIpc.redactLogs(out))
    }

    @Test
    fun trimKeepsNewestLines() {
        val text = (1..2500).joinToString("\n") { "line $it" }
        val lines = TailscaleIpc.trimLogs(text).lines()
        assertEquals(TailscaleIpc.LOGS_MAX_LINES, lines.size)
        assertEquals("line 501", lines.first())
        assertEquals("line 2500", lines.last())
    }

    @Test
    fun trimRespectsByteBudget() {
        val line = "x".repeat(999)
        val text = (1..1000).joinToString("\n") { line }
        val out = TailscaleIpc.trimLogs(text)
        assertTrue(out.length * 2 <= TailscaleIpc.LOGS_MAX_BYTES)
        assertTrue(out.lines().all { it == line })
        assertEquals("", TailscaleIpc.trimLogs(""))
    }

    @Test
    fun uiStateSerializes() {
        val state = TailscaleUiState(
            phase = Phase.RUNNING,
            exitNodeStatus = ExitNodeStatus.UNAVAILABLE,
            peers = listOf(
                TailscalePeerUi(
                    id = "n1", name = "nas", dnsName = "nas.tail.ts.net", os = "linux",
                    ipv4 = "100.64.0.2", ipv6 = "", online = true, lastSeenMs = 0,
                    exitNodeCapable = true, subnetRoutes = listOf("10.0.0.0/24"),
                    connection = "direct", clientVersion = "1.90.0",
                )
            ),
        )
        val bytes = ByteArrayOutputStream().also { ObjectOutputStream(it).use { o -> o.writeObject(state) } }
        val read = ObjectInputStream(ByteArrayInputStream(bytes.toByteArray())).use { it.readObject() }
        assertEquals(state, read)
    }
}
