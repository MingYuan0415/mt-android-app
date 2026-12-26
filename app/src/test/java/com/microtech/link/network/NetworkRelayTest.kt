package com.microtech.link.network

import com.microtech.link.stream.DeviceStream
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkRelayTest {
    private val host = "example.com"
    private val binding = UUID.randomUUID()

    private class PairOfSockets : Closeable {
        private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val client = Socket(server.inetAddress, server.localPort).apply { soTimeout = 5000 }
        val peer = server.accept().apply { soTimeout = 5000 }
        override fun close() {
            client.close()
            peer.close()
            server.close()
        }
    }

    private inner class Channel : DeviceStream {
        private val sockets = PairOfSockets()
        override val bindingId = binding
        override val input = sockets.client.getInputStream()
        override val output = sockets.client.getOutputStream()
        override fun close() = sockets.client.close()
        fun release() = sockets.close()
        fun send(type: FrameType, id: Int, body: ByteArray = byteArrayOf()) {
            NetworkFrame(type, id, body).write(sockets.peer.getOutputStream())
        }
        fun connect(id: Int, name: String = host, port: Int = 443) {
            send(FrameType.CONNECT, id, NetworkProtocol.buffer(6)
                .putInt(NetworkProtocol.WINDOW).putShort(port.toShort()).array() + name.toByteArray())
        }
        fun read(type: FrameType, id: Int): NetworkFrame {
            val frame = NetworkFrame.read(sockets.peer.getInputStream())
            assertEquals(type, frame.type)
            assertEquals(id, frame.id)
            return frame
        }
        fun eof() = sockets.peer.getInputStream().read() < 0
    }

    @Test(timeout = 15000)
    fun stalledSocketHasItsOwnWindowAndDoesNotBlockControlOrAnotherConnection() = runBlocking {
        val channel = Channel()
        val slow = PairOfSockets()
        val fast = PairOfSockets()
        val count = AtomicInteger()
        val downloaded = AtomicInteger()
        val connector = NetworkConnector { _, track ->
            (if (count.getAndIncrement() == 0) slow else fast).client.also(track)
        }
        val relay = async(Dispatchers.IO) {
            NetworkRelay(channel, connector, { _, bytes -> downloaded.addAndGet(bytes) }, {}).run()
        }
        try {
            channel.connect(1)
            channel.read(FrameType.CONNECTED, 1)
            val segment = ByteArray(4096) { it.toByte() }
            repeat(5) { slow.peer.getOutputStream().write(segment) }
            var total = 0
            while (total < NetworkProtocol.WINDOW) total += channel.read(FrameType.DATA, 1).body.size
            assertEquals(NetworkProtocol.WINDOW, total)
            channel.connect(2)
            channel.read(FrameType.CONNECTED, 2)
            channel.send(FrameType.DATA, 2, segment)
            channel.send(FrameType.FIN, 2)
            assertArrayEquals(segment, fast.peer.getInputStream().readBytes())
            assertEquals(4096L, channel.read(FrameType.WINDOW_UPDATE, 2).bytes.long)
            fast.peer.getOutputStream().write(byteArrayOf(7, 9))
            fast.peer.shutdownOutput()
            assertArrayEquals(byteArrayOf(7, 9), channel.read(FrameType.DATA, 2).body)
            channel.read(FrameType.FIN, 2)
            assertEquals(NetworkProtocol.WINDOW + 2, downloaded.get())
            channel.send(FrameType.WINDOW_UPDATE, 1, NetworkProtocol.buffer(8).putLong(4096).array())
            while (total < segment.size * 5) total += channel.read(FrameType.DATA, 1).body.size
            channel.send(FrameType.WINDOW_UPDATE, 1, NetworkProtocol.buffer(8).putLong(total + 1L).array())
            assertEquals(NetworkError.INVALID.code, channel.read(FrameType.ERROR, 1).body.single().toInt())
            assertEquals(-1, slow.peer.getInputStream().read())
        } finally {
            relay.cancelAndJoin()
            channel.release()
            slow.close()
            fast.close()
        }
    }

    @Test(timeout = 10000)
    fun deniedNamesAndPortsNeverReachConnectorAndIdleCloses() = runBlocking {
        val channel = Channel()
        val opened = AtomicInteger()
        val relay = async(Dispatchers.IO) {
            NetworkRelay(channel, { _, _ ->
                opened.incrementAndGet()
                throw NetworkFailure(NetworkError.DNS)
            }, { _, _ -> }, {}, idleMs = 800).run()
        }
        try {
            channel.connect(1, "127.0.0.1")
            channel.connect(2, port = 80)
            channel.connect(3, "internal.local")
            repeat(3) {
                val code = channel.read(FrameType.ERROR, it + 1).body.single().toInt()
                assertEquals(NetworkError.DENIED.code, code)
            }
            assertEquals(0, opened.get())
            channel.connect(4)
            assertEquals(NetworkError.DNS.code, channel.read(FrameType.ERROR, 4).body.single().toInt())
            assertEquals(1, opened.get())
            channel.send(FrameType.RESET, 4)
            assertTrue(channel.eof())
            withTimeout(2000) { relay.await() }
        } finally {
            relay.cancelAndJoin()
            channel.release()
        }
    }

    @Test(timeout = 10000)
    fun resetAndParentCancellationWakeBlockedSockets() = runBlocking {
        val channel = Channel()
        val first = PairOfSockets()
        val next = PairOfSockets()
        var issued = 0
        val relay = async(Dispatchers.IO) {
            NetworkRelay(channel, { _, track ->
                (if (issued++ == 0) first else next).client.also(track)
            }, { _, _ -> }, {}).run()
        }
        try {
            channel.connect(9)
            channel.read(FrameType.CONNECTED, 9)
            channel.send(FrameType.RESET, 9)
            assertEquals(-1, first.peer.getInputStream().read())
            channel.connect(10)
            channel.read(FrameType.CONNECTED, 10)
            delay(50)
            withTimeout(2000) { relay.cancelAndJoin() }
            assertEquals(-1, next.peer.getInputStream().read())
            assertTrue(channel.eof())
        } finally {
            channel.release()
            first.close()
            next.close()
        }
    }
}
