package com.microtech.provisioning

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StressSessionControllerTest {
    @Test
    fun constantsMatchContractFixture() {
        val fixture = JSONObject(
            requireNotNull(javaClass.getResource("/stress-session-v1.json")).readText(),
        )

        assertEquals(fixture.getLong("interval_ms"), StressSessionController.REQUEST_INTERVAL_MS)
        assertEquals(fixture.getLong("maximum_idle_ms"), StressSessionController.MAXIMUM_IDLE_MS)
        assertEquals(1, fixture.getInt("maximum_in_flight"))
        assertEquals("get_snapshot", fixture.getString("steady_request"))
    }

    @Test
    fun pollsEveryTwoSecondsThenCompletesAfterCleanupDisconnect() = runTest {
        val transport = FakeProvisioningTransport(parentScope = backgroundScope)
        val client = DefaultProvisioningClient(
            transport,
            backgroundScope,
            ProvisioningSessionMode.STRESS,
        )
        val controller = StressSessionController(
            client,
            backgroundScope,
            nowMs = { testScheduler.currentTime },
        )
        controller.start(bootstrap())
        assertEquals(1, transport.snapshotRequestCount)

        advanceTimeBy(1_999)
        runCurrent()
        assertEquals(1, transport.snapshotRequestCount)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, transport.snapshotRequestCount)
        assertEquals(1L, controller.state.value.successfulRequests)

        controller.markCleanupStarted()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(2, transport.snapshotRequestCount)
        transport.simulateUnexpectedDisconnect()
        runCurrent()

        assertEquals(StressSessionPhase.COMPLETED, controller.state.value.phase)
        assertEquals(0, transport.finishSessionRequestCount)
    }

    @Test
    fun requestFailurePausesUntilExplicitContinueAndKeepsFailureMarker() = runTest {
        val transport = FakeProvisioningTransport(
            FakeProvisioningScenario(snapshotFailureAtCount = 2),
            backgroundScope,
        )
        val client = DefaultProvisioningClient(
            transport,
            backgroundScope,
            ProvisioningSessionMode.STRESS,
        )
        val controller = StressSessionController(
            client,
            backgroundScope,
            nowMs = { testScheduler.currentTime },
        )
        controller.start(bootstrap())

        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(StressSessionPhase.PAUSED_AFTER_FAILURE, controller.state.value.phase)
        assertTrue(controller.state.value.hadFailure)

        controller.continueAfterFailure()
        runCurrent()
        assertEquals(StressSessionPhase.RUNNING, controller.state.value.phase)
        assertEquals(3, transport.snapshotRequestCount)
        assertTrue(controller.state.value.hadFailure)
        assertEquals(transport.receivedRequestIds.distinct(), transport.receivedRequestIds)
    }

    @Test
    fun backgroundingIsTerminalAndNeverFinishesSession() = runTest {
        val transport = FakeProvisioningTransport(parentScope = backgroundScope)
        val client = DefaultProvisioningClient(
            transport,
            backgroundScope,
            ProvisioningSessionMode.STRESS,
        )
        val controller = StressSessionController(
            client,
            backgroundScope,
            nowMs = { testScheduler.currentTime },
        )
        controller.start(bootstrap())

        controller.failForBackground()
        runCurrent()

        assertEquals(StressSessionPhase.FAILED, controller.state.value.phase)
        assertEquals(StressFailureCode.APP_BACKGROUNDED, controller.state.value.failure)
        assertEquals(0, transport.finishSessionRequestCount)
    }

    private fun bootstrap(): ProvisioningBootstrap = ProvisioningBootstrapParser.parse(
        ProvisioningBootstrapParserTest.VALID_QR,
    )
}
