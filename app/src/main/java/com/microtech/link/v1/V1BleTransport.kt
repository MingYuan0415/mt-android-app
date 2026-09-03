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
import android.os.SystemClock
import android.util.Log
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
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.selects.select

class V1BleException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Starts Android's public bonding flow. Never performs pairing confirmation. */
fun interface BondStarter {
    @SuppressLint("MissingPermission")
    fun startBond(device: BluetoothDevice): Boolean
}

@SuppressLint("MissingPermission")
private fun startAndroidBond(device: BluetoothDevice): Boolean = device.createBond()

internal fun redactBluetoothAddress(address: String): String =
    if (address.length <= 5) "****" else "**:**:**:" + address.takeLast(5)

internal fun shouldStartBond(bondState: Int, alreadyAttempted: Boolean): Boolean =
    !alreadyAttempted && bondState == BluetoothDevice.BOND_NONE

internal fun pairingFailureAfterAuthenticatedAccess(
    bonded: Boolean,
    attStatus: Int?,
): V1PairingFailureReason? = if (bonded &&
    (attStatus == V1Contract.ATT_INSUFFICIENT_AUTHENTICATION ||
        attStatus == V1Contract.ATT_INSUFFICIENT_ENCRYPTION)
) {
    V1PairingFailureReason.STALE_BOND
} else {
    null
}

private val V1_SERVICE_UUID_LE = "316a7b2f4c9c049c444ff665108c2a8f"
    .chunked(2)
    .map { it.toInt(16).toByte() }
    .toByteArray()

internal fun advertisesCompleteV1Service(raw: ByteArray): Boolean {
    var offset = 0
    var found = false
    while (offset < raw.size) {
        val length = raw[offset].toInt() and 0xff
        if (length == 0) break
        val end = offset + 1 + length
        if (length < 1 || end > raw.size) return false
        val type = raw[offset + 1].toInt() and 0xff
        if (type == 0x07) {
            val dataStart = offset + 2
            val dataLength = length - 1
            if (dataLength % 16 != 0) return false
            var uuidOffset = dataStart
            while (uuidOffset < end) {
                if (raw.copyOfRange(uuidOffset, uuidOffset + 16).contentEquals(V1_SERVICE_UUID_LE)) {
                    found = true
                }
                uuidOffset += 16
            }
        }
        offset = end
    }
    return found
}

/**
 * Snapshot of the discoverable parts of the v1 GATT profile.
 *
 * Android does not expose the server's characteristic/descriptor security
 * permissions in a way that can be used as a reliable remote-profile check.
 * Security is therefore validated by the protected ATT operations below.
 */
internal data class V1GattProfileSnapshot(
    val targetServiceCount: Int,
    val serviceUuid: UUID?,
    val characteristicUuids: List<UUID>,
    val commandUuid: UUID?,
    val commandProperties: Int?,
    val eventUuid: UUID?,
    val eventProperties: Int?,
    val cccdUuid: UUID?,
)

internal fun validateV1GattProfile(profile: V1GattProfileSnapshot): String? {
    if (profile.targetServiceCount != 1) {
        return "应当只有一个 v1 service，实际发现 ${profile.targetServiceCount} 个"
    }
    if (profile.serviceUuid != UUID.fromString(V1Contract.SERVICE_UUID)) {
        return "service UUID 不匹配"
    }
    if (profile.characteristicUuids.size != 2 ||
        profile.characteristicUuids.toSet() != setOf(
            UUID.fromString(V1Contract.COMMAND_RX_UUID),
            UUID.fromString(V1Contract.SERVER_TX_UUID),
        )
    ) {
        return "v1 characteristic UUID 或数量不匹配"
    }
    if (profile.commandUuid != UUID.fromString(V1Contract.COMMAND_RX_UUID) ||
        profile.commandProperties?.and(BluetoothGattCharacteristic.PROPERTY_WRITE) !=
            BluetoothGattCharacteristic.PROPERTY_WRITE
    ) {
        return "命令 characteristic 不支持 Write Request"
    }
    if (profile.eventUuid != UUID.fromString(V1Contract.SERVER_TX_UUID) ||
        profile.eventProperties?.and(BluetoothGattCharacteristic.PROPERTY_INDICATE) !=
            BluetoothGattCharacteristic.PROPERTY_INDICATE
    ) {
        return "server_tx characteristic 不支持 Indicate"
    }
    if (profile.cccdUuid != UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")) {
        return "缺少认证 indication 的 CCCD，或其 UUID 错误"
    }
    return null
}

