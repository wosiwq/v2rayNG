package com.v2ray.ang.tailscale

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** Decoded snapshot pushed from Go's WatchIPNBus callback. */
data class TailscaleBridgeSnapshot(
    val backendState: String,
    val authUrl: String,
    val errMessage: String,
    val loginFinished: Boolean,
    val hostname: String,
    val account: String,
    val tailnet: String,
    val selfIpv4: String,
    val selfIpv6: String,
    val magicDnsSuffix: String,
    val exitNodeId: String,
    val exitNodeOnline: Boolean,
    val health: List<String>,
    val subnetRoutes: List<String>,
    val version: String,
    val peers: List<TailscalePeerUi>,
)

/** Daemon-side snapshot of Tailscale settings currently applied to the bridge. */
data class AppliedTailscaleSettings(
    val hostname: String,
    val controlUrl: String,
    val socksPort: Int,
    val dnsPort: Int,
    val acceptRoutes: Boolean,
    val exitNodeId: String,
    val extraDomains: List<String>,
)

/** Actions computed when APPLY_SETTINGS compares old vs new settings. */
data class SettingsDiff(
    val restartBridge: Boolean,
    val updateHostname: Boolean,
    val rebindSocks: Boolean,
    val rebindDns: Boolean,
    val updateAcceptRoutes: Boolean,
    val updateExitNode: Boolean,
    val reloadCore: Boolean,
)

object TailscaleStatusParser {
    private const val PORT_IN_USE_PREFIX = "port_in_use:"

    private fun JsonObject.str(key: String): String =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()

    private fun JsonObject.bool(key: String): Boolean =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean ?: false

    private fun JsonObject.long(key: String): Long =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong ?: 0L

    private fun JsonObject.strings(key: String): List<String> =
        get(key)?.takeIf { it.isJsonArray }?.asJsonArray
            ?.mapNotNull { it.takeIf { e -> e.isJsonPrimitive }?.asString?.trim()?.takeIf { s -> s.isNotEmpty() } }
            ?: emptyList()

    fun parseSnapshot(json: String): TailscaleBridgeSnapshot {
        val root = JsonParser.parseString(json).asJsonObject
        val peers = mutableListOf<TailscalePeerUi>()
        root.get("peers")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { elem ->
            if (!elem.isJsonObject) return@forEach
            val o = elem.asJsonObject
            val id = o.str("id")
            if (id.isBlank()) return@forEach
            peers += TailscalePeerUi(
                id = id,
                name = o.str("name"),
                dnsName = o.str("dnsName").trimEnd('.'),
                os = o.str("os"),
                ipv4 = o.str("ipv4"),
                ipv6 = o.str("ipv6"),
                online = o.bool("online"),
                lastSeenMs = o.long("lastSeenMs"),
                exitNodeCapable = o.bool("exitNodeCapable"),
                subnetRoutes = o.strings("subnetRoutes").filter { isNonDefaultCidr(it) }.distinct().sorted(),
                connection = o.str("connection"),
                clientVersion = o.str("clientVersion"),
            )
        }
        val sortedPeers = peers.sortedWith(
            compareByDescending<TailscalePeerUi> { it.online }
                .thenBy { it.name.lowercase() }
                .thenBy { it.id }
        )

        return TailscaleBridgeSnapshot(
            backendState = root.str("backendState").ifBlank { "Stopped" },
            authUrl = root.str("authUrl"),
            errMessage = root.str("errMessage"),
            loginFinished = root.bool("loginFinished"),
            hostname = root.str("hostname"),
            account = root.str("account"),
            tailnet = root.str("tailnet"),
            selfIpv4 = root.str("selfIpv4"),
            selfIpv6 = root.str("selfIpv6"),
            magicDnsSuffix = root.str("magicDnsSuffix").trim('.'),
            exitNodeId = root.str("exitNodeId"),
            exitNodeOnline = root.bool("exitNodeOnline"),
            health = root.strings("health"),
            subnetRoutes = root.strings("subnetRoutes").filter { isNonDefaultCidr(it) }.distinct().sorted(),
            version = root.str("version"),
            peers = sortedPeers,
        )
    }

