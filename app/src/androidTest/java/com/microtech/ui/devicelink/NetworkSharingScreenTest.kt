package com.microtech.ui.devicelink

import android.graphics.Bitmap
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.microtech.FailureScreenshot
import com.microtech.link.network.NetworkRoute
import com.microtech.link.stream.StreamInfo
import com.microtech.session.DeviceLinkSessionState
import com.microtech.session.NetworkSharingActions
import com.microtech.session.NetworkSharingState
import com.microtech.session.V1PairingPhase
import com.microtech.session.V1PairingState
import com.microtech.ui.theme.MicroTechTheme
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

internal class TestSharing : NetworkSharingActions {
    val identity = UUID.randomUUID()
    override val state = MutableStateFlow(NetworkSharingState(identity, phone = "Wi-Fi"))
    var changes = 0
    override fun setEnabled(binding: UUID, enabled: Boolean) {
        check(binding == identity)
        ++changes
        state.update { it.copy(enabled = enabled, available = enabled) }
    }
    override fun setAllowMetered(binding: UUID, allowed: Boolean) {
        check(binding == identity)
        ++changes
        state.update { it.copy(allowMetered = allowed) }
    }
    override fun probe(binding: UUID) = Unit
}

class NetworkSharingScreenTest {
    @get:Rule(order = 0) val rule = createComposeRule()
    @get:Rule(order = 1) val screenshot = FailureScreenshot()

    private val sharing = TestSharing()
    private val connected = DeviceLinkSessionState(
        connected = true,
        pairing = V1PairingState(V1PairingPhase.AUTHENTICATED),
        streamInfo = StreamInfo(239, 5),
    )

    @Test
    fun controlsRestoreWithoutResubmissionAndShowTheActualRoute() {
        val restore = StateRestorationTester(rule)
        var device by mutableStateOf(connected)
        var retries = 0
        restore.setContent {
            MicroTechTheme { NetworkSharingScreen(sharing, device) { ++retries } }
        }
        rule.onNodeWithTag("sharing-switch").assertIsOff().performClick()
        rule.onNodeWithTag("sharing-metered").assertIsOn().performClick()
        sharing.state.update { it.copy(phone = "移动网络", metered = true, available = false) }
        rule.onNodeWithText("已暂停，手机正在使用计费网络").performScrollTo().assertIsDisplayed()
        restore.emulateSavedInstanceStateRestore()
        rule.onNodeWithTag("sharing-switch").assertIsOn()
        rule.onNodeWithTag("sharing-metered").assertIsOff()
        assertEquals(2, sharing.changes)
        sharing.state.update {
            it.copy(phone = "Wi-Fi", metered = false, available = true, route = NetworkRoute.PHONE,
                active = true, downloadRate = 24576, downloaded = 10485760)
        }
        rule.onNodeWithText("正在使用手机网络").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("24.0 KiB/s · 累计 10.0 MiB").performScrollTo().assertIsDisplayed()
        sharing.state.update { it.copy(route = NetworkRoute.WIFI, active = false) }
        rule.onNodeWithText("设备使用 Wi-Fi，手机网络备用").performScrollTo().assertIsDisplayed()
        sharing.state.update { it.copy(phone = null, available = false) }
        rule.onNodeWithText("手机暂时无法联网").performScrollTo().assertIsDisplayed()
        device = connected.copy(connected = false)
        rule.onNodeWithTag("sharing-reconnect").performClick()
        assertEquals(1, retries)
        device = connected.copy(streamInfo = StreamInfo(239, 1))
        rule.onNodeWithText("当前设备固件不支持网络共享").assertIsDisplayed()
        rule.onNodeWithTag("sharing-switch").assertDoesNotExist()
    }

    @Test
    fun reviewNetworkStates() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("review") == "network")
        val output = File(instrumentation.targetContext.filesDir, "network-screens").apply { mkdirs() }
        var width by mutableStateOf(390)
        var scale by mutableStateOf(1f)
        var dark by mutableStateOf(false)
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, scale)) {
                MicroTechTheme(darkTheme = dark) {
                    Surface(Modifier.width(width.dp).height(780.dp).testTag("capture"),
                        color = MaterialTheme.colorScheme.background) {
                        NetworkSharingScreen(sharing, connected) {}
                    }
                }
            }
        }
        for (w in listOf(320, 390, 600, 840)) for (font in listOf(1f, 1.4f, 2f)) for (night in listOf(false, true)) {
            rule.runOnIdle {
                width = w
                scale = font
                dark = night
                sharing.state.value = NetworkSharingState(
                    sharing.identity, true, allowMetered = font != 2f, phone = if (font == 2f) "移动网络" else "Wi-Fi",
                    metered = font == 2f, available = font != 2f, active = font == 1f,
                    route = if (font == 1f) NetworkRoute.PHONE else NetworkRoute.WIFI,
                    uploadRate = if (font == 1f) 512 else 0,
                    downloadRate = if (font == 1f) 40701 else 0,
                    uploaded = 31752, downloaded = 13312000,
                )
            }
            rule.onNodeWithTag("sharing-switch").performScrollTo().assertIsDisplayed()
            val image = rule.onNodeWithTag("capture").captureToImage().asAndroidBitmap()
            assertEquals(w, image.width)
            File(output, "sharing-$w-$font-$night.png").outputStream().use {
                assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            rule.onNodeWithTag("sharing-up").performScrollTo().assertIsDisplayed()
        }
    }
}
