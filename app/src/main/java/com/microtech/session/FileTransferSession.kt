package com.microtech.session

import com.microtech.link.file.DeviceDirectory
import com.microtech.link.file.DeviceFile
import com.microtech.link.file.DeviceFileClient
import com.microtech.link.file.FileCursor
import com.microtech.link.file.FileDirection
import com.microtech.link.file.FileFailure
import com.microtech.link.file.FileTransfer
import com.microtech.link.file.FileTransferException
import com.microtech.link.file.WallpaperInfo
import com.microtech.link.file.fileCheck
import com.microtech.link.stream.StreamEndpoint
import com.microtech.link.stream.StreamPurpose
import com.microtech.link.stream.StreamRefused
import com.microtech.storage.LocalFileException
import com.microtech.storage.PendingTransfer
import com.microtech.storage.TransferStore
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class TransferPhase { PREPARING, RUNNING, VERIFYING, APPLYING, PAUSING, PAUSED, CANCELLING, CANCEL_PENDING }

data class TransferStatus(
    val direction: FileDirection,
    val name: String,
    val phase: TransferPhase,
    val size: Long = 0,
    val position: Long = 0,
    val bytesPerSecond: Long = 0,
    val wallpaper: Boolean = false,
    val applyOnly: Boolean = false,
)

data class FileSessionState(
    val connected: Boolean = false,
    val directory: DeviceDirectory? = null,
    val wallpaper: WallpaperInfo? = null,
    val wallpaperPreview: File? = null,
    val loading: Boolean = false,
    val transfer: TransferStatus? = null,
    val notice: String? = null,
    val error: String? = null,
) {
    internal val bindingId get() = directory?.bindingId ?: wallpaper?.bindingId
    val busy get() = loading || transfer?.let {
        it.phase != TransferPhase.PAUSED && it.phase != TransferPhase.CANCEL_PENDING
    } == true
}

interface FileActions {
    val state: StateFlow<FileSessionState>
    fun readWallpaper()
    fun setWallpaper(info: WallpaperInfo, jpeg: ByteArray)
    fun resetWallpaper(binding: UUID)
    fun list(path: String, append: Boolean = false)
    fun upload(binding: UUID, path: String, uri: String)
    fun download(entry: DeviceFile)
    fun pause()
    fun resume()
    fun cancel()
}

