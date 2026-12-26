package com.microtech.link

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.microtech.DeviceLinkApplication
import com.microtech.link.ble.V1BleTransport
import com.microtech.link.stream.BENCHMARK_BYTES
import com.microtech.link.stream.Probe
import com.microtech.link.stream.StreamPurpose
import com.microtech.link.stream.measure
import com.microtech.link.v1.V1DeviceLinkClient
import com.microtech.link.v1.V1SyncResult
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in only. Use adb -s SERIAL shell am instrument with -e hardware stream on the paired test phone. */
class StreamHardwareTest {
    @Test
    @SuppressLint("MissingPermission")
    fun pairedPeer() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("hardware") == "stream")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as DeviceLinkApplication
        val address = requireNotNull(app.preferredDeviceStore.device).address
        val transport = V1BleTransport(app)
        val client = V1DeviceLinkClient(transport)
        val mode = args.getString("probe") ?: "echo"
        val chunk = args.getString("chunk")?.toInt() ?: 245
        val runs = args.getString("runs")?.toInt() ?: 1
        runBlocking {
            val events = launch { client.events.collect {} }
            try {
                if (mode == "invalidate" || mode == "legacyFresh" || mode == "legacyUpgrade") {
                    val peer = app.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(address)
                    val connected = CompletableDeferred<Boolean>()
                    val adapter = peer.connectGatt(app, false, object : BluetoothGattCallback() {
                        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                            connected.complete(status == 0 && newState == BluetoothProfile.STATE_CONNECTED)
                        }
                    }, BluetoothDevice.TRANSPORT_LE)
                    try {
                        check(withTimeoutOrNull(12000) { connected.await() } == true)
                        delay(500)
                        val result = BluetoothGatt::class.java.getMethod("refresh").invoke(adapter)
                        Log.i(TAG, "LE service cache invalidated=$result")
                        delay(1000)
                    } finally {
                        adapter.disconnect()
                        adapter.close()
                    }
                    delay(1500)
                }
                if (mode == "rediscover" && Build.VERSION.SDK_INT >= 37) {
                    val peer = app.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(address)
                    Log.i(TAG, "LE service refresh requested=${peer.fetchUuids(BluetoothDevice.TRANSPORT_LE)}")
                    delay(5000)
                }
                client.connect(address, requireBond = true)
                assertTrue(client.syncAfterConnect() is V1SyncResult.Ready)
                val info = client.streamEndpoint?.info
                record("sync mtu=${client.attMtu} info=$info")
                if (mode == "legacy" || mode == "legacyFresh" || mode == "legacyUpgrade") {
                    assertEquals(null, info)
                    client.getStatus()
                    record("PASS legacy GATT control without Stream")
                    if (mode != "legacyUpgrade") return@runBlocking
                    client.disconnect()
                    // Keep this transport alive while the hardware operator flashes the diagnostic build.
                    record("WAIT firmware upgrade")
                    delay(args.getString("upgradeMs")?.toLong() ?: 120_000L)
                    client.connect(address, requireBond = true)
                    assertTrue(client.syncAfterConnect() is V1SyncResult.Ready)
                    record("reconnected on same transport mtu=${client.attMtu} info=${client.streamEndpoint?.info}")
                }
                var endpoint = requireNotNull(client.streamEndpoint)
                assertTrue(endpoint.info.supports(StreamPurpose.DIAGNOSTICS))
                suspend fun run(probe: Probe, length: Int, pause: Long = 0) = coroutineScope {
                    val test = async {
                        endpoint.measure(probe, length, chunk, pause) {
                            Log.d(TAG, it)
                        }
                    }
                    var queries = 0
                    while (withTimeoutOrNull(3000) { test.join() } == null) {
                        client.getStatus()
                        queries++
                    }
                    val result = test.await()
                    client.getStatus()
                    record("PASS ${result.summary()} chunk=$chunk pending_ms=$pause gatt=${queries + 1} " +
                        "internal=${result.freeInternal} low=${result.minimumInternal}")
                    delay(400)
                }
                repeat(runs) { index ->
                    record("start $mode run=${index + 1}")
                    when (mode) {
                        "echo", "rediscover", "invalidate", "legacyUpgrade" ->
                            for (size in listOf(0, 1, 245, 498, 511, 512, 513, 4097)) run(Probe.ECHO, size)
                        "cycle" -> run(Probe.ECHO, 513)
                        "stress" -> for (probe in listOf(Probe.UPLOAD, Probe.DOWNLOAD, Probe.DUPLEX)) {
                            run(probe, args.getString("bytes")?.toInt() ?: BENCHMARK_BYTES)
                        }
                        "backpressure" -> run(Probe.DOWNLOAD, args.getString("bytes")?.toInt() ?: 1024 * 1024,
                            args.getString("pauseMs")?.toLong() ?: 5000L)
                        "disconnect", "writeDisconnect" -> {
                            // The write probe needs a diagnostic peer that pauses its receiver.
                            val writing = mode == "writeDisconnect"
                            val length = args.getString("bytes")?.toInt() ?: BENCHMARK_BYTES
                            val sent = AtomicInteger()
                            val started = CompletableDeferred<Unit>()
                            val operation = async {
                                runCatching {
                                    endpoint.withStream(StreamPurpose.DIAGNOSTICS) { stream ->
                                        if (!writing) {
                                            started.complete(Unit)
                                            return@withStream stream.input.read()
                                        }
                                        val request = ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN)
                                            .put(Probe.UPLOAD.mode.toByte()).putInt(length).array()
                                        stream.output.write(request)
                                        val buffer = ByteArray(chunk)
                                        while (sent.get() < length) {
                                            val count = minOf(chunk, length - sent.get())
                                            stream.output.write(buffer, 0, count)
                                            sent.addAndGet(count)
                                            started.complete(Unit)
                                        }
                                        sent.get()
                                    }
                                }
                            }
                            checkNotNull(withTimeoutOrNull(10000) { started.await() })
                            delay(1500)
                            if (writing) {
                                val blocked = sent.get()
                                assertTrue(blocked in 1 until length)
                                client.getStatus()
                                delay(2000)
                                assertEquals(blocked, sent.get())
                                record("PASS writer stalled at $blocked B with GATT responsive")
                            }
                            assertTrue(operation.isActive)
                            client.disconnect()
                            val closed = withTimeoutOrNull(5000) { operation.await() }
                            assertTrue(closed != null && (closed.isFailure || closed.getOrNull() == -1))
                            client.connect(address, requireBond = true)
                            assertTrue(client.syncAfterConnect() is V1SyncResult.Ready)
                            endpoint = requireNotNull(client.streamEndpoint)
                            endpoint.measure(Probe.ECHO, 257)
                            val direction = if (writing) "write" else "read"
                            record("PASS blocked $direction and reconnect")
                        }
                        else -> run(Probe.valueOf(mode.uppercase()), args.getString("bytes")?.toInt() ?: BENCHMARK_BYTES)
                    }
                }
            } finally {
                client.close()
                events.cancelAndJoin()
            }
        }
    }

    private fun record(line: String) {
        Log.i(TAG, line)
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("measurement", line) })
    }

    private companion object {
        const val TAG = "MtStreamProbe"
    }
}
