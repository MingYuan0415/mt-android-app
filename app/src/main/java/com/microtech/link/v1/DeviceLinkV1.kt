package com.microtech.link.v1

import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.text.CharCategory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Constants frozen by contracts/device_link/protocol.yaml (device-link/v1). */
object V1Contract {
    const val PROTOCOL_MAJOR = 1
    const val PROTOCOL_MINOR = 0

    const val MIN_ATT_MTU = 23
    const val REQUIRED_ATT_MTU = 498
    const val MAX_ATT_VALUE_BYTES = 495
    const val REQUEST_HEADER_BYTES = 2
    const val RESPONSE_HEADER_BYTES = 3
    const val EVENT_HEADER_BYTES = 2
    const val EVENT_MARKER = 0xf0
    const val RESPONSE_OPCODE_MASK = 0x80
    const val APPLICATION_ERROR_OPCODE = 0x80
    const val RESERVED_OPCODE = 0x70
    const val REQUEST_ID_MIN = 1
    const val REQUEST_ID_MAX = 255

    const val MAX_SSID_BYTES = 32
    const val MIN_PERSONAL_PASSWORD_BYTES = 8
    const val MAX_PERSONAL_PASSWORD_BYTES = 63
    const val MAX_SCAN_NETWORKS = 5
    const val MAX_SCAN_EVENT_BYTES = 183
    const val MAX_GET_OPERATION_RESPONSE_BYTES = 186
    const val MAX_GET_INFO_RESPONSE_BYTES = 11

    const val SERVICE_UUID = "8f2a8c10-65f6-4f44-9c04-9c4c2f7b6a31"
    const val COMMAND_RX_UUID = "8f2a8c11-65f6-4f44-9c04-9c4c2f7b6a31"
    const val SERVER_TX_UUID = "8f2a8c12-65f6-4f44-9c04-9c4c2f7b6a31"

    const val ATT_INSUFFICIENT_AUTHENTICATION = 0x05
    const val ATT_INSUFFICIENT_ENCRYPTION = 0x0f
    const val ATT_CCCD_NOT_ENABLED = 0xfd
    const val ATT_TX_INDICATION_PENDING = 0xfe

    const val GET_INFO = 1
    const val GET_STATUS = 2
    const val SCAN = 3
    const val SET_CREDENTIALS = 4
    const val CONNECT = 5
    const val DISCONNECT = 6
    const val FORGET = 7
    const val GET_OPERATION = 8
    const val ACK_OPERATION = 9

    const val WIFI_STATUS = 1
    const val SCAN_COMPLETE = 2
    const val OPERATION_COMPLETE = 3

    val ASYNC_COMMANDS = setOf(SCAN, SET_CREDENTIALS, CONNECT, DISCONNECT, FORGET)
}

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

private val ALLOWED_STATUSES: Map<Int, Set<V1Status>> = mapOf(
    V1Contract.GET_INFO to setOf(V1Status.OK, V1Status.INVALID_ARGUMENT, V1Status.INTERNAL),
    V1Contract.GET_STATUS to setOf(
        V1Status.OK, V1Status.INVALID_ARGUMENT, V1Status.MTU_TOO_SMALL, V1Status.INTERNAL,
    ),
    V1Contract.SCAN to setOf(
        V1Status.ACCEPTED, V1Status.INVALID_ARGUMENT, V1Status.BUSY, V1Status.MTU_TOO_SMALL, V1Status.INTERNAL,
    ),
    V1Contract.SET_CREDENTIALS to setOf(
        V1Status.ACCEPTED, V1Status.INVALID_ARGUMENT, V1Status.BUSY, V1Status.MTU_TOO_SMALL, V1Status.INTERNAL,
    ),
    V1Contract.CONNECT to setOf(
        V1Status.ACCEPTED, V1Status.INVALID_ARGUMENT, V1Status.BUSY, V1Status.NOT_FOUND,
        V1Status.MTU_TOO_SMALL, V1Status.INTERNAL,
    ),
    V1Contract.DISCONNECT to setOf(
        V1Status.ACCEPTED, V1Status.INVALID_ARGUMENT, V1Status.BUSY, V1Status.MTU_TOO_SMALL, V1Status.INTERNAL,
    ),
    V1Contract.FORGET to setOf(
        V1Status.ACCEPTED, V1Status.INVALID_ARGUMENT, V1Status.BUSY, V1Status.NOT_FOUND,
        V1Status.MTU_TOO_SMALL, V1Status.INTERNAL,
    ),
    V1Contract.GET_OPERATION to setOf(
        V1Status.OK, V1Status.INVALID_ARGUMENT, V1Status.NOT_FOUND, V1Status.MTU_TOO_SMALL, V1Status.INTERNAL,
    ),
    V1Contract.ACK_OPERATION to setOf(
        V1Status.OK, V1Status.INVALID_ARGUMENT, V1Status.BUSY, V1Status.NOT_FOUND,
        V1Status.MTU_TOO_SMALL, V1Status.INTERNAL,
    ),
)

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

