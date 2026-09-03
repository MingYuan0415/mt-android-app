package com.microtech.ui.devicelink

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Refresh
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
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.NavGraph.Companion.findStartDestination
import com.microtech.link.v1.OperationCompleteResult
import com.microtech.link.v1.Operation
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
import com.microtech.link.v1.WifiState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DeviceLinkHomeScreen(
    state: DeviceLinkUiState,
    hostState: DeviceLinkHostState,
    onOpenHostSettings: () -> Unit,
    onOpenBondSettings: () -> Unit,
    onOpenPairingSettings: () -> Unit = {},
    onConnect: () -> Unit,
    onSelectDevice: (String) -> Unit,
    onConnectDevice: ((String) -> Unit)? = null,
    onStartDeviceScan: () -> Unit = {},
    onConnectSelected: () -> Unit = {},
    onRefresh: () -> Unit,
    onStartScan: () -> Unit,
    onKeepConnected: (Boolean) -> Unit = {},
    onDisconnectSession: () -> Unit = {},
    onConnectWifi: () -> Unit,
    onDisconnectWifi: () -> Unit,
    onForget: () -> Unit,
    onGetOperation: () -> Unit,
    onAckOperation: (Long) -> Unit,
    onSetCredentials: (String, String, WifiSecurity) -> Unit,
    onSelectWifiNetwork: (String, WifiSecurity) -> Unit = { _, _ -> },
    onClearWifiNetworkSelection: () -> Unit = {},
    onClearError: () -> Unit,
) {
    var ssid by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var security by remember { mutableStateOf(WifiSecurity.PERSONAL) }
    LaunchedEffect(state.selectedDeviceAddress) {
        ssid = ""
        password = ""
        security = WifiSecurity.PERSONAL
    }
    LaunchedEffect(state.wifiSelection.selectedSsid, state.wifiSelection.selectedSecurity) {
        state.wifiSelection.selectedSsid?.let { ssid = it }
        state.wifiSelection.selectedSecurity?.let { security = it }
        password = ""
    }
    val hostReady = hostState.bluetoothPermissionGranted && hostState.bluetoothEnabled
    val connectDevice: (String) -> Unit = onConnectDevice ?: { address ->
        onSelectDevice(address)
        onConnectSelected()
    }

    val navController = rememberNavController()
    val navigateTo: (String) -> Unit = { route ->
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }
    val destinations = listOf(
        Triple("home", "主页", Icons.Rounded.Home),
        Triple("bind", "连接绑定", Icons.Rounded.Link),
        Triple("devices", "设备", Icons.Rounded.Devices),
        Triple("wifi", "Wi-Fi", Icons.Rounded.Wifi),
    )
    Scaffold(
        bottomBar = {
            NavigationBar {
                val current = navController.currentBackStackEntryAsState().value?.destination?.route
                destinations.forEach { (route, label, icon) ->
                    NavigationBarItem(
                        modifier = Modifier.testTag("nav-$route"),
                        selected = current == route,
                        onClick = { navigateTo(route) },
                        icon = { Icon(icon, contentDescription = label) },
                        label = { Text(label) },
                    )
                }
            }
        },
    ) { insets ->
        NavHost(
            navController = navController,
            startDestination = "home",
            modifier = Modifier.padding(insets),
        ) {
            composable("home") {
                DeviceLinkDashboard(
                    state,
                    hostReady,
                    if (state.selectedDeviceAddress == null) {
                        { navigateTo("bind") }
                    } else onConnect,
                    onDisconnectSession,
                    onKeepConnected,
                    onOpenHostSettings,
                    onClearError,
                )
            }
            composable("bind") {
                DeviceLinkBindingScreen(
                    state = state,
                    hostReady = hostReady,
                    onScan = onStartDeviceScan,
                    onConnectDevice = connectDevice,
                    onDisconnect = onDisconnectSession,
                    onOpenPairingSettings = onOpenPairingSettings,
                    onOpenBondSettings = onOpenBondSettings,
                    onClearError = onClearError,
                )
            }
            composable("devices") {
                DeviceLinkDevicesScreen(state, connectDevice, onOpenBondSettings, onClearError)
            }
            composable("wifi") {
                DeviceLinkWifiScreen(
                    state, hostReady, ssid, password, security,
                    onRefresh, onStartScan, onConnectWifi, onDisconnectWifi, onForget,
                    onGetOperation, onAckOperation, onSetCredentials,
                    onSelectWifiNetwork, onClearWifiNetworkSelection,
                    { value -> ssid = value },
                    { value -> password = value },
                    { value ->
                        if (value != state.wifiSelection.selectedSecurity) onClearWifiNetworkSelection()
                        security = value
                    },
                    onClearError,
                    { navigateTo("bind") },
                )
            }
        }
    }
}

