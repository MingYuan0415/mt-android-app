package com.microtech.link

import android.app.Activity
import android.app.Instrumentation
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.graphics.createBitmap
import androidx.core.net.toUri
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.Lifecycle
import com.microtech.SessionTestApplication
import com.microtech.link.file.DeviceFile
import com.microtech.link.file.FileDirection
import com.microtech.link.file.sha256
import com.microtech.session.DeviceLinkSessionRepository
import com.microtech.session.DeviceLinkSessionService
import com.microtech.session.TransferPhase
import com.microtech.storage.AndroidTransferStore
import com.microtech.ui.devicelink.WallpaperCrop
import com.microtech.ui.devicelink.WallpaperFrame
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Paired activity and service probes use synthetic files, or the pending wallpaper for an explicit retry. */
class FileSessionHardwareTest : PairedSessionHardware() {
    private lateinit var session: DeviceLinkSessionRepository
    private val files get() = session.files.state.value
    private val tag get() = requireNotNull(args.getString("tag")).also { require(it.matches(Regex("[a-zA-Z0-9]{4,24}"))) }
    private val name get() = "MT-$tag-large.bin"

    private fun checkWallpaperPreview() {
        await("saved photo preview") {
            !files.busy && compose.onAllNodesWithTag("wallpaper-photo").fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(compose.onAllNodesWithTag("wallpaper-set").fetchSemanticsNodes().isEmpty())
        record("PASS saved wallpaper preview")
    }

    private fun reopenWallpaper() {
        click("back")
        click("nav-wallpaper")
        checkWallpaperPreview()
        assertNull(files.error)
    }

    private fun wallpaper(mode: String) {
        click("nav-wallpaper")
        await("native dimensions") { !files.loading && (files.wallpaper != null || files.error != null) }
        assertNull(files.error)
        val info = requireNotNull(files.wallpaper)
        record("INFO ${info.width}x${info.height} active=${info.active} sd=${info.sdReady} custom=${info.filename.isNotEmpty()}")
        if (mode == "wallpaper-info") {
            if (files.wallpaperPreview != null) {
                checkWallpaperPreview()
                reopenWallpaper()
                record("PASS local preview after leaving and reopening the editor")
            }
            record("INFO pending=${files.transfer?.wallpaper == true} applyOnly=${files.transfer?.applyOnly == true}")
            return
        }
        if (mode == "wallpaper-retry") {
            val pending = requireNotNull(files.transfer)
            assertTrue(pending.wallpaper && pending.applyOnly)
            click("file-resume")
            await("retry application") { !files.busy }
            assertNull(files.error)
            assertTrue(files.wallpaper?.active == true)
            assertEquals(pending.name, files.wallpaper?.filename)
            record("PASS receipted file applied after reconnect")
        } else if (mode == "wallpaper-reset") {
            val saved = files.wallpaperPreview
            assertNull(files.transfer)
            click("wallpaper-restore")
            click("confirm")
            await("restore") { !files.loading }
            assertNull(files.error)
            assertTrue(files.wallpaper?.active == true && files.wallpaper?.filename == "")
            assertNull(files.wallpaperPreview)
            assertFalse(saved?.exists() == true)
        } else {
            assertNull(files.transfer)
            assertTrue(info.sdReady)
            val picture = createBitmap(1240, 900)
            val canvas = Canvas(picture)
            val sky = Paint().apply {
                shader = LinearGradient(0f, 0f, 0f, 900f,
                    intArrayOf(0xff151535.toInt(), 0xff69599b.toInt(), 0xffff9d83.toInt(), 0xff143765.toInt()),
                    floatArrayOf(0f, 0.42f, 0.64f, 1f), Shader.TileMode.CLAMP)
            }
            canvas.drawPaint(sky)
            canvas.drawCircle(740f, 490f, 110f, Paint().apply { color = 0xffffe5ac.toInt() })
            val expected = WallpaperFrame(picture.width, picture.height, info).encode(picture, WallpaperCrop())
            val resolver = instrumentation.targetContext.contentResolver
            val photo = requireNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                ContentValues().apply {
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }))
            // Substitute only the picker result. Exercise the production editor and paired session.
            val result = Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(photo))
            val picker = instrumentation.addMonitor(android.content.IntentFilter(MediaStore.ACTION_PICK_IMAGES).apply {
                addDataType("image/*")
            }, result, true)
            try {
                requireNotNull(resolver.openOutputStream(photo)).use {
                    assertTrue(picture.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
                picture.recycle()
                click("wallpaper-choose")
                await("photo decoded") { compose.onAllNodesWithTag("wallpaper-set").fetchSemanticsNodes().isNotEmpty() }
                click("wallpaper-set")
                await("applied", 60000L) { files.notice != null || files.error != null || !files.connected }
                assertTrue(files.connected)
                assertNull(files.error)
                assertTrue(files.wallpaper?.active == true && files.wallpaper?.filename?.startsWith("MT_WP_") == true)
            } finally {
                instrumentation.removeMonitor(picker)
                resolver.delete(photo, null, null)
            }
            assertTrue(expected.contentEquals(requireNotNull(files.wallpaperPreview).readBytes()))
            reopenWallpaper()
            val path = "DCIM/${requireNotNull(files.wallpaper).filename}"
            val store = AndroidTransferStore(instrumentation.targetContext)
            assertNull(store.load(info.bindingId))
            instrumentation.runOnMainSync { session.files.list("DCIM") }
            await("DCIM") { !files.loading && files.directory?.path == "DCIM" }
            while (requireNotNull(files.directory).let { dir ->
                    dir.entries.none { dir.child(it.name) == path } && dir.cursor.hasMore
                }) {
                instrumentation.runOnMainSync { session.files.list("DCIM", append = true) }
                await("DCIM page") { !files.loading }
                assertNull(files.error)
            }
            val directory = requireNotNull(files.directory)
            val entry = directory.entries.single { directory.child(it.name) == path }
            instrumentation.runOnMainSync { session.files.download(entry) }
            await("downloaded", 60000L) { files.transfer == null || files.error != null }
            assertNull(files.error)
            val savedName = requireNotNull(files.notice).substringAfterLast('/')
            val downloads = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val uri = resolver.query(downloads, arrayOf(MediaStore.Downloads._ID),
                "${MediaStore.Downloads.DISPLAY_NAME} = ?", arrayOf(savedName), null)!!.use {
                assertTrue(it.moveToFirst() && it.count == 1)
                android.content.ContentUris.withAppendedId(downloads, it.getLong(0))
            }
            try {
                val bytes = requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() }
                assertTrue(expected.contentEquals(bytes))
                val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                assertEquals(info.width, decoded.width)
                assertEquals(info.height, decoded.height)
                record("PASS crop, PUT, apply, GET exact JPEG ${bytes.size} bytes")
            } finally {
                resolver.delete(uri, null, null)
            }
        }
        val updated = files.wallpaper
        instrumentation.runOnMainSync { session.files.readWallpaper() }
        await("selection read back") { !files.loading }
        assertNull(files.error)
        assertEquals(updated, files.wallpaper)
        record("PASS wallpaper selection read back")
    }

    @Test
    fun pairedPhoneLifecycle() {
        assumeTrue(args.getString("hardware") == "file-ui")
        val app = instrumentation.targetContext.applicationContext as SessionTestApplication
        val binding = LinkedBlockingQueue<DeviceLinkSessionRepository>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                binding.add((service as DeviceLinkSessionService.LocalBinder).repository())
            }
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }
        app.usePairedDevice = true
        try {
            PhoneActivity().use { activity ->
                record("START launching paired phone page")
                activity.foreground()
                record("PASS resumed activity")
                assertTrue(app.bindService(Intent(app, DeviceLinkSessionService::class.java), connection, Context.BIND_AUTO_CREATE))
                var observing = true
                var originalKeep: Boolean? = null
                var peerKey: String? = null
                try {
                    session = requireNotNull(binding.poll(10, TimeUnit.SECONDS))
                    await("connected") { session.state.value.canControlDevice && files.connected }
                    val mode = args.getString("probe")
                    if (mode != null && mode in setOf("wallpaper", "wallpaper-info", "wallpaper-reset", "wallpaper-retry")) {
                        wallpaper(mode)
                        return@use
                    }
                    val retain = mode in setOf("keep", "complete", "sleepKeep", "sleepToggle")
                    peerKey = session.network.state.value.binding?.toString() ?: session.state.value.selectedDeviceAddress
                    originalKeep = session.state.value.keepConnected
                    if (originalKeep != retain) {
                        click("nav-settings")
                        click("keep-connected-switch")
                        await("keepConnected") { session.state.value.keepConnected == retain }
                        click("back")
                    }
                    click("nav-files")
                    compose.waitUntil(15000) { files.directory != null || files.error != null }
                    await("directory") { files.directory != null && !files.loading }
                    val original = requireNotNull(files.directory)
                    val store = AndroidTransferStore(app)
                    val bindingId = original.bindingId
                    if (mode != "recover") {
                        assertNull(files.transfer)
                        assertNull(store.load(bindingId))
                    }
                    if (mode == "page") {
                        val directory = original.entries.firstOrNull { it.directory }
                        if (directory != null) {
                            click("file-folder")
                            await("folder") { files.directory?.path == directory.name }
                            click("file-up")
                            await("root") { files.directory?.path == "" }
                        }
                        click("file-refresh")
                        await("refresh") { !files.loading }
                        assertTrue(files.directory!!.cursor.hasMore)
                        instrumentation.runOnMainSync { session.files.list("", append = true) }
                        await("next page") { (files.directory?.entries?.size ?: 0) > 16 }
                        record("PASS screen folder up refresh pages entries=${files.directory?.entries?.size}")
                        return@use
                    }
                    if (mode == "picker" || mode == "pickerResume" || mode == "pickerCancel") {
                        picker(store, mode)
                        return@use
                    }
                    if (mode == "recover") resumeChecked(store, bindingId) else selectSynthetic()
                    await("download") { (files.transfer?.position ?: 0) >= 128 * 1024 }
                    record("START keep=$retain offset=${files.transfer?.position}")
                    when (mode) {
                        "complete", "recover", "deviceReset" -> {
                            val pending = requireNotNull(store.load(bindingId))
                            assertEquals(name, pending.task.path)
                            assertEquals(10L * 1024 * 1024, pending.task.size)
                            val digest = requireNotNull(pending.task.digest)
                            val uri = requireNotNull(pending.uri).toUri()
                            if (mode == "deviceReset") {
                                await("first checkpoint") { (files.transfer?.position ?: 0) >= 1024 * 1024 }
                                record("WAIT S3 reset during GET offset=${files.transfer?.position}")
                                await("ACL disconnected", 60000) { !files.connected }
                                await("automatic reconnect", 60000) {
                                    files.connected && files.transfer?.phase == TransferPhase.PAUSED
                                }
                                assertEquals(pending.task.id, store.load(bindingId)?.task?.id)
                                resumeChecked(store, bindingId)
                            }
                            if (retain) activity.background()
                            await("download publication", 300000) {
                                files.transfer == null || files.error != null
                            }
                            assertNull(files.error)
                            assertTrue(files.connected && session.state.value.connected)
                            assertNull(store.load(bindingId))
                            val published = requireNotNull(store.publishedName(pending))
                            try {
                                assertEquals("已保存至 Download/MicroTech/$published", files.notice)
                                val actual = store.target(pending).read().use { sha256().digest(it.readBytes()) }
                                assertEquals(digest, actual.toHexString())
                                if (retain) activity.foreground()
                                compose.onNodeWithText(requireNotNull(files.notice)).assertExists()
                                val scenario = if (retain) "retained background" else "manually resumed"
                                record("PASS $scenario download, publication and SHA-256=${digest.take(16)}")
                            } finally {
                                app.contentResolver.delete(uri, null, null)
                            }
                            return@use
                        }
                        "buttons" -> {
                            click("file-pause")
                            await("paused") { files.transfer?.phase == TransferPhase.PAUSED }
                            val offset = requireNotNull(files.transfer).position
                            check(offset > 0)
                            assertEquals(offset, store.load(bindingId)?.task?.offset)
                            click("file-resume")
                            await("resumed") { (files.transfer?.position ?: 0) > offset }
                            click("back")
                            await("home") { compose.onAllNodesWithTag("nav-files").fetchSemanticsNodes().size == 1 }
                            click("nav-files")
                            await("continuing") { (files.transfer?.position ?: 0) > offset }
                            activity.recreate()
                            await("rotation") { files.transfer?.phase == TransferPhase.RUNNING }
                            record("PASS pause resume navigate recreate saved=$offset live=${files.transfer?.position}")
                        }
                        "keep", "pause", "sleepKeep", "sleepPause", "sleepToggle" -> {
                            val before = requireNotNull(files.transfer).position
                            val screen = mode.startsWith("sleep")
                            val power = app.getSystemService(PowerManager::class.java)
                            if (screen) {
                                record("WAIT screen off")
                                shell("cmd power sleep")
                                await("screen off", 10000) { !power.isInteractive }
                            } else {
                                activity.background()
                            }
                            val paused: Long
                            if (retain) {
                                await("background progress") { (files.transfer?.position ?: 0) > before + 512 * 1024 }
                                assertTrue(session.state.value.connected)
                                paused = requireNotNull(files.transfer).position
                            } else {
                                await("background disconnect") { !files.connected && !session.state.value.connected }
                                await("saved pause") { (store.load(bindingId)?.task?.offset ?: 0) > 0 }
                                SystemClock.sleep(1000)
                                paused = requireNotNull(store.load(bindingId)).task.offset
                                SystemClock.sleep(1500)
                                assertEquals(paused, store.load(bindingId)?.task?.offset)
                            }
                            record("PASS background screenOff=$screen keep=$retain before=$before after=$paused")
                            if (mode == "sleepToggle") {
                                check(!power.isInteractive)
                                await("activity stopped") { activity.state == Lifecycle.State.CREATED }
                                val task = requireNotNull(store.load(bindingId)).task
                                assertEquals(name, task.path)
                                // The test observer is the last binding after the activity stopped.
                                // Drop it so disabling retention can actually tear the service down.
                                instrumentation.runOnMainSync { session.setKeepConnected(false) }
                                app.unbindService(connection)
                                observing = false
                                await("release after retention disabled") { !files.connected }
                                runBlocking {
                                    app.fileOperationLock.withLock {
                                        val saved = requireNotNull(store.load(bindingId))
                                        assertEquals(task.id, saved.task.id)
                                        assertTrue(saved.task.offset >= paused)
                                        SystemClock.sleep(1500)
                                        assertEquals(saved, store.load(bindingId))
                                        check(!power.isInteractive)
                                        record("PASS screen off, retention disabled, durable offset=${saved.task.offset}")
                                        store.remove(saved)
                                    }
                                }
                                assertNull(store.load(bindingId))
                                return@use
                            }
                            if (screen) {
                                record("WAIT screen on")
                                shell("cmd power wakeup")
                                await("screen on", 10000) { power.isInteractive }
                                if (!app.getSystemService(KeyguardManager::class.java).isDeviceSecure) {
                                    shell("wm dismiss-keyguard")
                                }
                                await("foreground") { activity.state == Lifecycle.State.RESUMED }
                            } else {
                                activity.foreground()
                            }
                            if (!retain) {
                                await("manual resume") { files.transfer?.phase == TransferPhase.PAUSED }
                                assertEquals(paused, requireNotNull(files.transfer).position)
                                click("file-resume")
                                await("resumed") { (files.transfer?.position ?: 0) > paused }
                                record("PASS manual resume offset=$paused")
                            }
                        }
                        else -> error("unknown mode")
                    }
                    click("file-cancel")
                    click("confirm")
                    await("cancelled") { files.transfer == null && files.connected }
                    assertNull(store.load(bindingId))
                    assertFalse(files.loading)
                    assertNull(files.error)
                    record("PASS cancelled download, pending record released")
                } finally {
                    if (!app.getSystemService(PowerManager::class.java).isInteractive) shell("cmd power wakeup")
                    if (observing) {
                        if (originalKeep != null && session.state.value.canControlDevice) {
                            instrumentation.runOnMainSync { session.setKeepConnected(originalKeep) }
                        }
                        app.unbindService(connection)
                    }
                    if (peerKey != null && originalKeep != null) app.preferredDeviceStore.setKeepConnected(peerKey, originalKeep)
                }
            }
        } finally {
            app.usePairedDevice = false
        }
    }

    private fun resumeChecked(store: AndroidTransferStore, bindingId: java.util.UUID) {
        val saved = requireNotNull(store.load(bindingId))
        assertEquals(FileDirection.DOWNLOAD, saved.task.direction)
        assertEquals(name, saved.task.path)
        assertEquals(10L * 1024 * 1024, saved.task.size)
        assertTrue(saved.task.offset in 1 until saved.task.size)
        assertEquals(TransferPhase.PAUSED, files.transfer?.phase)
        assertEquals(saved.task.offset, files.transfer?.position)
        SystemClock.sleep(2000)
        assertEquals(saved, store.load(bindingId))
        record("PASS restored paused download offset=${saved.task.offset}")
        click("file-resume")
        await("manual resume") { (files.transfer?.position ?: 0) > saved.task.offset }
    }

    private fun picker(store: AndroidTransferStore, mode: String) {
        val volume = requireNotNull(files.directory)
        val name = "MT-$tag-saf.txt"
        val size = 512 * 1024
        val source = store.download(volume, DeviceFile(name, false, size.toLong(), 0))
        val target = store.target(source)
        try {
            target.write().use { output ->
                output.write(ByteArray(size) { (it * 19 + (it ushr 7) + 77).toByte() })
                output.fd.sync()
            }
            assertEquals(name, target.publish())
            store.remove(source)
            click("file-upload")
            val automation = instrumentation.uiAutomation
            await("system document picker") {
                val packageName = automation.rootInActiveWindow?.packageName?.toString().orEmpty()
                packageName.endsWith("documentsui") || packageName == "com.android.fileexplorer"
            }
            assertTrue(files.connected && session.state.value.connected)
            record("PASS system picker retains idle connection")
            fun find(label: String) = automation.rootInActiveWindow?.findAccessibilityNodeInfosByText(label)
                ?.firstOrNull { (it.text?.toString() == label || it.contentDescription?.toString() == label) &&
                    it.isVisibleToUser }
            fun select(element: AccessibilityNodeInfo?) {
                var node = element
                while (node != null && !node.isClickable) node = node.parent
                check(node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) { "Picker selection rejected" }
            }
            SystemClock.sleep(500)
            if (find(name) == null) {
                select(find("搜索"))
                val search = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "MT-$tag-saf")
                }
                await("search field", 5000) {
                    val node = automation.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    node?.isEditable == true && node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, search)
                }
                record("PASS picker search")
            }
            await("synthetic document in picker", 12000) { find(name) != null }
            select(find(name))
            SystemClock.sleep(400)
            find("确定")?.let { select(it) }
            await("selected upload") { files.transfer != null || files.notice != null || files.error != null }
            record("Picker transfer phase=${files.transfer?.phase} error=${files.error}")
            if (mode == "pickerResume" || mode == "pickerCancel") {
                await("uploading") { (files.transfer?.position ?: 0) >= 128 * 1024 }
                click("file-pause")
                await("upload paused") { files.transfer?.phase == TransferPhase.PAUSED }
                val saved = requireNotNull(store.load(volume.bindingId))
                assertEquals(name, saved.task.path)
                assertTrue(saved.task.offset > 0)
                assertEquals(saved.task.offset, requireNotNull(files.transfer).position)
                record("PASS upload paused checkpoint=${saved.task.offset} uri=${saved.uri != null}")
                if (mode == "pickerCancel") {
                    click("file-cancel")
                    click("confirm")
                    await("upload cancellation") { files.transfer == null }
                    assertNull(files.error)
                    assertNull(store.load(volume.bindingId))
                    record("PASS cancelled paused upload")
                    return
                }
                click("file-resume")
            }
            await("published upload") { files.transfer == null && !files.loading }
            assertNull(files.error)
            assertTrue(files.notice?.contains(name.removeSuffix(".txt")) == true)
            assertNull(store.load(volume.bindingId))
            record("PASS SAF picker upload $size bytes")
        } finally {
            if (store.load(volume.bindingId)?.task?.id == source.task.id) store.remove(source)
            instrumentation.targetContext.contentResolver.delete(requireNotNull(source.uri).toUri(), null, null)
        }
    }

    private fun selectSynthetic() {
        var page = requireNotNull(files.directory)
        while (page.entries.none { it.name == name } && page.cursor.hasMore) {
            instrumentation.runOnMainSync { session.files.list(page.path, append = true) }
            await("next fixture page") { !files.loading }
            assertNull(files.error)
            page = requireNotNull(files.directory)
        }
        val file = page.entries.single { it.name == name }
        assertEquals(10L * 1024 * 1024, file.size)
        compose.onNodeWithTag("file-list").performScrollToNode(hasText(name))
        compose.onNodeWithText(name).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }
}