/** Main-thread actions own the active job. A new service waits for the old worker's final fsync. */
internal class FileTransferSession(
    private val scope: CoroutineScope,
    private val store: TransferStore,
    private val fileLock: Mutex,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val beforeFile: suspend (StreamEndpoint) -> Unit = {},
) : FileActions {
    private val mutable = MutableStateFlow(FileSessionState())
    override val state = mutable.asStateFlow()
    private var endpoint: StreamEndpoint? = null
    private var currentWork: Work? = null
    @Volatile private var generation = 0L

    fun attach(current: StreamEndpoint?) {
        val available = current?.takeIf { it.info.supports(StreamPurpose.FILES) }
        if (endpoint === available) return
        ++generation
        currentWork?.job?.cancel()
        currentWork = null
        endpoint = available
        mutable.value = FileSessionState(connected = available != null)
    }

    override fun readWallpaper() {
        val snapshot = state.value
        if (snapshot.busy || endpoint?.info?.supportsWallpaper != true) return
        run(snapshot.copy(loading = true, error = null, notice = null)) {
            val info = client.wallpaperInfo(snapshot.bindingId)
            val preview = store.wallpaperPreview(info)
            showPage(info.bindingId) { copy(wallpaper = info, wallpaperPreview = preview) }
        }
    }

    override fun setWallpaper(info: WallpaperInfo, jpeg: ByteArray) {
        val snapshot = state.value
        if (snapshot.busy || snapshot.transfer != null) return
        if (info != snapshot.wallpaper || !info.sdReady) {
            mutable.value = snapshot.copy(error = "设备或存储状态已变化，请刷新后重试")
            return
        }
        // Creating DCIM or publishing a new image invalidates any cached directory cursor.
        run(snapshot.copy(directory = null).start(FileDirection.UPLOAD, "", wallpaper = true)) {
            fileCheck(store.load(info.bindingId) == null, FileFailure.BUSY)
            val directory = client.prepareWallpaper(info.bindingId)
            transfer(store.wallpaper(directory, jpeg), resume = false)
        }
    }

    override fun resetWallpaper(binding: UUID) {
        val snapshot = state.value
        val info = snapshot.wallpaper ?: return
        if (snapshot.busy || snapshot.transfer != null || info.bindingId != binding) return
        run(snapshot.copy(loading = true, notice = null, error = null)) {
            client.resetWallpaper(binding)
            store.clearWallpaperPreview(binding)
            show {
                copy(loading = false, wallpaper = info.copy(active = true, filename = ""), wallpaperPreview = null,
                    notice = "已切换到照片时钟，使用默认壁纸")
            }
        }
    }

    override fun list(path: String, append: Boolean) {
        val snapshot = state.value
        if (snapshot.busy) return
        val previous = snapshot.directory
        if (append && (previous?.path != path || !previous.cursor.hasMore)) return
        run(snapshot.copy(loading = true, error = null, notice = null)) {
            val cursor = if (append) requireNotNull(previous).cursor else FileCursor()
            val directory = try {
                val page = client.list(path, snapshot.bindingId, cursor)
                if (append) page.copy(entries = requireNotNull(previous).entries + page.entries) else page
            } catch (error: FileTransferException) {
                // A remount can remove the entire parent chain, including the target of Back.
                if (path.isEmpty() || error.reason != FileFailure.NOT_FOUND) throw error
                client.list("", snapshot.bindingId)
            }
            showPage(directory.bindingId) {
                copy(directory = directory, notice = if (directory.path != path) "原目录已不存在，已返回 SD 卡根目录" else null)
            }
        }
    }

    override fun upload(binding: UUID, path: String, uri: String) {
        val snapshot = state.value
        val directory = snapshot.directory ?: return
        if (snapshot.busy || snapshot.transfer != null) return
        if (directory.bindingId != binding || directory.path != path) {
            mutable.value = snapshot.copy(error = "上传目录或设备绑定已变更，请重新选择文件")
            return
        }
        run(snapshot.start(FileDirection.UPLOAD, "")) {
            transfer(store.upload(directory, uri), resume = false)
        }
    }

    override fun download(entry: DeviceFile) {
        val snapshot = state.value
        val directory = snapshot.directory ?: return
        if (snapshot.busy || snapshot.transfer != null || entry.directory || entry !in directory.entries) return
        run(snapshot.start(FileDirection.DOWNLOAD, entry.name)) {
            transfer(store.download(directory, entry), resume = false)
        }
    }

    override fun resume() {
        val snapshot = state.value
        val binding = snapshot.bindingId ?: return
        val status = snapshot.transfer ?: return
        if (snapshot.busy || status.phase != TransferPhase.PAUSED) return
        run(snapshot.start(status.direction, status.name, status.wallpaper)) {
            val record = store.load(binding) ?: throw IOException("找不到已保存的传输记录")
            transfer(record, resume = true)
        }
    }

    override fun pause() = stop(cancel = false)
    override fun cancel() = stop(cancel = true)

    private fun stop(cancel: Boolean) {
        val snapshot = state.value
        val binding = snapshot.bindingId ?: return
        val status = snapshot.transfer ?: return
        if (snapshot.loading || status.phase in setOf(TransferPhase.PAUSING, TransferPhase.CANCELLING)) return
        if (status.phase == TransferPhase.APPLYING) return
        if (!cancel && status.phase != TransferPhase.RUNNING) return
        val phase = if (cancel) TransferPhase.CANCELLING else TransferPhase.PAUSING
        val stopping = currentWork
        run(snapshot.copy(transfer = status.copy(phase = phase), error = null)) {
            val record = store.load(binding)
            if (record == null) {
                // A commit can finish removing its journal while this action waits on fileLock.
                reportResult(binding, status.direction, stopping?.committedName)
                return@run
            }
            if (record.committedPath != null) {
                if (cancel) discardWallpaper(record, record.committedPath)
                else show { copy(transfer = record.paused()) }
                return@run
            }
            val published = store.publishedName(record)
            if (published != null) {
                finish(record, published)
            } else if (!cancel) {
                var checkpoint = record
                if (record.task.direction == FileDirection.UPLOAD) {
                    val committed = client.confirmUploadPause(record.task) {
                        checkpoint = record.copy(task = it)
                        store.save(checkpoint)
                    }
                    if (committed != null) {
                        if (record.wallpaper) {
                            val pending = record.copy(committedPath = committed)
                            store.save(pending)
                            show { copy(transfer = pending.paused()) }
                        } else finish(record, committed)
                        return@run
                    }
                }
                show { copy(transfer = checkpoint.paused()) }
            } else {
                val result = if (record.task.direction == FileDirection.UPLOAD) {
                    store.save(record.copy(cancelling = true))
                    client.cancelUpload(record.task)
                } else null
                if (record.wallpaper) discardWallpaper(record, result) else finish(record, result)
            }
        }
    }

    private fun FileSessionState.start(direction: FileDirection, name: String, wallpaper: Boolean = false) =
        copy(transfer = TransferStatus(direction, name, TransferPhase.PREPARING, wallpaper = wallpaper),
            notice = null, error = null)

    private fun PendingTransfer.paused() = TransferStatus(
        task.direction, (committedPath ?: task.path).substringAfterLast('/'),
        if (cancelling) TransferPhase.CANCEL_PENDING else TransferPhase.PAUSED, task.size,
        if (committedPath == null) task.offset else task.size,
        wallpaper = wallpaper, applyOnly = committedPath != null,
    )

    private fun run(initial: FileSessionState, action: suspend Work.() -> Unit) {
        val selected = endpoint ?: return
        val work = Work(++generation, DeviceFileClient(selected))
        currentWork?.job?.cancel()
        currentWork = work
        mutable.value = initial
        work.job = scope.launch(dispatcher) {
            fileLock.withLock {
                try {
                    currentCoroutineContext().ensureActive()
                    beforeFile(selected)
                    work.action()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    work.failure(error)
                }
            }
        }
    }

    private inner class Work(val id: Long, val client: DeviceFileClient) {
        var job: Job? = null
        var committedName: String? = null
            private set

        fun show(change: FileSessionState.() -> FileSessionState) {
            mutable.update { if (id == generation) it.change() else it }
        }

        fun showPage(binding: UUID, update: FileSessionState.() -> FileSessionState) {
            val saved = store.load(binding)
            val published = saved?.let(store::publishedName)
            if (saved != null && published != null) store.remove(saved)
            show {
                val page = update()
                page.copy(loading = false, transfer = if (published == null) saved?.paused() else null,
                    notice = published?.let(::downloaded) ?: page.notice)
            }
        }

        fun failure(error: Exception) {
            if (id != generation) return
            val binding = state.value.bindingId
            val saved = if (binding != null) runCatching { store.load(binding) }.getOrNull() else null
            val message = if (saved?.committedPath != null && error is FileTransferException) {
                when (error.reason) {
                    FileFailure.BUSY -> "设备正忙，请退出设备上的风格选择页后重试"
                    FileFailure.INVALID -> "设备无法使用这张图片，请取消后重新选择"
                    FileFailure.NOT_FOUND, FileFailure.STALE, FileFailure.INTEGRITY ->
                        "已上传的图片缺失或内容已变更，请取消后重新传输"
                    else -> describeFileFailure(error)
                }
            } else describeFileFailure(error)
            show { copy(loading = false, transfer = saved?.paused(), error = message) }
        }

        suspend fun transfer(record: PendingTransfer, resume: Boolean) {
            if (record.committedPath != null) {
                applyWallpaper(record)
                return
            }
            val task = record.task
            val base = record.paused().copy(phase = TransferPhase.RUNNING)
            var tick = 0L
            var previous = 0L
            fun report(position: Long) {
                val now = System.nanoTime() / 1_000_000L
                val elapsed = now - tick
                if (elapsed < 250 && tick != 0L && position != task.size) return
                val speed = if (tick == 0L) 0 else (position - previous) * 1000 / elapsed.coerceAtLeast(1)
                tick = now
                previous = position
                val phase = if (position == task.size) TransferPhase.VERIFYING else TransferPhase.RUNNING
                show { copy(transfer = base.copy(position = position, bytesPerSecond = speed, phase = phase)) }
            }
            fun save(updated: FileTransfer) = store.save(record.copy(task = updated))
            val result = when (task.direction) {
                FileDirection.UPLOAD -> client.upload(task, resume, { store.source(record) }, ::save, ::report)
                FileDirection.DOWNLOAD -> client.download(task, store.target(record), ::save, ::report)
            }
            finish(record, result)
        }

        fun discardWallpaper(record: PendingTransfer, path: String?) {
            store.remove(record)
            val message = if (path == null) "已取消设置壁纸" else "已取消设置，图片保留在 /$path"
            show { copy(transfer = null, directory = null, notice = message) }
        }

        private suspend fun applyWallpaper(record: PendingTransfer) {
            val path = requireNotNull(record.committedPath)
            currentCoroutineContext().ensureActive()
            show { copy(transfer = record.paused().copy(phase = TransferPhase.APPLYING)) }
            client.applyWallpaper(record.task, path)
            val preview = store.retainWallpaperPreview(record)
            store.remove(record)
            show {
                copy(transfer = null, directory = null, notice = "照片时钟壁纸已设置", wallpaperPreview = preview,
                    wallpaper = wallpaper?.copy(active = true, filename = path.substringAfterLast('/')))
            }
        }

        suspend fun finish(record: PendingTransfer, result: String?) {
            if (record.wallpaper && result != null) {
                // Persist COMPLETE's actual path before a second stream can be interrupted.
                val pending = record.copy(committedPath = result)
                store.save(pending)
                applyWallpaper(pending)
                return
            }
            store.remove(record)
            committedName = result
            if (id == generation) reportResult(record.task.bindingId, record.task.direction, result)
        }

        suspend fun reportResult(binding: UUID, direction: FileDirection, result: String?) {
            val uploaded = direction == FileDirection.UPLOAD && result != null
            val message = when {
                result == null -> "已取消传输"
                uploaded -> "已上传到 /$result"
                else -> downloaded(result)
            }
            val directory = state.value.directory?.takeIf { uploaded }
            show { copy(transfer = null, loading = directory != null, notice = message) }
            if (directory != null) {
                val page = client.list(directory.path, binding)
                show { copy(loading = false, directory = page) }
            }
        }

        fun downloaded(name: String) = "已保存至 Download/MicroTech/$name"
    }
}

private fun describeFileFailure(error: Exception): String = when (error) {
    is FileTransferException, is StreamRefused, is NetworkPlaybackBusy -> error.message.orEmpty()
    is SecurityException -> "文件访问权限已失效，请取消任务后重新选择"
    is FileNotFoundException -> "手机文件不可用，请取消任务后重新选择"
    is IOException -> when {
        error.message?.contains("ENOSPC") == true -> "手机存储空间不足"
        error is LocalFileException -> error.message.orEmpty()
        else -> "文件传输中断，请检查连接和存储后重试"
    }
    else -> "文件操作失败，请刷新后重试"
}
