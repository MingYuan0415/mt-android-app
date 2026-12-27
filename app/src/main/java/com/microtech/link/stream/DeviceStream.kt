package com.microtech.link.stream

import com.microtech.link.network.NetworkControl
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/** Valid for the authenticated connection on which the endpoint was discovered. */
interface StreamEndpoint {
    val info: StreamInfo
    val network: NetworkControl? get() = null

    /** Opens a channel for [purpose], runs [use] on an I/O dispatcher and always closes it. */
    suspend fun <T> withStream(purpose: StreamPurpose, use: suspend (DeviceStream) -> T): T
}

interface DeviceStream : Closeable {
    val input: InputStream
    val output: OutputStream
    val bindingId: UUID
}

enum class StreamPurpose(val code: Int, val capability: Int) {
    FILES(1, 1),
    DIAGNOSTICS(2, 2),
    NETWORK(4, 4),
}

data class StreamInfo(val psm: Int, val capabilities: Int) {
    fun supports(purpose: StreamPurpose) = capabilities and purpose.capability != 0
    val supportsWallpaper: Boolean get() = supports(StreamPurpose.FILES) && capabilities and 16 != 0
    val simultaneousFilesAndNetwork: Boolean get() = capabilities and 8 != 0

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("8f2a8c20-65f6-4f44-9c04-9c4c2f7b6a31")
        val INFO_UUID: UUID = UUID.fromString("8f2a8c21-65f6-4f44-9c04-9c4c2f7b6a31")
        val CONSUMED_UUID: UUID = UUID.fromString("8f2a8c22-65f6-4f44-9c04-9c4c2f7b6a31")
        const val VERSION = 1
        internal const val CONSUMED_STEP = 64 * 1024

        fun parse(value: ByteArray): StreamInfo? {
            if (value.size != 5 || value[0].toInt() != VERSION) return null
            val psm = value.le16(1)
            if (psm !in 0x80..0xff) return null
            return StreamInfo(psm, value.le16(3))
        }
    }
}

internal fun ByteArray.le16(offset: Int): Int =
    (this[offset].toInt() and 0xff) or ((this[offset + 1].toInt() and 0xff) shl 8)

/** L2CAP SDUs and Android read boundaries are independent of message boundaries. */
internal fun InputStream.readFully(target: ByteArray, length: Int = target.size, start: Int = 0) {
    var offset = start
    while (offset < start + length) {
        val count = read(target, offset, start + length - offset)
        if (count <= 0) throw EOFException("数据通道已关闭")
        offset += count
    }
}

internal class StreamRefused(val status: Int, cause: Throwable? = null) : IOException(
    when (status) {
        1 -> "设备不支持此功能"
        2 -> "设备数据通道忙，请稍后重试"
        3 -> "请检查设备配对状态"
        else -> "数据通道响应无效"
    },
    cause,
)