@Composable
private fun ScreenColumn(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        content = content,
    )
}

@Composable
private fun CurrentDeviceHeader(state: DeviceLinkUiState, hostReady: Boolean) {
    val candidate = state.selectedDeviceAddress?.let { state.knownDevices[it.uppercase(Locale.US)]?.candidate }
        ?: state.devices.firstOrNull {
            it.address.equals(state.selectedDeviceAddress, ignoreCase = true)
        }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Rounded.Bluetooth, contentDescription = null)
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(candidate?.name ?: "Device Link 设备", style = MaterialTheme.typography.titleLarge)
            Text(
                state.selectedDeviceAddress ?: "未选择设备",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                connectionPhaseText(state.connectionPhase),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            candidate?.let {
                Text(
                    "信号 ${it.rssiDbm} dBm · ${if (it.bonded) "已绑定" else "未绑定"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        ConnectionDot(connected = state.connected, ready = hostReady)
    }
    HorizontalDivider()
}

@Composable
private fun DeviceLinkDashboard(
    state: DeviceLinkUiState,
    hostReady: Boolean,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onKeepConnected: (Boolean) -> Unit,
    onOpenHostSettings: () -> Unit,
    onClearError: () -> Unit,
) {
    ScreenColumn {
        CurrentDeviceHeader(state, hostReady)
        if (!hostReady) {
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Bluetooth 不可用", style = MaterialTheme.typography.titleMedium)
                    Text("请授予 Bluetooth 权限并开启适配器。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedButton(onClick = onOpenHostSettings) { Text("打开系统设置") }
                }
            }
        }
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (state.connected) "已连接" else "未连接", style = MaterialTheme.typography.titleMedium)
                Text(state.selectedDeviceAddress ?: "请在连接绑定页选择设备")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = onConnect,
                        enabled = hostReady && !state.busy && !state.connected,
                    ) { Text(if (state.connected) "已连接" else "连接") }
                    val canDisconnect = state.connected ||
                        state.connectionPhase == DeviceConnectionPhase.CONNECTING ||
                        state.connectionPhase == DeviceConnectionPhase.WAITING_FOR_SYSTEM_CONFIRMATION ||
                        state.connectionPhase == DeviceConnectionPhase.WAITING_FOR_DEVICE_CONFIRMATION
                    OutlinedButton(onClick = onDisconnect, enabled = canDisconnect) {
                        Text(if (state.connected) "断开" else "取消")
                    }
                }
                androidx.compose.material3.Switch(
                    checked = state.keepConnected,
                    onCheckedChange = onKeepConnected,
                    enabled = state.keepConnected || (state.connected && !state.busy),
                )
                Text("在后台保持连接", style = MaterialTheme.typography.bodySmall)
            }
        }
        state.wifi?.let { status ->
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Wi-Fi 状态", style = MaterialTheme.typography.titleMedium)
                    Text(wifiStateText(status.state))
                    if (status.profileSsid.isNotEmpty()) Text("配置 SSID：${status.profileSsid.decodeToString()}")
                }
            }
        }
        state.operation?.let { operation ->
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("操作状态", style = MaterialTheme.typography.titleMedium)
                    Text("${operationText(operation.operation)} / ${operationPhaseText(operation.phase)}")
                }
            }
        }
        state.error?.let { ErrorPanel(it, onClearError) }
    }
}