/** Rejects a negotiated MTU that cannot carry the requested command. */
fun requireV1Mtu(negotiatedMtu: Int, command: Int): Int {
    val required = if (command == V1Contract.GET_INFO) {
        V1Contract.MIN_ATT_MTU
    } else {
        V1Contract.REQUIRED_ATT_MTU
    }
    if (negotiatedMtu < required) {
        throw V1CodecException(
            V1CodecErrorKind.VALUE,
            "Device Link v1 command requires ATT MTU $required, got $negotiatedMtu",
        )
    }
    return negotiatedMtu
}

private fun error(kind: V1CodecErrorKind, message: String): Nothing = throw V1CodecException(kind, message)

private class Reader(private val bytes: ByteArray) {
    private var offset = 0

    fun u8(): Int = take(1)[0].toInt() and 0xff

    fun i8(): Int = take(1)[0].toInt()

    fun u32(): Long {
        var result = 0L
        repeat(4) { index -> result = result or (u8().toLong() shl (index * 8)) }
        return result
    }

    fun bool(): Boolean = when (val value = u8()) {
        0 -> false
        1 -> true
        else -> error(V1CodecErrorKind.VALUE, "invalid bool $value")
    }

    fun bytesU8(max: Int): ByteArray {
        val length = u8()
        if (length > max) error(V1CodecErrorKind.LENGTH, "byte field exceeds $max bytes")
        return take(length)
    }

    fun stringU8(max: Int): String {
        val raw = bytesU8(max)
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(raw)).toString()
        } catch (_: CharacterCodingException) {
            error(V1CodecErrorKind.UTF8, "invalid UTF-8 string")
        }
    }

    fun requireEnd() {
        if (offset != bytes.size) {
            error(V1CodecErrorKind.LENGTH, "trailing payload bytes: ${bytes.size - offset}")
        }
    }

    private fun take(length: Int): ByteArray {
        if (length < 0 || offset + length > bytes.size) {
            error(V1CodecErrorKind.LENGTH, "truncated packet")
        }
        return bytes.copyOfRange(offset, offset + length).also { offset += length }
    }
}

private fun validateSsidBytes(raw: ByteArray) {
    if (raw.isEmpty() || raw.size > V1Contract.MAX_SSID_BYTES) {
        error(V1CodecErrorKind.LENGTH, "SSID length outside v1 limits: ${raw.size}")
    }
    rejectControlCharacters(decodeStrictUtf8(raw), "SSID")
}

private fun validatePasswordBytes(password: ByteArray, security: WifiSecurity) {
    when (security) {
        WifiSecurity.OPEN -> if (password.isNotEmpty()) {
            error(V1CodecErrorKind.VALUE, "OPEN credentials require an empty password")
        }
        WifiSecurity.PERSONAL -> {
            if (password.size !in V1Contract.MIN_PERSONAL_PASSWORD_BYTES..V1Contract.MAX_PERSONAL_PASSWORD_BYTES) {
                error(
                    V1CodecErrorKind.VALUE,
                    "PERSONAL password must be ${V1Contract.MIN_PERSONAL_PASSWORD_BYTES}.." +
                        "${V1Contract.MAX_PERSONAL_PASSWORD_BYTES} printable ASCII bytes",
                )
            }
            if (password.any { (it.toInt() and 0xff) !in 0x20..0x7e }) {
                error(V1CodecErrorKind.VALUE, "PERSONAL password must be printable ASCII")
            }
        }
    }
}

private fun decodeStrictUtf8(raw: ByteArray): String {
    return try {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(raw)).toString()
    } catch (_: CharacterCodingException) {
        error(V1CodecErrorKind.UTF8, "invalid UTF-8 string")
    }
}

private fun rejectControlCharacters(text: String, label: String) {
    if (text.any { it.category == CharCategory.CONTROL }) {
        error(V1CodecErrorKind.UTF8, "$label contains a control character")
    }
}

