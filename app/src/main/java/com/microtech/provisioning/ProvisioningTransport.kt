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

interface ProvisioningTransport {
    val connectionState: StateFlow<TransportConnectionState>
    val notifications: Flow<ByteArray>

    suspend fun connect(bootstrap: ProvisioningBootstrap): TransportDiscovery
    suspend fun enableNotifications(): Boolean
    suspend fun exchange(request: ByteArray): ByteArray
    suspend fun disconnect()
}
