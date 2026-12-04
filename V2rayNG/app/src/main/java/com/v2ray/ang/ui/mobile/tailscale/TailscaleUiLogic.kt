package com.v2ray.ang.ui.mobile.tailscale

import com.v2ray.ang.tailscale.Phase
import com.v2ray.ang.tailscale.TailscalePeerUi
import com.v2ray.ang.tailscale.TailscaleUiState
import java.net.URI

enum class ScreenPhase { OFF, STARTING, NEEDS_LOGIN, NEEDS_MACHINE_AUTH, RUNNING, STOPPING, ERROR }

/** Without a reply from the daemon an enabled node is shown as starting. */
fun screenPhase(enabled: Boolean, state: TailscaleUiState?): ScreenPhase {
    if (!enabled) return ScreenPhase.OFF
    return when (state?.phase) {
        null, Phase.OFF, Phase.STARTING -> ScreenPhase.STARTING
        Phase.NEEDS_LOGIN -> ScreenPhase.NEEDS_LOGIN
        Phase.NEEDS_MACHINE_AUTH -> ScreenPhase.NEEDS_MACHINE_AUTH
        Phase.RUNNING -> ScreenPhase.RUNNING
        Phase.STOPPING -> ScreenPhase.STOPPING
        Phase.ERROR -> ScreenPhase.ERROR
    }
}

/** The daemon only answers while TailscaleService runs; commands other than START are sent only then. */
fun isDaemonAlive(state: TailscaleUiState?): Boolean = state != null && state.phase != Phase.OFF

enum class DaemonStateAction { APPLY, RESTART, KEEP_ERROR }

// Only called while the switch is on. A failed start broadcasts ERROR and then OFF as the service
// exits: keep showing the error instead of restarting into the same failure. Any other OFF means
// the service went away, so start it again.
fun daemonStateAction(previous: Phase?, incoming: Phase): DaemonStateAction = when {
    incoming != Phase.OFF -> DaemonStateAction.APPLY
    previous == Phase.ERROR -> DaemonStateAction.KEEP_ERROR
    else -> DaemonStateAction.RESTART
}

fun isDaemonUp(phase: Phase?): Boolean =
    phase == Phase.RUNNING || phase == Phase.NEEDS_LOGIN || phase == Phase.NEEDS_MACHINE_AUTH

// The daemon reloads Xray itself only once it is up; otherwise the core restart flag carries the change.
fun needsCoreRestartHint(sentToDaemon: Boolean, phase: Phase?): Boolean = !sentToDaemon || !isDaemonUp(phase)

fun shouldReloadCoreWhenDaemonUnavailable(
    enabled: Boolean,
    affectsCoreConfig: Boolean,
    coreRunning: Boolean,
    phase: Phase?,
): Boolean = enabled && affectsCoreConfig && coreRunning && !isDaemonUp(phase)

fun isSignedIn(phase: ScreenPhase): Boolean =
    phase == ScreenPhase.RUNNING || phase == ScreenPhase.NEEDS_MACHINE_AUTH

fun peerDisplayName(peer: TailscalePeerUi): String =
    peer.name.ifBlank { peer.dnsName.substringBefore('.') }.ifBlank { peer.ipv4 }

/** Online first, then by name. */
fun sortPeers(peers: List<TailscalePeerUi>): List<TailscalePeerUi> =
    peers.sortedWith(
        compareByDescending<TailscalePeerUi> { it.online }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { peerDisplayName(it) }
            .thenBy { it.id }
    )

fun onlineCount(peers: List<TailscalePeerUi>): Int = peers.count { it.online }

/** Exit-capable peers, plus the selected exit node even if it no longer advertises. */
fun exitNodeCandidates(peers: List<TailscalePeerUi>, selectedId: String): List<TailscalePeerUi> =
    sortPeers(peers.filter { it.exitNodeCapable || (selectedId.isNotEmpty() && it.id == selectedId) })

sealed interface LastSeen {
    data object Unknown : LastSeen
    data object JustNow : LastSeen
    data class Minutes(val n: Int) : LastSeen
    data class Hours(val n: Int) : LastSeen
    data class Days(val n: Int) : LastSeen
    data class Months(val n: Int) : LastSeen
    data class Years(val n: Int) : LastSeen
}

fun lastSeen(lastSeenMs: Long, nowMs: Long): LastSeen {
    if (lastSeenMs <= 0) return LastSeen.Unknown
    val minutes = (nowMs - lastSeenMs) / 60_000
    if (minutes < 1) return LastSeen.JustNow
    if (minutes < 60) return LastSeen.Minutes(minutes.toInt())
    val hours = minutes / 60
    if (hours < 24) return LastSeen.Hours(hours.toInt())
    val days = hours / 24
    if (days < 30) return LastSeen.Days(days.toInt())
    if (days < 365) return LastSeen.Months((days / 30).toInt())
    return LastSeen.Years((days / 365).toInt())
}

sealed interface PeerConnection {
    data object Unknown : PeerConnection
    data object Direct : PeerConnection
    data class Relay(val region: String) : PeerConnection
}