private fun validateFailureMatrix(operation: Operation, failure: WifiFailure) {
    val allowed = when (operation) {
        Operation.SCAN -> setOf(WifiFailure.NONE, WifiFailure.TIMEOUT, WifiFailure.RADIO, WifiFailure.INTERNAL)
        Operation.SET_CREDENTIALS -> setOf(
            WifiFailure.NONE,
            WifiFailure.STORAGE,
            WifiFailure.TIMEOUT,
            WifiFailure.INTERNAL,
        )
        Operation.CONNECT -> setOf(
            WifiFailure.NONE,
            WifiFailure.AUTHENTICATION,
            WifiFailure.AP_NOT_FOUND,
            WifiFailure.TIMEOUT,
            WifiFailure.LINK_LOST,
            WifiFailure.RADIO,
            WifiFailure.INTERNAL,
        )
        Operation.DISCONNECT -> setOf(WifiFailure.NONE, WifiFailure.RADIO, WifiFailure.TIMEOUT, WifiFailure.INTERNAL)
        Operation.FORGET -> setOf(
            WifiFailure.NONE,
            WifiFailure.STORAGE,
            WifiFailure.RADIO,
            WifiFailure.TIMEOUT,
            WifiFailure.INTERNAL,
        )
    }
    if (failure !in allowed) {
        error(V1CodecErrorKind.VALUE, "failure $failure not allowed for ${operation.name}")
    }
}

object V1Codec {
    fun encodeRequest(opcode: Int, requestId: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        validateRequestEnvelope(opcode, requestId, payload.size)
        return byteArrayOf(opcode.toByte(), requestId.toByte()) + payload
    }

    private fun validateRequestEnvelope(opcode: Int, requestId: Int, payloadSize: Int) {
        if (opcode == 0 || opcode == V1Contract.RESERVED_OPCODE || (opcode and 0x80) != 0) {
            error(V1CodecErrorKind.VALUE, "reserved or invalid request opcode $opcode")
        }
        if (requestId !in V1Contract.REQUEST_ID_MIN..V1Contract.REQUEST_ID_MAX) {
            error(V1CodecErrorKind.VALUE, "request id must be ${V1Contract.REQUEST_ID_MIN}..${V1Contract.REQUEST_ID_MAX}")
        }
        if (payloadSize > V1Contract.MAX_ATT_VALUE_BYTES - V1Contract.REQUEST_HEADER_BYTES) {
            error(V1CodecErrorKind.LENGTH, "request exceeds ATT value budget")
        }
    }

    fun encodeGetInfoRequest(requestId: Int): ByteArray =
        encodeRequest(V1Contract.GET_INFO, requestId)

    fun encodeGetStatusRequest(requestId: Int): ByteArray =
        encodeRequest(V1Contract.GET_STATUS, requestId)

    fun encodeScanRequest(requestId: Int): ByteArray =
        encodeRequest(V1Contract.SCAN, requestId)

    fun encodeSetCredentialsRequest(
        requestId: Int,
        ssid: ByteArray,
        password: ByteArray,
        security: WifiSecurity,
    ): ByteArray {
        validateSsidBytes(ssid)
        validatePasswordBytes(password, security)
        val payloadSize = 1 + ssid.size + 1 + password.size + 1
        validateRequestEnvelope(V1Contract.SET_CREDENTIALS, requestId, payloadSize)
        return ByteArray(V1Contract.REQUEST_HEADER_BYTES + payloadSize).also { request ->
            var offset = 0
            request[offset++] = V1Contract.SET_CREDENTIALS.toByte()
            request[offset++] = requestId.toByte()
            request[offset++] = ssid.size.toByte()
            ssid.copyInto(request, offset)
            offset += ssid.size
            request[offset++] = password.size.toByte()
            password.copyInto(request, offset)
            offset += password.size
            request[offset] = security.wireValue.toByte()
        }
    }

    fun encodeConnectRequest(requestId: Int): ByteArray =
        encodeRequest(V1Contract.CONNECT, requestId)

    fun encodeDisconnectRequest(requestId: Int): ByteArray =
        encodeRequest(V1Contract.DISCONNECT, requestId)

    fun encodeForgetRequest(requestId: Int): ByteArray =
        encodeRequest(V1Contract.FORGET, requestId)

    fun encodeGetOperationRequest(requestId: Int): ByteArray =
        encodeRequest(V1Contract.GET_OPERATION, requestId)

    fun encodeAckOperationRequest(requestId: Int, operationId: Long): ByteArray {
        if (operationId == 0L) error(V1CodecErrorKind.VALUE, "operation id must be nonzero")
        if (operationId !in 1..0xffff_ffffL) {
            error(V1CodecErrorKind.VALUE, "operation id must fit u32")
        }
        validateRequestEnvelope(V1Contract.ACK_OPERATION, requestId, 4)
        return ByteArray(V1Contract.REQUEST_HEADER_BYTES + 4).also { request ->
            request[0] = V1Contract.ACK_OPERATION.toByte()
            request[1] = requestId.toByte()
            repeat(4) { index ->
                request[V1Contract.REQUEST_HEADER_BYTES + index] =
                    ((operationId ushr (index * 8)) and 0xff).toByte()
            }
        }
    }

