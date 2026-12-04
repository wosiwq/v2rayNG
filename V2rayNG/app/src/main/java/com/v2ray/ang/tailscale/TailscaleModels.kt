package com.v2ray.ang.tailscale

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** Localized labels for backend states. */
enum class TailscaleState { RUNNING, NEEDS_LOGIN, NEEDS_MACHINE_AUTH, STARTING, STOPPED, UNKNOWN }

data class TailscalePeer(
    val id: String,
    val hostName: String,
    val dnsName: String,
    val os: String,
    val ips: List<String>,
    val online: Boolean,
    val active: Boolean,
    val exitNode: Boolean,
    val exitNodeOption: Boolean,
    val rxBytes: Long,
    val txBytes: Long,
    val relay: String,
    val lastSeen: String,
    val expired: Boolean,
    val loginName: String,
)

/** Parsed tailscale status. */
data class TailscaleStatus(
    val backendState: String,
    val authUrl: String,
    val tailscaleIps: List<String>,
    val magicDnsSuffix: String,
    val hostName: String,
    val dnsName: String,
    val loginName: String,
    val displayName: String,
    val profilePicUrl: String,
    val health: List<String>,
    val peers: List<TailscalePeer>,
    val exitNodeId: String,
    val exitNodeName: String,
    val subnetRoutes: List<String>,
) {
    val isRunning: Boolean get() = backendState == "Running"
    val needsLogin: Boolean get() = backendState == "NeedsLogin" || backendState == "NeedsMachineAuth"
    val isStopped: Boolean get() = backendState == "Stopped" || backendState == "NoState"

    fun stateLabel(): TailscaleState = when (backendState) {
        "Running" -> TailscaleState.RUNNING
        "NeedsLogin" -> TailscaleState.NEEDS_LOGIN
        "NeedsMachineAuth" -> TailscaleState.NEEDS_MACHINE_AUTH
        "Starting" -> TailscaleState.STARTING
        "Stopped", "NoState" -> TailscaleState.STOPPED
        else -> TailscaleState.UNKNOWN
    }

    companion object {
        private fun JsonObject.str(key: String): String =
            get(key)?.takeIf { !it.isJsonNull }?.asString.orEmpty()

        private fun JsonObject.bool(key: String): Boolean =
            get(key)?.takeIf { !it.isJsonNull }?.asBoolean ?: false

        private fun JsonObject.long(key: String): Long =
            get(key)?.takeIf { !it.isJsonNull }?.asLong ?: 0L

        private fun JsonObject.strings(key: String): List<String> =
            get(key)?.takeIf { it.isJsonArray }?.asJsonArray
                ?.mapNotNull { it.takeIf { e -> !e.isJsonNull }?.asString } ?: emptyList()

        private fun JsonObject.obj(key: String): JsonObject? =
            get(key)?.takeIf { it.isJsonObject }?.asJsonObject

        private fun peerFrom(id: String, o: JsonObject, users: Map<String, JsonObject>): TailscalePeer {
            val userId = o.long("UserID")
            val user = users[userId.toString()]
            return TailscalePeer(
                id = o.str("ID").ifBlank { id },
                hostName = o.str("HostName"),
                dnsName = o.str("DNSName").trimEnd('.'),
                os = o.str("OS"),
                ips = o.strings("TailscaleIPs"),
                online = o.bool("Online"),
                active = o.bool("Active"),
                exitNode = o.bool("ExitNode"),
                exitNodeOption = o.bool("ExitNodeOption"),
                rxBytes = o.long("RxBytes"),
                txBytes = o.long("TxBytes"),
                relay = o.str("Relay"),
                lastSeen = o.str("LastSeen"),
                expired = o.bool("Expired"),
                loginName = user?.str("LoginName").orEmpty(),
            )
        }

        fun parse(json: String): TailscaleStatus {
            val root = JsonParser.parseString(json).asJsonObject
            val users = mutableMapOf<String, JsonObject>()
            root.obj("User")?.entrySet()?.forEach { (key, value) ->
                if (value.isJsonObject) users[key] = value.asJsonObject
            }
            val self = root.obj("Self")
            val userId = self?.long("UserID") ?: 0L
            val user = users[userId.toString()]

            val peers = mutableListOf<TailscalePeer>()
            val subnetRoutes = linkedSetOf<String>()
            root.obj("Peer")?.entrySet()?.forEach { (key, value) ->
                if (value.isJsonObject) {
                    val peer = value.asJsonObject
                    peers += peerFrom(key, peer, users)
                    val primaryRoutes = peer.strings("PrimaryRoutes")
                    if (primaryRoutes.isNotEmpty()) {
                        subnetRoutes += primaryRoutes
                    } else {
                        val peerIps = peer.strings("TailscaleIPs").map { "$it/32" } +
                            peer.strings("TailscaleIPs").map { "$it/128" }
                        subnetRoutes += peer.strings("AllowedIPs").filter { route ->
                            route !in peerIps && route !in listOf("0.0.0.0/0", "::/0")
                        }
                    }
                }
            }
            subnetRoutes += root.strings("PrimaryRoutes")
            val exitNodeId = root.obj("ExitNodeStatus")?.str("ID").orEmpty()
            val exitNodeName = peers.firstOrNull { it.exitNode }?.hostName.orEmpty()

            return TailscaleStatus(
                backendState = root.str("BackendState").ifBlank { "Stopped" },
                authUrl = root.str("AuthURL"),
                tailscaleIps = root.strings("TailscaleIPs"),
                magicDnsSuffix = root.obj("CurrentTailnet")?.str("MagicDNSSuffix")
                    ?: root.str("MagicDNSSuffix"),
                hostName = self?.str("HostName").orEmpty(),
                dnsName = self?.str("DNSName").orEmpty().trimEnd('.'),
                loginName = user?.str("LoginName").orEmpty(),
                displayName = user?.str("DisplayName").orEmpty(),
                profilePicUrl = user?.str("ProfilePicURL").orEmpty(),
                health = root.strings("Health"),
                peers = peers.sortedWith(
                    compareByDescending<TailscalePeer> { it.online }
                        .thenBy { it.hostName.lowercase() }
                ),
                exitNodeId = exitNodeId,
                exitNodeName = exitNodeName,
                subnetRoutes = subnetRoutes.filter { it.contains('/') }.sorted(),
            )
        }
    }
}
