package com.v2ray.ang.ui.mobile.tailscale

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.tailscale.Phase
import com.v2ray.ang.tailscale.TailscaleIpc
import com.v2ray.ang.tailscale.TailscaleIpc.Command
import com.v2ray.ang.tailscale.TailscaleSettings
import com.v2ray.ang.tailscale.TailscaleUiState
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

data class TailscaleSettingsUi(
    val hostname: String = "",
    val effectiveHostname: String = "",
    val controlUrl: String = "",
    val authKeySet: Boolean = false,
    val acceptRoutes: Boolean = true,
    val extraDomains: List<String> = emptyList(),
    val socksPort: Int = TailscaleSettings.SOCKS_PORT_DEFAULT,
    val dnsPort: Int = TailscaleSettings.DNS_PORT_DEFAULT,
)

sealed interface PingUi {
    val peerId: String

    data class Pending(override val peerId: String, val requestId: String) : PingUi
    data class Done(override val peerId: String, val ok: Boolean, val text: String) : PingUi
    data class NoReply(override val peerId: String) : PingUi
}

data class TailscaleScreenState(
    val enabled: Boolean = false,
    val daemon: TailscaleUiState? = null,
    val settings: TailscaleSettingsUi = TailscaleSettingsUi(),
    /** null until the core service answers or the wait times out. */
    val v2rayRunning: Boolean? = null,
    val loginPending: Boolean = false,
    val ping: PingUi? = null,
) {
    val phase: ScreenPhase get() = screenPhase(enabled, daemon)
}

sealed interface TailscaleEvent {
    data class OpenUrl(val url: String) : TailscaleEvent
}

class TailscaleViewModel(application: Application) : AndroidViewModel(application) {
    private val app: Application get() = getApplication()

    private val _state = MutableStateFlow(TailscaleScreenState())
    val state: StateFlow<TailscaleScreenState> = _state.asStateFlow()

    private val eventChannel = Channel<TailscaleEvent>(Channel.BUFFERED)
    val events = eventChannel.receiveAsFlow()

    private var eventReceiver: BroadcastReceiver? = null
    private var coreReceiver: BroadcastReceiver? = null
    private var startWaitJob: Job? = null
    private var coreWaitJob: Job? = null
    private var pingTimeoutJob: Job? = null
    private var loginTimeoutJob: Job? = null
    private var stateCount = 0L
    private var visible = false

