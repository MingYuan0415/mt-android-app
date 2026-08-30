package com.microtech.ui.devicelink

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.microtech.DeviceLinkApplication
import com.microtech.PreferredDeviceStore
import com.microtech.link.v1.Operation
import com.microtech.link.v1.OperationCompleteResult
import com.microtech.link.v1.OperationPhase
import com.microtech.link.v1.ScanCompleteResult
import com.microtech.link.v1.V1ConnectionIdentity
import com.microtech.link.v1.V1Contract
import com.microtech.link.v1.V1DeviceCandidate
import com.microtech.link.v1.V1DeviceLinkClient
import com.microtech.link.v1.V1DisconnectReason
import com.microtech.link.v1.V1BleException
import com.microtech.link.v1.V1Info
import com.microtech.link.v1.V1OperationRecord
import com.microtech.link.v1.V1PairingPhase
import com.microtech.link.v1.V1PairingState
import com.microtech.link.v1.V1PairingStateMachine
import com.microtech.link.v1.V1RemoteException
import com.microtech.link.v1.V1SyncResult
import com.microtech.link.v1.V1TransportEvent
import com.microtech.link.v1.V1WifiStatus
import com.microtech.link.v1.WifiSecurity
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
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
    val devices: List<V1DeviceCandidate> = emptyList(),
    val selectedDeviceAddress: String? = null,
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

private data class DeviceProcessState(
    val operation: V1OperationRecord? = null,
    val pendingOperationId: Long? = null,
    val lastScan: ScanCompleteResult? = null,
    val lastOperation: OperationCompleteResult? = null,
    val lastScanGeneration: Long = -1L,
    val lastOperationGeneration: Long = -1L,
)

private data class TerminalKey(
    val connection: V1ConnectionIdentity,
    val operationId: Long,
)

private data class CommandOutcome(
    val connection: V1ConnectionIdentity,
    val token: Long,
    val value: Any?,
)

