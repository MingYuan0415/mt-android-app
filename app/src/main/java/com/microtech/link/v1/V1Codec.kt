package com.microtech.link.v1

import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import kotlin.text.CharCategory

private val WEATHER_STATUSES = setOf(
    V1Status.OK, V1Status.INVALID_ARGUMENT, V1Status.UNAVAILABLE, V1Status.STORAGE,
    V1Status.MTU_TOO_SMALL, V1Status.INTERNAL,
)

private val ALLOWED_STATUSES: Map<Int, Set<V1Status>> = mapOf(
    V1Contract.SET_WEATHER_LOCATION to WEATHER_STATUSES,
    V1Contract.CLEAR_WEATHER_LOCATION to WEATHER_STATUSES,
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

internal fun responseCorrelationError(packet: V1Packet, opcode: Int?, requestId: Int?): String? {
    val command = if (packet.applicationError) packet.offendingOpcode else packet.opcode and 0x7f
    return when {
        packet.event -> "事件数据包不能完成命令交换"
        opcode != null && command != opcode -> "响应 opcode 不匹配：期望 $opcode，实际收到 $command"
        requestId != null && packet.requestId != requestId ->
            "响应 request ID 不匹配：期望 $requestId，实际收到 ${packet.requestId}"
        else -> null
    }
}

object V1Codec {
    fun encodeRequest(opcode: Int, requestId: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        validateRequestEnvelope(opcode, requestId, payload.size)
        return byteArrayOf(opcode.toByte(), requestId.toByte()) + payload
    }

    private fun validateRequestEnvelope(opcode: Int, requestId: Int, payloadSize: Int) {
        if (opcode !in 1..0x7f || opcode == V1Contract.RESERVED_OPCODE) {
            error(V1CodecErrorKind.VALUE, "reserved or invalid request opcode $opcode")
        }
        validateRequestId(requestId)
        if (payloadSize > V1Contract.MAX_ATT_VALUE_BYTES - V1Contract.REQUEST_HEADER_BYTES) {
            error(V1CodecErrorKind.LENGTH, "request exceeds ATT value budget")
        }
    }

    private fun validateRequestId(requestId: Int) {
        if (requestId !in V1Contract.REQUEST_ID_MIN..V1Contract.REQUEST_ID_MAX) {
            error(V1CodecErrorKind.VALUE, "request id must be ${V1Contract.REQUEST_ID_MIN}..${V1Contract.REQUEST_ID_MAX}")
        }
    }

    fun encodeSetWeatherLocationRequest(requestId: Int, latitudeE2: Int, longitudeE2: Int): ByteArray {
        if (latitudeE2 !in -9000..9000 || longitudeE2 !in -18000..18000) {
            error(V1CodecErrorKind.VALUE, "Weather coordinates outside WGS84 bounds")
        }
        return encodeRequest(
            V1Contract.SET_WEATHER_LOCATION,
            requestId,
            byteArrayOf(
                latitudeE2.toByte(), (latitudeE2 shr 8).toByte(),
                longitudeE2.toByte(), (longitudeE2 shr 8).toByte(),
            ),
        )
    }

    fun encodeClearWeatherLocationRequest(requestId: Int): ByteArray =
        encodeRequest(V1Contract.CLEAR_WEATHER_LOCATION, requestId)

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
        val packet = decodeEnvelope(raw)
        if (expectedOpcode != null || expectedRequestId != null) {
            responseCorrelationError(packet, expectedOpcode, expectedRequestId)?.let {
                error(V1CodecErrorKind.MESSAGE, it)
            }
        }
        return packet
    }

    private fun decodeEnvelope(raw: ByteArray): V1Packet {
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
        validateRequestId(requestId)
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
            if (offending in ALLOWED_STATUSES) {
                error(V1CodecErrorKind.MESSAGE, "offending opcode $offending is a known command")
            }
            if ((offending and 0x80) != 0) {
                error(V1CodecErrorKind.MESSAGE, "offending opcode $offending has bit 7 set")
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

        val command = opcode and 0x7f
        val allowed = ALLOWED_STATUSES[command]
            ?: error(V1CodecErrorKind.MESSAGE, "unknown response opcode 0x%02x".format(opcode))
        if (status == V1Status.UNSUPPORTED) {
            error(V1CodecErrorKind.MESSAGE, "UNSUPPORTED only appears in the fixed unknown response")
        }
        if (status !in allowed) {
            error(V1CodecErrorKind.STATUS, "status $status is not allowed for command $command")
        }
        when (status) {
            V1Status.OK -> {
                val emptyReply = command == V1Contract.ACK_OPERATION ||
                    command == V1Contract.SET_WEATHER_LOCATION || command == V1Contract.CLEAR_WEATHER_LOCATION
                if (emptyReply && payload.isNotEmpty()) {
                    error(V1CodecErrorKind.LENGTH, "Command $command success has no payload")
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

private fun Reader.u16(): Int {
    val low = u8()
    val high = u8()
    return low or (high shl 8)
}
