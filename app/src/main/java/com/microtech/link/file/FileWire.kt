package com.microtech.link.file

import com.microtech.link.stream.DeviceStream
import com.microtech.link.stream.readFully
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.util.UUID

internal enum class FileOpcode(val code: Int) {
    LIST(1), STAT(2), PUT(3), GET(4), READY(5), DATA(6), CHECKPOINT(7), FINISH(8),
    COMPLETE(9), CANCEL(10), ERROR(11),
    WALLPAPER_INFO(12), WALLPAPER_PREPARE(13), WALLPAPER_APPLY(14), WALLPAPER_RESET(15),
}

/** One reusable frame buffer per transaction. Neither headers nor payloads need SDU alignment. */
internal class FileWire(private val stream: DeviceStream) {
    val bytes = ByteArray(HEADER + MAX_DATA)
    private val frame = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

    private fun send(op: FileOpcode, length: Int) {
        frame.clear()
        frame.putShort((1 + length).toShort()).put(op.code.toByte())
        var start = 0
        while (start < HEADER + length) {
            val count = minOf(SDU_BYTES, HEADER + length - start)
            stream.output.write(bytes, start, count)
            start += count
        }
    }

    private inline fun message(op: FileOpcode, body: ByteBuffer.() -> Unit) {
        frame.clear().position(HEADER)
        frame.body()
        send(op, frame.position() - HEADER)
    }

    private fun ByteBuffer.putPath(path: String, root: Boolean = false) {
        val encoded = encodePath(path, root)
        putShort(encoded.size.toShort()).put(encoded)
    }

    private fun ByteBuffer.identity(id: UUID, path: String) {
        // UUIDs are opaque octets, only the numeric fields use little endian.
        put(id.toString().replace("-", "").hexToByteArray())
        putPath(path)
    }

    fun list(path: String, cursor: FileCursor) = message(FileOpcode.LIST) {
        putPath(path, root = true)
        putInt(cursor.generation.toInt()).putInt(cursor.revision.toInt())
        putLong(cursor.offset).put(cursor.pass.toByte())
    }

    fun stat(path: String) = message(FileOpcode.STAT) { putPath(path) }

    fun transfer(task: FileTransfer, resume: Boolean) {
        val upload = task.direction == FileDirection.UPLOAD
        message(if (upload) FileOpcode.PUT else FileOpcode.GET) {
            identity(task.id, task.path)
            putInt(task.generation.toInt()).putInt(task.revision.toInt())
            put(if (resume) 1 else 0)
            putLong(task.size).put(task.digest?.hexToByteArray() ?: ByteArray(32))
            putLong(task.offset).put(task.prefix.hexToByteArray())
        }
    }

    fun data(count: Int) = send(FileOpcode.DATA, count)
    fun checkpoint(offset: Long) = message(FileOpcode.CHECKPOINT) { putLong(offset) }
    fun finish(digest: String) = message(FileOpcode.FINISH) { put(digest.hexToByteArray()) }
    fun complete(path: String) = message(FileOpcode.COMPLETE) { putPath(path) }
    fun cancel(task: FileTransfer) = message(FileOpcode.CANCEL) { identity(task.id, task.path) }

    fun receive(): FileOpcode {
        stream.input.readFully(bytes, 2)
        frame.clear()
        val length = frame.short.toInt() and 0xffff
        fileCheck(length in 1..MAX_DATA + 1)
        stream.input.readFully(bytes, length)
        frame.position(0).limit(length)
        val op = FileOpcode.entries.getOrNull(u8() - 1) ?: throw FileTransferException(FileFailure.PROTOCOL)
        when (op) {
            FileOpcode.ERROR -> {
                fileCheck(length == 2)
                val code = u8()
                fileCheck(code in 1..12)
                throw FileTransferException(FileFailure.entries[code - 1])
            }
            FileOpcode.DATA -> fileCheck(length > 1)
            else -> Unit
        }
        return op
    }

    private inline fun <T> body(block: () -> T): T {
        try {
            val result = block()
            fileCheck(!frame.hasRemaining())
            return result
        } catch (_: BufferUnderflowException) {
            throw FileTransferException(FileFailure.PROTOCOL)
        } catch (_: CharacterCodingException) {
            throw FileTransferException(FileFailure.PROTOCOL)
        }
    }

    private fun u8() = frame.get().toInt() and 0xff
    private fun u32() = frame.int.toLong() and 0xffffffffL
    private fun size() = frame.long.also { fileCheck(it >= 0, FileFailure.TOO_LARGE) }
    private fun hash() = ByteArray(32).also { frame.get(it) }.toHexString()

