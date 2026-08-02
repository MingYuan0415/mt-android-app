package com.microtech.provisioning

import android.annotation.SuppressLint
import android.Manifest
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
import android.content.Context
import android.content.pm.PackageManager
import android.os.ParcelUuid
import androidx.annotation.RequiresPermission
import com.espressif.provisioning.security.Security2
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.charset.StandardCharsets
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class BleProvisioningTransport(context: Context) : ProvisioningTransport {
    private val appContext = context.applicationContext
    private val bluetoothManager = appContext.getSystemService(BluetoothManager::class.java)
    private val lifecycleMutex = Mutex()
    private val operationMutex = Mutex()
    private val mutableConnectionState = MutableStateFlow(TransportConnectionState.DISCONNECTED)
    private val mutableNotifications = MutableSharedFlow<ByteArray>(extraBufferCapacity = 16)

    override val connectionState = mutableConnectionState.asStateFlow()
    override val notifications = mutableNotifications.asSharedFlow()
    private var negotiatedMtu: Int = DEFAULT_ATT_MTU
        private set

    private var activeGatt: BluetoothGatt? = null
    private var security: Security2? = null
    private var protoVersionCharacteristic: BluetoothGattCharacteristic? = null
    private var sessionCharacteristic: BluetoothGattCharacteristic? = null
    private var businessCharacteristic: BluetoothGattCharacteristic? = null
    private var eventsCharacteristic: BluetoothGattCharacteristic? = null

    @Volatile private var connectionDeferred: CompletableDeferred<BluetoothGatt>? = null
    @Volatile private var mtuDeferred: CompletableDeferred<Int>? = null
    @Volatile private var servicesDeferred: CompletableDeferred<Unit>? = null
    @Volatile private var writeDeferred: CompletableDeferred<Unit>? = null
    @Volatile private var readDeferred: CompletableDeferred<ByteArray>? = null
    @Volatile private var descriptorDeferred: CompletableDeferred<Unit>? = null

    @RequiresPermission(allOf = [Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT])
    override suspend fun connect(
        bootstrap: ProvisioningBootstrap,
    ): TransportDiscovery = lifecycleMutex.withLock {
        requireBluetoothPermissions()
        disconnectInternal()
        try {
            val adapter = bluetoothManager.adapter
                ?: throw IllegalStateException("Bluetooth is not supported")
            if (!adapter.isEnabled) throw ProvisioningConnectionException.BluetoothDisabled()

            mutableConnectionState.value = TransportConnectionState.SCANNING
            val device = scanForDevice(adapter, bootstrap)
            mutableConnectionState.value = TransportConnectionState.CONNECTING
            val gatt = connectGatt(device)
            mutableConnectionState.value = TransportConnectionState.NEGOTIATING
            negotiateMtu(gatt)
            discoverService(gatt)
            bindCharacteristics(gatt)
            val version = validateProtocolVersion()

            mutableConnectionState.value = TransportConnectionState.AUTHENTICATING
            establishSecurity(bootstrap)
            mutableConnectionState.value = TransportConnectionState.CONNECTED
            TransportDiscovery(
                negotiatedMtu = negotiatedMtu,
                encryptedEventsAdvertised = version.encryptedEvents,
                eventCharacteristicPresent = eventsCharacteristic != null,
            )
        } catch (error: Throwable) {
            disconnectInternal()
            throw if (error is SecurityException) {
                ProvisioningConnectionException.PermissionDenied(error)
            } else {
                error
            }
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    override suspend fun enableNotifications(): Boolean = operationMutex.withLock {
        if (negotiatedMtu < ProvisioningConstants.MINIMUM_EVENT_MTU) {
            return@withLock false
        }
        val gatt = activeGatt ?: return@withLock false
        val characteristic = eventsCharacteristic ?: return@withLock false
        val descriptor = characteristic.getDescriptor(ProvisioningConstants.CLIENT_CONFIGURATION_UUID)
            ?: return@withLock false
        if (!gatt.setCharacteristicNotification(characteristic, true)) {
            return@withLock false
        }

        val deferred = CompletableDeferred<Unit>()
        descriptorDeferred = deferred
        val result = gatt.writeDescriptor(
            descriptor,
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE,
        )
        if (result != BluetoothStatusCodes.SUCCESS) {
            descriptorDeferred = null
            return@withLock false
        }
        try {
            withTimeout(COMMAND_TIMEOUT_MS) { deferred.await() }
            true
        } finally {
            descriptorDeferred = null
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    override suspend fun exchange(request: ByteArray): ByteArray = operationMutex.withLock {
        check(mutableConnectionState.value == TransportConnectionState.CONNECTED) {
            "Provisioning transport is not connected"
        }
        val activeSecurity = security ?: error("Security 2 session is not established")
        val encrypted = requireNotNull(activeSecurity.encrypt(request)) {
            "Security 2 request encryption failed"
        }
        try {
            val encryptedResponse = rawExchangeLocked(
                businessCharacteristic ?: error("Business endpoint is unavailable"),
                encrypted,
            )
            try {
                requireNotNull(activeSecurity.decrypt(encryptedResponse)) {
                    "Security 2 response decryption failed"
                }
            } finally {
                encryptedResponse.fill(0)
            }
        } finally {
            encrypted.fill(0)
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    override suspend fun disconnect() = lifecycleMutex.withLock {
        disconnectInternal()
    }

    @SuppressLint("MissingPermission")
    @RequiresPermission(
        allOf = [Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT],
    )
    private suspend fun scanForDevice(
        adapter: BluetoothAdapter,
        bootstrap: ProvisioningBootstrap,
    ): BluetoothDevice = withTimeoutOrNull(SCAN_TIMEOUT_MS) {
        suspendCancellableCoroutine<BluetoothDevice> { continuation ->
            val scanner = adapter.bluetoothLeScanner
                ?: run {
                    continuation.resumeWithException(IllegalStateException("BLE scanner is unavailable"))
                    return@suspendCancellableCoroutine
                }
            val callback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    if (!continuation.isActive) return
                    runCatching { scanner.stopScan(this) }
                    continuation.resume(result.device)
                }

                override fun onScanFailed(errorCode: Int) {
                    if (continuation.isActive) {
                        runCatching { scanner.stopScan(this) }
                        continuation.resumeWithException(
                            IllegalStateException("BLE scan failed with code $errorCode"),
                        )
                    }
                }
            }
            val filter = ScanFilter.Builder()
                .setDeviceName(bootstrap.deviceName)
                .setServiceUuid(ParcelUuid(ProvisioningConstants.SERVICE_UUID))
                .build()
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            scanner.startScan(listOf(filter), settings, callback)
            continuation.invokeOnCancellation { runCatching { scanner.stopScan(callback) } }
        }
    } ?: throw ProvisioningConnectionException.DeviceNotFound()

    private fun requireBluetoothPermissions() {
        if (appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) !=
            PackageManager.PERMISSION_GRANTED ||
            appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw ProvisioningConnectionException.PermissionDenied()
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun connectGatt(device: BluetoothDevice): BluetoothGatt {
        val deferred = CompletableDeferred<BluetoothGatt>()
        connectionDeferred = deferred
        val gatt = device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        activeGatt = gatt
        return try {
            withTimeout(CONNECT_TIMEOUT_MS) { deferred.await() }
        } finally {
            connectionDeferred = null
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun negotiateMtu(gatt: BluetoothGatt) {
        val deferred = CompletableDeferred<Int>()
        mtuDeferred = deferred
        negotiatedMtu = if (gatt.requestMtu(REQUESTED_MTU)) {
            try {
                withTimeout(COMMAND_TIMEOUT_MS) { deferred.await() }
            } catch (_: TimeoutCancellationException) {
                DEFAULT_ATT_MTU
            } finally {
                mtuDeferred = null
            }
        } else {
            mtuDeferred = null
            DEFAULT_ATT_MTU
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun discoverService(gatt: BluetoothGatt) {
        val deferred = CompletableDeferred<Unit>()
        servicesDeferred = deferred
        check(gatt.discoverServices()) { "Unable to start BLE service discovery" }
        try {
            withTimeout(COMMAND_TIMEOUT_MS) { deferred.await() }
        } finally {
            servicesDeferred = null
        }
    }

    private fun bindCharacteristics(gatt: BluetoothGatt) {
        val service = gatt.getService(ProvisioningConstants.SERVICE_UUID)
            ?: error("MicroTech provisioning service is unavailable")
        protoVersionCharacteristic = service.getCharacteristic(ProvisioningConstants.PROTO_VERSION_UUID)
            ?: error("Protocol version endpoint is unavailable")
        sessionCharacteristic = service.getCharacteristic(ProvisioningConstants.SESSION_UUID)
            ?: error("Security session endpoint is unavailable")
        businessCharacteristic = service.getCharacteristic(ProvisioningConstants.BUSINESS_UUID)
            ?: error("Business endpoint is unavailable")
        eventsCharacteristic = service.getCharacteristic(ProvisioningConstants.EVENTS_UUID)
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun validateProtocolVersion(): ProtoVersionAdvertisement {
        val response = operationMutex.withLock {
            rawExchangeLocked(
                protoVersionCharacteristic ?: error("Protocol version endpoint is unavailable"),
                "ESP".toByteArray(StandardCharsets.US_ASCII),
            )
        }
        return try {
            try {
                ProtoVersionParser.parse(response.toString(StandardCharsets.UTF_8))
            } catch (_: IllegalArgumentException) {
                throw ProvisioningCompatibilityException.UnsupportedProtocol()
            }
        } finally {
            response.fill(0)
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun establishSecurity(bootstrap: ProvisioningBootstrap) {
        val proof = bootstrap.proofCopy()
        val password = proof.toString(StandardCharsets.US_ASCII)
        proof.fill(0)
        val candidate = Security2(bootstrap.username, password, SECURITY_PATCH_VERSION)
        var response: ByteArray? = null
        while (true) {
            val previousResponse = response
            response = null
            val request = try {
                candidate.getNextRequestInSession(previousResponse)
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                throw ProvisioningConnectionException.SecurityAuthentication(error)
            } finally {
                previousResponse?.fill(0)
            }
            if (request == null) break
            response = try {
                operationMutex.withLock {
                    rawExchangeLocked(
                        sessionCharacteristic ?: error("Security session endpoint is unavailable"),
                        request,
                    )
                }
            } finally {
                request.fill(0)
            }
        }
        security = candidate
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun rawExchangeLocked(
        characteristic: BluetoothGattCharacteristic,
        payload: ByteArray,
    ): ByteArray {
        val gatt = activeGatt ?: error("BLE connection is unavailable")
        val write = CompletableDeferred<Unit>()
        writeDeferred = write
        val result = gatt.writeCharacteristic(
            characteristic,
            payload,
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
        )
        if (result != BluetoothStatusCodes.SUCCESS) {
            writeDeferred = null
            error("Unable to start BLE characteristic write: $result")
        }
        try {
            withTimeout(COMMAND_TIMEOUT_MS) { write.await() }
        } finally {
            writeDeferred = null
        }

        val read = CompletableDeferred<ByteArray>()
        readDeferred = read
        check(gatt.readCharacteristic(characteristic)) {
            readDeferred = null
            "Unable to start BLE characteristic read"
        }
        return try {
            withTimeout(COMMAND_TIMEOUT_MS) { read.await() }
        } finally {
            readDeferred = null
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private fun disconnectInternal() {
        val error = IllegalStateException("BLE connection closed")
        failPending(error)
        security = null
        protoVersionCharacteristic = null
        sessionCharacteristic = null
        businessCharacteristic = null
        eventsCharacteristic = null
        negotiatedMtu = DEFAULT_ATT_MTU
        val gatt = activeGatt
        activeGatt = null
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        mutableConnectionState.value = TransportConnectionState.DISCONNECTED
    }

    private fun failPending(error: Throwable) {
        connectionDeferred?.completeExceptionally(error)
        mtuDeferred?.completeExceptionally(error)
        servicesDeferred?.completeExceptionally(error)
        writeDeferred?.completeExceptionally(error)
        readDeferred?.completeExceptionally(error)
        descriptorDeferred?.completeExceptionally(error)
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (gatt !== activeGatt) return
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                connectionDeferred?.complete(gatt)
                return
            }
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                security = null
                mutableConnectionState.value = TransportConnectionState.DISCONNECTED
                failPending(IllegalStateException("BLE disconnected with status $status"))
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (gatt !== activeGatt) return
            mtuDeferred?.complete(if (status == BluetoothGatt.GATT_SUCCESS) mtu else DEFAULT_ATT_MTU)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (gatt !== activeGatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                servicesDeferred?.complete(Unit)
            } else {
                servicesDeferred?.completeExceptionally(
                    IllegalStateException("BLE service discovery failed with status $status"),
                )
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (gatt !== activeGatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                writeDeferred?.complete(Unit)
            } else {
                writeDeferred?.completeExceptionally(
                    IllegalStateException("BLE write failed with status $status"),
                )
            }
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            if (gatt !== activeGatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                readDeferred?.complete(value.copyOf())
            } else {
                readDeferred?.completeExceptionally(
                    IllegalStateException("BLE read failed with status $status"),
                )
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            if (gatt !== activeGatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                descriptorDeferred?.complete(Unit)
            } else {
                descriptorDeferred?.completeExceptionally(
                    IllegalStateException("BLE descriptor write failed with status $status"),
                )
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (gatt !== activeGatt) return
            if (characteristic.uuid == ProvisioningConstants.EVENTS_UUID) {
                mutableNotifications.tryEmit(value.copyOf())
            }
        }
    }

    private companion object {
        const val SECURITY_PATCH_VERSION = 1
        const val DEFAULT_ATT_MTU = 23
        const val REQUESTED_MTU = 517
        const val SCAN_TIMEOUT_MS = 15_000L
        const val CONNECT_TIMEOUT_MS = 15_000L
        const val COMMAND_TIMEOUT_MS = 10_000L
    }
}
