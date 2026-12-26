package com.microtech.link

import android.content.Context
import android.os.SystemClock
import com.microtech.link.file.DeviceFileClient
import com.microtech.link.file.DownloadTarget
import com.microtech.link.file.FileDirection
import com.microtech.link.file.FileTransfer
import com.microtech.link.file.sha256
import com.microtech.link.stream.StreamEndpoint
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Upload one synthetic file, then verify independent downloads throughout playback. */
internal class ConcurrentFileProbe(
    private val context: Context,
    private val endpoint: StreamEndpoint,
    private val record: (String) -> Unit,
) {
    private val files = DeviceFileClient(endpoint)
    private val binding = requireNotNull(endpoint.network).snapshots.value.binding

    suspend fun run(durationMs: Long, sizeMiB: Int = 10, onStarted: () -> Unit = {}) = withContext(Dispatchers.IO) {
        check(endpoint.info.simultaneousFilesAndNetwork)
        val started = SystemClock.elapsedRealtime()
        val bytes = ByteArray(sizeMiB * 1024 * 1024) { (it * 19 + (it ushr 7) + 77).toByte() }
        val hash = sha256().digest(bytes).toHexString()
        val first = files.list(bindingId = binding)
        val upload = FileTransfer(UUID.randomUUID(), binding, FileDirection.UPLOAD,
            first.child("MT-DLN-${UUID.randomUUID().toString().take(8)}.bin"),
            first.cursor.generation, first.cursor.revision, bytes.size.toLong(), hash)
        record("fixture=${upload.path} transfer=${upload.id} bytes=${bytes.size} digest=$hash")
        val path = files.upload(upload, false, { bytes.inputStream() }, { saved ->
            if (saved.offset % (1024 * 1024) == 0L) {
                record("upload=${saved.offset} ms=${SystemClock.elapsedRealtime() - started}")
            }
        }) { position ->
            if (position == 0L) onStarted()
        }
        check(path == upload.path)
        record("file=PUT bytes=${bytes.size} ms=${SystemClock.elapsedRealtime() - started} digest=$hash")
        val local = File.createTempFile("probe-", ".bin", context.cacheDir)
        try {
            val target = object : DownloadTarget {
                override fun read() = local.inputStream()
                override fun write() = local.outputStream()
                override fun publish() = local.name
            }
            var runs = 0
            do {
                val readStarted = SystemClock.elapsedRealtime()
                val directory = files.list(bindingId = binding)
                val download = FileTransfer(UUID.randomUUID(), binding, FileDirection.DOWNLOAD, path,
                    directory.cursor.generation, directory.cursor.revision, bytes.size.toLong())
                files.download(download, target, {}, {})
                val verified = target.read().use { sha256().digest(it.readBytes()).toHexString() }
                check(verified == hash)
                record("file=GET run=${++runs} bytes=${bytes.size} ms=${SystemClock.elapsedRealtime() - readStarted} digest=$verified")
            } while (SystemClock.elapsedRealtime() - started < durationMs &&
                endpoint.network?.snapshots?.value?.playback == true)
        } finally {
            local.delete()
        }
        Unit
    }
}
