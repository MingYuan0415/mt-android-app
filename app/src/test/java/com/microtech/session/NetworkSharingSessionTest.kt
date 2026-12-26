package com.microtech.session

import com.microtech.link.network.NetworkConnector
import com.microtech.link.network.NetworkControl
import com.microtech.link.network.NetworkRoute
import com.microtech.link.network.NetworkSnapshot
import com.microtech.link.network.PhoneNetwork
import com.microtech.link.stream.DeviceStream
import com.microtech.link.stream.StreamEndpoint
import com.microtech.link.stream.StreamInfo
import com.microtech.link.stream.StreamPurpose
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NetworkSharingSessionTest {
    private class Store : SharingStore {
        val saved = mutableMapOf<UUID, SharingOptions>()
        override fun load(binding: UUID): NetworkSharingState {
            val options = saved[binding] ?: SharingOptions()
            return NetworkSharingState(binding, options.enabled, options.allowMetered)
        }
        override fun save(binding: UUID, options: SharingOptions) { saved[binding] = options }
        override fun add(binding: UUID, up: Long, down: Long) = Unit
    }

    private class Endpoint(
        override val info: StreamInfo = StreamInfo(239, 5),
        val binding: UUID = UUID.randomUUID(),
    ) : NetworkControl, StreamEndpoint {
        override val network: NetworkControl get() = this
        override val snapshots = MutableStateFlow(NetworkSnapshot(binding, 7, 0, NetworkRoute.WIFI, false, false))
        val writes = mutableListOf<ByteArray>()
        var delayEnable: CompletableDeferred<Unit>? = null
        var failNextEnable = false
        var opens = 0
        var closes = 0
        val states get() = writes.filter { it[0].toInt() == 1 }.map { it.last().toInt() }

        override suspend fun write(value: ByteArray) {
            writes += value
            if (value[0].toInt() == 1 && value.last().toInt() > 0) {
                if (failNextEnable) {
                    failNextEnable = false
                    throw IOException("temporary GATT failure")
                }
                delayEnable?.await()
            }
        }

        override suspend fun <T> withStream(purpose: StreamPurpose, use: suspend (DeviceStream) -> T): T {
            assertEquals(StreamPurpose.NETWORK, purpose)
            ++opens
            try {
                awaitCancellation()
            } finally {
                ++closes
            }
        }

        fun request(id: Int, playing: Boolean = false) {
            snapshots.value = snapshots.value.copy(request = id, active = playing, playback = playing)
        }
    }

    private val store = Store()
    private val endpoint = Endpoint()
    private val binding = endpoint.binding
    private val network = PhoneNetwork("Wi-Fi", false, NetworkConnector { _, _ -> error("No actual socket") })
    private val routes = MutableStateFlow<PhoneNetwork?>(network)
    private var busy = false

    private fun TestScope.session(device: Endpoint = endpoint) = NetworkSharingSession(
        backgroundScope, store, routes, { 1735689600000L }, { busy }, { testScheduler.currentTime },
    ).also { it.attach(device) }

    @Test
    fun disabledByDefaultAndAuthorizationFollowsOnlyTheBinding() = runTest {
        val owner = session()
        runCurrent()
        assertFalse(owner.state.value.enabled)
        assertTrue(owner.state.value.allowMetered)
        assertEquals(0, endpoint.states.last())
        owner.setEnabled(binding, true)
        runCurrent()
        assertTrue(owner.state.value.available)
        val replacement = Endpoint()
        owner.attach(replacement)
        owner.setEnabled(binding, true)
        runCurrent()
        assertFalse(owner.state.value.enabled)
        assertEquals(0, replacement.states.last())
        owner.attach(null)
        val restarted = session(Endpoint(binding = binding))
        runCurrent()
        assertTrue(restarted.state.value.available)
        restarted.attach(Endpoint(info = StreamInfo(239, 1)))
        assertEquals(NetworkSharingState(), restarted.state.value)
    }

    @Test
    fun playbackRecoveryUsesTheLastAuthorizedSnapshotOnlyUntilDetach() = runTest {
        val owner = session()
        owner.setEnabled(binding, true)
        runCurrent()
        assertEquals(null, owner.playbackBinding())
        endpoint.request(8, playing = true)
        assertEquals(binding, owner.playbackBinding())
        owner.setEnabled(binding, false)
        assertEquals(null, owner.playbackBinding())
        assertFalse(owner.sharingEnabled(binding))
        owner.setEnabled(binding, true)
        runCurrent()
        assertEquals(binding, owner.playbackBinding())
        owner.attach(null)
        assertEquals(null, owner.playbackBinding())
        assertTrue(owner.sharingEnabled(binding))
    }

    @Test
    fun restoredPolicyUsesNewGenerationAndRetriesTransientFailureWithoutAnotherToggle() = runTest {
        val owner = session()
        owner.setEnabled(binding, true)
        owner.setAllowMetered(binding, false)
        runCurrent()
        owner.attach(null)
        val fresh = Endpoint(binding = binding)
        fresh.snapshots.value = fresh.snapshots.value.copy(generation = 8)
        fresh.failNextEnable = true
        routes.value = network.copy(metered = true)
        owner.attach(fresh)
        runCurrent()
        assertTrue(owner.state.value.enabled)
        assertFalse(owner.state.value.allowMetered)
        assertFalse(owner.state.value.available)
        assertEquals(0, fresh.states.last())
        routes.value = network
        runCurrent()
        assertFalse(owner.state.value.available)
        advanceTimeBy(1500)
        assertTrue(owner.state.value.available)
        assertEquals(null, owner.state.value.error)
        assertEquals(listOf(1, 1), fresh.states.takeLast(2))
        assertEquals(8, fresh.writes.last()[1].toInt())
        owner.attach(null)
    }

    @Test
    fun retryCannotRestoreSharingAfterOptOutOrDetach() = runTest {
        val owner = session()
        endpoint.failNextEnable = true
        owner.setEnabled(binding, true)
        runCurrent()
        owner.setEnabled(binding, false)
        advanceTimeBy(2000)
        assertEquals(0, endpoint.states.last())
        assertFalse(owner.state.value.enabled)
        endpoint.failNextEnable = true
        owner.setEnabled(binding, true)
        runCurrent()
        owner.attach(null)
        val count = endpoint.writes.size
        advanceTimeBy(2000)
        assertEquals(count, endpoint.writes.size)
    }

    @Test
    fun policyChangeDuringAcknowledgementAlwaysRevokesTheDevice() = runTest {
        val sharing = session()
        runCurrent()
        val ack = CompletableDeferred<Unit>()
        endpoint.delayEnable = ack
        sharing.setEnabled(binding, true)
        runCurrent()
        assertEquals(1, endpoint.states.last())
        sharing.setEnabled(binding, false)
        ack.complete(Unit)
        runCurrent()
        assertEquals(0, endpoint.states.last())
        assertFalse(sharing.state.value.available)
        endpoint.request(1)
        runCurrent()
        assertEquals(0, endpoint.opens)
    }

    @Test
    fun rapidDisableAndEnableRestoresRelayAdmission() = runTest {
        val sharing = session()
        sharing.setEnabled(binding, true)
        runCurrent()
        endpoint.request(1)
        runCurrent()
        endpoint.request(0)
        runCurrent()
        sharing.setEnabled(binding, false)
        assertFalse(sharing.state.value.available)
        sharing.setEnabled(binding, true)
        runCurrent()
        assertTrue(sharing.state.value.available)
        assertEquals(1, endpoint.closes)
        endpoint.request(2)
        runCurrent()
        assertEquals(2, endpoint.opens)
    }

    @Test
    fun rapidReenableRetriesAnOpenStillPendingOnTheDevice() = runTest {
        val sharing = session()
        sharing.setEnabled(binding, true)
        runCurrent()
        endpoint.request(8)
        runCurrent()
        assertEquals(1, endpoint.opens)
        sharing.setEnabled(binding, false)
        sharing.setEnabled(binding, true)
        runCurrent()
        assertEquals(1, endpoint.closes)
        assertEquals(2, endpoint.opens)
        assertTrue(sharing.state.value.available)
    }

    @Test
    fun sameNetworkPreservesTransfersWhileMeteredLossAndReplacementCancel() = runTest {
        val owner = session()
        owner.setEnabled(binding, true)
        runCurrent()
        endpoint.request(4)
        runCurrent()
        endpoint.request(0, playing = true)
        routes.value = network.copy(metered = true)
        runCurrent()
        assertEquals(1, endpoint.opens)
        assertEquals(0, endpoint.closes)
        assertEquals(3, endpoint.states.last())
        owner.setAllowMetered(binding, false)
        runCurrent()
        assertEquals(1, endpoint.closes)
        assertEquals(0, endpoint.states.last())
        routes.value = network
        runCurrent()
        endpoint.request(7)
        runCurrent()
        assertEquals(2, endpoint.opens)
        endpoint.request(0)
        runCurrent()
        routes.value = network.copy(connector = NetworkConnector { _, _ -> error("Replacement") })
        runCurrent()
        assertEquals(2, endpoint.closes)
        assertEquals(listOf(0, 1), endpoint.states.takeLast(2))
        routes.value = null
        runCurrent()
        assertFalse(owner.state.value.available)
        assertEquals(0, endpoint.states.last())
    }

    @Test
    fun losingTheNetworkMonitorClosesAnActiveTunnelAndWithdrawsAvailability() = runTest {
        val fail = CompletableDeferred<Unit>()
        val monitor = flow {
            emit(network)
            fail.await()
            throw SecurityException("network access revoked")
        }
        val sharing = NetworkSharingSession(backgroundScope, store, monitor, { null }, { false })
        sharing.attach(endpoint)
        sharing.setEnabled(binding, true)
        runCurrent()
        endpoint.request(1, playing = true)
        runCurrent()
        assertEquals(1, endpoint.opens)
        fail.complete(Unit)
        runCurrent()
        assertEquals(1, endpoint.closes)
        assertEquals(0, endpoint.states.last())
        assertFalse(sharing.state.value.available)
        assertFalse(sharing.state.value.active)
        assertTrue(sharing.state.value.error != null)
    }

    @Test
    fun networkTimeBecomingAvailableLaterDoesNotRequireAnotherConnection() = runTest {
        var utc: Long? = null
        val owner = NetworkSharingSession(backgroundScope, store, routes, { utc }, { false })
        endpoint.snapshots.value = endpoint.snapshots.value.copy(route = NetworkRoute.PHONE)
        owner.attach(endpoint)
        owner.setEnabled(binding, true)
        runCurrent()
        assertFalse(endpoint.writes.any { it[0].toInt() == 3 })
        utc = 1735689600000L
        advanceTimeBy(121000)
        assertEquals(1, endpoint.writes.count { it[0].toInt() == 3 })
        owner.attach(null)
    }

    @Test
    fun pendingRequestIsCoalescedAndClockFollowsWifiFallback() = runTest {
        val owner = session()
        owner.setEnabled(binding, true)
        runCurrent()
        endpoint.request(10)
        runCurrent()
        endpoint.snapshots.value = endpoint.snapshots.value.copy(route = NetworkRoute.PHONE)
        runCurrent()
        endpoint.request(10, playing = true)
        runCurrent()
        assertEquals(1, endpoint.opens)
        assertEquals(1, endpoint.writes.count { it[0].toInt() == 3 })
        assertTrue(runCatching { owner.beforeFile(endpoint) }.exceptionOrNull() is NetworkPlaybackBusy)
        endpoint.request(0)
        runCurrent()
        owner.beforeFile(endpoint)
        assertEquals(1, endpoint.closes)
        owner.attach(null)
        endpoint.request(11)
        runCurrent()
        assertEquals(1, endpoint.opens)
    }

    @Test
    fun busyFilesRejectOnlySingleChannelPeersAndAllowTheNextRequest() = runTest {
        val owner = session()
        owner.setEnabled(binding, true)
        busy = true
        runCurrent()
        endpoint.request(6)
        runCurrent()
        assertTrue(owner.state.value.busy)
        assertEquals(0, endpoint.opens)
        val reject = endpoint.writes.last()
        assertEquals(2, reject[0].toInt())
        assertEquals(7, reject.last().toInt())
        busy = false
        advanceTimeBy(1100)
        assertFalse(owner.state.value.busy)
        endpoint.request(7)
        runCurrent()
        assertEquals(1, endpoint.opens)
        val dual = Endpoint(StreamInfo(239, 13), binding)
        owner.attach(dual)
        busy = true
        runCurrent()
        dual.request(1, playing = true)
        runCurrent()
        owner.beforeFile(dual)
        assertEquals(1, dual.opens)
        assertEquals(0, dual.closes)
        owner.attach(null)
        runCurrent()
        assertEquals(1, dual.closes)
    }
}
