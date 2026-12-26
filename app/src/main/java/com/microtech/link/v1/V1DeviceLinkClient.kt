package com.microtech.link.v1

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
    val streamEndpoint get() = transport.streamEndpoint
    val pairingInProgress: Boolean get() = transport.pairingInProgress
    val pairingRevision: Long get() = transport.pairingRevision

    suspend fun discoverDevices(): List<V1DeviceCandidate> = transport.discoverDevices()

    suspend fun connect(address: String, requireBond: Boolean = false): V1ConnectionIdentity = mutex.withLock {
        if (connected.get() && !selectedAddress.equals(address, ignoreCase = true)) {
            try {
                transport.disconnect()
            } finally {
                connected.set(false)
                activeConnection = null
            }
        }
        if (!connected.get()) {
            activeConnection = transport.connect(address, requireBond)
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

    suspend fun setWeatherLocation(latitudeE2: Int, longitudeE2: Int, beforeWrite: () -> Unit = {}) {
        request(V1Contract.SET_WEATHER_LOCATION, V1Status.OK, beforeWrite) { sequence ->
            V1Codec.encodeSetWeatherLocationRequest(sequence, latitudeE2, longitudeE2)
        }
    }

    suspend fun clearWeatherLocation(beforeWrite: () -> Unit = {}) {
        request(V1Contract.CLEAR_WEATHER_LOCATION, V1Status.OK, beforeWrite, V1Codec::encodeClearWeatherLocationRequest)
    }

    suspend fun scan(beforeWrite: () -> Unit = {}): Long =
        request(V1Contract.SCAN, V1Status.ACCEPTED, beforeWrite) { sequence ->
            V1Codec.encodeScanRequest(sequence)
        }.let(V1Codec::decodeOperationId)

    suspend fun setCredentials(
        ssid: ByteArray,
        password: ByteArray,
        security: WifiSecurity,
        beforeWrite: () -> Unit = {},
    ): Long = request(V1Contract.SET_CREDENTIALS, V1Status.ACCEPTED, beforeWrite) { sequence ->
        V1Codec.encodeSetCredentialsRequest(sequence, ssid, password, security)
    }.let(V1Codec::decodeOperationId)

    suspend fun connectWifi(beforeWrite: () -> Unit = {}): Long =
        request(V1Contract.CONNECT, V1Status.ACCEPTED, beforeWrite) { sequence ->
            V1Codec.encodeConnectRequest(sequence)
        }.let(V1Codec::decodeOperationId)

    suspend fun disconnectWifi(beforeWrite: () -> Unit = {}): Long =
        request(V1Contract.DISCONNECT, V1Status.ACCEPTED, beforeWrite) { sequence ->
            V1Codec.encodeDisconnectRequest(sequence)
        }.let(V1Codec::decodeOperationId)

    suspend fun forget(beforeWrite: () -> Unit = {}): Long =
        request(V1Contract.FORGET, V1Status.ACCEPTED, beforeWrite) { sequence ->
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
    suspend fun ackOperation(operationId: Long, beforeWrite: () -> Unit = {}): Boolean {
        val packet = exchange(V1Contract.ACK_OPERATION, beforeWrite) { sequence ->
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
     * The caller can save the record before GET_STATUS and owns any later ACK.
     */
    suspend fun syncAfterConnect(onOperation: (V1OperationRecord?) -> Unit = {}): V1SyncResult {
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
                        operation = getOperation().also(onOperation),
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
        beforeWrite: () -> Unit = {},
        encoder: (Int) -> ByteArray,
    ): V1Packet {
        val packet = exchange(opcode, beforeWrite, encoder)
        if (packet.status != expectedStatus) {
            throw V1RemoteException(packet.status, opcode)
        }
        return packet
    }

    private suspend fun exchange(
        opcode: Int,
        beforeWrite: () -> Unit = {},
        encoder: (Int) -> ByteArray,
    ): V1Packet = mutex.withLock {
        if (!connected.get()) throw V1BleException("请先连接设备")
        val requestId = nextRequestId
        nextRequestId = if (nextRequestId == 255) 1 else nextRequestId + 1
        val request = encoder(requestId)
        try {
            requireV1Mtu(transport.attMtu, opcode)
            val rawResponse = transport.exchange(request, beforeWrite)
            V1Codec.decodeResponse(rawResponse, expectedOpcode = opcode, expectedRequestId = requestId)
        } catch (skipped: V1WriteSkipped) {
            throw skipped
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
            // The failed link is already unusable; the caller must reconnect.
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
