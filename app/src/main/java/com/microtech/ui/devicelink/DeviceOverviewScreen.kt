package com.microtech.ui.devicelink

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.TaskAlt
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.microtech.link.v1.OperationPhase
import com.microtech.link.v1.V1DeviceCandidate
import com.microtech.link.v1.V1Info
import com.microtech.link.v1.V1WifiStatus
import com.microtech.link.v1.WifiFailure
import com.microtech.link.v1.WifiState
import com.microtech.session.DeviceLinkSessionState
import com.microtech.session.KnownDeviceMetadata
import com.microtech.ui.theme.DeviceStatusTone
import com.microtech.ui.theme.MicroTechTheme
import com.microtech.ui.theme.deviceStatusColors

@Composable
fun DeviceOverviewScreen(
    state: DeviceLinkSessionState,
    hostReady: Boolean,
    onOpenPicker: (autoScan: Boolean) -> Unit,
    onConnect: () -> Unit,
    onDisconnectSession: () -> Unit,
    onNavigateWifi: () -> Unit,
    onNavigateSettings: () -> Unit,
    onKeepConnected: (Boolean) -> Unit,
    onOpenPairingSettings: () -> Unit,
    onOpenBondSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val presentation = connectionPresentation(state, hostReady)
    val candidate = selectedCandidate(state)
    val pairing = pairingPresentation(state.pairing, state.connectionPhase)
    Column(
        modifier = modifier
            .fillMaxSize()
            .testTag("device-screen")
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        ConnectionHero(
            state = state,
            presentation = presentation,
            candidate = candidate,
            onPrimary = {
                when (presentation.primaryAction) {
                    ConnectionPrimaryAction.FIND_DEVICE -> onOpenPicker(true)
                    ConnectionPrimaryAction.CONNECT,
                    ConnectionPrimaryAction.RECONNECT,
                    -> onConnect()
                    ConnectionPrimaryAction.MANAGE_WIFI -> onNavigateWifi()
                }
            },
            onCancel = onDisconnectSession,
            onDisconnect = onDisconnectSession,
            onOpenPicker = { onOpenPicker(false) },
        )
        if (pairing != null) {
            PairingGuidanceCard(
                presentation = pairing,
                onOpenSettings = onOpenPairingSettings,
                onRecoverBond = onOpenBondSettings,
                onRetry = onConnect,
            )
        }
        if (state.selectedDeviceAddress == null) {
            OnboardingGuide(
                bondingReplacement = state.bondReplacementInProgress,
                onScan = { onOpenPicker(true) },
            )
        }
        if (state.connected) {
            WifiSummaryCard(
                wifi = state.wifi,
                onManage = onNavigateWifi,
            )
            KeepConnectedCard(
                state = state,
                onKeepConnected = onKeepConnected,
            )
        } else {
            LastScanSummary(state = state, onOpenDiagnostics = onNavigateSettings)
        }
        if (state.connected && (state.lastOperation != null || state.lastScan != null)) {
            RecentOperationCard(state = state, onOpenDiagnostics = onNavigateSettings)
        }
    }
}

