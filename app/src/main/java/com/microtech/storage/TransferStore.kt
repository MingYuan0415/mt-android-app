package com.microtech.storage

import com.microtech.link.file.DeviceDirectory
import com.microtech.link.file.DeviceFile
import com.microtech.link.file.DownloadTarget
import com.microtech.link.file.FileDirection
import com.microtech.link.file.FileTransfer
import com.microtech.link.file.WallpaperInfo
import java.io.File
import java.io.InputStream
import java.util.UUID
import org.json.JSONObject

/** The URI is private to the service. A null upload URI selects the app's staged copy. */
internal data class PendingTransfer(
    val task: FileTransfer,
    val uri: String?,
    val releaseGrant: Boolean = false,
    val cancelling: Boolean = false,
    val wallpaper: Boolean = false,
    val committedPath: String? = null,
) {
    fun encode(): String = JSONObject().apply {
        put("id", task.id.toString())
        put("binding", task.bindingId.toString())
        put("direction", task.direction.name)
        put("path", task.path)
        put("generation", task.generation)
        put("revision", task.revision)
        put("size", task.size)
        put("digest", task.digest)
        put("offset", task.offset)
        put("prefix", task.prefix)
        put("uri", uri)
        put("release", releaseGrant)
        put("cancelling", cancelling)
        put("wallpaper", wallpaper)
        put("committedPath", committedPath)
    }.toString()

    companion object {
        fun decode(text: String): PendingTransfer {
            val json = JSONObject(text)
            val task = FileTransfer(
                id = UUID.fromString(json.getString("id")),
                bindingId = UUID.fromString(json.getString("binding")),
                direction = FileDirection.valueOf(json.getString("direction")),
                path = json.getString("path"),
                generation = json.getLong("generation"),
                revision = json.getLong("revision"),
                size = json.getLong("size"),
                digest = if (json.has("digest")) json.getString("digest") else null,
                offset = json.getLong("offset"),
                prefix = json.getString("prefix"),
            )
            require(task.offset in 0..task.size && task.prefix.length == 64 &&
                (task.digest == null || task.digest.length == 64))
            return PendingTransfer(
                task,
                if (json.has("uri")) json.getString("uri") else null,
                json.getBoolean("release"),
                json.getBoolean("cancelling"),
                wallpaper = json.optBoolean("wallpaper"),
                committedPath = if (json.has("committedPath")) json.getString("committedPath") else null,
            )
        }
    }
}

internal interface TransferStore {
    suspend fun upload(directory: DeviceDirectory, uri: String): PendingTransfer
    fun wallpaper(directory: DeviceDirectory, jpeg: ByteArray): PendingTransfer
    fun wallpaperPreview(info: WallpaperInfo): File?
    fun retainWallpaperPreview(record: PendingTransfer): File?
    fun clearWallpaperPreview(binding: UUID)
    fun download(directory: DeviceDirectory, file: DeviceFile): PendingTransfer
    fun source(record: PendingTransfer): InputStream
    fun target(record: PendingTransfer): DownloadTarget
    fun save(record: PendingTransfer)
    fun load(binding: UUID): PendingTransfer?
    fun publishedName(record: PendingTransfer): String?
    fun remove(record: PendingTransfer)
}
