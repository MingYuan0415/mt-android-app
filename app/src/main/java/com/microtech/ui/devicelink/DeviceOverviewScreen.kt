package com.microtech.ui.devicelink

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.microtech.R
import com.microtech.link.stream.StreamPurpose
import com.microtech.link.v1.WifiState
import com.microtech.session.*
import com.microtech.ui.theme.DeviceStatusTone
import com.microtech.ui.theme.deviceStatusColors

@Composable
internal fun DeviceOverviewScreen(
    state: DeviceLinkSessionState,
    ready: Boolean,
    discover: () -> Unit,
    connect: () -> Unit,
    cancel: () -> Unit,
    settings: () -> Unit,
    replace: () -> Unit,
    wifi: () -> Unit,
    connectSaved: () -> Unit,
    query: () -> Unit,
    files: () -> Unit,
    wallpaper: () -> Unit,
    sharing: NetworkSharingActions?,
    openSharing: () -> Unit,
    info: () -> Unit,
) {
    if (state.selectedDeviceAddress == null) {
        Page("device-screen", Scene.WELCOME,
            if (state.bondReplacementInProgress) stringResource(R.string.rebind) else stringResource(R.string.welcome),
            if (state.bondReplacementInProgress) stringResource(R.string.rebind_hint)
            else stringResource(R.string.welcome_hint), hero = true) {
            if (!ready) Hint(stringResource(R.string.grant_hint), centered = true)
            else Spacer(Modifier.height(12.dp))
            Primary(stringResource(R.string.add_device), "add-device", onClick = discover)
            PairingHelp()
        }
        return
    }
    val connection = connectionPresentation(state, ready)
    val pairing = pairingPresentation(state.pairing, state.connectionPhase)
    val name = selectedDeviceLabel(state)
    val waiting = connection.canCancel
    val connected = state.canControlDevice && ready
    val supportsSharing = state.streamInfo?.supports(StreamPurpose.NETWORK) == true && sharing != null
    val scene = when {
        connected -> Scene.DEVICE
        waiting -> Scene.PAIR
        state.connectionPhase == DeviceConnectionPhase.FAILED -> Scene.TROUBLE
        else -> Scene.DEVICE
    }
    Page("device-screen", scene, hero = true) {
        TextButton(discover, Modifier.testTag("device-switcher"), enabled = !waiting && !state.busy) {
            Text(name, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onBackground)
            Icon(Icons.Rounded.ExpandMore, stringResource(R.string.switch_device))
        }
        val status = deviceStatusColors(if (connected) DeviceStatusTone.CONNECTED else connection.tone)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Icons.Rounded.Bluetooth, null, Modifier.size(18.dp), tint = status.content)
            Text(if (connected) stringResource(R.string.bluetooth_connected) else connection.phaseLabel, color = status.content)
        }
        if (!connected) {
            val stale = pairing?.settingsAction == PairingSettingsAction.RECOVER_BOND
            if (pairing != null) Hint(pairing.body, centered = true)
            when {
                stale -> {
                    var confirm by remember { mutableStateOf(false) }
                    Primary(stringResource(R.string.replace), "recover-bond") { confirm = true }
                    if (confirm) ReplaceBondDialog({ confirm = false }, replace)
                }
                waiting -> {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Link(stringResource(R.string.cancel), "cancel-connection", onClick = cancel)
                }
                else -> Primary(if (ready) connection.primaryLabel else stringResource(R.string.enable_bluetooth), "connect", !state.busy, connect)
            }
            if (pairing?.settingsAction == PairingSettingsAction.OPEN_SETTINGS) {
                Link(stringResource(R.string.system_bluetooth), "pairing-settings", onClick = settings)
            }
            if (state.lastScan != null || state.wifiSelection.networks.isNotEmpty()) {
                Link(stringResource(R.string.history), "nav-wifi", onClick = wifi)
            }
        } else {
            val network = wifiPresentation(state.wifi)
            if (!state.recoveryRequired && (state.operationPhase != DeviceOperationPhase.IDLE || state.provisioning?.running == true)) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Hint(stringResource(R.string.query_progress))
            }
            when {
                state.recoveryRequired -> Recovery(state, query)
                state.provisioning != null -> Primary(if (state.provisioning.running) stringResource(R.string.see_progress)
                    else stringResource(R.string.see_result), "nav-wifi", onClick = wifi)
                !supportsSharing && (network.action == WifiStatusAction.SCAN_NETWORKS ||
                    network.action == WifiStatusAction.CONFIGURE_NETWORK) ->
                    Primary(stringResource(R.string.setup_wifi), "nav-wifi", state.canStartWifi, wifi)
                else -> {
                    if (network.action == WifiStatusAction.CONNECT_SAVED || network.action == WifiStatusAction.RETRY_CONNECTION) {
                        Primary(stringResource(R.string.connect_saved), "connect-saved", state.canStartWifi, connectSaved)
                    }
                    Panel {
                        Item(stringResource(R.string.wifi), Icons.Rounded.Wifi, networkSummary(state), "nav-wifi", onClick = wifi)
                        if (supportsSharing) SharingEntry(requireNotNull(sharing), openSharing)
                    }
                }
            }
        }
        Panel {
            if (connected && supportsSharing && (state.recoveryRequired || state.provisioning != null)) {
                SharingEntry(requireNotNull(sharing), openSharing)
            }
            if (connected && state.streamInfo?.supportsWallpaper == true) {
                Item(stringResource(R.string.wallpaper), Icons.Rounded.Wallpaper,
                    tag = "nav-wallpaper", onClick = wallpaper)
            }
            if (connected && state.streamInfo?.supports(StreamPurpose.FILES) == true) {
                Item(stringResource(R.string.file_transfer), Icons.Rounded.Folder, tag = "nav-files", onClick = files)
            }
            Item(stringResource(R.string.info), Icons.Rounded.Info, tag = "device-info", onClick = info)
        }
    }
}

@Composable
private fun SharingEntry(sharing: NetworkSharingActions, openSharing: () -> Unit) {
    val current by sharing.state.collectAsStateWithLifecycle()
    Item(stringResource(R.string.share_internet), Icons.Rounded.Public,
        current.error ?: sharingSummary(current), "nav-sharing", onClick = openSharing)
}

@Composable
internal fun networkSummary(state: DeviceLinkSessionState): String {
    val wifi = wifiPresentation(state.wifi)
    val saved = wifi.ssid ?: return wifi.title
    return if (state.wifi?.state == WifiState.CONNECTED) stringResource(R.string.connected_saved, saved)
    else listOfNotNull(wifi.title, saved, wifi.detail).joinToString(" · ")
}
