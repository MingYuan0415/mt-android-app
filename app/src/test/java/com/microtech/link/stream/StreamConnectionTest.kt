package com.microtech.link.stream

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

internal fun vectors(profile: String): JSONObject {
    val file = File(System.getProperty("deviceLinkContract"), "$profile/vectors/golden.json")
    return JSONObject(file.readText())
}

internal fun JSONObject.bytes(key: String) = getString(key).hexToByteArray()

class StreamConnectionTest {
    private val golden = vectors("stream")
    private val info = requireNotNull(StreamInfo.parse(golden.bytes("info")))

    @Test
    fun infoAndInvalidValuesFromSharedContract() {
        assertEquals(239, info.psm)
        assertTrue(info.supports(StreamPurpose.FILES))
        assertTrue(info.supports(StreamPurpose.DIAGNOSTICS))
        assertTrue(!info.supports(StreamPurpose.NETWORK))
        val network = requireNotNull(StreamInfo.parse(golden.bytes("network_info")))
        assertTrue(network.supports(StreamPurpose.FILES))
        assertTrue(network.supports(StreamPurpose.NETWORK))
        assertTrue(!network.supports(StreamPurpose.DIAGNOSTICS))
        val invalid = golden.getJSONArray("invalid_info")
        repeat(invalid.length()) { assertNull(StreamInfo.parse(invalid.getString(it).hexToByteArray())) }
    }