@Composable
private fun DeviceLinkBindingScreen(
    state: DeviceLinkUiState,
    hostReady: Boolean,
    onScan: () -> Unit,
    onConnectDevice: (String) -> Unit,
    onDisconnect: () -> Unit,
    onOpenPairingSettings: () -> Unit,
    onOpenBondSettings: () -> Unit,
    onClearError: () -> Unit,
) {
    ScreenColumn {
        CurrentDeviceHeader(state, hostReady)
        Text("连接与绑定", style = MaterialTheme.typography.headlineSmall)
        Text(
            "扫描全部 Device Link v1 设备，点击设备即可开始连接绑定。",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(onClick = onScan, enabled = hostReady && !state.busy, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Rounded.Bluetooth, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(if (state.deviceScanInProgress) "正在扫描..." else "扫描设备")
        }
        if (state.deviceScanInProgress) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (state.devices.isNotEmpty()) {
            Text("发现 ${state.devices.size} 台设备", style = MaterialTheme.typography.labelLarge)
            DeviceCandidateList(
                candidates = state.devices,
                selectedAddress = state.selectedDeviceAddress,
                busy = state.busy || !hostReady,
                connected = state.connected,
                connectionPhase = state.connectionPhase,
                onSelect = onConnectDevice,
            )
        } else if (!state.deviceScanInProgress) {
            Text("暂无扫描结果", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (state.connectionPhase == DeviceConnectionPhase.CONNECTING ||
            state.connectionPhase == DeviceConnectionPhase.WAITING_FOR_SYSTEM_CONFIRMATION ||
            state.connectionPhase == DeviceConnectionPhase.WAITING_FOR_DEVICE_CONFIRMATION
        ) {
            OutlinedButton(onClick = onDisconnect, modifier = Modifier.fillMaxWidth()) {
                Text("取消连接")
            }
        }
        state.pairing.takeIf { it.phase != V1PairingPhase.IDLE }?.let {
            PairingPanel(it, onOpenPairingSettings, onOpenBondSettings)
        }
        state.error?.let { ErrorPanel(it, onClearError) }
    }
}

@Composable
private fun DeviceLinkDevicesScreen(
    state: DeviceLinkUiState,
    onConnectDevice: (String) -> Unit,
    onOpenBondSettings: () -> Unit,
    onClearError: () -> Unit,
) {
    ScreenColumn {
        CurrentDeviceHeader(state, state.hostReady)
        Text("设备列表", style = MaterialTheme.typography.headlineSmall)
        val knownCandidates = if (state.knownDevices.isNotEmpty()) {
            state.knownDevices.values
                .sortedByDescending { it.lastSeenAtMillis }
                .map { it.candidate }
        } else {
            state.devices
        }
        if (knownCandidates.isEmpty()) {
            Text("请先在连接绑定页扫描设备。", color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            DeviceCandidateList(
                knownCandidates,
                state.selectedDeviceAddress,
                state.busy || !state.hostReady,
                state.connected,
                state.connectionPhase,
                onConnectDevice,
                state.knownDevices,
                state.devices.mapTo(mutableSetOf()) { it.address.uppercase(Locale.US) },
            )
        }
        OutlinedButton(onClick = onOpenBondSettings, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
            Text("在 Bluetooth 设置中更换已绑定设备")
        }
        state.error?.let { ErrorPanel(it, onClearError) }
    }
}

@Composable
private fun DeviceLinkWifiScreen(
    state: DeviceLinkUiState,
    hostReady: Boolean,
    ssid: String,
    password: String,
    security: WifiSecurity,
    onRefresh: () -> Unit,
    onStartScan: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onForget: () -> Unit,
    onGetOperation: () -> Unit,
    onAckOperation: (Long) -> Unit,
    onSetCredentials: (String, String, WifiSecurity) -> Unit,
    onSelectWifiNetwork: (String, WifiSecurity) -> Unit,
    onClearWifiNetworkSelection: () -> Unit,
    onSsidChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    onSecurityChange: (WifiSecurity) -> Unit,
    onClearError: () -> Unit,
    onOpenBinding: () -> Unit,
) {
    ScreenColumn {
        CurrentDeviceHeader(state, hostReady)
        Text("设备 Wi-Fi 管理", style = MaterialTheme.typography.headlineSmall)
        val hasConnection = hostReady && state.connected
        val canOperate = hostReady && state.connected && !state.busy
        if (!hasConnection) {
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("尚未连接设备", style = MaterialTheme.typography.titleMedium)
                    Text("连接设备后才能管理 Wi-Fi。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedButton(onClick = onOpenBinding) { Text("前往连接绑定") }
                }
            }
        } else {
            WifiStatusPanel(state.wifi, state.busy, onRefresh, onConnect, onDisconnect, onForget)
            WifiNetworkPicker(state.wifiSelection, state.busy, onStartScan, onSelectWifiNetwork)
        }
        if (hasConnection) OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Wi-Fi 凭据", style = MaterialTheme.typography.titleMedium)
                Text(
                    "保存成功后，请点击“连接 Wi-Fi”开始连接。",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                val validation = validateWifiCredentials(ssid, password, security)
                OutlinedTextField(
                    value = ssid,
                    onValueChange = {
                        if (it != state.wifiSelection.selectedSsid) onClearWifiNetworkSelection()
                        onSsidChange(it)
                    },
                    label = { Text("SSID") },
                    isError = ssid.isNotEmpty() && validation.ssidError != null,
                    supportingText = if (ssid.isNotEmpty() && validation.ssidError != null) {
                        { Text(validation.ssidError) }
                    } else null,
                    enabled = canOperate,
                    modifier = Modifier.fillMaxWidth().testTag("wifi-ssid"),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(security == WifiSecurity.OPEN, { onSecurityChange(WifiSecurity.OPEN); onPasswordChange("") }, enabled = canOperate, label = { Text("开放网络") })
                    FilterChip(security == WifiSecurity.PERSONAL, { onSecurityChange(WifiSecurity.PERSONAL) }, enabled = canOperate, label = { Text("个人网络") })
                }
                if (security == WifiSecurity.PERSONAL) {
                    OutlinedTextField(
                        password, onValueChange = onPasswordChange, label = { Text("密码") }, singleLine = true,
                        isError = password.isNotEmpty() && validation.passwordError != null,
                        supportingText = if (password.isNotEmpty() && validation.passwordError != null) {
                            { Text(validation.passwordError) }
                        } else null,
                        enabled = canOperate, visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth().testTag("wifi-password"),
                    )
                }
                Button(
                    onClick = { onSetCredentials(ssid, password, security); onPasswordChange("") },
                    enabled = canOperate && validation.valid,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("保存凭据") }
            }
        }
        OperationPanel(
            state.operation,
            state.pendingOperationId,
            state.lastScan,
            state.lastOperation,
            state.busy,
            canOperate,
            onGetOperation,
            onAckOperation,
        )
        state.error?.let { ErrorPanel(it, onClearError) }
    }
}

@Composable
private fun ErrorPanel(error: String, onDismiss: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.Top) {
            Icon(Icons.Rounded.ErrorOutline, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(error, color = MaterialTheme.colorScheme.onErrorContainer)
                TextButton(onClick = onDismiss) { Text("关闭") }
            }
        }
    }
}

