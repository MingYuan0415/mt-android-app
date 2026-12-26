package com.microtech.link.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothSocketException
import android.os.SystemClock
import android.util.Log
import com.microtech.BuildConfig
import com.microtech.link.network.NetworkControl
import com.microtech.link.stream.StreamConnection
import com.microtech.link.stream.StreamInfo
import com.microtech.link.stream.StreamRefused
import com.microtech.link.stream.StreamSocket
import java.io.IOException

internal fun BluetoothGatt.streamCharacteristic(): BluetoothGattCharacteristic? {
    val service = services.singleOrNull { it.uuid == StreamInfo.SERVICE_UUID } ?: return null
    return service.characteristics.singleOrNull {
        it.uuid == StreamInfo.INFO_UUID &&
            it.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0
    }
}

internal fun BluetoothGatt.streamConsumedCharacteristic(): BluetoothGattCharacteristic? {
    val service = services.singleOrNull { it.uuid == StreamInfo.SERVICE_UUID } ?: return null
    return service.characteristics.singleOrNull {
        it.uuid == StreamInfo.CONSUMED_UUID &&
            it.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0
    }
}

/**
 * The original firmware did not publish Generic Attribute / Service Changed.
 * Some bonded peers keep that one-service table even across LE UUID discovery.
 * Android has no public per-peer invalidation API. Older stacks can decline it.
 */
internal fun BluetoothGatt.invalidateLegacyTable(): Boolean = runCatching {
    BluetoothGatt::class.java.getMethod("refresh").invoke(this) == true
}.getOrDefault(false)

@SuppressLint("MissingPermission")
internal fun BluetoothGatt.streamConnection(
    info: StreamInfo,
    network: NetworkControl?,
    consumed: suspend (ByteArray) -> Unit,
): StreamConnection {
    // StreamConnection serializes transitions for this authenticated GATT generation.
    var phyRequested = false
    return StreamConnection(info, network = network, onActivityChanged = { active ->
        val priority = if (active) BluetoothGatt.CONNECTION_PRIORITY_HIGH else BluetoothGatt.CONNECTION_PRIORITY_BALANCED
        val accepted = runCatching { requestConnectionPriority(priority) }.getOrDefault(false)
        if (BuildConfig.DEBUG) {
            Log.d("DeviceStream", "priority=$priority accepted=$accepted elapsed_ms=${SystemClock.elapsedRealtime()}")
        }
        if (active && !phyRequested) {
            phyRequested = true
            val mask = BluetoothDevice.PHY_LE_2M_MASK
            runCatching { setPreferredPhy(mask, mask, BluetoothDevice.PHY_OPTION_NO_PREFERRED) }
        }
    }) { createStreamSocket(info, consumed) }
}

@SuppressLint("MissingPermission")
private fun BluetoothGatt.createStreamSocket(
    info: StreamInfo,
    consumed: suspend (ByteArray) -> Unit,
): StreamSocket {
    if (device.bondState != BluetoothDevice.BOND_BONDED) throw IOException("设备配对已失效")
    val socket = device.createL2capChannel(info.psm)
    return object : StreamSocket {
        override fun connect() {
            try {
                socket.connect()
            } catch (failure: BluetoothSocketException) {
                if (failure.errorCode == BluetoothSocketException.L2CAP_NO_RESOURCES) throw StreamRefused(2, failure)
                throw failure
            }
            if (BuildConfig.DEBUG) {
                runCatching { readPhy() }
                Log.d("DeviceStream", "CoC tx=${socket.maxTransmitPacketSize} rx=${socket.maxReceivePacketSize}")
            }
        }

        override val input get() = socket.inputStream
        override val output get() = socket.outputStream
        override suspend fun reportConsumed(value: ByteArray) = consumed(value)
        override fun close() = socket.close()
    }
}
