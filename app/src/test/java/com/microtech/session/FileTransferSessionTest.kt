package com.microtech.session

import com.microtech.link.file.DeviceDirectory
import com.microtech.link.file.DeviceFile
import com.microtech.link.file.DownloadTarget
import com.microtech.link.file.FileDirection
import com.microtech.link.file.FileTransfer
import com.microtech.link.file.sha256
import com.microtech.link.stream.DeviceStream
import com.microtech.link.stream.StreamEndpoint
import com.microtech.link.stream.StreamInfo
import com.microtech.link.stream.StreamPurpose
import com.microtech.link.stream.bytes
import com.microtech.link.stream.vectors
import com.microtech.storage.PendingTransfer
import com.microtech.storage.TransferStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FileTransferSessionTest {
    private val golden = vectors("file")
    private val binding = UUID.randomUUID()
    private val other = UUID.randomUUID()
    private val listing = golden.bytes("list_response") + golden.bytes("stat_response")
    private val source = "abc".encodeToByteArray()
    private val put = FileTransfer(UUID.randomUUID(), binding, FileDirection.UPLOAD, "A/测.txt",
        2, 5, 3, sha256().digest(source).toHexString())
    private val stored = PendingTransfer(put, "content://documents/example", releaseGrant = true)
    private val records = mutableMapOf<UUID, PendingTransfer>()
    private val lock = Mutex()
    private var duringRemoval: () -> Unit = {}

    private val store = object : TransferStore {
        override suspend fun upload(directory: DeviceDirectory, uri: String) = stored.also(::save)
        override fun download(directory: DeviceDirectory, file: DeviceFile) = error("unexpected download")
        override fun source(record: PendingTransfer) = source.inputStream()
        override fun target(record: PendingTransfer): DownloadTarget = error("unexpected download")
        override fun save(record: PendingTransfer) {
            records[record.task.bindingId] = PendingTransfer.decode(record.encode())
        }
        override fun load(binding: UUID) = records[binding]
        override fun publishedName(record: PendingTransfer): String? = null
        override fun remove(record: PendingTransfer) {
            assertEquals(record.task.id, records[record.task.bindingId]?.task?.id)
            records.remove(record.task.bindingId)
            duringRemoval()
        }
    }

    private class Peer(private val binding: UUID, vararg replies: ByteArray?) : StreamEndpoint {
        override val info = StreamInfo(239, 1)
        private val replies = ArrayDeque(replies.toList())
        val writes = mutableListOf<ByteArrayOutputStream>()
        var closed = 0
        override suspend fun <T> withStream(purpose: StreamPurpose, use: suspend (DeviceStream) -> T): T {
            val output = ByteArrayOutputStream().also(writes::add)
            try {
                val frame = replies.removeFirst() ?: awaitCancellation()
                if (frame.isEmpty()) throw IOException("lost response")
                val link = object : DeviceStream {
                    override val input = ByteArrayInputStream(frame)
                    override val output = output
                    override val bindingId = binding
                    override fun close() = Unit
                }
                return use(link)
            } finally {
                closed++
            }
        }
    }

    private fun TestScope.open(peer: Peer, storage: TransferStore = store) =
        FileTransferSession(this, storage, lock, StandardTestDispatcher(testScheduler)).also {
            it.attach(peer)
            it.list("A")
            runCurrent()
            assertEquals("A", it.state.value.directory?.path)
        }

    @Test
    fun onlyMatchingBindingCanSeeOrResumeAJournalAcrossRecreation() = runTest {
        store.save(stored)
        val first = Peer(binding, listing)
        val original = open(first)
        assertEquals(TransferPhase.PAUSED, original.state.value.transfer?.phase)
        assertEquals(1, first.writes.size)
        original.attach(null)
        assertNull(original.state.value.directory)
        val next = Peer(other, listing)
        original.attach(next)
        original.list("A")
        runCurrent()
        assertNull(original.state.value.transfer)
        original.upload(binding, "A", "content://old")
        original.resume()
        runCurrent()
        assertNotNull(original.state.value.error)
        assertEquals(1, next.writes.size)
        assertEquals(stored, store.load(binding))
        val reconnected = Peer(binding, listing, golden.bytes("complete"), listing)
        val replacement = open(reconnected)
        replacement.resume()
        replacement.resume()
        runCurrent()
        assertEquals(3, reconnected.writes.size)
        assertEquals("已上传到 /A/测.txt", replacement.state.value.notice)
        assertNull(replacement.state.value.transfer)
        assertNull(store.load(binding))
    }

    @Test
    fun missingParentAfterRemountReturnsToRootAndPreservesPausedTask() = runTest {
        store.save(stored)
        val missing = byteArrayOf(2, 0, 11, 5)
        val peer = Peer(binding, listing, listing, missing, listing)
        val session = open(peer)
        session.list("A/B")
        runCurrent()
        assertEquals("A/B", session.state.value.directory?.path)
        session.list("A")
        runCurrent()
        assertTrue(peer.writes.last().toByteArray().contentEquals(golden.bytes("list_root")))
        assertEquals("", session.state.value.directory?.path)
        assertEquals(TransferPhase.PAUSED, session.state.value.transfer?.phase)
        assertEquals(stored, store.load(binding))
        assertNotNull(session.state.value.notice)
        assertNull(session.state.value.error)
    }

    @Test
    fun revokedUploadGrantAllowsCancellingTheReceiversPartialFile() = runTest {
        store.save(stored)
        val revoked = object : TransferStore by store {
            override fun source(record: PendingTransfer): Nothing = throw SecurityException("revoked")
        }
        val peer = Peer(binding, listing, golden.bytes("ready"), golden.bytes("cancel_response"))
        val session = open(peer, revoked)
        session.resume()
        runCurrent()
        assertEquals("文件访问权限已失效，请取消任务后重新选择", session.state.value.error)
        assertEquals(TransferPhase.PAUSED, session.state.value.transfer?.phase)
        assertEquals(stored, store.load(binding))
        session.cancel()
        runCurrent()
        assertEquals(10, peer.writes.last().toByteArray()[2].toInt())
        assertNull(store.load(binding))
        assertNull(session.state.value.transfer)
        assertNull(session.state.value.error)
    }

    @Test
    fun cancellationWaitsForPriorChannelAndRetainsIntentOnLostResponse() = runTest {
        val peer = Peer(binding, listing, null, byteArrayOf())
        val session = open(peer)
        session.upload(binding, "A", "content://documents/example")
        runCurrent()
        assertTrue(session.state.value.busy)
        session.list("B")
        session.upload(binding, "A", "content://ignored")
        session.cancel()
        runCurrent()
        assertEquals(3, peer.closed)
        assertTrue(requireNotNull(store.load(binding)).cancelling)
        assertEquals(TransferPhase.CANCEL_PENDING, session.state.value.transfer?.phase)
        session.resume()
        runCurrent()
        assertEquals(3, peer.writes.size)
        val next = Peer(binding, listing, golden.bytes("cancel_response"))
        val restored = open(next)
        restored.cancel()
        runCurrent()
        assertEquals(10, next.writes.last().toByteArray()[2].toInt())
        assertNull(store.load(binding))
        assertFalse(restored.state.value.busy)
        assertEquals("已取消传输", restored.state.value.notice)
    }

    @Test
    fun cancellingAfterCommitReportsTheReceiptedNameAndReloadsTheDirectory() = runTest {
        store.save(stored)
        val peer = Peer(binding, listing, golden.bytes("complete"), listing)
        val session = open(peer)
        session.cancel()
        runCurrent()
        assertEquals(3, peer.closed)
        assertEquals("已上传到 /A/测.txt", session.state.value.notice)
        assertNull(session.state.value.transfer)
        assertNull(store.load(binding))
    }

    @Test
    fun cancelDuringLocalJournalCleanupKeepsCommittedResult() = runTest {
        val peer = Peer(binding, listing, golden.bytes("ready") + golden.bytes("complete"), listing)
        val session = open(peer)
        duringRemoval = session::cancel
        session.upload(binding, "A", "content://documents/example")
        runCurrent()
        assertEquals("已上传到 /A/测.txt", session.state.value.notice)
        assertNull(session.state.value.transfer)
        assertNull(session.state.value.error)
        assertNull(store.load(binding))
        assertEquals(3, peer.closed)
    }

    @Test
    fun connectionReplacementCancelsOpeningWithoutReplayingUploadOnTheNewDevice() = runTest {
        val previous = Peer(binding, listing, null)
        val session = open(previous)
        session.upload(binding, "A", "content://documents/example")
        runCurrent()
        val replacement = Peer(other, listing)
        session.attach(replacement)
        session.list("")
        runCurrent()
        assertEquals(2, previous.closed)
        assertEquals(1, replacement.closed)
        assertEquals(other, session.state.value.directory?.bindingId)
        assertNull(session.state.value.transfer)
        assertEquals(stored, store.load(binding))
    }

    @Test
    fun journalPreservesWideOffsetsUnicodeAndNullableFields() {
        val task = put.copy(offset = 1L shl 34, size = (1L shl 35) + 5,
            generation = 0xffffffffL, revision = 0x80000000, path = "节目/测试 音频 🎧.flac")
        val record = PendingTransfer(task, null)
        assertEquals(record, PendingTransfer.decode(record.encode()))
        val firstGet = PendingTransfer(put.copy(direction = FileDirection.DOWNLOAD, digest = null), "content://pending")
        assertEquals(firstGet, PendingTransfer.decode(firstGet.encode()))
    }
}
