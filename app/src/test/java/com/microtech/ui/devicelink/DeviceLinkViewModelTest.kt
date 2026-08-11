package com.microtech.ui.devicelink

import com.microtech.link.DeviceLinkRepository
import com.microtech.link.FakeCredentialVault
import com.microtech.link.FakeDeviceLinkDevice
import com.microtech.link.FakeJournalStore
import com.microtech.link.FakeLinkDeviceProtocol
import com.microtech.link.FakeLinkTransport
import com.microtech.link.LinkErrorDomain
import com.microtech.link.RepositoryState
import com.microtech.link.contract.v1.LinkError
import com.microtech.link.storage.BindingJournal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceLinkViewModelTest {
    private val mainDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUpMainDispatcher() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun resetMainDispatcher() {
        Dispatchers.resetMain()
    }

    @Test
    fun hostBecomingReadyDuringBusyOperationTriggersRecoveryAfterCompletion() = runTest {
        val fixture = fixture()
        fixture.repository.initialize()
        advanceUntilIdle()
        val viewModel = DeviceLinkViewModel(fixture.repository)
        runCurrent()

        val loadGate = CompletableDeferred<Unit>()
        fixture.store.loadGate = loadGate
        fixture.repository.disconnectForHostLoss()
        runCurrent()
        assertTrue(fixture.repository.operationBusy.value)

        viewModel.onHostStateChanged(
            DeviceLinkHostState(bluetoothPermissionGranted = true, bluetoothEnabled = true),
        )
        loadGate.complete(Unit)
        advanceUntilIdle()

        assertTrue(fixture.repository.state.value is RepositoryState.Ready)
        assertEquals(1, fixture.transport.connectCount)
        fixture.repository.shutdown()
    }

    @Test
    fun automaticRecoveryRunsOncePerHostGenerationAndJournalVersion() = runTest {
        val fixture = fixture()
        fixture.repository.initialize()
        advanceUntilIdle()
        val viewModel = DeviceLinkViewModel(fixture.repository)
        runCurrent()

        val ready = DeviceLinkHostState(bluetoothPermissionGranted = true, bluetoothEnabled = true)
        viewModel.onHostStateChanged(ready)
        advanceUntilIdle()
        val connectionsAfterRecovery = fixture.transport.connectCount

        viewModel.onHostStateChanged(ready)
        advanceUntilIdle()
        assertEquals(connectionsAfterRecovery, fixture.transport.connectCount)
        fixture.repository.shutdown()
    }

    @Test
    fun failedAutomaticRecoveryDoesNotLoopWithinTheSameHostGeneration() = runTest {
        val fixture = fixture(
            recoveryError = LinkError.LINK_ERROR_UNAVAILABLE,
            commitUnknown = true,
        )
        fixture.repository.initialize()
        advanceUntilIdle()
        val viewModel = DeviceLinkViewModel(fixture.repository)
        runCurrent()

        viewModel.onHostStateChanged(
            DeviceLinkHostState(bluetoothPermissionGranted = true, bluetoothEnabled = true),
        )
        advanceUntilIdle()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.RECOVERY_PENDING),
            fixture.repository.state.value,
        )
        val connectionsAfterFailure = fixture.transport.connectCount
        advanceUntilIdle()
        assertEquals(connectionsAfterFailure, fixture.transport.connectCount)

        viewModel.onHostStateChanged(
            DeviceLinkHostState(
                bluetoothPermissionGranted = false,
                bluetoothEnabled = false,
            ),
        )
        advanceUntilIdle()
        val retryGate = CompletableDeferred<Unit>()
        fixture.transport.connectGate = retryGate
        viewModel.onHostStateChanged(
            DeviceLinkHostState(bluetoothPermissionGranted = true, bluetoothEnabled = true),
        )
        runCurrent()
        assertEquals(connectionsAfterFailure + 1, fixture.transport.connectCount)
        retryGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.RECOVERY_PENDING),
            fixture.repository.state.value,
        )
        assertEquals(connectionsAfterFailure + 1, fixture.transport.connectCount)
        fixture.repository.shutdown()
    }

    private suspend fun kotlinx.coroutines.test.TestScope.fixture(
        recoveryError: LinkError? = null,
        commitUnknown: Boolean = false,
    ): Fixture {
        val protocol = FakeLinkDeviceProtocol(recoveryError = recoveryError).also { it.committed = true }
        val device = FakeDeviceLinkDevice(protocol.applicationPassword, protocol::handle)
        val transport = FakeLinkTransport(device)
        val store = FakeJournalStore()
        val unknownJournal = BindingJournal.NONE.prepare(
            bootId = 42,
            authorizationTxnId = protocol.txnId,
            credentialId = protocol.credentialId,
            wrappedCredential = protocol.applicationPassword,
            expiresAtMillis = 100_000,
            nowMillis = 0,
        ).markCommitInFlight(1)
        val journal = if (commitUnknown) {
            unknownJournal
        } else {
            unknownJournal.markCommitted(protocol.deviceAuthId, 2)
        }
        store.save(journal)
        val repository = DeviceLinkRepository(
            transportFactory = { transport },
            vault = FakeCredentialVault(),
            journalStore = store,
            clock = { testScheduler.currentTime },
            monotonicClock = { testScheduler.currentTime },
            commitPollIntervalMillis = 1_000,
            scope = this,
        )
        return Fixture(repository, transport, store)
    }

    private data class Fixture(
        val repository: DeviceLinkRepository,
        val transport: FakeLinkTransport,
        val store: FakeJournalStore,
    )
}
