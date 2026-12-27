package com.microtech.storage

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.webkit.MimeTypeMap
import androidx.core.net.toUri
import com.microtech.link.file.DeviceDirectory
import com.microtech.link.file.DeviceFile
import com.microtech.link.file.DownloadTarget
import com.microtech.link.file.FileDirection
import com.microtech.link.file.FileFailure
import com.microtech.link.file.FileTransfer
import com.microtech.link.file.WallpaperInfo
import com.microtech.link.file.encodePath
import com.microtech.link.file.fileCheck
import com.microtech.link.file.sha256
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class LocalFileException(message: String) : IOException(message)

/** All methods run on the file worker. Checkpoint writes are synchronous before the peer is acknowledged. */
internal class AndroidTransferStore(context: Context) : TransferStore {
    private val resolver = context.contentResolver
    private val journal = context.getSharedPreferences("device_link_files", Context.MODE_PRIVATE)
    private val privateFiles = context.noBackupFilesDir

    override fun load(binding: UUID): PendingTransfer? {
        val text = journal.getString(binding.toString(), null) ?: return null
        val record = PendingTransfer.decode(text)
        fileCheck(record.task.bindingId == binding, FileFailure.BINDING_CHANGED)
        // A process can stop during hashing, before a PUT has reached the device.
        if (record.task.direction == FileDirection.UPLOAD && record.task.digest == null) {
            remove(record)
            return null
        }
        return record
    }

    @SuppressLint("UseKtx") // CHECKPOINT requires the boolean result of commit().
    override fun save(record: PendingTransfer) {
        if (!journal.edit().putString(record.task.bindingId.toString(), record.encode()).commit()) {
            throw LocalFileException("无法保存传输进度，请检查手机存储空间")
        }
    }

    private fun staged(task: FileTransfer) = File(privateFiles, "upload-${task.id}.part")

    private fun open(uri: Uri) = resolver.openInputStream(uri) ?: throw LocalFileException("无法读取所选文件")

    override fun source(record: PendingTransfer): InputStream =
        record.uri?.let { open(it.toUri()) } ?: staged(record.task).inputStream()

    override suspend fun upload(directory: DeviceDirectory, uri: String): PendingTransfer {
        val document = uri.toUri()
        fileCheck(document.scheme == ContentResolver.SCHEME_CONTENT, FileFailure.INVALID)
        val name = resolver.query(document, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: throw LocalFileException("无法读取所选文件名")
        val path = directory.child(name)
        encodePath(path)
        val task = FileTransfer(UUID.randomUUID(), directory.bindingId, FileDirection.UPLOAD,
            path, directory.cursor.generation, directory.cursor.revision, 0)
        val existing = resolver.persistedUriPermissions.any { it.uri == document && it.isReadPermission }
        val persisted = existing || try {
            resolver.takePersistableUriPermission(document, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            true
        } catch (_: SecurityException) {
            false
        }
        var record = PendingTransfer(task, uri, releaseGrant = persisted && !existing)
        try {
            if (!persisted || !seekable(document)) {
                if (record.releaseGrant) release(document)
                record = PendingTransfer(task, null)
            }
            save(record)
            val hash = sha256()
            val buffer = ByteArray(64 * 1024)
            var size = 0L
            open(document).use { input ->
                val staging = if (record.uri == null) staged(task).outputStream() else null
                staging.use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        hash.update(buffer, 0, count)
                        output?.write(buffer, 0, count)
                        size += count
                    }
                    output?.fd?.sync()
                }
            }
            record = record.copy(task = task.copy(size = size, digest = hash.digest().toHexString()))
            save(record)
            return record
        } catch (failure: Throwable) {
            remove(record)
            throw failure
        }
    }

    override fun wallpaper(directory: DeviceDirectory, jpeg: ByteArray): PendingTransfer {
        val name = "MT_WP_${LocalDateTime.now().format(wallpaperTimestamp)}.jpg"
        val task = FileTransfer(UUID.randomUUID(), directory.bindingId, FileDirection.UPLOAD,
            directory.child(name), directory.cursor.generation, directory.cursor.revision, jpeg.size.toLong())
        val record = PendingTransfer(task, uri = null, wallpaper = true)
        // The staged JPEG is the upload identity, even after picker access expires.
        save(record)
        try {
            staged(task).outputStream().use { output ->
                output.write(jpeg)
                output.fd.sync()
            }
            return record.copy(task = task.copy(digest = sha256().digest(jpeg).toHexString())).also(::save)
        } catch (failure: Throwable) {
            remove(record)
            throw failure
        }
    }

