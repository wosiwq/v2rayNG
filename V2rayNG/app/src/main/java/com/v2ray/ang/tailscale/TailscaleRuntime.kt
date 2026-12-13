package com.v2ray.ang.tailscale

import android.content.Context
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.CoreServiceManager
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import tsbridge.Bridge
import tsbridge.Config
import tsbridge.StateCallback
import tsbridge.Tsbridge
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Daemon-process runtime owning the embedded tsnet [Bridge] and network observer.
 * All native bridge calls run off the main thread under the service-owned [scope].
 */
internal class TailscaleRuntime(
    context: Context,
    private val scope: CoroutineScope,
    private val onStateChanged: (TailscaleUiState) -> Unit,
) {
    private companion object {
        const val CORE_RELOAD_DEBOUNCE_MS = 800L
    }

    private val appContext = context.applicationContext
    private val lifecycleMutex = Mutex()
    private val stopping = AtomicBoolean(false)

    @Volatile
    private var bridge: Bridge? = null

    @Volatile
    private var startingBridge: Bridge? = null

    @Volatile
    private var lastState: TailscaleUiState = TailscaleUiState(phase = Phase.OFF)

    private var appliedSettings: AppliedTailscaleSettings? = null
    private var networkObserver: TailscaleNetworkObserver? = null
    private var coreReloadJob: Job? = null
    private val pendingTunRoutesChanged = AtomicBoolean(false)
    private var socksCredentials: Pair<String, String>? = null

    fun isRunning(): Boolean = bridge != null

    fun currentState(): TailscaleUiState = lastState

    suspend fun start(): Boolean = withContext(Dispatchers.IO) {
        lifecycleMutex.withLock {
            if (bridge != null) return@withLock true
            stopping.set(false)
            val started = startLocked()
            if (started && needsCoreReloadOnStart(CoreServiceManager.isTailscaleInCoreConfig())) {
                scheduleCoreReload("start", tunRoutesChanged = true)
            }
            started
        }
    }

    private fun startLocked(): Boolean {
        val settings = readSettings()
        val creds = TailscaleSettings.getSocksCredentials()
        socksCredentials = creds

        publishState(
            TailscaleUiState(
                phase = Phase.STARTING,
                hostname = settings.hostname,
                exitNodeId = settings.exitNodeId,
                exitNodeStatus = if (settings.exitNodeId.isNotEmpty()) ExitNodeStatus.UNAVAILABLE else ExitNodeStatus.NONE,
            )
        )

        var created: Bridge? = null
        var observer: TailscaleNetworkObserver? = null
        return try {
            observer = TailscaleNetworkObserver(appContext, scope) { snap ->
                onNetworkSnapshot(snap)
            }
            val initialNet = observer.register()
            Tsbridge.setInterfacesJSON(initialNet.interfacesJson)
            Tsbridge.setDefaultRoute(initialNet.defaultInterface, initialNet.defaultGateway)

            val cfg = Config().apply {
                dataDir = stateDir()
                hostname = settings.hostname
                controlURL = settings.controlUrl
                authKey = TailscaleSettings.getAuthKey()
                socksPort = settings.socksPort.toLong()
                socksUser = creds.first
                socksPass = creds.second
                dnsPort = settings.dnsPort.toLong()
                acceptRoutes = settings.acceptRoutes
                exitNodeID = settings.exitNodeId
            }

            val b = Tsbridge.newBridge(cfg)
            created = b
            startingBridge = b
            b.setStateCallback(StateCallback { stateJson ->
                if (stateJson.isNullOrBlank() || stopping.get()) return@StateCallback
                scope.launch(Dispatchers.IO) {
                    if (!stopping.get() && bridge === b) {
                        handleStateJson(stateJson, b)
                    }
                }
            })

            if (stopping.get()) {
                observer.unregister()
                return false
            }

            b.start()
            if (stopping.get()) {
                observer.unregister()
                try {
                    b.stop()
                } catch (cleanup: Throwable) {
                    LogUtil.w(AppConfig.TAG, "component=tailscale op=start-cleanup mode=${coreMode()}", cleanup)
                }
                return false
            }
            bridge = b
            networkObserver = observer
            appliedSettings = settings

            LogUtil.i(
                AppConfig.TAG,
                "tailscale runtime started socks=${b.socksPort()} dns=${b.dnsPort()} version=${b.version()}"
            )

            // Seed initial state immediately in case WatchIPNBus initial notify hasn't arrived yet.
            runCatching { b.statusJSON() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { json ->
                handleStateJson(json, b)
            }
            true
        } catch (t: Throwable) {
            val cancelledByStop = stopping.get()
            val code = TailscaleStatusParser.classifyError(t)
            val detail = TailscaleIpc.redactLogs(t.message?.takeUnless { it.isBlank() } ?: t.javaClass.simpleName)
            if (cancelledByStop) {
                LogUtil.i(AppConfig.TAG, "tailscale runtime start cancelled by stop")
            } else {
                LogUtil.e(AppConfig.TAG, "component=tailscale op=start mode=${coreMode()} code=$code", t)
            }
            observer?.unregister()
            networkObserver = null
            try {
                created?.stop()
            } catch (cleanup: Throwable) {
                LogUtil.w(AppConfig.TAG, "component=tailscale op=start-cleanup mode=${coreMode()}", cleanup)
            }
            bridge = null
            appliedSettings = null
            if (!cancelledByStop) {
                publishState(
                    TailscaleUiState(
                        phase = Phase.ERROR,
                        error = code,
                        errorDetail = detail,
                        hostname = settings.hostname,
                        exitNodeId = settings.exitNodeId,
                        exitNodeStatus = if (settings.exitNodeId.isNotEmpty()) ExitNodeStatus.UNAVAILABLE else ExitNodeStatus.NONE,
                    )
                )
            }
            false
        } finally {
            startingBridge = null
        }
    }

    suspend fun stop(emitOff: Boolean = true) = withContext(Dispatchers.IO) {
        val hadRuntime = bridge != null || startingBridge != null
        stopping.set(true)
        coreReloadJob?.cancel()
        coreReloadJob = null
        startingBridge?.let { b ->
            runCatching { b.stop() }
                .onFailure { LogUtil.w(AppConfig.TAG, "component=tailscale op=stop-starting mode=${coreMode()}", it) }
        }
        lifecycleMutex.withLock {
            stopLocked(emitOff)
        }
        if (hadRuntime && !TailscaleSettings.isEnabled()) {
            reloadCoreNow("stop", tunRoutesChanged = true)
        }
    }

    private fun stopLocked(emitOff: Boolean) {
        // Unregister network callback before tearing down the bridge so no callback races shutdown.
        networkObserver?.unregister()
        networkObserver = null

        val b = bridge
        bridge = null
        appliedSettings = null
        if (b != null) {
            try {
                b.stop()
            } catch (t: Throwable) {
                LogUtil.w(AppConfig.TAG, "component=tailscale op=stop mode=${coreMode()}", t)
            }
        }
        if (emitOff) {
            publishState(TailscaleUiState(phase = Phase.OFF))
        }
    }

    suspend fun loginInteractive() = withContext(Dispatchers.IO) {
        val b = bridge ?: return@withContext
        try {
            b.startLoginInteractive()
        } catch (t: Throwable) {
            emitCommandError(t, duringLogin = true, op = "login-interactive")
        }
    }

    suspend fun loginWithAuthKey(key: String) = withContext(Dispatchers.IO) {
        val b = bridge ?: return@withContext
        try {
            b.loginWithAuthKey(key)
        } catch (t: Throwable) {
            emitCommandError(t, duringLogin = true, op = "login-authkey")
        }
    }

    suspend fun logout() = withContext(Dispatchers.IO) {
        val b = bridge ?: return@withContext
        try {
            b.logout()
        } catch (t: Throwable) {
            LogUtil.e(AppConfig.TAG, "component=tailscale op=logout mode=${coreMode()}", t)
        }
    }

    suspend fun switchAccount() = withContext(Dispatchers.IO) {
        val b = bridge ?: return@withContext
        try {
            b.logout()
            b.startLoginInteractive()
        } catch (t: Throwable) {
            emitCommandError(t, duringLogin = true, op = "switch-account")
        }
    }

    suspend fun setExitNode(stableId: String) = withContext(Dispatchers.IO) {
        val normalized = stableId.trim()
        val prevSelected = TailscaleSettings.getExitNode().isNotEmpty()
        MmkvManager.encodeSettings(TailscaleSettings.PREF_EXIT_NODE, normalized)
        val b = bridge ?: return@withContext
        lifecycleMutex.withLock {
            appliedSettings = appliedSettings?.copy(exitNodeId = normalized)
            try {
                b.setExitNode(normalized)
                refreshStateFromBridge(b)
                if (prevSelected != normalized.isNotEmpty()) {
                    scheduleCoreReload("exit-node-toggle")
                }
            } catch (t: Throwable) {
                emitCommandError(t, duringLogin = false, op = "set-exit-node")
            }
        }
    }

    suspend fun applySettings() = withContext(Dispatchers.IO) {
        lifecycleMutex.withLock {
            val b = bridge ?: return@withLock
            val old = appliedSettings ?: return@withLock
            val new = readSettings()
            val diff = TailscaleStatusParser.diffSettings(old, new)
            val routesBefore = TailscaleSettings.getRoutes()

            if (diff.restartBridge) {
                LogUtil.i(AppConfig.TAG, "tailscale runtime apply-settings restarting bridge")
                stopLocked(emitOff = false)
                stopping.set(false)
                if (startLocked() && diff.reloadCore) {
                    scheduleCoreReload("apply-settings-restart")
                }
                return@withLock
            }

            try {
                if (diff.updateHostname) {
                    b.setHostname(new.hostname)
                }
                if (diff.updateAcceptRoutes) {
                    b.setAcceptRoutes(new.acceptRoutes)
                    if (!new.acceptRoutes && TailscaleSettings.getRoutes().isNotEmpty()) {
                        TailscaleSettings.saveRoutes(emptyList())
                    }
                }
                if (diff.updateExitNode) {
                    b.setExitNode(new.exitNodeId)
                }
                if (diff.rebindSocks) {
                    val creds = socksCredentials ?: TailscaleSettings.getSocksCredentials().also {
                        socksCredentials = it
                    }
                    b.rebindSocks(new.socksPort.toLong(), creds.first, creds.second)
                }
                if (diff.rebindDns) {
                    b.rebindDNS(new.dnsPort.toLong())
                }
                appliedSettings = new
                refreshStateFromBridge(b)
                if (diff.reloadCore) {
                    scheduleCoreReload(
                        "apply-settings",
                        tunRoutesChanged = routesBefore != TailscaleSettings.getRoutes(),
                    )
                }
            } catch (t: Throwable) {
                emitCommandError(t, duringLogin = false, op = "apply-settings")
            }
        }
    }

    suspend fun ping(ip: String, notRunningText: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val b = bridge ?: return@withContext (false to notRunningText)
        try {
            val res = b.ping(ip)
            true to res
        } catch (t: Throwable) {
            LogUtil.w(AppConfig.TAG, "component=tailscale op=ping mode=${coreMode()}", t)
            false to TailscaleIpc.redactLogs(t.message?.takeUnless { it.isBlank() } ?: t.javaClass.simpleName)
        }
    }

    suspend fun logs(): String = withContext(Dispatchers.IO) {
        bridge?.logs().orEmpty()
    }

    suspend fun clearLogs() = withContext(Dispatchers.IO) {
        bridge?.clearLogs()
    }

    private fun onNetworkSnapshot(snap: NetworkSnapshot) {
        val b = bridge
        if (b != null) {
            try {
                b.notifyNetworkChanged(snap.interfacesJson, snap.defaultInterface, snap.defaultGateway)
            } catch (t: Throwable) {
                LogUtil.w(AppConfig.TAG, "component=tailscale op=network-change mode=${coreMode()}", t)
            }
        } else {
            Tsbridge.setInterfacesJSON(snap.interfacesJson)
            Tsbridge.setDefaultRoute(snap.defaultInterface, snap.defaultGateway)
        }
    }

    private fun refreshStateFromBridge(b: Bridge) {
        runCatching { b.statusJSON() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { json ->
            handleStateJson(json, b)
        }
    }

    private fun handleStateJson(rawJson: String, b: Bridge) {
        val snapshot = try {
            TailscaleStatusParser.parseSnapshot(rawJson)
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "tailscale runtime parse-state failed", e)
            return
        }

        val desiredExit = TailscaleSettings.getExitNode()
        val uiState = TailscaleStatusParser.toUiState(
            snapshot = snapshot,
            desiredExitNodeId = desiredExit,
            fallbackHostname = appliedSettings?.hostname ?: TailscaleSettings.effectiveHostname(appContext),
            fallbackVersion = runCatching { b.version() }.getOrDefault(""),
        )

        if ((snapshot.loginFinished || uiState.phase == Phase.RUNNING) &&
            TailscaleSettings.getAuthKey().isNotEmpty()
        ) {
            TailscaleSettings.clearAuthKey()
        }

        // Keep the saved domains and routes until the node has a netmap; clearing them here only
        // restarts the core twice on every start. Peer order is unstable, so compare as sets.
        var domainsChanged = false
        var routesChanged = false
        if (TailscaleStatusParser.hasRoutingData(snapshot)) {
            val autoDomains = TailscaleStatusParser.extractAutoDomains(snapshot)
            val prevAutoDomains = TailscaleSettings.parseStringList(
                MmkvManager.decodeSettingsString(TailscaleSettings.PREF_DOMAINS)
            )
            if (autoDomains.toSet() != prevAutoDomains.toSet()) {
                TailscaleSettings.saveDomains(autoDomains)
                domainsChanged = true
            }

            val acceptedRoutes = TailscaleStatusParser.extractAcceptedRoutes(
                snapshot,
                TailscaleSettings.isAcceptRoutes(),
            )
            if (acceptedRoutes.toSet() != TailscaleSettings.getRoutes().toSet()) {
                TailscaleSettings.saveRoutes(acceptedRoutes)
                routesChanged = true
            }
        }

        publishState(uiState)

        if (domainsChanged || routesChanged) {
            LogUtil.i(
                AppConfig.TAG,
                "tailscale runtime routing-changed backend=${snapshot.backendState} domains=$domainsChanged routes=$routesChanged",
            )
            scheduleCoreReload("netmap-routing", tunRoutesChanged = routesChanged)
        }
    }

    private fun scheduleCoreReload(
        reason: String,
        tunRoutesChanged: Boolean = false,
    ) {
        if (stopping.get()) return
        if (tunRoutesChanged) pendingTunRoutesChanged.set(true)
        coreReloadJob?.cancel()
        coreReloadJob = scope.launch(Dispatchers.IO) {
            delay(CORE_RELOAD_DEBOUNCE_MS)
            if (stopping.get()) return@launch
            val routesChanged = pendingTunRoutesChanged.getAndSet(false)
            reloadCoreNow(reason, routesChanged)
        }
    }

    private fun reloadCoreNow(reason: String, tunRoutesChanged: Boolean) {
        try {
            if (!CoreServiceManager.isRunning()) {
                LogUtil.i(AppConfig.TAG, "tailscale runtime core-reload skipped reason=$reason: core is not running")
                return
            }
            when (coreReloadAction(tunRoutesChanged, SettingsManager.isVpnMode(), SettingsManager.isRootMode())) {
                CoreReloadAction.RESTART_SERVICE -> {
                    LauncherManager.restartService(appContext)
                    LogUtil.i(AppConfig.TAG, "tailscale runtime core-restart reason=$reason")
                }
                CoreReloadAction.RELOAD_IN_PLACE -> {
                    val reloaded = CoreServiceManager.reloadCoreIfRunning(reason)
                    if (reloaded) {
                        LogUtil.i(AppConfig.TAG, "tailscale runtime core-reload reason=$reason")
                    }
                }
            }
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "component=tailscale op=reload mode=${coreMode()} reason=$reason", e)
        }
    }

    private fun coreMode(): String = when {
        SettingsManager.isRootMode() -> "root"
        SettingsManager.isVpnMode() -> "vpn"
        else -> "proxy"
    }

    private fun emitCommandError(t: Throwable, duringLogin: Boolean, op: String) {
        val code = TailscaleStatusParser.classifyError(t, duringLogin = duringLogin)
        val detail = TailscaleIpc.redactLogs(t.message?.takeUnless { it.isBlank() } ?: t.javaClass.simpleName)
        LogUtil.e(AppConfig.TAG, "component=tailscale op=$op mode=${coreMode()} code=$code", t)
        val current = lastState
        publishState(
            current.copy(
                phase = if (code == ErrorCode.PORT_IN_USE) Phase.ERROR else current.phase,
                error = code,
                errorDetail = detail,
            )
        )
    }

    private fun publishState(state: TailscaleUiState) {
        lastState = state
        onStateChanged(state)
    }

    private fun readSettings(): AppliedTailscaleSettings = AppliedTailscaleSettings(
        hostname = TailscaleSettings.effectiveHostname(appContext),
        controlUrl = TailscaleSettings.getControlUrl().trim(),
        socksPort = TailscaleSettings.getSocksPort(),
        dnsPort = TailscaleSettings.getDnsPort(),
        acceptRoutes = TailscaleSettings.isAcceptRoutes(),
        exitNodeId = TailscaleSettings.getExitNode().trim(),
        extraDomains = TailscaleSettings.getExtraDomains(),
    )

    private fun stateDir(): String =
        File(appContext.filesDir, "tailscale").apply { mkdirs() }.absolutePath
}

internal enum class CoreReloadAction { RELOAD_IN_PLACE, RESTART_SERVICE }

// The VPN interface only picks up subnet routes when it is established, so a changed route set
// in VPN mode needs the full service restart; everything else reloads Xray in place.
/** A core started with Tailscale enabled already has its outbound, DNS and tun routes; reloading would only restart the VPN. */
internal fun needsCoreReloadOnStart(coreHasTailscale: Boolean): Boolean = !coreHasTailscale

internal fun coreReloadAction(tunRoutesChanged: Boolean, vpnMode: Boolean, rootMode: Boolean): CoreReloadAction =
    if (tunRoutesChanged && vpnMode && !rootMode) CoreReloadAction.RESTART_SERVICE else CoreReloadAction.RELOAD_IN_PLACE
