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
import com.microtech.BuildConfig
import com.microtech.R
import com.microtech.link.v1.OperationPhase
import com.microtech.link.v1.WifiFailure
import com.microtech.session.*

@Composable
internal fun DeviceSettingsScreen(state: DeviceLinkSessionState, go: (String) -> Unit,
    keep: (Boolean) -> Unit, bluetooth: () -> Unit, replace: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    Page("settings-screen") {
        GroupTitle(stringResource(R.string.preferences))
        Panel {
            if (state.connected) {
                ToggleRow(stringResource(R.string.keep), state.keepConnected, "keep-connected-switch",
                    enabled = state.keepConnected || !state.busy, detail = stringResource(R.string.keep_hint), change = keep)
            }
            Item(stringResource(R.string.system_bluetooth), Icons.Rounded.Bluetooth, onClick = bluetooth)
        }
        GroupTitle(stringResource(R.string.device))
        Panel {
            Item(stringResource(R.string.info), Icons.Rounded.Info, tag = "info", onClick = { go("info") })
            Item(stringResource(R.string.diagnostics), Icons.Rounded.Troubleshoot, tag = "diagnostics", onClick = { go("diagnostics") })
            Item(stringResource(R.string.replace), Icons.Rounded.Sync, tag = "replace", enabled = !state.busy) { confirm = true }
        }
        Panel { Item(stringResource(R.string.about), Icons.Rounded.FavoriteBorder, BuildConfig.VERSION_NAME, "about") { go("about") } }
    }
    if (confirm) ReplaceBondDialog({ confirm = false }, replace)
}

@Composable
internal fun ReplaceBondDialog(dismiss: () -> Unit, replace: () -> Unit) {
    ConfirmDialog(stringResource(R.string.replace), stringResource(R.string.replace_hint),
        stringResource(R.string.open_settings), dismiss, onConfirm = replace)
}

@Composable
internal fun About() {
    Page("about", Scene.WELCOME, stringResource(R.string.app_name),
        stringResource(R.string.version, BuildConfig.VERSION_NAME), hero = true) {
        Hint(stringResource(R.string.about_hint), centered = true)
    }
}

@Composable
internal fun DeviceInfo(state: DeviceLinkSessionState, disconnect: () -> Unit) {
    Page("info", Scene.DEVICE, if (state.selectedDeviceAddress == null) stringResource(R.string.no_selection)
        else deviceDisplayName(selectedCandidate(state))) {
        Panel {
            Item(stringResource(R.string.bluetooth), Icons.Rounded.Bluetooth, connectionPhaseLabel(state.connectionPhase))
            state.selectedDeviceAddress?.let { Item(stringResource(R.string.address), Icons.Rounded.Tag, it) }
            firmwareLabel(state.info)?.let { Item(it, Icons.Rounded.Memory) }
            if (state.connected) Item(stringResource(R.string.wifi), Icons.Rounded.Wifi, networkSummary(state))
        }
        if (state.connected) Link(stringResource(R.string.disconnect), "disconnect", onClick = disconnect)
    }
}

@Composable
internal fun Diagnostics(state: DeviceLinkSessionState, refresh: () -> Unit, query: () -> Unit, ack: (Long) -> Unit) {
    val enabled = state.connected && !state.busy
    Page("diagnostics-screen") {
        GroupTitle(stringResource(R.string.connection))
        Panel {
            Item(connectionPhaseLabel(state.connectionPhase), Icons.Rounded.Bluetooth, pairingPhaseLabel(state.pairing.phase))
            state.error?.let { Item(stringResource(R.string.last_error), Icons.Rounded.ErrorOutline, it) }
            Item(stringResource(R.string.refresh), Icons.Rounded.Refresh, tag = "refresh", enabled = enabled, onClick = refresh)
        }
        GroupTitle(stringResource(R.string.operations))
        Panel {
            operationActivity(state)?.let { Item(it.label, Icons.Rounded.Schedule) }
            state.pendingOperationId?.let { Item(stringResource(R.string.pending_id), Icons.Rounded.Tag, it.toString()) }
            state.operation?.let { record ->
                Item(operationLabel(record.operation), Icons.Rounded.History,
                    "#${record.operationId} · ${operationPhaseLabel(record.phase)}")
                if (record.phase != OperationPhase.ACTIVE) {
                    Item(stringResource(R.string.ack), Icons.Rounded.Done, tag = "ack-operation", enabled = enabled) { ack(record.operationId) }
                }
            }
            state.lastOperation?.let {
                Item(stringResource(R.string.recent), Icons.Rounded.History, operationLabel(it.operation) + " · " +
                    if (it.failure == WifiFailure.NONE) stringResource(R.string.ok) else wifiFailureLabel(it.failure))
            }
            state.lastScan?.let {
                Item(stringResource(R.string.last_scan), Icons.Rounded.Wifi, if (it.failure == WifiFailure.NONE)
                    stringResource(R.string.network_count, it.networks.size) else wifiFailureLabel(it.failure))
            }
            Item(stringResource(R.string.query), Icons.Rounded.Search, tag = "query-operation", enabled = enabled, onClick = query)
        }
    }
}