    private val coreStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val running = when (intent?.getIntExtra("key", 0)) {
                AppConfig.MSG_STATE_RUNNING, AppConfig.MSG_STATE_START_SUCCESS -> true
                AppConfig.MSG_STATE_NOT_RUNNING, AppConfig.MSG_STATE_STOP_SUCCESS,
                AppConfig.MSG_STATE_START_FAILURE -> false
                else -> return
            }
            coreWaitJob?.cancel()
            _state.update { it.copy(v2rayRunning = running) }
        }
    }

    fun onVisible() {
        visible = true
        viewModelScope.launch {
            val (enabled, settings) = withContext(Dispatchers.IO) { TailscaleSettings.isEnabled() to readSettings() }
            if (!visible) return@launch
            _state.update { it.copy(enabled = enabled, settings = settings) }
            registerReceivers()
            if (enabled) {
                send(Command.Start)
                awaitDaemon()
            }
        }
    }

    fun onHidden() {
        visible = false
        startWaitJob?.cancel()
        coreWaitJob?.cancel()
        eventReceiver?.let { TailscaleIpc.unregisterEventReceiver(app, it) }
        eventReceiver = null
        coreReceiver?.let {
            try {
                app.unregisterReceiver(it)
            } catch (e: IllegalArgumentException) {
                LogUtil.w(AppConfig.TAG, "tailscale ui unregister core state receiver failed", e)
            }
        }
        coreReceiver = null
    }

    override fun onCleared() {
        onHidden()
    }

    private fun registerReceivers() {
        if (eventReceiver == null) {
            eventReceiver = TailscaleIpc.registerEventReceiver(
                app,
                onState = ::onDaemonState,
                onPing = ::onPingResult,
                onLogs = { _, _ -> },
            )
        }
        if (coreReceiver == null) {
            try {
                ContextCompat.registerReceiver(
                    app,
                    coreStateReceiver,
                    IntentFilter(AppConfig.BROADCAST_ACTION_ACTIVITY),
                    Utils.receiverFlags()
                )
                coreReceiver = coreStateReceiver
                MessageHelper.sendMsg2Service(app, AppConfig.MSG_REGISTER_CLIENT, "")
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "tailscale ui register core state receiver failed", e)
            }
        }
        coreWaitJob?.cancel()
        // The core daemon only answers MSG_REGISTER_CLIENT while it runs.
        coreWaitJob = viewModelScope.launch {
            delay(CORE_REPLY_TIMEOUT_MS)
            _state.update { if (it.v2rayRunning == null) it.copy(v2rayRunning = false) else it }
        }
    }

    /** TailscaleService does not answer while stopped; if the switch is on and nothing replies, show starting and START it. */
    private fun awaitDaemon() {
        val seen = stateCount
        startWaitJob?.cancel()
        startWaitJob = viewModelScope.launch {
            delay(DAEMON_REPLY_TIMEOUT_MS)
            if (_state.value.enabled && stateCount == seen) {
                _state.update { it.copy(daemon = null, loginPending = false, ping = null) }
                send(Command.Start)
            }
        }
    }

    private fun onDaemonState(daemon: TailscaleUiState) {
        if (!_state.value.enabled) return
        stateCount++
        startWaitJob?.cancel()
        val action = daemonStateAction(_state.value.daemon?.phase, daemon.phase)
        if (action == DaemonStateAction.KEEP_ERROR) return
        val openUrl = _state.value.loginPending && !daemon.authUrl.isNullOrBlank()
        _state.update {
            it.copy(
                daemon = daemon,
                loginPending = it.loginPending && daemon.authUrl.isNullOrBlank() && daemon.phase == Phase.NEEDS_LOGIN,
            )
        }
        if (openUrl) eventChannel.trySend(TailscaleEvent.OpenUrl(daemon.authUrl.orEmpty()))
        if (action == DaemonStateAction.RESTART) {
            send(Command.Start)
            awaitDaemon()
        }
    }

    private fun onPingResult(requestId: String, ok: Boolean, text: String) {
        val pending = _state.value.ping as? PingUi.Pending ?: return
        if (pending.requestId != requestId) return
        pingTimeoutJob?.cancel()
        _state.update { it.copy(ping = PingUi.Done(pending.peerId, ok, text)) }
    }

    private fun send(command: Command) {
        TailscaleIpc.sendCommand(app, command)
    }

    /** Sends [command] only while the daemon runs; returns whether it was sent. */
    private fun sendToDaemon(command: Command): Boolean {
        if (!isDaemonAlive(_state.value.daemon)) return false
        return TailscaleIpc.sendCommand(app, command)
    }

    fun refresh() {
        if (!_state.value.enabled) return
        send(Command.Start)
        awaitDaemon()
    }

    fun setEnabled(enabled: Boolean) {
        if (enabled == _state.value.enabled) return
        val previousPhase = _state.value.daemon?.phase
        val coreRunning = _state.value.v2rayRunning == true
        _state.update { it.copy(enabled = enabled, daemon = null, loginPending = false, ping = null) }
        viewModelScope.launch {
            withContext(Dispatchers.IO) { TailscaleSettings.setEnabled(enabled) }
            if (enabled) {
                send(Command.Start)
                awaitDaemon()
            } else {
                startWaitJob?.cancel()
                send(Command.Stop)
            }
            // Enabling reloads from the daemon once it is up; a stopped daemon cannot drop its own routes.
            if (!enabled && coreRunning && !isDaemonUp(previousPhase)) {
                LauncherManager.reloadCoreIfRunning(app, tunRoutesChanged = true)
            }
        }
    }

    fun loginInteractive() {
        val authUrl = _state.value.daemon?.authUrl
        if (!sendToDaemon(Command.LoginInteractive)) return
        if (!authUrl.isNullOrBlank()) {
            eventChannel.trySend(TailscaleEvent.OpenUrl(authUrl))
        } else {
            awaitLoginUrl()
        }
    }

    private fun awaitLoginUrl() {
        _state.update { it.copy(loginPending = true) }
        loginTimeoutJob?.cancel()
        loginTimeoutJob = viewModelScope.launch {
            delay(LOGIN_URL_TIMEOUT_MS)
            _state.update { it.copy(loginPending = false) }
        }
    }

    fun loginWithAuthKey(key: String) {
        val value = key.trim()
        if (value.isEmpty()) return
        sendToDaemon(Command.LoginAuthKey(value))
    }

    fun logout() {
        sendToDaemon(Command.Logout)
    }

    fun switchAccount() {
        if (sendToDaemon(Command.SwitchAccount)) awaitLoginUrl()
    }

    fun setExitNode(id: String) {
        sendToDaemon(Command.SetExitNode(id))
    }

    fun ping(peerId: String, ip: String) {
        val requestId = UUID.randomUUID().toString()
        if (!sendToDaemon(Command.Ping(ip, requestId))) return
        _state.update { it.copy(ping = PingUi.Pending(peerId, requestId)) }
        pingTimeoutJob?.cancel()
        pingTimeoutJob = viewModelScope.launch {
            delay(PING_TIMEOUT_MS)
            val pending = _state.value.ping as? PingUi.Pending ?: return@launch
            if (pending.requestId == requestId) _state.update { it.copy(ping = PingUi.NoReply(peerId)) }
        }
    }

    fun clearPing() {
        pingTimeoutJob?.cancel()
        _state.update { it.copy(ping = null) }
    }

    fun setAcceptRoutes(value: Boolean) = applySetting(affectsCoreConfig = true, tunRoutesChanged = true) { TailscaleSettings.setAcceptRoutes(value) }

    fun setHostname(value: String) = applySetting { TailscaleSettings.setHostname(value) }

    fun setControlUrl(value: String) = applySetting { TailscaleSettings.setControlUrl(value) }

    fun setAuthKey(value: String) = applySetting { TailscaleSettings.setAuthKey(value) }

    fun setExtraDomains(domains: List<String>) = applySetting(affectsCoreConfig = true) { TailscaleSettings.saveExtraDomains(domains) }

    fun setPorts(socks: Int, dns: Int) = applySetting(affectsCoreConfig = true) {
        TailscaleSettings.setSocksPort(socks)
        TailscaleSettings.setDnsPort(dns)
    }

    private fun applySetting(
        affectsCoreConfig: Boolean = false,
        tunRoutesChanged: Boolean = false,
        write: () -> Unit,
    ) {
        viewModelScope.launch {
            val phase = _state.value.daemon?.phase
            val coreRunning = _state.value.v2rayRunning == true
            val enabled = _state.value.enabled
            val settings = withContext(Dispatchers.IO) {
                write()
                readSettings()
            }
            _state.update { it.copy(settings = settings) }
            val sent = if (isDaemonUp(phase)) {
                sendToDaemon(Command.ApplySettings)
            } else {
                // Not up (e.g. ERROR after a failed start): a fresh start picks up the new settings.
                if (_state.value.enabled) {
                    send(Command.Start)
                    awaitDaemon()
                }
                false
            }
            if (shouldReloadCoreWhenDaemonUnavailable(enabled, affectsCoreConfig, coreRunning, phase) && needsCoreRestartHint(sent, phase)) {
                LauncherManager.reloadCoreIfRunning(app, tunRoutesChanged)
            }
        }
    }

    private fun readSettings() = TailscaleSettingsUi(
        hostname = TailscaleSettings.getHostname(),
        effectiveHostname = TailscaleSettings.effectiveHostname(app),
        controlUrl = TailscaleSettings.getControlUrl(),
        authKeySet = TailscaleSettings.getAuthKey().isNotEmpty(),
        acceptRoutes = TailscaleSettings.isAcceptRoutes(),
        extraDomains = TailscaleSettings.getExtraDomains(),
        socksPort = TailscaleSettings.getSocksPort(),
        dnsPort = TailscaleSettings.getDnsPort(),
    )

    companion object {
        const val DAEMON_REPLY_TIMEOUT_MS = 3_000L
        private const val CORE_REPLY_TIMEOUT_MS = 1_500L
        private const val PING_TIMEOUT_MS = 15_000L
        private const val LOGIN_URL_TIMEOUT_MS = 30_000L
    }
}
