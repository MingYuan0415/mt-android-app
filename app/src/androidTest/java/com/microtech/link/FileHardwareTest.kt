package com.microtech.link

import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.core.net.toUri
import androidx.test.platform.app.InstrumentationRegistry
import com.microtech.DeviceLinkApplication
import com.microtech.link.ble.V1BleTransport
import com.microtech.link.file.DeviceDirectory
import com.microtech.link.file.DeviceFileClient
import com.microtech.link.file.FileDirection
import com.microtech.link.file.FileFailure
import com.microtech.link.file.FileTransfer
import com.microtech.link.file.FileTransferException
import com.microtech.link.file.sha256
import com.microtech.link.stream.StreamPurpose
import com.microtech.link.v1.V1DeviceLinkClient
import com.microtech.link.v1.V1SyncResult
import com.microtech.storage.AndroidTransferStore
import com.microtech.storage.PendingTransfer
import java.io.File
import java.io.FilterInputStream
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicitly targeted hardware runs only. Measurements never include user file names or peer IDs. */
class FileHardwareTest {
    private val args = InstrumentationRegistry.getArguments()
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as DeviceLinkApplication
    private val store by lazy { AndroidTransferStore(app) }
    private lateinit var control: V1DeviceLinkClient
    private val files get() = DeviceFileClient(requireNotNull(control.streamEndpoint))
    private val prefix by lazy {
        val tag = args.getString("tag") ?: UUID.randomUUID().toString().take(8)
        require(tag.matches(Regex("[a-zA-Z0-9]{4,24}")))
        "MT-$tag"
    }
    private val root get() = args.getString("dir").orEmpty()
    private val size get() = args.getString("bytes")?.toInt() ?: (10 * 1024 * 1024)
    private val address get() = requireNotNull(app.preferredDeviceStore.device).address

