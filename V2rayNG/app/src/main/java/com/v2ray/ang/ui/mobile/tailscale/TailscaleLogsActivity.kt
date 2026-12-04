package com.v2ray.ang.ui.mobile.tailscale

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Intent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.R
import com.v2ray.ang.extension.toast
import com.v2ray.ang.tailscale.TailscaleIpc
import com.v2ray.ang.tailscale.TailscaleIpc.Command
import com.v2ray.ang.tailscale.TailscaleSettings
import com.v2ray.ang.ui.mobile.base.BaseComponentActivity
import com.v2ray.ang.ui.mobile.compose.AppTopBar
import com.v2ray.ang.ui.mobile.compose.verticalScrollbar
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

data class TailscaleLogsState(
    val loading: Boolean = true,
    /** False when TailscaleService did not answer: it is disabled or not running. */
    val available: Boolean = true,
    val text: String = "",
    val lines: List<LogLine> = emptyList(),
)

class TailscaleLogsViewModel(application: Application) : AndroidViewModel(application) {
    private val _state = MutableStateFlow(TailscaleLogsState())
    val state: StateFlow<TailscaleLogsState> = _state.asStateFlow()

    private var receiver: BroadcastReceiver? = null
    private var requestId: String? = null
    private var timeoutJob: Job? = null

    fun onVisible(daemonAlive: Boolean) {
        if (!daemonAlive) {
            _state.update { it.copy(loading = false, available = it.text.isNotEmpty()) }
            return
        }
        if (receiver == null) {
            receiver = TailscaleIpc.registerEventReceiver(
                getApplication(),
                onState = {},
                onPing = { _, _, _ -> },
                onLogs = ::onLogs,
            )
        }
        request()
    }

    fun onHidden() {
        timeoutJob?.cancel()
        receiver?.let { TailscaleIpc.unregisterEventReceiver(getApplication(), it) }
        receiver = null
    }

    override fun onCleared() {
        onHidden()
    }

    private fun request() {
        val id = UUID.randomUUID().toString()
        requestId = id
        _state.update { it.copy(loading = true) }
        viewModelScope.launch {
            val enabled = withContext(Dispatchers.IO) { TailscaleSettings.isEnabled() }
            if (!enabled) {
                _state.update { it.copy(loading = false, available = false) }
                return@launch
            }
            TailscaleIpc.sendCommand(getApplication(), Command.RequestLogs(id))
            timeoutJob?.cancel()
            timeoutJob = launch {
                delay(TailscaleViewModel.DAEMON_REPLY_TIMEOUT_MS)
                if (requestId == id) _state.update { it.copy(loading = false, available = it.text.isNotEmpty()) }
            }
        }
    }

    private fun onLogs(id: String, text: String) {
        if (id != requestId) return
        timeoutJob?.cancel()
        viewModelScope.launch {
            val lines = withContext(Dispatchers.Default) { parseLogs(text) }
            _state.update { TailscaleLogsState(loading = false, available = true, text = text, lines = lines) }
        }
    }
}

class TailscaleLogsActivity : BaseComponentActivity() {
    private val viewModel: TailscaleLogsViewModel by viewModels()

    override fun onStart() {
        super.onStart()
        viewModel.onVisible(intent.getBooleanExtra(EXTRA_DAEMON_ALIVE, false))
    }

    override fun onStop() {
        viewModel.onHidden()
        super.onStop()
    }

    @Composable
    override fun ScreenContent() {
        val state by viewModel.state.collectAsStateWithLifecycle()
        TailscaleLogsScreen(
            state = state,
            onBack = { finish() },
            onCopy = {
                Utils.setClipboard(this, state.text)
                toast(R.string.tailscale_copied)
            },
            onShare = { share(state.text) },
        )
    }

    private fun share(text: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, getString(R.string.tailscale_logs_title))
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(intent, getString(R.string.tailscale_share)))
    }

    companion object {
        /** TailscaleService only answers while it runs, and commands must not start it. */
        const val EXTRA_DAEMON_ALIVE = "daemonAlive"
    }
}

@Composable
fun TailscaleLogsScreen(
    state: TailscaleLogsState,
    onBack: () -> Unit,
    onCopy: () -> Unit,
    onShare: () -> Unit,
) {
    var warningsOnly by rememberSaveable { mutableStateOf(false) }
    val shown = remember(state.lines, warningsOnly) { filterLogs(state.lines, warningsOnly) }
    val listState = rememberLazyListState()
    LaunchedEffect(shown.size) {
        if (shown.isNotEmpty()) listState.scrollToItem(shown.lastIndex)
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            AppTopBar(
                title = stringResource(R.string.tailscale_logs_title),
                onBackClick = onBack,
                isLoading = state.loading,
                actions = {
                    IconButton(onClick = onCopy, enabled = state.text.isNotEmpty()) {
                        Icon(painterResource(R.drawable.ic_copy), contentDescription = stringResource(R.string.tailscale_copy_all))
                    }
                    IconButton(onClick = onShare, enabled = state.text.isNotEmpty()) {
                        Icon(painterResource(R.drawable.ic_share_24dp), contentDescription = stringResource(R.string.tailscale_share))
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .navigationBarsPadding()
        ) {
            Row(
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = !warningsOnly,
                    onClick = { warningsOnly = false },
                    label = { Text(stringResource(R.string.tailscale_logs_filter_all)) }
                )
                FilterChip(
                    selected = warningsOnly,
                    onClick = { warningsOnly = true },
                    label = { Text(stringResource(R.string.tailscale_logs_filter_warnings)) }
                )
            }
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
            ) {
                if (shown.isEmpty()) {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                        if (!state.loading) {
                            Text(
                                text = stringResource(if (state.available) R.string.tailscale_logs_empty else R.string.tailscale_logs_unavailable),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(24.dp)
                            )
                        }
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScrollbar(listState),
                        contentPadding = PaddingValues(12.dp)
                    ) {
                        items(shown) { line -> LogLineRow(line) }
                    }
                }
            }
            Text(
                text = stringResource(R.string.tailscale_logs_footer, TailscaleIpc.LOGS_MAX_LINES),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp)
            )
        }
    }
}

@Composable
private fun LogLineRow(line: LogLine) {
    val color = when (line.level) {
        LogLevel.INFO -> MaterialTheme.colorScheme.onSurfaceVariant
        LogLevel.WARN -> tailscaleWarningColor()
        LogLevel.ERROR -> MaterialTheme.colorScheme.error
    }
    val style = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFamily, fontSize = 12.sp, lineHeight = 17.sp)
    Row(
        modifier = Modifier.padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (line.time.isNotEmpty()) {
            Text(text = line.time, style = style, color = MaterialTheme.colorScheme.outline)
        }
        Text(
            text = when (line.level) {
                LogLevel.INFO -> stringResource(R.string.tailscale_log_level_info)
                LogLevel.WARN -> stringResource(R.string.tailscale_log_level_warn)
                LogLevel.ERROR -> stringResource(R.string.tailscale_log_level_error)
            },
            style = style,
            fontWeight = FontWeight.Medium,
            color = color
        )
        Text(text = line.message, style = style, color = color, modifier = Modifier.weight(1f))
    }
}
