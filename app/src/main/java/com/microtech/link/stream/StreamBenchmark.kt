package com.microtech.link.stream

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal enum class Probe(val mode: Int, val label: String) {
    ECHO(1, "回环"),
    UPLOAD(2, "上传"),
    DOWNLOAD(3, "下载"),
    DUPLEX(4, "全双工"),
}

internal data class StreamMeasurement(
    val probe: Probe,
    val sent: Long,
    val received: Long,
    val elapsedMs: Long,
    val freeInternal: Long,
    val minimumInternal: Long,
) {
    fun summary(): String {
        val speed = maxOf(sent, received) * 1000.0 / elapsedMs.coerceAtLeast(1) / 1024
        return String.format(Locale.ROOT, "%s ↑%d B ↓%d B · %d ms · %.1f KiB/s%s · SHA-256 一致",
            probe.label, sent, received, elapsedMs, speed, if (probe == Probe.DUPLEX) " / 方向" else "")
    }
}

internal const val BENCHMARK_BYTES = 10 * 1024 * 1024

/** The diagnostic service exists only on explicitly configured test firmware. */
internal suspend fun StreamEndpoint.measure(
    probe: Probe,
    length: Int = BENCHMARK_BYTES,
    chunkSize: Int = 245,
    pauseReaderMs: Long = 0,
    progress: (String) -> Unit = {},
): StreamMeasurement = withStream(StreamPurpose.DIAGNOSTICS) { channel ->
    require(length in 0..BENCHMARK_BYTES && chunkSize in 1..65535)
    val command = ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN)
        .put(probe.mode.toByte()).putInt(length).array()
    val tx = AtomicLong()
    val rx = AtomicLong()
    val hash = MessageDigest.getInstance("SHA-256")
    val receivedHash = MessageDigest.getInstance("SHA-256")
    val expectedHash = MessageDigest.getInstance("SHA-256")
    val started = System.nanoTime()
    fun elapsed() = (System.nanoTime() - started) / 1_000_000
    channel.output.write(command)
    coroutineScope {
        val ticker = launch {
            while (true) {
                delay(1000)
                val sent = tx.get()
                val received = rx.get()
                val ms = elapsed().coerceAtLeast(1)
                val speed = maxOf(sent, received) * 1000.0 / ms / 1024
                progress(String.format(Locale.ROOT, "%s ↑%d B ↓%d B · %d ms · %.1f KiB/s",
                    probe.label, sent, received, ms, speed))
            }
        }
        try {
            val sender = async(Dispatchers.IO) {
                if (probe == Probe.DOWNLOAD) return@async
                val buffer = ByteArray(chunkSize)
                var offset = 0
                while (offset < length) {
                    val count = minOf(buffer.size, length - offset)
                    for (i in 0 until count) buffer[i] = pattern(offset + i, 0x53)
                    channel.output.write(buffer, 0, count)
                    hash.update(buffer, 0, count)
                    offset += count
                    tx.set(offset.toLong())
                }
            }
            if (probe != Probe.UPLOAD) {
                delay(pauseReaderMs)
                val seed = if (probe == Probe.ECHO) 0x53 else 0xa5
                val buffer = ByteArray(4096)
                val expected = ByteArray(buffer.size)
                var offset = 0
                while (offset < length) {
                    val count = minOf(buffer.size, length - offset)
                    channel.input.readFully(buffer, count)
                    for (i in 0 until count) {
                        expected[i] = pattern(offset + i, seed)
                        if (buffer[i] != expected[i]) throw IOException("数据校验失败，偏移 ${offset + i}")
                    }
                    receivedHash.update(buffer, 0, count)
                    expectedHash.update(expected, 0, count)
                    offset += count
                    rx.set(offset.toLong())
                }
            }
            sender.await()
        } catch (error: Throwable) {
            channel.close()
            throw error
        } finally {
            ticker.cancel()
        }
    }
    val bytes = ByteArray(41)
    channel.input.readFully(bytes)
    val duration = elapsed()
    val trailer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val status = trailer.get().toInt()
    val digest = ByteArray(32)
    trailer.get(digest)
    if (!receivedHash.digest().contentEquals(expectedHash.digest())) throw IOException("手机接收摘要不一致")
    if (status != 0 || !digest.contentEquals(hash.digest())) throw IOException("设备接收摘要不一致，状态 $status")
    StreamMeasurement(probe, tx.get(), rx.get(), duration, trailer.int.toLong() and 0xffffffffL,
        trailer.int.toLong() and 0xffffffffL)
}

private fun pattern(i: Int, seed: Int): Byte = (i * 31 + (i ushr 8) + seed).toByte()
