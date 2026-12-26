package com.microtech.link.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothStatusCodes
import com.microtech.link.network.NetworkControl
import com.microtech.link.network.NetworkProtocol
import com.microtech.link.network.NetworkSnapshot
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Installed under the transport's operation mutex after Stream Info. Callbacks match the actual attribute. */
@SuppressLint("MissingPermission")
internal class BleNetworkControl(
    private val gatt: BluetoothGatt,
    val characteristic: BluetoothGattCharacteristic,
    private val operations: Mutex,
    private val timeoutMillis: Long,
    private val timedOut: (Throwable) -> Unit,
) : NetworkControl {
    private enum class Operation { SUBSCRIBE, READ, WRITE }

    private class Pending(val operation: Operation) {
        val done = CompletableDeferred<Boolean>()
    }

    @Volatile private var pending: Pending? = null
    @Volatile private var retired = false
    private var latest: MutableStateFlow<NetworkSnapshot>? = null
    override val snapshots get() = checkNotNull(latest)

    suspend fun subscribe(cccd: BluetoothGattDescriptor): Boolean {
        if (!gatt.setCharacteristicNotification(characteristic, true)) return false
        if (!request(Operation.SUBSCRIBE) {
                gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                    BluetoothStatusCodes.SUCCESS
            }
        ) return false
        return request(Operation.READ) { gatt.readCharacteristic(characteristic) } && latest != null
    }

    override suspend fun write(value: ByteArray) = operations.withLock {
        if (!request(Operation.WRITE) {
                gatt.writeCharacteristic(characteristic, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                    BluetoothStatusCodes.SUCCESS
            }
        ) throw IOException("设备拒绝网络共享设置")
    }

    private suspend fun request(operation: Operation, start: () -> Boolean): Boolean {
        val waiter = Pending(operation)
        pending = waiter
        try {
            if (retired || gatt.device.bondState != BluetoothDevice.BOND_BONDED || !start()) return false
            // GATT reports no write identifier. Drain the submitted operation even when the caller leaves.
            return withContext(NonCancellable) {
                withTimeout(timeoutMillis) { waiter.done.await() }
            }
        } catch (error: TimeoutCancellationException) {
            timedOut(error)
            throw IOException("网络共享控制超时", error)
        } finally {
            pending = null
        }
    }

    fun onSubscribed(status: Int) {
        pending?.takeIf { it.operation == Operation.SUBSCRIBE }?.done?.complete(status == BluetoothGatt.GATT_SUCCESS)
    }

    fun onWrite(status: Int) {
        pending?.takeIf { it.operation == Operation.WRITE }?.done?.complete(status == BluetoothGatt.GATT_SUCCESS)
    }

    fun onRead(status: Int, value: ByteArray) {
        val waiter = pending?.takeIf { it.operation == Operation.READ } ?: return
        val snapshot = NetworkProtocol.snapshot(value)
        if (status == BluetoothGatt.GATT_SUCCESS && snapshot != null) {
            latest = MutableStateFlow(snapshot)
            waiter.done.complete(true)
        } else {
            waiter.done.complete(false)
        }
    }

    fun onNotify(value: ByteArray) {
        val state = latest ?: return
        val next = NetworkProtocol.snapshot(value) ?: return
        if (!retired && next.generation == state.value.generation && next.binding == state.value.binding) {
            state.value = next
        }
    }

    fun close() {
        retired = true
        pending?.done?.complete(false)
    }
}
