package com.microtech.link

import android.util.Log
import com.microtech.link.qr.LinkQr
import com.microtech.link.storage.BindingJournal
import com.microtech.link.storage.BindingJournalCorruptedException
import com.microtech.link.storage.BindingJournalState
import com.microtech.link.storage.BindingJournalStore
import com.microtech.link.storage.CredentialVault
import com.microtech.link.tlv.AuthorizationResult
import com.microtech.link.tlv.AuthorizationState
import com.microtech.link.tlv.AuthorizeCommitRequest
import com.microtech.link.tlv.AuthorizePrepareRequest
import com.microtech.link.tlv.AuthorizePrepareResponse
import com.microtech.link.tlv.DomainDescriptor
import com.microtech.link.tlv.GetAuthorizationRequest
import com.microtech.link.tlv.LinkError
import com.microtech.link.tlv.Manifest
import com.microtech.link.tlv.MethodDescriptor
import com.microtech.link.tlv.Snapshot
import com.microtech.link.wire.LinkState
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
    private val transportFactory:
        (discriminator: Int?, publicDiscovery: Boolean, publicInstanceId: Int?) -> LinkTransport,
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
    /** One-shot job that retries recovery after a pending transaction expires
     * (single flight; invalidated by journal revision changes). */
    @Volatile
    private var expiryRetryJob: Job? = null
    private val connectionGenerations = AtomicLong()
    @Volatile
    private var activeConnectionGeneration = 0L
    private val connectionStateLock = Any()
    private var activeOperation: ActiveOperation? = null
    private val commandLock = Any()
    private var lastSnapshotEventSequence = 0L
    private var lastSnapshotEventSequenceBootId = 0L

    @Volatile
    private var manifestWifiEnabled = false

    @Volatile
    private var wifiMethodIds: Set<Int> = emptySet()

    val wifiEnabled: Boolean get() = manifestWifiEnabled

    /** The exact Wi-Fi methods advertised by the current runtime manifest. */
    val wifiMethods: Set<Int> get() = wifiMethodIds

    fun initialize() {
        if (!initializationStarted.compareAndSet(false, true)) return
        val started = launchOperation(replaceActive = false, nonCancellable = true) {
            var initialized = false
            try {
                activeDiagnosticStage = LinkDiagnosticStage.PERSISTENCE
                mutableInitialization.value = RepositoryInitializationState.Loading
                publishJournal(loadJournal())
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

    fun startPublicBinding(instanceId: Int) {
        if (instanceId <= 0 || instanceId > 0xffffff) {
            throw LinkException.Protocol("public instance id must be a nonzero 24-bit value")
        }
        val password = com.microtech.link.security.PublicSrp.derive(
            com.microtech.link.security.PublicSrp.instanceIdBytes(instanceId),
        )
        val started = launchOperation(replaceActive = false) {
            try {
                runPublicBinding(instanceId, password)
            } finally {
                password.fill(0)
            }
        }
        if (!started) password.fill(0)
    }

    /** Scans for any public-discovery device and binds it with the derived
     * public password (QR-less bootstrap). */
    fun bindFirstPublicDevice() {
        launchOperation(replaceActive = false) {
            activeDiagnosticStage = LinkDiagnosticStage.CONNECT
            mutableState.value = RepositoryState.Connecting()
            try {
                val discoveryTransport = transportFactory(null, true, null)
                val instanceId = try {
                    val info = discoveryTransport.connect()
                    info.publicInstanceId
                        ?: throw LinkException.InvalidWire(
                            "public discovery did not report an instance id",
                        )
                } finally {
                    discoveryTransport.disconnect()
                }
                val password = com.microtech.link.security.PublicSrp.derive(
                    com.microtech.link.security.PublicSrp.instanceIdBytes(instanceId),
                )
                try {
                    runPublicBinding(instanceId, password)
                } finally {
                    password.fill(0)
                }
            } catch (error: Throwable) {
                handleFailure(error, operation = LinkDiagnosticOperation.BIND)
            }
        }
    }

    fun cancelBinding() {
        launchOperation(nonCancellable = true) {
            try {
                activeDiagnosticStage = LinkDiagnosticStage.RECONCILE
                teardownSession()
                val current = loadJournal()
                publishJournal(current)
                when (current?.state) {
                    BindingJournalState.PREPARED -> {
                        val cleared = current.clear(clock())
                        saveJournal(cleared)
                        publishJournal(cleared)
                        mutableState.value = RepositoryState.Idle
                    }
                    BindingJournalState.COMMIT_UNKNOWN -> {
                        publishJournal(current)
                        mutableState.value = RepositoryState.Failed(LinkErrorDomain.RECOVERY_PENDING)
                    }
                    BindingJournalState.COMMITTED -> {
                        publishJournal(current)
                        mutableState.value = RepositoryState.Failed(LinkErrorDomain.TRANSPORT)
                    }
                    BindingJournalState.RECOVERY_BLOCKED -> {
                        publishJournal(current)
                        mutableState.value = RepositoryState.RecoveryBlocked
                    }
                    BindingJournalState.NONE, null -> {
                        publishJournal(current)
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
                val reconciled = if (current?.state == BindingJournalState.PREPARED) {
                    current.clear(clock()).also { saveJournal(it) }
                } else {
                    current
                }
                publishJournal(reconciled)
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
                if (expectedUpdatedAtMillis != null) publishJournal(current)
                if (expectedUpdatedAtMillis != null &&
                    current?.updatedAtMillis != expectedUpdatedAtMillis
                ) {
                    publishJournal(current)
                } else {
                    teardownSession()
                    clearJournal()
                    publishJournal(null)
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
            } finally {
                /* A cleared binding invalidates any scheduled expiry retry. */
                expiryRetryJob?.cancel()
                expiryRetryJob = null
            }
        }
    }

    fun shutdown() {
        expiryRetryJob?.cancel()
        expiryRetryJob = null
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
            restoreLongTerm(activeTransport)
            subscribeLinkStateAdvisory(activeTransport)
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

    private suspend fun runPublicBinding(instanceId: Int, password: ByteArray) {
        activeDiagnosticStage = LinkDiagnosticStage.CONNECT
        teardownSession()
        try {
            val activeTransport = connectAndValidate(
                discriminator = null,
                publicDiscovery = true,
                publicInstanceId = instanceId,
            )
            try {
                val prepared = beginBootstrap(activeTransport, password)
                awaitLocalConfirmation(
                    activeTransport,
                    prepared.journal,
                    prepared.confirmationDeadlineMonotonicMillis,
                )
            } finally {
                password.fill(0)
            }
            restoreLongTerm(activeTransport)
            subscribeLinkStateAdvisory(activeTransport)
        } catch (error: Throwable) {
            val cleanupError = try {
                withContext(NonCancellable) { clearPreparedJournal() }
                null
            } catch (cleanup: Throwable) {
                cleanup
            }
            if (error is kotlinx.coroutines.CancellationException) {
                if (kotlinx.coroutines.currentCoroutineContext().isActive) {
                    handleFailure(
                        cleanupError ?: LinkRepositoryException(
                            LinkErrorDomain.TRANSPORT,
                            "transport cancelled the public binding exchange",
                            error,
                            diagnosticReason = LinkDiagnosticReason.INTERRUPTED,
                        ),
                        operation = LinkDiagnosticOperation.BIND,
                    )
                } else {
                    reconcileInterruptedOperation(LinkDiagnosticOperation.BIND)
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
            publishJournal(current)
            if (current == null) {
                mutableState.value = RepositoryState.Idle
                return
            }
            when (current.state) {
                BindingJournalState.PREPARED -> {
                    val cleared = current.clear(clock())
                    saveJournal(cleared)
                    publishJournal(cleared)
                    mutableState.value = RepositoryState.Idle
                }
                BindingJournalState.COMMITTED,
                BindingJournalState.COMMIT_UNKNOWN,
                -> {
                    val candidateTransport = transportFactory(null, false, null)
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
                                val candidateBootId = readOperationalState(
                                    candidateTransport,
                                    LinkDiagnosticStage.CONNECT,
                                ).bootId
                                val adjusted = if (current.bootId != 0L &&
                                    current.bootId != candidateBootId
                                ) {
                                    current.onDeviceBootChanged(candidateBootId, clock())
                                } else {
                                    current
                                }
                                restored = restoreLongTermWithRecovery(adjusted, candidateTransport)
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
                            publishJournal(recovered)
                            publishSnapshot(recovered)
                            subscribeLinkStateAdvisory(candidateTransport)
                        }
                        BindingJournalState.NONE -> {
                            saveJournal(recovered)
                            publishJournal(recovered)
                            mutableState.value = RepositoryState.Idle
                        }
                        else -> {
                            saveJournal(recovered)
                            publishJournal(recovered)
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
                /* If the recovery could not finish while a pending
                 * transaction is still inside its window, schedule the
                 * bounded expiry retry so the journal clears itself once the
                 * device retires the transaction. */
                scheduleExpiryRetryIfPending()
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
            val connectedBootId = readOperationalState(
                activeTransport,
                LinkDiagnosticStage.SNAPSHOT,
            ).bootId
            val adjusted = if (current.bootId != 0L && current.bootId != connectedBootId) {
                current.onDeviceBootChanged(connectedBootId, clock())
            } else {
                current
            }
            val restored = restoreLongTermWithRecovery(adjusted, activeTransport)
            saveJournal(restored)
            publishJournal(restored)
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

    /** Reads the public link state and rejects a device whose runtime has
     * entered the unrecoverable ERROR state before any sensitive step. */
    private suspend fun readOperationalState(
        activeTransport: LinkTransport,
        diagnosticStage: LinkDiagnosticStage,
    ): LinkState {
        val state = activeTransport.readPublicState()
        if (state.error) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "device runtime is in an unrecoverable error state",
                diagnosticStage = diagnosticStage,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.PUBLIC_STATE_WIRE,
            )
        }
        return state
    }

    /** Granted permissions must be a subset of the requested permissions;
     * a device granting anything else is a contract violation. */
    private fun validateGrantedPermissions(
        granted: List<Int>,
        diagnosticStage: LinkDiagnosticStage,
    ) {
        if (granted.any { it !in REQUESTED_PERMISSIONS }) {
            throw LinkRepositoryException(
                LinkErrorDomain.RECOVERY_PENDING,
                "device granted an unrequested permission",
                diagnosticStage = diagnosticStage,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.COMMIT_AUTHORIZATION_STATE,
            )
        }
    }

    private suspend fun connectAndValidate(
        discriminator: Int? = null,
        publicDiscovery: Boolean = false,
        publicInstanceId: Int? = null,
        suppliedTransport: LinkTransport? = null,
        operationOwnerJob: Job? = null,
    ): LinkTransport {
        activeDiagnosticStage = LinkDiagnosticStage.CONNECT
        mutableState.value = RepositoryState.Connecting()
        val activeTransport = suppliedTransport
            ?: transportFactory(discriminator, publicDiscovery, publicInstanceId)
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
        val publicState = try {
            activeTransport.readPublicState()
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
        if (discriminator != null && !publicState.bindable) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "device is no longer in a binding window",
                diagnosticStage = LinkDiagnosticStage.CONNECT,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.PUBLIC_STATE_BINDABLE,
            )
        }
        if (publicState.error) {
            /* ERROR means the runtime entered an unrecoverable error state:
             * stop sensitive retries and treat the device as closed until a
             * new boot id appears. */
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "device runtime is in an unrecoverable error state",
                diagnosticStage = LinkDiagnosticStage.CONNECT,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.PUBLIC_STATE_WIRE,
            )
        }
        if (publicDiscovery && !publicState.publicDiscovery) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "device is not in public discovery mode",
                diagnosticStage = LinkDiagnosticStage.CONNECT,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.PUBLIC_STATE_BINDABLE,
            )
        }
        if (!isActiveConnection(generation, activeTransport)) {
            throw LinkException.InvalidWire("connection closed during setup")
        }
        val previousSession = synchronized(connectionStateLock) {
            if (!isActiveConnection(generation, activeTransport)) {
                throw LinkException.InvalidWire("connection closed during setup")
            }
            val old = session
            session = LinkSession(activeTransport)
            old
        }
        /* A prior session (e.g. from an earlier recovery iteration) must not
         * survive a new connection: close it so its Security 2 key material
         * is wiped before the next bootstrap. */
        previousSession?.close()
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
        val bootId = readOperationalState(
            activeTransport,
            LinkDiagnosticStage.SECURITY_BOOTSTRAP,
        ).bootId
        fetchAndValidateManifest(activeSession, bootId)
        activeDiagnosticStage = LinkDiagnosticStage.AUTHORIZE_PREPARE
        val prepareBody = try {
            AuthorizePrepareRequest.encode(
                AuthorizePrepareRequest(REQUESTED_PERMISSIONS),
            )
        } catch (error: LinkException) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "prepare request encode failed",
                error,
                diagnosticStage = LinkDiagnosticStage.AUTHORIZE_PREPARE,
                diagnosticReason = LinkDiagnosticReason.MALFORMED_WIRE,
                diagnosticCheck = LinkDiagnosticCheck.PREPARE_RESPONSE,
            )
        }
        val prepareResponse = request(
            activeSession,
            LinkChannel.SESSION,
            LinkConstants.CORE_DOMAIN_ID,
            LinkConstants.CORE_DOMAIN_MAJOR,
            LinkConstants.METHOD_AUTHORIZE_PREPARE,
            bootId,
            LinkDiagnosticStage.AUTHORIZE_PREPARE,
            body = prepareBody,
            bodyStatuses = setOf(LinkError.OK),
        )
        if (prepareResponse.status == LinkError.RESOURCE_EXHAUSTED) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "device already has an administrator; public bootstrap is read-only",
                diagnosticStage = LinkDiagnosticStage.AUTHORIZE_PREPARE,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.PREPARE_RESPONSE,
            )
        }
        if (prepareResponse.status == LinkError.INVALID_ARGUMENT) {
            /* Definitive negative: the device rejected the permission list
             * (unregistered or semantically invalid). The journal is still
             * NONE here, so this fails the bind without any recovery state. */
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "device rejected the requested permission list",
                diagnosticStage = LinkDiagnosticStage.AUTHORIZE_PREPARE,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.PREPARE_RESPONSE,
            )
        }
        if (prepareResponse.status == LinkError.INTERNAL) {
            /* Device-wide escape hatch: the device is unrecoverable and the
             * client must treat it as closed (gatt.md). */
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "device reported an unrecoverable internal error during prepare",
                diagnosticStage = LinkDiagnosticStage.AUTHORIZE_PREPARE,
                diagnosticReason = LinkDiagnosticReason.REMOTE_ERROR,
                diagnosticCheck = LinkDiagnosticCheck.PREPARE_RESPONSE,
            )
        }
        if (prepareResponse.status != LinkError.OK) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "prepare failed with ${prepareResponse.status}",
                diagnosticStage = LinkDiagnosticStage.AUTHORIZE_PREPARE,
                diagnosticReason = LinkDiagnosticReason.REMOTE_ERROR,
                diagnosticCheck = LinkDiagnosticCheck.PREPARE_RESPONSE,
            )
        }
        val prepare = try {
            AuthorizePrepareResponse.decode(prepareResponse.body)
        } catch (error: LinkException) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "malformed prepare response",
                error,
                diagnosticStage = LinkDiagnosticStage.AUTHORIZE_PREPARE,
                diagnosticReason = LinkDiagnosticReason.MALFORMED_WIRE,
                diagnosticCheck = LinkDiagnosticCheck.PREPARE_RESPONSE,
            )
        } finally {
            /* The response body carries a second copy of the application
             * password; wipe it before the buffer can escape. */
            prepareResponse.body.fill(0)
        }
        val applicationPassword = prepare.applicationPassword
        val wrapped = try {
            /* The prepare response must echo exactly the requested
             * permissions; anything else would let the device redefine the
             * grant baseline. The password copy is wiped on every failure
             * path (docs/core/v2/security.md). */
            if (prepare.requestedPermissions != REQUESTED_PERMISSIONS) {
                throw LinkRepositoryException(
                    LinkErrorDomain.PROTOCOL,
                    "prepare response does not echo the requested permissions",
                    diagnosticStage = LinkDiagnosticStage.AUTHORIZE_PREPARE,
                    diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                    diagnosticCheck = LinkDiagnosticCheck.PREPARE_FIELDS,
                )
            }
            wrapCredential(applicationPassword)
        } finally {
            applicationPassword.fill(0)
        }
        val now = clock()
        val prepared = (current ?: BindingJournal.NONE).prepare(
            bootId = bootId,
            authorizationTxnId = prepare.authorizationTxnId,
            credentialId = prepare.credentialId,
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
        /* The local confirmation is performed on the device by its owner.
         * The App polls Commit: while the confirmation is still pending the
         * device answers CONFIRMATION_REQUIRED and nothing is committed; a
         * rejection or rejection-timeout retires the transaction and the
         * App aborts. The UI offers cancellation while this loop runs. */
        var pending = prepared
        activeDiagnosticStage = LinkDiagnosticStage.CONFIRMATION
        val bootId = readOperationalState(
            activeTransport,
            LinkDiagnosticStage.CONFIRMATION,
        ).bootId
        while (true) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val now = clock()
            /* Re-read the operational state before every retry: the device
             * can enter ERROR or reboot during the confirmation window. */
            val currentState = readOperationalState(
                activeTransport,
                LinkDiagnosticStage.CONFIRMATION,
            )
            if (currentState.bootId != bootId) {
                throw LinkRepositoryException(
                    LinkErrorDomain.RECOVERY_PENDING,
                    "device boot changed during confirmation",
                    diagnosticStage = LinkDiagnosticStage.CONFIRMATION,
                    diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                    diagnosticCheck = LinkDiagnosticCheck.PUBLIC_STATE_BOOT_ID,
                )
            }
            if (monotonicClock() >= confirmationDeadlineMonotonicMillis) {
                val cleared = pending.markAborted(now)
                saveJournal(cleared)
                publishJournal(cleared)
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
            when (response.status) {
                LinkError.OK -> {
                    val result = try {
                        AuthorizationResult.decode(response.body)
                    } catch (error: LinkException) {
                        throw LinkRepositoryException(
                            LinkErrorDomain.RECOVERY_PENDING,
                            "commit returned a malformed success",
                            error,
                            diagnosticStage = LinkDiagnosticStage.AUTHORIZE_COMMIT,
                            diagnosticReason = LinkDiagnosticReason.MALFORMED_WIRE,
                            diagnosticCheck = LinkDiagnosticCheck.COMMIT_RESPONSE,
                        )
                    } finally {
                        response.body.fill(0)
                    }
                    if (result.state != AuthorizationState.AUTHORIZED) {
                        throw LinkRepositoryException(
                            LinkErrorDomain.RECOVERY_PENDING,
                            "commit returned an invalid authorization state",
                            diagnosticStage = LinkDiagnosticStage.AUTHORIZE_COMMIT,
                            diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                            diagnosticCheck = LinkDiagnosticCheck.COMMIT_AUTHORIZATION_STATE,
                        )
                    }
                    if (!result.credentialId.contentEquals(inFlight.credentialId)) {
                        throw LinkRepositoryException(
                            LinkErrorDomain.RECOVERY_PENDING,
                            "commit returned an ambiguous credential id",
                            diagnosticStage = LinkDiagnosticStage.AUTHORIZE_COMMIT,
                            diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                            diagnosticCheck = LinkDiagnosticCheck.COMMIT_CREDENTIAL_ID_MATCH,
                        )
                    }
                    validateGrantedPermissions(
                        result.grantedPermissions,
                        LinkDiagnosticStage.AUTHORIZE_COMMIT,
                    )
                    val committed = inFlight.markCommitted(
                        result.deviceAuthorizationId,
                        clock(),
                    )
                    saveJournal(committed)
                    mutableJournal.value = committed
                    return
                }
                LinkError.CONFIRMATION_REQUIRED -> {
                    val result = try {
                        AuthorizationResult.decode(response.body)
                    } catch (error: LinkException) {
                        throw LinkRepositoryException(
                            LinkErrorDomain.RECOVERY_PENDING,
                            "commit confirmation response was malformed",
                            error,
                            diagnosticStage = LinkDiagnosticStage.AUTHORIZE_COMMIT,
                            diagnosticReason = LinkDiagnosticReason.MALFORMED_WIRE,
                            diagnosticCheck = LinkDiagnosticCheck.COMMIT_RESPONSE,
                        )
                    } finally {
                        response.body.fill(0)
                    }
                    if (result.state != AuthorizationState.CONFIRMATION_PENDING) {
                        throw LinkRepositoryException(
                            LinkErrorDomain.RECOVERY_PENDING,
                            "commit confirmation returned an invalid state",
                            diagnosticStage = LinkDiagnosticStage.AUTHORIZE_COMMIT,
                            diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                            diagnosticCheck = LinkDiagnosticCheck.COMMIT_AUTHORIZATION_STATE,
                        )
                    }
                    if (!result.credentialId.contentEquals(inFlight.credentialId)) {
                        throw LinkRepositoryException(
                            LinkErrorDomain.RECOVERY_PENDING,
                            "commit confirmation returned an ambiguous credential id",
                            diagnosticStage = LinkDiagnosticStage.AUTHORIZE_COMMIT,
                            diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                            diagnosticCheck = LinkDiagnosticCheck.COMMIT_CREDENTIAL_ID_MATCH,
                        )
                    }
                    validateGrantedPermissions(
                        result.grantedPermissions,
                        LinkDiagnosticStage.AUTHORIZE_COMMIT,
                    )
                    pending = inFlight.markConfirmationRequired(clock())
                    saveJournal(pending)
                    mutableJournal.value = pending
                    mutableState.value = RepositoryState.AwaitingConfirmation(pending.expiresAtMillis!!)
                    activeDiagnosticStage = LinkDiagnosticStage.CONFIRMATION
                    delay(commitPollIntervalMillis)
                }
                LinkError.NOT_FOUND, LinkError.INVALID_ARGUMENT -> {
                    val cleared = inFlight.markAborted(clock())
                    saveJournal(cleared)
                    publishJournal(cleared)
                    throw LinkRepositoryException(
                        LinkErrorDomain.PROTOCOL,
                        "commit rejected with ${response.status}; prepare again",
                        diagnosticStage = LinkDiagnosticStage.AUTHORIZE_COMMIT,
                        diagnosticReason = LinkDiagnosticReason.REMOTE_ERROR,
                        diagnosticCheck = LinkDiagnosticCheck.COMMIT_REMOTE_ERROR,
                    )
                }
                else -> throw LinkRepositoryException(
                    LinkErrorDomain.RECOVERY_PENDING,
                    "commit result is uncertain after ${response.status}",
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
    ): LinkWire.Response {
        val body = try {
            AuthorizeCommitRequest.encode(
                AuthorizeCommitRequest(
                    authorizationTxnId = inFlight.authorizationTxnId,
                    credentialId = inFlight.credentialId,
                ),
            )
        } catch (error: LinkException) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "commit request encode failed",
                error,
                diagnosticStage = LinkDiagnosticStage.AUTHORIZE_COMMIT,
                diagnosticReason = LinkDiagnosticReason.MALFORMED_WIRE,
                diagnosticCheck = LinkDiagnosticCheck.COMMIT_RESPONSE,
            )
        }
        return try {
            request(
                requireNotNull(session),
                LinkChannel.SESSION,
                LinkConstants.CORE_DOMAIN_ID,
                LinkConstants.CORE_DOMAIN_MAJOR,
                LinkConstants.METHOD_AUTHORIZE_COMMIT,
                bootId,
                LinkDiagnosticStage.AUTHORIZE_COMMIT,
                body = body,
                bodyStatuses = setOf(LinkError.OK, LinkError.CONFIRMATION_REQUIRED),
            )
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
        } finally {
            body.fill(0)
        }
    }

    private suspend fun restoreLongTerm(activeTransport: LinkTransport) {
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
        val state = readOperationalState(
            activeTransport,
            LinkDiagnosticStage.SECURITY_BOOTSTRAP,
        )
        if (state.bootId != committed.bootId) {
            throw LinkRepositoryException(
                LinkErrorDomain.RECOVERY_PENDING,
                "device boot changed during long-term bootstrap",
                diagnosticStage = LinkDiagnosticStage.SECURITY_BOOTSTRAP,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.PUBLIC_STATE_BOOT_ID,
            )
        }
        fetchAndValidateManifest(activeSession, state.bootId)
        publishSnapshot(committed)
    }

    private suspend fun restoreLongTermWithRecovery(
        current: BindingJournal,
        activeTransport: LinkTransport,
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
        val state = readOperationalState(
            activeTransport,
            LinkDiagnosticStage.SECURITY_BOOTSTRAP,
        )
        if (state.bootId != current.bootId) {
            throw LinkRepositoryException(
                LinkErrorDomain.RECOVERY_PENDING,
                "device boot changed during long-term bootstrap",
                diagnosticStage = LinkDiagnosticStage.SECURITY_BOOTSTRAP,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.PUBLIC_STATE_BOOT_ID,
            )
        }
        fetchAndValidateManifest(activeSession, state.bootId)
        return if (current.state == BindingJournalState.COMMIT_UNKNOWN) {
            queryAuthorization(current)
        } else {
            current
        }
    }

    /** link_state Notify is reserved for authorized sessions (profile
     * `notify_admission: authorized`); subscribe only after authorization is
     * established. Notifications are a hint and polling stays authoritative,
     * so a subscription failure is logged and never fails the bind. */
    private suspend fun subscribeLinkStateAdvisory(activeTransport: LinkTransport) {
        runCatching { activeTransport.subscribeLinkState() }
            .onFailure { error ->
                Log.w(LOG_TAG, "link_state notification subscription failed", error)
            }
    }

    /** Fetches and validates the runtime manifest so domain capability state
     * (`wifiEnabled`) always reflects the current device publication. The
     * capability cache is invalidated up front so a malformed or
     * incompatible manifest can never leave stale capabilities behind. */
    private suspend fun fetchAndValidateManifest(
        activeSession: LinkSession,
        bootId: Long,
    ) {
        manifestWifiEnabled = false
        wifiMethodIds = emptySet()
        val manifestResponse = request(
            activeSession,
            LinkChannel.SESSION,
            LinkConstants.CORE_DOMAIN_ID,
            LinkConstants.CORE_DOMAIN_MAJOR,
            LinkConstants.METHOD_GET_MANIFEST,
            bootId,
            LinkDiagnosticStage.CAPABILITIES,
            body = EMPTY_BODY,
        )
        if (manifestResponse.status != LinkError.OK) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "get_manifest failed with ${manifestResponse.status}",
                diagnosticStage = LinkDiagnosticStage.CAPABILITIES,
                diagnosticReason = LinkDiagnosticReason.REMOTE_ERROR,
                diagnosticCheck = LinkDiagnosticCheck.CAPABILITIES_RESPONSE,
            )
        }
        val manifest = try {
            Manifest.decode(manifestResponse.body)
        } catch (error: LinkException) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "malformed manifest response",
                error,
                diagnosticStage = LinkDiagnosticStage.CAPABILITIES,
                diagnosticReason = LinkDiagnosticReason.MALFORMED_WIRE,
                diagnosticCheck = LinkDiagnosticCheck.CAPABILITIES_RESPONSE,
            )
        }
        validateManifest(manifest)
    }

    /**
     * Recovers a `COMMIT_UNKNOWN` journal by querying `GetAuthorization`
     * (recovery bit). While the transaction is still inside its window the
     * query is polled: the device may still be awaiting local confirmation
     * (`CONFIRMATION_PENDING`) and the owner can accept it later. The poll
     * is bounded by the transaction expiry (capped at
     * [RECOVERY_QUERY_POLL_MAX_MS]) and ends with one final probe that
     * classifies the outcome:
     *
     * - `NOT_FOUND`: definite absence -> abort (clear the journal);
     * - `OK/AUTHORIZED`: committed -> mark committed;
     * - persistent remote failures (`STORAGE`/`INTERNAL`) -> recovery is
     *   blocked (`RECOVERY_BLOCKED`), never reported as `NOT_FOUND`;
     * - anything else still pending -> `RECOVERY_PENDING` keeps the durable
     *   record; an expiry retry job clears it once the device retires the
     *   transaction.
     */
    private suspend fun queryAuthorization(current: BindingJournal): BindingJournal {
        activeDiagnosticStage = LinkDiagnosticStage.AUTHORIZATION_RECOVERY
        val bootId = current.bootId
        val activeSession = requireNotNull(session)
        val body = try {
            GetAuthorizationRequest.encode(
                GetAuthorizationRequest(current.credentialId),
            )
        } catch (error: LinkException) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "authorization recovery request encode failed",
                error,
                diagnosticStage = LinkDiagnosticStage.AUTHORIZATION_RECOVERY,
                diagnosticReason = LinkDiagnosticReason.MALFORMED_WIRE,
                diagnosticCheck = LinkDiagnosticCheck.RECOVERY_RESPONSE,
            )
        }
        return try {
            val now = clock()
            val transactionRemaining = (current.expiresAtMillis ?: 0L) - now
            val deadline = now + if (transactionRemaining > 0L) {
                minOf(transactionRemaining, RECOVERY_QUERY_POLL_MAX_MS)
            } else {
                /* The transaction is already expired: a single final probe
                 * decides the outcome. */
                0L
            }
            var lastRetryable: LinkError? = null
            if (clock() < deadline) {
                while (true) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    when (val probe = queryAuthorizationOnce(activeSession, bootId, body, current)) {
                        is AuthorizationProbe.Committed -> return probe.journal
                        is AuthorizationProbe.Aborted -> return probe.journal
                        AuthorizationProbe.Pending -> lastRetryable = null
                        is AuthorizationProbe.Retryable -> lastRetryable = probe.status
                    }
                    if (clock() >= deadline) break
                    delay(RECOVERY_POLL_INTERVAL_MS)
                }
            }
            /* The in-window poll ended without a terminal result: probe once
             * more so the final classification reflects the current device
             * state, not a stale in-window response. */
            val finalProbe = queryAuthorizationOnce(activeSession, bootId, body, current)
            when (finalProbe) {
                is AuthorizationProbe.Committed -> finalProbe.journal
                is AuthorizationProbe.Aborted -> finalProbe.journal
                AuthorizationProbe.Pending -> {
                    val persistent = lastRetryable in PERSISTENT_RECOVERY_FAILURES
                    if (persistent) {
                        current.markRecoveryBlocked(clock())
                    } else {
                        throw LinkRepositoryException(
                            LinkErrorDomain.RECOVERY_PENDING,
                            "authorization recovery remains pending past the transaction window",
                            diagnosticStage = LinkDiagnosticStage.AUTHORIZATION_RECOVERY,
                            diagnosticReason = LinkDiagnosticReason.RECOVERY_PENDING,
                            diagnosticCheck = LinkDiagnosticCheck.RECOVERY_REMOTE_ERROR,
                        )
                    }
                }

                is AuthorizationProbe.Retryable -> {
                    if (finalProbe.status in PERSISTENT_RECOVERY_FAILURES) {
                        current.markRecoveryBlocked(clock())
                    } else {
                        throw LinkRepositoryException(
                            LinkErrorDomain.RECOVERY_PENDING,
                            "authorization recovery did not complete within the transaction window",
                            diagnosticStage = LinkDiagnosticStage.AUTHORIZATION_RECOVERY,
                            diagnosticReason = LinkDiagnosticReason.RECOVERY_PENDING,
                            diagnosticCheck = LinkDiagnosticCheck.RECOVERY_REMOTE_ERROR,
                        )
                    }
                }
            }
        } finally {
            body.fill(0)
        }
    }

    /** One `GetAuthorization` probe. Returns a classification instead of
     * throwing for every remote outcome; malformed and ambiguous responses
     * still fail with `RECOVERY_PENDING`. */
    private suspend fun queryAuthorizationOnce(
        activeSession: LinkSession,
        bootId: Long,
        body: ByteArray,
        current: BindingJournal,
    ): AuthorizationProbe {
        val response = try {
            request(
                activeSession,
                LinkChannel.SESSION,
                LinkConstants.CORE_DOMAIN_ID,
                LinkConstants.CORE_DOMAIN_MAJOR,
                LinkConstants.METHOD_GET_AUTHORIZATION,
                bootId,
                LinkDiagnosticStage.AUTHORIZATION_RECOVERY,
                body = body,
                recovery = true,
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
        return when (response.status) {
            LinkError.OK -> {
                val result = try {
                    AuthorizationResult.decode(response.body)
                } catch (error: LinkException) {
                    throw LinkRepositoryException(
                        LinkErrorDomain.RECOVERY_PENDING,
                        "authorization recovery returned a malformed success",
                        error,
                        diagnosticStage = LinkDiagnosticStage.AUTHORIZATION_RECOVERY,
                        diagnosticReason = LinkDiagnosticReason.MALFORMED_WIRE,
                        diagnosticCheck = LinkDiagnosticCheck.RECOVERY_RESPONSE,
                    )
                } finally {
                    response.body.fill(0)
                }
                if (!result.credentialId.contentEquals(current.credentialId)) {
                    /* An OK response that fails to echo the requested
                     * identity is ambiguous, never a definite absence:
                     * keep the durable record for a later retry. */
                    result.credentialId.fill(0)
                    result.deviceAuthorizationId.fill(0)
                    throw LinkRepositoryException(
                        LinkErrorDomain.RECOVERY_PENDING,
                        "authorization recovery returned a mismatched credential id",
                        diagnosticStage = LinkDiagnosticStage.AUTHORIZATION_RECOVERY,
                        diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                        diagnosticCheck = LinkDiagnosticCheck.RECOVERY_RESPONSE,
                    )
                }
                if (result.state != AuthorizationState.AUTHORIZED) {
                    /* CONFIRMATION_PENDING/PREPARED/...: the transaction is
                     * still alive on the device; poll again inside the
                     * window. No credential copy may survive. */
                    result.credentialId.fill(0)
                    result.deviceAuthorizationId.fill(0)
                    return AuthorizationProbe.Pending
                }
                validateGrantedPermissions(
                    result.grantedPermissions,
                    LinkDiagnosticStage.AUTHORIZATION_RECOVERY,
                )
                AuthorizationProbe.Committed(current.markCommitted(result.deviceAuthorizationId, clock()))
            }

            LinkError.NOT_FOUND -> AuthorizationProbe.Aborted(current.markAborted(clock()))
            LinkError.STORAGE,
            LinkError.INTERNAL,
            LinkError.UNAVAILABLE,
            -> AuthorizationProbe.Retryable(response.status)
            else -> throw LinkRepositoryException(
                LinkErrorDomain.RECOVERY_PENDING,
                "authorization recovery failed with ${response.status}",
                diagnosticStage = LinkDiagnosticStage.AUTHORIZATION_RECOVERY,
                diagnosticReason = LinkDiagnosticReason.RECOVERY_PENDING,
                diagnosticCheck = LinkDiagnosticCheck.RECOVERY_REMOTE_ERROR,
            )
        }
    }

    /** Outcome of one `GetAuthorization` probe. */
    private sealed interface AuthorizationProbe {
        data class Committed(val journal: BindingJournal) : AuthorizationProbe
        data class Aborted(val journal: BindingJournal) : AuthorizationProbe

        /** Transaction still pending on the device (e.g. `CONFIRMATION_PENDING`). */
        data object Pending : AuthorizationProbe

        /** Non-terminal remote condition that may clear: `UNAVAILABLE`,
         * `STORAGE`, `INTERNAL`. */
        data class Retryable(val status: LinkError) : AuthorizationProbe
    }

    /**
     * Schedules one bounded expiry-retry job when automatic recovery failed
     * while a `COMMIT_UNKNOWN` transaction is still inside its window (e.g.
     * the App could not re-authenticate because the device verifier still
     * belongs to the bootstrap POP). Once the device retires the transaction
     * the retry observes `NOT_FOUND` and clears the journal automatically.
     */
    private fun scheduleExpiryRetryIfPending() {
        val journal = mutableJournal.value ?: return
        if (journal.state != BindingJournalState.COMMIT_UNKNOWN) return
        val expiresAtMillis = journal.expiresAtMillis ?: return
        val remaining = expiresAtMillis - clock()
        if (remaining <= 0L) return
        val previous = expiryRetryJob
        if (previous?.isActive == true) return
        expiryRetryJob = repositoryScope.launch {
            try {
                delay(minOf(remaining + EXPIRY_RETRY_GRACE_MS, EXPIRY_RETRY_MAX_DELAY_MS))
                attemptExpiryRecovery(journal.updatedAtMillis, attempt = 1)
            } catch (error: kotlinx.coroutines.CancellationException) {
                /* Replaced by a newer job or shut down. */
            }
        }
    }

    /** Runs up to [EXPIRY_RETRY_ATTEMPTS] recovery attempts after the
     * transaction expiry, each as an exclusive operation, until the journal
     * leaves `COMMIT_UNKNOWN` or the attempts are exhausted. */
    private suspend fun attemptExpiryRecovery(revision: Long, attempt: Int) {
        var currentAttempt = attempt
        while (currentAttempt <= EXPIRY_RETRY_ATTEMPTS) {
            if (!expiryRetryEligible(revision)) return
            runExclusiveOperation { runRecovery() }
            val journal = mutableJournal.value
            if (journal?.state != BindingJournalState.COMMIT_UNKNOWN) return
            if (currentAttempt >= EXPIRY_RETRY_ATTEMPTS) return
            delay(EXPIRY_RETRY_BACKOFF_MS)
            currentAttempt++
        }
    }

    private fun expiryRetryEligible(revision: Long): Boolean {
        val journal = mutableJournal.value ?: return false
        return journal.state == BindingJournalState.COMMIT_UNKNOWN &&
            journal.updatedAtMillis == revision
    }

    /** Runs [block] as an exclusive repository operation and suspends until
     * it completes (used by background retry jobs that must not interleave
     * with user operations). */
    private suspend fun runExclusiveOperation(block: suspend () -> Unit) {
        val completed = CompletableDeferred<Unit>()
        val started = launchOperation(
            replaceActive = true,
            nonCancellable = false,
            completion = completed,
            block = block,
        )
        if (started) completed.await()
    }

    private suspend fun publishSnapshot(committed: BindingJournal) {
        activeDiagnosticStage = LinkDiagnosticStage.SNAPSHOT
        val connection = activeConnectionSnapshot()
        val bootId = committed.bootId
        val response = request(
            connection.session,
            LinkChannel.SESSION,
            LinkConstants.CORE_DOMAIN_ID,
            LinkConstants.CORE_DOMAIN_MAJOR,
            LinkConstants.METHOD_GET_LINK_SNAPSHOT,
            bootId,
            LinkDiagnosticStage.SNAPSHOT,
            body = EMPTY_BODY,
        )
        if (response.status != LinkError.OK) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "snapshot failed with ${response.status}",
                diagnosticStage = LinkDiagnosticStage.SNAPSHOT,
                diagnosticReason = LinkDiagnosticReason.REMOTE_ERROR,
                diagnosticCheck = LinkDiagnosticCheck.SNAPSHOT_REMOTE_ERROR,
            )
        }
        val snapshot = try {
            Snapshot.decode(response.body)
        } catch (error: LinkException) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "malformed snapshot response",
                error,
                diagnosticStage = LinkDiagnosticStage.SNAPSHOT,
                diagnosticReason = LinkDiagnosticReason.MALFORMED_WIRE,
                diagnosticCheck = LinkDiagnosticCheck.SNAPSHOT_BODY,
            )
        }
        val eventSequence = snapshot.eventSequence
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
        val linkState = try {
            LinkState.parse(snapshot.linkState)
        } catch (error: LinkException) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "snapshot link state is invalid",
                error,
                diagnosticStage = LinkDiagnosticStage.SNAPSHOT,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.SNAPSHOT_BODY,
            )
        }
        if (linkState.bootId != bootId) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "snapshot boot id does not match the session",
                diagnosticStage = LinkDiagnosticStage.SNAPSHOT,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.SNAPSHOT_BOOT_ID,
            )
        }
        if (!linkState.bound) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "snapshot binding state is not bound",
                diagnosticStage = LinkDiagnosticStage.SNAPSHOT,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.SNAPSHOT_BINDING_STATE,
            )
        }
        if (!linkState.authorized) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "snapshot authorization state is not authorized",
                diagnosticStage = LinkDiagnosticStage.SNAPSHOT,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.SNAPSHOT_AUTHORIZATION_STATE,
            )
        }
        if (linkState.error) {
            /* ERROR means the runtime entered an unrecoverable error state:
             * never publish Ready for it; keep the durable journal and fail
             * the snapshot so the client waits for a new boot id. */
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "snapshot reports an unrecoverable runtime error",
                diagnosticStage = LinkDiagnosticStage.SNAPSHOT,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.SNAPSHOT_BODY,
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

    private fun validateManifest(manifest: Manifest) {
        val protocol = manifest.protocolVersion
        val profile = manifest.profileVersion
        val framing = manifest.framing
        val security = manifest.security
        if (protocol.major != LinkConstants.PROTOCOL_MAJOR ||
            profile.major != LinkConstants.PROFILE_MAJOR ||
            protocol.minor != LinkConstants.PROTOCOL_MINOR ||
            profile.minor != LinkConstants.PROFILE_MINOR ||
            framing.framingVersion != LinkConstants.FRAMING_VERSION ||
            framing.headerBytes != LinkConstants.FRAMING_HEADER_BYTES ||
            framing.preferredAttMtu != LinkConstants.PREFERRED_ATT_MTU ||
            framing.maximumSessionMessageBytes != LinkConstants.MAX_SESSION_MESSAGE_BYTES ||
            framing.maximumControlMessageBytes != LinkConstants.MAX_CONTROL_MESSAGE_BYTES ||
            framing.maximumDomainPayloadBytes != LinkConstants.MAX_DOMAIN_PAYLOAD_BYTES ||
            security.protocommSecurityVersion != LinkConstants.PROTOCOMM_SECURITY_VERSION ||
            security.protocommSecurityPatchVersion != LinkConstants.PROTOCOMM_SECURITY_PATCH_VERSION ||
            !security.leSecureConnectionsOnly ||
            security.encryptionKeyBytes != LinkConstants.SECURITY_ENCRYPTION_KEY_BYTES ||
            security.maximumBonds != LinkConstants.MAXIMUM_BONDS ||
            !security.localConfirmationForGrants ||
            !security.qrBootstrapUsesPop ||
            !security.publicBootstrapUsesScLocalConfirmation
        ) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "incompatible device manifest",
                diagnosticStage = LinkDiagnosticStage.CAPABILITIES,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.CAPABILITIES_FIELDS,
            )
        }
        val core = manifest.domains.firstOrNull {
            it.domainId == LinkConstants.CORE_DOMAIN_ID
        }
        if (core == null || core.major != LinkConstants.CORE_DOMAIN_MAJOR ||
            core.minor != LinkConstants.PROTOCOL_MINOR
        ) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "core domain is missing or unsupported",
                diagnosticStage = LinkDiagnosticStage.CAPABILITIES,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.CAPABILITIES_FIELDS,
            )
        }
        validateMethodDescriptors(core, CORE_METHOD_DESCRIPTORS, "core", requireAll = true)
        val wifi = manifest.domains.firstOrNull {
            it.domainId == LinkConstants.WIFI_DOMAIN_ID
        }
        if (wifi != null) {
            if (wifi.major != LinkConstants.WIFI_DOMAIN_MAJOR ||
                wifi.minor != LinkConstants.PROTOCOL_MINOR
            ) {
                throw LinkRepositoryException(
                    LinkErrorDomain.PROTOCOL,
                    "wifi domain version is unsupported",
                    diagnosticStage = LinkDiagnosticStage.CAPABILITIES,
                    diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                    diagnosticCheck = LinkDiagnosticCheck.CAPABILITIES_FIELDS,
                )
            }
            validateMethodDescriptors(wifi, WIFI_METHOD_DESCRIPTORS, "wifi", requireAll = false)
        }
        manifestWifiEnabled = wifi != null
        wifiMethodIds = wifi?.methods?.map { it.methodId }?.toSet() ?: emptySet()
    }

    /** Requires every expected method to be advertised with the exact frozen
     * descriptor (when [requireAll]), and rejects unknown methods inside the
     * known domain (docs/repository/conformance.md); unsupported domains are
     * tolerated but never called. Core methods are mandatory; a domain that
     * publishes only a subset of its registered methods stays usable through
     * the per-method capability gate. */
    private fun validateMethodDescriptors(
        domain: DomainDescriptor,
        expected: Map<Int, MethodDescriptor>,
        what: String,
        requireAll: Boolean,
    ) {
        val extra = domain.methods.map { it.methodId }.filterNot { it in expected.keys }
        if (extra.isNotEmpty()) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "$what domain publishes unknown methods $extra",
                diagnosticStage = LinkDiagnosticStage.CAPABILITIES,
                diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                diagnosticCheck = LinkDiagnosticCheck.CAPABILITIES_FIELDS,
            )
        }
        for ((methodId, descriptor) in expected) {
            val actual = domain.methods.firstOrNull { it.methodId == methodId }
                ?: if (requireAll) {
                    throw LinkRepositoryException(
                        LinkErrorDomain.PROTOCOL,
                        "$what method $methodId is missing from the manifest",
                        diagnosticStage = LinkDiagnosticStage.CAPABILITIES,
                        diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                        diagnosticCheck = LinkDiagnosticCheck.CAPABILITIES_FIELDS,
                    )
                } else {
                    continue
                }
            if (actual.permissionId != descriptor.permissionId ||
                actual.asynchronous != descriptor.asynchronous ||
                actual.maximumRequestBytes != descriptor.maximumRequestBytes ||
                actual.maximumResponseBytes != descriptor.maximumResponseBytes
            ) {
                throw LinkRepositoryException(
                    LinkErrorDomain.PROTOCOL,
                    "$what method $methodId descriptor mismatch",
                    diagnosticStage = LinkDiagnosticStage.CAPABILITIES,
                    diagnosticReason = LinkDiagnosticReason.CONTRACT_MISMATCH,
                    diagnosticCheck = LinkDiagnosticCheck.CAPABILITIES_FIELDS,
                )
            }
        }
    }

    private suspend fun request(
        activeSession: LinkSession,
        channel: LinkChannel,
        domainId: Int,
        domainMajor: Int,
        methodId: Int,
        bootId: Long,
        diagnosticStage: LinkDiagnosticStage,
        body: ByteArray,
        recovery: Boolean = false,
        bodyStatuses: Set<LinkError> = setOf(LinkError.OK),
    ): LinkWire.Response {
        val callId = activeSession.nextRequestId()
        val payload = try {
            LinkWire.buildRequest(
                domainId = domainId,
                domainMajor = domainMajor,
                methodId = methodId,
                callId = callId,
                bootId = bootId,
                body = body,
                recovery = recovery,
            )
        } catch (error: LinkException) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "request encode failed",
                error,
                diagnosticStage = diagnosticStage,
                diagnosticReason = LinkDiagnosticReason.MALFORMED_WIRE,
                diagnosticCheck = LinkDiagnosticCheck.ENVELOPE_CANONICAL,
            )
        }
        val plaintextResponse = try {
            activeSession.request(channel, payload)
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
            payload.fill(0)
        }
        val response = try {
            LinkWire.parseResponse(
                payload = plaintextResponse,
                expectedDomainId = domainId,
                expectedMajor = domainMajor,
                expectedMethodId = methodId,
                expectedCallId = callId,
                expectedBootId = bootId,
                bodyStatuses = bodyStatuses,
                maxBodyBytes = when (channel) {
                    LinkChannel.SESSION -> LinkConstants.MAX_SESSION_BODY_BYTES
                    LinkChannel.CONTROL -> LinkConstants.MAX_CONTROL_BODY_BYTES
                },
            )
        } catch (error: LinkException) {
            throw LinkRepositoryException(
                LinkErrorDomain.PROTOCOL,
                "invalid response envelope",
                error,
                diagnosticStage = diagnosticStage,
                diagnosticReason = LinkDiagnosticReason.MALFORMED_WIRE,
                diagnosticCheck = LinkDiagnosticCheck.ENVELOPE_CANONICAL,
            )
        } finally {
            plaintextResponse.fill(0)
        }
        if (response.status != LinkError.OK) {
            val allowed = CORE_ALLOWED_STATUSES[methodId] ?: emptySet()
            if (response.status !in allowed && response.status !in GLOBAL_ROUTING_ERRORS &&
                response.status !in DEVICE_ESCAPE_HATCH_STATUSES
            ) {
                throw LinkRepositoryException(
                    LinkErrorDomain.PROTOCOL,
                    "unexpected status ${response.status} for method $methodId",
                    diagnosticStage = diagnosticStage,
                    diagnosticReason = LinkDiagnosticReason.REMOTE_ERROR,
                    diagnosticCheck = LinkDiagnosticCheck.ENVELOPE_CANONICAL,
                )
            }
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
            publishJournal(journal)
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
            publishJournal(durable)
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
            publishJournal(cleared)
        } else {
            publishJournal(current)
        }
    }

    /** Publishes a journal value; whenever the binding is cleared the
     * manifest capability cache is invalidated so Wi-Fi calls stop until
     * the next validated manifest. */
    private fun publishJournal(journal: BindingJournal?) {
        if (journal == null || journal.state == BindingJournalState.NONE) {
            manifestWifiEnabled = false
            wifiMethodIds = emptySet()
        }
        mutableJournal.value = journal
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
            /* Classify from the published journal; skip the write when the
             * state already carries the same classification so a concurrent
             * operation reconciliation is never downgraded or clobbered. */
            val domain = if (mutableJournal.value?.state == BindingJournalState.COMMIT_UNKNOWN) {
                LinkErrorDomain.RECOVERY_PENDING
            } else {
                LinkErrorDomain.TRANSPORT
            }
            val current = mutableState.value
            if (current !is RepositoryState.Idle &&
                (current !is RepositoryState.Failed || current.domain != domain)
            ) {
                interruptedDiagnosticStage = activeDiagnosticStage
                    ?: LinkDiagnosticStage.RECONCILE
                mutableState.value = RepositoryState.Failed(domain)
            } else {
                interruptedDiagnosticStage = interruptedDiagnosticStage
                    ?: (activeDiagnosticStage ?: LinkDiagnosticStage.RECONCILE)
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
        completion: CompletableDeferred<Unit> = CompletableDeferred(),
        block: suspend () -> Unit,
    ): Boolean {
        val (previous, next) = synchronized(commandLock) {
            val predecessor = activeOperation
            if (!replaceActive && predecessor?.job?.isActive == true) return false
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

    internal companion object {
        private const val LOG_TAG = "DeviceLinkRepository"

        const val RECOVERY_TIMEOUT_MS = 60_000L
        const val RECOVERY_RETRY_DELAY_MS = 500L

        /** Interval between `GetAuthorization` probes while a pending
         * transaction is still inside its window. */
        const val RECOVERY_POLL_INTERVAL_MS = 2_000L

        /** Upper bound for one `queryAuthorization` poll window. Kept below
         * [RECOVERY_TIMEOUT_MS] so the poll finishes before the outer
         * candidate-loop timeout expires. */
        const val RECOVERY_QUERY_POLL_MAX_MS = 30_000L

        /** Remote conditions that persist past the transaction window and
         * therefore block automatic recovery (`RECOVERY_BLOCKED`) instead of
         * staying pending. `UNAVAILABLE` stays retryable. */
        val PERSISTENT_RECOVERY_FAILURES = setOf(
            LinkError.STORAGE,
            LinkError.INTERNAL,
        )

        /** Grace added to the transaction expiry before the first automatic
         * retry, so a device-side retirement is surely visible. */
        const val EXPIRY_RETRY_GRACE_MS = 5_000L

        /** Upper bound for the initial expiry-retry delay (transaction expiry
         * is at most 120 s after Prepare). */
        const val EXPIRY_RETRY_MAX_DELAY_MS = 120_000L

        /** Backoff between automatic expiry-retry attempts. */
        const val EXPIRY_RETRY_BACKOFF_MS = 30_000L

        /** Maximum automatic expiry-retry attempts (covers clock skew between
         * the App and a clock-less device). */
        const val EXPIRY_RETRY_ATTEMPTS = 3

        val EMPTY_BODY = ByteArray(0)

        /**
         * App-side permission policy: every permission the App requests or
         * accepts must be one it knows (the supported subset of the frozen
         * registry). The codec enforces only schema bounds; this layer
         * rejects unknown registry ids (docs/core/v2/operations.md).
         */
        internal fun validateKnownPermissions(values: List<Int>, what: String = "permissions") {
            if (values.isEmpty()) {
                throw LinkException.Protocol("$what must not be empty")
            }
            if (values.any { it !in REQUESTED_PERMISSIONS }) {
                throw LinkException.Protocol("$what contains an unknown permission id")
            }
        }

        /** Frozen Core v2 method descriptors (schemas/core/v2.yaml). */
        val CORE_METHOD_DESCRIPTORS = mapOf(
            LinkConstants.METHOD_GET_MANIFEST to MethodDescriptor(1, LinkConstants.PERMISSION_CORE_READ, false, 0, 1005),
            LinkConstants.METHOD_GET_LINK_SNAPSHOT to MethodDescriptor(2, LinkConstants.PERMISSION_CORE_READ, false, 0, 1005),
            LinkConstants.METHOD_AUTHORIZE_PREPARE to MethodDescriptor(3, LinkConstants.PERMISSION_CORE_BIND, false, 80, 256),
            LinkConstants.METHOD_AUTHORIZE_COMMIT to MethodDescriptor(4, LinkConstants.PERMISSION_CORE_BIND, false, 64, 256),
            LinkConstants.METHOD_GET_AUTHORIZATION to MethodDescriptor(5, LinkConstants.PERMISSION_CORE_READ, false, 20, 256),
            LinkConstants.METHOD_GET_OPERATION to MethodDescriptor(6, LinkConstants.PERMISSION_CORE_READ, false, 32, 3072),
            LinkConstants.METHOD_CANCEL_OPERATION to MethodDescriptor(7, LinkConstants.PERMISSION_CORE_OPERATE, false, 32, 3072),
        )

        /** Frozen Wi-Fi v1 method descriptors (schemas/domains/wifi/v1.yaml). */
        val WIFI_METHOD_DESCRIPTORS = mapOf(
            1 to MethodDescriptor(1, LinkConstants.PERMISSION_WIFI_READ, false, 0, 256),
            2 to MethodDescriptor(2, LinkConstants.PERMISSION_WIFI_SCAN, true, 8, 16),
            3 to MethodDescriptor(3, LinkConstants.PERMISSION_WIFI_READ, false, 32, 768),
            4 to MethodDescriptor(4, LinkConstants.PERMISSION_WIFI_WRITE, true, 160, 16),
            5 to MethodDescriptor(5, LinkConstants.PERMISSION_WIFI_WRITE, true, 0, 16),
            6 to MethodDescriptor(6, LinkConstants.PERMISSION_WIFI_WRITE, true, 0, 16),
            7 to MethodDescriptor(7, LinkConstants.PERMISSION_WIFI_WRITE, true, 0, 16),
            8 to MethodDescriptor(8, LinkConstants.PERMISSION_WIFI_WRITE, true, 8, 16),
        )

        /** Method-specific `allowed_statuses` for Core methods
         * (schemas/core/v2.yaml); routing errors may accompany any method. */
        val CORE_ALLOWED_STATUSES = mapOf(
            LinkConstants.METHOD_GET_MANIFEST to setOf(LinkError.OK),
            LinkConstants.METHOD_GET_LINK_SNAPSHOT to setOf(LinkError.OK),
            LinkConstants.METHOD_AUTHORIZE_PREPARE to setOf(
                LinkError.OK, LinkError.INVALID_ARGUMENT, LinkError.BUSY,
                LinkError.RESOURCE_EXHAUSTED, LinkError.UNAVAILABLE,
            ),
            LinkConstants.METHOD_AUTHORIZE_COMMIT to setOf(
                LinkError.OK, LinkError.CONFIRMATION_REQUIRED, LinkError.INVALID_ARGUMENT,
                LinkError.NOT_FOUND, LinkError.STORAGE, LinkError.INTERNAL, LinkError.UNAVAILABLE,
            ),
            LinkConstants.METHOD_GET_AUTHORIZATION to setOf(
                LinkError.OK, LinkError.NOT_FOUND, LinkError.STORAGE, LinkError.INTERNAL,
                LinkError.UNAVAILABLE,
            ),
            LinkConstants.METHOD_GET_OPERATION to setOf(
                LinkError.OK, LinkError.NOT_FOUND, LinkError.UNAVAILABLE,
            ),
            LinkConstants.METHOD_CANCEL_OPERATION to setOf(
                LinkError.OK, LinkError.NOT_FOUND, LinkError.BUSY, LinkError.UNAVAILABLE,
            ),
        )

        /** Global routing errors may accompany any method with an empty body. */
        val GLOBAL_ROUTING_ERRORS = setOf(
            LinkError.MALFORMED_FRAME,
            LinkError.UNSUPPORTED_VERSION,
            LinkError.UNSUPPORTED_OPERATION,
            LinkError.UNSUPPORTED_CAPABILITY,
            LinkError.UNAUTHENTICATED,
            LinkError.PERMISSION_DENIED,
            LinkError.CONFLICT,
        )

        /** Device-wide escape hatch (operations.md): a handler or invariant
         * failure the device cannot map to a method-specific
         * `allowed_statuses` entry is returned as an empty-body INTERNAL,
         * independent of the method's allowed set. Accepted for every method;
         * call sites classify it as an unrecoverable remote failure. */
        val DEVICE_ESCAPE_HATCH_STATUSES = setOf(LinkError.INTERNAL)

        val REQUESTED_PERMISSIONS = listOf(
            LinkConstants.PERMISSION_CORE_READ,
            LinkConstants.PERMISSION_CORE_BIND,
            LinkConstants.PERMISSION_CORE_OPERATE,
            LinkConstants.PERMISSION_WIFI_READ,
            LinkConstants.PERMISSION_WIFI_SCAN,
            LinkConstants.PERMISSION_WIFI_WRITE,
        )
    }

}
