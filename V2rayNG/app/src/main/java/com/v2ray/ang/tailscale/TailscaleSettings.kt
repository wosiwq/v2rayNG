package com.v2ray.ang.tailscale

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.google.gson.JsonParser
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.Utils
import java.security.SecureRandom

/**
 * Preferences and constants of the embedded Tailscale node.
 *
 * Kept out of AppConfig / SettingsManager so upstream v2rayNG changes merge cleanly.
 */
object TailscaleSettings {
    const val PREF_ENABLED = "pref_tailscale_enabled"
    const val PREF_HOSTNAME = "pref_tailscale_hostname"
    const val PREF_AUTH_KEY = "pref_tailscale_auth_key"
    const val PREF_SOCKS_PORT = "pref_tailscale_socks_port"
    const val PREF_DNS_PORT = "pref_tailscale_dns_port"
    const val PREF_EXIT_NODE = "pref_tailscale_exit_node"
    const val PREF_ACCEPT_ROUTES = "pref_tailscale_accept_routes"
    const val PREF_DOMAINS = "pref_tailscale_domains"
    const val PREF_ROUTES = "pref_tailscale_routes"
    const val PREF_CONTROL_URL = "pref_tailscale_control_url"
    const val PREF_SOCKS_USER = "pref_tailscale_socks_user"
    const val PREF_SOCKS_PASS = "pref_tailscale_socks_pass"
    const val PREF_EXTRA_DOMAINS = "pref_tailscale_extra_domains"

    const val SOCKS_PORT_DEFAULT = 11808
    const val DNS_PORT_DEFAULT = 15353
    const val OUTBOUND_TAG = "tailscale"

    /** Tailnet address space (CGNAT range + Tailscale ULA). */
    const val ROUTE_V4 = "100.64.0.0"
    const val ROUTE_V4_PREFIX = 10
    const val ROUTE_V6 = "fd7a:115c:a1e0::"
    const val ROUTE_V6_PREFIX = 48
    val TAILNET_CIDRS = listOf("100.64.0.0/10", "fd7a:115c:a1e0::/48", "100.100.100.100/32")

    private const val DEFAULT_DOMAIN = "domain:ts.net"

    fun isEnabled(): Boolean = MmkvManager.decodeSettingsBool(PREF_ENABLED, false)

    fun getHostname(): String = MmkvManager.decodeSettingsString(PREF_HOSTNAME).orEmpty()