fun peerConnection(connection: String): PeerConnection {
    val value = connection.trim()
    return when {
        value.equals("direct", ignoreCase = true) -> PeerConnection.Direct
        value.equals("relay", ignoreCase = true) -> PeerConnection.Relay("")
        value.startsWith("relay:", ignoreCase = true) -> PeerConnection.Relay(value.substringAfter(':').trim())
        else -> PeerConnection.Unknown
    }
}

enum class OsKind { LINUX, MAC, WINDOWS, IOS, ANDROID, OTHER }

fun osKind(os: String): OsKind = when (os.trim().lowercase()) {
    "linux" -> OsKind.LINUX
    "macos", "darwin", "mac" -> OsKind.MAC
    "windows" -> OsKind.WINDOWS
    "ios", "ipados", "tvos" -> OsKind.IOS
    "android" -> OsKind.ANDROID
    else -> OsKind.OTHER
}

private val OFFICIAL_CONTROL_HOSTS = setOf("controlplane.tailscale.com", "login.tailscale.com")

fun isOfficialControl(controlUrl: String): Boolean {
    if (controlUrl.isBlank()) return true
    return controlHost(controlUrl)?.lowercase() in OFFICIAL_CONTROL_HOSTS
}

/** Text shown for a custom control server; null for the official one. */
fun customControlLabel(controlUrl: String): String? {
    if (isOfficialControl(controlUrl)) return null
    val uri = parseHttpUri(controlUrl) ?: return controlUrl.trim()
    val port = if (uri.port > 0) ":${uri.port}" else ""
    return uri.host + port
}

/** "" selects the official server; null means the input is not an http(s) URL with a host. */
fun normalizeControlUrl(input: String): String? {
    val value = input.trim().trimEnd('/')
    if (value.isEmpty()) return ""
    return if (parseHttpUri(value) != null) value else null
}

private fun controlHost(url: String): String? = parseHttpUri(url.trim())?.host

private fun parseHttpUri(value: String): URI? = try {
    val uri = URI(value)
    val scheme = uri.scheme?.lowercase()
    if ((scheme == "http" || scheme == "https") && !uri.host.isNullOrEmpty()) uri else null
} catch (_: Exception) {
    null
}

/** One rule per line or comma; a bare domain becomes an Xray `domain:` rule. */
fun parseDomainLines(text: String): List<String> =
    text.split('\n', ',', ' ', '\t')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .map { if (it.contains(':')) it else "domain:$it" }
        .distinct()

const val MIN_LOCAL_PORT = 1024
const val MAX_LOCAL_PORT = 65535

/** Both ports must be unprivileged and distinct. */
fun parsePorts(socks: String, dns: String): Pair<Int, Int>? {
    val s = socks.trim().toIntOrNull() ?: return null
    val d = dns.trim().toIntOrNull() ?: return null
    if (s !in MIN_LOCAL_PORT..MAX_LOCAL_PORT || d !in MIN_LOCAL_PORT..MAX_LOCAL_PORT || s == d) return null
    return s to d
}

enum class LogLevel { INFO, WARN, ERROR }

data class LogLine(val time: String, val level: LogLevel, val message: String)

private val LOG_TIME_REGEX = Regex("""^(?:\d{4}[/-]\d{2}[/-]\d{2}[ T])?(\d{2}:\d{2}:\d{2})(?:[.,]\d+)?Z?\s*(.*)$""")
private val LOG_LEVEL_REGEX = Regex("""^(?:\[(I|W|E|INFO|WARN|WARNING|ERROR)]|(I|W|E)(?=\s)|(INFO|WARN|WARNING|ERROR):)\s*(.*)$""")
private val ERROR_WORDS = Regex("""\b(error|failed|failure|fatal|panic)\b""", RegexOption.IGNORE_CASE)
private val WARN_WORDS = Regex("""\b(warn|warning)\b""", RegexOption.IGNORE_CASE)

fun parseLogLine(raw: String): LogLine {
    var time = ""
    var rest = raw.trim()
    LOG_TIME_REGEX.matchEntire(rest)?.let {
        time = it.groupValues[1]
        rest = it.groupValues[2]
    }
    val levelMatch = LOG_LEVEL_REGEX.matchEntire(rest)
    if (levelMatch != null) {
        val tag = levelMatch.groupValues.subList(1, 4).first { it.isNotEmpty() }
        val level = when (tag.first()) {
            'E' -> LogLevel.ERROR
            'W' -> LogLevel.WARN
            else -> LogLevel.INFO
        }
        return LogLine(time, level, levelMatch.groupValues[4])
    }
    val level = when {
        ERROR_WORDS.containsMatchIn(rest) -> LogLevel.ERROR
        WARN_WORDS.containsMatchIn(rest) -> LogLevel.WARN
        else -> LogLevel.INFO
    }
    return LogLine(time, level, rest)
}

fun parseLogs(text: String): List<LogLine> =
    text.lineSequence().filter { it.isNotBlank() }.map(::parseLogLine).toList()

fun filterLogs(lines: List<LogLine>, warningsOnly: Boolean): List<LogLine> =
    if (warningsOnly) lines.filter { it.level != LogLevel.INFO } else lines
