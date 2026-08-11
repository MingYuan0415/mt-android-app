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
    private var lastAutomaticRecovery: AutomaticRecoveryKey? = null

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
                if (key != null && key != lastAutomaticRecovery) {
                    lastAutomaticRecovery = key
                    repository.recover()
                }
            }
        }
    }

    fun onHostStateChanged(state: DeviceLinkHostState) {
        val ready = state.bluetoothPermissionGranted && state.bluetoothEnabled
        val previous = hostAvailability.value
        hostAvailability.value = HostAvailability(
            ready = ready,
            generation = if (ready && !previous.ready) previous.generation + 1L else previous.generation,
        )
        val wasReady = previous.ready
        if (!ready && (wasReady || repository.operationBusy.value ||
                repository.state.value is RepositoryState.Ready)
        ) {
            repository.disconnectForHostLoss()
        }
    }

    fun showScanner() {
        val initialization = repository.initialization.value
        val journal = repository.journal.value
        if (!hostAvailability.value.ready || initialization != RepositoryInitializationState.Ready ||
            repository.operationBusy.value ||
            (journal != null && journal.state != BindingJournalState.NONE) ||
            repository.state.value !is RepositoryState.Idle &&
            repository.state.value !is RepositoryState.Failed ||
            repository.state.value is RepositoryState.Failed &&
                (repository.state.value as RepositoryState.Failed).domain ==
                com.microtech.link.LinkErrorDomain.STORAGE
        ) {
            return
        }
        mutableRoute.value = DeviceLinkRoute.SCANNER
    }

    fun backToHome() {
        mutableRoute.value = DeviceLinkRoute.HOME
    }

    fun onQrDetected(qr: LinkQr) {
        if (hostAvailability.value.ready &&
            mutableRoute.compareAndSet(DeviceLinkRoute.SCANNER, DeviceLinkRoute.HOME)
        ) {
            repository.startBinding(qr)
        } else {
            qr.close()
        }
    }

    fun recover() {
        val journal = repository.journal.value
        if (hostAvailability.value.ready || journal?.state == BindingJournalState.PREPARED) {
            lastAutomaticRecovery = journal?.let {
                AutomaticRecoveryKey(it.updatedAtMillis, hostAvailability.value.generation)
            }
            repository.recover()
        }
    }

    fun refresh() {
        if (hostAvailability.value.ready) repository.refreshSnapshot()
    }

    fun cancelBinding() {
        repository.cancelBinding()
    }

    fun clearBinding(expectedUpdatedAtMillis: Long?) {
        lastAutomaticRecovery = null
        repository.clearLocalBinding(expectedUpdatedAtMillis)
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
