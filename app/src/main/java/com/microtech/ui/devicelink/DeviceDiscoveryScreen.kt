package com.microtech.ui.devicelink

import androidx.compose.foundation.clickable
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.microtech.R
import com.microtech.link.v1.V1DeviceCandidate
import com.microtech.session.*

@Composable
internal fun DeviceDiscoveryScreen(
    state: DeviceLinkSessionState,
    host: DeviceLinkHostState,
    request: () -> Unit,
    scan: () -> Unit,
    select: (String) -> Unit,
) {
    if (!host.bluetoothEnabled || !host.bluetoothPermissionGranted) {
        val missing = !host.bluetoothPermissionGranted
        Page("host-gate", Scene.PAIR, if (missing) stringResource(R.string.permission) else stringResource(R.string.bluetooth_off),
            if (missing) stringResource(R.string.permission_hint)
            else stringResource(R.string.bluetooth_hint), hero = true) {
            Primary(when {
                !missing -> stringResource(R.string.enable_bluetooth)
                host.shouldOpenPermissionSettings -> stringResource(R.string.open_app_settings)
                else -> stringResource(R.string.grant)
            }, "host-settings-action", onClick = request)
        }
        return
    }
    var started by rememberSaveable { mutableStateOf(false) }
    var switching by remember { mutableStateOf<V1DeviceCandidate?>(null) }
    val scanning = state.deviceScanInProgress
    LaunchedEffect(state.busy, scanning) {
        if (scanning) started = true
        if (!started && !state.busy) {
            started = true
            scan()
        }
    }
    val devices = state.devices
    val known = state.knownDevices.values.filter { old -> devices.none { it.address == old.candidate.address } }
        .sortedByDescending { it.lastSeenAtMillis }
    val failed = state.scanPhase == DeviceScanPhase.FAILED
    val empty = devices.isEmpty() && !scanning && state.scanPhase == DeviceScanPhase.COMPLETE
    Page("device-picker", if (failed) Scene.TROUBLE else if (scanning) Scene.SCAN else Scene.DEVICE,
        when {
            scanning -> stringResource(R.string.looking)
            failed -> stringResource(R.string.scan_failed)
            empty -> stringResource(R.string.no_devices)
            else -> stringResource(R.string.choose_device)
        }, stringResource(R.string.nearby_hint)) {
        if (scanning) LinearProgressIndicator(Modifier.fillMaxWidth())
        val choose: (V1DeviceCandidate) -> Unit = { candidate ->
            if (state.connected && !candidate.address.equals(state.selectedDeviceAddress, true)) switching = candidate
            else select(candidate.address)
        }
        if (devices.isNotEmpty()) {
            GroupTitle(if (scanning || failed) stringResource(R.string.previous) else stringResource(R.string.nearby))
            Panel { devices.forEach { DeviceOption(it, state, choose) } }
        }
        if (known.isNotEmpty()) {
            GroupTitle(stringResource(R.string.seen))
            Panel { known.forEach { DeviceOption(it.candidate, state, choose, formatSeenTime(it.lastSeenAtMillis)) } }
        }
        if (!scanning) Link(stringResource(R.string.rescan), "device-scan", !state.busy, scan)
        PairingHelp()
    }
    switching?.let { candidate ->
        ConfirmDialog(stringResource(R.string.switch_device), stringResource(R.string.switch_hint, deviceDisplayName(candidate)),
            stringResource(R.string.switch_now), { switching = null }, destructive = false) { select(candidate.address) }
    }
}

@Composable
private fun DeviceOption(candidate: V1DeviceCandidate, state: DeviceLinkSessionState,
    choose: (V1DeviceCandidate) -> Unit, seen: String? = null) {
    val connected = state.connected && candidate.address.equals(state.selectedDeviceAddress, true)
    val detail = listOfNotNull(seen, if (connected) stringResource(R.string.bluetooth_connected) else null)
    Column(Modifier.fillMaxWidth().testTag("candidate")
        .clickable(enabled = !state.busy, role = Role.Button) { choose(candidate) }.padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Rounded.Devices, null, tint = MaterialTheme.colorScheme.primary)
            Text(deviceDisplayName(candidate), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Signal(candidate.rssiDbm)
        }
        Hint(candidate.address)
        if (detail.isNotEmpty()) Hint(detail.joinToString(" · "))
    }
}
