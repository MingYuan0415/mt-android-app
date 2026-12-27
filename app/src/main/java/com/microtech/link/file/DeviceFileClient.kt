package com.microtech.link.file

import com.microtech.link.stream.StreamEndpoint
import com.microtech.link.stream.StreamPurpose
import com.microtech.link.stream.readFully
import java.io.EOFException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** A hidden, seekable download. Only publish() makes it visible to other apps. */
internal interface DownloadTarget {
    fun read(): InputStream
    fun write(): FileOutputStream
    fun publish(): String
}

/** A transaction owns one authenticated stream. The stream handles flow control independently. */
internal class DeviceFileClient(
    private val endpoint: StreamEndpoint,
    private val nowNanos: () -> Long = System::nanoTime,
) {
    private suspend fun <T> transaction(
        bindingId: UUID?,
        block: suspend (FileWire) -> T,
    ): T = endpoint.withStream(StreamPurpose.FILES) { stream ->
        if (bindingId != null) fileCheck(stream.bindingId == bindingId, FileFailure.BINDING_CHANGED)
        block(FileWire(stream))
    }

    suspend fun wallpaperInfo(bindingId: UUID? = null) =
        transaction(bindingId) { it.wallpaperInfo() }

    suspend fun prepareWallpaper(bindingId: UUID) =
        transaction(bindingId) { it.prepareWallpaper() }

    suspend fun applyWallpaper(task: FileTransfer, actualPath: String) =
        transaction(task.bindingId) { it.applyWallpaper(actualPath, task) }

    suspend fun resetWallpaper(bindingId: UUID) =
        transaction(bindingId) { it.resetWallpaper() }

    suspend fun list(
        path: String = "",
        bindingId: UUID? = null,
        cursor: FileCursor = FileCursor(),
    ): DeviceDirectory = transaction(bindingId) { wire ->
        wire.list(path, cursor)
        val page = wire.directory(path)
        if (cursor.hasMore) {
            fileCheck(cursor.generation == page.cursor.generation && cursor.revision == page.cursor.revision,
                FileFailure.STALE)
            fileCheck(cursor != page.cursor)
        }
        page
    }

    suspend fun stat(bindingId: UUID, path: String): DeviceFile = transaction(bindingId) { wire ->
        wire.stat(path)
        wire.entry().also { fileCheck(it.name == path.substringAfterLast('/')) }
    }

    suspend fun cancelUpload(task: FileTransfer): String? = transaction(task.bindingId) { wire ->
        wire.cancel(task)
        when (wire.initialResponse()) {
            FileOpcode.COMPLETE -> wire.uploadResult(task)
            FileOpcode.CANCEL -> {
                wire.cancelled()
                null
            }
            else -> throw FileTransferException(FileFailure.PROTOCOL)
        }
    }

    private fun FileWire.beginUpload(task: FileTransfer, resume: Boolean): FileReady? {
        transfer(task, resume)
        val response = initialResponse()
        if (response == FileOpcode.COMPLETE && resume) return null
        fileCheck(response == FileOpcode.READY)
        val ready = ready()
        checkUploadPath(task, ready.actualPath)
        fileCheck(ready.size == task.size && ready.digest == task.digest && ready.offset <= task.size,
            FileFailure.INTEGRITY)
        fileCheck(if (resume) ready.offset >= task.offset else ready.offset == 0L, FileFailure.INTEGRITY)
        return ready
    }

    /** After close the receiver syncs complete frames even between periodic checkpoints.
     * Reopen without DATA to obtain the durable offset or a receipt that raced with pause. */
    suspend fun confirmUploadPause(task: FileTransfer, save: (FileTransfer) -> Unit): String? =
        transaction(task.bindingId) { wire ->
            val ready = wire.beginUpload(task, resume = true) ?: return@transaction wire.uploadResult(task)
            save(task.copy(offset = ready.offset, prefix = ready.prefix))
            null
        }

    suspend fun upload(
        task: FileTransfer,
        resume: Boolean,
        openSource: () -> InputStream,
        save: (FileTransfer) -> Unit,
        progress: (Long) -> Unit,
    ): String = transaction(task.bindingId) { wire ->
        val digest = requireNotNull(task.digest)
        val ready = wire.beginUpload(task, resume) ?: return@transaction wire.uploadResult(task)
        val hash = sha256()
        var lastSignal = nowNanos()
        openSource().use { source ->
            verifyPrefix(source, ready.offset, ready.prefix, hash) {
                val now = nowNanos()
                if (now - lastSignal >= PREPARATION_INTERVAL_NANOS) {
                    wire.checkpoint(0)
                    lastSignal = now
                }
            }
            var position = ready.offset
            progress(position)
            while (position < task.size) {
                currentCoroutineContext().ensureActive()
                // Both CoCs share the phone's ACL queue. Leave airtime for the network
                // on each high-priority connection interval, even if it starts mid-upload.
                val sharing = endpoint.info.simultaneousFilesAndNetwork &&
                    endpoint.network?.snapshots?.value?.active == true
                if (sharing) delay(SHARED_INTERVAL_MS)
                val payload = if (sharing) SHARED_PAYLOAD else FileWire.SEND_PAYLOAD
                val count = minOf(payload, bytesToBoundary(position, task.size))
                source.readFileBytes(wire.bytes, count, FileWire.HEADER)
                hash.update(wire.bytes, FileWire.HEADER, count)
                wire.data(count)
                position += count
                if (position % CHECKPOINT_BYTES == 0L) {
                    wire.readCheckpoint(position)
                    save(task.copy(offset = position, prefix = hash.snapshot(position, openSource)))
                }
                progress(position)
            }
            fileCheck(source.read() == -1 && hash.digest().toHexString() == digest, FileFailure.INTEGRITY)
        }
        currentCoroutineContext().ensureActive()
        wire.finish(digest)
        fileCheck(wire.receive() == FileOpcode.COMPLETE)
        wire.uploadResult(task)
    }

    private fun FileWire.uploadResult(task: FileTransfer) =
        completedPath().also { checkUploadPath(task, it) }

    private fun checkUploadPath(task: FileTransfer, actual: String) {
        encodePath(actual)
        fileCheck(actual.substringBeforeLast('/', "") == task.path.substringBeforeLast('/', ""))
    }

    suspend fun download(
        task: FileTransfer,
        target: DownloadTarget,
        save: (FileTransfer) -> Unit,
        progress: (Long) -> Unit,
    ): String {
        val hash = sha256()
        if (task.offset > 0) {
            withContext(Dispatchers.IO) {
                target.read().use { verifyPrefix(it, task.offset, task.prefix, hash) }
            }
        }
        return transaction(task.bindingId) { wire ->
            wire.transfer(task, resume = task.digest != null)
            fileCheck(wire.initialResponse() == FileOpcode.READY)
            val ready = wire.ready()
            fileCheck(ready.size == task.size && ready.offset == task.offset &&
                ready.actualPath == task.path && (task.digest == null || task.digest == ready.digest) &&
                ready.prefix == task.prefix, FileFailure.INTEGRITY)
            var durable = task.copy(digest = ready.digest)
            save(durable)
            var position = task.offset
            progress(position)
            target.write().use { output ->
                output.channel.truncate(position).position(position)
                fun sync() {
                    output.fd.sync()
                    val checkpoint = durable.copy(offset = position, prefix = hash.snapshot(position, target::read))
                    save(checkpoint)
                    durable = checkpoint
                }
                try {
                    while (position < task.size) {
                        currentCoroutineContext().ensureActive()
                        val count = wire.readData(bytesToBoundary(position, task.size))
                        output.write(wire.bytes, FileWire.RECEIVE_OFFSET, count)
                        hash.update(wire.bytes, FileWire.RECEIVE_OFFSET, count)
                        position += count
                        if (position % CHECKPOINT_BYTES == 0L) {
                            sync()
                            wire.checkpoint(position)
                        }
                        progress(position)
                    }
                    wire.readFinish(ready.digest)
                } finally {
                    // A pause can happen between two periodic checkpoints.
                    if (durable.offset != position) sync()
                }
            }
            fileCheck(hash.digest().toHexString() == ready.digest, FileFailure.INTEGRITY)
            currentCoroutineContext().ensureActive()
            val name = target.publish()
            // The file is already public. A lost final reply must never create a second download.
            try {
                wire.complete(task.path)
            } catch (_: IOException) {
                // The sender retains no download staging.
            }
            name
        }
    }
}

