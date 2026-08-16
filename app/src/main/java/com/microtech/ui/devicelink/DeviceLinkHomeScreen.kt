package com.microtech.ui.devicelink

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.microtech.R
import com.microtech.link.LinkConnectionPhase
import com.microtech.link.LinkErrorDomain
import com.microtech.link.RepositoryState
import com.microtech.link.storage.BindingJournalState
import com.microtech.link.wire.LinkState
import kotlinx.coroutines.delay

@Composable
fun DeviceLinkHomeScreen(
    state: DeviceLinkUiState,
    hostState: DeviceLinkHostState = DeviceLinkHostState(),
    onOpenHostSettings: () -> Unit = {},
    onRetryInitialization: () -> Unit = {},
    onScan: () -> Unit,
    onRecover: () -> Unit,
    onRefresh: () -> Unit,
    onClear: (Long?) -> Unit,
    onCancel: () -> Unit,
    onBindFirstPublicDevice: () -> Unit = {},
) {
    var confirmClear by remember { mutableStateOf(false) }
    var clearTargetUpdatedAtMillis by remember { mutableStateOf<Long?>(null) }
    val hostReady = hostState.bluetoothPermissionGranted && hostState.bluetoothEnabled
    val actionsEnabled = !state.operationBusy
    val requestClear = {
        if (actionsEnabled) {
            clearTargetUpdatedAtMillis = state.journal?.updatedAtMillis
            confirmClear = true
        }
    }
    val localClearAvailable = when (state.repositoryState) {
        RepositoryState.Idle,
        RepositoryState.RecoveryBlocked,
        is RepositoryState.Ready,
        -> state.journal?.state == BindingJournalState.COMMITTED ||
            state.journal?.state == BindingJournalState.COMMIT_UNKNOWN ||
            state.journal?.state == BindingJournalState.RECOVERY_BLOCKED ||
            state.journal?.state == BindingJournalState.PREPARED
        is RepositoryState.Failed -> state.journal?.state == BindingJournalState.COMMITTED ||
            state.journal?.state == BindingJournalState.COMMIT_UNKNOWN ||
            state.journal?.state == BindingJournalState.RECOVERY_BLOCKED ||
            state.journal?.state == BindingJournalState.PREPARED ||
            (state.repositoryState as RepositoryState.Failed).domain == LinkErrorDomain.STORAGE
        else -> false
    }
    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .widthIn(max = 680.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp),
        ) {
            DeviceLinkHeader(state, hostState)
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))
            Spacer(Modifier.height(28.dp))

            if (!state.initializing && !hostReady &&
                (localClearAvailable || state.initializationFailed)
            ) {
                BluetoothHostEnvironmentContent(hostState, onOpenHostSettings)
                Spacer(Modifier.height(28.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))
                Spacer(Modifier.height(28.dp))
            }

            if (state.initializing) {
                InitializingContent()
            } else if (state.initializationFailed) {
                StorageInitializationError(
                    onRetry = onRetryInitialization,
                    onClear = requestClear,
                    actionsEnabled = actionsEnabled,
                )
            } else if ((!hostState.bluetoothPermissionGranted || !hostState.bluetoothEnabled) &&
                !localClearAvailable
            ) {
                BluetoothHostEnvironmentContent(hostState, onOpenHostSettings)
            } else when (val repositoryState = state.repositoryState) {
                RepositoryState.Idle -> when (state.journal?.state) {
                    BindingJournalState.NONE, null -> UnboundContent(
                        onScan = onScan,
                        onBindFirstPublicDevice = onBindFirstPublicDevice,
                        scanEnabled = hostReady && actionsEnabled,
                    )
                    BindingJournalState.RECOVERY_BLOCKED -> RecoveryBlockedContent(
                        onClear = requestClear,
                        clearEnabled = actionsEnabled,
                    )
                    BindingJournalState.PREPARED -> PendingContent(
                        state = state.journal.state,
                        onRecover = onRecover,
                        onClear = requestClear,
                        recoveryEnabled = actionsEnabled,
                        clearEnabled = actionsEnabled,
                    )
                    BindingJournalState.COMMIT_UNKNOWN -> PendingContent(
                        state = state.journal.state,
                        onRecover = onRecover,
                        onClear = requestClear,
                        recoveryEnabled = hostReady && actionsEnabled,
                        clearEnabled = actionsEnabled,
                    )
                    BindingJournalState.COMMITTED -> PendingContent(
                        state = state.journal.state,
                        onRecover = onRecover,
                        onClear = requestClear,
                        recoveryEnabled = hostReady && actionsEnabled,
                        clearEnabled = actionsEnabled,
                    )
                }
                is RepositoryState.Connecting,
                RepositoryState.Authenticating,
                is RepositoryState.AwaitingConfirmation,
                RepositoryState.Committing,
                RepositoryState.Restoring,
                -> BindingProgressContent(repositoryState, onCancel)
                is RepositoryState.Ready -> ReadyContent(
                    snapshot = repositoryState.snapshot,
                    bootId = repositoryState.bootId,
                    onRefresh = onRefresh,
                    onClear = requestClear,
                    refreshEnabled = hostReady && actionsEnabled,
                    clearEnabled = actionsEnabled,
                )
                RepositoryState.RecoveryBlocked -> RecoveryBlockedContent(
                    onClear = requestClear,
                    clearEnabled = actionsEnabled,
                )
                is RepositoryState.Failed -> {
                    val journalState = state.journal?.state
                    val canRecover = journalState == BindingJournalState.COMMIT_UNKNOWN ||
                        journalState == BindingJournalState.COMMITTED
                    val canClear = journalState == BindingJournalState.COMMITTED ||
                        journalState == BindingJournalState.COMMIT_UNKNOWN ||
                        journalState == BindingJournalState.RECOVERY_BLOCKED ||
                        journalState == BindingJournalState.PREPARED ||
                        repositoryState.domain == LinkErrorDomain.STORAGE
                    val primaryClears = canClear && !canRecover
                    val requiresBondReset = repositoryState.domain ==
                        LinkErrorDomain.BOND_REPLACEMENT_REQUIRED
                    val actionNeedsHost = canRecover || !primaryClears && !requiresBondReset
                    FailedContent(
                        domain = repositoryState.domain,
                        canRecover = canRecover,
                        primaryClears = primaryClears,
                        opensSettings = requiresBondReset,
                        actionEnabled = actionsEnabled && (!actionNeedsHost || hostReady),
                        onAction = when {
                            canRecover -> onRecover
                            primaryClears -> requestClear
                            requiresBondReset -> onOpenHostSettings
                            else -> onScan
                        },
                        onRescan = onScan.takeIf { requiresBondReset },
                        rescanEnabled = hostReady && actionsEnabled,
                        onClear = if (canClear && !primaryClears) requestClear else null,
                        clearEnabled = actionsEnabled,
                    )
                }
            }
            Spacer(Modifier.height(32.dp))
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            icon = { Icon(Icons.Rounded.DeleteOutline, contentDescription = null) },
            title = { Text(stringResource(R.string.device_link_clear_title)) },
            text = { Text(stringResource(R.string.device_link_clear_body)) },
            confirmButton = {
                TextButton(
                    enabled = actionsEnabled,
                    onClick = {
                        confirmClear = false
                        onClear(clearTargetUpdatedAtMillis)
                    },
                ) {
                    Text(stringResource(R.string.device_link_clear_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) {
                    Text(stringResource(R.string.device_link_cancel))
                }
            },
        )
    }
}