    @Test
    fun pairedPeer() {
        assumeTrue(args.getString("hardware") == "file")
        control = V1DeviceLinkClient(V1BleTransport(app))
        runBlocking {
            val observer = launch { control.events.collect {} }
            try {
                connect()
                val first = files.list(root)
                record("LIST total=${first.total} free=${first.free} count=${first.entries.size} " +
                    "dirs=${first.entries.count { it.directory }} more=${first.cursor.hasMore}")
                assertTrue(first.entries.size <= 16)
                val mode = args.getString("probe")
                if (mode == "browse") {
                    browse(first)
                    return@runBlocking
                }
                val pending = store.load(first.bindingId)
                if (mode == "restore") {
                    val record = requireNotNull(pending)
                    require(record.task.path.substringAfterLast('/').startsWith("$prefix-"))
                    record("RESTORE phase=${record.task.direction} saved=${record.task.offset}")
                    if (record.task.direction == FileDirection.UPLOAD) {
                        val actual = put(record.task, true, record)
                        fetch(actual)
                    } else {
                        get(record)
                    }
                    return@runBlocking
                }
                require(pending == null) { "Existing phone task needs attention" }
                when (mode) {
                    "smoke" -> fetch(put(newPut(first, 4097, "$prefix-测 试.bin")))
                    "storage" -> storageFixtures(first)
                    "slow" -> slowPrefix(first)
                    "edges" -> {
                        val sizes = listOf(0, 1, 244, 245, 246, 497, 498, 499, 511, 512, 513, 3917, 4096, 4097, 262144)
                        for (n in sizes) {
                            val name = if (n == 1) "$prefix-长" + "文".repeat(55) + " 件.bin" else "$prefix-$n.bin"
                            fetch(put(newPut(files.list(root), n, name)))
                        }
                        browse(files.list(root))
                    }
                    "collision" -> {
                        val name = "$prefix-同名.bin"
                        val one = put(newPut(first, 31, name))
                        val two = put(newPut(files.list(root), 257, name))
                        assertTrue(two.endsWith("同名 (1).bin"))
                        fetch(one)
                        fetch(two)
                    }
                    "long" -> {
                        val start = "$prefix-🎧 "
                        val remaining = 255 - start.encodeToByteArray().size - ".bin".length
                        val stem = start + "x".repeat(remaining % 3) + "文".repeat(remaining / 3)
                        val name = "$stem.bin"
                        assertEquals(255, name.encodeToByteArray().size)
                        val original = put(newPut(first, 719, name))
                        val duplicate = newPut(files.list(root), 1031, name)
                        val renamed = put(duplicate)
                        assertTrue(renamed.endsWith("${stem.dropLast(2)} (1).bin"))
                        assertEquals(renamed, put(duplicate, true))
                        fetch(original)
                        fetch(renamed)
                        record("PASS Unicode 255-byte name, suffix, receipt and both contents")
                    }
                    "identity" -> {
                        val other = UUID.randomUUID()
                        val denied = runCatching { files.list(root, other) }.exceptionOrNull()
                        assertEquals(FileFailure.BINDING_CHANGED, (denied as FileTransferException).reason)
                        val task = newPut(first, 345678, "$prefix-identity.bin")
                        val saved = interruptUpload(task, 80, false)
                        val changed = saved.copy(digest = sha256().digest(ByteArray(1)).toHexString())
                        val stale = runCatching { put(changed, true) }.exceptionOrNull()
                        assertEquals(FileFailure.STALE, (stale as FileTransferException).reason)
                        val corrupt = saved.copy(prefix = "00".repeat(32))
                        val failed = runCatching { put(corrupt, true) }.exceptionOrNull()
                        assertEquals(FileFailure.INTEGRITY, (failed as FileTransferException).reason)
                        assertNull(files.cancelUpload(task))
                        record("PASS changed binding, source digest and checkpoint prefix rejected")
                    }
                    "cancel" -> {
                        val task = newPut(first, size, "$prefix-cancel.bin")
                        interruptUpload(task, 1, false)
                        assertNull(files.cancelUpload(task))
                        assertNull(files.cancelUpload(task))
                        val absent = runCatching { files.stat(task.bindingId, task.path) }.exceptionOrNull()
                        assertEquals(FileFailure.NOT_FOUND, (absent as FileTransferException).reason)
                        record("PASS CANCEL removed partial and repeated safely")
                    }
                    "large" -> {
                        val task = newPut(first, size, "$prefix-large.bin")
                        val actual = put(task)
                        assertEquals(actual, put(task, true))
                        assertEquals(actual, files.cancelUpload(task))
                        record("PASS committed receipt replay and late CANCEL")
                        fetch(actual)
                    }
                    "resume" -> {
                        val task = newPut(first, size, "$prefix-resume.bin")
                        var saved = task
                        for (pct in listOf(25, 50, 90)) {
                            saved = interruptUpload(saved, pct, true)
                            reconnect()
                        }
                        val result = put(saved, true)
                        val target = target(result)
                        var current = target
                        for (pct in listOf(25, 50, 90)) {
                            current = interruptDownload(current, pct)
                            reconnect()
                        }
                        get(current)
                    }
                    "stage" -> {
                        val task = newPut(first, size, "$prefix-restart.bin")
                        val local = File(app.noBackupFilesDir, "upload-${task.id}.part")
                        local.outputStream().use {
                            it.write(content(size))
                            it.fd.sync()
                        }
                        val saved = interruptUpload(task, 50, true)
                        store.save(PendingTransfer(saved, null))
                        record("PASS saved PUT for restart offset=${saved.offset}")
                    }
                    "stageGet" -> {
                        val target = target(first.child("$prefix-restart.bin"))
                        val saved = interruptDownload(target, 50)
                        record("PASS saved GET for restart offset=${saved.task.offset}")
                    }
                    else -> error("unknown file probe")
                }
                control.getStatus()
            } finally {
                control.close()
                observer.cancelAndJoin()
            }
        }
    }

    private suspend fun connect() {
        control.connect(address, requireBond = true)
        assertTrue(control.syncAfterConnect() is V1SyncResult.Ready)
        val info = requireNotNull(control.streamEndpoint).info
        assertTrue(info.supports(StreamPurpose.FILES))
        record("sync mtu=${control.attMtu} info=$info")
    }

