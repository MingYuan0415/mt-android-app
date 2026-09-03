package com.microtech.ui.devicelink

import com.microtech.PreferredDeviceStore
import com.microtech.link.v1.FakeV1Transport
import com.microtech.link.v1.V1BleException
import com.microtech.link.v1.V1Contract
import com.microtech.link.v1.V1ConnectionIdentity
import com.microtech.link.v1.V1DeviceCandidate
import com.microtech.link.v1.V1DeviceLinkClient
import com.microtech.link.v1.V1DisconnectReason
import com.microtech.link.v1.V1PairingPhase
import com.microtech.link.v1.V1PairingFailureReason
import com.microtech.link.v1.V1Status
import com.microtech.link.v1.V1TransportEvent
import com.microtech.link.v1.v1EchoResponse
import com.microtech.link.v1.v1Hex
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
                peer.requireConnection(),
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

        val identity = peer.requireConnection()
        peer.emit(V1TransportEvent.ProtocolError(identity, "invalid WIFI_STATUS"))
        peer.emit(V1TransportEvent.Disconnected(identity, V1DisconnectReason.PROTOCOL_ERROR))
        advanceUntilIdle()

        assertTrue(peer.connectCount >= 2)
        assertTrue(viewModel.state.value.error == null ||
            viewModel.state.value.error?.contains("invalid WIFI_STATUS") == true)
        client.close()
    }

    @Test
    fun unexpectedDisconnectClearsSnapshotThenReconnects() = runTest(dispatcher) {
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

        peer.emit(
            V1TransportEvent.Disconnected(
                peer.requireConnection(),
                V1DisconnectReason.LINK_LOSS,
            ),
        )
        runCurrent()

        assertNull(viewModel.state.value.info)
        assertNull(viewModel.state.value.lastOperation)
        assertTrue(!viewModel.state.value.connected)
        advanceUntilIdle()
        assertNotNull(viewModel.state.value.info)
        assertTrue(viewModel.state.value.connected)
        client.close()
    }

    @Test
    fun pairingRequiredShowsSystemConfirmationWithoutPasskey() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val client = V1DeviceLinkClient(peer)
        val viewModel = DeviceLinkViewModel(client)
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()

        peer.emit(V1TransportEvent.PairingRequired(peer.requireConnection()))
        advanceUntilIdle()
        assertEquals(V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION, viewModel.state.value.pairing.phase)
        client.close()
    }

    @Test
    fun backgroundKeepsPairingConnectionUntilAuthenticationCompletes() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val viewModel = DeviceLinkViewModel(V1DeviceLinkClient(peer))
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()
        val identity = peer.requireConnection()

        peer.emit(V1TransportEvent.PairingRequired(identity))
        advanceUntilIdle()
        viewModel.onAppBackgrounded()
        runCurrent()

        assertEquals(0, peer.disconnectCount)
        peer.emit(V1TransportEvent.Authenticated(identity))
        advanceUntilIdle()

        assertTrue(peer.disconnectCount >= 1)
        assertTrue(!viewModel.state.value.connected)
    }

    @Test
    fun transportPairingStateKeepsConnectionBeforePairingEventIsConsumed() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val viewModel = DeviceLinkViewModel(V1DeviceLinkClient(peer))
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()
        val identity = peer.requireConnection()

        peer.pairingInProgress = true
        viewModel.onAppBackgrounded()
        runCurrent()

        assertEquals(0, peer.disconnectCount)
        peer.pairingInProgress = false
        peer.emit(V1TransportEvent.Authenticated(identity))
        advanceUntilIdle()

        assertTrue(peer.disconnectCount >= 1)
        assertTrue(!viewModel.state.value.connected)
    }

    @Test
    fun authenticationBeforeConnectReturnsDoesNotCancelPairingLease() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val gate = CompletableDeferred<Unit>()
        peer.connectGate = gate
        peer.emitConnectedBeforeReturn = false
        val viewModel = DeviceLinkViewModel(V1DeviceLinkClient(peer))
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        runCurrent()
        val identity = peer.requireConnection()

        peer.pairingInProgress = true
        viewModel.onAppBackgrounded()
        peer.emit(V1TransportEvent.Authenticated(identity))
        runCurrent()

        assertEquals(0, peer.disconnectCount)
        gate.complete(Unit)
        advanceUntilIdle()

        assertTrue(peer.disconnectCount >= 1)
        assertTrue(!viewModel.state.value.connected)
    }

    @Test
    fun disconnectBeforeConnectReturnsCannotResurrectConnection() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val gate = CompletableDeferred<Unit>()
        peer.connectGate = gate
        peer.emitConnectedBeforeReturn = false
        val viewModel = DeviceLinkViewModel(V1DeviceLinkClient(peer))
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        runCurrent()
        val identity = peer.requireConnection()

        peer.emit(V1TransportEvent.Disconnected(identity, V1DisconnectReason.PAIRING_FAILED))
        runCurrent()
        gate.complete(Unit)
        advanceUntilIdle()

        assertTrue(!viewModel.state.value.connected)
        assertTrue(viewModel.state.value.error?.contains("初始化完成前已断开") == true)
        assertEquals(1, peer.connectCount)
        peer.close()
    }

    @Test
    fun unexpectedTransportEventCompletionClosesClientAndSurfacesError() = runTest(dispatcher) {
        val peer = FakeV1Transport(eventsOverride = emptyFlow()) { request -> readyResponse(request) }
        val viewModel = DeviceLinkViewModel(V1DeviceLinkClient(peer))

        runCurrent()

        assertTrue(peer.closed)
        assertTrue(!viewModel.state.value.connected)
        assertTrue(viewModel.state.value.error?.contains("意外结束") == true)
    }

    @Test
    fun returningForegroundCancelsPendingPairingDisconnect() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val viewModel = DeviceLinkViewModel(V1DeviceLinkClient(peer))
        val host = DeviceLinkHostState(true, true)
        viewModel.onAppForegrounded(host)
        advanceUntilIdle()
        val identity = peer.requireConnection()

        peer.emit(V1TransportEvent.PairingRequired(identity))
        advanceUntilIdle()
        viewModel.onAppBackgrounded()
        runCurrent()
        viewModel.onAppForegrounded(host)
        advanceUntilIdle()
        peer.emit(V1TransportEvent.Authenticated(identity))
        advanceUntilIdle()

        assertEquals(0, peer.disconnectCount)
        assertTrue(viewModel.state.value.connected)
        viewModel.onAppBackgrounded()
        advanceUntilIdle()
    }

    @Test
    fun pairingFailureRemainsVisibleAfterTransportDisconnect() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val client = V1DeviceLinkClient(peer)
        val viewModel = DeviceLinkViewModel(client)
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()

        val identity = peer.requireConnection()
        peer.emit(
            V1TransportEvent.PairingFailed(
                identity,
                V1PairingFailureReason.TIMEOUT,
                "系统配对确认超时",
            ),
        )
        advanceUntilIdle()
        peer.emit(V1TransportEvent.Disconnected(identity, V1DisconnectReason.PAIRING_FAILED))
        advanceUntilIdle()

        assertEquals(V1PairingPhase.FAILED, viewModel.state.value.pairing.phase)
        assertEquals("系统配对确认超时", viewModel.state.value.pairing.error)
        assertEquals(1, peer.connectCount)
        client.close()
    }

    @Test
    fun pairingLinkLossDoesNotEnterAutomaticReconnect() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val client = V1DeviceLinkClient(peer)
        val viewModel = DeviceLinkViewModel(client)
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()
        val identity = peer.requireConnection()

        peer.emit(V1TransportEvent.PairingRequired(identity))
        peer.emit(
            V1TransportEvent.PairingFailed(
                identity,
                V1PairingFailureReason.LINK_LOSS,
                "配对期间 Bluetooth 链路断开",
            ),
        )
        peer.emit(V1TransportEvent.Disconnected(identity, V1DisconnectReason.LINK_LOSS))
        advanceUntilIdle()

        assertEquals(1, peer.connectCount)
        assertEquals(V1PairingPhase.FAILED, viewModel.state.value.pairing.phase)
        assertTrue(viewModel.state.value.error?.contains("配对期间 Bluetooth 链路断开") == true)
        client.close()
    }

    @Test
    fun ordinaryBackgroundClearsAuthenticatedPairingPresentation() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val client = V1DeviceLinkClient(peer)
        val viewModel = DeviceLinkViewModel(client)
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()

        peer.emit(V1TransportEvent.Authenticated(peer.requireConnection()))
        advanceUntilIdle()
        assertEquals(V1PairingPhase.AUTHENTICATED, viewModel.state.value.pairing.phase)

        viewModel.onAppBackgrounded()
        runCurrent()

        assertEquals(V1PairingPhase.IDLE, viewModel.state.value.pairing.phase)
        client.close()
    }

    @Test
    fun retiredProtocolDisconnectDoesNotOverwriteRecoveryDiagnosis() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val client = V1DeviceLinkClient(peer)
        val viewModel = DeviceLinkViewModel(client)
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()
        val identity = peer.requireConnection()

        peer.emit(V1TransportEvent.ProtocolError(identity, "malformed terminal event"))
        runCurrent()
        peer.emit(V1TransportEvent.Disconnected(identity, V1DisconnectReason.PROTOCOL_ERROR))
        runCurrent()

        assertTrue(viewModel.state.value.error?.contains("malformed terminal event") == true)
        client.close()
    }

    @Test
    fun multipleDevicesRequireSelectionAndPersistSuccessfulChoice() = runTest(dispatcher) {
        val peer = FakeV1Transport(
            candidates = listOf(
                V1DeviceCandidate("00:00:00:00:00:01", "First", -40, false),
                V1DeviceCandidate("00:00:00:00:00:02", "Second", -50, true),
            ),
        ) { request -> readyResponse(request) }
        val store = TestPreferredDeviceStore()
        val viewModel = DeviceLinkViewModel(V1DeviceLinkClient(peer), store)

        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()

        assertEquals(2, viewModel.state.value.devices.size)
        assertEquals(0, peer.connectCount)
        viewModel.connect("00:00:00:00:00:02")
        advanceUntilIdle()

        assertEquals(listOf("00:00:00:00:00:02"), peer.connectedAddresses)
        assertEquals("00:00:00:00:00:02", store.address)
    }

    @Test
    fun selectingDeviceDoesNotStartConnection() = runTest(dispatcher) {
        val candidates = listOf(
            V1DeviceCandidate("00:00:00:00:00:01", "First", -40, false),
            V1DeviceCandidate("00:00:00:00:00:02", "Second", -50, true),
        )
        val peer = FakeV1Transport(candidates = candidates) { request -> readyResponse(request) }
        val viewModel = DeviceLinkViewModel(V1DeviceLinkClient(peer))

        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()
        viewModel.selectDevice(candidates[1].address)
        advanceUntilIdle()

        assertEquals(candidates[1].address, viewModel.state.value.selectedDeviceAddress)
        assertEquals(0, peer.connectCount)
    }

    @Test
    fun connectingByAddressIsAtomicAndIgnoresRepeatedConnectedTap() = runTest(dispatcher) {
        val candidate = V1DeviceCandidate("00:00:00:00:00:01", "First", -40, false)
        val peer = FakeV1Transport(candidates = listOf(candidate)) { request -> readyResponse(request) }
        val viewModel = DeviceLinkViewModel(
            V1DeviceLinkClient(peer),
            manualSelectionRequired = true,
        )

        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        viewModel.startDeviceScan()
        advanceUntilIdle()
        viewModel.connect(candidate.address)
        advanceUntilIdle()
        viewModel.connect(candidate.address)
        advanceUntilIdle()

        assertEquals(1, peer.connectCount)
        assertEquals(DeviceConnectionPhase.CONNECTED, viewModel.state.value.connectionPhase)
        assertTrue(viewModel.state.value.connected)
        assertEquals(null, viewModel.state.value.error)
    }

    @Test
    fun switchingDeviceTearsDownOldConnectionBeforeConnectingNewOne() = runTest(dispatcher) {
        val first = V1DeviceCandidate("00:00:00:00:00:01", "First", -40, false)
        val second = V1DeviceCandidate("00:00:00:00:00:02", "Second", -50, true)
        val peer = FakeV1Transport(candidates = listOf(first, second)) { request -> readyResponse(request) }
        val viewModel = DeviceLinkViewModel(
            V1DeviceLinkClient(peer),
            manualSelectionRequired = true,
        )

        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        viewModel.startDeviceScan()
        advanceUntilIdle()
        viewModel.connect(first.address)
        advanceUntilIdle()
        viewModel.connect(second.address)
        advanceUntilIdle()

        assertEquals(listOf(first.address, second.address), peer.connectedAddresses)
        assertTrue(peer.disconnectCount >= 1)
        assertEquals(second.address, viewModel.state.value.selectedDeviceAddress)
        assertTrue(viewModel.state.value.connected)
    }

    @Test
    fun preferredDeviceIsAutomaticallySelectedWhenDiscovered() = runTest(dispatcher) {
        val preferred = "00:00:00:00:00:02"
        val peer = FakeV1Transport(
            candidates = listOf(
                V1DeviceCandidate("00:00:00:00:00:01", "First", -30, false),
                V1DeviceCandidate(preferred, "Preferred", -80, true),
            ),
        ) { request -> readyResponse(request) }
        val viewModel = DeviceLinkViewModel(
            V1DeviceLinkClient(peer),
            TestPreferredDeviceStore(preferred),
        )

        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()

        assertEquals(preferred, viewModel.state.value.selectedDeviceAddress)
        assertEquals(listOf(preferred), peer.connectedAddresses)
    }

    @Test
    fun terminalRefreshesStatusBeforeAckAndSurvivesDisconnect() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val viewModel = DeviceLinkViewModel(V1DeviceLinkClient(peer))
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()
        peer.requests.clear()

        peer.emit(
            V1TransportEvent.PacketReceived(
                peer.requireConnection(),
                com.microtech.link.v1.V1Codec.decodeResponse(v1Hex("f002070000000000")),
            ),
        )
        advanceUntilIdle()

        assertEquals(
            listOf(V1Contract.GET_STATUS, V1Contract.ACK_OPERATION),
            peer.requests.map { it[0].toInt() and 0xff },
        )
        assertEquals(7L, viewModel.state.value.lastScan?.operationId)
        peer.emit(
            V1TransportEvent.Disconnected(
                peer.requireConnection(),
                V1DisconnectReason.REQUESTED,
            ),
        )
        advanceUntilIdle()
        assertEquals(7L, viewModel.state.value.lastScan?.operationId)
    }

    @Test
    fun terminalBeforeAcceptedDoesNotRestorePendingOperation() = runTest(dispatcher) {
        lateinit var peer: FakeV1Transport
        peer = FakeV1Transport { request ->
            if ((request[0].toInt() and 0xff) == V1Contract.SCAN) {
                peer.emit(
                    V1TransportEvent.PacketReceived(
                        peer.requireConnection(),
                        com.microtech.link.v1.V1Codec.decodeResponse(v1Hex("f002070000000000")),
                    ),
                )
                kotlinx.coroutines.yield()
                v1EchoResponse(request, v1Hex("83010107000000"))
            } else {
                readyResponse(request)
            }
        }
        val viewModel = DeviceLinkViewModel(V1DeviceLinkClient(peer))
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()

        viewModel.startWifiScan()
        advanceUntilIdle()

        assertEquals(7L, viewModel.state.value.lastScan?.operationId)
        assertNull(viewModel.state.value.pendingOperationId)
    }

    @Test
    fun failedTerminalAckKeepsResultAndShowsError() = runTest(dispatcher) {
        val peer = FakeV1Transport { request ->
            if ((request[0].toInt() and 0xff) == V1Contract.ACK_OPERATION) {
                throw V1BleException("ack failed")
            }
            readyResponse(request)
        }
        val viewModel = DeviceLinkViewModel(V1DeviceLinkClient(peer))
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()

        peer.emit(
            V1TransportEvent.PacketReceived(
                peer.requireConnection(),
                com.microtech.link.v1.V1Codec.decodeResponse(v1Hex("f002070000000000")),
            ),
        )
        advanceUntilIdle()

        assertEquals(7L, viewModel.state.value.lastScan?.operationId)
        assertTrue(viewModel.state.value.error?.contains("ack failed") == true)
    }

    @Test
    fun terminalReconciliationOwnsBusyAndRunsBeforeLaterCommand() = runTest(dispatcher) {
        var statusQueries = 0
        val releaseStatus = CompletableDeferred<Unit>()
        val peer = FakeV1Transport { request ->
            when (request[0].toInt() and 0xff) {
                V1Contract.GET_STATUS -> {
                    statusQueries += 1
                    if (statusQueries > 1) releaseStatus.await()
                    v1EchoResponse(request, v1Hex("820200020000"))
                }
                V1Contract.ACK_OPERATION -> v1EchoResponse(request, v1Hex("890900"))
                else -> readyResponse(request)
            }
        }
        val viewModel = DeviceLinkViewModel(V1DeviceLinkClient(peer))
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()
        peer.requests.clear()

        peer.emit(
            V1TransportEvent.PacketReceived(
                peer.requireConnection(),
                com.microtech.link.v1.V1Codec.decodeResponse(v1Hex("f002070000000000")),
            ),
        )
        runCurrent()
        assertTrue(viewModel.state.value.busy)
        assertEquals(V1Contract.GET_STATUS, peer.requests.single()[0].toInt() and 0xff)

        viewModel.refresh()
        runCurrent()
        assertEquals(1, peer.requests.size)

        releaseStatus.complete(Unit)
        advanceUntilIdle()
        assertEquals(
            listOf(V1Contract.GET_STATUS, V1Contract.ACK_OPERATION, V1Contract.GET_STATUS),
            peer.requests.map { it[0].toInt() and 0xff },
        )
        viewModel.onAppBackgrounded()
    }

    @Test
    fun failedInitialSyncRetiresGenerationAndIgnoresDelayedEvent() = runTest(dispatcher) {
        val address = "00:11:22:33:44:55"
        val peer = FakeV1Transport(
            candidates = listOf(V1DeviceCandidate(address, "Test", -40, false)),
        ) { request ->
            if ((request[0].toInt() and 0xff) == V1Contract.GET_STATUS) {
                throw V1BleException("status unavailable")
            }
            readyResponse(request)
        }
        val viewModel = DeviceLinkViewModel(V1DeviceLinkClient(peer))
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()

        assertTrue(!viewModel.state.value.connected)
        assertNull(viewModel.state.value.info)
        peer.emit(
            V1TransportEvent.PacketReceived(
                V1ConnectionIdentity(address, 1L),
                com.microtech.link.v1.V1Codec.decodeResponse(v1Hex("f002070000000000")),
            ),
        )
        advanceUntilIdle()

        assertEquals(7L, viewModel.state.value.lastScan?.operationId)
        assertTrue(peer.requests.none { it[0].toInt() and 0xff == V1Contract.ACK_OPERATION })
        assertTrue(viewModel.state.value.error?.contains("status unavailable") == true)
        viewModel.onAppBackgrounded()
    }

    @Test
    fun manualTerminalQuerySavesRefreshesThenAcknowledges() = runTest(dispatcher) {
        var operationQueries = 0
        val peer = FakeV1Transport { request ->
            when (request[0].toInt() and 0xff) {
                V1Contract.GET_INFO -> v1EchoResponse(request, v1Hex("810100010002030401f201"))
                V1Contract.GET_OPERATION -> {
                    operationQueries += 1
                    if (operationQueries == 1) v1EchoResponse(request, v1Hex("880b04"))
                    else v1EchoResponse(request, v1Hex("880a00070000000302000104486f6d6502d6"))
                }
                V1Contract.GET_STATUS -> v1EchoResponse(request, v1Hex("820200020000"))
                V1Contract.ACK_OPERATION -> v1EchoResponse(request, v1Hex("890900"))
                else -> error("unexpected opcode ${request[0].toInt() and 0xff}")
            }
        }
        val viewModel = DeviceLinkViewModel(V1DeviceLinkClient(peer))
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()
        peer.requests.clear()

        viewModel.getOperation()
        advanceUntilIdle()

        assertEquals(7L, viewModel.state.value.lastScan?.operationId)
        assertEquals(
            listOf(V1Contract.GET_OPERATION, V1Contract.GET_STATUS, V1Contract.ACK_OPERATION),
            peer.requests.map { it[0].toInt() and 0xff },
        )
        assertNull(viewModel.state.value.operation)
    }

    @Test
    fun delayedTerminalFromPreviousDeviceCannotAcknowledgeSelectedDevice() = runTest(dispatcher) {
        val first = "00:00:00:00:00:01"
        val second = "00:00:00:00:00:02"
        val peer = FakeV1Transport(
            candidates = listOf(
                V1DeviceCandidate(first, "First", -40, true),
                V1DeviceCandidate(second, "Second", -45, true),
            ),
        ) { request ->
            when (request[0].toInt() and 0xff) {
                V1Contract.SCAN -> v1EchoResponse(request, v1Hex("83010107000000"))
                else -> readyResponse(request)
            }
        }
        val viewModel = DeviceLinkViewModel(V1DeviceLinkClient(peer))
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()
        viewModel.connect(first)
        advanceUntilIdle()
        val firstConnection = peer.requireConnection()

        viewModel.connect(second)
        advanceUntilIdle()
        peer.requests.clear()
        peer.emit(
            V1TransportEvent.PacketReceived(
                firstConnection,
                com.microtech.link.v1.V1Codec.decodeResponse(v1Hex("f002070000000000")),
            ),
        )
        advanceUntilIdle()

        assertTrue(peer.requests.isEmpty())
        assertNull(viewModel.state.value.lastScan)
        viewModel.startWifiScan()
        advanceUntilIdle()
        assertEquals(viewModel.state.value.toString(), 7L, viewModel.state.value.pendingOperationId)

        viewModel.selectDevice(first)
        advanceUntilIdle()
        assertEquals(7L, viewModel.state.value.lastScan?.operationId)
    }

    @Test
    fun foregroundLinkLossStopsAfterThreeFailedReconnectAttempts() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val viewModel = DeviceLinkViewModel(V1DeviceLinkClient(peer))
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()
        val identity = peer.requireConnection()
        peer.connectFailuresRemaining = 3

        peer.emit(V1TransportEvent.Disconnected(identity, V1DisconnectReason.LINK_LOSS))
        runCurrent()
        advanceTimeBy(499L)
        runCurrent()
        assertEquals(1, peer.connectCount)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(2, peer.connectCount)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(3, peer.connectCount)
        advanceTimeBy(2_000L)
        runCurrent()

        assertEquals(4, peer.connectCount)
        assertTrue(viewModel.state.value.error?.contains("自动重连 3 次后仍失败") == true)
        assertTrue(!viewModel.state.value.connected)
    }

    @Test
    fun backgroundCancelsRunningCommandAndDisconnects() = runTest(dispatcher) {
        var statusQueries = 0
        val peer = FakeV1Transport { request ->
            if ((request[0].toInt() and 0xff) == V1Contract.GET_STATUS) {
                statusQueries += 1
                if (statusQueries > 1) kotlinx.coroutines.awaitCancellation()
            }
            readyResponse(request)
        }
        val viewModel = DeviceLinkViewModel(V1DeviceLinkClient(peer))
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()

        viewModel.refresh()
        runCurrent()
        assertTrue(viewModel.state.value.busy)
        viewModel.onAppBackgrounded()
        advanceUntilIdle()

        assertTrue(!viewModel.state.value.busy)
        assertTrue(peer.disconnectCount >= 1)
    }

    @Test
    fun manualSessionScansAndSelectsWithoutConnecting() = runTest(dispatcher) {
        val candidate = V1DeviceCandidate("AA:BB:CC:DD:EE:FF", "MT Device", -42, false)
        val peer = FakeV1Transport(candidates = listOf(candidate)) { request -> readyResponse(request) }
        val viewModel = DeviceLinkViewModel(
            V1DeviceLinkClient(peer),
            manualSelectionRequired = true,
        )

        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()
        assertEquals(0, peer.connectCount)

        viewModel.startDeviceScan()
        advanceUntilIdle()
        assertEquals(listOf(candidate), viewModel.state.value.devices)
        assertEquals(candidate, viewModel.state.value.knownDevices[candidate.address]?.candidate)
        assertEquals(0, peer.connectCount)

        viewModel.selectDevice(candidate.address)
        advanceUntilIdle()
        assertEquals(candidate.address, viewModel.state.value.selectedDeviceAddress)
        assertEquals(0, peer.connectCount)

        viewModel.connectSelected()
        advanceUntilIdle()
        assertEquals(1, peer.connectCount)
        assertEquals(candidate.address, peer.connectedAddresses.single())
    }

    @Test
    fun legacyConnectEntryUsesExplicitSelectionInManualSession() = runTest(dispatcher) {
        val candidates = listOf(
            V1DeviceCandidate("AA:BB:CC:DD:EE:01", "First", -30, true),
            V1DeviceCandidate("AA:BB:CC:DD:EE:02", "Second", -50, false),
        )
        val peer = FakeV1Transport(candidates = candidates) { request -> readyResponse(request) }
        val viewModel = DeviceLinkViewModel(
            V1DeviceLinkClient(peer),
            manualSelectionRequired = true,
        )
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        viewModel.startDeviceScan()
        advanceUntilIdle()
        viewModel.selectDevice(candidates[1].address)

        viewModel.connect()
        advanceUntilIdle()

        assertEquals(listOf(candidates[1].address), peer.connectedAddresses)
    }

    @Test
    fun smallMtuLeavesConnectionInFailedState() = runTest(dispatcher) {
        val peer = FakeV1Transport(attMtu = 497) { request -> readyResponse(request) }
        val viewModel = DeviceLinkViewModel(V1DeviceLinkClient(peer))

        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()

        assertFalse(viewModel.state.value.connected)
        assertEquals(DeviceConnectionPhase.FAILED, viewModel.state.value.connectionPhase)
        assertTrue(viewModel.state.value.error?.contains("497") == true)
    }

    @Test
    fun disconnectCleanupFailureBecomesVisibleError() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val viewModel = DeviceLinkViewModel(V1DeviceLinkClient(peer))
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()
        peer.disconnectFailure = V1BleException("scripted cleanup failure")

        viewModel.disconnect()
        advanceUntilIdle()

        assertFalse(viewModel.state.value.connected)
        assertTrue(viewModel.state.value.error?.contains("scripted cleanup failure") == true)
    }

    @Test
    fun keepConnectedPreservesSessionInBackground() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val viewModel = DeviceLinkViewModel(V1DeviceLinkClient(peer))
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()
        val disconnectsBeforeBackground = peer.disconnectCount

        viewModel.setKeepConnected(true)
        viewModel.onAppBackgrounded()
        advanceUntilIdle()

        assertTrue(viewModel.state.value.connected)
        assertEquals(disconnectsBeforeBackground, peer.disconnectCount)
    }

    @Test
    fun deviceWifiScanResultsAreDeduplicatedAndSelectable() = runTest(dispatcher) {
        val peer = FakeV1Transport { request ->
            when (request[0].toInt() and 0xff) {
                V1Contract.SCAN -> v1EchoResponse(request, v1Hex("83010107000000"))
                else -> readyResponse(request)
            }
        }
        val viewModel = DeviceLinkViewModel(V1DeviceLinkClient(peer))
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()

        val payload = byteArrayOf(
            7, 0, 0, 0, 0, 2,
            4, 'H'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(), 'e'.code.toByte(), 2, (-40).toByte(),
            4, 'H'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(), 'e'.code.toByte(), 2, (-30).toByte(),
        )
        peer.emit(
            V1TransportEvent.PacketReceived(
                peer.requireConnection(),
                com.microtech.link.v1.V1Packet(0xf0, 2, V1Status.OK, payload, event = true),
            ),
        )
        advanceUntilIdle()

        assertEquals(1, viewModel.state.value.wifiSelection.networks.size)
        assertEquals("Home", viewModel.state.value.wifiSelection.networks.single().ssid.decodeToString())
        assertEquals(-30, viewModel.state.value.wifiSelection.networks.single().rssiDbm)
        viewModel.selectWifiNetwork("Home", com.microtech.link.v1.WifiSecurity.PERSONAL)
        assertEquals("Home", viewModel.state.value.wifiSelection.selectedSsid)
    }

    @Test
    fun wifiScanRequiresConnectedDevice() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val viewModel = DeviceLinkViewModel(
            V1DeviceLinkClient(peer),
            manualSelectionRequired = true,
        )
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()

        viewModel.startWifiScan()
        advanceUntilIdle()

        assertTrue(peer.requests.none { (it[0].toInt() and 0xff) == V1Contract.SCAN })
        assertTrue(viewModel.state.value.error?.contains("连接") == true)
    }

    @Test
    fun disconnectedUserCommandsDoNotReconnect() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val viewModel = DeviceLinkViewModel(V1DeviceLinkClient(peer), manualSelectionRequired = true)
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()

        viewModel.refresh()
        advanceUntilIdle()

        assertEquals(0, peer.connectCount)
        assertTrue(viewModel.state.value.error?.contains("连接绑定页") == true)
    }

    @Test
    fun failedDeviceWifiScanKeepsPreviousResults() = runTest(dispatcher) {
        val peer = FakeV1Transport { request ->
            when (request[0].toInt() and 0xff) {
                V1Contract.SCAN -> v1EchoResponse(request, v1Hex("83010107000000"))
                else -> readyResponse(request)
            }
        }
        val viewModel = DeviceLinkViewModel(V1DeviceLinkClient(peer))
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()

        val connection = peer.requireConnection()
        peer.emit(
            V1TransportEvent.PacketReceived(
                connection,
                com.microtech.link.v1.V1Packet(
                    0xf0,
                    V1Contract.SCAN_COMPLETE,
                    V1Status.OK,
                    v1Hex("07000000000104486f6d6502d6"),
                    event = true,
                ),
            ),
        )
        advanceUntilIdle()
        assertEquals(1, viewModel.state.value.wifiSelection.networks.size)

        peer.emit(
            V1TransportEvent.PacketReceived(
                connection,
                com.microtech.link.v1.V1Packet(
                    0xf0,
                    V1Contract.SCAN_COMPLETE,
                    V1Status.OK,
                    v1Hex("070000000300"),
                    event = true,
                ),
            ),
        )
        advanceUntilIdle()

        assertEquals(WifiScanPhase.FAILED, viewModel.state.value.wifiSelection.phase)
        assertEquals(1, viewModel.state.value.wifiSelection.networks.size)
    }

    @Test
    fun repeatedWifiScanIsRejectedAndCancellationReturnsToIdle() = runTest(dispatcher) {
        val releaseScan = CompletableDeferred<Unit>()
        val peer = FakeV1Transport { request ->
            if ((request[0].toInt() and 0xff) == V1Contract.SCAN) {
                releaseScan.await()
                v1EchoResponse(request, v1Hex("83010107000000"))
            } else {
                readyResponse(request)
            }
        }
        val viewModel = DeviceLinkViewModel(V1DeviceLinkClient(peer))
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()
        peer.requests.clear()

        viewModel.startWifiScan()
        runCurrent()
        assertEquals(WifiScanPhase.SCANNING, viewModel.state.value.wifiSelection.phase)
        viewModel.startWifiScan()
        runCurrent()
        assertEquals(1, peer.requests.count { (it[0].toInt() and 0xff) == V1Contract.SCAN })

        viewModel.onAppBackgrounded()
        advanceUntilIdle()
        assertEquals(WifiScanPhase.IDLE, viewModel.state.value.wifiSelection.phase)
    }

    @Test
    fun invalidCredentialsAreRejectedBeforeBleRequest() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val viewModel = DeviceLinkViewModel(V1DeviceLinkClient(peer))
        viewModel.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()
        peer.requests.clear()

        viewModel.setCredentials("Home", "short", com.microtech.link.v1.WifiSecurity.PERSONAL)
        advanceUntilIdle()

        assertTrue(peer.requests.none { (it[0].toInt() and 0xff) == V1Contract.SET_CREDENTIALS })
        assertTrue(viewModel.state.value.error?.contains("8") == true)
    }

    private fun readyResponse(request: ByteArray): ByteArray = when (request[0].toInt() and 0xff) {
        V1Contract.GET_INFO -> v1EchoResponse(request, v1Hex("810100010002030401f201"))
        V1Contract.GET_OPERATION -> v1EchoResponse(request, v1Hex("880b04"))
        V1Contract.GET_STATUS -> v1EchoResponse(request, v1Hex("820200020000"))
        V1Contract.ACK_OPERATION -> v1EchoResponse(request, v1Hex("890900"))
        else -> error("unexpected opcode ${request[0].toInt() and 0xff}")
    }

    private class TestPreferredDeviceStore(
        override var address: String? = null,
    ) : PreferredDeviceStore

    private fun FakeV1Transport.requireConnection(): V1ConnectionIdentity =
        currentConnection ?: error("missing test connection")
}