    /** Parses a complete ATT value from `server_tx` into a response or event. */
    fun decodeResponse(
        raw: ByteArray,
        expectedOpcode: Int? = null,
        expectedRequestId: Int? = null,
    ): V1Packet {
        if (raw.size > V1Contract.MAX_ATT_VALUE_BYTES) {
            error(V1CodecErrorKind.LENGTH, "ATT value exceeds 495 bytes")
        }
        if (raw.isEmpty()) error(V1CodecErrorKind.LENGTH, "empty ATT value")
        if ((raw[0].toInt() and 0xff) == V1Contract.EVENT_MARKER) {
            return decodeEventEnvelope(raw)
        }
        if (raw.size < V1Contract.RESPONSE_HEADER_BYTES) {
            error(V1CodecErrorKind.LENGTH, "response shorter than 3-byte header")
        }
        if ((raw[0].toInt() and 0x80) == 0) {
            error(V1CodecErrorKind.MESSAGE, "response envelope requires opcode with bit 7 set")
        }
        val opcode = raw[0].toInt() and 0xff
        val requestId = raw[1].toInt() and 0xff
        val status = V1Status.fromWire(raw[2].toInt() and 0xff)
        val payload = raw.copyOfRange(V1Contract.RESPONSE_HEADER_BYTES, raw.size)

        if (opcode == V1Contract.APPLICATION_ERROR_OPCODE) {
            if (status != V1Status.UNSUPPORTED) {
                error(V1CodecErrorKind.MESSAGE, "application error envelope requires UNSUPPORTED")
            }
            if (raw.size != 4) {
                error(V1CodecErrorKind.MESSAGE, "application error envelope must be four bytes")
            }
            val offending = payload[0].toInt() and 0xff
            if (offending in 1..9) {
                error(V1CodecErrorKind.MESSAGE, "offending opcode $offending is a known command")
            }
            if ((offending and 0x80) != 0) {
                error(V1CodecErrorKind.MESSAGE, "offending opcode $offending has bit 7 set")
            }
            expectedRequestId?.let {
                if (requestId != it) {
                    error(V1CodecErrorKind.MESSAGE, "request id mismatch: expected $it, got $requestId")
                }
            }
            return V1Packet(
                opcode = V1Contract.APPLICATION_ERROR_OPCODE,
                requestId = requestId,
                status = V1Status.UNSUPPORTED,
                payload = payload,
                applicationError = true,
                offendingOpcode = offending,
            )
        }

        if ((opcode and 0x7f) !in 1..9) {
            error(V1CodecErrorKind.MESSAGE, "unknown response opcode 0x%02x".format(opcode))
        }
        expectedOpcode?.let {
            if (opcode != (it or V1Contract.RESPONSE_OPCODE_MASK)) {
                error(V1CodecErrorKind.MESSAGE, "response opcode mismatch: expected ${it or 0x80}, got $opcode")
            }
        }
        expectedRequestId?.let {
            if (requestId != it) {
                error(V1CodecErrorKind.MESSAGE, "request id mismatch: expected $it, got $requestId")
            }
        }

        if (status == V1Status.UNSUPPORTED) {
            error(V1CodecErrorKind.MESSAGE, "UNSUPPORTED only appears in the fixed unknown response")
        }
        val command = opcode and 0x7f
        val allowed = ALLOWED_STATUSES[command]
        if (allowed != null && status !in allowed) {
            error(V1CodecErrorKind.STATUS, "status $status is not allowed for command $command")
        }
        when (status) {
            V1Status.OK -> {
                if (command == V1Contract.ACK_OPERATION && payload.isNotEmpty()) {
                    error(V1CodecErrorKind.LENGTH, "ACK_OPERATION success has no payload")
                }
            }
            V1Status.ACCEPTED -> {
                if (command !in V1Contract.ASYNC_COMMANDS) {
                    error(V1CodecErrorKind.STATUS, "ACCEPTED is not allowed for synchronous command $command")
                }
                if (payload.size != 4) {
                    error(V1CodecErrorKind.LENGTH, "ACCEPTED response must carry a u32 operation id")
                }
            }
            else -> if (payload.isNotEmpty()) {
                error(V1CodecErrorKind.LENGTH, "non-success command responses have no payload")
            }
        }
        return V1Packet(
            opcode = opcode,
            requestId = requestId,
            status = status,
            payload = payload,
        )
    }

