package com.microtech.ui.provisioning

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Autorenew
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.microtech.R
import com.microtech.provisioning.ConnectionStage
import com.microtech.provisioning.StressFailureCode
import com.microtech.provisioning.StressSessionPhase

@Composable
fun ConnectingScreen(
    state: ProvisioningUiState,
    onRetry: () -> Unit,
    onRescan: () -> Unit,
    onBack: () -> Unit,
) {
    Scaffold(
        topBar = {
            MicroTechTopBar(
                stringResource(
                    if (state.stressMode) R.string.stress_connecting_title else R.string.connecting_title,
                ),
                onBack = onBack,
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .navigationBarsPadding()
                .padding(horizontal = 20.dp),
        ) {
            Spacer(Modifier.height(12.dp))
            Text(
                stringResource(R.string.connecting_device, state.deviceName ?: "MicroTech"),
                style = MaterialTheme.typography.headlineSmall,
            )
            if (state.reconnectAttempt > 0) {
                Spacer(Modifier.height(6.dp))
                Text(
                    stringResource(R.string.reconnect_attempt, state.reconnectAttempt),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
            Spacer(Modifier.height(24.dp))
            if (state.error == null) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(22.dp))
            }
            ConnectionSteps(state.connectionStage)
            Spacer(Modifier.height(24.dp))
            state.error?.let {
                ErrorPanel(
                    error = it,
                    primaryLabel = stringResource(R.string.retry),
                    onPrimary = onRetry,
                    secondaryLabel = stringResource(R.string.rescan),
                    onSecondary = onRescan,
                )
            }
        }
    }
}

@Composable
fun StressSessionScreen(
    state: ProvisioningUiState,
    onContinue: () -> Unit,
    onCleanup: () -> Unit,
    onAbort: () -> Unit,
    onReturnToScanner: () -> Unit,
) {
    val stress = state.stress ?: return
    val terminal = stress.phase == StressSessionPhase.COMPLETED ||
        stress.phase == StressSessionPhase.FAILED ||
        stress.phase == StressSessionPhase.ABORTED
    Scaffold(
        topBar = {
            MicroTechTopBar(
                stringResource(R.string.stress_title),
                onBack = if (terminal) onReturnToScanner else onAbort,
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .navigationBarsPadding(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                start = 20.dp,
                end = 20.dp,
                top = 12.dp,
                bottom = 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                Surface(
                    color = when (stress.phase) {
                        StressSessionPhase.RUNNING,
                        StressSessionPhase.COMPLETED,
                        -> MaterialTheme.colorScheme.primaryContainer
                        StressSessionPhase.CONNECTING,
                        StressSessionPhase.WAITING_CLEANUP,
                        -> MaterialTheme.colorScheme.tertiaryContainer
                        else -> MaterialTheme.colorScheme.errorContainer
                    },
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            when (stress.phase) {
                                StressSessionPhase.RUNNING -> Icons.Rounded.Speed
                                StressSessionPhase.COMPLETED -> Icons.Rounded.CheckCircle
                                StressSessionPhase.WAITING_CLEANUP -> Icons.Rounded.Autorenew
                                else -> Icons.Rounded.LinkOff
                            },
                            contentDescription = null,
                        )
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(
                                stringResource(stress.phase.labelRes()),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                stringResource(
                                    if (stress.hadFailure) R.string.stress_result_has_failure
                                    else R.string.stress_result_clean,
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            }

            state.session?.let { session ->
                item {
                    Text(session.deviceName, style = MaterialTheme.typography.titleLarge)
                    Text(
                        stringResource(
                            R.string.stress_device_summary,
                            session.deviceId,
                            session.firmwareVersion,
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }

            item {
                Text(stringResource(R.string.stress_metrics), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                MetricRow(stringResource(R.string.stress_elapsed), formatDuration(stress.elapsedMs))
                MetricRow(
                    stringResource(R.string.stress_successful_requests),
                    stress.successfulRequests.toString(),
                )
                MetricRow(
                    stringResource(R.string.stress_last_latency),
                    formatLatency(stress.lastLatencyMs),
                )
                MetricRow(
                    stringResource(R.string.stress_average_latency),
                    formatLatency(stress.averageLatencyMs),
                )
                MetricRow(
                    stringResource(R.string.stress_maximum_latency),
                    formatLatency(stress.maximumLatencyMs),
                )
                MetricRow(
                    stringResource(R.string.stress_last_success_age),
                    formatDuration(stress.lastSuccessAgeMs),
                )
                MetricRow(
                    stringResource(R.string.stress_maximum_gap),
                    formatDuration(stress.maximumSuccessGapMs),
                )
            }

            stress.failure?.let { failure ->
                item {
                    ErrorPanel(
                        error = UiError(ProvisioningErrorCode.INTERNAL, recoverable = false),
                        titleOverride = stringResource(R.string.stress_failure_title),
                        bodyOverride = stringResource(failure.labelRes()),
                    )
                }
            }

            item {
                when (stress.phase) {
                    StressSessionPhase.RUNNING -> {
                        Button(onClick = onCleanup, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.stress_cleanup_action))
                        }
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(onClick = onAbort, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.stress_abort_action))
                        }
                    }
                    StressSessionPhase.PAUSED_AFTER_FAILURE -> {
                        Button(onClick = onContinue, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.stress_continue_action))
                        }
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(onClick = onAbort, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.stress_end_action))
                        }
                    }
                    StressSessionPhase.WAITING_CLEANUP -> {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(12.dp))
                            Text(stringResource(R.string.stress_waiting_cleanup_body))
                        }
                        Spacer(Modifier.height(12.dp))
                        OutlinedButton(onClick = onAbort, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.stress_abort_wait_action))
                        }
                    }
                    StressSessionPhase.COMPLETED,
                    StressSessionPhase.FAILED,
                    StressSessionPhase.ABORTED,
                    -> Button(onClick = onReturnToScanner, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.return_to_scanner))
                    }
                    StressSessionPhase.CONNECTING -> Unit
                }
            }
        }
    }
}

