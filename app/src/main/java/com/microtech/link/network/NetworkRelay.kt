package com.microtech.link.network

import com.microtech.link.network.NetworkProtocol.MAX_PAYLOAD
import com.microtech.link.network.NetworkProtocol.STEP
import com.microtech.link.network.NetworkProtocol.WINDOW
import com.microtech.link.stream.DeviceStream
import java.io.EOFException
import java.io.IOException
import java.net.Socket
import java.util.BitSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** One authenticated CoC. The single reader never waits for a TCP socket to drain. */
internal class NetworkRelay(
    private val stream: DeviceStream,
    private val connector: NetworkConnector,
    private val traffic: (up: Int, down: Int) -> Unit,
    private val onError: (NetworkError) -> Unit,
    private val idleMs: Long = 10_000,
) {
    private val seen = BitSet()
    private val connections = ConcurrentHashMap<Int, Connection>()
    private class Write(val frame: NetworkFrame, val completion: CompletableDeferred<Unit>)

    // Every producer awaits its frame. One ready DATA per socket gives round-robin progress.
    private val control = Channel<Write>(8)
    private val data = Channel<Write>(4)
    private val idleLock = Any()
    private var idle: Job? = null
    @Volatile private var closing = false

    suspend fun run() = withContext(Dispatchers.IO) {
        coroutineScope {
            val owner = this
            scheduleRelease(owner)
            val writer = launch { writeFrames() }
            val reader = async {
                try {
                    while (isActive) dispatch(owner, NetworkFrame.read(stream.input))
                } catch (_: EOFException) {
                    // A peer can end an idle session before our local timer expires.
                } catch (error: IOException) {
                    if (!closing && isActive) throw error
                }
            }
            try {
                reader.await()
            } finally {
                synchronized(idleLock) {
                    closing = true
                    idle?.cancel()
                }
                stream.close()
                writer.cancel()
                connections.values.forEach { it.stop() }
            }
        }
    }

    private fun scheduleRelease(owner: CoroutineScope) = synchronized(idleLock) {
        if (!closing && connections.isEmpty()) {
            idle?.cancel()
            idle = owner.launch {
                delay(idleMs)
                synchronized(idleLock) {
                    if (closing || connections.isNotEmpty() || idle !== coroutineContext[Job]) return@launch
                    closing = true
                }
                stream.close()
            }
        }
    }

    private suspend fun send(frame: NetworkFrame) {
        val queue = if (frame.type == FrameType.DATA) data else control
        val pending = Write(frame, CompletableDeferred())
        queue.send(pending)
        try {
            pending.completion.await()
        } finally {
            pending.completion.cancel()
        }
    }

    private suspend fun writeFrames() {
        while (true) {
            val pending = select {
                control.onReceive { it }
                data.onReceive { it }
            }
            if (!pending.completion.isActive) continue
            try {
                pending.frame.write(stream.output)
                pending.completion.complete(Unit)
            } catch (failure: IOException) {
                // A failed SDU can leave a prefix on the wire. Retire all IDs with the stream.
                stream.close()
                pending.completion.completeExceptionally(failure)
                throw failure
            }
        }
    }

    private suspend fun reject(id: Int, reason: NetworkError) {
        onError(reason)
        send(NetworkFrame(FrameType.ERROR, id, byteArrayOf(reason.code.toByte())))
    }

    private suspend fun dispatch(owner: CoroutineScope, frame: NetworkFrame) {
        val id = frame.id
        if (frame.type != FrameType.CONNECT) {
            val peer = connections[id]
            if (peer == null) {
                if (!seen[id]) reject(id, NetworkError.INVALID)
                return
            }
            try {
                peer.accept(frame)
            } catch (failure: NetworkFailure) {
                peer.stop()
                reject(id, failure.reason)
            }
            return
        }

        if (seen[id]) {
            connections[id]?.stop()
            reject(id, NetworkError.INVALID)
            return
        }
        seen.set(id)
        val host = String(frame.body, 6, frame.body.size - 6, Charsets.US_ASCII)
        if (frame.bytes.getShort(4).toInt() != 443 || !connector.permits(host)) {
            reject(id, NetworkError.DENIED)
            return
        }
        if (connections.size >= 4) {
            reject(id, NetworkError.BUSY)
            return
        }
        val peer = Connection(id)
        peer.job = owner.launch(start = CoroutineStart.LAZY) {
            try {
                peer.run(host)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (isActive && !peer.completed) {
                    reject(id, (failure as? NetworkFailure)?.reason ?: NetworkError.IO)
                }
            }
        }
        synchronized(idleLock) {
            if (closing) {
                peer.job.cancel()
                return
            }
            idle?.cancel()
            connections[id] = peer
        }
        peer.job.invokeOnCompletion {
            peer.closeSocket()
            connections.remove(id, peer)
            scheduleRelease(owner)
        }
        peer.job.start()
    }

    private inner class Connection(private val id: Int) {
        lateinit var job: Job
        private val closed = AtomicBoolean()
        @Volatile private var socket: Socket? = null
        @Volatile private var connected = false
        @Volatile private var remoteEnded = false
        @Volatile private var localEnded = false
        val completed get() = remoteEnded && localEnded
        private val inbound = ReceiveWindow()
        private val sent = AtomicLong()
        private val consumed = AtomicLong()
        private val writable = Channel<Unit>(Channel.CONFLATED)

        fun accept(frame: NetworkFrame) {
            if (frame.type == FrameType.RESET || frame.type == FrameType.ERROR) {
                stop()
                return
            }
            if (!connected) throw NetworkFailure(NetworkError.INVALID)
            when (frame.type) {
                FrameType.DATA -> inbound.offer(frame.body)
                FrameType.FIN -> {
                    if (localEnded) throw NetworkFailure(NetworkError.INVALID)
                    localEnded = true
                    inbound.finish()
                }
                FrameType.WINDOW_UPDATE -> {
                    val count = frame.bytes.long
                    if (count !in 0..sent.get()) throw NetworkFailure(NetworkError.INVALID)
                    if (count > consumed.get()) {
                        consumed.set(count)
                        writable.trySend(Unit)
                    }
                }
                else -> throw NetworkFailure(NetworkError.INVALID)
            }
        }

        suspend fun run(host: String) {
            val tcp = try {
                withTimeout(7500) {
                    connector.connect(host) { candidate ->
                        socket = candidate
                        if (closed.get() || !isActive) {
                            candidate.close()
                            throw CancellationException("TCP connection retired")
                        }
                    }
                }
            } catch (_: TimeoutCancellationException) {
                throw NetworkFailure(NetworkError.TIMEOUT)
            }
            connected = true
            send(NetworkFrame(FrameType.CONNECTED, id, NetworkProtocol.buffer(4).putInt(WINDOW).array()))
            coroutineScope {
                val receiver = async { pumpFromInternet(tcp) }
                val sender = async { pumpToInternet(tcp) }
                try {
                    val draining = select {
                        sender.onAwait { receiver }
                        receiver.onAwait { sender }
                    }
                    // Allow a final response after a half-close, even when the remote ignores FIN.
                    if (withTimeoutOrNull(3000) { draining.await() } == null) {
                        draining.cancel()
                        closeSocket()
                    }
                } finally {
                    closeSocket()
                }
            }
        }

        private suspend fun pumpFromInternet(tcp: Socket) {
            val buffer = ByteArray(MAX_PAYLOAD)
            val input = tcp.getInputStream()
            while (true) {
                val room = (WINDOW - (sent.get() - consumed.get())).toInt()
                if (room <= 0) {
                    writable.receive()
                    continue
                }
                val count = input.read(buffer, 0, minOf(buffer.size, room))
                if (count < 0) break
                if (count == 0) continue
                sent.addAndGet(count.toLong())
                traffic(0, count)
                send(NetworkFrame(FrameType.DATA, id, buffer.copyOf(count)))
            }
            remoteEnded = true
            send(NetworkFrame(FrameType.FIN, id))
        }

        private suspend fun pumpToInternet(tcp: Socket) {
            val buffer = ByteArray(MAX_PAYLOAD)
            val output = tcp.getOutputStream()
            while (true) {
                val count = inbound.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
                traffic(count, 0)
                val progress = inbound.commit(count)
                if (progress != null) {
                    send(NetworkFrame(FrameType.WINDOW_UPDATE, id, NetworkProtocol.buffer(8).putLong(progress).array()))
                }
            }
            if (!remoteEnded) tcp.shutdownOutput()
        }

        fun stop() {
            job.cancel()
            closeSocket()
        }

        fun closeSocket() {
            closed.set(true)
            runCatching { socket?.close() }
        }
    }
}

