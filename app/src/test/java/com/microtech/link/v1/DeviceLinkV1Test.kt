package com.microtech.link.v1

import com.microtech.DeviceLinkClientFactory
import com.microtech.link.ble.TransportEventHub
import com.microtech.link.ble.V1GattProfileSnapshot
import com.microtech.link.ble.V1IndicationSetup
import com.microtech.link.ble.V1PairingCycle
import com.microtech.link.ble.V1OwnedWriteValue
import com.microtech.link.ble.advertisesCompleteV1Service
import com.microtech.link.ble.awaitCommandResult
import com.microtech.link.ble.awaitWithPairing
import com.microtech.link.ble.canReuseV1Connection
import com.microtech.link.ble.completeWaiterForClose
import com.microtech.link.ble.bondTransition
import com.microtech.link.ble.remainingPairingTimeout
import com.microtech.link.ble.requiresAuthentication
import com.microtech.link.ble.validateV1GattProfile
import com.microtech.session.V1PairingPhase
import com.microtech.session.V1PairingStateMachine
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@kotlinx.coroutines.ExperimentalCoroutinesApi
class DeviceLinkV1Test {
    private val connection = V1ConnectionIdentity("00:11:22:33:44:55", 1L)
    private data class GoldenMessage(
        val id: String,
        val kind: String,
        val requestId: Int?,
        val hex: String,
        val expectedError: String?,
    )

    @Test
    fun validGattProfileDoesNotRequireRemotePermissionBits() {
        val profile = validGattProfile()

        assertNull(validateV1GattProfile(profile))
    }

    @Test
    fun authenticationIsReportedOncePerPairingCycleOnTheSameLink() {
        val pairing = V1PairingCycle()
        assertTrue(pairing.authenticate())
        assertTrue(!pairing.authenticate())
        repeat(2) {
            assertTrue(pairing.begin())
            assertTrue(!pairing.begin())
            assertTrue(pairing.active)
            assertTrue(pairing.authenticate())
            assertTrue(!pairing.active)
            assertTrue(!pairing.authenticate())
        }
    }

    @Test
    fun confirmedRemovalDoesNotDependOnSubscriptionOrConnectionReadiness() {
        val existing = V1PairingCycle(initiallyBonded = true)
        assertTrue(existing.bondRemoved(android.bluetooth.BluetoothDevice.BOND_NONE))
        assertTrue(!existing.bondRemoved(null))
        assertTrue(!existing.bondRemoved(android.bluetooth.BluetoothDevice.BOND_BONDED))
        assertTrue(!existing.bondRemoved(android.bluetooth.BluetoothDevice.BOND_BONDING))
        val fresh = V1PairingCycle()
        assertTrue(!fresh.bondRemoved(android.bluetooth.BluetoothDevice.BOND_NONE))
        fresh.observeBond()
        assertTrue(fresh.bondRemoved(android.bluetooth.BluetoothDevice.BOND_NONE))
    }

    @Test
    fun indicationsWaitForProfileAndMtuInEitherOrderAndStartOnce() {
        for (mtuFirst in listOf(true, false)) {
            val setup = V1IndicationSetup()
            if (mtuFirst) setup.onMtuChanged(517) else setup.onProfileReady()
            assertTrue(!setup.beginSubscription())
            if (mtuFirst) setup.onProfileReady() else setup.onMtuChanged(498)
            assertTrue(setup.beginSubscription())
            setup.onMtuChanged(517)
            assertTrue(!setup.beginSubscription())
            assertTrue(!setup.beginSubscription(settled = true))
        }
    }

    @Test
    fun smallMtuOnlyAllowsSubscriptionAfterSettlingWithAReadyProfile() {
        val setup = V1IndicationSetup()
        setup.onMtuChanged(247)
        assertTrue(!setup.beginSubscription(settled = true))
        setup.onProfileReady()
        setup.onMtuChanged(497)
        assertTrue(!setup.beginSubscription())
        assertTrue(setup.beginSubscription(settled = true))
        assertEquals(497, setup.mtu)
        assertTrue(!setup.beginSubscription(settled = true))
    }

    @Test
    fun onlyTheFirstUnbondedConnectionCanStartBonding() {
        val fresh = V1PairingCycle()
        assertTrue(!fresh.claimBondStart(android.bluetooth.BluetoothDevice.BOND_BONDING))
        assertTrue(fresh.claimBondStart(android.bluetooth.BluetoothDevice.BOND_NONE))
        assertTrue(!fresh.claimBondStart(android.bluetooth.BluetoothDevice.BOND_NONE))
        val existing = V1PairingCycle(initiallyBonded = true)
        assertTrue(!existing.claimBondStart(android.bluetooth.BluetoothDevice.BOND_NONE))
    }

    @Test
    fun delayedBroadcastCannotHideRePairingOrConfirmedRemoval() {
        val bonding = android.bluetooth.BluetoothDevice.BOND_BONDING
        val bonded = android.bluetooth.BluetoothDevice.BOND_BONDED
        val removed = android.bluetooth.BluetoothDevice.BOND_NONE
        assertEquals(bonding, bondTransition(bonding, bonded))
        assertEquals(bonding, bondTransition(bonded, bonding))
        assertEquals(removed, bondTransition(removed, bonded))
        assertEquals(removed, bondTransition(bonded, removed))
        assertEquals(bonded, bondTransition(bonded, bonded))
    }

