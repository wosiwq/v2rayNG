package com.v2ray.ang.ui.mobile

import android.content.Intent
import android.net.VpnService
import android.os.Build
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.enums.PermissionType
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.ui.mobile.base.HelperBaseComponentActivity
import com.v2ray.ang.ui.mobile.tailscale.TailscaleActions
import com.v2ray.ang.ui.mobile.tailscale.TailscaleEvent
import com.v2ray.ang.ui.mobile.tailscale.TailscaleLogsActivity
import com.v2ray.ang.ui.mobile.tailscale.TailscaleScreen
import com.v2ray.ang.ui.mobile.tailscale.TailscaleViewModel
import com.v2ray.ang.ui.mobile.tailscale.isDaemonAlive
import com.v2ray.ang.util.Utils

class TailscaleActivity : HelperBaseComponentActivity() {
    private val viewModel: TailscaleViewModel by viewModels()

    private val requestVpnPermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (it.resultCode == RESULT_OK) startV2Ray()
        }

    override fun onStart() {
        super.onStart()
        viewModel.onVisible()
    }

    override fun onStop() {
        viewModel.onHidden()
        super.onStop()
    }

    @Composable
    override fun ScreenContent() {
        val state by viewModel.state.collectAsStateWithLifecycle()
        LaunchedEffect(Unit) {
            viewModel.events.collect { event ->
                when (event) {
                    is TailscaleEvent.OpenUrl -> Utils.openUri(this@TailscaleActivity, event.url)
                }
            }
        }
        TailscaleScreen(
            state = state,
            actions = TailscaleActions(
                onBack = { finish() },
                onToggle = viewModel::setEnabled,
                onRefresh = viewModel::refresh,
                onLogin = viewModel::loginInteractive,
                onLoginAuthKey = viewModel::loginWithAuthKey,
                onLogout = viewModel::logout,
                onSwitchAccount = viewModel::switchAccount,
                onSetExitNode = viewModel::setExitNode,
                onPing = viewModel::ping,
                onClearPing = viewModel::clearPing,
                onAcceptRoutes = viewModel::setAcceptRoutes,
                onHostname = viewModel::setHostname,
                onControlUrl = viewModel::setControlUrl,
                onAuthKey = viewModel::setAuthKey,
                onExtraDomains = viewModel::setExtraDomains,
                onPorts = viewModel::setPorts,
                onOpenLogs = {
                    startActivity(
                        Intent(this, TailscaleLogsActivity::class.java)
                            .putExtra(TailscaleLogsActivity.EXTRA_DAEMON_ALIVE, isDaemonAlive(viewModel.state.value.daemon))
                    )
                },
                onStartV2ray = ::requestServiceStart,
                onOpenUrl = { Utils.openUri(this, it) },
            )
        )
    }

    // Same start flow as MainActivity: VPN consent first in VPN mode, then LauncherManager.
    private fun requestServiceStart() {
        if (!SettingsManager.isVpnMode()) {
            startV2Ray()
            return
        }
        val intent = VpnService.prepare(this)
        if (intent == null) startV2Ray() else requestVpnPermission.launch(intent)
    }

    private fun startV2Ray() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
            checkAndRequestPermission(PermissionType.ACCESS_LOCAL_NETWORK) {}
        }
        LauncherManager.startServiceFromToggle(this)
    }
}