/** Reliable broadcast hub with latest-only coalescing for WIFI_STATUS events. */
internal class TransportEventHub(
    private val onOverflow: (V1TransportEvent) -> Unit = {},
) {
    private companion object {
        const val MAX_QUEUED_EVENTS = 256
    }

    private class Subscriber {
        val signal = Channel<Unit>(Channel.CONFLATED)
        val queue = ArrayDeque<V1TransportEvent>()
        val emergency = ArrayDeque<V1TransportEvent>(1)
    }

    private val lock = Any()
    private val subscribers = LinkedHashSet<Subscriber>()
    private val pending = ArrayDeque<V1TransportEvent>()
    private var pendingWifi: V1TransportEvent? = null
    private var pendingEmergency: V1TransportEvent? = null
    private var closed = false
    private var overflowConnection: V1ConnectionIdentity? = null
    private val overflowedConnections = LinkedHashSet<V1ConnectionIdentity>()

    val events: Flow<V1TransportEvent> = flow {
        val subscriber = Subscriber()
        synchronized(lock) {
            subscriber.queue.addAll(pending)
            pendingWifi?.let { subscriber.queue.addLast(it) }
            pendingEmergency?.let { subscriber.emergency.addLast(it) }
            pending.clear()
            pendingWifi = null
            pendingEmergency = null
            if (closed) {
                subscriber.signal.close()
            } else {
                subscribers += subscriber
            }
        }
        if (subscriber.queue.isNotEmpty() || subscriber.emergency.isNotEmpty()) {
            subscriber.signal.trySend(Unit)
        }
        try {
            while (true) {
                val event = receiveNext(subscriber) ?: break
                emit(event)
            }
        } finally {
            synchronized(lock) { subscribers -= subscriber }
            subscriber.signal.close()
        }
    }

    fun emit(event: V1TransportEvent) {
        var rejected: V1TransportEvent? = null
        val targets = synchronized(lock) {
            if (closed) return@synchronized emptyList<Subscriber>()
            val overflowed = overflowConnection
            if (overflowed != null) {
                if (event is V1TransportEvent.Disconnected &&
                    event.connection == overflowed &&
                    event.reason == V1DisconnectReason.EVENT_OVERFLOW
                ) {
                    if (pendingWifi?.connection == event.connection) pendingWifi = null
                    if (subscribers.isEmpty()) pendingEmergency = event
                    else subscribers.forEach {
                        it.queue.removeAll { queued ->
                            queued.isWifiStatusEvent() && queued.connection == event.connection
                        }
                        if (it.emergency.isEmpty()) it.emergency.addLast(event)
                    }
                    overflowConnection = null
                    return@synchronized subscribers.toList()
                }
                if (event.connection == overflowed) return@synchronized emptyList<Subscriber>()
            }
            if (event.connection in overflowedConnections) return@synchronized emptyList<Subscriber>()
            if (event is V1TransportEvent.Disconnected) {
                if (pendingWifi?.connection == event.connection) pendingWifi = null
            }
            if (subscribers.isEmpty()) {
                if (event.isWifiStatusEvent()) {
                    pendingWifi = event
                } else if (pending.size < MAX_QUEUED_EVENTS) {
                    pending.addLast(event)
                } else {
                    overflowConnection = event.connection
                    rememberOverflowed(event.connection)
                    rejected = event
                }
                return@synchronized emptyList<Subscriber>()
            }
            val targets = subscribers.toList()
            if (!event.isWifiStatusEvent() && targets.any { it.queue.size >= MAX_QUEUED_EVENTS }) {
                overflowConnection = event.connection
                rememberOverflowed(event.connection)
                rejected = event
                return@synchronized emptyList<Subscriber>()
            }
            targets.onEach { subscriber ->
                if (event.isWifiStatusEvent()) {
                    subscriber.queue.removeAll {
                        it.isWifiStatusEvent() && it.connection == event.connection
                    }
                } else if (event is V1TransportEvent.Disconnected) {
                    subscriber.queue.removeAll {
                        it.isWifiStatusEvent() && it.connection == event.connection
                    }
                }
                subscriber.queue.addLast(event)
            }
        }
        if (rejected != null) {
            onOverflow(checkNotNull(rejected))
            return
        }
        targets.forEach { it.signal.trySend(Unit) }
    }

    fun close() {
        val targets = synchronized(lock) {
            if (closed) return
            closed = true
            overflowedConnections.clear()
            subscribers.toList()
        }
        targets.forEach { it.signal.close() }
    }

    private fun V1TransportEvent.isWifiStatusEvent(): Boolean =
        this is V1TransportEvent.PacketReceived && packet.event &&
            packet.requestId == V1Contract.WIFI_STATUS

    private fun rememberOverflowed(connection: V1ConnectionIdentity) {
        overflowedConnections += connection
        if (overflowedConnections.size > 32) {
            overflowedConnections.remove(overflowedConnections.first())
        }
    }

    private suspend fun receiveNext(subscriber: Subscriber): V1TransportEvent? {
        while (true) {
            synchronized(lock) {
                if (subscriber.queue.isNotEmpty()) return subscriber.queue.removeFirst()
                if (subscriber.emergency.isNotEmpty()) return subscriber.emergency.removeFirst()
                if (closed) return null
            }
            if (subscriber.signal.receiveCatching().isClosed) {
                synchronized(lock) {
                    if (subscriber.queue.isEmpty() && subscriber.emergency.isEmpty()) return null
                }
            }
        }
    }
}

internal class V1OwnedWriteValue(source: ByteArray) {
    val bytes: ByteArray = source.copyOf()

    fun clear() {
        bytes.fill(0)
    }
}

internal fun <T> completeWaiterForClose(
    waiter: CompletableDeferred<T>?,
    failure: Throwable,
) {
    // TimeoutCancellationException is an internal deadline signal. Expose it
    // as a domain failure to waiters; only caller-driven cancellation should
    // cancel their coroutine.
    if (failure is CancellationException && failure !is TimeoutCancellationException) {
        waiter?.cancel(failure)
    }
    else waiter?.completeExceptionally(failure)
}

private data class PendingExchange(
    val opcode: Int,
    val requestId: Int,
    val writeWaiter: CompletableDeferred<Unit>,
    val responseWaiter: CompletableDeferred<ByteArray>,
) {
    var writeValue: V1OwnedWriteValue? = null

    fun clearWriteValue() {
        writeValue?.clear()
        writeValue = null
    }
}

internal fun responseCorrelationError(packet: V1Packet, opcode: Int, requestId: Int): String? = when {
    packet.event -> "事件数据包不能完成命令交换"
    packet.opcode != (opcode or V1Contract.RESPONSE_OPCODE_MASK) ->
        "响应 opcode 不匹配：期望 0x${(opcode or V1Contract.RESPONSE_OPCODE_MASK).toString(16)}，" +
            "实际收到 0x${packet.opcode.toString(16)}"
    packet.requestId != requestId ->
        "响应 request ID 不匹配：期望 $requestId，实际收到 ${packet.requestId}"
    else -> null
}

internal suspend fun awaitReadyOrPairing(
    ready: CompletableDeferred<Unit>,
    pairingStarted: CompletableDeferred<Unit>,
    timeoutMillis: Long,
): Boolean = withTimeout(timeoutMillis) {
    select {
        ready.onAwait { false }
        pairingStarted.onAwait { true }
    }
}

internal fun remainingPairingTimeout(nowMillis: Long, deadlineMillis: Long): Long =
    (deadlineMillis - nowMillis).coerceAtLeast(1L)