    private fun decodeEventEnvelope(raw: ByteArray): V1Packet {
        if (raw.size < V1Contract.EVENT_HEADER_BYTES) {
            error(V1CodecErrorKind.LENGTH, "event shorter than 2-byte header")
        }
        val eventId = raw[1].toInt() and 0xff
        if (eventId !in V1Contract.WIFI_STATUS..V1Contract.OPERATION_COMPLETE) {
            error(V1CodecErrorKind.MESSAGE, "unknown event id $eventId")
        }
        return V1Packet(
            opcode = V1Contract.EVENT_MARKER,
            requestId = eventId,
            status = V1Status.OK,
            payload = raw.copyOfRange(V1Contract.EVENT_HEADER_BYTES, raw.size),
            event = true,
        )
    }

    fun decodeInfo(packet: V1Packet): V1Info {
        if (packet.event || packet.opcode != (V1Contract.GET_INFO or V1Contract.RESPONSE_OPCODE_MASK)) {
            error(V1CodecErrorKind.MESSAGE, "not a GET_INFO response")
        }
        if (packet.status != V1Status.OK) error(V1CodecErrorKind.STATUS, "GET_INFO payload requires OK")
        val reader = Reader(packet.payload)
        val protocolMajor = reader.u8()
        val protocolMinor = reader.u8()
        if (protocolMajor != V1Contract.PROTOCOL_MAJOR || protocolMinor != V1Contract.PROTOCOL_MINOR) {
            error(
                V1CodecErrorKind.MESSAGE,
                "unsupported protocol version $protocolMajor.$protocolMinor",
            )
        }
        val info = V1Info(
            protocolMajor = protocolMajor,
            protocolMinor = protocolMinor,
            firmwareMajor = reader.u8(),
            firmwareMinor = reader.u8(),
            firmwarePatch = reader.u8(),
            pairingWindowOpen = reader.bool(),
            requiredAttMtu = reader.u16(),
        )
        reader.requireEnd()
        if (info.requiredAttMtu != V1Contract.REQUIRED_ATT_MTU) {
            error(V1CodecErrorKind.VALUE, "required ATT MTU must be ${V1Contract.REQUIRED_ATT_MTU}")
        }
        return info
    }

    fun decodeWifiStatus(packet: V1Packet): V1WifiStatus {
        val isEvent = packet.event && packet.requestId == V1Contract.WIFI_STATUS
        val isResponse = !packet.event &&
            packet.opcode == (V1Contract.GET_STATUS or V1Contract.RESPONSE_OPCODE_MASK)
        if (!isEvent && !isResponse) error(V1CodecErrorKind.MESSAGE, "not a Wi-Fi status packet")
        if (packet.status != V1Status.OK) error(V1CodecErrorKind.STATUS, "Wi-Fi status payload requires OK")
        val reader = Reader(packet.payload)
        val state = WifiState.fromWire(reader.u8())
        val failure = WifiFailure.fromWire(reader.u8())
        val ssid = reader.bytesU8(V1Contract.MAX_SSID_BYTES)
        rejectControlCharacters(decodeStrictUtf8(ssid), "profile SSID")
        reader.requireEnd()
        validateWifiSnapshot(state, failure, ssid)
        return V1WifiStatus(state, failure, ssid)
    }

    private fun validateWifiSnapshot(state: WifiState, failure: WifiFailure, ssid: ByteArray) {
        val allowed = when (state) {
            WifiState.UNAVAILABLE -> setOf(WifiFailure.RADIO, WifiFailure.INTERNAL)
            WifiState.IDLE -> setOf(WifiFailure.NONE)
            WifiState.SCANNING -> setOf(WifiFailure.NONE)
            WifiState.CONNECTING -> setOf(WifiFailure.NONE)
            WifiState.CONNECTED -> setOf(WifiFailure.NONE)
            WifiState.ERROR -> setOf(
                WifiFailure.AUTHENTICATION,
                WifiFailure.AP_NOT_FOUND,
                WifiFailure.TIMEOUT,
                WifiFailure.LINK_LOST,
                WifiFailure.RADIO,
                WifiFailure.STORAGE,
                WifiFailure.INTERNAL,
            )
        }
        if (failure !in allowed) {
            error(V1CodecErrorKind.VALUE, "failure $failure not allowed in state $state")
        }
        val requiresProfile = state in setOf(WifiState.CONNECTING, WifiState.CONNECTED) ||
            failure in setOf(
                WifiFailure.AUTHENTICATION,
                WifiFailure.AP_NOT_FOUND,
                WifiFailure.TIMEOUT,
                WifiFailure.LINK_LOST,
            )
        if (requiresProfile && ssid.isEmpty()) {
            error(V1CodecErrorKind.VALUE, "state $state failure $failure requires a profile SSID")
        }
    }

