package com.microtech.provisioning

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

enum class TransportConnectionState {
    DISCONNECTED,
    SCANNING,
    CONNECTING,
    NEGOTIATING,
    AUTHENTICATING,
    CONNECTED,
}

data class TransportDiscovery(
    val negotiatedMtu: Int,
    val encryptedEventsAdvertised: Boolean,
    val eventCharacteristicPresent: Boolean,
)

internal sealed class ProvisioningConnectionException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    class PermissionDenied(cause: Throwable? = null) :
        ProvisioningConnectionException("Bluetooth permission is required", cause)

    class BluetoothDisabled :
        ProvisioningConnectionException("Bluetooth is disabled")

    class DeviceNotFound :
        ProvisioningConnectionException("Provisioning device was not found")

    class SecurityAuthentication(cause: Throwable? = null) :
        ProvisioningConnectionException("Security 2 authentication failed", cause)
}

interface ProvisioningTransport {
    val connectionState: StateFlow<TransportConnectionState>
    val notifications: Flow<ByteArray>

    suspend fun connect(bootstrap: ProvisioningBootstrap): TransportDiscovery
    suspend fun enableNotifications(): Boolean
    suspend fun exchange(request: ByteArray): ByteArray
    suspend fun disconnect()
}
