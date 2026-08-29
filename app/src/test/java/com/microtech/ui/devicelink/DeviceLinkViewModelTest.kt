package com.microtech.ui.devicelink

import com.microtech.link.v1.FakeV1Transport
import com.microtech.link.v1.V1Contract
import com.microtech.link.v1.V1DeviceLinkClient
import com.microtech.link.v1.V1PairingPhase
import com.microtech.link.v1.V1TransportEvent
import com.microtech.link.v1.v1EchoResponse
import com.microtech.link.v1.v1Hex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceLinkViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setMainDispatcher() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun resetMainDispatcher() {
        Dispatchers.resetMain()
    }

    @Test
    fun queryNotFoundKeepsRecoveredScanOperation() = runTest(dispatcher) {
        var operationQueries = 0
        val peer = FakeV1Transport { request ->
            when (request[0].toInt() and 0xff) {
                V1Contract.GET_INFO -> v1EchoResponse(request, v1Hex("810100010002030401f201"))
                V1Contract.GET_OPERATION -> {
                    operationQueries += 1
                    if (operationQueries == 1) {
                        v1EchoResponse(request, v1Hex("880a00070000000302000104486f6d6502d6"))
                    } else {
                        v1EchoResponse(request, v1Hex("880b04"))
                    }
                }
                V1Contract.GET_STATUS -> v1EchoResponse(request, v1Hex("820200050004486f6d65"))
                V1Contract.ACK_OPERATION -> v1EchoResponse(request, v1Hex("890900"))
                else -> error("unexpected opcode ${request[0].toInt()}")
            }
        }
        val client = V1DeviceLinkClient(peer)
        val viewModel = DeviceLinkViewModel(client)
        val host = DeviceLinkHostState(bluetoothPermissionGranted = true, bluetoothEnabled = true)
        viewModel.onAppForegrounded(host)
        advanceUntilIdle()

        assertNull(viewModel.state.value.operation)
        assertNotNull(viewModel.state.value.lastScan)
        assertEquals("Home", viewModel.state.value.lastScan?.networks?.single()?.ssid?.decodeToString())

        viewModel.getOperation()
        advanceUntilIdle()

        assertNull(viewModel.state.value.operation)
        assertEquals("Home", viewModel.state.value.lastScan?.networks?.single()?.ssid?.decodeToString())
        client.close()
    }

    @Test
    fun queryNotFoundClearsExistingOperation() = runTest(dispatcher) {
        var operationQueries = 0
        val peer = FakeV1Transport { request ->
            when (request[0].toInt() and 0xff) {
                V1Contract.GET_INFO -> v1EchoResponse(request, v1Hex("810100010002030401f201"))
                V1Contract.GET_OPERATION -> {
                    operationQueries += 1
                    if (operationQueries == 1) {
                        v1EchoResponse(request, v1Hex("8808000700000003010000"))
                    } else {
                        v1EchoResponse(request, v1Hex("880b04"))
                    }
                }
                V1Contract.GET_STATUS -> v1EchoResponse(request, v1Hex("820200020000"))
                else -> error("unexpected opcode ${request[0].toInt()}")
            }
        }
        val client = V1DeviceLinkClient(peer)
        val viewModel = DeviceLinkViewModel(client)
        val host = DeviceLinkHostState(bluetoothPermissionGranted = true, bluetoothEnabled = true)
        viewModel.onAppForegrounded(host)
        advanceUntilIdle()
        assertNotNull(viewModel.state.value.operation)

        viewModel.getOperation()
        advanceUntilIdle()

        assertNull(viewModel.state.value.operation)
        client.close()
    }

    @Test
    fun scanCompleteEventAcksAndClearsMatchingOperation() = runTest(dispatcher) {
        val peer = FakeV1Transport { request ->
            when (request[0].toInt() and 0xff) {
                V1Contract.GET_INFO -> v1EchoResponse(request, v1Hex("810100010002030401f201"))
                V1Contract.GET_OPERATION -> v1EchoResponse(request, v1Hex("8808000700000003010000"))
                V1Contract.GET_STATUS -> v1EchoResponse(request, v1Hex("820200020000"))
                V1Contract.ACK_OPERATION -> v1EchoResponse(request, v1Hex("890900"))
                else -> error("unexpected opcode ${request[0].toInt()}")
            }
        }
        val client = V1DeviceLinkClient(peer)
        val viewModel = DeviceLinkViewModel(client)
        val host = DeviceLinkHostState(bluetoothPermissionGranted = true, bluetoothEnabled = true)
        viewModel.onAppForegrounded(host)
        advanceUntilIdle()
        assertEquals(7L, viewModel.state.value.operation?.operationId)

        peer.emit(
            V1TransportEvent.PacketReceived(
                com.microtech.link.v1.V1Codec.decodeResponse(v1Hex("f002070000000000")),
            ),
        )
        advanceUntilIdle()

        assertNull(viewModel.state.value.operation)
        assertEquals(7L, viewModel.state.value.lastScan?.operationId)
        client.close()
    }

    @Test
    fun ackNotFoundClearsMatchingTerminalOperation() = runTest(dispatcher) {
        val peer = FakeV1Transport { request ->
            when (request[0].toInt() and 0xff) {
                V1Contract.GET_INFO -> v1EchoResponse(request, v1Hex("810100010002030401f201"))
                V1Contract.GET_OPERATION -> v1EchoResponse(request, v1Hex("8808000700000003010000"))
                V1Contract.GET_STATUS -> v1EchoResponse(request, v1Hex("820200020000"))
                V1Contract.ACK_OPERATION -> v1EchoResponse(request, v1Hex("890b04"))
                else -> error("unexpected opcode ${request[0].toInt()}")
            }
        }
        val client = V1DeviceLinkClient(peer)
        val viewModel = DeviceLinkViewModel(client)
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()
        assertNotNull(viewModel.state.value.operation)

        viewModel.ackOperation(7L)
        advanceUntilIdle()

        assertNull(viewModel.state.value.operation)
        client.close()
    }

    @Test
    fun protocolErrorInvalidatesSessionSnapshot() = runTest(dispatcher) {
        val peer = FakeV1Transport { request ->
            when (request[0].toInt() and 0xff) {
                V1Contract.GET_INFO -> v1EchoResponse(request, v1Hex("810100010002030401f201"))
                V1Contract.GET_OPERATION -> v1EchoResponse(request, v1Hex("880b04"))
                V1Contract.GET_STATUS -> v1EchoResponse(request, v1Hex("820200020000"))
                else -> error("unexpected opcode ${request[0].toInt()}")
            }
        }
        val client = V1DeviceLinkClient(peer)
        val viewModel = DeviceLinkViewModel(client)
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()
        assertNotNull(viewModel.state.value.info)

        peer.emit(V1TransportEvent.ProtocolError("invalid WIFI_STATUS"))
        advanceUntilIdle()

        assertTrue(peer.connectCount >= 2)
        assertTrue(viewModel.state.value.error == null ||
            viewModel.state.value.error?.contains("invalid WIFI_STATUS") == true)
        client.close()
    }

    @Test
    fun disconnectClearsScanSnapshot() = runTest(dispatcher) {
        val peer = FakeV1Transport { request ->
            when (request[0].toInt() and 0xff) {
                V1Contract.GET_INFO -> v1EchoResponse(request, v1Hex("810100010002030401f201"))
                V1Contract.GET_OPERATION -> v1EchoResponse(request, v1Hex("880b04"))
                V1Contract.GET_STATUS -> v1EchoResponse(request, v1Hex("820200020000"))
                else -> error("unexpected opcode ${request[0].toInt()}")
            }
        }
        val client = V1DeviceLinkClient(peer)
        val viewModel = DeviceLinkViewModel(client)
        val host = DeviceLinkHostState(bluetoothPermissionGranted = true, bluetoothEnabled = true)
        viewModel.onAppForegrounded(host)
        advanceUntilIdle()
        assertNotNull(viewModel.state.value.info)

        peer.emit(com.microtech.link.v1.V1TransportEvent.Disconnected)
        advanceUntilIdle()

        assertNull(viewModel.state.value.info)
        assertNull(viewModel.state.value.lastScan)
        assertNull(viewModel.state.value.lastOperation)
        assertTrue(!viewModel.state.value.connected)
        client.close()
    }

    @Test
    fun pairingPasskeyIsNotClearedByNullPairingRequired() = runTest(dispatcher) {
        val peer = FakeV1Transport { error("no commands") }
        val client = V1DeviceLinkClient(peer)
        val viewModel = DeviceLinkViewModel(client)
        advanceUntilIdle()

        peer.emit(V1TransportEvent.PairingRequired(42))
        advanceUntilIdle()
        assertEquals(42, viewModel.state.value.pairing.passkey)
        assertEquals(V1PairingPhase.VERIFYING_PASSKEY, viewModel.state.value.pairing.phase)

        peer.emit(V1TransportEvent.PairingRequired(null))
        advanceUntilIdle()
        assertEquals(42, viewModel.state.value.pairing.passkey)
        assertEquals(V1PairingPhase.VERIFYING_PASSKEY, viewModel.state.value.pairing.phase)
        client.close()
    }

    @Test
    fun confirmPairingForwardsToTransport() = runTest(dispatcher) {
        val peer = FakeV1Transport { error("no commands") }
        val client = V1DeviceLinkClient(peer)
        val viewModel = DeviceLinkViewModel(client)

        viewModel.confirmPairing()
        assertEquals(true, peer.lastPairingConfirmation)
        viewModel.rejectPairing()
        assertEquals(false, peer.lastPairingConfirmation)
        assertEquals(V1PairingPhase.FAILED, viewModel.state.value.pairing.phase)
        client.close()
    }
}