    private fun path(allowEmpty: Boolean = false): String {
        val length = frame.short.toInt() and 0xffff
        if (allowEmpty && length == 0) return ""
        fileCheck(length in 1..minOf(frame.remaining(), 1023))
        val start = frame.position()
        frame.position(start + length)
        val path = bytes.decodeToString(start, start + length, throwOnInvalidSequence = true)
        path.split('/').forEach(::validateName)
        return path
    }

    private fun flag() = u8().also { fileCheck(it in 0..1) } == 1

    fun wallpaperInfo(): WallpaperInfo {
        send(FileOpcode.WALLPAPER_INFO, 0)
        fileCheck(receive() == FileOpcode.WALLPAPER_INFO)
        return body {
            val width = frame.short.toInt() and 0xffff
            val height = frame.short.toInt() and 0xffff
            fileCheck(width > 0 && height > 0 && width.toLong() * height <= 4 * 1024 * 1024)
            val active = flag()
            val sdReady = flag()
            val name = path(allowEmpty = true)
            if (name.isNotEmpty()) validateName(name)
            WallpaperInfo(stream.bindingId, width, height, active, sdReady, name)
        }
    }

    fun prepareWallpaper(): DeviceDirectory {
        send(FileOpcode.WALLPAPER_PREPARE, 0)
        fileCheck(receive() == FileOpcode.WALLPAPER_PREPARE)
        return body {
            DeviceDirectory(stream.bindingId, "DCIM", FileCursor(u32(), u32()), 0, 0, emptyList())
        }
    }

    fun applyWallpaper(path: String, task: FileTransfer) {
        fileCheck(path.substringBeforeLast('/', "") == "DCIM", FileFailure.INVALID)
        message(FileOpcode.WALLPAPER_APPLY) {
            putPath(path)
            putLong(task.size)
            put(requireNotNull(task.digest).hexToByteArray())
        }
        fileCheck(initialResponse() == FileOpcode.WALLPAPER_APPLY)
        body { Unit }
    }

    fun resetWallpaper() {
        send(FileOpcode.WALLPAPER_RESET, 0)
        fileCheck(receive() == FileOpcode.WALLPAPER_RESET)
        body { Unit }
    }

    fun directory(path: String): DeviceDirectory {
        fileCheck(receive() == FileOpcode.LIST)
        val (header, count) = body {
            val cursor = FileCursor(u32(), u32(), size(), u8())
            val total = size()
            val free = size()
            val count = u8()
            fileCheck(cursor.pass in 0..2 && count <= 16 && (total == 0L || free <= total))
            DeviceDirectory(stream.bindingId, path, cursor, total, free, emptyList()) to count
        }
        return header.copy(entries = List(count) { entry() })
    }

    fun entry(): DeviceFile {
        fileCheck(receive() == FileOpcode.STAT)
        return body {
            val kind = u8()
            fileCheck(kind in 0..1)
            val size = size()
            val modified = u32()
            val name = path()
            validateName(name)
            DeviceFile(name, kind == 1, size, modified)
        }
    }

    fun ready() = body { FileReady(size(), size(), hash(), hash(), path()) }
    fun completedPath() = body { path() }
    fun cancelled() = body { Unit }

    /** A long SD scan can report liveness before READY or an existing receipt. */
    fun initialResponse(): FileOpcode {
        var opcode = receive()
        while (opcode == FileOpcode.CHECKPOINT) {
            fileCheck(body { size() } == 0L)
            opcode = receive()
        }
        return opcode
    }

    fun readData(limit: Int): Int {
        fileCheck(receive() == FileOpcode.DATA && frame.remaining() <= limit)
        return frame.remaining()
    }

    fun readCheckpoint(offset: Long) {
        fileCheck(receive() == FileOpcode.CHECKPOINT)
        fileCheck(body { size() } == offset)
    }

    fun readFinish(digest: String) {
        fileCheck(receive() == FileOpcode.FINISH)
        fileCheck(body { hash() } == digest, FileFailure.INTEGRITY)
    }

    companion object {
        const val HEADER = 3
        // One SDU fits the negotiated S3 247-byte MPS including the two-byte SDU length.
        const val SDU_BYTES = 245
        const val SEND_PAYLOAD = SDU_BYTES * 16 - HEADER
        const val RECEIVE_OFFSET = 1
    }
}
