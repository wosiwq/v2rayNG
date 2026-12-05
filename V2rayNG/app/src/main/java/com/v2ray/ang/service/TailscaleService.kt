package com.v2ray.ang.service

import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.enums.NotificationChannelType
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.helper.NotificationHelper
import com.v2ray.ang.tailscale.ErrorCode
import com.v2ray.ang.tailscale.ExitNodeStatus
import com.v2ray.ang.tailscale.Phase
import com.v2ray.ang.tailscale.TailscaleIpc
import com.v2ray.ang.tailscale.TailscaleIpc.Command
import com.v2ray.ang.tailscale.TailscaleRuntime
import com.v2ray.ang.tailscale.TailscaleSettings
import com.v2ray.ang.tailscale.TailscaleUiState
import com.v2ray.ang.ui.mobile.TailscaleActivity
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs the userspace Tailscale node inside the `:daemon` process alongside Xray.
 * Receives commands via [TailscaleIpc] and broadcasts state/ping/log events back to the UI.
 */
class TailscaleService : Service() {
    companion object {
        private const val DESTROY_STOP_TIMEOUT_MS = 5_000L

        fun start(context: Context) {
            TailscaleIpc.sendCommand(context, Command.Start)
        }

        fun startIfEnabled(context: Context) {
            if (!TailscaleSettings.isEnabled()) return
            start(context)
        }

        fun stop(context: Context) {
            TailscaleIpc.sendCommand(context, Command.Stop)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var runtime: TailscaleRuntime
    private var startJob: Job? = null
    private val stopping = AtomicBoolean(false)

    @Volatile
    private var stickyReady = false

    @Volatile
    private var lastNotificationText: String? = null

    override fun onCreate() {
        super.onCreate()
        runtime = TailscaleRuntime(this, scope) { state ->
            TailscaleIpc.broadcastState(this, state)
            if (!stopping.get()) {
                val text = notificationTextFor(state)
                mainHandler.post {
                    if (!stopping.get()) {
                        updateNotification(text)
                    }
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Enter foreground before reading settings, launching setup coroutines, or touching native code.
        ensureForeground(lastNotificationText ?: getString(R.string.tailscale_svc_starting))

        if (intent == null) {
            if (!TailscaleSettings.isEnabled()) {
                NotificationHelper.stopForeground(this)
                stopSelfResult(startId)
                return START_NOT_STICKY
            }
            return handleStart(startId)
        }

        val cmd = TailscaleIpc.parseCommand(intent)
        if (cmd == null) {
            LogUtil.w(AppConfig.TAG, "tailscale service ignored unknown command action=${intent.action}")
            if (stickyReady && runtime.isRunning() && !stopping.get()) return START_STICKY
            if (!stopping.get() && startJob?.isActive != true) {
                NotificationHelper.stopForeground(this)
                stopSelfResult(startId)
            }
            return START_NOT_STICKY
        }

        if (cmd == Command.Start) return handleStart(startId)
        if (cmd == Command.Stop) return handleStop()

        when (
            decideNonStartCommandAction(
                isRunning = runtime.isRunning(),
                isStarting = startJob?.isActive == true,
                isStopping = stopping.get(),
            )
        ) {
            IdleCommandAction.REPLY_AND_STOP -> {
                replyWhileNotRunning(cmd)
                NotificationHelper.stopForeground(this)
                stopSelfResult(startId)
                return START_NOT_STICKY
            }

            IdleCommandAction.REPLY_ONLY -> {
                replyWhileNotRunning(cmd)
                return START_NOT_STICKY
            }

            IdleCommandAction.PROCEED -> Unit
        }

        return when (cmd) {
            Command.Start, Command.Stop -> currentStickyMode()
            Command.RequestState -> {
                TailscaleIpc.broadcastState(this, runtime.currentState())
                currentStickyMode()
            }

            Command.LoginInteractive -> {
                if (!stopping.get()) scope.launch { runtime.loginInteractive() }
                currentStickyMode()
            }

            is Command.LoginAuthKey -> {
                if (!stopping.get()) scope.launch { runtime.loginWithAuthKey(cmd.key) }
                currentStickyMode()
            }

            Command.Logout -> {
                if (!stopping.get()) scope.launch { runtime.logout() }
                currentStickyMode()
            }

            Command.SwitchAccount -> {
                if (!stopping.get()) scope.launch { runtime.switchAccount() }
                currentStickyMode()
            }

            is Command.SetExitNode -> {
                if (!stopping.get()) scope.launch { runtime.setExitNode(cmd.id) }
                currentStickyMode()
            }

            Command.ApplySettings -> {
                if (!stopping.get()) scope.launch { runtime.applySettings() }
                currentStickyMode()
            }

            is Command.Ping -> {
                val notRunning = getString(R.string.tailscale_svc_not_running)
                scope.launch {
                    val (ok, text) = if (stopping.get()) false to notRunning else runtime.ping(cmd.ip, notRunning)
                    TailscaleIpc.broadcastPing(this@TailscaleService, cmd.requestId, ok, text)
                }
                currentStickyMode()
            }

            is Command.RequestLogs -> {
                scope.launch {
                    val text = if (stopping.get()) "" else runtime.logs()
                    TailscaleIpc.broadcastLogs(this@TailscaleService, cmd.requestId, text)
                }
                currentStickyMode()
            }

            Command.ClearLogs -> {
                if (!stopping.get()) scope.launch { runtime.clearLogs() }
                currentStickyMode()
            }
        }
    }

    private fun replyWhileNotRunning(cmd: Command) {
        when (cmd) {
            is Command.Ping -> TailscaleIpc.broadcastPing(
                this,
                cmd.requestId,
                ok = false,
                text = getString(R.string.tailscale_svc_not_running),
            )

            is Command.RequestLogs -> TailscaleIpc.broadcastLogs(this, cmd.requestId, "")
            else -> Unit
        }
        TailscaleIpc.broadcastState(this, runtime.currentState())
    }

    private fun handleStart(startId: Int): Int {
        if (stickyReady && runtime.isRunning()) {
            TailscaleIpc.broadcastState(this, runtime.currentState())
            return START_STICKY
        }
        if (startJob?.isActive == true) {
            return START_NOT_STICKY
        }
        stopping.set(false)
        startJob = scope.launch {
            val started = runtime.start()
            if (!started || stopping.get()) {
                stickyReady = false
                if (!stopping.get()) {
                    // Keep the ERROR state already broadcast by runtime.start(), but ensure full cleanup.
                    runtime.stop(emitOff = false)
                    NotificationHelper.stopForeground(this@TailscaleService)
                    stopSelfResult(startId)
                }
                return@launch
            }
            stickyReady = true
            // Service is already in foreground; re-deliver START with startService to transition to START_STICKY.
            val redeliver = Intent(TailscaleIpc.ACTION_CMD)
                .setComponent(ComponentName(this@TailscaleService, TailscaleService::class.java))
                .putExtra(TailscaleIpc.EXTRA_CMD, TailscaleIpc.CMD_START)
            try {
                startService(redeliver)
            } catch (e: Exception) {
                LogUtil.w(AppConfig.TAG, "component=tailscale op=start-redeliver mode=${coreMode()}", e)
            }
        }
        return START_NOT_STICKY
    }

    private fun handleStop(): Int {
        stopping.set(true)
        stickyReady = false
        startJob?.cancel()
        startJob = null
        updateNotification(getString(R.string.tailscale_svc_stopping))
        scope.launch {
            runtime.stop(emitOff = true)
            if (stopping.get()) {
                NotificationHelper.stopForeground(this@TailscaleService)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun currentStickyMode(): Int =
        if (stickyReady && runtime.isRunning() && !stopping.get()) START_STICKY else START_NOT_STICKY

    private fun notificationTextFor(state: TailscaleUiState): String = when (state.phase) {
        Phase.RUNNING -> {
            if (state.exitNodeStatus == ExitNodeStatus.UNAVAILABLE) {
                getString(R.string.tailscale_svc_exit_unavailable)
            } else {
                val label = state.selfIpv4.ifBlank { state.selfIpv6 }.ifBlank { state.hostname }
                getString(R.string.tailscale_svc_running, label)
            }
        }

        Phase.NEEDS_LOGIN -> getString(R.string.tailscale_svc_needs_login)
        Phase.NEEDS_MACHINE_AUTH -> getString(R.string.tailscale_svc_needs_machine_auth)
        Phase.STARTING -> getString(R.string.tailscale_svc_starting)
        Phase.STOPPING -> getString(R.string.tailscale_svc_stopping)
        Phase.OFF -> getString(R.string.tailscale_svc_stopped)
        Phase.ERROR -> {
            if (state.error == ErrorCode.PORT_IN_USE) {
                getString(R.string.tailscale_svc_port_in_use)
            } else {
                getString(R.string.tailscale_svc_error, state.errorDetail.ifBlank { state.error.name })
            }
        }
    }

    private fun ensureForeground(text: String) {
        lastNotificationText = text
        NotificationHelper.startForeground(
            this,
            NotificationChannelType.TAILSCALE,
            getString(R.string.tailscale_svc_title),
            text,
            openAction(),
        )
    }

    private fun updateNotification(text: String) {
        if (text == lastNotificationText) return
        ensureForeground(text)
    }

    private fun openAction(): NotificationCompat.Action {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val intent = Intent(this, TailscaleActivity::class.java)
        val pending = PendingIntent.getActivity(this, 0, intent, flags)
        return NotificationCompat.Action(
            R.drawable.ic_tailscale_24dp,
            getString(R.string.tailscale_svc_open),
            pending,
        )
    }

    override fun onDestroy() {
        stopping.set(true)
        stickyReady = false
        mainHandler.removeCallbacksAndMessages(null)
        startJob?.cancel()
        startJob = null
        // Android invokes onDestroy on the main thread; await native shutdown on the
        // service-owned IO scope with a bounded timeout to close loopback listeners
        // cleanly before process teardown without risking an ANR.
        val stopJob = scope.launch {
            withTimeout(DESTROY_STOP_TIMEOUT_MS) {
                runtime.stop(emitOff = true)
            }
        }
        try {
            runBlocking(Dispatchers.IO) {
                withTimeout(DESTROY_STOP_TIMEOUT_MS) { stopJob.join() }
            }
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "component=tailscale op=stop mode=${coreMode()} phase=destroy-timeout", e)
        } finally {
            scope.cancel()
        }
        super.onDestroy()
    }

    private fun coreMode(): String = when {
        SettingsManager.isRootMode() -> "root"
        SettingsManager.isVpnMode() -> "vpn"
        else -> "proxy"
    }
}

internal enum class IdleCommandAction {
    PROCEED,
    REPLY_AND_STOP,
    REPLY_ONLY,
}

internal fun decideNonStartCommandAction(
    isRunning: Boolean,
    isStarting: Boolean,
    isStopping: Boolean,
): IdleCommandAction = when {
    isStopping -> IdleCommandAction.REPLY_ONLY
    isRunning || isStarting -> IdleCommandAction.PROCEED
    else -> IdleCommandAction.REPLY_AND_STOP
}
