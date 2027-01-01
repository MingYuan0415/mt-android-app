package com.microtech.ui.devicelink

import android.content.pm.ApplicationInfo
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ApplicationProvider
import com.microtech.FailureScreenshot
import com.microtech.R
import com.microtech.link.stream.StreamInfo
import com.microtech.session.NetworkSharingActions
import com.microtech.link.v1.Operation
import com.microtech.link.v1.OperationPhase
import com.microtech.session.WifiProvision
import com.microtech.session.ProvisionStage
import com.microtech.link.v1.V1DeviceCandidate
import com.microtech.link.v1.V1OperationRecord
import com.microtech.link.v1.V1PairingFailureReason
import com.microtech.link.v1.V1ScanNetwork
import com.microtech.link.v1.V1WifiStatus
import com.microtech.link.v1.WifiFailure
import com.microtech.link.v1.WifiSecurity
import com.microtech.link.v1.WifiState
import com.microtech.session.DeviceConnectionPhase
import com.microtech.session.DeviceLinkHostState
import com.microtech.session.DeviceLinkSessionState
import com.microtech.session.V1PairingPhase
import com.microtech.session.V1PairingState
import com.microtech.session.WeatherSharing
import com.microtech.session.WeatherUpdate
import com.microtech.session.WifiNetworkSelectionState
import com.microtech.session.WifiScanPhase
import com.microtech.ui.theme.MicroTechTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class DeviceLinkHomeScreenTest {
    private val emptyInput = SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(""))

    @get:Rule(order = 0)
    val composeRule = createComposeRule()

    @get:Rule(order = 1)
    val screenshots = FailureScreenshot { composeRule.onRoot().captureToImage().asAndroidBitmap() }

    private val address = "AA:BB:CC:DD:EE:01"
    private val otherAddress = "AA:BB:CC:DD:EE:02"

    private class TestCallbacks {
        var onOpenHostSettings: () -> Unit = {}
        var onOpenBondSettings: () -> Unit = {}
        var onOpenPairingSettings: () -> Unit = {}
        var onConnect: () -> Unit = {}
        var onConnectDevice: (String) -> Unit = {}
        var onStartDeviceScan: () -> Unit = {}
        var onRefresh: () -> Unit = {}
        var onStartScan: () -> Unit = {}
        var onRetryWeather: () -> Unit = {}
        var onWeatherSharing: (String, Boolean) -> Unit = { _, _ -> }
        var onKeepConnected: (Boolean) -> Unit = {}
        var onDisconnectSession: () -> Unit = {}
        var onConnectWifi: () -> Unit = {}
        var onDisconnectWifi: () -> Unit = {}
        var onForget: () -> Unit = {}
        var onGetOperation: () -> Unit = {}
        var onAckOperation: (Long) -> Unit = {}
        var onProvisionWifi: (String, String, WifiSecurity, Boolean) -> Boolean = { _, _, _, _ -> true }
        var onDismissProvision: () -> Unit = {}
        var onSelectWifiNetwork: (String, WifiSecurity) -> Unit = { _, _ -> }
        var onClearWifiNetworkSelection: () -> Unit = {}
        var onClearError: () -> Unit = {}
    }

    private fun render(
        state: DeviceLinkSessionState,
        hostState: DeviceLinkHostState = DeviceLinkHostState(true, true),
        callbacks: TestCallbacks = TestCallbacks(),
        sharing: NetworkSharingActions? = null,
        current: () -> DeviceLinkSessionState = { state },
    ) {
        composeRule.setContent {
            MicroTechTheme {
                DeviceLinkHomeScreen(
                    state = current(),
                    hostState = hostState,
                    onOpenHostSettings = callbacks.onOpenHostSettings,
                    onOpenBondSettings = callbacks.onOpenBondSettings,
                    onOpenPairingSettings = callbacks.onOpenPairingSettings,
                    onConnect = callbacks.onConnect,
                    onConnectDevice = callbacks.onConnectDevice,
                    onStartDeviceScan = callbacks.onStartDeviceScan,
                    onRefresh = callbacks.onRefresh,
                    sharing = sharing,
                    onStartScan = callbacks.onStartScan,
                    onKeepConnected = callbacks.onKeepConnected,
                    onRetryWeather = callbacks.onRetryWeather,
                    onWeatherSharing = callbacks.onWeatherSharing,
                    onDisconnectSession = callbacks.onDisconnectSession,
                    onConnectWifi = callbacks.onConnectWifi,
                    onDisconnectWifi = callbacks.onDisconnectWifi,
                    onForget = callbacks.onForget,
                    onGetOperation = callbacks.onGetOperation,
                    onAckOperation = callbacks.onAckOperation,
                    onProvisionWifi = callbacks.onProvisionWifi,
                    onDismissProvision = callbacks.onDismissProvision,
                    onSelectWifiNetwork = callbacks.onSelectWifiNetwork,
                    onClearWifiNetworkSelection = callbacks.onClearWifiNetworkSelection,
                    onClearError = callbacks.onClearError,
                )
            }
        }
    }

    private fun connectedState(
        wifi: V1WifiStatus? = V1WifiStatus(WifiState.IDLE, WifiFailure.NONE, byteArrayOf()),
        devices: List<V1DeviceCandidate> = emptyList(),
    ): DeviceLinkSessionState = DeviceLinkSessionState(
        connected = true,
        pairing = V1PairingState(V1PairingPhase.AUTHENTICATED, authorizationId = "original"),
        selectedDeviceAddress = address,
        devices = devices,
        wifi = wifi,
    )

    @Test
    fun unavailableServiceExplainsFailureAndOffersRetry() {
        var retries = 0
        composeRule.setContent {
            MicroTechTheme {
                DeviceLinkApp(
                    session = null,
                    sessionUnavailableMessage = "服务连接中断",
                    onRetrySession = { retries++ },
                )
            }
        }
        composeRule.onNodeWithText("服务连接中断").assertIsDisplayed()
        composeRule.onNodeWithTag("session-retry").performClick()
        assertEquals(1, retries)
    }

    private fun click(tag: String) = composeRule.onNodeWithTag(tag).performScrollTo().performClick()

    private fun manual() {
        click("nav-wifi")
        click("manual")
    }

    private val saved = V1WifiStatus(WifiState.CONNECTED, WifiFailure.NONE, "Home".encodeToByteArray())
    private val home = V1ScanNetwork("Home".encodeToByteArray(), WifiSecurity.PERSONAL, -42)
    private val candidates = listOf(V1DeviceCandidate(address, "Kitchen", -45, false),
        V1DeviceCandidate(otherAddress, "Study", -60, false))

    @Test
    fun oneConfirmationSubmitsAndLeavesNoPasswordFieldOnBack() {
        val calls = mutableListOf<String>()
        render(connectedState(saved), callbacks = TestCallbacks().apply {
            onProvisionWifi = { ssid, password, security, switching ->
                assertTrue(switching)
                assertEquals("password", password)
                assertEquals(WifiSecurity.PERSONAL, security)
                calls += ssid
                true
            }
        })
        click("nav-wifi")
        click("wifi-change")
        click("manual")
        composeRule.onNodeWithTag("wifi-ssid").performTextInput("Studio")
        composeRule.onNodeWithTag("wifi-password").performTextInput("password")
        composeRule.onNodeWithTag("wifi-password").performImeAction()
        assertTrue(calls.isEmpty())
        composeRule.onNodeWithText("更换网络时", substring = true).performScrollTo().assertIsDisplayed()
        click("wifi-submit")
        composeRule.onNodeWithTag("wifi-password").assertDoesNotExist()
        composeRule.onNodeWithTag("back").performClick()
        composeRule.onNodeWithTag("device-screen").assertIsDisplayed()
        assertEquals(listOf("Studio"), calls)
    }

    @Test
    fun replacingPairingOnTheSameDeviceClearsManualCredentials() {
        val snapshot = androidx.compose.runtime.mutableStateOf(connectedState())
        render(snapshot.value) { snapshot.value }
        manual()
        composeRule.onNodeWithTag("wifi-ssid").performTextInput("Studio")
        composeRule.onNodeWithTag("wifi-password").performTextInput("password")
        composeRule.runOnIdle {
            snapshot.value = snapshot.value.copy(pairing = V1PairingState(V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION))
        }
        composeRule.onNodeWithTag("wifi-submit").assertIsNotEnabled()
        composeRule.runOnIdle {
            snapshot.value = connectedState().copy(pairing = V1PairingState(V1PairingPhase.AUTHENTICATED, authorizationId = "new"))
        }
        for (tag in listOf("wifi-ssid", "wifi-password")) {
            composeRule.onNodeWithTag(tag).assert(emptyInput)
        }
    }

    @Test
    fun changedWifiStateKeepsInputUntilSwitchIsConfirmed() {
        val snapshot = androidx.compose.runtime.mutableStateOf(connectedState())
        val attempts = mutableListOf<Boolean>()
        render(snapshot.value, callbacks = TestCallbacks().apply {
            onProvisionWifi = { _, password, _, switching ->
                attempts += switching
                assertEquals("password", password)
                snapshot.value = connectedState(saved)
                switching
            }
        }) { snapshot.value }
        manual()
        composeRule.onNodeWithTag("wifi-ssid").performTextInput("Studio")
        composeRule.onNodeWithTag("wifi-password").performTextInput("password")
        click("wifi-submit")
        composeRule.onNodeWithTag("result").assertDoesNotExist()
        composeRule.onNodeWithText("更换网络时", substring = true).performScrollTo().assertIsDisplayed()
        click("wifi-submit")
        assertEquals(listOf(false, true), attempts)
        composeRule.onNodeWithTag("result").assertIsDisplayed()
    }

    @Test
    fun queuedSwitchKeepsOpenNetworkAndRequiresAnotherTapBeforeSaving() {
        val snapshot = androidx.compose.runtime.mutableStateOf(connectedState())
        val attempts = mutableListOf<Boolean>()
        render(snapshot.value, callbacks = TestCallbacks().apply {
            onProvisionWifi = { ssid, password, security, switching ->
                assertEquals("Studio", ssid)
                assertEquals("", password)
                assertEquals(WifiSecurity.OPEN, security)
                attempts += switching
                snapshot.value = connectedState(saved).copy(provisioning = WifiProvision(
                    ssid, ProvisionStage.CONFIRM_SWITCH, security = security,
                ))
                true
            }
            onDismissProvision = { snapshot.value = snapshot.value.copy(provisioning = null) }
        }) { snapshot.value }
        manual()
        composeRule.onNodeWithTag("wifi-ssid").performTextInput("Studio")
        click("secure-switch")
        click("wifi-submit")
        composeRule.onNodeWithText("尚未保存新网络", substring = true).assertExists()
        click("review-switch")
        composeRule.onNodeWithTag("wifi-password").assertDoesNotExist()
        composeRule.onNodeWithText("更换网络时", substring = true).performScrollTo().assertIsDisplayed()
        assertEquals(listOf(false), attempts)
        click("wifi-submit")
        assertEquals(listOf(false, true), attempts)
    }

    @Test
    fun authenticationRetryKeepsManualNetworkButClearsPassword() {
        val snapshot = androidx.compose.runtime.mutableStateOf(connectedState())
        render(snapshot.value, callbacks = TestCallbacks().apply {
            onProvisionWifi = { ssid, _, _, _ ->
                snapshot.value = snapshot.value.copy(provisioning = WifiProvision(
                    ssid, ProvisionStage.FAILED, failure = WifiFailure.AUTHENTICATION,
                ))
                true
            }
        }) { snapshot.value }
        manual()
        composeRule.onNodeWithTag("wifi-ssid").performTextInput("Studio")
        composeRule.onNodeWithTag("wifi-password").performTextInput("password")
        click("wifi-submit")
        click("edit-password")
        composeRule.onNodeWithTag("wifi-ssid").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("Studio")),
        )
        composeRule.onNodeWithTag("wifi-password").assert(emptyInput).assertIsFocused()
    }

    @Test
    fun passwordIsNeverRestored() {
        val restore = StateRestorationTester(composeRule)
        restore.setContent { MicroTechTheme { Credentials(connectedState(), {}) { _, _, _, _ -> true } } }
        composeRule.onNodeWithTag("wifi-password").performTextInput("password")
        restore.emulateSavedInstanceStateRestore()
        composeRule.onNodeWithTag("wifi-password").assert(emptyInput)
    }

    @Test
    fun switchingToOpenSecurityClearsPassword() {
        render(connectedState())
        manual()
        composeRule.onNodeWithTag("wifi-password").performTextInput("password")
        click("secure-switch")
        composeRule.onNodeWithTag("wifi-password").assertDoesNotExist()
        click("secure-switch")
        composeRule.onNodeWithTag("wifi-password").assert(emptyInput)
    }

    @Test
    fun invalidPasswordCannotSubmit() {
        var calls = 0
        render(connectedState(), callbacks = TestCallbacks().apply { onProvisionWifi = { _, _, _, _ -> calls++; true } })
        manual()
        composeRule.onNodeWithTag("wifi-ssid").performTextInput("Home")
        composeRule.onNodeWithTag("wifi-password").performTextInput("1234")
        click("wifi-submit")
        assertEquals(0, calls)
        composeRule.onNodeWithTag("wifi-password").assertExists()
    }

    @Test
    fun openNetworkSkipsPasswordAndSubmitsEmptyValue() {
        var called = false
        composeRule.setContent {
            Credentials(connectedState().copy(wifiSelection = WifiNetworkSelectionState(
                selectedSsid = "Guest", selectedSecurity = WifiSecurity.OPEN,
            )), {}) { ssid, password, security, switching ->
                assertFalse(switching)
                assertEquals("Guest", ssid)
                assertEquals("", password)
                assertEquals(WifiSecurity.OPEN, security)
                called = true
                true
            }
        }
        composeRule.onNodeWithTag("wifi-password").assertDoesNotExist()
        click("wifi-submit")
        assertTrue(called)
    }

    @Test
    fun networkListScansOnceAndDoesNotRescanOnBack() {
        var scans = 0
        val snapshot = androidx.compose.runtime.mutableStateOf(connectedState())
        render(snapshot.value, callbacks = TestCallbacks().apply {
            onStartScan = {
                scans++
                snapshot.value = snapshot.value.copy(wifiSelection = WifiNetworkSelectionState(phase = WifiScanPhase.COMPLETE))
            }
        }) { snapshot.value }
        manual()
        composeRule.onNodeWithTag("back").performClick()
        composeRule.onAllNodesWithTag("wifi-scan").assertCountEquals(1)
        assertEquals(1, scans)
        composeRule.runOnIdle { snapshot.value = connectedState() }
        composeRule.waitForIdle()
        assertEquals(2, scans)
    }

    @Test
    fun disconnectedWifiHistoryIsReadOnlyAndOffersConnection() {
        render(DeviceLinkSessionState(selectedDeviceAddress = address,
            wifiSelection = WifiNetworkSelectionState(networks = listOf(home))))
        click("nav-wifi")
        composeRule.onNodeWithText("上次扫描结果").assertExists()
        composeRule.onNodeWithTag("wifi-scan").assertDoesNotExist()
        composeRule.onNodeWithTag("reconnect").assertIsEnabled()
    }

    @Test
    fun failedScanKeepsPreviousNetwork() {
        render(connectedState().copy(wifiSelection = WifiNetworkSelectionState(networks = listOf(home),
            phase = WifiScanPhase.FAILED, failure = WifiFailure.TIMEOUT)))
        click("nav-wifi")
        composeRule.onNodeWithText("上次扫描结果").assertExists()
        composeRule.onNodeWithText("Home").assertExists()
    }

    @Test
    fun recoveredNetworksStayReadOnlyAndRejectedScanRequiresManualRetry() {
        val history = WifiNetworkSelectionState(networks = listOf(home))
        val snapshot = androidx.compose.runtime.mutableStateOf(connectedState().copy(wifiSelection = history))
        var scans = 0
        render(snapshot.value, callbacks = TestCallbacks().apply {
            onStartScan = {
                scans++
                snapshot.value = snapshot.value.copy(wifiSelection = history.copy(phase = WifiScanPhase.INTERRUPTED))
            }
        }) { snapshot.value }
        click("nav-wifi")
        composeRule.onNodeWithText("上次扫描结果").assertExists()
        composeRule.onNodeWithTag("network").assertIsNotEnabled()
        composeRule.runOnIdle { snapshot.value = snapshot.value.copy(busy = true) }
        composeRule.waitForIdle()
        composeRule.runOnIdle { snapshot.value = snapshot.value.copy(busy = false) }
        composeRule.waitForIdle()
        assertEquals(1, scans)
        click("wifi-scan")
        assertEquals(2, scans)
    }

    @Test
    fun interruptedScanAllowsRescan() {
        render(connectedState().copy(wifiSelection = WifiNetworkSelectionState(phase = WifiScanPhase.INTERRUPTED)))
        click("nav-wifi")
        composeRule.onNodeWithTag("wifi-scan").assertIsEnabled()
    }

    @Test
    fun settingsRetriesLocationAndPendingRemoval() {
        var attempts = 0
        val state = androidx.compose.runtime.mutableStateOf(connectedState().copy(
            weatherSharing = WeatherSharing.ON, weatherUpdate = WeatherUpdate.NO_FIX))
        render(state.value, callbacks = TestCallbacks().apply { onRetryWeather = { attempts++ } }) { state.value }
        composeRule.onNodeWithTag("nav-settings").performClick()
        click("weather-retry")
        composeRule.runOnIdle { state.value = state.value.copy(weatherUpdate = WeatherUpdate.SYNCING) }
        composeRule.onNodeWithTag("weather-retry").assertDoesNotExist()
        composeRule.runOnIdle { state.value = state.value.copy(weatherSharing = WeatherSharing.CLEAR_PENDING,
            weatherUpdate = WeatherUpdate.FAILED) }
        click("weather-retry")
        assertEquals(2, attempts)
    }

    @Test
    fun addingDeviceStartsOneScanAndConnectsOnlySelectedDevice() {
        val connected = mutableListOf<String>()
        var scans = 0
        render(DeviceLinkSessionState(devices = candidates), callbacks = TestCallbacks().apply {
            onStartDeviceScan = { scans++ }
            onConnectDevice = { connected += it }
        })
        click("add-device")
        composeRule.onNodeWithText("Kitchen").assertExists()
        composeRule.onNodeWithText(address, substring = true).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Study").performScrollTo().performClick()
        assertEquals(listOf(otherAddress), connected)
        assertEquals(1, scans)
    }

    @Test
    fun switchingDeviceRequiresConfirmation() {
        val connected = mutableListOf<String>()
        render(connectedState(devices = candidates), callbacks = TestCallbacks().apply {
            onConnectDevice = { connected += it }
        })
        click("device-switcher")
        composeRule.onNodeWithText("Study").performScrollTo().performClick()
        composeRule.onNodeWithTag("cancel").performClick()
        assertTrue(connected.isEmpty())
        composeRule.onNodeWithText("Study").performScrollTo().performClick()
        composeRule.onNodeWithTag("confirm").performClick()
        assertEquals(listOf(otherAddress), connected)
    }

    @Test
    fun switchingWaitsForTheSelectedDeviceBeforeStartingSetup() {
        val snapshot = androidx.compose.runtime.mutableStateOf(connectedState(devices = candidates))
        val scanned = mutableListOf<String?>()
        render(snapshot.value, callbacks = TestCallbacks().apply {
            onStartScan = { scanned += snapshot.value.selectedDeviceAddress }
        }) { snapshot.value }
        click("device-switcher")
        composeRule.onNodeWithText("Study").performScrollTo().performClick()
        composeRule.onNodeWithTag("confirm").performClick()
        composeRule.onNodeWithTag("device-screen").assertIsDisplayed()
        assertTrue(scanned.isEmpty())
        composeRule.runOnIdle { snapshot.value = snapshot.value.copy(selectedDeviceAddress = otherAddress) }
        composeRule.onNodeWithTag("networks").assertIsDisplayed()
        assertEquals(listOf(otherAddress), scanned)
    }

    @Test
    fun newlyPairedNetworkPeerOffersBothRoutesOnHome() {
        val device = androidx.compose.runtime.mutableStateOf(DeviceLinkSessionState(devices = candidates))
        val actions = TestSharing()
        var scans = 0
        render(device.value, callbacks = TestCallbacks().apply { onStartScan = { ++scans } },
            sharing = actions) { device.value }
        click("add-device")
        composeRule.onNodeWithText("Kitchen").performScrollTo().performClick()
        composeRule.runOnIdle { device.value = connectedState().copy(streamInfo = StreamInfo(239, 5)) }
        composeRule.onNodeWithTag("nav-wifi").performScrollTo().assertIsDisplayed()
        click("nav-sharing")
        click("sharing-switch")
        assertTrue(actions.state.value.enabled)
        composeRule.onNodeWithTag("back").performClick()
        composeRule.onNodeWithTag("nav-files").assertExists()
        composeRule.onNodeWithTag("nav-wallpaper").assertDoesNotExist()
        composeRule.runOnIdle { device.value = connectedState().copy(streamInfo = StreamInfo(239, 21)) }
        click("nav-wallpaper")
        composeRule.onNodeWithTag("wallpaper-offline").assertExists()
        assertEquals(0, scans)
    }

    @Test
    fun connectedHomeOnlyOffersNetworkSetup() {
        render(connectedState())
        composeRule.onNodeWithTag("connect").assertDoesNotExist()
        composeRule.onNodeWithTag("nav-wifi").assertIsEnabled()
        composeRule.onNodeWithTag("nav-sharing").assertDoesNotExist()
    }

    @Test
    fun pairingDelegatesToSystem() {
        var opened = false
        render(DeviceLinkSessionState(selectedDeviceAddress = address,
            connectionPhase = DeviceConnectionPhase.WAITING_FOR_SYSTEM_CONFIRMATION,
            pairing = V1PairingState(V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION)),
            callbacks = TestCallbacks().apply { onOpenPairingSettings = { opened = true } })
        click("pairing-settings")
        assertTrue(opened)
        composeRule.onNodeWithTag("confirm").assertDoesNotExist()
    }

    @Test
    fun staleBondRequiresExplicitReplacement() {
        var opened = false
        render(DeviceLinkSessionState(selectedDeviceAddress = address, connectionPhase = DeviceConnectionPhase.FAILED,
            pairing = V1PairingState(phase = V1PairingPhase.FAILED, failureReason = V1PairingFailureReason.STALE_BOND)),
            callbacks = TestCallbacks().apply { onOpenBondSettings = { opened = true } })
        click("recover-bond")
        assertFalse(opened)
        composeRule.onNodeWithTag("confirm").performClick()
        assertTrue(opened)
    }

    @Test
    fun permissionIsRequestedOnlyOnAdd() {
        var calls = 0
        render(DeviceLinkSessionState(), DeviceLinkHostState(false, false),
            TestCallbacks().apply { onOpenHostSettings = { calls++ } })
        composeRule.onNodeWithTag("add-device").assertExists()
        assertEquals(0, calls)
        click("add-device")
        assertEquals(1, calls)
        composeRule.onNodeWithTag("host-gate").assertIsDisplayed()
    }

    @Test
    fun rejectedPermissionOffersSettings() {
        var calls = 0
        render(DeviceLinkSessionState(), DeviceLinkHostState(false, false, true),
            TestCallbacks().apply { onOpenHostSettings = { calls++ } })
        click("add-device")
        assertEquals(0, calls)
        click("host-settings-action")
        assertEquals(1, calls)
    }

    @Test
    fun wifiFailureBannerSeparatesRejectionFromTerminalFailureWithoutRawDiagnostics() {
        val snapshot = androidx.compose.runtime.mutableStateOf(connectedState().copy(
            error = "private diagnostic", wifiProblem = com.microtech.session.WifiProblem.Rejected(
                Operation.SCAN, com.microtech.link.v1.V1Status.INTERNAL)))
        render(snapshot.value) { snapshot.value }
        composeRule.onNodeWithText("设备未受理“扫描网络”，设备内部错误").assertIsDisplayed()
        composeRule.onNodeWithText("private diagnostic").assertDoesNotExist()
        composeRule.runOnIdle { snapshot.value = snapshot.value.copy(error = null,
            wifiProblem = com.microtech.session.WifiProblem.Failed(Operation.DISCONNECT, WifiFailure.RADIO)) }
        composeRule.onNodeWithText("“断开 Wi-Fi”失败，设备无线模块异常").assertIsDisplayed()
    }

    @Test
    fun errorBannerDismissesThroughCallback() {
        var cleared = false
        render(DeviceLinkSessionState(error = "error"), callbacks = TestCallbacks().apply { onClearError = { cleared = true } })
        composeRule.onNodeWithTag("dismiss-error").performClick()
        assertTrue(cleared)
    }

    @Test
    fun whitespaceOnlyNetworkNameRemainsSelectableAndUnchanged() {
        val spaces = "  "
        val network = V1ScanNetwork(spaces.encodeToByteArray(), WifiSecurity.OPEN, -45)
        val snapshot = androidx.compose.runtime.mutableStateOf(connectedState().copy(
            wifiSelection = WifiNetworkSelectionState(networks = listOf(network), phase = WifiScanPhase.COMPLETE),
        ))
        var sent: String? = null
        render(snapshot.value, callbacks = TestCallbacks().apply {
            onSelectWifiNetwork = { ssid, security ->
                snapshot.value = snapshot.value.copy(wifiSelection = snapshot.value.wifiSelection.copy(
                    selectedSsid = ssid, selectedSecurity = security,
                ))
            }
            onProvisionWifi = { ssid, _, _, _ -> sent = ssid; true }
        }) { snapshot.value }
        click("nav-wifi")
        composeRule.onNodeWithText("空白网络名（2 个字符）").performScrollTo().performClick()
        click("wifi-submit")
        assertEquals(spaces, sent)
    }

    @Test
    fun clearingAllNetworksRequiresConfirmation() {
        var count = 0
        render(connectedState(saved), callbacks = TestCallbacks().apply { onForget = { count++ } })
        click("nav-wifi")
        click("forget")
        composeRule.onNodeWithText("所有已保存", substring = true).assertExists()
        assertEquals(0, count)
        composeRule.onNodeWithTag("cancel").performClick()
        assertEquals(0, count)
        click("forget")
        composeRule.onNodeWithTag("confirm").performClick()
        assertEquals(1, count)
    }

    @Test
    fun keepConnectedIsHiddenWithoutConnection() {
        render(DeviceLinkSessionState())
        composeRule.onNodeWithTag("nav-settings").performClick()
        composeRule.onNodeWithTag("keep-connected-switch").assertDoesNotExist()
    }

    @Test
    fun weatherConsentCanBeDeclinedEnabledAndRevokedOffline() {
        val snapshot = androidx.compose.runtime.mutableStateOf(connectedState(saved).copy(weatherSharing = WeatherSharing.ASK))
        val choices = mutableListOf<Boolean>()
        render(snapshot.value, callbacks = TestCallbacks().apply {
            onWeatherSharing = { device, enabled ->
                assertEquals(address, device)
                choices.add(enabled)
                snapshot.value = snapshot.value.copy(weatherSharing = when {
                    enabled -> WeatherSharing.ON
                    snapshot.value.connected -> WeatherSharing.OFF
                    else -> WeatherSharing.CLEAR_PENDING
                })
            }
        }) { snapshot.value }
        composeRule.onNodeWithTag("weather-decline").performClick()
        composeRule.onNodeWithTag("nav-settings").performClick()
        click("weather-switch")
        composeRule.onNodeWithTag("weather-allow").performClick()
        composeRule.runOnIdle { snapshot.value = snapshot.value.copy(weatherUpdate = WeatherUpdate.SYNCED) }
        composeRule.onNodeWithText("位置已保存在设备上", substring = true).assertExists()
        composeRule.runOnIdle { snapshot.value = snapshot.value.copy(connected = false) }
        click("weather-switch")
        composeRule.onNodeWithText("下次连接时清除位置", substring = true).assertExists()
        assertEquals(listOf(false, true, false), choices)
    }

    @Test
    fun reconnectShowsRecoveryAndAllowsDisablingKeepWhileOffline() {
        val recovery = DeviceLinkSessionState(
            selectedDeviceAddress = address,
            selectedDeviceName = "MicroTech",
            hostReady = true,
            keepConnected = true,
            reconnecting = true,
            connectionPhase = DeviceConnectionPhase.FAILED,
            recoveryError = "设备暂时不可用",
        )
        var keep = true
        render(recovery, callbacks = TestCallbacks().apply { onKeepConnected = { keep = it } })
        composeRule.onNodeWithText("正在恢复连接").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("dismiss-error").assertDoesNotExist()
        composeRule.onNodeWithTag("nav-settings").performClick()
        composeRule.onNodeWithTag("keep-connected-switch").performScrollTo().assertIsEnabled()
        click("diagnostics")
        composeRule.onNodeWithText("正在恢复连接").assertExists()
        composeRule.onNodeWithText("设备暂时不可用").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("back").performClick()
        click("keep-connected-switch")
        assertFalse(keep)
    }

    @Test
    fun keepConnectedUpdatesThroughSettings() {
        var keep = false
        render(connectedState(), callbacks = TestCallbacks().apply { onKeepConnected = { keep = it } })
        composeRule.onNodeWithTag("nav-settings").performClick()
        click("keep-connected-switch")
        assertTrue(keep)
    }

    @Test
    fun activeOperationAllowsDiagnosticsAndBlocksNewScan() {
        var queries = 0
        render(connectedState().copy(pendingOperationId = 7), callbacks = TestCallbacks().apply { onGetOperation = { queries++ } })
        composeRule.onNodeWithTag("nav-wifi").assertIsNotEnabled()
        composeRule.onNodeWithTag("nav-settings").performClick()
        click("diagnostics")
        click("query-operation")
        assertEquals(1, queries)
    }

    @Test
    fun manualQueryIsAvailableOnHome() {
        var queries = 0
        render(connectedState().copy(recoveryRequired = true), callbacks = TestCallbacks().apply { onGetOperation = { queries++ } })
        click("wifi-recover")
        assertEquals(1, queries)
    }

    @Test
    fun disconnectedDiagnosticsAreReadOnly() {
        render(DeviceLinkSessionState())
        composeRule.onNodeWithTag("nav-settings").performClick()
        click("diagnostics")
        composeRule.onNodeWithTag("refresh").assertIsNotEnabled()
        composeRule.onNodeWithTag("query-operation").assertIsNotEnabled()
    }

    @Test
    fun terminalRecordShowsAck() {
        render(connectedState().copy(operation = V1OperationRecord(7, Operation.CONNECT,
            OperationPhase.SUCCEEDED, WifiFailure.NONE, emptyList())))
        composeRule.onNodeWithTag("nav-settings").performClick()
        click("diagnostics")
        composeRule.onNodeWithTag("ack-operation").assertIsEnabled()
    }

    @Test
    fun fallbackNeverClaimsTargetSuccess() {
        render(connectedState(saved).copy(provisioning = WifiProvision("Studio", ProvisionStage.OTHER_NETWORK)))
        click("nav-wifi")
        composeRule.onNodeWithText("设备连上了其他网络").assertExists()
        composeRule.onNodeWithText("设备已连接 Wi-Fi").assertDoesNotExist()
    }

    @Test
    fun resultRecoveryQueriesWithoutSettings() {
        var calls = 0
        composeRule.setContent {
            ProvisionResult(connectedState().copy(recoveryRequired = true,
                provisioning = WifiProvision("Home", ProvisionStage.SAVING)), {}, { calls++ }, {}, {}, {})
        }
        click("wifi-recover")
        assertEquals(1, calls)
    }

    @Test
    fun firstPairingContinuesIntoWifiAndReturnsHome() {
        val snapshot = androidx.compose.runtime.mutableStateOf(DeviceLinkSessionState(devices = candidates))
        var scans = 0
        val callbacks = TestCallbacks().apply {
            onConnectDevice = { snapshot.value = connectedState(devices = candidates) }
            onStartScan = {
                scans++
                snapshot.value = snapshot.value.copy(wifiSelection = WifiNetworkSelectionState(
                    networks = listOf(home, V1ScanNetwork("Studio".encodeToByteArray(), WifiSecurity.PERSONAL, -64),
                        V1ScanNetwork("Guest".encodeToByteArray(), WifiSecurity.OPEN, -72)), phase = WifiScanPhase.COMPLETE,
                ))
            }
            onSelectWifiNetwork = { ssid, security ->
                snapshot.value = snapshot.value.copy(wifiSelection = snapshot.value.wifiSelection.copy(
                    selectedSsid = ssid, selectedSecurity = security))
            }
            onProvisionWifi = { ssid, _, _, switching ->
                assertFalse(switching)
                snapshot.value = snapshot.value.copy(provisioning = WifiProvision(ssid, ProvisionStage.SAVING))
                true
            }
        }
        render(snapshot.value, callbacks = callbacks) { snapshot.value }
        click("add-device")
        composeRule.onNodeWithText("Kitchen").performScrollTo().performClick()
        composeRule.onNodeWithTag("networks").assertExists()
        composeRule.onNodeWithText("Home").performScrollTo().performClick()
        composeRule.onNodeWithTag("wifi-ssid").assertDoesNotExist()
        composeRule.onNodeWithTag("wifi-password").performTextInput("password")
        click("wifi-submit")
        composeRule.onNodeWithText("正在保存网络配置").assertExists()
        composeRule.onNodeWithTag("back").performClick()
        composeRule.onNodeWithText("查看连接进度").assertExists()
        click("nav-wifi")
        composeRule.runOnIdle {
            snapshot.value = snapshot.value.copy(wifi = saved, provisioning = WifiProvision("Home", ProvisionStage.CONNECTED))
        }
        click("done")
        composeRule.runOnIdle { snapshot.value = snapshot.value.copy(provisioning = null) }
        composeRule.onNodeWithTag("device-screen").assertExists()
        composeRule.onNodeWithText("已连接 · 已保存网络 Home").assertExists()
        assertEquals(1, scans)
    }

    @Test
    fun appDisablesBackupAndPackagesExtractionRules() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertFalse(context.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP != 0)
        val parser = context.resources.getXml(R.xml.data_extraction_rules)
        val names = buildList {
            while (parser.eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == org.xmlpull.v1.XmlPullParser.START_TAG) add(parser.name)
                parser.next()
            }
        }
        assertTrue(names.contains("cloud-backup"))
        assertTrue(names.contains("device-transfer"))

        val domainParser = context.resources.getXml(R.xml.data_extraction_rules)
        val domains = buildList {
            while (domainParser.eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (domainParser.eventType == org.xmlpull.v1.XmlPullParser.START_TAG &&
                    domainParser.name == "exclude"
                ) {
                    add(domainParser.getAttributeValue(null, "domain"))
                }
                domainParser.next()
            }
        }
        setOf(
            "root",
            "file",
            "database",
            "sharedpref",
            "external",
            "device_root",
            "device_file",
            "device_database",
            "device_sharedpref",
        ).forEach { domain -> assertEquals(2, domains.count { it == domain }) }
    }
}
