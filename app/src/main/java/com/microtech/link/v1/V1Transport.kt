package com.microtech.link.v1

import com.microtech.link.stream.StreamEndpoint
import kotlinx.coroutines.flow.Flow

data class V1ConnectionIdentity(
    val address: String,
    val generation: Long,
)

enum class V1DisconnectReason {
    REQUESTED,
    LINK_LOSS,
    PROTOCOL_ERROR,
    PAIRING_FAILED,
    TRANSPORT_FAILURE,
    EVENT_OVERFLOW,
    CLOSED,
}

enum class V1PairingFailureReason {
    SYSTEM_REJECTED,
    TIMEOUT,
    BOND_START_FAILED,
    STALE_BOND,
    LINK_LOSS,
}

sealed interface V1TransportEvent {
    val connection: V1ConnectionIdentity

    data class Connected(override val connection: V1ConnectionIdentity) : V1TransportEvent
    data class Disconnected(
        override val connection: V1ConnectionIdentity,
        val reason: V1DisconnectReason,
    ) : V1TransportEvent
    data class Authenticated(override val connection: V1ConnectionIdentity, val revision: Long = 0L) : V1TransportEvent
    data class PairingRequired(override val connection: V1ConnectionIdentity) : V1TransportEvent
    data class PairingFailed(
        override val connection: V1ConnectionIdentity,
        val reason: V1PairingFailureReason,
        val message: String,
    ) : V1TransportEvent
    data class ProtocolError(
        override val connection: V1ConnectionIdentity,
        val message: String,
    ) : V1TransportEvent
    data class PacketReceived(
        override val connection: V1ConnectionIdentity,
        val packet: V1Packet,
    ) : V1TransportEvent
}

/** BLE adapter boundary. Implementations move complete ATT values only. */
interface V1Transport : AutoCloseable {
    val events: Flow<V1TransportEvent>
    val streamEndpoint: StreamEndpoint? get() = null
    val attMtu: Int get() = V1Contract.REQUIRED_ATT_MTU
    val pairingInProgress: Boolean get() = false
    val pairingRevision: Long get() = 0L
    suspend fun discoverDevices(): List<V1DeviceCandidate>
    suspend fun connect(address: String, requireBond: Boolean = false): V1ConnectionIdentity
    suspend fun exchange(request: ByteArray, beforeWrite: () -> Unit = {}): ByteArray
    suspend fun disconnect()
    override fun close() {}
}

internal class V1WriteSkipped : Exception()

class MissingBondException(message: String = "手机已无此设备的配对记录，请重新配对") : Exception(message)

class V1RemoteException(
    val status: V1Status,
    val opcode: Int,
    message: String = "Device Link v1 命令执行失败：$status",
) : Exception(message)

class V1TimeoutException(message: String, cause: Throwable? = null) : Exception(message, cause)

class V1AttException(
    val attStatus: Int,
    message: String = "ATT 错误 0x${attStatus.toString(16)}",
) : Exception(message) {
    val retryable: Boolean
        get() = attStatus == V1Contract.ATT_TX_INDICATION_PENDING ||
            attStatus == V1Contract.ATT_INSUFFICIENT_AUTHENTICATION ||
            attStatus == V1Contract.ATT_INSUFFICIENT_ENCRYPTION ||
            attStatus == V1Contract.ATT_CCCD_NOT_ENABLED
}

class V1BleException(message: String, cause: Throwable? = null) : Exception(message, cause)
