package com.v2ray.ang.tailscale

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.v2ray.ang.AppConfig
import com.v2ray.ang.service.TailscaleService
import com.v2ray.ang.util.LogUtil
import java.io.Serializable

enum class Phase { OFF, STARTING, NEEDS_LOGIN, NEEDS_MACHINE_AUTH, RUNNING, STOPPING, ERROR }

enum class ErrorCode { NONE, PORT_IN_USE, START_FAILED, LOGIN_FAILED, CONTROL_UNREACHABLE }

enum class ExitNodeStatus { NONE, ONLINE, UNAVAILABLE }

data class TailscaleUiState(
    val phase: Phase,
    val error: ErrorCode = ErrorCode.NONE,
    val errorDetail: String = "",
    val authUrl: String? = null,
    val hostname: String = "",
    val account: String = "",
    val tailnet: String = "",
    val selfIpv4: String = "",
    val selfIpv6: String = "",
    val magicDnsSuffix: String = "",
    val exitNodeId: String = "",
    val exitNodeStatus: ExitNodeStatus = ExitNodeStatus.NONE,
    val peers: List<TailscalePeerUi> = emptyList(),
    val version: String = "",
) : Serializable

data class TailscalePeerUi(
    val id: String,
    val name: String,
    val dnsName: String,
    val os: String,
    val ipv4: String,
    val ipv6: String,
    val online: Boolean,
    val lastSeenMs: Long,
    val exitNodeCapable: Boolean,
    val subnetRoutes: List<String>,
    val connection: String,
    val clientVersion: String,
) : Serializable

object TailscaleIpc {
    const val ACTION_CMD = "com.v2ray.ang.tailscale.CMD"
    const val ACTION_EVENT = "com.v2ray.ang.tailscale.EVENT"

    const val EXTRA_CMD = "cmd"
    const val EXTRA_KEY = "key"
    const val EXTRA_ID = "id"
    const val EXTRA_IP = "ip"
    const val EXTRA_REQUEST_ID = "requestId"

    const val EXTRA_KIND = "kind"
    const val EXTRA_STATE = "state"
    const val EXTRA_OK = "ok"
    const val EXTRA_TEXT = "text"

    const val CMD_START = "START"
    const val CMD_STOP = "STOP"
    const val CMD_LOGIN_INTERACTIVE = "LOGIN_INTERACTIVE"
    const val CMD_LOGIN_AUTHKEY = "LOGIN_AUTHKEY"
    const val CMD_LOGOUT = "LOGOUT"
    const val CMD_SWITCH_ACCOUNT = "SWITCH_ACCOUNT"
    const val CMD_SET_EXIT_NODE = "SET_EXIT_NODE"
    const val CMD_APPLY_SETTINGS = "APPLY_SETTINGS"
    const val CMD_PING = "PING"
    const val CMD_REQUEST_STATE = "REQUEST_STATE"
    const val CMD_REQUEST_LOGS = "REQUEST_LOGS"
    const val CMD_CLEAR_LOGS = "CLEAR_LOGS"

    const val KIND_STATE = "STATE"
    const val KIND_PING_RESULT = "PING_RESULT"
    const val KIND_LOGS = "LOGS"

    const val LOGS_MAX_LINES = 2000
    const val LOGS_MAX_BYTES = 256 * 1024

    private const val REDACTED = "[redacted]"
    private val AUTH_KEY_REGEX = Regex("""tskey-[A-Za-z0-9_-]+""")
    private val LOGIN_URL_REGEX = Regex("""(https?://\S+?/(?:a|register)/)[^\s"'<>]+""")

    sealed class Command(val name: String) {
        data object Start : Command(CMD_START)
        data object Stop : Command(CMD_STOP)
        data object LoginInteractive : Command(CMD_LOGIN_INTERACTIVE)
        data class LoginAuthKey(val key: String) : Command(CMD_LOGIN_AUTHKEY)
        data object Logout : Command(CMD_LOGOUT)
        data object SwitchAccount : Command(CMD_SWITCH_ACCOUNT)
        data class SetExitNode(val id: String) : Command(CMD_SET_EXIT_NODE)
        data object ApplySettings : Command(CMD_APPLY_SETTINGS)
        data class Ping(val ip: String, val requestId: String) : Command(CMD_PING)
        data object RequestState : Command(CMD_REQUEST_STATE)
        data class RequestLogs(val requestId: String) : Command(CMD_REQUEST_LOGS)
        data object ClearLogs : Command(CMD_CLEAR_LOGS)

        fun args(): Map<String, String> = when (this) {
            is LoginAuthKey -> mapOf(EXTRA_KEY to key)
            is SetExitNode -> mapOf(EXTRA_ID to id)
            is Ping -> mapOf(EXTRA_IP to ip, EXTRA_REQUEST_ID to requestId)
            is RequestLogs -> mapOf(EXTRA_REQUEST_ID to requestId)
            else -> emptyMap()
        }

        companion object {
            /** Returns null for an unknown command or a missing required argument; an empty exit-node id is valid. */
            fun parse(cmd: String?, arg: (String) -> String?): Command? = when (cmd) {
                CMD_START -> Start
                CMD_STOP -> Stop
                CMD_LOGIN_INTERACTIVE -> LoginInteractive
                CMD_LOGIN_AUTHKEY -> arg(EXTRA_KEY)?.takeIf { it.isNotBlank() }?.let { LoginAuthKey(it) }
                CMD_LOGOUT -> Logout
                CMD_SWITCH_ACCOUNT -> SwitchAccount
                CMD_SET_EXIT_NODE -> arg(EXTRA_ID)?.let { SetExitNode(it) }
                CMD_APPLY_SETTINGS -> ApplySettings
                CMD_PING -> {
                    val ip = arg(EXTRA_IP)?.takeIf { it.isNotBlank() }
                    val requestId = arg(EXTRA_REQUEST_ID)
                    if (ip != null && requestId != null) Ping(ip, requestId) else null
                }
                CMD_REQUEST_STATE -> RequestState
                CMD_REQUEST_LOGS -> arg(EXTRA_REQUEST_ID)?.let { RequestLogs(it) }
                CMD_CLEAR_LOGS -> ClearLogs
                else -> null
            }
        }
    }

