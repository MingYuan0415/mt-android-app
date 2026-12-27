package com.microtech.ui.devicelink

import android.content.ContentValues
import android.graphics.Bitmap
import android.provider.MediaStore
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.ExifInterface
import android.net.Uri
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.microtech.FailureScreenshot
import com.microtech.link.file.DeviceFile
import com.microtech.link.file.WallpaperInfo
import com.microtech.link.stream.StreamInfo
import com.microtech.session.DeviceLinkSessionState
import com.microtech.session.V1PairingPhase
import com.microtech.session.V1PairingState
import com.microtech.session.FileActions
import com.microtech.session.FileSessionState
import com.microtech.ui.theme.MicroTechTheme
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class WallpaperScreenTest {
    @get:Rule(order = 0) val rule = createComposeRule()
    @get:Rule(order = 1) val screenshot = FailureScreenshot()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val info = WallpaperInfo(UUID.randomUUID(), 368, 448, false, true, "")
    private val input = File(context.cacheDir, "wallpaper-test.jpg")
    private var submitted: ByteArray? = null
    private var reset: UUID? = null
    private val connected = FileSessionState(connected = true, wallpaper = info)
    private val commands = object : FileActions {
        override val state = MutableStateFlow(connected)
        override fun readWallpaper() = Unit
        override fun setWallpaper(info: WallpaperInfo, jpeg: ByteArray) { submitted = jpeg }
        override fun resetWallpaper(binding: UUID) { reset = binding }
        override fun list(path: String, append: Boolean) = Unit
        override fun upload(binding: UUID, path: String, uri: String) = Unit
        override fun download(entry: DeviceFile) = Unit
        override fun pause() = Unit
        override fun resume() = Unit
        override fun cancel() = Unit
    }

    @After fun cleanup() { input.delete() }

    private fun photo(): Uri {
        val bitmap = Bitmap.createBitmap(1600, 800, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint()
        val colors = listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW)
        colors.forEachIndexed { index, color ->
            paint.color = color
            canvas.drawRect(index * 400f, 0f, (index + 1) * 400f, 800f, paint)
        }
        input.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 96, it)) }
        bitmap.recycle()
        return Uri.fromFile(input)
    }

    @Test
    fun readsExifBeforeCroppingAndExportsOnlyBaselineJpegAtNativeSize() {
        val uri = photo()
        val exif = ExifInterface(input)
        exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
        exif.saveAttributes()
        for (target in listOf(info, info.copy(width = 320, height = 480))) {
            val source = decodeWallpaper(context.contentResolver, uri, target)
            assertTrue(source.height > source.width)
            val frame = WallpaperFrame(source.width, source.height, target)
            val data = frame.encode(source, WallpaperCrop())
            val output = BitmapFactory.decodeByteArray(data, 0, data.size)
            assertEquals(target.width, output.width)
            assertEquals(target.height, output.height)
            assertEquals(0xff, data[0].toInt() and 255)
            assertEquals(0xd8, data[1].toInt() and 255)
            assertTrue((0 until data.lastIndex).any { data[it] == (-1).toByte() && data[it + 1] == 0xc0.toByte() })
            assertTrue(Color.green(output.getPixel(output.width / 2, output.height / 3)) > 235)
            assertTrue(Color.blue(output.getPixel(output.width / 2, output.height * 2 / 3)) > 235)
            output.recycle()
            source.recycle()
        }
    }

    @Test
    fun cropSurvivesRecreationAndRestoresCenterBeforeExport() {
        var source by mutableStateOf<Uri?>(null)
        val fixture = photo()
        var state by mutableStateOf(connected)
        val restore = StateRestorationTester(rule)
        restore.setContent {
            MicroTechTheme {
                WallpaperEditor(requireNotNull(state.wallpaper), state, commands, source, false,
                    choose = { source = fixture }, clear = { source = null })
            }
        }
        rule.onNodeWithTag("wallpaper-choose").performScrollTo().performClick()
        waitForEditor()
        rule.onNodeWithTag("wallpaper-recenter").assertIsNotEnabled()
        rule.onNodeWithTag("wallpaper-preview").performTouchInput { swipeLeft() }
        rule.onNodeWithTag("wallpaper-recenter").assertIsEnabled()
        restore.emulateSavedInstanceStateRestore()
        waitForEditor()
        rule.onNodeWithTag("wallpaper-recenter").assertIsEnabled().performScrollTo().performClick()
        rule.onNodeWithTag("wallpaper-recenter").assertIsNotEnabled()
        rule.onNodeWithTag("wallpaper-set").performScrollTo().performClick()
        rule.waitUntil(5000) { submitted != null }
        val jpeg = requireNotNull(submitted)
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        assertEquals(info.width, bitmap.width)
        assertEquals(info.height, bitmap.height)
        assertTrue(Color.green(bitmap.getPixel(50, 40)) > 235)
        assertTrue(Color.blue(bitmap.getPixel(info.width - 50, 40)) > 235)
        val saved = File.createTempFile("stored-", ".jpg", context.cacheDir)
        try {
            saved.writeBytes(jpeg)
            state = connected.copy(wallpaper = info.copy(active = true, filename = saved.name), wallpaperPreview = saved)
            rule.onNodeWithTag("wallpaper-set").assertIsNotEnabled()
            assertTrue(input.delete())
            restore.emulateSavedInstanceStateRestore()
            rule.waitUntil(5000) {
                source == null && rule.onAllNodesWithTag("wallpaper-photo").fetchSemanticsNodes().size == 1
            }
            rule.onNodeWithTag("wallpaper-set").assertDoesNotExist()
        } finally {
            saved.delete()
        }
    }

    private fun waitForEditor() {
        rule.waitUntil(5000) { rule.onAllNodesWithTag("wallpaper-set").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun reopeningShowsTheSavedCropWithoutTheOriginalPhotoOrEditingControls() {
        val selected = info.copy(active = true, filename = "saved.jpg")
        val source = decodeWallpaper(context.contentResolver, photo(), info)
        val frame = WallpaperFrame(source.width, source.height, info)
        val saved = File(context.cacheDir, selected.filename)
        try {
            saved.writeBytes(frame.encode(source, WallpaperCrop()))
            source.recycle()
            assertTrue(input.delete())
            val session = DeviceLinkSessionState(connected = true,
                pairing = V1PairingState(V1PairingPhase.AUTHENTICATED), streamInfo = StreamInfo(239, 17))
            commands.state.value = connected.copy(wallpaper = selected, wallpaperPreview = saved)
            rule.setContent {
                MicroTechTheme {
                    Surface(Modifier.testTag("capture")) { WallpaperScreen(commands, session, {}, {}) }
                }
            }
            rule.waitUntil(5000) { rule.onAllNodesWithTag("wallpaper-photo").fetchSemanticsNodes().size == 1 }
            val preview = rule.onNodeWithTag("wallpaper-preview").captureToImage().asAndroidBitmap()
            assertTrue(Color.green(preview.getPixel(preview.width / 4, preview.height / 2)) > 230)
            assertTrue(Color.blue(preview.getPixel(preview.width * 3 / 4, preview.height / 2)) > 230)
            rule.onNodeWithTag("wallpaper-set").assertDoesNotExist()
            rule.onNodeWithTag("wallpaper-recenter").assertDoesNotExist()
            rule.onNodeWithTag("wallpaper-choose").assertIsEnabled()
            capture("saved")

            commands.state.value = connected.copy(wallpaper = selected.copy(filename = "other.jpg"))
            rule.onNodeWithTag("wallpaper-photo").assertDoesNotExist()
            rule.onNodeWithText("other.jpg").assertIsDisplayed()
            commands.state.value = connected
            rule.onNodeWithText("默认壁纸 · 灯塔").assertIsDisplayed()
            assertNull(submitted)
        } finally {
            saved.delete()
        }
    }

    @Test
    fun sdUnavailableStillAllowsRestoringTheBuiltInClockAfterConfirmation() {
        val missing = info.copy(sdReady = false, filename = "old.jpg")
        rule.setContent {
            MicroTechTheme {
                WallpaperEditor(missing, connected.copy(wallpaper = missing), commands,
                    null, false, {}, {})
            }
        }
        rule.onNodeWithTag("wallpaper-choose").assertDoesNotExist()
        rule.onNodeWithTag("wallpaper-refresh").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("wallpaper-restore").performScrollTo().performClick()
        rule.onNodeWithTag("cancel").performClick()
        assertNull(reset)
        rule.onNodeWithTag("wallpaper-restore").performClick()
        rule.onNodeWithTag("confirm").performClick()
        assertEquals(info.bindingId, reset)
    }

    @Test
    fun systemPickerReturnsAReadablePhotoAndReleasesTheForegroundHold() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("review") == "picker")
        val resolver = context.contentResolver
        photo()
        val uri = requireNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "MT-picker-test.jpg")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }))
        try {
            requireNotNull(resolver.openOutputStream(uri)).use { it.write(input.readBytes()) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            val session = DeviceLinkSessionState(connected = true,
                pairing = V1PairingState(V1PairingPhase.AUTHENTICATED), streamInfo = StreamInfo(239, 17))
            val holds = mutableListOf<String?>()
            rule.setContent {
                MicroTechTheme { WallpaperScreen(commands, session, { holds += it }, {}) }
            }
            rule.onNodeWithTag("wallpaper-choose").performScrollTo().performClick()
            rule.waitUntil(120000) { holds.size >= 2 }
            assertEquals(listOf(info.bindingId.toString(), null), holds)
            waitForEditor()
            rule.onNodeWithTag("wallpaper-set").performScrollTo().performClick()
            rule.waitUntil(5000) { submitted != null }
            val jpeg = requireNotNull(submitted)
            val output = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            assertEquals(info.width, output.width)
            assertEquals(info.height, output.height)
            assertTrue(Color.blue(output.getPixel(310, 120)) > 230)
        } finally {
            resolver.delete(uri, null, null)
        }
    }

    @Test
    fun photoClockPreviewAndControlsFitPhoneAndWideLayouts() {
        var size by mutableStateOf(390 to 760)
        var night by mutableStateOf(false)
        var font by mutableStateOf(1f)
        var source by mutableStateOf<Uri?>(null)
        val fixture = photo()
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, font)) {
                MicroTechTheme(darkTheme = night) {
                    Surface(Modifier.width(size.first.dp).height(size.second.dp).testTag("capture"),
                        color = androidx.compose.material3.MaterialTheme.colorScheme.background) {
                        WallpaperEditor(info, connected, commands, source, false,
                            choose = { source = fixture }, clear = { source = null })
                    }
                }
            }
        }
        capture("default")
        rule.onNodeWithTag("wallpaper-choose").performScrollTo().performClick()
        waitForEditor()
        val sizes = listOf(320 to 620, 390 to 760, 600 to 840, 760 to 320, 840 to 760)
        for (dimensions in sizes) for (scale in listOf(1f, 1.4f, 2f)) for (dark in listOf(false, true)) {
            rule.runOnIdle {
                size = dimensions
                night = dark
                font = scale
            }
            val preview = rule.onNodeWithTag("wallpaper-preview")
            if (size.first < 680) preview.performScrollTo()
            preview.assertIsDisplayed()
            val id = "${size.first}-$scale-${if (dark) "dark" else "light"}"
            capture("preview-$id")
            rule.onNodeWithTag("wallpaper-set").performScrollTo().assertIsDisplayed()
            rule.onNodeWithTag("wallpaper-restore").performScrollTo().assertIsDisplayed()
            capture("controls-$id")
        }
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("review") != "wallpaper") return
        val folder = File(context.filesDir, "wallpaper-screens").apply { mkdirs() }
        val bitmap = rule.onNodeWithTag("capture").captureToImage().asAndroidBitmap()
        File(folder, "$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }
}
