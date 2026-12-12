package com.microtech.ui.devicelink

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.microtech.link.v1.V1ScanNetwork
import com.microtech.link.v1.V1WifiStatus
import com.microtech.link.v1.WifiFailure
import com.microtech.link.v1.WifiSecurity
import com.microtech.link.v1.WifiState
import com.microtech.session.DeviceConnectionPhase
import com.microtech.session.DeviceOperationPhase
import com.microtech.session.DeviceLinkSessionState
import com.microtech.session.WifiCredentialValidation
import com.microtech.session.WifiNetworkSelectionState
import com.microtech.session.WifiScanPhase
import com.microtech.session.validateWifiCredentials
import com.microtech.ui.theme.DeviceStatusTone
import com.microtech.ui.theme.MicroTechTheme
import com.microtech.ui.theme.deviceStatusColors

@Composable
fun DeviceWifiScreen(
    state: DeviceLinkSessionState,
    hostReady: Boolean,
    onOpenPicker: () -> Unit,
    onConnect: () -> Unit,
    onCancelConnection: () -> Unit,
    onRefresh: () -> Unit,
    onStartScan: () -> Unit,
    onConnectWifi: () -> Unit,
    onDisconnectWifi: () -> Unit,
    onForget: () -> Unit,
    onSetCredentials: (ssid: String, password: String, security: WifiSecurity) -> Unit,
    onSelectWifiNetwork: (String, WifiSecurity) -> Unit,
    onClearWifiNetworkSelection: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var ssid by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var security by remember { mutableStateOf(WifiSecurity.PERSONAL) }
    var showPassword by remember { mutableStateOf(false) }
    var setupExpanded by remember {
        mutableStateOf(state.wifi?.profileSsid?.decodeToString()?.isNotBlank() != true)
    }
    var showValidation by remember { mutableStateOf(false) }
    var confirmForget by remember { mutableStateOf(false) }

    LaunchedEffect(state.selectedDeviceAddress) {
        ssid = ""
        password = ""
        security = WifiSecurity.PERSONAL
        showPassword = false
        showValidation = false
    }
    LaunchedEffect(state.wifiSelection.selectedSsid, state.wifiSelection.selectedSecurity) {
        state.wifiSelection.selectedSsid?.let { ssid = it }
        state.wifiSelection.selectedSecurity?.let { security = it }
        password = ""
    }
    LaunchedEffect(state.connected) {
        if (state.connected && state.wifi == null) setupExpanded = true
    }

    val connected = hostReady && state.connected
    val presentation = wifiPresentation(state.wifi)
    val wifiUnavailable = state.wifi?.state == WifiState.UNAVAILABLE
    val scanning = !state.recoveryRequired && (state.wifiSelection.phase == WifiScanPhase.SCANNING ||
        (state.busy && state.lastCommand == "SCAN"))
    val operationActive = state.operationPhase != DeviceOperationPhase.IDLE
    val canOperate = connected && !state.busy && !presentation.isWorkingState &&
        !wifiUnavailable && !scanning && !operationActive
    val activity = operationActivity(state)
    val validation = validateWifiCredentials(ssid, password, security)
    val guard = wifiConnectionGuard(state.wifi, ssid)

    Column(
        modifier = modifier
            .fillMaxSize()
            .testTag("wifi-screen")
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        ScreenHeader(
            title = "Wi-Fi 网络",
            subtitle = "管理设备连接的网络，配置保存在设备上。",
        )
        if (!state.connected) {
            ConnectionRequiredCard(
                state = state,
                hostReady = hostReady,
                onOpenPicker = onOpenPicker,
                onConnect = onConnect,
                onCancelConnection = onCancelConnection,
            )
            DisconnectedScanHistory(state = state)
            return@Column
        }
        activity?.let { OperationActivityRow(it) }
        if (state.recoveryRequired) {
            TextButton(onClick = onOpenDiagnostics, modifier = Modifier.testTag("wifi-recover")) {
                Text("前往设置查询操作")
            }
        }
        WifiStatusCard(
            state = state,
            presentation = presentation,
            guard = guard,
            canOperate = canOperate,
            onRefresh = onRefresh,
            onConnect = onConnectWifi,
            onDisconnect = onDisconnectWifi,
            onForget = { confirmForget = true },
            onConfigure = { setupExpanded = true },
        )
        WifiSetupCard(
            state = state,
            ssid = ssid,
            password = password,
            security = security,
            showPassword = showPassword,
            showValidation = showValidation,
            scanning = scanning,
            canOperate = canOperate,
            validation = validation,
            guard = guard,
            expanded = setupExpanded,
            onToggleExpanded = { setupExpanded = !setupExpanded },
            onSsidChange = {
                if (it != state.wifiSelection.selectedSsid) onClearWifiNetworkSelection()
                ssid = it
            },
            onPasswordChange = { password = it },
            onSecurityChange = { next ->
                if (next != state.wifiSelection.selectedSecurity) onClearWifiNetworkSelection()
                security = next
                if (next == WifiSecurity.OPEN) password = ""
            },
            onTogglePassword = { showPassword = !showPassword },
            onStartScan = onStartScan,
            onSelectNetwork = { networkSsid, networkSecurity ->
                onSelectWifiNetwork(networkSsid, networkSecurity)
                setupExpanded = true
            },
            onClearNetworkSelection = {
                onClearWifiNetworkSelection()
                ssid = ""
                password = ""
            },
            onSave = {
                showValidation = true
                if (validation.valid) {
                    onSetCredentials(ssid, password, security)
                    password = ""
                    showPassword = false
                }
            },
            onConnect = onConnectWifi,
            onOpenDiagnostics = onOpenDiagnostics,
        )
    }

    if (confirmForget) {
        ConfirmDialog(
            title = "忘记这个网络？",
            message = "设备将删除已保存的 Wi-Fi 配置，之后需要重新输入密码。",
            confirmLabel = "忘记网络",
            onConfirm = {
                confirmForget = false
                onForget()
            },
            onDismiss = { confirmForget = false },
        )
    }
}