/** Slot use is bounded in bytes even for one-byte TCP writes. A partial socket write retains credit. */
internal class ReceiveWindow {
    private val bytes = ByteArray(WINDOW)
    private var written = 0L
    private var received = 0L
    private var reported = 0L
    private var ended = false
    private val readable = Channel<Unit>(Channel.CONFLATED)

    @Synchronized
    fun offer(body: ByteArray) {
        if (ended || received - reported + body.size > WINDOW) throw NetworkFailure(NetworkError.INVALID)
        val tail = (received % WINDOW).toInt()
        val first = minOf(WINDOW - tail, body.size)
        body.copyInto(bytes, tail, 0, first)
        body.copyInto(bytes, 0, first)
        received += body.size
        readable.trySend(Unit)
    }

    @Synchronized
    fun finish() {
        ended = true
        readable.trySend(Unit)
    }

    suspend fun read(buffer: ByteArray): Int {
        while (true) {
            synchronized(this) {
                val head = (written % WINDOW).toInt()
                val count = minOf((received - written).toInt(), buffer.size, WINDOW - head)
                if (count > 0) {
                    bytes.copyInto(buffer, 0, head, head + count)
                    return count
                }
                if (ended) return -1
            }
            readable.receive()
        }
    }

    @Synchronized
    fun commit(count: Int): Long? {
        written += count
        if (written - reported < STEP) return null
        reported = written
        return written
    }
}