    /** For the isolated firmware with an empty folder, unmount, lease and capacity fixtures. */
    private suspend fun storageFixtures(first: DeviceDirectory) {
        require(root.isEmpty())
        val binding = first.bindingId
        val empty = files.list("$prefix-empty", binding)
        assertTrue(empty.entries.isEmpty() && !empty.cursor.hasMore)
        record("PASS empty SD directory")
        val old = files.list(root, binding)
        require(old.cursor.hasMore)
        val missing = runCatching { files.list("$prefix-unmounted", binding) }.exceptionOrNull()
        assertEquals(FileFailure.UNAVAILABLE, (missing as FileTransferException).reason)
        val mounted = files.list(root, binding)
        assertTrue(mounted.cursor.generation != old.cursor.generation)
        val stale = runCatching { files.list(root, binding, old.cursor) }.exceptionOrNull()
        assertEquals(FileFailure.STALE, (stale as FileTransferException).reason)
        record("PASS unmounted volume, remount and stale pagination rejected")
        for ((fixture, expected) in listOf("held" to FileFailure.BUSY, "full" to FileFailure.NO_SPACE)) {
            val task = newPut(mounted, 1, "$prefix-$fixture.bin")
            val failure = runCatching {
                files.upload(task, false, { error("fixture admitted PUT") }, {}, {})
            }.exceptionOrNull()
            if (failure !is FileTransferException) {
                files.cancelUpload(task)
                error("unexpected PUT result: $failure")
            }
            assertEquals(expected, failure.reason)
            record("PASS storage admission $expected")
        }
        assertEquals(mounted.cursor, files.list(root, binding).cursor)
    }