    @Test
    fun pairingBlocksLocationAndWifiWritesUntilNewConfirmationButAllowsRecovery() {
        val cycle = V1PairingCycle(initiallyBonded = true)
        cycle.authenticate()
        val previous = cycle.revision
        val writes = listOf(V1Contract.SET_WEATHER_LOCATION, V1Contract.SET_CREDENTIALS, V1Contract.DISCONNECT,
            V1Contract.CONNECT, V1Contract.FORGET, V1Contract.SCAN)
        assertTrue(writes.all { cycle.permits(it, previous) })
        cycle.begin()
        assertTrue(writes.none { cycle.permits(it, cycle.revision) })
        assertTrue(cycle.permits(V1Contract.GET_OPERATION, previous))
        assertTrue(cycle.permits(V1Contract.ACK_OPERATION, previous))
        cycle.authenticate()
        assertTrue(writes.none { cycle.permits(it, previous) })
        assertTrue(writes.all { cycle.permits(it, cycle.revision) })
    }

    @Test
    fun onlyAuthenticationAndEncryptionRejectionsRequireBondRecovery() {
        assertTrue(V1AttException(V1Contract.ATT_INSUFFICIENT_AUTHENTICATION).requiresAuthentication)
        assertTrue(V1AttException(V1Contract.ATT_INSUFFICIENT_ENCRYPTION).requiresAuthentication)
        assertTrue(!V1AttException(V1Contract.ATT_CCCD_NOT_ENABLED).requiresAuthentication)
        assertTrue(!V1AttException(V1Contract.ATT_TX_INDICATION_PENDING).requiresAuthentication)
    }

    @Test
    fun invalidGattProfileIsRejectedWithSpecificReason() {
        val cases = listOf(
            validGattProfile().copy(targetServiceCount = 0),
            validGattProfile().copy(serviceUuid = UUID.randomUUID()),
            validGattProfile().copy(characteristicUuids = listOf(UUID.randomUUID())),
            validGattProfile().copy(commandProperties = 0),
            validGattProfile().copy(eventProperties = 0),
            validGattProfile().copy(cccdUuid = UUID.randomUUID()),
        )

        cases.forEach { profile ->
            val error = validateV1GattProfile(profile)
            assertTrue("expected profile to be rejected", !error.isNullOrBlank())
        }
    }

    private fun validGattProfile() = V1GattProfileSnapshot(
        targetServiceCount = 1,
        serviceUuid = UUID.fromString(V1Contract.SERVICE_UUID),
        characteristicUuids = listOf(
            UUID.fromString(V1Contract.COMMAND_RX_UUID),
            UUID.fromString(V1Contract.SERVER_TX_UUID),
        ),
        commandUuid = UUID.fromString(V1Contract.COMMAND_RX_UUID),
        commandProperties = android.bluetooth.BluetoothGattCharacteristic.PROPERTY_WRITE,
        eventUuid = UUID.fromString(V1Contract.SERVER_TX_UUID),
        eventProperties = android.bluetooth.BluetoothGattCharacteristic.PROPERTY_INDICATE,
        cccdUuid = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"),
    )

    @Test
    fun transportEventHubBroadcastsReliableEventsToAllCollectors() = runTest {
        val hub = TransportEventHub()
        val first = async { hub.events.take(40).toList() }
        val second = async { hub.events.take(40).toList() }
        runCurrent()
        repeat(40) { hub.emit(V1TransportEvent.Authenticated(connection)) }
        runCurrent()
        assertEquals(40, first.await().size)
        assertEquals(40, second.await().size)
        hub.close()
    }

    @Test
    fun transportEventHubRetainsMoreThan128TerminalEventsAcrossDisconnect() = runTest {
        val hub = TransportEventHub()
        repeat(130) { hub.emit(V1TransportEvent.Authenticated(connection)) }
        hub.emit(V1TransportEvent.Disconnected(connection, V1DisconnectReason.LINK_LOSS))

        val received = async { hub.events.take(131).toList() }
        runCurrent()

        assertEquals(130, received.await().count { it == V1TransportEvent.Authenticated(connection) })
        hub.close()
    }

    @Test
    fun disconnectedDropsOnlyPendingWifiStatus() = runTest {
        val hub = TransportEventHub()
        hub.emit(
            V1TransportEvent.PacketReceived(
                connection,
                V1Packet(0xf0, V1Contract.WIFI_STATUS, V1Status.OK, ByteArray(0), event = true),
            ),
        )
        hub.emit(V1TransportEvent.Authenticated(connection))
        hub.emit(V1TransportEvent.Disconnected(connection, V1DisconnectReason.LINK_LOSS))

        val received = async { hub.events.take(2).toList() }
        runCurrent()

        assertEquals(
            listOf(
                V1TransportEvent.Authenticated(connection),
                V1TransportEvent.Disconnected(connection, V1DisconnectReason.LINK_LOSS),
            ),
            received.await(),
        )
        hub.close()
    }