    // Before login there is no netmap, so Self.HostName is the OS hostname ("localhost" on Android)
    // rather than the name the node will register with.
    private fun displayHostname(snapshot: TailscaleBridgeSnapshot, fallbackHostname: String): String {
        val registered = snapshot.selfIpv4.isNotBlank() || snapshot.selfIpv6.isNotBlank()
        return if (registered) snapshot.hostname.ifBlank { fallbackHostname } else fallbackHostname.ifBlank { snapshot.hostname }
    }

    fun toUiState(
        snapshot: TailscaleBridgeSnapshot,
        desiredExitNodeId: String,
        fallbackHostname: String = "",
        fallbackVersion: String = "",
    ): TailscaleUiState {
        val phase = mapPhase(snapshot.backendState, snapshot.errMessage)
        val effectiveExitId = desiredExitNodeId.trim()
        val exitStatus = resolveExitNodeStatus(
            phase = phase,
            desiredExitNodeId = effectiveExitId,
            reportedExitNodeId = snapshot.exitNodeId,
            reportedExitNodeOnline = snapshot.exitNodeOnline,
        )
        val errorCode = if (snapshot.errMessage.isNotBlank()) {
            classifyErrorMessage(snapshot.errMessage, duringLogin = phase == Phase.NEEDS_LOGIN)
        } else {
            ErrorCode.NONE
        }
        val safeDetail = if (snapshot.errMessage.isNotBlank()) {
            TailscaleIpc.redactLogs(snapshot.errMessage)
        } else {
            ""
        }
        return TailscaleUiState(
            phase = phase,
            error = errorCode,
            errorDetail = safeDetail,
            authUrl = snapshot.authUrl.takeIf { it.isNotBlank() && phase != Phase.RUNNING },
            hostname = displayHostname(snapshot, fallbackHostname),
            account = snapshot.account,
            tailnet = snapshot.tailnet,
            selfIpv4 = snapshot.selfIpv4,
            selfIpv6 = snapshot.selfIpv6,
            magicDnsSuffix = snapshot.magicDnsSuffix,
            exitNodeId = effectiveExitId,
            exitNodeStatus = exitStatus,
            peers = snapshot.peers,
            version = snapshot.version.ifBlank { fallbackVersion },
        )
    }

    fun mapPhase(backendState: String, errMessage: String = ""): Phase = when (backendState) {
        "Running" -> Phase.RUNNING
        "NeedsLogin" -> Phase.NEEDS_LOGIN
        "NeedsMachineAuth" -> Phase.NEEDS_MACHINE_AUTH
        "Starting", "NoState" -> Phase.STARTING
        "Stopped" -> if (errMessage.isNotBlank()) Phase.ERROR else Phase.OFF
        else -> Phase.STARTING
    }

    fun resolveExitNodeStatus(
        phase: Phase,
        desiredExitNodeId: String,
        reportedExitNodeId: String,
        reportedExitNodeOnline: Boolean,
    ): ExitNodeStatus {
        if (desiredExitNodeId.isBlank()) return ExitNodeStatus.NONE
        if (phase == Phase.RUNNING && reportedExitNodeId == desiredExitNodeId && reportedExitNodeOnline) {
            return ExitNodeStatus.ONLINE
        }
        return ExitNodeStatus.UNAVAILABLE
    }

    /** False while the node is still starting without a netmap (NoState, or Starting before it has an address). */
    fun hasRoutingData(snapshot: TailscaleBridgeSnapshot): Boolean =
        mapPhase(snapshot.backendState, snapshot.errMessage) != Phase.STARTING ||
            snapshot.selfIpv4.isNotBlank() || snapshot.selfIpv6.isNotBlank()

