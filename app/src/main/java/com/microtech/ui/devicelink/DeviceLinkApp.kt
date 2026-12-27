package com.microtech.ui.devicelink

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.microtech.R
import com.microtech.session.DeviceLinkHostState
import com.microtech.session.DeviceLinkSessionRepository
import com.microtech.session.DeviceLinkSessionState

@Composable
fun DeviceLinkApp(
    session: DeviceLinkSessionRepository?,
    hostState: DeviceLinkHostState = DeviceLinkHostState(),
    onOpenHostSettings: () -> Unit = {},
    onOpenBondSettings: () -> Unit = {},
    onOpenPairingSettings: () -> Unit = {},
    onSetWeatherSharing: ((String, Boolean) -> Unit)? = null,
    onSetKeepConnected: ((Boolean) -> Unit)? = null,
    onChooseUpload: () -> Unit = {},
    onWallpaperPicker: (String?) -> Unit = {},
    sessionUnavailableMessage: String? = null,
    onRetrySession: () -> Unit = {},
) {
    LaunchedEffect(hostState.bluetoothPermissionGranted, hostState.bluetoothEnabled) {
        session?.onHostStateChanged(hostState)
    }
    val state by session?.state?.collectAsStateWithLifecycle()
        ?: remember { mutableStateOf(DeviceLinkSessionState()) }
    val pages = rememberSaveableStateHolder()
    if (session == null || state.sessionUnavailable) {
        LaunchedEffect(state.sessionUnavailable) { if (state.sessionUnavailable) pages.removeState("pages") }
        SessionLoadingScreen(
            message = if (session == null) sessionUnavailableMessage else stringResource(R.string.stopped),
            onRetry = if (session == null) onRetrySession else session::retrySession,
        )
        return
    }
    // The activity unbinds while system settings cover it. Preserve navigation, never passwords.
    pages.SaveableStateProvider("pages") {
        val displayed = state
        fun samePairing(): Boolean {
            val current = session.state.value
            return displayed.selectedDeviceAddress == current.selectedDeviceAddress &&
                displayed.pairing.authorizationId == current.pairing.authorizationId
        }
        DeviceLinkHomeScreen(
            state = displayed,
            hostState = hostState,
            onOpenHostSettings = onOpenHostSettings,
            onOpenBondSettings = {
                session.beginBondReplacement()
                onOpenBondSettings()
            },
            onOpenPairingSettings = onOpenPairingSettings,
            onConnect = session::connectSelected,
            onConnectDevice = session::connect,
            onConnectWifi = { if (samePairing()) session.connectWifi() },
            onDisconnectWifi = { if (samePairing()) session.disconnectWifi() },
            onForget = { if (samePairing()) session.forget() },
            onGetOperation = session::getOperation,
            onAckOperation = session::ackOperation,
            onStartDeviceScan = session::startDeviceScan,
            onRefresh = session::refresh,
            onTestStream = session::testStream,
            files = session.files,
            onWallpaperPicker = onWallpaperPicker,
            sharing = session.network,
            onChooseUpload = { if (samePairing()) onChooseUpload() },
            onStartScan = { if (samePairing()) session.startWifiScan() },
            onSelectWifiNetwork = { ssid, security -> if (samePairing()) session.selectWifiNetwork(ssid, security) },
            onClearWifiNetworkSelection = session::clearWifiNetworkSelection,
            onRetryWeather = session::retryWeather,
            onWeatherSharing = { address, enabled ->
                if (samePairing()) (onSetWeatherSharing ?: session::setWeatherSharing)(address, enabled)
            },
            onKeepConnected = { enabled ->
                if (samePairing()) (onSetKeepConnected ?: session::setKeepConnected)(enabled)
            },
            onDisconnectSession = session::disconnect,
            onProvisionWifi = { ssid, password, security, switching ->
                samePairing() && session.provisionWifi(ssid, password, security, switching)
            },
            onDismissProvision = session::dismissProvision,
            onClearError = session::clearError,
        )
    }
}

@Composable
private fun SessionLoadingScreen(
    message: String?,
    onRetry: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp)
            .testTag("session-loading"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Image(
            painter = painterResource(R.drawable.ic_brand_mark),
            contentDescription = null,
            modifier = Modifier.size(64.dp),
        )
        if (message == null) {
            CircularProgressIndicator(modifier = Modifier.padding(top = 20.dp))
            Text(
                stringResource(R.string.loading_service),
                modifier = Modifier.padding(top = 16.dp),
                style = MaterialTheme.typography.bodyLarge,
            )
        } else {
            Text(
                stringResource(R.string.failed_service),
                modifier = Modifier.padding(top = 20.dp),
                style = MaterialTheme.typography.titleLarge,
            )
            Text(
                message,
                modifier = Modifier.padding(top = 8.dp, bottom = 16.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Button(
                onClick = onRetry,
                modifier = Modifier.testTag("session-retry"),
            ) { Text(stringResource(R.string.retry_service)) }
        }
    }
}
