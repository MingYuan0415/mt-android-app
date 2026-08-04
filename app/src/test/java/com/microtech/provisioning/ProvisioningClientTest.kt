package com.microtech.provisioning

import com.microtech.provisioning.contract.v1.OperationState
import com.microtech.provisioning.contract.v1.OperationStatus
import com.microtech.provisioning.contract.v1.OperationType
import com.microtech.provisioning.contract.v1.FailureReason
import com.microtech.provisioning.contract.v1.Feature
import com.microtech.provisioning.contract.v1.WifiSecurity
import com.microtech.provisioning.contract.v1.WifiState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProvisioningClientTest {
    @Test
    fun completesProvisioningAndManagementFlow() = runTest {
        val transport = FakeProvisioningTransport(parentScope = backgroundScope)
        val client = DefaultProvisioningClient(transport, backgroundScope)
        val bootstrap = ProvisioningBootstrapParser.parse(ProvisioningBootstrapParserTest.VALID_QR)

        client.connect(bootstrap)
        val ready = client.state.value as ClientState.Ready
        assertEquals(EventDeliveryMode.POLLING, ready.session.eventDeliveryMode)

        val password = "password1".toByteArray()
        val provisionAccepted = client.setCredentials(
            "MT-Test".toByteArray(),
            WifiSecurity.WIFI_SECURITY_PERSONAL,
            password,
        )
        assertEquals(OperationState.OPERATION_STATE_PENDING, provisionAccepted.state)
        assertTrue(password.all { it == 0.toByte() })
        val provision = awaitTerminal(client, provisionAccepted)
        assertEquals(OperationState.OPERATION_STATE_SUCCEEDED, provision.state)
        assertEquals(WifiState.WIFI_STATE_CONNECTED, client.getSnapshot().state)

        val disconnected = awaitTerminal(client, client.disconnectWifi())
        assertEquals(OperationState.OPERATION_STATE_SUCCEEDED, disconnected.state)
        assertTrue(client.getSnapshot().manualHold)

        awaitTerminal(client, client.setAutoConnect(false))
        assertFalse(client.getSnapshot().autoConnect)
        awaitTerminal(client, client.reconnectSaved())
        assertFalse(client.getSnapshot().manualHold)
        awaitTerminal(client, client.forgetSaved())
        assertFalse(client.getSnapshot().savedProfile)
        client.closeSession()
        assertEquals(ClientState.Disconnected, client.state.value)
    }

    @Test
    fun reportsStorageFailureWithoutPersistingCandidate() = runTest {
        val transport = FakeProvisioningTransport(
            FakeProvisioningScenario(
                credentialFailure = com.microtech.provisioning.contract.v1.FailureReason
                    .FAILURE_REASON_STORAGE,
            ),
            backgroundScope,
        )
        val client = DefaultProvisioningClient(transport, backgroundScope)
        val bootstrap = ProvisioningBootstrapParser.parse(ProvisioningBootstrapParserTest.VALID_QR)
        client.connect(bootstrap)
        val result = awaitTerminal(
            client,
            client.setCredentials(
                "MT-Test".toByteArray(),
                WifiSecurity.WIFI_SECURITY_PERSONAL,
                "password1".toByteArray(),
            ),
        )
        assertEquals(OperationState.OPERATION_STATE_FAILED, result.state)
        val snapshot = client.getSnapshot()
        assertTrue(snapshot.hasIpv4)
        assertFalse(snapshot.profilePersisted)
        assertEquals("MT-Test", snapshot.ssid.toStringUtf8())
        client.closeSession()
    }

    @Test
    fun reconnectsAndReestablishesSessionAfterUnexpectedDisconnect() = runTest {
        val transport = FakeProvisioningTransport()
        val client = DefaultProvisioningClient(transport, backgroundScope)
        val bootstrap = ProvisioningBootstrapParser.parse(ProvisioningBootstrapParserTest.VALID_QR)

        client.connect(bootstrap)
        runCurrent()
        transport.simulateUnexpectedDisconnect()
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(2, transport.connectionAttempts)
        assertTrue(client.state.value is ClientState.Ready)
        client.closeSession()
    }

    @Test
    fun stressSessionUsesOnlyCapabilitiesAndSnapshotWithoutReconnectOrFinish() = runTest {
        val transport = FakeProvisioningTransport(
            FakeProvisioningScenario(
                features = setOf(Feature.FEATURE_ENCRYPTED_EVENTS),
                negotiatedMtu = 185,
            ),
            backgroundScope,
        )
        val client = DefaultProvisioningClient(
            transport,
            backgroundScope,
            ProvisioningSessionMode.STRESS,
        )
        val bootstrap = ProvisioningBootstrapParser.parse(ProvisioningBootstrapParserTest.VALID_QR)

        client.connect(bootstrap)

        assertEquals(
            listOf(
                com.microtech.provisioning.contract.v1.ProvisioningRequest.BodyCase.GET_CAPABILITIES,
                com.microtech.provisioning.contract.v1.ProvisioningRequest.BodyCase.GET_SNAPSHOT,
            ),
            transport.receivedRequestBodies,
        )
        assertEquals(0, transport.enableNotificationsRequestCount)
        assertEquals(0, transport.subscribeEventsRequestCount)
        assertEquals(0, transport.getOperationRequestCount)
        assertTrue(transport.receivedRequestIds.all { it != 0L })
        assertEquals(transport.receivedRequestIds.distinct(), transport.receivedRequestIds)

        transport.simulateUnexpectedDisconnect()
        runCurrent()
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(1, transport.connectionAttempts)

        client.closeSession()
        assertEquals(0, transport.finishSessionRequestCount)
    }

    @Test
    fun resumesPollingAnActiveOperationAfterReconnect() = runTest {
        val features = setOf(Feature.FEATURE_ENCRYPTED_EVENTS)
        val transport = FakeProvisioningTransport(
            FakeProvisioningScenario(
                features = features,
                negotiatedMtu = 185,
                disconnectOnceDuringOperation = true,
                operationStepDelayMs = 2_000,
            ),
            backgroundScope,
        )
        val client = DefaultProvisioningClient(transport, backgroundScope)
        val bootstrap = ProvisioningBootstrapParser.parse(ProvisioningBootstrapParserTest.VALID_QR)

        client.connect(bootstrap)
        assertEquals(
            EventDeliveryMode.ENCRYPTED_NOTIFICATIONS,
            (client.state.value as ClientState.Ready).session.eventDeliveryMode,
        )
        client.setCredentials(
            "MT-Test".toByteArray(),
            WifiSecurity.WIFI_SECURITY_PERSONAL,
            "password1".toByteArray(),
        )
        runCurrent()
        advanceTimeBy(2_000)
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(2, transport.connectionAttempts)
        assertEquals(1, transport.setCredentialsRequestCount)
        assertTrue(client.state.value is ClientState.OperationActive)

        advanceTimeBy(1_000)
        runCurrent()
        val persisting = client.state.value as ClientState.OperationActive
        assertEquals(WifiState.WIFI_STATE_CONNECTED, persisting.snapshot.state)
        assertEquals(OperationState.OPERATION_STATE_RUNNING, persisting.operation.state)

        advanceTimeBy(2_000)
        runCurrent()
        val ready = client.state.value as ClientState.Ready
        assertEquals(WifiState.WIFI_STATE_CONNECTED, ready.snapshot.state)
        assertEquals(
            OperationState.OPERATION_STATE_SUCCEEDED,
            ready.snapshot.lastOperation.state,
        )
        client.closeSession()
    }

    @Test
    fun clearsLostOperationAfterDeviceRebootWithoutRepeatingMutation() = runTest {
        val transport = FakeProvisioningTransport(
            FakeProvisioningScenario(operationStepDelayMs = 5_000),
            backgroundScope,
        )
        val client = DefaultProvisioningClient(transport, backgroundScope)
        val bootstrap = ProvisioningBootstrapParser.parse(ProvisioningBootstrapParserTest.VALID_QR)

        client.connect(bootstrap)
        client.setCredentials(
            "MT-Test".toByteArray(),
            WifiSecurity.WIFI_SECURITY_PERSONAL,
            "password1".toByteArray(),
        )
        runCurrent()
        transport.simulateDeviceReboot()
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(2, transport.connectionAttempts)
        assertTrue(client.state.value is ClientState.Ready)
        client.closeSession()
    }

    @Test
    fun retainsTerminalOperationForIdempotentCancel() = runTest {
        val transport = FakeProvisioningTransport(parentScope = backgroundScope)
        val client = DefaultProvisioningClient(transport, backgroundScope)
        val bootstrap = ProvisioningBootstrapParser.parse(ProvisioningBootstrapParserTest.VALID_QR)

        client.connect(bootstrap)
        val terminal = awaitTerminal(client, client.startScan())
        val repeated = client.cancelOperation(terminal.operationId)

        assertEquals(terminal, repeated)
        client.closeSession()
    }

    @Test
    fun rejectsInconsistentEncryptedEventSignals() = runTest {
        val transport = FakeProvisioningTransport(
            FakeProvisioningScenario(
                features = setOf(Feature.FEATURE_ENCRYPTED_EVENTS),
                encryptedEventsAdvertised = false,
                eventCharacteristicPresent = true,
            ),
            backgroundScope,
        )
        val client = DefaultProvisioningClient(transport, backgroundScope)
        val bootstrap = ProvisioningBootstrapParser.parse(ProvisioningBootstrapParserTest.VALID_QR)

        val error = runCatching { client.connect(bootstrap) }.exceptionOrNull()

        assertTrue(error is ProvisioningCompatibilityException.UnsupportedProtocol)
        val failed = client.state.value as ClientState.Failed
        assertFalse(failed.recoverable)
        client.closeSession()
    }

    @Test
    fun eventCapableDeviceUsesContractPollingFallbackAtLowMtu() = runTest {
        val features = setOf(Feature.FEATURE_ENCRYPTED_EVENTS)
        val transport = FakeProvisioningTransport(
            FakeProvisioningScenario(features = features, negotiatedMtu = 23),
            backgroundScope,
        )
        val client = DefaultProvisioningClient(transport, backgroundScope)
        val bootstrap = ProvisioningBootstrapParser.parse(ProvisioningBootstrapParserTest.VALID_QR)

        client.connect(bootstrap)

        val ready = client.state.value as ClientState.Ready
        assertEquals(EventDeliveryMode.POLLING, ready.session.eventDeliveryMode)
        client.closeSession()
    }

    @Test
    fun eventCapableDeviceEnablesEncryptedNotificationsWhenAllSignalsAgree() = runTest {
        val features = setOf(Feature.FEATURE_ENCRYPTED_EVENTS)
        val transport = FakeProvisioningTransport(
            FakeProvisioningScenario(features = features, negotiatedMtu = 185),
            backgroundScope,
        )
        val client = DefaultProvisioningClient(transport, backgroundScope)
        val bootstrap = ProvisioningBootstrapParser.parse(ProvisioningBootstrapParserTest.VALID_QR)

        client.connect(bootstrap)

        val ready = client.state.value as ClientState.Ready
        assertEquals(
            EventDeliveryMode.ENCRYPTED_NOTIFICATIONS,
            ready.session.eventDeliveryMode,
        )
        client.closeSession()
    }

    @Test
    fun silentEncryptedNotificationsStillCompleteScanThroughPolling() = runTest {
        val features = setOf(Feature.FEATURE_ENCRYPTED_EVENTS)
        val transport = FakeProvisioningTransport(
            FakeProvisioningScenario(
                features = features,
                negotiatedMtu = 185,
                operationStepDelayMs = 0,
            ),
            backgroundScope,
        )
        val client = DefaultProvisioningClient(transport, backgroundScope)
        val bootstrap = ProvisioningBootstrapParser.parse(ProvisioningBootstrapParserTest.VALID_QR)

        client.connect(bootstrap)
        val accepted = client.startScan()
        runCurrent()
        advanceTimeBy(500)
        runCurrent()

        val ready = client.state.value as ClientState.Ready
        assertEquals(OperationState.OPERATION_STATE_SUCCEEDED, ready.snapshot.lastOperation.state)
        assertEquals(accepted.operationId, ready.snapshot.lastOperation.operationId)
        assertTrue(transport.snapshotRequestCount >= 2)
        client.closeSession()
    }

    @Test
    fun silentEncryptedNotificationsStillCompleteProvisioningThroughPolling() = runTest {
        val transport = FakeProvisioningTransport(
            FakeProvisioningScenario(
                features = setOf(Feature.FEATURE_ENCRYPTED_EVENTS),
                negotiatedMtu = 185,
                operationStepDelayMs = 0,
            ),
            backgroundScope,
        )
        val client = DefaultProvisioningClient(transport, backgroundScope)
        val bootstrap = ProvisioningBootstrapParser.parse(ProvisioningBootstrapParserTest.VALID_QR)

        client.connect(bootstrap)
        val accepted = client.setCredentials(
            "MT-Test".toByteArray(),
            WifiSecurity.WIFI_SECURITY_PERSONAL,
            "password1".toByteArray(),
        )
        runCurrent()
        advanceTimeBy(500)
        runCurrent()

        val ready = client.state.value as ClientState.Ready
        assertEquals(OperationState.OPERATION_STATE_SUCCEEDED, ready.snapshot.lastOperation.state)
        assertEquals(accepted.operationId, ready.snapshot.lastOperation.operationId)
        assertEquals(WifiState.WIFI_STATE_CONNECTED, ready.snapshot.state)
        assertEquals(1, transport.setCredentialsRequestCount)
        assertTrue(transport.snapshotRequestCount >= 2)
        client.closeSession()
    }

    @Test
    fun cancelLeavesSnapshotFailureClear() = runTest {
        val transport = FakeProvisioningTransport(
            FakeProvisioningScenario(operationStepDelayMs = 10_000),
            backgroundScope,
        )
        val client = DefaultProvisioningClient(transport, backgroundScope)
        val bootstrap = ProvisioningBootstrapParser.parse(ProvisioningBootstrapParserTest.VALID_QR)

        client.connect(bootstrap)
        val accepted = client.startScan()
        val canceled = client.cancelOperation(accepted.operationId)

        assertEquals(OperationState.OPERATION_STATE_CANCELED, canceled.state)
        assertEquals(FailureReason.FAILURE_REASON_CANCELED, canceled.failure)
        assertEquals(FailureReason.FAILURE_REASON_NONE, client.getSnapshot().failure)
        client.closeSession()
    }

    @Test
    fun rejectsUnknownOrInconsistentOperationStatuses() {
        val invalid = listOf(
            validOperation().toBuilder()
                .setState(OperationState.OPERATION_STATE_UNSPECIFIED)
                .build(),
            validOperation().toBuilder()
                .setStateValue(99)
                .build(),
            validOperation().toBuilder()
                .setType(OperationType.OPERATION_TYPE_UNSPECIFIED)
                .build(),
            validOperation().toBuilder()
                .setTypeValue(99)
                .build(),
            validOperation().toBuilder()
                .setState(OperationState.OPERATION_STATE_FAILED)
                .setFailure(FailureReason.FAILURE_REASON_NONE)
                .build(),
            validOperation().toBuilder()
                .setState(OperationState.OPERATION_STATE_CANCELED)
                .setFailure(FailureReason.FAILURE_REASON_INTERNAL)
                .build(),
        )

        invalid.forEach { operation ->
            assertThrows(ProvisioningCompatibilityException.UnsupportedProtocol::class.java) {
                operation.requireContractValid()
            }
        }
    }

    @Test
    fun clearsRejectedCredentialPassword() = runTest {
        val transport = FakeProvisioningTransport()
        val client = DefaultProvisioningClient(transport, backgroundScope)
        val bootstrap = ProvisioningBootstrapParser.parse(ProvisioningBootstrapParserTest.VALID_QR)
        client.connect(bootstrap)
        val password = "short".toByteArray()

        val error = runCatching {
            client.setCredentials(
                "MT-Test".toByteArray(),
                WifiSecurity.WIFI_SECURITY_PERSONAL,
                password,
            )
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertTrue(password.all { it == 0.toByte() })
        client.closeSession()
    }

    private suspend fun TestScope.awaitTerminal(
        client: ProvisioningClient,
        accepted: OperationStatus,
    ): OperationStatus {
        assertEquals(OperationState.OPERATION_STATE_PENDING, accepted.state)
        runCurrent()
        advanceTimeBy(500)
        runCurrent()
        return client.getOperation(accepted.operationId)
    }

    private fun validOperation(): OperationStatus = OperationStatus.newBuilder()
        .setOperationId(1)
        .setType(OperationType.OPERATION_TYPE_SCAN)
        .setState(OperationState.OPERATION_STATE_RUNNING)
        .setFailure(FailureReason.FAILURE_REASON_NONE)
        .build()
}
