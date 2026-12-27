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
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.microtech.FailureScreenshot
import com.microtech.link.file.DeviceDirectory
import com.microtech.link.file.DeviceFile
import com.microtech.link.file.FileCursor
import com.microtech.link.file.FileDirection
import com.microtech.link.file.WallpaperInfo
import com.microtech.link.stream.StreamInfo
import com.microtech.session.DeviceLinkHostState
import com.microtech.session.DeviceLinkSessionState
import com.microtech.session.FileActions
import com.microtech.session.FileSessionState
import com.microtech.session.TransferPhase
import com.microtech.session.TransferStatus
import com.microtech.session.V1PairingPhase
import com.microtech.session.V1PairingState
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
        override fun readWallpaper() { actions += "wallpaper" }
        override fun setWallpaper(info: WallpaperInfo, jpeg: ByteArray) { actions += "set" }
        override fun resetWallpaper(binding: UUID) { actions += "reset" }
        override fun upload(binding: UUID, path: String, uri: String) { actions += "upload" }
        override fun download(entry: DeviceFile) { actions += "download(${entry.name})" }
        override fun pause() { actions += "pause" }
        override fun resume() { actions += "resume" }
        override fun cancel() { actions += "cancel" }
    }
    private val running = TransferStatus(FileDirection.DOWNLOAD, document.name, TransferPhase.RUNNING,
        10485760, 5242880, 103424)
    private val library = volume.copy(cursor = FileCursor(), entries = listOf(
        folder, folder.copy(name = "相册"), folder.copy(name = "音乐"), document,
        DeviceFile("海边日落.jpg", false, 2572018, 1735697400),
        DeviceFile("会议记录.txt", false, 3456, 1735698330),
        DeviceFile("旅行片段.mp4", false, 92133420, 1735699000),
        DeviceFile("设备备份.zip", false, 17442077, 1735710000),
    ))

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
    fun breadcrumbsJumpToAnyParentAndControlsStayVisibleWhileScrolling() {
        val entries = List(40) { document.copy(name = "录音 $it.flac") }
        var state by mutableStateOf(FileSessionState(true, library.copy(path = "音乐/现场/合辑", entries = entries)))
        rule.setContent { MicroTechTheme { FileBrowser(state, commands) { actions += "picker" } } }
        rule.onNodeWithTag("file-list").performScrollToNode(hasText(entries.last().name))
        rule.onNodeWithTag("file-upload").assertIsDisplayed().performClick()
        rule.onNodeWithText("音乐").performScrollTo().performClick()
        rule.onNodeWithText("根目录").performScrollTo().performClick()
        rule.onNodeWithTag("file-up").assertIsDisplayed().performClick()
        rule.onNodeWithText(entries.last().name).performScrollTo().performClick()
        state = state.copy(transfer = running.copy(name = entries.last().name))
        rule.onNodeWithTag("file-pause").assertIsDisplayed()
        rule.onNodeWithTag("file-up").assertIsNotEnabled()
        rule.onNodeWithTag("file-storage").assertDoesNotExist()
        state = state.copy(transfer = null, notice = "已保存至 Download/MicroTech/录音 39.flac")
        rule.onNodeWithTag("file-notice").assertIsDisplayed()
        rule.onNodeWithTag("file-dismiss").performClick()
        rule.onNodeWithTag("file-notice").assertDoesNotExist()
        rule.onNodeWithText(entries.last().name).assertIsDisplayed()
        assertEquals(listOf("picker", "list(音乐,false)", "list(,false)", "list(音乐/现场,false)",
            "download(录音 39.flac)"), actions)
    }

    @Test
    fun unavailableCardCanRetryAndPausedTaskWaitsForDirectoryRead() {
        var state by mutableStateOf(FileSessionState(connected = true, error = "SD 卡不可用，请检查是否已插入"))
        rule.setContent { MicroTechTheme { FileBrowser(state, commands) {} } }
        rule.onNodeWithTag("file-error").assertIsDisplayed()
        rule.onNodeWithTag("file-refresh").performClick()
        state = state.copy(error = null, loading = true)
        rule.onNodeWithText("正在读取目录…").assertIsDisplayed()
        state = state.copy(directory = volume, transfer = running.copy(phase = TransferPhase.PAUSED))
        rule.onNodeWithTag("file-resume").assertIsNotEnabled()
        rule.onNodeWithTag("file-cancel").assertIsNotEnabled()
        state = state.copy(loading = false)
        rule.onNodeWithTag("file-resume").performClick()
        assertEquals(listOf("list(,false)", "resume"), actions)
    }

    @Test
    fun toolbarBackReturnsToParentThenHome() {
        val connected = DeviceLinkSessionState(
            connected = true, selectedDeviceAddress = "00:11:22:33:44:55",
            pairing = V1PairingState(V1PairingPhase.AUTHENTICATED),
            streamInfo = StreamInfo(239, 5),
        )
        commands.state.value = FileSessionState(true, library.copy(path = "音乐/现场"))
        rule.setContent {
            MicroTechTheme {
                DeviceLinkHomeScreen(connected, DeviceLinkHostState(), onOpenHostSettings = {},
                    onOpenBondSettings = {}, onConnect = {}, onConnectDevice = {}, onRefresh = {},
                    files = commands, onStartScan = {}, onConnectWifi = {}, onDisconnectWifi = {},
                    onForget = {}, onGetOperation = {}, onAckOperation = {},
                    onProvisionWifi = { _, _, _, _ -> false }, onClearError = {})
            }
        }
        rule.onNodeWithTag("nav-files").performScrollTo().performClick()
        rule.onNodeWithTag("file-up").assertIsDisplayed()
        rule.onNodeWithTag("back").performClick()
        assertEquals(listOf("list(音乐,false)"), actions)
        commands.state.value = FileSessionState(true, library)
        rule.onNodeWithTag("file-upload").assertIsDisplayed()
        if (review) {
            capture("browser")
            commands.state.value = FileSessionState(true, library.copy(path = "音乐/现场"), transfer = running)
            rule.onNodeWithTag("file-pause").assertIsDisplayed()
            capture("download")
            commands.state.value = FileSessionState(true, library)
            rule.waitForIdle()
        }
        rule.onNodeWithTag("back").performClick()
        rule.onNodeWithTag("device-screen").assertIsDisplayed()
    }

    @Test
    fun pauseContinueAndExplicitCancelAreRestoredWithoutResubmission() {
        val restore = StateRestorationTester(rule)
        var state by mutableStateOf(commands.state.value.copy(transfer = running))
        restore.setContent { MicroTechTheme { FileBrowser(state, commands) {} } }
        rule.onNodeWithText("50%").assertIsDisplayed()
        rule.onNodeWithText("5.0 MiB / 10.0 MiB").assertIsDisplayed()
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

    private val review get() = InstrumentationRegistry.getArguments().getString("review") == "files"

    private fun capture(name: String, width: Int? = null) {
        val output = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "file-screens")
        output.mkdirs()
        if (width == null) rule.mainClock.advanceTimeBy(500)
        val node = if (width == null) rule.onRoot() else rule.onNodeWithTag("capture")
        val bitmap = node.captureToImage().asAndroidBitmap()
        if (width != null) assertEquals(width, bitmap.width)
        File(output, "$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    @Test
    fun reviewFileStates() {
        assumeTrue(review)
        var width by mutableStateOf(390)
        var height by mutableStateOf(780)
        var scale by mutableStateOf(1f)
        var dark by mutableStateOf(false)
        var state by mutableStateOf(commands.state.value)
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, scale)) {
                MicroTechTheme(darkTheme = dark) {
                    androidx.compose.material3.Surface(Modifier.width(width.dp).height(height.dp).testTag("capture"),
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
                state = FileSessionState(true, library, transfer = task)
            }
            rule.waitForIdle()
            capture("$w-$font-${if (night) "dark" else "light"}", w)
        }
        rule.runOnIdle {
            height = 320
            width = 760
            scale = 1.4f
            dark = false
            state = FileSessionState(true, library.copy(path = "现场/音乐节/录音/第二天/午后/海边的风"),
                transfer = running.copy(direction = FileDirection.UPLOAD))
        }
        rule.onNodeWithTag("file-pause").performScrollTo().assertIsDisplayed()
        capture("landscape", width)
        rule.runOnIdle {
            height = 640
            width = 320
            scale = 2f
            state = FileSessionState(true, library.copy(entries = emptyList(), path = "相册"))
        }
        rule.onNodeWithTag("file-upload").assertIsDisplayed()
        capture("empty", width)
    }
}
