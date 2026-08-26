package com.microtech.link.v1

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceLinkV1Test {
    private data class GoldenMessage(
        val id: String,
        val kind: String,
        val requestId: Int?,
        val hex: String,
        val expectedError: String?,
    )

    @Test
    fun requestsEncodeToPinnedGoldenBytes() {
        val cases = golden()
        assertArrayEquals(hex(cases.getValue("get-info-request").hex), V1Codec.encodeGetInfoRequest(1))
        assertArrayEquals(hex(cases.getValue("get-status-request").hex), V1Codec.encodeGetStatusRequest(2))
        assertArrayEquals(hex(cases.getValue("scan-request").hex), V1Codec.encodeScanRequest(3))
        assertArrayEquals(
            hex(cases.getValue("set-credentials-request").hex),
            V1Codec.encodeSetCredentialsRequest(4, "Home".encodeToByteArray(), "password".encodeToByteArray(), WifiSecurity.PERSONAL),
        )
        assertArrayEquals(hex(cases.getValue("connect-request").hex), V1Codec.encodeConnectRequest(5))
        assertArrayEquals(hex(cases.getValue("disconnect-request").hex), V1Codec.encodeDisconnectRequest(6))
        assertArrayEquals(hex(cases.getValue("forget-request").hex), V1Codec.encodeForgetRequest(7))
        assertArrayEquals(hex(cases.getValue("get-operation-request").hex), V1Codec.encodeGetOperationRequest(8))
        assertArrayEquals(hex(cases.getValue("ack-operation-request").hex), V1Codec.encodeAckOperationRequest(9, 1))
    }

    @Test
    fun responsesDecodeFromPinnedGoldenBytes() {
        val cases = golden()
        val info = V1Codec.decodeInfo(decode(cases, "get-info-response", expectedOpcode = 1))
        assertEquals(V1Info(1, 0, 2, 3, 4, true, 498), info)

        val status = V1Codec.decodeWifiStatus(decode(cases, "get-status-response", expectedOpcode = 2))
        assertEquals(WifiState.CONNECTED, status.state)
        assertEquals(WifiFailure.NONE, status.failure)
        assertEquals("Home", status.profileSsid.decodeToString())

        assertEquals(1L, V1Codec.decodeOperationId(decode(cases, "scan-accepted", expectedOpcode = 3)))
        assertEquals(2L, V1Codec.decodeOperationId(decode(cases, "set-credentials-accepted", expectedOpcode = 4)))
        assertEquals(3L, V1Codec.decodeOperationId(decode(cases, "connect-accepted", expectedOpcode = 5)))
        assertEquals(4L, V1Codec.decodeOperationId(decode(cases, "disconnect-accepted", expectedOpcode = 6)))
        assertEquals(5L, V1Codec.decodeOperationId(decode(cases, "forget-accepted", expectedOpcode = 7)))

        val active = V1Codec.decodeOperationRecord(decode(cases, "get-operation-active", expectedOpcode = 8))
        assertEquals(V1OperationRecord(1, Operation.SCAN, OperationPhase.ACTIVE, WifiFailure.NONE, emptyList()), active)

        val terminal = V1Codec.decodeOperationRecord(decode(cases, "get-operation-scan-terminal", expectedOpcode = 8))
        assertEquals(7L, terminal.operationId)
        assertEquals(Operation.SCAN, terminal.operation)
        assertEquals(OperationPhase.SUCCEEDED, terminal.phase)
        assertEquals(WifiFailure.NONE, terminal.failure)
        assertEquals(1, terminal.networks.size)
        assertEquals("Home", terminal.networks.single().ssid.decodeToString())
        assertEquals(WifiSecurity.PERSONAL, terminal.networks.single().security)
        assertEquals(-42, terminal.networks.single().rssiDbm)

        val scanFailed = V1Codec.decodeOperationRecord(decode(cases, "get-operation-scan-failed", expectedOpcode = 8))
        assertEquals(OperationPhase.FAILED, scanFailed.phase)
        assertEquals(WifiFailure.TIMEOUT, scanFailed.failure)
        assertTrue(scanFailed.networks.isEmpty())

        val forget = V1Codec.decodeOperationRecord(decode(cases, "get-operation-forget-succeeded", expectedOpcode = 8))
        assertEquals(Operation.FORGET, forget.operation)
        assertEquals(OperationPhase.SUCCEEDED, forget.phase)

        val connectFailed = V1Codec.decodeOperationRecord(decode(cases, "get-operation-connect-failed", expectedOpcode = 8))
        assertEquals(Operation.CONNECT, connectFailed.operation)
        assertEquals(WifiFailure.AUTHENTICATION, connectFailed.failure)

        assertEquals(V1Status.NOT_FOUND, decode(cases, "get-operation-not-found", expectedOpcode = 8).status)
        assertEquals(V1Status.BUSY, decode(cases, "ack-operation-busy", expectedOpcode = 9).status)
        assertEquals(V1Status.OK, decode(cases, "ack-operation-ok", expectedOpcode = 9).status)
    }

    @Test
    fun applicationErrorEnvelopeDecodesFromPinnedGoldenBytes() {
        val cases = golden()
        val reserved = decode(cases, "reserved-opcode-error")
        assertTrue(reserved.applicationError)
        assertEquals(V1Status.UNSUPPORTED, reserved.status)
        assertEquals(0x70, reserved.offendingOpcode)

        val unknown = decode(cases, "unknown-opcode-error")
        assertTrue(unknown.applicationError)
        assertEquals(V1Status.UNSUPPORTED, unknown.status)
        assertEquals(0x0a, unknown.offendingOpcode)
    }

    @Test
    fun eventsDecodeFromPinnedGoldenBytes() {
        val cases = golden()
        val connected = V1Codec.decodeWifiStatus(decode(cases, "wifi-status-connected"))
        assertTrue(connected == V1WifiStatus(WifiState.CONNECTED, WifiFailure.NONE, "Home".encodeToByteArray()))

        val unavailable = V1Codec.decodeWifiStatus(decode(cases, "wifi-status-unavailable"))
        assertEquals(WifiState.UNAVAILABLE, unavailable.state)
        assertEquals(WifiFailure.RADIO, unavailable.failure)
        assertTrue(unavailable.profileSsid.isEmpty())

        val scan = V1Codec.decodeScanComplete(decode(cases, "scan-complete"))
        assertEquals(1L, scan.operationId)
        assertEquals(WifiFailure.NONE, scan.failure)
        assertEquals(1, scan.networks.size)
        assertEquals(-42, scan.networks.single().rssiDbm)

        val scanFailed = V1Codec.decodeScanComplete(decode(cases, "scan-complete-failed"))
        assertEquals(8L, scanFailed.operationId)
        assertEquals(WifiFailure.TIMEOUT, scanFailed.failure)
        assertTrue(scanFailed.networks.isEmpty())

        val complete = V1Codec.decodeOperationComplete(decode(cases, "operation-complete"))
        assertEquals(2L, complete.operationId)
        assertEquals(Operation.SET_CREDENTIALS, complete.operation)
        assertEquals(WifiFailure.NONE, complete.failure)

        val completeFailed = V1Codec.decodeOperationComplete(decode(cases, "operation-complete-failed"))
        assertEquals(Operation.CONNECT, completeFailed.operation)
        assertEquals(WifiFailure.AUTHENTICATION, completeFailed.failure)

        assertEquals(1, V1Codec.decodeScanComplete(decode(cases, "scan-positive-rssi")).networks.single().rssiDbm)
        assertEquals(0, V1Codec.decodeScanComplete(decode(cases, "scan-rssi-zero")).networks.single().rssiDbm)
        assertEquals(127, V1Codec.decodeScanComplete(decode(cases, "scan-rssi-upper-bound")).networks.single().rssiDbm)
        assertEquals(-127, V1Codec.decodeScanComplete(decode(cases, "scan-rssi-lower-bound")).networks.single().rssiDbm)
    }

    @Test
    fun invalidGoldenMessagesAreRejectedWithExpectedKinds() {
        val cases = golden()
        cases.values.filter { it.expectedError != null && it.id != "request-trailing-byte" }
            .forEach { message ->
                val error = assertThrows(V1CodecException::class.java) {
                    exerciseInvalid(message)
                }
                assertEquals(
                    "case ${message.id} expected ${message.expectedError} but got ${error.kind}",
                    V1CodecErrorKind.valueOf(message.expectedError!!),
                    error.kind,
                )
            }
    }

    @Test
    fun deviceSideRequestValidationHasNoClientEmission() {
        val cases = golden()
        val trailing = cases.getValue("request-trailing-byte")
        assertEquals("request", trailing.kind)
        assertEquals(2, V1Codec.encodeGetInfoRequest(1).size)
    }

    @Test
    fun transportBoundaryAndMtuPolicy() {
        val maximum = ByteArray(495)
        maximum[0] = 0x81.toByte()
        maximum[1] = 1
        maximum[2] = 0
        assertEquals(492, V1Codec.decodeResponse(maximum).payload.size)
        assertThrows(V1CodecException::class.java) { V1Codec.decodeResponse(ByteArray(496)) }
        assertThrows(V1CodecException::class.java) { V1Codec.decodeResponse(ByteArray(0)) }

        assertEquals(23, requireV1Mtu(23, V1Contract.GET_INFO))
        assertThrows(V1CodecException::class.java) { requireV1Mtu(23, V1Contract.GET_STATUS) }
        assertThrows(V1CodecException::class.java) { requireV1Mtu(497, V1Contract.GET_OPERATION) }
        assertEquals(498, requireV1Mtu(498, V1Contract.SCAN))
    }

    @Test
    fun busySurfacesWithoutRetiringConnection() = runTest {
        val peer = FakeV1Transport { request -> response(request, V1Status.BUSY) }
        val client = V1DeviceLinkClient(peer)

        val failure = try {
            client.scan()
            error("expected BUSY")
        } catch (error: V1RemoteException) {
            error
        }

        assertEquals(V1Status.BUSY, failure.status)
        assertEquals(V1Contract.SCAN, failure.opcode)
        assertEquals(1, peer.connectCount)
        client.close()
    }

    @Test
    fun mtuTooSmallSurfacesAsRemoteException() = runTest {
        val peer = FakeV1Transport { request -> response(request, V1Status.MTU_TOO_SMALL) }
        val client = V1DeviceLinkClient(peer)

        val failure = try {
            client.getStatus()
            error("expected MTU_TOO_SMALL")
        } catch (error: V1RemoteException) {
            error
        }

        assertEquals(V1Status.MTU_TOO_SMALL, failure.status)
        client.close()
    }

    @Test
    fun unknownOpcodeEnvelopeSurfacesAsUnsupported() = runTest {
        val peer = FakeV1Transport { request ->
            hex("802b080a")
        }
        val client = V1DeviceLinkClient(peer)

        val failure = try {
            client.getStatus()
            error("expected UNSUPPORTED")
        } catch (error: V1RemoteException) {
            error
        }

        assertEquals(V1Status.UNSUPPORTED, failure.status)
        client.close()
    }

    @Test
    fun acceptedOperationIdAndEventFlow() = runTest {
        val peer = FakeV1Transport { request ->
            response(request, V1Status.ACCEPTED, u32(1))
        }
        val client = V1DeviceLinkClient(peer)
        val received = async { client.events.first() }

        assertEquals(1L, client.scan())

        val event = V1TransportEvent.PacketReceived(
            V1Codec.decodeResponse(hex("f003020000000400")),
        )
        peer.emit(event)
        assertEquals(event, received.await())
        client.close()
    }

    @Test
    fun mismatchedRequestIdRequiresFreshConnection() = runTest {
        var mismatch = true
        val peer = FakeV1Transport { request ->
            if (mismatch) {
                mismatch = false
                byteArrayOf(
                    (request[0].toInt() or 0x80).toByte(),
                    (request[1].toInt() + 1).toByte(),
                    0,
                )
            } else {
                response(request, V1Status.OK, getStatusPayload())
            }
        }
        val client = V1DeviceLinkClient(peer)

        val firstFailure = try {
            client.getStatus()
            null
        } catch (error: Throwable) {
            error
        }
        assertTrue(firstFailure is V1CodecException)
        client.getStatus()

        assertEquals(2, peer.connectCount)
        assertEquals(1, peer.requests.last()[1].toInt() and 0xff)
        client.close()
    }

    @Test
    fun getOperationRecoveryAndAckFlow() = runTest {
        val peer = FakeV1Transport { request ->
            when (request[0].toInt() and 0xff) {
                V1Contract.GET_OPERATION -> echoResponse(request, hex("880a00070000000302000104486f6d6502d6"))
                V1Contract.ACK_OPERATION -> echoResponse(request, hex("890900"))
                else -> error("unexpected opcode ${request[0].toInt()}")
            }
        }
        val client = V1DeviceLinkClient(peer)

        assertNull(client.recover())

        val ackRequest = peer.requests.single { it[0].toInt() == V1Contract.ACK_OPERATION }
        assertArrayEquals(hex("090207000000"), ackRequest)
        assertEquals(1, peer.connectCount)
        client.close()
    }

    @Test
    fun getOperationReturnsNullOnNotFound() = runTest {
        val peer = FakeV1Transport { request -> echoResponse(request, hex("880b04")) }
        val client = V1DeviceLinkClient(peer)

        assertNull(client.getOperation())
        assertEquals(1, peer.connectCount)
        client.close()
    }

    @Test
    fun recoverReturnsActiveRecordWithoutAck() = runTest {
        val peer = FakeV1Transport { request -> echoResponse(request, hex("8808000100000003010000")) }
        val client = V1DeviceLinkClient(peer)

        val record = client.recover()
        assertEquals(Operation.SCAN, record?.operation)
        assertEquals(OperationPhase.ACTIVE, record?.phase)
        assertTrue(peer.requests.none { it[0].toInt() == V1Contract.ACK_OPERATION })
        client.close()
    }

    @Test
    fun ackBusyThrows() = runTest {
        val peer = FakeV1Transport { request -> echoResponse(request, hex("890c02")) }
        val client = V1DeviceLinkClient(peer)

        val failure = try {
            client.ackOperation(1)
            error("expected BUSY")
        } catch (error: V1RemoteException) {
            error
        }

        assertEquals(V1Status.BUSY, failure.status)
        client.close()
    }

    @Test
    fun pairingStateMachineReachesSuccessAndFailure() {
        val pairing = V1PairingStateMachine()
        pairing.begin()
        pairing.systemPairingStarted()
        pairing.passkeyShown(42)
        assertEquals(42, pairing.state.value.passkey)
        assertEquals(V1PairingPhase.VERIFYING_PASSKEY, pairing.state.value.phase)
        pairing.authenticated()
        assertEquals(V1PairingPhase.AUTHENTICATED, pairing.state.value.phase)
        pairing.failed("mismatch")
        assertEquals(V1PairingPhase.FAILED, pairing.state.value.phase)
        assertEquals("mismatch", pairing.state.value.error)
    }

    private fun exerciseInvalid(message: GoldenMessage) {
        val raw = hex(message.hex)
        when (message.kind) {
            "request" -> exerciseInvalidRequest(message.id, raw)
            "response" -> {
                val packet = when (message.id) {
                    "response-wrong-opcode" -> V1Codec.decodeResponse(raw, expectedOpcode = 1, expectedRequestId = 1)
                    else -> V1Codec.decodeResponse(raw)
                }
                when (message.id) {
                    "accepted-operation-id-zero" -> V1Codec.decodeOperationId(packet)
                    "operation-record-active-failure",
                    "operation-record-nonscan-results",
                    "operation-record-failed-with-none",
                    "operation-record-failure-matrix-mismatch",
                    -> V1Codec.decodeOperationRecord(packet)
                    else -> Unit
                }
            }
            "event" -> {
                val packet = V1Codec.decodeResponse(raw)
                when (message.id) {
                    "status-connected-with-failure",
                    "status-connected-without-profile",
                    -> V1Codec.decodeWifiStatus(packet)
                    "scan-failure-with-result",
                    "scan-rssi-below-lower-bound",
                    "scan-empty-ssid",
                    "scan-control-ssid",
                    "scan-count-over-maximum",
                    -> V1Codec.decodeScanComplete(packet)
                    "operation-event-id-zero",
                    "scan-in-generic-operation-event",
                    -> V1Codec.decodeOperationComplete(packet)
                    else -> Unit
                }
            }
            "application_error" -> V1Codec.decodeResponse(raw)
        }
    }

    private fun exerciseInvalidRequest(id: String, raw: ByteArray) {
        when (id) {
            "request-id-zero" -> V1Codec.encodeRequest(V1Contract.GET_INFO, 0)
            "credentials-empty-ssid" -> V1Codec.encodeSetCredentialsRequest(
                4,
                ByteArray(0),
                "password".encodeToByteArray(),
                WifiSecurity.PERSONAL,
            )
            "credentials-invalid-utf8" -> V1Codec.encodeSetCredentialsRequest(
                4,
                byteArrayOf(0xff.toByte()),
                "password".encodeToByteArray(),
                WifiSecurity.PERSONAL,
            )
            "credentials-open-password" -> V1Codec.encodeSetCredentialsRequest(
                4,
                "Home".encodeToByteArray(),
                "x".encodeToByteArray(),
                WifiSecurity.OPEN,
            )
            "credentials-short-password" -> V1Codec.encodeSetCredentialsRequest(
                4,
                "Home".encodeToByteArray(),
                "short".encodeToByteArray(),
                WifiSecurity.PERSONAL,
            )
            "request-trailing-byte" -> error("case request-trailing-byte is a device-side validation")
        }
    }

    private fun decode(
        cases: Map<String, GoldenMessage>,
        id: String,
        expectedOpcode: Int? = null,
    ): V1Packet {
        val message = cases.getValue(id)
        return V1Codec.decodeResponse(
            hex(message.hex),
            expectedOpcode = expectedOpcode,
            expectedRequestId = message.requestId,
        )
    }

    private fun golden(): Map<String, GoldenMessage> {
        val resource = requireNotNull(javaClass.classLoader?.getResourceAsStream("golden.json"))
        val root = resource.bufferedReader().use { JSONObject(it.readText()) }
        val messages = root.getJSONObject("messages")
        return buildMap {
            listOf("valid", "invalid").forEach { section ->
                val array = messages.getJSONArray(section)
                repeat(array.length()) { index ->
                    val item = array.getJSONObject(index)
                    val id = item.getString("id")
                    put(
                        id,
                        GoldenMessage(
                            id = id,
                            kind = item.getString("kind"),
                            requestId = if (item.has("request_id")) item.getInt("request_id") else null,
                            hex = item.getString("hex"),
                            expectedError = item.optString("expected_error").takeIf { it.isNotEmpty() },
                        ),
                    )
                }
            }
        }
    }

    private fun getStatusPayload(): ByteArray = hex("050004486f6d65")

    private fun response(request: ByteArray, status: V1Status, payload: ByteArray = ByteArray(0)) =
        byteArrayOf(
            (request[0].toInt() or 0x80).toByte(),
            request[1],
            status.wireValue.toByte(),
        ) + payload

    private fun echoResponse(request: ByteArray, envelope: ByteArray): ByteArray =
        byteArrayOf(envelope[0], request[1]) + envelope.copyOfRange(2, envelope.size)

    private fun u32(value: Long): ByteArray = byteArrayOf(
        (value and 0xff).toByte(),
        ((value ushr 8) and 0xff).toByte(),
        ((value ushr 16) and 0xff).toByte(),
        ((value ushr 24) and 0xff).toByte(),
    )

    private fun hex(value: String): ByteArray = value.chunked(2)
        .map { it.toInt(16).toByte() }
        .toByteArray()
}

private class FakeV1Transport(
    private val handler: suspend (ByteArray) -> ByteArray,
) : V1Transport {
    private val mutableEvents = MutableSharedFlow<V1TransportEvent>(replay = 1)
    override val events: Flow<V1TransportEvent> = mutableEvents
    val requests = mutableListOf<ByteArray>()
    var connectCount = 0

    override suspend fun connect() {
        connectCount += 1
        mutableEvents.emit(V1TransportEvent.Connected)
    }

    override suspend fun exchange(request: ByteArray): ByteArray {
        requests += request.copyOf()
        return handler(request.copyOf())
    }

    override suspend fun disconnect() {
        mutableEvents.emit(V1TransportEvent.Disconnected)
    }

    suspend fun emit(event: V1TransportEvent) {
        mutableEvents.emit(event)
    }
}