    @Test
    fun readsAcrossSduBoundariesAndReopensAfterClose() = runBlocking {
        for (purpose in StreamPurpose.entries) {
            val payload = ByteArray(3000) { it.toByte() }
            val reply = golden.bytes("accepted") + payload
            val socket = TestSocket(object : ByteArrayInputStream(reply) {
                override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, minOf(len, 3))
            })
            val supported = if (purpose == StreamPurpose.NETWORK) {
                requireNotNull(StreamInfo.parse(golden.bytes("network_info")))
            } else info
            val endpoint = StreamConnection(supported) { socket }
            endpoint.withStream(purpose) {
                assertEquals(UUID.fromString("00010203-0405-0607-0809-0a0b0c0d0e0f"), it.bindingId)
                val bytes = ByteArray(payload.size)
                it.input.readFully(bytes)
                assertArrayEquals(payload, bytes)
                it.output.write(payload)
            }
            assertArrayEquals(golden.bytes("open_${purpose.name.lowercase()}") + payload, socket.output.toByteArray())
            assertEquals(1, socket.closes.get())
        }
    }

    @Test
    fun overlappingChannelsHoldOnePriorityLeaseUntilTheLastClose() = runBlocking {
        val transitions = mutableListOf<Boolean>()
        val endpoint = StreamConnection(StreamInfo(239, 13), onActivityChanged = { transitions += it }) {
            TestSocket(ByteArrayInputStream(golden.bytes("accepted")))
        }
        endpoint.withStream(StreamPurpose.NETWORK) {
            endpoint.withStream(StreamPurpose.FILES) {
                assertEquals(listOf(true), transitions)
            }
            assertEquals(listOf(true), transitions)
        }
        assertEquals(listOf(true, false), transitions)
        endpoint.withStream(StreamPurpose.FILES) { endpoint.close() }
        assertEquals(listOf(true, false, true, false), transitions)
    }

    @Test
    fun failedSocketConnectReleasesPriorityAndClosesExactlyOnce() = runBlocking {
        val transitions = mutableListOf<Boolean>()
        val socket = object : TestSocket(ByteArrayInputStream(byteArrayOf())) {
            override fun connect() = throw IOException("connect failed")
        }
        val endpoint = StreamConnection(info, onActivityChanged = { transitions += it }) { socket }
        val result = runCatching { endpoint.withStream(StreamPurpose.FILES) { error("unexpected") } }
        assertEquals("connect failed", result.exceptionOrNull()?.message)
        endpoint.close()
        assertEquals(listOf(true, false), transitions)
        assertEquals(1, socket.closes.get())
    }

    @Test
    fun reportsOnlyCompleteReadStepsWithoutCountingTheHandshake() = runBlocking {
        val step = StreamInfo.CONSUMED_STEP
        val reply = golden.bytes("accepted") + ByteArray(step * 3 + 42)
        val socket = TestSocket(ByteArrayInputStream(reply))
        val endpoint = StreamConnection(info) { socket }
        endpoint.withStream(StreamPurpose.FILES) {
            it.input.readFully(ByteArray(step - 1))
            assertTrue(socket.reports.tryReceive().isFailure)
            assertEquals(0, it.input.read())
            assertArrayEquals(golden.bytes("consumed"), withTimeout(2000) { socket.reports.receive() })
            assertEquals(step * 2 + 42, it.input.read(ByteArray(step * 3)))
            val latest = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(0x1234).putLong(3L * step).array()
            assertArrayEquals(latest, withTimeout(2000) { socket.reports.receive() })
            assertEquals(-1, it.input.read())
        }
        assertTrue(socket.reports.tryReceive().isFailure)
    }

    @Test
    fun consumptionFailureClosesBlockedSocketAndReleasesChannel() = runBlocking {
        val reply = golden.bytes("accepted") + ByteArray(StreamInfo.CONSUMED_STEP)
        val release = CountDownLatch(1)
        val input = object : ByteArrayInputStream(reply) {
            override fun read(): Int {
                release.await()
                return -1
            }
            override fun close() = release.countDown()
        }
        val failed = object : TestSocket(input) {
            override suspend fun reportConsumed(value: ByteArray) {
                throw IOException("GATT write failed")
            }
        }
        val sockets = ArrayDeque(listOf(failed, TestSocket(ByteArrayInputStream(golden.bytes("accepted")))))
        val endpoint = StreamConnection(info) { sockets.removeFirst() }
        val failure = runCatching {
            withTimeout(2000) {
                endpoint.withStream(StreamPurpose.DIAGNOSTICS) {
                    it.input.readFully(ByteArray(StreamInfo.CONSUMED_STEP))
                    it.input.read()
                }
            }
        }.exceptionOrNull()
        assertEquals("GATT write failed", failure?.message)
        assertEquals(1, failed.closes.get())
        endpoint.withStream(StreamPurpose.FILES) { assertTrue(it.input.available() == 0) }
    }

    @Test
    fun refusesZeroStreamId() {
        val reply = golden.bytes("accepted").also { it.fill(0, 18) }
        val endpoint = StreamConnection(info) { TestSocket(ByteArrayInputStream(reply)) }
        assertThrows(IOException::class.java) {
            runBlocking { endpoint.withStream(StreamPurpose.FILES) { error("unexpected") } }
        }
    }

    @Test
    fun rejectedHandshakeReleasesSlotAndTruncatedOneNeverEntersBusiness() {
        val replies = ArrayDeque(listOf("unsupported", "open_files", "accepted"))
        val endpoint = StreamConnection(info) { TestSocket(ByteArrayInputStream(golden.bytes(replies.removeFirst()))) }
        assertThrows(StreamRefused::class.java) {
            runBlocking { endpoint.withStream(StreamPurpose.FILES) { error("unexpected") } }
        }
        assertThrows(EOFException::class.java) {
            runBlocking { endpoint.withStream(StreamPurpose.FILES) { error("unexpected") } }
        }
        runBlocking { endpoint.withStream(StreamPurpose.FILES) { it.close() } }
    }

    @Test
    fun retiringConnectionInterruptsBlockedReaderAndRejectsStaleOpen() = runBlocking {
        val socket = BlockingSocket()
        val endpoint = StreamConnection(info) { socket }
        val pending = async { runCatching { endpoint.withStream(StreamPurpose.FILES) { error("unexpected") } } }
        withTimeout(2000) { socket.reading.await() }
        val busy = runCatching { endpoint.withStream(StreamPurpose.FILES) {} }.exceptionOrNull()
        assertEquals(2, (busy as StreamRefused).status)
        endpoint.close()
        endpoint.close()
        assertTrue(withTimeout(2000) { pending.await().isFailure })
        assertTrue(runCatching { endpoint.withStream(StreamPurpose.FILES) {} }.exceptionOrNull() is IOException)
        assertEquals(1, socket.closes.get())
    }

    @Test
    fun peerStillClosingRetriesOnlyBeforeBusinessData() = runBlocking {
        val accepted = golden.bytes("accepted")
        val busy = golden.bytes("unsupported").also { it[0] = 2 }
        val attempts = AtomicInteger()
        val transitions = mutableListOf<Boolean>()
        val endpoint = StreamConnection(info, onActivityChanged = { transitions += it }) {
            TestSocket(ByteArrayInputStream(if (attempts.incrementAndGet() == 1) busy else accepted))
        }
        val outcome = runCatching { endpoint.withStream(StreamPurpose.FILES) { throw StreamRefused(2) } }
        assertTrue(outcome.exceptionOrNull() is StreamRefused)
        assertEquals(listOf(true, false), transitions)
        assertEquals(2, attempts.get())
    }

    @Test
    fun repeatedResourceRefusalsShareTheOpenDeadline() = runBlocking {
        val busy = golden.bytes("unsupported").also { it[0] = 2 }
        val attempts = AtomicInteger()
        val endpoint = StreamConnection(info, handshakeMillis = 380) {
            attempts.incrementAndGet()
            TestSocket(ByteArrayInputStream(busy))
        }
        val result = runCatching {
            withTimeout(1500) { endpoint.withStream(StreamPurpose.FILES) { error("unexpected") } }
        }
        assertEquals(2, (result.exceptionOrNull() as StreamRefused).status)
        assertEquals(2, attempts.get())
    }

    @Test
    fun cancellingAndTimeoutBothCloseBlockedSockets() = runBlocking {
        val socket = BlockingSocket()
        val endpoint = StreamConnection(info) { socket }
        val pending = async { endpoint.withStream(StreamPurpose.FILES) {} }
        withTimeout(2000) { socket.reading.await() }
        withTimeout(2000) { pending.cancelAndJoin() }
        assertEquals(1, socket.closes.get())
        val next = BlockingSocket()
        val timeout = StreamConnection(info, handshakeMillis = 50) { next }
        val result = runCatching { withTimeout(2000) { timeout.withStream(StreamPurpose.FILES) {} } }
        assertTrue(result.exceptionOrNull() is IOException)
        assertEquals(1, next.closes.get())
    }

    private open class TestSocket(override val input: InputStream) : StreamSocket {
        override val output = ByteArrayOutputStream()
        val reports = Channel<ByteArray>(Channel.UNLIMITED)
        override suspend fun reportConsumed(value: ByteArray) = reports.send(value)
        val closes = AtomicInteger()
        override fun connect() = Unit
        override fun close() {
            closes.incrementAndGet()
            input.close()
        }
    }

    private class BlockingSocket(
        val reading: CompletableDeferred<Unit> = CompletableDeferred(),
        val latch: CountDownLatch = CountDownLatch(1),
    ) : TestSocket(object : InputStream() {
        override fun read(): Int {
            reading.complete(Unit)
            latch.await()
            return -1
        }

        override fun close() = latch.countDown()
    })
}