    @Test
    fun slowCollectorReceivesOnlyCurrentAndLatestPendingWifiStatus() = runTest {
        val hub = TransportEventHub()
        val received = mutableListOf<V1TransportEvent>()
        val firstWifi = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val collector = launch {
            hub.events.take(3).collect { event ->
                received += event
                if (received.size == 1) {
                    firstWifi.complete(Unit)
                    release.await()
                }
            }
        }
        runCurrent()
        fun wifi(sequence: Int) = V1TransportEvent.PacketReceived(
            connection,
            V1Packet(
                0xf0,
                V1Contract.WIFI_STATUS,
                V1Status.OK,
                byteArrayOf(sequence.toByte()),
                event = true,
            ),
        )
        hub.emit(wifi(0))
        firstWifi.await()
        repeat(130) { hub.emit(wifi(it + 1)) }
        hub.emit(V1TransportEvent.Authenticated(connection))
        release.complete(Unit)
        collector.join()

        assertArrayEquals(byteArrayOf(0), (received[0] as V1TransportEvent.PacketReceived).packet.payload)
        assertArrayEquals(
            byteArrayOf(130.toByte()),
            (received[1] as V1TransportEvent.PacketReceived).packet.payload,
        )
        assertEquals(V1TransportEvent.Authenticated(connection), received[2])
        hub.close()
    }

    @Test
    fun eventQueueOverflowIsReportedWithoutSilentDrop() = runTest {
        var overflows = 0
        lateinit var hub: TransportEventHub
        hub = TransportEventHub { rejected ->
            overflows += 1
            hub.emit(
                V1TransportEvent.Disconnected(
                    rejected.connection,
                    V1DisconnectReason.EVENT_OVERFLOW,
                ),
            )
        }
        val first = async { hub.events.take(257).toList() }
        val second = async { hub.events.take(257).toList() }
        runCurrent()

        repeat(257) { hub.emit(V1TransportEvent.Authenticated(connection)) }

        assertEquals(1, overflows)
        runCurrent()
        assertEquals(
            V1TransportEvent.Disconnected(connection, V1DisconnectReason.EVENT_OVERFLOW),
            first.await().last(),
        )
        assertEquals(
            V1TransportEvent.Disconnected(connection, V1DisconnectReason.EVENT_OVERFLOW),
            second.await().last(),
        )

        val nextConnection = connection.copy(generation = 2L)
        val afterRecovery = async { hub.events.first() }
        runCurrent()
        hub.emit(V1TransportEvent.Connected(nextConnection))
        assertEquals(V1TransportEvent.Connected(nextConnection), afterRecovery.await())
        hub.close()
    }

    @Test
    fun closeDrainsQueuedEventsBeforeCollectorCompletes() = runTest {
        val hub = TransportEventHub()
        val received = mutableListOf<V1TransportEvent>()
        val collector = launch { hub.events.toList(received) }
        runCurrent()

        repeat(3) { hub.emit(V1TransportEvent.Authenticated(connection)) }
        hub.close()
        collector.join()

        assertEquals(3, received.size)
    }

    @Test
    fun closePreservesEventsQueuedBeforeFirstCollector() = runTest {
        val hub = TransportEventHub()
        repeat(3) { hub.emit(V1TransportEvent.Authenticated(connection)) }

        hub.close()

        assertEquals(
            3,
            hub.events.take(3).toList().count { it == V1TransportEvent.Authenticated(connection) },
        )
    }

    @Test
    fun disconnectedEventAtQueueLimitIsReplacedByEmergencyDisconnect() = runTest {
        lateinit var hub: TransportEventHub
        hub = TransportEventHub { rejected ->
            hub.emit(
                V1TransportEvent.Disconnected(
                    rejected.connection,
                    V1DisconnectReason.EVENT_OVERFLOW,
                ),
            )
        }
        val received = async { hub.events.take(257).toList() }
        runCurrent()

        repeat(256) { hub.emit(V1TransportEvent.Authenticated(connection)) }
        hub.emit(V1TransportEvent.Disconnected(connection, V1DisconnectReason.LINK_LOSS))
        runCurrent()

        assertEquals(
            V1TransportEvent.Disconnected(connection, V1DisconnectReason.EVENT_OVERFLOW),
            received.await().last(),
        )
        hub.close()
    }

    @Test
    fun pairingSignalSwitchesAwayFromInitialConnectionDeadline() = runTest {
        val ready = CompletableDeferred<Unit>()
        var deadline: Long? = null
        val waiting = async {
            awaitWithPairing(20_000L, { deadline?.minus(testScheduler.currentTime) }) { ready.await() }
        }

        advanceTimeBy(19_000L)
        deadline = testScheduler.currentTime + 120_000L
        advanceTimeBy(25_000L)
        assertTrue(waiting.isActive)
        ready.complete(Unit)
        waiting.await()
    }

    @Test
    fun pairingDeadlineUsesRemainingTimeInsteadOfConnectionTimeout() {
        val deadline = 120_000L

        assertEquals(100_000L, remainingPairingTimeout(20_000L, deadline))
        assertEquals(0L, remainingPairingTimeout(120_001L, deadline))
    }

    @Test
    fun pairingDuringWriteOrResponseUsesTheRemainingPairingBudget() = runTest {
        for (waitingForWrite in listOf(true, false)) {
            val write = CompletableDeferred<Unit>()
            val response = CompletableDeferred<ByteArray>()
            var deadline: Long? = null
            val result = async {
                awaitCommandResult(write, response, 12_000) {
                    deadline?.let { it - testScheduler.currentTime }
                }
            }
            if (!waitingForWrite) write.complete(Unit)
            advanceTimeBy(1_000)
            deadline = testScheduler.currentTime + 120_000
            advanceTimeBy(20_000)
            assertTrue(result.isActive)
            write.complete(Unit)
            response.complete(byteArrayOf(1))
            assertArrayEquals(byteArrayOf(1), result.await())
        }
    }

