package com.v2ray.ang.tailscale

import android.content.Context
import android.os.Build
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.v2ray.ang.AppConfig
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.util.LogUtil
import tsbridge.Bridge
import tsbridge.Tsbridge
import java.io.File
import java.net.NetworkInterface
import java.util.Collections

/**
 * Owns the single embedded Tailscale node (userspace tsnet) for the app process.
 *
 * The node runs without its own VpnService: v2rayNG keeps the VPN interface and
 * Xray forwards tailnet destinations to [socksPort]. That makes proxy and tailnet
 * usable at the same time on Android.
 */
object TailscaleManager {
    private val lock = Any()
    private var bridge: Bridge? = null

    @Volatile
    var lastStatus: TailscaleStatus? = null
        private set

    @Volatile
    var lastError: String? = null
        private set

    private fun stateDir(context: Context): String =
        File(context.filesDir, "tailscale").apply { mkdirs() }.absolutePath

    private fun hostname(): String =
        TailscaleSettings.getHostname().ifBlank { Build.MODEL.ifBlank { "android" } }

    fun isStarted(): Boolean = synchronized(lock) { bridge != null }

    /**
     * Starts the tsnet backend, the loopback SOCKS5 listener and the DNS listener.
     * Must be called off the main thread; tsnet opens sockets and starts goroutines.
     */
    fun start(context: Context): Boolean {
        synchronized(lock) {
            bridge?.let { return true }
            var created: Bridge? = null
            return try {
                provideInterfaces()
                val b = Tsbridge.newBridge(
                    stateDir(context.applicationContext),
                    hostname(),
                    TailscaleSettings.getAuthKey()
                )
                created = b
                TailscaleSettings.getControlUrl().takeIf { it.isNotBlank() }?.let { b.setControlURL(it) }
                b.start()
                try {
                    b.setRouteAll(TailscaleSettings.isAcceptRoutes())
                } catch (e: Exception) {
                    LogUtil.w(AppConfig.TAG, "Tailscale: setRouteAll failed: ${e.message}")
                }
                val exit = TailscaleSettings.getExitNode()
                if (exit.isNotEmpty()) {
                    try {
                        b.setExitNode(exit)
                    } catch (e: Exception) {
                        LogUtil.w(AppConfig.TAG, "Tailscale: setExitNode failed: ${e.message}")
                    }
                }
                val wantSocks = TailscaleSettings.getSocksPort()
                val socksPort = try {
                    b.startSocks(wantSocks.toLong()).toInt()
                } catch (e: Exception) {
                    LogUtil.w(AppConfig.TAG, "Tailscale: socks port $wantSocks busy, using random")
                    b.startSocks(0).toInt()
                }
                if (socksPort != wantSocks) {
                    MmkvManager.encodeSettings(TailscaleSettings.PREF_SOCKS_PORT, socksPort.toString())
                }
                val wantDns = TailscaleSettings.getDnsPort()
                val dnsPort = try {
                    b.startDNS(wantDns.toLong()).toInt()
                } catch (e: Exception) {
                    LogUtil.w(AppConfig.TAG, "Tailscale: dns port $wantDns busy, using random")
                    b.startDNS(0).toInt()
                }
                if (dnsPort != wantDns) {
                    MmkvManager.encodeSettings(TailscaleSettings.PREF_DNS_PORT, dnsPort.toString())
                }
                bridge = b
                lastError = null
                LogUtil.i(AppConfig.TAG, "Tailscale: bridge started (socks=${b.socksPort()}, dns=${b.dnsPort()})")
                true
            } catch (t: Throwable) {
                lastError = t.message?.takeUnless { it.isBlank() } ?: t.javaClass.simpleName
                LogUtil.e(AppConfig.TAG, "Tailscale: start failed: $lastError", t)
                try {
                    created?.stop()
                } catch (_: Throwable) {
                }
                bridge = null
                false
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            try {
                bridge?.stop()
            } catch (t: Throwable) {
                LogUtil.w(AppConfig.TAG, "Tailscale: stop failed: ${t.message}")
            }
            bridge = null
            lastStatus = null
        }
    }

    /** Refreshes status and persists the peer DNS names used by Xray routing. */
    fun refreshStatus(): TailscaleStatus? {
        val b = synchronized(lock) { bridge } ?: return lastStatus
        provideInterfaces()
        return try {
            val status = TailscaleStatus.parse(b.statusJSON())
            lastStatus = status
            lastError = null
            persistDomains(status)
            status
        } catch (e: Throwable) {
            lastError = e.message?.takeUnless { it.isBlank() } ?: e.javaClass.simpleName
            LogUtil.w(AppConfig.TAG, "Tailscale: status failed: $lastError")
            lastStatus
        }
    }

    private fun persistDomains(status: TailscaleStatus) {
        val domains = linkedSetOf("domain:ts.net")
        status.magicDnsSuffix.trim('.').takeIf { it.isNotEmpty() }?.let {
            domains += "domain:$it"
        }
        status.peers.forEach { peer ->
            peer.dnsName.takeIf { it.isNotBlank() }?.let { domains += "full:$it" }
            peer.hostName.takeIf { it.isNotBlank() }?.let { domains += "full:${it.lowercase()}" }
        }
        if (domains != TailscaleSettings.getDomains().toSet()) {
            TailscaleSettings.saveDomains(domains.toList())
        }
    }

    /**
     * Starts an interactive login and returns the auth URL (empty when already
     * logged in). Blocking; call from an IO dispatcher.
     */
    fun login(): String {
        val b = awaitBridge(10_000) ?: return ""
        return try {
            val url = b.login()
            refreshStatus()
            url
        } catch (e: Throwable) {
            lastError = e.message?.takeUnless { it.isBlank() } ?: e.javaClass.simpleName
            LogUtil.e(AppConfig.TAG, "Tailscale: login failed: $lastError", e)
            ""
        }
    }

    /** Waits briefly for the service to finish creating the bridge. */
    private fun awaitBridge(timeoutMs: Long): Bridge? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            synchronized(lock) { bridge }?.let { return it }
            Thread.sleep(200)
        }
        return synchronized(lock) { bridge }
    }

    fun logout() {
        val b = synchronized(lock) { bridge } ?: return
        try {
            b.logout()
            refreshStatus()
        } catch (e: Throwable) {
            lastError = e.message
            LogUtil.e(AppConfig.TAG, "Tailscale: logout failed: ${e.message}", e)
        }
    }

    fun setExitNode(stableId: String) {
        MmkvManager.encodeSettings(TailscaleSettings.PREF_EXIT_NODE, stableId)
        synchronized(lock) { bridge }?.let {
            try {
                it.setExitNode(stableId)
                refreshStatus()
            } catch (e: Throwable) {
                lastError = e.message
                LogUtil.e(AppConfig.TAG, "Tailscale: setExitNode failed: ${e.message}", e)
            }
        }
    }

    fun setAcceptRoutes(enabled: Boolean) {
        MmkvManager.encodeSettings(TailscaleSettings.PREF_ACCEPT_ROUTES, enabled)
        synchronized(lock) { bridge }?.let {
            try {
                it.setRouteAll(enabled)
            } catch (e: Throwable) {
                LogUtil.w(AppConfig.TAG, "Tailscale: setRouteAll failed: ${e.message}")
            }
        }
    }

    fun setRouteAll(enabled: Boolean) {
        MmkvManager.encodeSettings(TailscaleSettings.PREF_ROUTE_ALL, enabled)
    }

    fun setHostname(hostname: String) {
        MmkvManager.encodeSettings(TailscaleSettings.PREF_HOSTNAME, hostname.trim())
        synchronized(lock) { bridge }?.let {
            try {
                it.setHostname(hostname)
                refreshStatus()
            } catch (e: Throwable) {
                lastError = e.message
                LogUtil.w(AppConfig.TAG, "Tailscale: setHostname failed: ${e.message}")
            }
        }
    }

    fun setAuthKey(key: String) {
        MmkvManager.encodeSettings(TailscaleSettings.PREF_AUTH_KEY, key.trim())
    }

    fun ping(host: String): String {
        val b = synchronized(lock) { bridge } ?: return "Tailscale is not running"
        return try {
            b.ping(host)
        } catch (e: Throwable) {
            e.message ?: e.javaClass.simpleName
        }
    }

    fun lookup(host: String): String {
        val b = synchronized(lock) { bridge } ?: return ""
        return try {
            b.lookupIP(host)
        } catch (e: Throwable) {
            ""
        }
    }

    fun logs(): String = synchronized(lock) { bridge }?.logs().orEmpty()

    /** Debug: raw status JSON straight from the Go bridge. */
    fun rawStatusJson(): String {
        val b = synchronized(lock) { bridge } ?: return ""
        return try {
            b.statusJSON()
        } catch (e: Throwable) {
            "error: ${e.message}"
        }
    }

    /**
     * Debug: sends an A query to our own loopback DNS listener and returns a
     * short description of the reply, so it can be tested without Xray.
     */
    fun probeDns(name: String): String {
        val port = TailscaleSettings.getDnsPort()
        val labels = name.trimEnd('.').split('.')
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf(0x12, 0x34, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
        labels.forEach { label ->
            val bytes = label.toByteArray()
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
        out.write(byteArrayOf(0x00, 0x01, 0x00, 0x01))
        val query = out.toByteArray()
        return try {
            java.net.DatagramSocket().use { socket ->
                socket.soTimeout = 4000
                socket.send(
                    java.net.DatagramPacket(
                        query, query.size, java.net.InetAddress.getByName("127.0.0.1"), port
                    )
                )
                val buf = ByteArray(2048)
                val packet = java.net.DatagramPacket(buf, buf.size)
                socket.receive(packet)
                val hex = buf.copyOf(packet.length).joinToString("") { "%02x".format(it) }
                "resp ${packet.length}B $hex"
            }
        } catch (e: Throwable) {
            "error: ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    fun clearLogs() {
        synchronized(lock) { bridge }?.clearLogs()
    }

    fun version(): String = synchronized(lock) { bridge }?.version().orEmpty()

    /**
     * Android app UIDs cannot dump interfaces through netlink, which Go's
     * net.Interfaces uses. Feed the same data java.net gives us to tsnet.
     */
    private fun provideInterfaces() {
        try {
            val array = JsonArray()
            Collections.list(NetworkInterface.getNetworkInterfaces()).forEach { nif ->
                try {
                    val addrs = JsonArray()
                    nif.interfaceAddresses.forEach { ia ->
                        val host = ia.address?.hostAddress ?: return@forEach
                        addrs.add(JsonObject().apply {
                            addProperty("ip", host)
                            addProperty("prefixLen", ia.networkPrefixLength.toInt())
                        })
                    }
                    array.add(JsonObject().apply {
                        addProperty("name", nif.name)
                        addProperty("index", nif.index)
                        addProperty("mtu", nif.mtu)
                        addProperty("up", nif.isUp)
                        addProperty("broadcast", nif.supportsMulticast())
                        addProperty("loopback", nif.isLoopback)
                        addProperty("pointToPoint", nif.isPointToPoint)
                        addProperty("multicast", nif.supportsMulticast())
                        add("addrs", addrs)
                    })
                } catch (_: Exception) {
                }
            }
            Tsbridge.setInterfacesJSON(array.toString())
        } catch (e: Throwable) {
            LogUtil.w(AppConfig.TAG, "Tailscale: interface snapshot failed: ${e.message}")
        }
    }
}
