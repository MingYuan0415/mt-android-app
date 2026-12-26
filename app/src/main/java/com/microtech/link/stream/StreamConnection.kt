package com.microtech.link.stream

import com.microtech.link.network.NetworkControl
import java.io.Closeable
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

internal interface StreamSocket : Closeable {
    fun connect()
    suspend fun reportConsumed(value: ByteArray)
    val input: InputStream
    val output: OutputStream
}

/** Every socket belongs to the authenticated GATT generation that published this endpoint. */
internal class StreamConnection(
    override val info: StreamInfo,
    private val handshakeMillis: Long = 20_000,
    private val idleMillis: Long = 60_000,
    override val network: NetworkControl? = null,
    private val onActivityChanged: (Boolean) -> Unit = {},
    private val createSocket: () -> StreamSocket,
) : StreamEndpoint, Closeable {
    private var retired = false
    private val current = mutableMapOf<StreamPurpose, Channel>()

    override suspend fun <T> withStream(purpose: StreamPurpose, use: suspend (DeviceStream) -> T): T {
        if (!info.supports(purpose)) throw StreamRefused(1)
        var channel = acquire(purpose)
        try {
            // A stalled writer can leave Android draining the old CoC even after close().
            // Only retry explicit resource refusals within the original OPEN deadline.
            var backoff = 150L
            while (true) {
                try {
                    return runChannel(channel, purpose, use)
                } catch (error: StreamRefused) {
                    if (error.status != 2 || channel.opened) throw error
                    val elapsed = (System.nanoTime() - channel.lastIo) / 1_000_000
                    if (elapsed + backoff >= handshakeMillis) throw error
                    delay(backoff)
                    backoff = minOf(backoff * 2, 2000L)
                    channel = acquire(purpose, replacing = channel)
                }
            }
        } finally {
            channel.close()
            synchronized(this) {
                if (current.remove(purpose, channel) && current.isEmpty()) onActivityChanged(false)
            }
        }
    }

    private fun acquire(purpose: StreamPurpose, replacing: Channel? = null) = synchronized(this) {
        if (retired) throw IOException("设备连接已变更")
        val exclusive = !info.simultaneousFilesAndNetwork || purpose == StreamPurpose.DIAGNOSTICS ||
            StreamPurpose.DIAGNOSTICS in current
        if (current[purpose] !== replacing || (exclusive && replacing == null && current.isNotEmpty())) {
            throw StreamRefused(2)
        }
        Channel(createSocket(), replacing?.lastIo ?: System.nanoTime()).also {
            // Keep the priority lease across resource-refusal retries for the same purpose.
            if (current.isEmpty()) onActivityChanged(true)
            current[purpose] = it
        }
    }

    private suspend fun <T> runChannel(
        channel: Channel,
        purpose: StreamPurpose,
        use: suspend (DeviceStream) -> T,
    ): T = coroutineScope {
        // A blocked BluetoothSocket call is interrupted only by closing the socket.
        val watchdog = launch(Dispatchers.Default) {
            while (true) {
                val limit = if (channel.opened) idleMillis else handshakeMillis
                val left = limit - (System.nanoTime() - channel.lastIo) / 1_000_000
                if (left <= 0) throw IOException("数据通道超时")
                delay(left)
            }
        }
        val progress = launch(Dispatchers.IO) { channel.reportReads() }
        try {
            async(Dispatchers.IO) {
                try {
                    channel.open(purpose)
                    use(channel)
                } catch (failure: IOException) {
                    // Cancellation closes the socket and wakes read/connect with an I/O error.
                    currentCoroutineContext().ensureActive()
                    throw failure
                }
            }.await()
        } finally {
            progress.cancel()
            watchdog.cancel()
            channel.close()
        }
    }

    override fun close() {
        val channels = synchronized(this) {
            retired = true
            current.values.toList().also {
                current.clear()
                if (it.isNotEmpty()) onActivityChanged(false)
            }
        }
        channels.forEach { it.close() }
    }

    private class Channel(private val socket: StreamSocket, @Volatile var lastIo: Long) : DeviceStream {
        private val closed = AtomicBoolean()
        private val consumed = MutableStateFlow<ByteArray?>(null)
        @Volatile var opened = false
        override lateinit var bindingId: UUID
        override lateinit var input: InputStream
        override lateinit var output: OutputStream

        suspend fun reportReads() {
            consumed.filterNotNull().collect { socket.reportConsumed(it) }
        }

        fun open(purpose: StreamPurpose) {
            if (closed.get()) throw IOException("数据通道已关闭")
            socket.connect()
            val source = socket.input
            socket.output.write(byteArrayOf(StreamInfo.VERSION.toByte(), purpose.code.toByte()))
            val reply = ByteArray(20)
            source.readFully(reply)
            if (reply[0].toInt() != 0) throw StreamRefused(reply[0].toInt() and 0xff)
            if (reply[1].toInt() != StreamInfo.VERSION) throw IOException("数据通道版本不兼容")
            val bytes = ByteBuffer.wrap(reply, 2, 16)
            bindingId = UUID(bytes.long, bytes.long)
            val streamId = reply.le16(18)
            if (streamId == 0) throw IOException("数据通道标识无效")
            input = object : InputStream() {
                private var readBytes = 0L

                // Android can keep granting CoC credits even when its local socket queue fills.
                // Report actual business reads independently of the potentially blocked writer.
                private fun advance(count: Int) {
                    if (count <= 0) return
                    lastIo = System.nanoTime()
                    val before = readBytes / StreamInfo.CONSUMED_STEP
                    readBytes += count
                    val after = readBytes / StreamInfo.CONSUMED_STEP
                    if (before != after) {
                        consumed.value = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
                            .putShort(streamId.toShort()).putLong(after * StreamInfo.CONSUMED_STEP).array()
                    }
                }

                override fun read(): Int = source.read().also { if (it >= 0) advance(1) }
                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    source.read(b, off, len).also(::advance)
                override fun available() = source.available()
                override fun close() = this@Channel.close()
            }
            output = object : FilterOutputStream(socket.output) {
                override fun write(b: Int) {
                    out.write(b)
                    lastIo = System.nanoTime()
                }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    out.write(b, off, len)
                    lastIo = System.nanoTime()
                }
                override fun close() = this@Channel.close()
            }
            lastIo = System.nanoTime()
            opened = true
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) runCatching { socket.close() }
        }
    }
}
