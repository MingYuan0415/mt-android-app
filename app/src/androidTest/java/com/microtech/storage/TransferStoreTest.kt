package com.microtech.storage

import android.provider.MediaStore.MediaColumns
import androidx.core.net.toUri
import androidx.test.platform.app.InstrumentationRegistry
import com.microtech.link.file.DeviceDirectory
import com.microtech.link.file.DeviceFile
import com.microtech.link.file.FileCursor
import com.microtech.link.file.sha256
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferStoreTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val resolver = context.contentResolver
    private val store = AndroidTransferStore(context)
    private val directory = DeviceDirectory(UUID.randomUUID(), "", FileCursor(2, 10), 0, 0, emptyList())
    private val name = "MT-${UUID.randomUUID().toString().take(8)}-测试 文档"
    private val entry = DeviceFile("$name.txt", false, 3, 0)
    private val bytes = "abc".encodeToByteArray()

    @Test
    fun mediaStoreRoundTripSurvivesReopeningAndNeverOverwritesAnEarlierDownload() {
        val uris = mutableListOf<String>()
        try {
            for (index in 0..2) {
                val record = store.download(directory, entry)
                uris.add(requireNotNull(record.uri))
                assertEquals(record, AndroidTransferStore(context).load(directory.bindingId))
                assertNull(store.load(UUID.randomUUID()))
                assertNull(store.publishedName(record))
                val pending = requireNotNull(record.uri).toUri()
                val columns = arrayOf(MediaColumns.IS_PENDING, MediaColumns.RELATIVE_PATH)
                resolver.query(pending, columns, null, null, null)!!.use {
                    assertTrue(it.moveToFirst())
                    assertEquals(1, it.getInt(0))
                    assertEquals("Download/MicroTech/", it.getString(1))
                }
                val target = store.target(record)
                target.write().use { it.write(ByteArray(3) { index.toByte() }) }
                val published = target.publish()
                assertEquals(if (index == 0) entry.name else "$name ($index).txt", published)
                store.remove(record)
                assertNull(store.load(directory.bindingId))
                assertEquals(published, store.publishedName(record))
                for ((i, uri) in uris.withIndex()) {
                    assertArrayEquals(ByteArray(3) { i.toByte() }, resolver.openInputStream(uri.toUri())!!.use { it.readBytes() })
                }
            }
        } finally {
            uris.forEach { resolver.delete(it.toUri(), null, null) }
        }
    }

    @Test
    fun mediaStoreHandlesNamesAtTheDeviceUtf8Limit() {
        val remaining = 255 - name.encodeToByteArray().size - ".bin".length
        val longName = name + "x".repeat(remaining % 3) + "文".repeat(remaining / 3) + ".bin"
        assertEquals(255, longName.encodeToByteArray().size)
        val uris = mutableListOf<String>()
        try {
            val names = mutableSetOf<String>()
            repeat(2) { index ->
                val record = store.download(directory, entry.copy(name = longName))
                uris += requireNotNull(record.uri)
                val target = store.target(record)
                target.write().use { it.write(ByteArray(3) { index.toByte() }) }
                val published = target.publish()
                assertTrue(published.startsWith(name.substringBefore("测试")))
                assertTrue(published.endsWith(".bin"))
                assertTrue(names.add(published))
                assertTrue(published.encodeToByteArray().size <= 255)
                store.remove(record)
            }
            for ((i, uri) in uris.withIndex()) {
                assertArrayEquals(ByteArray(3) { i.toByte() }, resolver.openInputStream(uri.toUri())!!.use { it.readBytes() })
            }
        } finally {
            for (uri in uris) resolver.delete(uri.toUri(), null, null)
        }
    }

    @Test
    fun cancelledDownloadOnlyRemovesPendingFile() {
        val record = store.download(directory, entry)
        val uri = requireNotNull(record.uri).toUri()
        try {
            store.target(record).write().use { it.write(bytes) }
            store.remove(record)
            assertNull(store.load(directory.bindingId))
            resolver.query(uri, arrayOf(MediaColumns.IS_PENDING), null, null, null)!!.use { assertFalse(it.moveToFirst()) }
        } finally {
            resolver.delete(uri, null, null)
        }
    }

    @Test
    fun nonPersistableDocumentUsesPrivateStagingAndReleasesItOnCancel() = runBlocking {
        val original = store.download(directory, entry)
        val uri = requireNotNull(original.uri)
        try {
            val target = store.target(original)
            target.write().use { it.write(bytes) }
            target.publish()
            store.remove(original)
            val record = store.upload(directory, uri)
            assertNull(record.uri)
            assertEquals(bytes.size.toLong(), record.task.size)
            assertEquals(sha256().digest(bytes).toHexString(), record.task.digest)
            val restored = requireNotNull(AndroidTransferStore(context).load(directory.bindingId))
            assertEquals(record, restored)
            resolver.delete(uri.toUri(), null, null)
            assertArrayEquals(bytes, store.source(restored).use { it.readBytes() })
            store.remove(restored)
            assertTrue(runCatching { store.source(restored).close() }.isFailure)
        } finally {
            resolver.delete(uri.toUri(), null, null)
        }
        Unit
    }
}
