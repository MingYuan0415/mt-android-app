package com.microtech.link

import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.net.toUri
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.microtech.MainActivity
import com.microtech.SessionTestApplication
import com.microtech.link.file.DeviceFile
import com.microtech.link.file.FileDirection
import com.microtech.link.file.sha256
import com.microtech.session.DeviceLinkSessionRepository
import com.microtech.session.DeviceLinkSessionService
import com.microtech.session.TransferPhase
import com.microtech.storage.AndroidTransferStore
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Opt-in real activity + service tests. Only the preceding hardware run's synthetic file is selected. */
class FileSessionHardwareTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private lateinit var session: DeviceLinkSessionRepository
    private val files get() = session.files.state.value
    private val tag get() = requireNotNull(args.getString("tag")).also { require(it.matches(Regex("[a-zA-Z0-9]{4,24}"))) }
    private val name get() = "MT-$tag-large.bin"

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
                try {
                    session = requireNotNull(binding.poll(10, TimeUnit.SECONDS))
                    await("connected") { session.state.value.canControlDevice && files.connected }
                    val mode = args.getString("probe")
                    val retain = mode in setOf("keep", "complete", "sleepKeep", "sleepToggle")
                    if (retain) {
                        click("nav-settings")
                        click("keep-connected-switch")
                        await("keepConnected") { session.state.value.keepConnected }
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
                        if (::session.isInitialized) instrumentation.runOnMainSync { session.setKeepConnected(false) }
                        app.unbindService(connection)
                    }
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

    private fun shell(command: String) {
        val output = instrumentation.uiAutomation.executeShellCommand(command)
        android.os.ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes() }
    }

    // Physical ROMs may disallow background Activity starts from the test process.
    private inner class PhoneActivity : AutoCloseable {
        private var current: MainActivity? = null
        val state get() = current?.lifecycle?.currentState

        fun foreground() {
            val initial = if (current == null) "-f 0x10008000 " else ""
            shell("am start ${initial}-n com.microtech/.MainActivity")
            val until = SystemClock.elapsedRealtime() + 12000L
            while (true) {
                instrumentation.runOnMainSync {
                    current = ActivityLifecycleMonitorRegistry.getInstance()
                        .getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().firstOrNull()
                }
                if (current != null) break
                check(SystemClock.elapsedRealtime() < until) { "MainActivity did not resume" }
                SystemClock.sleep(100)
            }
            compose.waitForIdle()
        }

        fun background() {
            instrumentation.runOnMainSync { checkNotNull(current).moveTaskToBack(true) }
            await("activity stopped") { state == Lifecycle.State.CREATED }
        }

        fun recreate() {
            val previous = checkNotNull(current)
            instrumentation.runOnMainSync { previous.recreate() }
            await("activity destroyed") { previous.lifecycle.currentState == Lifecycle.State.DESTROYED }
            foreground()
        }

        override fun close() {
            instrumentation.runOnMainSync { current?.finish() }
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

    private fun click(tag: String) {
        compose.waitUntil(12000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag(tag).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }

    private fun await(label: String, timeout: Long = 30000L, condition: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + timeout
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < until) {
                "$label timed out, connected=${files.connected}, phase=${files.transfer?.phase}, error=${files.error}"
            }
            compose.mainClock.advanceTimeBy(100L)
            SystemClock.sleep(100)
        }
    }

    private fun record(message: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString("measurement", message) })
    }
}
