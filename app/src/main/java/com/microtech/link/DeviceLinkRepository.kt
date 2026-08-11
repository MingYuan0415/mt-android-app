package com.microtech.link

import com.microtech.link.contract.v1.AuthorizationResult
import com.microtech.link.contract.v1.AuthorizationState
import com.microtech.link.contract.v1.AuthorizeCommitRequest
import com.microtech.link.contract.v1.AuthorizePrepareRequest
import com.microtech.link.contract.v1.BindingState
import com.microtech.link.contract.v1.Capabilities
import com.microtech.link.contract.v1.Envelope
import com.microtech.link.contract.v1.GetCapabilitiesRequest
import com.microtech.link.contract.v1.GetLinkSnapshotRequest
import com.microtech.link.contract.v1.LinkError
import com.microtech.link.contract.v1.LinkState
import com.microtech.link.contract.v1.PublicLinkState
import com.microtech.link.contract.v1.Request
import com.microtech.link.contract.v1.Response
import com.microtech.link.qr.LinkQr
import com.microtech.link.storage.BindingJournal
import com.microtech.link.storage.BindingJournalCorruptedException
import com.microtech.link.storage.BindingJournalState
import com.microtech.link.storage.BindingJournalStore
import com.microtech.link.storage.CredentialVault
import com.microtech.link.wire.LinkWire
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class LinkErrorDomain {
    TRANSPORT,
    GATT_PROFILE,
    GATT_SECURITY,
    BOND_REPLACEMENT_REQUIRED,
    PROTOCOL,
    AUTHENTICATION,
    CONFIRMATION_TIMEOUT,
    RECOVERY_PENDING,
    STORAGE,
    CANCELLED,
    UNKNOWN,
}

sealed interface RepositoryInitializationState {
    data object Loading : RepositoryInitializationState
    data object Ready : RepositoryInitializationState
    data object Failed : RepositoryInitializationState
}

class LinkRepositoryException(
    val domain: LinkErrorDomain,
    message: String,
    cause: Throwable? = null,
    val diagnosticStage: LinkDiagnosticStage? = null,
    val diagnosticReason: LinkDiagnosticReason = LinkDiagnosticReason.INTERNAL,
    val diagnosticCheck: LinkDiagnosticCheck? = null,
) : Exception(message, cause)

sealed interface RepositoryState {
    data object Idle : RepositoryState
    data class Connecting(
        val phase: LinkConnectionPhase = LinkConnectionPhase.DISCOVERING,
    ) : RepositoryState
    data object Authenticating : RepositoryState
    data class AwaitingConfirmation(val expiresAtMillis: Long) : RepositoryState
    data object Committing : RepositoryState
    data object Restoring : RepositoryState
    data class Ready(val snapshot: LinkState, val bootId: Long) : RepositoryState
    data object RecoveryBlocked : RepositoryState
    data class Failed(val domain: LinkErrorDomain) : RepositoryState
}

