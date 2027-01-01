package com.microtech.session

import com.microtech.link.network.NetworkControl
import com.microtech.link.network.NetworkRoute
import com.microtech.link.network.NetworkSnapshot
import com.microtech.link.stream.StreamConnection
import com.microtech.link.stream.StreamInfo
import com.microtech.link.v1.FakeV1Transport
import com.microtech.link.v1.V1BleException
import com.microtech.link.v1.V1ConnectionIdentity
import com.microtech.link.v1.V1Contract
import com.microtech.link.v1.V1DeviceCandidate
import com.microtech.link.v1.V1DeviceLinkClient
import com.microtech.link.v1.V1DisconnectReason
import com.microtech.link.v1.V1PairingFailureReason
import com.microtech.link.v1.V1Status
import com.microtech.link.v1.WifiSecurity
import com.microtech.link.v1.V1Transport
import com.microtech.link.v1.V1TransportEvent
import com.microtech.link.v1.v1EchoResponse
import com.microtech.link.v1.v1Hex
import com.microtech.storage.PreferredDevice
import com.microtech.storage.PreferredDeviceStore
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceLinkSessionEngineTest {
    private val dispatcher = StandardTestDispatcher()

    private val engines = mutableListOf<DeviceLinkSessionEngine>()

    private fun newEngine(
        client: V1DeviceLinkClient,
        store: PreferredDeviceStore = TestPreferredDeviceStore(),
        weather: TestWeather = TestWeather(),
        canPostNotifications: () -> Boolean = { true },
    ) = DeviceLinkSessionEngine(client, store, weather, dispatcher, canPostNotifications) {
        dispatcher.scheduler.currentTime
    }.also(engines::add)

    private fun DeviceLinkSessionEngine.openSession(host: DeviceLinkHostState) {
        onAppForegrounded(host)
        startDeviceScan()
        dispatcher.scheduler.runCurrent()
        connect(state.value.devices.single().address)
        dispatcher.scheduler.runCurrent()
    }

    @After
    fun closeEngines() {
        engines.forEach { it.close() }
    }

    @Test
    fun closeCancelsInFlightCommandAndReleasesTransportOnce() = runTest(dispatcher) {
        val cancelled = CompletableDeferred<Unit>()
        val peer = FakeV1Transport { request ->
            if (request[0].toInt() == V1Contract.SCAN) {
                try {
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            }
            readyResponse(request)
        }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState())
        engine.startWifiScan()
        runCurrent()
        engine.close()
        engine.close()
        advanceUntilIdle()
        assertTrue(cancelled.isCompleted)
        assertEquals(1, peer.closeCount)
    }

    @Test
    fun closeCancelsScheduledReconnectAndEventCollection() = runTest(dispatcher) {
        val peer = FakeV1Transport { readyResponse(it) }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState())
        val connection = peer.requireConnection()
        peer.emit(V1TransportEvent.Disconnected(connection, V1DisconnectReason.LINK_LOSS))
        runCurrent()
        engine.close()
        val finalState = engine.state.value
        peer.emit(V1TransportEvent.Connected(connection))
        advanceUntilIdle()
        assertEquals(1, peer.connectCount)
        assertEquals(finalState, engine.state.value)
    }

    @Test
    fun losingBluetoothPermissionEndsBackgroundKeepConnectedAndPreservesPreference() = runTest(dispatcher) {
        val peer = FakeV1Transport { readyResponse(it) }
        val store = TestPreferredDeviceStore()
        val engine = newEngine(V1DeviceLinkClient(peer), store)
        engine.openSession(DeviceLinkHostState())
        val address = peer.requireConnection().address
        engine.setKeepConnected(true)
        engine.onAppBackgrounded()
        assertTrue(engine.state.value.keepConnected)
        engine.onHostStateChanged(DeviceLinkHostState(false, true))
        advanceUntilIdle()
        assertFalse(engine.state.value.keepConnected)
        assertFalse(engine.state.value.connected)
        assertNull(peer.currentConnection)
        assertTrue(store.keepConnected(address))
    }

    @Test
    fun bluetoothOffPausesKeepConnectedAndBluetoothRecoveryStartsNewRound() = runTest(dispatcher) {
        val peer = FakeV1Transport { readyResponse(it) }
        val store = TestPreferredDeviceStore()
        val engine = newEngine(V1DeviceLinkClient(peer), store)
        engine.openSession(DeviceLinkHostState())
        val address = peer.requireConnection().address
        engine.setKeepConnected(true)
        engine.onAppBackgrounded()
        engine.onHostStateChanged(DeviceLinkHostState(true, false))
        advanceUntilIdle()
        assertTrue(engine.state.value.keepConnected)
        assertFalse(engine.state.value.connected)
        assertFalse(engine.state.value.hostReady)
        assertFalse(engine.state.value.reconnecting)
        assertNull(peer.currentConnection)
        assertEquals(1, peer.connectCount)
        assertTrue(store.keepConnected(address))
        repeat(3) { engine.onHostStateChanged(DeviceLinkHostState(true, false)) }
        advanceTimeBy(30_000)
        assertEquals(1, peer.connectCount)

        peer.connectFailuresRemaining = 1
        engine.onHostStateChanged(DeviceLinkHostState())
        runCurrent()
        assertTrue(engine.state.value.keepConnected)
        assertTrue(engine.state.value.reconnecting)
        assertEquals(2, peer.connectCount)
        advanceTimeBy(1_000)
        runCurrent()
        assertTrue(engine.state.value.connected)
        assertTrue(engine.state.value.keepConnected)
        assertFalse(engine.state.value.reconnecting)
        assertEquals(3, peer.connectCount)
    }

    @Test
    fun deniedRetentionPreservesForegroundLinkButStopsBackgroundAndPairingWork() = runTest(dispatcher) {
        val peer = FakeV1Transport { readyResponse(it) }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState())
        engine.setKeepConnected(true)
        engine.onRetentionDenied()
        assertTrue(engine.state.value.connected)
        assertFalse(engine.state.value.keepConnected)
        engine.setKeepConnected(true)
        engine.onAppBackgrounded()
        engine.onRetentionDenied()
        runCurrent()
        assertFalse(engine.state.value.connected)
        assertFalse(engine.state.value.keepConnected)

        engine.onAppForegrounded(DeviceLinkHostState())
        runCurrent()
        peer.emit(V1TransportEvent.PairingRequired(peer.requireConnection()))
        runCurrent()
        assertTrue(engine.state.value.pairing.retainService)
        engine.onRetentionDenied()
        runCurrent()
        assertFalse(engine.state.value.pairing.retainService)
        assertFalse(engine.state.value.connected)
        assertFalse(engine.state.value.busy)
        engine.connectSelected()
        runCurrent()
        assertTrue(engine.state.value.connected)
    }

    @Test
    fun queryNotFoundKeepsRecoveredScanOperation() = runTest(dispatcher) {
        var operationQueries = 0
        val peer = FakeV1Transport { request ->
            when (request[0].toInt() and 0xff) {
                V1Contract.GET_INFO -> v1EchoResponse(request, v1Hex("810100010102030401f201"))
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
        val engine = newEngine(client)
        val host = DeviceLinkHostState(bluetoothPermissionGranted = true, bluetoothEnabled = true)
        engine.openSession(host)

        assertNull(engine.state.value.operation)
        assertNotNull(engine.state.value.lastScan)
        assertEquals("Home", engine.state.value.lastScan?.networks?.single()?.ssid?.decodeToString())

        engine.getOperation()
        advanceUntilIdle()

        assertNull(engine.state.value.operation)
        assertEquals("Home", engine.state.value.lastScan?.networks?.single()?.ssid?.decodeToString())
        engine.close()
    }

    @Test
    fun queryNotFoundClearsExistingOperation() = runTest(dispatcher) {
        var operationQueries = 0
        val peer = FakeV1Transport { request ->
            when (request[0].toInt() and 0xff) {
                V1Contract.GET_INFO -> v1EchoResponse(request, v1Hex("810100010102030401f201"))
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
        val engine = newEngine(client)
        val host = DeviceLinkHostState(bluetoothPermissionGranted = true, bluetoothEnabled = true)
        engine.openSession(host)
        assertNotNull(engine.state.value.operation)

        engine.getOperation()
        advanceUntilIdle()

        assertNull(engine.state.value.operation)
        engine.close()
    }

    @Test
    fun scanCompleteEventAcksAndClearsMatchingOperation() = runTest(dispatcher) {
        val peer = FakeV1Transport { request ->
            when (request[0].toInt() and 0xff) {
                V1Contract.GET_INFO -> v1EchoResponse(request, v1Hex("810100010102030401f201"))
                V1Contract.GET_OPERATION -> v1EchoResponse(request, v1Hex("8808000700000003010000"))
                V1Contract.GET_STATUS -> v1EchoResponse(request, v1Hex("820200020000"))
                V1Contract.ACK_OPERATION -> v1EchoResponse(request, v1Hex("890900"))
                else -> error("unexpected opcode ${request[0].toInt()}")
            }
        }
        val client = V1DeviceLinkClient(peer)
        val engine = newEngine(client)
        val host = DeviceLinkHostState(bluetoothPermissionGranted = true, bluetoothEnabled = true)
        engine.openSession(host)
        assertEquals(7L, engine.state.value.operation?.operationId)

        peer.emit(
            V1TransportEvent.PacketReceived(
                peer.requireConnection(),
                com.microtech.link.v1.V1Codec.decodeResponse(v1Hex("f002070000000000")),
            ),
        )
        advanceUntilIdle()

        assertNull(engine.state.value.operation)
        assertEquals(7L, engine.state.value.lastScan?.operationId)
        engine.close()
    }

    @Test
    fun ackNotFoundClearsMatchingTerminalOperation() = runTest(dispatcher) {
        val peer = FakeV1Transport { request ->
            when (request[0].toInt() and 0xff) {
                V1Contract.GET_INFO -> v1EchoResponse(request, v1Hex("810100010102030401f201"))
                V1Contract.GET_OPERATION -> v1EchoResponse(request, v1Hex("880a00070000000302000104486f6d6502d6"))
                V1Contract.GET_STATUS -> v1EchoResponse(request, v1Hex("820200020000"))
                V1Contract.ACK_OPERATION -> v1EchoResponse(request, v1Hex("890b04"))
                else -> error("unexpected opcode ${request[0].toInt()}")
            }
        }
        val client = V1DeviceLinkClient(peer)
        val engine = newEngine(client)
        engine.openSession(DeviceLinkHostState(true, true))
        assertEquals(7L, engine.state.value.lastScan?.operationId)
        assertEquals(listOf(1, 8, 2, 9), peer.requests.map { it.first().toInt() })
        advanceUntilIdle()

        assertNull(engine.state.value.operation)
        engine.close()
    }

    @Test
    fun protocolErrorInvalidatesSessionSnapshot() = runTest(dispatcher) {
        val peer = FakeV1Transport { request ->
            when (request[0].toInt() and 0xff) {
                V1Contract.GET_INFO -> v1EchoResponse(request, v1Hex("810100010102030401f201"))
                V1Contract.GET_OPERATION -> v1EchoResponse(request, v1Hex("880b04"))
                V1Contract.GET_STATUS -> v1EchoResponse(request, v1Hex("820200020000"))
                else -> error("unexpected opcode ${request[0].toInt()}")
            }
        }
        val client = V1DeviceLinkClient(peer)
        val engine = newEngine(client)
        engine.openSession(DeviceLinkHostState(true, true))
        assertNotNull(engine.state.value.info)

        val identity = peer.requireConnection()
        peer.emit(V1TransportEvent.ProtocolError(identity, "invalid WIFI_STATUS"))
        peer.emit(V1TransportEvent.Disconnected(identity, V1DisconnectReason.PROTOCOL_ERROR))
        advanceUntilIdle()

        assertTrue(peer.connectCount >= 2)
        assertTrue(engine.state.value.error == null ||
            engine.state.value.error?.contains("invalid WIFI_STATUS") == true)
        engine.close()
    }

    @Test
    fun unexpectedDisconnectClearsSnapshotThenReconnects() = runTest(dispatcher) {
        val peer = FakeV1Transport { request ->
            when (request[0].toInt() and 0xff) {
                V1Contract.GET_INFO -> v1EchoResponse(request, v1Hex("810100010102030401f201"))
                V1Contract.GET_OPERATION -> v1EchoResponse(request, v1Hex("880b04"))
                V1Contract.GET_STATUS -> v1EchoResponse(request, v1Hex("820200020000"))
                else -> error("unexpected opcode ${request[0].toInt()}")
            }
        }
        val client = V1DeviceLinkClient(peer)
        val engine = newEngine(client)
        val host = DeviceLinkHostState(bluetoothPermissionGranted = true, bluetoothEnabled = true)
        engine.openSession(host)
        assertNotNull(engine.state.value.info)

        peer.emit(
            V1TransportEvent.Disconnected(
                peer.requireConnection(),
                V1DisconnectReason.LINK_LOSS,
            ),
        )
        runCurrent()

        assertNull(engine.state.value.info)
        assertNull(engine.state.value.lastOperation)
        assertTrue(!engine.state.value.connected)
        advanceUntilIdle()
        assertNotNull(engine.state.value.info)
        assertTrue(engine.state.value.connected)
        engine.close()
    }

    @Test
    fun pairingRequiredShowsSystemConfirmation() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val client = V1DeviceLinkClient(peer)
        val engine = newEngine(client)
        engine.openSession(DeviceLinkHostState(true, true))

        peer.emit(V1TransportEvent.PairingRequired(peer.requireConnection()))
        advanceUntilIdle()
        assertEquals(V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION, engine.state.value.pairing.phase)
        engine.close()
    }

    @Test
    fun backgroundKeepsPairingConnectionUntilAuthenticationCompletes() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState(true, true))
        val identity = peer.requireConnection()

        peer.emit(V1TransportEvent.PairingRequired(identity))
        advanceUntilIdle()
        engine.onAppBackgrounded()
        runCurrent()

        assertEquals(0, peer.disconnectCount)
        peer.emit(V1TransportEvent.Authenticated(identity))
        advanceUntilIdle()

        assertTrue(peer.disconnectCount >= 1)
        assertTrue(!engine.state.value.connected)
    }

    @Test
    fun backgroundReauthenticationHonorsOnlyExplicitRetention() = runTest(dispatcher) {
        for (keep in listOf(false, true)) {
            val peer = FakeV1Transport { readyResponse(it) }
            val engine = newEngine(V1DeviceLinkClient(peer))
            engine.openSession(DeviceLinkHostState())
            val identity = peer.requireConnection()
            engine.setKeepConnected(keep)
            peer.emit(V1TransportEvent.PairingRequired(identity))
            runCurrent()
            engine.onAppBackgrounded()
            peer.emit(V1TransportEvent.Authenticated(identity))
            advanceTimeBy(130_000)
            runCurrent()
            assertFalse(engine.state.value.pairing.retainService)
            assertEquals(keep, engine.state.value.connected)
            assertEquals(keep, engine.state.value.keepConnected)
            assertEquals(if (keep) 0 else 1, peer.disconnectCount)
        }
    }

    @Test
    fun pairingCancellationAndTimeoutReleaseBackgroundConnection() = runTest(dispatcher) {
        for (reason in listOf(V1PairingFailureReason.SYSTEM_REJECTED, V1PairingFailureReason.TIMEOUT)) {
            val peer = FakeV1Transport { readyResponse(it) }
            val engine = newEngine(V1DeviceLinkClient(peer))
            engine.openSession(DeviceLinkHostState())
            val identity = peer.requireConnection()
            peer.emit(V1TransportEvent.PairingRequired(identity))
            runCurrent()
            engine.onAppBackgrounded()
            peer.emit(V1TransportEvent.PairingFailed(identity, reason, "配对未完成"))
            peer.emit(V1TransportEvent.Disconnected(identity, V1DisconnectReason.PAIRING_FAILED))
            runCurrent()
            assertEquals(reason, engine.state.value.pairing.failureReason)
            assertFalse(engine.state.value.pairing.retainService)
            assertFalse(engine.state.value.connected)
        }
    }

    @Test
    fun transportPairingStateKeepsConnectionBeforePairingEventIsConsumed() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState(true, true))
        val identity = peer.requireConnection()

        peer.pairingInProgress = true
        engine.onAppBackgrounded()
        runCurrent()

        assertEquals(0, peer.disconnectCount)
        peer.pairingInProgress = false
        peer.emit(V1TransportEvent.Authenticated(identity))
        advanceUntilIdle()

        assertTrue(peer.disconnectCount >= 1)
        assertTrue(!engine.state.value.connected)
    }

    @Test
    fun authenticationBeforeConnectReturnsDoesNotCancelPairingLease() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val gate = CompletableDeferred<Unit>()
        peer.connectGate = gate
        peer.emitConnectedBeforeReturn = false
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState(true, true))
        val identity = peer.requireConnection()

        peer.pairingInProgress = true
        engine.onAppBackgrounded()
        peer.emit(V1TransportEvent.Authenticated(identity))
        runCurrent()

        assertEquals(0, peer.disconnectCount)
        gate.complete(Unit)
        advanceUntilIdle()

        assertTrue(peer.disconnectCount >= 1)
        assertTrue(!engine.state.value.connected)
    }

    @Test
    fun disconnectBeforeConnectReturnsCannotResurrectConnection() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val gate = CompletableDeferred<Unit>()
        peer.connectGate = gate
        peer.emitConnectedBeforeReturn = false
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState(true, true))
        val identity = peer.requireConnection()

        peer.emit(V1TransportEvent.Disconnected(identity, V1DisconnectReason.PAIRING_FAILED))
        runCurrent()
        gate.complete(Unit)
        advanceUntilIdle()

        assertTrue(!engine.state.value.connected)
        assertTrue(engine.state.value.error?.contains("初始化完成前已断开") == true)
        assertEquals(1, peer.connectCount)
        engine.close()
    }

    @Test
    fun unexpectedTransportEventCompletionClosesClientAndSurfacesError() = runTest(dispatcher) {
        val peer = FakeV1Transport(eventsOverride = emptyFlow()) { request -> readyResponse(request) }
        val engine = newEngine(V1DeviceLinkClient(peer))

        runCurrent()

        assertEquals(1, peer.closeCount)
        assertTrue(engine.state.value.sessionUnavailable)
        engine.close()
        assertEquals(1, peer.closeCount)
        assertFalse(engine.state.value.connected)
        assertTrue(engine.state.value.error?.contains("意外结束") == true)
    }

    @Test
    fun returningForegroundCancelsPendingPairingDisconnect() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val engine = newEngine(V1DeviceLinkClient(peer))
        val host = DeviceLinkHostState(true, true)
        engine.openSession(host)
        val identity = peer.requireConnection()

        peer.emit(V1TransportEvent.PairingRequired(identity))
        advanceUntilIdle()
        engine.onAppBackgrounded()
        runCurrent()
        engine.onAppForegrounded(host)
        advanceUntilIdle()
        peer.emit(V1TransportEvent.Authenticated(identity))
        advanceUntilIdle()

        assertEquals(0, peer.disconnectCount)
        assertTrue(engine.state.value.connected)
        engine.onAppBackgrounded()
        advanceUntilIdle()
    }

    @Test
    fun pairingFailureRemainsVisibleAfterTransportDisconnect() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val client = V1DeviceLinkClient(peer)
        val engine = newEngine(client)
        engine.openSession(DeviceLinkHostState(true, true))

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

        assertEquals(V1PairingPhase.FAILED, engine.state.value.pairing.phase)
        assertEquals("系统配对确认超时", engine.state.value.pairing.error)
        assertEquals(1, peer.connectCount)
        engine.close()
    }

    @Test
    fun pairingLinkLossDoesNotEnterAutomaticReconnect() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val client = V1DeviceLinkClient(peer)
        val engine = newEngine(client)
        engine.openSession(DeviceLinkHostState(true, true))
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
        assertEquals(V1PairingPhase.FAILED, engine.state.value.pairing.phase)
        assertTrue(engine.state.value.error?.contains("配对期间 Bluetooth 链路断开") == true)
        engine.close()
    }

    @Test
    fun ordinaryBackgroundClearsAuthenticatedPairingPresentation() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val client = V1DeviceLinkClient(peer)
        val engine = newEngine(client)
        engine.openSession(DeviceLinkHostState(true, true))

        peer.emit(V1TransportEvent.Authenticated(peer.requireConnection()))
        advanceUntilIdle()
        assertEquals(V1PairingPhase.AUTHENTICATED, engine.state.value.pairing.phase)

        engine.onAppBackgrounded()
        runCurrent()

        assertEquals(V1PairingPhase.IDLE, engine.state.value.pairing.phase)
        engine.close()
    }

    @Test
    fun retiredProtocolDisconnectDoesNotOverwriteRecoveryDiagnosis() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val client = V1DeviceLinkClient(peer)
        val engine = newEngine(client)
        engine.openSession(DeviceLinkHostState(true, true))
        val identity = peer.requireConnection()

        peer.emit(V1TransportEvent.ProtocolError(identity, "malformed terminal event"))
        runCurrent()
        peer.emit(V1TransportEvent.Disconnected(identity, V1DisconnectReason.PROTOCOL_ERROR))
        runCurrent()

        assertTrue(engine.state.value.error?.contains("malformed terminal event") == true)
        engine.close()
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
        val engine = newEngine(V1DeviceLinkClient(peer), store)

        engine.onAppForegrounded(DeviceLinkHostState(true, true))
        engine.startDeviceScan()
        runCurrent()
        advanceUntilIdle()

        assertEquals(2, engine.state.value.devices.size)
        assertEquals(0, peer.connectCount)
        engine.connect("00:00:00:00:00:02")
        advanceUntilIdle()

        assertEquals(listOf("00:00:00:00:00:02"), peer.connectedAddresses)
        assertEquals("00:00:00:00:00:02", store.device?.address)
    }

    @Test
    fun selectingDeviceDoesNotStartConnection() = runTest(dispatcher) {
        val candidates = listOf(
            V1DeviceCandidate("00:00:00:00:00:01", "First", -40, false),
            V1DeviceCandidate("00:00:00:00:00:02", "Second", -50, true),
        )
        val peer = FakeV1Transport(candidates = candidates) { request -> readyResponse(request) }
        val engine = newEngine(V1DeviceLinkClient(peer))

        engine.onAppForegrounded(DeviceLinkHostState(true, true))
        engine.startDeviceScan()
        runCurrent()
        advanceUntilIdle()
        engine.selectDevice(candidates[1].address)
        advanceUntilIdle()

        assertEquals(candidates[1].address, engine.state.value.selectedDeviceAddress)
        assertEquals(0, peer.connectCount)
    }

    @Test
    fun connectingByAddressIsAtomicAndIgnoresRepeatedConnectedTap() = runTest(dispatcher) {
        val candidate = V1DeviceCandidate("00:00:00:00:00:01", "First", -40, false)
        val peer = FakeV1Transport(candidates = listOf(candidate)) { request -> readyResponse(request) }
        val engine = newEngine(
            V1DeviceLinkClient(peer),
        )

        engine.onAppForegrounded(DeviceLinkHostState(true, true))
        engine.startDeviceScan()
        advanceUntilIdle()
        engine.connect(candidate.address)
        advanceUntilIdle()
        engine.connect(candidate.address)
        advanceUntilIdle()

        assertEquals(1, peer.connectCount)
        assertEquals(DeviceConnectionPhase.CONNECTED, engine.state.value.connectionPhase)
        assertTrue(engine.state.value.connected)
        assertEquals(null, engine.state.value.error)
    }

    @Test
    fun switchingDeviceTearsDownOldConnectionBeforeConnectingNewOne() = runTest(dispatcher) {
        val first = V1DeviceCandidate("00:00:00:00:00:01", "First", -40, false)
        val second = V1DeviceCandidate("00:00:00:00:00:02", "Second", -50, true)
        val peer = FakeV1Transport(candidates = listOf(first, second)) { request -> readyResponse(request) }
        val engine = newEngine(
            V1DeviceLinkClient(peer),
        )

        engine.onAppForegrounded(DeviceLinkHostState(true, true))
        engine.startDeviceScan()
        advanceUntilIdle()
        engine.connect(first.address)
        advanceUntilIdle()
        engine.connect(second.address)
        advanceUntilIdle()

        assertEquals(listOf(first.address, second.address), peer.connectedAddresses)
        assertTrue(peer.disconnectCount >= 1)
        assertEquals(second.address, engine.state.value.selectedDeviceAddress)
        assertTrue(engine.state.value.connected)
    }

    @Test
    fun initialSnapshotCannotCompleteAnOngoingSystemPairing() = runTest(dispatcher) {
        for (background in listOf(false, true)) {
            val gate = CompletableDeferred<Unit>()
            val peer = FakeV1Transport { request ->
                if (request.first().toInt() == V1Contract.GET_STATUS) gate.await()
                readyResponse(request)
            }
            val engine = newEngine(V1DeviceLinkClient(peer))
            engine.openSession(DeviceLinkHostState())
            val identity = peer.requireConnection()
            peer.emit(V1TransportEvent.PairingRequired(identity))
            runCurrent()
            if (background) engine.onAppBackgrounded()
            gate.complete(Unit)
            runCurrent()
            assertFalse(engine.state.value.canStartWifi)
            assertTrue(engine.state.value.pairing.retainService)
            assertEquals(0, peer.disconnectCount)
            peer.emit(V1TransportEvent.Authenticated(identity))
            runCurrent()
            assertFalse(engine.state.value.pairing.retainService)
            assertEquals(!background, engine.state.value.canStartWifi)
            assertEquals(if (background) 1 else 0, peer.disconnectCount)
        }
    }

    @Test
    fun pairingOverlayKeepsServiceThroughSnapshotAndSavesBeforeDisconnect() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val peer = FakeV1Transport { request ->
            if (request[0].toInt() == V1Contract.GET_STATUS) gate.await()
            readyResponse(request)
        }
        val store = TestPreferredDeviceStore()
        val engine = newEngine(V1DeviceLinkClient(peer), store)
        engine.openSession(DeviceLinkHostState())
        val identity = peer.requireConnection()
        peer.emit(V1TransportEvent.PairingRequired(identity))
        runCurrent()
        engine.onAppBackgrounded()
        peer.emit(V1TransportEvent.Authenticated(identity))
        runCurrent()
        assertNull(store.device)
        assertTrue(engine.state.value.pairing.retainService)
        assertEquals(V1PairingPhase.AUTHENTICATED, engine.state.value.pairing.phase)
        gate.complete(Unit)
        runCurrent()
        assertEquals(identity.address, store.device?.address)
        assertFalse(engine.state.value.connected)
        engine.onAppForegrounded(DeviceLinkHostState())
        runCurrent()
        assertTrue(engine.state.value.connected)
        assertEquals(2, peer.connectCount)
    }

    @Test
    fun rejectedAndFailedScansHaveSeparateFeedback() = runTest(dispatcher) {
        var reject = true
        val peer = FakeV1Transport { request ->
            if (request[0].toInt() == V1Contract.SCAN) {
                v1EchoResponse(request, v1Hex(if (reject) "830109" else "83010107000000"))
            } else readyResponse(request)
        }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState())
        engine.startWifiScan()
        runCurrent()
        assertEquals(WifiProblem.Rejected(com.microtech.link.v1.Operation.SCAN, V1Status.INTERNAL), engine.state.value.wifiProblem)
        reject = false
        engine.startWifiScan()
        runCurrent()
        assertNull(engine.state.value.wifiProblem)
        peer.emit(V1TransportEvent.PacketReceived(peer.requireConnection(),
            com.microtech.link.v1.V1Codec.decodeResponse(v1Hex("f002070000000500"))))
        runCurrent()
        assertEquals(WifiProblem.Failed(com.microtech.link.v1.Operation.SCAN, com.microtech.link.v1.WifiFailure.RADIO),
            engine.state.value.wifiProblem)
        assertTrue(engine.state.value.canStartWifi)
        engine.clearError()
        assertNull(engine.state.value.wifiProblem)
    }

    @Test
    fun resumeRetriesMissingFixAndManualUpdateDoesNotDuplicateInFlightWrites() = runTest(dispatcher) {
        val weather = TestWeather().apply { lookup = { null } }
        val peer = FakeV1Transport { readyResponse(it) }
        val engine = newEngine(V1DeviceLinkClient(peer), weather = weather)
        engine.openSession(DeviceLinkHostState())
        engine.setWeatherSharing(peer.requireConnection().address, true)
        runCurrent()
        weather.lookup = { WeatherCoordinates.fromDegrees(0.0, 0.0) }
        repeat(2) { engine.onAppForegrounded(DeviceLinkHostState()) }
        runCurrent()
        assertEquals(WeatherUpdate.SYNCED, engine.state.value.weatherUpdate)
        engine.onAppForegrounded(DeviceLinkHostState())
        runCurrent()
        assertEquals(listOf(1, 8, 2, 10), peer.opcodes())
        repeat(2) { engine.retryWeather() }
        runCurrent()
        assertEquals(listOf(1, 8, 2, 10, 10), peer.opcodes())
    }

    @Test
    fun preferredDeviceRestoresWithoutDiscoveryAndSortsFirst() = runTest(dispatcher) {
        val preferred = "00:00:00:00:00:02"
        val peer = FakeV1Transport(
            candidates = listOf(
                V1DeviceCandidate("00:00:00:00:00:01", "First", -30, false),
                V1DeviceCandidate(preferred, "Preferred", -80, true),
            ),
        ) { request -> readyResponse(request) }
        val engine = newEngine(
            V1DeviceLinkClient(peer),
            TestPreferredDeviceStore(PreferredDevice(preferred, "Preferred")),
        )

        repeat(2) { engine.onAppForegrounded(DeviceLinkHostState()) }
        advanceUntilIdle()
        assertEquals(preferred, engine.state.value.selectedDeviceAddress)
        assertEquals("Preferred", engine.state.value.selectedDeviceName)
        assertTrue(engine.state.value.knownDevices.isEmpty())
        assertEquals(listOf(preferred), peer.connectedAddresses)
        engine.startDeviceScan()
        advanceUntilIdle()
        assertEquals(preferred, engine.state.value.devices.first().address)
        engine.disconnect()
        engine.onAppForegrounded(DeviceLinkHostState())
        engine.onHostStateChanged(DeviceLinkHostState(bluetoothEnabled = false))
        engine.onHostStateChanged(DeviceLinkHostState())
        advanceUntilIdle()
        assertEquals(1, peer.connectCount)
        engine.onAppBackgrounded()
        engine.onAppForegrounded(DeviceLinkHostState())
        advanceUntilIdle()
        assertEquals(2, peer.connectCount)
        engine.onHostStateChanged(DeviceLinkHostState(bluetoothEnabled = false))
        repeat(2) { engine.onHostStateChanged(DeviceLinkHostState()) }
        advanceUntilIdle()
        assertEquals(3, peer.connectCount)
        assertTrue(engine.state.value.connected)
    }

    @Test
    fun missingBondStopsAutomaticConnectionAndReplacementForgetsDevice() = runTest(dispatcher) {
        val peer = FakeV1Transport { readyResponse(it) }.apply { bonded = false }
        val store = TestPreferredDeviceStore(PreferredDevice(peer.candidates.single().address, "Saved"))
        val engine = newEngine(V1DeviceLinkClient(peer), store)
        engine.onAppForegrounded(DeviceLinkHostState(bluetoothEnabled = false))
        assertEquals("Saved", engine.state.value.selectedDeviceName)
        engine.onHostStateChanged(DeviceLinkHostState())
        advanceUntilIdle()
        assertEquals(0, peer.connectCount)
        assertEquals(V1PairingFailureReason.STALE_BOND, engine.state.value.pairing.failureReason)
        engine.beginBondReplacement()
        assertNull(store.device)
        assertNull(engine.state.value.selectedDeviceName)
    }

    @Test
    fun terminalRefreshesStatusBeforeAckAndSurvivesDisconnect() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState(true, true))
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
        assertEquals(7L, engine.state.value.lastScan?.operationId)
        peer.emit(
            V1TransportEvent.Disconnected(
                peer.requireConnection(),
                V1DisconnectReason.REQUESTED,
            ),
        )
        advanceUntilIdle()
        assertEquals(7L, engine.state.value.lastScan?.operationId)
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
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState(true, true))

        engine.startWifiScan()
        advanceUntilIdle()

        assertEquals(7L, engine.state.value.lastScan?.operationId)
        assertNull(engine.state.value.pendingOperationId)
    }

    @Test
    fun failedTerminalAckKeepsResultAndShowsError() = runTest(dispatcher) {
        val peer = FakeV1Transport { request ->
            if ((request[0].toInt() and 0xff) == V1Contract.ACK_OPERATION) {
                throw V1BleException("ack failed")
            }
            readyResponse(request)
        }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState(true, true))

        peer.emit(
            V1TransportEvent.PacketReceived(
                peer.requireConnection(),
                com.microtech.link.v1.V1Codec.decodeResponse(v1Hex("f002070000000000")),
            ),
        )
        advanceUntilIdle()

        assertEquals(7L, engine.state.value.lastScan?.operationId)
        assertTrue(engine.state.value.error?.contains("ack failed") == true)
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
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState(true, true))
        peer.requests.clear()

        peer.emit(
            V1TransportEvent.PacketReceived(
                peer.requireConnection(),
                com.microtech.link.v1.V1Codec.decodeResponse(v1Hex("f002070000000000")),
            ),
        )
        runCurrent()
        assertTrue(engine.state.value.busy)
        assertEquals(V1Contract.GET_STATUS, peer.requests.single()[0].toInt() and 0xff)

        engine.refresh()
        runCurrent()
        assertEquals(1, peer.requests.size)

        releaseStatus.complete(Unit)
        advanceUntilIdle()
        assertEquals(
            listOf(V1Contract.GET_STATUS, V1Contract.ACK_OPERATION, V1Contract.GET_STATUS),
            peer.requests.map { it[0].toInt() and 0xff },
        )
        engine.onAppBackgrounded()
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
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState(true, true))

        assertTrue(!engine.state.value.connected)
        assertNull(engine.state.value.info)
        peer.emit(
            V1TransportEvent.PacketReceived(
                V1ConnectionIdentity(address, 1L),
                com.microtech.link.v1.V1Codec.decodeResponse(v1Hex("f002070000000000")),
            ),
        )
        advanceUntilIdle()

        assertEquals(7L, engine.state.value.lastScan?.operationId)
        assertTrue(peer.requests.none { it[0].toInt() and 0xff == V1Contract.ACK_OPERATION })
        assertTrue(engine.state.value.error?.contains("status unavailable") == true)
        engine.onAppBackgrounded()
    }

    @Test
    fun manualTerminalQuerySavesRefreshesThenAcknowledges() = runTest(dispatcher) {
        var operationQueries = 0
        val peer = FakeV1Transport { request ->
            when (request[0].toInt() and 0xff) {
                V1Contract.GET_INFO -> v1EchoResponse(request, v1Hex("810100010102030401f201"))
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
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState(true, true))
        peer.requests.clear()

        engine.getOperation()
        advanceUntilIdle()

        assertEquals(7L, engine.state.value.lastScan?.operationId)
        assertEquals(
            listOf(V1Contract.GET_OPERATION, V1Contract.GET_STATUS, V1Contract.ACK_OPERATION),
            peer.requests.map { it[0].toInt() and 0xff },
        )
        assertNull(engine.state.value.operation)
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
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.onAppForegrounded(DeviceLinkHostState(true, true))
        engine.startDeviceScan()
        runCurrent()
        advanceUntilIdle()
        engine.connect(first)
        advanceUntilIdle()
        val firstConnection = peer.requireConnection()

        engine.connect(second)
        advanceUntilIdle()
        peer.requests.clear()
        peer.emit(
            V1TransportEvent.PacketReceived(
                firstConnection,
                com.microtech.link.v1.V1Codec.decodeResponse(v1Hex("f002070000000000")),
            ),
        )
        runCurrent()

        assertTrue(peer.requests.isEmpty())
        assertNull(engine.state.value.lastScan)
        engine.startWifiScan()
        runCurrent()
        assertEquals(engine.state.value.toString(), 7L, engine.state.value.pendingOperationId)

        engine.selectDevice(first)
        advanceTimeBy(10_000)
        assertEquals(7L, engine.state.value.lastScan?.operationId)
        assertEquals(listOf(V1Contract.SCAN), peer.requests.map { it.first().toInt() })
    }

    @Test
    fun foregroundLinkLossStopsAfterThreeFailedReconnectAttempts() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState(true, true))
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
        assertTrue(engine.state.value.error?.contains("自动重连 3 次后仍失败") == true)
        assertTrue(!engine.state.value.connected)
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
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState(true, true))

        engine.refresh()
        runCurrent()
        assertTrue(engine.state.value.busy)
        engine.onAppBackgrounded()
        advanceUntilIdle()

        assertTrue(!engine.state.value.busy)
        assertTrue(peer.disconnectCount >= 1)
    }

    @Test
    fun manualSessionScansAndSelectsWithoutConnecting() = runTest(dispatcher) {
        val candidate = V1DeviceCandidate("AA:BB:CC:DD:EE:FF", "MT Device", -42, false)
        val peer = FakeV1Transport(candidates = listOf(candidate)) { request -> readyResponse(request) }
        val engine = newEngine(
            V1DeviceLinkClient(peer),
        )

        engine.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()
        assertEquals(0, peer.connectCount)

        engine.startDeviceScan()
        advanceUntilIdle()
        assertEquals(listOf(candidate), engine.state.value.devices)
        assertEquals(candidate, engine.state.value.knownDevices[candidate.address]?.candidate)
        assertEquals(0, peer.connectCount)

        engine.selectDevice(candidate.address)
        advanceUntilIdle()
        assertEquals(candidate.address, engine.state.value.selectedDeviceAddress)
        assertEquals(0, peer.connectCount)

        engine.connectSelected()
        advanceUntilIdle()
        assertEquals(1, peer.connectCount)
        assertEquals(candidate.address, peer.connectedAddresses.single())
    }

    @Test
    fun manualSessionConnectsToSecondSelectedCandidate() = runTest(dispatcher) {
        val candidates = listOf(
            V1DeviceCandidate("AA:BB:CC:DD:EE:01", "First", -30, true),
            V1DeviceCandidate("AA:BB:CC:DD:EE:02", "Second", -50, false),
        )
        val peer = FakeV1Transport(candidates = candidates) { request -> readyResponse(request) }
        val engine = newEngine(
            V1DeviceLinkClient(peer),
        )
        engine.onAppForegrounded(DeviceLinkHostState(true, true))
        engine.startDeviceScan()
        advanceUntilIdle()
        engine.selectDevice(candidates[1].address)

        engine.connectSelected()
        advanceUntilIdle()

        assertEquals(listOf(candidates[1].address), peer.connectedAddresses)
    }

    @Test
    fun smallMtuLeavesConnectionInFailedState() = runTest(dispatcher) {
        val peer = FakeV1Transport(attMtu = 497) { request -> readyResponse(request) }
        val engine = newEngine(V1DeviceLinkClient(peer))

        engine.openSession(DeviceLinkHostState(true, true))

        assertFalse(engine.state.value.connected)
        assertEquals(DeviceConnectionPhase.FAILED, engine.state.value.connectionPhase)
        assertTrue(engine.state.value.error?.contains("497") == true)
    }

    @Test
    fun disconnectCleanupFailureBecomesVisibleError() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState(true, true))
        peer.disconnectFailure = V1BleException("scripted cleanup failure")

        engine.disconnect()
        advanceUntilIdle()

        assertFalse(engine.state.value.connected)
        assertTrue(engine.state.value.error?.contains("scripted cleanup failure") == true)
    }

    @Test
    fun keepConnectedPreservesSessionInBackground() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState(true, true))
        val disconnectsBeforeBackground = peer.disconnectCount

        engine.setKeepConnected(true)
        engine.onAppBackgrounded()
        advanceUntilIdle()

        assertTrue(engine.state.value.connected)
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
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState(true, true))
        engine.startWifiScan()
        runCurrent()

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

        assertEquals(1, engine.state.value.wifiSelection.networks.size)
        assertEquals("Home", engine.state.value.wifiSelection.networks.single().ssid.decodeToString())
        assertEquals(-30, engine.state.value.wifiSelection.networks.single().rssiDbm)
        engine.selectWifiNetwork("Home", com.microtech.link.v1.WifiSecurity.PERSONAL)
        assertEquals("Home", engine.state.value.wifiSelection.selectedSsid)
    }

    @Test
    fun wifiScanRequiresConnectedDevice() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val engine = newEngine(
            V1DeviceLinkClient(peer),
        )
        engine.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()

        engine.startWifiScan()
        advanceUntilIdle()

        assertTrue(peer.requests.none { (it[0].toInt() and 0xff) == V1Contract.SCAN })
        assertTrue(engine.state.value.error?.contains("连接") == true)
    }

    @Test
    fun disconnectedUserCommandsDoNotReconnect() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.onAppForegrounded(DeviceLinkHostState(true, true))
        advanceUntilIdle()

        engine.refresh()
        advanceUntilIdle()

        assertEquals(0, peer.connectCount)
        assertTrue(engine.state.value.error?.contains("设备页") == true)
    }

    @Test
    fun failedDeviceWifiScanKeepsPreviousResults() = runTest(dispatcher) {
        var nextId = 7
        val peer = FakeV1Transport { request ->
            when (request[0].toInt() and 0xff) {
                V1Contract.SCAN -> v1EchoResponse(request, byteArrayOf(0x83.toByte(), 1, 1, nextId++.toByte(), 0, 0, 0))
                else -> readyResponse(request)
            }
        }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState(true, true))

        val connection = peer.requireConnection()
        engine.startWifiScan()
        runCurrent()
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
        assertEquals(1, engine.state.value.wifiSelection.networks.size)

        engine.startWifiScan()
        runCurrent()
        peer.emit(
            V1TransportEvent.PacketReceived(
                connection,
                com.microtech.link.v1.V1Packet(
                    0xf0,
                    V1Contract.SCAN_COMPLETE,
                    V1Status.OK,
                    v1Hex("080000000300"),
                    event = true,
                ),
            ),
        )
        advanceUntilIdle()

        assertEquals(WifiScanPhase.FAILED, engine.state.value.wifiSelection.phase)
        assertEquals(1, engine.state.value.wifiSelection.networks.size)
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
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState(true, true))
        peer.requests.clear()

        engine.startWifiScan()
        runCurrent()
        assertEquals(WifiScanPhase.SCANNING, engine.state.value.wifiSelection.phase)
        engine.startWifiScan()
        runCurrent()
        assertEquals(1, peer.requests.count { (it[0].toInt() and 0xff) == V1Contract.SCAN })

        engine.onAppBackgrounded()
        advanceUntilIdle()
        assertEquals(WifiScanPhase.IDLE, engine.state.value.wifiSelection.phase)
    }

    @Test
    fun invalidCredentialsAreRejectedBeforeBleRequest() = runTest(dispatcher) {
        val peer = FakeV1Transport { request -> readyResponse(request) }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState(true, true))
        peer.requests.clear()

        assertFalse(engine.provisionWifi("Home", "short", WifiSecurity.PERSONAL, allowDisconnect = false))
        advanceUntilIdle()

        assertTrue(peer.requests.none { (it[0].toInt() and 0xff) == V1Contract.SET_CREDENTIALS })
        assertTrue(engine.state.value.error?.contains("8") == true)
    }

    private inner class Recovery {
        var record = "880b04"
        var ack = "890100"
        var status = "820200020000"
        var scan = "83010107000000"
        var queryGate: CompletableDeferred<Unit>? = null
        val active = "8808000700000003010000"
        val terminal = "880a00070000000302000104486f6d6502d6"
        val peer = FakeV1Transport { request ->
            when (request.first().toInt()) {
                V1Contract.GET_OPERATION -> v1EchoResponse(request, v1Hex(record)).also { queryGate?.await() }
                V1Contract.GET_STATUS -> v1EchoResponse(request, v1Hex(status))
                V1Contract.SCAN -> v1EchoResponse(request, v1Hex(scan))
                V1Contract.ACK_OPERATION -> v1EchoResponse(request, v1Hex(ack)).also {
                    if (ack == "890100") record = "880b04"
                }
                else -> readyResponse(request)
            }
        }
        val engine = newEngine(V1DeviceLinkClient(peer))
        val state get() = engine.state.value
        val commands get() = peer.requests.map { it.first().toInt() }

        init {
            engine.onAppForegrounded(DeviceLinkHostState())
            engine.startDeviceScan()
            dispatcher.scheduler.runCurrent()
            engine.connect(state.devices.single().address)
            dispatcher.scheduler.runCurrent()
            assertTrue(state.connected)
            peer.requests.clear()
        }

        suspend fun loseLink() {
            peer.emit(V1TransportEvent.Disconnected(peer.requireConnection(), V1DisconnectReason.LINK_LOSS))
            dispatcher.scheduler.runCurrent()
        }

        suspend fun complete() {
            record = terminal
            peer.emit(V1TransportEvent.PacketReceived(
                peer.requireConnection(),
                com.microtech.link.v1.V1Codec.decodeResponse(v1Hex("f00207000000000104486f6d6502d6")),
            ))
            dispatcher.scheduler.runCurrent()
        }
    }

    @Test
    fun pairingTurnsExistingAndInFlightScansIntoReadOnlyHistory() = runTest(dispatcher) {
        for (completeFirst in listOf(true, false)) with(Recovery()) {
            engine.startWifiScan()
            runCurrent()
            if (completeFirst) {
                complete()
                engine.selectWifiNetwork("Home", WifiSecurity.PERSONAL)
                assertEquals("Home", state.wifiSelection.selectedSsid)
            }
            val identity = peer.requireConnection()
            peer.emit(V1TransportEvent.PairingRequired(identity))
            runCurrent()
            assertFalse(state.canStartWifi)
            engine.startWifiScan()
            engine.forget()
            engine.disconnectWifi()
            engine.connectWifi()
            runCurrent()
            peer.emit(V1TransportEvent.Authenticated(identity))
            runCurrent()
            if (!completeFirst) complete()
            assertEquals(listOf(3, 2, 9), commands)
            assertEquals(WifiScanPhase.IDLE, state.wifiSelection.phase)
            assertTrue(state.canStartWifi)
            engine.selectWifiNetwork("Home", WifiSecurity.PERSONAL)
            assertNull(state.wifiSelection.selectedSsid)
            assertEquals("Home", state.wifiSelection.networks.single().ssid.decodeToString())
        }
    }

    @Test
    fun reconnectKeepsOnlyPreviousScanHistoryUntilNewResultsArrive() = runTest(dispatcher) {
        with(Recovery()) {
            engine.startWifiScan()
            runCurrent()
            complete()
            engine.selectWifiNetwork("Home", WifiSecurity.PERSONAL)
            assertEquals("Home", state.wifiSelection.selectedSsid)
            engine.disconnect()
            runCurrent()
            assertEquals("Home", state.wifiSelection.networks.single().ssid.decodeToString())
            engine.connectSelected()
            runCurrent()
            assertTrue(state.connected)
            assertEquals(WifiScanPhase.IDLE, state.wifiSelection.phase)
            assertNull(state.wifiSelection.selectedSsid)
            assertEquals(7L, state.lastScan?.operationId)
            engine.startWifiScan()
            runCurrent()
            complete()
            assertEquals(WifiScanPhase.COMPLETE, state.wifiSelection.phase)
        }
    }

    @Test
    fun bondReplacementDoesNotRestoreHistoryOrAcceptLateResultsForSameAddress() = runTest(dispatcher) {
        with(Recovery()) {
            val previous = peer.requireConnection()
            engine.startWifiScan()
            runCurrent()
            complete()
            engine.selectWifiNetwork("Home", WifiSecurity.PERSONAL)
            assertEquals("Home", state.wifiSelection.selectedSsid)
            val delayed = V1TransportEvent.PacketReceived(
                previous, com.microtech.link.v1.V1Codec.decodeResponse(v1Hex("f00208000000000104486f6d6502d6")),
            )
            engine.beginBondReplacement()
            peer.emit(delayed)
            engine.startDeviceScan()
            runCurrent()
            engine.connect(previous.address)
            runCurrent()
            peer.emit(delayed)
            runCurrent()
            assertTrue(state.connected)
            assertEquals(WifiNetworkSelectionState(), state.wifiSelection)
            assertNull(state.lastScan)
            assertNull(state.lastOperation)
        }
    }

    @Test
    fun activeAfterReconnectPollsUntilTerminalWithoutIndication() = runTest(dispatcher) {
        with(Recovery()) {
            engine.startWifiScan()
            runCurrent()
            record = active
            loseLink()
            advanceTimeBy(500)
            runCurrent()
            assertEquals(listOf(3, 1, 8, 2), commands)
            assertFalse(state.busy)
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(8, commands.last())
            record = terminal
            advanceTimeBy(2_000)
            runCurrent()
            assertEquals(listOf(3, 1, 8, 2, 8, 8, 2, 9), commands)
            assertNull(state.pendingOperationId)
            assertEquals(WifiScanPhase.IDLE, state.wifiSelection.phase)
            assertEquals("Home", state.wifiSelection.networks.single().ssid.decodeToString())
            engine.selectWifiNetwork("Home", WifiSecurity.PERSONAL)
            assertNull(state.wifiSelection.selectedSsid)
        }
    }

    @Test
    fun previousUnacknowledgedScanIsHistoryUntilFreshScanCompletes() = runTest(dispatcher) {
        with(Recovery()) {
            engine.startWifiScan()
            runCurrent()
            engine.setKeepConnected(true)
            engine.onAppBackgrounded()
            complete()
            assertEquals(WifiScanPhase.COMPLETE, state.wifiSelection.phase)
            val scannedAt = state.wifiSelection.scannedAtMillis
            loseLink()
            advanceTimeBy(3_600_000)
            engine.onAppForegrounded(DeviceLinkHostState())
            runCurrent()
            assertEquals(listOf(3, 1, 8, 2, 2, 9), commands)
            assertTrue(state.canStartWifi)
            assertEquals(WifiScanPhase.IDLE, state.wifiSelection.phase)
            assertEquals(scannedAt, state.wifiSelection.scannedAtMillis)
            engine.selectWifiNetwork("Home", WifiSecurity.PERSONAL)
            assertNull(state.wifiSelection.selectedSsid)
            scan = "83010108000000"
            engine.startWifiScan()
            runCurrent()
            record = "880a00080000000302000104486f6d6502d6"
            engine.getOperation()
            runCurrent()
            assertEquals(2, commands.count { it == V1Contract.SCAN })
            assertEquals(WifiScanPhase.COMPLETE, state.wifiSelection.phase)
            engine.selectWifiNetwork("Home", WifiSecurity.PERSONAL)
            assertEquals("Home", state.wifiSelection.selectedSsid)
        }
    }

    @Test
    fun rebootClearsInterruptedScanWithoutLosingHistory() = runTest(dispatcher) {
        with(Recovery()) {
            peer.emit(V1TransportEvent.PacketReceived(
                peer.requireConnection(),
                com.microtech.link.v1.V1Codec.decodeResponse(v1Hex("f00206000000000104486f6d6502d6")),
            ))
            runCurrent()
            engine.startWifiScan()
            runCurrent()
            loseLink()
            advanceTimeBy(501)
            assertNull(state.pendingOperationId)
            assertFalse(state.wifiSelection.phase == WifiScanPhase.SCANNING)
            assertEquals("Home", state.wifiSelection.networks.single().ssid.decodeToString())
            engine.startWifiScan()
            runCurrent()
            assertEquals(2, commands.count { it == 3 })
        }
    }

    @Test
    fun backgroundTerminalIsConfirmedOnceOnResume() = runTest(dispatcher) {
        with(Recovery()) {
            engine.setKeepConnected(true)
            engine.startWifiScan()
            runCurrent()
            engine.onAppBackgrounded()
            complete()
            advanceTimeBy(15_000)
            assertEquals(listOf(3), commands)
            assertEquals(7L, state.lastScan?.operationId)
            repeat(2) { engine.onAppForegrounded(DeviceLinkHostState()) }
            runCurrent()
            assertEquals(listOf(3, 2, 9), commands)
            complete()
            assertEquals(listOf(3, 2, 9), commands)
            assertNull(state.pendingOperationId)
        }
    }

    private inner class Playback {
        val binding = UUID.randomUUID()
        var notifications = true
        val store = TestPreferredDeviceStore()
        val peer = FakeV1Transport { readyResponse(it) }
        val snapshots = MutableStateFlow(NetworkSnapshot(binding, 7, 0, NetworkRoute.PHONE, true, true))
        private val control = object : NetworkControl {
            override val snapshots = this@Playback.snapshots
            override suspend fun write(value: ByteArray) = Unit
        }
        private val endpoint = StreamConnection(StreamInfo(239, 5), network = control) { error("No data expected") }
        private val transport = object : V1Transport by peer {
            override var streamEndpoint: StreamConnection? = endpoint
        }
        val engine = DeviceLinkSessionEngine(
            V1DeviceLinkClient(transport), store, TestWeather(), dispatcher,
            canPostNotifications = { notifications },
        ).also(engines::add)
        val state get() = engine.state.value
        val address get() = peer.candidates.single().address

        init {
            engine.openSession(DeviceLinkHostState())
            engine.setKeepConnected(true)
            assertTrue(state.keepConnected)
            peer.requests.clear()
        }

        suspend fun failThenLoseLink(failures: Int = 1) {
            peer.connectFailuresRemaining = failures
            transport.streamEndpoint = null
            peer.emit(V1TransportEvent.Disconnected(peer.requireConnection(), V1DisconnectReason.LINK_LOSS))
            dispatcher.scheduler.runCurrent()
            snapshots.value = snapshots.value.copy(generation = snapshots.value.generation + 1, active = false, playback = false)
            transport.streamEndpoint = endpoint
        }
    }

    @Test
    fun keepAlivePersistsBindingIdAndCanClearPreferenceWhileDisconnected() = runTest(dispatcher) {
        with(Playback()) {
            assertEquals(address, store.device?.address)
            assertEquals(binding.toString(), store.device?.bindingId)
            engine.onAppBackgrounded()
            failThenLoseLink()
            assertFalse(state.connected)
            assertTrue(state.keepConnected)
            engine.setKeepConnected(false)
            assertFalse(store.keepConnected(binding.toString()))
            assertFalse(store.keepConnected(address))
            assertFalse(state.keepConnected)
            assertFalse(state.reconnecting)
        }
    }

    @Test
    fun legacyBindingPreferenceRestoresOnFirstSyncAndFillsBindingId() = runTest(dispatcher) {
        val binding = UUID.randomUUID()
        val peer = FakeV1Transport { readyResponse(it) }
        val snapshots = MutableStateFlow(NetworkSnapshot(binding, 7, 0, NetworkRoute.WIFI, false, false))
        val control = object : NetworkControl {
            override val snapshots = snapshots
            override suspend fun write(value: ByteArray) = Unit
        }
        val endpoint = StreamConnection(StreamInfo(239, 5), network = control) { error("No data expected") }
        val transport = streamingTransport(peer, endpoint)
        val address = peer.candidates.single().address
        val store = TestPreferredDeviceStore(PreferredDevice(address, "Saved", null))
        store.setKeepConnected(binding.toString(), true)
        val engine = newEngine(V1DeviceLinkClient(transport), store)

        engine.onAppForegrounded(DeviceLinkHostState())
        assertTrue(engine.state.value.reconnecting)
        assertFalse(engine.state.value.keepConnected)
        advanceUntilIdle()

        assertTrue(engine.state.value.connected)
        assertTrue(engine.state.value.keepConnected)
        assertEquals(binding.toString(), store.device?.bindingId)
        assertTrue(store.keepConnected(binding.toString()))
        val secondPeer = FakeV1Transport { readyResponse(it) }
        val next = newEngine(V1DeviceLinkClient(streamingTransport(secondPeer, endpoint)), store)
        next.onAppForegrounded(DeviceLinkHostState())
        assertTrue(next.state.value.reconnecting)
        assertTrue(next.state.value.keepConnected)
        advanceUntilIdle()
        assertTrue(next.state.value.connected)
        assertTrue(next.state.value.keepConnected)
    }

    @Test
    fun unrelatedBindingNeverEnablesKeepAliveForAnAddressOnlyDevice() = runTest(dispatcher) {
        val unrelated = UUID.randomUUID().toString()
        val peer = FakeV1Transport { readyResponse(it) }
        val address = peer.candidates.single().address
        val store = TestPreferredDeviceStore(PreferredDevice(address, "Saved"))
        store.setKeepConnected(unrelated, true)
        val engine = newEngine(V1DeviceLinkClient(peer), store)

        engine.onAppForegrounded(DeviceLinkHostState())
        runCurrent()
        assertTrue(engine.state.value.connected)
        assertFalse(engine.state.value.keepConnected)
        assertTrue(store.keepConnected(unrelated))
        assertFalse(store.keepConnected(address))
    }

    @Test
    fun legacyDeviceWithDifferentBindingKeepsBothDevicesIndependent() = runTest(dispatcher) {
        val legacyBinding = UUID.randomUUID()
        val currentBinding = UUID.randomUUID()
        val peer = FakeV1Transport { readyResponse(it) }
        val snapshots = MutableStateFlow(NetworkSnapshot(currentBinding, 7, 0, NetworkRoute.WIFI, false, false))
        val control = object : NetworkControl {
            override val snapshots = snapshots
            override suspend fun write(value: ByteArray) = Unit
        }
        val endpoint = StreamConnection(StreamInfo(239, 5), network = control) { error("No data expected") }
        val address = peer.candidates.single().address
        val store = TestPreferredDeviceStore(PreferredDevice(address, "Saved", null))
        store.setKeepConnected(legacyBinding.toString(), true)
        val engine = newEngine(V1DeviceLinkClient(streamingTransport(peer, endpoint)), store)

        engine.onAppForegrounded(DeviceLinkHostState())
        advanceUntilIdle()

        assertTrue(engine.state.value.connected)
        assertFalse(engine.state.value.keepConnected)
        assertTrue(store.keepConnected(legacyBinding.toString()))
        assertEquals(currentBinding.toString(), store.device?.bindingId)
    }

    @Test
    fun reopeningWithBluetoothOffRestoresWaitingKeepAliveState() = runTest(dispatcher) {
        val peer = FakeV1Transport { readyResponse(it) }
        val address = peer.candidates.single().address
        val store = TestPreferredDeviceStore(PreferredDevice(address, "Saved"))
        store.setKeepConnected(address, true)
        val engine = newEngine(V1DeviceLinkClient(peer), store)

        engine.onAppForegrounded(DeviceLinkHostState(bluetoothEnabled = false))
        assertEquals(0, peer.connectCount)
        assertTrue(engine.state.value.keepConnected)
        assertFalse(engine.state.value.connected)
        assertFalse(engine.state.value.reconnecting)
        assertFalse(engine.state.value.hostReady)
        assertEquals(SessionPhase.WAITING_BLUETOOTH, sessionPhase(engine.state.value))

        engine.onHostStateChanged(DeviceLinkHostState())
        runCurrent()
        assertTrue(engine.state.value.connected)
        assertTrue(engine.state.value.keepConnected)
        assertFalse(engine.state.value.reconnecting)
        assertEquals(1, peer.connectCount)
    }

    @Test
    fun notificationPermissionLossWhileConnectedEndsKeepAndKeepsPreference() = runTest(dispatcher) {
        for (viaForeground in listOf(false, true)) {
            var allowed = true
            val peer = FakeV1Transport { readyResponse(it) }
            val store = TestPreferredDeviceStore()
            val engine = newEngine(
                V1DeviceLinkClient(peer),
                store,
                canPostNotifications = { allowed },
            )
            engine.openSession(DeviceLinkHostState())
            val address = peer.requireConnection().address
            engine.setKeepConnected(true)
            engine.onAppBackgrounded()
            allowed = false
            if (viaForeground) {
                engine.onAppForegrounded(DeviceLinkHostState())
            } else {
                engine.revalidateNotificationPermission()
            }
            assertFalse(engine.state.value.keepConnected)
            assertFalse(engine.state.value.reconnecting)
            assertEquals(viaForeground, engine.state.value.connected)
            assertTrue(store.keepConnected(address))
        }
    }

    @Test
    fun hostStateTransitionsDoNotExposeMisleadingKeepAlivePhases() = runTest(dispatcher) {
        val peer = FakeV1Transport { readyResponse(it) }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState())
        engine.setKeepConnected(true)
        engine.onAppBackgrounded()
        val seen = mutableListOf<DeviceLinkSessionState>()
        val collector = launch(Dispatchers.Unconfined) { engine.state.collect { seen += it } }

        engine.onHostStateChanged(DeviceLinkHostState(bluetoothEnabled = false))
        runCurrent()
        engine.onHostStateChanged(DeviceLinkHostState())
        runCurrent()

        assertTrue(seen.any { it.keepConnected && sessionPhase(it) == SessionPhase.WAITING_BLUETOOTH })
        assertTrue(seen.any { it.keepConnected && it.reconnecting && sessionPhase(it) == SessionPhase.RECOVERING })
        assertFalse(seen.any { it.keepConnected && sessionPhase(it) == SessionPhase.IDLE })
        assertEquals(2, peer.connectCount)
        assertTrue(engine.state.value.connected)
        assertTrue(engine.state.value.keepConnected)

        seen.clear()
        engine.onHostStateChanged(DeviceLinkHostState(bluetoothPermissionGranted = false))
        runCurrent()
        collector.cancel()
        assertFalse(seen.any { it.keepConnected && sessionPhase(it) == SessionPhase.WAITING_BLUETOOTH })
        assertFalse(engine.state.value.keepConnected)
    }

    @Test
    fun legacyAddressPreferenceMovesToBindingKeyWithoutClearingOtherDevices() = runTest(dispatcher) {
        val binding = UUID.randomUUID()
        val stale = UUID.randomUUID().toString()
        val peer = FakeV1Transport { readyResponse(it) }
        val snapshots = MutableStateFlow(NetworkSnapshot(binding, 7, 0, NetworkRoute.WIFI, false, false))
        val control = object : NetworkControl {
            override val snapshots = snapshots
            override suspend fun write(value: ByteArray) = Unit
        }
        val endpoint = StreamConnection(StreamInfo(239, 5), network = control) { error("No data expected") }
        val address = peer.candidates.single().address
        val store = TestPreferredDeviceStore(PreferredDevice(address, "Saved", null))
        store.setKeepConnected(address, true)
        store.setKeepConnected(stale, true)
        val engine = newEngine(V1DeviceLinkClient(streamingTransport(peer, endpoint)), store)

        engine.onAppForegrounded(DeviceLinkHostState())
        advanceUntilIdle()

        assertTrue(engine.state.value.connected)
        assertTrue(engine.state.value.keepConnected)
        assertEquals(binding.toString(), store.device?.bindingId)
        assertTrue(store.keepConnected(binding.toString()))
        assertFalse(store.keepConnected(address))
        assertTrue(store.keepConnected(stale))
    }

    private fun streamingTransport(peer: V1Transport, endpoint: StreamConnection): V1Transport =
        object : V1Transport by peer {
            override var streamEndpoint: StreamConnection? = null
            override suspend fun connect(address: String, requireBond: Boolean): V1ConnectionIdentity {
                val identity = peer.connect(address, requireBond)
                streamEndpoint = endpoint
                return identity
            }
            override suspend fun disconnect() {
                streamEndpoint = null
                peer.disconnect()
            }
        }

    @Test
    fun keepAliveRecoversAfterBackgroundingOrLockingEvenWhileRetained() = runTest(dispatcher) {
        for (locked in listOf(true, false)) with(Playback()) {
            if (locked) engine.onAppBackgrounded()
            failThenLoseLink()
            if (!locked) engine.onAppBackgrounded()
            assertFalse(state.connected)
            assertTrue(state.keepConnected)
            assertTrue(state.reconnecting)
            advanceTimeBy(1_001)
            assertTrue(state.connected)
            assertTrue(state.keepConnected)
            assertFalse(state.reconnecting)
            assertEquals(3, peer.connectCount)
            assertEquals(listOf(V1Contract.GET_INFO, V1Contract.GET_OPERATION, V1Contract.GET_STATUS), peer.opcodes())
        }
    }

    @Test
    fun keepAliveKeepsRetryingWithoutDeadlineOrSharingDependency() = runTest(dispatcher) {
        with(Playback()) {
            snapshots.value = snapshots.value.copy(active = false, playback = false)
            engine.onAppBackgrounded()
            failThenLoseLink(failures = 6)
            advanceTimeBy(45_001)
            assertTrue(state.connected)
            assertTrue(state.keepConnected)
            assertFalse(state.reconnecting)
            assertTrue("expected more than five attempts", peer.connectCount > 6)
        }
    }

    @Test
    fun keepAliveCancelsOnDisconnectOrDisableKeepsPreferenceAvailableForRestore() = runTest(dispatcher) {
        for (reason in listOf("disconnect", "retention", "service")) with(Playback()) {
            engine.onAppBackgrounded()
            failThenLoseLink()
            when (reason) {
                "disconnect" -> engine.disconnect()
                "retention" -> engine.setKeepConnected(false)
                "service" -> engine.onRetentionDenied()
            }
            advanceTimeBy(35_000)
            assertEquals(reason, 2, peer.connectCount)
            assertFalse(reason, state.keepConnected)
            assertFalse(reason, state.connected)
            assertFalse(reason, state.reconnecting)
            if (reason != "retention") assertTrue(reason, store.keepConnected(binding.toString()))
        }
    }

    @Test
    fun keepAliveEndsWhenNotificationPermissionIsLostButKeepsPreference() = runTest(dispatcher) {
        with(Playback()) {
            engine.onAppBackgrounded()
            failThenLoseLink()
            notifications = false
            advanceTimeBy(1_001)
            assertFalse(state.keepConnected)
            assertFalse(state.connected)
            assertFalse(state.reconnecting)
            assertEquals(DeviceConnectionPhase.FAILED, state.connectionPhase)
            assertNull(state.recoveryError)
            assertEquals(2, peer.connectCount)
            assertTrue(store.keepConnected(binding.toString()))
        }
    }

    @Test
    fun temporaryMissingBindingRetriesWithoutSynchronizingAnUnverifiedDevice() = runTest(dispatcher) {
        with(Playback()) {
            engine.onAppBackgrounded()
            failThenLoseLink(failures = 0)
            assertFalse(state.connected)
            assertTrue(state.keepConnected)
            assertTrue(state.reconnecting)
            assertTrue(peer.requests.isEmpty())
            assertEquals(binding.toString(), store.device?.bindingId)

            advanceTimeBy(1_000)
            runCurrent()
            assertTrue(state.connected)
            assertTrue(state.keepConnected)
            assertEquals(3, peer.connectCount)
        }
    }

    @Test
    fun keepAliveStopsWhenBindingChangesBeforeSynchronization() = runTest(dispatcher) {
        with(Playback()) {
            engine.onAppBackgrounded()
            snapshots.value = snapshots.value.copy(binding = UUID.randomUUID(), generation = 8)
            peer.emit(V1TransportEvent.Disconnected(peer.requireConnection(), V1DisconnectReason.LINK_LOSS))
            dispatcher.scheduler.runCurrent()
            advanceTimeBy(35_000)
            assertFalse(state.keepConnected)
            assertFalse(state.connected)
            assertFalse(state.reconnecting)
            assertEquals("设备绑定已变化，请重新连接设备", state.error)
            assertEquals(2, peer.connectCount)
            assertTrue(peer.requests.isEmpty())
            assertTrue(store.keepConnected(binding.toString()))
            assertEquals(binding.toString(), store.device?.bindingId)
        }
    }

    @Test
    fun backgroundLinkLossReconnectsAutomaticallyAndKeepsRetention() = runTest(dispatcher) {
        with(Recovery()) {
            engine.setKeepConnected(true)
            engine.onAppBackgrounded()
            loseLink()
            advanceTimeBy(10_000)
            assertTrue(state.keepConnected)
            assertTrue(state.connected)
            assertFalse(state.reconnecting)
            assertEquals(2, peer.connectCount)
            assertEquals(listOf(V1Contract.GET_INFO, V1Contract.GET_OPERATION, V1Contract.GET_STATUS), commands)
        }
    }

    @Test
    fun retentionRestoresOnReopenAndUserOptOutSurvivesRestart() = runTest(dispatcher) {
        val store = TestPreferredDeviceStore()
        val first = newEngine(V1DeviceLinkClient(FakeV1Transport { readyResponse(it) }), store)
        first.openSession(DeviceLinkHostState())
        first.setKeepConnected(true)
        first.disconnect()
        assertFalse(first.state.value.keepConnected)
        first.close()

        val status = CompletableDeferred<Unit>()
        val peer = FakeV1Transport { request ->
            if (request.first().toInt() == V1Contract.GET_STATUS) status.await()
            readyResponse(request)
        }
        val next = newEngine(V1DeviceLinkClient(peer), store)
        next.onAppForegrounded(DeviceLinkHostState())
        runCurrent()
        assertTrue(next.state.value.keepConnected)
        assertTrue(next.state.value.reconnecting)
        assertFalse(next.state.value.connected)
        status.complete(Unit)
        runCurrent()
        assertTrue(next.state.value.keepConnected)
        assertTrue(next.state.value.connected)
        assertFalse(next.state.value.reconnecting)
        next.setKeepConnected(false)
        next.close()

        val last = newEngine(V1DeviceLinkClient(FakeV1Transport { readyResponse(it) }), store)
        last.onAppForegrounded(DeviceLinkHostState())
        runCurrent()
        assertTrue(last.state.value.connected)
        assertFalse(last.state.value.keepConnected)
    }

    @Test
    fun notificationDenialSuspendsRetentionWithoutForgettingTheChoice() = runTest(dispatcher) {
        var allowed = true
        val peer = FakeV1Transport { readyResponse(it) }
        val engine = newEngine(V1DeviceLinkClient(peer), canPostNotifications = { allowed })
        engine.openSession(DeviceLinkHostState())
        engine.setKeepConnected(true)
        engine.onRetentionDenied()
        assertFalse(engine.state.value.keepConnected)
        for (permission in listOf(false, true)) {
            allowed = permission
            engine.onHostStateChanged(DeviceLinkHostState(bluetoothEnabled = false))
            runCurrent()
            engine.onHostStateChanged(DeviceLinkHostState())
            runCurrent()
            assertTrue(engine.state.value.connected)
            assertEquals(permission, engine.state.value.keepConnected)
        }
    }

    @Test
    fun controlOnlyPeersKeepSeparateChoicesAndReplacementClearsTheSelectedOne() = runTest(dispatcher) {
        val first = V1DeviceCandidate("00:11:22:33:44:55", "First", -40, true)
        val second = V1DeviceCandidate("00:11:22:33:44:66", "Second", -45, true)
        val peer = FakeV1Transport(candidates = listOf(first, second)) { readyResponse(it) }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.onAppForegrounded(DeviceLinkHostState())
        engine.startDeviceScan()
        runCurrent()
        engine.connect(first.address)
        runCurrent()
        engine.setKeepConnected(true)
        engine.connect(second.address)
        runCurrent()
        assertFalse(engine.state.value.keepConnected)
        engine.connect(first.address)
        runCurrent()
        assertTrue(engine.state.value.keepConnected)
        engine.beginBondReplacement()
        runCurrent()
        engine.startDeviceScan()
        runCurrent()
        engine.connect(first.address)
        runCurrent()
        assertTrue(engine.state.value.connected)
        assertFalse(engine.state.value.keepConnected)
    }

    @Test
    fun automaticAndManualQueriesShareOneExchange() = runTest(dispatcher) {
        with(Recovery()) {
            engine.startWifiScan()
            runCurrent()
            record = terminal
            val gate = CompletableDeferred<Unit>()
            queryGate = gate
            advanceTimeBy(5_001)
            assertEquals(listOf(3, 8), commands)
            engine.getOperation()
            runCurrent()
            gate.complete(Unit)
            runCurrent()
            assertEquals(listOf(3, 8, 2, 9), commands)
        }
    }

    @Test
    fun exhaustedRecoveryStillAllowsManualQuery() = runTest(dispatcher) {
        with(Recovery()) {
            record = active
            engine.getOperation()
            advanceTimeBy(420_001)
            val count = commands.size
            assertTrue(count > 1)
            advanceTimeBy(10_000)
            assertEquals(count, commands.size)
            assertEquals(7L, state.pendingOperationId)
            assertFalse(state.busy)
            record = terminal
            engine.getOperation()
            runCurrent()
            assertEquals(listOf(8, 2, 9), commands.takeLast(3))
            assertNull(state.pendingOperationId)
        }
    }

    @Test
    fun keepAliveRetryScheduleIsImmediateThenOneSecondThenTenSecondsAndResetsOnSuccess() = runTest(dispatcher) {
        val peer = FakeV1Transport { readyResponse(it) }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState())
        val identity = peer.requireConnection()
        engine.setKeepConnected(true)
        peer.connectFailuresRemaining = 7

        peer.emit(V1TransportEvent.Disconnected(identity, V1DisconnectReason.LINK_LOSS))
        runCurrent()
        assertEquals(2, peer.connectCount)
        listOf(
            (999L to 2),
            (1L to 3),
            (1_000L to 4),
            (1_000L to 5),
            (1_000L to 6),
            (1_000L to 6),
            (10_000L to 7),
        ).forEach { (wait, expected) ->
            advanceTimeBy(wait)
            runCurrent()
            assertEquals(expected, peer.connectCount)
        }
        advanceTimeBy(9_000L)
        runCurrent()
        assertEquals(8, peer.connectCount)
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(9, peer.connectCount)
        assertTrue(engine.state.value.connected)
        assertTrue(engine.state.value.keepConnected)
        assertFalse(engine.state.value.reconnecting)

        peer.emit(V1TransportEvent.Disconnected(peer.requireConnection(), V1DisconnectReason.LINK_LOSS))
        runCurrent()
        assertEquals(10, peer.connectCount)
        assertTrue(engine.state.value.connected)
        assertEquals(DeviceConnectionPhase.CONNECTED, engine.state.value.connectionPhase)
    }

    @Test
    fun keepAliveContinuesRetryingForLongPeriodsWithoutGivingUp() = runTest(dispatcher) {
        val peer = FakeV1Transport { readyResponse(it) }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState())
        val identity = peer.requireConnection()
        engine.setKeepConnected(true)
        peer.connectFailuresRemaining = 1_000

        peer.emit(V1TransportEvent.Disconnected(identity, V1DisconnectReason.LINK_LOSS))
        runCurrent()
        advanceTimeBy(600_000)
        runCurrent()
        assertTrue(engine.state.value.keepConnected)
        assertTrue(engine.state.value.reconnecting)
        assertFalse(engine.state.value.connected)
        assertFalse(engine.state.value.busy)
        assertTrue(peer.connectCount > 60)
        val attempts = peer.connectCount

        peer.connectFailuresRemaining = 0
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(attempts + 1, peer.connectCount)
        assertTrue(engine.state.value.connected)
        assertTrue(engine.state.value.keepConnected)
        assertFalse(engine.state.value.reconnecting)
    }

    @Test
    fun slowConnectionAttemptSerializesKeepAliveRetries() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val peer = FakeV1Transport { readyResponse(it) }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState())
        val identity = peer.requireConnection()
        engine.setKeepConnected(true)
        peer.connectGate = gate

        peer.emit(V1TransportEvent.Disconnected(identity, V1DisconnectReason.LINK_LOSS))
        runCurrent()
        assertEquals(2, peer.connectCount)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(2, peer.connectCount)
        assertTrue(engine.state.value.reconnecting)
        assertTrue(engine.state.value.busy)
        gate.complete(Unit)
        runCurrent()
        assertEquals(2, peer.connectCount)
        assertTrue(engine.state.value.connected)
        assertTrue(engine.state.value.keepConnected)
    }

    @Test
    fun manualDisconnectEndsReconnectKeepsPreferenceAndRestoresNextForeground() = runTest(dispatcher) {
        val peer = FakeV1Transport { readyResponse(it) }
        val store = TestPreferredDeviceStore()
        val engine = newEngine(V1DeviceLinkClient(peer), store)
        engine.openSession(DeviceLinkHostState())
        val address = peer.requireConnection().address
        engine.setKeepConnected(true)
        engine.onAppBackgrounded()
        peer.connectFailuresRemaining = 10
        peer.emit(V1TransportEvent.Disconnected(peer.requireConnection(), V1DisconnectReason.LINK_LOSS))
        runCurrent()
        assertEquals(2, peer.connectCount)
        engine.disconnect()
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(2, peer.connectCount)
        assertFalse(engine.state.value.connected)
        assertFalse(engine.state.value.keepConnected)
        assertFalse(engine.state.value.reconnecting)
        assertTrue(store.keepConnected(address))

        peer.connectFailuresRemaining = 0
        engine.onAppForegrounded(DeviceLinkHostState())
        runCurrent()
        assertTrue(engine.state.value.connected)
        assertTrue(engine.state.value.keepConnected)
        assertEquals(3, peer.connectCount)
    }

    @Test
    fun switchingDeviceCancelsOriginalKeepAliveReconnect() = runTest(dispatcher) {
        val first = V1DeviceCandidate("00:11:22:33:44:55", "First", -40, true)
        val second = V1DeviceCandidate("00:11:22:33:44:66", "Second", -45, true)
        val peer = FakeV1Transport(candidates = listOf(first, second)) { readyResponse(it) }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.onAppForegrounded(DeviceLinkHostState())
        engine.startDeviceScan()
        runCurrent()
        engine.connect(first.address)
        runCurrent()
        engine.setKeepConnected(true)
        engine.onAppBackgrounded()
        peer.connectFailuresRemaining = 1
        peer.emit(V1TransportEvent.Disconnected(peer.requireConnection(), V1DisconnectReason.LINK_LOSS))
        runCurrent()
        assertEquals(2, peer.connectCount)
        engine.onAppForegrounded(DeviceLinkHostState())
        engine.connect(second.address)
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(listOf(first.address, first.address, second.address), peer.connectedAddresses)
        assertEquals(second.address, engine.state.value.selectedDeviceAddress)
        assertTrue(engine.state.value.connected)
        assertFalse(engine.state.value.keepConnected)
    }

    @Test
    fun keepAliveStopsOnMissingBondDuringReconnectAndClearsPreference() = runTest(dispatcher) {
        val peer = FakeV1Transport { readyResponse(it) }
        val store = TestPreferredDeviceStore()
        val engine = newEngine(V1DeviceLinkClient(peer), store)
        engine.openSession(DeviceLinkHostState())
        val address = peer.requireConnection().address
        engine.setKeepConnected(true)
        engine.onAppBackgrounded()
        peer.bonded = false
        peer.emit(V1TransportEvent.Disconnected(peer.requireConnection(), V1DisconnectReason.LINK_LOSS))
        advanceTimeBy(60_000)
        runCurrent()
        assertFalse(engine.state.value.keepConnected)
        assertFalse(engine.state.value.connected)
        assertFalse(engine.state.value.reconnecting)
        assertEquals(V1PairingPhase.FAILED, engine.state.value.pairing.phase)
        assertEquals(V1PairingFailureReason.STALE_BOND, engine.state.value.pairing.failureReason)
        assertEquals(1, peer.connectCount)
        assertFalse(store.keepConnected(address))
        assertEquals(address, engine.state.value.selectedDeviceAddress)
    }

    @Test
    fun retryFromAnotherPageKeepsTheCurrentReconnectSchedule() = runTest(dispatcher) {
        val peer = FakeV1Transport { readyResponse(it) }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState())
        engine.setKeepConnected(true)
        peer.connectFailuresRemaining = 5
        peer.emit(V1TransportEvent.Disconnected(peer.requireConnection(), V1DisconnectReason.LINK_LOSS))
        advanceTimeBy(4_001)
        assertEquals(6, peer.connectCount)

        engine.connectSelected()
        advanceTimeBy(9_998)
        runCurrent()
        assertEquals(6, peer.connectCount)
        assertTrue(engine.state.value.reconnecting)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(7, peer.connectCount)
        assertTrue(engine.state.value.connected)
        assertTrue(engine.state.value.keepConnected)
    }

    @Test
    fun duplicateDisconnectEventsAndLifecycleChangesReuseActiveReconnectWithoutResettingCount() = runTest(dispatcher) {
        val peer = FakeV1Transport { readyResponse(it) }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState())
        val first = peer.requireConnection()
        engine.setKeepConnected(true)
        peer.connectFailuresRemaining = 2

        peer.emit(V1TransportEvent.Disconnected(first, V1DisconnectReason.LINK_LOSS))
        runCurrent()
        assertEquals(2, peer.connectCount)
        repeat(2) { peer.emit(V1TransportEvent.Disconnected(first, V1DisconnectReason.LINK_LOSS)) }
        engine.onAppBackgrounded()
        engine.onAppForegrounded(DeviceLinkHostState())
        runCurrent()
        assertEquals(2, peer.connectCount)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(3, peer.connectCount)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(4, peer.connectCount)
        assertTrue(engine.state.value.connected)
        assertTrue(engine.state.value.keepConnected)
    }

    @Test
    fun foregroundBackoffStopsWhenAppBackgroundsWithoutKeepConnected() = runTest(dispatcher) {
        with(Recovery()) {
            peer.connectFailuresRemaining = 5
            loseLink()
            engine.onAppBackgrounded()
            advanceTimeBy(10_000)
            assertFalse(state.keepConnected)
            assertEquals(1, peer.connectCount)
        }
    }

    @Test
    fun backgroundDuringReconnectPreservesSystemPairingUntilReturn() = runTest(dispatcher) {
        with(Recovery()) {
            val gate = CompletableDeferred<Unit>()
            peer.connectGate = gate
            loseLink()
            advanceTimeBy(501)
            val identity = peer.requireConnection()
            peer.emit(V1TransportEvent.PairingRequired(identity))
            runCurrent()
            engine.onAppBackgrounded()
            runCurrent()
            assertTrue(state.busy)
            assertEquals(V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION, state.pairing.phase)
            engine.onAppForegrounded(DeviceLinkHostState())
            peer.emit(V1TransportEvent.Authenticated(identity))
            gate.complete(Unit)
            advanceUntilIdle()
            assertTrue(state.connected)
            assertEquals(2, peer.connectCount)
        }
    }

    @Test
    fun busyAckQueriesAgainWithoutSubmittingAnotherOperation() = runTest(dispatcher) {
        with(Recovery()) {
            ack = "890102"
            complete()
            assertEquals(7L, state.pendingOperationId)
            engine.forget()
            runCurrent()
            ack = "890100"
            advanceTimeBy(1_001)
            assertEquals(listOf(2, 9, 8, 2, 9), commands)
            assertEquals(DeviceOperationPhase.IDLE, state.operationPhase)
        }
    }

    @Test
    fun repeatedBusyAckCannotExtendRecoveryForever() = runTest(dispatcher) {
        with(Recovery()) {
            ack = "890102"
            complete()
            advanceTimeBy(420_001)
            ack = "890100"
            assertEquals(DeviceOperationPhase.RECOVERY_REQUIRED, state.operationPhase)
            val size = commands.size
            advanceTimeBy(10_000)
            assertEquals(size, commands.size)
            engine.getOperation()
            runCurrent()
            assertEquals(DeviceOperationPhase.IDLE, state.operationPhase)
        }
    }

    @Test
    fun statusErrorPreservesTerminalUntilManualRecovery() = runTest(dispatcher) {
        with(Recovery()) {
            status = "820209"
            complete()
            advanceTimeBy(10_000)
            assertEquals(listOf(2), commands)
            assertEquals(7L, state.operation?.operationId)
            assertTrue(state.recoveryRequired)
            status = "820200020000"
            engine.getOperation()
            runCurrent()
            assertEquals(listOf(2, 8, 2, 9), commands)
            assertEquals(DeviceOperationPhase.IDLE, state.operationPhase)
        }
    }

    @Test
    fun manualQueryClearsMissingScanAndRefreshesStatus() = runTest(dispatcher) {
        with(Recovery()) {
            engine.startWifiScan()
            runCurrent()
            engine.getOperation()
            advanceTimeBy(10_000)
            assertEquals(listOf(3, 8, 2), commands)
            assertEquals(WifiScanPhase.INTERRUPTED, state.wifiSelection.phase)
            assertEquals(DeviceOperationPhase.IDLE, state.operationPhase)
        }
    }

    @Test
    fun busySubmissionRecoversExistingSlotWithoutResubmission() = runTest(dispatcher) {
        with(Recovery()) {
            scan = "830102"
            record = active
            engine.startWifiScan()
            runCurrent()
            assertEquals(listOf(3, 8), commands)
            assertEquals(DeviceOperationPhase.ACTIVE, state.operationPhase)
            assertEquals(WifiScanPhase.INTERRUPTED, state.wifiSelection.phase)
            record = terminal
            advanceUntilIdle()
            assertEquals(listOf(3, 8, 8, 2, 9), commands)
            assertEquals(WifiScanPhase.INTERRUPTED, state.wifiSelection.phase)
            assertTrue(state.canStartWifi)
        }
    }

    @Test
    fun busyScanRequiresManualRetryAfterMissingOrUnrelatedRecord() = runTest(dispatcher) {
        for (previous in listOf("880b04", "880a000700000007020000")) {
            with(Recovery()) {
                scan = "830102"
                record = previous
                engine.startWifiScan()
                advanceUntilIdle()
                assertEquals(1, commands.count { it == V1Contract.SCAN })
                assertEquals(WifiScanPhase.INTERRUPTED, state.wifiSelection.phase)
                assertTrue(state.canStartWifi)
                scan = "83010108000000"
                engine.startWifiScan()
                runCurrent()
                assertEquals(8L, state.pendingOperationId)
                assertEquals(2, commands.count { it == V1Contract.SCAN })
            }
        }
    }

    @Test
    fun manualConnectSupersedesBackoff() = runTest(dispatcher) {
        with(Recovery()) {
            loseLink()
            engine.connectSelected()
            advanceTimeBy(5_000)
            assertEquals(listOf(1, 8, 2), commands)
            assertTrue(state.connected)
        }
    }

    @Test
    fun syncKeepsTerminalHistoryIfStatusFailsBeforeAck() = runTest(dispatcher) {
        val peer = FakeV1Transport { request ->
            when (request.first().toInt()) {
                V1Contract.GET_OPERATION -> v1EchoResponse(request, v1Hex("880a00070000000302000104486f6d6502d6"))
                V1Contract.GET_STATUS -> v1EchoResponse(request, v1Hex("820209"))
                else -> readyResponse(request)
            }
        }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState())
        assertFalse(engine.state.value.connected)
        assertEquals(7L, engine.state.value.lastScan?.operationId)
        assertEquals(listOf(1, 8, 2), peer.requests.map { it.first().toInt() })
    }

    @Test
    fun failedAckTransportDuringSyncCannotPublishReady() = runTest(dispatcher) {
        val peer = FakeV1Transport { request ->
            when (request.first().toInt()) {
                V1Contract.GET_OPERATION -> v1EchoResponse(request, v1Hex("880a00070000000302000104486f6d6502d6"))
                V1Contract.ACK_OPERATION -> error("ack transport failed")
                else -> readyResponse(request)
            }
        }
        val preferred = TestPreferredDeviceStore()
        val engine = newEngine(V1DeviceLinkClient(peer), preferred)
        engine.openSession(DeviceLinkHostState())
        assertNull(preferred.device)
        assertFalse(engine.state.value.connected)
        assertEquals(7L, engine.state.value.lastScan?.operationId)
    }

    @Test
    fun backgroundWhileQueryInFlightKeepsResultButDefersAck() = runTest(dispatcher) {
        with(Recovery()) {
            engine.setKeepConnected(true)
            record = terminal
            val gate = CompletableDeferred<Unit>()
            queryGate = gate
            engine.getOperation()
            runCurrent()
            engine.onAppBackgrounded()
            gate.complete(Unit)
            runCurrent()
            assertEquals(listOf(8), commands)
            assertEquals(DeviceOperationPhase.TERMINAL_PENDING_ACK, state.operationPhase)
            engine.onAppForegrounded(DeviceLinkHostState())
            runCurrent()
            assertEquals(listOf(8, 2, 9), commands)
        }
    }

    @Test
    fun missingRecordWhileBackgroundedRefreshesStatusOnReturn() = runTest(dispatcher) {
        with(Recovery()) {
            engine.setKeepConnected(true)
            engine.startWifiScan()
            runCurrent()
            val gate = CompletableDeferred<Unit>()
            queryGate = gate
            engine.getOperation()
            runCurrent()
            engine.onAppBackgrounded()
            gate.complete(Unit)
            runCurrent()
            assertEquals(listOf(3, 8), commands)
            engine.onAppForegrounded(DeviceLinkHostState())
            runCurrent()
            assertEquals(listOf(3, 8, 8, 2), commands)
            assertEquals(WifiScanPhase.INTERRUPTED, state.wifiSelection.phase)
            assertEquals(DeviceOperationPhase.IDLE, state.operationPhase)
        }
    }

    @Test
    fun terminalDuringQueryWinsOverOlderActiveResponse() = runTest(dispatcher) {
        with(Recovery()) {
            record = active
            val gate = CompletableDeferred<Unit>()
            queryGate = gate
            engine.getOperation()
            runCurrent()
            complete()
            gate.complete(Unit)
            advanceTimeBy(10_000)
            assertEquals(listOf(8, 2, 9), commands)
            assertEquals(DeviceOperationPhase.IDLE, state.operationPhase)
        }
    }

    @Test
    fun gattReadyCannotEnableCommandsBeforeInitialQueriesComplete() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val peer = FakeV1Transport { request ->
            if (request.first().toInt() == V1Contract.GET_INFO) gate.await()
            readyResponse(request)
        }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState())
        assertFalse(engine.state.value.connected)
        engine.setKeepConnected(true)
        assertFalse(engine.state.value.keepConnected)
        gate.complete(Unit)
        runCurrent()
        assertTrue(engine.state.value.connected)
    }

    private inner class ProvisionPeer(connected: Boolean = false, allowDisconnect: Boolean = connected) {
        var status = if (connected) "0500034f6c64" else "020000"
        var terminal: String? = null
        var ack = "890100"
        val peer = FakeV1Transport { request ->
            val opcode = request.first().toInt()
            val response = when (opcode) {
                4, 5, 6 -> "8" + opcode + "01010" + opcode + "000000"
                V1Contract.GET_OPERATION -> terminal?.let { "880100$it" } ?: "880104"
                V1Contract.GET_STATUS -> "820100$status"
                V1Contract.ACK_OPERATION -> ack
                else -> null
            }
            if (response == null) readyResponse(request) else v1EchoResponse(request, v1Hex(response))
        }
        val engine = newEngine(V1DeviceLinkClient(peer))
        val writes get() = peer.requests.map { it.first().toInt() }.filter { it in 4..6 }
        val stage get() = engine.state.value.provisioning?.stage

        init {
            engine.openSession(DeviceLinkHostState())
            submit(allowDisconnect)
        }

        fun submit(allowDisconnect: Boolean = false) {
            engine.provisionWifi("Home", "password", WifiSecurity.PERSONAL, allowDisconnect)
            dispatcher.scheduler.runCurrent()
        }

        fun complete(opcode: Int, snapshot: String, failure: String = "00") {
            status = snapshot
            val phase = if (failure == "00") "02" else "03"
            terminal = "0" + opcode + "0000000" + opcode + phase + failure + "00"
            engine.getOperation()
            dispatcher.scheduler.runCurrent()
        }
    }

    @Test
    fun firstSetupVerifiesAfterAckAndDoesNotSubmitTwice() = runTest(dispatcher) {
        with(ProvisionPeer()) {
            submit()
            complete(4, "020004486f6d65")
            assertEquals(listOf(1, 8, 2, 4, 8, 2, 9, 5), peer.requests.map { it.first().toInt() })
            complete(5, "050004486f6d65")
            assertEquals(ProvisionStage.CONNECTED, stage)
            assertEquals(listOf(4, 5), writes)
        }
    }

    @Test
    fun becomingConnectedWithoutSwitchConsentNeverDisconnects() = runTest(dispatcher) {
        with(ProvisionPeer(connected = true, allowDisconnect = false)) {
            assertNull(stage)
            assertTrue(writes.isEmpty())
            submit(allowDisconnect = true)
            assertEquals(listOf(4), writes)
        }
        with(ProvisionPeer()) {
            complete(4, "050004486f6d65")
            assertEquals(ProvisionStage.INTERRUPTED, stage)
            assertEquals(listOf(4), writes)
        }
    }

    @Test
    fun rePairingStopsRejectedSaveEvenWhenAuthenticationFinishesBeforeRetry() = runTest(dispatcher) {
        for (complete in listOf(false, true)) {
            val peer = FakeV1Transport { readyResponse(it) }
            val engine = newEngine(V1DeviceLinkClient(peer))
            engine.openSession(DeviceLinkHostState())
            peer.retryOnce = V1Contract.SET_CREDENTIALS
            assertTrue(engine.provisionWifi("Home", "", WifiSecurity.OPEN, false))
            runCurrent()
            val identity = peer.requireConnection()
            peer.emit(V1TransportEvent.PairingRequired(identity))
            runCurrent()
            assertFalse(engine.state.value.canStartWifi)
            assertFalse(engine.provisionWifi("Home", "", WifiSecurity.OPEN, false))
            if (complete) peer.emit(V1TransportEvent.Authenticated(identity))
            advanceTimeBy(51)
            assertEquals(listOf(1, 8, 2, 4), peer.opcodes())
            assertEquals(ProvisionStage.INTERRUPTED, engine.state.value.provisioning?.stage)
            assertEquals(complete, engine.state.value.canStartWifi)
            assertTrue(engine.state.value.connected)
        }
    }

    @Test
    fun rePairingRecoversAcceptedSaveWithoutAdvancingToDisconnect() = runTest(dispatcher) {
        with(ProvisionPeer(connected = true)) {
            val identity = peer.requireConnection()
            peer.emit(V1TransportEvent.PairingRequired(identity))
            peer.emit(V1TransportEvent.Authenticated(identity))
            runCurrent()
            assertEquals(4L, engine.state.value.pendingOperationId)
            complete(4, "050004486f6d65")
            assertEquals(ProvisionStage.INTERRUPTED, stage)
            assertEquals(listOf(1, 8, 2, 4, 8, 2, 9), peer.opcodes())
            assertTrue(engine.state.value.canStartWifi)
        }
    }

    @Test
    fun rejectedSaveRequiresFreshSwitchConfirmationBeforeRetry() = runTest(dispatcher) {
        val peer = FakeV1Transport { request ->
            if (request.first().toInt() == V1Contract.SET_CREDENTIALS) v1EchoResponse(request, v1Hex("84010107000000"))
            else readyResponse(request)
        }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState())
        peer.retryOnce = V1Contract.SET_CREDENTIALS
        assertTrue(engine.provisionWifi("Home", "", WifiSecurity.OPEN, false))
        runCurrent()
        peer.emit(V1TransportEvent.PacketReceived(peer.requireConnection(),
            com.microtech.link.v1.V1Codec.decodeResponse(v1Hex("f0010500034f6c64"))))
        advanceTimeBy(51)
        assertEquals(listOf(1, 8, 2, 4), peer.opcodes())
        assertEquals(ProvisionStage.CONFIRM_SWITCH, engine.state.value.provisioning?.stage)
        assertTrue(engine.state.value.canStartWifi)
        assertTrue(engine.provisionWifi("Home", "", WifiSecurity.OPEN, true))
        runCurrent()
        assertEquals(7L, engine.state.value.pendingOperationId)
        assertEquals(0, peer.disconnectCount)
    }

    @Test
    fun interruptedProvisionDoesNotRetryRejectedDisconnectInBackground() = runTest(dispatcher) {
        with(ProvisionPeer(true)) {
            peer.retryOnce = V1Contract.DISCONNECT
            engine.setKeepConnected(true)
            complete(4, "050004486f6d65")
            assertEquals(listOf(4, 6), writes)
            engine.onAppBackgrounded()
            advanceTimeBy(51)
            assertEquals(listOf(4, 6), writes)
            assertEquals(ProvisionStage.INTERRUPTED, stage)
            assertNull(engine.state.value.pendingOperationId)
            assertTrue(engine.state.value.connected)
        }
    }

    @Test
    fun queuedSaveRequiresFreshSwitchConsentWhenWifiConnects() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val peer = FakeV1Transport { request ->
            when (request.first().toInt()) {
                V1Contract.SET_WEATHER_LOCATION -> { gate.await(); readyResponse(request) }
                V1Contract.SET_CREDENTIALS -> v1EchoResponse(request, v1Hex("84010107000000"))
                else -> readyResponse(request)
            }
        }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState())
        val current = peer.requireConnection()
        engine.setWeatherSharing(current.address, true)
        runCurrent()
        assertEquals(V1Contract.SET_WEATHER_LOCATION, peer.opcodes().last())
        assertTrue(engine.provisionWifi("Test", "", WifiSecurity.OPEN, false))
        runCurrent()
        assertFalse(V1Contract.SET_CREDENTIALS in peer.opcodes())
        peer.emit(V1TransportEvent.PacketReceived(current, com.microtech.link.v1.V1Codec.decodeResponse(v1Hex("f0010500034f6c64"))))
        runCurrent()
        assertTrue(engine.state.value.wifi?.state == com.microtech.link.v1.WifiState.CONNECTED)
        gate.complete(Unit)
        runCurrent()
        assertFalse(V1Contract.SET_CREDENTIALS in peer.opcodes())
        assertFalse(V1Contract.DISCONNECT in peer.opcodes())
        assertEquals(ProvisionStage.CONFIRM_SWITCH, engine.state.value.provisioning?.stage)
        assertTrue(engine.state.value.canStartWifi)
        assertTrue(engine.provisionWifi("Test", "", WifiSecurity.OPEN, true))
        runCurrent()
        assertEquals(V1Contract.SET_CREDENTIALS, peer.opcodes().last())
    }

    @Test
    fun missingAckStopsAtEachProvisionStep() = runTest(dispatcher) {
        val steps = listOf(4 to "050004486f6d65", 6 to "020004486f6d65", 5 to "050004486f6d65")
        for (missing in steps.indices) {
            with(ProvisionPeer(true)) {
                steps.take(missing).forEach { (opcode, snapshot) -> complete(opcode, snapshot) }
                ack = "890104"
                complete(steps[missing].first, steps[missing].second)
                assertEquals(ProvisionStage.INTERRUPTED, stage)
                assertEquals(steps.take(missing + 1).map { it.first }, writes)
                assertEquals(DeviceOperationPhase.IDLE, engine.state.value.operationPhase)
            }
        }
    }

    @Test
    fun switchingWaitsForAckAndReportsFallback() = runTest(dispatcher) {
        with(ProvisionPeer(true)) {
            ack = "890102"
            complete(4, "050004486f6d65")
            assertEquals(listOf(4), writes)
            ack = "890100"
            complete(4, "050004486f6d65")
            complete(6, "020004486f6d65")
            complete(5, "0500034f6c64")
            assertEquals(listOf(4, 6, 5), writes)
            assertEquals(ProvisionStage.OTHER_NETWORK, stage)
        }
    }

    @Test
    fun indicationsAdvanceProvisionWithoutManualQueries() = runTest(dispatcher) {
        with(ProvisionPeer(true)) {
            for ((opcode, snapshot) in listOf(4 to "050004486f6d65", 6 to "020004486f6d65", 5 to "050004486f6d65")) {
                status = snapshot
                val packet = com.microtech.link.v1.V1Codec.decodeResponse(
                    v1Hex("f0030" + opcode + "0000000" + opcode + "00"),
                )
                peer.emit(V1TransportEvent.PacketReceived(peer.requireConnection(), packet))
                runCurrent()
            }
            assertEquals(listOf(4, 6, 5), writes)
            assertEquals(ProvisionStage.CONNECTED, stage)
            assertEquals(3, peer.requests.count { it.first().toInt() == V1Contract.ACK_OPERATION })
        }
    }

    @Test
    fun automaticPollingHandlesLostIndicationsAndAuthenticationFailure() = runTest(dispatcher) {
        with(ProvisionPeer()) {
            status = "020004486f6d65"
            terminal = "0400000004020000"
            advanceTimeBy(5000)
            runCurrent()
            assertEquals(ProvisionStage.CONNECTING, stage)
            status = "060104486f6d65"
            terminal = "0500000005030100"
            advanceTimeBy(5000)
            runCurrent()
            assertEquals(ProvisionStage.FAILED, stage)
            assertEquals(com.microtech.link.v1.WifiFailure.AUTHENTICATION, engine.state.value.provisioning?.failure)
            assertEquals(listOf(4, 5), writes)
        }
    }

    @Test
    fun mismatchedRecordOrFailedDisconnectStopsAutomaticSteps() = runTest(dispatcher) {
        with(ProvisionPeer(true)) {
            terminal = "0a00000004020000"
            status = "050004486f6d65"
            engine.getOperation()
            runCurrent()
            assertEquals(ProvisionStage.INTERRUPTED, stage)
            assertEquals(listOf(4), writes)
        }
        with(ProvisionPeer(true)) {
            complete(4, "050004486f6d65")
            complete(6, "050004486f6d65", "03")
            assertEquals(ProvisionStage.FAILED, stage)
            assertEquals(listOf(4, 6), writes)
        }
    }

    @Test
    fun failedOrUnverifiedSaveNeverDisconnects() = runTest(dispatcher) {
        with(ProvisionPeer(true)) {
            complete(4, "0500034f6c64", "06")
            assertEquals(ProvisionStage.FAILED, stage)
            assertEquals(listOf(4), writes)
        }
        with(ProvisionPeer(true)) {
            complete(4, "0500034f6c64")
            assertEquals(ProvisionStage.INTERRUPTED, stage)
            assertEquals(listOf(4), writes)
        }
    }

    @Test
    fun backgroundOrMissingRecordStopsProvisioning() = runTest(dispatcher) {
        with(ProvisionPeer(true)) {
            engine.setKeepConnected(true)
            engine.onAppBackgrounded()
            complete(4, "050004486f6d65")
            engine.onAppForegrounded(DeviceLinkHostState())
            runCurrent()
            assertEquals(ProvisionStage.INTERRUPTED, stage)
            assertEquals(listOf(4), writes)
        }
        with(ProvisionPeer()) {
            engine.getOperation()
            runCurrent()
            assertEquals(ProvisionStage.INTERRUPTED, stage)
        }
    }

    @Test
    fun decliningAfterAppDataResetClearsDeviceLocationOnlyOnceAfterConfirmation() = runTest(dispatcher) {
        val weather = TestWeather().apply { permissionGranted = false }
        val peer = FakeV1Transport { readyResponse(it) }
        val engine = newEngine(V1DeviceLinkClient(peer), weather = weather)
        engine.openSession(DeviceLinkHostState())
        val address = peer.requireConnection().address
        assertEquals(WeatherSharing.ASK, engine.state.value.weatherSharing)
        assertEquals(listOf(1, 8, 2), peer.opcodes())
        engine.setWeatherSharing(address, false)
        assertEquals(WeatherSharing.CLEAR_PENDING, weather.sharing(address))
        runCurrent()
        assertEquals(WeatherSharing.OFF, weather.sharing(address))
        engine.setWeatherSharing(address, false)
        engine.disconnect()
        runCurrent()
        engine.connectSelected()
        runCurrent()
        assertEquals(listOf(1, 8, 2, 11, 1, 8, 2), peer.opcodes())
    }

    @Test
    fun declinedClearRetriesAfterStorageErrorAndSessionRecreation() = runTest(dispatcher) {
        val weather = TestWeather()
        val peer = FakeV1Transport { request ->
            if (request[0].toInt() == V1Contract.CLEAR_WEATHER_LOCATION) {
                v1EchoResponse(request, v1Hex("8b0106"))
            } else readyResponse(request)
        }
        val engine = newEngine(V1DeviceLinkClient(peer), weather = weather)
        engine.openSession(DeviceLinkHostState())
        val address = peer.requireConnection().address
        engine.setWeatherSharing(address, false)
        runCurrent()
        assertEquals(WeatherUpdate.FAILED, engine.state.value.weatherUpdate)
        assertEquals(WeatherSharing.CLEAR_PENDING, weather.sharing(address))
        engine.disconnect()
        runCurrent()
        val nextPeer = FakeV1Transport { readyResponse(it) }
        val nextEngine = newEngine(V1DeviceLinkClient(nextPeer), weather = weather)
        nextEngine.openSession(DeviceLinkHostState())
        assertEquals(listOf(1, 8, 2, 11), nextPeer.opcodes())
        assertEquals(WeatherSharing.OFF, weather.sharing(address))
    }

    @Test
    fun permissionResultsApplyOnlyToTheOriginalPairing() = runTest(dispatcher) {
        for (event in listOf("same", "repaired", "reconnected", "replaced", "pending")) {
            val weather = TestWeather().apply { permissionGranted = false }
            val peer = FakeV1Transport { readyResponse(it) }
            var engine = newEngine(V1DeviceLinkClient(peer), weather = weather)
            engine.openSession(DeviceLinkHostState())
            val original = checkNotNull(engine.state.value.pairing.authorizationId)
            val identity = peer.requireConnection()
            when (event) {
                "same" -> peer.emit(V1TransportEvent.Authenticated(identity))
                "repaired", "pending" -> {
                    peer.emit(V1TransportEvent.PairingRequired(identity))
                    if (event == "repaired") peer.emit(V1TransportEvent.Authenticated(identity))
                }
                "reconnected" -> {
                    engine.disconnect()
                    runCurrent()
                    engine.connectSelected()
                }
                "replaced" -> {
                    engine.close()
                    val replacement = FakeV1Transport { readyResponse(it) }
                    engine = newEngine(V1DeviceLinkClient(replacement), weather = weather)
                    engine.openSession(DeviceLinkHostState())
                }
            }
            runCurrent()
            weather.permissionGranted = true
            engine.completeWeatherPermission(original, true)
            runCurrent()
            val valid = event == "same"
            assertEquals(event, if (valid) WeatherSharing.ON else WeatherSharing.ASK, weather.sharing(identity.address))
            assertEquals(event, valid, V1Contract.SET_WEATHER_LOCATION in peer.opcodes())
            if (!valid) {
                engine.completeWeatherPermission(original, false)
                runCurrent()
                assertEquals(event, WeatherSharing.ASK, weather.sharing(identity.address))
            }
            if (event == "repaired") {
                engine.setWeatherSharing(identity.address, true)
                runCurrent()
                assertEquals(1, peer.opcodes().count { it == V1Contract.SET_WEATHER_LOCATION })
            }
        }
    }

    @Test
    fun locationIsOptInAndSentOncePerSynchronizedConnection() = runTest(dispatcher) {
        val peer = FakeV1Transport { readyResponse(it) }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState())
        val address = peer.requireConnection().address
        assertEquals(WeatherSharing.ASK, engine.state.value.weatherSharing)
        assertEquals(listOf(1, 8, 2), peer.opcodes())
        engine.setWeatherSharing(address, true)
        runCurrent()
        assertEquals(WeatherUpdate.SYNCED, engine.state.value.weatherUpdate)
        assertTrue(peer.requests.last().contentEquals(v1Hex("0a04330c8dd0")))
        engine.setKeepConnected(true)
        engine.onAppBackgrounded()
        engine.onAppForegrounded(DeviceLinkHostState())
        runCurrent()
        assertEquals(listOf(1, 8, 2, 10), peer.opcodes())
        engine.disconnect()
        runCurrent()
        engine.connectSelected()
        runCurrent()
        assertEquals(listOf(1, 8, 2, 10, 1, 8, 2, 10), peer.opcodes())
    }

    @Test
    fun weatherLookupAllowsStatusQueriesAndIsCancelledOnBackgroundOrSwitch() = runTest(dispatcher) {
        val peer = FakeV1Transport { readyResponse(it) }
        val weather = TestWeather()
        val engine = newEngine(V1DeviceLinkClient(peer), weather = weather)
        engine.openSession(DeviceLinkHostState())
        val address = peer.requireConnection().address
        var cancelled = 0
        weather.lookup = { try { kotlinx.coroutines.awaitCancellation() } finally { cancelled++ } }
        engine.setWeatherSharing(address, true)
        engine.refresh()
        runCurrent()
        assertEquals(listOf(1, 8, 2, 2), peer.opcodes())
        engine.setKeepConnected(true)
        engine.onAppBackgrounded()
        runCurrent()
        assertEquals(1, cancelled)
        engine.onAppForegrounded(DeviceLinkHostState())
        runCurrent()
        peer.candidates = listOf(peer.candidates.single().copy(address = "11:22:33:44:55:66"))
        engine.startDeviceScan()
        runCurrent()
        engine.connect(peer.candidates.single().address)
        runCurrent()
        engine.setWeatherSharing(address, true)
        runCurrent()
        assertEquals(2, cancelled)
        assertEquals(WeatherSharing.ASK, engine.state.value.weatherSharing)
        assertFalse(V1Contract.SET_WEATHER_LOCATION in peer.opcodes())
    }

    @Test
    fun temporaryLocationFailureKeepsCoordinatesAndRevocationClearsThem() = runTest(dispatcher) {
        val peer = FakeV1Transport { readyResponse(it) }
        val weather = TestWeather().apply { lookup = { null } }
        val engine = newEngine(V1DeviceLinkClient(peer), weather = weather)
        engine.openSession(DeviceLinkHostState())
        val address = peer.requireConnection().address
        engine.setWeatherSharing(address, true)
        runCurrent()
        assertEquals(WeatherUpdate.NO_FIX, engine.state.value.weatherUpdate)
        assertEquals(listOf(1, 8, 2), peer.opcodes())
        weather.permissionGranted = false
        engine.onAppForegrounded(DeviceLinkHostState())
        runCurrent()
        assertEquals(listOf(1, 8, 2, 11), peer.opcodes())
        assertEquals(WeatherSharing.OFF, weather.sharing(address))
        assertTrue(engine.state.value.connected)
    }

    @Test
    fun offlineClearSurvivesStorageFailureAndRetriesOnReconnection() = runTest(dispatcher) {
        var fail = true
        val weather = TestWeather()
        val peer = FakeV1Transport { request ->
            if (request[0].toInt() == V1Contract.CLEAR_WEATHER_LOCATION && fail) {
                v1EchoResponse(request, v1Hex("8b0106"))
            } else readyResponse(request)
        }
        val engine = newEngine(V1DeviceLinkClient(peer), weather = weather)
        engine.openSession(DeviceLinkHostState())
        val address = peer.requireConnection().address
        engine.setWeatherSharing(address, true)
        runCurrent()
        engine.disconnect()
        runCurrent()
        engine.setWeatherSharing(address, false)
        assertEquals(WeatherSharing.CLEAR_PENDING, weather.sharing(address))
        assertFalse(11 in peer.opcodes())
        engine.connectSelected()
        runCurrent()
        assertEquals(WeatherUpdate.FAILED, engine.state.value.weatherUpdate)
        assertTrue(engine.state.value.connected)
        assertNull(engine.state.value.error)
        assertEquals(WeatherSharing.CLEAR_PENDING, weather.sharing(address))
        fail = false
        engine.disconnect()
        runCurrent()
        engine.connectSelected()
        runCurrent()
        assertEquals(listOf(1, 8, 2, 10, 1, 8, 2, 11, 1, 8, 2, 11), peer.opcodes())
        assertEquals(WeatherSharing.OFF, weather.sharing(address))
    }

    @Test
    fun brokenWeatherWriteDoesNotStartAReconnectLoop() = runTest(dispatcher) {
        val peer = FakeV1Transport { request ->
            if (request[0].toInt() == V1Contract.SET_WEATHER_LOCATION) throw V1BleException("write failed")
            readyResponse(request)
        }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState())
        engine.setWeatherSharing(peer.requireConnection().address, true)
        advanceTimeBy(5_000)
        assertTrue(engine.state.value.connected)
        assertTrue(engine.state.value.canStartWifi)
        assertEquals(WeatherUpdate.FAILED, engine.state.value.weatherUpdate)
        assertEquals(listOf(1, 8, 2, 10, 1, 8, 2), peer.opcodes())
        assertEquals(WeatherSharing.ON, engine.state.value.weatherSharing)
    }

    @Test
    fun disconnectEventBeforeWeatherFailureRestoresWifiAndKeepsClearPending() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        var fail = true
        val peer = FakeV1Transport { request ->
            if (request[0].toInt() == V1Contract.CLEAR_WEATHER_LOCATION && fail) {
                gate.await()
                throw V1BleException("interrupted")
            }
            readyResponse(request)
        }
        val weather = TestWeather()
        val engine = newEngine(V1DeviceLinkClient(peer), weather = weather)
        engine.openSession(DeviceLinkHostState())
        val link = peer.requireConnection()
        engine.setWeatherSharing(link.address, true)
        runCurrent()
        engine.setWeatherSharing(link.address, false)
        runCurrent()
        peer.emit(V1TransportEvent.Disconnected(link, V1DisconnectReason.TRANSPORT_FAILURE))
        runCurrent()
        gate.complete(Unit)
        advanceUntilIdle()
        assertTrue(engine.state.value.canStartWifi)
        assertEquals(WeatherUpdate.FAILED, engine.state.value.weatherUpdate)
        assertEquals(WeatherSharing.CLEAR_PENDING, weather.sharing(link.address))
        assertEquals(listOf(1, 8, 2, 10, 11, 1, 8, 2), peer.opcodes())
        fail = false
        engine.retryWeather()
        runCurrent()
        assertEquals(WeatherSharing.OFF, weather.sharing(link.address))
        assertEquals(11, peer.opcodes().last())
    }

    @Test
    fun rejectedLocationCannotOutliveTheChoicePermissionOrBond() = runTest(dispatcher) {
        for (reason in listOf("permission", "choice", "pairing", "disconnect", "background")) {
            val weather = TestWeather()
            val peer = FakeV1Transport { readyResponse(it) }
            val engine = newEngine(V1DeviceLinkClient(peer), weather = weather)
            engine.openSession(DeviceLinkHostState())
            val link = peer.requireConnection()
            peer.retryOnce = V1Contract.SET_WEATHER_LOCATION
            engine.setWeatherSharing(link.address, true)
            runCurrent()
            assertEquals(1, peer.opcodes().count { it == V1Contract.SET_WEATHER_LOCATION })
            when (reason) {
                "permission" -> weather.permissionGranted = false
                "choice" -> engine.setWeatherSharing(link.address, false)
                "pairing" -> {
                    peer.emit(V1TransportEvent.PairingRequired(link))
                    runCurrent()
                    peer.emit(V1TransportEvent.Authenticated(link))
                }
                "disconnect" -> engine.disconnect()
                "background" -> engine.onAppBackgrounded()
            }
            advanceTimeBy(51)
            assertEquals(reason, 1, peer.opcodes().count { it == V1Contract.SET_WEATHER_LOCATION })
            if (reason == "choice" || reason == "permission") {
                assertEquals(V1Contract.CLEAR_WEATHER_LOCATION, peer.opcodes().last())
                assertEquals(WeatherSharing.OFF, weather.sharing(link.address))
                assertTrue(engine.state.value.connected)
            }
            if (reason == "pairing") assertEquals(WeatherSharing.ASK, weather.sharing(link.address))
        }
    }

    @Test
    fun pairingLeaseEndsWhenWeatherFailureRetiresBeforeDisconnectEvent() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val peer = FakeV1Transport { request ->
            if (request.first().toInt() == V1Contract.CLEAR_WEATHER_LOCATION && !gate.isCompleted) {
                gate.await()
                throw V1BleException("timeout")
            }
            readyResponse(request)
        }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState())
        val link = peer.requireConnection()
        engine.setWeatherSharing(link.address, false)
        runCurrent()
        peer.emit(V1TransportEvent.PairingRequired(link))
        runCurrent()
        assertTrue(engine.state.value.pairing.retainService)
        engine.onAppBackgrounded()
        gate.complete(Unit)
        runCurrent()
        assertFalse(engine.state.value.connected)
        assertFalse(engine.state.value.pairing.retainService)
        assertEquals(WeatherSharing.CLEAR_PENDING, engine.state.value.weatherSharing)
        engine.onAppForegrounded(DeviceLinkHostState())
        runCurrent()
        assertTrue(engine.state.value.connected)
        assertEquals(WeatherSharing.OFF, engine.state.value.weatherSharing)
    }

    @Test
    fun disablingSharingWhileSavingClearsOnlyAfterWriteResponse() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val peer = FakeV1Transport { request ->
            if (request[0].toInt() == V1Contract.SET_WEATHER_LOCATION) gate.await()
            readyResponse(request)
        }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState())
        val address = peer.requireConnection().address
        engine.setWeatherSharing(address, true)
        runCurrent()
        engine.setWeatherSharing(address, false)
        runCurrent()
        assertEquals(10, peer.opcodes().last())
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf(1, 8, 2, 10, 11), peer.opcodes())
        assertEquals(WeatherSharing.OFF, engine.state.value.weatherSharing)
        assertTrue(engine.state.value.connected)
    }

    @Test
    fun discoveryOfUnbondedDeviceInvalidatesOnlyItsPriorConsent() = runTest(dispatcher) {
        val peer = FakeV1Transport { readyResponse(it) }
        val unbonded = peer.candidates.single()
        val bonded = unbonded.copy(address = "00:00:00:00:00:02", bonded = true)
        peer.candidates = listOf(unbonded, bonded)
        val weather = TestWeather()
        weather.save(unbonded.address, WeatherSharing.ON)
        weather.save(bonded.address, WeatherSharing.ON)
        val engine = newEngine(V1DeviceLinkClient(peer), weather = weather)
        engine.onAppForegrounded(DeviceLinkHostState())
        engine.startDeviceScan()
        runCurrent()
        assertEquals(WeatherSharing.ASK, weather.sharing(unbonded.address))
        assertEquals(WeatherSharing.ON, weather.sharing(bonded.address))
    }

    @Test
    fun lateBondRemovalInvalidatesOldConsentButCannotRevokeNewGeneration() = runTest(dispatcher) {
        val weather = TestWeather()
        val peer = FakeV1Transport { readyResponse(it) }
        val engine = newEngine(V1DeviceLinkClient(peer), weather = weather)
        engine.openSession(DeviceLinkHostState())
        val original = peer.requireConnection()
        val removed = V1TransportEvent.PairingFailed(original, V1PairingFailureReason.STALE_BOND, "配对记录失效")
        engine.setWeatherSharing(original.address, true)
        runCurrent()
        engine.disconnect()
        runCurrent()
        peer.emit(removed)
        runCurrent()
        assertEquals(WeatherSharing.ASK, weather.sharing(original.address))
        engine.connectSelected()
        runCurrent()
        assertEquals(1, peer.opcodes().count { it == V1Contract.SET_WEATHER_LOCATION })
        engine.setWeatherSharing(original.address, true)
        runCurrent()
        peer.emit(removed)
        runCurrent()
        assertEquals(WeatherSharing.ON, weather.sharing(original.address))
        assertTrue(engine.state.value.connected)
    }

    @Test
    fun missingBondRequiresNewConsentAfterExternalPairingAndServiceRecreation() = runTest(dispatcher) {
        val peer = FakeV1Transport { readyResponse(it) }
        val address = peer.candidates.single().address
        val store = TestPreferredDeviceStore(PreferredDevice(address, "Saved"))
        val weather = TestWeather()
        weather.save(address, WeatherSharing.ON)
        peer.bonded = false
        val first = newEngine(V1DeviceLinkClient(peer), store, weather)
        first.onAppForegrounded(DeviceLinkHostState())
        runCurrent()
        assertEquals(V1PairingFailureReason.STALE_BOND, first.state.value.pairing.failureReason)
        assertEquals(WeatherSharing.ASK, weather.sharing(address))
        first.close()
        val secondPeer = FakeV1Transport { readyResponse(it) }
        val second = newEngine(V1DeviceLinkClient(secondPeer), store, weather)
        second.onAppForegrounded(DeviceLinkHostState())
        runCurrent()
        assertTrue(second.state.value.connected)
        assertEquals(WeatherSharing.ASK, second.state.value.weatherSharing)
        assertFalse(V1Contract.SET_WEATHER_LOCATION in secondPeer.opcodes())
        second.setWeatherSharing(address, true)
        runCurrent()
        assertEquals(1, secondPeer.opcodes().count { it == V1Contract.SET_WEATHER_LOCATION })
    }

    @Test
    fun rejectedOrStaleBondCancelsLookupButNeverDiscardsPendingClear() = runTest(dispatcher) {
        for (reason in listOf(V1PairingFailureReason.SYSTEM_REJECTED, V1PairingFailureReason.STALE_BOND)) {
            val gate = CompletableDeferred<Unit>()
            val weather = TestWeather().apply { lookup = { gate.await(); WeatherCoordinates.fromDegrees(0.0, 0.0) } }
            val peer = FakeV1Transport { readyResponse(it) }
            val engine = newEngine(V1DeviceLinkClient(peer), weather = weather)
            engine.openSession(DeviceLinkHostState())
            val identity = peer.requireConnection()
            engine.setWeatherSharing(identity.address, true)
            runCurrent()
            peer.emit(V1TransportEvent.PairingFailed(identity, reason, "配对记录失效"))
            runCurrent()
            gate.complete(Unit)
            runCurrent()
            assertEquals(WeatherSharing.ASK, weather.sharing(identity.address))
            assertEquals(WeatherUpdate.IDLE, engine.state.value.weatherUpdate)
            assertFalse(V1Contract.SET_WEATHER_LOCATION in peer.opcodes())
            engine.disconnect()
            runCurrent()
            engine.setWeatherSharing(identity.address, false)
            peer.bonded = false
            engine.connectSelected()
            runCurrent()
            engine.beginBondReplacement()
            assertEquals(WeatherSharing.CLEAR_PENDING, weather.sharing(identity.address))
        }
    }

    @Test
    fun freshBondRequiresConsentAndDoesNotInheritSharing() = runTest(dispatcher) {
        val weather = TestWeather()
        val peer = FakeV1Transport { readyResponse(it) }
        val address = peer.candidates.single().address
        peer.candidates = listOf(peer.candidates.single().copy(bonded = true))
        weather.save(address, WeatherSharing.ON)
        peer.connectGate = CompletableDeferred()
        val engine = newEngine(V1DeviceLinkClient(peer), weather = weather)
        engine.openSession(DeviceLinkHostState())
        peer.emit(V1TransportEvent.PairingRequired(peer.requireConnection()))
        runCurrent()
        peer.connectGate?.complete(Unit)
        runCurrent()
        assertTrue(engine.state.value.connected)
        assertEquals(WeatherSharing.ASK, engine.state.value.weatherSharing)
        assertEquals(listOf(1, 8, 2), peer.opcodes())
    }

    @Test
    fun queuedLocationCannotOutlivePermissionOrInterfereWithActiveOperation() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val weather = TestWeather().apply {
            lookup = { gate.await(); WeatherCoordinates.fromDegrees(0.0, 0.0) }
        }
        val peer = FakeV1Transport { request ->
            if (request[0].toInt() == V1Contract.GET_OPERATION) {
                v1EchoResponse(request, v1Hex("8808000700000003010000"))
            } else readyResponse(request)
        }
        val engine = newEngine(V1DeviceLinkClient(peer), weather = weather)
        engine.openSession(DeviceLinkHostState())
        engine.setWeatherSharing(peer.requireConnection().address, true)
        runCurrent()
        weather.permissionGranted = false
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf(1, 8, 2, 11), peer.opcodes())
        assertEquals(7L, engine.state.value.pendingOperationId)
        assertEquals(WeatherSharing.OFF, engine.state.value.weatherSharing)
    }

    private fun FakeV1Transport.opcodes() = requests.map { it[0].toInt() }

    private fun readyResponse(request: ByteArray): ByteArray = when (request[0].toInt() and 0xff) {
        V1Contract.GET_INFO -> v1EchoResponse(request, v1Hex("810100010102030401f201"))
        V1Contract.GET_OPERATION -> v1EchoResponse(request, v1Hex("880b04"))
        V1Contract.GET_STATUS -> v1EchoResponse(request, v1Hex("820200020000"))
        V1Contract.ACK_OPERATION -> v1EchoResponse(request, v1Hex("890900"))
        V1Contract.SET_WEATHER_LOCATION -> v1EchoResponse(request, v1Hex("8a0100"))
        V1Contract.CLEAR_WEATHER_LOCATION -> v1EchoResponse(request, v1Hex("8b0100"))
        else -> error("unexpected opcode ${request[0].toInt() and 0xff}")
    }

    @Test
    fun disconnectEmitsRecoveringStateWithoutKeepConnectedFailureFrame() = runTest(dispatcher) {
        var failSync = false
        val peer = FakeV1Transport { request ->
            if (failSync && request.first().toInt() == V1Contract.GET_STATUS) throw V1BleException("sync failed")
            readyResponse(request)
        }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.onAppForegrounded(DeviceLinkHostState())
        engine.startDeviceScan()
        runCurrent()
        engine.connect(engine.state.value.devices.single().address)
        runCurrent()
        assertTrue(engine.state.value.connected)
        engine.setKeepConnected(true)
        failSync = true
        val seen = mutableListOf<DeviceLinkSessionState>()
        val collector = launch(Dispatchers.Unconfined) { engine.state.collect { seen += it } }
        peer.emit(V1TransportEvent.Disconnected(peer.requireConnection(), V1DisconnectReason.LINK_LOSS))
        runCurrent()
        collector.cancel()
        assertTrue(seen.any { it.reconnecting && it.keepConnected })
        assertTrue(seen.any { it.recoveryError == "sync failed" })
        assertFalse(
            seen.any { it.keepConnected && !it.reconnecting && it.connectionPhase == DeviceConnectionPhase.FAILED },
        )
        failSync = false
        advanceTimeBy(1_000)
        runCurrent()
        assertTrue(engine.state.value.connected)
    }

    @Test
    fun recoveryErrorTracksFailureAndClearsAfterKeepAliveRecovers() = runTest(dispatcher) {
        var failSync = false
        val peer = FakeV1Transport { request ->
            if (failSync && request.first().toInt() == V1Contract.GET_INFO) throw V1BleException("sync failed")
            readyResponse(request)
        }
        val engine = newEngine(V1DeviceLinkClient(peer))
        engine.openSession(DeviceLinkHostState())
        engine.setKeepConnected(true)
        failSync = true
        peer.emit(V1TransportEvent.Disconnected(peer.requireConnection(), V1DisconnectReason.LINK_LOSS))
        runCurrent()
        assertTrue(engine.state.value.reconnecting)
        assertEquals("sync failed", engine.state.value.recoveryError)
        assertNull(engine.state.value.error)
        failSync = false
        advanceTimeBy(1_000)
        runCurrent()
        assertTrue(engine.state.value.connected)
        assertTrue(engine.state.value.keepConnected)
        assertFalse(engine.state.value.reconnecting)
        assertNull(engine.state.value.recoveryError)
        assertNull(engine.state.value.error)
    }

    @Test
    fun cancelledAttemptCleanupDoesNotReleaseNextWorkBusyState() = runTest(dispatcher) {
        val cleanupGate = CompletableDeferred<Unit>()
        val requestGate = CompletableDeferred<Unit>()
        var holdRequests = false
        val peer = FakeV1Transport {
            if (holdRequests) requestGate.await()
            readyResponse(it)
        }
        val transport = object : V1Transport by peer {
            override suspend fun disconnect() {
                withContext(NonCancellable) { cleanupGate.await() }
                peer.disconnect()
            }
        }
        val engine = newEngine(V1DeviceLinkClient(transport))
        engine.openSession(DeviceLinkHostState())
        val address = engine.state.value.devices.single().address
        assertTrue(engine.state.value.connected)
        engine.setKeepConnected(true)

        holdRequests = true
        peer.emit(V1TransportEvent.Disconnected(peer.requireConnection(), V1DisconnectReason.LINK_LOSS))
        runCurrent()
        assertEquals(2, peer.connectCount)
        assertTrue(engine.state.value.busy)

        engine.disconnect()
        runCurrent()
        assertFalse(engine.state.value.connected)
        engine.connect(address)
        runCurrent()
        assertTrue(engine.state.value.busy)

        cleanupGate.complete(Unit)
        runCurrent()
        assertTrue(engine.state.value.busy)

        holdRequests = false
        requestGate.complete(Unit)
        runCurrent()
        assertTrue(engine.state.value.connected)
        assertTrue(engine.state.value.keepConnected)
    }

    private class TestWeather : WeatherLocationAccess {
        val choices = mutableMapOf<String, WeatherSharing>()
        override var permissionGranted = true
        var lookup: suspend () -> WeatherCoordinates? = { WeatherCoordinates.fromDegrees(31.23, -121.47) }
        override fun sharing(address: String) = choices[address] ?: WeatherSharing.ASK
        override fun save(address: String, sharing: WeatherSharing) { choices[address] = sharing }
        override fun revokeAll() {
            choices.replaceAll { _, choice -> if (choice == WeatherSharing.ON) WeatherSharing.CLEAR_PENDING else choice }
        }
        override suspend fun current() = lookup()
    }

    private class TestPreferredDeviceStore(
        override var device: PreferredDevice? = null,
    ) : PreferredDeviceStore {
        private val retained = mutableSetOf<String>()
        override fun keepConnected(peer: String) = peer in retained
        override fun setKeepConnected(peer: String, enabled: Boolean) {
            if (enabled) retained.add(peer) else retained.remove(peer)
        }
    }

    private fun FakeV1Transport.requireConnection(): V1ConnectionIdentity =
        currentConnection ?: error("missing test connection")
}