@Composable
private fun DeviceCandidateList(
    candidates: List<com.microtech.link.v1.V1DeviceCandidate>,
    selectedAddress: String?,
    busy: Boolean,
    connected: Boolean = false,
    connectionPhase: DeviceConnectionPhase = DeviceConnectionPhase.IDLE,
    onSelect: (String) -> Unit,
    metadata: Map<String, KnownDeviceMetadata> = emptyMap(),
    currentAddresses: Set<String> = emptySet(),
) {
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("可用设备", style = MaterialTheme.typography.titleMedium)
            candidates.forEach { candidate ->
                val normalizedAddress = candidate.address.uppercase(Locale.US)
                val lastSeen = metadata[normalizedAddress]?.lastSeenAtMillis
                val stale = metadata.isNotEmpty() && normalizedAddress !in currentAddresses
                val selected = candidate.address.equals(selectedAddress, ignoreCase = true)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("device-candidate-$normalizedAddress")
                        .clickable(
                            enabled = !busy,
                            role = Role.Button,
                            onClick = { onSelect(candidate.address) },
                        )
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(candidate.name ?: "Device Link v1")
                        Text(
                            "$normalizedAddress  ${candidate.rssiDbm} dBm" +
                                if (candidate.bonded) "  已绑定" else "  未绑定",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (lastSeen != null) {
                            Text(
                                "最后发现：${formatTimestamp(lastSeen)}" +
                                    if (stale) " · RSSI 可能已过期" else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Text(
                        when {
                            selected && connectionPhase == DeviceConnectionPhase.CONNECTING -> "正在连接"
                            selected && (connectionPhase == DeviceConnectionPhase.WAITING_FOR_SYSTEM_CONFIRMATION ||
                                connectionPhase == DeviceConnectionPhase.WAITING_FOR_DEVICE_CONFIRMATION
                            ) -> "正在配对"
                            selected && connected -> "当前设备"
                            selected -> "已选择"
                            else -> "点击连接"
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = if (busy) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                    )
                }
            }
        }
    }
}

private fun formatTimestamp(timestamp: Long): String =
    SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(timestamp))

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
            Text("LE Secure Connections 配对", style = MaterialTheme.typography.titleMedium)
            Text(pairingPhaseText(phase))
            Text(
                when (phase) {
                    V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION ->
                        "Android 可能只在通知栏显示配对请求。请确认数字一致并完成手机端确认，然后在设备上确认相同数字。"
                    V1PairingPhase.AUTHENTICATED -> "安全配对已完成。"
                    V1PairingPhase.FAILED -> pairing.error ?: "配对失败。"
                    V1PairingPhase.OPENING_WINDOW -> "请打开设备的配对窗口。"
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
                    Text("打开 Bluetooth 设置")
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
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onForget: () -> Unit,
) {
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Wifi, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Wi-Fi 状态", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onRefresh, enabled = !busy) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("刷新")
                }
            }
            if (status == null) {
                Text("尚未获取状态", color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Text("状态：${wifiStateText(status.state)}")
                if (status.failure != WifiFailure.NONE) {
                    Text("失败原因：${wifiFailureText(status.failure)}")
                }
                Text("配置 SSID：${status.profileSsid.decodeToString().ifEmpty { "-" }}")
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = onConnect,
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                        ) { Text("连接 Wi-Fi") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = onDisconnect,
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                        ) { Text("断开 Wi-Fi") }
                        OutlinedButton(
                            onClick = onForget,
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                        ) { Text("忘记网络") }
                    }
                }
            }
        }
    }
}