@Composable
private fun MetricRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(40.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.labelLarge)
    }
    HorizontalDivider()
}

@Composable
private fun ConnectionSteps(activeStage: ConnectionStage) {
    val stages = ConnectionStage.entries
    Column {
        stages.forEachIndexed { index, stage ->
            val activeIndex = stages.indexOf(activeStage)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StepIndicator(completed = index < activeIndex, active = index == activeIndex)
                Spacer(Modifier.width(14.dp))
                Text(
                    stringResource(stage.labelRes()),
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (index <= activeIndex) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.62f)
                    },
                )
            }
        }
    }
}

@Composable
fun NetworksScreen(
    state: ProvisioningUiState,
    onRefresh: () -> Unit,
    onSelectNetwork: (String) -> Unit,
    onHiddenNetwork: () -> Unit,
    onBack: () -> Unit,
) {
    Scaffold(
        topBar = {
            MicroTechTopBar(
                title = stringResource(R.string.networks_title),
                onBack = onBack,
                actions = {
                    if (state.session?.supportsScan == true) {
                        IconButton(onClick = onRefresh, enabled = !state.scan.scanning) {
                            Icon(
                                Icons.Rounded.Refresh,
                                contentDescription = stringResource(R.string.refresh),
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 28.dp),
        ) {
            item {
                state.session?.let { session ->
                    val tone = if (session.wifiState == WifiConnectionUi.CONNECTED) {
                        StatusTone.SUCCESS
                    } else {
                        StatusTone.NORMAL
                    }
                    StatusBand(
                        title = session.ssid ?: session.deviceName,
                        body = stringResource(session.wifiState.labelRes()),
                        icon = if (session.wifiState == WifiConnectionUi.CONNECTED) {
                            Icons.Rounded.Wifi
                        } else {
                            Icons.Rounded.Router
                        },
                        tone = tone,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
                SectionLabel(stringResource(R.string.networks_subtitle))
            }
            if (state.scan.scanning) {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 18.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(12.dp))
                        Text(stringResource(R.string.scan_in_progress))
                    }
                }
            } else if (state.networks.isEmpty()) {
                item {
                    EmptyNetworks(
                        canRefresh = state.session?.supportsScan == true,
                        canEnterHidden = state.session?.supportsHiddenNetwork == true,
                        onRefresh = onRefresh,
                        onHidden = onHiddenNetwork,
                    )
                }
            } else {
                items(state.networks, key = { it.id }) { network ->
                    WifiNetworkRow(network, onClick = { onSelectNetwork(network.id) })
                    HorizontalDivider(
                        modifier = Modifier.padding(start = 68.dp),
                        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.16f),
                    )
                }
            }
            state.scan.error?.let { error ->
                item {
                    ErrorPanel(
                        error = error,
                        primaryLabel = stringResource(R.string.retry),
                        onPrimary = onRefresh,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
            if (state.scan.truncated) {
                item {
                    Text(
                        stringResource(R.string.scan_truncated),
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
            }
            if (state.session?.supportsHiddenNetwork == true && state.networks.isNotEmpty()) {
                item {
                    TextButton(
                        onClick = onHiddenNetwork,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.hidden_network))
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyNetworks(
    canRefresh: Boolean,
    canEnterHidden: Boolean,
    onRefresh: () -> Unit,
    onHidden: () -> Unit,
) {
    Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 30.dp)) {
        Icon(
            Icons.Rounded.WifiOff,
            contentDescription = null,
            modifier = Modifier.size(38.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(14.dp))
        Text(stringResource(R.string.scan_empty_title), style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(4.dp))
        Text(
            stringResource(R.string.scan_empty_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(18.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (canRefresh) Button(onClick = onRefresh) { Text(stringResource(R.string.refresh)) }
            if (canEnterHidden) {
                OutlinedButton(onClick = onHidden) { Text(stringResource(R.string.hidden_network)) }
            }
        }
    }
}

@Composable
private fun WifiNetworkRow(network: WifiNetworkUi, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = network.selectable, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Rounded.Wifi,
            contentDescription = stringResource(R.string.content_wifi_signal),
            modifier = Modifier.size(28.dp),
            tint = signalColor(network.rssi),
        )
        Spacer(Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    network.displayName,
                    modifier = Modifier.weight(1f, fill = false),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleMedium,
                )
                if (network.saved) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        stringResource(R.string.network_saved),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Spacer(Modifier.height(3.dp))
            Text(
                "${stringResource(network.security.labelRes())} · " +
                    stringResource(R.string.signal_strength, network.rssi) + " · " +
                    stringResource(R.string.wifi_channel, network.channel),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(8.dp))
        Icon(
            imageVector = when (network.security) {
                NetworkSecurityUi.OPEN -> Icons.Rounded.LockOpen
                else -> Icons.Rounded.Lock
            },
            contentDescription = stringResource(R.string.content_security),
            tint = if (network.selectable) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.error
            },
        )
    }
}

@Composable
fun OperationScreen(
    state: ProvisioningUiState,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onBackToNetworks: () -> Unit,
    onBack: () -> Unit,
) {
    val operation = state.operation
    Scaffold(
        topBar = {
            MicroTechTopBar(
                title = stringResource(operation?.kind?.titleRes() ?: R.string.operation_running),
                onBack = onBack,
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .navigationBarsPadding()
                .padding(20.dp),
        ) {
            val running = operation == null || operation.state == OperationStateUi.RUNNING
            if (running) {
                CircularProgressIndicator(modifier = Modifier.size(40.dp), strokeWidth = 3.dp)
                Spacer(Modifier.height(20.dp))
                Text(
                    operationStatusText(operation),
                    style = MaterialTheme.typography.headlineSmall,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(R.string.operation_running),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.weight(1f))
                if (operation?.id != null) {
                    OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.cancel_operation))
                    }
                }
            } else if (operation.state == OperationStateUi.SUCCEEDED) {
                StatusBand(
                    title = stringResource(R.string.operation_success),
                    icon = Icons.Rounded.CheckCircle,
                    tone = StatusTone.SUCCESS,
                )
            } else {
                ErrorPanel(
                    error = operation.error ?: state.error ?: UiError(ProvisioningErrorCode.INTERNAL),
                    primaryLabel = stringResource(R.string.retry),
                    onPrimary = onRetry,
                    secondaryLabel = stringResource(R.string.back_to_networks),
                    onSecondary = onBackToNetworks,
                )
            }
        }
    }
}

@Composable
fun SessionScreen(
    state: ProvisioningUiState,
    onDisconnect: () -> Unit,
    onReconnect: () -> Unit,
    onChangeNetwork: () -> Unit,
    onForget: () -> Unit,
    onAutoConnect: (Boolean) -> Unit,
    onFinish: () -> Unit,
) {
    val session = state.session ?: return
    var detailsExpanded by remember(session.deviceId) { mutableStateOf(false) }
    Scaffold(
        topBar = { MicroTechTopBar(stringResource(R.string.session_title)) },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 28.dp),
        ) {
            item {
                SessionStatus(session)
                SectionLabel(stringResource(R.string.session_title))
                if (session.supportsAutoConnectPolicy) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                stringResource(R.string.auto_connect),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                stringResource(R.string.auto_connect_summary),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = session.autoConnect, onCheckedChange = onAutoConnect)
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.16f))
                }
                SessionActions(
                    session = session,
                    onDisconnect = onDisconnect,
                    onReconnect = onReconnect,
                    onChangeNetwork = onChangeNetwork,
                    onForget = onForget,
                )
                SectionLabel(stringResource(R.string.device_information))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { detailsExpanded = !detailsExpanded }
                        .padding(horizontal = 16.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Rounded.Info, contentDescription = null)
                    Spacer(Modifier.width(12.dp))
                    Text(
                        stringResource(R.string.device_information),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Icon(
                        if (detailsExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = stringResource(
                            if (detailsExpanded) R.string.content_collapse else R.string.content_expand,
                        ),
                    )
                }
                if (detailsExpanded) DeviceDetails(session)
                Spacer(Modifier.height(22.dp))
                Button(
                    onClick = onFinish,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                ) {
                    Text(stringResource(R.string.finish_session))
                }
            }
        }
    }
}

@Composable
private fun SessionStatus(session: DeviceSessionUi) {
    val connected = session.wifiState == WifiConnectionUi.CONNECTED
    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        StatusBand(
            title = session.ssid ?: stringResource(session.wifiState.labelRes()),
            body = buildList {
                if (session.hasIpv4) add(stringResource(R.string.ipv4_ready))
                if (session.profilePersisted) add(stringResource(R.string.profile_persisted))
                else if (session.savedProfile || connected) add(stringResource(R.string.profile_not_persisted))
            }.joinToString(" · ").ifBlank { stringResource(session.wifiState.labelRes()) },
            icon = if (connected) Icons.Rounded.Wifi else Icons.Rounded.WifiOff,
            tone = if (connected) StatusTone.SUCCESS else StatusTone.WARNING,
        )
        if (session.manualHold) {
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.manual_hold),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.tertiary,
            )
        }
    }
}

