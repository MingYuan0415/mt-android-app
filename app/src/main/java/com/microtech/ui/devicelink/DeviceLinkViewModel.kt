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
import com.microtech.link.v1.V1ScanNetwork
import com.microtech.link.v1.V1SyncResult
import com.microtech.link.v1.V1Status
import com.microtech.link.v1.V1TransportEvent
import com.microtech.link.v1.V1WifiStatus
import com.microtech.link.v1.WifiFailure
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

enum class DeviceScanPhase { IDLE, SCANNING, COMPLETE, FAILED }

enum class DeviceConnectionPhase {
    IDLE,
    DEVICE_SELECTED,
    CONNECTING,
    WAITING_FOR_SYSTEM_CONFIRMATION,
    WAITING_FOR_DEVICE_CONFIRMATION,
    CONNECTED,
    DISCONNECTING,
    FAILED,
}

data class KnownDeviceMetadata(
    val candidate: V1DeviceCandidate,
    val lastSeenAtMillis: Long,
)

data class DeviceLinkUiState(
    val hostReady: Boolean = false,
    val connected: Boolean = false,
    val busy: Boolean = false,
    val deviceScanInProgress: Boolean = false,
    val scanPhase: DeviceScanPhase = DeviceScanPhase.IDLE,
    val connectionPhase: DeviceConnectionPhase = DeviceConnectionPhase.IDLE,
    val keepConnected: Boolean = false,
    val devices: List<V1DeviceCandidate> = emptyList(),
    val knownDevices: Map<String, KnownDeviceMetadata> = emptyMap(),
    val selectedDeviceAddress: String? = null,
    val info: V1Info? = null,
    val wifi: V1WifiStatus? = null,
    val operation: V1OperationRecord? = null,
    val pendingOperationId: Long? = null,
    val bondReplacementInProgress: Boolean = false,
    val lastScan: ScanCompleteResult? = null,
    val lastOperation: OperationCompleteResult? = null,
    val wifiSelection: WifiNetworkSelectionState = WifiNetworkSelectionState(),
    val pairing: V1PairingState = V1PairingState(),
    val error: String? = null,
    val lastCommand: String? = null,
)

typealias DeviceLinkSessionState = DeviceLinkUiState