@Composable
private fun BluetoothHostEnvironmentContent(
    state: DeviceLinkHostState,
    onOpenSettings: () -> Unit,
) {
    Icon(
        Icons.Rounded.ErrorOutline,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.tertiary,
        modifier = Modifier.size(40.dp),
    )
    Spacer(Modifier.height(16.dp))
    Text(
        text = stringResource(
            if (state.bluetoothPermissionGranted) {
                R.string.device_link_bluetooth_disabled_title
            } else {
                R.string.device_link_bluetooth_permission_title
            },
        ),
        style = MaterialTheme.typography.headlineSmall,
    )
    Spacer(Modifier.height(8.dp))
    Text(
        text = stringResource(
            if (state.bluetoothPermissionGranted) {
                R.string.device_link_bluetooth_disabled_body
            } else {
                R.string.device_link_bluetooth_permission_body
            },
        ),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyLarge,
    )
    Spacer(Modifier.height(24.dp))
    OutlinedButton(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth()) {
        Icon(Icons.Rounded.Settings, contentDescription = null)
        Spacer(Modifier.size(8.dp))
        Text(stringResource(R.string.device_link_open_settings))
    }
}

@Composable
private fun InitializingContent() {
    Text(
        text = stringResource(R.string.device_link_initializing),
        style = MaterialTheme.typography.headlineSmall,
    )
    Spacer(Modifier.height(8.dp))
    Text(
        text = stringResource(R.string.device_link_initializing_body),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyLarge,
    )
    Spacer(Modifier.height(20.dp))
    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
}

