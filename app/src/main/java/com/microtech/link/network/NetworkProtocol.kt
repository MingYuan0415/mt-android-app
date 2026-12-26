package com.microtech.link.network

import com.microtech.link.stream.readFully
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlinx.coroutines.flow.StateFlow

/** The latest authenticated device snapshot, scoped to one BLE connection. */
data class NetworkSnapshot(
    val binding: UUID,
    val generation: Int,
    val request: Int,
    val route: NetworkRoute,
    val active: Boolean,
    val playback: Boolean,
)

enum class NetworkRoute { OFFLINE, WIFI, PHONE }

interface NetworkControl {
    val snapshots: StateFlow<NetworkSnapshot>
    suspend fun write(value: ByteArray)
}

internal object NetworkProtocol {
    val uuid: UUID = UUID.fromString("8f2a8c23-65f6-4f44-9c04-9c4c2f7b6a31")
    const val MAX_PAYLOAD = 4096
    const val WINDOW = 16384
    const val STEP = 4096
    const val HEADER = 6

    fun snapshot(data: ByteArray): NetworkSnapshot? {
        if (data.size != 27 || data[0].toInt() != 1) return null
        val bytes = ByteBuffer.wrap(data, 1, 26)
        val binding = UUID(bytes.long, bytes.long)
        bytes.order(ByteOrder.LITTLE_ENDIAN)
        val generation = bytes.int
        val request = bytes.int
        val route = NetworkRoute.entries.getOrNull(bytes.get().toInt()) ?: return null
        val flags = bytes.get().toInt()
        if (generation == 0 || flags !in 0..3) return null
        return NetworkSnapshot(binding, generation, request, route, flags and 1 != 0, flags and 2 != 0)
    }

    private fun control(opcode: Int, state: NetworkSnapshot, size: Int): ByteBuffer =
        buffer(5 + size).put(opcode.toByte()).putInt(state.generation)

    fun state(state: NetworkSnapshot, available: Boolean, metered: Boolean): ByteArray {
        val flags = when {
            !available -> 0
            metered -> 3
            else -> 1
        }
        return control(1, state, 17).order(ByteOrder.BIG_ENDIAN)
            .putLong(state.binding.mostSignificantBits).putLong(state.binding.leastSignificantBits)
            .put(flags.toByte()).array()
    }

    fun reject(state: NetworkSnapshot, error: NetworkError): ByteArray =
        control(2, state, 5).putInt(state.request).put(error.code.toByte()).array()

    fun time(state: NetworkSnapshot, utcMs: Long): ByteArray = control(3, state, 8).putLong(utcMs).array()

    fun diagnostic(state: NetworkSnapshot, id: Int, param: Int): ByteArray =
        control(126, state, 5).put(id.toByte()).putInt(param).array()

    fun buffer(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
}

internal enum class NetworkError(val code: Int) {
    INVALID(1), DENIED(2), OFFLINE(3), DNS(4), CONNECT(5), TIMEOUT(6), BUSY(7), IO(8), RESOURCES(9)
}

internal enum class FrameType(val code: Int) {
    CONNECT(1), CONNECTED(2), DATA(3), WINDOW_UPDATE(4), FIN(5), RESET(6), ERROR(7)
}

internal class NetworkFailure(val reason: NetworkError) : IOException(reason.name)

internal class NetworkFrame(val type: FrameType, val id: Int, val body: ByteArray = byteArrayOf()) {
    val bytes: ByteBuffer get() = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)

    fun write(output: OutputStream) {
        val encoded = NetworkProtocol.buffer(NetworkProtocol.HEADER + body.size)
            .put(type.code.toByte()).put(0).putShort(id.toShort()).putShort(body.size.toShort()).put(body).array()
        // One CoC SDU fits one full 251-byte link-layer payload on the S3.
        var offset = 0
        while (offset < encoded.size) {
            val size = minOf(245, encoded.size - offset)
            output.write(encoded, offset, size)
            offset += size
        }
    }

    companion object {
        fun read(input: InputStream): NetworkFrame {
            val header = NetworkProtocol.buffer(NetworkProtocol.HEADER)
            input.readFully(header.array(), header.capacity())
            val type = FrameType.entries.getOrNull(header.get().toInt() - 1) ?: invalid()
            val flags = header.get().toInt()
            val id = header.short.toInt() and 0xffff
            val size = header.short.toInt() and 0xffff
            if (flags != 0 || id == 0 || size > NetworkProtocol.MAX_PAYLOAD) invalid()
            val body = ByteArray(size)
            input.readFully(body, size)
            val frame = NetworkFrame(type, id, body)
            val valid = when (type) {
                FrameType.CONNECT -> size in 7..259 && frame.bytes.int == NetworkProtocol.WINDOW
                FrameType.CONNECTED -> size == 4 && frame.bytes.int == NetworkProtocol.WINDOW
                FrameType.DATA -> size > 0
                FrameType.WINDOW_UPDATE -> size == 8
                FrameType.FIN, FrameType.RESET -> size == 0
                FrameType.ERROR -> size == 1 && body[0].toInt() in 1..9
            }
            if (!valid) invalid()
            return frame
        }

        private fun invalid(): Nothing = throw NetworkFailure(NetworkError.INVALID)
    }
}