private data class DeviceProcessState(
    val operation: V1OperationRecord? = null,
    val pendingOperationId: Long? = null,
    val lastScan: ScanCompleteResult? = null,
    val lastOperation: OperationCompleteResult? = null,
    val lastScanGeneration: Long = -1L,
    val lastOperationGeneration: Long = -1L,
    val wifiSelection: WifiNetworkSelectionState = WifiNetworkSelectionState(),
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
    private val manualSelectionRequired: Boolean = false,
) : ViewModel(), DeviceLinkSessionRepository {
    private val mutableState = MutableStateFlow(DeviceLinkUiState())
    override val state: StateFlow<DeviceLinkUiState> = mutableState.asStateFlow()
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

    private val eventCollectorJob: Job

    init {
        eventCollectorJob = viewModelScope.launch {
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
                    handleTransportStreamFailure("Device Link 传输事件流意外结束")
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                handleTransportStreamFailure(
                    "Device Link 传输事件流失败：${error.message ?: "未知错误"}",
                )
            }
        }
    }

    override fun onHostStateChanged(host: DeviceLinkHostState) {
        val ready = host.bluetoothPermissionGranted && host.bluetoothEnabled
        val wasReady = mutableState.value.hostReady
        update { copy(hostReady = ready) }
        if (!ready) {
            backgroundDisconnectPending = false
            update { copy(keepConnected = false) }
            stopForegroundSession()
        } else if (!manualSelectionRequired && foreground &&
            !mutableState.value.bondReplacementInProgress && !wasReady
        ) {
            ensureConnected()
        }
    }

    override fun onAppForegrounded(host: DeviceLinkHostState) {
        foreground = true
        backgroundDisconnectPending = false
        val ready = host.bluetoothPermissionGranted && host.bluetoothEnabled
        update { copy(hostReady = ready) }
        if (ready && !manualSelectionRequired && !mutableState.value.bondReplacementInProgress) {
            ensureConnected()
        }
    }

    override fun onAppBackgrounded() {
        foreground = false
        if (mutableState.value.keepConnected) {
            backgroundDisconnectPending = false
            reconnectJob?.cancel()
            reconnectJob = null
        } else if (client.pairingInProgress ||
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

    override fun connect() {
        connectSelected()
    }

    override fun startDeviceScan() {
        if (!foreground || !mutableState.value.hostReady || mutableState.value.deviceScanInProgress ||
            mutableState.value.busy
        ) {
            if (mutableState.value.busy) update { copy(error = "当前已有操作正在执行，请稍候") }
            return
        }
        launchSession {
            if (!tryBeginWork("BLE_SCAN")) {
                update { copy(error = "当前已有操作正在执行，请稍候") }
                return@launchSession
            }
            update {
                copy(
                    deviceScanInProgress = true,
                    scanPhase = DeviceScanPhase.SCANNING,
                    error = null,
                )
            }
            try {
                val discovered = connectionMutex.withLock { client.discoverDevices() }
                val preferredAddress = preferredDeviceStore.address
                val candidates = discovered.sortedWith(
                    compareByDescending<V1DeviceCandidate> {
                        preferredAddress?.equals(it.address, ignoreCase = true) == true
                    }.thenByDescending { it.bonded }.thenByDescending { it.rssiDbm },
                )
                update {
                    val known = knownDevices.toMutableMap()
                    val discoveredAt = System.currentTimeMillis()
                    candidates.forEach {
                        known[deviceKey(it.address)] = KnownDeviceMetadata(it, discoveredAt)
                    }
                    copy(
                        devices = candidates,
                        knownDevices = known,
                        deviceScanInProgress = false,
                        scanPhase = DeviceScanPhase.COMPLETE,
                        error = if (candidates.isEmpty()) "未发现 Device Link v1 设备" else null,
                    )
                }
            } catch (error: CancellationException) {
                update { copy(deviceScanInProgress = false, scanPhase = DeviceScanPhase.IDLE) }
                throw error
            } catch (error: Throwable) {
                update {
                    copy(
                        deviceScanInProgress = false,
                        scanPhase = DeviceScanPhase.FAILED,
                        error = "设备扫描失败：${error.message ?: "未知错误"}",
                    )
                }
            } finally {
                endWork()
            }
        }
    }

    override fun connect(address: String) {
        val candidate = mutableState.value.devices.firstOrNull {
            it.address.equals(address, ignoreCase = true)
        } ?: mutableState.value.knownDevices[deviceKey(address)]?.candidate ?: run {
            update { copy(error = "未找到所选 Device Link v1 设备，请重新扫描") }
            return
        }
        if (!foreground) {
            update { copy(error = "请返回 App 前台后再连接设备") }
            return
        }
        if (!mutableState.value.hostReady) {
            update { copy(error = "请先授予 Bluetooth 权限并开启 Bluetooth") }
            return
        }
        if (mutableState.value.busy || connectionJob?.isActive == true) {
            update { copy(error = "当前正在连接或配对，请稍候") }
            return
        }
        if (mutableState.value.connected &&
            activeConnection?.address.equals(candidate.address, ignoreCase = true)
        ) {
            update { copy(connectionPhase = DeviceConnectionPhase.CONNECTED, error = null) }
            return
        }
        val current = mutableState.value.selectedDeviceAddress
        if (current != null && !current.equals(candidate.address, ignoreCase = true)) {
            persistVisibleDeviceState(current)
            stopForegroundSession()
        }
        update { copy(bondReplacementInProgress = false) }
        showDevice(candidate.address)
        update { copy(connectionPhase = DeviceConnectionPhase.DEVICE_SELECTED, error = null) }
        connectAddress(candidate.address)
    }

    override fun connectSelected() {
        val address = mutableState.value.selectedDeviceAddress ?: run {
            update { copy(error = "请先选择一台 Device Link v1 设备") }
            return
        }
        connect(address)
    }

    override fun disconnect() {
        backgroundDisconnectPending = false
        update { copy(keepConnected = false) }
        stopForegroundSession()
    }

    override fun setKeepConnected(enabled: Boolean) {
        if (enabled && (!mutableState.value.connected || !sessionSynced)) {
            update { copy(error = "设备连接并完成同步后才能开启后台保持连接") }
            return
        }
        update { copy(keepConnected = enabled) }
    }

    override fun selectDevice(address: String) {
        val candidate = mutableState.value.devices.firstOrNull {
            it.address.equals(address, ignoreCase = true)
        } ?: mutableState.value.knownDevices[deviceKey(address)]?.candidate ?: return
        val current = mutableState.value.selectedDeviceAddress
        if (current != null && !current.equals(candidate.address, ignoreCase = true)) {
            persistVisibleDeviceState(current)
            if (mutableState.value.connected || activeConnection != null || connectionJob?.isActive == true) {
                stopForegroundSession()
            }
        }
        showDevice(candidate.address)
        if (mutableState.value.connected &&
            activeConnection?.address.equals(candidate.address, ignoreCase = true)
        ) {
            update { copy(connectionPhase = DeviceConnectionPhase.CONNECTED) }
        } else {
            update { copy(connectionPhase = DeviceConnectionPhase.DEVICE_SELECTED, error = null) }
        }
    }

    override fun beginBondReplacement() {
        backgroundDisconnectPending = false
        pairing.reset()
        preferredDeviceStore.address = null
        val replacingDeviceKey = mutableState.value.selectedDeviceAddress?.let(::deviceKey)
        mutableState.value.selectedDeviceAddress?.let(::persistVisibleDeviceState)
        update {
            copy(
                bondReplacementInProgress = true,
                keepConnected = false,
                selectedDeviceAddress = null,
                devices = emptyList(),
                knownDevices = replacingDeviceKey?.let { knownDevices - it } ?: knownDevices,
                connected = false,
                connectionPhase = DeviceConnectionPhase.IDLE,
                info = null,
                wifi = null,
                operation = null,
                pendingOperationId = null,
                lastScan = null,
                lastOperation = null,
                wifiSelection = WifiNetworkSelectionState(),
                pairing = this@DeviceLinkViewModel.pairing.state.value,
                error = null,
            )
        }
        stopForegroundSession()
    }

    override fun refresh() = runCommand("GET_STATUS") { client.getStatus() }
    override fun startWifiScan() {
        val address = mutableState.value.selectedDeviceAddress
        if (address == null || !mutableState.value.connected) {
            update { copy(error = "请先选择并连接一台 Device Link v1 设备") }
            return
        }
        if (mutableState.value.busy || mutableState.value.wifiSelection.phase == WifiScanPhase.SCANNING) {
            update { copy(error = "当前已有操作正在执行，请稍候") }
            return
        }
        updateDeviceState(address) {
            copy(wifiSelection = wifiSelection.copy(
                phase = WifiScanPhase.SCANNING,
                selectedSsid = null,
                selectedSecurity = null,
                failure = null,
            ))
        }
        runCommand(
            name = "SCAN",
            failure = { updateWifiScanFailure(address) },
            cancelled = { updateWifiScanCancelled(address) },
            rejected = { updateWifiScanCancelled(address) },
        ) { client.scan() }
    }

    @Deprecated("Use startWifiScan")
    override fun startScan() = startWifiScan()

    override fun selectWifiNetwork(ssid: String, security: WifiSecurity) {
        val address = mutableState.value.selectedDeviceAddress ?: return
        val network = mutableState.value.wifiSelection.networks.firstOrNull {
            it.ssid.decodeToString() == ssid && it.security == security
        } ?: return
        updateDeviceState(address) {
            copy(wifiSelection = wifiSelection.copy(
                selectedSsid = network.ssid.decodeToString(),
                selectedSecurity = network.security,
            ))
        }
    }

    override fun clearWifiNetworkSelection() {
        val address = mutableState.value.selectedDeviceAddress ?: return
        updateDeviceState(address) {
            copy(wifiSelection = wifiSelection.copy(selectedSsid = null, selectedSecurity = null))
        }
    }

    override fun connectWifi() = runCommand("CONNECT") { client.connectWifi() }
    override fun disconnectWifi() = runCommand("DISCONNECT") { client.disconnectWifi() }
    override fun forget() = runCommand("FORGET") { client.forget() }
    override fun getOperation() = runCommand("GET_OPERATION") { client.getOperation() }

    override fun ackOperation(operationId: Long) {
        runCommand("ACK_OPERATION", operationId = operationId) { client.ackOperation(operationId) }
    }

    override fun setCredentials(ssid: String, password: String, security: WifiSecurity) {
        val validation = validateWifiCredentials(ssid, password, security)
        if (!validation.valid) {
            update {
                copy(error = validation.ssidError ?: validation.passwordError)
            }
            return
        }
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

    override fun clearError() = update { copy(error = null) }

    /** Called by the session service when its process-owned session ends. */
    fun closeSession() {
        eventCollectorJob.cancel()
        teardownJob?.cancel()
        cancelSessionJobs()
        client.close()
    }

    override fun onCleared() {
        closeSession()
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
                    update { copy(connected = true, connectionPhase = DeviceConnectionPhase.CONNECTED) }
                }
            }
            is V1TransportEvent.Disconnected -> handleDisconnected(event)
            is V1TransportEvent.Authenticated -> {
                if (isCurrentOrSelected(event.connection)) {
                    pairing.authenticated()
                    update {
                        copy(
                            pairing = this@DeviceLinkViewModel.pairing.state.value,
                            connectionPhase = DeviceConnectionPhase.CONNECTING,
                        )
                    }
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
                    update {
                        copy(
                            pairing = this@DeviceLinkViewModel.pairing.state.value,
                            connectionPhase = DeviceConnectionPhase.WAITING_FOR_SYSTEM_CONFIRMATION,
                        )
                    }
                }
            }
            is V1TransportEvent.PairingFailed -> {
                if (isCurrentOrSelected(event.connection)) {
                    pairing.failed(event.reason, event.message)
                    update {
                        copy(
                            keepConnected = false,
                            pairing = this@DeviceLinkViewModel.pairing.state.value,
                            connectionPhase = DeviceConnectionPhase.FAILED,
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
                    invalidateAndReconnect(event.connection, "协议错误：${event.message}")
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
        val pairingActive = client.pairingInProgress ||
            pairing.state.value.phase == V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION
        backgroundDisconnectPending = false
        retireConnection(event.connection)
        activeConnection = null
        sessionSynced = false
        updateDeviceState(address) { copy(operation = null) }
        if (pairing.state.value.phase != V1PairingPhase.FAILED) pairing.reset()
        update {
            copy(
                connected = false,
                connectionPhase = if (event.reason == V1DisconnectReason.REQUESTED) {
                    DeviceConnectionPhase.IDLE
                } else DeviceConnectionPhase.FAILED,
                pairing = this@DeviceLinkViewModel.pairing.state.value,
                info = null,
                wifi = null,
                operation = null,
            )
        }
        if (!pairingHadFailed && !pairingActive && event.reason in AUTO_RECONNECT_REASONS &&
            foreground && mutableState.value.hostReady
        ) {
            val reason = disconnectReasonText(event.reason)
            update { copy(error = "BLE 连接已断开（$reason）") }
            scheduleAutomaticReconnect(address, reason)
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
                else -> throw IllegalArgumentException("未知事件类型 ${packet.requestId}")
            }
        } catch (error: Throwable) {
            if (activeConnection == event.connection) {
                invalidateAndReconnect(
                    event.connection,
                    "协议错误：事件 ${packet.requestId} 无法解析",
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
                updateWifiScanResult(event.connection, decoded)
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
        val pairingActive = client.pairingInProgress ||
            pairing.state.value.phase == V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION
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
                    copy(error = "Device Link 断开清理失败：${error.message ?: "未知错误"}")
                }
            }
        }
        if (!pairingActive) scheduleAutomaticReconnect(connection.address, message)
    }

    private fun ensureConnected(forceDiscovery: Boolean = false) {
        if (!foreground || !mutableState.value.hostReady || connectionJob?.isActive == true) return
        connectionJob = launchSession {
            beginWork()
            update { copy(connectionPhase = DeviceConnectionPhase.CONNECTING, error = null) }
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
                update {
                    copy(
                        connectionPhase = DeviceConnectionPhase.FAILED,
                        error = error.message ?: "Device Link 连接失败",
                    )
                }
            } finally {
                endWork()
                connectionJob = null
            }
        }
    }

    private suspend fun discoverTarget(): String? {
        val discovered = connectionMutex.withLock { client.discoverDevices() }
        val preferredAddress = preferredDeviceStore.address
        val candidates = discovered.sortedWith(
            compareByDescending<V1DeviceCandidate> {
                preferredAddress?.equals(it.address, ignoreCase = true) == true
            }.thenByDescending { it.bonded }.thenByDescending { it.rssiDbm },
        )
        update {
            val known = knownDevices.toMutableMap()
            val discoveredAt = System.currentTimeMillis()
            candidates.forEach {
                known[deviceKey(it.address)] = KnownDeviceMetadata(it, discoveredAt)
            }
            copy(devices = candidates, knownDevices = known, error = null)
        }
        if (candidates.isEmpty()) {
            update { copy(selectedDeviceAddress = null, error = "未发现 Device Link v1 设备") }
            return null
        }
        val preferred = preferredDeviceStore.address?.let { address ->
            candidates.firstOrNull { it.address.equals(address, ignoreCase = true) }
        }
        val target = preferred ?: candidates.singleOrNull()
        if (target == null) {
            update { copy(selectedDeviceAddress = null, error = "请选择一台 Device Link v1 设备") }
            return null
        }
        showDevice(target.address)
        return target.address
    }

    private fun connectAddress(address: String) {
        if (!foreground || !mutableState.value.hostReady || connectionJob?.isActive == true) return
        connectionJob = launchSession {
            beginWork()
            update { copy(connectionPhase = DeviceConnectionPhase.CONNECTING, error = null) }
            try {
                sessionWorkMutex.withLock {
                    teardownJob?.join()
                    connectAndSynchronize(address)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                update {
                    copy(
                        connectionPhase = DeviceConnectionPhase.FAILED,
                        error = error.message ?: "Device Link 连接失败",
                    )
                }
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
            throw V1BleException("BLE 连接在初始化完成前已断开")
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
                            keepConnected = false,
                            connectionPhase = DeviceConnectionPhase.FAILED,
                            info = result.info,
                            wifi = null,
                            operation = null,
                            error = "设备协商的 ATT MTU 为 ${result.negotiatedMtu}，v1 要求 498",
                        )
                    }
                    activeConnection = null
                    client.disconnect()
                }
                is V1SyncResult.Ready -> {
                    applyReconnectSnapshot(identity, result)
                    sessionSynced = true
                    preferredDeviceStore.address = address
                    update {
                        copy(
                            connected = true,
                            connectionPhase = DeviceConnectionPhase.CONNECTED,
                            error = error?.takeIf { it.startsWith("终态操作") },
                        )
                    }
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
                connectionPhase = DeviceConnectionPhase.FAILED,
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
                        copy(error = "终态操作 ${record.operationId} 的 ACK 失败：${error.message ?: "未知错误"}")
                    }
                }
            }
        }
    }

    private fun runCommand(
        name: String,
        cleanup: () -> Unit = {},
        failure: (Throwable) -> Unit = {},
        cancelled: () -> Unit = {},
        rejected: () -> Unit = {},
        operationId: Long? = null,
        block: suspend () -> Any?,
    ) {
        if (!foreground || !mutableState.value.hostReady) {
            cleanup()
            rejected()
            update {
                copy(error = if (!foreground) {
                    "请返回 App 前台后再执行 $name"
                } else {
                    "请先授予 Bluetooth 权限并开启 Bluetooth"
                })
            }
            return
        }
        if (!mutableState.value.connected || !sessionSynced || activeConnection == null) {
            cleanup()
            rejected()
            update { copy(error = "请先在连接绑定页连接设备，再执行 $name") }
            return
        }
        launchSession {
            val address = mutableState.value.selectedDeviceAddress
            val reconciliationActive = address != null && synchronized(stateLock) {
                reconciliationWaiters.keys.any {
                    it.connection.address.equals(address, ignoreCase = true)
                }
            }
            if (!tryBeginWork(name, allowBusy = reconciliationActive)) {
                rejected()
                update { copy(error = "当前已有操作正在执行，请稍候") }
                return@launchSession
            }
            try {
                teardownJob?.join()
                val selectedAddress = mutableState.value.selectedDeviceAddress
                    ?: throw IllegalStateException("请选择一台 Device Link v1 设备")
                awaitPendingReconciliations(selectedAddress)
                val outcome = sessionWorkMutex.withLock {
                    val address = mutableState.value.selectedDeviceAddress
                        ?: throw IllegalStateException("请选择一台 Device Link v1 设备")
                    connectionMutex.withLock {
                        val identity = activeConnection
                            ?: throw IllegalStateException("Device Link 连接尚未就绪")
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
                cancelled()
                throw error
            } catch (error: V1RemoteException) {
                failure(error)
                update { copy(error = "$name：${statusText(error.status)}") }
            } catch (error: Throwable) {
                failure(error)
                update { copy(error = "$name：${error.message ?: "执行失败"}") }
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
            val result = ScanCompleteResult(record.operationId, record.failure, record.networks)
            saveTerminal(
                connection,
                scan = result,
            )
            updateWifiScanResult(connection, result)
        } else {
            saveTerminal(
                connection,
                operationResult = OperationCompleteResult(record.operationId, record.operation, record.failure),
            )
        }
    }

    private fun updateWifiScanResult(
        connection: V1ConnectionIdentity,
        result: ScanCompleteResult,
    ) {
        if (!acceptGeneration(connection) || isRetired(connection)) return
        if (result.failure != WifiFailure.NONE) {
            updateDeviceState(connection.address) {
                copy(wifiSelection = wifiSelection.copy(
                    phase = WifiScanPhase.FAILED,
                    failure = result.failure,
                ))
            }
            return
        }
        val deduplicated = result.networks
            .groupBy { it.ssid.decodeToString() to it.security }
            .values
            .mapNotNull { group -> group.maxByOrNull { it.rssiDbm } }
            .sortedByDescending { it.rssiDbm }
        updateDeviceState(connection.address) {
            copy(wifiSelection = wifiSelection.copy(
                networks = deduplicated,
                phase = WifiScanPhase.COMPLETE,
                scannedAtMillis = System.currentTimeMillis(),
                failure = null,
            ))
        }
    }

    private fun updateWifiScanFailure(address: String) {
        updateDeviceState(address) {
            copy(wifiSelection = wifiSelection.copy(
                phase = WifiScanPhase.FAILED,
                failure = null,
            ))
        }
    }

    private fun updateWifiScanCancelled(address: String) {
        updateDeviceState(address) {
            copy(wifiSelection = wifiSelection.copy(phase = WifiScanPhase.IDLE, failure = null))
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
                    copy(error = "终态操作 $operationId 同步失败：${error.message ?: "未知错误"}")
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
            mutableState.value.bondReplacementInProgress || reconnectJob?.isActive == true ||
            client.pairingInProgress ||
            pairing.state.value.phase == V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION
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
                    error = "自动重连 3 次后仍失败（$trigger）：" +
                        (lastError?.message ?: "未知错误"),
                )
            }
        }.also { job ->
            job.invokeOnCompletion { if (reconnectJob === job) reconnectJob = null }
        }
    }

    private fun stopForegroundSession() {
        mutableState.value.selectedDeviceAddress?.let { address ->
            updateDeviceState(address) {
                copy(wifiSelection = wifiSelection.copy(phase = WifiScanPhase.IDLE))
            }
        }
        cancelSessionJobs()
        sessionSynced = false
        activeConnection?.let(::retireConnection)
        activeConnection = null
        if (pairing.state.value.phase != V1PairingPhase.FAILED) pairing.reset()
        val previousTeardown = teardownJob
        teardownJob = viewModelScope.launch {
            previousTeardown?.join()
            try {
                connectionMutex.withLock { client.disconnect() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                update {
                    copy(error = this.error ?: "断开 Device Link 连接失败：${error.message ?: "未知错误"}")
                }
            }
        }
        update {
            copy(
                connected = false,
                connectionPhase = DeviceConnectionPhase.IDLE,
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
                keepConnected = false,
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
                error = "Device Link 事件 ${event::class.java.simpleName} 处理失败：" +
                    (error.message ?: "未知错误"),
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
                    wifiSelection = deviceState.wifiSelection,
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
                wifiSelection = current.wifiSelection,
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
                        wifiSelection = next.wifiSelection,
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

    private fun tryBeginWork(command: String? = null, allowBusy: Boolean = false): Boolean {
        synchronized(stateLock) {
            if (activeWork > 0 && !allowBusy) return false
            activeWork += 1
            update { copy(busy = true, error = null, lastCommand = command ?: lastCommand) }
            return true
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

private fun disconnectReasonText(reason: V1DisconnectReason): String = when (reason) {
    V1DisconnectReason.REQUESTED -> "用户主动断开"
    V1DisconnectReason.LINK_LOSS -> "链路丢失"
    V1DisconnectReason.PROTOCOL_ERROR -> "协议错误"
    V1DisconnectReason.PAIRING_FAILED -> "配对失败"
    V1DisconnectReason.TRANSPORT_FAILURE -> "传输失败"
    V1DisconnectReason.EVENT_OVERFLOW -> "事件队列溢出"
    V1DisconnectReason.CLOSED -> "传输已关闭"
}

private fun statusText(status: V1Status): String = when (status) {
    V1Status.OK -> "成功"
    V1Status.ACCEPTED -> "已接受"
    V1Status.BUSY -> "设备正忙"
    V1Status.INVALID_ARGUMENT -> "参数无效"
    V1Status.NOT_FOUND -> "未找到"
    V1Status.UNAVAILABLE -> "当前不可用"
    V1Status.STORAGE -> "存储错误"
    V1Status.MTU_TOO_SMALL -> "ATT MTU 过小"
    V1Status.UNSUPPORTED -> "不支持此命令"
    V1Status.INTERNAL -> "设备内部错误"
}