@Composable
private fun StorageInitializationError(
    onRetry: () -> Unit,
    onClear: () -> Unit,
    actionsEnabled: Boolean,
) {
    Icon(
        Icons.Rounded.ErrorOutline,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.error,
        modifier = Modifier.size(40.dp),
    )
    Spacer(Modifier.height(16.dp))
    Text(
        text = stringResource(R.string.device_link_storage_read_failed),
        style = MaterialTheme.typography.headlineSmall,
    )
    Spacer(Modifier.height(8.dp))
    Text(
        text = stringResource(R.string.device_link_storage_read_failed_body),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyLarge,
    )
    Spacer(Modifier.height(24.dp))
    Button(
        onClick = onRetry,
        enabled = actionsEnabled,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(Icons.Rounded.Refresh, contentDescription = null)
        Spacer(Modifier.size(8.dp))
        Text(stringResource(R.string.device_link_retry_initialization))
    }
    TextButton(
        onClick = onClear,
        enabled = actionsEnabled,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(Icons.Rounded.DeleteOutline, contentDescription = null)
        Spacer(Modifier.size(8.dp))
        Text(stringResource(R.string.device_link_clear))
    }
}

@Composable
private fun DeviceLinkHeader(state: DeviceLinkUiState, hostState: DeviceLinkHostState) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.brand_wordmark),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = stringResource(R.string.device_link_product),
                style = MaterialTheme.typography.titleLarge,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .background(statusColor(state, hostState), CircleShape),
            )
            Spacer(Modifier.size(8.dp))
            Text(
                text = stringResource(statusLabel(state, hostState)),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun UnboundContent(
    onScan: () -> Unit,
    onBindFirstPublicDevice: () -> Unit,
    scanEnabled: Boolean,
) {
    Icon(
        Icons.Rounded.Devices,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(38.dp),
    )
    Spacer(Modifier.height(18.dp))
    Text(
        text = stringResource(R.string.device_link_unbound_title),
        style = MaterialTheme.typography.headlineSmall,
    )
    Spacer(Modifier.height(8.dp))
    Text(
        text = stringResource(R.string.device_link_unbound_body),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyLarge,
    )
    Spacer(Modifier.height(28.dp))
    Button(
        onClick = onScan,
        enabled = scanEnabled,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(Icons.Rounded.QrCodeScanner, contentDescription = null)
        Spacer(Modifier.size(10.dp))
        Text(stringResource(R.string.device_link_scan_action))
    }
    Spacer(Modifier.height(10.dp))
    OutlinedButton(
        onClick = onBindFirstPublicDevice,
        enabled = scanEnabled,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(Icons.Rounded.Search, contentDescription = null)
        Spacer(Modifier.size(10.dp))
        Text(stringResource(R.string.device_link_public_discovery_action))
    }
    Spacer(Modifier.height(18.dp))
    TechnicalNote(
        icon = Icons.Rounded.Lock,
        title = stringResource(R.string.device_link_local_security),
        body = stringResource(R.string.device_link_local_security_body),
    )
}

@Composable
private fun BindingProgressContent(state: RepositoryState, onCancel: () -> Unit) {
    val step = when (state) {
        is RepositoryState.Connecting -> 0
        RepositoryState.Authenticating -> 1
        is RepositoryState.AwaitingConfirmation, RepositoryState.Committing -> 2
        RepositoryState.Restoring -> 3
        else -> 0
    }
    Text(
        text = stringResource(R.string.device_link_binding_title),
        style = MaterialTheme.typography.headlineSmall,
    )
    Spacer(Modifier.height(6.dp))
    Text(
        text = progressDetail(state),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyLarge,
    )
    Spacer(Modifier.height(22.dp))
    LinearProgressIndicator(
        progress = { (step + 0.5f) / BINDING_STEP_COUNT },
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(24.dp))
    BindingStep(
        label = stringResource(R.string.device_link_step_discover),
        detail = stringResource(R.string.device_link_step_discover_detail),
        position = 0,
        active = step,
    )
    BindingStep(
        label = stringResource(R.string.device_link_step_secure),
        detail = stringResource(R.string.device_link_step_secure_detail),
        position = 1,
        active = step,
    )
    BindingStep(
        label = stringResource(R.string.device_link_step_confirm),
        detail = confirmationDetail(state),
        position = 2,
        active = step,
    )
    BindingStep(
        label = stringResource(R.string.device_link_step_store),
        detail = stringResource(R.string.device_link_step_store_detail),
        position = 3,
        active = step,
    )
    Spacer(Modifier.height(22.dp))
    OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
        Icon(Icons.Rounded.Close, contentDescription = null)
        Spacer(Modifier.size(8.dp))
        Text(stringResource(R.string.device_link_cancel_binding))
    }
}

