package com.microtech.link.ble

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
import com.microtech.BuildConfig
import com.microtech.link.network.NetworkProtocol
import com.microtech.link.stream.StreamConnection
import com.microtech.link.stream.StreamEndpoint
import com.microtech.link.stream.StreamInfo
import com.microtech.link.stream.StreamPurpose
import com.microtech.link.v1.V1AttException
import com.microtech.link.v1.MissingBondException
import com.microtech.link.v1.V1BleException
import com.microtech.link.v1.V1Codec
import com.microtech.link.v1.V1ConnectionIdentity
import com.microtech.link.v1.V1Contract
import com.microtech.link.v1.V1DeviceCandidate
import com.microtech.link.v1.V1DisconnectReason
import com.microtech.link.v1.V1PairingFailureReason
import com.microtech.link.v1.V1TimeoutException
import com.microtech.link.v1.V1Transport
import com.microtech.link.v1.V1TransportEvent
import com.microtech.link.v1.V1WriteSkipped
import com.microtech.link.v1.responseCorrelationError
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Starts Android's public bonding flow. Never performs pairing confirmation. */
fun interface BondStarter {
    @SuppressLint("MissingPermission")
    fun startBond(device: BluetoothDevice): Boolean
}

@SuppressLint("MissingPermission")
private fun startAndroidBond(device: BluetoothDevice): Boolean = device.createBond()

internal fun redactBluetoothAddress(address: String): String =
    if (address.length <= 5) "****" else "**:**:**:" + address.takeLast(5)

internal val V1AttException.requiresAuthentication: Boolean
    get() = attStatus == V1Contract.ATT_INSUFFICIENT_AUTHENTICATION ||
        attStatus == V1Contract.ATT_INSUFFICIENT_ENCRYPTION