@Composable
private fun ConnectionRequiredCard(
    state: DeviceLinkSessionState,
    hostReady: Boolean,
    onOpenPicker: () -> Unit,
    onConnect: () -> Unit,
    onCancelConnection: () -> Unit,
) {
    val pending = state.connectionPhase == DeviceConnectionPhase.CONNECTING ||
        state.connectionPhase == DeviceConnectionPhase.WAITING_FOR_SYSTEM_CONFIRMATION ||
        state.connectionPhase == DeviceConnectionPhase.WAITING_FOR_DEVICE_CONFIRMATION
    SectionCard(
        title = if (pending) "正在连接设备" else "先连接设备",
        icon = Icons.Rounded.Bluetooth,
    ) {
        Text(
            when {
                !hostReady -> "请先允许蓝牙权限并开启蓝牙。"
                pending -> "设备连接完成后才能管理 Wi-Fi。"
                else -> "连接设备后才能查看和管理它的 Wi-Fi 网络。"
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (pending) {
            OperationActivityRow(
                OperationActivity(
                    label = when (state.connectionPhase) {
                        DeviceConnectionPhase.WAITING_FOR_SYSTEM_CONFIRMATION,
                        DeviceConnectionPhase.WAITING_FOR_DEVICE_CONFIRMATION,
                        -> "等待配对确认…"
                        else -> "正在连接设备…"
                    },
                    waitingForDevice = true,
                ),
            )
            OutlinedButton(
                onClick = onCancelConnection,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("取消连接") }
        } else {
            Button(
                onClick = if (state.selectedDeviceAddress == null) onOpenPicker else onConnect,
                enabled = hostReady && !state.busy,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("connect-device-from-wifi"),
            ) {
                Text(if (state.selectedDeviceAddress == null) "连接设备" else "重新连接")
            }
            if (state.selectedDeviceAddress != null) {
                OutlinedButton(
                    onClick = onOpenPicker,
                    enabled = hostReady && !state.busy,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("change-device-from-wifi"),
                ) { Text("更换设备") }
            }
        }
    }
}

@Composable
private fun DisconnectedScanHistory(state: DeviceLinkSessionState) {
    val scan = state.lastScan
    val selection = state.wifiSelection
    val networks = selection.networks.ifEmpty { scan?.networks ?: emptyList() }
    if (scan == null && networks.isEmpty()) return
    SectionCard(
        title = "上次扫描结果（可能已过期）",
        icon = Icons.Rounded.Wifi,
    ) {
        val failure = scan?.failure ?: selection.failure
        if (failure != null && failure != WifiFailure.NONE) {
            Text(
                "扫描失败：${wifiFailureLabel(failure)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (networks.isEmpty()) {
            Text(
                "未发现网络。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            networks.forEach { network ->
                Text(
                    "${network.ssid.decodeToString()}  ${wifiSecurityLabel(network.security)}  ${network.rssiDbm} dBm",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun WifiStatusCard(
    state: DeviceLinkSessionState,
    presentation: WifiPresentation,
    guard: WifiConnectionGuard,
    canOperate: Boolean,
    onRefresh: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onForget: () -> Unit,
    onConfigure: () -> Unit,
) {
    val colors = deviceStatusColors(presentation.tone)
    SectionCard(
        modifier = Modifier.testTag("wifi-status"),
        title = "当前网络",
        icon = Icons.Rounded.Wifi,
        action = {
            TextButton(
                onClick = onRefresh,
                enabled = !state.busy,
                modifier = Modifier.testTag("wifi-refresh"),
            ) {
                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text("刷新")
            }
        },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.material3.Surface(
                shape = MaterialTheme.shapes.medium,
                color = colors.container,
                contentColor = colors.onContainer,
            ) {
                Text(
                    presentation.title,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
            presentation.ssid?.let {
                Spacer(Modifier.width(10.dp))
                Text(it, style = MaterialTheme.typography.titleMedium, maxLines = 1)
            }
        }
        presentation.detail?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = if (presentation.tone == DeviceStatusTone.FAULT) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
        if (presentation.action == WifiStatusAction.CONNECT_SAVED ||
            presentation.action == WifiStatusAction.RETRY_CONNECTION
        ) {
            Text(
                guard.hint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            when (presentation.action) {
                WifiStatusAction.SCAN_NETWORKS,
                WifiStatusAction.CONFIGURE_NETWORK,
                -> Button(
                    onClick = onConfigure,
                    enabled = canOperate,
                    modifier = Modifier.weight(1f),
                ) { Text(if (presentation.action == WifiStatusAction.SCAN_NETWORKS) "配置网络" else "重新配置") }
                WifiStatusAction.CONNECT_SAVED,
                WifiStatusAction.RETRY_CONNECTION,
                -> Button(
                    onClick = onConnect,
                    enabled = canOperate && guard.enabled,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("wifi-connect"),
                ) { Text(if (presentation.action == WifiStatusAction.RETRY_CONNECTION) "重试连接" else "连接 Wi-Fi") }
                WifiStatusAction.MANAGE_NETWORK -> Button(
                    onClick = onConfigure,
                    enabled = canOperate,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("wifi-manage"),
                ) { Text("更换网络") }
                null -> Unit
            }
            if (presentation.canDisconnect) {
                OutlinedButton(
                    onClick = onDisconnect,
                    enabled = canOperate,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("wifi-disconnect"),
                ) { Text("断开 Wi-Fi") }
            }
        }
        if (presentation.canForget) {
            TextButton(
                onClick = onForget,
                enabled = canOperate,
                modifier = Modifier.testTag("wifi-forget"),
            ) { Text("忘记网络") }
        }
        if (state.pendingOperationId != null && !state.recoveryRequired) {
            Text(
                "设备正在处理上一个操作，请稍候。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun WifiSetupCard(
    state: DeviceLinkSessionState,
    ssid: String,
    password: String,
    security: WifiSecurity,
    showPassword: Boolean,
    showValidation: Boolean,
    scanning: Boolean,
    canOperate: Boolean,
    validation: WifiCredentialValidation,
    guard: WifiConnectionGuard,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onSsidChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    onSecurityChange: (WifiSecurity) -> Unit,
    onTogglePassword: () -> Unit,
    onStartScan: () -> Unit,
    onSelectNetwork: (String, WifiSecurity) -> Unit,
    onClearNetworkSelection: () -> Unit,
    onSave: () -> Unit,
    onConnect: () -> Unit,
    onOpenDiagnostics: () -> Unit,
) {
    val selection = state.wifiSelection
    SectionCard(
        title = "设置网络",
        icon = Icons.Rounded.Wifi,
        action = {
            TextButton(
                onClick = onToggleExpanded,
                modifier = Modifier.testTag("wifi-setup-toggle"),
            ) { Text(if (expanded) "收起" else "添加/更换网络") }
        },
    ) {
        if (!expanded) {
            Text(
                "扫描设备附近的网络，或手动输入隐藏网络。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@SectionCard
        }
        Text("① 选择网络", style = MaterialTheme.typography.titleSmall)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(
                onClick = onStartScan,
                enabled = canOperate && !scanning,
                modifier = Modifier
                    .weight(1f)
                    .testTag("wifi-scan"),
            ) { Text(if (scanning) "正在扫描…" else "扫描附近网络") }
            if (scanning) {
                LinearProgressIndicator(Modifier.weight(1f))
            }
        }
        when {
            selection.phase == WifiScanPhase.FAILED || selection.phase == WifiScanPhase.INTERRUPTED -> {
                Text(
                    if (selection.phase == WifiScanPhase.INTERRUPTED) "扫描已中断，请重新扫描。"
                    else "Wi-Fi 扫描失败" + selection.failure?.let { "：${wifiFailureLabel(it)}" }.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                if (selection.networks.isNotEmpty()) {
                    Text(
                        "上次扫描结果（可能已过期）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    selection.networks.forEachIndexed { index, network ->
                        WifiNetworkRow(
                            network = network,
                            selected = selection.selectedSsid == network.ssid.decodeToString() &&
                                selection.selectedSecurity == network.security,
                            enabled = canOperate,
                            onSelect = { onSelectNetwork(network.ssid.decodeToString(), network.security) },
                            modifier = Modifier.testTag("wifi-network-$index"),
                        )
                    }
                }
            }
            selection.phase == WifiScanPhase.SCANNING && scanning -> {
                Text(
                    "设备正在扫描 Wi-Fi 网络…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            selection.phase == WifiScanPhase.COMPLETE -> {
                selection.scannedAtMillis?.let {
                    Text(
                        "扫描时间：${formatSeenTime(it)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (selection.networks.isEmpty()) {
                    Text(
                        "未发现网络，可手动输入隐藏网络。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    selection.networks.forEachIndexed { index, network ->
                        WifiNetworkRow(
                            network = network,
                            selected = selection.selectedSsid == network.ssid.decodeToString() &&
                                selection.selectedSecurity == network.security,
                            enabled = canOperate,
                            onSelect = { onSelectNetwork(network.ssid.decodeToString(), network.security) },
                            modifier = Modifier.testTag("wifi-network-$index"),
                        )
                    }
                }
            }
            else -> {
                Text(
                    "扫描会读取设备附近最多 5 个网络；也可以直接输入隐藏网络。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (selection.selectedSsid != null) {
            TextButton(onClick = onClearNetworkSelection) { Text("清除选择") }
        }
        Text("② 网络信息", style = MaterialTheme.typography.titleSmall)
        OutlinedTextField(
            value = ssid,
            onValueChange = onSsidChange,
            label = { Text("SSID") },
            singleLine = true,
            enabled = canOperate,
            isError = (showValidation || ssid.isNotEmpty()) && validation.ssidError != null,
            supportingText = if ((showValidation || ssid.isNotEmpty()) && validation.ssidError != null) {
                { Text(validation.ssidError) }
            } else {
                null
            },
            modifier = Modifier
                .fillMaxWidth()
                .testTag("wifi-ssid"),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = security == WifiSecurity.OPEN,
                onClick = { onSecurityChange(WifiSecurity.OPEN) },
                enabled = canOperate,
                label = { Text("开放网络") },
                modifier = Modifier.testTag("wifi-security-open"),
            )
            FilterChip(
                selected = security == WifiSecurity.PERSONAL,
                onClick = { onSecurityChange(WifiSecurity.PERSONAL) },
                enabled = canOperate,
                label = { Text("个人网络") },
                modifier = Modifier.testTag("wifi-security-personal"),
            )
        }
        if (security == WifiSecurity.PERSONAL) {
            OutlinedTextField(
                value = password,
                onValueChange = onPasswordChange,
                label = { Text("密码") },
                singleLine = true,
                enabled = canOperate,
                isError = (showValidation || password.isNotEmpty()) && validation.passwordError != null,
                supportingText = if ((showValidation || password.isNotEmpty()) && validation.passwordError != null) {
                    { Text(validation.passwordError) }
                } else {
                    null
                },
                visualTransformation = if (showPassword) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                trailingIcon = {
                    IconButton(onClick = onTogglePassword) {
                        Icon(
                            if (showPassword) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                            contentDescription = if (showPassword) "隐藏密码" else "显示密码",
                        )
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("wifi-password"),
            )
        }
        Text(
            "密码只发送到设备，不会保存在手机上；提交后会立即从输入框清除。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text("③ 保存并连接", style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = onSave,
                enabled = canOperate && validation.valid,
                modifier = Modifier
                    .weight(1f)
                    .testTag("wifi-save"),
            ) { Text("保存到设备") }
            OutlinedButton(
                onClick = onConnect,
                enabled = canOperate && guard.enabled && state.wifi?.state != WifiState.CONNECTED,
                modifier = Modifier
                    .weight(1f)
                    .testTag("wifi-connect-setup"),
            ) { Text("连接已保存网络") }
        }
        if (selection.selectedSsid == null && ssid.isNotEmpty()) {
            Text(
                "手动输入的网络不会被扫描结果选中，保存时会直接使用当前 SSID。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(
            onClick = onOpenDiagnostics,
            modifier = Modifier.testTag("wifi-diagnostics"),
        ) { Text("查看操作记录与诊断") }
    }
}

@Preview(name = "Wi-Fi 页 · 已连接", showBackground = true, widthDp = 390, heightDp = 844)
@Composable
private fun DeviceWifiConnectedPreview() {
    val state = DeviceLinkSessionState(
        connected = true,
        selectedDeviceAddress = "AA:BB:CC:DD:EE:FF",
        wifi = V1WifiStatus(
            state = WifiState.CONNECTED,
            failure = WifiFailure.NONE,
            profileSsid = "Home".encodeToByteArray(),
        ),
        wifiSelection = WifiNetworkSelectionState(
            networks = listOf(
                V1ScanNetwork("Home".encodeToByteArray(), WifiSecurity.PERSONAL, -42),
                V1ScanNetwork("Guest".encodeToByteArray(), WifiSecurity.OPEN, -58),
            ),
            selectedSsid = "Home",
            selectedSecurity = WifiSecurity.PERSONAL,
            phase = WifiScanPhase.COMPLETE,
            scannedAtMillis = System.currentTimeMillis(),
        ),
    )
    MicroTechTheme {
        DeviceWifiScreen(
            state = state,
            hostReady = true,
            onOpenPicker = {},
            onConnect = {},
            onCancelConnection = {},
            onRefresh = {},
            onStartScan = {},
            onConnectWifi = {},
            onDisconnectWifi = {},
            onForget = {},
            onSetCredentials = { _, _, _ -> },
            onSelectWifiNetwork = { _, _ -> },
            onClearWifiNetworkSelection = {},
            onOpenDiagnostics = {},
        )
    }
}