@Composable
private fun BindingStep(label: String, detail: String, position: Int, active: Int) {
    val completed = position < active
    val current = position == active
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 9.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            imageVector = if (completed) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
            contentDescription = null,
            tint = when {
                completed -> MaterialTheme.colorScheme.primary
                current -> MaterialTheme.colorScheme.tertiary
                else -> MaterialTheme.colorScheme.outline
            },
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.size(14.dp))
        Column {
            Text(
                text = label,
                style = MaterialTheme.typography.titleMedium,
                color = if (current || completed) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            Text(
                text = detail,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun confirmationDetail(state: RepositoryState): String {
    if (state !is RepositoryState.AwaitingConfirmation) {
        return stringResource(R.string.device_link_step_confirm_detail)
    }
    val now by produceState(initialValue = System.currentTimeMillis(), state.expiresAtMillis) {
        while (true) {
            value = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val seconds = ((state.expiresAtMillis - now).coerceAtLeast(0) + 999) / 1_000
    return stringResource(R.string.device_link_confirmation_countdown, seconds)
}

@Composable
private fun PendingContent(
    state: BindingJournalState,
    onRecover: () -> Unit,
    onClear: (() -> Unit)? = null,
    recoveryEnabled: Boolean = true,
    clearEnabled: Boolean = true,
) {
    val commitUncertain = state == BindingJournalState.COMMIT_UNKNOWN ||
        state == BindingJournalState.COMMITTED
    Icon(
        Icons.Rounded.Schedule,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.tertiary,
        modifier = Modifier.size(38.dp),
    )
    Spacer(Modifier.height(18.dp))
    Text(
        text = stringResource(
            if (commitUncertain) R.string.device_link_pending_result_title
            else R.string.device_link_pending_title,
        ),
        style = MaterialTheme.typography.headlineSmall,
    )
    Spacer(Modifier.height(8.dp))
    Text(
        text = stringResource(
            if (commitUncertain) R.string.device_link_pending_result_body
            else R.string.device_link_pending_body,
        ),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyLarge,
    )
    Spacer(Modifier.height(24.dp))
    Button(
        onClick = onRecover,
        enabled = recoveryEnabled,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(Icons.Rounded.Refresh, contentDescription = null)
        Spacer(Modifier.size(8.dp))
        Text(
            stringResource(
                if (commitUncertain) R.string.device_link_recover
                else R.string.device_link_reset_pending,
            ),
        )
    }
    if (onClear != null) {
        TextButton(
            onClick = onClear,
            enabled = clearEnabled,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Rounded.DeleteOutline, contentDescription = null)
            Spacer(Modifier.size(8.dp))
            Text(stringResource(R.string.device_link_clear))
        }
    }
}

@Composable
private fun ReadyContent(
    snapshot: LinkState,
    bootId: Long,
    onRefresh: () -> Unit,
    onClear: () -> Unit,
    refreshEnabled: Boolean,
    clearEnabled: Boolean,
) {
    Icon(
        Icons.Rounded.CheckCircle,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(40.dp),
    )
    Spacer(Modifier.height(16.dp))
    Text(
        text = stringResource(R.string.device_link_ready_title),
        style = MaterialTheme.typography.headlineSmall,
    )
    Text(
        text = stringResource(R.string.device_link_ready_body),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyLarge,
    )
    Spacer(Modifier.height(22.dp))
    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)),
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Text(
                text = stringResource(R.string.device_link_device_panel),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(14.dp))
            DeviceProperty(
                stringResource(R.string.device_link_boot_id),
                bootId.toULong().toString(16).uppercase().padStart(16, '0'),
            )
            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
            VerificationRow(stringResource(R.string.device_link_encrypted), snapshot.authenticated)
            VerificationRow(stringResource(R.string.device_link_secure_bond), snapshot.bound)
            VerificationRow(stringResource(R.string.device_link_identity_known), snapshot.authorized)
        }
    }
    Spacer(Modifier.height(18.dp))
    Button(
        onClick = onRefresh,
        enabled = refreshEnabled,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(Icons.Rounded.Refresh, contentDescription = null)
        Spacer(Modifier.size(8.dp))
        Text(stringResource(R.string.device_link_refresh))
    }
    TextButton(
        onClick = onClear,
        enabled = clearEnabled,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(Icons.Rounded.DeleteOutline, contentDescription = null)
        Spacer(Modifier.size(8.dp))
        Text(stringResource(R.string.device_link_clear))
    }
}

