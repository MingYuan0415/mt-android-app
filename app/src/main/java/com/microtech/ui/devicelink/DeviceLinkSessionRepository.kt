package com.microtech.ui.devicelink

import kotlinx.coroutines.flow.StateFlow
import com.microtech.link.v1.WifiFailure
import com.microtech.link.v1.WifiSecurity
import com.microtech.link.v1.V1ScanNetwork

enum class WifiScanPhase {
    IDLE,
    SCANNING,
    COMPLETE,
    FAILED,
}

data class WifiNetworkSelectionState(
    val networks: List<V1ScanNetwork> = emptyList(),
    val selectedSsid: String? = null,
    val selectedSecurity: WifiSecurity? = null,
    val phase: WifiScanPhase = WifiScanPhase.IDLE,
    val scannedAtMillis: Long? = null,
    val failure: WifiFailure? = null,
)

/** UI-facing session boundary. The BLE client is owned by the session service. */
interface DeviceLinkSessionRepository {
    val state: StateFlow<DeviceLinkSessionState>

    fun onHostStateChanged(host: DeviceLinkHostState)
    fun onAppForegrounded(host: DeviceLinkHostState)
    fun onAppBackgrounded()
    fun startDeviceScan()
    fun selectDevice(address: String)
    /** Selects and connects the requested device as one session action. */
    fun connect(address: String)
    fun connectSelected()
    fun connect()
    fun disconnect()
    fun setKeepConnected(enabled: Boolean)
    fun beginBondReplacement()
    fun refresh()
    fun startWifiScan()
    @Deprecated("Use startWifiScan")
    fun startScan() = startWifiScan()
    fun selectWifiNetwork(ssid: String, security: WifiSecurity) = Unit
    fun clearWifiNetworkSelection() = Unit
    fun connectWifi()
    fun disconnectWifi()
    fun forget()
    fun getOperation()
    fun ackOperation(operationId: Long)
    fun setCredentials(ssid: String, password: String, security: WifiSecurity)
    fun clearError()
}
