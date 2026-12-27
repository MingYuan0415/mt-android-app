package com.microtech.storage

import android.provider.MediaStore.MediaColumns
import androidx.core.net.toUri
import androidx.test.platform.app.InstrumentationRegistry
import com.microtech.link.file.DeviceDirectory
import com.microtech.link.file.DeviceFile
import com.microtech.link.file.FileCursor
import com.microtech.link.file.WallpaperInfo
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
    fun wallpaperStagesOnlyTheExportAndRestoresTheReceiptedPath() {
        val record = store.wallpaper(directory.copy(path = "DCIM"), bytes)
        try {
            assertTrue(record.wallpaper)
            assertTrue(record.task.path.startsWith("DCIM/MT_WP_"))
            assertTrue(record.task.path.endsWith(".jpg"))
            assertEquals(sha256().digest(bytes).toHexString(), record.task.digest)
            assertArrayEquals(bytes, store.source(record).use { it.readBytes() })
            val pending = record.copy(committedPath = "DCIM/MT_WP_1 (1).jpg")
            store.save(pending)
            assertEquals(pending, AndroidTransferStore(context).load(directory.bindingId))
        } finally {
            store.remove(record)
        }
        assertTrue(runCatching { store.source(record).close() }.isFailure)
    }

    @Test
    fun onlyTheLastAppliedJpegIsKeptForTheMatchingBindingAndActualName() {
        val dcim = directory.copy(path = "DCIM")
        val info = WallpaperInfo(directory.bindingId, 368, 448, true, true, "MT_WP_1 (1).jpg")
        try {
            val upload = store.wallpaper(dcim, bytes).copy(committedPath = dcim.child(info.filename))
            assertNull(store.wallpaperPreview(info))
            val retained = requireNotNull(store.retainWallpaperPreview(upload))
            assertEquals(retained, AndroidTransferStore(context).retainWallpaperPreview(upload))
            store.remove(upload)
            val reopened = AndroidTransferStore(context)
            assertArrayEquals(bytes, requireNotNull(reopened.wallpaperPreview(info)).readBytes())
            assertNull(reopened.wallpaperPreview(info.copy(bindingId = UUID.randomUUID())))
            assertNull(reopened.wallpaperPreview(info.copy(filename = "")))
            assertNull(reopened.wallpaperPreview(info.copy(filename = "MT_WP_1.jpg")))

            val replacement = info.copy(filename = "MT_WP_2.jpg")
            val next = store.wallpaper(dcim, bytes.reversedArray()).copy(committedPath = dcim.child(replacement.filename))
            store.retainWallpaperPreview(next)
            store.remove(next)
            assertFalse(retained.exists())
            assertArrayEquals(bytes.reversedArray(), requireNotNull(reopened.wallpaperPreview(replacement)).readBytes())
            store.clearWallpaperPreview(info.bindingId)
            assertNull(reopened.wallpaperPreview(replacement))
        } finally {
            store.load(info.bindingId)?.let(store::remove)
            store.clearWallpaperPreview(info.bindingId)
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
