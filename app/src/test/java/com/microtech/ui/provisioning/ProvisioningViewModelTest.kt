package com.microtech.ui.provisioning

import com.microtech.provisioning.DefaultProvisioningClient
import com.microtech.provisioning.FakeProvisioningScenario
import com.microtech.provisioning.FakeProvisioningTransport
import com.microtech.provisioning.ProvisioningBootstrap
import com.microtech.provisioning.ProvisioningBootstrapParser
import com.microtech.provisioning.ProvisioningClient
import com.microtech.provisioning.ProvisioningSessionMode
import com.microtech.provisioning.StressSessionPhase
import com.microtech.provisioning.contract.v1.FailureReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProvisioningViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun scansLatestGenerationAndSortsSavedNetworkFirst() = runTest {
        val factory = FakeClientFactory()
        val viewModel = ProvisioningViewModel(factory)

        openNetworks(viewModel)

        val state = viewModel.state.value
        assertEquals(ProvisioningRoute.NETWORKS, state.route)
        assertEquals("Studio-5G", state.networks.first().displayName)
        assertTrue(state.networks.first().saved)
        assertEquals(listOf(-38, -51, -65, -76, -84), state.networks.map { it.rssi })
        assertTrue(state.scan.truncated)
        assertEquals(0L, factory.latestTransport.lastScanResultsGeneration)
        assertTrue(factory.latestTransport.snapshotRequestCount >= 2)
        assertTrue(state.session?.supportsHiddenNetwork == true)

        viewModel.returnToScanner()
        advanceUntilIdle()
        assertEquals(1, factory.latestTransport.finishSessionRequestCount)
    }

    @Test
    fun stressModeUsesRealQrAndWaitsForCleanupDisconnect() = runTest {
        val factory = FakeClientFactory()
        val viewModel = ProvisioningViewModel(factory)
        viewModel.enableStressMode()
        viewModel.onBootstrapDetected(ProvisioningBootstrapParser.parse(VALID_QR))
        viewModel.initializePermissions(
            cameraGranted = true,
            bluetoothGranted = true,
            bluetoothEnabled = true,
        )
        runCurrent()

        assertEquals(ProvisioningRoute.STRESS, viewModel.state.value.route)
        assertEquals(1, factory.latestTransport.snapshotRequestCount)
        assertEquals(0, factory.latestTransport.finishSessionRequestCount)

        viewModel.requestStressCleanup()
        viewModel.confirmStressCleanup()
        factory.latestTransport.simulateUnexpectedDisconnect()
        runCurrent()

        assertEquals(StressSessionPhase.COMPLETED, viewModel.state.value.stress?.phase)
        assertEquals(0, factory.latestTransport.finishSessionRequestCount)
        viewModel.returnToScanner()
        runCurrent()
    }

    @Test
    fun omitsOperationsThatAreNotDeclaredByCapabilities() = runTest {
        val factory = FakeClientFactory { FakeProvisioningScenario(features = emptySet()) }
        val viewModel = ProvisioningViewModel(factory)

        viewModel.startDemo(DemoScenario.SUCCESS)
        advanceUntilIdle()

        val state = viewModel.state.value
        assertEquals(ProvisioningRoute.NETWORKS, state.route)
        assertFalse(state.session?.supportsScan ?: true)
        assertFalse(state.session?.supportsHiddenNetwork ?: true)
        assertFalse(state.session?.supportsSavedNetworkManagement ?: true)
        assertFalse(state.session?.supportsAutoConnectPolicy ?: true)
        assertEquals(0, factory.latestTransport.scanResultsRequestCount)
        viewModel.returnToScanner()
        advanceUntilIdle()
    }

    @Test
    fun provisionsPersonalNetworkAndClearsCallerPasswordImmediately() = runTest {
        val viewModel = ProvisioningViewModel(FakeClientFactory())
        openNetworks(viewModel)
        val network = requireNotNull(
            viewModel.state.value.networks.firstOrNull { it.displayName == "MicroTech Lab" },
        )
        viewModel.selectNetwork(network.id)
        val password = "password1".toByteArray()

        viewModel.submitCredentials("", NetworkSecurityUi.PERSONAL, password)

        assertTrue(password.all { it == 0.toByte() })
        advanceUntilIdle()
        val state = viewModel.state.value
        assertEquals(ProvisioningRoute.SESSION, state.route)
        assertEquals("MicroTech Lab", state.session?.ssid)
        assertTrue(state.session?.hasIpv4 == true)
        assertTrue(state.session?.profilePersisted == true)
        viewModel.returnToScanner()
        advanceUntilIdle()
    }

    @Test
    fun provisionsOpenAndHiddenNetworksWithByteAccurateValidation() = runTest {
        val openViewModel = ProvisioningViewModel(FakeClientFactory())
        openNetworks(openViewModel)
        val openNetwork = requireNotNull(
            openViewModel.state.value.networks.firstOrNull { it.displayName == "Guest" },
        )
        openViewModel.selectNetwork(openNetwork.id)
        openViewModel.submitCredentials("", NetworkSecurityUi.OPEN, ByteArray(0))
        advanceUntilIdle()
        assertEquals("Guest", openViewModel.state.value.session?.ssid)
        openViewModel.returnToScanner()
        advanceUntilIdle()

        val hiddenViewModel = ProvisioningViewModel(FakeClientFactory())
        openNetworks(hiddenViewModel)
        hiddenViewModel.enterHiddenNetwork()
        val rejectedPassword = "password1".toByteArray()
        hiddenViewModel.submitCredentials(
            manualSsid = "网".repeat(11),
            security = NetworkSecurityUi.PERSONAL,
            password = rejectedPassword,
        )
        assertTrue(rejectedPassword.all { it == 0.toByte() })
        assertEquals(
            ProvisioningErrorCode.INVALID_CREDENTIALS,
            hiddenViewModel.state.value.error?.code,
        )
        assertNotNull(hiddenViewModel.state.value.credentialEditor)

        hiddenViewModel.submitCredentials(
            manualSsid = "隐藏实验室",
            security = NetworkSecurityUi.PERSONAL,
            password = "password1".toByteArray(),
        )
        advanceUntilIdle()
        assertEquals("隐藏实验室", hiddenViewModel.state.value.session?.ssid)
        hiddenViewModel.returnToScanner()
        advanceUntilIdle()
    }

    @Test
    fun mapsAuthenticationAndStorageFailuresWithoutLosingConnectedSnapshot() = runTest {
        val authenticationViewModel = ProvisioningViewModel(
            FakeClientFactory {
                FakeProvisioningScenario(
                    credentialFailure = FailureReason.FAILURE_REASON_AUTHENTICATION,
                )
            },
        )
        openNetworks(authenticationViewModel)
        submitFirstPersonalNetwork(authenticationViewModel)
        advanceUntilIdle()
        assertEquals(ProvisioningRoute.OPERATION, authenticationViewModel.state.value.route)
        assertEquals(
            ProvisioningErrorCode.WIFI_AUTHENTICATION,
            authenticationViewModel.state.value.error?.code,
        )
        authenticationViewModel.returnToScanner()
        advanceUntilIdle()

        val storageViewModel = ProvisioningViewModel(
            FakeClientFactory {
                FakeProvisioningScenario(
                    credentialFailure = FailureReason.FAILURE_REASON_STORAGE,
                )
            },
        )
        openNetworks(storageViewModel)
        submitFirstPersonalNetwork(storageViewModel)
        advanceUntilIdle()
        val storageState = storageViewModel.state.value
        assertEquals(ProvisioningErrorCode.STORAGE, storageState.error?.code)
        assertTrue(storageState.session?.hasIpv4 == true)
        assertEquals(WifiConnectionUi.CONNECTED, storageState.session?.wifiState)
        assertFalse(storageState.session?.profilePersisted ?: true)
        assertNotNull(storageState.session?.ssid)
        storageViewModel.returnToScanner()
        advanceUntilIdle()
    }

    @Test
    fun cancelsAnActiveCredentialOperation() = runTest {
        val viewModel = ProvisioningViewModel(
            FakeClientFactory { FakeProvisioningScenario(operationStepDelayMs = 10_000) },
        )
        openNetworks(viewModel)
        submitFirstPersonalNetwork(viewModel)
        runCurrent()
        assertEquals(ProvisioningRoute.OPERATION, viewModel.state.value.route)

        viewModel.cancelActiveOperation()
        runCurrent()

        assertEquals(ProvisioningRoute.NETWORKS, viewModel.state.value.route)
        assertEquals(UiMessage.OPERATION_CANCELED, viewModel.state.value.message)
        assertEquals(OperationStateUi.CANCELED, viewModel.state.value.operation?.state)
        viewModel.returnToScanner()
        advanceUntilIdle()
    }

    @Test
    fun managesSavedNetworkAndClosesSessionFromConfirmation() = runTest {
        val viewModel = ProvisioningViewModel(FakeClientFactory())
        openNetworks(viewModel)
        submitFirstPersonalNetwork(viewModel)
        advanceUntilIdle()

        viewModel.setAutoConnect(false)
        advanceUntilIdle()
        assertFalse(viewModel.state.value.session?.autoConnect ?: true)

        viewModel.disconnectWifi()
        advanceUntilIdle()
        assertTrue(viewModel.state.value.session?.manualHold == true)
        assertFalse(viewModel.state.value.session?.hasIpv4 ?: true)

        viewModel.reconnectSaved()
        advanceUntilIdle()
        assertFalse(viewModel.state.value.session?.manualHold ?: true)
        assertTrue(viewModel.state.value.session?.hasIpv4 == true)

        viewModel.requestForgetSaved()
        assertTrue(viewModel.state.value.showForgetConfirmation)
        viewModel.dismissForgetConfirmation()
        assertFalse(viewModel.state.value.showForgetConfirmation)
        viewModel.requestForgetSaved()
        viewModel.confirmForgetSaved()
        advanceUntilIdle()
        assertFalse(viewModel.state.value.session?.savedProfile ?: true)
        assertNull(viewModel.state.value.session?.ssid)

        viewModel.requestFinishSession()
        assertTrue(viewModel.state.value.showFinishConfirmation)
        viewModel.confirmFinishSession()
        advanceUntilIdle()
        assertEquals(ProvisioningRoute.SCANNER, viewModel.state.value.route)
        assertNull(viewModel.state.value.session)
    }

    @Test
    fun refreshesRevokedAndRestoredPermissionStates() = runTest {
        val viewModel = ProvisioningViewModel(FakeClientFactory())

        viewModel.initializePermissions(
            cameraGranted = true,
            bluetoothGranted = true,
            bluetoothEnabled = true,
        )
        viewModel.initializePermissions(
            cameraGranted = false,
            bluetoothGranted = false,
            bluetoothEnabled = false,
        )

        assertEquals(PermissionStatus.DENIED, viewModel.state.value.cameraPermission)
        assertEquals(PermissionStatus.DENIED, viewModel.state.value.bluetoothPermission)

        viewModel.onCameraPermissionResult(granted = false, permanentlyDenied = true)
        viewModel.onBluetoothPermissionResult(
            granted = false,
            permanentlyDenied = true,
            bluetoothEnabled = false,
        )
        viewModel.initializePermissions(
            cameraGranted = false,
            bluetoothGranted = false,
            bluetoothEnabled = false,
        )

        assertEquals(PermissionStatus.PERMANENTLY_DENIED, viewModel.state.value.cameraPermission)
        assertEquals(PermissionStatus.PERMANENTLY_DENIED, viewModel.state.value.bluetoothPermission)

        viewModel.initializePermissions(
            cameraGranted = true,
            bluetoothGranted = true,
            bluetoothEnabled = true,
        )

        assertEquals(PermissionStatus.GRANTED, viewModel.state.value.cameraPermission)
        assertEquals(PermissionStatus.GRANTED, viewModel.state.value.bluetoothPermission)
        assertNull(viewModel.state.value.error)
    }

    @Test
    fun abortsRealSessionWhenBluetoothPermissionIsRevoked() = runTest {
        val factory = FakeClientFactory()
        val viewModel = ProvisioningViewModel(factory)
        openRealNetworks(viewModel, factory)

        viewModel.initializePermissions(
            cameraGranted = true,
            bluetoothGranted = false,
            bluetoothEnabled = false,
        )
        advanceUntilIdle()

        val state = viewModel.state.value
        assertEquals(ProvisioningRoute.SCANNER, state.route)
        assertEquals(PermissionStatus.DENIED, state.bluetoothPermission)
        assertEquals(ProvisioningErrorCode.BLUETOOTH_PERMISSION, state.error?.code)
        assertNull(state.session)
        assertEquals(1, factory.latestTransport.finishSessionRequestCount)
    }

    @Test
    fun abortsRealSessionWhenBluetoothIsDisabled() = runTest {
        val factory = FakeClientFactory()
        val viewModel = ProvisioningViewModel(factory)
        openRealNetworks(viewModel, factory)

        viewModel.initializePermissions(
            cameraGranted = true,
            bluetoothGranted = true,
            bluetoothEnabled = false,
        )
        advanceUntilIdle()

        val state = viewModel.state.value
        assertEquals(ProvisioningRoute.SCANNER, state.route)
        assertEquals(ProvisioningErrorCode.BLUETOOTH_DISABLED, state.error?.code)
        assertNull(state.session)
        assertEquals(1, factory.latestTransport.finishSessionRequestCount)
    }

    @Test
    fun cameraRevocationDoesNotInterruptActiveBleSession() = runTest {
        val factory = FakeClientFactory()
        val viewModel = ProvisioningViewModel(factory)
        openRealNetworks(viewModel, factory)

        viewModel.initializePermissions(
            cameraGranted = false,
            bluetoothGranted = true,
            bluetoothEnabled = true,
        )

        assertEquals(ProvisioningRoute.NETWORKS, viewModel.state.value.route)
        assertEquals(PermissionStatus.DENIED, viewModel.state.value.cameraPermission)
        assertNotNull(viewModel.state.value.session)
        assertEquals(0, factory.latestTransport.finishSessionRequestCount)

        viewModel.returnToScanner()
        advanceUntilIdle()
    }

    private fun TestScope.openNetworks(viewModel: ProvisioningViewModel) {
        viewModel.startDemo(DemoScenario.SUCCESS)
        advanceUntilIdle()
        assertEquals(ProvisioningRoute.NETWORKS, viewModel.state.value.route)
    }

    private fun TestScope.openRealNetworks(
        viewModel: ProvisioningViewModel,
        factory: FakeClientFactory,
    ) {
        viewModel.initializePermissions(
            cameraGranted = true,
            bluetoothGranted = true,
            bluetoothEnabled = true,
        )
        viewModel.onBootstrapDetected(factory.createDemoBootstrap())
        advanceUntilIdle()
        assertEquals(ProvisioningRoute.NETWORKS, viewModel.state.value.route)
    }

    private fun submitFirstPersonalNetwork(viewModel: ProvisioningViewModel) {
        val network = requireNotNull(
            viewModel.state.value.networks.firstOrNull {
                it.security == NetworkSecurityUi.PERSONAL
            },
        )
        viewModel.selectNetwork(network.id)
        viewModel.submitCredentials(
            manualSsid = "",
            security = NetworkSecurityUi.PERSONAL,
            password = "password1".toByteArray(),
        )
    }

    private companion object {
        const val VALID_QR =
            "{\"ver\":\"v1\",\"name\":\"MT-A1B2C3\",\"transport\":\"ble\"," +
                "\"security\":2,\"username\":\"microtech\"," +
                "\"pop\":\"AAECAwQFBgcICQoLDA0ODw\"," +
                "\"service\":\"d8f1c836-b47e-409f-8c21-73979e390e6b\"," +
                "\"device_id\":\"A1B2C3\"}"
}

private class FakeClientFactory(
    private val scenario: (DemoScenario?) -> FakeProvisioningScenario = {
        FakeProvisioningScenario()
    },
) : ProvisioningClientFactory {
    lateinit var latestTransport: FakeProvisioningTransport
        private set

    override fun create(
        scope: CoroutineScope,
        demoScenario: DemoScenario?,
        sessionMode: ProvisioningSessionMode,
    ): ProvisioningClient {
        latestTransport = FakeProvisioningTransport(scenario(demoScenario), scope)
        return DefaultProvisioningClient(latestTransport, scope, sessionMode)
    }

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