class DeviceLinkViewModel(
    private val client: V1DeviceLinkClient,
    private val preferredDeviceStore: PreferredDeviceStore = InMemoryPreferredDeviceStore(),
) : ViewModel() {
    private val mutableState = MutableStateFlow(DeviceLinkUiState())
    val state: StateFlow<DeviceLinkUiState> = mutableState.asStateFlow()
    private val stateLock = Any()
    private val pairing = V1PairingStateMachine()
    private val connectionMutex = Mutex()
    private val sessionWorkMutex = Mutex()
    private val sessionJobs = LinkedHashSet<Job>()
    private val deviceStates = mutableMapOf<String, DeviceProcessState>()
    private val reconcilingOperations = mutableSetOf<TerminalKey>()
    private val reconciliationWaiters = mutableMapOf<TerminalKey, CompletableDeferred<Unit>>()
    private val terminalObservations = mutableMapOf<TerminalKey, Long>()
    private val retiredConnections = LinkedHashSet<V1ConnectionIdentity>()
    private val latestGenerationByAddress = mutableMapOf<String, Long>()
    private var connectionJob: Job? = null
    private var reconnectJob: Job? = null
    private var teardownJob: Job? = null
    private var activeConnection: V1ConnectionIdentity? = null
    private var foreground = false
    private var backgroundDisconnectPending = false
    private var sessionSynced = false
    private var activeWork = 0
    private var nextCommandToken = 0L
    private var activeCommandToken: Long? = null

    init {
        viewModelScope.launch {
            try {
                client.events.collect { event ->
                    try {
                        handleTransportEvent(event)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Throwable) {
                        handleTransportEventFailure(event, error)
                    }
                }
                if (currentCoroutineContext().isActive) {
                    handleTransportStreamFailure("Device Link transport event stream ended unexpectedly")
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                handleTransportStreamFailure(
                    "Device Link transport event stream failed: ${error.message ?: "unknown error"}",
                )
            }
        }
    }

    fun onHostStateChanged(host: DeviceLinkHostState) {
        val ready = host.bluetoothPermissionGranted && host.bluetoothEnabled
        val wasReady = mutableState.value.hostReady
        update { copy(hostReady = ready) }
        if (!ready) {
            backgroundDisconnectPending = false
            stopForegroundSession()
        } else if (foreground && !mutableState.value.bondReplacementInProgress && !wasReady) {
            ensureConnected()
        }
    }

    fun onAppForegrounded(host: DeviceLinkHostState) {
        foreground = true
        backgroundDisconnectPending = false
        val ready = host.bluetoothPermissionGranted && host.bluetoothEnabled
        update { copy(hostReady = ready) }
        if (ready && !mutableState.value.bondReplacementInProgress) ensureConnected()
    }

    fun onAppBackgrounded() {
        foreground = false
        if (client.pairingInProgress ||
            pairing.state.value.phase == V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION
        ) {
            backgroundDisconnectPending = true
            reconnectJob?.cancel()
            reconnectJob = null
        } else {
            backgroundDisconnectPending = false
            stopForegroundSession()
        }
    }

    fun connect() {
        update { copy(bondReplacementInProgress = false) }
        ensureConnected(forceDiscovery = true)
    }

    fun selectDevice(address: String) {
        val candidate = mutableState.value.devices.firstOrNull {
            it.address.equals(address, ignoreCase = true)
        } ?: return
        val current = mutableState.value.selectedDeviceAddress
        if (current != null && !current.equals(candidate.address, ignoreCase = true)) {
            persistVisibleDeviceState(current)
            stopForegroundSession()
        }
        showDevice(candidate.address)
        update { copy(error = null) }
        connectAddress(candidate.address)
    }

    fun beginBondReplacement() {
        backgroundDisconnectPending = false
        pairing.reset()
        preferredDeviceStore.address = null
        mutableState.value.selectedDeviceAddress?.let(::persistVisibleDeviceState)
        update {
            copy(
                bondReplacementInProgress = true,
                selectedDeviceAddress = null,
                devices = emptyList(),
                connected = false,
                info = null,
                wifi = null,
                operation = null,
                pendingOperationId = null,
                lastScan = null,
                lastOperation = null,
                pairing = this@DeviceLinkViewModel.pairing.state.value,
                error = null,
            )
        }
        stopForegroundSession()
    }

    fun refresh() = runCommand("GET_STATUS") { client.getStatus() }
    fun startScan() = runCommand("SCAN") { client.scan() }
    fun connectWifi() = runCommand("CONNECT") { client.connectWifi() }
    fun disconnectWifi() = runCommand("DISCONNECT") { client.disconnectWifi() }
    fun forget() = runCommand("FORGET") { client.forget() }
    fun getOperation() = runCommand("GET_OPERATION") { client.getOperation() }

    fun ackOperation(operationId: Long) {
        runCommand("ACK_OPERATION", operationId = operationId) { client.ackOperation(operationId) }
    }

    fun setCredentials(ssid: String, password: String, security: WifiSecurity) {
        val ssidBytes = ssid.encodeToByteArray()
        val passwordBytes = if (security == WifiSecurity.OPEN) ByteArray(0) else password.encodeToByteArray()
        runCommand(
            name = "SET_CREDENTIALS",
            cleanup = {
                ssidBytes.fill(0)
                passwordBytes.fill(0)
            },
        ) { client.setCredentials(ssidBytes, passwordBytes, security) }
    }

    fun clearError() = update { copy(error = null) }

    override fun onCleared() {
        cancelSessionJobs()
        client.close()
        super.onCleared()
    }

    private fun handleTransportEvent(event: V1TransportEvent) {
        when (event) {
            is V1TransportEvent.Connected -> {
                if (!acceptGeneration(event.connection)) return
                if (!isRetired(event.connection) &&
                    isSelectedAddress(event.connection.address) &&
                    (activeConnection == null || activeConnection?.generation == event.connection.generation)
                ) {
                    activeConnection = event.connection
                    update { copy(connected = true) }
                }
            }
            is V1TransportEvent.Disconnected -> handleDisconnected(event)
            is V1TransportEvent.Authenticated -> {
                if (isCurrentOrSelected(event.connection)) {
                    pairing.authenticated()
                    update { copy(pairing = this@DeviceLinkViewModel.pairing.state.value) }
                    if (backgroundDisconnectPending && !foreground && activeConnection == event.connection) {
                        backgroundDisconnectPending = false
                        stopForegroundSession()
                    }
                }
            }
            is V1TransportEvent.PairingRequired -> {
                if (isCurrentOrSelected(event.connection)) {
                    if (pairing.state.value.phase != V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION) {
                        pairing.systemPairingStarted()
                    }
                    update { copy(pairing = this@DeviceLinkViewModel.pairing.state.value) }
                }
            }
            is V1TransportEvent.PairingFailed -> {
                if (isCurrentOrSelected(event.connection)) {
                    pairing.failed(event.reason, event.message)
                    update {
                        copy(
                            pairing = this@DeviceLinkViewModel.pairing.state.value,
                            error = event.message,
                        )
                    }
                    if (backgroundDisconnectPending && !foreground) {
                        backgroundDisconnectPending = false
                        stopForegroundSession()
                    }
                }
            }
            is V1TransportEvent.ProtocolError -> {
                if (isCurrentOrSelected(event.connection)) {
                    invalidateAndReconnect(event.connection, "Protocol error: ${event.message}")
                }
            }
            is V1TransportEvent.PacketReceived -> handlePacketEvent(event)
        }
    }

    private fun handleDisconnected(event: V1TransportEvent.Disconnected) {
        client.markDisconnected(event.connection)
        if (!acceptGeneration(event.connection)) return
        if (isRetired(event.connection)) return
        val relevant = activeConnection == event.connection ||
            (activeConnection == null && isSelectedAddress(event.connection.address) &&
                (connectionJob?.isActive == true || reconnectJob?.isActive == true))
        if (!relevant) return
        val address = event.connection.address
        val pairingHadFailed = pairing.state.value.phase == V1PairingPhase.FAILED
        backgroundDisconnectPending = false
        retireConnection(event.connection)
        activeConnection = null
        sessionSynced = false
        updateDeviceState(address) { copy(operation = null) }
        if (pairing.state.value.phase != V1PairingPhase.FAILED) pairing.reset()
        update {
            copy(
                connected = false,
                pairing = this@DeviceLinkViewModel.pairing.state.value,
                info = null,
                wifi = null,
                operation = null,
            )
        }
        if (!pairingHadFailed && event.reason in AUTO_RECONNECT_REASONS &&
            foreground && mutableState.value.hostReady
        ) {
            update { copy(error = "BLE connection lost (${event.reason})") }
            scheduleAutomaticReconnect(address, event.reason.name)
        }
    }

    private fun handlePacketEvent(event: V1TransportEvent.PacketReceived) {
        val packet = event.packet
        if (!packet.event) return
        val decoded = try {
            when (packet.requestId) {
                V1Contract.WIFI_STATUS -> com.microtech.link.v1.V1Codec.decodeWifiStatus(packet)
                V1Contract.SCAN_COMPLETE -> com.microtech.link.v1.V1Codec.decodeScanComplete(packet)
                V1Contract.OPERATION_COMPLETE -> com.microtech.link.v1.V1Codec.decodeOperationComplete(packet)
                else -> throw IllegalArgumentException("unknown event type ${packet.requestId}")
            }
        } catch (error: Throwable) {
            if (activeConnection == event.connection) {
                invalidateAndReconnect(
                    event.connection,
                    "Protocol error: event ${packet.requestId}: ${error.message ?: "invalid event"}",
                )
            }
            return
        }
        when (decoded) {
            is V1WifiStatus -> if (activeConnection == event.connection) {
                update { copy(wifi = decoded) }
            }
            is ScanCompleteResult -> {
                observeTerminal(event.connection, decoded.operationId)
                saveTerminal(event.connection, scan = decoded)
                if (activeConnection == event.connection) reconcileTerminal(event.connection, decoded.operationId)
            }
            is OperationCompleteResult -> {
                observeTerminal(event.connection, decoded.operationId)
                saveTerminal(event.connection, operationResult = decoded)
                if (activeConnection == event.connection) reconcileTerminal(event.connection, decoded.operationId)
            }
        }
    }

    private fun invalidateConnection(message: String) {
        sessionSynced = false
        activeConnection = null
        update {
            copy(
                connected = false,
                info = null,
                wifi = null,
                operation = null,
                error = message,
            )
        }
    }

    private fun invalidateAndReconnect(connection: V1ConnectionIdentity, message: String) {
        retireConnection(connection)
        invalidateConnection(message)
        val previousTeardown = teardownJob
        teardownJob = viewModelScope.launch {
            previousTeardown?.join()
            try {
                connectionMutex.withLock { client.disconnect() }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                update {
                    copy(error = "Device Link disconnect cleanup failed: ${error.message ?: "failed"}")
                }
            }
        }
        scheduleAutomaticReconnect(connection.address, message)
    }

    private fun ensureConnected(forceDiscovery: Boolean = false) {
        if (!foreground || !mutableState.value.hostReady || connectionJob?.isActive == true) return
        connectionJob = launchSession {
            beginWork()
            try {
                sessionWorkMutex.withLock {
                    teardownJob?.join()
                    val address = if (!forceDiscovery && sessionSynced) {
                        mutableState.value.selectedDeviceAddress
                    } else {
                        discoverTarget()
                    }
                    if (address != null) connectAndSynchronize(address)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                update { copy(error = error.message ?: "Device Link connection failed") }
            } finally {
                endWork()
                connectionJob = null
            }
        }
    }

    private suspend fun discoverTarget(): String? {
        val candidates = connectionMutex.withLock { client.discoverDevices() }
        update { copy(devices = candidates, error = null) }
        if (candidates.isEmpty()) {
            update { copy(selectedDeviceAddress = null, error = "No Device Link v1 device found") }
            return null
        }
        val preferred = preferredDeviceStore.address?.let { address ->
            candidates.firstOrNull { it.address.equals(address, ignoreCase = true) }
        }
        val target = preferred ?: candidates.singleOrNull()
        if (target == null) {
            update { copy(selectedDeviceAddress = null, error = "Select a Device Link v1 device") }
            return null
        }
        showDevice(target.address)
        return target.address
    }

    private fun connectAddress(address: String) {
        if (!foreground || !mutableState.value.hostReady || connectionJob?.isActive == true) return
        connectionJob = launchSession {
            beginWork()
            try {
                sessionWorkMutex.withLock {
                    teardownJob?.join()
                    connectAndSynchronize(address)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                update { copy(error = error.message ?: "Device Link connection failed") }
            } finally {
                endWork()
                connectionJob = null
            }
        }
    }

    private suspend fun connectAndSynchronize(address: String) = connectionMutex.withLock {
        connectAndSynchronizeWithoutLock(address)
    }

    private suspend fun connectAndSynchronizeWithoutLock(address: String) {
        showDevice(address)
        update { copy(error = null) }
        val identity = client.connect(address)
        rememberGeneration(identity)
        if (isRetired(identity)) {
            client.disconnect()
            throw V1BleException("BLE connection ended before setup completed")
        }
        activeConnection = identity
        try {
            if (backgroundDisconnectPending && !foreground) {
                pairing.authenticated()
                retireConnection(identity)
                sessionSynced = false
                activeConnection = null
                client.disconnect()
                update {
                    copy(
                        connected = false,
                        pairing = this@DeviceLinkViewModel.pairing.state.value,
                        info = null,
                        wifi = null,
                        operation = null,
                    )
                }
                backgroundDisconnectPending = false
                return
            }
            when (val result = client.syncAfterConnect()) {
                is V1SyncResult.MtuTooSmall -> {
                    retireConnection(identity)
                    sessionSynced = false
                    update {
                        copy(
                            connected = false,
                            info = result.info,
                            wifi = null,
                            operation = null,
                            error = "Device negotiated ATT MTU ${result.negotiatedMtu}; v1 requires 498",
                        )
                    }
                    activeConnection = null
                    client.disconnect()
                }
                is V1SyncResult.Ready -> {
                    applyReconnectSnapshot(identity, result)
                    sessionSynced = true
                    preferredDeviceStore.address = address
                    update { copy(connected = true, error = error?.takeIf { it.startsWith("Terminal ") }) }
                }
            }
        } catch (cancelled: CancellationException) {
            clearFailedConnection(identity)
            throw cancelled
        } catch (failure: Throwable) {
            clearFailedConnection(identity)
            throw failure
        }
    }

    private suspend fun clearFailedConnection(identity: V1ConnectionIdentity) {
        retireConnection(identity)
        if (activeConnection == identity) activeConnection = null
        sessionSynced = false
        update {
            copy(
                connected = false,
                info = null,
                wifi = null,
                operation = null,
            )
        }
        try {
            client.disconnect()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // Client failure already retired the link; cleanup is best effort.
        }
    }

    private suspend fun applyReconnectSnapshot(
        identity: V1ConnectionIdentity,
        result: V1SyncResult.Ready,
    ) {
        val snapshot = result.snapshot
        val record = snapshot.operation
        update { copy(info = snapshot.info, wifi = snapshot.wifi) }
        when {
            record == null -> updateDeviceState(identity.address) {
                copy(operation = null, pendingOperationId = null)
            }
            record.phase == OperationPhase.ACTIVE -> updateDeviceState(identity.address) {
                copy(operation = record, pendingOperationId = record.operationId)
            }
            else -> {
                saveTerminalRecord(identity, record)
                try {
                    acknowledgeTerminal(identity, record.operationId)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    update {
                        copy(error = "Terminal operation ${record.operationId} ACK failed: ${error.message ?: "failed"}")
                    }
                }
            }
        }
    }

    private fun runCommand(
        name: String,
        cleanup: () -> Unit = {},
        operationId: Long? = null,
        block: suspend () -> Any?,
    ) {
        if (!foreground || !mutableState.value.hostReady) {
            cleanup()
            return
        }
        launchSession {
            beginWork(name)
            try {
                teardownJob?.join()
                val selectedAddress = mutableState.value.selectedDeviceAddress
                    ?: throw IllegalStateException("Select a Device Link v1 device")
                awaitPendingReconciliations(selectedAddress)
                val outcome = sessionWorkMutex.withLock {
                    val address = mutableState.value.selectedDeviceAddress
                        ?: throw IllegalStateException("Select a Device Link v1 device")
                    connectionMutex.withLock {
                        if (!sessionSynced) connectAndSynchronizeWithoutLock(address)
                        val identity = activeConnection
                            ?: throw IllegalStateException("Device Link connection is not ready")
                        val token = ++nextCommandToken
                        activeCommandToken = token
                        try {
                            CommandOutcome(identity, token, block())
                        } finally {
                            activeCommandToken = null
                        }
                    }
                }
                reduceCommandResult(name, operationId, outcome)
            } catch (error: CancellationException) {
                throw error
            } catch (error: V1RemoteException) {
                update { copy(error = "$name: ${error.status}") }
            } catch (error: Throwable) {
                update { copy(error = "$name: ${error.message ?: "failed"}") }
            } finally {
                cleanup()
                endWork()
            }
        }
    }

    private fun reduceCommandResult(name: String, operationId: Long?, outcome: CommandOutcome) {
        val address = outcome.connection.address
        when (val result = outcome.value) {
            is V1WifiStatus -> if (activeConnection == outcome.connection) update { copy(wifi = result) }
            is V1OperationRecord -> {
                if (result.phase == OperationPhase.ACTIVE) {
                    updateDeviceState(address) {
                        copy(operation = result, pendingOperationId = result.operationId)
                    }
                } else {
                    saveTerminalRecord(outcome.connection, result)
                    if (activeConnection == outcome.connection) {
                        reconcileTerminal(outcome.connection, result.operationId)
                    }
                }
            }
            null -> if (name == "GET_OPERATION") updateDeviceState(address) {
                copy(operation = null, pendingOperationId = null)
            }
            is Long -> {
                val terminalKey = TerminalKey(outcome.connection, result)
                val terminalAlreadySeen = terminalObservations.remove(terminalKey) == outcome.token
                if (!terminalAlreadySeen) updateDeviceState(address) { copy(pendingOperationId = result) }
            }
            is Boolean -> if (name == "ACK_OPERATION") clearMatchingOperation(address, operationId)
        }
        terminalObservations.entries.removeAll { it.value == outcome.token }
    }

    private fun observeTerminal(connection: V1ConnectionIdentity, operationId: Long) {
        activeCommandToken?.let { terminalObservations[TerminalKey(connection, operationId)] = it }
    }

    private fun saveTerminalRecord(connection: V1ConnectionIdentity, record: V1OperationRecord) {
        if (record.operation == Operation.SCAN) {
            saveTerminal(
                connection,
                scan = ScanCompleteResult(record.operationId, record.failure, record.networks),
            )
        } else {
            saveTerminal(
                connection,
                operationResult = OperationCompleteResult(record.operationId, record.operation, record.failure),
            )
        }
    }

    private fun saveTerminal(
        connection: V1ConnectionIdentity,
        scan: ScanCompleteResult? = null,
        operationResult: OperationCompleteResult? = null,
    ) {
        val operationId = scan?.operationId ?: checkNotNull(operationResult).operationId
        val activeForAddress = activeConnection?.takeIf {
            it.address.equals(connection.address, ignoreCase = true)
        }
        val mayClearActive = activeForAddress == null || activeForAddress == connection
        updateDeviceState(connection.address) {
            copy(
                lastScan = if (scan != null && connection.generation >= lastScanGeneration) scan else lastScan,
                lastOperation = if (operationResult != null &&
                    connection.generation >= lastOperationGeneration
                ) operationResult else lastOperation,
                lastScanGeneration = if (scan != null &&
                    connection.generation >= lastScanGeneration
                ) connection.generation else lastScanGeneration,
                lastOperationGeneration = if (operationResult != null &&
                    connection.generation >= lastOperationGeneration
                ) connection.generation else lastOperationGeneration,
                pendingOperationId = if (mayClearActive) {
                    pendingOperationId?.takeUnless { it == operationId }
                } else pendingOperationId,
                operation = if (mayClearActive) {
                    operation?.takeUnless { it.operationId == operationId }
                } else operation,
            )
        }
    }

    private fun reconcileTerminal(connection: V1ConnectionIdentity, operationId: Long) {
        val key = TerminalKey(connection, operationId)
        val shouldStart = synchronized(stateLock) {
            foreground && mutableState.value.hostReady && reconcilingOperations.add(key)
        }
        if (!shouldStart) return
        val completion = CompletableDeferred<Unit>()
        synchronized(stateLock) { reconciliationWaiters[key] = completion }
        launchSession {
            beginWork("GET_STATUS")
            try {
                sessionWorkMutex.withLock {
                    connectionMutex.withLock {
                        if (activeConnection != connection) return@withLock
                        val status = client.getStatus()
                        if (activeConnection != connection) return@withLock
                        update { copy(wifi = status, lastCommand = "ACK_OPERATION") }
                        acknowledgeTerminal(connection, operationId)
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                update {
                    copy(error = "Terminal operation $operationId reconciliation failed: ${error.message ?: "failed"}")
                }
            } finally {
                endWork()
                synchronized(stateLock) {
                    reconcilingOperations -= key
                    reconciliationWaiters.remove(key)
                }
                completion.complete(Unit)
            }
        }
    }

    private suspend fun awaitPendingReconciliations(address: String) {
        while (true) {
            val pending = reconciliationWaiters
                .filterKeys { it.connection.address.equals(address, ignoreCase = true) }
                .values
                .firstOrNull()
                ?: return
            pending.await()
        }
    }

    private suspend fun acknowledgeTerminal(connection: V1ConnectionIdentity, operationId: Long) {
        if (activeConnection != connection) return
        client.ackOperation(operationId)
        clearMatchingOperation(connection.address, operationId)
    }

    private fun clearMatchingOperation(address: String, operationId: Long?) {
        if (operationId == null) return
        updateDeviceState(address) {
            copy(
                operation = operation?.takeUnless { it.operationId == operationId },
                pendingOperationId = pendingOperationId?.takeUnless { it == operationId },
            )
        }
    }

    private fun scheduleAutomaticReconnect(address: String, trigger: String) {
        if (!foreground || !mutableState.value.hostReady ||
            mutableState.value.bondReplacementInProgress || reconnectJob?.isActive == true
        ) return
        val currentConnectionJob = connectionJob
        reconnectJob = launchSession {
            currentConnectionJob?.join()
            var lastError: Throwable? = null
            for ((attempt, backoff) in RECONNECT_BACKOFF_MILLIS.withIndex()) {
                delay(backoff)
                if (!foreground || !mutableState.value.hostReady ||
                    mutableState.value.bondReplacementInProgress || !isSelectedAddress(address)
                ) return@launchSession
                beginWork("RECONNECT ${attempt + 1}")
                try {
                    sessionWorkMutex.withLock {
                        teardownJob?.join()
                        connectionMutex.withLock { connectAndSynchronizeWithoutLock(address) }
                    }
                    return@launchSession
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    lastError = error
                } finally {
                    endWork()
                }
            }
            update {
                copy(
                    error = "Automatic reconnect failed after 3 attempts ($trigger): " +
                        (lastError?.message ?: "failed"),
                )
            }
        }.also { job ->
            job.invokeOnCompletion { if (reconnectJob === job) reconnectJob = null }
        }
    }

    private fun stopForegroundSession() {
        cancelSessionJobs()
        sessionSynced = false
        activeConnection?.let(::retireConnection)
        activeConnection = null
        if (pairing.state.value.phase != V1PairingPhase.FAILED) pairing.reset()
        val previousTeardown = teardownJob
        teardownJob = viewModelScope.launch {
            previousTeardown?.join()
            connectionMutex.withLock { client.disconnect() }
        }
        update {
            copy(
                connected = false,
                pairing = this@DeviceLinkViewModel.pairing.state.value,
                info = null,
                wifi = null,
                operation = null,
            )
        }
    }

    private fun handleTransportStreamFailure(message: String) {
        backgroundDisconnectPending = false
        stopForegroundSession()
        client.close()
        update {
            copy(
                connected = false,
                busy = false,
                info = null,
                wifi = null,
                operation = null,
                error = message,
            )
        }
    }

    private fun handleTransportEventFailure(event: V1TransportEvent, error: Throwable) {
        backgroundDisconnectPending = false
        stopForegroundSession()
        update {
            copy(
                busy = false,
                error = "Device Link event ${event::class.java.simpleName} failed: " +
                    (error.message ?: "unknown error"),
            )
        }
    }

    private fun launchSession(block: suspend () -> Unit): Job {
        val job = viewModelScope.launch { block() }
        sessionJobs += job
        job.invokeOnCompletion { sessionJobs -= job }
        return job
    }

    private fun cancelSessionJobs() {
        sessionJobs.toList().forEach(Job::cancel)
        sessionJobs.clear()
        connectionJob = null
        reconnectJob = null
        synchronized(stateLock) {
            reconcilingOperations.clear()
            reconciliationWaiters.values.forEach { it.complete(Unit) }
            reconciliationWaiters.clear()
            terminalObservations.clear()
        }
        activeCommandToken = null
        activeWork = 0
        update { copy(busy = false) }
    }

    private fun showDevice(address: String) {
        synchronized(stateLock) {
            val deviceState = deviceStates[deviceKey(address)] ?: DeviceProcessState()
            update {
                copy(
                    selectedDeviceAddress = address,
                    operation = deviceState.operation,
                    pendingOperationId = deviceState.pendingOperationId,
                    lastScan = deviceState.lastScan,
                    lastOperation = deviceState.lastOperation,
                )
            }
        }
    }

    private fun persistVisibleDeviceState(address: String) {
        val current = mutableState.value
        synchronized(stateLock) {
            deviceStates[deviceKey(address)] = DeviceProcessState(
                operation = current.operation,
                pendingOperationId = current.pendingOperationId,
                lastScan = current.lastScan,
                lastOperation = current.lastOperation,
                lastScanGeneration = deviceStates[deviceKey(address)]?.lastScanGeneration ?: -1L,
                lastOperationGeneration = deviceStates[deviceKey(address)]?.lastOperationGeneration ?: -1L,
            )
        }
    }

    private fun updateDeviceState(
        address: String,
        transform: DeviceProcessState.() -> DeviceProcessState,
    ) {
        synchronized(stateLock) {
            val key = deviceKey(address)
            val next = (deviceStates[key] ?: DeviceProcessState()).transform()
            deviceStates[key] = next
            if (isSelectedAddress(address)) {
                update {
                    copy(
                        operation = next.operation,
                        pendingOperationId = next.pendingOperationId,
                        lastScan = next.lastScan,
                        lastOperation = next.lastOperation,
                    )
                }
            }
        }
    }

    private fun isCurrentOrSelected(connection: V1ConnectionIdentity): Boolean =
        acceptGeneration(connection) && !isRetired(connection) &&
            (activeConnection == connection ||
                (activeConnection == null && isSelectedAddress(connection.address)))

    private fun isSelectedAddress(address: String): Boolean =
        mutableState.value.selectedDeviceAddress?.equals(address, ignoreCase = true) == true

    private fun deviceKey(address: String): String = address.uppercase(Locale.US)

    private fun rememberGeneration(connection: V1ConnectionIdentity) {
        synchronized(stateLock) {
            val key = deviceKey(connection.address)
            val previous = latestGenerationByAddress[key]
            if (previous == null || connection.generation > previous) {
                latestGenerationByAddress[key] = connection.generation
            }
            while (latestGenerationByAddress.size > MAX_TRACKED_DEVICE_ADDRESSES) {
                latestGenerationByAddress.remove(latestGenerationByAddress.keys.first())
            }
        }
    }

    private fun acceptGeneration(connection: V1ConnectionIdentity): Boolean {
        return synchronized(stateLock) {
            val latest = latestGenerationByAddress[deviceKey(connection.address)]
            latest == null || connection.generation >= latest
        }
    }

    private fun retireConnection(connection: V1ConnectionIdentity) {
        synchronized(stateLock) {
            retiredConnections += connection
            while (retiredConnections.size > MAX_RETIRED_CONNECTIONS) {
                retiredConnections.remove(retiredConnections.first())
            }
        }
    }

    private fun isRetired(connection: V1ConnectionIdentity): Boolean =
        synchronized(stateLock) { connection in retiredConnections }

    private fun beginWork(command: String? = null) {
        synchronized(stateLock) {
            activeWork += 1
            update { copy(busy = true, error = null, lastCommand = command ?: lastCommand) }
        }
    }

    private fun endWork() {
        synchronized(stateLock) {
            activeWork = (activeWork - 1).coerceAtLeast(0)
            update { copy(busy = activeWork > 0) }
        }
    }

    private fun update(transform: DeviceLinkUiState.() -> DeviceLinkUiState) {
        synchronized(stateLock) {
            mutableState.value = mutableState.value.transform()
        }
    }

    class Factory(private val application: DeviceLinkApplication) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(DeviceLinkViewModel::class.java))
            return DeviceLinkViewModel(
                application.deviceLinkClientFactory.create(),
                application.preferredDeviceStore,
            ) as T
        }
    }

    private companion object {
        val AUTO_RECONNECT_REASONS = setOf(
            V1DisconnectReason.LINK_LOSS,
            V1DisconnectReason.PROTOCOL_ERROR,
            V1DisconnectReason.TRANSPORT_FAILURE,
            V1DisconnectReason.EVENT_OVERFLOW,
        )
        val RECONNECT_BACKOFF_MILLIS = longArrayOf(500L, 1_000L, 2_000L)
        const val MAX_RETIRED_CONNECTIONS = 128
        const val MAX_TRACKED_DEVICE_ADDRESSES = 128
    }
}

private class InMemoryPreferredDeviceStore : PreferredDeviceStore {
    override var address: String? = null
}
