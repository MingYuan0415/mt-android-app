package com.microtech

import android.app.Application
import android.content.Context
import androidx.test.runner.AndroidJUnitRunner
import com.microtech.link.stream.StreamEndpoint
import com.microtech.link.v1.V1BleException
import com.microtech.link.v1.V1ConnectionIdentity
import com.microtech.link.v1.V1Contract
import com.microtech.link.v1.V1DeviceCandidate
import com.microtech.link.v1.V1DeviceLinkClient
import com.microtech.link.v1.V1Transport
import com.microtech.link.v1.V1TransportEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow

class SessionTestRunner : AndroidJUnitRunner() {
    override fun newApplication(cl: ClassLoader, className: String, context: Context): Application =
        super.newApplication(cl, SessionTestApplication::class.java.name, context)
}

class SessionTestApplication : DeviceLinkApplication() {
    internal val clients = LinkedBlockingQueue<TestTransport>()
    @Volatile internal var usePairedDevice = false
    override val deviceLinkClientFactory = DeviceLinkClientFactory {
        if (usePairedDevice) super.deviceLinkClientFactory.create()
        else V1DeviceLinkClient(TestTransport().also(clients::add))
    }
}

internal class TestTransport : V1Transport {
    override var streamEndpoint: StreamEndpoint? = null
    val closed = CountDownLatch(1)
    val channel = Channel<V1TransportEvent>(Channel.UNLIMITED)
    override val events = channel.receiveAsFlow()
    val identity = V1ConnectionIdentity("00:11:22:33:44:55", 1)
    @Volatile var currentIdentity: V1ConnectionIdentity = identity
        private set
    private var generation = 0L
    @Volatile var connectFailuresRemaining = 0
    val commands = LinkedBlockingQueue<Int>()
    var discoveryCount = 0
        private set
    override suspend fun discoverDevices(): List<V1DeviceCandidate> {
        discoveryCount++
        return listOf(V1DeviceCandidate(identity.address, "Test", -42, false))
    }
    override suspend fun connect(address: String, requireBond: Boolean): V1ConnectionIdentity {
        if (connectFailuresRemaining > 0) {
            connectFailuresRemaining--
            throw V1BleException("scheduled connect failure")
        }
        return V1ConnectionIdentity(identity.address, ++generation).also { currentIdentity = it }
    }
    override suspend fun disconnect() = Unit
    override fun close() = closed.countDown()

    override suspend fun exchange(request: ByteArray, beforeWrite: () -> Unit): ByteArray {
        beforeWrite()
        val opcode = request[0].toInt()
        commands.add(opcode)
        val result = when (opcode) {
            V1Contract.SCAN -> byteArrayOf(1, 7, 0, 0, 0)
            V1Contract.ACK_OPERATION, V1Contract.SET_WEATHER_LOCATION, V1Contract.CLEAR_WEATHER_LOCATION -> byteArrayOf(0)
            V1Contract.GET_INFO -> byteArrayOf(0, 1, 1, 2, 3, 4, 1, 0xf2.toByte(), 1)
            V1Contract.GET_OPERATION -> byteArrayOf(4)
            V1Contract.GET_STATUS -> byteArrayOf(0, 2, 0, 0)
            else -> error("Unexpected command $opcode")
        }
        return byteArrayOf((opcode or V1Contract.RESPONSE_OPCODE_MASK).toByte(), request[1]) + result
    }
}
