package com.microtech.link

import com.microtech.link.qr.LinkQrParser
import com.microtech.link.storage.BindingJournal
import com.microtech.link.storage.BindingJournalCorruptedException
import com.microtech.link.storage.BindingJournalState
import com.microtech.link.tlv.LinkError
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceLinkRepositoryTest {
    @Test
    fun refreshRestoresLongTermSessionBeforeReadingSnapshot() = runTest {
        val fixture = harness(FakeLinkDeviceProtocol(), this)

        fixture.repository.startBinding(validQr())
        advanceUntilIdle()
        assertTrue(fixture.repository.state.value is RepositoryState.Ready)

        fixture.repository.refreshSnapshot()
        advanceUntilIdle()

        assertTrue(fixture.repository.state.value is RepositoryState.Ready)
        assertEquals(2, fixture.transport.connectCount)
        fixture.repository.shutdown()
    }

    @Test
    fun rapidReplacementWaitsForEntirePredecessorChain() = runTest {
        val fixture = harness(FakeLinkDeviceProtocol(), this)
        val gate = CompletableDeferred<Unit>()
        fixture.transport.connectGate = gate
        fixture.transport.ignoreConnectCancellation = true

        fixture.repository.startBinding(validQr())
        runCurrent()
        assertTrue(fixture.repository.state.value is RepositoryState.Connecting)

        fixture.repository.recover()
        fixture.repository.clearLocalBinding()
        runCurrent()

        assertTrue(fixture.repository.state.value is RepositoryState.Connecting)
        fixture.transport.emitDisconnected()
        runCurrent()
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(RepositoryState.Idle, fixture.repository.state.value)
        assertEquals(1, fixture.transport.connectCount)
        fixture.repository.shutdown()
    }

    @Test
    fun staleClearConfirmationCannotDeleteANewerJournal() = runTest {
        val protocol = FakeLinkDeviceProtocol()
        val fixture = harness(protocol, this)
        fixture.repository.startBinding(validQr())
        advanceUntilIdle()
        val current = requireNotNull(fixture.store.load())
        val newer = current.onDeviceBootChanged(newBootId = 99L, nowMillis = 0L)
        assertTrue(newer.updatedAtMillis > current.updatedAtMillis)
        fixture.store.save(newer)
        val disconnectsBeforeClear = fixture.transport.disconnectCount

        fixture.repository.clearLocalBinding(expectedUpdatedAtMillis = current.updatedAtMillis)
        advanceUntilIdle()

        assertEquals(BindingJournalState.COMMITTED, fixture.store.load()?.state)
        assertEquals(99L, fixture.store.load()?.bootId)
        assertTrue(fixture.repository.state.value is RepositoryState.Ready)
        assertEquals(disconnectsBeforeClear, fixture.transport.disconnectCount)
        fixture.repository.shutdown()
    }

    @Test
    fun clearConfirmationCannotCancelAnInFlightRefresh() = runTest {
        val protocol = FakeLinkDeviceProtocol()
        val fixture = harness(protocol, this)
        fixture.repository.startBinding(validQr())
        advanceUntilIdle()
        val updatedAtMillis = requireNotNull(fixture.store.load()).updatedAtMillis
        val reconnectGate = CompletableDeferred<Unit>()
        fixture.transport.connectGate = reconnectGate

        fixture.repository.refreshSnapshot()
        runCurrent()
        fixture.repository.clearLocalBinding(updatedAtMillis)
        reconnectGate.complete(Unit)
        advanceUntilIdle()

        assertTrue(fixture.repository.state.value is RepositoryState.Ready)
        assertEquals(BindingJournalState.COMMITTED, fixture.store.load()?.state)
        fixture.repository.shutdown()
    }

    @Test
    fun clearStorageFailureIsVisible() = runTest {
        val fixture = harness(FakeLinkDeviceProtocol(), this)
        fixture.store.clearFailure = IllegalStateException("storage unavailable")

        fixture.repository.clearLocalBinding()
        advanceUntilIdle()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.STORAGE),
            fixture.repository.state.value,
        )
        fixture.repository.shutdown()
    }

    @Test
    fun initializationPublishesPersistedJournalAndIsIdempotent() = runTest {
        val protocol = FakeLinkDeviceProtocol()
        val fixture = harness(protocol, this)
        fixture.store.save(commitUnknown(protocol))

        fixture.repository.initialize()
        fixture.repository.initialize()
        advanceUntilIdle()

        assertEquals(RepositoryInitializationState.Ready, fixture.repository.initialization.value)
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, fixture.repository.journal.value?.state)
        fixture.repository.shutdown()
    }

    @Test
    fun initializationCanRetryAfterTransientStorageFailure() = runTest {
        val diagnostics = mutableListOf<LinkDiagnosticEvent>()
        val fixture = harness(FakeLinkDeviceProtocol(), this, diagnostics = diagnostics)
        fixture.store.loadFailure = IllegalStateException("storage unavailable")

        fixture.repository.initialize()
        advanceUntilIdle()

        assertEquals(RepositoryInitializationState.Failed, fixture.repository.initialization.value)
        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.STORAGE),
            fixture.repository.state.value,
        )
        assertEquals(
            listOf(
                LinkDiagnosticEvent(
                    operation = LinkDiagnosticOperation.INITIALIZE,
                    stage = LinkDiagnosticStage.PERSISTENCE,
                    domain = LinkErrorDomain.STORAGE,
                    reason = LinkDiagnosticReason.PERSISTENCE_FAILURE,
                    check = LinkDiagnosticCheck.JOURNAL_LOAD,
                    journalState = LinkDiagnosticJournalState.UNAVAILABLE,
                ),
            ),
            diagnostics,
        )

        fixture.store.loadFailure = null
        val retryGate = CompletableDeferred<Unit>()
        fixture.store.loadGate = retryGate
        fixture.repository.initialize()
        runCurrent()

        assertEquals(RepositoryInitializationState.Loading, fixture.repository.initialization.value)

        retryGate.complete(Unit)
        advanceUntilIdle()

        assertEquals(RepositoryInitializationState.Ready, fixture.repository.initialization.value)
        assertEquals(RepositoryState.Idle, fixture.repository.state.value)
        fixture.repository.shutdown()
    }

    @Test
    fun initializationDistinguishesJournalCorruption() = runTest {
        val diagnostics = mutableListOf<LinkDiagnosticEvent>()
        val fixture = harness(FakeLinkDeviceProtocol(), this, diagnostics = diagnostics)
        fixture.store.loadFailure = BindingJournalCorruptedException("canary payload")

        fixture.repository.initialize()
        advanceUntilIdle()

        assertEquals(RepositoryInitializationState.Failed, fixture.repository.initialization.value)
        assertEquals(
            listOf(
                LinkDiagnosticEvent(
                    operation = LinkDiagnosticOperation.INITIALIZE,
                    stage = LinkDiagnosticStage.PERSISTENCE,
                    domain = LinkErrorDomain.STORAGE,
                    reason = LinkDiagnosticReason.JOURNAL_CORRUPT,
                    check = LinkDiagnosticCheck.JOURNAL_LOAD,
                    journalState = LinkDiagnosticJournalState.UNAVAILABLE,
                ),
            ),
            diagnostics,
        )
        fixture.repository.shutdown()
    }

    @Test
    fun cancelKeepsCommitUnknownRecoverable() = runTest {
        val protocol = FakeLinkDeviceProtocol()
        val fixture = harness(protocol, this)
        fixture.store.save(commitUnknown(protocol))
        fixture.repository.initialize()
        advanceUntilIdle()

        fixture.repository.cancelBinding()
        advanceUntilIdle()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.RECOVERY_PENDING),
            fixture.repository.state.value,
        )
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, fixture.repository.journal.value?.state)
        fixture.repository.shutdown()
    }

    @Test
    fun cancelCannotReportCommittedBindingAsCancelled() = runTest {
        val protocol = FakeLinkDeviceProtocol()
        val fixture = harness(protocol, this)
        fixture.store.save(commitUnknown(protocol).markCommitted(protocol.deviceAuthId, 2))
        fixture.repository.initialize()
        advanceUntilIdle()

        fixture.repository.cancelBinding()
        advanceUntilIdle()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.TRANSPORT),
            fixture.repository.state.value,
        )
        assertEquals(BindingJournalState.COMMITTED, fixture.repository.journal.value?.state)
        fixture.repository.shutdown()
    }

    @Test
    fun clearFailureKeepsLastPublishedJournal() = runTest {
        val protocol = FakeLinkDeviceProtocol()
        val fixture = harness(protocol, this)
        val current = commitUnknown(protocol)
        fixture.store.save(current)
        fixture.repository.initialize()
        advanceUntilIdle()
        fixture.store.clearFailure = IllegalStateException("storage unavailable")

        fixture.repository.clearLocalBinding(current.updatedAtMillis)
        advanceUntilIdle()

        assertEquals(RepositoryState.Failed(LinkErrorDomain.STORAGE), fixture.repository.state.value)
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, fixture.repository.journal.value?.state)
        fixture.repository.shutdown()
    }

    @Test
    fun recoveryPublishesNullAfterDurableClearReturnedFailure() = runTest {
        val protocol = FakeLinkDeviceProtocol()
        val fixture = harness(protocol, this)
        val current = commitUnknown(protocol).markCommitted(protocol.deviceAuthId, 2)
        fixture.store.save(current)
        fixture.repository.initialize()
        advanceUntilIdle()
        fixture.store.clearReturnFailure = IllegalStateException("clear result unavailable")

        fixture.repository.clearLocalBinding(current.updatedAtMillis)
        advanceUntilIdle()

        assertEquals(RepositoryState.Failed(LinkErrorDomain.STORAGE), fixture.repository.state.value)
        assertEquals(BindingJournalState.COMMITTED, fixture.repository.journal.value?.state)
        assertNull(fixture.store.load())

        fixture.repository.recover()
        advanceUntilIdle()

        assertEquals(RepositoryState.Idle, fixture.repository.state.value)
        assertNull(fixture.repository.journal.value)
        assertEquals(0, fixture.transport.connectCount)
        fixture.repository.shutdown()
    }

    @Test
    fun cancelSaveFailureKeepsPreparedJournal() = runTest {
        val protocol = FakeLinkDeviceProtocol()
        val fixture = harness(protocol, this)
        fixture.store.save(prepared(protocol))
        fixture.repository.initialize()
        advanceUntilIdle()
        fixture.store.saveFailure = IllegalStateException("storage unavailable")

        fixture.repository.cancelBinding()
        advanceUntilIdle()

        assertEquals(RepositoryState.Failed(LinkErrorDomain.STORAGE), fixture.repository.state.value)
        assertEquals(BindingJournalState.PREPARED, fixture.repository.journal.value?.state)
        fixture.repository.shutdown()
    }

    @Test
    fun hostLossKeepsCommitUnknownInRecoveryPendingState() = runTest {
        val protocol = FakeLinkDeviceProtocol()
        val fixture = harness(protocol, this)
        val current = commitUnknown(protocol)
        fixture.store.save(current)
        fixture.repository.initialize()
        advanceUntilIdle()

        fixture.repository.disconnectForHostLoss()
        advanceUntilIdle()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.RECOVERY_PENDING),
            fixture.repository.state.value,
        )
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, fixture.repository.journal.value?.state)
        fixture.repository.shutdown()
    }

    @Test
    fun unconditionalClearBypassesCorruptJournalLoad() = runTest {
        val fixture = harness(FakeLinkDeviceProtocol(), this)
        fixture.store.loadFailure = IllegalArgumentException("journal is corrupt")

        fixture.repository.clearLocalBinding()
        advanceUntilIdle()

        assertEquals(RepositoryState.Idle, fixture.repository.state.value)
        fixture.store.loadFailure = null
        assertNull(fixture.store.load())
        fixture.repository.shutdown()
    }

    @Test
    fun duplicateQrWhileBindingDoesNotRestartTransport() = runTest {
        val fixture = harness(FakeLinkDeviceProtocol(), this)
        val duplicate = validQr()

        fixture.repository.startBinding(validQr())
        fixture.repository.startBinding(duplicate)
        advanceUntilIdle()

        assertEquals(1, fixture.transport.connectCount)
        assertTrue(duplicate.popCopy().all { it == 0.toByte() })
        assertTrue(duplicate.discriminatorCopy().all { it == 0.toByte() })
        fixture.repository.shutdown()
    }

    @Test
    fun gattProfileFailureIsReportedSeparatelyFromTransportFailure() = runTest {
        val fixture = harness(FakeLinkDeviceProtocol(), this)
        fixture.transport.connectFailure = LinkException.GattProfile(
            "Device Link service is unavailable",
        )

        fixture.repository.startBinding(validQr())
        advanceUntilIdle()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.GATT_PROFILE),
            fixture.repository.state.value,
        )
        fixture.repository.shutdown()
    }

    @Test
    fun bindingRejectsPublicStateAfterBindingWindowCloses() = runTest {
        val protocol = FakeLinkDeviceProtocol()
        val fixture = harness(protocol, this)
        fixture.transport.bindable = false

        fixture.repository.startBinding(validQr())
        advanceUntilIdle()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.PROTOCOL),
            fixture.repository.state.value,
        )
        assertTrue(protocol.observedRequests.isEmpty())
        assertNull(fixture.store.load())
        fixture.repository.shutdown()
    }

    @Test
    fun gattSecurityFailureIsReportedSeparatelyFromProtocolAuthentication() = runTest {
        val fixture = harness(FakeLinkDeviceProtocol(), this)
        fixture.transport.connectFailure = LinkException.GattSecurity(
            status = 0x05,
            message = "descriptor write rejected by GATT security (status=5)",
        )

        fixture.repository.startBinding(validQr())
        advanceUntilIdle()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.GATT_SECURITY),
            fixture.repository.state.value,
        )
        fixture.repository.shutdown()
    }

    @Test
    fun transportTimeoutsKeepTheirExactFailureStage() = runTest {
        val cases = listOf(
            LinkTransportTimeoutKind.GATT_COMMAND to
                LinkDiagnosticCheck.GATT_COMMAND_TIMEOUT,
            LinkTransportTimeoutKind.RESPONSE_START to
                LinkDiagnosticCheck.RESPONSE_START_TIMEOUT,
            LinkTransportTimeoutKind.REASSEMBLY_IDLE to
                LinkDiagnosticCheck.REASSEMBLY_IDLE_TIMEOUT,
        )
        for ((kind, check) in cases) {
            val diagnostics = mutableListOf<LinkDiagnosticEvent>()
            val fixture = harness(
                FakeLinkDeviceProtocol(),
                this,
                diagnostics = diagnostics,
            )
            fixture.transport.failNextExchange = LinkException.TransportTimeout(
                kind,
                "canary timeout details",
            )

            fixture.repository.startBinding(validQr())
            advanceUntilIdle()

            assertEquals(
                "kind=$kind",
                RepositoryState.Failed(LinkErrorDomain.TRANSPORT),
                fixture.repository.state.value,
            )
            assertEquals(
                "kind=$kind",
                listOf(
                    LinkDiagnosticEvent(
                        operation = LinkDiagnosticOperation.BIND,
                        stage = LinkDiagnosticStage.SECURITY_BOOTSTRAP,
                        domain = LinkErrorDomain.TRANSPORT,
                        reason = LinkDiagnosticReason.TRANSPORT,
                        check = check,
                        journalState = LinkDiagnosticJournalState.NONE,
                    ),
                ),
                diagnostics,
            )
            fixture.repository.shutdown()
            advanceUntilIdle()
        }
    }

    @Test
    fun confirmationPublicStateReadUsesTheConfirmationStage() = runTest {
        val diagnostics = mutableListOf<LinkDiagnosticEvent>()
        val fixture = harness(
            FakeLinkDeviceProtocol(),
            this,
            diagnostics = diagnostics,
        )
        fixture.transport.failPublicStateReadAtCall = 3
        fixture.transport.publicStateReadFailure = LinkException.TransportTimeout(
            LinkTransportTimeoutKind.GATT_COMMAND,
            "canary timeout details",
        )

        fixture.repository.startBinding(validQr())
        advanceUntilIdle()

        assertEquals(RepositoryState.Failed(LinkErrorDomain.TRANSPORT), fixture.repository.state.value)
        assertEquals(
            listOf(
                LinkDiagnosticEvent(
                    operation = LinkDiagnosticOperation.BIND,
                    stage = LinkDiagnosticStage.CONFIRMATION,
                    domain = LinkErrorDomain.TRANSPORT,
                    reason = LinkDiagnosticReason.TRANSPORT,
                    check = LinkDiagnosticCheck.GATT_COMMAND_TIMEOUT,
                    journalState = LinkDiagnosticJournalState.NONE,
                ),
            ),
            diagnostics,
        )
        fixture.repository.shutdown()
    }

    @Test
    fun existingBondReplacementRequiresAnExplicitSystemReset() = runTest {
        val fixture = harness(FakeLinkDeviceProtocol(), this)
        fixture.transport.connectFailure = LinkException.BondReplacementRequired(
            "existing Android bond must be removed before replacement bootstrap",
        )

        fixture.repository.startBinding(validQr())
        advanceUntilIdle()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.BOND_REPLACEMENT_REQUIRED),
            fixture.repository.state.value,
        )
        assertNull(fixture.store.load())
        fixture.repository.shutdown()
    }

    @Test
    fun bootstrapGattFailureKeepsItsErrorDomain() = runTest {
        val fixture = harness(FakeLinkDeviceProtocol(), this)
        fixture.transport.failNextExchange = LinkException.GattSecurity(
            status = 0x05,
            message = "handshake write rejected",
        )

        fixture.repository.startBinding(validQr())
        advanceUntilIdle()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.GATT_SECURITY),
            fixture.repository.state.value,
        )
        fixture.repository.shutdown()
    }

    @Test
    fun malformedEncryptedEnvelopeIsReportedAsProtocol() = runTest {
        val protocol = FakeLinkDeviceProtocol(malformedResponseOnce = true)
        val fixture = harness(protocol, this)

        fixture.repository.startBinding(validQr())
        advanceUntilIdle()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.PROTOCOL),
            fixture.repository.state.value,
        )
        fixture.repository.shutdown()
    }

    @Test
    fun malformedPublicStateShapeIsReportedAsProtocol() = runTest {
        val fixture = harness(FakeLinkDeviceProtocol(), this)
        fixture.transport.publicProtocolMajor = 128

        fixture.repository.startBinding(validQr())
        advanceUntilIdle()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.PROTOCOL),
            fixture.repository.state.value,
        )
        fixture.repository.shutdown()
    }

    @Test
    fun standaloneTransportCancellationIsReportedAsFailure() = runTest {
        val fixture = harness(FakeLinkDeviceProtocol(), this)
        fixture.transport.failNextExchange = kotlinx.coroutines.CancellationException(
            "transport callback cancelled",
        )

        fixture.repository.startBinding(validQr())
        advanceUntilIdle()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.TRANSPORT),
            fixture.repository.state.value,
        )
        assertEquals(null, fixture.repository.journal.value)
        fixture.repository.shutdown()
    }

    @Test
    fun cancellingPreparedBindingClearsPendingJournal() = runTest {
        val fixture = harness(FakeLinkDeviceProtocol(confirmationsRequired = 100), this)

        fixture.repository.startBinding(validQr())
        runCurrent()
        assertEquals(BindingJournalState.PREPARED, fixture.store.load()?.state)

        fixture.repository.cancelBinding()
        advanceUntilIdle()

        assertEquals(RepositoryState.Idle, fixture.repository.state.value)
        assertEquals(BindingJournalState.NONE, fixture.store.load()?.state)
        fixture.repository.shutdown()
    }

    @Test
    fun bindsWithConfirmationRetryAndBecomesReady() = runTest {
        val protocol = FakeLinkDeviceProtocol(confirmationsRequired = 1)
        val fixture = harness(protocol, this)
        val repository = fixture.repository

        repository.startBinding(validQr())
        advanceUntilIdle()

        assertTrue("state=${repository.state.value}", repository.state.value is RepositoryState.Ready)
        assertEquals(2, protocol.commitRequestCount)
        val journal = fixture.store.load()
        assertEquals(BindingJournalState.COMMITTED, journal?.state)
        assertEquals(protocol.credentialId.toList(), journal!!.credentialId.toList())
        assertEquals(protocol.deviceAuthId.toList(), journal.deviceAuthorizationId!!.toList())
        val capabilities = protocol.observedRequests.first {
            it.methodId == LinkConstants.METHOD_GET_MANIFEST
        }
        assertEquals(LinkChannel.SESSION, capabilities.channel)
        repository.shutdown()
    }

    @Test
    fun wifiCapabilityTracksTheManifestAndClearsWithTheJournal() = runTest {
        val protocol = FakeLinkDeviceProtocol(
            manifest = FakeLinkDeviceProtocol.defaultManifest().copy(
                domains = FakeLinkDeviceProtocol.defaultManifest().domains + wifiDomain(),
            ),
        )
        val fixture = harness(protocol, this)

        fixture.repository.startBinding(validQr())
        advanceUntilIdle()
        assertTrue(fixture.repository.state.value is RepositoryState.Ready)
        assertTrue(fixture.repository.wifiEnabled)
        assertEquals((1..8).toSet(), fixture.repository.wifiMethods)

        fixture.repository.clearLocalBinding()
        advanceUntilIdle()
        assertEquals(RepositoryState.Idle, fixture.repository.state.value)
        assertEquals(false, fixture.repository.wifiEnabled)
        assertTrue(fixture.repository.wifiMethods.isEmpty())
        fixture.repository.shutdown()
    }

    @Test
    fun recoveryLoadingNullJournalInvalidatesWifiCapability() = runTest {
        val protocol = FakeLinkDeviceProtocol(
            manifest = FakeLinkDeviceProtocol.defaultManifest().copy(
                domains = FakeLinkDeviceProtocol.defaultManifest().domains + wifiDomain(),
            ),
        )
        val fixture = harness(protocol, this)
        fixture.repository.startBinding(validQr())
        advanceUntilIdle()
        assertTrue(fixture.repository.state.value is RepositoryState.Ready)
        assertTrue(fixture.repository.wifiEnabled)

        /* Simulate a durable store rollback so recovery loads null. */
        fixture.store.clear()
        fixture.repository.recover()
        advanceUntilIdle()

        assertEquals(RepositoryState.Idle, fixture.repository.state.value)
        assertEquals(false, fixture.repository.wifiEnabled)
        assertTrue(fixture.repository.wifiMethods.isEmpty())
        fixture.repository.shutdown()
    }

    @Test
    fun bindFirstPublicDeviceDerivesThePasswordAndBecomesReady() = runTest {
        val protocol = FakeLinkDeviceProtocol()
        val instanceId = 0x123456
        val publicPassword = com.microtech.link.security.PublicSrp.derive(
            com.microtech.link.security.PublicSrp.instanceIdBytes(instanceId),
        )
        val factoryCalls = mutableListOf<Triple<Int?, Boolean, Int?>>()
        val device = FakeDeviceLinkDevice(publicPassword) { channel, plaintext ->
            protocol.handle(channel, plaintext)
        }
        protocol.onCommitSuccess = {
            device.switchToLongTerm(protocol.applicationPassword)
        }
        val transport = FakeLinkTransport(device).also {
            it.publicInstanceId = instanceId
            it.bindable = false
            it.publicDiscovery = true
        }
        val store = FakeJournalStore()
        val repository = DeviceLinkRepository(
            transportFactory = { discriminator, publicDiscovery, publicInstanceId ->
                factoryCalls += Triple(discriminator, publicDiscovery, publicInstanceId)
                transport
            },
            vault = FakeCredentialVault(),
            journalStore = store,
            clock = { testScheduler.currentTime },
            monotonicClock = { testScheduler.currentTime },
            commitPollIntervalMillis = 1_000,
            scope = this,
        )
        try {
            repository.bindFirstPublicDevice()
            advanceUntilIdle()

            assertTrue(repository.state.value is RepositoryState.Ready)
            assertEquals(BindingJournalState.COMMITTED, store.load()?.state)
            /* Discovery scan (any public) then binding scan (exact id). */
            assertEquals(Triple(null, true, null), factoryCalls[0])
            assertEquals(Triple(null, true, instanceId), factoryCalls[1])
        } finally {
            publicPassword.fill(0)
            repository.shutdown()
        }
    }

    @Test
    fun bindFirstPublicDeviceDiscoveryFailureIsReported() = runTest {
        val protocol = FakeLinkDeviceProtocol()
        val device = FakeDeviceLinkDevice(validQr().popCopy()) { channel, plaintext ->
            protocol.handle(channel, plaintext)
        }
        val transport = FakeLinkTransport(device).also {
            it.connectFailure = LinkException.InvalidWire("no public devices found")
        }
        val store = FakeJournalStore()
        val repository = DeviceLinkRepository(
            transportFactory = { _, _, _ -> transport },
            vault = FakeCredentialVault(),
            journalStore = store,
            clock = { testScheduler.currentTime },
            monotonicClock = { testScheduler.currentTime },
            commitPollIntervalMillis = 1_000,
            scope = this,
        )
        repository.bindFirstPublicDevice()
        advanceUntilIdle()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.TRANSPORT),
            repository.state.value,
        )
        assertEquals(null, store.load())
        repository.shutdown()
    }

    @Test
    fun boundDevicePublicCandidateIsReadOnly() = runTest {
        /* A bound device keeps public discovery as advertising: the public
         * candidate may read but the single administrator slot is occupied,
         * so AuthorizePrepare answers RESOURCE_EXHAUSTED. */
        val protocol = FakeLinkDeviceProtocol(prepareError = LinkError.RESOURCE_EXHAUSTED)
        val instanceId = 0x123456
        val publicPassword = com.microtech.link.security.PublicSrp.derive(
            com.microtech.link.security.PublicSrp.instanceIdBytes(instanceId),
        )
        val device = FakeDeviceLinkDevice(publicPassword) { channel, plaintext ->
            protocol.handle(channel, plaintext)
        }
        val transport = FakeLinkTransport(device).also {
            it.publicInstanceId = instanceId
            it.bindable = false
            it.publicDiscovery = true
        }
        val store = FakeJournalStore()
        val repository = DeviceLinkRepository(
            transportFactory = { _, _, _ -> transport },
            vault = FakeCredentialVault(),
            journalStore = store,
            clock = { testScheduler.currentTime },
            monotonicClock = { testScheduler.currentTime },
            commitPollIntervalMillis = 1_000,
            scope = this,
        )
        try {
            repository.bindFirstPublicDevice()
            advanceUntilIdle()

            assertEquals(
                RepositoryState.Failed(LinkErrorDomain.PROTOCOL),
                repository.state.value,
            )
            assertEquals(null, store.load())
        } finally {
            publicPassword.fill(0)
            repository.shutdown()
        }
    }

    @Test
    fun prepareInvalidArgumentIsADefinitiveNegativeResult() = runTest {
        /* INVALID_ARGUMENT is in AuthorizePrepare's frozen allowed_statuses:
         * the device rejected the permission list, which is a definitive
         * negative (journal stays NONE, no recovery state). */
        val protocol = FakeLinkDeviceProtocol(prepareError = LinkError.INVALID_ARGUMENT)
        val diagnostics = mutableListOf<LinkDiagnosticEvent>()
        val fixture = harness(protocol, this, diagnostics = diagnostics)

        fixture.repository.startBinding(validQr())
        advanceUntilIdle()

        assertEquals(RepositoryState.Failed(LinkErrorDomain.PROTOCOL), fixture.repository.state.value)
        assertEquals(null, fixture.store.load())
        assertEquals(LinkDiagnosticStage.AUTHORIZE_PREPARE, diagnostics.last().stage)
        assertEquals(LinkDiagnosticReason.CONTRACT_MISMATCH, diagnostics.last().reason)
        assertEquals(LinkDiagnosticCheck.PREPARE_RESPONSE, diagnostics.last().check)
        fixture.repository.shutdown()
    }

    @Test
    fun internalEscapeHatchIsAdmittedAsRemoteFailure() = runTest {
        /* INTERNAL is the device-wide escape hatch (operations.md): it must
         * be accepted for methods whose allowed_statuses do not list it and
         * classified as a remote failure, never as "unexpected status". */
        class Case(
            val label: String,
            val inject: (FakeLinkDeviceProtocol) -> Unit,
            val stage: LinkDiagnosticStage,
            val check: LinkDiagnosticCheck,
        )
        val cases = listOf(
            Case(
                "manifest",
                { it.manifestError = LinkError.INTERNAL },
                LinkDiagnosticStage.CAPABILITIES,
                LinkDiagnosticCheck.CAPABILITIES_RESPONSE,
            ),
            Case(
                "prepare",
                { it.prepareError = LinkError.INTERNAL },
                LinkDiagnosticStage.AUTHORIZE_PREPARE,
                LinkDiagnosticCheck.PREPARE_RESPONSE,
            ),
            Case(
                "snapshot",
                { it.snapshotError = LinkError.INTERNAL },
                LinkDiagnosticStage.SNAPSHOT,
                LinkDiagnosticCheck.SNAPSHOT_REMOTE_ERROR,
            ),
        )
        for (case in cases) {
            val protocol = FakeLinkDeviceProtocol().also(case.inject)
            val diagnostics = mutableListOf<LinkDiagnosticEvent>()
            val fixture = harness(protocol, this, diagnostics = diagnostics)

            fixture.repository.startBinding(validQr())
            advanceUntilIdle()

            assertEquals(
                "case=${case.label}",
                RepositoryState.Failed(LinkErrorDomain.PROTOCOL),
                fixture.repository.state.value,
            )
            assertEquals("case=${case.label}", LinkErrorDomain.PROTOCOL, diagnostics.last().domain)
            assertEquals("case=${case.label}", case.stage, diagnostics.last().stage)
            assertEquals("case=${case.label}", LinkDiagnosticReason.REMOTE_ERROR, diagnostics.last().reason)
            assertEquals("case=${case.label}", case.check, diagnostics.last().check)
            fixture.repository.shutdown()
            advanceUntilIdle()
        }
    }

    @Test
    fun successfulBindSubscribesLinkStateAfterAuthorization() = runTest {
        val fixture = harness(FakeLinkDeviceProtocol(), this)

        fixture.repository.startBinding(validQr())
        advanceUntilIdle()

        assertTrue(fixture.repository.state.value is RepositoryState.Ready)
        assertEquals(1, fixture.transport.subscribeLinkStateCalls)
        fixture.repository.shutdown()
    }

    @Test
    fun failedBindNeverSubscribesLinkState() = runTest {
        val fixture = harness(
            FakeLinkDeviceProtocol(prepareError = LinkError.INVALID_ARGUMENT),
            this,
        )

        fixture.repository.startBinding(validQr())
        advanceUntilIdle()

        assertEquals(RepositoryState.Failed(LinkErrorDomain.PROTOCOL), fixture.repository.state.value)
        assertEquals(0, fixture.transport.subscribeLinkStateCalls)
        fixture.repository.shutdown()
    }

    @Test
    fun subscriptionFailureDoesNotFailTheBind() = runTest {
        val fixture = harness(FakeLinkDeviceProtocol(), this)
        fixture.transport.subscribeLinkStateFailure = LinkException.InvalidWire("cccd rejected")

        fixture.repository.startBinding(validQr())
        advanceUntilIdle()

        assertTrue(fixture.repository.state.value is RepositoryState.Ready)
        assertEquals(1, fixture.transport.subscribeLinkStateCalls)
        fixture.repository.shutdown()
    }

    @Test
    fun committedRecoverySubscribesLinkState() = runTest {
        val protocol = FakeLinkDeviceProtocol().also { it.committed = true }
        val fixture = harness(protocol, this, protocol.applicationPassword)
        fixture.store.save(commitUnknown(protocol))

        fixture.repository.recover()
        advanceUntilIdle()

        assertEquals(BindingJournalState.COMMITTED, fixture.store.load()?.state)
        assertEquals(1, fixture.transport.subscribeLinkStateCalls)
        fixture.repository.shutdown()
    }

    private fun wifiDomain(): com.microtech.link.tlv.DomainDescriptor {
        fun descriptor(methodId: Int, permissionId: Int, async: Boolean, req: Int, resp: Int) =
            com.microtech.link.tlv.MethodDescriptor(methodId, permissionId, async, req, resp)
        return com.microtech.link.tlv.DomainDescriptor(
            domainId = LinkConstants.WIFI_DOMAIN_ID,
            major = LinkConstants.WIFI_DOMAIN_MAJOR,
            minor = 0,
            methods = listOf(
                descriptor(1, LinkConstants.PERMISSION_WIFI_READ, false, 0, 256),
                descriptor(2, LinkConstants.PERMISSION_WIFI_SCAN, true, 8, 16),
                descriptor(3, LinkConstants.PERMISSION_WIFI_READ, false, 32, 768),
                descriptor(4, LinkConstants.PERMISSION_WIFI_WRITE, true, 160, 16),
                descriptor(5, LinkConstants.PERMISSION_WIFI_WRITE, true, 0, 16),
                descriptor(6, LinkConstants.PERMISSION_WIFI_WRITE, true, 0, 16),
                descriptor(7, LinkConstants.PERMISSION_WIFI_WRITE, true, 0, 16),
                descriptor(8, LinkConstants.PERMISSION_WIFI_WRITE, true, 8, 16),
            ),
        )
    }

    @Test
    fun confirmationIsNotExposedUntilTheCommitProbeResponds() = runTest {
        val protocol = FakeLinkDeviceProtocol(confirmationsRequired = 1)
        val fixture = harness(protocol, this)
        val probeResponse = CompletableDeferred<Unit>()
        protocol.onCommitRequest = {
            protocol.onCommitRequest = null
            fixture.transport.exchangeResponseGate = probeResponse
        }

        fixture.repository.startBinding(validQr())
        runCurrent()

        assertEquals(1, protocol.commitRequestCount)
        assertEquals(RepositoryState.Committing, fixture.repository.state.value)
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, fixture.store.load()?.state)

        probeResponse.complete(Unit)
        runCurrent()

        assertTrue(fixture.repository.state.value is RepositoryState.AwaitingConfirmation)
        assertEquals(BindingJournalState.PREPARED, fixture.store.load()?.state)
        fixture.repository.shutdown()
    }

    @Test
    fun ambiguousCommitCredentialPreservesCommitUnknown() = runTest {
        val protocol = FakeLinkDeviceProtocol(commitCredentialMatches = false)
        val fixture = harness(protocol, this)

        fixture.repository.startBinding(validQr())
        advanceUntilIdle()

        assertEquals(RepositoryState.Failed(LinkErrorDomain.RECOVERY_PENDING), fixture.repository.state.value)
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, fixture.store.load()?.state)
        fixture.repository.shutdown()
    }

    @Test
    fun malformedCommitSuccessPreservesCommitUnknown() = runTest {
        val protocol = FakeLinkDeviceProtocol(commitMalformedSuccess = true)
        val fixture = harness(protocol, this)

        fixture.repository.startBinding(validQr())
        advanceUntilIdle()

        assertEquals(RepositoryState.Failed(LinkErrorDomain.RECOVERY_PENDING), fixture.repository.state.value)
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, fixture.store.load()?.state)
        fixture.repository.shutdown()
    }

    @Test
    fun commitInvalidArgumentIsADefinitiveNegativeResult() = runTest {
        val protocol = FakeLinkDeviceProtocol(
            commitError = LinkError.INVALID_ARGUMENT,
        )
        val fixture = harness(protocol, this)

        fixture.repository.startBinding(validQr())
        advanceUntilIdle()

        assertEquals(RepositoryState.Failed(LinkErrorDomain.PROTOCOL), fixture.repository.state.value)
        assertEquals(BindingJournalState.NONE, fixture.store.load()?.state)
        fixture.repository.shutdown()
    }

    @Test
    fun ambiguousCommitErrorsPreserveCommitUnknown() = runTest {
        val errors = listOf(
            LinkError.UNAVAILABLE,
            LinkError.STORAGE,
            LinkError.INTERNAL,
        )
        for (error in errors) {
            val fixture = harness(FakeLinkDeviceProtocol(commitError = error), this)
            fixture.repository.startBinding(validQr())
            advanceUntilIdle()

            assertEquals(
                "error=$error",
                RepositoryState.Failed(LinkErrorDomain.RECOVERY_PENDING),
                fixture.repository.state.value,
            )
            assertEquals("error=$error", BindingJournalState.COMMIT_UNKNOWN, fixture.store.load()?.state)
            fixture.repository.shutdown()
            advanceUntilIdle()
        }

        val fixture = harness(FakeLinkDeviceProtocol(commitErrorValue = 99), this)
        fixture.repository.startBinding(validQr())
        advanceUntilIdle()
        assertEquals(RepositoryState.Failed(LinkErrorDomain.RECOVERY_PENDING), fixture.repository.state.value)
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, fixture.store.load()?.state)
        fixture.repository.shutdown()
    }

    @Test
    fun recoversLostCommitResponseViaLongTermHandshakeAndGetAuthorization() = runTest {
        val protocol = FakeLinkDeviceProtocol(failCommitOnce = LinkException.InvalidWire("disconnected"))
        val fixture = harness(protocol, this)
        val repository = fixture.repository

        repository.startBinding(validQr())
        advanceUntilIdle()

        assertEquals(RepositoryState.Failed(LinkErrorDomain.RECOVERY_PENDING), repository.state.value)
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, fixture.store.load()?.state)

        repository.recover()
        advanceUntilIdle()

        assertTrue(repository.state.value is RepositoryState.Ready)
        assertEquals(BindingJournalState.COMMITTED, fixture.store.load()?.state)
        assertEquals(1, protocol.commitRequestCount)
        val recovery = protocol.observedRequests.single {
            it.methodId == LinkConstants.METHOD_GET_AUTHORIZATION
        }
        assertEquals(LinkChannel.SESSION, recovery.channel)
        assertTrue(recovery.recovery)
        repository.shutdown()
    }

    @Test
    fun disconnectAfterRecoveryCommitSaveReconcilesPublishedJournal() = runTest {
        val protocol = FakeLinkDeviceProtocol().also { it.committed = true }
        val fixture = harness(protocol, this, protocol.applicationPassword)
        val original = commitUnknown(protocol)
        fixture.store.save(original)
        fixture.store.saveReturnGate = CompletableDeferred()

        fixture.repository.recover()
        runCurrent()

        assertEquals(BindingJournalState.COMMITTED, fixture.store.load()?.state)
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, fixture.repository.journal.value?.state)

        fixture.transport.emitDisconnected()
        advanceUntilIdle()

        assertEquals(BindingJournalState.COMMITTED, fixture.store.load()?.state)
        assertEquals(
            "state=${fixture.repository.state.value}, busy=${fixture.repository.operationBusy.value}",
            BindingJournalState.COMMITTED,
            fixture.repository.journal.value?.state,
        )
        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.TRANSPORT),
            fixture.repository.state.value,
        )
        fixture.repository.shutdown()
    }

    @Test
    fun disconnectAfterRecoveryNotFoundSaveReconcilesClearedJournal() = runTest {
        val protocol = FakeLinkDeviceProtocol(recoveryAvailable = false).also { it.committed = true }
        val fixture = harness(protocol, this, protocol.applicationPassword)
        val original = commitUnknown(protocol)
        fixture.store.save(original)
        fixture.store.saveReturnGate = CompletableDeferred()

        fixture.repository.recover()
        runCurrent()

        assertEquals(BindingJournalState.NONE, fixture.store.load()?.state)
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, fixture.repository.journal.value?.state)

        fixture.transport.emitDisconnected()
        advanceUntilIdle()

        assertEquals(BindingJournalState.NONE, fixture.store.load()?.state)
        assertEquals(
            "state=${fixture.repository.state.value}, busy=${fixture.repository.operationBusy.value}",
            BindingJournalState.NONE,
            fixture.repository.journal.value?.state,
        )
        assertEquals(RepositoryState.Idle, fixture.repository.state.value)
        fixture.repository.shutdown()
    }

    @Test
    fun cancellationDuringFailureReconciliationPublishesDurableJournal() = runTest {
        val protocol = FakeLinkDeviceProtocol().also { it.committed = true }
        val fixture = harness(protocol, this, protocol.applicationPassword)
        fixture.store.save(commitUnknown(protocol))
        val exchangeGate = CompletableDeferred<Unit>()
        fixture.transport.exchangeResponseGate = exchangeGate

        fixture.repository.recover()
        runCurrent()
        fixture.store.saveReturnFailure = IllegalStateException("save result unavailable")
        val reconciliationLoadGate = CompletableDeferred<Unit>()
        fixture.store.loadGate = reconciliationLoadGate
        exchangeGate.complete(Unit)
        runCurrent()

        fixture.repository.shutdown()
        runCurrent()
        reconciliationLoadGate.complete(Unit)
        advanceUntilIdle()

        assertEquals(BindingJournalState.COMMITTED, fixture.store.load()?.state)
        assertEquals(BindingJournalState.COMMITTED, fixture.repository.journal.value?.state)
        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.STORAGE),
            fixture.repository.state.value,
        )
    }

    @Test
    fun remoteDisconnectAfterCommitPersistenceSurfacesRecoveryPending() = runTest {
        val protocol = FakeLinkDeviceProtocol()
        val fixture = harness(protocol, this)
        val switchToLongTermCredential = protocol.onCommitSuccess
        protocol.onCommitSuccess = {
            switchToLongTermCredential?.invoke()
            fixture.transport.exchangeResponseGate = CompletableDeferred<Unit>()
            fixture.transport.emitDisconnected()
        }

        fixture.repository.startBinding(validQr())
        advanceUntilIdle()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.RECOVERY_PENDING),
            fixture.repository.state.value,
        )
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, fixture.store.load()?.state)
        fixture.repository.shutdown()
    }

    @Test
    fun cancelWhileCommitResponseIsPendingPreservesRecoveryState() = runTest {
        val protocol = FakeLinkDeviceProtocol()
        val fixture = harness(protocol, this)
        val switchToLongTermCredential = protocol.onCommitSuccess
        protocol.onCommitSuccess = {
            switchToLongTermCredential?.invoke()
            fixture.transport.exchangeResponseGate = CompletableDeferred()
        }

        fixture.repository.startBinding(validQr())
        runCurrent()
        assertEquals(RepositoryState.Committing, fixture.repository.state.value)
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, fixture.store.load()?.state)

        fixture.repository.cancelBinding()
        advanceUntilIdle()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.RECOVERY_PENDING),
            fixture.repository.state.value,
        )
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, fixture.store.load()?.state)
        fixture.repository.shutdown()
    }

    @Test
    fun confirmationTimeoutAbortsAndClearsJournal() = runTest {
        val protocol = FakeLinkDeviceProtocol(confirmationsRequired = 100)
        val fixture = harness(protocol, this)
        val repository = fixture.repository

        repository.startBinding(validQr())
        advanceTimeBy(70_000)
        advanceUntilIdle()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.CONFIRMATION_TIMEOUT),
            repository.state.value,
        )
        assertEquals(BindingJournalState.NONE, fixture.store.load()?.state)
        repository.shutdown()
    }

    @Test
    fun recoveryNotFoundClearsJournal() = runTest {
        val protocol = FakeLinkDeviceProtocol(recoveryAvailable = false)
        protocol.committed = true
        val fixture = harness(protocol, this, protocol.applicationPassword)
        val repository = fixture.repository
        fixture.store.save(commitUnknown(protocol))

        repository.recover()
        advanceUntilIdle()

        assertEquals(RepositoryState.Idle, repository.state.value)
        assertEquals(BindingJournalState.NONE, fixture.store.load()?.state)
        assertEquals(1, fixture.transport.disconnectCount)
        repository.shutdown()
    }

    @Test
    fun recoveryPollsPendingStateUntilAuthorized() = runTest {
        /* The owner accepts the binding on the device while the App polls:
         * CONFIRMATION_PENDING twice, then AUTHORIZED. */
        val protocol = FakeLinkDeviceProtocol(recoveryPendingResponses = 2)
        protocol.committed = true
        val fixture = harness(protocol, this, protocol.applicationPassword)
        val repository = fixture.repository
        fixture.store.save(commitUnknown(protocol))

        repository.recover()
        advanceUntilIdle()

        assertEquals(RepositoryState.Ready::class, repository.state.value::class)
        assertEquals(BindingJournalState.COMMITTED, fixture.store.load()?.state)
        /* One manifest probe plus three GetAuthorization probes (pending,
         * pending, authorized). */
        assertEquals(3, protocol.observedRequests.count { it.methodId == 5 })
        repository.shutdown()
    }

    @Test
    fun recoveryClearsWhenPendingTransactionIsRetired() = runTest {
        /* The transaction is still pending on the device, then it is retired:
         * the App must keep polling instead of giving up, and clear the
         * journal on the definitive NOT_FOUND. */
        val protocol = FakeLinkDeviceProtocol(recoveryPendingResponses = 2)
        protocol.committed = false
        val fixture = harness(protocol, this, protocol.applicationPassword)
        val repository = fixture.repository
        fixture.store.save(commitUnknown(protocol))

        repository.recover()
        advanceUntilIdle()

        assertEquals(RepositoryState.Idle, repository.state.value)
        assertEquals(BindingJournalState.NONE, fixture.store.load()?.state)
        repository.shutdown()
    }

    @Test
    fun recoveryPendingPastTheTransactionWindowKeepsRecordWithoutRescheduling() = runTest {
        /* A short-lived transaction: the poll window ends while the device
         * still reports CONFIRMATION_PENDING. The journal survives as
         * COMMIT_UNKNOWN and no retry is scheduled because the transaction
         * is already expired (a later manual recover clears it). */
        val protocol = FakeLinkDeviceProtocol(recoveryPendingResponses = 100)
        protocol.committed = true
        val fixture = harness(protocol, this, protocol.applicationPassword)
        val repository = fixture.repository
        fixture.store.save(commitUnknown(protocol, expiresAtMillis = 4_000))

        repository.recover()
        advanceUntilIdle()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.RECOVERY_PENDING),
            repository.state.value,
        )
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, fixture.store.load()?.state)
        repository.shutdown()
    }

    @Test
    fun expiryRetryClearsTheJournalOnceTheDeviceRetiresTheTransaction() = runTest {
        /* The App cannot re-authenticate while the transaction is pending
         * (the device verifier still belongs to the bootstrap credential):
         * recovery fails and schedules the bounded expiry retry. After the
         * transaction expires the device answers NOT_FOUND and the journal
         * clears itself. */
        val protocol = FakeLinkDeviceProtocol()
        protocol.committed = true
        val fixture = harness(protocol, this, protocol.applicationPassword)
        val repository = fixture.repository
        fixture.store.save(commitUnknown(protocol, expiresAtMillis = 60_000))
        fixture.vault.unwrapPassword = ByteArray(16) { 0x55 }

        repository.recover()
        /* Advance past the candidate-loop retry delay (500 ms) but stay far
         * inside the expiry-retry delay (~65 s), so the retry job has not
         * fired yet. */
        advanceTimeBy(600)
        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.AUTHENTICATION),
            repository.state.value,
        )
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, fixture.store.load()?.state)

        /* The transaction expired: a fresh recovery attempt can now reach
         * GetAuthorization, which answers NOT_FOUND for the retired record. */
        protocol.committed = false
        fixture.vault.unwrapPassword = protocol.applicationPassword
        fixture.transport.candidateRejected = false
        advanceUntilIdle()

        assertEquals(RepositoryState.Idle, repository.state.value)
        assertEquals(BindingJournalState.NONE, fixture.store.load()?.state)
        repository.shutdown()
    }

    @Test
    fun clearingTheBindingCancelsTheScheduledExpiryRetry() = runTest {
        val protocol = FakeLinkDeviceProtocol()
        protocol.committed = true
        val fixture = harness(protocol, this, protocol.applicationPassword)
        val repository = fixture.repository
        fixture.store.save(commitUnknown(protocol))
        fixture.vault.unwrapPassword = ByteArray(16) { 0x55 }

        repository.recover()
        advanceUntilIdle()
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, fixture.store.load()?.state)
        val connectCountAfterFailure = fixture.transport.connectCount

        repository.clearLocalBinding()
        advanceUntilIdle()

        assertEquals(RepositoryState.Idle, repository.state.value)
        /* clearLocalBinding removes the journal entry entirely. */
        assertNull(fixture.store.load())
        /* The cancelled retry job must not reconnect after the clear. */
        assertEquals(connectCountAfterFailure, fixture.transport.connectCount)
        repository.shutdown()
    }

    @Test
    fun recoveryRemoteFailuresClassifyByPersistence() = runTest {
        /* UNAVAILABLE is transient: the journal stays COMMIT_UNKNOWN and the
         * state stays RECOVERY_PENDING after the poll window. */
        for (error in listOf(LinkError.UNAVAILABLE)) {
            val protocol = FakeLinkDeviceProtocol(recoveryError = error).also {
                it.committed = true
            }
            val fixture = harness(protocol, this, protocol.applicationPassword)
            fixture.store.save(commitUnknown(protocol))

            fixture.repository.recover()
            advanceUntilIdle()

            assertEquals(
                "error=$error",
                RepositoryState.Failed(LinkErrorDomain.RECOVERY_PENDING),
                fixture.repository.state.value,
            )
            assertEquals(
                "error=$error",
                BindingJournalState.COMMIT_UNKNOWN,
                fixture.store.load()?.state,
            )
            fixture.repository.shutdown()
            advanceUntilIdle()
        }
        /* STORAGE/INTERNAL are persistent: recovery becomes blocked and the
         * journal is durably marked RECOVERY_BLOCKED (never NOT_FOUND). */
        for (error in listOf(LinkError.STORAGE, LinkError.INTERNAL)) {
            val protocol = FakeLinkDeviceProtocol(recoveryError = error).also {
                it.committed = true
            }
            val fixture = harness(protocol, this, protocol.applicationPassword)
            fixture.store.save(commitUnknown(protocol))

            fixture.repository.recover()
            advanceUntilIdle()

            assertEquals(
                "error=$error",
                RepositoryState.RecoveryBlocked,
                fixture.repository.state.value,
            )
            assertEquals(
                "error=$error",
                BindingJournalState.RECOVERY_BLOCKED,
                fixture.store.load()?.state,
            )
            fixture.repository.shutdown()
            advanceUntilIdle()
        }
    }

    @Test
    fun incompatiblePublicStateRemainsProtocolWhileCommitIsUnknown() = runTest {
        val protocol = FakeLinkDeviceProtocol().also { it.committed = true }
        val diagnostics = mutableListOf<LinkDiagnosticEvent>()
        val fixture = harness(
            protocol,
            this,
            protocol.applicationPassword,
            diagnostics,
        )
        fixture.store.save(commitUnknown(protocol))
        fixture.transport.publicProtocolMajor = LinkConstants.PROTOCOL_MAJOR + 1

        fixture.repository.recover()
        advanceUntilIdle()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.PROTOCOL),
            fixture.repository.state.value,
        )
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, fixture.store.load()?.state)
        /* The failure schedules the bounded expiry retry: three more
         * attempts run inside the test scheduler with the same outcome. */
        val expectedEvent = LinkDiagnosticEvent(
            operation = LinkDiagnosticOperation.RECOVER,
            stage = LinkDiagnosticStage.CONNECT,
            domain = LinkErrorDomain.PROTOCOL,
            reason = LinkDiagnosticReason.MALFORMED_WIRE,
            check = LinkDiagnosticCheck.PUBLIC_STATE_WIRE,
            journalState = LinkDiagnosticJournalState.COMMIT_UNKNOWN,
        )
        assertEquals(List(4) { expectedEvent }, diagnostics)
        fixture.repository.shutdown()
    }

    @Test
    fun malformedRecoverySuccessKeepsCommitUnknownForRetry() = runTest {
        val protocol = FakeLinkDeviceProtocol(recoveryMalformedSuccess = true)
        protocol.committed = true
        val fixture = harness(protocol, this, protocol.applicationPassword)
        fixture.store.save(commitUnknown(protocol))

        fixture.repository.recover()
        advanceUntilIdle()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.RECOVERY_PENDING),
            fixture.repository.state.value,
        )
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, fixture.store.load()?.state)
        /* The failure schedules the bounded expiry retry: three more attempts
         * run inside the test scheduler with the same malformed outcome. */
        assertEquals(4, fixture.transport.disconnectCount)
        fixture.repository.shutdown()
    }

    @Test
    fun malformedRecoveryResultKeepsCommitUnknownForRetry() = runTest {
        val protocol = FakeLinkDeviceProtocol(recoveryInvalidAuthorizationId = true)
        protocol.committed = true
        val fixture = harness(protocol, this, protocol.applicationPassword)
        fixture.store.save(commitUnknown(protocol))

        fixture.repository.recover()
        advanceUntilIdle()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.RECOVERY_PENDING),
            fixture.repository.state.value,
        )
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, fixture.store.load()?.state)
        fixture.repository.shutdown()
    }

    @Test
    fun recoveryWithMismatchedCredentialKeepsCommitUnknownForRetry() = runTest {
        val protocol = FakeLinkDeviceProtocol(recoveryCredentialMatches = false)
        protocol.committed = true
        val fixture = harness(protocol, this, protocol.applicationPassword)
        val repository = fixture.repository
        fixture.store.save(commitUnknown(protocol))

        repository.recover()
        advanceUntilIdle()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.RECOVERY_PENDING),
            repository.state.value,
        )
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, fixture.store.load()?.state)
        repository.shutdown()
    }

    @Test
    fun recoveryWithWrongLongTermCredentialKeepsCommitUnknownForRetry() = runTest {
        val protocol = FakeLinkDeviceProtocol()
        protocol.committed = true
        val diagnostics = mutableListOf<LinkDiagnosticEvent>()
        val fixture = harness(
            protocol,
            this,
            protocol.applicationPassword,
            diagnostics,
        )
        val repository = fixture.repository
        fixture.store.save(commitUnknown(protocol))
        fixture.vault.unwrapPassword = ByteArray(16) { 0x55 }

        repository.recover()
        advanceUntilIdle()

        /* The first recovery fails with AUTHENTICATION (no candidate accepted
         * the stored credential); the bounded expiry retry then runs three
         * more attempts that fail immediately with NoRecoveryCandidate, which
         * surfaces as RECOVERY_PENDING (TRANSPORT mapped through the
         * COMMIT_UNKNOWN journal). The durable record survives. */
        assertEquals(RepositoryState.Failed(LinkErrorDomain.RECOVERY_PENDING), repository.state.value)
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, fixture.store.load()?.state)
        val initialEvent = LinkDiagnosticEvent(
            operation = LinkDiagnosticOperation.RECOVER,
            stage = LinkDiagnosticStage.SECURITY_BOOTSTRAP,
            domain = LinkErrorDomain.AUTHENTICATION,
            reason = LinkDiagnosticReason.AUTHENTICATION,
            check = LinkDiagnosticCheck.RECOVERY_CANDIDATES,
            journalState = LinkDiagnosticJournalState.COMMIT_UNKNOWN,
        )
        val retryEvent = LinkDiagnosticEvent(
            operation = LinkDiagnosticOperation.RECOVER,
            stage = LinkDiagnosticStage.CONNECT,
            domain = LinkErrorDomain.RECOVERY_PENDING,
            reason = LinkDiagnosticReason.TRANSPORT,
            check = null,
            journalState = LinkDiagnosticJournalState.COMMIT_UNKNOWN,
        )
        assertEquals(listOf(initialEvent) + List(3) { retryEvent }, diagnostics)
        repository.shutdown()
    }

    @Test
    fun laterGattFailureIsNotReplacedByEarlierAuthenticationFailure() = runTest {
        val protocol = FakeLinkDeviceProtocol()
        protocol.committed = true
        val fixture = harness(protocol, this, protocol.applicationPassword)
        fixture.store.save(commitUnknown(protocol))
        fixture.vault.unwrapPassword = ByteArray(16) { 0x55 }
        fixture.transport.connectAfterRejectFailure = LinkException.GattSecurity(
            status = 0x05,
            message = "reconnect rejected",
        )

        fixture.repository.recover()
        advanceUntilIdle()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.GATT_SECURITY),
            fixture.repository.state.value,
        )
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, fixture.store.load()?.state)
        fixture.repository.shutdown()
    }

    @Test
    fun recoveryWithUnusableStoredCredentialReportsStorageAndKeepsUnknown() = runTest {
        val protocol = FakeLinkDeviceProtocol()
        protocol.committed = true
        val fixture = harness(protocol, this, protocol.applicationPassword)
        val repository = fixture.repository
        fixture.store.save(commitUnknown(protocol))
        fixture.vault.unwrapFailure = IllegalArgumentException("vault key lost")

        repository.recover()
        advanceUntilIdle()

        assertEquals(RepositoryState.Failed(LinkErrorDomain.STORAGE), repository.state.value)
        assertEquals(BindingJournalState.COMMIT_UNKNOWN, fixture.store.load()?.state)
        /* The failure schedules the bounded expiry retry: three more attempts
         * run inside the test scheduler with the same storage outcome. */
        assertEquals(4, fixture.transport.disconnectCount)
        repository.shutdown()
    }

    @Test
    fun credentialWrapFailureIsReportedAsStorage() = runTest {
        val fixture = harness(FakeLinkDeviceProtocol(), this)
        fixture.vault.wrapFailure = IllegalStateException("keystore unavailable")

        fixture.repository.startBinding(validQr())
        advanceUntilIdle()

        assertEquals(RepositoryState.Failed(LinkErrorDomain.STORAGE), fixture.repository.state.value)
        assertEquals(null, fixture.store.load())
        fixture.repository.shutdown()
    }

    @Test
    fun recoveryClearsPreparedWithoutConnecting() = runTest {
        val fixture = harness(FakeLinkDeviceProtocol(), this)
        val repository = fixture.repository
        val prepared = BindingJournal.NONE.prepare(
            bootId = 42,
            authorizationTxnId = 7,
            credentialId = (1..16).map { it.toByte() }.toByteArray(),
            wrappedCredential = ByteArray(4) { 1 },
            expiresAtMillis = 100_000,
            nowMillis = 0,
        )
        fixture.store.save(prepared)

        repository.recover()
        advanceUntilIdle()

        assertEquals(RepositoryState.Idle, repository.state.value)
        assertEquals(BindingJournalState.NONE, fixture.store.load()?.state)
        assertEquals(0, fixture.transport.connectCount)
        repository.shutdown()
    }

    @Test
    fun recoveryOfCommittedJournalBecomesReady() = runTest {
        val protocol = FakeLinkDeviceProtocol()
        val fixture = harness(protocol, this)
        val repository = fixture.repository

        repository.startBinding(validQr())
        advanceUntilIdle()
        assertEquals(BindingJournalState.COMMITTED, fixture.store.load()?.state)

        repository.shutdown()
        repository.recover()
        advanceUntilIdle()

        assertTrue(repository.state.value is RepositoryState.Ready)
        repository.shutdown()
    }

    @Test
    fun lateDisconnectFromReleasedTransportDoesNotOverwriteReadySnapshot() = runTest {
        val fixture = harness(FakeLinkDeviceProtocol(), this)
        fixture.repository.startBinding(validQr())
        advanceUntilIdle()
        assertTrue(fixture.repository.state.value is RepositoryState.Ready)
        assertEquals(1, fixture.transport.disconnectCount)

        fixture.transport.emitDisconnected()
        runCurrent()

        assertTrue(fixture.repository.state.value is RepositoryState.Ready)
        assertEquals(BindingJournalState.COMMITTED, fixture.store.load()?.state)
        fixture.repository.shutdown()
    }

    @Test
    fun successfulSnapshotReleasesBleConnectionWhenEventsAreUnsupported() = runTest {
        val fixture = harness(FakeLinkDeviceProtocol(), this)

        fixture.repository.startBinding(validQr())
        advanceUntilIdle()

        assertTrue(fixture.repository.state.value is RepositoryState.Ready)
        assertEquals(1, fixture.transport.disconnectCount)
        fixture.repository.shutdown()
    }

    @Test
    fun remoteDisconnectDuringConfirmationClearsPreparedJournal() = runTest {
        val fixture = harness(FakeLinkDeviceProtocol(confirmationsRequired = 1), this)
        fixture.repository.startBinding(validQr())
        runCurrent()
        assertTrue(fixture.repository.state.value is RepositoryState.AwaitingConfirmation)
        assertEquals(BindingJournalState.PREPARED, fixture.store.load()?.state)

        fixture.transport.emitDisconnected()
        runCurrent()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.TRANSPORT),
            fixture.repository.state.value,
        )
        assertEquals(BindingJournalState.NONE, fixture.store.load()?.state)
        fixture.repository.shutdown()
    }

    @Test
    fun bootChangeKeepsCommitUnknownAndRecovers() = runTest {
        val protocol = FakeLinkDeviceProtocol()
        protocol.committed = true
        val fixture = harness(protocol, this, protocol.applicationPassword)
        val repository = fixture.repository
        fixture.store.save(commitUnknown(protocol))
        fixture.transport.bootId = 99

        repository.recover()
        advanceUntilIdle()

        val journal = fixture.store.load()
        assertEquals(BindingJournalState.COMMITTED, journal?.state)
        assertEquals(99L, journal!!.bootId)
        assertTrue(repository.state.value is RepositoryState.Ready)
        repository.shutdown()
    }

    @Test
    fun bootChangeClearsPreparedJournal() = runTest {
        val fixture = harness(FakeLinkDeviceProtocol(), this)
        val repository = fixture.repository
        val prepared = BindingJournal.NONE.prepare(
            bootId = 42,
            authorizationTxnId = 7,
            credentialId = (1..16).map { it.toByte() }.toByteArray(),
            wrappedCredential = ByteArray(4) { 1 },
            expiresAtMillis = 100_000,
            nowMillis = 0,
        )
        fixture.store.save(prepared)
        fixture.transport.bootId = 99

        repository.recover()
        advanceUntilIdle()

        assertEquals(RepositoryState.Idle, repository.state.value)
        assertEquals(BindingJournalState.NONE, fixture.store.load()?.state)
        repository.shutdown()
    }

    @Test
    fun zeroEventSequenceSnapshotIsRejectedAsProtocol() = runTest {
        val protocol = FakeLinkDeviceProtocol()
        protocol.snapshotEventSequence = 0
        val diagnostics = mutableListOf<LinkDiagnosticEvent>()
        val fixture = harness(protocol, this, diagnostics = diagnostics)

        fixture.repository.startBinding(validQr())
        advanceUntilIdle()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.PROTOCOL),
            fixture.repository.state.value,
        )
        assertEquals(
            listOf(
                LinkDiagnosticEvent(
                    operation = LinkDiagnosticOperation.BIND,
                    stage = LinkDiagnosticStage.SNAPSHOT,
                    domain = LinkErrorDomain.PROTOCOL,
                    reason = LinkDiagnosticReason.MALFORMED_WIRE,
                    check = null,
                    journalState = LinkDiagnosticJournalState.COMMITTED,
                ),
            ),
            diagnostics,
        )
        fixture.repository.shutdown()
    }

    @Test
    fun snapshotFailureIsPreservedWhenJournalReconciliationAlsoFails() = runTest {
        val protocol = FakeLinkDeviceProtocol()
        val diagnostics = mutableListOf<LinkDiagnosticEvent>()
        val fixture = harness(protocol, this, diagnostics = diagnostics)

        fixture.repository.startBinding(validQr())
        advanceUntilIdle()
        assertTrue(fixture.repository.state.value is RepositoryState.Ready)
        diagnostics.clear()

        protocol.snapshotEventSequence = 0
        protocol.onSnapshotRequest = {
            fixture.store.loadFailure = IllegalStateException("journal unavailable")
        }
        fixture.repository.refreshSnapshot()
        advanceUntilIdle()

        assertEquals(RepositoryState.Failed(LinkErrorDomain.STORAGE), fixture.repository.state.value)
        assertEquals(
            listOf(
                LinkDiagnosticEvent(
                    operation = LinkDiagnosticOperation.REFRESH,
                    stage = LinkDiagnosticStage.SNAPSHOT,
                    domain = LinkErrorDomain.PROTOCOL,
                    reason = LinkDiagnosticReason.MALFORMED_WIRE,
                    check = null,
                    journalState = LinkDiagnosticJournalState.UNAVAILABLE,
                ),
                LinkDiagnosticEvent(
                    operation = LinkDiagnosticOperation.REFRESH,
                    stage = LinkDiagnosticStage.RECONCILE,
                    domain = LinkErrorDomain.STORAGE,
                    reason = LinkDiagnosticReason.PERSISTENCE_FAILURE,
                    check = LinkDiagnosticCheck.JOURNAL_LOAD,
                    journalState = LinkDiagnosticJournalState.UNAVAILABLE,
                ),
            ),
            diagnostics,
        )
        fixture.repository.shutdown()
    }

    @Test
    fun snapshotEventSequenceRegressionIsRejectedAsProtocol() = runTest {
        val protocol = FakeLinkDeviceProtocol()
        protocol.snapshotEventSequence = 2
        val fixture = harness(protocol, this)
        fixture.repository.startBinding(validQr())
        advanceUntilIdle()
        assertTrue(fixture.repository.state.value is RepositoryState.Ready)

        protocol.snapshotEventSequence = 1
        fixture.repository.refreshSnapshot()
        advanceUntilIdle()

        assertEquals(
            RepositoryState.Failed(LinkErrorDomain.PROTOCOL),
            fixture.repository.state.value,
        )
        fixture.repository.shutdown()
    }

    @Test
    fun snapshotEventSequenceComparesUnsignedAcrossSignBoundary() = runTest {
        val protocol = FakeLinkDeviceProtocol()
        protocol.snapshotEventSequence = Long.MAX_VALUE
        val fixture = harness(protocol, this)
        fixture.repository.startBinding(validQr())
        advanceUntilIdle()
        assertTrue(fixture.repository.state.value is RepositoryState.Ready)

        protocol.snapshotEventSequence = Long.MIN_VALUE
        fixture.repository.refreshSnapshot()
        advanceUntilIdle()

        assertTrue(fixture.repository.state.value is RepositoryState.Ready)
        fixture.repository.shutdown()
    }

    @Test
    fun snapshotEventSequenceResetOnBootChange() = runTest {
        val protocol = FakeLinkDeviceProtocol()
        protocol.snapshotEventSequence = 2
        val fixture = harness(protocol, this)
        fixture.repository.startBinding(validQr())
        advanceUntilIdle()
        assertTrue(fixture.repository.state.value is RepositoryState.Ready)

        protocol.snapshotEventSequence = 1
        fixture.transport.bootId = 99
        fixture.repository.refreshSnapshot()
        advanceUntilIdle()

        assertTrue(fixture.repository.state.value is RepositoryState.Ready)
        assertEquals(99L, (fixture.repository.state.value as RepositoryState.Ready).bootId)
        fixture.repository.shutdown()
    }

    private fun prepared(
        protocol: FakeLinkDeviceProtocol,
        expiresAtMillis: Long = 100_000,
    ): BindingJournal =
        BindingJournal.NONE.prepare(
            bootId = 42,
            authorizationTxnId = protocol.txnId,
            credentialId = protocol.credentialId,
            wrappedCredential = protocol.applicationPassword,
            expiresAtMillis = expiresAtMillis,
            nowMillis = 0,
        )

    private fun commitUnknown(
        protocol: FakeLinkDeviceProtocol,
        expiresAtMillis: Long = 100_000,
    ): BindingJournal =
        prepared(protocol, expiresAtMillis).markCommitInFlight(1)

    private fun harness(
        protocol: FakeLinkDeviceProtocol,
        scope: TestScope,
        initialDevicePassword: ByteArray = validQr().popCopy(),
        diagnostics: MutableList<LinkDiagnosticEvent>? = null,
    ): Harness {
        val device = FakeDeviceLinkDevice(
            initialPassword = initialDevicePassword,
            onRequest = protocol::handle,
        )
        protocol.onCommitSuccess = {
            device.switchToLongTerm(protocol.applicationPassword)
        }
        val transport = FakeLinkTransport(device)
        val store = FakeJournalStore()
        val vault = FakeCredentialVault()
        val repository = DeviceLinkRepository(
            transportFactory = { _, _, _ -> transport },
            vault = vault,
            journalStore = store,
            clock = { scope.testScheduler.currentTime },
            monotonicClock = { scope.testScheduler.currentTime },
            commitPollIntervalMillis = 1_000,
            diagnosticSink = LinkDiagnosticSink { event -> diagnostics?.let { it += event } },
            scope = scope,
        )
        return Harness(repository, transport, store, vault)
    }

    private fun validQr() = LinkQrParser.parse(
        "{\"ver\":\"link-v2\",\"name\":\"MT\"," +
            "\"service\":\"2c77e48c-c510-4230-8d05-63d036dc038b\"," +
            "\"discriminator\":\"qrvM\",\"pop\":\"AAECAwQFBgcICQoLDA0ODw\"," +
            "\"expires_in_ms\":120000}",
    )

    private data class Harness(
        val repository: DeviceLinkRepository,
        val transport: FakeLinkTransport,
        val store: FakeJournalStore,
        val vault: FakeCredentialVault,
    )
}
