package com.microtech.ui.devicelink

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun DeviceLinkApp(
    viewModel: DeviceLinkViewModel,
    hostState: DeviceLinkHostState = DeviceLinkHostState(),
    onOpenHostSettings: () -> Unit = {},
    onOpenBondSettings: () -> Unit = {},
    onOpenPairingSettings: () -> Unit = {},
) {
    LaunchedEffect(hostState.bluetoothPermissionGranted, hostState.bluetoothEnabled) {
        viewModel.onHostStateChanged(hostState)
    }
    val state by viewModel.state.collectAsStateWithLifecycle()
    DeviceLinkHomeScreen(
        state = state,
        hostState = hostState,
        onOpenHostSettings = onOpenHostSettings,
        onOpenBondSettings = {
            viewModel.beginBondReplacement()
            onOpenBondSettings()
        },
        onOpenPairingSettings = onOpenPairingSettings,
        onConnect = viewModel::connect,
        onSelectDevice = viewModel::selectDevice,
        onRefresh = viewModel::refresh,
        onStartScan = viewModel::startScan,
        onConnectWifi = viewModel::connectWifi,
        onDisconnectWifi = viewModel::disconnectWifi,
        onForget = viewModel::forget,
        onGetOperation = viewModel::getOperation,
        onAckOperation = viewModel::ackOperation,
        onSetCredentials = { ssid, password, security ->
            viewModel.setCredentials(ssid, password, security)
        },
        onClearError = viewModel::clearError,
    )
}
