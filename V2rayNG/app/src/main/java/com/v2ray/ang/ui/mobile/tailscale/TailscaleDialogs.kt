package com.v2ray.ang.ui.mobile.tailscale

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.v2ray.ang.R
import com.v2ray.ang.tailscale.TailscalePeerUi
import com.v2ray.ang.ui.mobile.compose.SelectListDialog

@Composable
private fun EditDialog(
    title: String,
    confirmText: String = stringResource(R.string.action_ok),
    confirmEnabled: Boolean = true,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    extraButton: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                content()
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = confirmEnabled) { Text(confirmText) }
        },
        dismissButton = {
            Row {
                extraButton?.invoke()
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
            }
        },
        containerColor = MaterialTheme.colorScheme.surface
    )
}

@Composable
private fun DialogField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    supporting: String? = null,
    isError: Boolean = false,
    singleLine: Boolean = true,
    minLines: Int = 1,
    keyboardType: KeyboardType = KeyboardType.Text,
    password: Boolean = false,
    mono: Boolean = false,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        supportingText = supporting?.let { { Text(it) } },
        isError = isError,
        singleLine = singleLine,
        minLines = minLines,
        maxLines = if (singleLine) 1 else 8,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
        textStyle = if (mono) MaterialTheme.typography.bodyMedium.copy(fontFamily = MonoFamily) else MaterialTheme.typography.bodyLarge,
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
fun HostnameDialog(initial: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var text by rememberSaveable { mutableStateOf(initial) }
    EditDialog(
        title = stringResource(R.string.tailscale_hostname),
        onConfirm = { onSave(text.trim()); onDismiss() },
        onDismiss = onDismiss,
    ) {
        DialogField(
            value = text,
            onValueChange = { text = it },
            label = stringResource(R.string.tailscale_hostname),
            supporting = stringResource(R.string.tailscale_hostname_hint),
        )
    }
}

@Composable
fun ControlUrlDialog(initial: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var text by rememberSaveable { mutableStateOf(initial) }
    val normalized = normalizeControlUrl(text)
    EditDialog(
        title = stringResource(R.string.tailscale_control_url),
        confirmEnabled = normalized != null,
        onConfirm = {
            if (normalized != null) {
                onSave(normalized)
                onDismiss()
            }
        },
        onDismiss = onDismiss,
    ) {
        DialogField(
            value = text,
            onValueChange = { text = it },
            label = stringResource(R.string.tailscale_control_url_label),
            supporting = stringResource(if (normalized == null) R.string.tailscale_control_url_invalid else R.string.tailscale_control_url_hint),
            isError = normalized == null,
            keyboardType = KeyboardType.Uri,
        )
    }
}

@Composable
fun AuthKeyDialog(isSet: Boolean, loginNow: Boolean, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    EditDialog(
        title = stringResource(R.string.tailscale_auth_key),
        confirmText = stringResource(if (loginNow) R.string.tailscale_login else R.string.action_ok),
        confirmEnabled = text.isNotBlank(),
        onConfirm = { onSave(text.trim()); onDismiss() },
        onDismiss = onDismiss,
        extraButton = if (isSet) {
            { TextButton(onClick = { onSave(""); onDismiss() }) { Text(stringResource(R.string.tailscale_clear)) } }
        } else null,
    ) {
        DialogField(
            value = text,
            onValueChange = { text = it },
            label = stringResource(R.string.tailscale_auth_key),
            supporting = stringResource(if (isSet) R.string.tailscale_auth_key_hint_replace else R.string.tailscale_auth_key_hint),
            password = true,
            keyboardType = KeyboardType.Password,
        )
    }
}

@Composable
fun DomainsDialog(initial: List<String>, onSave: (List<String>) -> Unit, onDismiss: () -> Unit) {
    var text by rememberSaveable { mutableStateOf(initial.joinToString("\n")) }
    EditDialog(
        title = stringResource(R.string.tailscale_extra_domains),
        onConfirm = { onSave(parseDomainLines(text)); onDismiss() },
        onDismiss = onDismiss,
    ) {
        Text(
            text = stringResource(R.string.tailscale_extra_domains_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        DialogField(
            value = text,
            onValueChange = { text = it },
            label = stringResource(R.string.tailscale_extra_domains),
            singleLine = false,
            minLines = 4,
            keyboardType = KeyboardType.Uri,
            mono = true,
        )
    }
}

@Composable
fun PortsDialog(socks: Int, dns: Int, onSave: (Int, Int) -> Unit, onDismiss: () -> Unit) {
    var socksText by rememberSaveable { mutableStateOf(socks.toString()) }
    var dnsText by rememberSaveable { mutableStateOf(dns.toString()) }
    val parsed = parsePorts(socksText, dnsText)
    EditDialog(
        title = stringResource(R.string.tailscale_ports),
        confirmEnabled = parsed != null,
        onConfirm = {
            if (parsed != null) {
                onSave(parsed.first, parsed.second)
                onDismiss()
            }
        },
        onDismiss = onDismiss,
    ) {
        DialogField(
            value = socksText,
            onValueChange = { socksText = it.filter(Char::isDigit) },
            label = stringResource(R.string.tailscale_port_socks),
            keyboardType = KeyboardType.Number,
            isError = parsed == null,
        )
        DialogField(
            value = dnsText,
            onValueChange = { dnsText = it.filter(Char::isDigit) },
            label = stringResource(R.string.tailscale_port_dns),
            keyboardType = KeyboardType.Number,
            isError = parsed == null,
            supporting = stringResource(R.string.tailscale_ports_hint, MIN_LOCAL_PORT, MAX_LOCAL_PORT),
        )
    }
}

@Composable
fun ExitNodeDialog(
    candidates: List<TailscalePeerUi>,
    selectedId: String,
    onSelected: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val noneLabel = stringResource(R.string.tailscale_exit_node_none)
    val offlineLabel = stringResource(R.string.tailscale_offline)
    val options = listOf<TailscalePeerUi?>(null) + candidates
    SelectListDialog(
        options = options,
        optionText = { peer ->
            when {
                peer == null -> noneLabel
                peer.online -> peerDisplayName(peer)
                else -> joinDot(peerDisplayName(peer), offlineLabel)
            }
        },
        onSelected = { peer ->
            onDismiss()
            val id = peer?.id.orEmpty()
            if (id != selectedId) onSelected(id)
        },
        onDismiss = onDismiss,
        title = stringResource(R.string.tailscale_exit_node_pick),
        selectedOption = options.firstOrNull { it?.id.orEmpty() == selectedId },
        showRadio = true,
    )
}
