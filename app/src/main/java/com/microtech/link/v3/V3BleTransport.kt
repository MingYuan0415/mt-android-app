package com.microtech.link.v3

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

class V3BleException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Minimal Android GATT adapter for Device Link v3. It deliberately exposes
 * complete value writes/notifications and has no frame reassembly or crypto.
 * Android's system pairing UI owns the passkey exchange; the state machine in
 * V3PairingStateMachine keeps that UI state independent of the wire client.
 */
class V3BleTransport(
    context: Context,
    private val targetAddress: String? = null,
    private val connectTimeoutMillis: Long = 20_000L,
    private val commandTimeoutMillis: Long = 12_000L,
) : V3Transport {
    private val appContext = context.applicationContext
    private val bluetoothManager = appContext.getSystemService(BluetoothManager::class.java)
        ?: throw V3BleException("Bluetooth manager is unavailable")
    private val adapter = bluetoothManager.adapter
        ?: throw V3BleException("Bluetooth adapter is unavailable")
    private val operationMutex = Mutex()
    private val mutableEvents = MutableSharedFlow<V3TransportEvent>(extraBufferCapacity = 32)
    override val events: Flow<V3TransportEvent> = mutableEvents.asSharedFlow()

    private val closed = AtomicBoolean(false)
    private var gatt: BluetoothGatt? = null
    private var commandCharacteristic: BluetoothGattCharacteristic? = null
    private var eventCharacteristic: BluetoothGattCharacteristic? = null
    private var ready: CompletableDeferred<Unit>? = null
    private var pendingWrite: CompletableDeferred<Unit>? = null
    private var pendingResponse: CompletableDeferred<ByteArray>? = null
    private var scanner: BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null

    override suspend fun connect() = operationMutex.withLock {
        check(!closed.get()) { "v3 BLE transport is closed" }
        if (gatt != null && ready == null) return@withLock
        if (gatt != null && ready?.isCompleted == true) return@withLock

        val device = targetAddress?.let {
            runCatching { adapter.getRemoteDevice(it) }
                .getOrElse { throw V3BleException("invalid BLE address", it) }
        } ?: scanForDevice()
        val connected = CompletableDeferred<Unit>()
        ready = connected
        mutableEvents.tryEmit(V3TransportEvent.PairingRequired(null))
        @SuppressLint("MissingPermission")
        val created = device.connectGatt(
            appContext,
            false,
            callback,
            BluetoothDevice.TRANSPORT_LE,
        )
        gatt = created ?: throw V3BleException("connectGatt returned null")
        try {
            withTimeout(connectTimeoutMillis) { connected.await() }
            mutableEvents.tryEmit(V3TransportEvent.Connected)
        } catch (error: Throwable) {
            closeGatt()
            throw if (error is CancellationException) error else V3BleException(
                "v3 BLE connection failed",
                error,
            )
        }
    }

    override suspend fun exchange(request: ByteArray): ByteArray = operationMutex.withLock {
        require(request.size in V3Contract.REQUEST_HEADER_BYTES..V3Contract.MAX_VALUE_BYTES) {
            "request length outside v3 value budget"
        }
        val activeGatt = gatt ?: throw V3BleException("v3 BLE is not connected")
        val characteristic = commandCharacteristic
            ?: throw V3BleException("v3 command characteristic is unavailable")
        val response = CompletableDeferred<ByteArray>()
        val write = CompletableDeferred<Unit>()
        pendingResponse = response
        pendingWrite = write
        try {
            @SuppressLint("MissingPermission")
            val accepted = activeGatt.setCharacteristicValueAndWrite(characteristic, request)
            if (!accepted) throw V3BleException("command write was rejected by Android")
            withTimeout(commandTimeoutMillis) {
                write.await()
                response.await()
            }
        } catch (error: Throwable) {
            if (!response.isCompleted) response.completeExceptionally(error)
            throw if (error is CancellationException) error else V3BleException(
                "v3 BLE command exchange failed",
                error,
            )
        } finally {
            if (pendingResponse === response) pendingResponse = null
            if (pendingWrite === write) pendingWrite = null
        }
    }

    override suspend fun disconnect() = operationMutex.withLock {
        closeGatt()
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            stopScan()
            closeGatt()
        }
    }

    private suspend fun scanForDevice(): BluetoothDevice = withTimeout(connectTimeoutMillis) {
        suspendCancellableCoroutine { continuation ->
            val scanner = adapter.bluetoothLeScanner
                ?: run {
                    continuation.resumeWithException(V3BleException("BLE scanner unavailable"))
                    return@suspendCancellableCoroutine
                }
            val callback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    val name = result.scanRecord?.deviceName
                    if (name?.startsWith("MT") == true ||
                        result.scanRecord?.serviceUuids?.any { it.uuid == SERVICE_UUID } == true
                    ) {
                        stopScan(scanner, this)
                        if (continuation.isActive) continuation.resume(result.device)
                    }
                }

                override fun onScanFailed(errorCode: Int) {
                    stopScan(scanner, this)
                    if (continuation.isActive) continuation.resumeWithException(
                        V3BleException("BLE scan failed: $errorCode"),
                    )
                }
            }
            this@V3BleTransport.scanner = scanner
            this@V3BleTransport.scanCallback = callback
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
        val current = gatt
        gatt = null
        commandCharacteristic = null
        eventCharacteristic = null
        ready?.cancel()
        ready = null
        pendingWrite?.cancel()
        pendingWrite = null
        pendingResponse?.cancel()
        pendingResponse = null
        if (current != null) {
            runCatching { current.disconnect() }
            runCatching { current.close() }
        }
        mutableEvents.tryEmit(V3TransportEvent.Disconnected)
    }

    private val callback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (this@V3BleTransport.gatt !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS ||
                newState != android.bluetooth.BluetoothProfile.STATE_CONNECTED
            ) {
                val error = V3BleException("BLE connection state status=$status state=$newState")
                ready?.completeExceptionally(error)
                pendingResponse?.completeExceptionally(error)
                closeGatt()
                return
            }
            if (!gatt.discoverServices()) {
                ready?.completeExceptionally(V3BleException("service discovery was rejected"))
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (this@V3BleTransport.gatt !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                ready?.completeExceptionally(V3BleException("service discovery failed: $status"))
                return
            }
            val service = gatt.getService(SERVICE_UUID)
            val command = service?.getCharacteristic(COMMAND_RX_UUID)
            val event = service?.getCharacteristic(EVENT_TX_UUID)
            val requiredCommand = BluetoothGattCharacteristic.PROPERTY_WRITE
            val requiredEvent = BluetoothGattCharacteristic.PROPERTY_NOTIFY
            if (service == null || command == null || event == null ||
                command.properties and requiredCommand == 0 ||
                event.properties and requiredEvent == 0
            ) {
                ready?.completeExceptionally(V3BleException("v3 GATT profile is incomplete"))
                return
            }
            commandCharacteristic = command
            eventCharacteristic = event
            @SuppressLint("MissingPermission")
            if (!gatt.requestMtu(V3Contract.MIN_ATT_MTU)) {
                ready?.completeExceptionally(V3BleException("MTU request was rejected"))
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (this@V3BleTransport.gatt !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                ready?.completeExceptionally(V3BleException("MTU negotiation failed: $status"))
                return
            }
            try {
                requireV3Mtu(mtu)
                val event = eventCharacteristic
                    ?: throw V3BleException("event characteristic is unavailable")
                @SuppressLint("MissingPermission")
                if (!gatt.setCharacteristicNotification(event, true)) {
                    throw V3BleException("notification registration was rejected")
                }
                val cccd = event.getDescriptor(CCCD_UUID)
                    ?: throw V3BleException("event CCCD is unavailable")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @SuppressLint("MissingPermission")
                if (!gatt.writeDescriptor(cccd)) {
                    throw V3BleException("CCCD write was rejected")
                }
            } catch (error: Throwable) {
                ready?.completeExceptionally(error)
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            if (this@V3BleTransport.gatt !== gatt || descriptor.uuid != CCCD_UUID) return
            if (status == BluetoothGatt.GATT_SUCCESS) ready?.complete(Unit)
            else ready?.completeExceptionally(V3BleException("CCCD write failed: $status"))
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (this@V3BleTransport.gatt !== gatt || characteristic !== commandCharacteristic) return
            if (status == BluetoothGatt.GATT_SUCCESS) pendingWrite?.complete(Unit)
            else pendingWrite?.completeExceptionally(V3BleException("command write failed: $status"))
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
        if (this@V3BleTransport.gatt !== gatt || characteristic !== eventCharacteristic) return
        val packet = try {
            V3Codec.decodeResponse(value)
        } catch (error: Throwable) {
            pendingResponse?.completeExceptionally(error)
            return
        }
        mutableEvents.tryEmit(V3TransportEvent.PacketReceived(packet))
        if (packet.event) return
        pendingResponse?.complete(value.copyOf())
    }

    private fun BluetoothGatt.setCharacteristicValueAndWrite(
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
    ): Boolean {
        characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        characteristic.value = value.copyOf()
        @SuppressLint("MissingPermission")
        return writeCharacteristic(characteristic)
    }

    private companion object {
        val SERVICE_UUID: UUID = UUID.fromString(V3Contract.SERVICE_UUID)
        val COMMAND_RX_UUID: UUID = UUID.fromString(V3Contract.COMMAND_RX_UUID)
        val EVENT_TX_UUID: UUID = UUID.fromString(V3Contract.EVENT_TX_UUID)
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