    @Test
    fun subscriptionRetryAndCommandShareTheOriginalPairingDeadline() = runTest {
        val deadline = testScheduler.currentTime + 120_000L
        val remaining = { deadline - testScheduler.currentTime }
        advanceTimeBy(117_000)
        val descriptor = CompletableDeferred<Unit>()
        val wait = async {
            awaitWithPairing(20_000, remaining) { descriptor.await() }
            runCatching { awaitCommandResult(CompletableDeferred(), CompletableDeferred(), 12_000, remaining) }
        }
        advanceTimeBy(2_000)
        descriptor.complete(Unit)
        advanceTimeBy(999)
        assertTrue(wait.isActive)
        advanceTimeBy(1)
        runCurrent()
        assertTrue(wait.isCompleted)
        assertTrue(wait.await().exceptionOrNull() is TimeoutCancellationException)
    }

    @Test
    fun normalCommandAndPairingTimeoutAtTheirOwnDeadlines() = runTest {
        for (limit in listOf(12_000L, 120_000L)) {
            val start = testScheduler.currentTime
            val result = async {
                runCatching {
                    awaitCommandResult(CompletableDeferred(), CompletableDeferred(), 12_000) {
                        if (limit == 12_000L) null else start + limit - testScheduler.currentTime
                    }
                }.exceptionOrNull()
            }
            advanceTimeBy(limit - 1)
            assertTrue(result.isActive)
            advanceTimeBy(1)
            runCurrent()
            assertTrue(result.isCompleted)
            assertTrue(result.await() is TimeoutCancellationException)
        }
    }

    @Test
    fun ownedGattWriteBufferIsClearedWithoutMutatingSource() {
        val source = "password".encodeToByteArray()
        val owned = V1OwnedWriteValue(source)

        owned.clear()

        assertTrue(owned.bytes.all { it == 0.toByte() })
        assertEquals("password", source.decodeToString())
        source.fill(0)
    }

    @Test
    fun abnormalTransportCloseDoesNotMasqueradeAsCoroutineCancellation() = runTest {
        val waiter = CompletableDeferred<Unit>()
        completeWaiterForClose(waiter, V1BleException("link lost"))

        val failure = try {
            waiter.await()
            error("expected waiter failure")
        } catch (error: Throwable) {
            error
        }

        assertTrue(failure is V1BleException)
        assertTrue(failure !is CancellationException)
    }

    @Test
    fun clientFactoryCreatesIndependentClients() {
        val factory = DeviceLinkClientFactory { V1DeviceLinkClient(FakeV1Transport { ByteArray(0) }) }
        val first = factory.create()
        val second = factory.create()

        assertNotSame(first, second)
        first.close()
        second.close()
    }

    @Test
    fun disconnectedCommandsNeverDiscoverOrConnectImplicitly() = runTest {
        val peer = FakeV1Transport { error("Unexpected exchange") }
        val client = V1DeviceLinkClient(peer)
        assertThrows(V1BleException::class.java) { kotlinx.coroutines.runBlocking { client.getStatus() } }
        assertEquals(0, peer.connectCount)
        client.close()
    }

    @Test
    fun mtuFailureRetiresConnectionBeforeNextCommand() = runTest {
        val peer = FakeV1Transport(attMtu = 497) { request ->
            response(request, V1Status.OK, getStatusPayload())
        }
        val client = V1DeviceLinkClient(peer)
        client.connect(peer.candidates.single().address)

        assertThrows(V1CodecException::class.java) { kotlinx.coroutines.runBlocking { client.getStatus() } }
        assertEquals(1, peer.disconnectCount)

        peer.attMtu = V1Contract.REQUIRED_ATT_MTU
        client.connect(peer.candidates.single().address)
        client.getStatus()
        assertEquals(2, peer.connectCount)
        client.close()
    }

    @Test
    fun syncFailureRetiresConnection() = runTest {
        val peer = FakeV1Transport { request ->
            if ((request[0].toInt() and 0xff) == V1Contract.GET_STATUS) {
                throw V1BleException("status unavailable")
            }
            if ((request[0].toInt() and 0xff) == V1Contract.GET_OPERATION) {
                return@FakeV1Transport response(request, V1Status.NOT_FOUND)
            }
            response(request, V1Status.OK, when (request[0].toInt() and 0xff) {
                V1Contract.GET_INFO -> hex("010102030401f201")
                else -> ByteArray(0)
            })
        }
        val client = V1DeviceLinkClient(peer)
        client.connect(peer.candidates.single().address)

        val failure = try {
            client.syncAfterConnect()
            null
        } catch (error: Throwable) {
            error
        }
        assertTrue(failure is V1BleException)
        assertTrue(peer.disconnectCount >= 1)
        client.close()
    }

    @Test
    fun selectingDifferentAddressDisconnectsBeforeSwitching() = runTest {
        val peer = FakeV1Transport { ByteArray(0) }
        val client = V1DeviceLinkClient(peer)

        client.connect("00:00:00:00:00:01")
        client.connect("00:00:00:00:00:02")

        assertEquals(1, peer.disconnectCount)
        assertEquals(
            listOf("00:00:00:00:00:01", "00:00:00:00:00:02"),
            peer.connectedAddresses,
        )
        client.close()
    }

