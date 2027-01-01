package com.microtech.session

import com.microtech.link.stream.StreamInfo
import com.microtech.link.v1.Operation
import com.microtech.link.v1.OperationCompleteResult
import com.microtech.link.v1.OperationPhase
import com.microtech.link.v1.ScanCompleteResult
import com.microtech.link.v1.V1DeviceCandidate
import com.microtech.link.v1.V1Info
import com.microtech.link.v1.V1OperationRecord
import com.microtech.link.v1.V1ScanNetwork
import com.microtech.link.v1.V1Status
import com.microtech.link.v1.V1WifiStatus
import com.microtech.link.v1.WifiFailure
import com.microtech.link.v1.WifiSecurity
import com.microtech.link.v1.WifiState

data class DeviceLinkHostState(
    val bluetoothPermissionGranted: Boolean = true,
    val bluetoothEnabled: Boolean = true,
    val shouldOpenPermissionSettings: Boolean = false,
)

enum class DeviceScanPhase { IDLE, SCANNING, COMPLETE, FAILED }

enum class DeviceConnectionPhase {
    IDLE,
    DEVICE_SELECTED,
    CONNECTING,
    WAITING_FOR_SYSTEM_CONFIRMATION,
    WAITING_FOR_DEVICE_CONFIRMATION,
    CONNECTED,
    DISCONNECTING,
    FAILED,
}

data class KnownDeviceMetadata(
    val candidate: V1DeviceCandidate,
    val lastSeenAtMillis: Long,
)

data class DeviceLinkSessionState(
    val sessionUnavailable: Boolean = false,
    val wifiProblem: WifiProblem? = null,
    val provisioning: WifiProvision? = null,
    val recoveryRequired: Boolean = false,
    val hostReady: Boolean = false,
    val connected: Boolean = false,
    val reconnecting: Boolean = false,
    val streamInfo: StreamInfo? = null,
    val streamTestRunning: Boolean = false,
    val streamReport: String? = null,
    val busy: Boolean = false,
    val deviceScanInProgress: Boolean = false,
    val scanPhase: DeviceScanPhase = DeviceScanPhase.IDLE,
    val connectionPhase: DeviceConnectionPhase = DeviceConnectionPhase.IDLE,
    val keepConnected: Boolean = false,
    val weatherSharing: WeatherSharing = WeatherSharing.OFF,
    val weatherUpdate: WeatherUpdate = WeatherUpdate.IDLE,
    val devices: List<V1DeviceCandidate> = emptyList(),
    val knownDevices: Map<String, KnownDeviceMetadata> = emptyMap(),
    val selectedDeviceAddress: String? = null,
    val selectedDeviceName: String? = null,
    val info: V1Info? = null,
    val wifi: V1WifiStatus? = null,
    val operation: V1OperationRecord? = null,
    val pendingOperationId: Long? = null,
    val bondReplacementInProgress: Boolean = false,
    val lastScan: ScanCompleteResult? = null,
    val lastOperation: OperationCompleteResult? = null,
    val wifiSelection: WifiNetworkSelectionState = WifiNetworkSelectionState(),
    val pairing: V1PairingState = V1PairingState(),
    val error: String? = null,
    val lastCommand: String? = null,
    /** Most recent automatic reconnect failure; shown only in diagnostics, not in banners or notifications. */
    val recoveryError: String? = null,
) {
    val canControlDevice: Boolean get() = connected && pairing.phase == V1PairingPhase.AUTHENTICATED

    val canStartWifi: Boolean get() = canControlDevice && !busy && operationPhase == DeviceOperationPhase.IDLE &&
        provisioning?.running != true && when (wifi?.state) {
            WifiState.IDLE, WifiState.ERROR, WifiState.CONNECTED -> true
            else -> false
        }

    val operationPhase: DeviceOperationPhase get() = when {
        recoveryRequired -> DeviceOperationPhase.RECOVERY_REQUIRED
        operation != null && operation.phase != OperationPhase.ACTIVE ->
            DeviceOperationPhase.TERMINAL_PENDING_ACK
        operation != null || pendingOperationId != null -> DeviceOperationPhase.ACTIVE
        else -> DeviceOperationPhase.IDLE
    }
}

sealed interface WifiProblem {
    data class Rejected(val operation: Operation?, val status: V1Status) : WifiProblem
    data class Failed(val operation: Operation, val failure: WifiFailure) : WifiProblem
    data object Interrupted : WifiProblem
}

enum class WifiScanPhase {
    IDLE,
    SCANNING,
    COMPLETE,
    FAILED,
    INTERRUPTED,
}

data class WifiNetworkSelectionState(
    val networks: List<V1ScanNetwork> = emptyList(),
    val selectedSsid: String? = null,
    val selectedSecurity: WifiSecurity? = null,
    val phase: WifiScanPhase = WifiScanPhase.IDLE,
    val scannedAtMillis: Long? = null,
    val failure: WifiFailure? = null,
)

/** Shared connection phase resolved once for the notification and the UI. */
enum class SessionPhase {
    PAIRING,
    WAITING_BLUETOOTH,
    CONNECTED,
    RECOVERING,
    CONNECTING,
    FAILED,
    IDLE,
}

internal fun sessionPhase(state: DeviceLinkSessionState): SessionPhase = when {
    state.pairing.phase == V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION -> SessionPhase.PAIRING
    !state.hostReady && state.keepConnected -> SessionPhase.WAITING_BLUETOOTH
    state.connected -> SessionPhase.CONNECTED
    state.reconnecting -> SessionPhase.RECOVERING
    state.connectionPhase == DeviceConnectionPhase.CONNECTING &&
        state.lastCommand?.startsWith("RECONNECT") == true -> SessionPhase.RECOVERING
    state.connectionPhase == DeviceConnectionPhase.CONNECTING -> SessionPhase.CONNECTING
    state.connectionPhase == DeviceConnectionPhase.FAILED -> SessionPhase.FAILED
    else -> SessionPhase.IDLE
}
