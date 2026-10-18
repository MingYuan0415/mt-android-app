package com.microtech.ui.devicelink

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.microtech.R
import com.microtech.link.v1.WifiSecurity
import com.microtech.ui.theme.DeviceStatusTone
import com.microtech.ui.theme.MicroTechTheme
import com.microtech.ui.theme.deviceStatusColors

private data class DeviceLinkDestination(
    val route: String,
    val label: String,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
)

private val deviceLinkDestinations = listOf(
    DeviceLinkDestination("device", "设备", Icons.Rounded.Devices),
    DeviceLinkDestination("wifi", "Wi-Fi", Icons.Rounded.Wifi),
    DeviceLinkDestination("settings", "设置", Icons.Rounded.Settings),
)

@OptIn(ExperimentalMaterial3Api::class)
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
    val hostReady = hostState.bluetoothPermissionGranted && hostState.bluetoothEnabled
    val navController = rememberNavController()
    val currentRoute = navController.currentBackStackEntryAsState().value?.destination?.route
    var pickerOpen by remember { mutableStateOf(false) }
    var pickerAutoScan by remember { mutableStateOf(false) }

    val connectDevice: (String) -> Unit = onConnectDevice ?: { address ->
        onSelectDevice(address)
        onConnectSelected()
    }
    val openPicker: (Boolean) -> Unit = { autoScan ->
        pickerAutoScan = autoScan
        pickerOpen = true
    }
    val navigateTo: (String) -> Unit = { route ->
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 600.dp
        if (wide && hostReady) {
            Row(Modifier.fillMaxSize()) {
                NavigationRail(
                    modifier = Modifier
                        .fillMaxHeight()
                        .width(80.dp),
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    header = {
                        Icon(
                            painterResource(R.drawable.ic_brand_mark),
                            contentDescription = "MicroTech",
                            modifier = Modifier
                                .padding(top = 12.dp, bottom = 8.dp)
                                .size(32.dp),
                        )
                    },
                ) {
                    Spacer(Modifier.weight(1f))
                    deviceLinkDestinations.forEach { destination ->
                        NavigationRailItem(
                            modifier = Modifier.testTag("nav-${destination.route}"),
                            selected = currentRoute == destination.route,
                            onClick = { navigateTo(destination.route) },
                            icon = { Icon(destination.icon, contentDescription = destination.label) },
                            label = { Text(destination.label) },
                        )
                    }
                    Spacer(Modifier.weight(1f))
                }
                DeviceLinkScaffold(
                    modifier = Modifier.weight(1f),
                    state = state,
                    hostReady = hostReady,
                    hostState = hostState,
                    currentRoute = currentRoute,
                    showBottomBar = false,
                    onOpenHostSettings = onOpenHostSettings,
                    onOpenPicker = openPicker,
                    onClearError = onClearError,
                    onNavigate = navigateTo,
                ) {
                    DeviceLinkNavHost(
                        navController = navController,
                        state = state,
                        hostReady = hostReady,
                        onOpenPicker = openPicker,
                        onConnect = onConnect,
                        onDisconnectSession = onDisconnectSession,
                        onKeepConnected = onKeepConnected,
                        onOpenPairingSettings = onOpenPairingSettings,
                        onOpenBondSettings = onOpenBondSettings,
                        onOpenHostSettings = onOpenHostSettings,
                        onRefresh = onRefresh,
                        onStartScan = onStartScan,
                        onConnectWifi = onConnectWifi,
                        onDisconnectWifi = onDisconnectWifi,
                        onForget = onForget,
                        onGetOperation = onGetOperation,
                        onAckOperation = onAckOperation,
                        onSetCredentials = onSetCredentials,
                        onSelectWifiNetwork = onSelectWifiNetwork,
                        onClearWifiNetworkSelection = onClearWifiNetworkSelection,
                        navigateTo = navigateTo,
                    )
                }
            }
        } else {
            DeviceLinkScaffold(
                state = state,
                hostReady = hostReady,
                hostState = hostState,
                currentRoute = currentRoute,
                showBottomBar = hostReady,
                onOpenHostSettings = onOpenHostSettings,
                onOpenPicker = openPicker,
                onClearError = onClearError,
                onNavigate = navigateTo,
            ) {
                DeviceLinkNavHost(
                    navController = navController,
                    state = state,
                    hostReady = hostReady,
                    onOpenPicker = openPicker,
                    onConnect = onConnect,
                    onDisconnectSession = onDisconnectSession,
                    onKeepConnected = onKeepConnected,
                    onOpenPairingSettings = onOpenPairingSettings,
                    onOpenBondSettings = onOpenBondSettings,
                    onOpenHostSettings = onOpenHostSettings,
                    onRefresh = onRefresh,
                    onStartScan = onStartScan,
                    onConnectWifi = onConnectWifi,
                    onDisconnectWifi = onDisconnectWifi,
                    onForget = onForget,
                    onGetOperation = onGetOperation,
                    onAckOperation = onAckOperation,
                    onSetCredentials = onSetCredentials,
                    onSelectWifiNetwork = onSelectWifiNetwork,
                    onClearWifiNetworkSelection = onClearWifiNetworkSelection,
                    navigateTo = navigateTo,
                )
            }
        }
    }

    if (pickerOpen) {
        DevicePickerSheet(
            state = state,
            hostReady = hostReady,
            autoScanOnOpen = pickerAutoScan,
            onDismiss = {
                pickerOpen = false
                pickerAutoScan = false
            },
            onStartDeviceScan = onStartDeviceScan,
            onConnectDevice = { address ->
                pickerOpen = false
                pickerAutoScan = false
                connectDevice(address)
                navigateTo("device")
            },
            onOpenBondSettings = onOpenBondSettings,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DeviceLinkScaffold(
    state: DeviceLinkUiState,
    hostReady: Boolean,
    hostState: DeviceLinkHostState,
    currentRoute: String?,
    showBottomBar: Boolean,
    onOpenHostSettings: () -> Unit,
    onOpenPicker: (Boolean) -> Unit,
    onClearError: () -> Unit,
    onNavigate: (String) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Scaffold(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Column {
                TopAppBar(
                    title = {
                        Column {
                            Text("MicroTech", style = MaterialTheme.typography.titleLarge)
                            Text(
                                "设备连接",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    actions = {
                        if (hostReady) {
                            DeviceSwitcherChip(
                                state = state,
                                hostReady = hostReady,
                                onClick = { onOpenPicker(false) },
                            )
                            Spacer(Modifier.width(12.dp))
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background,
                    ),
                )
                BusyBar(visible = hostReady && state.busy)
            }
        },
        bottomBar = {
            if (showBottomBar) {
                NavigationBar {
                    deviceLinkDestinations.forEach { destination ->
                        NavigationBarItem(
                            modifier = Modifier.testTag("nav-${destination.route}"),
                            selected = currentRoute == destination.route,
                            onClick = { onNavigate(destination.route) },
                            icon = { Icon(destination.icon, contentDescription = destination.label) },
                            label = { Text(destination.label) },
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            if (!hostReady) {
                BluetoothGateScreen(
                    hostState = hostState,
                    onOpenHostSettings = onOpenHostSettings,
                    modifier = Modifier.weight(1f),
                )
            } else {
                if (shouldShowErrorBanner(state)) {
                    Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        ErrorBanner(
                            message = state.error.orEmpty(),
                            onDismiss = onClearError,
                        )
                    }
                }
                if (currentRoute == "wifi" && shouldShowPairingNotice(state)) {
                    val pairing = pairingPresentation(state.pairing, state.connectionPhase)
                    PairingNoticeBar(
                        title = pairing?.title ?: "等待配对确认",
                        onView = { onNavigate("device") },
                    )
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    content()
                }
            }
        }
    }
}

@Composable
private fun DeviceLinkNavHost(
    navController: NavHostController,
    state: DeviceLinkUiState,
    hostReady: Boolean,
    onOpenPicker: (Boolean) -> Unit,
    onConnect: () -> Unit,
    onDisconnectSession: () -> Unit,
    onKeepConnected: (Boolean) -> Unit,
    onOpenPairingSettings: () -> Unit,
    onOpenBondSettings: () -> Unit,
    onOpenHostSettings: () -> Unit,
    onRefresh: () -> Unit,
    onStartScan: () -> Unit,
    onConnectWifi: () -> Unit,
    onDisconnectWifi: () -> Unit,
    onForget: () -> Unit,
    onGetOperation: () -> Unit,
    onAckOperation: (Long) -> Unit,
    onSetCredentials: (String, String, WifiSecurity) -> Unit,
    onSelectWifiNetwork: (String, WifiSecurity) -> Unit,
    onClearWifiNetworkSelection: () -> Unit,
    navigateTo: (String) -> Unit,
) {
    NavHost(
        navController = navController,
        startDestination = "device",
        modifier = Modifier.fillMaxSize(),
    ) {
        composable("device") {
            DeviceOverviewScreen(
                state = state,
                hostReady = hostReady,
                onOpenPicker = onOpenPicker,
                onConnect = onConnect,
                onDisconnectSession = onDisconnectSession,
                onNavigateWifi = { navigateTo("wifi") },
                onNavigateSettings = { navigateTo("settings") },
                onKeepConnected = onKeepConnected,
                onOpenPairingSettings = onOpenPairingSettings,
                onOpenBondSettings = onOpenBondSettings,
            )
        }
        composable("wifi") {
            DeviceWifiScreen(
                state = state,
                hostReady = hostReady,
                onOpenPicker = { onOpenPicker(true) },
                onConnect = onConnect,
                onCancelConnection = onDisconnectSession,
                onRefresh = onRefresh,
                onStartScan = onStartScan,
                onConnectWifi = onConnectWifi,
                onDisconnectWifi = onDisconnectWifi,
                onForget = onForget,
                onSetCredentials = onSetCredentials,
                onSelectWifiNetwork = onSelectWifiNetwork,
                onClearWifiNetworkSelection = onClearWifiNetworkSelection,
                onOpenDiagnostics = { navigateTo("settings") },
            )
        }
        composable("settings") {
            DeviceSettingsScreen(
                state = state,
                hostReady = hostReady,
                onOpenPicker = { onOpenPicker(false) },
                onOpenHostSettings = onOpenHostSettings,
                onOpenBondSettings = onOpenBondSettings,
                onOpenPairingSettings = onOpenPairingSettings,
                onRetryConnection = onConnect,
                onRefresh = onRefresh,
                onGetOperation = onGetOperation,
                onAckOperation = onAckOperation,
            )
        }
    }
}

@Composable
private fun DeviceSwitcherChip(
    state: DeviceLinkUiState,
    hostReady: Boolean,
    onClick: () -> Unit,
) {
    val candidate = selectedCandidate(state)
    val tone = when {
        !hostReady -> DeviceStatusTone.FAULT
        state.connectionPhase == DeviceConnectionPhase.CONNECTING ||
            state.connectionPhase == DeviceConnectionPhase.WAITING_FOR_SYSTEM_CONFIRMATION ||
            state.connectionPhase == DeviceConnectionPhase.WAITING_FOR_DEVICE_CONFIRMATION ->
            DeviceStatusTone.WORKING
        state.connectionPhase == DeviceConnectionPhase.FAILED -> DeviceStatusTone.FAULT
        state.connected -> DeviceStatusTone.CONNECTED
        else -> DeviceStatusTone.IDLE
    }
    val dotColor = deviceStatusColors(tone).content
    Surface(
        modifier = Modifier
            .widthIn(max = 176.dp)
            .heightIn(min = 48.dp)
            .clip(CircleShape)
            .testTag("device-switcher")
            .clickable(role = Role.Button, onClick = onClick),
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Text(
                text = if (state.selectedDeviceAddress == null) {
                    "选择设备"
                } else {
                    deviceDisplayName(candidate)
                },
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 120.dp),
            )
        }
    }
}

@Composable
private fun PairingNoticeBar(
    title: String,
    onView: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .testTag("pairing-notice"),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, top = 6.dp, end = 4.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.Bluetooth, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(title, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            TextButton(onClick = onView) { Text("查看") }
        }
    }
}

@Composable
private fun BluetoothGateScreen(
    hostState: DeviceLinkHostState,
    onOpenHostSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val permissionMissing = !hostState.bluetoothPermissionGranted
    Box(
        modifier = modifier
            .fillMaxSize()
            .testTag("host-gate")
            .verticalScroll(rememberScrollState()),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 520.dp)
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Image(
                painter = painterResource(R.drawable.ic_brand_mark),
                contentDescription = null,
                modifier = Modifier.size(72.dp),
            )
            Text(
                if (permissionMissing) "需要蓝牙权限" else "蓝牙已关闭",
                style = MaterialTheme.typography.headlineSmall,
            )
            Text(
                when {
                    permissionMissing && hostState.shouldOpenPermissionSettings ->
                        "权限已被拒绝，请在应用设置中重新允许附近设备权限。"
                    permissionMissing ->
                        "MicroTech 需要使用附近的设备权限来发现并连接你的设备。如果系统没有弹出请求，请打开应用设置。"
                    else -> "请开启蓝牙，然后返回 App 继续。"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    GateStep(
                        done = hostState.bluetoothPermissionGranted,
                        text = "允许附近设备权限",
                    )
                    GateStep(done = hostState.bluetoothEnabled, text = "开启蓝牙")
                }
            }
            Button(
                onClick = onOpenHostSettings,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("host-settings-action"),
            ) {
                Icon(Icons.Rounded.VerifiedUser, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(
                    if (permissionMissing) {
                        "打开应用设置"
                    } else {
                        "打开蓝牙设置"
                    },
                )
            }
            Text(
                "权限被拒绝后，需要在系统设置中重新允许。配对期间切换到系统设置不会中断本次配对。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun GateStep(done: Boolean, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(20.dp)
                .clip(CircleShape)
                .background(
                    if (done) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHighest
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Rounded.VerifiedUser,
                contentDescription = null,
                tint = if (done) MaterialTheme.colorScheme.onPrimary else Color.Transparent,
                modifier = Modifier.size(14.dp),
            )
        }
        Spacer(Modifier.width(10.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Preview(name = "应用壳层 · 手机", showBackground = true, widthDp = 390, heightDp = 844)
@Composable
private fun DeviceLinkShellPhonePreview() {
    MicroTechTheme {
        DeviceLinkHomeScreen(
            state = DeviceLinkUiState(),
            hostState = DeviceLinkHostState(true, true),
            onOpenHostSettings = {},
            onOpenBondSettings = {},
            onConnect = {},
            onSelectDevice = {},
            onRefresh = {},
            onStartScan = {},
            onConnectWifi = {},
            onDisconnectWifi = {},
            onForget = {},
            onGetOperation = {},
            onAckOperation = {},
            onSetCredentials = { _, _, _ -> },
            onClearError = {},
        )
    }
}

@Preview(name = "应用壳层 · 宽屏", showBackground = true, widthDp = 840, heightDp = 900)
@Composable
private fun DeviceLinkShellWidePreview() {
    MicroTechTheme {
        DeviceLinkHomeScreen(
            state = DeviceLinkUiState(),
            hostState = DeviceLinkHostState(true, true),
            onOpenHostSettings = {},
            onOpenBondSettings = {},
            onConnect = {},
            onSelectDevice = {},
            onRefresh = {},
            onStartScan = {},
            onConnectWifi = {},
            onDisconnectWifi = {},
            onForget = {},
            onGetOperation = {},
            onAckOperation = {},
            onSetCredentials = { _, _, _ -> },
            onClearError = {},
        )
    }
}
