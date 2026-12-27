package org.eventt.features.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.eventt.core.database.NetProxy
import org.eventt.core.database.ProxyConfig
import org.eventt.core.database.ProxySettings
import org.eventt.core.database.ProxyType
import org.eventt.settings.generated.resources.*
import org.eventt.ui.common.AXIS_COLOR
import org.eventt.ui.common.Segment
import org.eventt.ui.common.StatusLine
import org.eventt.ui.theme.positiveColor
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun ProxyCard() {
    val scope = rememberCoroutineScope()
    val initial = remember { ProxySettings.get() }

    var enabled by remember { mutableStateOf(initial.enabled) }
    var type by remember { mutableStateOf(initial.type) }
    var host by remember { mutableStateOf(initial.host) }
    var portText by remember {
        mutableStateOf(
            initial.port
                .takeIf { it > 0 }
                ?.toString()
                .orEmpty(),
        )
    }
    var username by remember { mutableStateOf(initial.username) }
    var password by remember { mutableStateOf(initial.password) }

    val config =
        ProxyConfig(
            enabled = enabled,
            type = type,
            host = host.trim(),
            port = portText.toIntOrNull() ?: 0,
            username = username,
            password = password,
        )

    // Text fields apply on a debounce: reconnecting the P2P websockets on every keystroke would be
    // churn. An unusable config (blank host, bad port) is left unapplied while it's being edited.
    LaunchedEffect(config) {
        if (!config.enabled || config.isUsable) {
            delay(500)
            NetProxy.apply(config)
        }
    }

    Section(stringResource(Res.string.proxy_title), stringResource(Res.string.proxy_desc)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Checkbox(
                checked = enabled,
                onCheckedChange = { checked ->
                    enabled = checked
                    scope.launch(Dispatchers.IO) { ProxySettings.setEnabled(checked) }
                    val updated = config.copy(enabled = checked)
                    if (updated.isUsable || !checked) NetProxy.apply(updated)
                },
            )
            Text(stringResource(Res.string.proxy_enabled), style = MaterialTheme.typography.bodySmall)
        }
        if (enabled) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Segment(stringResource(Res.string.proxy_type_http), type == ProxyType.HTTP) {
                    type = ProxyType.HTTP
                    scope.launch(Dispatchers.IO) { ProxySettings.setType(ProxyType.HTTP) }
                    val updated = config.copy(type = ProxyType.HTTP)
                    if (updated.isUsable) NetProxy.apply(updated)
                }
                Segment(stringResource(Res.string.proxy_type_socks5), type == ProxyType.SOCKS5) {
                    type = ProxyType.SOCKS5
                    scope.launch(Dispatchers.IO) { ProxySettings.setType(ProxyType.SOCKS5) }
                    val updated = config.copy(type = ProxyType.SOCKS5)
                    if (updated.isUsable) NetProxy.apply(updated)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = host,
                    onValueChange = { v ->
                        host = v
                        scope.launch(Dispatchers.IO) { ProxySettings.setHost(v.trim()) }
                    },
                    label = { Text(stringResource(Res.string.proxy_host), style = MaterialTheme.typography.labelSmall) },
                    singleLine = true,
                    modifier = Modifier.width(240.dp),
                    textStyle = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = portText,
                    onValueChange = { v ->
                        val filtered = v.filter { it.isDigit() }.take(5)
                        portText = filtered
                        filtered.toIntOrNull()?.takeIf { it in 1..65535 }?.let { port ->
                            scope.launch(Dispatchers.IO) { ProxySettings.setPort(port) }
                        }
                    },
                    label = { Text(stringResource(Res.string.proxy_port), style = MaterialTheme.typography.labelSmall) },
                    singleLine = true,
                    modifier = Modifier.width(120.dp),
                    textStyle = MaterialTheme.typography.bodyMedium,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = username,
                    onValueChange = { v ->
                        username = v
                        scope.launch(Dispatchers.IO) { ProxySettings.setUsername(v) }
                    },
                    label = { Text(stringResource(Res.string.proxy_username), style = MaterialTheme.typography.labelSmall) },
                    singleLine = true,
                    modifier = Modifier.width(200.dp),
                    textStyle = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { v ->
                        password = v
                        scope.launch(Dispatchers.IO) { ProxySettings.setPassword(v) }
                    },
                    label = { Text(stringResource(Res.string.proxy_password), style = MaterialTheme.typography.labelSmall) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.width(200.dp),
                    textStyle = MaterialTheme.typography.bodyMedium,
                )
            }
            StatusLine(stringResource(Res.string.proxy_applied), positiveColor)
            Text(
                stringResource(Res.string.proxy_auth_note),
                style = MaterialTheme.typography.bodySmall,
                color = AXIS_COLOR,
            )
        }
    }
}
