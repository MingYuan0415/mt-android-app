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

interface ProvisioningTransport {
    val connectionState: StateFlow<TransportConnectionState>
    val notifications: Flow<ByteArray>
    val negotiatedMtu: Int

    suspend fun connect(bootstrap: ProvisioningBootstrap)
    suspend fun enableNotifications(): Boolean
    suspend fun exchange(request: ByteArray): ByteArray
    suspend fun disconnect()
}
