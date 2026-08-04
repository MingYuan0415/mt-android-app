package com.microtech.ui.provisioning

import androidx.annotation.StringRes
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.microtech.R
import com.microtech.testing.ProvisioningTestActivity
import com.microtech.provisioning.DefaultProvisioningClient
import com.microtech.provisioning.FakeProvisioningScenario
import com.microtech.provisioning.FakeProvisioningTransport
import com.microtech.provisioning.ProvisioningBootstrap
import com.microtech.provisioning.ProvisioningBootstrapParser
import com.microtech.provisioning.ProvisioningClient
import com.microtech.provisioning.ProvisioningSessionMode
import com.microtech.provisioning.StressSessionPhase
import com.microtech.provisioning.StressSessionState
import com.microtech.ui.theme.MicroTechTheme
import kotlinx.coroutines.CoroutineScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProvisioningComposeTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ProvisioningTestActivity>()

    @Test
    fun scannerShowsPermissionRecoveryAndDebugDemoEntry() {
        var permissionRequested = false
        var demoRequested = false
        composeRule.setContent {
            MicroTechTheme {
                ScannerScreen(
                    state = ProvisioningUiState(cameraPermission = PermissionStatus.DENIED),
                    onVisible = {},
                    onDetected = { it.close() },
                    onInvalidQr = {},
                    onRequestPermission = { permissionRequested = true },
                    onRequestBluetoothPermission = {},
                    onEnableBluetooth = {},
                    onOpenSettings = {},
                    onShowDemo = { demoRequested = true },
                    onEnableStress = {},
                    onDisableStress = {},
                )
            }
        }

        composeRule.onNodeWithText(text(R.string.camera_permission_title)).assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.camera_permission_action)).performClick()
        composeRule.onNodeWithText(text(R.string.demo_device)).performClick()
        composeRule.runOnIdle {
            assertTrue(permissionRequested)
            assertTrue(demoRequested)
        }
    }

    @Test
    fun stressScreenShowsMetricsAndCleanupAction() {
        composeRule.setContent {
            MicroTechTheme {
                StressSessionScreen(
                    state = ProvisioningUiState(
                        route = ProvisioningRoute.STRESS,
                        stressMode = true,
                        stress = StressSessionState(phase = StressSessionPhase.RUNNING),
                        session = session(),
                    ),
                    onContinue = {},
                    onCleanup = {},
                    onAbort = {},
                    onReturnToScanner = {},
                )
            }
        }

        composeRule.onNodeWithText(text(R.string.stress_phase_running)).assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.stress_cleanup_action)).assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.stress_successful_requests)).assertIsDisplayed()
    }

    @Test
    fun networkControlsFollowCapabilities() {
        var refreshRequested = false
        var hiddenRequested = false
        composeRule.setContent {
            MicroTechTheme {
                NetworksScreen(
                    state = ProvisioningUiState(
                        route = ProvisioningRoute.NETWORKS,
                        session = session(),
                        networks = listOf(
                            WifiNetworkUi(
                                id = "studio",
                                ssid = "Studio-5G".toByteArray().toList(),
                                displayName = "Studio-5G",
                                rssi = -38,
                                channel = 36,
                                security = NetworkSecurityUi.PERSONAL,
                                saved = true,
                            ),
                        ),
                    ),
                    onRefresh = { refreshRequested = true },
                    onSelectNetwork = {},
                    onHiddenNetwork = { hiddenRequested = true },
                    onBack = {},
                )
            }
        }

        composeRule.onAllNodesWithText("Studio-5G")[0].assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.network_saved)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(text(R.string.refresh)).performClick()
        composeRule.onNodeWithText(text(R.string.hidden_network)).performClick()
        composeRule.runOnIdle {
            assertTrue(refreshRequested)
            assertTrue(hiddenRequested)
        }
    }

    @Test
    fun sessionShowsManagementAndCollapsibleDeviceDetails() {
        composeRule.setContent {
            MicroTechTheme {
                SessionScreen(
                    state = ProvisioningUiState(
                        route = ProvisioningRoute.SESSION,
                        session = session(),
                    ),
                    onDisconnect = {},
                    onReconnect = {},
                    onChangeNetwork = {},
                    onForget = {},
                    onAutoConnect = {},
                    onFinish = {},
                )
            }
        }

        composeRule.onNodeWithText(text(R.string.auto_connect)).assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.disconnect_wifi)).assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.forget_network)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(text(R.string.content_expand)).performClick()
        composeRule.onNodeWithText("A1B2C3").assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.event_polling)).assertIsDisplayed()
    }

    @Test
    fun credentialSheetEnforcesUtf8ByteLimits() {
        var submittedSsid: String? = null
        var submittedPassword: ByteArray? = null
        composeRule.setContent {
            MicroTechTheme {
                CredentialSheet(
                    editor = CredentialEditorUi(manualSsid = true),
                    session = session(),
                    onDismiss = {},
                    onSubmit = { ssid, _, password ->
                        submittedSsid = ssid
                        submittedPassword = password
                    },
                )
            }
        }

        composeRule.onNodeWithTag("credential_ssid").performTextInput("网".repeat(11))
        composeRule.onNodeWithTag("credential_password").performTextInput("password1")
        composeRule.onNodeWithTag("credential_submit").assertIsNotEnabled()
        composeRule.onNodeWithTag("credential_ssid").performTextClearance()
        composeRule.onNodeWithTag("credential_ssid").performTextInput("隐藏实验室")
        composeRule.onNodeWithTag("credential_submit").assertIsEnabled().performClick()

        composeRule.runOnIdle {
            assertEquals("隐藏实验室", submittedSsid)
            assertEquals("password1", submittedPassword?.toString(Charsets.UTF_8))
            submittedPassword?.fill(0)
        }
    }

    @Test
    fun destructiveDialogRequiresExplicitConfirmation() {
        var confirmed = false
        composeRule.setContent {
            MicroTechTheme {
                ForgetConfirmationDialog(
                    onDismiss = {},
                    onConfirm = { confirmed = true },
                )
            }
        }

        composeRule.onNodeWithText(text(R.string.forget_confirm_title)).assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.forget_network)).performClick()
        composeRule.runOnIdle { assertTrue(confirmed) }
    }

    @Test
    fun debugDemoRunsFromConnectionThroughSuccessfulSession() {
        val viewModel = ProvisioningViewModel(AndroidFakeClientFactory())
        composeRule.setContent {
            MicroTechTheme { ProvisioningApp(viewModel) }
        }

        composeRule.runOnIdle { viewModel.startDemo(DemoScenario.SUCCESS) }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            viewModel.state.value.route == ProvisioningRoute.NETWORKS &&
                viewModel.state.value.networks.isNotEmpty()
        }
        composeRule.onNodeWithText("MicroTech Lab").performClick()
        composeRule.onNodeWithTag("credential_password").performTextInput("password1")
        composeRule.onNodeWithTag("credential_submit").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            viewModel.state.value.route == ProvisioningRoute.SESSION
        }

        composeRule.onNodeWithText("MicroTech Lab").assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.finish_session)).assertIsDisplayed()
        composeRule.runOnIdle { viewModel.returnToScanner() }
    }

    private fun session() = DeviceSessionUi(
        deviceName = "MT-A1B2C3",
        deviceId = "A1B2C3",
        firmwareVersion = "demo-0.1.0",
        protocolVersion = "1.0",
        negotiatedMtu = 23,
        eventMode = EventModeUi.POLLING,
        wifiState = WifiConnectionUi.CONNECTED,
        ssid = "Studio-5G",
        hasIpv4 = true,
        savedProfile = true,
        profilePersisted = true,
        autoConnect = true,
        manualHold = false,
        supportsScan = true,
        supportsHiddenNetwork = true,
        supportsSavedNetworkManagement = true,
        supportsAutoConnectPolicy = true,
        maxSsidBytes = 32,
        maxPasswordBytes = 63,
    )

    private fun text(@StringRes resource: Int): String =
        InstrumentationRegistry.getInstrumentation().targetContext.getString(resource)
}

private class AndroidFakeClientFactory : ProvisioningClientFactory {
    override fun create(
        scope: CoroutineScope,
        demoScenario: DemoScenario?,
        sessionMode: ProvisioningSessionMode,
    ): ProvisioningClient =
        DefaultProvisioningClient(
            FakeProvisioningTransport(
                FakeProvisioningScenario(
                    connectionStepDelayMs = 10,
                    operationStepDelayMs = 10,
                ),
                scope,
            ),
            scope,
            sessionMode,
        )

    override fun createDemoBootstrap(): ProvisioningBootstrap =
        ProvisioningBootstrapParser.parse(VALID_QR)

    private companion object {
        const val VALID_QR =
            "{\"ver\":\"v1\",\"name\":\"MT-A1B2C3\",\"transport\":\"ble\"," +
                "\"security\":2,\"username\":\"microtech\"," +
                "\"pop\":\"AAECAwQFBgcICQoLDA0ODw\"," +
                "\"service\":\"d8f1c836-b47e-409f-8c21-73979e390e6b\"," +
                "\"device_id\":\"A1B2C3\"}"
    }
}
