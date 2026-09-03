package com.microtech.ui.devicelink

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun DeviceLinkApp(
    session: DeviceLinkSessionRepository?,
    hostState: DeviceLinkHostState = DeviceLinkHostState(),
    onOpenHostSettings: () -> Unit = {},
    onOpenBondSettings: () -> Unit = {},
    onOpenPairingSettings: () -> Unit = {},
    onSetKeepConnected: ((Boolean) -> Unit)? = null,
    sessionUnavailableMessage: String? = null,
    onRetrySession: () -> Unit = {},
) {
    LaunchedEffect(hostState.bluetoothPermissionGranted, hostState.bluetoothEnabled) {
        session?.onHostStateChanged(hostState)
    }
    val state by session?.state?.collectAsStateWithLifecycle()
        ?: androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(DeviceLinkUiState()) }
    if (session == null) {
        Column(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            if (sessionUnavailableMessage == null) CircularProgressIndicator()
            Text(
                sessionUnavailableMessage ?: "正在启动 Device Link 会话…",
                modifier = Modifier.padding(top = 16.dp, bottom = 8.dp),
                style = MaterialTheme.typography.bodyLarge,
            )
            if (sessionUnavailableMessage != null) {
                Button(onClick = onRetrySession) { Text("重试") }
            }
        }
        return
    }
    DeviceLinkHomeScreen(
        state = state,
        hostState = hostState,
        onOpenHostSettings = onOpenHostSettings,
        onOpenBondSettings = {
            session.beginBondReplacement()
            onOpenBondSettings()
        },
        onOpenPairingSettings = onOpenPairingSettings,
        onConnect = session::connectSelected,
        onSelectDevice = session::selectDevice,
        onConnectDevice = session::connect,
        onConnectWifi = session::connectWifi,
        onDisconnectWifi = session::disconnectWifi,
        onForget = session::forget,
        onGetOperation = session::getOperation,
        onAckOperation = session::ackOperation,
        onStartDeviceScan = session::startDeviceScan,
        onConnectSelected = session::connectSelected,
        onRefresh = session::refresh,
        onStartScan = session::startWifiScan,
        onSelectWifiNetwork = session::selectWifiNetwork,
        onClearWifiNetworkSelection = session::clearWifiNetworkSelection,
        onKeepConnected = { enabled ->
            onSetKeepConnected?.invoke(enabled) ?: session.setKeepConnected(enabled)
        },
        onDisconnectSession = session::disconnect,
        onSetCredentials = { ssid, password, security ->
            session.setCredentials(ssid, password, security)
        },
        onClearError = session::clearError,
    )
}
