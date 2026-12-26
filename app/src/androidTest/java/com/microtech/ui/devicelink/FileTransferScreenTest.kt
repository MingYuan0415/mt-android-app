package com.microtech.ui.devicelink

import android.graphics.Bitmap
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.microtech.FailureScreenshot
import com.microtech.link.file.DeviceDirectory
import com.microtech.link.file.DeviceFile
import com.microtech.link.file.FileCursor
import com.microtech.link.file.FileDirection
import com.microtech.session.FileActions
import com.microtech.session.FileSessionState
import com.microtech.session.TransferPhase
import com.microtech.session.TransferStatus
import com.microtech.ui.theme.MicroTechTheme
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class FileTransferScreenTest {
    @get:Rule(order = 0) val rule = createComposeRule()
    @get:Rule(order = 1) val screenshot = FailureScreenshot()

    private val document = DeviceFile("厦门 海边的风.flac", false, 12400000, 1735689600)
    private val folder = DeviceFile("录音", true, 0, 1735689600)
    private val volume = DeviceDirectory(UUID.randomUUID(), "", FileCursor(1, 1, 16, 2),
        64L shl 30, 39L shl 30, listOf(folder, document))
    private val actions = mutableListOf<String>()
    private val commands = object : FileActions {
        override val state = MutableStateFlow(FileSessionState(true, volume))
        override fun list(path: String, append: Boolean) { actions += "list($path,$append)" }
        override fun upload(binding: UUID, path: String, uri: String) { actions += "upload" }
        override fun download(entry: DeviceFile) { actions += "download(${entry.name})" }
        override fun pause() { actions += "pause" }
        override fun resume() { actions += "resume" }
        override fun cancel() { actions += "cancel" }
    }
    private val running = TransferStatus(FileDirection.DOWNLOAD, document.name, TransferPhase.RUNNING,
        10485760, 5242880, 103424)

    @Test
    fun opensDirectoriesRefreshesPaginatesAndSelectsEachDirection() {
        var state by mutableStateOf(commands.state.value)
        rule.setContent { MicroTechTheme { FileBrowser(state, commands) { actions += "picker" } } }
        rule.onNodeWithTag("file-refresh").performClick()
        rule.onNodeWithTag("file-upload").performClick()
        rule.onNodeWithTag("file-folder").performClick()
        rule.onNodeWithTag("file-entry").performClick()
        rule.onNodeWithTag("file-list").performScrollToNode(hasTestTag("file-more"))
        rule.onNodeWithTag("file-more").performClick()
        state = state.copy(directory = volume.copy(path = "录音", entries = emptyList(), cursor = FileCursor()))
        rule.onNodeWithText("此文件夹为空").assertIsDisplayed()
        rule.onNodeWithTag("file-up").performClick()
        assertEquals(listOf("list(,false)", "picker", "list(录音,false)", "download(厦门 海边的风.flac)",
            "list(,true)", "list(,false)"), actions)
    }

    @Test
    fun pauseContinueAndExplicitCancelAreRestoredWithoutResubmission() {
        val restore = StateRestorationTester(rule)
        var state by mutableStateOf(commands.state.value.copy(transfer = running))
        restore.setContent { MicroTechTheme { FileBrowser(state, commands) {} } }
        rule.onNodeWithText("50% · 5.0 MiB / 10.0 MiB").assertIsDisplayed()
        rule.onNodeWithText("101.0 KiB/s").assertIsDisplayed()
        rule.onNodeWithTag("file-refresh").assertIsNotEnabled()
        rule.onNodeWithTag("file-pause").performClick()
        state = state.copy(transfer = running.copy(phase = TransferPhase.PAUSED), error = "手机存储空间不足")
        rule.onNodeWithTag("file-error").assertIsDisplayed()
        rule.onNodeWithTag("file-resume").performClick()
        rule.onNodeWithTag("file-cancel").performClick()
        restore.emulateSavedInstanceStateRestore()
        rule.onNodeWithTag("cancel").performClick()
        assertEquals(listOf("pause", "resume"), actions)
        rule.onNodeWithTag("file-cancel").performClick()
        rule.onNodeWithTag("confirm").performClick()
        assertEquals(listOf("pause", "resume", "cancel"), actions)
        state = state.copy(transfer = running.copy(phase = TransferPhase.CANCEL_PENDING))
        rule.onNodeWithTag("file-cancel").performClick()
        assertEquals(2, actions.count { it == "cancel" })
        assertTrue(rule.onAllNodesWithTag("file-resume").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun reviewFileStates() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("review") == "files")
        val output = File(instrumentation.targetContext.filesDir, "file-screens").apply { mkdirs() }
        var width by mutableStateOf(390)
        var scale by mutableStateOf(1f)
        var dark by mutableStateOf(false)
        var state by mutableStateOf(commands.state.value)
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, scale)) {
                MicroTechTheme(darkTheme = dark) {
                    androidx.compose.material3.Surface(Modifier.width(width.dp).height(780.dp).testTag("capture"),
                        color = androidx.compose.material3.MaterialTheme.colorScheme.background) {
                        FileBrowser(state, commands) {}
                    }
                }
            }
        }
        for (w in listOf(320, 390, 600, 840)) for (font in listOf(1f, 1.4f, 2f)) for (night in listOf(false, true)) {
            rule.runOnIdle {
                width = w
                scale = font
                dark = night
                val task = if (font == 1f) null else running.copy(
                    name = "录音 2026 音乐节第十二场现场录音.flac",
                    phase = if (font == 2f) TransferPhase.PAUSED else TransferPhase.RUNNING,
                )
                state = commands.state.value.copy(transfer = task)
            }
            rule.waitForIdle()
            val bitmap = rule.onNodeWithTag("capture").captureToImage().asAndroidBitmap()
            assertEquals(w, bitmap.width)
            File(output, "$w-$font-${if (night) "dark" else "light"}.png").outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
    }
}
