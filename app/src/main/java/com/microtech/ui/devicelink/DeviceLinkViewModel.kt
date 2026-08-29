package com.microtech.ui.devicelink

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.microtech.DeviceLinkApplication
import com.microtech.link.v1.Operation
import com.microtech.link.v1.OperationCompleteResult
import com.microtech.link.v1.OperationPhase
import com.microtech.link.v1.ScanCompleteResult
import com.microtech.link.v1.V1DeviceLinkClient
import com.microtech.link.v1.V1Info
import com.microtech.link.v1.V1OperationRecord
import com.microtech.link.v1.V1PairingPhase
import com.microtech.link.v1.V1PairingState
import com.microtech.link.v1.V1PairingStateMachine
import com.microtech.link.v1.V1RemoteException
import com.microtech.link.v1.V1TransportEvent
import com.microtech.link.v1.V1WifiStatus
import com.microtech.link.v1.WifiSecurity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class DeviceLinkHostState(
    val bluetoothPermissionGranted: Boolean = true,
    val bluetoothEnabled: Boolean = true,
    val shouldOpenPermissionSettings: Boolean = false,
)

data class DeviceLinkUiState(
    val hostReady: Boolean = false,
    val connected: Boolean = false,
    val busy: Boolean = false,
    val info: V1Info? = null,
    val wifi: V1WifiStatus? = null,
    val operation: V1OperationRecord? = null,
    val pendingOperationId: Long? = null,
    val bondReplacementInProgress: Boolean = false,
    val lastScan: ScanCompleteResult? = null,
    val lastOperation: OperationCompleteResult? = null,
    val pairing: V1PairingState = V1PairingState(),
    val error: String? = null,
    val lastCommand: String? = null,
)

