package com.microtech.ui.devicelink

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.microtech.DeviceLinkApplication
import com.microtech.link.DeviceLinkRepository
import com.microtech.link.LinkErrorDomain
import com.microtech.link.RepositoryInitializationState
import com.microtech.link.RepositoryState
import com.microtech.link.qr.LinkQr
import com.microtech.link.storage.BindingJournal
import com.microtech.link.storage.BindingJournalState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

enum class DeviceLinkRoute {
    HOME,
    SCANNER,
}

data class DeviceLinkUiState(
    val route: DeviceLinkRoute = DeviceLinkRoute.HOME,
    val journal: BindingJournal? = null,
    val repositoryState: RepositoryState = RepositoryState.Idle,
    val initializing: Boolean = false,
    val initializationFailed: Boolean = false,
    val operationBusy: Boolean = false,
)

private data class HostAvailability(val ready: Boolean = false, val generation: Long = 0L)

private data class AutomaticRecoveryKey(val journalUpdatedAtMillis: Long, val hostGeneration: Long)

class DeviceLinkViewModel(
    private val repository: DeviceLinkRepository,
) : ViewModel() {
    private val mutableRoute = MutableStateFlow(DeviceLinkRoute.HOME)
    private val hostAvailability = MutableStateFlow(HostAvailability())
    private var appInForeground = false
    private var latestHostState = DeviceLinkHostState(
        bluetoothPermissionGranted = false,
        bluetoothEnabled = false,
    )
    private var lastAutomaticRecovery: AutomaticRecoveryKey? = null
    private var cancellationRequested = false

    val state: Flow<DeviceLinkUiState> = combine(
        mutableRoute,
        repository.state,
        repository.journal,
        repository.initialization,
        repository.operationBusy,
    ) { route, repositoryState, repositoryJournal, initialization, operationBusy ->
        DeviceLinkUiState(
            route = route,
            journal = repositoryJournal,
            repositoryState = repositoryState,
            initializing = initialization == RepositoryInitializationState.Loading,
            initializationFailed = initialization == RepositoryInitializationState.Failed,
            operationBusy = operationBusy,
        )
    }

    val hasActiveBinding: Flow<Boolean> = combine(repository.state, repository.journal) {
            state, journal ->
        state is RepositoryState.Ready ||
            (journal != null && journal.state != BindingJournalState.NONE)
    }

    init {
        viewModelScope.launch {
            combine(
                hostAvailability,
                repository.initialization,
                repository.journal,
                repository.state,
                repository.operationBusy,
                ::automaticRecoveryKey,
            ).distinctUntilChanged().collect { key ->
                if (key != null && key == currentAutomaticRecoveryKey() &&
                    key != lastAutomaticRecovery
                ) {
                    lastAutomaticRecovery = key
                    repository.recover()
                }
            }
        }
        viewModelScope.launch {
            repository.state.collect { state ->
                if (!state.isCancellableOperation()) cancellationRequested = false
            }
        }
    }

    fun onHostStateChanged(state: DeviceLinkHostState) {
        latestHostState = state
        updateHostAvailability()
    }

    fun onAppForegrounded(state: DeviceLinkHostState) {
        latestHostState = state
        appInForeground = true
        updateHostAvailability()
    }

    fun onAppBackgrounded() {
        appInForeground = false
        updateHostAvailability()
    }

    private fun updateHostAvailability() {
        val ready = appInForeground && latestHostState.bluetoothPermissionGranted &&
            latestHostState.bluetoothEnabled
        val previous = hostAvailability.value
        hostAvailability.value = HostAvailability(
            ready = ready,
            generation = if (ready && !previous.ready) previous.generation + 1L else previous.generation,
        )
        if (!ready) mutableRoute.value = DeviceLinkRoute.HOME
        val repositoryState = repository.state.value
        val pendingBleOperation = repository.initialization.value ==
            RepositoryInitializationState.Ready && repository.operationBusy.value &&
            repositoryState !is RepositoryState.Ready
        val operationMayOwnBle = repositoryState.isCancellableOperation() || pendingBleOperation
        if (!ready && previous.ready && operationMayOwnBle) {
            repository.disconnectForHostLoss()
        }
    }

    fun showScanner() {
        val host = hostAvailability.value
        val initialization = repository.initialization.value
        val journal = repository.journal.value
        val operationBusy = repository.operationBusy.value
        val repositoryState = repository.state.value
        if (!canShowScanner(host, initialization, journal, operationBusy, repositoryState)) return
        mutableRoute.value = DeviceLinkRoute.SCANNER
    }

    fun backToHome() {
        mutableRoute.value = DeviceLinkRoute.HOME
    }

    fun onQrDetected(qr: LinkQr) {
        val wasScanning = mutableRoute.compareAndSet(DeviceLinkRoute.SCANNER, DeviceLinkRoute.HOME)
        val canBind = wasScanning && canShowScanner(
            host = hostAvailability.value,
            initialization = repository.initialization.value,
            journal = repository.journal.value,
            operationBusy = repository.operationBusy.value,
            repositoryState = repository.state.value,
        )
        if (canBind) {
            cancellationRequested = false
            repository.startBinding(qr)
        } else {
            qr.close()
        }
    }

    /** Starts a QR-less public-discovery bootstrap on the first advertised
     * public device. */
    fun onBindFirstPublicDevice() {
        val canBind = canShowScanner(
            host = hostAvailability.value,
            initialization = repository.initialization.value,
            journal = repository.journal.value,
            operationBusy = repository.operationBusy.value,
            repositoryState = repository.state.value,
        )
        if (canBind) {
            cancellationRequested = false
            repository.bindFirstPublicDevice()
        }
    }

    fun recover() {
        val journal = repository.journal.value
        if (repository.initialization.value == RepositoryInitializationState.Ready &&
            !repository.operationBusy.value &&
            (hostAvailability.value.ready || journal?.state == BindingJournalState.PREPARED)
        ) {
            lastAutomaticRecovery = journal?.let {
                AutomaticRecoveryKey(it.updatedAtMillis, hostAvailability.value.generation)
            }
            repository.recover()
        }
    }

    fun refresh() {
        if (hostAvailability.value.ready &&
            repository.initialization.value == RepositoryInitializationState.Ready &&
            !repository.operationBusy.value
        ) {
            repository.refreshSnapshot()
        }
    }

    fun cancelBinding() {
        val repositoryState = repository.state.value
        if (cancellationRequested || !repositoryState.isCancellableOperation()) return
        cancellationRequested = true
        repository.cancelBinding()
    }

    fun clearBinding(expectedUpdatedAtMillis: Long?) {
        if (repository.operationBusy.value) return
        lastAutomaticRecovery = null
        val forceClearCorruptStorage = repository.initialization.value ==
            RepositoryInitializationState.Failed ||
            (repository.state.value as? RepositoryState.Failed)?.domain == LinkErrorDomain.STORAGE
        repository.clearLocalBinding(
            expectedUpdatedAtMillis = expectedUpdatedAtMillis.takeUnless {
                forceClearCorruptStorage
            },
        )
    }

    fun retryInitialization() {
        if (!repository.operationBusy.value &&
            repository.initialization.value == RepositoryInitializationState.Failed
        ) {
            repository.initialize()
        }
    }

    private fun canShowScanner(
        host: HostAvailability,
        initialization: RepositoryInitializationState,
        journal: BindingJournal?,
        operationBusy: Boolean,
        repositoryState: RepositoryState,
    ): Boolean {
        if (!host.ready || initialization != RepositoryInitializationState.Ready || operationBusy ||
            journal?.state?.let { it != BindingJournalState.NONE } == true
        ) {
            return false
        }
        return when (repositoryState) {
            RepositoryState.Idle -> true
            is RepositoryState.Failed -> repositoryState.domain != LinkErrorDomain.STORAGE
            else -> false
        }
    }

    private fun RepositoryState.isCancellableOperation(): Boolean = when (this) {
        is RepositoryState.Connecting,
        RepositoryState.Authenticating,
        is RepositoryState.AwaitingConfirmation,
        RepositoryState.Committing,
        RepositoryState.Restoring,
        -> true
        else -> false
    }

    private fun automaticRecoveryKey(
        host: HostAvailability,
        initialization: RepositoryInitializationState,
        journal: BindingJournal?,
        state: RepositoryState,
        operationBusy: Boolean,
    ): AutomaticRecoveryKey? {
        val recoverableState = state == RepositoryState.Idle ||
            state is RepositoryState.Failed && state.domain in setOf(
                LinkErrorDomain.TRANSPORT,
                LinkErrorDomain.RECOVERY_PENDING,
            )
        if (!host.ready || initialization != RepositoryInitializationState.Ready || operationBusy ||
            !recoverableState || journal == null || journal.state !in setOf(
                BindingJournalState.PREPARED,
                BindingJournalState.COMMIT_UNKNOWN,
                BindingJournalState.COMMITTED,
            )
        ) {
            return null
        }
        return AutomaticRecoveryKey(journal.updatedAtMillis, host.generation)
    }

    private fun currentAutomaticRecoveryKey(): AutomaticRecoveryKey? = automaticRecoveryKey(
        host = hostAvailability.value,
        initialization = repository.initialization.value,
        journal = repository.journal.value,
        state = repository.state.value,
        operationBusy = repository.operationBusy.value,
    )

    class Factory(
        private val application: DeviceLinkApplication,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(DeviceLinkViewModel::class.java))
            return DeviceLinkViewModel(
                repository = application.deviceLinkRepository,
            ) as T
        }
    }
}