    private fun commandIntent(ctx: Context, cmd: String, args: Bundle?): Intent =
        Intent(ACTION_CMD)
            .setComponent(ComponentName(ctx, TailscaleService::class.java))
            .apply {
                args?.let { putExtras(it) }
                putExtra(EXTRA_CMD, cmd)
            }

    fun sendCommand(ctx: Context, cmd: String, args: Bundle? = null): Boolean {
        val intent = commandIntent(ctx, cmd, args)
        return try {
            when (cmd) {
                CMD_START -> ContextCompat.startForegroundService(ctx, intent)
                CMD_STOP -> ctx.stopService(intent)
                else -> ctx.startService(intent)
            }
            true
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "tailscale ipc send command $cmd failed", e)
            false
        }
    }

    fun sendCommand(ctx: Context, command: Command): Boolean {
        val args = command.args()
        val bundle = if (args.isEmpty()) null else Bundle().apply { args.forEach { (k, v) -> putString(k, v) } }
        return sendCommand(ctx, command.name, bundle)
    }

    fun parseCommand(intent: Intent?): Command? {
        if (intent?.action != ACTION_CMD) return null
        return Command.parse(intent.getStringExtra(EXTRA_CMD)) { intent.getStringExtra(it) }
    }

    fun registerEventReceiver(
        ctx: Context,
        onState: (TailscaleUiState) -> Unit,
        onPing: (requestId: String, ok: Boolean, text: String) -> Unit,
        onLogs: (requestId: String, text: String) -> Unit,
    ): BroadcastReceiver {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != ACTION_EVENT) return
                when (intent.getStringExtra(EXTRA_KIND)) {
                    KIND_STATE -> IntentCompat.getSerializableExtra(intent, EXTRA_STATE, TailscaleUiState::class.java)
                        ?.let(onState)

                    KIND_PING_RESULT -> onPing(
                        intent.getStringExtra(EXTRA_REQUEST_ID).orEmpty(),
                        intent.getBooleanExtra(EXTRA_OK, false),
                        intent.getStringExtra(EXTRA_TEXT).orEmpty(),
                    )

                    KIND_LOGS -> onLogs(
                        intent.getStringExtra(EXTRA_REQUEST_ID).orEmpty(),
                        intent.getStringExtra(EXTRA_TEXT).orEmpty(),
                    )
                }
            }
        }
        ContextCompat.registerReceiver(ctx, receiver, IntentFilter(ACTION_EVENT), ContextCompat.RECEIVER_NOT_EXPORTED)
        return receiver
    }

    fun unregisterEventReceiver(ctx: Context, receiver: BroadcastReceiver) {
        try {
            ctx.unregisterReceiver(receiver)
        } catch (e: IllegalArgumentException) {
            LogUtil.w(AppConfig.TAG, "tailscale ipc unregister event receiver failed", e)
        }
    }

    private fun eventIntent(kind: String): Intent =
        Intent(ACTION_EVENT)
            .setPackage(AppConfig.ANG_PACKAGE)
            .putExtra(EXTRA_KIND, kind)

    fun broadcastState(ctx: Context, state: TailscaleUiState) {
        ctx.sendBroadcast(eventIntent(KIND_STATE).putExtra(EXTRA_STATE, state))
    }

    fun broadcastPing(ctx: Context, requestId: String, ok: Boolean, text: String) {
        ctx.sendBroadcast(
            eventIntent(KIND_PING_RESULT)
                .putExtra(EXTRA_REQUEST_ID, requestId)
                .putExtra(EXTRA_OK, ok)
                .putExtra(EXTRA_TEXT, text)
        )
    }

    /** Redacts and trims [text] itself, so callers may pass the raw log buffer. */
    fun broadcastLogs(ctx: Context, requestId: String, text: String) {
        ctx.sendBroadcast(
            eventIntent(KIND_LOGS)
                .putExtra(EXTRA_REQUEST_ID, requestId)
                .putExtra(EXTRA_TEXT, prepareLogs(text))
        )
    }

    fun redactLogs(text: String): String =
        LOGIN_URL_REGEX.replace(AUTH_KEY_REGEX.replace(text, "tskey-$REDACTED")) { it.groupValues[1] + REDACTED }

    /** Keeps the newest lines within [LOGS_MAX_LINES] and [LOGS_MAX_BYTES]. */
    fun trimLogs(text: String): String {
        var lines = text.lines()
        if (lines.size > LOGS_MAX_LINES) lines = lines.takeLast(LOGS_MAX_LINES)
        // Bundle strings are parceled as UTF-16, two bytes per char.
        val maxChars = LOGS_MAX_BYTES / 2
        var total = 0
        var start = lines.size
        while (start > 0) {
            val add = lines[start - 1].length + if (start == lines.size) 0 else 1
            if (total + add > maxChars) break
            total += add
            start--
        }
        if (start == lines.size && lines.isNotEmpty()) return lines.last().takeLast(maxChars)
        return lines.subList(start, lines.size).joinToString("\n")
    }

    fun prepareLogs(text: String): String = trimLogs(redactLogs(text))
}
