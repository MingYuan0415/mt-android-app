package com.microtech.link.v1

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch

class V1BleException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Reliable broadcast hub with latest-only coalescing for WIFI_STATUS events. */
internal class TransportEventHub {
    private class Subscriber {
        val signal = Channel<Unit>(Channel.CONFLATED)
        val queue = ArrayDeque<V1TransportEvent>()
    }

    private val lock = Any()
    private val subscribers = LinkedHashSet<Subscriber>()
    private val pending = ArrayDeque<V1TransportEvent>()
    private var pendingWifi: V1TransportEvent? = null
    private var closed = false

    val events: Flow<V1TransportEvent> = channelFlow {
        val subscriber = Subscriber()
        synchronized(lock) {
            if (closed) {
                subscriber.signal.close()
            } else {
                subscribers += subscriber
                subscriber.queue.addAll(pending)
                pendingWifi?.let { subscriber.queue.addLast(it) }
                pending.clear()
                pendingWifi = null
            }
        }
        val reader = launch {
            for (ignored in subscriber.signal) {
                while (true) {
                    val event = synchronized(lock) {
                        if (subscriber.queue.isEmpty()) null else subscriber.queue.removeFirst()
                    } ?: break
                    send(event)
                }
            }
        }
        awaitClose {
            synchronized(lock) { subscribers -= subscriber }
            subscriber.signal.close()
            reader.cancel()
        }
    }

    fun emit(event: V1TransportEvent) {
        val targets = synchronized(lock) {
            if (closed) return
            if (event is V1TransportEvent.Disconnected) {
                pending.clear()
                pendingWifi = null
            }
            if (subscribers.isEmpty()) {
                if (event.isWifiStatusEvent()) {
                    pendingWifi = event
                } else {
                    pending.addLast(event)
                    while (pending.size > 128) pending.removeFirst()
                }
                return
            }
            subscribers.toList().onEach { subscriber ->
                if (event.isWifiStatusEvent()) {
                    subscriber.queue.removeAll { it.isWifiStatusEvent() }
                }
                subscriber.queue.addLast(event)
            }
        }
        targets.forEach { it.signal.trySend(Unit) }
    }

    fun close() {
        val targets = synchronized(lock) {
            if (closed) return
            closed = true
            subscribers.toList().also { subscribers.clear() }
        }
        targets.forEach { it.signal.close() }
    }

    private fun V1TransportEvent.isWifiStatusEvent(): Boolean =
        this is V1TransportEvent.PacketReceived && packet.event &&
            packet.requestId == V1Contract.WIFI_STATUS
}

/**
 * Minimal Android GATT adapter for Device Link v1. It deliberately exposes
 * complete value writes/indications and has no frame reassembly or crypto.
 * Numeric Comparison is confirmed in-app via ACTION_PAIRING_REQUEST;
 * Android stores the resulting bond.
 */