@Composable
private fun WifiNetworkPicker(
    selection: WifiNetworkSelectionState,
    busy: Boolean,
    onScan: () -> Unit,
    onSelect: (String, WifiSecurity) -> Unit,
) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("设备附近的 Wi-Fi", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onScan, enabled = !busy) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "重新扫描 Wi-Fi")
                    Spacer(Modifier.width(4.dp))
                    Text(if (selection.phase == WifiScanPhase.SCANNING) "扫描中" else "扫描")
                }
            }
            when (selection.phase) {
                WifiScanPhase.IDLE -> Text("扫描设备附近可用的 Wi-Fi 网络。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                WifiScanPhase.SCANNING -> {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("设备正在扫描 Wi-Fi 网络...", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                WifiScanPhase.FAILED -> {
                    val reason = selection.failure?.let { "：${wifiFailureText(it)}" } ?: ""
                    Text("Wi-Fi 扫描失败$reason，请重试或手动输入隐藏网络。", color = MaterialTheme.colorScheme.error)
                    if (selection.networks.isNotEmpty()) {
                        Text("上次扫描结果（可能已过期）", style = MaterialTheme.typography.bodySmall)
                        ScanNetworkList(selection.networks)
                    }
                }
                WifiScanPhase.COMPLETE -> {
                    selection.scannedAtMillis?.let { timestamp ->
                        Text(
                            "扫描时间：${SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(timestamp))}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (selection.networks.isEmpty()) {
                        Text("未发现可用网络，可手动输入隐藏网络。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        Text("设备返回的可用网络（最多 5 个）", style = MaterialTheme.typography.bodySmall)
                        selection.networks.forEach { network ->
                            val ssid = network.ssid.decodeToString()
                            val selected = selection.selectedSsid == ssid && selection.selectedSecurity == network.security
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .selectable(
                                        selected = selected,
                                        enabled = !busy,
                                        role = Role.RadioButton,
                                    ) { onSelect(ssid, network.security) },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(
                                    selected = selected,
                                    onClick = null,
                                    enabled = !busy,
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(ssid)
                                    Text(
                                        "${wifiSecurityText(network.security)}  ${network.rssiDbm} dBm",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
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
    canOperate: Boolean,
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
                Text("设备操作", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onGetOperation, enabled = canOperate) {
                    Text("查询")
                }
            }
            if (pendingOperationId != null) {
                Text(
                    "操作已接受（ID $pendingOperationId），正在等待完成",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            operation?.let { record ->
                Text("操作：${operationText(record.operation)}")
                Text("阶段：${operationPhaseText(record.phase)}")
                if (record.phase == OperationPhase.FAILED) {
                    Text("失败原因：${wifiFailureText(record.failure)}")
                }
                if (record.operation == com.microtech.link.v1.Operation.SCAN && record.phase == OperationPhase.SUCCEEDED) {
                    ScanNetworkList(record.networks)
                }
                if (record.phase == OperationPhase.SUCCEEDED || record.phase == OperationPhase.FAILED) {
                    OutlinedButton(
                        onClick = { onAckOperation(record.operationId) },
                        enabled = canOperate,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("确认操作记录（ID ${record.operationId}）")
                    }
                }
            }
            lastScan?.let { scan ->
                Text("网络扫描${if (scan.failure == WifiFailure.NONE) "已完成" else "失败：${wifiFailureText(scan.failure)}"}")
                ScanNetworkList(scan.networks)
            }
            lastOperation?.let { complete ->
                Text(
                    "${operationText(complete.operation)}" +
                        if (complete.failure == WifiFailure.NONE) "成功" else "失败：${wifiFailureText(complete.failure)}",
                )
            }
        }
    }
}

@Composable
private fun ScanNetworkList(networks: List<V1ScanNetwork>) {
    if (networks.isEmpty()) {
        Text("未发现网络", color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    networks.forEach { network ->
        Text(
            "${network.ssid.decodeToString()}  ${wifiSecurityText(network.security)}  ${network.rssiDbm} dBm",
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

private fun connectionPhaseText(phase: DeviceConnectionPhase): String = when (phase) {
    DeviceConnectionPhase.IDLE -> "空闲"
    DeviceConnectionPhase.DEVICE_SELECTED -> "已选择设备"
    DeviceConnectionPhase.CONNECTING -> "正在连接"
    DeviceConnectionPhase.WAITING_FOR_SYSTEM_CONFIRMATION -> "等待手机端确认"
    DeviceConnectionPhase.WAITING_FOR_DEVICE_CONFIRMATION -> "等待设备端确认"
    DeviceConnectionPhase.CONNECTED -> "已连接"
    DeviceConnectionPhase.DISCONNECTING -> "正在断开"
    DeviceConnectionPhase.FAILED -> "连接失败"
}

private fun pairingPhaseText(phase: V1PairingPhase): String = when (phase) {
    V1PairingPhase.IDLE -> "空闲"
    V1PairingPhase.OPENING_WINDOW -> "等待打开配对窗口"
    V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION -> "等待手机与设备确认"
    V1PairingPhase.AUTHENTICATED -> "已认证"
    V1PairingPhase.FAILED -> "配对失败"
}

private fun wifiStateText(state: WifiState): String = when (state) {
    WifiState.UNAVAILABLE -> "不可用"
    WifiState.IDLE -> "空闲"
    WifiState.SCANNING -> "正在扫描"
    WifiState.CONNECTING -> "正在连接"
    WifiState.CONNECTED -> "已连接"
    WifiState.ERROR -> "错误"
}

private fun wifiFailureText(failure: WifiFailure): String = when (failure) {
    WifiFailure.NONE -> "无"
    WifiFailure.AUTHENTICATION -> "认证失败"
    WifiFailure.AP_NOT_FOUND -> "未找到接入点"
    WifiFailure.TIMEOUT -> "超时"
    WifiFailure.LINK_LOST -> "连接丢失"
    WifiFailure.RADIO -> "无线模块异常"
    WifiFailure.STORAGE -> "存储异常"
    WifiFailure.INTERNAL -> "内部错误"
}

private fun operationText(operation: Operation): String = when (operation) {
    Operation.SCAN -> "扫描网络"
    Operation.SET_CREDENTIALS -> "设置凭据"
    Operation.CONNECT -> "连接 Wi-Fi"
    Operation.DISCONNECT -> "断开 Wi-Fi"
    Operation.FORGET -> "忘记网络"
}

private fun operationPhaseText(phase: OperationPhase): String = when (phase) {
    OperationPhase.ACTIVE -> "执行中"
    OperationPhase.SUCCEEDED -> "成功"
    OperationPhase.FAILED -> "失败"
}

private fun wifiSecurityText(security: WifiSecurity): String = when (security) {
    WifiSecurity.OPEN -> "开放网络"
    WifiSecurity.PERSONAL -> "个人网络"
}