    fun extractAutoDomains(snapshot: TailscaleBridgeSnapshot): List<String> {
        val out = linkedSetOf<String>()
        val suffix = snapshot.magicDnsSuffix.trim('.').lowercase()
        if (suffix.isNotEmpty()) {
            out += "domain:$suffix"
        }
        // Before login Self.HostName is the OS hostname ("localhost" on Android), not a tailnet name.
        val registered = snapshot.selfIpv4.isNotBlank() || snapshot.selfIpv6.isNotBlank()
        snapshot.hostname.trim().takeIf { registered && isValidDnsLabel(it) }?.let {
            out += "full:${it.lowercase()}"
        }
        snapshot.peers.forEach { peer ->
            val dnsName = peer.dnsName.trim('.').lowercase()
            val coveredBySuffix = suffix.isNotEmpty() && (dnsName == suffix || dnsName.endsWith(".$suffix"))
            if (dnsName.isNotEmpty() && !coveredBySuffix) {
                out += "full:$dnsName"
            }
            // Short names resolve by the MagicDNS label, not the display name (e.g. "jhs's MacBook Pro").
            dnsName.substringBefore('.').takeIf { isValidDnsLabel(it) }?.let {
                out += "full:$it"
            }
        }
        return out.toList()
    }

    fun extractAcceptedRoutes(snapshot: TailscaleBridgeSnapshot, acceptRoutes: Boolean): List<String> {
        if (!acceptRoutes) return emptyList()
        val routes = linkedSetOf<String>()
        snapshot.peers.forEach { peer ->
            peer.subnetRoutes.filter { isNonDefaultCidr(it) }.forEach { routes += it }
        }
        snapshot.subnetRoutes.filter { isNonDefaultCidr(it) }.forEach { routes += it }
        return routes.sorted()
    }

    fun classifyError(error: Throwable, duringLogin: Boolean = false): ErrorCode =
        classifyErrorMessage(error.message.orEmpty(), duringLogin)

    fun classifyErrorMessage(message: String, duringLogin: Boolean = false): ErrorCode {
        val lower = message.lowercase()
        return when {
            lower.contains(PORT_IN_USE_PREFIX) || lower.contains("address already in use") -> ErrorCode.PORT_IN_USE
            duringLogin -> ErrorCode.LOGIN_FAILED
            lower.contains("no such host") ||
                lower.contains("control") && (lower.contains("unreachable") || lower.contains("timeout") || lower.contains("refused")) ||
                lower.contains("connection refused") -> ErrorCode.CONTROL_UNREACHABLE
            else -> ErrorCode.START_FAILED
        }
    }

    fun diffSettings(old: AppliedTailscaleSettings, new: AppliedTailscaleSettings): SettingsDiff {
        val restartBridge = old.controlUrl != new.controlUrl
        val updateHostname = !restartBridge && old.hostname != new.hostname
        val rebindSocks = !restartBridge && old.socksPort != new.socksPort
        val rebindDns = !restartBridge && old.dnsPort != new.dnsPort
        val updateAcceptRoutes = !restartBridge && old.acceptRoutes != new.acceptRoutes
        val updateExitNode = !restartBridge && old.exitNodeId != new.exitNodeId
        val reloadCore = restartBridge ||
            old.socksPort != new.socksPort ||
            old.dnsPort != new.dnsPort ||
            old.acceptRoutes != new.acceptRoutes ||
            (old.exitNodeId.isNotEmpty() != new.exitNodeId.isNotEmpty()) ||
            old.extraDomains != new.extraDomains
        return SettingsDiff(
            restartBridge = restartBridge,
            updateHostname = updateHostname,
            rebindSocks = rebindSocks,
            rebindDns = rebindDns,
            updateAcceptRoutes = updateAcceptRoutes,
            updateExitNode = updateExitNode,
            reloadCore = reloadCore,
        )
    }

    private fun isNonDefaultCidr(cidr: String): Boolean {
        val trimmed = cidr.trim()
        if (!trimmed.contains('/')) return false
        return trimmed != "0.0.0.0/0" && trimmed != "::/0"
    }

    private fun isValidDnsLabel(name: String): Boolean {
        if (name.isEmpty() || name.length > 63 || name.contains('.')) return false
        return name.all { it.isLetterOrDigit() || it == '-' }
    }
}