class V1BleTransport(
    context: Context,
    private val targetAddress: String? = null,
    private val connectTimeoutMillis: Long = 20_000L,
    private val commandTimeoutMillis: Long = 12_000L,
) : V1Transport {
    private val appContext = context.applicationContext
    private val bluetoothManager = appContext.getSystemService(BluetoothManager::class.java)
        ?: throw V1BleException("Bluetooth manager is unavailable")
    private val adapter = bluetoothManager.adapter
        ?: throw V1BleException("Bluetooth adapter is unavailable")
    private val operationMutex = Mutex()
    private val gattLock = Any()
    private val eventHub = TransportEventHub()
    override val events: Flow<V1TransportEvent> = eventHub.events
    override val attMtu: Int get() = synchronized(gattLock) { negotiatedMtu }

    private val closed = AtomicBoolean(false)
    private var gatt: BluetoothGatt? = null
    private var commandCharacteristic: BluetoothGattCharacteristic? = null
    private var eventCharacteristic: BluetoothGattCharacteristic? = null
    private var ready: CompletableDeferred<Unit>? = null
    private var pendingWrite: CompletableDeferred<Unit>? = null
    private var pendingResponse: CompletableDeferred<ByteArray>? = null
    private var scanner: BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null
    private var negotiatedMtu = V1Contract.MIN_ATT_MTU
    private var mtuRequestSent = false
    private var cccdStarted = false
    private var bondReceiverRegistered = false
    private var pairingReceiverRegistered = false
    private var bondWaiter: CompletableDeferred<Unit>? = null
    private var cccdWaiter: CompletableDeferred<Unit>? = null
    private var pendingPairingDevice: BluetoothDevice? = null
    private var connectingDevice: BluetoothDevice? = null
    private var connectionGeneration = 0L
    private var disconnectedGeneration = -1L
    private val handler = Handler(Looper.getMainLooper())
    private val mtuSettleRunnable = Runnable {
        val start = synchronized(gattLock) { !cccdStarted && mtuRequestSent }
        if (start) startCccdWrite()
    }

    override suspend fun connect() = operationMutex.withLock {
        check(!closed.get()) { "v1 BLE transport is closed" }
        val alreadyConnected = synchronized(gattLock) {
            gatt != null && (ready == null || ready?.isCompleted == true)
        }
        if (alreadyConnected) return@withLock

        val device = try {
            targetAddress?.let {
                runCatching { adapter.getRemoteDevice(it) }
                    .getOrElse { throw V1BleException("invalid BLE address", it) }
            } ?: scanForDevice()
        } catch (error: TimeoutCancellationException) {
            throw V1TimeoutException("v1 BLE scan timed out", error)
        }
        val connected = CompletableDeferred<Unit>()
        synchronized(gattLock) {
            connectingDevice = device
            ready = connected
            connectionGeneration += 1
        }
        ensureBondReceiver()
        ensurePairingReceiver()
        @SuppressLint("MissingPermission")
        val created = device.connectGatt(
            appContext,
            false,
            callback,
            BluetoothDevice.TRANSPORT_LE,
        )
        if (created == null) {
            synchronized(gattLock) {
                connectingDevice = null
                ready = null
            }
            throw V1BleException("connectGatt returned null")
        }
        synchronized(gattLock) { gatt = created }
        try {
            withTimeout(connectTimeoutMillis) { connected.await() }
        } catch (error: TimeoutCancellationException) {
            closeGatt()
            throw V1TimeoutException("v1 BLE connection timed out", error)
        } catch (error: CancellationException) {
            closeGatt()
            throw error
        } catch (error: Throwable) {
            val att = attStatusOf(error)
            if (att != V1Contract.ATT_INSUFFICIENT_AUTHENTICATION &&
                att != V1Contract.ATT_INSUFFICIENT_ENCRYPTION
            ) {
                closeGatt()
                throw V1BleException("v1 BLE connection failed", error)
            }
            try {
                withTimeout(connectTimeoutMillis) { awaitBonded() }
                enableIndicationsLocked()
            } catch (retryError: TimeoutCancellationException) {
                closeGatt()
                throw V1TimeoutException("v1 BLE connection timed out", retryError)
            } catch (retryError: CancellationException) {
                closeGatt()
                throw retryError
            } catch (retryError: Throwable) {
                closeGatt()
                throw V1BleException("v1 BLE connection failed", retryError)
            }
        }
        @SuppressLint("MissingPermission")
        val bonded = synchronized(gattLock) { gatt?.device?.bondState == BluetoothDevice.BOND_BONDED }
        if (bonded) {
            emitEvent(V1TransportEvent.Authenticated)
        }
        emitEvent(V1TransportEvent.Connected)
    }

    override suspend fun exchange(request: ByteArray): ByteArray = operationMutex.withLock {
        require(request.size in V1Contract.REQUEST_HEADER_BYTES..V1Contract.MAX_ATT_VALUE_BYTES) {
            "request length outside v1 value budget"
        }
        var attempt = 0
        while (true) {
            val response = CompletableDeferred<ByteArray>()
            val write = CompletableDeferred<Unit>()
            val activeGatt: BluetoothGatt
            val characteristic: BluetoothGattCharacteristic
            synchronized(gattLock) {
                activeGatt = gatt ?: throw V1BleException("v1 BLE is not connected")
                characteristic = commandCharacteristic
                    ?: throw V1BleException("v1 command characteristic is unavailable")
                pendingResponse = response
                pendingWrite = write
            }
            try {
                val accepted = activeGatt.writeCommand(characteristic, request)
                if (!accepted) throw V1BleException("command write was rejected by Android")
                return@withLock withTimeout(commandTimeoutMillis) {
                    write.await()
                    response.await()
                }
            } catch (error: TimeoutCancellationException) {
                throw V1TimeoutException("v1 BLE command timed out", error)
            } catch (error: CancellationException) {
                throw error
            } catch (error: V1AttException) {
                when {
                    error.attStatus == V1Contract.ATT_TX_INDICATION_PENDING && attempt < 2 -> {
                        attempt += 1
                        delay(50L * attempt)
                        continue
                    }
                    error.attStatus == V1Contract.ATT_CCCD_NOT_ENABLED && attempt < 2 -> {
                        attempt += 1
                        enableIndicationsLocked()
                        continue
                    }
                    (error.attStatus == V1Contract.ATT_INSUFFICIENT_AUTHENTICATION ||
                        error.attStatus == V1Contract.ATT_INSUFFICIENT_ENCRYPTION) &&
                        attempt < 1 -> {
                        attempt += 1
                        emitEvent(V1TransportEvent.PairingRequired(null))
                        withTimeout(connectTimeoutMillis) { awaitBonded() }
                        continue
                    }
                    else -> throw error
                }
            } catch (error: Throwable) {
                throw if (error is V1BleException || error is V1TimeoutException) error else V1BleException(
                    "v1 BLE command exchange failed",
                    error,
                )
            } finally {
                synchronized(gattLock) {
                    if (pendingResponse === response) pendingResponse = null
                    if (pendingWrite === write) pendingWrite = null
                }
            }
        }
        error("unreachable")
    }

    override suspend fun disconnect() = operationMutex.withLock {
        closeGatt()
    }

    @SuppressLint("MissingPermission")
    override fun confirmPairing(accepted: Boolean) {
        val device = synchronized(gattLock) {
            val current = pendingPairingDevice
            pendingPairingDevice = null
            current
        } ?: return
        val confirmed = runCatching { device.setPairingConfirmation(accepted) }.isSuccess
        if (!confirmed) {
            emitEvent(V1TransportEvent.PairingFailed("Pairing confirmation was rejected"))
            synchronized(gattLock) { bondWaiter }?.completeExceptionally(
                V1BleException("Pairing confirmation failed"),
            )
            return
        }
        if (!accepted) {
            emitEvent(V1TransportEvent.PairingFailed("Pairing rejected"))
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            stopScan()
            closeGatt()
            eventHub.close()
        }
    }

    private fun emitEvent(event: V1TransportEvent) {
        eventHub.emit(event)
    }

    private suspend fun scanForDevice(): BluetoothDevice = withTimeout(connectTimeoutMillis) {
        suspendCancellableCoroutine { continuation ->
            val scanner = adapter.bluetoothLeScanner
                ?: run {
                    continuation.resumeWithException(V1BleException("BLE scanner unavailable"))
                    return@suspendCancellableCoroutine
                }
            val callback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    if (result.scanRecord?.serviceUuids?.any { it.uuid == SERVICE_UUID } == true) {
                        stopScan(scanner, this)
                        if (continuation.isActive) continuation.resume(result.device)
                    }
                }

                override fun onScanFailed(errorCode: Int) {
                    stopScan(scanner, this)
                    if (continuation.isActive) continuation.resumeWithException(
                        V1BleException("BLE scan failed: $errorCode"),
                    )
                }
            }
            this@V1BleTransport.scanner = scanner
            this@V1BleTransport.scanCallback = callback
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            val filters = listOf(
                ScanFilter.Builder()
                    .setServiceUuid(ParcelUuid(SERVICE_UUID))
                    .build(),
            )
            @SuppressLint("MissingPermission")
            scanner.startScan(filters, settings, callback)
            continuation.invokeOnCancellation { stopScan(scanner, callback) }
        }
    }

    private fun stopScan() {
        val activeScanner = scanner
        val callback = scanCallback
        if (activeScanner != null && callback != null) stopScan(activeScanner, callback)
        scanner = null
        scanCallback = null
    }

    @SuppressLint("MissingPermission")
    private fun stopScan(scanner: BluetoothLeScanner, callback: ScanCallback) {
        runCatching { scanner.stopScan(callback) }
        if (this.scanner === scanner) this.scanner = null
        if (this.scanCallback === callback) this.scanCallback = null
    }

    @SuppressLint("MissingPermission")
    private fun closeGatt() {
        val current: BluetoothGatt?
        val readyWaiter: CompletableDeferred<Unit>?
        val writeWaiter: CompletableDeferred<Unit>?
        val responseWaiter: CompletableDeferred<ByteArray>?
        val bond: CompletableDeferred<Unit>?
        val cccd: CompletableDeferred<Unit>?
        val shouldEmitDisconnected: Boolean
        synchronized(gattLock) {
            handler.removeCallbacks(mtuSettleRunnable)
            current = gatt
            gatt = null
            commandCharacteristic = null
            eventCharacteristic = null
            negotiatedMtu = V1Contract.MIN_ATT_MTU
            mtuRequestSent = false
            cccdStarted = false
            pendingPairingDevice = null
            connectingDevice = null
            bond = bondWaiter
            bondWaiter = null
            cccd = cccdWaiter
            cccdWaiter = null
            readyWaiter = ready
            ready = null
            writeWaiter = pendingWrite
            pendingWrite = null
            responseWaiter = pendingResponse
            pendingResponse = null
            shouldEmitDisconnected = current != null && disconnectedGeneration != connectionGeneration
            if (shouldEmitDisconnected) disconnectedGeneration = connectionGeneration
        }
        unregisterBondReceiver()
        unregisterPairingReceiver()
        readyWaiter?.cancel()
        writeWaiter?.cancel()
        responseWaiter?.cancel()
        bond?.cancel()
        cccd?.cancel()
        if (current != null) {
            runCatching { current.disconnect() }
            runCatching { current.close() }
        }
        if (shouldEmitDisconnected) emitEvent(V1TransportEvent.Disconnected)
    }

    private fun ensureBondReceiver() {
        if (bondReceiverRegistered) return
        ContextCompat.registerReceiver(
            appContext,
            bondReceiver,
            IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED,
        )
        bondReceiverRegistered = true
    }

    private fun unregisterBondReceiver() {
        if (!bondReceiverRegistered) return
        runCatching { appContext.unregisterReceiver(bondReceiver) }
        bondReceiverRegistered = false
    }

    private fun ensurePairingReceiver() {
        if (pairingReceiverRegistered) return
        val filter = IntentFilter(BluetoothDevice.ACTION_PAIRING_REQUEST).apply {
            priority = 1000
        }
        ContextCompat.registerReceiver(
            appContext,
            pairingReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED,
        )
        pairingReceiverRegistered = true
    }

    private fun unregisterPairingReceiver() {
        if (!pairingReceiverRegistered) return
        runCatching { appContext.unregisterReceiver(pairingReceiver) }
        pairingReceiverRegistered = false
    }

    @SuppressLint("MissingPermission")
    private suspend fun awaitBonded() {
        val emitPairing = synchronized(gattLock) {
            val current = gatt?.device ?: throw V1BleException("v1 BLE is not connected")
            if (current.bondState == BluetoothDevice.BOND_BONDED) {
                return
            }
            pendingPairingDevice == null
        }
        val waiter = CompletableDeferred<Unit>()
        synchronized(gattLock) { bondWaiter = waiter }
        if (emitPairing) {
            emitEvent(V1TransportEvent.PairingRequired(null))
        }
        try {
            waiter.await()
        } finally {
            synchronized(gattLock) {
                if (bondWaiter === waiter) bondWaiter = null
                if (pendingPairingDevice != null && currentBondDeviceMatches(pendingPairingDevice)) {
                    pendingPairingDevice = null
                }
            }
        }
    }

    private fun currentBondDeviceMatches(device: BluetoothDevice?): Boolean =
        device != null && gatt?.device?.address.equals(device.address, ignoreCase = true)

    private suspend fun enableIndicationsLocked() {
        val waiter = CompletableDeferred<Unit>()
        synchronized(gattLock) {
            cccdWaiter = waiter
            cccdStarted = false
        }
        if (!writeCccd()) {
            synchronized(gattLock) { cccdWaiter = null }
            throw V1BleException("CCCD write was rejected")
        }
        synchronized(gattLock) { cccdStarted = true }
        try {
            withTimeout(connectTimeoutMillis) { waiter.await() }
        } catch (error: TimeoutCancellationException) {
            throw V1TimeoutException("CCCD enable timed out", error)
        } finally {
            synchronized(gattLock) {
                if (cccdWaiter === waiter) cccdWaiter = null
            }
        }
    }

    private fun startCccdWrite() {
        synchronized(gattLock) {
            if (cccdStarted) return
            cccdStarted = true
        }
        if (!writeCccd()) {
            val waiter = synchronized(gattLock) {
                cccdStarted = false
                ready
            }
            waiter?.completeExceptionally(V1BleException("CCCD write was rejected"))
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeCccd(): Boolean {
        val (activeGatt, event) = synchronized(gattLock) {
            val current = gatt ?: return false
            val characteristic = eventCharacteristic ?: return false
            current to characteristic
        }
        if (!activeGatt.setCharacteristicNotification(event, true)) return false
        val cccd = event.getDescriptor(CCCD_UUID) ?: return false
        return activeGatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_INDICATION_VALUE) ==
            BluetoothStatusCodes.SUCCESS
    }

    private val bondReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
            val device = intent.getParcelableExtra(
                BluetoothDevice.EXTRA_DEVICE,
                BluetoothDevice::class.java,
            ) ?: return
            val (current, pendingPairing, waiter) = synchronized(gattLock) {
                Triple(gatt?.device, pendingPairingDevice, bondWaiter)
            }
            if (current == null) return
            if (!device.address.equals(current.address, ignoreCase = true)) return
            when (device.bondState) {
                BluetoothDevice.BOND_BONDING -> if (pendingPairing == null) {
                    emitEvent(V1TransportEvent.PairingRequired(null))
                }
                BluetoothDevice.BOND_BONDED -> {
                    waiter?.complete(Unit)
                    emitEvent(V1TransportEvent.Authenticated)
                }
                BluetoothDevice.BOND_NONE -> {
                    waiter?.completeExceptionally(V1BleException("LE Secure Connections pairing failed"))
                    emitEvent(V1TransportEvent.PairingFailed("Pairing failed"))
                }
            }
        }
    }

    private val pairingReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothDevice.ACTION_PAIRING_REQUEST) return
            val device = intent.getParcelableExtra(
                BluetoothDevice.EXTRA_DEVICE,
                BluetoothDevice::class.java,
            ) ?: return
            val current = synchronized(gattLock) { gatt?.device ?: connectingDevice } ?: return
            if (!device.address.equals(current.address, ignoreCase = true)) return
            abortBroadcast()
            val variant = intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, BluetoothDevice.ERROR)
            when (variant) {
                BluetoothDevice.PAIRING_VARIANT_PASSKEY_CONFIRMATION -> {
                    val passkey = intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_KEY, -1)
                        .takeIf { it in 0..999_999 }
                    if (passkey == null) {
                        runCatching { device.setPairingConfirmation(false) }
                        synchronized(gattLock) {
                            pendingPairingDevice = null
                            bondWaiter?.completeExceptionally(
                                V1BleException("Numeric Comparison passkey is missing"),
                            )
                        }
                        emitEvent(V1TransportEvent.PairingFailed("Numeric Comparison passkey is missing"))
                        return
                    }
                    synchronized(gattLock) { pendingPairingDevice = device }
                    emitEvent(V1TransportEvent.PairingRequired(passkey))
                }
                else -> {
                    runCatching { device.setPairingConfirmation(false) }
                    synchronized(gattLock) { bondWaiter }?.completeExceptionally(
                        V1BleException("Unsupported pairing variant $variant"),
                    )
                    emitEvent(
                        V1TransportEvent.PairingFailed("Unsupported pairing variant $variant"),
                    )
                }
            }
        }
    }

    private fun isCurrentGatt(gatt: BluetoothGatt): Boolean =
        synchronized(gattLock) { this.gatt === gatt }

    private val callback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            val (current, readyWaiter, responseWaiter) = synchronized(gattLock) {
                Triple(this@V1BleTransport.gatt, ready, pendingResponse)
            }
            if (current !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS ||
                newState != android.bluetooth.BluetoothProfile.STATE_CONNECTED
            ) {
                val error = V1BleException("BLE connection state status=$status state=$newState")
                readyWaiter?.completeExceptionally(error)
                responseWaiter?.completeExceptionally(error)
                closeGatt()
                return
            }
            if (!gatt.discoverServices()) {
                readyWaiter?.completeExceptionally(V1BleException("service discovery was rejected"))
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (!isCurrentGatt(gatt)) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                synchronized(gattLock) { ready }?.completeExceptionally(
                    V1BleException("service discovery failed: $status"),
                )
                return
            }
            val service = gatt.getService(SERVICE_UUID)
            val command = service?.getCharacteristic(COMMAND_RX_UUID)
            val event = service?.getCharacteristic(SERVER_TX_UUID)
            val requiredCommand = BluetoothGattCharacteristic.PROPERTY_WRITE
            val requiredEvent = BluetoothGattCharacteristic.PROPERTY_INDICATE
            val commandSecure = BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED_MITM
            val eventSecure = BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED_MITM
            val characteristicUuids = service?.characteristics?.map { it.uuid }?.toSet().orEmpty()
            val cccd = event?.getDescriptor(CCCD_UUID)
            if (service == null || command == null || event == null ||
                cccd == null ||
                service.characteristics.size != 2 ||
                COMMAND_RX_UUID !in characteristicUuids ||
                SERVER_TX_UUID !in characteristicUuids ||
                (command.properties and requiredCommand) == 0 ||
                (event.properties and requiredEvent) == 0 ||
                (command.permissions and commandSecure) == 0 ||
                (event.permissions and eventSecure) == 0 ||
                (cccd.permissions and BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED_MITM) == 0
            ) {
                synchronized(gattLock) { ready }?.completeExceptionally(
                    V1BleException("v1 GATT profile is incomplete"),
                )
                return
            }
            synchronized(gattLock) {
                if (this@V1BleTransport.gatt !== gatt) return
                commandCharacteristic = command
                eventCharacteristic = event
                mtuRequestSent = true
            }
            @SuppressLint("MissingPermission")
            if (!gatt.requestMtu(V1Contract.REQUIRED_ATT_MTU)) {
                synchronized(gattLock) { ready }?.completeExceptionally(
                    V1BleException("MTU request was rejected"),
                )
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            var startCccd = false
            var failure: Exception? = null
            synchronized(gattLock) {
                if (this@V1BleTransport.gatt !== gatt) return
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    failure = V1BleException("MTU negotiation failed: $status")
                    return@synchronized
                }
                if (!mtuRequestSent && mtu < V1Contract.REQUIRED_ATT_MTU) return
                if (mtu > negotiatedMtu) negotiatedMtu = mtu
                handler.removeCallbacks(mtuSettleRunnable)
                startCccd = negotiatedMtu >= V1Contract.REQUIRED_ATT_MTU
                if (!startCccd && !cccdStarted) {
                    handler.postDelayed(mtuSettleRunnable, 300L)
                }
            }
            if (failure != null) {
                synchronized(gattLock) { ready }?.completeExceptionally(failure)
                return
            }
            if (startCccd) startCccdWrite()
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            val (current, cccd, readyWaiter) = synchronized(gattLock) {
                Triple(this@V1BleTransport.gatt, cccdWaiter, ready)
            }
            if (current !== gatt || descriptor.uuid != CCCD_UUID) return
            when (status) {
                BluetoothGatt.GATT_SUCCESS -> {
                    cccd?.complete(Unit)
                    readyWaiter?.complete(Unit)
                }
                V1Contract.ATT_INSUFFICIENT_AUTHENTICATION,
                V1Contract.ATT_INSUFFICIENT_ENCRYPTION,
                -> {
                    emitEvent(V1TransportEvent.PairingRequired(null))
                    val error = V1AttException(status, "pairing required (ATT 0x${status.toString(16)})")
                    cccd?.completeExceptionally(error)
                    readyWaiter?.completeExceptionally(error)
                }
                else -> {
                    val error = attException("CCCD write failed", status)
                    cccd?.completeExceptionally(error)
                    readyWaiter?.completeExceptionally(error)
                }
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            val (current, command, write) = synchronized(gattLock) {
                Triple(this@V1BleTransport.gatt, commandCharacteristic, pendingWrite)
            }
            if (current !== gatt || characteristic !== command) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                write?.complete(Unit)
            } else {
                if (status == V1Contract.ATT_INSUFFICIENT_AUTHENTICATION ||
                    status == V1Contract.ATT_INSUFFICIENT_ENCRYPTION
                ) {
                    emitEvent(V1TransportEvent.PairingRequired(null))
                }
                write?.completeExceptionally(attException("command write failed", status))
            }
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            onValue(gatt, characteristic, characteristic.value ?: ByteArray(0))
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            onValue(gatt, characteristic, value)
        }
    }

    private fun onValue(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
    ) {
        val response = synchronized(gattLock) {
            if (this.gatt !== gatt || characteristic !== eventCharacteristic) return
            pendingResponse
        }
        val packet = try {
            V1Codec.decodeResponse(value)
        } catch (error: Throwable) {
            response?.completeExceptionally(error)
            emitEvent(V1TransportEvent.ProtocolError(error.message ?: "invalid Device Link packet"))
            retireForProtocolError()
            return
        }
        emitEvent(V1TransportEvent.PacketReceived(packet))
        if (packet.event) return
        response?.complete(value.copyOf())
    }

    private fun retireForProtocolError() {
        if (!closed.get()) closeGatt()
    }

    @SuppressLint("MissingPermission")
    private fun BluetoothGatt.writeCommand(
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
    ): Boolean = writeCharacteristic(
        characteristic,
        value.copyOf(),
        BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
    ) == BluetoothStatusCodes.SUCCESS

    private companion object {
        fun attStatusOf(error: Throwable): Int? {
            var current: Throwable? = error
            while (current != null) {
                if (current is V1AttException) return current.attStatus
                current = current.cause
            }
            return null
        }

        fun attException(prefix: String, status: Int): Exception = when (status) {
            V1Contract.ATT_INSUFFICIENT_AUTHENTICATION,
            V1Contract.ATT_INSUFFICIENT_ENCRYPTION,
            -> {
                V1AttException(status, "pairing required (ATT 0x${status.toString(16)})")
            }
            V1Contract.ATT_TX_INDICATION_PENDING,
            V1Contract.ATT_CCCD_NOT_ENABLED,
            -> V1AttException(status, "$prefix: ATT 0x${status.toString(16)}")
            else -> V1BleException("$prefix: $status")
        }
        val SERVICE_UUID: UUID = UUID.fromString(V1Contract.SERVICE_UUID)
        val COMMAND_RX_UUID: UUID = UUID.fromString(V1Contract.COMMAND_RX_UUID)
        val SERVER_TX_UUID: UUID = UUID.fromString(V1Contract.SERVER_TX_UUID)
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