private fun bytesToBoundary(position: Long, size: Long): Int =
    minOf(CHECKPOINT_BYTES - position % CHECKPOINT_BYTES, size - position).toInt()

private fun InputStream.readFileBytes(bytes: ByteArray, count: Int, start: Int = 0) {
    try {
        readFully(bytes, count, start)
    } catch (_: EOFException) {
        throw FileTransferException(FileFailure.INTEGRITY)
    }
}

private const val SHARED_INTERVAL_MS = 15L
private const val SHARED_PAYLOAD = FileWire.SDU_BYTES * 2 - FileWire.HEADER
private const val PREPARATION_INTERVAL_NANOS = 15_000_000_000L

private suspend fun verifyPrefix(
    input: InputStream,
    count: Long,
    expected: String,
    hash: MessageDigest,
    onRead: () -> Unit = {},
) {
    val prefix = sha256()
    val buffer = ByteArray(32 * 1024)
    var left = count
    while (left > 0) {
        currentCoroutineContext().ensureActive()
        val length = minOf(left, buffer.size.toLong()).toInt()
        input.readFileBytes(buffer, length)
        hash.update(buffer, 0, length)
        prefix.update(buffer, 0, length)
        left -= length
        onRead()
    }
    fileCheck(prefix.digest().toHexString() == expected, FileFailure.INTEGRITY)
}

private fun MessageDigest.snapshot(count: Long, open: () -> InputStream): String = try {
    (clone() as MessageDigest).digest().toHexString()
} catch (_: CloneNotSupportedException) {
    // Providers without hash cloning can recompute the prefix from the synced file.
    val digest = sha256()
    val buffer = ByteArray(32 * 1024)
    open().use { input ->
        var left = count
        while (left > 0) {
            val length = minOf(left, buffer.size.toLong()).toInt()
            input.readFileBytes(buffer, length)
            digest.update(buffer, 0, length)
            left -= length
        }
    }
    digest.digest().toHexString()
}