    @Test
    fun transportConnectionCanOnlyBeReusedForRequestedAddress() {
        val current = V1ConnectionIdentity("00:00:00:00:00:01", 4L)

        assertTrue(canReuseV1Connection(current, "00:00:00:00:00:01", hasGatt = true, ready = true))
        assertTrue(!canReuseV1Connection(current, "00:00:00:00:00:02", hasGatt = true, ready = true))
        assertTrue(!canReuseV1Connection(current, current.address, hasGatt = false, ready = true))
        assertTrue(!canReuseV1Connection(current, current.address, hasGatt = true, ready = false))
    }

    @Test
    fun advertisingRequiresComplete128BitUuidList() {
        val complete = byteArrayOf(17, 0x07) +
            "316a7b2f4c9c049c444ff665108c2a8f".chunked(2)
                .map { it.toInt(16).toByte() }
                .toByteArray()
        val incomplete = complete.copyOf().also { it[1] = 0x06 }
        val truncated = complete.copyOf(complete.size - 1)

        assertTrue(advertisesCompleteV1Service(complete))
        assertTrue(!advertisesCompleteV1Service(incomplete))
        assertTrue(!advertisesCompleteV1Service(truncated))
    }

    @Test
    fun requestAndResponseHeaderBoundariesAreEnforced() {
        for (opcode in listOf(-256, -1, 0, 0x70, 0x80, 0xff, 0x100, 0x101)) {
            assertThrows(V1CodecException::class.java) { V1Codec.encodeRequest(opcode, 1) }
        }
        for (requestId in listOf(-1, 0, 256)) {
            assertThrows(V1CodecException::class.java) { V1Codec.encodeRequest(1, requestId) }
        }
        assertArrayEquals(hex("0101"), V1Codec.encodeRequest(1, 1))
        assertArrayEquals(hex("7fff"), V1Codec.encodeRequest(0x7f, 255))
        assertEquals(255, V1Codec.decodeResponse(hex("89ff00")).requestId)
        for (invalid in listOf("890000", "8000080c")) {
            assertThrows(V1CodecException::class.java) { V1Codec.decodeResponse(hex(invalid)) }
        }
    }

    @Test
    fun fixedErrorMustMatchItsOffendingOpcodeAndRequestId() {
        for (opcode in listOf(0, 0x0c, 0x70, 0x7f)) {
            val raw = byteArrayOf(0x80.toByte(), 1, 8, opcode.toByte())
            val packet = V1Codec.decodeResponse(raw, opcode, 1)
            assertEquals(V1Status.UNSUPPORTED, packet.status)
            assertNull(responseCorrelationError(packet, opcode, 1))
            assertTrue(responseCorrelationError(packet, V1Contract.GET_STATUS, 1) != null)
            assertThrows(V1CodecException::class.java) { V1Codec.decodeResponse(raw, V1Contract.GET_STATUS, 1) }
        }
        assertThrows(V1CodecException::class.java) { V1Codec.decodeResponse(hex("f001020000"), 2, 1) }
    }

    @Test
    fun responseCorrelationRejectsOpcodeAndRequestIdMismatch() {
        val valid = V1Codec.decodeResponse(hex("820100020000"))
        assertNull(responseCorrelationError(valid, V1Contract.GET_STATUS, 1))
        assertTrue(responseCorrelationError(valid, V1Contract.GET_INFO, 1)?.contains("opcode") == true)
        assertTrue(responseCorrelationError(valid, V1Contract.GET_STATUS, 2)?.contains("request ID") == true)
    }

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
    fun weatherMessagesUseSignedLittleEndianCoordinatesAndEmptyReplies() {
        val cases = golden()
        assertArrayEquals(hex(cases.getValue("set-weather-location-request").hex),
            V1Codec.encodeSetWeatherLocationRequest(20, 3123, -12147))
        assertArrayEquals(hex(cases.getValue("clear-weather-location-request").hex),
            V1Codec.encodeClearWeatherLocationRequest(21))
        for ((action, opcode) in listOf("set" to 10, "clear" to 11)) {
            assertEquals(V1Status.OK, decode(cases, "$action-weather-location-response", opcode).status)
            assertEquals(V1Status.STORAGE, decode(cases, "$action-weather-location-storage", opcode).status)
            for (suffix in listOf("0000", "01", "02", "0500")) {
                assertThrows(V1CodecException::class.java) {
                    V1Codec.decodeResponse(hex("8${opcode.toString(16)}01$suffix"))
                }
            }
        }
        assertArrayEquals(hex("0a0100000000"), V1Codec.encodeSetWeatherLocationRequest(1, 0, 0))
        assertArrayEquals(hex("0a01d8dc5046"), V1Codec.encodeSetWeatherLocationRequest(1, -9000, 18000))
        assertArrayEquals(hex("0a012823b0b9"), V1Codec.encodeSetWeatherLocationRequest(1, 9000, -18000))
    }