internal fun bondTransition(reported: Int, actual: Int): Int = when {
    actual == BluetoothDevice.BOND_NONE || reported == BluetoothDevice.BOND_NONE -> BluetoothDevice.BOND_NONE
    actual == BluetoothDevice.BOND_BONDING || reported == BluetoothDevice.BOND_BONDING -> BluetoothDevice.BOND_BONDING
    else -> actual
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

internal class V1PairingCycle(initiallyBonded: Boolean = false) {
    var bonded = initiallyBonded
        private set
    var revision = 0L
        private set
    var active = false
        private set
    private var authenticated = false
    private var startAttempted = false

    fun begin(): Boolean {
        if (active) return false
        revision++
        active = true
        return true
    }

    fun observeBond() {
        bonded = true
    }

    fun bondRemoved(state: Int?): Boolean = bonded && state == BluetoothDevice.BOND_NONE

    fun claimBondStart(state: Int): Boolean {
        if (bonded || startAttempted || state != BluetoothDevice.BOND_NONE) return false
        startAttempted = true
        return true
    }

    fun permits(opcode: Int, expectedRevision: Long): Boolean = when (opcode) {
        V1Contract.GET_INFO, V1Contract.GET_STATUS, V1Contract.GET_OPERATION, V1Contract.ACK_OPERATION,
        V1Contract.CLEAR_WEATHER_LOCATION -> true
        else -> !active && revision == expectedRevision
    }

    fun authenticate(): Boolean {
        if (authenticated && !active) return false
        observeBond()
        active = false
        authenticated = true
        return true
    }
}

internal class V1IndicationSetup {
    private var legacyRefreshAttempted = false
    var mtu = V1Contract.MIN_ATT_MTU
        private set
    var profileReady = false
        private set
    var started = false
        private set

    // The same bonded peer can upgrade its attribute table between two connections.
    fun beginLegacyRefresh(): Boolean {
        if (profileReady || legacyRefreshAttempted) return false
        legacyRefreshAttempted = true
        return true
    }

    fun onProfileReady() {
        profileReady = true
    }

    fun rediscoverStream() {
        legacyRefreshAttempted = true
        profileReady = false
        started = false
    }

    fun onMtuChanged(value: Int) {
        mtu = maxOf(mtu, value)
    }

    fun beginSubscription(settled: Boolean = false): Boolean {
        if (!profileReady || started || (!settled && mtu < V1Contract.REQUIRED_ATT_MTU)) return false
        started = true
        return true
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

internal fun remainingPairingTimeout(nowMillis: Long, deadlineMillis: Long): Long =
    (deadlineMillis - nowMillis).coerceAtLeast(0L)

internal suspend fun <Result : Any> awaitWithPairing(
    normalMillis: Long,
    pairingRemaining: () -> Long?,
    result: suspend () -> Result,
): Result {
    val remaining = pairingRemaining()
    if (remaining != null) return withTimeout(remaining) { result() }
    return withTimeoutOrNull(normalMillis) { result() }
        ?: withTimeout(pairingRemaining() ?: 0L) { result() }
}

internal suspend fun awaitCommandResult(
    write: CompletableDeferred<Unit>,
    response: CompletableDeferred<ByteArray>,
    commandMillis: Long,
    pairingRemaining: () -> Long?,
): ByteArray = awaitWithPairing(commandMillis, pairingRemaining) {
    write.await()
    response.await()
}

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
    override val attMtu: Int get() = synchronized(gattLock) { indications.mtu }
    override val pairingInProgress: Boolean get() = synchronized(gattLock) { pairing.active }
    override val pairingRevision: Long get() = synchronized(gattLock) { pairing.revision }

    private val closed = AtomicBoolean(false)
    private var gatt: BluetoothGatt? = null
    private var commandCharacteristic: BluetoothGattCharacteristic? = null
    private var eventCharacteristic: BluetoothGattCharacteristic? = null
    private var ready: CompletableDeferred<Unit>? = null
    private var pendingExchange: PendingExchange? = null
    private var infoRead: CompletableDeferred<StreamInfo?>? = null
    private var consumedWrite: CompletableDeferred<Unit>? = null
    private var streams: StreamConnection? = null
    private var networkControl: BleNetworkControl? = null
    override val streamEndpoint: StreamEndpoint? get() = synchronized(gattLock) { streams }
    private var scanner: BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null
    private var abortActiveScan: (() -> Unit)? = null
    private var indications = V1IndicationSetup()
    private var bondReceiverRegistered = false
    private var pairing = V1PairingCycle()
    private var pairingTimeout: Runnable? = null
    private var bondWaiter: CompletableDeferred<Unit>? = null
    private var pairingDeadlineMillis: Long? = null
    private var connectionGeneration = 0L
    private var disconnectedGeneration = -1L
    private var connectedGeneration = -1L
    private var pairingFailedGeneration = -1L
    private var currentIdentity: V1ConnectionIdentity? = null
    private var bondStartFailedGeneration = -1L
    private val handler = Handler(Looper.getMainLooper())
    private var mtuSettleRunnable: Runnable? = null

    private fun remainingTimeout(deadlineMillis: Long): Long =
        remainingPairingTimeout(elapsedRealtime(), deadlineMillis)

    private fun pairingRemaining(): Long? = synchronized(gattLock) {
        pairingDeadlineMillis?.let(::remainingTimeout)
    }

    override suspend fun discoverDevices(): List<V1DeviceCandidate> = operationMutex.withLock {
        check(!closed.get()) { "v1 BLE 传输层已关闭" }
        scanForDevices()
    }

    override suspend fun connect(address: String, requireBond: Boolean): V1ConnectionIdentity {
        stopScan()
        return operationMutex.withLock { connectLocked(address, requireBond) }
    }

    private suspend fun connectLocked(address: String, requireBond: Boolean): V1ConnectionIdentity {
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
        if (reusable != null) return reusable
        if (synchronized(gattLock) { gatt != null }) {
            closeGatt(V1DisconnectReason.REQUESTED)
        }

        val device = runCatching { adapter.getRemoteDevice(address) }
            .getOrElse { throw V1BleException("BLE 地址无效", it) }
        val connected = CompletableDeferred<Unit>()
        val initialState = readBondState(device)
        val initiallyBonded = initialState == BluetoothDevice.BOND_BONDED
        if (requireBond && !initiallyBonded) throw MissingBondException()
        val identity: V1ConnectionIdentity
        synchronized(gattLock) {
            ready = connected
            connectionGeneration += 1
            identity = V1ConnectionIdentity(device.address, connectionGeneration)
            currentIdentity = identity
            pairing = V1PairingCycle(initiallyBonded)
            bondStartFailedGeneration = -1L
            pairingDeadlineMillis = null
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
        try {
            if (initialState == BluetoothDevice.BOND_BONDING) beginPairing(identity)
            awaitSubscription(identity, connected)
            if (!isDeviceBonded(device)) staleBond(identity)
            emitAuthenticatedOnce(identity)
            readStreamInfo(created, identity)
            if (!isCurrentGatt(created)) throw V1BleException("读取数据通道参数时连接已断开")
        } catch (error: TimeoutCancellationException) {
            timeout(identity, "v1 BLE 连接超时", error)
        } catch (error: CancellationException) {
            closeGatt(V1DisconnectReason.REQUESTED, error)
            throw error
        } catch (error: Throwable) {
            closeGatt(V1DisconnectReason.TRANSPORT_FAILURE, error)
            throw if (error is V1BleException || error is MissingBondException) error else V1BleException("v1 BLE 连接失败", error)
        }
        emitConnectedOnce(identity)
        return identity
    }

    private fun isDeviceBonded(device: BluetoothDevice): Boolean =
        readBondState(device) == BluetoothDevice.BOND_BONDED

    /** Runs under operationMutex, after the authenticated subscription, before the first command. */
    @SuppressLint("MissingPermission")
    private suspend fun readStreamInfo(
        current: BluetoothGatt,
        identity: V1ConnectionIdentity,
        allowRediscovery: Boolean = true,
    ) {
        val characteristic = current.streamCharacteristic()
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "stream discovery services=${current.services.size} available=${characteristic != null}")
        }
        val consumed = current.streamConsumedCharacteristic() ?: return
        if (characteristic == null) return
        val pending = CompletableDeferred<StreamInfo?>()
        synchronized(gattLock) {
            if (currentIdentity != identity || gatt !== current) return
            infoRead = pending
        }
        try {
            if (!current.readCharacteristic(characteristic)) return
            val info = withTimeout(commandTimeoutMillis) { pending.await() } ?: return
            val control = if (info.supports(StreamPurpose.NETWORK)) {
                val attribute = current.getService(StreamInfo.SERVICE_UUID)?.getCharacteristic(NetworkProtocol.uuid)
                val descriptor = attribute?.getDescriptor(CCCD_UUID)
                if (attribute != null && descriptor != null) {
                    subscribeNetwork(current, identity, attribute, descriptor)
                } else if (allowRediscovery && current.invalidateLegacyTable()) {
                    // Info is fresh, but the bonded peer still has a File-only table.
                    // Rebind the control attributes because discovery replaces their Android objects.
                    val waiter = CompletableDeferred<Unit>()
                    synchronized(gattLock) {
                        if (gatt !== current || currentIdentity != identity) return
                        indications.rediscoverStream()
                        ready = waiter
                        infoRead = null
                    }
                    kotlinx.coroutines.delay(500)
                    discoverServices(current)
                    awaitSubscription(identity, waiter)
                    return readStreamInfo(current, identity, allowRediscovery = false)
                } else null
            } else null
            if (BuildConfig.DEBUG) Log.d(TAG, "stream caps=${info.capabilities} network=${control != null}")
            val usableInfo = if (control != null) info else info.copy(
                capabilities = info.capabilities and StreamPurpose.NETWORK.capability.inv(),
            )
            synchronized(gattLock) {
                if (gatt === current && currentIdentity == identity && !pairing.active) {
                    streams = current.streamConnection(usableInfo, control) { value ->
                        reportStreamRead(current, identity, consumed, value)
                    }
                }
            }
        } finally {
            synchronized(gattLock) {
                if (infoRead === pending) infoRead = null
            }
        }
    }

    private suspend fun subscribeNetwork(
        current: BluetoothGatt,
        identity: V1ConnectionIdentity,
        attribute: BluetoothGattCharacteristic,
        descriptor: BluetoothGattDescriptor,
    ): BleNetworkControl? {
        val control = BleNetworkControl(current, attribute, operationMutex, commandTimeoutMillis) {
            failConnection(current, it)
        }
        synchronized(gattLock) {
            if (gatt !== current || currentIdentity != identity || pairing.active) return null
            networkControl = control
        }
        if (control.subscribe(descriptor)) return control
        synchronized(gattLock) { if (networkControl === control) networkControl = null }
        control.close()
        return null
    }

    /** Only one short write goes through the control queue per receive step. */
    private suspend fun reportStreamRead(
        current: BluetoothGatt,
        identity: V1ConnectionIdentity,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
    ) = operationMutex.withLock {
        val pending = CompletableDeferred<Unit>()
        try {
            synchronized(gattLock) {
                if (gatt !== current || currentIdentity != identity || pairing.active) {
                    throw IOException("设备连接已变更")
                }
                consumedWrite = pending
                if (!current.writeCommand(characteristic, value)) throw IOException("设备接收进度发送失败")
            }
            // The Android callback carries no request ID. Drain an accepted write before a
            // cancelled stream releases the GATT queue to the next operation.
            withContext(NonCancellable) {
                withTimeout(commandTimeoutMillis) { pending.await() }
            }
        } catch (error: TimeoutCancellationException) {
            failConnection(current, error)
            throw IOException("数据通道进度确认超时", error)
        } finally {
            synchronized(gattLock) {
                if (consumedWrite === pending) consumedWrite = null
            }
        }
    }

    override suspend fun exchange(request: ByteArray, beforeWrite: () -> Unit): ByteArray = operationMutex.withLock {
        require(request.size in V1Contract.REQUEST_HEADER_BYTES..V1Contract.MAX_ATT_VALUE_BYTES) {
            "请求长度超出 v1 value 上限"
        }
        val opcode = request[0].toInt() and 0xff
        val requestId = request[1].toInt() and 0xff
        val identity = synchronized(gattLock) { currentIdentity } ?: throw V1BleException("v1 BLE 尚未连接")
        val revision = pairingRevision
        var indicationRetries = 0
        var resubscribed = false
        var authenticationRetried = false
        try {
            while (true) {
                val exchange = PendingExchange(opcode, requestId, CompletableDeferred(), CompletableDeferred())
                val (activeGatt, characteristic) = synchronized(gattLock) {
                    val current = gatt ?: throw V1BleException("v1 BLE 尚未连接")
                    val command = commandCharacteristic ?: throw V1BleException("v1 命令 characteristic 不可用")
                    check(pendingExchange == null) { "已有另一个 v1 交换正在等待" }
                    pendingExchange = exchange
                    current to command
                }
                try {
                    beforeWrite()
                    val value = V1OwnedWriteValue(request)
                    exchange.writeValue = value
                    checkBondForWrite(identity, activeGatt.device)
                    val accepted = synchronized(gattLock) {
                        if (gatt !== activeGatt) throw V1BleException("v1 BLE 连接已变更")
                        if (!pairing.permits(opcode, revision)) throw V1WriteSkipped()
                        activeGatt.writeCommand(characteristic, value.bytes)
                    }
                    if (!accepted) throw V1BleException("Android 拒绝写入命令")
                    return@withLock awaitCommandResult(
                        exchange.writeWaiter, exchange.responseWaiter, commandTimeoutMillis, ::pairingRemaining,
                    )
                } catch (error: V1AttException) {
                    when {
                        error.attStatus == V1Contract.ATT_TX_INDICATION_PENDING && indicationRetries < 2 ->
                            delay(50L * ++indicationRetries)
                        error.attStatus == V1Contract.ATT_CCCD_NOT_ENABLED && !resubscribed -> {
                            resubscribed = true
                            awaitSubscription(identity)
                        }
                        error.requiresAuthentication && !authenticationRetried -> {
                            authenticationRetried = true
                            awaitBonded(identity)
                        }
                        error.requiresAuthentication -> staleBond(identity)
                        else -> throw error
                    }
                } finally {
                    synchronized(gattLock) {
                        if (pendingExchange === exchange) pendingExchange = null
                    }
                    exchange.clearWriteValue()
                }
            }
            error("unreachable")
        } catch (skipped: V1WriteSkipped) {
            throw skipped
        } catch (error: TimeoutCancellationException) {
            timeout(identity, "v1 BLE 命令超时", error)
        } catch (error: CancellationException) {
            closeGatt(V1DisconnectReason.REQUESTED, error)
            throw error
        } catch (error: Throwable) {
            closeGatt(V1DisconnectReason.TRANSPORT_FAILURE, error)
            throw if (error is V1BleException || error is V1AttException || error is V1TimeoutException || error is MissingBondException) error
                else V1BleException("v1 BLE 命令交换失败", error)
        } finally {
            val device = synchronized(gattLock) { gatt?.device?.takeIf { pairing.active } }
            if (device != null && runCatching { isDeviceBonded(device) }.getOrDefault(false)) {
                emitAuthenticatedOnce(identity)
            }
        }
    }

    private fun checkBondForWrite(identity: V1ConnectionIdentity, device: BluetoothDevice) {
        when (readBondState(device)) {
            BluetoothDevice.BOND_NONE -> staleBond(identity)
            BluetoothDevice.BOND_BONDING -> beginPairing(identity)
            BluetoothDevice.BOND_BONDED -> Unit
            else -> throw V1BleException("无法确认系统绑定状态")
        }
    }

    private fun staleBond(identity: V1ConnectionIdentity): Nothing {
        val error = MissingBondException("设备与手机的配对记录不一致，请重新配对")
        emitPairingFailedOnce(identity, V1PairingFailureReason.STALE_BOND, error.message.orEmpty())
        closeGatt(V1DisconnectReason.PAIRING_FAILED, error)
        throw error
    }

    private fun timeout(identity: V1ConnectionIdentity, message: String, cause: TimeoutCancellationException): Nothing {
        if (pairingInProgress) {
            val startFailed = synchronized(gattLock) { bondStartFailedGeneration == identity.generation }
            val reason = if (startFailed) V1PairingFailureReason.BOND_START_FAILED else V1PairingFailureReason.TIMEOUT
            val failure = if (startFailed) "Android 无法启动系统绑定" else "系统配对确认超时"
            emitPairingFailedOnce(identity, reason, failure)
            closeGatt(V1DisconnectReason.PAIRING_FAILED, cause)
            throw V1TimeoutException(failure, cause)
        }
        closeGatt(V1DisconnectReason.TRANSPORT_FAILURE, cause)
        throw V1TimeoutException(message, cause)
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
        expectedGatt: BluetoothGatt? = null,
        expectedIdentity: V1ConnectionIdentity? = null,
    ) {
        val current: BluetoothGatt?
        val identity: V1ConnectionIdentity?
        val readyWaiter: CompletableDeferred<Unit>?
        val exchange: PendingExchange?
        val streamWaiter: CompletableDeferred<StreamInfo?>?
        val creditWaiter: CompletableDeferred<Unit>?
        val retiredStreams: StreamConnection?
        val bond: CompletableDeferred<Unit>?
        val shouldEmitDisconnected: Boolean
        val checkRemoval: Boolean
        synchronized(gattLock) {
            if (expectedGatt != null && gatt !== expectedGatt) return
            if (expectedIdentity != null && currentIdentity != expectedIdentity) return
            mtuSettleRunnable?.let(handler::removeCallbacks)
            mtuSettleRunnable = null
            current = gatt
            gatt = null
            identity = currentIdentity
            checkRemoval = identity != null && pairing.bonded && pairingFailedGeneration != identity.generation
            currentIdentity = null
            bondStartFailedGeneration = -1L
            pairing = V1PairingCycle()
            clearPairingDeadline()
            commandCharacteristic = null
            eventCharacteristic = null
            retiredStreams = streams
            streams = null
            networkControl?.close()
            networkControl = null
            streamWaiter = infoRead
            infoRead = null
            creditWaiter = consumedWrite
            consumedWrite = null
            indications = V1IndicationSetup()
            bond = bondWaiter
            bondWaiter = null
            readyWaiter = ready
            ready = null
            exchange = pendingExchange
            pendingExchange = null
            shouldEmitDisconnected = identity != null && disconnectedGeneration != identity.generation
            if (shouldEmitDisconnected) disconnectedGeneration = checkNotNull(identity).generation
        }
        retiredStreams?.close()
        streamWaiter?.complete(null)
        unregisterBondReceiver()
        if (checkRemoval && current != null && identity != null &&
            runCatching { readBondState(current.device) }.getOrNull() == BluetoothDevice.BOND_NONE
        ) {
            emitEvent(V1TransportEvent.PairingFailed(identity, V1PairingFailureReason.STALE_BOND,
                "系统配对记录已移除，请重新配对"))
        }
        val failure = cause ?: V1BleException("v1 BLE 连接已关闭：$reason")
        completeWaiterForClose(readyWaiter, failure)
        completeWaiterForClose(creditWaiter, failure)
        completeWaiterForClose(exchange?.writeWaiter, failure)
        completeWaiterForClose(exchange?.responseWaiter, failure)
        completeWaiterForClose(bond, failure)
        exchange?.clearWriteValue()
        if (current != null) {
            runCatching { current.disconnect() }
            runCatching { current.close() }
        }
        if (shouldEmitDisconnected && identity != null) {
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "retired generation=${identity.generation} reason=$reason elapsed_ms=${elapsedRealtime()}")
            }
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

    private fun beginPairing(identity: V1ConnectionIdentity) {
        val revokedStreams: StreamConnection?
        synchronized(gattLock) {
            if (currentIdentity != identity || !pairing.begin()) return
            revokedStreams = streams
            streams = null
            networkControl?.close()
            networkControl = null
            val deadline = pairingDeadlineMillis ?: (elapsedRealtime() + pairingTimeoutMillis)
            pairingDeadlineMillis = deadline
            if (connectedGeneration == identity.generation) {
                val timeout = Runnable {
                    synchronized(gattLock) {
                        if (currentIdentity != identity || !pairing.active || pairingDeadlineMillis != deadline) return@Runnable
                    }
                    emitPairingFailedOnce(identity, V1PairingFailureReason.TIMEOUT, "系统配对确认超时")
                    closeGatt(V1DisconnectReason.PAIRING_FAILED, V1TimeoutException("系统配对确认超时"), expectedIdentity = identity)
                }
                pairingTimeout = timeout
                handler.postDelayed(timeout, remainingTimeout(deadline))
            }
        }
        revokedStreams?.close()
        emitEvent(V1TransportEvent.PairingRequired(identity))
    }

    private fun clearPairingDeadline() {
        pairingTimeout?.let(handler::removeCallbacks)
        pairingTimeout = null
        pairingDeadlineMillis = null
    }

    private suspend fun awaitBonded(identity: V1ConnectionIdentity) {
        val current = synchronized(gattLock) {
            if (currentIdentity != identity) throw V1BleException("配对期间 v1 连接已变更")
            gatt?.device ?: throw V1BleException("v1 BLE 尚未连接")
        }
        val waiter = CompletableDeferred<Unit>()
        val start = synchronized(gattLock) {
            val state = readBondState(current)
            if (state == BluetoothDevice.BOND_BONDED) {
                pairing.observeBond()
                return
            }
            if (pairing.bondRemoved(state)) return@synchronized null
            bondWaiter = waiter
            pairing.claimBondStart(state)
        } ?: staleBond(identity)
        beginPairing(identity)
        if (start) {
            val started = try {
                @SuppressLint("MissingPermission")
                bondStarter.startBond(current)
            } catch (error: RuntimeException) {
                Log.w(TAG, "pairing phase=BOND_START_FAILED reason=${error::class.java.simpleName}")
                false
            }
            if (!started) synchronized(gattLock) {
                if (currentIdentity == identity) bondStartFailedGeneration = identity.generation
            }
        }
        try {
            withTimeout(pairingRemaining() ?: 0L) { waiter.await() }
        } finally {
            synchronized(gattLock) {
                if (bondWaiter === waiter) bondWaiter = null
            }
        }
    }

    private suspend fun awaitSubscription(
        identity: V1ConnectionIdentity,
        initial: CompletableDeferred<Unit>? = null,
    ) {
        var waiter = initial ?: subscribe(identity)
        var retried = false
        while (true) {
            try {
                awaitWithPairing(connectTimeoutMillis, ::pairingRemaining) { waiter.await() }
                if (pairingInProgress) awaitBonded(identity)
                return
            } catch (error: V1AttException) {
                if (!error.requiresAuthentication) throw error
                if (retried) staleBond(identity)
                retried = true
                awaitBonded(identity)
                waiter = subscribe(identity)
            }
        }
    }

    private fun subscribe(identity: V1ConnectionIdentity): CompletableDeferred<Unit> {
        val waiter = CompletableDeferred<Unit>()
        val current = synchronized(gattLock) {
            if (currentIdentity != identity) throw V1BleException("订阅期间 v1 连接已变更")
            ready = waiter
            gatt ?: throw V1BleException("v1 BLE 尚未连接")
        }
        if (!writeCccd(current)) throw V1BleException("CCCD 写入被拒绝")
        return waiter
    }

    private fun startCccdWrite(activeGatt: BluetoothGatt, settled: Boolean = false) {
        val waiter = synchronized(gattLock) {
            if (gatt !== activeGatt || !indications.beginSubscription(settled)) return
            mtuSettleRunnable?.let(handler::removeCallbacks)
            mtuSettleRunnable = null
            ready
        }
        if (!writeCccd(activeGatt)) {
            waiter?.completeExceptionally(V1BleException("CCCD 写入被拒绝"))
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeCccd(activeGatt: BluetoothGatt): Boolean {
        val event = synchronized(gattLock) {
            if (gatt !== activeGatt) return false
            eventCharacteristic ?: return false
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
            val actual = try {
                current.bondState
            } catch (error: SecurityException) {
                closeGatt(
                    V1DisconnectReason.TRANSPORT_FAILURE,
                    V1BleException("Bluetooth 连接权限不可用", error),
                    expectedIdentity = identity,
                )
                return
            }
            val reported = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, actual)
            val bondState = bondTransition(reported, actual)
            when (bondState) {
                BluetoothDevice.BOND_BONDING -> {
                    Log.i(TAG, "pairing phase=BONDING")
                    synchronized(gattLock) {
                        if (currentIdentity != identity) return
                        bondStartFailedGeneration = -1L
                    }
                    beginPairing(identity)
                    if (actual == BluetoothDevice.BOND_BONDED) onBonded(identity)
                }
                BluetoothDevice.BOND_BONDED -> onBonded(identity)
                BluetoothDevice.BOND_NONE -> {
                    Log.w(TAG, "pairing phase=FAILED bondState=BOND_NONE")
                    val error = V1BleException("LE Secure Connections 配对失败")
                    val removed = synchronized(gattLock) {
                        if (currentIdentity != identity) return
                        pairing.bondRemoved(bondState)
                    }
                    emitPairingFailedOnce(
                        identity,
                        if (removed) V1PairingFailureReason.STALE_BOND else V1PairingFailureReason.SYSTEM_REJECTED,
                        if (removed) "系统配对记录已移除，请重新配对" else "配对被拒绝或取消",
                    )
                    closeGatt(V1DisconnectReason.PAIRING_FAILED, error, expectedIdentity = identity)
                }
            }
        }
    }

    private fun onBonded(identity: V1ConnectionIdentity) {
        val complete = synchronized(gattLock) {
            if (currentIdentity != identity) return
            pairing.observeBond()
            bondWaiter?.complete(Unit)
            pairing.active && connectedGeneration == identity.generation && pendingExchange == null
        }
        if (complete) emitAuthenticatedOnce(identity)
    }

    @SuppressLint("MissingPermission")
    private fun readBondState(device: BluetoothDevice): Int = try {
        device.bondState
    } catch (error: SecurityException) {
        throw V1BleException("Bluetooth 连接权限不可用", error)
    }

    private fun isCurrentGatt(gatt: BluetoothGatt): Boolean =
        synchronized(gattLock) { this.gatt === gatt }

    private fun failConnection(
        gatt: BluetoothGatt,
        error: Throwable,
        reason: V1DisconnectReason = V1DisconnectReason.TRANSPORT_FAILURE,
    ) = closeGatt(reason, error, expectedGatt = gatt)

    private fun discoverServices(gatt: BluetoothGatt) {
        if (!isCurrentGatt(gatt)) return
        try {
            if (!gatt.discoverServices()) {
                failConnection(gatt, V1BleException("服务发现请求被拒绝"))
            }
        } catch (error: SecurityException) {
            failConnection(gatt, V1BleException("Bluetooth 连接权限不可用", error))
        }
    }

    private val callback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            val generation = synchronized(gattLock) {
                if (this@V1BleTransport.gatt !== gatt) return
                currentIdentity?.generation
            }
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "GATT generation=$generation state=$newState status=$status elapsed_ms=${elapsedRealtime()}")
            }
            if (status != BluetoothGatt.GATT_SUCCESS ||
                newState != android.bluetooth.BluetoothProfile.STATE_CONNECTED
            ) {
                val error = V1BleException("BLE 连接状态异常：status=$status state=$newState")
                val bondState = runCatching { readBondState(gatt.device) }.getOrNull()
                val (pairingIdentity, removed) = synchronized(gattLock) {
                    if (this@V1BleTransport.gatt !== gatt) return
                    val unbonded = bondState != null && bondState != BluetoothDevice.BOND_BONDED
                    val removed = pairing.bondRemoved(bondState)
                    val identity = currentIdentity?.takeIf { removed || pairing.active || (indications.started && unbonded) }
                    identity to removed
                }
                if (pairingIdentity != null) {
                    emitPairingFailedOnce(
                        pairingIdentity,
                        if (removed) V1PairingFailureReason.STALE_BOND else V1PairingFailureReason.LINK_LOSS,
                        if (removed) "系统配对记录已移除，请重新配对" else "配对期间 Bluetooth 连接丢失",
                    )
                    failConnection(gatt, error, V1DisconnectReason.PAIRING_FAILED)
                    return
                }
                failConnection(gatt, error, V1DisconnectReason.LINK_LOSS)
                return
            }
            discoverServices(gatt)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (!isCurrentGatt(gatt)) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failConnection(gatt, V1BleException("服务发现失败：$status"))
                return
            }
            val service = gatt.getService(SERVICE_UUID)
            val incompleteStream = gatt.streamCharacteristic() != null && gatt.streamConsumedCharacteristic() == null
            if (service != null && (gatt.services.size == 1 || incompleteStream)) {
                val refresh = synchronized(gattLock) {
                    this@V1BleTransport.gatt === gatt && pairing.bonded && indications.beginLegacyRefresh()
                }
                if (refresh && gatt.invalidateLegacyTable()) {
                    if (BuildConfig.DEBUG) Log.d(TAG, "refreshing bonded legacy service table")
                    handler.postDelayed({ discoverServices(gatt) }, 500L)
                    return
                }
            }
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
                failConnection(gatt, V1BleException("v1 GATT profile 被拒绝：$profileError"))
                return
            }
            val mtuReady = synchronized(gattLock) {
                if (this@V1BleTransport.gatt !== gatt || indications.profileReady) return
                commandCharacteristic = command
                eventCharacteristic = event
                indications.onProfileReady()
                indications.mtu >= V1Contract.REQUIRED_ATT_MTU
            }
            @SuppressLint("MissingPermission")
            if (mtuReady) {
                startCccdWrite(gatt)
            } else if (!gatt.requestMtu(V1Contract.REQUIRED_ATT_MTU)) {
                failConnection(gatt, V1BleException("MTU 请求被拒绝"))
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (!isCurrentGatt(gatt)) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failConnection(gatt, V1BleException("MTU 协商失败：$status"))
                return
            }
            synchronized(gattLock) {
                if (this@V1BleTransport.gatt !== gatt) return
                indications.onMtuChanged(mtu)
                if (!indications.profileReady || indications.started) return
                if (indications.mtu < V1Contract.REQUIRED_ATT_MTU) {
                    if (mtuSettleRunnable == null) {
                        val settle = Runnable { startCccdWrite(gatt, settled = true) }
                        mtuSettleRunnable = settle
                        handler.postDelayed(settle, 300L)
                    }
                    return
                }
            }
            startCccdWrite(gatt)
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            val waiter = synchronized(gattLock) {
                if (this@V1BleTransport.gatt !== gatt || descriptor.uuid != CCCD_UUID) return
                if (descriptor.characteristic !== eventCharacteristic) {
                    if (descriptor.characteristic === networkControl?.characteristic) {
                        networkControl?.onSubscribed(status)
                    }
                    return
                }
                ready ?: return
            }
            if (status == BluetoothGatt.GATT_SUCCESS) waiter.complete(Unit)
            else waiter.completeExceptionally(attException("CCCD 写入失败", status))
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            if (characteristic.uuid == NetworkProtocol.uuid) {
                controlFor(gatt, characteristic)?.onRead(status, value)
                return
            }
            if (characteristic.uuid != StreamInfo.INFO_UUID || characteristic.service?.uuid != StreamInfo.SERVICE_UUID) return
            if (BuildConfig.DEBUG) Log.d(TAG, "stream info status=$status size=${value.size}")
            val pending = synchronized(gattLock) {
                if (this@V1BleTransport.gatt !== gatt) return
                infoRead
            }
            pending?.complete(if (status == BluetoothGatt.GATT_SUCCESS) StreamInfo.parse(value) else null)
        }

        override fun onServiceChanged(gatt: BluetoothGatt) {
            // A bonded phone can still have the previous attribute table after an upgrade.
            failConnection(gatt, V1BleException("设备服务已更新，请重新连接"))
        }

        override fun onPhyRead(gatt: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            if (isCurrentGatt(gatt) && BuildConfig.DEBUG) {
                Log.d(TAG, "LE PHY tx=$txPhy rx=$rxPhy status=$status")
            }
        }

        override fun onPhyUpdate(gatt: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            onPhyRead(gatt, txPhy, rxPhy, status)
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (characteristic.uuid == NetworkProtocol.uuid) {
                controlFor(gatt, characteristic)?.onWrite(status)
                return
            }
            if (characteristic.uuid == StreamInfo.CONSUMED_UUID && characteristic.service?.uuid == StreamInfo.SERVICE_UUID) {
                val pending = synchronized(gattLock) {
                    if (this@V1BleTransport.gatt !== gatt) return
                    consumedWrite ?: return
                }
                if (status == BluetoothGatt.GATT_SUCCESS) pending.complete(Unit)
                else pending.completeExceptionally(IOException("设备拒绝接收进度，状态 $status"))
                return
            }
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

    private fun controlFor(current: BluetoothGatt, attribute: BluetoothGattCharacteristic) =
        synchronized(gattLock) { networkControl?.takeIf { current === gatt && it.characteristic === attribute } }

    private fun onValue(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
    ) {
        if (characteristic.uuid == NetworkProtocol.uuid) {
            controlFor(gatt, characteristic)?.onNotify(value)
            return
        }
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
            retireForProtocolError(gatt)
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
            retireForProtocolError(gatt)
            return
        }
        checkNotNull(exchange).responseWaiter.complete(value.copyOf())
    }

    private fun emitAuthenticatedOnce(identity: V1ConnectionIdentity) {
        val revision = synchronized(gattLock) {
            if (currentIdentity != identity || pairingFailedGeneration == identity.generation) return
            clearPairingDeadline()
            if (!pairing.authenticate()) return
            pairing.revision
        }
        emitEvent(V1TransportEvent.Authenticated(identity, revision))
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
            if (currentIdentity != identity || pairingFailedGeneration == identity.generation) false else {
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

    private fun retireForProtocolError(gatt: BluetoothGatt) {
        if (!closed.get()) closeGatt(V1DisconnectReason.PROTOCOL_ERROR, expectedGatt = gatt)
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
