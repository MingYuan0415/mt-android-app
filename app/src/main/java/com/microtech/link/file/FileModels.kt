package com.microtech.link.file

import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import java.util.UUID

data class WallpaperInfo(
    val bindingId: UUID,
    val width: Int,
    val height: Int,
    val active: Boolean,
    val sdReady: Boolean,
    val filename: String,
)

data class DeviceFile(
    val name: String,
    val directory: Boolean,
    val size: Long,
    val modifiedSeconds: Long,
)

data class FileCursor(
    val generation: Long = 0,
    val revision: Long = 0,
    val offset: Long = 0,
    val pass: Int = 0,
) {
    val hasMore get() = pass != 0
}

data class DeviceDirectory(
    val bindingId: UUID,
    val path: String,
    val cursor: FileCursor,
    val total: Long,
    val free: Long,
    val entries: List<DeviceFile>,
) {
    fun child(name: String): String {
        validateName(name)
        return if (path.isEmpty()) name else "$path/$name"
    }
}

enum class FileDirection { UPLOAD, DOWNLOAD }

internal const val CHECKPOINT_BYTES = 256 * 1024
internal const val MAX_DATA = 4096
internal val EMPTY_SHA256 = sha256().digest().toHexString()
internal fun sha256(): MessageDigest = MessageDigest.getInstance("SHA-256")

/** Immutable identity plus the receiver's last synced position. All sizes are in bytes. */
internal data class FileTransfer(
    val id: UUID,
    val bindingId: UUID,
    val direction: FileDirection,
    val path: String,
    val generation: Long,
    val revision: Long,
    val size: Long,
    val digest: String? = null,
    val offset: Long = 0,
    val prefix: String = EMPTY_SHA256,
)

internal data class FileReady(
    val size: Long,
    val offset: Long,
    val digest: String,
    val prefix: String,
    val actualPath: String,
)

internal enum class FileFailure(val description: String) {
    INVALID("文件名或路径不受支持"),
    UNAVAILABLE("SD 卡不可用，请检查是否已插入"),
    BUSY("文件或 SD 卡正在使用，请稍后重试"),
    STALE("文件或 SD 卡已变更，请刷新后重试"),
    NOT_FOUND("找不到文件或目录，请刷新后重试"),
    NO_SPACE("SD 卡空间不足"),
    IO("读写 SD 卡失败"),
    INTEGRITY("文件内容已变化或校验失败，请重新传输"),
    DENIED("设备未授权访问文件"),
    TOO_LARGE("文件大小或路径长度超出设备限制"),
    CANCELLED("传输已取消"),
    OUT_OF_MEMORY("设备可用内存不足，请稍后重试"),
    BINDING_CHANGED("设备绑定已变更，请重新选择文件"),
    PROTOCOL("设备返回的文件数据格式无效"),
}

internal class FileTransferException(val reason: FileFailure) : IOException(reason.description)

internal fun fileCheck(valid: Boolean, failure: FileFailure = FileFailure.PROTOCOL) {
    if (!valid) throw FileTransferException(failure)
}

internal fun validateName(name: String) {
    fileCheck(
        name.isNotEmpty() && !name.endsWith('.') && !name.endsWith(' ') &&
            name.none { it < ' ' || it == '\u007f' || it in "\"*/:<>?\\|" } &&
            name.encodeToByteArray().size <= 255,
        FileFailure.INVALID,
    )
}

internal fun encodePath(path: String, root: Boolean = false): ByteArray {
    fileCheck(!path.substringBefore('/').equals("MTXFER", ignoreCase = true), FileFailure.INVALID)
    if (!root || path.isNotEmpty()) path.split('/').forEach(::validateName)
    val encoded = try {
        path.encodeToByteArray(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        throw FileTransferException(FileFailure.INVALID)
    }
    fileCheck(encoded.size < 1024, FileFailure.INVALID)
    return encoded
}