class DeviceLinkViewModel(
    private val client: V1DeviceLinkClient,
) : ViewModel() {
    private val mutableState = MutableStateFlow(DeviceLinkUiState())
    val state: StateFlow<DeviceLinkUiState> = mutableState.asStateFlow()
    private val pairing = V1PairingStateMachine()
    private var foreground = false
    private var commandGeneration = 0L
    private var connectionJob: Job? = null
    private var sessionSynced = false
    private val connectionMutex = Mutex()

    init {
        viewModelScope.launch {
            client.events.collect { event ->
                when (event) {
                    V1TransportEvent.Connected -> {
                        update { copy(connected = true, pairing = this@DeviceLinkViewModel.pairing.state.value) }
                    }
                    V1TransportEvent.Disconnected -> {
                        pairing.reset()
                        sessionSynced = false
                        client.markDisconnected()
                        update {
                            copy(
                                connected = false,
                                pairing = this@DeviceLinkViewModel.pairing.state.value,
                                info = null,
                                wifi = null,
                                operation = null,
                                pendingOperationId = null,
                                lastScan = null,
                                lastOperation = null,
                            )
                        }
                    }
                    V1TransportEvent.Authenticated -> {
                        pairing.authenticated()
                        update { copy(pairing = this@DeviceLinkViewModel.pairing.state.value) }
                    }
                    is V1TransportEvent.PairingRequired -> {
                        if (event.passkey != null) {
                            pairing.passkeyShown(event.passkey)
                        } else if (pairing.state.value.phase != V1PairingPhase.VERIFYING_PASSKEY) {
                            pairing.systemPairingStarted()
                        }
                        update { copy(pairing = this@DeviceLinkViewModel.pairing.state.value) }
                    }
                    is V1TransportEvent.PairingFailed -> {
                        pairing.failed(event.message)
                        update { copy(pairing = this@DeviceLinkViewModel.pairing.state.value) }
                    }
                    is V1TransportEvent.ProtocolError -> {
                        sessionSynced = false
                        update {
                            copy(
                                connected = false,
                                info = null,
                                wifi = null,
                                operation = null,
                                pendingOperationId = null,
                                error = "Protocol error: ${event.message}",
                            )
                        }
                        viewModelScope.launch {
                            connectionMutex.withLock { client.disconnect() }
                            if (foreground && mutableState.value.hostReady) ensureConnected()
                        }
                    }
                    is V1TransportEvent.PacketReceived -> {
                        val packet = event.packet
                        if (packet.event) {
                            val result = runCatching {
                                when (packet.requestId) {
                                    com.microtech.link.v1.V1Contract.WIFI_STATUS ->
                                        com.microtech.link.v1.V1Codec.decodeWifiStatus(packet)
                                    com.microtech.link.v1.V1Contract.SCAN_COMPLETE ->
                                        com.microtech.link.v1.V1Codec.decodeScanComplete(packet)
                                    com.microtech.link.v1.V1Contract.OPERATION_COMPLETE ->
                                        com.microtech.link.v1.V1Codec.decodeOperationComplete(packet)
                                    else -> null
                                }
                            }.getOrElse { error ->
                                sessionSynced = false
                                update {
                                    copy(
                                        error = "Protocol error: event ${packet.requestId}: " +
                                            (error.message ?: "invalid event"),
                                    )
                                }
                                viewModelScope.launch {
                                    connectionMutex.withLock { client.disconnect() }
                                    if (foreground && mutableState.value.hostReady) ensureConnected()
                                }
                                null
                            }
                            when (result) {
                                is V1WifiStatus -> update { copy(wifi = result) }
                                is ScanCompleteResult -> {
                                    update {
                                        copy(
                                            lastScan = result,
                                            pendingOperationId = pendingOperationId?.takeUnless {
                                                it == result.operationId
                                            },
                                        )
                                    }
                                    ackTerminal(result.operationId)
                                }
                                is OperationCompleteResult -> {
                                    update {
                                        copy(
                                            lastOperation = result,
                                            pendingOperationId = pendingOperationId?.takeUnless {
                                                it == result.operationId
                                            },
                                        )
                                    }
                                    ackTerminal(result.operationId)
                                }
                                null -> Unit
                            }
                        }
                    }
                }
            }
        }
    }

    fun onHostStateChanged(host: DeviceLinkHostState) {
        val ready = host.bluetoothPermissionGranted && host.bluetoothEnabled
        val wasReady = mutableState.value.hostReady
        val wasConnected = mutableState.value.connected
        update { copy(hostReady = ready) }
        if (!ready) {
            foreground = false
            connectionJob?.cancel()
            viewModelScope.launch { connectionMutex.withLock { client.disconnect() } }
        } else if (foreground && !mutableState.value.bondReplacementInProgress &&
            (!wasReady || !wasConnected)
        ) {
            ensureConnected()
        }
    }

    fun onAppForegrounded(host: DeviceLinkHostState) {
        foreground = true
        onHostStateChanged(host)
    }

    fun onAppBackgrounded() {
        foreground = false
        connectionJob?.cancel()
        viewModelScope.launch { connectionMutex.withLock { client.disconnect() } }
    }

    fun connect() = ensureConnected()

    fun beginBondReplacement() {
        update { copy(bondReplacementInProgress = true, error = null) }
        foreground = false
        connectionJob?.cancel()
        viewModelScope.launch { connectionMutex.withLock { client.disconnect() } }
    }

    fun refresh() {
        runCommand("GET_STATUS") { client.getStatus() }
    }

    fun startScan() {
        runCommand("SCAN") { client.scan() }
    }

    fun connectWifi() {
        runCommand("CONNECT") { client.connectWifi() }
    }

    fun disconnectWifi() {
        runCommand("DISCONNECT") { client.disconnectWifi() }
    }

    fun forget() {
        runCommand("FORGET") { client.forget() }
    }

    fun setCredentials(ssid: String, password: String, security: WifiSecurity) {
        val ssidBytes = ssid.encodeToByteArray()
        val passwordBytes = if (security == WifiSecurity.OPEN) {
            ByteArray(0)
        } else {
            password.encodeToByteArray()
        }
        runCommand(
            name = "SET_CREDENTIALS",
            cleanup = {
                ssidBytes.fill(0)
                passwordBytes.fill(0)
            },
        ) {
            client.setCredentials(ssidBytes, passwordBytes, security)
        }
    }

    fun getOperation() {
        runCommand("GET_OPERATION") { client.getOperation() }
    }

    fun ackOperation(operationId: Long) {
        runCommand("ACK_OPERATION", operationId = operationId) { client.ackOperation(operationId) }
    }

    fun confirmPairing() = client.confirmPairing(true)

    fun rejectPairing() {
        client.confirmPairing(false)
        pairing.failed("Pairing rejected")
        update { copy(pairing = this@DeviceLinkViewModel.pairing.state.value) }
    }

    fun clearError() = update { copy(error = null) }

    override fun onCleared() {
        client.close()
        super.onCleared()
    }

    private fun ensureConnected() {
        if (!mutableState.value.hostReady || connectionJob?.isActive == true) return
        val generation = ++commandGeneration
        connectionJob = viewModelScope.launch {
            try {
                connectionMutex.withLock {
                update { copy(busy = true, error = null) }
                update { copy(bondReplacementInProgress = false) }
                val alreadySynced = sessionSynced
                ensureTransportReady()
                if (alreadySynced) {
                    val wifi = client.getStatus()
                    update { copy(wifi = wifi) }
                }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                update { copy(error = error.message ?: "Device Link connection failed") }
            } finally {
                if (generation == commandGeneration) update { copy(busy = false) }
                connectionJob = null
            }
        }
    }

    private fun runCommand(
        name: String,
        cleanup: () -> Unit = {},
        operationId: Long? = null,
        block: suspend () -> Any?,
    ) {
        if (!mutableState.value.hostReady) {
            cleanup()
            return
        }
        val generation = ++commandGeneration
        viewModelScope.launch {
            try {
                connectionMutex.withLock {
                update { copy(busy = true, error = null, lastCommand = name) }
                ensureTransportReady()
                val result = block()
                when (result) {
                    is V1WifiStatus -> update { copy(wifi = result) }
                    is V1OperationRecord -> update { copy(operation = result) }
                    null -> if (name == "GET_OPERATION") update { copy(operation = null) }
                    is Long -> update { copy(pendingOperationId = result) }
                    is Boolean -> if (result ||
                        (name == "ACK_OPERATION" && mutableState.value.operation?.operationId == operationId)
                    ) {
                        update { copy(operation = null) }
                    }
                    else -> Unit
                }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: V1RemoteException) {
                update { copy(error = "$name: ${error.status}") }
            } catch (error: Throwable) {
                update { copy(error = "$name: ${error.message ?: "failed"}") }
            } finally {
                cleanup()
                if (generation == commandGeneration) update { copy(busy = false) }
            }
        }
    }

    private suspend fun ensureTransportReady() {
        client.connect()
        if (sessionSynced) return
        val snapshot = client.syncAfterConnect()
        val recoveredScan = snapshot.operation?.takeIf {
            it.operation == Operation.SCAN && it.phase != OperationPhase.ACTIVE
        }?.let { record ->
            ScanCompleteResult(record.operationId, record.failure, record.networks)
        }
        val recoveredOperation = snapshot.operation?.takeIf {
            it.operation != Operation.SCAN && it.phase != OperationPhase.ACTIVE
        }?.let { record ->
            OperationCompleteResult(record.operationId, record.operation, record.failure)
        }
        update {
            copy(
                info = snapshot.info,
                operation = snapshot.operation,
                wifi = snapshot.wifi,
                lastScan = recoveredScan ?: lastScan,
                lastOperation = recoveredOperation ?: lastOperation,
            )
        }
        if (snapshot.operation != null && snapshot.operation.phase != OperationPhase.ACTIVE) {
            try {
                if (client.ackTerminalIfNeeded(snapshot.operation)) {
                    update {
                        copy(operation = operation?.takeUnless { it.operationId == snapshot.operation.operationId })
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
            }
        }
        sessionSynced = true
    }

    private fun ackTerminal(operationId: Long) {
        viewModelScope.launch {
            try {
                val acknowledged = connectionMutex.withLock { client.ackOperation(operationId) }
                if (acknowledged) {
                    update {
                        copy(operation = operation?.takeUnless { it.operationId == operationId })
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
            }
        }
    }

    private fun update(transform: DeviceLinkUiState.() -> DeviceLinkUiState) {
        mutableState.value = mutableState.value.transform()
    }

    class Factory(private val application: DeviceLinkApplication) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(DeviceLinkViewModel::class.java))
            return DeviceLinkViewModel(application.deviceLinkClient) as T
        }
    }
}
