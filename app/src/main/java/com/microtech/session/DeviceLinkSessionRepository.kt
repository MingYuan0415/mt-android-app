package com.microtech.session

import com.microtech.link.v1.WifiSecurity
import kotlinx.coroutines.flow.StateFlow

/** UI-facing session boundary. The BLE client is owned by the session service. */
interface DeviceLinkSessionRepository : DeviceLinkSessionActions {
    val files: FileActions
    val network: NetworkSharingActions
    fun retrySession()
}

interface DeviceLinkSessionActions {
    val state: StateFlow<DeviceLinkSessionState>

    fun onHostStateChanged(host: DeviceLinkHostState)
    fun onAppForegrounded(host: DeviceLinkHostState)
    fun onAppBackgrounded()
    fun startDeviceScan()
    fun selectDevice(address: String)
    /** Selects and connects the requested device as one session action. */
    fun connect(address: String)
    fun connectSelected()
    fun disconnect()
    fun setKeepConnected(enabled: Boolean)
    fun retryWeather()
    fun setWeatherSharing(address: String, enabled: Boolean)
    fun completeWeatherPermission(authorizationId: String, granted: Boolean) {
        val snapshot = state.value
        if (snapshot.canControlDevice && snapshot.pairing.authorizationId == authorizationId) {
            snapshot.selectedDeviceAddress?.let { setWeatherSharing(it, granted) }
        }
    }
    fun beginBondReplacement()
    fun refresh()
    fun testStream()
    fun startWifiScan()
    fun selectWifiNetwork(ssid: String, security: WifiSecurity) = Unit
    fun clearWifiNetworkSelection() = Unit
    fun connectWifi()
    fun disconnectWifi()
    fun forget()
    fun getOperation()
    fun ackOperation(operationId: Long)
    /** Returns whether setup started. Only a switch confirmation authorizes a disconnect. */
    fun provisionWifi(ssid: String, password: String, security: WifiSecurity, allowDisconnect: Boolean): Boolean
    fun dismissProvision()
    fun clearError()
}
