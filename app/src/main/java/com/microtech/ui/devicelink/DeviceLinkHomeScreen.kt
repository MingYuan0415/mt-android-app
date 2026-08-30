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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.TaskAlt
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.microtech.link.v1.OperationCompleteResult
import com.microtech.link.v1.OperationPhase
import com.microtech.link.v1.ScanCompleteResult
import com.microtech.link.v1.V1OperationRecord
import com.microtech.link.v1.V1PairingPhase
import com.microtech.link.v1.V1PairingFailureReason
import com.microtech.link.v1.V1PairingState
import com.microtech.link.v1.V1ScanNetwork
import com.microtech.link.v1.V1WifiStatus
import com.microtech.link.v1.WifiFailure
import com.microtech.link.v1.WifiSecurity

@Composable
fun DeviceLinkHomeScreen(
    state: DeviceLinkUiState,
    hostState: DeviceLinkHostState,
    onOpenHostSettings: () -> Unit,
    onOpenBondSettings: () -> Unit,
    onOpenPairingSettings: () -> Unit = {},
    onConnect: () -> Unit,
    onSelectDevice: (String) -> Unit,
    onRefresh: () -> Unit,
    onStartScan: () -> Unit,
    onConnectWifi: () -> Unit,
    onDisconnectWifi: () -> Unit,
    onForget: () -> Unit,
    onGetOperation: () -> Unit,
    onAckOperation: (Long) -> Unit,
    onSetCredentials: (String, String, WifiSecurity) -> Unit,
    onClearError: () -> Unit,
) {
    var ssid by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var security by rememberSaveable { mutableStateOf(WifiSecurity.PERSONAL) }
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
                    Text("v1 fixed binary", style = MaterialTheme.typography.labelMedium)
                }
                ConnectionDot(connected = state.connected, ready = hostReady)
            }
            HorizontalDivider()

            if (!hostReady) {
                OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Bluetooth unavailable", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Grant Bluetooth permission and enable the adapter to find a v1 device.",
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
                Text(if (state.connected) "Reconnect / refresh" else "Find v1 device")
            }
            TextButton(
                onClick = onOpenBondSettings,
                enabled = !state.busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Replace paired device")
            }
            if (state.bondReplacementInProgress) {
                Text(
                    "Complete bond removal in Bluetooth settings, then tap Find v1 device.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (state.busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

            if (state.devices.size > 1 ||
                (state.devices.isNotEmpty() && state.selectedDeviceAddress == null)
            ) {
                DeviceCandidateList(
                    candidates = state.devices,
                    selectedAddress = state.selectedDeviceAddress,
                    busy = state.busy,
                    onSelect = onSelectDevice,
                )
            }

            state.pairing.takeIf { it.phase != V1PairingPhase.IDLE }?.let { pairing ->
                PairingPanel(pairing, onOpenPairingSettings, onOpenBondSettings)
            }

            state.info?.let { info ->
                OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text("Device info", style = MaterialTheme.typography.titleMedium)
                        Text("Protocol ${info.protocolMajor}.${info.protocolMinor}")
                        Text(
                            "Firmware ${info.firmwareMajor}.${info.firmwareMinor}.${info.firmwarePatch}",
                        )
                        Text(
                            if (info.pairingWindowOpen) "Pairing window open" else "Pairing window closed",
                        )
                        Text("Required MTU ${info.requiredAttMtu}")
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

            OperationPanel(
                operation = state.operation,
                pendingOperationId = state.pendingOperationId,
                lastScan = state.lastScan,
                lastOperation = state.lastOperation,
                busy = state.busy,
                onGetOperation = onGetOperation,
                onAckOperation = onAckOperation,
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
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                        modifier = Modifier.fillMaxWidth().testTag("wifi-ssid"),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = security == WifiSecurity.OPEN,
                            onClick = {
                                security = WifiSecurity.OPEN
                                password = ""
                            },
                            enabled = !state.busy,
                            label = { Text("OPEN") },
                        )
                        FilterChip(
                            selected = security == WifiSecurity.PERSONAL,
                            onClick = { security = WifiSecurity.PERSONAL },
                            enabled = !state.busy,
                            label = { Text("PERSONAL") },
                        )
                    }
                    if (security == WifiSecurity.PERSONAL) {
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it },
                            label = { Text("Password (8..63 printable ASCII)") },
                            singleLine = true,
                            enabled = !state.busy,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(
                                autoCorrectEnabled = false,
                                keyboardType = KeyboardType.Password,
                            ),
                            modifier = Modifier.fillMaxWidth().testTag("wifi-password"),
                        )
                    }
                    Button(
                        onClick = {
                            onSetCredentials(ssid, password, security)
                            password = ""
                        },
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
private fun DeviceCandidateList(
    candidates: List<com.microtech.link.v1.V1DeviceCandidate>,
    selectedAddress: String?,
    busy: Boolean,
    onSelect: (String) -> Unit,
) {
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Available devices", style = MaterialTheme.typography.titleMedium)
            candidates.forEach { candidate ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(candidate.name ?: "Device Link v1")
                        Text(
                            "${candidate.address}  ${candidate.rssiDbm} dBm" +
                                if (candidate.bonded) "  Bonded" else "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(
                        onClick = { onSelect(candidate.address) },
                        enabled = !busy && candidate.address != selectedAddress,
                    ) {
                        Text(if (candidate.address == selectedAddress) "Selected" else "Connect")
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
private fun PairingPanel(
    pairing: V1PairingState,
    onOpenPairingSettings: () -> Unit,
    onOpenBondSettings: () -> Unit,
) {
    val phase = pairing.phase
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text("LE Secure Connections", style = MaterialTheme.typography.titleMedium)
            Text(phase.name.replace('_', ' '))
            Text(
                when (phase) {
                    V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION ->
                        "Android may show the pairing request only in the notification shade. Confirm the matching number there, then confirm the same number on the device."
                    V1PairingPhase.AUTHENTICATED -> "Secure pairing completed."
                    V1PairingPhase.FAILED -> pairing.error ?: "Pairing failed."
                    V1PairingPhase.OPENING_WINDOW -> "Open the device pairing window."
                    V1PairingPhase.IDLE -> ""
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val needsBondReplacement = pairing.failureReason == V1PairingFailureReason.STALE_BOND
            if (phase == V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION ||
                needsBondReplacement || pairing.failureReason == V1PairingFailureReason.BOND_START_FAILED
            ) {
                OutlinedButton(
                    onClick = if (needsBondReplacement) onOpenBondSettings else onOpenPairingSettings,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Rounded.Bluetooth, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Open Bluetooth settings")
                }
            }
        }
    }
}

@Composable
private fun WifiStatusPanel(
    status: V1WifiStatus?,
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
                if (status.failure != WifiFailure.NONE) {
                    Text("Failure: ${status.failure}")
                }
                Text("Profile SSID: ${status.profileSsid.decodeToString().ifEmpty { "-" }}")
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

@Composable
private fun OperationPanel(
    operation: V1OperationRecord?,
    pendingOperationId: Long?,
    lastScan: ScanCompleteResult?,
    lastOperation: OperationCompleteResult?,
    busy: Boolean,
    onGetOperation: () -> Unit,
    onAckOperation: (Long) -> Unit,
) {
    if (operation == null && pendingOperationId == null && lastScan == null && lastOperation == null) {
        return
    }
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.TaskAlt, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Operation", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onGetOperation, enabled = !busy) {
                    Text("Query")
                }
            }
            if (pendingOperationId != null) {
                Text(
                    "Operation accepted (id $pendingOperationId), waiting for completion",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            operation?.let { record ->
                Text("Operation: ${record.operation.name}")
                Text("Phase: ${record.phase.name}")
                if (record.phase == OperationPhase.FAILED) {
                    Text("Failure: ${record.failure}")
                }
                if (record.operation == com.microtech.link.v1.Operation.SCAN && record.phase == OperationPhase.SUCCEEDED) {
                    ScanNetworkList(record.networks)
                }
                if (record.phase == OperationPhase.SUCCEEDED || record.phase == OperationPhase.FAILED) {
                    OutlinedButton(
                        onClick = { onAckOperation(record.operationId) },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Acknowledge operation (id ${record.operationId})")
                    }
                }
            }
            lastScan?.let { scan ->
                Text("Scan ${if (scan.failure == WifiFailure.NONE) "completed" else "failed: ${scan.failure}"}")
                ScanNetworkList(scan.networks)
            }
            lastOperation?.let { complete ->
                Text(
                    "${complete.operation.name} " +
                        if (complete.failure == WifiFailure.NONE) "succeeded" else "failed: ${complete.failure}",
                )
            }
        }
    }
}

@Composable
private fun ScanNetworkList(networks: List<V1ScanNetwork>) {
    if (networks.isEmpty()) {
        Text("No networks found", color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    networks.forEach { network ->
        Text(
            "${network.ssid.decodeToString()}  ${network.security}  ${network.rssiDbm} dBm",
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}
