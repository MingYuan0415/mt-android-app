package com.microtech.link.v3

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceLinkV3Test {
    @Test
    fun codecMatchesPinnedGoldenBytes() {
        val cases = goldenCases()
        assertArrayEquals(cases.getValue("get-info-request"), V3Codec.encodeGetInfoRequest(1))
        assertArrayEquals(cases.getValue("get-status-request"), V3Codec.encodeGetStatusRequest(2))
        assertArrayEquals(
            cases.getValue("start-scan-request"),
            V3Codec.encodeStartScanRequest(sequence = 5, forceRefresh = false),
        )
        assertArrayEquals(
            cases.getValue("set-credentials-request"),
            V3Codec.encodeSetCredentialsRequest(
                sequence = 3,
                ssid = "MTB".encodeToByteArray(),
                password = "password".encodeToByteArray(),
                security = WifiSecurity.PERSONAL,
                autoConnect = true,
            ),
        )
        assertArrayEquals(
            cases.getValue("scan-page-request"),
            V3Codec.encodeScanPageRequest(sequence = 6, generation = 1, page = 0),
        )
        assertArrayEquals(
            cases.getValue("set-auto-connect-request"),
            V3Codec.encodeSetAutoConnectRequest(sequence = 9, enabled = true),
        )
        assertArrayEquals(
            cases.getValue("connect-request"),
            V3Codec.encodeSimpleRequest(sequence = 4, opcode = V3Contract.CONNECT),
        )
        assertArrayEquals(
            cases.getValue("disconnect-request"),
            V3Codec.encodeSimpleRequest(sequence = 7, opcode = V3Contract.DISCONNECT),
        )
        assertArrayEquals(
            cases.getValue("forget-request"),
            V3Codec.encodeSimpleRequest(sequence = 8, opcode = V3Contract.FORGET),
        )
    }

    @Test
    fun fixedPayloadsDecodeStrictly() {
        val cases = goldenCases()
        val info = V3Codec.decodeInfo(
            V3Codec.decodeResponse(cases.getValue("get-info-response"), 1, 1),
        )
        assertEquals(V3Info(3, 0, "1.0", true), info)

        val status = V3Codec.decodeWifiStatus(
            V3Codec.decodeResponse(cases.getValue("get-status-response"), 2, 2),
        )
        assertEquals(WifiState.IDLE, status.state)
        assertEquals(WifiFailure.NONE, status.failure)
        assertTrue(status.ssid.isEmpty())
        assertFalse(status.hasIpv4)
        assertFalse(status.profilePersisted)
        assertTrue(status.autoConnect)

        val page = V3Codec.decodeScanPage(
            V3Codec.decodeResponse(cases.getValue("scan-page-response"), 4, 6),
        )
        assertEquals(1L, page.generation)
        assertEquals(1, page.networks.size)
        assertEquals("MT", page.networks.single().ssid.decodeToString())
        assertEquals(-42, page.networks.single().rssiDbm)
    }

    @Test
    fun invalidLengthUnknownStatusAndLowMtuAreRejected() {
        assertThrows(V3CodecException::class.java) {
            V3Codec.decodeResponse(byteArrayOf(3, 1, 1))
        }
        assertThrows(V3CodecException::class.java) {
            V3Codec.decodeResponse(byteArrayOf(3, 1, 1, 99))
        }
        assertThrows(V3CodecException::class.java) { requireV3Mtu(246) }
        assertEquals(247, requireV3Mtu(247))

        val unknown = V3Codec.decodeResponse(goldenCases().getValue("unknown-operation"))
        assertEquals(127, unknown.opcode)
        assertEquals(V3Status.UNSUPPORTED, unknown.status)
    }

    @Test
    fun payloadStatusAndEventIdentityAreStrict() {
        val info = goldenCases().getValue("get-info-response").clone()
        info[4] = 2
        assertThrows(V3CodecException::class.java) {
            V3Codec.decodeInfo(V3Codec.decodeResponse(info))
        }

        val status = goldenCases().getValue("get-status-response").clone()
        status[3] = V3Status.ACCEPTED.wireValue.toByte()
        assertThrows(V3CodecException::class.java) {
            V3Codec.decodeWifiStatus(V3Codec.decodeResponse(status))
        }

        val event = goldenCases().getValue("wifi-status-event").clone()
        event[2] = 1
        assertThrows(V3CodecException::class.java) { V3Codec.decodeResponse(event) }
    }

    @Test
    fun fakePeerReturnsBusyWithoutRetiringConnection() = runTest {
        val peer = FakeV3Transport { request ->
            response(request, V3Status.BUSY)
        }
        val client = V3DeviceLinkClient(peer)

        val failure = try {
            client.connectWifi()
            error("expected BUSY")
        } catch (error: V3RemoteException) {
            error
        }

        assertEquals(V3Status.BUSY, failure.status)
        assertEquals(1, peer.connectCount)
        client.close()
    }

    @Test
    fun oneOutstandingCommandAndSequenceValidation() = runTest {
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        var calls = 0
        val peer = FakeV3Transport { request ->
            calls += 1
            if (calls == 1) {
                firstEntered.complete(Unit)
                releaseFirst.await()
            }
            response(request, V3Status.OK, getStatusPayload())
        }
        val client = V3DeviceLinkClient(peer)

        val first = async { client.getStatus() }
        firstEntered.await()
        val second = async { client.getStatus() }
        assertEquals(1, calls)
        releaseFirst.complete(Unit)
        first.await()
        second.await()

        assertEquals(2, calls)
        assertEquals(listOf(1, 2), peer.requests.map { it[2].toInt() and 0xff })
        client.close()
    }

    @Test
    fun disconnectAndMismatchedSequenceRequireFreshConnection() = runTest {
        var mismatch = true
        val peer = FakeV3Transport { request ->
            if (mismatch) {
                mismatch = false
                response(request.clone().also { it[2] = 99 }, V3Status.OK, getStatusPayload())
            } else {
                response(request, V3Status.OK, getStatusPayload())
            }
        }
        val client = V3DeviceLinkClient(peer)

        val firstFailure = try {
            client.getStatus()
            null
        } catch (error: Throwable) {
            error
        }
        assertTrue(firstFailure is V3CodecException)
        client.getStatus()

        assertEquals(2, peer.connectCount)
        assertEquals(1, peer.requests.last()[2].toInt() and 0xff)
        client.close()
    }

    @Test
    fun notificationAndPasskeyStatesReachSuccessAndFailure() = runTest {
        val peer = FakeV3Transport { request -> response(request, V3Status.ACCEPTED) }
        val client = V3DeviceLinkClient(peer)
        val received = async { client.events.first() }
        val event = V3TransportEvent.PacketReceived(
            V3Codec.decodeResponse(goldenCases().getValue("wifi-status-event")),
        )
        peer.emit(event)
        assertEquals(event, received.await())

        val pairing = V3PairingStateMachine()
        pairing.begin()
        pairing.systemPairingStarted()
        pairing.passkeyShown(42)
        assertEquals(42, pairing.state.value.passkey)
        pairing.authenticated()
        assertEquals(V3PairingPhase.AUTHENTICATED, pairing.state.value.phase)
        pairing.failed("mismatch")
        assertEquals(V3PairingPhase.FAILED, pairing.state.value.phase)
        assertEquals("mismatch", pairing.state.value.error)
        client.close()
    }

    private fun goldenCases(): Map<String, ByteArray> {
        val resource = requireNotNull(javaClass.classLoader?.getResourceAsStream("golden.json"))
        val root = resource.bufferedReader().use { JSONObject(it.readText()) }
        val cases = root.getJSONArray("cases")
        return buildMap {
            repeat(cases.length()) { index ->
                val item = cases.getJSONObject(index)
                put(item.getString("id"), item.getString("hex").hexToBytes())
            }
        }
    }

    private fun getStatusPayload(): ByteArray =
        goldenCases().getValue("get-status-response").copyOfRange(4, 14)

    private fun response(request: ByteArray, status: V3Status, payload: ByteArray = ByteArray(0)) =
        byteArrayOf(request[0], request[1], request[2], status.wireValue.toByte()) + payload

    private fun String.hexToBytes(): ByteArray = chunked(2)
        .map { it.toInt(16).toByte() }
        .toByteArray()
}

private class FakeV3Transport(
    private val handler: suspend (ByteArray) -> ByteArray,
) : V3Transport {
    private val mutableEvents = MutableSharedFlow<V3TransportEvent>(replay = 1)
    override val events: Flow<V3TransportEvent> = mutableEvents
    val requests = mutableListOf<ByteArray>()
    var connectCount = 0

    override suspend fun connect() {
        connectCount += 1
        mutableEvents.emit(V3TransportEvent.Connected)
    }

    override suspend fun exchange(request: ByteArray): ByteArray {
        requests += request.copyOf()
        return handler(request.copyOf())
    }

    override suspend fun disconnect() {
        mutableEvents.emit(V3TransportEvent.Disconnected)
    }

    suspend fun emit(event: V3TransportEvent) {
        mutableEvents.emit(event)
    }
}