    @Test
    fun responsesDecodeFromPinnedGoldenBytes() {
        val cases = golden()
        val info = V1Codec.decodeInfo(decode(cases, "get-info-response", expectedOpcode = 1))
        assertEquals(V1Info(1, 1, 2, 3, 4, true, 498), info)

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
        assertEquals(0x0c, unknown.offendingOpcode)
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
        client.connect(peer.candidates.single().address)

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
        client.connect(peer.candidates.single().address)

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
    fun unrelatedUnsupportedEnvelopeRetiresConnection() = runTest {
        val peer = FakeV1Transport { request ->
            byteArrayOf(0x80.toByte(), request[1], V1Status.UNSUPPORTED.wireValue.toByte(), 0x0c)
        }
        val client = V1DeviceLinkClient(peer)
        client.connect(peer.candidates.single().address)

        val failure = runCatching { client.getStatus() }.exceptionOrNull()
        assertTrue(failure is V1CodecException)
        assertNull(peer.currentConnection)
        assertEquals(1, peer.disconnectCount)
        client.close()
    }

    @Test
    fun acceptedOperationIdAndEventFlow() = runTest {
        val peer = FakeV1Transport { request ->
            response(request, V1Status.ACCEPTED, u32(1))
        }
        val client = V1DeviceLinkClient(peer)
        client.connect(peer.candidates.single().address)
        val received = async { client.events.first() }

        assertEquals(1L, client.scan())

        val event = V1TransportEvent.PacketReceived(
            peer.currentConnection ?: error("missing test connection"),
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
        client.connect(peer.candidates.single().address)

        val firstFailure = try {
            client.getStatus()
            null
        } catch (error: Throwable) {
            error
        }
        assertTrue(firstFailure is V1CodecException)
        client.connect(peer.candidates.single().address)
        client.getStatus()

        assertEquals(2, peer.connectCount)
        assertEquals(1, peer.requests.last()[1].toInt() and 0xff)
        client.close()
    }

    @Test
    fun syncAfterConnectKeepsTerminalRecordUntilCallerAcks() = runTest {
        val peer = FakeV1Transport { request ->
            when (request[0].toInt() and 0xff) {
                V1Contract.GET_INFO -> echoResponse(request, hex("810100010102030401f201"))
                V1Contract.GET_OPERATION -> echoResponse(request, hex("880a00070000000302000104486f6d6502d6"))
                V1Contract.GET_STATUS -> echoResponse(request, hex("820200050004486f6d65"))
                V1Contract.ACK_OPERATION -> echoResponse(request, hex("890900"))
                else -> error("unexpected opcode ${request[0].toInt()}")
            }
        }
        val client = V1DeviceLinkClient(peer)
        client.connect(peer.candidates.single().address)

        val snapshot = (client.syncAfterConnect() as V1SyncResult.Ready).snapshot
        assertEquals(V1Info(1, 1, 2, 3, 4, true, 498), snapshot.info)
        assertEquals(7L, snapshot.operation?.operationId)
        assertEquals(Operation.SCAN, snapshot.operation?.operation)
        assertEquals("Home", snapshot.operation?.networks?.single()?.ssid?.decodeToString())
        assertEquals(WifiState.CONNECTED, snapshot.wifi.state)
        assertTrue(peer.requests.none { it[0].toInt() == V1Contract.ACK_OPERATION })

        assertTrue(client.ackTerminalIfNeeded(snapshot.operation))
        val ackRequest = peer.requests.single { it[0].toInt() == V1Contract.ACK_OPERATION }
        assertArrayEquals(hex("090407000000"), ackRequest)
        assertEquals(1, peer.connectCount)
        client.close()
    }

    @Test
    fun getOperationReturnsNullOnNotFound() = runTest {
        val peer = FakeV1Transport { request -> echoResponse(request, hex("880b04")) }
        val client = V1DeviceLinkClient(peer)
        client.connect(peer.candidates.single().address)

        assertNull(client.getOperation())
        assertEquals(1, peer.connectCount)
        client.close()
    }

    @Test
    fun syncAfterConnectReturnsActiveRecordWithoutAck() = runTest {
        val peer = FakeV1Transport { request ->
            when (request[0].toInt() and 0xff) {
                V1Contract.GET_INFO -> echoResponse(request, hex("810100010102030401f201"))
                V1Contract.GET_OPERATION -> echoResponse(request, hex("8808000100000003010000"))
                V1Contract.GET_STATUS -> echoResponse(request, hex("820200020000"))
                else -> error("unexpected opcode ${request[0].toInt()}")
            }
        }
        val client = V1DeviceLinkClient(peer)
        client.connect(peer.candidates.single().address)

        val snapshot = (client.syncAfterConnect() as V1SyncResult.Ready).snapshot
        assertEquals(Operation.SCAN, snapshot.operation?.operation)
        assertEquals(OperationPhase.ACTIVE, snapshot.operation?.phase)
        assertEquals(WifiState.IDLE, snapshot.wifi.state)
        assertTrue(peer.requests.none { it[0].toInt() == V1Contract.ACK_OPERATION })
        assertTrue(!client.ackTerminalIfNeeded(snapshot.operation))
        assertTrue(peer.requests.none { it[0].toInt() == V1Contract.ACK_OPERATION })
        client.close()
    }

    @Test
    fun syncWithSmallMtuStopsAfterGetInfo() = runTest {
        val peer = FakeV1Transport(attMtu = 497) { request ->
            when (request[0].toInt() and 0xff) {
                V1Contract.GET_INFO -> echoResponse(request, hex("810100010102030401f201"))
                V1Contract.GET_STATUS -> response(request, V1Status.OK, getStatusPayload())
                else -> error("unexpected opcode ${request[0].toInt() and 0xff}")
            }
        }
        val client = V1DeviceLinkClient(peer)
        client.connect(peer.candidates.single().address)

        val result = client.syncAfterConnect()

        assertTrue(result is V1SyncResult.MtuTooSmall)
        assertEquals(listOf(V1Contract.GET_INFO), peer.requests.map { it[0].toInt() and 0xff })
        assertEquals(1, peer.disconnectCount)

        peer.attMtu = V1Contract.REQUIRED_ATT_MTU
        client.connect(peer.candidates.single().address)
        client.getStatus()
        assertEquals(2, peer.connectCount)
        client.close()
    }

    @Test
    fun cancelledSyncRetiresConnectionBeforeNextCommand() = runTest {
        var blockFirstInfo = true
        val peer = FakeV1Transport { request ->
            when (request[0].toInt() and 0xff) {
                V1Contract.GET_INFO -> {
                    if (blockFirstInfo) {
                        blockFirstInfo = false
                        kotlinx.coroutines.awaitCancellation()
                    }
                    echoResponse(request, hex("810100010102030401f201"))
                }
                else -> error("unexpected opcode ${request[0].toInt() and 0xff}")
            }
        }
        val client = V1DeviceLinkClient(peer)
        client.connect(peer.candidates.single().address)
        val syncing = async { client.syncAfterConnect() }
        runCurrent()

        syncing.cancel()
        syncing.join()

        assertEquals(1, peer.disconnectCount)
        client.connect(peer.candidates.single().address)
        client.getInfo()
        assertEquals(2, peer.connectCount)
        client.close()
    }

    @Test
    fun utf8SsidWithContinuationBytesEncodesAndDecodes() {
        listOf("あ", "가", "А", "€").forEach { text ->
            val raw = text.encodeToByteArray()
            val encoded = V1Codec.encodeSetCredentialsRequest(
                4,
                raw,
                "password".encodeToByteArray(),
                WifiSecurity.PERSONAL,
            )
            assertTrue(encoded.copyOfRange(3, encoded.size).decodeToString().contains(text))

            val event = byteArrayOf(0xf0.toByte(), 0x02, 1, 0, 0, 0, 0, 1, raw.size.toByte()) +
                raw + byteArrayOf(WifiSecurity.PERSONAL.wireValue.toByte(), 0xd6.toByte())
            val decoded = V1Codec.decodeScanComplete(V1Codec.decodeResponse(event))
            assertEquals(text, decoded.networks.single().ssid.decodeToString())
        }
    }

    @Test
    fun unicodeControlSsidIsRejectedAfterUtf8Decode() {
        val error = assertThrows(V1CodecException::class.java) {
            V1Codec.encodeSetCredentialsRequest(
                4,
                byteArrayOf(0xc2.toByte(), 0x80.toByte()),
                "password".encodeToByteArray(),
                WifiSecurity.PERSONAL,
            )
        }
        assertEquals(V1CodecErrorKind.UTF8, error.kind)
    }

    @Test
    fun errorAuthenticationWithoutProfileIsRejected() {
        val error = assertThrows(V1CodecException::class.java) {
            V1Codec.decodeWifiStatus(V1Codec.decodeResponse(hex("f001060100")))
        }
        assertEquals(V1CodecErrorKind.VALUE, error.kind)
    }

    @Test
    fun clientDelegatesAttRetryToTransportAndRetiresFailedLink() = runTest {
        var writes = 0
        val peer = FakeV1Transport {
            writes += 1
            throw V1AttException(V1Contract.ATT_TX_INDICATION_PENDING)
        }
        val client = V1DeviceLinkClient(peer)
        client.connect(peer.candidates.single().address)

        assertThrows(V1AttException::class.java) { kotlinx.coroutines.runBlocking { client.getStatus() } }
        assertEquals(1, writes)
        client.connect(peer.candidates.single().address)
        try {
            client.getStatus()
        } catch (_: V1AttException) {
        }
        assertEquals(2, peer.connectCount)
        client.close()
    }

    @Test
    fun unhandledPairingAttErrorRetiresConnection() = runTest {
        val peer = FakeV1Transport {
            throw V1AttException(V1Contract.ATT_INSUFFICIENT_AUTHENTICATION)
        }
        val client = V1DeviceLinkClient(peer)
        client.connect(peer.candidates.single().address)

        val error = try {
            client.getStatus()
            error("expected pairing ATT error")
        } catch (failure: V1AttException) {
            failure
        }
        assertEquals(V1Contract.ATT_INSUFFICIENT_AUTHENTICATION, error.attStatus)
        client.connect(peer.candidates.single().address)
        try {
            client.getStatus()
        } catch (_: V1AttException) {
        }
        assertEquals(2, peer.connectCount)
        client.close()
    }

    @Test
    fun ackBusyThrows() = runTest {
        val peer = FakeV1Transport { request -> echoResponse(request, hex("890c02")) }
        val client = V1DeviceLinkClient(peer)
        client.connect(peer.candidates.single().address)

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
    fun applicationErrorRequestIdMustMatch() {
        val error = assertThrows(V1CodecException::class.java) {
            V1Codec.decodeResponse(hex("802b080c"), expectedOpcode = 0x0c, expectedRequestId = 2)
        }
        assertEquals(V1CodecErrorKind.MESSAGE, error.kind)
    }

    @Test
    fun disallowedCommandStatusIsRejected() {
        val error = assertThrows(V1CodecException::class.java) {
            V1Codec.decodeResponse(hex("810102"), expectedOpcode = 1, expectedRequestId = 1)
        }
        assertEquals(V1CodecErrorKind.STATUS, error.kind)
    }

    @Test
    fun ackSuccessWithPayloadIsRejected() {
        val error = assertThrows(V1CodecException::class.java) {
            V1Codec.decodeResponse(hex("89090000"), expectedOpcode = 9, expectedRequestId = 9)
        }
        assertEquals(V1CodecErrorKind.LENGTH, error.kind)
    }

    @Test
    fun getInfoRequiredMtuMustBe498() {
        val packet = V1Codec.decodeResponse(hex("8101000101020304011700"), expectedOpcode = 1, expectedRequestId = 1)
        val error = assertThrows(V1CodecException::class.java) {
            V1Codec.decodeInfo(packet)
        }
        assertEquals(V1CodecErrorKind.VALUE, error.kind)
    }

    @Test
    fun getInfoRejectsUnsupportedProtocolMinor() {
        val packet = V1Codec.decodeResponse(
            hex("810100017f02030401f201"),
            expectedOpcode = V1Contract.GET_INFO,
            expectedRequestId = 1,
        )

        val error = assertThrows(V1CodecException::class.java) {
            V1Codec.decodeInfo(packet)
        }

        assertEquals(V1CodecErrorKind.MESSAGE, error.kind)
        assertTrue(error.message?.contains("1.127") == true)
    }

    @Test
    fun pairingStateMachineReachesSuccessAndFailure() {
        val pairing = V1PairingStateMachine()
        pairing.begin()
        pairing.systemPairingStarted()
        assertEquals(V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION, pairing.state.value.phase)
        pairing.authenticated()
        assertEquals(V1PairingPhase.AUTHENTICATED, pairing.state.value.phase)
        pairing.failed(V1PairingFailureReason.SYSTEM_REJECTED, "mismatch")
        assertEquals(V1PairingPhase.FAILED, pairing.state.value.phase)
        assertEquals(V1PairingFailureReason.SYSTEM_REJECTED, pairing.state.value.failureReason)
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
            "weather-invalid-latitude", "weather-invalid-longitude" -> {
                val fields = java.nio.ByteBuffer.wrap(raw).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                V1Codec.encodeSetWeatherLocationRequest(20, fields.getShort(2).toInt(), fields.getShort(4).toInt())
            }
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

internal class FakeV1Transport(
    override var attMtu: Int = V1Contract.REQUIRED_ATT_MTU,
    var candidates: List<V1DeviceCandidate> = listOf(
        V1DeviceCandidate("00:11:22:33:44:55", "Test device", -45, false),
    ),
    private val eventsOverride: Flow<V1TransportEvent>? = null,
    private val handler: suspend (ByteArray) -> ByteArray,
) : V1Transport {
    private val mutableEvents = MutableSharedFlow<V1TransportEvent>(replay = 1)
    override val events: Flow<V1TransportEvent> = eventsOverride ?: mutableEvents
    override var pairingInProgress: Boolean = false
    val requests = mutableListOf<ByteArray>()
    var retryOnce: Int? = null
    var connectCount = 0
    var disconnectCount = 0
    var connectFailuresRemaining = 0
    var disconnectFailure: Throwable? = null
    var connectGate: CompletableDeferred<Unit>? = null
    var emitConnectedBeforeReturn = true
    var closeCount = 0
        private set
    val closed get() = closeCount != 0
    val connectedAddresses = mutableListOf<String>()
    var currentConnection: V1ConnectionIdentity? = null
        private set
    private var generation = 0L

    override suspend fun discoverDevices(): List<V1DeviceCandidate> = candidates

    var bonded = true
    override suspend fun connect(address: String, requireBond: Boolean): V1ConnectionIdentity {
        if (requireBond && !bonded) throw MissingBondException()
        connectCount += 1
        connectedAddresses += address
        if (connectFailuresRemaining > 0) {
            connectFailuresRemaining -= 1
            throw V1BleException("scripted connect failure")
        }
        generation += 1
        val identity = V1ConnectionIdentity(address, generation)
        currentConnection = identity
        if (emitConnectedBeforeReturn) mutableEvents.emit(V1TransportEvent.Connected(identity))
        connectGate?.await()
        if (!emitConnectedBeforeReturn) mutableEvents.emit(V1TransportEvent.Connected(identity))
        return identity
    }

    override suspend fun exchange(request: ByteArray, beforeWrite: () -> Unit): ByteArray {
        beforeWrite()
        requests += request.copyOf()
        if (request.first().toInt() == retryOnce) {
            retryOnce = null
            kotlinx.coroutines.delay(50)
            beforeWrite()
            requests += request.copyOf()
        }
        return handler(request.copyOf())
    }

    override suspend fun disconnect() {
        disconnectCount += 1
        disconnectFailure?.let { throw it }
        currentConnection?.let {
            mutableEvents.emit(V1TransportEvent.Disconnected(it, V1DisconnectReason.REQUESTED))
        }
        currentConnection = null
    }

    override fun close() {
        closeCount++
    }

    suspend fun emit(event: V1TransportEvent) {
        mutableEvents.emit(event)
    }
}

internal fun v1Hex(value: String): ByteArray = value.chunked(2)
    .map { it.toInt(16).toByte() }
    .toByteArray()

internal fun v1EchoResponse(request: ByteArray, envelope: ByteArray): ByteArray =
    byteArrayOf(envelope[0], request[1]) + envelope.copyOfRange(2, envelope.size)
