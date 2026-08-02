package com.microtech.provisioning

import com.microtech.provisioning.contract.v1.OperationState
import com.microtech.provisioning.contract.v1.WifiSecurity
import com.microtech.provisioning.contract.v1.WifiState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProvisioningClientTest {
    @Test
    fun completesProvisioningAndManagementFlow() = runTest {
        val transport = FakeProvisioningTransport()
        val client = DefaultProvisioningClient(transport)
        val bootstrap = ProvisioningBootstrapParser.parse(ProvisioningBootstrapParserTest.VALID_QR)

        client.connect(bootstrap)
        assertTrue(client.state.value is ClientState.Ready)

        val password = "password1".toByteArray()
        val provision = client.setCredentials(
            "MT-Test".toByteArray(),
            WifiSecurity.WIFI_SECURITY_PERSONAL,
            password,
        )
        assertEquals(OperationState.OPERATION_STATE_SUCCEEDED, provision.state)
        assertTrue(password.all { it == 0.toByte() })
        assertEquals(WifiState.WIFI_STATE_CONNECTED, client.getSnapshot().state)

        val disconnected = client.disconnectWifi()
        assertEquals(OperationState.OPERATION_STATE_SUCCEEDED, disconnected.state)
        assertTrue(client.getSnapshot().manualHold)

        client.setAutoConnect(false)
        assertFalse(client.getSnapshot().autoConnect)
        client.reconnectSaved()
        assertFalse(client.getSnapshot().manualHold)
        client.forgetSaved()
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
        )
        val client = DefaultProvisioningClient(transport)
        val bootstrap = ProvisioningBootstrapParser.parse(ProvisioningBootstrapParserTest.VALID_QR)
        client.connect(bootstrap)
        val result = client.setCredentials(
            "MT-Test".toByteArray(),
            WifiSecurity.WIFI_SECURITY_PERSONAL,
            "password1".toByteArray(),
        )
        assertEquals(OperationState.OPERATION_STATE_FAILED, result.state)
        val snapshot = client.getSnapshot()
        assertTrue(snapshot.hasIpv4)
        assertFalse(snapshot.profilePersisted)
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
}