@Composable
private fun DeviceProperty(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun VerificationRow(label: String, verified: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (verified) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
            contentDescription = null,
            tint = if (verified) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.size(10.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun RecoveryBlockedContent(onClear: () -> Unit, clearEnabled: Boolean) {
    Icon(
        Icons.Rounded.ErrorOutline,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.error,
        modifier = Modifier.size(40.dp),
    )
    Spacer(Modifier.height(16.dp))
    Text(
        stringResource(R.string.device_link_recovery_blocked),
        style = MaterialTheme.typography.headlineSmall,
    )
    Spacer(Modifier.height(8.dp))
    Text(
        stringResource(R.string.device_link_recovery_blocked_body),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyLarge,
    )
    Spacer(Modifier.height(24.dp))
    OutlinedButton(
        onClick = onClear,
        enabled = clearEnabled,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(Icons.Rounded.DeleteOutline, contentDescription = null)
        Spacer(Modifier.size(8.dp))
        Text(stringResource(R.string.device_link_clear))
    }
}

@Composable
private fun FailedContent(
    domain: LinkErrorDomain,
    canRecover: Boolean,
    primaryClears: Boolean,
    opensSettings: Boolean,
    actionEnabled: Boolean,
    onAction: () -> Unit,
    onRescan: (() -> Unit)?,
    rescanEnabled: Boolean,
    onClear: (() -> Unit)?,
    clearEnabled: Boolean,
) {
    val copy = errorCopy(domain)
    Icon(
        Icons.Rounded.ErrorOutline,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.error,
        modifier = Modifier.size(40.dp),
    )
    Spacer(Modifier.height(16.dp))
    Text(stringResource(copy.title), style = MaterialTheme.typography.headlineSmall)
    Spacer(Modifier.height(8.dp))
    Text(
        stringResource(copy.body),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyLarge,
    )
    Spacer(Modifier.height(24.dp))
    Button(
        onClick = onAction,
        enabled = actionEnabled,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(
            when {
                canRecover -> Icons.Rounded.Refresh
                primaryClears -> Icons.Rounded.DeleteOutline
                opensSettings -> Icons.Rounded.Settings
                else -> Icons.Rounded.QrCodeScanner
            },
            contentDescription = null,
        )
        Spacer(Modifier.size(8.dp))
        Text(
            stringResource(
                when {
                    canRecover -> R.string.device_link_recover
                    primaryClears -> R.string.device_link_clear
                    opensSettings -> R.string.device_link_open_bluetooth_settings
                    else -> R.string.device_link_rescan
                },
            ),
        )
    }
    if (onRescan != null) {
        TextButton(
            onClick = onRescan,
            enabled = rescanEnabled,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Rounded.QrCodeScanner, contentDescription = null)
            Spacer(Modifier.size(8.dp))
            Text(stringResource(R.string.device_link_rescan))
        }
    }
    if (onClear != null) {
        TextButton(
            onClick = onClear,
            enabled = clearEnabled,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Rounded.DeleteOutline, contentDescription = null)
            Spacer(Modifier.size(8.dp))
            Text(stringResource(R.string.device_link_clear))
        }
    }
}

@Composable
private fun TechnicalNote(icon: ImageVector, title: String, body: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.size(12.dp))
        Column {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun progressDetail(state: RepositoryState): String = when (state) {
    is RepositoryState.Connecting -> stringResource(
        when (state.phase) {
            LinkConnectionPhase.DISCOVERING -> R.string.device_link_phase_discovering
            LinkConnectionPhase.CONNECTING -> R.string.device_link_phase_connecting
            LinkConnectionPhase.NEGOTIATING -> R.string.device_link_phase_negotiating
            LinkConnectionPhase.PAIRING -> R.string.device_link_phase_pairing
        },
    )
    RepositoryState.Authenticating -> stringResource(R.string.device_link_phase_authenticating)
    is RepositoryState.AwaitingConfirmation -> stringResource(R.string.device_link_phase_confirmation)
    RepositoryState.Committing -> stringResource(R.string.device_link_phase_committing)
    RepositoryState.Restoring -> stringResource(R.string.device_link_phase_restoring)
    else -> ""
}

@StringRes
private fun statusLabel(state: DeviceLinkUiState, hostState: DeviceLinkHostState): Int = when {
    !hostState.bluetoothPermissionGranted || !hostState.bluetoothEnabled ->
        R.string.device_link_status_attention
    state.initializationFailed -> R.string.device_link_status_attention
    state.initializing -> R.string.device_link_status_working
    state.repositoryState == RepositoryState.Idle -> R.string.device_link_status_idle
    state.repositoryState is RepositoryState.Ready -> R.string.device_link_status_ready
    state.repositoryState is RepositoryState.Failed ||
        state.repositoryState == RepositoryState.RecoveryBlocked -> R.string.device_link_status_attention
    else -> R.string.device_link_status_working
}

@Composable
private fun statusColor(state: DeviceLinkUiState, hostState: DeviceLinkHostState): Color = when {
    !hostState.bluetoothPermissionGranted || !hostState.bluetoothEnabled ->
        MaterialTheme.colorScheme.tertiary
    state.initializationFailed -> MaterialTheme.colorScheme.error
    state.initializing -> MaterialTheme.colorScheme.tertiary
    state.repositoryState == RepositoryState.Idle -> MaterialTheme.colorScheme.outline
    state.repositoryState is RepositoryState.Ready -> MaterialTheme.colorScheme.primary
    state.repositoryState is RepositoryState.Failed ||
        state.repositoryState == RepositoryState.RecoveryBlocked -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.tertiary
}

private data class ErrorCopy(
    @param:StringRes val title: Int,
    @param:StringRes val body: Int,
)

private fun errorCopy(domain: LinkErrorDomain): ErrorCopy = when (domain) {
    LinkErrorDomain.TRANSPORT -> ErrorCopy(
        R.string.device_link_error_transport_title,
        R.string.device_link_error_transport_body,
    )
    LinkErrorDomain.GATT_PROFILE -> ErrorCopy(
        R.string.device_link_error_gatt_title,
        R.string.device_link_error_gatt_body,
    )
    LinkErrorDomain.GATT_SECURITY -> ErrorCopy(
        R.string.device_link_error_gatt_security_title,
        R.string.device_link_error_gatt_security_body,
    )
    LinkErrorDomain.BOND_REPLACEMENT_REQUIRED -> ErrorCopy(
        R.string.device_link_error_bond_replacement_title,
        R.string.device_link_error_bond_replacement_body,
    )
    LinkErrorDomain.PROTOCOL -> ErrorCopy(
        R.string.device_link_error_protocol_title,
        R.string.device_link_error_protocol_body,
    )
    LinkErrorDomain.AUTHENTICATION -> ErrorCopy(
        R.string.device_link_error_auth_title,
        R.string.device_link_error_auth_body,
    )
    LinkErrorDomain.CONFIRMATION_TIMEOUT -> ErrorCopy(
        R.string.device_link_error_confirmation_title,
        R.string.device_link_error_confirmation_body,
    )
    LinkErrorDomain.RECOVERY_PENDING -> ErrorCopy(
        R.string.device_link_error_recovery_pending_title,
        R.string.device_link_error_recovery_pending_body,
    )
    LinkErrorDomain.STORAGE -> ErrorCopy(
        R.string.device_link_error_storage_title,
        R.string.device_link_error_storage_body,
    )
    LinkErrorDomain.CANCELLED -> ErrorCopy(
        R.string.device_link_error_cancelled_title,
        R.string.device_link_error_cancelled_body,
    )
    LinkErrorDomain.UNKNOWN -> ErrorCopy(
        R.string.device_link_error_unknown_title,
        R.string.device_link_error_unknown_body,
    )
}

private const val BINDING_STEP_COUNT = 4f