    fun decodeScanComplete(packet: V1Packet): ScanCompleteResult {
        if (!packet.event || packet.requestId != V1Contract.SCAN_COMPLETE) {
            error(V1CodecErrorKind.MESSAGE, "not a SCAN_COMPLETE event")
        }
        val reader = Reader(packet.payload)
        val operationId = reader.u32()
        if (operationId == 0L) error(V1CodecErrorKind.VALUE, "operation id must be nonzero")
        val failure = WifiFailure.fromWire(reader.u8())
        if (failure !in setOf(WifiFailure.NONE, WifiFailure.TIMEOUT, WifiFailure.RADIO, WifiFailure.INTERNAL)) {
            error(V1CodecErrorKind.VALUE, "failure $failure not allowed for SCAN")
        }
        val count = reader.u8()
        if (count > V1Contract.MAX_SCAN_NETWORKS) {
            error(V1CodecErrorKind.LENGTH, "scan result carries $count networks")
        }
        if (failure != WifiFailure.NONE && count != 0) {
            error(V1CodecErrorKind.VALUE, "failed scan must carry empty results")
        }
        val networks = List(count) { readScanNetwork(reader) }
        reader.requireEnd()
        return ScanCompleteResult(operationId, failure, networks)
    }

    fun decodeOperationComplete(packet: V1Packet): OperationCompleteResult {
        if (!packet.event || packet.requestId != V1Contract.OPERATION_COMPLETE) {
            error(V1CodecErrorKind.MESSAGE, "not an OPERATION_COMPLETE event")
        }
        val reader = Reader(packet.payload)
        val operationId = reader.u32()
        if (operationId == 0L) error(V1CodecErrorKind.VALUE, "operation id must be nonzero")
        val operation = Operation.fromWire(reader.u8())
        if (operation == Operation.SCAN) {
            error(V1CodecErrorKind.VALUE, "SCAN has its own terminal event")
        }
        val failure = WifiFailure.fromWire(reader.u8())
        reader.requireEnd()
        validateFailureMatrix(operation, failure)
        return OperationCompleteResult(operationId, operation, failure)
    }

    fun decodeOperationId(packet: V1Packet): Long {
        if (packet.event || packet.status != V1Status.ACCEPTED) {
            error(V1CodecErrorKind.STATUS, "operation id payload requires ACCEPTED")
        }
        val reader = Reader(packet.payload)
        val operationId = reader.u32()
        reader.requireEnd()
        if (operationId == 0L) error(V1CodecErrorKind.VALUE, "operation id must be nonzero")
        return operationId
    }

    fun decodeOperationRecord(packet: V1Packet): V1OperationRecord {
        if (packet.event || packet.opcode != (V1Contract.GET_OPERATION or V1Contract.RESPONSE_OPCODE_MASK)) {
            error(V1CodecErrorKind.MESSAGE, "not a GET_OPERATION response")
        }
        if (packet.status != V1Status.OK) error(V1CodecErrorKind.STATUS, "operation record requires OK")
        val reader = Reader(packet.payload)
        val operationId = reader.u32()
        if (operationId == 0L) error(V1CodecErrorKind.VALUE, "operation id must be nonzero")
        val operation = Operation.fromWire(reader.u8())
        val phase = OperationPhase.fromWire(reader.u8())
        val failure = WifiFailure.fromWire(reader.u8())
        val count = reader.u8()
        if (count > V1Contract.MAX_SCAN_NETWORKS) {
            error(V1CodecErrorKind.LENGTH, "operation record carries $count networks")
        }
        val networks = List(count) { readScanNetwork(reader) }
        reader.requireEnd()

        when (phase) {
            OperationPhase.ACTIVE -> {
                if (failure != WifiFailure.NONE) {
                    error(V1CodecErrorKind.VALUE, "active operation record must have NONE failure")
                }
                if (count != 0) {
                    error(V1CodecErrorKind.VALUE, "active operation record must have empty results")
                }
            }
            OperationPhase.SUCCEEDED -> {
                if (failure != WifiFailure.NONE) {
                    error(V1CodecErrorKind.VALUE, "succeeded operation record must have NONE failure")
                }
                if (operation != Operation.SCAN && count != 0) {
                    error(V1CodecErrorKind.VALUE, "non-scan succeeded record must have empty results")
                }
            }
            OperationPhase.FAILED -> {
                if (failure == WifiFailure.NONE) {
                    error(V1CodecErrorKind.VALUE, "failed operation record must carry a failure")
                }
                if (count != 0) {
                    error(V1CodecErrorKind.VALUE, "failed operation record must have empty results")
                }
            }
        }
        validateFailureMatrix(operation, failure)
        return V1OperationRecord(operationId, operation, phase, failure, networks)
    }