    private suspend fun slowPrefix(first: DeviceDirectory) {
        val task = newPut(first, 345678, "$prefix-identity.bin")
        val saved = interruptUpload(task, 80, false)
        val bytes = content(task.size.toInt())
        var delays = 0
        var start = -1L
        val actual = timed("PUT with slow prefix", { task.size - start }) {
            files.upload(saved, true, {
                object : FilterInputStream(bytes.inputStream()) {
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        if (delays < 4) {
                            SystemClock.sleep(16000L)
                            ++delays
                        }
                        return super.read(buffer, offset, length)
                    }
                }
            }, {}) { if (start < 0) start = it }
        }
        assertEquals(4, delays)
        assertTrue(start >= saved.offset)
        fetch(actual)
        record("PASS verified prefix over 64 seconds, exceeding stream inactivity timeout")
    }

    private suspend fun reconnect() {
        control.disconnect()
        delay(1200)
        connect()
    }

    private suspend fun browse(first: DeviceDirectory) {
        var current = first
        var pages = 1
        val all = first.entries.toMutableList()
        while (current.cursor.hasMore) {
            current = files.list(first.path, first.bindingId, current.cursor)
            assertTrue(current.entries.size <= 16)
            all.addAll(current.entries)
            pages++
        }
        assertEquals(all.size, all.distinctBy { it.name }.size)
        assertTrue(all.dropWhile { it.directory }.none { it.directory })
        record("PASS LIST pages=$pages entries=${all.size} folders=${all.count { it.directory }}")
        val folder = all.firstOrNull { it.directory } ?: return
        val next = files.list(first.child(folder.name), first.bindingId)
        record("PASS child count=${next.entries.size}")
        val nested = next.entries.firstOrNull { it.directory }
        if (nested != null) {
            val inner = files.list(next.child(nested.name), first.bindingId)
            record("PASS nested count=${inner.entries.size}")
        }
        control.getStatus()
    }

    private fun content(size: Int) = ByteArray(size) { (it * 19 + (it ushr 7) + 77).toByte() }

    private fun newPut(directory: DeviceDirectory, size: Int, name: String) =
        FileTransfer(UUID.randomUUID(), directory.bindingId, FileDirection.UPLOAD, directory.child(name),
            directory.cursor.generation, directory.cursor.revision, size.toLong(),
            sha256().digest(content(size)).toHexString()).also {
            record("fixture=$name transfer=${it.id} bytes=$size digest=${it.digest}")
        }

    private suspend fun interruptUpload(task: FileTransfer, percent: Int, persist: Boolean): FileTransfer {
        val bytes = content(task.size.toInt())
        var saved = task
        val result = runCatching {
            files.upload(task, task.offset > 0L, { bytes.inputStream() }, {
                saved = it
                if (persist) store.save(PendingTransfer(saved, null))
            }) { position ->
                if (position * 100 >= task.size * percent) throw Pause()
            }
        }
        check(result.exceptionOrNull() is Pause) { "Unexpected PUT stop: ${result.exceptionOrNull()}" }
        record("PASS PUT pause=$percent saved=${saved.offset}")
        return saved
    }

    private suspend fun interruptDownload(pending: PendingTransfer, percent: Int): PendingTransfer {
        val task = pending.task
        val result = runCatching {
            files.download(task, store.target(pending), { store.save(pending.copy(task = it)) }) { position ->
                if (position * 100 >= task.size * percent) throw Pause()
            }
        }
        check(result.exceptionOrNull() is Pause) { "Unexpected GET stop: ${result.exceptionOrNull()}" }
        val saved = requireNotNull(store.load(task.bindingId))
        assertTrue(saved.task.offset > task.offset)
        record("PASS GET pause=$percent saved=${saved.task.offset}")
        return saved
    }

    private suspend fun put(task: FileTransfer, resume: Boolean = false, restored: PendingTransfer? = null): String {
        val bytes = if (restored == null) content(task.size.toInt()) else null
        var initial = -1L
        val actual = timed("PUT", { if (initial < 0L) 0L else task.size - initial }) {
            files.upload(task, resume, { bytes?.inputStream() ?: store.source(requireNotNull(restored)) }, {}) {
                if (initial == -1L) initial = it
            }
        }
        if (initial >= 0L) assertTrue(initial >= task.offset)
        if (store.load(task.bindingId)?.task?.id == task.id) store.remove(restored ?: PendingTransfer(task, null))
        if (initial < 0) record("PASS PUT receipt without DATA")
        else if (resume) record("PASS PUT resumed offset=$initial")
        return actual
    }

    private suspend fun target(path: String): PendingTransfer {
        val dir = files.list(root)
        val file = files.stat(dir.bindingId, path)
        assertEquals(path, dir.child(file.name))
        assertTrue(!file.directory && file.name.startsWith("$prefix-"))
        return store.download(dir, file)
    }

    private suspend fun fetch(path: String) = get(target(path))

    private suspend fun get(record: PendingTransfer) {
        val task = record.task
        val target = store.target(record)
        var start = -1L
        val result = timed("GET", { task.size - task.offset }) {
            files.download(task, target, { store.save(record.copy(task = it)) }) { if (start == -1L) start = it }
        }
        assertEquals(task.offset, start)
        assertNotNull(store.publishedName(record))
        assertTrue(result.startsWith("$prefix-"))
        val actual = target.read().use { sha256().digest(it.readBytes()) }
        val expected = sha256().digest(content(task.size.toInt()))
        assertTrue(expected.contentEquals(actual))
        store.remove(record)
        assertEquals(result, store.publishedName(record))
        app.contentResolver.delete(requireNotNull(record.uri).toUri(), null, null)
        record("PASS MediaStore publish SHA-256=${actual.toHexString().take(16)} offset=$start")
    }

    private suspend fun <T> timed(label: String, transferred: () -> Long, action: suspend () -> T): T = coroutineScope {
        val started = System.nanoTime()
        val transfer = async { action() }
        var checks = 0
        while (withTimeoutOrNull(3000) { transfer.join() } == null) {
            control.getStatus()
            ++checks
        }
        val result = transfer.await()
        val size = transferred()
        val ms = (System.nanoTime() - started) / 1_000_000
        control.getStatus()
        val speed = String.format(Locale.ROOT, "%.1f", size * 1000.0 / ms.coerceAtLeast(1) / 1024)
        val rate = if (ms < 1000L) "" else "rate=$speed KiB/s "
        record("PASS $label $size bytes ms=$ms ${rate}gatt=${checks + 1}")
        result
    }

    private class Pause : Exception()

    private fun record(line: String) {
        Log.i("MtFileProbe", line)
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("measurement", line) })
    }
}
