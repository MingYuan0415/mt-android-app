package com.microtech.link.file

import com.microtech.link.network.NetworkControl
import com.microtech.link.network.NetworkRoute
import com.microtech.link.network.NetworkSnapshot
import com.microtech.link.stream.DeviceStream
import com.microtech.link.stream.StreamEndpoint
import com.microtech.link.stream.StreamInfo
import com.microtech.link.stream.StreamPurpose
import com.microtech.link.stream.bytes
import com.microtech.link.stream.vectors
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DeviceFileClientTest {
    @get:Rule val folder = TemporaryFolder()
    private val golden = vectors("file")
    private val id = UUID.fromString("00010203-0405-0607-0809-0a0b0c0d0e0f")
    private val binding = UUID.randomUUID()
    private val data = "abc".encodeToByteArray()
    private val get = FileTransfer(id, binding, FileDirection.DOWNLOAD, "A/测.txt", 2, 5, 3)
    private val put = get.copy(direction = FileDirection.UPLOAD, digest = data.hash())

    private fun ByteArray.hash() = sha256().digest(this).toHexString()

    private inner class Link(response: ByteArray, chunk: Int = 200) : StreamEndpoint, DeviceStream {
        override val info = StreamInfo(239, 1)
        override val bindingId = binding
        override val input = object : ByteArrayInputStream(response) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, chunk))
        }
        override val output = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                assertTrue(len in 1..245)
                super.write(b, off, len)
            }
        }
        override suspend fun <T> withStream(purpose: StreamPurpose, use: suspend (DeviceStream) -> T): T {
            assertEquals(StreamPurpose.FILES, purpose)
            return use(this)
        }
        override fun close() = Unit
        val client get() = DeviceFileClient(this)
        val sent: ByteArray get() = output.toByteArray()
    }

    private class LocalTarget(val file: File) : DownloadTarget {
        var visible = false
        override fun read() = file.inputStream()
        override fun write() = FileOutputStream(file, true)
        override fun publish(): String {
            visible = true
            return "测.txt"
        }
    }

    private fun frames(vararg names: String) = names.fold(byteArrayOf()) { bytes, name -> bytes + golden.bytes(name) }

    @Test
    fun listAndStatUseSharedFramesAndReadAcrossSdus() = runBlocking {
        val root = Link(frames("list_response", "stat_response"), 1)
        val page = root.client.list()
        assertArrayEquals(golden.bytes("list_root"), root.sent)
        assertEquals(1L shl 33, page.total)
        assertEquals((1L shl 32) + 1, page.free)
        assertFalse(page.cursor.hasMore)
        assertEquals(2L, page.cursor.generation)
        assertEquals(5L, page.cursor.revision)
        val entry = DeviceFile("测.txt", false, 3, 1735689600)
        assertEquals(listOf(entry), page.entries)
        val stat = Link(golden.bytes("stat_response"))
        assertEquals(entry, stat.client.stat(binding, "A/测.txt"))
        assertArrayEquals(golden.bytes("stat_request"), stat.sent)
    }

    @Test
    fun wallpaperUsesAuthenticatedFileStreamsAndTheCommittedPath() = runBlocking {
        val capability = StreamInfo.parse(vectors("stream").bytes("wallpaper_info"))
        assertTrue(requireNotNull(capability).supportsWallpaper)
        assertFalse(StreamInfo(239, 16).supportsWallpaper)
        val info = Link(frames("wallpaper_info_response"), 1)
        assertEquals(WallpaperInfo(binding, 368, 448, true, true, "测.jpg"), info.client.wallpaperInfo())
        assertArrayEquals(frames("wallpaper_info_request"), info.sent)
        val prepare = Link(frames("wallpaper_prepare_response"))
        assertEquals(DeviceDirectory(binding, "DCIM", FileCursor(2, 5), 0, 0, emptyList()),
            prepare.client.prepareWallpaper(binding))
        assertArrayEquals(frames("wallpaper_prepare_request"), prepare.sent)
        val apply = Link(frames("preparing", "wallpaper_apply_response"), 2)
        apply.client.applyWallpaper(put.copy(path = "DCIM/photo.jpg"), "DCIM/测.jpg")
        assertArrayEquals(frames("wallpaper_apply_request"), apply.sent)
        val reset = Link(frames("wallpaper_reset_response"))
        reset.client.resetWallpaper(binding)
        assertArrayEquals(frames("wallpaper_reset_request"), reset.sent)
    }

    @Test
    fun wallpaperRejectsChangedBindingInvalidFlagsWrongPathAndUnexpectedPayload() {
        val link = Link(frames("wallpaper_apply_response"))
        assertThrows(FileTransferException::class.java) {
            runBlocking { link.client.resetWallpaper(UUID.randomUUID()) }
        }
        assertThrows(FileTransferException::class.java) {
            runBlocking { link.client.applyWallpaper(put, "DCIM/extra/photo.jpg") }
        }
        assertEquals(0, link.sent.size)
        for (offset in listOf(7, 8)) {
            val invalid = frames("wallpaper_info_response").apply { this[offset] = 2 }
            assertThrows(FileTransferException::class.java) { runBlocking { Link(invalid).client.wallpaperInfo() } }
        }
        assertThrows(FileTransferException::class.java) {
            runBlocking { Link(frame(15, byteArrayOf(1))).client.resetWallpaper(binding) }
        }
    }

    @Test
    fun putGetCancelAndAlreadyCommittedUseSharedFrames() = runBlocking {
        val upload = Link(frames("ready", "complete"))
        val result = upload.client.upload(put, false, { data.inputStream() }, {}, {})
        assertEquals(put.path, result)
        assertArrayEquals(frames("put", "data", "finish"), upload.sent)
        val download = Link(frames("ready", "data", "finish"), 2)
        val target = LocalTarget(folder.newFile())
        assertEquals("测.txt", download.client.download(get, target, {}, {}))
        assertArrayEquals(frames("get", "complete"), download.sent)
        assertArrayEquals(data, target.file.readBytes())
        assertTrue(target.visible)
        val cancel = Link(golden.bytes("cancel_response"))
        assertNull(cancel.client.cancelUpload(put))
        assertArrayEquals(golden.bytes("cancel_request"), cancel.sent)
        val committed = Link(golden.bytes("complete"))
        assertEquals(put.path, committed.client.cancelUpload(put))
        val lostAck = Link(golden.bytes("complete"))
        assertEquals(put.path, lostAck.client.upload(put, true, { error("committed") }, {}, {}))
    }

    @Test
    fun rejectsOtherBindingsMalformedFramesAndUnsupportedPathsBeforeWriting() {
        val other = Link(golden.bytes("complete"))
        val failure = assertThrows(FileTransferException::class.java) {
            runBlocking { other.client.cancelUpload(put.copy(bindingId = UUID.randomUUID())) }
        }
        assertEquals(FileFailure.BINDING_CHANGED, failure.reason)
        assertEquals(0, other.sent.size)
        val invalid = golden.getJSONArray("invalid")
        repeat(invalid.length()) {
            val bad = invalid.getString(it).hexToByteArray()
            assertThrows(IOException::class.java) { FileWire(Link(bad)).receive() }
        }
        val stale = assertThrows(FileTransferException::class.java) {
            runBlocking { Link(golden.bytes("error_stale")).client.list() }
        }
        assertEquals(FileFailure.STALE, stale.reason)
        for (path in listOf("/tmp", "A/", "../test", "A/./file", "A//b", "x:", "a.", "b ", "x\\z",
            "mtxfer/private", "MTXFER", "\u0000", "\u007f", "\uD800", "A/" + "a".repeat(256), "字".repeat(86))) {
            assertThrows(FileTransferException::class.java) { encodePath(path) }
        }
        val unicode = "文件 夹/长" + "名".repeat(81) + "🎧1.bin"
        assertEquals(unicode, encodePath(unicode).decodeToString())
        assertEquals(255, encodePath(unicode.substringAfter('/')).size)
    }

    @Test
    fun rejectsChangedDestinationAndReportsShortLocalFilesAsIntegrityErrors() = runBlocking {
        val redirect = golden.bytes("ready").also { it[85] = 'B'.code.toByte() }
        val otherDirectory = Link(redirect)
        val pathError = runCatching {
            otherDirectory.client.upload(put, false, { error("source opened") }, {}, {})
        }.exceptionOrNull()
        assertEquals(FileFailure.PROTOCOL, (pathError as FileTransferException).reason)
        assertArrayEquals(golden.bytes("put"), otherDirectory.sent)
        val truncated = Link(golden.bytes("ready"))
        val failure = runCatching {
            truncated.client.upload(put, false, { data.copyOf(2).inputStream() }, {}, {})
        }.exceptionOrNull()
        assertEquals(FileFailure.INTEGRITY, (failure as FileTransferException).reason)
        assertArrayEquals(golden.bytes("put"), truncated.sent)
        val missingPrefix = Link(byteArrayOf())
        val target = LocalTarget(folder.newFile())
        val resume = get.copy(offset = 1, digest = data.hash(), prefix = data.copyOf(1).hash())
        val prefixError = runCatching { missingPrefix.client.download(resume, target, {}, {}) }.exceptionOrNull()
        assertEquals(FileFailure.INTEGRITY, (prefixError as FileTransferException).reason)
        assertEquals(0, missingPrefix.sent.size)
    }

    @Test
    fun corruptFinishNeverPublishesOrSendsComplete() {
        val corrupt = frames("ready", "data", "finish").also { it[it.lastIndex] = 0 }
        val link = Link(corrupt)
        val target = LocalTarget(folder.newFile())
        val ex = assertThrows(FileTransferException::class.java) {
            runBlocking { link.client.download(get, target, {}, {}) }
        }
        assertEquals(FileFailure.INTEGRITY, ex.reason)
        assertFalse(target.visible)
        assertArrayEquals(golden.bytes("get"), link.sent)
    }

    @Test
    fun transferBoundariesAndDurableCheckpointsIncludingExactEof() = runBlocking {
        for (size in listOf(0, 1, 245, 498, 512, 4096, 4097, CHECKPOINT_BYTES, CHECKPOINT_BYTES + 31)) {
            val content = ByteArray(size) { it.toByte() }
            val task = get.copy(size = size.toLong())
            val ack = if (size >= CHECKPOINT_BYTES) golden.bytes("checkpoint") else byteArrayOf()
            val target = LocalTarget(folder.newFile())
            val link = Link(downloadFrames(content))
            val checkpoints = mutableListOf<FileTransfer>()
            link.client.download(task, target, checkpoints::add, {})
            assertEquals(size.toLong(), checkpoints.last().offset)
            assertEquals(content.hash(), checkpoints.last().prefix)
            assertArrayEquals(content, target.file.readBytes())
            assertArrayEquals(ack + golden.bytes("complete"), link.sent.drop(golden.bytes("get").size).toByteArray())
            val up = Link(ready(content) + ack + golden.bytes("complete"))
            val offsets = mutableListOf<Long>()
            up.client.upload(task.copy(direction = FileDirection.UPLOAD, digest = content.hash()), false,
                { content.inputStream() }, { offsets.add(it.offset) }, {})
            assertEquals(if (size >= CHECKPOINT_BYTES) listOf(CHECKPOINT_BYTES.toLong()) else emptyList(), offsets)
            val written = ByteBuffer.wrap(up.sent).order(ByteOrder.LITTLE_ENDIAN)
            written.position(golden.bytes("put").size)
            val actual = ByteArrayOutputStream()
            while (written.hasRemaining()) {
                val count = written.short.toInt() - 1
                val opcode = written.get().toInt()
                val payload = ByteArray(count).also { written.get(it) }
                if (opcode == 6) actual.write(payload) else {
                    assertEquals(8, opcode)
                    assertEquals(content.hash(), payload.toHexString())
                }
            }
            assertArrayEquals(content, actual.toByteArray())
        }
    }

    @Test
    fun uploadReservesAirtimeOnlyWhileTheNetworkIsActive() = runBlocking {
        val content = ByteArray(10_000) { it.toByte() }
        val task = put.copy(size = content.size.toLong(), digest = content.hash())
        val link = Link(ready(content) + golden.bytes("complete"))
        val status = MutableStateFlow(NetworkSnapshot(binding, 1, 0, NetworkRoute.PHONE, false, false))
        val endpoint = object : StreamEndpoint by link {
            override val info = StreamInfo(239, 13)
            override val network = object : NetworkControl {
                override val snapshots = status
                override suspend fun write(value: ByteArray) = error("unexpected control write")
            }
        }
        val progress = mutableListOf<Long>()
        DeviceFileClient(endpoint).upload(task, false, { content.inputStream() }, {}) { offset ->
            progress.add(offset)
            status.value = status.value.copy(active = progress.size == 2)
        }
        val segments = progress.zipWithNext { previous, next -> (next - previous).toInt() }
        assertEquals(listOf(FileWire.SEND_PAYLOAD, 487, FileWire.SEND_PAYLOAD), segments.take(3))
        assertEquals(content.size, segments.sum())
    }

    @Test
    fun disconnectSavesPartialAndChecksPrefixBeforeNewGet() {
        val content = ByteArray(20000) { it.toByte() }
        val first = Link(ready(content) + frame(6, content.copyOf(1234)))
        val target = LocalTarget(folder.newFile())
        var saved = get.copy(size = content.size.toLong())
        assertThrows(EOFException::class.java) {
            runBlocking { first.client.download(saved, target, { saved = it }, {}) }
        }
        assertFalse(target.visible)
        assertEquals(1234L, saved.offset)
        assertEquals(content.copyOf(1234).hash(), saved.prefix)
        target.file.writeBytes(ByteArray(1234))
        val second = Link(downloadFrames(content, 1234))
        assertThrows(FileTransferException::class.java) {
            runBlocking { second.client.download(saved, target, {}, {}) }
        }
        assertEquals(0, second.sent.size)
        target.file.writeBytes(content.copyOf(1234) + byteArrayOf(99))
        runBlocking { second.client.download(saved, target, {}, {}) }
        assertArrayEquals(content, target.file.readBytes())
        assertTrue(target.visible)
    }

    @Test
    fun slowPreparationSignalsLivenessWithoutAcknowledgingAnyData() = runBlocking {
        val heartbeats = frames("preparing", "preparing")
        val download = Link(heartbeats + frames("ready", "data", "finish"))
        val target = LocalTarget(folder.newFile())
        download.client.download(get, target, {}, {})
        assertTrue(target.visible)
        assertArrayEquals(frames("get", "complete"), download.sent)

        val bytes = ByteArray(65536) { it.toByte() }
        val task = put.copy(size = bytes.size.toLong(), digest = bytes.hash())
        val upload = Link(heartbeats + ready(bytes, bytes.size) + golden.bytes("complete"))
        var now = 0L
        val client = DeviceFileClient(upload) { now.also { now += 15_000_000_000L } }
        client.upload(task, true, { bytes.inputStream() }, { error("unexpected save") }, {})
        val from = golden.bytes("put").size
        assertArrayEquals(heartbeats, upload.sent.copyOfRange(from, from + heartbeats.size))
        val receipt = Link(heartbeats + golden.bytes("complete"))
        assertEquals(put.path, receipt.client.cancelUpload(put))

        for (bad in listOf(frames("checkpoint", "ready"), frames("ready", "preparing", "data", "finish"))) {
            val link = Link(bad)
            val local = LocalTarget(folder.newFile())
            val failure = runCatching { link.client.download(get, local, {}, {}) }.exceptionOrNull()
            assertEquals(FileFailure.PROTOCOL, (failure as FileTransferException).reason)
            assertFalse(local.visible)
        }
    }

    @Test
    fun pausingUploadConfirmsSubCheckpointProgressWithoutSendingData() = runBlocking {
        val content = ByteArray(7123) { it.toByte() }
        val task = put.copy(size = content.size.toLong(), digest = content.hash())
        val peer = Link(ready(content, 4031))
        var saved = task
        assertNull(peer.client.confirmUploadPause(task) { saved = it })
        assertEquals(4031L, saved.offset)
        assertEquals(content.copyOf(4031).hash(), saved.prefix)
        assertEquals(golden.bytes("put").size, peer.sent.size)
        val committed = Link(golden.bytes("complete"))
        assertEquals(put.path, committed.client.confirmUploadPause(task) { error("already committed") })
    }

    @Test
    fun resumePutUsesReceiverOffsetAndRechecksTheSource() = runBlocking {
        val content = ByteArray(7123) { it.toByte() }
        val resume = put.copy(size = content.size.toLong(), digest = content.hash())
        val link = Link(ready(content, 4031) + golden.bytes("complete"))
        var start = -1L
        link.client.upload(resume, true, { content.inputStream() }, {}, { if (start == -1L) start = it })
        assertEquals(4031L, start)
        assertEquals(golden.bytes("put").size + 3 + content.size - 4031 + 35, link.sent.size)
        val invalid = Link(ready(content, 4031))
        val error = runCatching {
            invalid.client.upload(resume, true, { ByteArray(content.size).inputStream() }, {}, {})
        }.exceptionOrNull()
        assertEquals(FileFailure.INTEGRITY, (error as FileTransferException).reason)
        assertEquals(golden.bytes("put").size, invalid.sent.size)
    }

    private fun frame(op: Int, bytes: ByteArray) = ByteBuffer.allocate(3 + bytes.size).order(ByteOrder.LITTLE_ENDIAN)
        .putShort((1 + bytes.size).toShort()).put(op.toByte()).put(bytes).array()

    private fun ready(content: ByteArray, offset: Int = 0): ByteArray {
        val payload = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putLong(content.size.toLong()).putLong(offset.toLong()).array()
        return frame(5, payload + sha256().digest(content) + sha256().digest(content.copyOf(offset)) +
            golden.bytes("complete").copyOfRange(3, golden.bytes("complete").size))
    }

    private fun downloadFrames(content: ByteArray, offset: Int = 0): ByteArray {
        val frames = ByteArrayOutputStream()
        frames.write(ready(content, offset))
        var pos = offset
        while (pos < content.size) {
            val end = minOf(pos + MAX_DATA, content.size, pos + CHECKPOINT_BYTES - pos % CHECKPOINT_BYTES)
            frames.write(frame(6, content.copyOfRange(pos, end)))
            pos = end
        }
        frames.write(frame(8, sha256().digest(content)))
        return frames.toByteArray()
    }
}