internal fun canReuseV1Connection(
    current: V1ConnectionIdentity?,
    requestedAddress: String,
    hasGatt: Boolean,
    ready: Boolean,
): Boolean = current != null && hasGatt && ready &&
    current.address.equals(requestedAddress, ignoreCase = true)

/**
 * Minimal Android GATT adapter for Device Link v1. It deliberately exposes
 * complete value writes/indications and has no frame reassembly or crypto.
 * Numeric Comparison is completed by the Android system pairing UI and the
 * device's local confirmation control. This app may start the public bonding
 * flow once, then only observes bond state; it does not intercept pairing
 * broadcasts or call privileged confirmation APIs.
 */
class V1BleTransport(
    context: Context,
    private val discoveryMillis: Long = 3_000L,
    private val connectTimeoutMillis: Long = 20_000L,
    private val pairingTimeoutMillis: Long = 120_000L,
    private val commandTimeoutMillis: Long = 12_000L,
    private val bondStarter: BondStarter = BondStarter(::startAndroidBond),
    private val elapsedRealtime: () -> Long = { SystemClock.elapsedRealtime() },
) : V1Transport {
    private val appContext = context.applicationContext
    private val bluetoothManager = appContext.getSystemService(BluetoothManager::class.java)
        ?: throw V1BleException("Bluetooth 管理器不可用")
    private val adapter = bluetoothManager.adapter
        ?: throw V1BleException("Bluetooth 适配器不可用")
    private val operationMutex = Mutex()
    private val gattLock = Any()
    private val receiverLock = Any()
    private val eventHub = TransportEventHub(::handleEventQueueOverflow)
    override val events: Flow<V1TransportEvent> = eventHub.events
    override val attMtu: Int get() = synchronized(gattLock) { negotiatedMtu }
    override val pairingInProgress: Boolean get() = synchronized(gattLock) { pairingActive }

    private val closed = AtomicBoolean(false)
    private var gatt: BluetoothGatt? = null
    private var commandCharacteristic: BluetoothGattCharacteristic? = null
    private var eventCharacteristic: BluetoothGattCharacteristic? = null
    private var ready: CompletableDeferred<Unit>? = null
    private var pendingExchange: PendingExchange? = null
    private var scanner: BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null
    private var abortActiveScan: (() -> Unit)? = null
    private var negotiatedMtu = V1Contract.MIN_ATT_MTU
    private var mtuRequestSent = false
    private var cccdStarted = false
    private var bondReceiverRegistered = false
    private var pairingActive = false
    private var pairingStartedWaiter: CompletableDeferred<Unit>? = null
    private var bondWaiter: CompletableDeferred<Unit>? = null
    private var cccdWaiter: CompletableDeferred<Unit>? = null
    private var pairingDeadlineMillis: Long? = null
    private var connectionGeneration = 0L
    private var disconnectedGeneration = -1L
    private var authenticatedGeneration = -1L
    private var connectedGeneration = -1L
    private var pairingFailedGeneration = -1L
    private var currentIdentity: V1ConnectionIdentity? = null
    private var bondStartAttemptedGeneration = -1L
    private var bondStartFailedGeneration = -1L
    private val handler = Handler(Looper.getMainLooper())
    private val mtuSettleRunnable = Runnable {
        val start = synchronized(gattLock) { !cccdStarted && mtuRequestSent }
        if (start) startCccdWrite()
    }

    private fun remainingTimeout(deadlineMillis: Long): Long =
        remainingPairingTimeout(elapsedRealtime(), deadlineMillis)

    override suspend fun discoverDevices(): List<V1DeviceCandidate> = operationMutex.withLock {
        check(!closed.get()) { "v1 BLE 传输层已关闭" }
        scanForDevices()
    }

    override suspend fun connect(address: String): V1ConnectionIdentity {
        stopScan()
        return operationMutex.withLock {
        check(!closed.get()) { "v1 BLE 传输层已关闭" }
        val reusable = synchronized(gattLock) {
            currentIdentity?.takeIf {
                canReuseV1Connection(
                    current = it,
                    requestedAddress = address,
                    hasGatt = gatt != null,
                    ready = ready == null || ready?.isCompleted == true,
                )
            }
        }
        if (reusable != null) return@withLock reusable
        if (synchronized(gattLock) { gatt != null }) {
            closeGatt(V1DisconnectReason.REQUESTED)
        }

        val device = runCatching { adapter.getRemoteDevice(address) }
            .getOrElse { throw V1BleException("BLE 地址无效", it) }
        val connected = CompletableDeferred<Unit>()
        val pairingStarted = CompletableDeferred<Unit>()
        val bonded = CompletableDeferred<Unit>()
        val initiallyBonded = isDeviceBonded(device)
        val identity: V1ConnectionIdentity
        synchronized(gattLock) {
            ready = connected
            connectionGeneration += 1
            identity = V1ConnectionIdentity(device.address, connectionGeneration)
            currentIdentity = identity
            bondStartAttemptedGeneration = -1L
            bondStartFailedGeneration = -1L
            pairingStartedWaiter = pairingStarted
            bondWaiter = bonded
            pairingDeadlineMillis = null
            if (initiallyBonded) bonded.complete(Unit)
        }
        val created = try {
            ensureBondReceiver()
            @SuppressLint("MissingPermission")
            device.connectGatt(
                appContext,
                false,
                callback,
                BluetoothDevice.TRANSPORT_LE,
            )
        } catch (error: CancellationException) {
            closeGatt(V1DisconnectReason.REQUESTED, error)
            throw error
        } catch (error: Throwable) {
            closeGatt(V1DisconnectReason.TRANSPORT_FAILURE, error)
            throw V1BleException("无法启动 v1 BLE 连接", error)
        }
        if (created == null) {
            val error = V1BleException("connectGatt 返回 null")
            closeGatt(V1DisconnectReason.TRANSPORT_FAILURE, error)
            throw error
        }
        synchronized(gattLock) { gatt = created }
        var pairingDetected = false
        var attAuthenticationFailure: Throwable? = null
        try {
            pairingDetected = awaitReadyOrPairing(connected, pairingStarted, connectTimeoutMillis)
        } catch (error: TimeoutCancellationException) {
            closeGatt(V1DisconnectReason.TRANSPORT_FAILURE, error)
            throw V1TimeoutException("v1 BLE 连接超时", error)
        } catch (error: CancellationException) {
            closeGatt(V1DisconnectReason.REQUESTED, error)
            throw error
        } catch (error: Throwable) {
            val att = attStatusOf(error)
            if (att != V1Contract.ATT_INSUFFICIENT_AUTHENTICATION &&
                att != V1Contract.ATT_INSUFFICIENT_ENCRYPTION
            ) {
                closeGatt(V1DisconnectReason.TRANSPORT_FAILURE, error)
                throw V1BleException("v1 BLE 连接失败", error)
            }
            pairingDetected = true
            attAuthenticationFailure = error
        }
        if (pairingDetected) {
            val pairingDeadline = synchronized(gattLock) {
                pairingDeadlineMillis ?: (elapsedRealtime() + pairingTimeoutMillis).also {
                    pairingDeadlineMillis = it
                }
            }
            try {
                withTimeout(remainingTimeout(pairingDeadline)) {
                    awaitBonded(identity)
                    if (attAuthenticationFailure != null) {
                        enableIndicationsLocked(remainingTimeout(pairingDeadline))
                    } else {
                        try {
                            connected.await()
                        } catch (error: Throwable) {
                            val att = attStatusOf(error)
                            if (att == V1Contract.ATT_INSUFFICIENT_AUTHENTICATION ||
                                att == V1Contract.ATT_INSUFFICIENT_ENCRYPTION
                            ) {
                                enableIndicationsLocked(remainingTimeout(pairingDeadline))
                            } else {
                                throw error
                            }
                        }
                    }
                }
            } catch (retryError: TimeoutCancellationException) {
                val bondStartFailed = synchronized(gattLock) {
                    bondStartFailedGeneration == identity.generation
                }
                emitPairingFailedOnce(
                    identity,
                    if (bondStartFailed) V1PairingFailureReason.BOND_START_FAILED
                    else V1PairingFailureReason.TIMEOUT,
                    if (bondStartFailed) "Android 无法启动系统绑定"
                    else "系统配对确认超时",
                )
                closeGatt(V1DisconnectReason.PAIRING_FAILED, retryError)
                Log.w(TAG, "pairing phase=TIMEOUT timeoutMs=$pairingTimeoutMillis")
                throw V1TimeoutException("系统配对确认超时", retryError)
            } catch (retryError: CancellationException) {
                closeGatt(V1DisconnectReason.REQUESTED, retryError)
                throw retryError
            } catch (retryError: Throwable) {
                val bondedNow = runCatching { isDeviceBonded(device) }.getOrDefault(initiallyBonded)
                val pairingFailure = pairingFailureAfterAuthenticatedAccess(
                    bondedNow,
                    attStatusOf(retryError),
                )
                val reason = pairingFailure
                    ?: if (retryError is V1TimeoutException) {
                        V1PairingFailureReason.TIMEOUT
                    } else {
                        V1PairingFailureReason.SYSTEM_REJECTED
                    }
                val message = when (reason) {
                    V1PairingFailureReason.STALE_BOND ->
                        "设备或系统仍保留旧绑定，请先在设备端解除绑定并清除手机旧 Bond"
                    V1PairingFailureReason.TIMEOUT -> "系统配对确认超时"
                    V1PairingFailureReason.SYSTEM_REJECTED -> "系统配对未完成或被拒绝"
                    V1PairingFailureReason.BOND_START_FAILED -> "无法启动 Android 系统绑定"
                    V1PairingFailureReason.LINK_LOSS -> "配对期间 Bluetooth 连接丢失"
                }
                emitPairingFailedOnce(identity, reason, message)
                closeGatt(V1DisconnectReason.PAIRING_FAILED, retryError)
                throw V1BleException("v1 BLE 配对失败：$message", retryError)
            }
        }
        val connectedDevice = synchronized(gattLock) { gatt?.device }
        val isBonded = try {
            connectedDevice?.let(::isDeviceBonded) == true
        } catch (error: V1BleException) {
            closeGatt(V1DisconnectReason.TRANSPORT_FAILURE, error)
            throw error
        }
        if (!isBonded) {
            val error = V1BleException("v1 安全门禁错误地允许了未绑定的连接")
            closeGatt(V1DisconnectReason.TRANSPORT_FAILURE, error)
            throw error
        }
        synchronized(gattLock) { pairingActive = false }
        emitAuthenticatedOnce(identity)
        emitConnectedOnce(identity)
        identity
        }
    }

    @SuppressLint("MissingPermission")
    private fun isDeviceBonded(device: BluetoothDevice): Boolean = try {
        device.bondState == BluetoothDevice.BOND_BONDED
    } catch (error: SecurityException) {
        throw V1BleException("Bluetooth 连接权限不可用", error)
    }

    override suspend fun exchange(request: ByteArray): ByteArray = operationMutex.withLock {
        require(request.size in V1Contract.REQUEST_HEADER_BYTES..V1Contract.MAX_ATT_VALUE_BYTES) {
            "请求长度超出 v1 value 上限"
        }
        var indicationPendingRetries = 0
        var cccdRetries = 0
        var authenticationRetries = 0
        while (true) {
            val response = CompletableDeferred<ByteArray>()
            val write = CompletableDeferred<Unit>()
            val opcode = request[0].toInt() and 0xff
            val requestId = request[1].toInt() and 0xff
            val exchange = PendingExchange(opcode, requestId, write, response)
            val activeGatt: BluetoothGatt
            val characteristic: BluetoothGattCharacteristic
            val identity: V1ConnectionIdentity
            synchronized(gattLock) {
                activeGatt = gatt ?: throw V1BleException("v1 BLE 尚未连接")
                identity = currentIdentity ?: throw V1BleException("v1 连接身份不可用")
                characteristic = commandCharacteristic
                    ?: throw V1BleException("v1 命令 characteristic 不可用")
                check(pendingExchange == null) { "已有另一个 v1 交换正在等待" }
                pendingExchange = exchange
            }
            try {
                val writeValue = V1OwnedWriteValue(request)
                exchange.writeValue = writeValue
                val accepted = activeGatt.writeCommand(characteristic, writeValue.bytes)
                if (!accepted) throw V1BleException("Android 拒绝写入命令")
                val result = withTimeout(commandTimeoutMillis) {
                    write.await()
                    response.await()
                }
                if (authenticationRetries > 0) {
                    synchronized(gattLock) {
                        if (currentIdentity == identity) pairingActive = false
                    }
                }
                return@withLock result
            } catch (error: TimeoutCancellationException) {
                closeGatt(V1DisconnectReason.TRANSPORT_FAILURE, error)
                throw V1TimeoutException("v1 BLE 命令超时", error)
            } catch (error: CancellationException) {
                closeGatt(V1DisconnectReason.REQUESTED, error)
                throw error
            } catch (error: V1AttException) {
                when {
                    error.attStatus == V1Contract.ATT_TX_INDICATION_PENDING &&
                        indicationPendingRetries < 2 -> {
                        indicationPendingRetries += 1
                        delay(50L * indicationPendingRetries)
                        continue
                    }
                    error.attStatus == V1Contract.ATT_CCCD_NOT_ENABLED && cccdRetries < 1 -> {
                        cccdRetries += 1
                        enableIndicationsLocked()
                        continue
                    }
                    (error.attStatus == V1Contract.ATT_INSUFFICIENT_AUTHENTICATION ||
                        error.attStatus == V1Contract.ATT_INSUFFICIENT_ENCRYPTION) &&
                        authenticationRetries < 1 -> {
                        authenticationRetries += 1
                        try {
                            val pairingDeadline = synchronized(gattLock) {
                                pairingDeadlineMillis ?: (elapsedRealtime() + pairingTimeoutMillis).also {
                                    pairingDeadlineMillis = it
                                }
                            }
                            withTimeout(remainingTimeout(pairingDeadline)) { awaitBonded(identity) }
                        } catch (timeout: TimeoutCancellationException) {
                            val bondStartFailed = synchronized(gattLock) {
                                bondStartFailedGeneration == identity.generation
                            }
                            emitPairingFailedOnce(
                                identity,
                                if (bondStartFailed) V1PairingFailureReason.BOND_START_FAILED
                                else V1PairingFailureReason.TIMEOUT,
                                if (bondStartFailed) "Android 无法启动系统绑定"
                                else "系统配对确认超时",
                            )
                            Log.w(TAG, "pairing phase=TIMEOUT timeoutMs=$pairingTimeoutMillis")
                            closeGatt(V1DisconnectReason.PAIRING_FAILED, timeout)
                            throw V1TimeoutException("系统配对确认超时", timeout)
                        }
                        continue
                    }
                    else -> {
                        val bonded = runCatching {
                            synchronized(gattLock) { gatt?.device }?.let(::isDeviceBonded) == true
                        }.getOrDefault(false)
                        val staleBond = pairingFailureAfterAuthenticatedAccess(
                            bonded = bonded,
                            attStatus = error.attStatus,
                        ) == V1PairingFailureReason.STALE_BOND
                        if (staleBond) {
                            emitPairingFailedOnce(
                                identity,
                                V1PairingFailureReason.STALE_BOND,
                                "设备或系统仍保留旧绑定，请先在设备端解除绑定并清除手机旧 Bond",
                            )
                        }
                        closeGatt(
                            if (staleBond) V1DisconnectReason.PAIRING_FAILED
                            else V1DisconnectReason.TRANSPORT_FAILURE,
                            error,
                        )
                        throw error
                    }
                }
            } catch (error: Throwable) {
                closeGatt(V1DisconnectReason.TRANSPORT_FAILURE, error)
                throw if (error is V1BleException || error is V1TimeoutException) error else V1BleException(
                    "v1 BLE 命令交换失败",
                    error,
                )
            } finally {
                synchronized(gattLock) {
                    if (pendingExchange === exchange) pendingExchange = null
                }
                exchange.clearWriteValue()
            }
        }
        error("unreachable")
    }

    override suspend fun disconnect() {
        stopScan()
        operationMutex.withLock { closeGatt(V1DisconnectReason.REQUESTED) }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            stopScan()
            closeGatt(V1DisconnectReason.CLOSED)
            eventHub.close()
        }
    }

    private fun emitEvent(event: V1TransportEvent) {
        eventHub.emit(event)
    }

    private fun handleEventQueueOverflow(rejected: V1TransportEvent) {
        Log.e(
            TAG,
            "event queue overflow address=${redactBluetoothAddress(rejected.connection.address)} " +
                "generation=${rejected.connection.generation} event=${rejected::class.java.simpleName}",
        )
        stopScan()
        closeGatt(
            V1DisconnectReason.EVENT_OVERFLOW,
            V1BleException("v1 事件队列溢出"),
        )
        // A normal Disconnected event can itself be the rejected item, after
        // closeGatt has already retired the identity. The hub suppresses this
        // fallback when closeGatt delivered the emergency event successfully.
        emitEvent(
            V1TransportEvent.Disconnected(
                rejected.connection,
                V1DisconnectReason.EVENT_OVERFLOW,
            ),
        )
    }

    @SuppressLint("MissingPermission")
    private suspend fun scanForDevices(): List<V1DeviceCandidate> =
        suspendCancellableCoroutine { continuation ->
            val scanner = adapter.bluetoothLeScanner
                ?: run {
                    continuation.resumeWithException(V1BleException("BLE 扫描器不可用"))
                    return@suspendCancellableCoroutine
                }
            val candidates = LinkedHashMap<String, V1DeviceCandidate>()
            val completed = AtomicBoolean(false)
            lateinit var callback: ScanCallback
            lateinit var completeFailure: (Throwable) -> Unit
            val finish = Runnable {
                if (!completed.compareAndSet(false, true)) return@Runnable
                abortActiveScan = null
                stopScan(scanner, callback)
                if (continuation.isActive) continuation.resume(
                    candidates.values.sortedWith(
                        compareByDescending<V1DeviceCandidate> { it.bonded }
                            .thenByDescending { it.rssiDbm },
                    ),
                )
            }
            completeFailure = failure@{ error ->
                if (!completed.compareAndSet(false, true)) return@failure
                abortActiveScan = null
                handler.removeCallbacks(finish)
                stopScan(scanner, callback)
                if (continuation.isActive) continuation.resumeWithException(error)
            }
            fun record(result: ScanResult) {
                if (completed.get()) return
                val scanRecord = result.scanRecord ?: return
                if (!advertisesCompleteV1Service(scanRecord.bytes)) return
                val address = try {
                    result.device.address
                } catch (error: SecurityException) {
                    completeFailure(V1BleException("Bluetooth 连接权限不可用", error))
                    return
                }
                val bonded = try {
                    isDeviceBonded(result.device)
                } catch (error: V1BleException) {
                    completeFailure(error)
                    return
                }
                val candidate = V1DeviceCandidate(
                    address = address,
                    name = scanRecord.deviceName ?: runCatching { result.device.name }.getOrNull(),
                    rssiDbm = result.rssi.coerceIn(-127, 127),
                    bonded = bonded,
                )
                val previous = candidates[address]
                if (previous == null || candidate.rssiDbm > previous.rssiDbm) {
                    candidates[address] = candidate
                }
            }
            callback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) = record(result)

                override fun onBatchScanResults(results: MutableList<ScanResult>) {
                    results.forEach(::record)
                }

                override fun onScanFailed(errorCode: Int) {
                    completeFailure(V1BleException("BLE 扫描失败：$errorCode"))
                }
            }
            this@V1BleTransport.scanner = scanner
            this@V1BleTransport.scanCallback = callback
            abortActiveScan = {
                completeFailure(V1BleException("BLE 扫描已取消"))
            }
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            val filters = listOf(
                ScanFilter.Builder()
                    .setServiceUuid(ParcelUuid(SERVICE_UUID))
                    .build(),
            )
            runCatching { scanner.startScan(filters, settings, callback) }
                .onFailure {
                    completeFailure(V1BleException("无法启动 BLE 扫描", it))
                    return@suspendCancellableCoroutine
                }
            handler.postDelayed(finish, discoveryMillis)
            continuation.invokeOnCancellation {
                completed.set(true)
                abortActiveScan = null
                handler.removeCallbacks(finish)
                stopScan(scanner, callback)
            }
        }

    private fun stopScan() {
        abortActiveScan?.invoke()
        abortActiveScan = null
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
    private fun closeGatt(
        reason: V1DisconnectReason,
        cause: Throwable? = null,
    ) {
        val current: BluetoothGatt?
        val identity: V1ConnectionIdentity?
        val readyWaiter: CompletableDeferred<Unit>?
        val exchange: PendingExchange?
        val pairingStarted: CompletableDeferred<Unit>?
        val bond: CompletableDeferred<Unit>?
        val cccd: CompletableDeferred<Unit>?
        val shouldEmitDisconnected: Boolean
        synchronized(gattLock) {
            handler.removeCallbacks(mtuSettleRunnable)
            current = gatt
            gatt = null
            identity = currentIdentity
            currentIdentity = null
            bondStartAttemptedGeneration = -1L
            bondStartFailedGeneration = -1L
            pairingActive = false
            pairingDeadlineMillis = null
            commandCharacteristic = null
            eventCharacteristic = null
            negotiatedMtu = V1Contract.MIN_ATT_MTU
            mtuRequestSent = false
            cccdStarted = false
            pairingStarted = pairingStartedWaiter
            pairingStartedWaiter = null
            bond = bondWaiter
            bondWaiter = null
            cccd = cccdWaiter
            cccdWaiter = null
            readyWaiter = ready
            ready = null
            exchange = pendingExchange
            pendingExchange = null
            shouldEmitDisconnected = identity != null && disconnectedGeneration != identity.generation
            if (shouldEmitDisconnected) disconnectedGeneration = checkNotNull(identity).generation
        }
        unregisterBondReceiver()
        val failure = cause ?: V1BleException("v1 BLE 连接已关闭：$reason")
        completeWaiterForClose(readyWaiter, failure)
        completeWaiterForClose(exchange?.writeWaiter, failure)
        completeWaiterForClose(exchange?.responseWaiter, failure)
        completeWaiterForClose(pairingStarted, failure)
        completeWaiterForClose(bond, failure)
        completeWaiterForClose(cccd, failure)
        exchange?.clearWriteValue()
        if (current != null) {
            runCatching { current.disconnect() }
            runCatching { current.close() }
        }
        if (shouldEmitDisconnected && identity != null) {
            emitEvent(V1TransportEvent.Disconnected(identity, reason))
        }
    }

    private fun ensureBondReceiver() {
        synchronized(receiverLock) {
            if (bondReceiverRegistered) return
            // Bond state is emitted by the privileged Bluetooth process on some
            // Android builds, so a non-exported receiver would miss the callback.
            // The exported registration is constrained by BLUETOOTH_CONNECT and
            // the action itself is a protected system broadcast.
            ContextCompat.registerReceiver(
                appContext,
                bondReceiver,
                IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED),
                android.Manifest.permission.BLUETOOTH_CONNECT,
                null,
                ContextCompat.RECEIVER_EXPORTED,
            )
            bondReceiverRegistered = true
        }
    }

    private fun unregisterBondReceiver() {
        synchronized(receiverLock) {
            if (!bondReceiverRegistered) return
            runCatching { appContext.unregisterReceiver(bondReceiver) }
            bondReceiverRegistered = false
        }
    }

    private suspend fun awaitBonded(identity: V1ConnectionIdentity) {
        val current = synchronized(gattLock) {
            if (currentIdentity != identity) throw V1BleException("配对期间 v1 连接已变更")
            gatt?.device ?: throw V1BleException("v1 BLE 尚未连接")
        }
        if (isDeviceBonded(current)) return
        val waiterAndStart = synchronized(gattLock) {
            val bonded = gatt?.device?.let(::isDeviceBonded) == true
            if (bonded) {
                null to false
            } else {
                val pending = bondWaiter?.takeUnless { it.isCompleted } ?: CompletableDeferred<Unit>().also {
                    bondWaiter = it
                }
                pairingActive = true
                pairingDeadlineMillis = pairingDeadlineMillis ?: (elapsedRealtime() + pairingTimeoutMillis)
                pairingStartedWaiter?.complete(Unit)
                val bondState = readBondState(current)
                val start = shouldStartBond(
                    bondState = bondState,
                    alreadyAttempted = bondStartAttemptedGeneration == identity.generation,
                )
                if (start) bondStartAttemptedGeneration = identity.generation
                pending to start
            }
        }
        val waiter = waiterAndStart.first
        if (waiter == null) return
        Log.i(
            TAG,
            "pairing phase=WAITING_FOR_SYSTEM_CONFIRMATION address=" +
                "${redactBluetoothAddress(identity.address)} generation=${identity.generation} " +
                "bondState=${readBondState(current)} timeoutMs=$pairingTimeoutMillis",
        )
        emitEvent(V1TransportEvent.PairingRequired(identity))
        if (waiterAndStart.second) {
            val started = try {
                @SuppressLint("MissingPermission")
                bondStarter.startBond(current)
            } catch (error: SecurityException) {
                Log.w(TAG, "pairing phase=BOND_START_FAILED reason=permission")
                false
            } catch (error: Throwable) {
                Log.w(TAG, "pairing phase=BOND_START_FAILED reason=${error::class.java.simpleName}")
                false
            }
            Log.i(TAG, "pairing phase=BOND_START_RESULT started=$started")
            if (!started) synchronized(gattLock) {
                if (currentIdentity == identity) bondStartFailedGeneration = identity.generation
            }
        }
        try {
            waiter.await()
        } finally {
            synchronized(gattLock) {
                if (bondWaiter === waiter && waiter.isCancelled) bondWaiter = null
            }
        }
    }

    private suspend fun enableIndicationsLocked(timeoutMillis: Long = connectTimeoutMillis) {
        val waiter = CompletableDeferred<Unit>()
        synchronized(gattLock) {
            cccdWaiter = waiter
            cccdStarted = false
        }
        if (!writeCccd()) {
            synchronized(gattLock) { cccdWaiter = null }
            throw V1BleException("CCCD 写入被拒绝")
        }
        synchronized(gattLock) { cccdStarted = true }
        try {
            withTimeout(timeoutMillis.coerceAtLeast(1L)) { waiter.await() }
        } catch (error: TimeoutCancellationException) {
            throw V1TimeoutException("启用 CCCD 超时", error)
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
            waiter?.completeExceptionally(V1BleException("CCCD 写入被拒绝"))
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
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
            val device = intent.getParcelableExtra(
                BluetoothDevice.EXTRA_DEVICE,
                BluetoothDevice::class.java,
            ) ?: return
            val (current, identity) = synchronized(gattLock) {
                gatt?.device to currentIdentity
            }
            if (current == null || identity == null) return
            if (!device.address.equals(current.address, ignoreCase = true)) return
            val bondState = try {
                device.bondState
            } catch (error: SecurityException) {
                failConnection(
                    V1BleException("Bluetooth 连接权限不可用", error),
                )
                return
            }
            when (bondState) {
                BluetoothDevice.BOND_BONDING -> {
                    Log.i(TAG, "pairing phase=BONDING")
                    synchronized(gattLock) {
                        if (currentIdentity == identity) bondStartFailedGeneration = -1L
                        pairingActive = true
                        pairingDeadlineMillis = pairingDeadlineMillis
                            ?: (elapsedRealtime() + pairingTimeoutMillis)
                        pairingStartedWaiter?.complete(Unit)
                    }
                    emitEvent(V1TransportEvent.PairingRequired(identity))
                }
                BluetoothDevice.BOND_BONDED -> {
                    Log.i(TAG, "pairing phase=BONDED")
                    synchronized(gattLock) { bondWaiter?.complete(Unit) }
                }
                BluetoothDevice.BOND_NONE -> {
                    Log.w(TAG, "pairing phase=FAILED bondState=BOND_NONE")
                    val error = V1BleException("LE Secure Connections 配对失败")
                    synchronized(gattLock) { bondWaiter?.completeExceptionally(error) }
                    emitPairingFailedOnce(
                        identity,
                        V1PairingFailureReason.SYSTEM_REJECTED,
                        "配对被拒绝或取消",
                    )
                    closeGatt(V1DisconnectReason.PAIRING_FAILED, error)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun readBondState(device: BluetoothDevice): Int = device.bondState

    private fun isCurrentGatt(gatt: BluetoothGatt): Boolean =
        synchronized(gattLock) { this.gatt === gatt }

    private fun failConnection(
        error: Throwable,
        reason: V1DisconnectReason = V1DisconnectReason.TRANSPORT_FAILURE,
    ) {
        synchronized(gattLock) {
            ready?.completeExceptionally(error)
            pendingExchange?.responseWaiter?.completeExceptionally(error)
            pendingExchange?.writeWaiter?.completeExceptionally(error)
            cccdWaiter?.completeExceptionally(error)
            bondWaiter?.completeExceptionally(error)
        }
        closeGatt(reason, error)
    }

    private val callback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            val current = synchronized(gattLock) { this@V1BleTransport.gatt }
            if (current !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS ||
                newState != android.bluetooth.BluetoothProfile.STATE_CONNECTED
            ) {
                val error = V1BleException("BLE 连接状态异常：status=$status state=$newState")
                val likelyPairing = runCatching { !isDeviceBonded(gatt.device) }.getOrDefault(false)
                val pairingIdentity = synchronized(gattLock) {
                    currentIdentity?.takeIf {
                        pairingStartedWaiter?.isCompleted == true || (cccdStarted && likelyPairing)
                    }
                }
                if (pairingIdentity != null) {
                    emitPairingFailedOnce(
                        pairingIdentity,
                        V1PairingFailureReason.LINK_LOSS,
                        "配对期间 Bluetooth 连接丢失",
                    )
                    failConnection(error, V1DisconnectReason.PAIRING_FAILED)
                    return
                }
                failConnection(error, V1DisconnectReason.LINK_LOSS)
                return
            }
            if (!gatt.discoverServices()) {
                failConnection(V1BleException("服务发现请求被拒绝"))
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (!isCurrentGatt(gatt)) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failConnection(V1BleException("服务发现失败：$status"))
                return
            }
            val service = gatt.getService(SERVICE_UUID)
            val command = service?.getCharacteristic(COMMAND_RX_UUID)
            val event = service?.getCharacteristic(SERVER_TX_UUID)
            val cccd = event?.getDescriptor(CCCD_UUID)
            val profile = V1GattProfileSnapshot(
                targetServiceCount = gatt.services.count { it.uuid == SERVICE_UUID },
                serviceUuid = service?.uuid,
                characteristicUuids = service?.characteristics?.map { it.uuid }.orEmpty(),
                commandUuid = command?.uuid,
                commandProperties = command?.properties,
                eventUuid = event?.uuid,
                eventProperties = event?.properties,
                cccdUuid = cccd?.uuid,
            )
            val profileError = validateV1GattProfile(profile)
            if (profileError != null) {
                Log.w(TAG, "v1 GATT profile rejected: $profileError")
                failConnection(V1BleException("v1 GATT profile 被拒绝：$profileError"))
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
                failConnection(V1BleException("MTU 请求被拒绝"))
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            var startCccd = false
            var failure: Exception? = null
            synchronized(gattLock) {
                if (this@V1BleTransport.gatt !== gatt) return
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    failure = V1BleException("MTU 协商失败：$status")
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
                failConnection(checkNotNull(failure))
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
                    val error = V1AttException(status, "需要配对（ATT 0x${status.toString(16)}）")
                    synchronized(gattLock) {
                        pairingActive = true
                        pairingDeadlineMillis = pairingDeadlineMillis
                            ?: (elapsedRealtime() + pairingTimeoutMillis)
                        pairingStartedWaiter?.complete(Unit)
                    }
                    cccd?.completeExceptionally(error)
                    readyWaiter?.completeExceptionally(error)
                }
                else -> {
                    val error = attException("CCCD 写入失败", status)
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
            val (current, command, exchange) = synchronized(gattLock) {
                Triple(this@V1BleTransport.gatt, commandCharacteristic, pendingExchange)
            }
            if (current !== gatt || characteristic !== command) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                exchange?.writeWaiter?.complete(Unit)
            } else {
                exchange?.writeWaiter?.completeExceptionally(attException("命令写入失败", status))
            }
            exchange?.clearWriteValue()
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
        val (identity, exchange) = synchronized(gattLock) {
            if (this.gatt !== gatt || characteristic !== eventCharacteristic) return
            (currentIdentity ?: return) to pendingExchange
        }
        val packet = try {
            V1Codec.decodeResponse(value)
        } catch (error: Throwable) {
            Log.w(
                TAG,
                "invalid packet address=${redactBluetoothAddress(identity.address)} " +
                    "generation=${identity.generation}",
                error,
            )
            exchange?.responseWaiter?.completeExceptionally(error)
            emitEvent(
                V1TransportEvent.ProtocolError(
                    identity,
                    "Device Link 数据包格式无效",
                ),
            )
            retireForProtocolError()
            return
        }
        if (packet.event) {
            emitEvent(V1TransportEvent.PacketReceived(identity, packet))
            return
        }
        val protocolError = if (exchange == null) {
            "收到非预期的 v1 响应"
        } else {
            responseCorrelationError(packet, exchange.opcode, exchange.requestId)
        }
        if (protocolError != null) {
            val error = V1BleException(protocolError)
            exchange?.responseWaiter?.completeExceptionally(error)
            emitEvent(V1TransportEvent.ProtocolError(identity, protocolError))
            retireForProtocolError()
            return
        }
        checkNotNull(exchange).responseWaiter.complete(value.copyOf())
    }

    private fun emitAuthenticatedOnce(identity: V1ConnectionIdentity) {
        val shouldEmit = synchronized(gattLock) {
            if (currentIdentity != identity || authenticatedGeneration == identity.generation) false else {
                authenticatedGeneration = identity.generation
                true
            }
        }
        if (shouldEmit) emitEvent(V1TransportEvent.Authenticated(identity))
    }

    private fun emitConnectedOnce(identity: V1ConnectionIdentity) {
        val shouldEmit = synchronized(gattLock) {
            if (currentIdentity != identity || connectedGeneration == identity.generation) false else {
                connectedGeneration = identity.generation
                true
            }
        }
        if (shouldEmit) emitEvent(V1TransportEvent.Connected(identity))
    }

    private fun emitPairingFailedOnce(
        identity: V1ConnectionIdentity,
        reason: V1PairingFailureReason,
        message: String,
    ) {
        val shouldEmit = synchronized(gattLock) {
            if (pairingFailedGeneration == identity.generation) false else {
                pairingFailedGeneration = identity.generation
                true
            }
        }
        if (shouldEmit) {
            Log.w(
                TAG,
                "pairing phase=FAILED address=${redactBluetoothAddress(identity.address)} " +
                    "generation=${identity.generation} reason=$reason",
            )
            emitEvent(V1TransportEvent.PairingFailed(identity, reason, message))
        }
    }

    private fun retireForProtocolError() {
        if (!closed.get()) closeGatt(V1DisconnectReason.PROTOCOL_ERROR)
    }

    @SuppressLint("MissingPermission")
    private fun BluetoothGatt.writeCommand(
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
    ): Boolean = writeCharacteristic(
        characteristic,
        value,
        BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
    ) == BluetoothStatusCodes.SUCCESS

    private companion object {
        const val TAG = "V1BleTransport"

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
                V1AttException(status, "需要配对（ATT 0x${status.toString(16)}）")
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
