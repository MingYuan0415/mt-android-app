package com.microtech.ui.devicelink

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.TaskAlt
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.microtech.BuildConfig
import com.microtech.link.v1.Operation
import com.microtech.link.v1.OperationPhase
import com.microtech.link.v1.V1DeviceCandidate
import com.microtech.link.v1.V1Info
import com.microtech.link.v1.V1OperationRecord
import com.microtech.link.v1.WifiFailure
import com.microtech.session.DeviceConnectionPhase
import com.microtech.session.DeviceLinkSessionState
import com.microtech.session.KnownDeviceMetadata
import com.microtech.ui.theme.DeviceStatusTone
import com.microtech.ui.theme.MicroTechTheme

@Composable
fun DeviceSettingsScreen(
    state: DeviceLinkSessionState,
    hostReady: Boolean,
    onOpenPicker: () -> Unit,
    onOpenHostSettings: () -> Unit,
    onOpenBondSettings: () -> Unit,
    onOpenPairingSettings: () -> Unit,
    onRetryConnection: () -> Unit,
    onRefresh: () -> Unit,
    onGetOperation: () -> Unit,
    onAckOperation: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    var confirmBondReplacement by remember { mutableStateOf(false) }
    var technicalExpanded by remember { mutableStateOf(false) }
    val candidate = selectedCandidate(state)
    val pairing = pairingPresentation(state.pairing, state.connectionPhase)
    val canOperate = hostReady && state.connected && !state.busy
    val canAck = canOperate && state.operation?.phase != OperationPhase.ACTIVE
    val operation = state.operation
    val activity = operationActivity(state)

    Column(
        modifier = modifier
            .fillMaxSize()
            .testTag("settings-screen")
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        ScreenHeader(
            title = "设置",
            subtitle = "设备绑定、操作记录与连接诊断。",
        )
        if (pairing != null) {
            PairingGuidanceCard(
                presentation = pairing,
                onOpenSettings = onOpenPairingSettings,
                onRecoverBond = onOpenBondSettings,
                onRetry = onRetryConnection,
            )
        }
        SectionCard(
            title = "当前设备",
            icon = Icons.Rounded.Devices,
        ) {
            Text(
                if (state.selectedDeviceAddress == null) "未选择设备" else deviceDisplayName(candidate),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                state.selectedDeviceAddress ?: "通过设备切换器选择一台 MicroTech 设备",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                StatusChip(
                    label = connectionPhaseLabel(state.connectionPhase),
                    tone = when {
                        state.connected -> DeviceStatusTone.CONNECTED
                        state.connectionPhase == DeviceConnectionPhase.FAILED -> DeviceStatusTone.FAULT
                        state.connectionPhase == DeviceConnectionPhase.CONNECTING -> DeviceStatusTone.WORKING
                        else -> DeviceStatusTone.IDLE
                    },
                )
                candidate?.let {
                    Text(
                        if (it.bonded) "系统已配对" else "系统未配对",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Button(
                onClick = onOpenPicker,
                enabled = hostReady && !state.busy,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("switch-device"),
            ) {
                Icon(Icons.Rounded.Bluetooth, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("切换设备")
            }
            OutlinedButton(
                onClick = onOpenHostSettings,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("打开系统蓝牙设置") }
            TextButton(
                onClick = { confirmBondReplacement = true },
                enabled = hostReady && !state.busy,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("replace-bond"),
            ) { Text("更换已绑定设备") }
        }
        SectionCard(
            title = "操作记录",
            icon = Icons.Rounded.TaskAlt,
        ) {
            activity?.let { OperationActivityRow(it) }
            if (!state.recoveryRequired && state.operation == null && state.pendingOperationId == null) {
                Text(
                    if (state.connected) "当前没有正在执行的操作。" else "连接设备后可查询操作记录。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            state.operation?.let { record ->
                InfoRow("当前操作", operationLabel(record.operation))
                InfoRow("阶段", operationPhaseLabel(record.phase))
                if (record.failure != WifiFailure.NONE) {
                    InfoRow("失败原因", wifiFailureLabel(record.failure))
                }
                if (record.phase != OperationPhase.ACTIVE) {
                    OutlinedButton(
                        onClick = { onAckOperation(record.operationId) },
                        enabled = canAck,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("ack-operation"),
                    ) { Text("确认操作记录") }
                }
            }
            state.pendingOperationId?.let {
                InfoRow("待完成操作 ID", it.toString(), monospace = true)
            }
            state.lastOperation?.let {
                InfoRow(
                    "最近操作",
                    "${operationLabel(it.operation)} · " +
                        if (it.failure == WifiFailure.NONE) "成功" else "失败：${wifiFailureLabel(it.failure)}",
                )
            }
            state.lastScan?.let { scan ->
                InfoRow(
                    "最近扫描",
                    if (scan.failure == WifiFailure.NONE) {
                        "发现 ${scan.networks.size} 个网络"
                    } else {
                        "失败：${wifiFailureLabel(scan.failure)}"
                    },
                )
                if (scan.networks.isNotEmpty()) {
                    scan.networks.forEach { network ->
                        Text(
                            "${network.ssid.decodeToString()}  ${wifiSecurityLabel(network.security)}  ${network.rssiDbm} dBm",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = onRefresh,
                    enabled = canOperate,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("refresh-status"),
                ) { Text("刷新状态") }
                OutlinedButton(
                    onClick = onGetOperation,
                    enabled = canOperate,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("query-operation"),
                ) { Text("查询操作") }
            }
            Text(
                "查询会恢复设备保留的最近一次操作；终态记录确认后会被清除。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        SectionCard(
            title = "连接诊断",
            icon = Icons.Rounded.Settings,
        ) {
            val info = state.info
            InfoRow("连接阶段", connectionPhaseLabel(state.connectionPhase))
            InfoRow("配对阶段", pairingPhaseLabel(state.pairing.phase))
            InfoRow("固件版本", info?.let { "${it.firmwareMajor}.${it.firmwareMinor}.${it.firmwarePatch}" } ?: "—", monospace = true)
            InfoRow("协议版本", info?.let { "${it.protocolMajor}.${it.protocolMinor}" } ?: "Device Link v1", monospace = true)
            InfoRow("所需 ATT MTU", info?.requiredAttMtu?.toString() ?: "498", monospace = true)
            InfoRow(
                "设备配对窗口",
                info?.let { if (it.pairingWindowOpen) "已打开" else "未打开" } ?: "—",
            )
            if (technicalExpanded) {
                InfoRow(
                    "已选设备",
                    state.selectedDeviceAddress ?: "—",
                    monospace = true,
                )
                InfoRow(
                    "信号",
                    candidate?.let { "${it.rssiDbm} dBm" } ?: "—",
                    monospace = true,
                )
                InfoRow(
                    "系统绑定",
                    candidate?.let { if (it.bonded) "已配对" else "未配对" } ?: "—",
                )
                InfoRow("最后命令", state.lastCommand ?: "—", monospace = true)
                InfoRow("应用版本", BuildConfig.VERSION_NAME, monospace = true)
            }
            TextButton(
                onClick = { technicalExpanded = !technicalExpanded },
                modifier = Modifier.testTag("technical-details"),
            ) { Text(if (technicalExpanded) "收起技术详情" else "展开技术详情") }
        }
        SectionCard(
            title = "关于",
            icon = Icons.Rounded.Info,
        ) {
            Text("MicroTech 设备连接", style = MaterialTheme.typography.titleMedium)
            Text(
                "Device Link v1 · 应用 ${BuildConfig.VERSION_NAME}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "密码不会保存在手机上；配对确认由 Android 系统完成。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    if (confirmBondReplacement) {
        ConfirmDialog(
            title = "更换已绑定设备？",
            message = "App 会清除当前设备选择并打开系统蓝牙设置。请在系统中取消旧配对，然后返回重新扫描。",
            confirmLabel = "打开设置",
            onConfirm = {
                confirmBondReplacement = false
                onOpenBondSettings()
            },
            onDismiss = { confirmBondReplacement = false },
        )
    }
}

@Preview(name = "设置页 · 已连接", showBackground = true, widthDp = 390, heightDp = 844)
@Composable
private fun DeviceSettingsConnectedPreview() {
    val candidate = V1DeviceCandidate("AA:BB:CC:DD:EE:FF", "厨房设备", -42, true)
    val state = DeviceLinkSessionState(
        connected = true,
        selectedDeviceAddress = candidate.address,
        knownDevices = mapOf(
            deviceKey(candidate.address) to KnownDeviceMetadata(candidate, System.currentTimeMillis()),
        ),
        info = V1Info(
            protocolMajor = 1,
            protocolMinor = 0,
            firmwareMajor = 1,
            firmwareMinor = 2,
            firmwarePatch = 3,
            pairingWindowOpen = false,
            requiredAttMtu = 498,
        ),
        operation = V1OperationRecord(
            operationId = 7L,
            operation = Operation.CONNECT,
            phase = OperationPhase.SUCCEEDED,
            failure = WifiFailure.NONE,
            networks = emptyList(),
        ),
        lastOperation = com.microtech.link.v1.OperationCompleteResult(
            operationId = 7L,
            operation = Operation.CONNECT,
            failure = WifiFailure.NONE,
        ),
    )
    MicroTechTheme {
        DeviceSettingsScreen(
            state = state,
            hostReady = true,
            onOpenPicker = {},
            onOpenHostSettings = {},
            onOpenBondSettings = {},
            onOpenPairingSettings = {},
            onRetryConnection = {},
            onRefresh = {},
            onGetOperation = {},
            onAckOperation = {},
        )
    }
}