    fun effectiveHostname(context: Context): String {
        val deviceName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
        } else {
            null
        }
        return effectiveHostname(getHostname(), deviceName, Build.MODEL)
    }

    internal fun effectiveHostname(manualHostname: String, deviceName: String?, model: String): String =
        sequenceOf(manualHostname, deviceName.orEmpty(), model)
            .map(::sanitizeHostname)
            .firstOrNull { it.isNotEmpty() }
            ?: "android"

    internal fun sanitizeHostname(hostname: String): String {
        val sanitized = buildString {
            for (character in hostname.trim()) {
                when {
                    character in 'a'..'z' || character in 'A'..'Z' || character in '0'..'9' || character == '-' ->
                        append(character)
                    character == ' ' || character == '_' || character == '.' -> append('-')
                }
            }
        }.trim('-')
        return sanitized.take(63)
    }

    fun getAuthKey(): String = MmkvManager.decodeSettingsString(PREF_AUTH_KEY).orEmpty()

    fun clearAuthKey() {
        MmkvManager.encodeSettings(PREF_AUTH_KEY, "")
    }

    fun getControlUrl(): String = MmkvManager.decodeSettingsString(PREF_CONTROL_URL).orEmpty()

    fun getSocksPort(): Int =
        Utils.parseInt(MmkvManager.decodeSettingsString(PREF_SOCKS_PORT), SOCKS_PORT_DEFAULT)

    fun getDnsPort(): Int =
        Utils.parseInt(MmkvManager.decodeSettingsString(PREF_DNS_PORT), DNS_PORT_DEFAULT)

    /** Generated once per install; re-read after writing so a concurrent first read in the other process converges. */
    fun getSocksCredentials(): Pair<String, String> {
        val user = getOrCreateSecret(PREF_SOCKS_USER)
        val pass = getOrCreateSecret(PREF_SOCKS_PASS)
        return user to pass
    }

    private fun getOrCreateSecret(key: String): String {
        MmkvManager.decodeSettingsString(key)?.takeIf { it.isNotEmpty() }?.let { return it }
        MmkvManager.encodeSettings(key, randomHex())
        return MmkvManager.decodeSettingsString(key).orEmpty()
    }

    internal fun randomHex(random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun getExitNode(): String = MmkvManager.decodeSettingsString(PREF_EXIT_NODE).orEmpty()

    fun isExitNodeSelected(): Boolean = getExitNode().isNotEmpty()

    fun isAcceptRoutes(): Boolean = MmkvManager.decodeSettingsBool(PREF_ACCEPT_ROUTES, true)

    /** Auto-detected MagicDNS domains, then user-added ones, then the default ts.net rule. */
    fun getDomains(): List<String> =
        mergeDomains(
            parseStringList(MmkvManager.decodeSettingsString(PREF_DOMAINS)),
            getExtraDomains(),
        )

    fun getExtraDomains(): List<String> =
        normalize(parseStringList(MmkvManager.decodeSettingsString(PREF_EXTRA_DOMAINS)))

    fun saveExtraDomains(domains: List<String>) {
        MmkvManager.encodeSettings(PREF_EXTRA_DOMAINS, JsonUtil.toJson(normalize(domains)))
    }

    internal fun mergeDomains(auto: List<String>, extra: List<String>): List<String> =
        normalize(auto + extra + DEFAULT_DOMAIN)

    internal fun parseStringList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val element = JsonParser.parseString(raw)
            if (!element.isJsonArray) return emptyList()
            element.asJsonArray.mapNotNull { e -> e.takeIf { it.isJsonPrimitive }?.asString }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun normalize(values: List<String>): List<String> =
        values.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    fun saveDomains(domains: List<String>) {
        MmkvManager.encodeSettings(PREF_DOMAINS, JsonUtil.toJson(domains.distinct()))
    }

    fun getRoutes(): List<String> {
        val raw = MmkvManager.decodeSettingsString(PREF_ROUTES).orEmpty()
        if (raw.isBlank()) return emptyList()
        return try {
            val element = JsonParser.parseString(raw)
            if (!element.isJsonArray) return emptyList()
            element.asJsonArray.mapNotNull { value ->
                value.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotEmpty() }
            }.distinct().sorted()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveRoutes(routes: List<String>) {
        MmkvManager.encodeSettings(PREF_ROUTES, JsonUtil.toJson(routes.distinct().sorted()))
    }

    fun setEnabled(enabled: Boolean) {
        MmkvManager.encodeSettings(PREF_ENABLED, enabled)
    }

    fun setHostname(hostname: String) {
        MmkvManager.encodeSettings(PREF_HOSTNAME, hostname.trim())
    }

    fun setControlUrl(controlUrl: String) {
        MmkvManager.encodeSettings(PREF_CONTROL_URL, controlUrl)
    }

    fun setAuthKey(authKey: String) {
        MmkvManager.encodeSettings(PREF_AUTH_KEY, authKey.trim())
    }

    fun setAcceptRoutes(acceptRoutes: Boolean) {
        MmkvManager.encodeSettings(PREF_ACCEPT_ROUTES, acceptRoutes)
    }

    fun setSocksPort(socksPort: Int) {
        MmkvManager.encodeSettings(PREF_SOCKS_PORT, socksPort.toString())
    }

    fun setDnsPort(dnsPort: Int) {
        MmkvManager.encodeSettings(PREF_DNS_PORT, dnsPort.toString())
    }
}