@Composable
private fun SessionActions(
    session: DeviceSessionUi,
    onDisconnect: () -> Unit,
    onReconnect: () -> Unit,
    onChangeNetwork: () -> Unit,
    onForget: () -> Unit,
) {
    Column(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (session.supportsSavedNetworkManagement && session.wifiState == WifiConnectionUi.CONNECTED) {
            FilledTonalButton(onClick = onDisconnect, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Rounded.LinkOff, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.disconnect_wifi))
            }
        } else if (session.supportsSavedNetworkManagement && session.savedProfile) {
            FilledTonalButton(onClick = onReconnect, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Rounded.Autorenew, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.reconnect_wifi))
            }
        }
        Button(onClick = onChangeNetwork, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Rounded.Wifi, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.change_network))
        }
        if (session.supportsSavedNetworkManagement && session.savedProfile) {
            OutlinedButton(onClick = onForget, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Rounded.DeleteOutline, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.forget_network))
            }
        }
    }
}

@Composable
private fun DeviceDetails(session: DeviceSessionUi) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant) {
        Column {
            DetailRow(stringResource(R.string.device_id), session.deviceId)
            DetailRow(stringResource(R.string.firmware_version), session.firmwareVersion)
            DetailRow(stringResource(R.string.protocol_version), session.protocolVersion)
            DetailRow(stringResource(R.string.negotiated_mtu), session.negotiatedMtu.toString())
            DetailRow(
                stringResource(R.string.event_mode),
                stringResource(
                    if (session.eventMode == EventModeUi.ENCRYPTED_NOTIFICATIONS) {
                        R.string.event_notifications
                    } else {
                        R.string.event_polling
                    },
                ),
                showDivider = false,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CredentialSheet(
    editor: CredentialEditorUi,
    session: DeviceSessionUi?,
    onDismiss: () -> Unit,
    onSubmit: (manualSsid: String, security: NetworkSecurityUi, password: ByteArray) -> Unit,
) {
    var ssid by remember(editor) { mutableStateOf(if (editor.manualSsid) "" else editor.displayName) }
    var security by remember(editor) { mutableStateOf(editor.security) }
    var password by remember(editor) { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
    val ssidBytes = ssid.toByteArray(Charsets.UTF_8).size
    val passwordBytes = password.toByteArray(Charsets.UTF_8).size
    val maxSsid = session?.maxSsidBytes ?: 32
    val maxPassword = session?.maxPasswordBytes ?: 63
    val valid = ssidBytes in 1..maxSsid && when (security) {
        NetworkSecurityUi.OPEN -> true
        NetworkSecurityUi.PERSONAL -> passwordBytes in 8..maxPassword
        NetworkSecurityUi.UNSUPPORTED -> false
    }

    DisposableEffect(editor) { onDispose { password = "" } }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 20.dp),
        ) {
            Text(stringResource(R.string.credentials_title), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(18.dp))
            OutlinedTextField(
                value = ssid,
                onValueChange = { if (editor.manualSsid) ssid = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("credential_ssid"),
                enabled = editor.manualSsid,
                singleLine = true,
                label = { Text(stringResource(R.string.ssid_label)) },
                supportingText = {
                    Text(stringResource(R.string.byte_count, ssidBytes, maxSsid))
                },
                isError = ssidBytes !in 1..maxSsid,
            )
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.security_label), style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.height(8.dp))
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                listOf(NetworkSecurityUi.OPEN, NetworkSecurityUi.PERSONAL).forEachIndexed { index, item ->
                    SegmentedButton(
                        selected = security == item,
                        onClick = { security = item },
                        shape = SegmentedButtonDefaults.itemShape(index, 2),
                        label = {
                            Text(
                                stringResource(
                                    if (item == NetworkSecurityUi.OPEN) {
                                        R.string.security_open
                                    } else {
                                        R.string.security_personal
                                    },
                                ),
                            )
                        },
                    )
                }
            }
            if (security == NetworkSecurityUi.PERSONAL) {
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("credential_password"),
                    singleLine = true,
                    label = { Text(stringResource(R.string.password_label)) },
                    visualTransformation = if (passwordVisible) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        IconButton(onClick = { passwordVisible = !passwordVisible }) {
                            Icon(
                                if (passwordVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = stringResource(
                                    if (passwordVisible) R.string.password_hide else R.string.password_show,
                                ),
                            )
                        }
                    },
                    supportingText = {
                        Text(stringResource(R.string.byte_count, passwordBytes, maxPassword))
                    },
                    isError = password.isNotEmpty() && passwordBytes !in 8..maxPassword,
                )
            }
            Spacer(Modifier.height(20.dp))
            Button(
                onClick = {
                    val passwordBuffer = if (security == NetworkSecurityUi.OPEN) {
                        ByteArray(0)
                    } else {
                        password.toByteArray(Charsets.UTF_8)
                    }
                    password = ""
                    onSubmit(ssid, security, passwordBuffer)
                },
                enabled = valid,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("credential_submit"),
            ) {
                Text(stringResource(R.string.connect))
            }
        }
    }
}

