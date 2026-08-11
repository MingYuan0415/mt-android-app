package com.microtech.ui.devicelink

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.microtech.DeviceLinkApplication
import com.microtech.link.DeviceLinkRepository
import com.microtech.link.RepositoryState
import com.microtech.link.qr.LinkQr
import com.microtech.link.storage.BindingJournal
import com.microtech.link.storage.BindingJournalState
import com.microtech.link.storage.BindingJournalStore
import com.microtech.link.storage.DataStoreBindingJournalStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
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

private data class InitializationState(
    val complete: Boolean = false,
    val journal: BindingJournal? = null,
    val failed: Boolean = false,
)

class DeviceLinkViewModel(
    private val repository: DeviceLinkRepository,
    private val journalStore: BindingJournalStore,
) : ViewModel() {
    private val mutableRoute = MutableStateFlow(DeviceLinkRoute.HOME)
    private val initialization = MutableStateFlow(InitializationState())
    private var hostReady = false
    private var automaticRecoveryJournalVersion: Long? = null

    val state: Flow<DeviceLinkUiState> = combine(
        mutableRoute,
        repository.state,
        repository.journal,
        initialization,
        repository.operationBusy,
    ) { route, repositoryState, repositoryJournal, initial, operationBusy ->
        DeviceLinkUiState(
            route = route,
            journal = repositoryJournal ?: initial.journal,
            repositoryState = repositoryState,
            initializing = !initial.complete,
            initializationFailed = initial.failed,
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
            val journal = runCatching { journalStore.load() }
                .onFailure {
                    initialization.value = InitializationState(complete = true, failed = true)
                }
                .getOrNull()
            if (initialization.value.failed) return@launch
            initialization.value = InitializationState(complete = true, journal = journal)
            maybeStartAutomaticRecovery()
        }
    }

    fun onHostStateChanged(state: DeviceLinkHostState) {
        val ready = state.bluetoothPermissionGranted && state.bluetoothEnabled
        val wasReady = hostReady
        hostReady = ready
        if (!ready && (wasReady || repository.operationBusy.value ||
                repository.state.value is RepositoryState.Ready)
        ) {
            repository.disconnectForHostLoss()
        } else if (ready) {
            maybeStartAutomaticRecovery()
        }
    }

    fun showScanner() {
        val initial = initialization.value
        val journal = repository.journal.value ?: initial.journal
        if (!hostReady || !initial.complete || initial.failed || repository.operationBusy.value ||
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
        if (hostReady && mutableRoute.compareAndSet(DeviceLinkRoute.SCANNER, DeviceLinkRoute.HOME)) {
            repository.startBinding(qr)
        } else {
            qr.close()
        }
    }

    fun recover() {
        val journal = repository.journal.value ?: initialization.value.journal
        if (hostReady || journal?.state == BindingJournalState.PREPARED) repository.recover()
    }

    fun refresh() {
        if (hostReady) repository.refreshSnapshot()
    }

    fun cancelBinding() {
        if (initialization.value.journal?.state == BindingJournalState.PREPARED) {
            initialization.value = initialization.value.copy(journal = null)
        }
        repository.cancelBinding()
    }

    fun clearBinding(expectedUpdatedAtMillis: Long?) {
        initialization.value = InitializationState(complete = true)
        automaticRecoveryJournalVersion = null
        repository.clearLocalBinding(expectedUpdatedAtMillis)
    }

    private fun maybeStartAutomaticRecovery() {
        val initial = initialization.value
        val journal = repository.journal.value ?: initial.journal
        if (!hostReady || !initial.complete || initial.failed ||
            repository.operationBusy.value || repository.state.value != RepositoryState.Idle ||
            journal == null || journal.state == BindingJournalState.NONE ||
            automaticRecoveryJournalVersion == journal.updatedAtMillis
        ) {
            return
        }
        automaticRecoveryJournalVersion = journal.updatedAtMillis
        repository.recover()
    }

    class Factory(
        private val application: DeviceLinkApplication,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(DeviceLinkViewModel::class.java))
            return DeviceLinkViewModel(
                repository = application.deviceLinkRepository,
                journalStore = DataStoreBindingJournalStore(application),
            ) as T
        }
    }
}
