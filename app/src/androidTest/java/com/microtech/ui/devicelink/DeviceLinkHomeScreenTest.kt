package com.microtech.ui.devicelink

import android.content.pm.ApplicationInfo
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ApplicationProvider
import com.microtech.FailureScreenshot
import com.microtech.R
import com.microtech.link.v1.Operation
import com.microtech.link.v1.OperationPhase
import com.microtech.link.v1.ScanCompleteResult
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
        var onKeepConnected: (Boolean) -> Unit = {}
        var onDisconnectSession: () -> Unit = {}
        var onConnectWifi: () -> Unit = {}
        var onDisconnectWifi: () -> Unit = {}
        var onForget: () -> Unit = {}
        var onGetOperation: () -> Unit = {}
        var onAckOperation: (Long) -> Unit = {}
        var onSetCredentials: (String, String, WifiSecurity) -> Unit = { _, _, _ -> }
        var onSelectWifiNetwork: (String, WifiSecurity) -> Unit = { _, _ -> }
        var onClearWifiNetworkSelection: () -> Unit = {}
        var onClearError: () -> Unit = {}
    }

    private fun render(
        state: DeviceLinkSessionState,
        hostState: DeviceLinkHostState = DeviceLinkHostState(true, true),
        callbacks: TestCallbacks = TestCallbacks(),
    ) {
        composeRule.setContent {
            MicroTechTheme {
                DeviceLinkHomeScreen(
                    state = state,
                    hostState = hostState,
                    onOpenHostSettings = callbacks.onOpenHostSettings,
                    onOpenBondSettings = callbacks.onOpenBondSettings,
                    onOpenPairingSettings = callbacks.onOpenPairingSettings,
                    onConnect = callbacks.onConnect,
                    onConnectDevice = callbacks.onConnectDevice,
                    onStartDeviceScan = callbacks.onStartDeviceScan,
                    onRefresh = callbacks.onRefresh,
                    onStartScan = callbacks.onStartScan,
                    onKeepConnected = callbacks.onKeepConnected,
                    onDisconnectSession = callbacks.onDisconnectSession,
                    onConnectWifi = callbacks.onConnectWifi,
                    onDisconnectWifi = callbacks.onDisconnectWifi,
                    onForget = callbacks.onForget,
                    onGetOperation = callbacks.onGetOperation,
                    onAckOperation = callbacks.onAckOperation,
                    onSetCredentials = callbacks.onSetCredentials,
                    onSelectWifiNetwork = callbacks.onSelectWifiNetwork,
                    onClearWifiNetworkSelection = callbacks.onClearWifiNetworkSelection,
                    onClearError = callbacks.onClearError,
                )
            }
        }
    }

    private fun connectedState(
        wifi: V1WifiStatus? = null,
        devices: List<V1DeviceCandidate> = emptyList(),
    ): DeviceLinkSessionState = DeviceLinkSessionState(
        connected = true,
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

    @Test
    fun passwordIsClearedImmediatelyAfterSubmission() {
        var submittedPassword: String? = null
        val callbacks = TestCallbacks().apply {
            onSetCredentials = { _, password, _ -> submittedPassword = password }
        }
        render(state = connectedState(), callbacks = callbacks)

        composeRule.onNodeWithTag("nav-wifi").performClick()
        composeRule.onNodeWithTag("wifi-ssid").performScrollTo().performTextInput("Home")
        composeRule.onNodeWithTag("wifi-password").performScrollTo().performTextInput("password")
        composeRule.onNodeWithTag("wifi-save").performScrollTo().performClick()

        assertEquals("password", submittedPassword)
        composeRule.onNodeWithTag("wifi-password").assert(emptyInput)
    }

    @Test
    fun credentialsAreNotRestoredFromSavedInstanceState() {
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent {
            MicroTechTheme {
                DeviceLinkHomeScreen(
                    state = connectedState(),
                    hostState = DeviceLinkHostState(true, true),
                    onOpenHostSettings = {},
                    onOpenBondSettings = {},
                    onConnect = {},
                    onConnectDevice = {},
                    onRefresh = {},
                    onStartScan = {},
                    onConnectWifi = {},
                    onDisconnectWifi = {},
                    onForget = {},
                    onGetOperation = {},
                    onAckOperation = {},
                    onSetCredentials = { _, _, _ -> },
                    onClearError = {},
                )
            }
        }
        composeRule.onNodeWithTag("nav-wifi").performClick()
        composeRule.onNodeWithTag("wifi-ssid").performScrollTo().performTextInput("Private network")
        composeRule.onNodeWithTag("wifi-password").performScrollTo().performTextInput("password")

        restoration.emulateSavedInstanceStateRestore()

        if (composeRule.onAllNodesWithTag("wifi-ssid").fetchSemanticsNodes().isEmpty()) {
            composeRule.onNodeWithTag("nav-wifi").performClick()
        }
        composeRule.onNodeWithTag("wifi-ssid").assert(emptyInput)
        composeRule.onNodeWithTag("wifi-password").assert(emptyInput)
    }

    @Test
    fun switchingToOpenSecurityClearsHiddenPassword() {
        render(state = connectedState())
        composeRule.onNodeWithTag("nav-wifi").performClick()
        composeRule.onNodeWithTag("wifi-password").performScrollTo().performTextInput("password")

        composeRule.onNodeWithTag("wifi-security-open").performScrollTo().performClick()
        composeRule.onNodeWithTag("wifi-security-personal").performScrollTo().performClick()

        composeRule.onNodeWithTag("wifi-password").assert(emptyInput)
    }

    @Test
    fun wifiScreenHasOneScanEntry() {
        render(state = connectedState())
        composeRule.onNodeWithTag("nav-wifi").performClick()
        composeRule.onAllNodesWithTag("wifi-scan").assertCountEquals(1)
    }

    @Test
    fun disconnectedWifiHistoryIsReadOnlyAndOffersConnection() {
        render(
            state = DeviceLinkSessionState(
                lastScan = ScanCompleteResult(7, WifiFailure.NONE, emptyList()),
            ),
        )
        composeRule.onNodeWithTag("nav-wifi").performClick()

        composeRule.onNodeWithTag("connect-device-from-wifi").assertIsDisplayed()
        composeRule.onNodeWithText("上次扫描结果（可能已过期）").assertIsDisplayed()

        composeRule.onNodeWithTag("nav-settings").performClick()
        composeRule.onNodeWithTag("query-operation").assertIsNotEnabled()
        composeRule.onNodeWithTag("refresh-status").assertIsNotEnabled()
    }

    @Test
    fun failedWifiScanShowsPreviousResults() {
        render(
            state = connectedState().copy(
                wifiSelection = WifiNetworkSelectionState(
                    networks = listOf(
                        V1ScanNetwork("Home".encodeToByteArray(), WifiSecurity.PERSONAL, -42),
                    ),
                    phase = WifiScanPhase.FAILED,
                    failure = WifiFailure.TIMEOUT,
                ),
            ),
        )
        composeRule.onNodeWithTag("nav-wifi").performClick()

        composeRule.onNodeWithText("上次扫描结果（可能已过期）").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Home", substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun multipleCandidatesAreVisibleAndSelectable() {
        var connectedAddress: String? = null
        val callbacks = TestCallbacks().apply {
            onConnectDevice = { connectedAddress = it }
        }
        render(
            state = DeviceLinkSessionState(
                devices = listOf(
                    V1DeviceCandidate(address, "Kitchen", -41, true),
                    V1DeviceCandidate(otherAddress, "Office", -62, false),
                ),
            ),
            callbacks = callbacks,
        )

        composeRule.onNodeWithTag("device-switcher").performClick()
        composeRule.onNodeWithText("Kitchen").assertIsDisplayed()
        composeRule.onNodeWithText("Office").assertIsDisplayed()
        composeRule.onNodeWithTag("device-candidate-$otherAddress").performClick()

        assertEquals(otherAddress, connectedAddress)
    }

    @Test
    fun tappingDeviceStartsConnectionImmediately() {
        var connectCount = 0
        val callbacks = TestCallbacks().apply {
            onConnectDevice = { connectCount += 1 }
        }
        render(
            state = DeviceLinkSessionState(
                devices = listOf(V1DeviceCandidate(address, "Kitchen", -41, true)),
            ),
            callbacks = callbacks,
        )

        composeRule.onNodeWithTag("device-switcher").performClick()
        composeRule.onNodeWithTag("device-candidate-$address").performClick()

        assertEquals(1, connectCount)
    }

    @Test
    fun connectedDashboardDoesNotOfferAnotherConnectAction() {
        render(
            state = DeviceLinkSessionState(
                connected = true,
                selectedDeviceAddress = address,
            ),
        )
        composeRule.onNodeWithText("已连接").assertIsDisplayed()
        composeRule.onNodeWithText("管理 Wi-Fi").assertIsDisplayed()
        composeRule.onAllNodesWithText("连接设备").assertCountEquals(0)
    }

    @Test
    fun pairingPanelDelegatesToSystemSettingsWithoutAppConfirmation() {
        var pairingSettingsOpened = false
        val callbacks = TestCallbacks().apply {
            onOpenPairingSettings = { pairingSettingsOpened = true }
        }
        render(
            state = DeviceLinkSessionState(
                selectedDeviceAddress = address,
                connectionPhase = DeviceConnectionPhase.WAITING_FOR_SYSTEM_CONFIRMATION,
                pairing = V1PairingState(V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION),
            ),
            callbacks = callbacks,
        )

        composeRule.onNodeWithTag("pairing-settings-action").performScrollTo().performClick()

        assertTrue(pairingSettingsOpened)
        composeRule.onAllNodesWithText("确认").assertCountEquals(0)
        composeRule.onAllNodesWithText("拒绝").assertCountEquals(0)
    }

    @Test
    fun staleBondFailureShowsSpecificDiagnosisAndSettingsAction() {
        var bondSettingsOpened = false
        val callbacks = TestCallbacks().apply {
            onOpenBondSettings = { bondSettingsOpened = true }
        }
        render(
            state = DeviceLinkSessionState(
                selectedDeviceAddress = address,
                connectionPhase = DeviceConnectionPhase.FAILED,
                pairing = V1PairingState(
                    phase = V1PairingPhase.FAILED,
                    failureReason = V1PairingFailureReason.STALE_BOND,
                    error = "现有 Bluetooth 绑定无法通过认证",
                ),
            ),
            callbacks = callbacks,
        )

        composeRule.onNodeWithText("现有 Bluetooth 绑定无法通过认证", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithTag("pairing-settings-action").performScrollTo().performClick()
        assertTrue(bondSettingsOpened)
    }

    @Test
    fun hostGateShowsSettingsAction() {
        var settingsOpened = false
        val callbacks = TestCallbacks().apply {
            onOpenHostSettings = { settingsOpened = true }
        }
        render(
            state = DeviceLinkSessionState(),
            hostState = DeviceLinkHostState(
                bluetoothPermissionGranted = false,
                bluetoothEnabled = false,
                shouldOpenPermissionSettings = true,
            ),
            callbacks = callbacks,
        )

        composeRule.onNodeWithTag("host-gate").assertIsDisplayed()
        composeRule.onNodeWithText("需要蓝牙权限").assertIsDisplayed()
        composeRule.onNodeWithText("打开应用设置").performClick()
        assertTrue(settingsOpened)
    }

    @Test
    fun errorBannerDismissesThroughCallback() {
        var dismissed = false
        val callbacks = TestCallbacks().apply {
            onClearError = { dismissed = true }
        }
        render(
            state = DeviceLinkSessionState(error = "测试错误"),
            callbacks = callbacks,
        )

        composeRule.onNodeWithTag("error-banner").assertIsDisplayed()
        composeRule.onNodeWithText("测试错误").assertIsDisplayed()
        composeRule.onNodeWithTag("error-dismiss").performClick()
        assertTrue(dismissed)
    }

    @Test
    fun switchingDeviceRequiresConfirmation() {
        var connectedAddress: String? = null
        val callbacks = TestCallbacks().apply {
            onConnectDevice = { connectedAddress = it }
        }
        render(
            state = DeviceLinkSessionState(
                connected = true,
                selectedDeviceAddress = address,
                devices = listOf(
                    V1DeviceCandidate(address, "Kitchen", -41, true),
                    V1DeviceCandidate(otherAddress, "Office", -62, false),
                ),
            ),
            callbacks = callbacks,
        )

        composeRule.onNodeWithTag("device-switcher").performClick()
        composeRule.onNodeWithTag("device-candidate-$otherAddress").performClick()
        composeRule.onNodeWithTag("confirm-dialog").assertIsDisplayed()
        composeRule.onNodeWithText("已提交的设备操作可能继续执行", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("dialog-cancel").performClick()
        assertEquals(null, connectedAddress)

        composeRule.onNodeWithTag("device-candidate-$otherAddress").performClick()
        composeRule.onNodeWithTag("confirm-action").performClick()
        assertEquals(otherAddress, connectedAddress)
    }

    @Test
    fun forgetNetworkRequiresConfirmation() {
        var forgetCount = 0
        val callbacks = TestCallbacks().apply {
            onForget = { forgetCount += 1 }
        }
        render(
            state = connectedState(
                wifi = V1WifiStatus(WifiState.CONNECTED, WifiFailure.NONE, "Home".encodeToByteArray()),
            ),
            callbacks = callbacks,
        )
        composeRule.onNodeWithTag("nav-wifi").performClick()
        composeRule.onNodeWithTag("wifi-forget").performScrollTo().performClick()
        composeRule.onNodeWithTag("confirm-dialog").assertIsDisplayed()
        assertEquals(0, forgetCount)

        composeRule.onNodeWithTag("confirm-action").performClick()
        assertEquals(1, forgetCount)
    }

    @Test
    fun keepConnectedSwitchIsOnlyShownWhileConnected() {
        render(state = DeviceLinkSessionState())
        composeRule.onAllNodesWithTag("keep-connected-switch").assertCountEquals(0)
    }

    @Test
    fun keepConnectedSwitchUpdatesWhenConnected() {
        var keepConnected: Boolean? = null
        val callbacks = TestCallbacks().apply {
            onKeepConnected = { keepConnected = it }
        }
        render(state = connectedState(), callbacks = callbacks)

        composeRule.onNodeWithTag("keep-connected-switch").assertIsEnabled().performClick()
        assertEquals(true, keepConnected)
    }

    @Test
    fun openingPickerFromFindDeviceStartsScan() {
        var scanCount = 0
        val callbacks = TestCallbacks().apply {
            onStartDeviceScan = { scanCount += 1 }
        }
        render(state = DeviceLinkSessionState(), callbacks = callbacks)

        composeRule.onNodeWithTag("primary-action").performClick()

        composeRule.onNodeWithTag("device-picker").assertIsDisplayed()
        assertEquals(1, scanCount)
    }

    @Test
    fun openingPickerFromDeviceSwitcherDoesNotAutoScan() {
        var scanCount = 0
        val callbacks = TestCallbacks().apply {
            onStartDeviceScan = { scanCount += 1 }
        }
        render(state = DeviceLinkSessionState(), callbacks = callbacks)

        composeRule.onNodeWithTag("device-switcher").performClick()

        composeRule.onNodeWithTag("device-picker").assertIsDisplayed()
        assertEquals(0, scanCount)
    }

    @Test
    fun pairingNoticeIsVisibleOnWifiAndNavigatesToDevice() {
        render(
            state = DeviceLinkSessionState(
                selectedDeviceAddress = address,
                connectionPhase = DeviceConnectionPhase.WAITING_FOR_SYSTEM_CONFIRMATION,
                pairing = V1PairingState(V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION),
            ),
        )
        composeRule.onNodeWithTag("nav-wifi").performClick()

        composeRule.onNodeWithTag("pairing-notice").assertIsDisplayed()
        composeRule.onNodeWithText("查看").performClick()
        composeRule.onNodeWithTag("connection-hero").assertIsDisplayed()
    }

    @Test
    fun activeOperationAllowsDiagnosticsButBlocksNewScan() {
        var queries = 0
        render(
            connectedState().copy(
                pendingOperationId = 7L,
                operation = V1OperationRecord(7, Operation.SCAN, OperationPhase.ACTIVE, WifiFailure.NONE, emptyList()),
            ),
            callbacks = TestCallbacks().apply { onGetOperation = { queries++ } },
        )
        composeRule.onNodeWithTag("nav-wifi").performClick()
        composeRule.onNodeWithTag("wifi-scan").assertIsNotEnabled()
        composeRule.onNodeWithTag("nav-settings").performClick()
        composeRule.onNodeWithTag("refresh-status").assertIsEnabled()
        composeRule.onNodeWithTag("query-operation").performScrollTo().assertIsEnabled().performClick()
        assertEquals(1, queries)
        composeRule.onAllNodesWithTag("ack-operation").assertCountEquals(0)
    }

    @Test
    fun interruptedScanAllowsRescan() {
        render(connectedState().copy(wifiSelection = WifiNetworkSelectionState(phase = WifiScanPhase.INTERRUPTED)))
        composeRule.onNodeWithTag("nav-wifi").performClick()
        composeRule.onNodeWithText("扫描已中断，请重新扫描。").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("wifi-scan").assertIsEnabled()
    }

    @Test
    fun unresolvedOperationLinksToManualQuery() {
        render(connectedState().copy(recoveryRequired = true, pendingOperationId = 7))
        composeRule.onNodeWithTag("nav-wifi").performClick()
        composeRule.onNodeWithTag("wifi-recover").performScrollTo().performClick()
        composeRule.onNodeWithTag("query-operation").assertIsEnabled()
    }

    @Test
    fun settingsDiagnosticsAreDisabledWithoutConnection() {
        render(state = DeviceLinkSessionState())
        composeRule.onNodeWithTag("nav-settings").performClick()

        composeRule.onNodeWithTag("refresh-status").assertIsNotEnabled()
        composeRule.onNodeWithTag("query-operation").assertIsNotEnabled()
        composeRule.onAllNodesWithTag("ack-operation").assertCountEquals(0)
    }

    @Test
    fun settingsShowsOperationActionsWhenConnectedAndTerminalRecordExists() {
        render(
            state = connectedState().copy(
                operation = V1OperationRecord(
                    operationId = 7L,
                    operation = Operation.CONNECT,
                    phase = OperationPhase.SUCCEEDED,
                    failure = WifiFailure.NONE,
                    networks = emptyList(),
                ),
            ),
        )
        composeRule.onNodeWithTag("nav-settings").performClick()

        composeRule.onNodeWithTag("refresh-status").assertIsEnabled()
        composeRule.onNodeWithTag("query-operation").assertIsEnabled()
        composeRule.onNodeWithTag("ack-operation").assertIsEnabled()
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
