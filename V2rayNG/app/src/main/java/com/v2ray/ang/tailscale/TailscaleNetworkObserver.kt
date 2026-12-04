package com.v2ray.ang.tailscale

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.v2ray.ang.AppConfig
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.NetworkInterface
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

internal data class NetworkSnapshot(
    val interfacesJson: String,
    val defaultInterface: String,
    val defaultGateway: String,
)

/**
 * Watches upstream (non-VPN) Android networks for Tailscale and snapshots
 * java.net.NetworkInterface data for netmon. Owned by [TailscaleService].
 */
internal class TailscaleNetworkObserver(
    context: Context,
    private val scope: CoroutineScope,
    private val onNetworkChanged: (NetworkSnapshot) -> Unit,
) {
    private val connectivity =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val active = AtomicBoolean(false)
    private val lock = Any()
    private var debounceJob: Job? = null
    private var currentNetwork: Network? = null
    private var defaultIface: String = ""
    private var defaultGateway: String = ""

    private val request: NetworkRequest = NetworkRequest.Builder()
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        .build()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (!active.get()) return
            updateFromLinkProperties(network, connectivity?.getLinkProperties(network))
            scheduleEmit()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            if (!active.get()) return
            updateFromLinkProperties(network, linkProperties)
            scheduleEmit()
        }

        override fun onLost(network: Network) {
            if (!active.get()) return
            synchronized(lock) {
                if (currentNetwork == network) {
                    currentNetwork = null
                    defaultIface = ""
                    defaultGateway = ""
                }
            }
            scheduleEmit()
        }
    }

    fun register(): NetworkSnapshot {
        val initial = captureInitialSnapshot()
        if (!active.compareAndSet(false, true)) return initial
        val cm = connectivity ?: return initial
        try {
            cm.registerNetworkCallback(request, callback)
        } catch (e: Exception) {
            active.set(false)
            LogUtil.w(AppConfig.TAG, "tailscale network register-callback failed", e)
        }
        return initial
    }

    fun unregister() {
        val wasActive = active.getAndSet(false)
        synchronized(lock) {
            debounceJob?.cancel()
            debounceJob = null
            currentNetwork = null
            defaultIface = ""
            defaultGateway = ""
        }
        if (!wasActive) return
        try {
            connectivity?.unregisterNetworkCallback(callback)
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "tailscale network unregister-callback failed", e)
        }
    }

    private fun updateFromLinkProperties(network: Network, lp: LinkProperties?) {
        val iface = lp?.interfaceName.orEmpty()
        val gateway = extractDefaultGateway(lp)
        synchronized(lock) {
            currentNetwork = network
            defaultIface = iface
            defaultGateway = gateway
        }
    }

    private fun scheduleEmit() {
        synchronized(lock) {
            if (!active.get()) return
            debounceJob?.cancel()
            debounceJob = scope.launch(Dispatchers.IO) {
                delay(DEBOUNCE_MS)
                if (!active.get()) return@launch
                val (iface, gw) = synchronized(lock) { defaultIface to defaultGateway }
                val snap = NetworkSnapshot(
                    interfacesJson = collectInterfacesJson(),
                    defaultInterface = iface,
                    defaultGateway = gw,
                )
                if (active.get()) {
                    onNetworkChanged(snap)
                }
            }
        }
    }

    private fun captureInitialSnapshot(): NetworkSnapshot {
        val cm = connectivity
        var iface = ""
        var gw = ""
        if (cm != null) {
            try {
                val activeNet = cm.activeNetwork
                val caps = activeNet?.let { cm.getNetworkCapabilities(it) }
                if (activeNet != null && caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                    val lp = cm.getLinkProperties(activeNet)
                    iface = lp?.interfaceName.orEmpty()
                    gw = extractDefaultGateway(lp)
                }
            } catch (e: Exception) {
                LogUtil.w(AppConfig.TAG, "tailscale network initial-link failed", e)
            }
        }
        synchronized(lock) {
            defaultIface = iface
            defaultGateway = gw
        }
        return NetworkSnapshot(
            interfacesJson = collectInterfacesJson(),
            defaultInterface = iface,
            defaultGateway = gw,
        )
    }

    internal companion object {
        private const val DEBOUNCE_MS = 400L

        fun extractDefaultGateway(lp: LinkProperties?): String {
            if (lp == null) return ""
            return lp.routes
                .firstOrNull { route ->
                    val gw = route.gateway
                    route.isDefaultRoute && gw != null && !gw.isAnyLocalAddress
                }
                ?.gateway
                ?.hostAddress
                .orEmpty()
        }

        fun collectInterfacesJson(): String {
            return try {
                val array = JsonArray()
                val nifs = NetworkInterface.getNetworkInterfaces() ?: return "[]"
                Collections.list(nifs).forEach { nif ->
                    try {
                        val ifaceAddrs = nif.interfaceAddresses
                        val addrs = JsonArray()
                        var hasBroadcast = false
                        ifaceAddrs.forEach { ia ->
                            if (ia.broadcast != null) hasBroadcast = true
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
                            addProperty("broadcast", hasBroadcast && !nif.isLoopback && !nif.isPointToPoint)
                            addProperty("loopback", nif.isLoopback)
                            addProperty("pointToPoint", nif.isPointToPoint)
                            addProperty("multicast", nif.supportsMulticast())
                            add("addrs", addrs)
                        })
                    } catch (_: Exception) {
                    }
                }
                array.toString()
            } catch (e: Throwable) {
                LogUtil.w(AppConfig.TAG, "tailscale network interface-snapshot failed", e)
                "[]"
            }
        }
    }
}
