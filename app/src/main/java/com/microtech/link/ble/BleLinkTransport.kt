package com.microtech.link.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresPermission
import androidx.core.content.ContextCompat
import com.microtech.link.LinkChannel
import com.microtech.link.LinkConnectionPhase
import com.microtech.link.LinkConstants
import com.microtech.link.LinkException
import com.microtech.link.LinkTransport
import com.microtech.link.LinkTransportEvent
import com.microtech.link.LinkTransportInfo
import com.microtech.link.LinkTransportTimeoutKind
import com.microtech.link.discovery.LinkServiceDataParser
import com.microtech.link.framing.LinkFragmenter
import com.microtech.link.framing.LinkReassembler
import com.microtech.link.framing.LinkReassembly
import com.microtech.link.wire.LinkState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.ConcurrentHashMap

@SuppressLint("MissingPermission")
class BleLinkTransport(
    context: Context,
    private val discriminator: Int? = null,
    private val publicDiscovery: Boolean = false,
    private val publicInstanceId: Int? = null,
) : LinkTransport {
    private val appContext = context.applicationContext
    private val bluetoothManager = appContext.getSystemService(BluetoothManager::class.java)
    private val lifecycleMutex = Mutex()
    private val operationMutex = Mutex()
    private val gattOperations = GattOperationCoordinator()
    private val mutableEvents = MutableSharedFlow<LinkTransportEvent>(extraBufferCapacity = 8)
    private val transportScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override val events: Flow<LinkTransportEvent> = mutableEvents

    @Volatile
    private var activeGatt: BluetoothGatt? = null
    @Volatile
    private var activeConnectionGeneration = 0L
    private var attemptId = 0L
    private val rejectedCandidates = ConcurrentHashMap.newKeySet<String>()
    private val reportedConformanceAdvisories = ConcurrentHashMap.newKeySet<String>()
    private var negotiatedMtu = LinkConstants.DEFAULT_ATT_MTU
    @Volatile
    private var matchedPublicInstanceId: Int? = null

    private var linkStateCharacteristic: BluetoothGattCharacteristic? = null
    private var sessionRx: BluetoothGattCharacteristic? = null
    private var sessionTx: BluetoothGattCharacteristic? = null
    private var controlRx: BluetoothGattCharacteristic? = null
    private var controlTx: BluetoothGattCharacteristic? = null

    /** Completes once the current connection has negotiated MTU, discovered
     * services, bound characteristics and enabled the session indication
     * CCCD. `exchange`/`readPublicState` wait on it so they can never observe
     * a half-configured connection. The link_state CCCD is NOT enabled here:
     * its Notify is reserved for authorized sessions and is subscribed via
     * [subscribeLinkState] after authorization completes. */
    private var connectionReady: CompletableDeferred<Unit>? = null

    private var connectOp: PendingConnect? = null
    private var bondOp: PendingBond? = null

    private val sessionReassembler = LinkReassembler(LinkConstants.MAX_SESSION_MESSAGE_BYTES)
    private val controlReassembler = LinkReassembler(LinkConstants.MAX_CONTROL_MESSAGE_BYTES)
    private val exchangeStateLock = Any()
    @Volatile
    private var exchangeDeferred: CompletableDeferred<ByteArray>? = null
    @Volatile
    private var exchangeChannel: LinkChannel? = null
    @Volatile
    private var exchangeToken = 0L
    private var responseStartDeadlineMillis = 0L
    private var idleJob: Job? = null
    private val deadlineUpdates = Channel<Unit>(Channel.CONFLATED)

    override suspend fun connect(): LinkTransportInfo = lifecycleMutex.withLock {
        val ready = CompletableDeferred<Unit>()
        synchronized(exchangeStateLock) {
            connectionReady = ready
        }
        runCatching {
            requireBluetoothPermissions()
            disconnectInternal(emitEvent = false)
            attemptId = NEXT_ATTEMPT_ID.incrementAndGet()
            reportedConformanceAdvisories.clear()
            /* A candidate rejected during a previous recovery round may
             * legitimately re-advertise; rejection is per-attempt only. */
            rejectedCandidates.clear()
            val adapter = bluetoothManager.adapter
                ?: throw LinkException.InvalidWire("Bluetooth is not supported")
            if (!adapter.isEnabled) throw LinkException.InvalidWire("Bluetooth is disabled")
            emitPhase(LinkConnectionPhase.DISCOVERING)
            val device = scanForDevice(adapter)
            emitPhase(LinkConnectionPhase.CONNECTING)
            val connection = connectGatt(device)
            emitPhase(LinkConnectionPhase.NEGOTIATING)
            negotiatedMtu = negotiateMtu(connection)
            discoverService(connection)
            bindCharacteristics(connection.gatt)
            Log.i(LOG_TAG, "attempt=$attemptId gatt_binding_profile=compatible")
            emitPhase(LinkConnectionPhase.PAIRING)
            val hadExistingBond = device.bondState == BluetoothDevice.BOND_BONDED
            if (requiresBondResetBeforeBootstrap(
                    hasQrDiscriminator = discriminator != null,
                    hadExistingBond = hadExistingBond,
                )
            ) {
                throw LinkException.BondReplacementRequired(
                    "existing Android bond must be removed before QR bootstrap",
                )
            }
            ensureBonded(connection, device)
            ensureIndicationCccd(connection, sessionTx ?: error("session TX is unavailable"))
            val publicState = readPublicStateDirect()
            mutableEvents.tryEmit(LinkTransportEvent.Connected)
            LinkTransportInfo(
                publicState.bootId,
                negotiatedMtu,
                matchedPublicInstanceId,
            ).also { info ->
                Log.i(LOG_TAG, "attempt=$attemptId connect_complete mtu=${info.negotiatedMtu}")
            }
        }.onFailure { error ->
            Log.e(
                LOG_TAG,
                "attempt=$attemptId connect_failed " +
                    "reason=${classifyBleFailure(error).name.lowercase()}",
            )
            ready.completeExceptionally(error)
            disconnectInternal(emitEvent = false)
        }.onSuccess {
            ready.complete(Unit)
        }.getOrElse { error -> throw normalizedBluetoothFailure(error) }
    }

    override suspend fun readPublicState(): LinkState = readPublicStateInternal(awaitReady = true)

    override suspend fun subscribeLinkState(): Unit = operationMutex.withLock {
        awaitConnectionReady()
        val connection = activeConnection()
        val characteristic = linkStateCharacteristic
            ?: throw LinkException.InvalidWire("link state endpoint is unavailable")
        ensureIndicationCccd(connection, characteristic)
    }

    private suspend fun readPublicStateDirect(): LinkState = readPublicStateInternal(awaitReady = false)

    private suspend fun readPublicStateInternal(awaitReady: Boolean): LinkState = try {
        operationMutex.withLock {
            if (awaitReady) awaitConnectionReady()
            val connection = activeConnection()
            val characteristic = linkStateCharacteristic
                ?: throw LinkException.InvalidWire("link state endpoint is unavailable")
            val value = read(connection, characteristic)
            try {
                LinkState.parse(value)
            } finally {
                value.fill(0)
            }
        }
    } catch (error: SecurityException) {
        throw normalizedBluetoothFailure(error)
    }

    /** Waits until the current connection finished setup; an exchange or
     * public read issued while `connect()` is still negotiating must not
     * observe a half-configured endpoint. */
    private suspend fun awaitConnectionReady() {
        val ready = synchronized(exchangeStateLock) { connectionReady }
            ?: throw LinkException.InvalidWire("BLE connection is unavailable")
        ready.await()
    }

    override suspend fun exchange(channel: LinkChannel, wire: ByteArray): ByteArray = try {
        operationMutex.withLock {
            awaitConnectionReady()
            val connection = activeConnection()
            val (rxCharacteristic, txCharacteristic) = when (channel) {
                LinkChannel.SESSION -> {
                    val rx = sessionRx
                        ?: throw LinkException.InvalidWire("session RX endpoint is unavailable")
                    val tx = sessionTx
                        ?: throw LinkException.InvalidWire("session TX endpoint is unavailable")
                    rx to tx
                }
                LinkChannel.CONTROL -> try {
                    val endpoints = synchronized(exchangeStateLock) {
                        if (activeConnectionGeneration != connection.generation ||
                            activeGatt !== connection.gatt
                        ) {
                            throw LinkException.InvalidWire("BLE connection is unavailable")
                        }
                        controlRx to controlTx
                    }
                    val rx = endpoints.first
                        ?: throw LinkException.GattProfile("control RX endpoint is unavailable")
                    val tx = endpoints.second
                        ?: throw LinkException.GattProfile("control TX endpoint is unavailable")
                    ensureControlChannelReady(connection, rx, tx)
                    rx to tx
                } catch (error: Throwable) {
                    disconnectInternal(
                        emitEvent = false,
                        expectedGeneration = connection.generation,
                        expectedGatt = connection.gatt,
                    )
                    throw error
                }
            }
            val reassembler = when (channel) {
                LinkChannel.SESSION -> sessionReassembler
                LinkChannel.CONTROL -> controlReassembler
            }
            val deferred = CompletableDeferred<ByteArray>()
            val token = NEXT_EXCHANGE_TOKEN.incrementAndGet()
            while (deadlineUpdates.tryReceive().isSuccess) Unit
            val exchangeGatt = synchronized(exchangeStateLock) {
                exchangeToken = token
                exchangeDeferred = deferred
                exchangeChannel = channel
                responseStartDeadlineMillis = 0L
                connection.gatt
            }
            try {
                sendFragments(connection, rxCharacteristic, wire)
                synchronized(exchangeStateLock) {
                    if (exchangeToken == token &&
                        exchangeDeferred === deferred &&
                        !deferred.isCompleted
                    ) {
                        responseStartDeadlineMillis =
                            SystemClock.elapsedRealtime() + RESPONSE_START_TIMEOUT_MS
                        idleJob?.cancel()
                        idleJob = transportScope.launch { monitorReassemblyIdle(token) }
                    }
                }
                deferred.await()
            } catch (error: Throwable) {
                /* A failed exchange quarantines the GATT generation. Any late
                 * indication from it must be ignored by the next connection. */
                disconnectInternal(
                    emitEvent = false,
                    expectedGeneration = connection.generation,
                    expectedGatt = exchangeGatt,
                )
                throw error
            } finally {
                synchronized(exchangeStateLock) {
                    if (exchangeToken == token && exchangeDeferred === deferred) {
                        exchangeToken = 0L
                        exchangeDeferred = null
                        exchangeChannel = null
                        responseStartDeadlineMillis = 0L
                    }
                }
                idleJob?.cancel()
                /* Preserve the completed-frame tombstone so a late duplicate
                 * of the previous response is answered as a no-op; full reset
                 * happens on disconnect and protocol errors. */
                reassembler.resetPartial()
            }
        }
    } catch (error: SecurityException) {
        throw normalizedBluetoothFailure(error)
    }

    override fun disconnect() {
        disconnectInternal(emitEvent = false)
    }

    override fun rejectCurrentCandidate() {
        activeGatt?.device?.address?.let(rejectedCandidates::add)
        disconnectInternal(emitEvent = false)
    }

    private suspend fun monitorReassemblyIdle(token: Long) {
        while (true) {
            val active = synchronized(exchangeStateLock) {
                if (exchangeToken != token) return
                ExchangeDeadline(
                    deferred = exchangeDeferred ?: return,
                    channel = exchangeChannel ?: return,
                    responseStartDeadlineMillis = responseStartDeadlineMillis,
                )
            }
            val reassembler = when (active.channel) {
                LinkChannel.SESSION -> sessionReassembler
                LinkChannel.CONTROL -> controlReassembler
            }
            val deadline = reassembler.deadlineMillis()
                ?: active.responseStartDeadlineMillis.takeIf { it > 0L }
                ?: return
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0L) {
                val timedOut = synchronized(exchangeStateLock) {
                    if (exchangeToken != token || exchangeDeferred !== active.deferred ||
                        active.deferred.isCompleted
                    ) {
                        return
                    }
                    val now = SystemClock.elapsedRealtime()
                    val timeout = currentExchangeTimeout(
                        reassembler = reassembler,
                        responseStartDeadlineMillis = responseStartDeadlineMillis,
                        nowMillis = now,
                    )
                    if (timeout != null) {
                        val kind = when (timeout) {
                            ExchangeTimeout.REASSEMBLY_IDLE ->
                                LinkTransportTimeoutKind.REASSEMBLY_IDLE
                            ExchangeTimeout.RESPONSE_START ->
                                LinkTransportTimeoutKind.RESPONSE_START
                        }
                        active.deferred.completeExceptionally(
                            LinkException.TransportTimeout(kind, "exchange timed out"),
                        )
                    }
                    timeout != null
                }
                if (timedOut) return
                continue
            }
            withTimeoutOrNull(remaining) { deadlineUpdates.receive() }
        }
    }

    private fun emitPhase(phase: LinkConnectionPhase) {
        Log.i(LOG_TAG, "attempt=$attemptId phase=${phase.name.lowercase()}")
        mutableEvents.tryEmit(LinkTransportEvent.ConnectionPhaseChanged(phase))
    }

    private suspend fun sendFragments(
        connection: BleConnection,
        characteristic: BluetoothGattCharacteristic,
        wire: ByteArray,
    ) {
        val frameId = nextFrameId()
        val values = LinkFragmenter.fragment(wire, frameId, negotiatedMtu)
        try {
            for (value in values) {
                write(connection, characteristic, value)
            }
        } finally {
            values.forEach { value ->
                value.fill(0)
            }
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun read(
        connection: BleConnection,
        characteristic: BluetoothGattCharacteristic,
    ): ByteArray {
        val gatt = connection.gatt
        Log.i(LOG_TAG, "attempt=$attemptId read_start characteristic=${characteristic.uuid}")
        val key = GattOperationKey(
            connection.generation,
            gatt,
            GattOperationKind.READ,
            characteristic,
        )
        return when (val result = gattOperations.execute(
            key = key,
            label = "read",
            timeoutMillis = COMMAND_TIMEOUT_MS,
            enqueue = { gatt.readCharacteristic(characteristic) },
            quarantine = { disconnectInternal(false, connection.generation, gatt) },
        )) {
            is GattOperationResult.Read -> result.value
            GattOperationResult.NotQueued -> throw LinkException.InvalidWire("read failed")
            else -> throw LinkException.Internal("read completed with an invalid result")
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun write(
        connection: BleConnection,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
    ) {
        val gatt = connection.gatt
        val key = GattOperationKey(
            connection.generation,
            gatt,
            GattOperationKind.WRITE,
            characteristic,
        )
        var enqueueStatus = BluetoothStatusCodes.ERROR_UNKNOWN
        when (gattOperations.execute(
            key = key,
            label = "write",
            timeoutMillis = COMMAND_TIMEOUT_MS,
            enqueue = {
                enqueueStatus = gatt.writeCharacteristic(
                    characteristic,
                    value,
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
                )
                enqueueStatus == BluetoothStatusCodes.SUCCESS
            },
            quarantine = { disconnectInternal(false, connection.generation, gatt) },
        )) {
            GattOperationResult.Complete -> Unit
            GattOperationResult.NotQueued -> throw LinkException.InvalidWire(
                "write failed with $enqueueStatus",
            )
            else -> throw LinkException.Internal("write completed with an invalid result")
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun ensureIndicationCccd(
        connection: BleConnection,
        characteristic: BluetoothGattCharacteristic,
    ) {
        val gatt = connection.gatt
        val descriptor = characteristic.getDescriptor(LinkConstants.CLIENT_CONFIGURATION_UUID)
            ?: throw LinkException.GattProfile("missing client configuration descriptor")
        Log.i(LOG_TAG, "attempt=$attemptId cccd_start characteristic=${characteristic.uuid}")
        if (!gatt.setCharacteristicNotification(characteristic, true)) {
            throw LinkException.InvalidWire("unable to enable notifications")
        }
        Log.i(
            LOG_TAG,
            "attempt=$attemptId cccd_write_start descriptor=${descriptor.uuid} value=02 00",
        )
        val key = GattOperationKey(
            connection.generation,
            gatt,
            GattOperationKind.DESCRIPTOR_WRITE,
            descriptor,
        )
        var enqueueStatus = BluetoothStatusCodes.ERROR_UNKNOWN
        when (gattOperations.execute(
            key = key,
            label = "indication subscription",
            timeoutMillis = COMMAND_TIMEOUT_MS,
            enqueue = {
                enqueueStatus = gatt.writeDescriptor(
                    descriptor,
                    BluetoothGattDescriptor.ENABLE_INDICATION_VALUE,
                )
                Log.i(
                    LOG_TAG,
                    "attempt=$attemptId cccd_write_queued descriptor=${descriptor.uuid} " +
                        "result=$enqueueStatus",
                )
                enqueueStatus == BluetoothStatusCodes.SUCCESS
            },
            quarantine = { disconnectInternal(false, connection.generation, gatt) },
        )) {
            GattOperationResult.Complete -> Unit
            GattOperationResult.NotQueued -> throw LinkException.InvalidWire(
                "unable to enable indications (status=$enqueueStatus)",
            )
            else -> throw LinkException.Internal(
                "indication subscription completed with an invalid result",
            )
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun ensureControlChannelReady(
        connection: BleConnection,
        rxCharacteristic: BluetoothGattCharacteristic,
        txCharacteristic: BluetoothGattCharacteristic,
    ) {
        if (!hasGattProperties(
                rxCharacteristic.properties,
                BluetoothGattCharacteristic.PROPERTY_WRITE,
            )
        ) {
            throw LinkException.GattProfile("control RX must be writable")
        }
        if (!hasGattProperties(
                txCharacteristic.properties,
                BluetoothGattCharacteristic.PROPERTY_INDICATE,
            )
        ) {
            throw LinkException.GattProfile("control TX must support indications")
        }
        /* Re-subscribe on every control exchange: the remote may have reset
         * the CCCD since the previous operation, and the write is idempotent
         * (ENABLE_INDICATION_VALUE is a fixed value, not a toggle). */
        ensureIndicationCccd(connection, txCharacteristic)
        synchronized(exchangeStateLock) {
            if (activeConnectionGeneration != connection.generation ||
                activeGatt !== connection.gatt
            ) {
                throw LinkException.InvalidWire("BLE connection is unavailable")
            }
        }
    }

    @SuppressLint("MissingPermission")
    @RequiresPermission(
        allOf = [Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT],
    )
    private suspend fun scanForDevice(adapter: BluetoothAdapter): BluetoothDevice =
        withTimeoutOrNull(SCAN_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                val scanner = adapter.bluetoothLeScanner
                    ?: run {
                        continuation.resumeWithException(
                            LinkException.InvalidWire("BLE scanner is unavailable"),
                        )
                        return@suspendCancellableCoroutine
                    }
                val callback = object : ScanCallback() {
                    var callbackCount = 0

                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        if (!continuation.isActive) return
                        callbackCount++
                        if (result.device.address in rejectedCandidates) {
                            Log.d(LOG_TAG, "attempt=$attemptId callback=$callbackCount reject=previous_candidate")
                            return
                        }
                        val record = result.scanRecord
                        if (record == null) {
                            Log.d(LOG_TAG, "attempt=$attemptId callback=$callbackCount reject=no_record")
                            return
                        }
                        val serviceData = record.getServiceData(SERVICE_PARCEL_UUID)
                        Log.d(
                            LOG_TAG,
                            "attempt=$attemptId callback=$callbackCount raw_len=${record.bytes.size} " +
                                "service_data_len=${serviceData?.size ?: 0} rssi=${result.rssi}",
                        )
                        if (serviceData == null) return
                        if (discriminator == null && !publicDiscovery &&
                            result.device.bondState != BluetoothDevice.BOND_BONDED
                        ) {
                            Log.d(
                                LOG_TAG,
                                "attempt=$attemptId callback=$callbackCount reject=not_bonded",
                            )
                            return
                        }
                        val advertisement = runCatching {
                            LinkServiceDataParser.parse(serviceData, record.deviceName)
                        }.getOrElse {
                            Log.d(
                                LOG_TAG,
                                "attempt=$attemptId callback=$callbackCount reject=invalid_service_data",
                            )
                            return
                        }
                        val matches = when {
                            discriminator != null ->
                                advertisement.bindable &&
                                    advertisement.discriminator == discriminator
                            publicDiscovery ->
                                advertisement.publicDiscovery &&
                                    (publicInstanceId == null ||
                                        advertisement.identifier == publicInstanceId)
                            else -> true
                        }
                        if (!matches) {
                            Log.d(
                                LOG_TAG,
                                "attempt=$attemptId callback=$callbackCount reject=semantic_mismatch",
                            )
                            return
                        }
                        if (publicDiscovery && publicInstanceId == null) {
                            matchedPublicInstanceId = advertisement.identifier
                        }
                        logAdvertisementConformance(record)
                        runCatching { scanner.stopScan(this) }
                        Log.i(
                            LOG_TAG,
                            "attempt=$attemptId scan_match callbacks=$callbackCount rssi=${result.rssi}",
                        )
                        continuation.resume(result.device)
                    }

                    override fun onScanFailed(errorCode: Int) {
                        if (continuation.isActive) {
                            runCatching { scanner.stopScan(this) }
                            continuation.resumeWithException(
                                LinkException.InvalidWire("BLE scan failed with code $errorCode"),
                            )
                        }
                    }
                }
                val settings = ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build()
                val filter = when {
                    discriminator != null -> {
                        val data = byteArrayOf(
                            LinkConstants.ADVERTISING_VERSION.toByte(),
                            LinkConstants.SERVICE_DATA_FLAG_BINDABLE.toByte(),
                            discriminator.toByte(),
                            (discriminator shr 8).toByte(),
                            (discriminator shr 16).toByte(),
                        )
                        ScanFilter.Builder()
                            .setServiceData(
                                SERVICE_PARCEL_UUID,
                                data,
                                ByteArray(data.size) { 0xff.toByte() },
                            )
                            .build()
                    }

                    publicDiscovery -> ScanFilter.Builder()
                        .setServiceData(
                            SERVICE_PARCEL_UUID,
                            byteArrayOf(
                                LinkConstants.ADVERTISING_VERSION.toByte(),
                                LinkConstants.SERVICE_DATA_FLAG_PUBLIC_DISCOVERY.toByte(),
                            ),
                            /* Android requires the mask to be no longer than
                             * the data; the identifier is matched by the
                             * candidate parser instead. */
                            byteArrayOf(0xff.toByte(), 0xff.toByte()),
                        )
                        .build()

                    else -> ScanFilter.Builder()
                        .setServiceData(
                            SERVICE_PARCEL_UUID,
                            byteArrayOf(LinkConstants.ADVERTISING_VERSION.toByte()),
                            byteArrayOf(0xff.toByte()),
                        )
                        .build()
                }
                Log.i(
                    LOG_TAG,
                    "attempt=$attemptId scan_start mode=" +
                        (if (discriminator != null) "bindable" else if (publicDiscovery) "public" else "recovery"),
                )
                scanner.startScan(listOf(filter), settings, callback)
                continuation.invokeOnCancellation { runCatching { scanner.stopScan(callback) } }
            }
        } ?: run {
            Log.w(LOG_TAG, "attempt=$attemptId scan_timeout")
            if (discriminator == null && rejectedCandidates.isNotEmpty()) {
                throw LinkException.NoRecoveryCandidate("no remaining recovery candidate")
            }
            throw LinkException.InvalidWire("device was not found")
        }

    private fun requireBluetoothPermissions() {
        if (appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) !=
            PackageManager.PERMISSION_GRANTED ||
            appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw LinkException.InvalidWire("Bluetooth permissions are required")
        }
    }

    private fun normalizedBluetoothFailure(error: Throwable): Throwable =
        if (error is SecurityException) {
            LinkException.InvalidWire("Bluetooth permission was revoked", error)
        } else {
            error
        }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun connectGatt(device: BluetoothDevice): BleConnection {
        val generation = NEXT_CONNECTION_GENERATION.incrementAndGet()
        val deferred = CompletableDeferred<BluetoothGatt>()
        val op = PendingConnect(generation, deferred)
        synchronized(exchangeStateLock) {
            activeConnectionGeneration = generation
            activeGatt = null
            connectOp = op
        }
        val gatt = device.connectGatt(
            appContext,
            false,
            createGattCallback(generation),
            BluetoothDevice.TRANSPORT_LE,
        ) ?: run {
            disconnectInternal(emitEvent = false, expectedGeneration = generation)
            throw LinkException.InvalidWire("unable to create GATT connection")
        }
        val published = synchronized(exchangeStateLock) {
            if (canPublishGattHandle(
                    expectedGeneration = generation,
                    activeGeneration = activeConnectionGeneration,
                    activeGatt = activeGatt,
                    returnedGatt = gatt,
                )
            ) {
                activeGatt = gatt
                true
            } else {
                false
            }
        }
        if (!published) {
            runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
            disconnectInternal(emitEvent = false, expectedGeneration = generation)
            throw LinkException.InvalidWire("connection closed before GATT became active")
        }
        return try {
            val connected = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { deferred.await() }
                ?: run {
                    disconnectInternal(false, generation, gatt)
                    throw LinkException.InvalidWire("connection timed out; connection closed")
                }
            if (!isActiveConnection(generation, connected)) {
                throw LinkException.InvalidWire("connection closed before setup completed")
            }
            BleConnection(generation, connected)
        } finally {
            synchronized(exchangeStateLock) {
                if (connectOp === op) connectOp = null
            }
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun negotiateMtu(connection: BleConnection): Int {
        val key = GattOperationKey(
            connection.generation,
            connection.gatt,
            GattOperationKind.MTU,
        )
        return when (val result = gattOperations.execute(
            key = key,
            label = "MTU negotiation",
            timeoutMillis = COMMAND_TIMEOUT_MS,
            enqueue = { connection.gatt.requestMtu(LinkConstants.PREFERRED_ATT_MTU) },
            quarantine = {
                disconnectInternal(false, connection.generation, connection.gatt)
            },
        )) {
            is GattOperationResult.Mtu -> if (result.successful) {
                normalizeNegotiatedMtu(result.value)
            } else {
                LinkConstants.DEFAULT_ATT_MTU
            }
            GattOperationResult.NotQueued -> LinkConstants.DEFAULT_ATT_MTU
            else -> throw LinkException.Internal("MTU negotiation completed with an invalid result")
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun discoverService(connection: BleConnection) {
        val key = GattOperationKey(
            connection.generation,
            connection.gatt,
            GattOperationKind.SERVICES,
        )
        when (gattOperations.execute(
            key = key,
            label = "service discovery",
            timeoutMillis = COMMAND_TIMEOUT_MS,
            enqueue = { connection.gatt.discoverServices() },
            quarantine = {
                disconnectInternal(false, connection.generation, connection.gatt)
            },
        )) {
            GattOperationResult.Complete -> Unit
            GattOperationResult.NotQueued -> throw LinkException.InvalidWire(
                "unable to start BLE service discovery",
            )
            else -> throw LinkException.Internal(
                "service discovery completed with an invalid result",
            )
        }
    }

    private fun bindCharacteristics(gatt: BluetoothGatt) {
        val service = gatt.getService(LinkConstants.SERVICE_UUID)
        val boundLinkState = service?.getCharacteristic(LinkConstants.LINK_STATE_UUID)
        val boundSessionRx = service?.getCharacteristic(LinkConstants.SESSION_RX_UUID)
        val boundSessionTx = service?.getCharacteristic(LinkConstants.SESSION_TX_UUID)
        val boundControlRx = service?.getCharacteristic(LinkConstants.CONTROL_RX_UUID)
        val boundControlTx = service?.getCharacteristic(LinkConstants.CONTROL_TX_UUID)
        val assessment = assessGattProfile(
            hasDeviceLinkService = service != null,
            linkStateProperties = boundLinkState?.properties,
            sessionRxProperties = boundSessionRx?.properties,
            sessionTxProperties = boundSessionTx?.properties,
            controlRxProperties = boundControlRx?.properties,
            controlTxProperties = boundControlTx?.properties,
        )
        assessment.requiredViolation?.let { message ->
            throw LinkException.GattProfile(message)
        }

        linkStateCharacteristic = boundLinkState
        sessionRx = boundSessionRx
        sessionTx = boundSessionTx
        controlRx = boundControlRx
        controlTx = boundControlTx
        assessment.advisoryCodes.forEach(::logConformanceAdvisory)
    }

    private fun logAdvertisementConformance(record: android.bluetooth.le.ScanRecord) {
        assessAdvertisementMetadata(record.advertiseFlags, record.deviceName)
            .forEach { advisory ->
                logConformanceAdvisory(advisory.code, advisory.detail)
            }
    }

    private fun logConformanceAdvisory(code: String, detail: String = "") {
        if (!reportedConformanceAdvisories.add(code)) return
        Log.w(
            LOG_TAG,
            "attempt=$attemptId conformance_advisory=$code${detail.takeIf(String::isNotEmpty)?.let { " $it" } ?: ""}",
        )
    }

    private fun logGattProfile(gatt: BluetoothGatt) {
        val services = gatt.services.orEmpty()
        val characteristicCount = services.sumOf { it.characteristics.size }
        Log.i(
            LOG_TAG,
            "attempt=$attemptId gatt_profile_discovered services=${services.size} " +
                "characteristics=$characteristicCount",
        )
    }

    @SuppressLint("MissingPermission")
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun ensureBonded(connection: BleConnection, device: BluetoothDevice) {
        Log.i(LOG_TAG, "attempt=$attemptId bond_state=${device.bondState}")
        if (device.bondState == BluetoothDevice.BOND_BONDED) return
        /* The QR path requires a discriminator (a pairing window); public
         * discovery bonds an unbound device reached without a QR. Recovery
         * never creates a new bond. */
        if (discriminator == null && !publicDiscovery) {
            throw LinkException.InvalidWire("unbound device outside a pairing window")
        }
        val deferred = CompletableDeferred<Unit>()
        val operation = PendingBond(connection.generation, device.address, deferred)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED ||
                    !isActiveConnection(connection.generation, connection.gatt)
                ) {
                    return
                }
                val changedDevice = intent.getParcelableExtra(
                    BluetoothDevice.EXTRA_DEVICE,
                    BluetoothDevice::class.java,
                )
                if (changedDevice?.address != operation.address) return
                when (intent.getIntExtra(
                    BluetoothDevice.EXTRA_BOND_STATE,
                    BluetoothDevice.BOND_NONE,
                )) {
                    BluetoothDevice.BOND_BONDED -> operation.deferred.complete(Unit)
                    BluetoothDevice.BOND_NONE -> operation.deferred.completeExceptionally(
                        LinkException.InvalidWire("bonding was rejected"),
                    )
                }
            }
        }
        synchronized(exchangeStateLock) { bondOp = operation }
        try {
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED),
                ContextCompat.RECEIVER_EXPORTED,
            )
            when (device.bondState) {
                BluetoothDevice.BOND_BONDED -> return
                BluetoothDevice.BOND_BONDING -> Unit
                else -> if (!device.createBond()) {
                    throw LinkException.InvalidWire("unable to start bonding")
                }
            }
            withTimeoutOrNull(BOND_TIMEOUT_MS) { deferred.await() }
                ?: run {
                    disconnectInternal(false, connection.generation, connection.gatt)
                    throw LinkException.InvalidWire("bonding timed out; connection closed")
                }
        } finally {
            runCatching { appContext.unregisterReceiver(receiver) }
            synchronized(exchangeStateLock) {
                if (bondOp === operation) bondOp = null
            }
        }
    }

    private fun disconnectInternal(
        emitEvent: Boolean = true,
        expectedGeneration: Long? = null,
        expectedGatt: BluetoothGatt? = null,
    ) {
        val error = LinkException.InvalidWire("BLE connection closed")
        val disconnected = synchronized(exchangeStateLock) {
            if (expectedGeneration != null &&
                activeConnectionGeneration != expectedGeneration
            ) {
                return
            }
            if (expectedGatt != null && activeGatt !== expectedGatt) return
            val generation = activeConnectionGeneration
            val pendingConnect = connectOp
            val pendingBond = bondOp
            val pendingExchange = exchangeDeferred
            val pendingReady = connectionReady
            connectOp = null
            bondOp = null
            exchangeToken = 0L
            exchangeDeferred = null
            exchangeChannel = null
            responseStartDeadlineMillis = 0L
            connectionReady = null
            val oldIdleJob = idleJob
            idleJob = null
            val oldGatt = activeGatt
            activeGatt = null
            activeConnectionGeneration = 0L
            linkStateCharacteristic = null
            sessionRx = null
            sessionTx = null
            controlRx = null
            controlTx = null
            negotiatedMtu = LinkConstants.DEFAULT_ATT_MTU
            matchedPublicInstanceId = null
            DisconnectedGeneration(
                generation,
                oldGatt,
                oldIdleJob,
                pendingConnect,
                pendingBond,
                pendingExchange,
                pendingReady,
            )
        }
        disconnected.connect?.deferred?.completeExceptionally(error)
        disconnected.bond?.deferred?.completeExceptionally(error)
        disconnected.exchange?.completeExceptionally(error)
        disconnected.ready?.let { if (!it.isCompleted) it.completeExceptionally(error) }
        disconnected.gatt?.let { gatt ->
            gattOperations.failGeneration(disconnected.generation, gatt, error)
        }
        disconnected.idleJob?.cancel()
        sessionReassembler.reset()
        controlReassembler.reset()
        runCatching { disconnected.gatt?.disconnect() }
        runCatching { disconnected.gatt?.close() }
        if (emitEvent && disconnected.gatt != null) {
            mutableEvents.tryEmit(LinkTransportEvent.Disconnected)
        }
    }

    private class PendingConnect(
        val generation: Long,
        val deferred: CompletableDeferred<BluetoothGatt>,
    )

    private class PendingBond(
        val generation: Long,
        val address: String,
        val deferred: CompletableDeferred<Unit>,
    )

    private fun createGattCallback(generation: Long): BluetoothGattCallback =
        object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (!acceptGattCallback(generation, gatt)) return
            if (status == BluetoothGatt.GATT_SUCCESS &&
                newState == BluetoothProfile.STATE_CONNECTED
            ) {
                val operation = synchronized(exchangeStateLock) {
                    connectOp?.takeIf { it.generation == generation }
                }
                operation?.deferred?.complete(gatt)
                return
            }
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                /* Full teardown: fail pending operations, clear every GATT
                 * reference, wipe the reassembly slots, close the GATT
                 * object, and emit exactly one Disconnected event. */
                Log.i(
                    LOG_TAG,
                    "attempt=$attemptId remote_disconnect status=$status",
                )
                disconnectInternal(
                    emitEvent = true,
                    expectedGeneration = generation,
                    expectedGatt = gatt,
                )
            } else if (status != BluetoothGatt.GATT_SUCCESS) {
                disconnectInternal(
                    emitEvent = false,
                    expectedGeneration = generation,
                    expectedGatt = gatt,
                )
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (!isActiveConnection(generation, gatt)) return
            gattOperations.complete(
                GattOperationKey(generation, gatt, GattOperationKind.MTU),
                GattOperationResult.Mtu(
                    value = mtu,
                    successful = status == BluetoothGatt.GATT_SUCCESS,
                ),
            )
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (!isActiveConnection(generation, gatt)) return
            Log.i(LOG_TAG, "attempt=$attemptId services_discovered status=$status")
            val key = GattOperationKey(generation, gatt, GattOperationKind.SERVICES)
            if (status == BluetoothGatt.GATT_SUCCESS) {
                logGattProfile(gatt)
                gattOperations.complete(key, GattOperationResult.Complete)
            } else {
                gattOperations.fail(
                    key,
                    LinkException.InvalidWire("service discovery failed with status $status"),
                )
            }
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            if (!isActiveConnection(generation, gatt)) return
            val key = GattOperationKey(
                generation,
                gatt,
                GattOperationKind.READ,
                characteristic,
            )
            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.i(
                    LOG_TAG,
                    "attempt=$attemptId read_complete characteristic=${characteristic.uuid} " +
                        "value_len=${value.size}",
                )
                gattOperations.complete(key, GattOperationResult.Read(value.copyOf()))
            } else {
                Log.w(
                    LOG_TAG,
                    "attempt=$attemptId read_failed characteristic=${characteristic.uuid} status=$status",
                )
                gattOperations.fail(key, gattFailure("read", status))
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (!isActiveConnection(generation, gatt)) return
            val key = GattOperationKey(
                generation,
                gatt,
                GattOperationKind.WRITE,
                characteristic,
            )
            if (status == BluetoothGatt.GATT_SUCCESS) {
                gattOperations.complete(key, GattOperationResult.Complete)
            } else {
                gattOperations.fail(key, gattFailure("write", status))
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            if (!isActiveConnection(generation, gatt)) return
            val key = GattOperationKey(
                generation,
                gatt,
                GattOperationKind.DESCRIPTOR_WRITE,
                descriptor,
            )
            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.i(
                    LOG_TAG,
                    "attempt=$attemptId descriptor_complete uuid=${descriptor.uuid}",
                )
                gattOperations.complete(key, GattOperationResult.Complete)
            } else {
                Log.w(
                    LOG_TAG,
                    "attempt=$attemptId descriptor_failed uuid=${descriptor.uuid} status=$status",
                )
                gattOperations.fail(key, gattFailure("descriptor write", status))
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (!isActiveConnection(generation, gatt)) return
            synchronized(exchangeStateLock) {
                if (activeConnectionGeneration != generation || gatt !== activeGatt) return
                /* link_state notify: reserved for authorized sessions
                 * (profile `notify_admission: authorized`) and only a hint.
                 * Parse it and emit PublicStateChanged before exchange
                 * routing so consumers can observe BINDABLE/BOUND/ERROR
                 * transitions; polling readPublicState stays authoritative. */
                if (characteristic === linkStateCharacteristic) {
                    val state = try {
                        LinkState.parse(value)
                    } catch (_: LinkException) {
                        return
                    }
                    mutableEvents.tryEmit(LinkTransportEvent.PublicStateChanged(state))
                    return
                }
                /* A stale indication from a superseded exchange must be
                 * discarded, never fed into the current reassembly slot. */
                val token = exchangeToken
                if (token == 0L) return
                /* Route by characteristic identity, not by UUID: a duplicate
                 * instance with the same UUID must never feed or fail the
                 * current exchange. */
                val channel = responseChannelFor(characteristic, sessionTx, controlTx) ?: return
                val activeChannel = exchangeChannel
                val deferred = exchangeDeferred ?: return
                if (deferred.isCompleted) return
                if (activeChannel != channel) {
                    /* Wrong-channel indication with a live exchange is a
                     * protocol violation: fail the exchange so the caller
                     * closes the Security 2 session. */
                    deferred.completeExceptionally(
                        LinkException.InvalidWire(
                            "unexpected response on ${channel.name} while ${activeChannel?.name} " +
                                "exchange is in flight",
                        ),
                    )
                    return
                }
                val reassembler = when (channel) {
                    LinkChannel.SESSION -> sessionReassembler
                    LinkChannel.CONTROL -> controlReassembler
                }
                val fragment = value.copyOf()
                val result = try {
                    reassembler.accept(fragment, SystemClock.elapsedRealtime())
                } catch (error: LinkException) {
                    deferred.completeExceptionally(error)
                    return
                } finally {
                    fragment.fill(0)
                }
                if (result is LinkReassembly.Complete) {
                    deferred.complete(result.message)
                } else {
                    deadlineUpdates.trySend(Unit)
                }
            }
        }
    }

    private fun acceptGattCallback(generation: Long, gatt: BluetoothGatt): Boolean =
        synchronized(exchangeStateLock) {
            if (activeConnectionGeneration != generation) return@synchronized false
            if (activeGatt == null) activeGatt = gatt
            activeGatt === gatt
        }

    private fun isActiveConnection(generation: Long, gatt: BluetoothGatt): Boolean =
        synchronized(exchangeStateLock) {
            activeConnectionGeneration == generation && activeGatt === gatt
        }

    private fun activeConnection(): BleConnection = synchronized(exchangeStateLock) {
        val gatt = activeGatt ?: throw LinkException.InvalidWire("BLE connection is unavailable")
        val generation = activeConnectionGeneration
        if (generation == 0L) throw LinkException.InvalidWire("BLE connection is unavailable")
        BleConnection(generation, gatt)
    }

    private fun nextFrameId(): Int = NEXT_FRAME_ID.getAndUpdate { current ->
        if (current >= 0xffffL) 1L else current + 1L
    }.toInt()

    private data class BleConnection(
        val generation: Long,
        val gatt: BluetoothGatt,
    )

    private data class ExchangeDeadline(
        val deferred: CompletableDeferred<ByteArray>,
        val channel: LinkChannel,
        val responseStartDeadlineMillis: Long,
    )

    private data class DisconnectedGeneration(
        val generation: Long,
        val gatt: BluetoothGatt?,
        val idleJob: Job?,
        val connect: PendingConnect?,
        val bond: PendingBond?,
        val exchange: CompletableDeferred<ByteArray>?,
        val ready: CompletableDeferred<Unit>?,
    )

    private companion object {
        const val LOG_TAG = "DeviceLink.Ble"
        const val SCAN_TIMEOUT_MS = 15_000L
        const val CONNECT_TIMEOUT_MS = 15_000L
        const val COMMAND_TIMEOUT_MS = 10_000L
        const val BOND_TIMEOUT_MS = 15_000L
        const val RESPONSE_START_TIMEOUT_MS = LinkConstants.INDICATION_CONFIRM_MS
        val SERVICE_PARCEL_UUID = ParcelUuid(LinkConstants.SERVICE_UUID)
        val NEXT_ATTEMPT_ID = AtomicLong(0)
        val NEXT_CONNECTION_GENERATION = AtomicLong(0)
        val NEXT_EXCHANGE_TOKEN = AtomicLong(0)
        val NEXT_FRAME_ID = AtomicLong(1)
    }
}

internal fun normalizeNegotiatedMtu(value: Int): Int {
    if (value < LinkConstants.DEFAULT_ATT_MTU) {
        throw LinkException.GattProfile("negotiated ATT MTU is below 23")
    }
    return value.coerceAtMost(LinkConstants.PREFERRED_ATT_MTU)
}

internal fun hasGattProperties(actual: Int?, required: Int): Boolean =
    actual != null && actual and required == required

internal fun requiresBondResetBeforeBootstrap(
    hasQrDiscriminator: Boolean,
    hadExistingBond: Boolean,
): Boolean = hasQrDiscriminator && hadExistingBond

internal data class AdvertisementMetadataAdvisory(
    val code: String,
    val detail: String,
)

internal enum class BleFailureDiagnostic {
    CANCELLED,
    PERMISSION,
    INVALID_ADVERTISEMENT,
    INVALID_FRAME,
    INVALID_WIRE,
    PROTOCOL,
    GATT_PROFILE,
    GATT_SECURITY,
    BOND_REPLACEMENT_REQUIRED,
    AUTHENTICATION,
    SESSION_EXHAUSTED,
    GATT_COMMAND_TIMEOUT,
    RESPONSE_START_TIMEOUT,
    REASSEMBLY_IDLE_TIMEOUT,
    NO_RECOVERY_CANDIDATE,
    INTERNAL,
    UNEXPECTED,
}

internal fun classifyBleFailure(error: Throwable): BleFailureDiagnostic = when (error) {
    is kotlinx.coroutines.CancellationException -> BleFailureDiagnostic.CANCELLED
    is SecurityException -> BleFailureDiagnostic.PERMISSION
    is LinkException.InvalidAdvertisement -> BleFailureDiagnostic.INVALID_ADVERTISEMENT
    is LinkException.InvalidFrame -> BleFailureDiagnostic.INVALID_FRAME
    is LinkException.InvalidWire -> BleFailureDiagnostic.INVALID_WIRE
    is LinkException.Protocol -> BleFailureDiagnostic.PROTOCOL
    is LinkException.GattProfile -> BleFailureDiagnostic.GATT_PROFILE
    is LinkException.GattSecurity -> BleFailureDiagnostic.GATT_SECURITY
    is LinkException.BondReplacementRequired ->
        BleFailureDiagnostic.BOND_REPLACEMENT_REQUIRED
    is LinkException.Authentication -> BleFailureDiagnostic.AUTHENTICATION
    is LinkException.SessionExhausted -> BleFailureDiagnostic.SESSION_EXHAUSTED
    is LinkException.TransportTimeout -> when (error.kind) {
        LinkTransportTimeoutKind.GATT_COMMAND -> BleFailureDiagnostic.GATT_COMMAND_TIMEOUT
        LinkTransportTimeoutKind.RESPONSE_START -> BleFailureDiagnostic.RESPONSE_START_TIMEOUT
        LinkTransportTimeoutKind.REASSEMBLY_IDLE ->
            BleFailureDiagnostic.REASSEMBLY_IDLE_TIMEOUT
    }
    is LinkException.NoRecoveryCandidate -> BleFailureDiagnostic.NO_RECOVERY_CANDIDATE
    is LinkException.Internal -> BleFailureDiagnostic.INTERNAL
    else -> BleFailureDiagnostic.UNEXPECTED
}

private const val EXPECTED_ADVERTISE_FLAGS = 0x06

/** Android exposes a merged ScanRecord and does not preserve AD packet origin. */
internal fun assessAdvertisementMetadata(
    advertiseFlags: Int,
    deviceName: String?,
): List<AdvertisementMetadataAdvisory> = buildList {
    if (advertiseFlags != EXPECTED_ADVERTISE_FLAGS) {
        add(
            AdvertisementMetadataAdvisory(
                code = "advertisement_flags",
                detail = "expected=$EXPECTED_ADVERTISE_FLAGS actual=$advertiseFlags",
            ),
        )
    }
    if (deviceName != LinkConstants.SHORT_NAME) {
        add(
            AdvertisementMetadataAdvisory(
                code = "advertisement_short_name",
                detail = "expected=${LinkConstants.SHORT_NAME} present=${deviceName != null}",
            ),
        )
    }
}

internal data class GattProfileAssessment(
    val requiredViolation: String?,
    val advisoryCodes: List<String>,
)

/**
 * Separates the characteristics required by the binding flow from the rest of
 * the frozen v2 profile. Optional-for-binding deviations remain observable,
 * but cannot prevent a client that only uses the session channel from linking.
 */
internal fun assessGattProfile(
    hasDeviceLinkService: Boolean,
    linkStateProperties: Int?,
    sessionRxProperties: Int?,
    sessionTxProperties: Int?,
    controlRxProperties: Int?,
    controlTxProperties: Int?,
): GattProfileAssessment {
    val requiredViolation = when {
        !hasDeviceLinkService -> "Device Link service is unavailable"
        linkStateProperties == null -> "link state endpoint is unavailable"
        !hasGattProperties(
            linkStateProperties,
            BluetoothGattCharacteristic.PROPERTY_READ,
        ) -> "link state must be readable"
        sessionRxProperties == null -> "session RX endpoint is unavailable"
        !hasGattProperties(
            sessionRxProperties,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
        ) -> "session RX must be writable"
        sessionTxProperties == null -> "session TX endpoint is unavailable"
        !hasGattProperties(
            sessionTxProperties,
            BluetoothGattCharacteristic.PROPERTY_INDICATE,
        ) -> "session TX must support indications"
        /* The frozen profile publishes control_rx (Write Request) and
         * control_tx (indication); Core operations and every domain method
         * run on the control channel, so it is required for a usable link. */
        controlRxProperties == null -> "control RX endpoint is unavailable"
        !hasGattProperties(
            controlRxProperties,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
        ) -> "control RX must be writable"
        controlTxProperties == null -> "control TX endpoint is unavailable"
        !hasGattProperties(
            controlTxProperties,
            BluetoothGattCharacteristic.PROPERTY_INDICATE,
        ) -> "control TX must support indications"
        else -> null
    }
    val advisories = buildList {
        if (linkStateProperties != null && !hasGattProperties(
                linkStateProperties,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            )
        ) {
            add("gatt_link_state_notify_missing")
        }
    }
    return GattProfileAssessment(requiredViolation, advisories)
}

internal fun <T : Any> canPublishGattHandle(
    expectedGeneration: Long,
    activeGeneration: Long,
    activeGatt: T?,
    returnedGatt: T,
): Boolean = activeGeneration == expectedGeneration &&
    (activeGatt == null || activeGatt === returnedGatt)

internal enum class ExchangeTimeout {
    RESPONSE_START,
    REASSEMBLY_IDLE,
}

internal fun currentExchangeTimeout(
    reassembler: LinkReassembler,
    responseStartDeadlineMillis: Long,
    nowMillis: Long,
): ExchangeTimeout? = when {
    reassembler.checkIdle(nowMillis) -> ExchangeTimeout.REASSEMBLY_IDLE
    !reassembler.isStarted && responseStartDeadlineMillis > 0L &&
        nowMillis >= responseStartDeadlineMillis -> ExchangeTimeout.RESPONSE_START
    else -> null
}

internal fun <T : Any> responseChannelFor(
    characteristic: T,
    sessionTx: T?,
    controlTx: T?,
): LinkChannel? = when {
    characteristic === sessionTx -> LinkChannel.SESSION
    characteristic === controlTx -> LinkChannel.CONTROL
    else -> null
}