@Composable
fun DemoScenarioDialog(onDismiss: () -> Unit, onSelect: (DemoScenario) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.demo_title)) },
        text = {
            Column {
                DemoScenario.entries.forEach { scenario ->
                    TextButton(
                        onClick = { onSelect(scenario) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(scenario.labelRes()), modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.dismiss)) }
        },
    )
}

@Composable
fun ForgetConfirmationDialog(onDismiss: () -> Unit, onConfirm: () -> Unit) {
    ConfirmationDialog(
        title = stringResource(R.string.forget_confirm_title),
        body = stringResource(R.string.forget_confirm_body),
        confirmLabel = stringResource(R.string.forget_network),
        onDismiss = onDismiss,
        onConfirm = onConfirm,
    )
}

@Composable
fun FinishConfirmationDialog(onDismiss: () -> Unit, onConfirm: () -> Unit) {
    ConfirmationDialog(
        title = stringResource(R.string.finish_confirm_title),
        body = stringResource(R.string.finish_confirm_body),
        confirmLabel = stringResource(R.string.finish_session),
        onDismiss = onDismiss,
        onConfirm = onConfirm,
    )
}

@Composable
fun StressCleanupConfirmationDialog(onDismiss: () -> Unit, onConfirm: () -> Unit) {
    ConfirmationDialog(
        title = stringResource(R.string.stress_cleanup_confirm_title),
        body = stringResource(R.string.stress_cleanup_confirm_body),
        confirmLabel = stringResource(R.string.stress_cleanup_action),
        onDismiss = onDismiss,
        onConfirm = onConfirm,
    )
}

