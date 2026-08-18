package com.microtech.ui.devicelink

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.microtech.link.v3.V3PairingPhase
import com.microtech.link.v3.V3WifiStatus

@Composable
fun DeviceLinkHomeScreen(
    state: DeviceLinkUiState,
    hostState: DeviceLinkHostState,
    onOpenHostSettings: () -> Unit,
    onConnect: () -> Unit,
    onRefresh: () -> Unit,
    onStartScan: () -> Unit,
    onConnectWifi: () -> Unit,
    onDisconnectWifi: () -> Unit,
    onForget: () -> Unit,
    onSetAutoConnect: (Boolean) -> Unit,
    onSetCredentials: (String, String, Boolean) -> Unit,
    onAcknowledgePasskey: () -> Unit,
    onClearError: () -> Unit,
) {
    var ssid by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var autoConnect by rememberSaveable { mutableStateOf(false) }
    val hostReady = hostState.bluetoothPermissionGranted && hostState.bluetoothEnabled

    Scaffold { insets ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(insets)
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Bluetooth, contentDescription = null)
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text("DEVICE LINK", style = MaterialTheme.typography.titleLarge)
                    Text("v3 fixed binary", style = MaterialTheme.typography.labelMedium)
                }
                ConnectionDot(connected = state.connected, ready = hostReady)
            }
            HorizontalDivider()

            if (!hostReady) {
                OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Bluetooth unavailable", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Grant Bluetooth permission and enable the adapter to find a v3 device.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedButton(onClick = onOpenHostSettings) {
                            Text("Open system settings")
                        }
                    }
                }
            }

            Button(
                onClick = onConnect,
                enabled = hostReady && !state.busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Rounded.Bluetooth, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(if (state.connected) "Reconnect / refresh" else "Find v3 device")
            }
            if (state.busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

            state.pairing.takeIf { it.phase != V3PairingPhase.IDLE }?.let { pairing ->
                PairingPanel(pairing.phase, pairing.passkey, onAcknowledgePasskey)
            }

            state.info?.let { info ->
                OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text("Device info", style = MaterialTheme.typography.titleMedium)
                        Text("Protocol ${info.protocolMajor}.${info.protocolMinor}")
                        Text("Firmware ${info.firmwareVersion}")
                        Text(if (info.pairingWindowOpen) "Pairing window open" else "Pairing window closed")
                    }
                }
            }

            WifiStatusPanel(
                status = state.wifi,
                busy = state.busy,
                onRefresh = onRefresh,
                onStartScan = onStartScan,
                onConnect = onConnectWifi,
                onDisconnect = onDisconnectWifi,
                onForget = onForget,
            )

            OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Router, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Wi-Fi credentials", style = MaterialTheme.typography.titleMedium)
                    }
                    OutlinedTextField(
                        value = ssid,
                        onValueChange = { ssid = it },
                        label = { Text("SSID") },
                        singleLine = true,
                        enabled = !state.busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("Password") },
                        singleLine = true,
                        enabled = !state.busy,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(
                            checked = autoConnect,
                            onCheckedChange = {
                                autoConnect = it
                                if (state.connected) onSetAutoConnect(it)
                            },
                            enabled = !state.busy,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Auto-connect")
                    }
                    Button(
                        onClick = { onSetCredentials(ssid, password, autoConnect) },
                        enabled = hostReady && state.connected && !state.busy && ssid.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Rounded.Cloud, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Save credentials")
                    }
                }
            }

            state.error?.let { error ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.Top) {
                        Icon(Icons.Rounded.ErrorOutline, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(error, color = MaterialTheme.colorScheme.onErrorContainer)
                            TextButton(onClick = onClearError) { Text("Dismiss") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectionDot(connected: Boolean, ready: Boolean) {
    val color = when {
        connected -> MaterialTheme.colorScheme.primary
        ready -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.error
    }
    Icon(
        imageVector = if (connected) Icons.Rounded.CheckCircle else Icons.Rounded.Bluetooth,
        contentDescription = null,
        tint = color,
    )
}

@Composable
private fun PairingPanel(phase: V3PairingPhase, passkey: Int?, onAcknowledge: () -> Unit) {
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text("LE Secure Connections", style = MaterialTheme.typography.titleMedium)
            Text(phase.name.replace('_', ' '))
            if (passkey != null) {
                Text("Passkey ${passkey.toString().padStart(6, '0')}", style = MaterialTheme.typography.headlineSmall)
                OutlinedButton(onClick = onAcknowledge) { Text("Passkey confirmed") }
            }
        }
    }
}

@Composable
private fun WifiStatusPanel(
    status: V3WifiStatus?,
    busy: Boolean,
    onRefresh: () -> Unit,
    onStartScan: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onForget: () -> Unit,
) {
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Wifi, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Wi-Fi status", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onRefresh, enabled = !busy) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Refresh")
                }
            }
            if (status == null) {
                Text("No status received", color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Text("State: ${status.state}")
                Text("SSID: ${status.ssid.decodeToString().ifEmpty { "-" }}")
                Text("IPv4: ${if (status.hasIpv4) "yes" else "no"}")
                Text("Revision: ${status.revision}")
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = onStartScan,
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                        ) { Text("Scan") }
                        OutlinedButton(
                            onClick = onConnect,
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                        ) { Text("Connect") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = onDisconnect,
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                        ) { Text("Disconnect") }
                        OutlinedButton(
                            onClick = onForget,
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                        ) { Text("Forget") }
                    }
                }
            }
        }
    }
}