    private fun readScanNetwork(reader: Reader): V1ScanNetwork {
        val ssid = reader.bytesU8(V1Contract.MAX_SSID_BYTES)
        validateSsidBytes(ssid)
        val security = WifiSecurity.fromWire(reader.u8())
        val rssi = reader.i8()
        if (rssi < -127 || rssi > 127) {
            error(V1CodecErrorKind.VALUE, "RSSI outside -127..127")
        }
        return V1ScanNetwork(ssid, security, rssi)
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

private fun Reader.u16(): Int {
    val low = u8()
    val high = u8()
    return low or (high shl 8)
}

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
    data class Authenticated(override val connection: V1ConnectionIdentity) : V1TransportEvent
    /** System pairing UI is required; passkey is intentionally never supplied by the app. */
    data class PairingRequired(
        override val connection: V1ConnectionIdentity,
        @Deprecated("Pairing passkeys must remain in the Android system UI")
        val passkey: Int? = null,
    ) : V1TransportEvent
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
    val attMtu: Int get() = V1Contract.REQUIRED_ATT_MTU
    val pairingInProgress: Boolean get() = false
    suspend fun discoverDevices(): List<V1DeviceCandidate>
    suspend fun connect(address: String): V1ConnectionIdentity
    suspend fun exchange(request: ByteArray): ByteArray
    suspend fun disconnect()
    override fun close() {}
}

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

/**
 * Small command client: one connection, one operation slot, explicit
 * operation recovery via GET_OPERATION/ACK_OPERATION.
 */
class V1DeviceLinkClient(
    private val transport: V1Transport,
) : AutoCloseable {
    private val mutex = Mutex()
    val events: Flow<V1TransportEvent> = transport.events
    private var nextRequestId = 1
    private val connected = AtomicBoolean(false)
    private var selectedAddress: String? = null
    private var activeConnection: V1ConnectionIdentity? = null

    val attMtu: Int get() = transport.attMtu
    val pairingInProgress: Boolean get() = transport.pairingInProgress

    suspend fun discoverDevices(): List<V1DeviceCandidate> = transport.discoverDevices()

    suspend fun connect(address: String): V1ConnectionIdentity = mutex.withLock {
        if (connected.get() && !selectedAddress.equals(address, ignoreCase = true)) {
            try {
                transport.disconnect()
            } finally {
                connected.set(false)
                activeConnection = null
            }
        }
        if (!connected.get()) {
            activeConnection = transport.connect(address)
            connected.set(true)
            selectedAddress = address
            nextRequestId = 1
        }
        checkNotNull(activeConnection)
    }

    suspend fun getInfo(): V1Info =
        request(V1Contract.GET_INFO, V1Status.OK) { sequence ->
            V1Codec.encodeGetInfoRequest(sequence)
        }.let(V1Codec::decodeInfo)

    suspend fun getStatus(): V1WifiStatus =
        request(V1Contract.GET_STATUS, V1Status.OK) { sequence ->
            V1Codec.encodeGetStatusRequest(sequence)
        }.let(V1Codec::decodeWifiStatus)

    suspend fun scan(): Long =
        request(V1Contract.SCAN, V1Status.ACCEPTED) { sequence ->
            V1Codec.encodeScanRequest(sequence)
        }.let(V1Codec::decodeOperationId)

    suspend fun setCredentials(
        ssid: ByteArray,
        password: ByteArray,
        security: WifiSecurity,
    ): Long = request(V1Contract.SET_CREDENTIALS, V1Status.ACCEPTED) { sequence ->
        V1Codec.encodeSetCredentialsRequest(sequence, ssid, password, security)
    }.let(V1Codec::decodeOperationId)

    suspend fun connectWifi(): Long =
        request(V1Contract.CONNECT, V1Status.ACCEPTED) { sequence ->
            V1Codec.encodeConnectRequest(sequence)
        }.let(V1Codec::decodeOperationId)

    suspend fun disconnectWifi(): Long =
        request(V1Contract.DISCONNECT, V1Status.ACCEPTED) { sequence ->
            V1Codec.encodeDisconnectRequest(sequence)
        }.let(V1Codec::decodeOperationId)

    suspend fun forget(): Long =
        request(V1Contract.FORGET, V1Status.ACCEPTED) { sequence ->
            V1Codec.encodeForgetRequest(sequence)
        }.let(V1Codec::decodeOperationId)

    /** Returns the retained operation record, or null when no record exists. */
    suspend fun getOperation(): V1OperationRecord? {
        val packet = exchange(V1Contract.GET_OPERATION) { sequence ->
            V1Codec.encodeGetOperationRequest(sequence)
        }
        return when (packet.status) {
            V1Status.OK -> V1Codec.decodeOperationRecord(packet)
            V1Status.NOT_FOUND -> null
            else -> throw V1RemoteException(packet.status, V1Contract.GET_OPERATION)
        }
    }

    /** Returns true when the terminal record was cleared, false when none matched. */
    suspend fun ackOperation(operationId: Long): Boolean {
        val packet = exchange(V1Contract.ACK_OPERATION) { sequence ->
            V1Codec.encodeAckOperationRequest(sequence, operationId)
        }
        return when (packet.status) {
            V1Status.OK -> true
            V1Status.NOT_FOUND -> false
            else -> throw V1RemoteException(packet.status, V1Contract.ACK_OPERATION)
        }
    }

    /**
     * Contract reconnect procedure: GET_INFO, GET_OPERATION, GET_STATUS.
     * Does not ACK; the caller must persist a terminal record first.
     */
    suspend fun syncAfterConnect(): V1SyncResult {
        return try {
            val info = getInfo()
            if (transport.attMtu < V1Contract.REQUIRED_ATT_MTU) {
                val negotiatedMtu = transport.attMtu
                retireConnection()
                V1SyncResult.MtuTooSmall(info, negotiatedMtu)
            } else {
                V1SyncResult.Ready(
                    V1ReconnectSnapshot(
                        info = info,
                        operation = getOperation(),
                        wifi = getStatus(),
                    ),
                )
            }
        } catch (error: CancellationException) {
            retireConnectionAfterCancellation()
            throw error
        } catch (error: Throwable) {
            retireConnection()
            throw error
        }
    }

    /** ACKs a retained terminal record. ACTIVE and missing records are left untouched. */
    suspend fun ackTerminalIfNeeded(record: V1OperationRecord?): Boolean {
        if (record == null || record.phase == OperationPhase.ACTIVE) return false
        return ackOperation(record.operationId)
    }

    fun markDisconnected(connection: V1ConnectionIdentity) {
        if (activeConnection == connection) {
            connected.set(false)
            activeConnection = null
        }
    }

    suspend fun disconnect() = mutex.withLock {
        connected.set(false)
        activeConnection = null
        try {
            transport.disconnect()
        } catch (error: CancellationException) {
            retireConnectionAfterCancellation(force = true)
            throw error
        } catch (error: Throwable) {
            // Keep the client state retired, but expose teardown failures so
            // the caller can report a potentially incomplete Bluetooth cleanup.
            throw error
        }
    }

    override fun close() {
        connected.set(false)
        activeConnection = null
        transport.close()
    }

    private suspend fun request(
        opcode: Int,
        expectedStatus: V1Status,
        encoder: (Int) -> ByteArray,
    ): V1Packet {
        val packet = exchange(opcode, encoder)
        if (packet.status != expectedStatus) {
            throw V1RemoteException(packet.status, opcode)
        }
        return packet
    }

    private suspend fun exchange(
        opcode: Int,
        encoder: (Int) -> ByteArray,
    ): V1Packet = mutex.withLock {
        if (!connected.get()) {
            val address = selectedAddress ?: transport.discoverDevices().singleOrNull()?.address
                ?: throw V1BleException("发送命令前请先选择一台 Device Link v1 设备")
            activeConnection = transport.connect(address)
            connected.set(true)
            selectedAddress = address
            nextRequestId = 1
        }
        val requestId = nextRequestId
        nextRequestId = if (nextRequestId == 255) 1 else nextRequestId + 1
        val request = encoder(requestId)
        try {
            requireV1Mtu(transport.attMtu, opcode)
            val rawResponse = try {
                transport.exchange(request)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                retireConnection()
                throw error
            }
            try {
                V1Codec.decodeResponse(rawResponse, expectedOpcode = opcode, expectedRequestId = requestId)
            } catch (error: Throwable) {
                retireConnection()
                throw error
            }
        } catch (error: CancellationException) {
            retireConnectionAfterCancellation()
            throw error
        } catch (error: Throwable) {
            retireConnection()
            throw error
        } finally {
            request.fill(0)
        }
    }

    private suspend fun retireConnection() {
        val shouldDisconnect = connected.getAndSet(false) || activeConnection != null
        activeConnection = null
        if (!shouldDisconnect) return
        try {
            transport.disconnect()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            // The failed link is already unusable; the next call will retry connect.
        }
    }

    private suspend fun retireConnectionAfterCancellation(force: Boolean = false) {
        val shouldDisconnect = connected.getAndSet(false) || activeConnection != null
        activeConnection = null
        if (!force && !shouldDisconnect) return
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            try {
                transport.disconnect()
            } catch (_: Throwable) {
                // Preserve the caller's original cancellation.
            }
        }
    }
}
