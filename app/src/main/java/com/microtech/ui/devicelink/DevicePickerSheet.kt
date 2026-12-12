package com.microtech.ui.devicelink

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.microtech.link.v1.V1DeviceCandidate
import com.microtech.session.DeviceLinkSessionState
import com.microtech.session.DeviceScanPhase
import com.microtech.ui.theme.DeviceStatusTone

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DevicePickerSheet(
    state: DeviceLinkSessionState,
    hostReady: Boolean,
    autoScanOnOpen: Boolean,
    onDismiss: () -> Unit,
    onStartDeviceScan: () -> Unit,
    onConnectDevice: (String) -> Unit,
    onOpenBondSettings: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var pendingSwitch by remember { mutableStateOf<V1DeviceCandidate?>(null) }
    var confirmBondReplacement by remember { mutableStateOf(false) }
    var autoScanStarted by remember { mutableStateOf(false) }

    LaunchedEffect(autoScanOnOpen) {
        if (autoScanOnOpen && !autoScanStarted && hostReady &&
            !state.deviceScanInProgress && state.devices.isEmpty()
        ) {
            autoScanStarted = true
            onStartDeviceScan()
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        modifier = Modifier.testTag("device-picker"),
    ) {
        DevicePickerContent(
            state = state,
            hostReady = hostReady,
            onScan = onStartDeviceScan,
            onSelect = { candidate ->
                when {
                    state.connected && candidate.address.equals(state.selectedDeviceAddress, ignoreCase = true) -> {
                        onDismiss()
                    }
                    state.connected && state.selectedDeviceAddress != null -> pendingSwitch = candidate
                    else -> {
                        onDismiss()
                        onConnectDevice(candidate.address)
                    }
                }
            },
            onOpenBondSettings = { confirmBondReplacement = true },
        )
    }

    pendingSwitch?.let { candidate ->
        ConfirmDialog(
            title = "切换设备？",
            message = "当前连接将断开，已提交的设备操作可能继续执行。重新连接后可查看结果。确认连接“${deviceDisplayName(candidate)}”吗？",
            confirmLabel = "切换并连接",
            onConfirm = {
                pendingSwitch = null
                onDismiss()
                onConnectDevice(candidate.address)
            },
            onDismiss = { pendingSwitch = null },
            destructive = false,
        )
    }
    if (confirmBondReplacement) {
        ConfirmDialog(
            title = "更换已绑定设备？",
            message = "App 会清除当前设备选择并打开系统蓝牙设置。请在系统中取消旧配对，然后返回重新扫描。",
            confirmLabel = "打开设置",
            onConfirm = {
                confirmBondReplacement = false
                onDismiss()
                onOpenBondSettings()
            },
            onDismiss = { confirmBondReplacement = false },
        )
    }
}

@Composable
private fun DevicePickerContent(
    state: DeviceLinkSessionState,
    hostReady: Boolean,
    onScan: () -> Unit,
    onSelect: (V1DeviceCandidate) -> Unit,
    onOpenBondSettings: () -> Unit,
) {
    val currentAddresses = state.devices.map { deviceKey(it.address) }.toSet()
    val known = state.knownDevices.values
        .filter { deviceKey(it.candidate.address) !in currentAddresses }
        .sortedByDescending { it.lastSeenAtMillis }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
    ) {
        Text("选择设备", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(4.dp))
        Text(
            "让设备进入配对模式后扫描。点击设备会立即开始连接。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(
                onClick = onScan,
                enabled = hostReady && !state.busy && !state.deviceScanInProgress,
                modifier = Modifier
                    .weight(1f)
                    .testTag("device-scan"),
            ) {
                Icon(Icons.Rounded.Bluetooth, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(if (state.deviceScanInProgress) "正在扫描…" else "扫描设备")
            }
            if (state.deviceScanInProgress) {
                LinearProgressIndicator(Modifier.weight(1f))
            }
        }
        if (state.scanPhase == DeviceScanPhase.FAILED) {
            Spacer(Modifier.height(8.dp))
            Text(
                state.error ?: "扫描失败，请重试",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Spacer(Modifier.height(8.dp))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 480.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (state.devices.isNotEmpty()) {
                Text(
                    if (state.deviceScanInProgress) "正在刷新（下方为上次结果）" else "附近设备",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                state.devices.forEach { candidate ->
                    val lastSeen = state.knownDevices[deviceKey(candidate.address)]?.lastSeenAtMillis
                    DeviceRow(
                        candidate = candidate,
                        selected = candidate.address.equals(state.selectedDeviceAddress, ignoreCase = true),
                        connected = state.connected &&
                            candidate.address.equals(state.selectedDeviceAddress, ignoreCase = true),
                        enabled = hostReady && !state.busy,
                        onClick = { onSelect(candidate) },
                        lastSeenAtMillis = lastSeen,
                    )
                }
            }
            if (known.isNotEmpty()) {
                HorizontalDivider()
                Text(
                    "上次发现",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
                known.forEach { metadata ->
                    DeviceRow(
                        candidate = metadata.candidate,
                        selected = metadata.candidate.address.equals(
                            state.selectedDeviceAddress,
                            ignoreCase = true,
                        ),
                        connected = state.connected && metadata.candidate.address.equals(
                            state.selectedDeviceAddress,
                            ignoreCase = true,
                        ),
                        enabled = hostReady && !state.busy,
                        onClick = { onSelect(metadata.candidate) },
                        lastSeenAtMillis = metadata.lastSeenAtMillis,
                        stale = true,
                    )
                }
            }
            if (state.devices.isEmpty() && known.isEmpty() && !state.deviceScanInProgress) {
                EmptyState(
                    icon = Icons.Rounded.Bluetooth,
                    title = "没有发现设备",
                    body = "请确认设备已开启并进入配对模式，然后重新扫描。",
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        TextButton(
            onClick = onOpenBondSettings,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("replace-bond-action"),
        ) {
            Text("在系统蓝牙设置中更换已绑定设备")
        }
    }
}
