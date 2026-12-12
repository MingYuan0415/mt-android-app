package com.microtech.link.v1

enum class V1Status(val wireValue: Int) {
    OK(0),
    ACCEPTED(1),
    BUSY(2),
    INVALID_ARGUMENT(3),
    NOT_FOUND(4),
    UNAVAILABLE(5),
    STORAGE(6),
    MTU_TOO_SMALL(7),
    UNSUPPORTED(8),
    INTERNAL(9),
    ;

    companion object {
        fun fromWire(value: Int): V1Status = entries.firstOrNull { it.wireValue == value }
            ?: throw V1CodecException(V1CodecErrorKind.VALUE, "unknown status $value")
    }
}

enum class WifiSecurity(val wireValue: Int) {
    OPEN(1),
    PERSONAL(2),
    ;

    companion object {
        fun fromWire(value: Int): WifiSecurity = entries.firstOrNull { it.wireValue == value }
            ?: throw V1CodecException(V1CodecErrorKind.VALUE, "unknown Wi-Fi security $value")
    }
}

enum class WifiState(val wireValue: Int) {
    UNAVAILABLE(1),
    IDLE(2),
    SCANNING(3),
    CONNECTING(4),
    CONNECTED(5),
    ERROR(6),
    ;

    companion object {
        fun fromWire(value: Int): WifiState = entries.firstOrNull { it.wireValue == value }
            ?: throw V1CodecException(V1CodecErrorKind.VALUE, "unknown Wi-Fi state $value")
    }
}

enum class WifiFailure(val wireValue: Int) {
    NONE(0),
    AUTHENTICATION(1),
    AP_NOT_FOUND(2),
    TIMEOUT(3),
    LINK_LOST(4),
    RADIO(5),
    STORAGE(6),
    INTERNAL(7),
    ;

    companion object {
        fun fromWire(value: Int): WifiFailure = entries.firstOrNull { it.wireValue == value }
            ?: throw V1CodecException(V1CodecErrorKind.VALUE, "unknown Wi-Fi failure $value")
    }
}

enum class Operation(val wireValue: Int) {
    SCAN(3),
    SET_CREDENTIALS(4),
    CONNECT(5),
    DISCONNECT(6),
    FORGET(7),
    ;

    companion object {
        fun fromWire(value: Int): Operation = entries.firstOrNull { it.wireValue == value }
            ?: throw V1CodecException(V1CodecErrorKind.VALUE, "unknown operation $value")
    }
}

enum class OperationPhase(val wireValue: Int) {
    ACTIVE(1),
    SUCCEEDED(2),
    FAILED(3),
    ;

    companion object {
        fun fromWire(value: Int): OperationPhase = entries.firstOrNull { it.wireValue == value }
            ?: throw V1CodecException(V1CodecErrorKind.VALUE, "unknown operation phase $value")
    }
}

enum class V1CodecErrorKind { LENGTH, UTF8, VALUE, STATUS, MESSAGE }

class V1CodecException(val kind: V1CodecErrorKind, message: String) : IllegalArgumentException(message)

data class V1Info(
    val protocolMajor: Int,
    val protocolMinor: Int,
    val firmwareMajor: Int,
    val firmwareMinor: Int,
    val firmwarePatch: Int,
    val pairingWindowOpen: Boolean,
    val requiredAttMtu: Int,
)

data class V1WifiStatus(
    val state: WifiState,
    val failure: WifiFailure,
    val profileSsid: ByteArray,
) {
    init {
        require(profileSsid.size <= V1Contract.MAX_SSID_BYTES) { "SSID exceeds v1 limit" }
    }

    override fun equals(other: Any?): Boolean = other is V1WifiStatus &&
        state == other.state && failure == other.failure && profileSsid.contentEquals(other.profileSsid)

    override fun hashCode(): Int = 31 * state.hashCode() + 31 * failure.hashCode() +
        profileSsid.contentHashCode()
}

data class V1ScanNetwork(
    val ssid: ByteArray,
    val security: WifiSecurity,
    val rssiDbm: Int,
) {
    init {
        require(ssid.size in 1..V1Contract.MAX_SSID_BYTES) { "SSID outside v1 limits" }
        require(rssiDbm in -127..127) { "RSSI outside i8 range" }
    }

    override fun equals(other: Any?): Boolean = other is V1ScanNetwork &&
        ssid.contentEquals(other.ssid) && security == other.security && rssiDbm == other.rssiDbm

    override fun hashCode(): Int = 31 * ssid.contentHashCode() + 31 * security.hashCode() + rssiDbm
}

data class V1OperationRecord(
    val operationId: Long,
    val operation: Operation,
    val phase: OperationPhase,
    val failure: WifiFailure,
    val networks: List<V1ScanNetwork>,
)

data class V1Packet(
    val opcode: Int,
    val requestId: Int,
    val status: V1Status,
    val payload: ByteArray,
    val event: Boolean = false,
    val applicationError: Boolean = false,
    val offendingOpcode: Int? = null,
) {
    init {
        require(opcode in 0..255 && requestId in 0..255) { "packet header outside u8" }
        require(payload.size <= V1Contract.MAX_ATT_VALUE_BYTES) {
            "payload exceeds ATT value budget"
        }
    }
}

data class ScanCompleteResult(
    val operationId: Long,
    val failure: WifiFailure,
    val networks: List<V1ScanNetwork>,
)

data class OperationCompleteResult(
    val operationId: Long,
    val operation: Operation,
    val failure: WifiFailure,
)

data class V1ReconnectSnapshot(
    val info: V1Info,
    val operation: V1OperationRecord?,
    val wifi: V1WifiStatus,
)

data class V1DeviceCandidate(
    val address: String,
    val name: String?,
    val rssiDbm: Int,
    val bonded: Boolean,
)

sealed interface V1SyncResult {
    data class Ready(val snapshot: V1ReconnectSnapshot) : V1SyncResult
    data class MtuTooSmall(val info: V1Info, val negotiatedMtu: Int) : V1SyncResult
}