    private fun previewDirectory(binding: UUID) = File(privateFiles, "wallpaper-$binding")

    override fun wallpaperPreview(info: WallpaperInfo): File? {
        if (info.filename.isEmpty()) return null
        return File(previewDirectory(info.bindingId), info.filename).takeIf { it.isFile }
    }

    override fun retainWallpaperPreview(record: PendingTransfer): File? {
        val directory = previewDirectory(record.task.bindingId)
        val filename = requireNotNull(record.committedPath).substringAfterLast('/')
        val preview = File(directory, filename)
        val upload = staged(record.task)
        // A retry after process death may already have moved the staged JPEG.
        if (upload.exists()) {
            directory.mkdir()
            if (!upload.renameTo(preview)) return null
        } else if (!preview.isFile) return null
        directory.listFiles()?.forEach { if (it != preview) it.delete() }
        return preview
    }

    override fun clearWallpaperPreview(binding: UUID) {
        previewDirectory(binding).deleteRecursively()
    }

    private fun seekable(uri: Uri): Boolean = try {
        resolver.openFileDescriptor(uri, "r")?.use {
            Os.lseek(it.fileDescriptor, 0L, OsConstants.SEEK_CUR) >= 0
        } == true
    } catch (_: ErrnoException) {
        false
    } catch (_: IOException) {
        false
    }

    override fun download(directory: DeviceDirectory, file: DeviceFile): PendingTransfer {
        val path = directory.child(file.name)
        encodePath(path)
        val task = FileTransfer(UUID.randomUUID(), directory.bindingId, FileDirection.DOWNLOAD,
            path, directory.cursor.generation, directory.cursor.revision, file.size)
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.name.substringAfterLast('.', "").lowercase())
        val values = ContentValues().apply {
            put(MediaColumns.DISPLAY_NAME, file.name)
            put(MediaColumns.MIME_TYPE, mime ?: "application/octet-stream")
            put(MediaColumns.RELATIVE_PATH, DOWNLOAD_DIRECTORY)
            put(MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: throw LocalFileException("无法在手机下载目录创建文件")
        val record = PendingTransfer(task, uri.toString())
        try {
            save(record)
            return record
        } catch (failure: Throwable) {
            resolver.delete(uri, null, null)
            throw failure
        }
    }

    override fun target(record: PendingTransfer): DownloadTarget = object : DownloadTarget {
        private val uri = requireNotNull(record.uri).toUri()

        override fun read() = open(uri)

        override fun write(): FileOutputStream {
            val fd = resolver.openFileDescriptor(uri, "rw") ?: throw LocalFileException("无法打开临时下载文件")
            return ParcelFileDescriptor.AutoCloseOutputStream(fd)
        }

        override fun publish(): String {
            val values = ContentValues().apply { put(MediaColumns.IS_PENDING, 0) }
            if (resolver.update(uri, values, null, null) != 1) throw LocalFileException("无法保存下载文件")
            return publishedName(record) ?: throw LocalFileException("未找到已下载的文件")
        }
    }

    override fun publishedName(record: PendingTransfer): String? {
        if (record.task.direction != FileDirection.DOWNLOAD) return null
        val uri = requireNotNull(record.uri).toUri()
        val args = Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE) }
        val columns = arrayOf(MediaColumns.DISPLAY_NAME, MediaColumns.IS_PENDING)
        return resolver.query(uri, columns, args, null)?.use {
            if (it.moveToFirst() && it.getInt(1) == 0) it.getString(0) else null
        }
    }

    private fun release(uri: Uri) {
        try {
            resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            // A document provider may have already revoked the grant.
        }
    }

    @SuppressLint("UseKtx") // Report a failed durable journal removal to the caller.
    override fun remove(record: PendingTransfer) {
        val task = record.task
        if (task.direction == FileDirection.DOWNLOAD) {
            if (publishedName(record) == null) {
                val uri = requireNotNull(record.uri).toUri()
                resolver.delete(uri, "${MediaColumns.IS_PENDING} = 1", null)
            }
        } else if (record.uri == null) {
            val local = staged(task)
            if (local.exists() && !local.delete()) throw LocalFileException("无法移除临时文件")
        } else if (record.releaseGrant) {
            release(record.uri.toUri())
        }
        if (!journal.edit().remove(task.bindingId.toString()).commit()) throw LocalFileException("无法清除传输记录")
    }

    companion object {
        private val wallpaperTimestamp = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS", Locale.ROOT)
        val DOWNLOAD_DIRECTORY = "${Environment.DIRECTORY_DOWNLOADS}/MicroTech/"
    }
}