@Composable
fun StressAbortConfirmationDialog(onDismiss: () -> Unit, onConfirm: () -> Unit) {
    ConfirmationDialog(
        title = stringResource(R.string.stress_abort_confirm_title),
        body = stringResource(R.string.stress_abort_confirm_body),
        confirmLabel = stringResource(R.string.stress_abort_action),
        onDismiss = onDismiss,
        onConfirm = onConfirm,
    )
}

@Composable
private fun ConfirmationDialog(
    title: String,
    body: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(body) },
        confirmButton = { Button(onClick = onConfirm) { Text(confirmLabel) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.dismiss)) } },
    )
}

@Composable
private fun signalColor(rssi: Int) = when {
    rssi >= -55 -> MaterialTheme.colorScheme.primary
    rssi >= -72 -> MaterialTheme.colorScheme.tertiary
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
private fun operationStatusText(operation: OperationUi?): String = when (operation?.wifiState) {
    WifiConnectionUi.CONNECTING -> stringResource(R.string.operation_connecting)
    WifiConnectionUi.OBTAINING_IP -> stringResource(R.string.operation_obtaining_ip)
    WifiConnectionUi.CONNECTED -> stringResource(R.string.operation_persisting)
    else -> stringResource(R.string.operation_running)
}

private fun NetworkSecurityUi.labelRes(): Int = when (this) {
    NetworkSecurityUi.OPEN -> R.string.network_open
    NetworkSecurityUi.PERSONAL -> R.string.network_personal
    NetworkSecurityUi.UNSUPPORTED -> R.string.network_unsupported
}

private fun StressSessionPhase.labelRes(): Int = when (this) {
    StressSessionPhase.CONNECTING -> R.string.stress_phase_connecting
    StressSessionPhase.RUNNING -> R.string.stress_phase_running
    StressSessionPhase.PAUSED_AFTER_FAILURE -> R.string.stress_phase_paused
    StressSessionPhase.WAITING_CLEANUP -> R.string.stress_phase_waiting_cleanup
    StressSessionPhase.COMPLETED -> R.string.stress_phase_completed
    StressSessionPhase.FAILED -> R.string.stress_phase_failed
    StressSessionPhase.ABORTED -> R.string.stress_phase_aborted
}

private fun StressFailureCode.labelRes(): Int = when (this) {
    StressFailureCode.REQUEST_TIMEOUT -> R.string.stress_failure_request_timeout
    StressFailureCode.REQUEST_FAILED -> R.string.stress_failure_request
    StressFailureCode.MAXIMUM_IDLE_EXCEEDED -> R.string.stress_failure_idle
    StressFailureCode.TRANSPORT_DISCONNECTED -> R.string.stress_failure_disconnect
    StressFailureCode.APP_BACKGROUNDED -> R.string.stress_failure_background
    StressFailureCode.BLUETOOTH_PERMISSION -> R.string.stress_failure_permission
    StressFailureCode.BLUETOOTH_DISABLED -> R.string.stress_failure_bluetooth
    StressFailureCode.SECURITY_AUTHENTICATION -> R.string.stress_failure_security
    StressFailureCode.DEVICE_NOT_FOUND -> R.string.stress_failure_device
    StressFailureCode.UNSUPPORTED_PROTOCOL -> R.string.stress_failure_protocol
}

private fun formatLatency(value: Long?): String = value?.let { "$it ms" } ?: "--"

private fun formatDuration(value: Long): String {
    val totalSeconds = value.coerceAtLeast(0L) / 1_000L
    val hours = totalSeconds / 3_600L
    val minutes = (totalSeconds % 3_600L) / 60L
    val seconds = totalSeconds % 60L
    return "%02d:%02d:%02d".format(hours, minutes, seconds)
}

private fun DemoScenario.labelRes(): Int = when (this) {
    DemoScenario.SUCCESS -> R.string.demo_success
    DemoScenario.AUTHENTICATION_FAILURE -> R.string.demo_auth_failure
    DemoScenario.STORAGE_FAILURE -> R.string.demo_storage_failure
    DemoScenario.CONNECTION_TIMEOUT -> R.string.demo_timeout
    DemoScenario.RECONNECT -> R.string.demo_reconnect
}