@Composable
private fun OnboardingGuide(
    bondingReplacement: Boolean,
    onScan: () -> Unit,
) {
    SectionCard(
        title = if (bondingReplacement) "重新绑定设备" else "开始连接",
        icon = Icons.Rounded.Link,
    ) {
        if (bondingReplacement) {
            Text(
                "App 已清除原设备选择。请先在系统蓝牙设置中取消旧绑定，然后返回扫描。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        StepRow(1, "打开设备上的配对窗口", Icons.Rounded.Bluetooth)
        StepRow(2, "扫描并选择你的 MicroTech 设备", Icons.Rounded.Devices)
        StepRow(3, "在系统弹窗中核对数字并确认", Icons.Rounded.TaskAlt)
        OutlinedButton(
            onClick = onScan,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("扫描设备") }
    }
}

@Composable
private fun StepRow(number: Int, text: String, icon: androidx.compose.ui.graphics.vector.ImageVector) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Surface(
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
                Text("$number", style = MaterialTheme.typography.labelMedium)
            }
        }
        Spacer(Modifier.width(10.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun KeepConnectedCard(
    state: DeviceLinkSessionState,
    onKeepConnected: (Boolean) -> Unit,
) {
    SectionCard(
        title = "后台保持连接",
        icon = Icons.Rounded.Settings,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("进入后台后继续连接设备", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "通知栏会显示连接状态；开启时会请求通知权限。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = state.keepConnected,
                onCheckedChange = onKeepConnected,
                enabled = state.keepConnected || (state.connected && !state.busy),
                modifier = Modifier.testTag("keep-connected-switch"),
            )
        }
        if (!state.keepConnected) {
            SectionHint("设备连接并完成同步后即可开启。")
        }
    }
}

@Composable
private fun WifiSummaryCard(
    wifi: V1WifiStatus?,
    onManage: () -> Unit,
) {
    val presentation = wifiPresentation(wifi)
    val colors = deviceStatusColors(presentation.tone)
    SectionCard(
        title = "设备 Wi-Fi",
        icon = Icons.Rounded.Wifi,
        action = {
            TextButton(
                onClick = onManage,
                modifier = Modifier.testTag("manage-wifi"),
            ) {
                Text("管理网络")
            }
        },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = colors.container,
                contentColor = colors.onContainer,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(presentation.title, style = MaterialTheme.typography.labelLarge)
                }
            }
            if (presentation.ssid != null) {
                Spacer(Modifier.width(10.dp))
                Text(
                    presentation.ssid,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                )
            }
        }
        presentation.detail?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun LastScanSummary(
    state: DeviceLinkSessionState,
    onOpenDiagnostics: () -> Unit,
) {
    val scan = state.lastScan ?: return
    SectionCard(
        title = "上次网络扫描",
        icon = Icons.Rounded.Wifi,
        action = {
            TextButton(onClick = onOpenDiagnostics) { Text("诊断") }
        },
    ) {
        Text(
            if (scan.failure == com.microtech.link.v1.WifiFailure.NONE) {
                "发现 ${scan.networks.size} 个网络"
            } else {
                "扫描失败：${wifiFailureLabel(scan.failure)}"
            },
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            "连接设备后可查看并管理 Wi-Fi。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun RecentOperationCard(
    state: DeviceLinkSessionState,
    onOpenDiagnostics: () -> Unit,
) {
    val lastOperation = state.lastOperation
    val lastScan = state.lastScan
    if (lastOperation == null && lastScan == null) return
    SectionCard(
        title = "最近状态",
        icon = Icons.Rounded.TaskAlt,
        action = {
            TextButton(
                onClick = onOpenDiagnostics,
                modifier = Modifier.testTag("open-diagnostics"),
            ) { Text("查看诊断") }
        },
    ) {
        lastOperation?.let {
            Text(
                "${operationLabel(it.operation)} · " +
                    if (it.failure == com.microtech.link.v1.WifiFailure.NONE) {
                        "成功"
                    } else {
                        "失败：${wifiFailureLabel(it.failure)}"
                    },
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        lastScan?.let {
            val success = it.failure == com.microtech.link.v1.WifiFailure.NONE
            Text(
                "网络扫描 · " + if (success) "发现 ${it.networks.size} 个网络" else "失败：${wifiFailureLabel(it.failure)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (state.operation?.phase == OperationPhase.ACTIVE) {
            Text(
                "设备正在${operationLabel(state.operation.operation)}…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary,
            )
        }
    }
}

@Preview(name = "设备页 · 未连接", showBackground = true, widthDp = 390, heightDp = 844)
@Composable
private fun DeviceOverviewEmptyPreview() {
    MicroTechTheme {
        DeviceOverviewScreen(
            state = DeviceLinkSessionState(),
            hostReady = true,
            onOpenPicker = {},
            onConnect = {},
            onDisconnectSession = {},
            onNavigateWifi = {},
            onNavigateSettings = {},
            onKeepConnected = {},
            onOpenPairingSettings = {},
            onOpenBondSettings = {},
        )
    }
}

@Preview(name = "设备页 · 已连接", showBackground = true, widthDp = 390, heightDp = 844)
@Composable
private fun DeviceOverviewConnectedPreview() {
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
            pairingWindowOpen = true,
            requiredAttMtu = 498,
        ),
        wifi = V1WifiStatus(
            state = WifiState.CONNECTED,
            failure = WifiFailure.NONE,
            profileSsid = "Home".encodeToByteArray(),
        ),
        keepConnected = true,
    )
    MicroTechTheme {
        DeviceOverviewScreen(
            state = state,
            hostReady = true,
            onOpenPicker = {},
            onConnect = {},
            onDisconnectSession = {},
            onNavigateWifi = {},
            onNavigateSettings = {},
            onKeepConnected = {},
            onOpenPairingSettings = {},
            onOpenBondSettings = {},
        )
    }
}
