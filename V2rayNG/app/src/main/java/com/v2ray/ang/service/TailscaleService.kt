package com.v2ray.ang.service

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.enums.NotificationChannelType
import com.v2ray.ang.helper.NotificationHelper
import com.v2ray.ang.tailscale.TailscaleManager
import com.v2ray.ang.tailscale.TailscaleSettings
import com.v2ray.ang.tailscale.TailscaleStatus
import com.v2ray.ang.ui.mobile.TailscaleActivity
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Keeps the userspace Tailscale node alive while it is enabled, independent of
 * whether the proxy VPN is running. The node lives in the app process and only
 * opens loopback listeners, so it never competes for Android's single VpnService.
 */
class TailscaleService : Service() {
    companion object {
        const val ACTION_START = "com.v2ray.ang.action.tailscale.START"
        const val ACTION_STOP = "com.v2ray.ang.action.tailscale.STOP"

        fun start(context: Context) {
            val intent = Intent(context, TailscaleService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun startIfEnabled(context: Context) {
            if (!TailscaleSettings.isEnabled()) return
            try {
                start(context)
            } catch (e: Exception) {
                LogUtil.w(AppConfig.TAG, "tailscale start service-dispatch failed", e)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, TailscaleService::class.java).setAction(ACTION_STOP)
            try {
                context.startService(intent)
            } catch (e: Exception) {
                LogUtil.w(AppConfig.TAG, "tailscale stop service-dispatch failed", e)
                context.stopService(Intent(context, TailscaleService::class.java))
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var workJob: Job? = null
    private var lastNotificationText: String? = null
    @Volatile
    private var stickyReady = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val starting = getString(R.string.tailscale_starting)
        NotificationHelper.startForeground(
            this,
            NotificationChannelType.TAILSCALE,
            getString(R.string.tailscale_title),
            starting,
            openAction()
        )
        lastNotificationText = starting

        if (intent?.action == ACTION_STOP) {
            stickyReady = false
            workJob?.cancel()
            scope.launch {
                TailscaleManager.stop()
                NotificationHelper.stopForeground(this@TailscaleService)
                stopSelfResult(startId)
            }
            return START_NOT_STICKY
        }

        if (workJob?.isActive != true) {
            workJob = scope.launch { runBridgeLoop(startId) }
        }
        // The first command is non-sticky until setup has completed. A second
        // explicit command is sent after readiness so Android only restarts a
        // service that owns its native node and loopback listeners.
        return if (stickyReady && TailscaleManager.isStarted()) START_STICKY else START_NOT_STICKY
    }

    private suspend fun runBridgeLoop(startId: Int) {
        val started = TailscaleManager.start(this)
        if (!started) {
            stickyReady = false
            updateNotification(
                getString(
                    R.string.tailscale_service_error,
                    TailscaleManager.lastError ?: getString(R.string.tailscale_unknown_error)
                )
            )
            LogUtil.e(AppConfig.TAG, "tailscale start service-bridge failed", RuntimeException(TailscaleManager.lastError ?: "unknown error"))
            TailscaleManager.stop()
            NotificationHelper.stopForeground(this@TailscaleService)
            stopSelfResult(startId)
            return
        }
        stickyReady = true
        updateForStatus(TailscaleManager.refreshStatus(this))
        // Return START_STICKY on the next command, after setup and resources are ready.
        try {
            startService(Intent(this, TailscaleService::class.java).setAction(ACTION_START))
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "tailscale start sticky-dispatch failed", e)
        }
        while (scope.isActive) {
            delay(5000)
            updateForStatus(TailscaleManager.refreshStatus(this))
        }
    }

    private fun updateForStatus(status: TailscaleStatus?) {
        val text = when {
            status == null -> getString(R.string.tailscale_starting)
            status.isRunning -> {
                val ip = status.tailscaleIps.firstOrNull().orEmpty()
                if (ip.isNotBlank()) getString(R.string.tailscale_service_running, ip)
                else getString(R.string.tailscale_service_running, status.hostName)
            }
            status.needsLogin -> getString(R.string.tailscale_service_needs_login)
            status.authUrl.isNotBlank() -> getString(R.string.tailscale_service_needs_login)
            else -> getString(R.string.tailscale_service_stopped)
        }
        updateNotification(text)
    }

    private fun updateNotification(text: String) {
        if (text == lastNotificationText) return
        lastNotificationText = text
        NotificationHelper.startForeground(
            this,
            NotificationChannelType.TAILSCALE,
            getString(R.string.tailscale_title),
            text,
            openAction()
        )
    }

    private fun openAction(): NotificationCompat.Action {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val intent = Intent(this, TailscaleActivity::class.java)
        val pending = PendingIntent.getActivity(this, 0, intent, flags)
        return NotificationCompat.Action(
            R.drawable.ic_tailscale_24dp,
            getString(R.string.tailscale_open),
            pending
        )
    }

    override fun onDestroy() {
        workJob?.cancel()
        stickyReady = false
        // Android invokes onDestroy on the main thread. Run native shutdown in
        // this service-owned IO scope and wait at most five seconds to preserve
        // teardown ordering without allowing a leaked node to block destruction.
        val stopJob = scope.launch {
            withTimeout(5_000L) { TailscaleManager.stop() }
        }
        try {
            runBlocking(Dispatchers.IO) {
                withTimeout(5_000L) { stopJob.join() }
            }
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "tailscale stop destroy-timeout", e)
        } finally {
            scope.cancel()
        }
        super.onDestroy()
    }
}