class DeviceLinkRepository(
    private val transportFactory: (discriminator: Int?) -> LinkTransport,
    private val vault: CredentialVault,
    private val journalStore: BindingJournalStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val monotonicClock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val commitPollIntervalMillis: Long = 2_000L,
    private val diagnosticSink: LinkDiagnosticSink = LinkDiagnosticSink.NONE,
    scope: CoroutineScope? = null,
) {
    private val repositoryScope = scope ?: CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
    private val mutableState = MutableStateFlow<RepositoryState>(RepositoryState.Idle)
    private val mutableJournal = MutableStateFlow<BindingJournal?>(null)
    private val mutableOperationBusy = MutableStateFlow(false)
    private val mutableInitialization =
        MutableStateFlow<RepositoryInitializationState>(RepositoryInitializationState.Loading)
    private val initializationStarted = AtomicBoolean(false)
    val state: StateFlow<RepositoryState> = mutableState.asStateFlow()
    val journal: StateFlow<BindingJournal?> = mutableJournal.asStateFlow()
    val operationBusy: StateFlow<Boolean> = mutableOperationBusy.asStateFlow()
    val initialization: StateFlow<RepositoryInitializationState> =
        mutableInitialization.asStateFlow()

    @Volatile
    private var transport: LinkTransport? = null
    @Volatile
    private var session: LinkSession? = null
    @Volatile
    private var transportEventsJob: Job? = null
    @Volatile
    private var connectionOwnerJob: Job? = null
    @Volatile
    private var activeDiagnosticStage: LinkDiagnosticStage? = null
    @Volatile
    private var interruptedDiagnosticStage: LinkDiagnosticStage? = null
    private val connectionGenerations = AtomicLong()
    @Volatile
    private var activeConnectionGeneration = 0L
    private val connectionStateLock = Any()
    private var activeOperation: ActiveOperation? = null
    private val commandLock = Any()
    private var lastSnapshotEventSequence = 0L
    private var lastSnapshotEventSequenceBootId = 0L

    fun initialize() {
        if (!initializationStarted.compareAndSet(false, true)) return
        val started = launchOperation(replaceActive = false, nonCancellable = true) {
            var initialized = false
            try {
                activeDiagnosticStage = LinkDiagnosticStage.PERSISTENCE
                mutableInitialization.value = RepositoryInitializationState.Loading
                mutableJournal.value = loadJournal()
                mutableInitialization.value = RepositoryInitializationState.Ready
                mutableState.value = RepositoryState.Idle
                initialized = true
            } catch (error: Throwable) {
                mutableInitialization.value = RepositoryInitializationState.Failed
                mutableState.value = RepositoryState.Failed(LinkErrorDomain.STORAGE)
                reportFailure(
                    operation = LinkDiagnosticOperation.INITIALIZE,
                    domain = LinkErrorDomain.STORAGE,
                    error = error,
                    journalState = mutableJournal.value?.state,
                    journalAvailable = false,
                )
            } finally {
                if (!initialized) initializationStarted.set(false)
            }
        }
        if (!started) initializationStarted.set(false)
    }

    fun startBinding(qr: LinkQr) {
        val discriminator = qr.discriminatorValue
        val pop = qr.popCopy()
        qr.close()
        val started = launchOperation(replaceActive = false) {
            try {
                runBinding(discriminator, pop)
            } finally {
                pop.fill(0)
            }
        }
        if (!started) pop.fill(0)
    }

    fun cancelBinding() {
        launchOperation(nonCancellable = true) {
            try {
                activeDiagnosticStage = LinkDiagnosticStage.RECONCILE
                teardownSession()
                val current = loadJournal()
                mutableJournal.value = current
                when (current?.state) {
                    BindingJournalState.PREPARED -> {
                        val cleared = current.clear(clock())
                        saveJournal(cleared)
                        mutableJournal.value = cleared
                        mutableState.value = RepositoryState.Idle
                    }
                    BindingJournalState.COMMIT_UNKNOWN -> {
                        mutableJournal.value = current
                        mutableState.value = RepositoryState.Failed(LinkErrorDomain.RECOVERY_PENDING)
                    }
                    BindingJournalState.COMMITTED -> {
                        mutableJournal.value = current
                        mutableState.value = RepositoryState.Failed(LinkErrorDomain.TRANSPORT)
                    }
                    BindingJournalState.RECOVERY_BLOCKED -> {
                        mutableJournal.value = current
                        mutableState.value = RepositoryState.RecoveryBlocked
                    }
                    BindingJournalState.NONE, null -> {
                        mutableJournal.value = current
                        mutableState.value = RepositoryState.Idle
                    }
                }
            } catch (error: Throwable) {
                teardownSession()
                val domain = errorDomain(error)
                mutableState.value = RepositoryState.Failed(domain)
                reportFailure(
                    operation = LinkDiagnosticOperation.CANCEL,
                    domain = domain,
                    error = error,
                    journalState = mutableJournal.value?.state,
                )
            }
        }
    }

    fun disconnectForHostLoss() {
        launchOperation(nonCancellable = true) {
            try {
                activeDiagnosticStage = LinkDiagnosticStage.RECONCILE
                teardownSession()
                val current = loadJournal()
                mutableJournal.value = current
                val reconciled = if (current?.state == BindingJournalState.PREPARED) {
                    current.clear(clock()).also { saveJournal(it) }
                } else {
                    current
                }
                mutableJournal.value = reconciled
                mutableState.value = when (reconciled?.state) {
                    BindingJournalState.COMMIT_UNKNOWN ->
                        RepositoryState.Failed(LinkErrorDomain.RECOVERY_PENDING)
                    BindingJournalState.COMMITTED ->
                        RepositoryState.Failed(LinkErrorDomain.TRANSPORT)
                    BindingJournalState.RECOVERY_BLOCKED -> RepositoryState.RecoveryBlocked
                    BindingJournalState.PREPARED,
                    BindingJournalState.NONE,
                    null,
                    -> RepositoryState.Idle
                }
            } catch (error: Throwable) {
                teardownSession()
                val domain = errorDomain(error)
                mutableState.value = RepositoryState.Failed(domain)
                reportFailure(
                    operation = LinkDiagnosticOperation.HOST_LOSS,
                    domain = domain,
                    error = error,
                    journalState = mutableJournal.value?.state,
                )
            }
        }
    }

    fun recover() {
        launchOperation { runRecovery() }
    }

    fun refreshSnapshot() {
        launchOperation { runRefreshSnapshot() }
    }

    fun clearLocalBinding(expectedUpdatedAtMillis: Long? = null) {
        launchOperation(
            replaceActive = expectedUpdatedAtMillis == null,
            nonCancellable = true,
        ) {
            try {
                activeDiagnosticStage = LinkDiagnosticStage.PERSISTENCE
                val current = if (expectedUpdatedAtMillis == null) null else loadJournal()
                if (expectedUpdatedAtMillis != null) mutableJournal.value = current
                if (expectedUpdatedAtMillis != null &&
                    current?.updatedAtMillis != expectedUpdatedAtMillis
                ) {
                    mutableJournal.value = current
                } else {
                    teardownSession()
                    clearJournal()
                    mutableJournal.value = null
                    mutableInitialization.value = RepositoryInitializationState.Ready
                    mutableState.value = RepositoryState.Idle
                }
            } catch (error: Throwable) {
                teardownSession()
                val domain = errorDomain(error)
                mutableState.value = RepositoryState.Failed(domain)
                reportFailure(
                    operation = LinkDiagnosticOperation.CLEAR,
                    domain = domain,
                    error = error,
                    journalState = mutableJournal.value?.state,
                )
            }
        }
    }

    fun shutdown() {
        launchOperation(nonCancellable = true) { teardownSession() }
    }

    private suspend fun runBinding(discriminator: Int, pop: ByteArray) {
        activeDiagnosticStage = LinkDiagnosticStage.CONNECT
        teardownSession()
        try {
            val activeTransport = connectAndValidate(discriminator = discriminator)
            try {
                val prepared = beginBootstrap(activeTransport, pop)
                awaitLocalConfirmation(
                    activeTransport,
                    prepared.journal,
                    prepared.confirmationDeadlineMonotonicMillis,
                )
            } finally {
                pop.fill(0)
            }
            restoreLongTerm()
        } catch (error: Throwable) {
            val cleanupError = try {
                withContext(NonCancellable) { clearPreparedJournal() }
                null
            } catch (cleanup: Throwable) {
                cleanup
            }
            if (cleanupError != null && error !is kotlinx.coroutines.CancellationException) {
                val primaryDomain = recoveryAwareDomain(
                    errorDomain(error),
                    mutableJournal.value?.state,
                )
                reportFailure(
                    operation = LinkDiagnosticOperation.BIND,
                    domain = primaryDomain,
                    error = error,
                    journalState = mutableJournal.value?.state,
                    journalAvailable = diagnosticCheck(cleanupError) !=
                        LinkDiagnosticCheck.JOURNAL_LOAD,
                )
            }
            if (error is kotlinx.coroutines.CancellationException) {
                if (kotlinx.coroutines.currentCoroutineContext().isActive) {
                    handleFailure(
                        cleanupError ?: LinkRepositoryException(
                            LinkErrorDomain.TRANSPORT,
                            "transport cancelled the binding exchange",
                            error,
                            diagnosticReason = LinkDiagnosticReason.INTERRUPTED,
                        ),
                        operation = LinkDiagnosticOperation.BIND,
                    )
                } else {
                    if (cleanupError != null) {
                        val domain = errorDomain(cleanupError)
                        mutableState.value = RepositoryState.Failed(domain)
                        reportFailure(
                            operation = LinkDiagnosticOperation.BIND,
                            domain = domain,
                            error = cleanupError,
                            journalState = mutableJournal.value?.state,
                        )
                    } else {
                        reconcileInterruptedOperation(LinkDiagnosticOperation.BIND)
                    }
                }
                return
            }
            handleFailure(cleanupError ?: error, operation = LinkDiagnosticOperation.BIND)
        } finally {
            interruptedDiagnosticStage = null
            teardownSession()
        }
    }

    private suspend fun runRecovery() {
        activeDiagnosticStage = LinkDiagnosticStage.PERSISTENCE
        teardownSession()
        try {
            val current = loadJournal()
            mutableJournal.value = current
            if (current == null) {
                mutableState.value = RepositoryState.Idle
                return
            }
            when (current.state) {
                BindingJournalState.PREPARED -> {
                    val cleared = current.clear(clock())
                    saveJournal(cleared)
                    mutableJournal.value = cleared
                    mutableState.value = RepositoryState.Idle
                }
                BindingJournalState.COMMITTED,
                BindingJournalState.COMMIT_UNKNOWN,
                -> {
                    val candidateTransport = transportFactory(null)
                    val recoveryOwnerJob = kotlinx.coroutines.currentCoroutineContext()[Job]
                    var restored: BindingJournal? = null
                    var lastAuthenticationError: LinkException.Authentication? = null
                    val recoveryCompleted = withTimeoutOrNull(RECOVERY_TIMEOUT_MS) {
                        while (restored == null) {
                            try {
                                connectAndValidate(
                                    suppliedTransport = candidateTransport,
                                    operationOwnerJob = recoveryOwnerJob,
                                )
                                val candidateBootId = candidateTransport.readPublicState().bootId
                                val adjusted = if (current.bootId != 0L &&
                                    current.bootId != candidateBootId
                                ) {
                                    current.onDeviceBootChanged(candidateBootId, clock())
                                } else {
                                    current
                                }
                                restored = restoreLongTermWithRecovery(adjusted)
                            } catch (error: LinkException.Authentication) {
                                lastAuthenticationError = error
                                candidateTransport.rejectCurrentCandidate()
                                teardownSession()
                                delay(RECOVERY_RETRY_DELAY_MS)
                            } catch (error: LinkException.NoRecoveryCandidate) {
                                lastAuthenticationError?.let {
                                    throw LinkRepositoryException(
                                        LinkErrorDomain.AUTHENTICATION,
                                        "no recovery candidate accepted the stored credential",
                                        it,
                                        diagnosticStage = LinkDiagnosticStage.SECURITY_BOOTSTRAP,
                                        diagnosticReason = LinkDiagnosticReason.AUTHENTICATION,
                                        diagnosticCheck = LinkDiagnosticCheck.RECOVERY_CANDIDATES,
                                    )
                                }
                                throw error
                            } catch (error: LinkException) {
                                throw error
                            }
                        }
                    }
                    if (recoveryCompleted == null) {
                        lastAuthenticationError?.let {
                            throw LinkRepositoryException(
                                LinkErrorDomain.AUTHENTICATION,
                                "recovery candidates timed out",
                                it,
                                diagnosticStage = LinkDiagnosticStage.SECURITY_BOOTSTRAP,
                                diagnosticReason = LinkDiagnosticReason.AUTHENTICATION,
                                diagnosticCheck = LinkDiagnosticCheck.RECOVERY_TIMEOUT,
                            )
                        }
                        throw LinkRepositoryException(
                            LinkErrorDomain.TRANSPORT,
                            "recovery candidates timed out",
                            diagnosticStage = LinkDiagnosticStage.CONNECT,
                            diagnosticReason = LinkDiagnosticReason.TRANSPORT,
                            diagnosticCheck = LinkDiagnosticCheck.RECOVERY_TIMEOUT,
                        )
                    }
                    val recovered = restored ?: throw LinkRepositoryException(
                        LinkErrorDomain.TRANSPORT,
                        "recovery completed without a result",
                    )
                    when (recovered.state) {
                        BindingJournalState.COMMITTED -> {
                            saveJournal(recovered)
                            mutableJournal.value = recovered
                            publishSnapshot(recovered)
                        }
                        BindingJournalState.NONE -> {
                            saveJournal(recovered)
                            mutableJournal.value = recovered
                            mutableState.value = RepositoryState.Idle
                        }
                        else -> {
                            saveJournal(recovered)
                            mutableJournal.value = recovered
                            mutableState.value = RepositoryState.RecoveryBlocked
                        }
                    }
                }
                BindingJournalState.RECOVERY_BLOCKED -> {
                    mutableState.value = RepositoryState.RecoveryBlocked
                }
                BindingJournalState.NONE -> {
                    mutableState.value = RepositoryState.Idle
                }
            }
        } catch (error: Throwable) {
            if (error is kotlinx.coroutines.CancellationException) {
                if (!kotlinx.coroutines.currentCoroutineContext().isActive) {
                    reconcileInterruptedOperation(LinkDiagnosticOperation.RECOVER)
                } else {
                    handleFailure(
                        LinkRepositoryException(
                            LinkErrorDomain.TRANSPORT,
                            "transport cancelled the recovery exchange",
                            error,
                            diagnosticReason = LinkDiagnosticReason.INTERRUPTED,
                        ),
                        operation = LinkDiagnosticOperation.RECOVER,
                    )
                }
            } else {
                handleFailure(error, operation = LinkDiagnosticOperation.RECOVER)
            }
        } finally {
            interruptedDiagnosticStage = null
            teardownSession()
        }
    }

    private suspend fun runRefreshSnapshot() {
        activeDiagnosticStage = LinkDiagnosticStage.PERSISTENCE
        teardownSession()
        try {
            val current = mutableJournal.value
            if (current == null || current.state != BindingJournalState.COMMITTED) {
                mutableState.value = RepositoryState.Idle
                return
            }
            connectAndValidate()
            val activeTransport = requireNotNull(transport)
            val connectedBootId = activeTransport.readPublicState().bootId
            val adjusted = if (current.bootId != 0L && current.bootId != connectedBootId) {
                current.onDeviceBootChanged(connectedBootId, clock())
            } else {
                current
            }
            val restored = restoreLongTermWithRecovery(adjusted)
            saveJournal(restored)
            mutableJournal.value = restored
            publishSnapshot(restored)
        } catch (error: Throwable) {
            if (error is kotlinx.coroutines.CancellationException) {
                if (!kotlinx.coroutines.currentCoroutineContext().isActive) {
                    reconcileInterruptedOperation(LinkDiagnosticOperation.REFRESH)
                } else {
                    handleFailure(
                        LinkRepositoryException(
                            LinkErrorDomain.TRANSPORT,
                            "transport cancelled the snapshot refresh",
                            error,
                            diagnosticReason = LinkDiagnosticReason.INTERRUPTED,
                        ),
                        operation = LinkDiagnosticOperation.REFRESH,
                    )
                }
            } else {
                handleFailure(error, operation = LinkDiagnosticOperation.REFRESH)
            }
        } finally {
            interruptedDiagnosticStage = null
            teardownSession()
        }
    }

    private suspend fun connectAndValidate(
        discriminator: Int? = null,
        suppliedTransport: LinkTransport? = null,
        operationOwnerJob: Job? = null,
    ): LinkTransport {
        activeDiagnosticStage = LinkDiagnosticStage.CONNECT
        mutableState.value = RepositoryState.Connecting()
        val activeTransport = suppliedTransport ?: transportFactory(discriminator)
        val generation = connectionGenerations.incrementAndGet()
        val ownerJob = operationOwnerJob ?: kotlinx.coroutines.currentCoroutineContext()[Job]
        synchronized(connectionStateLock) {
            activeConnectionGeneration = generation
            transport = activeTransport
            connectionOwnerJob = ownerJob
            transportEventsJob?.cancel()
            transportEventsJob = repositoryScope.launch(start = CoroutineStart.UNDISPATCHED) {
                activeTransport.events.collect { event ->
                    if (!isActiveConnection(generation, activeTransport)) {
                        return@collect
                    }
                    when (event) {
                        is LinkTransportEvent.ConnectionPhaseChanged -> {
                            if (mutableState.value is RepositoryState.Connecting) {
                                mutableState.value = RepositoryState.Connecting(event.phase)
                            }
                        }
                        LinkTransportEvent.Disconnected -> {
                            handleRemoteDisconnect(activeTransport, generation)
                            throw kotlinx.coroutines.CancellationException("transport disconnected")
                        }
                        else -> Unit
                    }
                }
            }
        }
        val info = activeTransport.connect()
        if (!isActiveConnection(generation, activeTransport)) {
            throw LinkException.InvalidWire("connection closed during setup")
        }
        val publicState = activeTransport.readPublicState()
        try {
            LinkWire.validatePublicLinkState(publicState)
        } catch (error: LinkException) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "invalid public link state",
                error,
                diagnosticStage = LinkDiagnosticStage.CONNECT,
                diagnosticReason = LinkDiagnosticReason.MALFORMED_WIRE,
                diagnosticCheck = LinkDiagnosticCheck.PUBLIC_STATE_WIRE,
            )
        }
        if (info.bootId != publicState.bootId) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "device boot id changed during connection setup",
                diagnosticStage = LinkDiagnosticStage.CONNECT,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.PUBLIC_STATE_BOOT_ID,
            )
        }
        if (publicState.protocolMajor != LinkConstants.PROTOCOL_MAJOR) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "unsupported protocol version",
                diagnosticStage = LinkDiagnosticStage.CONNECT,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.PUBLIC_STATE_PROTOCOL_VERSION,
            )
        }
        if (publicState.profileMajor != LinkConstants.PROFILE_MAJOR) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "unsupported profile version",
                diagnosticStage = LinkDiagnosticStage.CONNECT,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.PUBLIC_STATE_PROFILE_VERSION,
            )
        }
        if (discriminator != null &&
            publicState.stateFlags and LinkConstants.PUBLIC_LINK_FLAG_BINDABLE == 0
        ) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "device is no longer in a binding window",
                diagnosticStage = LinkDiagnosticStage.CONNECT,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.PUBLIC_STATE_BINDABLE,
            )
        }
        if (!isActiveConnection(generation, activeTransport)) {
            throw LinkException.InvalidWire("connection closed during setup")
        }
        synchronized(connectionStateLock) {
            if (!isActiveConnection(generation, activeTransport)) {
                throw LinkException.InvalidWire("connection closed during setup")
            }
            session = LinkSession(activeTransport)
        }
        return activeTransport
    }

    private suspend fun beginBootstrap(
        activeTransport: LinkTransport,
        pop: ByteArray,
    ): PreparedBinding {
        val current = loadJournal()
        if (current != null && current.state != BindingJournalState.NONE) {
            throw LinkRepositoryException(
                LinkErrorDomain.STORAGE,
                "an active binding already exists; clear it before binding again",
                diagnosticStage = LinkDiagnosticStage.PERSISTENCE,
                diagnosticReason = LinkDiagnosticReason.STATE_CONFLICT,
                diagnosticCheck = LinkDiagnosticCheck.ACTIVE_BINDING,
            )
        }
        mutableState.value = RepositoryState.Authenticating
        activeDiagnosticStage = LinkDiagnosticStage.SECURITY_BOOTSTRAP
        val activeSession = requireNotNull(session)
        activeSession.bootstrap(pop)
        val bootId = activeTransport.readPublicState().bootId
        activeDiagnosticStage = LinkDiagnosticStage.CAPABILITIES
        val capabilitiesResponse = request(
            activeSession,
            LinkChannel.SESSION,
            bootId,
            LinkDiagnosticStage.CAPABILITIES,
        ) {
            setGetCapabilities(GetCapabilitiesRequest.getDefaultInstance())
        }
        if (capabilitiesResponse.error != LinkError.LINK_ERROR_OK) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "capabilities request failed",
                diagnosticStage = LinkDiagnosticStage.CAPABILITIES,
                diagnosticReason = LinkDiagnosticReason.REMOTE_ERROR,
                diagnosticCheck = LinkDiagnosticCheck.CAPABILITIES_RESPONSE,
            )
        }
        if (capabilitiesResponse.bodyCase != Response.BodyCase.CAPABILITIES) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "capabilities response body is missing",
                diagnosticStage = LinkDiagnosticStage.CAPABILITIES,
                diagnosticReason = LinkDiagnosticReason.MALFORMED_WIRE,
                diagnosticCheck = LinkDiagnosticCheck.CAPABILITIES_RESPONSE,
            )
        }
        validateCapabilities(capabilitiesResponse.capabilities)
        activeDiagnosticStage = LinkDiagnosticStage.AUTHORIZE_PREPARE
        val prepareResponse = request(
            activeSession,
            LinkChannel.SESSION,
            bootId,
            LinkDiagnosticStage.AUTHORIZE_PREPARE,
        ) {
            setAuthorizePrepare(AuthorizePrepareRequest.getDefaultInstance())
        }
        if (prepareResponse.error != LinkError.LINK_ERROR_OK) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "prepare request failed",
                diagnosticStage = LinkDiagnosticStage.AUTHORIZE_PREPARE,
                diagnosticReason = LinkDiagnosticReason.REMOTE_ERROR,
                diagnosticCheck = LinkDiagnosticCheck.PREPARE_RESPONSE,
            )
        }
        if (prepareResponse.bodyCase != Response.BodyCase.AUTHORIZATION_PREPARE) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "prepare response body is missing",
                diagnosticStage = LinkDiagnosticStage.AUTHORIZE_PREPARE,
                diagnosticReason = LinkDiagnosticReason.MALFORMED_WIRE,
                diagnosticCheck = LinkDiagnosticCheck.PREPARE_RESPONSE,
            )
        }
        val prepare = prepareResponse.authorizationPrepare
        if (prepare.authorizationTxnId == 0L ||
            prepare.credentialId.size() != LinkConstants.QR_POP_BYTES ||
            prepare.credentialId.toByteArray().none { it != 0.toByte() } ||
            prepare.applicationPassword.size() < 16 ||
            prepare.expiresInMs !in 1..LinkConstants.QR_EXPIRES_IN_MS_MAX
        ) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "invalid prepare response",
                diagnosticStage = LinkDiagnosticStage.AUTHORIZE_PREPARE,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.PREPARE_FIELDS,
            )
        }
        val applicationPassword = prepare.applicationPassword.toByteArray()
        val wrapped = try {
            wrapCredential(applicationPassword)
        } finally {
            applicationPassword.fill(0)
        }
        val now = clock()
        val prepared = (current ?: BindingJournal.NONE).prepare(
            bootId = bootId,
            authorizationTxnId = prepare.authorizationTxnId,
            credentialId = prepare.credentialId.toByteArray(),
            wrappedCredential = wrapped,
            expiresAtMillis = now + prepare.expiresInMs,
            nowMillis = now,
        )
        saveJournal(prepared)
        mutableJournal.value = prepared
        return PreparedBinding(
            journal = prepared,
            confirmationDeadlineMonotonicMillis = monotonicClock() + prepare.expiresInMs,
        )
    }

    private suspend fun awaitLocalConfirmation(
        activeTransport: LinkTransport,
        prepared: BindingJournal,
        confirmationDeadlineMonotonicMillis: Long,
    ) {
        var pending = prepared
        activeDiagnosticStage = LinkDiagnosticStage.CONFIRMATION
        val bootId = activeTransport.readPublicState().bootId
        while (true) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val now = clock()
            if (monotonicClock() >= confirmationDeadlineMonotonicMillis) {
                val cleared = pending.markAborted(now)
                saveJournal(cleared)
                mutableJournal.value = cleared
                throw LinkRepositoryException(
                    LinkErrorDomain.CONFIRMATION_TIMEOUT,
                    "local confirmation window expired",
                    diagnosticStage = LinkDiagnosticStage.CONFIRMATION,
                    diagnosticReason = LinkDiagnosticReason.CONFIRMATION_TIMEOUT,
                )
            }
            val inFlight = pending.markCommitInFlight(now)
            saveJournal(inFlight)
            mutableJournal.value = inFlight
            mutableState.value = RepositoryState.Committing
            activeDiagnosticStage = LinkDiagnosticStage.AUTHORIZE_COMMIT
            val response = sendCommit(activeTransport, inFlight, bootId)
            when (response.error) {
                LinkError.LINK_ERROR_OK -> {
                    if (response.bodyCase != Response.BodyCase.AUTHORIZATION_RESULT) {
                        throw LinkRepositoryException(
                            LinkErrorDomain.RECOVERY_PENDING,
                            "commit returned a malformed success",
                            diagnosticStage = LinkDiagnosticStage.AUTHORIZE_COMMIT,
                            diagnosticReason = LinkDiagnosticReason.MALFORMED_WIRE,
                            diagnosticCheck = LinkDiagnosticCheck.COMMIT_RESPONSE,
                        )
                    }
                    val result = response.authorizationResult
                    if (result.state != AuthorizationState.AUTHORIZATION_STATE_AUTHORIZED) {
                        throw LinkRepositoryException(
                            LinkErrorDomain.RECOVERY_PENDING,
                            "commit returned an invalid authorization state",
                            diagnosticStage = LinkDiagnosticStage.AUTHORIZE_COMMIT,
                            diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                            diagnosticCheck = LinkDiagnosticCheck.COMMIT_AUTHORIZATION_STATE,
                        )
                    }
                    val resultCredentialId = result.credentialId.toByteArray()
                    if (resultCredentialId.size != LinkConstants.QR_POP_BYTES ||
                        resultCredentialId.none { it != 0.toByte() }
                    ) {
                        throw LinkRepositoryException(
                            LinkErrorDomain.RECOVERY_PENDING,
                            "commit returned an invalid credential id",
                            diagnosticStage = LinkDiagnosticStage.AUTHORIZE_COMMIT,
                            diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                            diagnosticCheck = LinkDiagnosticCheck.COMMIT_CREDENTIAL_ID_SHAPE,
                        )
                    }
                    if (!resultCredentialId.contentEquals(inFlight.credentialId)) {
                        throw LinkRepositoryException(
                            LinkErrorDomain.RECOVERY_PENDING,
                            "commit returned an ambiguous credential id",
                            diagnosticStage = LinkDiagnosticStage.AUTHORIZE_COMMIT,
                            diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                            diagnosticCheck = LinkDiagnosticCheck.COMMIT_CREDENTIAL_ID_MATCH,
                        )
                    }
                    if (result.deviceAuthorizationId.size() <= 0) {
                        throw LinkRepositoryException(
                            LinkErrorDomain.RECOVERY_PENDING,
                            "commit returned an invalid authorization id",
                            diagnosticStage = LinkDiagnosticStage.AUTHORIZE_COMMIT,
                            diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                            diagnosticCheck = LinkDiagnosticCheck.COMMIT_AUTHORIZATION_ID,
                        )
                    }
                    val committed = inFlight.markCommitted(
                        result.deviceAuthorizationId.toByteArray(),
                        clock(),
                    )
                    saveJournal(committed)
                    mutableJournal.value = committed
                    return
                }
                LinkError.LINK_ERROR_CONFIRMATION_REQUIRED -> {
                    pending = inFlight.markConfirmationRequired(clock())
                    saveJournal(pending)
                    mutableJournal.value = pending
                    mutableState.value = RepositoryState.AwaitingConfirmation(pending.expiresAtMillis!!)
                    activeDiagnosticStage = LinkDiagnosticStage.CONFIRMATION
                    delay(commitPollIntervalMillis)
                }
                LinkError.LINK_ERROR_INVALID_ARGUMENT -> {
                    val cleared = inFlight.markAborted(clock())
                    saveJournal(cleared)
                    mutableJournal.value = cleared
                    throw LinkRepositoryException(
                        LinkErrorDomain.PROTOCOL,
                        "commit failed with ${response.error}",
                        diagnosticStage = LinkDiagnosticStage.AUTHORIZE_COMMIT,
                        diagnosticReason = LinkDiagnosticReason.REMOTE_ERROR,
                        diagnosticCheck = LinkDiagnosticCheck.COMMIT_REMOTE_ERROR,
                    )
                }
                else -> throw LinkRepositoryException(
                    LinkErrorDomain.RECOVERY_PENDING,
                    "commit result is uncertain after ${response.error}",
                    diagnosticStage = LinkDiagnosticStage.AUTHORIZE_COMMIT,
                    diagnosticReason = LinkDiagnosticReason.RECOVERY_PENDING,
                    diagnosticCheck = LinkDiagnosticCheck.COMMIT_REMOTE_ERROR,
                )
            }
        }
    }

    private suspend fun sendCommit(
        activeTransport: LinkTransport,
        inFlight: BindingJournal,
        bootId: Long,
    ): Response = try {
        request(
            requireNotNull(session),
            LinkChannel.SESSION,
            bootId,
            LinkDiagnosticStage.AUTHORIZE_COMMIT,
        ) {
            setAuthorizeCommit(
                AuthorizeCommitRequest.newBuilder()
                    .setAuthorizationTxnId(inFlight.authorizationTxnId)
                    .setCredentialId(com.google.protobuf.ByteString.copyFrom(inFlight.credentialId)),
            )
        }
    } catch (error: LinkRepositoryException) {
        if (error.domain == LinkErrorDomain.PROTOCOL) {
            throw LinkRepositoryException(
                LinkErrorDomain.RECOVERY_PENDING,
                "commit response was malformed; recover before retrying",
                error,
                diagnosticStage = LinkDiagnosticStage.AUTHORIZE_COMMIT,
                diagnosticReason = error.diagnosticReason,
                diagnosticCheck = error.diagnosticCheck,
            )
        }
        throw error
    }

    private suspend fun restoreLongTerm() {
        val committed = requireNotNull(mutableJournal.value)
            .takeIf { it.state == BindingJournalState.COMMITTED }
            ?: throw LinkRepositoryException(LinkErrorDomain.STORAGE, "binding was not committed")
        mutableState.value = RepositoryState.Restoring
        activeDiagnosticStage = LinkDiagnosticStage.SECURITY_BOOTSTRAP
        val activeSession = requireNotNull(session)
        activeSession.close()
        val longTermPassword = unwrapCredential(committed.wrappedCredential)
        try {
            activeSession.bootstrap(longTermPassword)
        } finally {
            longTermPassword.fill(0)
        }
        publishSnapshot(committed)
    }

    private suspend fun restoreLongTermWithRecovery(
        current: BindingJournal,
    ): BindingJournal {
        mutableState.value = RepositoryState.Restoring
        activeDiagnosticStage = LinkDiagnosticStage.SECURITY_BOOTSTRAP
        val activeSession = requireNotNull(session)
        val longTermPassword = unwrapCredential(current.wrappedCredential)
        try {
            activeSession.bootstrap(longTermPassword)
        } finally {
            longTermPassword.fill(0)
        }
        if (current.state == BindingJournalState.COMMIT_UNKNOWN) {
            return queryAuthorization(current)
        }
        return current
    }

    private suspend fun queryAuthorization(current: BindingJournal): BindingJournal {
        activeDiagnosticStage = LinkDiagnosticStage.AUTHORIZATION_RECOVERY
        val bootId = current.bootId
        val activeSession = requireNotNull(session)
        val response = try {
            requestRaw(
                activeSession,
                LinkChannel.SESSION,
                LinkWire.buildGetAuthorizationRequest(
                    credentialId = current.credentialId,
                    requestId = activeSession.nextRequestId(),
                    bootId = bootId,
                ),
                LinkDiagnosticStage.AUTHORIZATION_RECOVERY,
            )
        } catch (error: LinkRepositoryException) {
            if (error.domain == LinkErrorDomain.PROTOCOL) {
                throw LinkRepositoryException(
                    LinkErrorDomain.RECOVERY_PENDING,
                    "authorization recovery response was malformed; retry later",
                    error,
                    diagnosticStage = LinkDiagnosticStage.AUTHORIZATION_RECOVERY,
                    diagnosticReason = error.diagnosticReason,
                    diagnosticCheck = error.diagnosticCheck,
                )
            }
            throw error
        }
        return when (response.error) {
            LinkError.LINK_ERROR_OK -> {
                if (response.bodyCase != Response.BodyCase.AUTHORIZATION_RESULT) {
                    throw LinkRepositoryException(
                        LinkErrorDomain.RECOVERY_PENDING,
                        "authorization recovery returned a malformed success",
                        diagnosticStage = LinkDiagnosticStage.AUTHORIZATION_RECOVERY,
                        diagnosticReason = LinkDiagnosticReason.MALFORMED_WIRE,
                        diagnosticCheck = LinkDiagnosticCheck.RECOVERY_RESPONSE,
                    )
                }
                val result = response.authorizationResult
                if (result.state != AuthorizationState.AUTHORIZATION_STATE_AUTHORIZED) {
                    throw LinkRepositoryException(
                        LinkErrorDomain.RECOVERY_PENDING,
                        "authorization recovery returned an invalid state",
                        diagnosticStage = LinkDiagnosticStage.AUTHORIZATION_RECOVERY,
                        diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                        diagnosticCheck = LinkDiagnosticCheck.RECOVERY_AUTHORIZATION_STATE,
                    )
                }
                val resultCredentialId = result.credentialId.toByteArray()
                if (resultCredentialId.size != LinkConstants.QR_POP_BYTES ||
                    resultCredentialId.none { it != 0.toByte() }
                ) {
                    throw LinkRepositoryException(
                        LinkErrorDomain.RECOVERY_PENDING,
                        "authorization recovery returned an invalid credential id",
                        diagnosticStage = LinkDiagnosticStage.AUTHORIZATION_RECOVERY,
                        diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                        diagnosticCheck = LinkDiagnosticCheck.RECOVERY_CREDENTIAL_ID_SHAPE,
                    )
                }
                if (!resultCredentialId.contentEquals(current.credentialId)) {
                    current.markAborted(clock())
                } else {
                    if (result.deviceAuthorizationId.size() == 0) {
                        throw LinkRepositoryException(
                            LinkErrorDomain.RECOVERY_PENDING,
                            "authorization recovery returned an invalid authorization id",
                            diagnosticStage = LinkDiagnosticStage.AUTHORIZATION_RECOVERY,
                            diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                            diagnosticCheck = LinkDiagnosticCheck.RECOVERY_AUTHORIZATION_ID,
                        )
                    }
                    current.markCommitted(result.deviceAuthorizationId.toByteArray(), clock())
                }
            }
            LinkError.LINK_ERROR_NOT_FOUND -> current.markAborted(clock())
            LinkError.LINK_ERROR_UNAVAILABLE -> throw LinkRepositoryException(
                LinkErrorDomain.RECOVERY_PENDING,
                "authorization recovery is temporarily unavailable; retry later",
                diagnosticStage = LinkDiagnosticStage.AUTHORIZATION_RECOVERY,
                diagnosticReason = LinkDiagnosticReason.RECOVERY_PENDING,
                diagnosticCheck = LinkDiagnosticCheck.RECOVERY_REMOTE_ERROR,
            )
            else -> throw LinkRepositoryException(
                LinkErrorDomain.RECOVERY_PENDING,
                "authorization recovery failed with ${response.error}",
                diagnosticStage = LinkDiagnosticStage.AUTHORIZATION_RECOVERY,
                diagnosticReason = LinkDiagnosticReason.RECOVERY_PENDING,
                diagnosticCheck = LinkDiagnosticCheck.RECOVERY_REMOTE_ERROR,
            )
        }
    }

    private suspend fun publishSnapshot(committed: BindingJournal) {
        activeDiagnosticStage = LinkDiagnosticStage.SNAPSHOT
        val connection = activeConnectionSnapshot()
        val bootId = committed.bootId
        val response = request(
            connection.session,
            LinkChannel.SESSION,
            bootId,
            LinkDiagnosticStage.SNAPSHOT,
        ) {
            setGetLinkSnapshot(GetLinkSnapshotRequest.getDefaultInstance())
        }
        if (response.error != LinkError.LINK_ERROR_OK) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "snapshot failed with ${response.error}",
                diagnosticStage = LinkDiagnosticStage.SNAPSHOT,
                diagnosticReason = LinkDiagnosticReason.REMOTE_ERROR,
                diagnosticCheck = LinkDiagnosticCheck.SNAPSHOT_REMOTE_ERROR,
            )
        }
        if (response.bodyCase != Response.BodyCase.SNAPSHOT) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "expected a snapshot response",
                diagnosticStage = LinkDiagnosticStage.SNAPSHOT,
                diagnosticReason = LinkDiagnosticReason.MALFORMED_WIRE,
                diagnosticCheck = LinkDiagnosticCheck.SNAPSHOT_BODY,
            )
        }
        val eventSequence = response.snapshot.eventSequence
        if (eventSequence == 0L) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "snapshot has a zero event sequence",
                diagnosticStage = LinkDiagnosticStage.SNAPSHOT,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.SNAPSHOT_EVENT_SEQUENCE_ZERO,
            )
        }
        if (lastSnapshotEventSequenceBootId == bootId &&
            java.lang.Long.compareUnsigned(eventSequence, lastSnapshotEventSequence) < 0
        ) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "snapshot event sequence regressed",
                diagnosticStage = LinkDiagnosticStage.SNAPSHOT,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.SNAPSHOT_EVENT_SEQUENCE_REGRESSED,
            )
        }
        val linkState = response.snapshot.linkState
        if (linkState.bootId != bootId) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "snapshot boot id does not match the session",
                diagnosticStage = LinkDiagnosticStage.SNAPSHOT,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.SNAPSHOT_BOOT_ID,
            )
        }
        if (linkState.bindingState != BindingState.BINDING_STATE_BOUND) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "snapshot binding state is not bound",
                diagnosticStage = LinkDiagnosticStage.SNAPSHOT,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.SNAPSHOT_BINDING_STATE,
            )
        }
        if (linkState.authorizationState != AuthorizationState.AUTHORIZATION_STATE_AUTHORIZED) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "snapshot authorization state is not authorized",
                diagnosticStage = LinkDiagnosticStage.SNAPSHOT,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.SNAPSHOT_AUTHORIZATION_STATE,
            )
        }
        if (!linkState.encrypted) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "snapshot link is not encrypted",
                diagnosticStage = LinkDiagnosticStage.SNAPSHOT,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.SNAPSHOT_ENCRYPTED,
            )
        }
        if (!linkState.secureConnectionsBondVerified) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "snapshot Secure Connections bond is not verified",
                diagnosticStage = LinkDiagnosticStage.SNAPSHOT,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.SNAPSHOT_SC_BOND_VERIFIED,
            )
        }
        if (!linkState.identityKnown) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "snapshot peer identity is unknown",
                diagnosticStage = LinkDiagnosticStage.SNAPSHOT,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.SNAPSHOT_IDENTITY_KNOWN,
            )
        }
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        val releasedConnection = synchronized(connectionStateLock) {
            if (activeConnectionGeneration != connection.generation ||
                transport !== connection.transport ||
                session !== connection.session
            ) {
                throw kotlinx.coroutines.CancellationException(
                    "connection changed before snapshot publication",
                )
            }
            lastSnapshotEventSequenceBootId = bootId
            lastSnapshotEventSequence = eventSequence
            activeConnectionGeneration = connectionGenerations.incrementAndGet()
            val oldEventJob = transportEventsJob
            transportEventsJob = null
            session = null
            transport = null
            connectionOwnerJob = null
            mutableState.value = RepositoryState.Ready(linkState, bootId)
            ReleasedConnection(oldEventJob, connection.session, connection.transport)
        }
        releasedConnection.eventJob?.cancel()
        releasedConnection.session.close()
        releasedConnection.transport.disconnect()
    }

    private fun validateCapabilities(capabilities: Capabilities) {
        val protocol = capabilities.protocolVersion
        val profile = capabilities.profileVersion
        val framing = capabilities.framing
        val security = capabilities.security
        if (protocol.major != LinkConstants.PROTOCOL_MAJOR ||
            profile.major != LinkConstants.PROFILE_MAJOR ||
            framing.framingVersion != LinkConstants.FRAMING_VERSION ||
            framing.headerBytes != LinkConstants.FRAMING_HEADER_BYTES ||
            framing.preferredAttMtu != LinkConstants.PREFERRED_ATT_MTU ||
            framing.maximumSessionMessageBytes != LinkConstants.MAX_SESSION_MESSAGE_BYTES ||
            framing.maximumControlMessageBytes != LinkConstants.MAX_CONTROL_RX_REASSEMBLY_BYTES ||
            security.protocommSecurityVersion != LinkConstants.PROTOCOMM_SECURITY_VERSION ||
            security.protocommSecurityPatchVersion != LinkConstants.PROTOCOMM_SECURITY_PATCH_VERSION ||
            !security.leSecureConnectionsOnly ||
            security.encryptionKeyBytes != LinkConstants.SECURITY_ENCRYPTION_KEY_BYTES ||
            security.maximumBonds != LinkConstants.MAXIMUM_BONDS ||
            !security.localConfirmationRequired ||
            !security.applicationCredentialRequired
        ) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "incompatible device capabilities",
                diagnosticStage = LinkDiagnosticStage.CAPABILITIES,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.CAPABILITIES_FIELDS,
            )
        }
    }

    private suspend fun request(
        activeSession: LinkSession,
        channel: LinkChannel,
        bootId: Long,
        diagnosticStage: LinkDiagnosticStage,
        configure: Request.Builder.() -> Unit,
    ): Response {
        val request = Request.newBuilder()
            .setRequestId(activeSession.nextRequestId())
            .apply(configure)
            .build()
        return requestRaw(
            activeSession,
            channel,
            LinkWire.buildEnvelope(request, bootId),
            diagnosticStage,
        )
    }

    private suspend fun requestRaw(
        activeSession: LinkSession,
        channel: LinkChannel,
        envelope: Envelope,
        diagnosticStage: LinkDiagnosticStage,
    ): Response {
        val serialized = envelope.toByteArray()
        val plaintextResponse = try {
            activeSession.request(channel, serialized)
        } catch (error: LinkException) {
            throw LinkRepositoryException(
                errorDomain(error),
                "session request failed",
                error,
                diagnosticStage = diagnosticStage,
                diagnosticReason = diagnosticReason(error),
                diagnosticCheck = diagnosticCheck(error),
            )
        } finally {
            serialized.fill(0)
        }
        val responseEnvelope = try {
            try {
                Envelope.parseFrom(plaintextResponse)
            } catch (error: com.google.protobuf.InvalidProtocolBufferException) {
                throw LinkRepositoryException(
                    LinkErrorDomain.PROTOCOL,
                    "malformed response envelope",
                    error,
                    diagnosticStage = diagnosticStage,
                    diagnosticReason = LinkDiagnosticReason.MALFORMED_WIRE,
                    diagnosticCheck = LinkDiagnosticCheck.ENVELOPE_PROTOBUF,
                )
            }
        } finally {
            plaintextResponse.fill(0)
        }
        try {
            LinkWire.validateEnvelope(responseEnvelope)
        } catch (error: LinkException) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "invalid response envelope",
                error,
                diagnosticStage = diagnosticStage,
                diagnosticReason = LinkDiagnosticReason.MALFORMED_WIRE,
                diagnosticCheck = LinkDiagnosticCheck.ENVELOPE_CANONICAL,
            )
        }
        if (responseEnvelope.bootId != envelope.bootId) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "boot id changed mid-session",
                diagnosticStage = diagnosticStage,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.ENVELOPE_BOOT_ID,
            )
        }
        if (responseEnvelope.bodyCase != Envelope.BodyCase.RESPONSE) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "expected a response envelope",
                diagnosticStage = diagnosticStage,
                diagnosticReason = LinkDiagnosticReason.MALFORMED_WIRE,
                diagnosticCheck = LinkDiagnosticCheck.ENVELOPE_BODY,
            )
        }
        val response = responseEnvelope.response
        if (response.requestId != envelope.request.requestId) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "response request id mismatch",
                diagnosticStage = diagnosticStage,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.ENVELOPE_REQUEST_ID,
            )
        }
        return response
    }

    private suspend fun handleFailure(
        error: Throwable,
        operation: LinkDiagnosticOperation,
    ) {
        if (error is kotlinx.coroutines.CancellationException) throw error
        val stage = diagnosticStage(error)
        val reason = diagnosticReason(error)
        val check = diagnosticCheck(error)
        teardownSession()
        withContext(NonCancellable) {
            val journalResult = runCatching { loadJournal() }
            val journal = journalResult.getOrElse { storageError ->
                mutableState.value = RepositoryState.Failed(LinkErrorDomain.STORAGE)
                reportFailure(
                    operation = operation,
                    stage = stage,
                    domain = recoveryAwareDomain(
                        errorDomain(error),
                        mutableJournal.value?.state,
                    ),
                    reason = reason,
                    check = check,
                    journalState = null,
                    journalAvailable = false,
                )
                reportFailure(
                    operation = operation,
                    stage = LinkDiagnosticStage.RECONCILE,
                    domain = LinkErrorDomain.STORAGE,
                    reason = diagnosticReason(storageError),
                    check = diagnosticCheck(storageError),
                    journalState = null,
                    journalAvailable = false,
                )
                return@withContext
            }
            mutableJournal.value = journal
            val domain = errorDomain(error)
            val recoveryDomain = recoveryAwareDomain(domain, journal?.state)
            mutableState.value = RepositoryState.Failed(recoveryDomain)
            reportFailure(
                operation = operation,
                stage = stage,
                domain = recoveryDomain,
                reason = reason,
                check = check,
                journalState = journal?.state,
            )
        }
    }

    private suspend fun reconcileInterruptedOperation(operation: LinkDiagnosticOperation) {
        val stage = interruptedDiagnosticStage ?: LinkDiagnosticStage.RECONCILE
        interruptedDiagnosticStage = null
        withContext(NonCancellable) {
            val previouslyPublished = mutableJournal.value
            val journalResult = runCatching { loadJournal() }
            val durable = journalResult.getOrElse { storageError ->
                val interruptionDomain = (mutableState.value as? RepositoryState.Failed)?.domain
                    ?: recoveryAwareDomain(
                        LinkErrorDomain.TRANSPORT,
                        mutableJournal.value?.state,
                    )
                mutableState.value = RepositoryState.Failed(LinkErrorDomain.STORAGE)
                reportFailure(
                    operation = operation,
                    stage = stage,
                    domain = interruptionDomain,
                    reason = LinkDiagnosticReason.INTERRUPTED,
                    journalState = null,
                    journalAvailable = false,
                )
                reportFailure(
                    operation = operation,
                    stage = LinkDiagnosticStage.RECONCILE,
                    domain = LinkErrorDomain.STORAGE,
                    reason = diagnosticReason(storageError),
                    check = diagnosticCheck(storageError),
                    journalState = null,
                    journalAvailable = false,
                )
                return@withContext
            }
            mutableJournal.value = durable
            val reconciledState = when (durable?.state) {
                BindingJournalState.COMMIT_UNKNOWN ->
                    RepositoryState.Failed(LinkErrorDomain.RECOVERY_PENDING)
                BindingJournalState.COMMITTED -> RepositoryState.Failed(LinkErrorDomain.TRANSPORT)
                BindingJournalState.RECOVERY_BLOCKED -> RepositoryState.RecoveryBlocked
                BindingJournalState.PREPARED ->
                    (mutableState.value as? RepositoryState.Failed)
                        ?: RepositoryState.Failed(LinkErrorDomain.TRANSPORT)
                BindingJournalState.NONE -> if (previouslyPublished?.state != BindingJournalState.NONE) {
                    RepositoryState.Idle
                } else {
                    (mutableState.value as? RepositoryState.Failed) ?: RepositoryState.Idle
                }
                null -> (mutableState.value as? RepositoryState.Failed) ?: RepositoryState.Idle
            }
            mutableState.value = reconciledState
            if (reconciledState is RepositoryState.Failed) {
                reportFailure(
                    operation = operation,
                    stage = stage,
                    domain = reconciledState.domain,
                    reason = LinkDiagnosticReason.INTERRUPTED,
                    journalState = durable?.state,
                )
            }
        }
    }

    private suspend fun clearPreparedJournal() {
        val current = loadJournal()
        if (current?.state == BindingJournalState.PREPARED) {
            val cleared = current.clear(clock())
            saveJournal(cleared)
            mutableJournal.value = cleared
        } else {
            mutableJournal.value = current
        }
    }

    private suspend fun loadJournal(): BindingJournal? =
        storageOperation(
            "journal load failed",
            LinkDiagnosticReason.PERSISTENCE_FAILURE,
            LinkDiagnosticCheck.JOURNAL_LOAD,
        ) {
            journalStore.load()
        }

    private suspend fun saveJournal(journal: BindingJournal) {
        storageOperation(
            "journal save failed",
            LinkDiagnosticReason.PERSISTENCE_FAILURE,
            LinkDiagnosticCheck.JOURNAL_SAVE,
        ) {
            journalStore.save(journal)
        }
    }

    private suspend fun clearJournal() {
        storageOperation(
            "journal clear failed",
            LinkDiagnosticReason.PERSISTENCE_FAILURE,
            LinkDiagnosticCheck.JOURNAL_CLEAR,
        ) {
            journalStore.clear()
        }
    }

    private suspend fun wrapCredential(plaintext: ByteArray): ByteArray =
        storageOperation(
            "credential wrap failed",
            LinkDiagnosticReason.CREDENTIAL_FAILURE,
            LinkDiagnosticCheck.CREDENTIAL_WRAP,
        ) {
            vault.wrap(plaintext)
        }

    private suspend fun unwrapCredential(wrapped: ByteArray): ByteArray =
        storageOperation(
            "credential unwrap failed",
            LinkDiagnosticReason.CREDENTIAL_FAILURE,
            LinkDiagnosticCheck.CREDENTIAL_UNWRAP,
        ) {
            vault.unwrap(wrapped)
        }

    private suspend fun <T> storageOperation(
        message: String,
        diagnosticReason: LinkDiagnosticReason,
        diagnosticCheck: LinkDiagnosticCheck,
        block: suspend () -> T,
    ): T = try {
        block()
    } catch (error: kotlinx.coroutines.CancellationException) {
        throw error
    } catch (error: Throwable) {
        val failureReason = if (error is BindingJournalCorruptedException) {
            LinkDiagnosticReason.JOURNAL_CORRUPT
        } else {
            diagnosticReason
        }
        throw LinkRepositoryException(
            LinkErrorDomain.STORAGE,
            message,
            error,
            diagnosticStage = LinkDiagnosticStage.PERSISTENCE,
            diagnosticReason = failureReason,
            diagnosticCheck = diagnosticCheck,
        )
    }

    private fun diagnosticStage(error: Throwable): LinkDiagnosticStage =
        (error as? LinkRepositoryException)?.diagnosticStage
            ?: activeDiagnosticStage
            ?: when (mutableState.value) {
                is RepositoryState.Connecting -> LinkDiagnosticStage.CONNECT
                RepositoryState.Authenticating -> LinkDiagnosticStage.SECURITY_BOOTSTRAP
                is RepositoryState.AwaitingConfirmation -> LinkDiagnosticStage.CONFIRMATION
                RepositoryState.Committing -> LinkDiagnosticStage.AUTHORIZE_COMMIT
                RepositoryState.Restoring -> LinkDiagnosticStage.SECURITY_BOOTSTRAP
                else -> LinkDiagnosticStage.RECONCILE
            }

    private fun diagnosticReason(error: Throwable): LinkDiagnosticReason = when (error) {
        is LinkRepositoryException -> error.diagnosticReason
        is LinkException.Authentication -> LinkDiagnosticReason.AUTHENTICATION
        is LinkException.Protocol,
        is LinkException.InvalidFrame,
        -> LinkDiagnosticReason.MALFORMED_WIRE
        is LinkException.GattProfile -> LinkDiagnosticReason.GATT_PROFILE
        is LinkException.GattSecurity -> LinkDiagnosticReason.GATT_SECURITY
        is LinkException.BondReplacementRequired -> LinkDiagnosticReason.BOND_REPLACEMENT_REQUIRED
        is LinkException.Internal -> LinkDiagnosticReason.INTERNAL
        is LinkException -> LinkDiagnosticReason.TRANSPORT
        else -> LinkDiagnosticReason.INTERNAL
    }

    private fun diagnosticCheck(error: Throwable): LinkDiagnosticCheck? = when (error) {
        is LinkRepositoryException -> error.diagnosticCheck
        is LinkException.TransportTimeout -> when (error.kind) {
            LinkTransportTimeoutKind.GATT_COMMAND -> LinkDiagnosticCheck.GATT_COMMAND_TIMEOUT
            LinkTransportTimeoutKind.RESPONSE_START -> LinkDiagnosticCheck.RESPONSE_START_TIMEOUT
            LinkTransportTimeoutKind.REASSEMBLY_IDLE ->
                LinkDiagnosticCheck.REASSEMBLY_IDLE_TIMEOUT
        }
        else -> null
    }

    private fun reportFailure(
        operation: LinkDiagnosticOperation,
        domain: LinkErrorDomain,
        error: Throwable,
        journalState: BindingJournalState?,
        journalAvailable: Boolean? = null,
    ) {
        val resolvedJournalAvailability = journalAvailable
            ?: (diagnosticCheck(error) != LinkDiagnosticCheck.JOURNAL_LOAD)
        reportFailure(
            operation = operation,
            stage = diagnosticStage(error),
            domain = domain,
            reason = diagnosticReason(error),
            check = diagnosticCheck(error),
            journalState = journalState,
            journalAvailable = resolvedJournalAvailability,
        )
    }

    private fun reportFailure(
        operation: LinkDiagnosticOperation,
        stage: LinkDiagnosticStage,
        domain: LinkErrorDomain,
        reason: LinkDiagnosticReason,
        check: LinkDiagnosticCheck? = null,
        journalState: BindingJournalState?,
        journalAvailable: Boolean = true,
    ) {
        val diagnosticJournalState = if (journalAvailable) {
            journalState.toDiagnosticState()
        } else {
            LinkDiagnosticJournalState.UNAVAILABLE
        }
        runCatching {
            diagnosticSink.report(
                LinkDiagnosticEvent(
                    operation = operation,
                    stage = stage,
                    domain = domain,
                    reason = reason,
                    check = check,
                    journalState = diagnosticJournalState,
                ),
            )
        }
    }

    private fun errorDomain(error: Throwable): LinkErrorDomain = when (error) {
        is LinkRepositoryException -> error.domain
        is LinkException.Authentication -> LinkErrorDomain.AUTHENTICATION
        is LinkException.Protocol -> LinkErrorDomain.PROTOCOL
        is LinkException.InvalidFrame -> LinkErrorDomain.PROTOCOL
        is LinkException.GattProfile -> LinkErrorDomain.GATT_PROFILE
        is LinkException.GattSecurity -> LinkErrorDomain.GATT_SECURITY
        is LinkException.BondReplacementRequired -> LinkErrorDomain.BOND_REPLACEMENT_REQUIRED
        is LinkException.Internal -> LinkErrorDomain.UNKNOWN
        is LinkException -> LinkErrorDomain.TRANSPORT
        else -> LinkErrorDomain.UNKNOWN
    }

    private fun recoveryAwareDomain(
        domain: LinkErrorDomain,
        journalState: BindingJournalState?,
    ): LinkErrorDomain = if (journalState == BindingJournalState.COMMIT_UNKNOWN &&
        domain in setOf(
            LinkErrorDomain.TRANSPORT,
            LinkErrorDomain.UNKNOWN,
            LinkErrorDomain.RECOVERY_PENDING,
        )
    ) {
        LinkErrorDomain.RECOVERY_PENDING
    } else {
        domain
    }

    private fun teardownSession() {
        val (eventJob, activeSession, activeTransport) = synchronized(connectionStateLock) {
            activeConnectionGeneration = connectionGenerations.incrementAndGet()
            val oldJob = transportEventsJob
            transportEventsJob = null
            val oldSession = session
            session = null
            val oldTransport = transport
            transport = null
            connectionOwnerJob = null
            Triple(oldJob, oldSession, oldTransport)
        }
        eventJob?.cancel()
        activeSession?.close()
        activeTransport?.disconnect()
    }

    private fun activeConnectionSnapshot(): ActiveConnectionSnapshot =
        synchronized(connectionStateLock) {
            ActiveConnectionSnapshot(
                generation = activeConnectionGeneration.takeIf { it != 0L }
                    ?: throw LinkException.InvalidWire("BLE connection is unavailable"),
                transport = transport
                    ?: throw LinkException.InvalidWire("BLE connection is unavailable"),
                session = session
                    ?: throw LinkException.InvalidWire("Security 2 session is unavailable"),
            )
        }

    private fun handleRemoteDisconnect(source: LinkTransport, generation: Long) {
        val cleanup = synchronized(connectionStateLock) {
            if (!isActiveConnection(generation, source)) return@synchronized null
            activeConnectionGeneration = connectionGenerations.incrementAndGet()
            val oldJob = transportEventsJob
            transportEventsJob = null
            val oldSession = session
            session = null
            transport = null
            val ownerJob = connectionOwnerJob
            connectionOwnerJob = null
            val shouldFail = mutableState.value !is RepositoryState.Idle
            if (shouldFail) {
                interruptedDiagnosticStage = activeDiagnosticStage
                    ?: LinkDiagnosticStage.RECONCILE
                val domain = if (mutableJournal.value?.state == BindingJournalState.COMMIT_UNKNOWN) {
                    LinkErrorDomain.RECOVERY_PENDING
                } else {
                    LinkErrorDomain.TRANSPORT
                }
                mutableState.value = RepositoryState.Failed(domain)
            }
            RemoteDisconnectCleanup(
                oldJob,
                oldSession,
                ownerJob,
            )
        } ?: return
        val eventJob = cleanup.eventJob
        val activeSession = cleanup.session
        val activeJob = cleanup.ownerJob
        activeSession?.close()
        activeJob?.cancel()
        eventJob?.cancel()
    }

    private fun isActiveConnection(generation: Long, source: LinkTransport): Boolean =
        synchronized(connectionStateLock) {
            activeConnectionGeneration == generation && transport === source
        }

    private fun launchOperation(
        replaceActive: Boolean = true,
        nonCancellable: Boolean = false,
        block: suspend () -> Unit,
    ): Boolean {
        val (previous, next) = synchronized(commandLock) {
            val predecessor = activeOperation
            if (!replaceActive && predecessor?.job?.isActive == true) return false
            val completion = CompletableDeferred<Unit>()
            val successorJob = repositoryScope.launch(
                start = if (nonCancellable) CoroutineStart.UNDISPATCHED else CoroutineStart.DEFAULT,
            ) {
                if (nonCancellable) {
                    withContext(NonCancellable) {
                        predecessor?.completion?.await()
                        block()
                    }
                } else {
                    predecessor?.completion?.await()
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    block()
                }
            }
            mutableOperationBusy.value = true
            successorJob.invokeOnCompletion {
                repositoryScope.launch {
                    withContext(NonCancellable) {
                        predecessor?.completion?.await()
                    }
                    completion.complete(Unit)
                    synchronized(commandLock) {
                        if (activeOperation?.completion === completion) {
                            mutableOperationBusy.value = false
                        }
                    }
                }
            }
            val successor = ActiveOperation(successorJob, completion)
            activeOperation = successor
            predecessor to successor
        }
        previous?.job?.cancel()
        return true
    }

    private data class ActiveOperation(
        val job: Job,
        val completion: CompletableDeferred<Unit>,
    )

    private data class RemoteDisconnectCleanup(
        val eventJob: Job?,
        val session: LinkSession?,
        val ownerJob: Job?,
    )

    private data class ActiveConnectionSnapshot(
        val generation: Long,
        val transport: LinkTransport,
        val session: LinkSession,
    )

    private data class ReleasedConnection(
        val eventJob: Job?,
        val session: LinkSession,
        val transport: LinkTransport,
    )

    private data class PreparedBinding(
        val journal: BindingJournal,
        val confirmationDeadlineMonotonicMillis: Long,
    )

    private companion object {
        const val RECOVERY_TIMEOUT_MS = 60_000L
        const val RECOVERY_RETRY_DELAY_MS = 500L
    }

}
