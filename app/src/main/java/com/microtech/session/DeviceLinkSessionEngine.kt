package com.microtech.session

import com.microtech.BuildConfig
import com.microtech.link.stream.BENCHMARK_BYTES
import com.microtech.link.stream.Probe
import com.microtech.link.stream.StreamPurpose
import com.microtech.link.stream.measure
import com.microtech.link.v1.MissingBondException
import com.microtech.link.v1.Operation
import com.microtech.link.v1.OperationCompleteResult
import com.microtech.link.v1.OperationPhase
import com.microtech.link.v1.ScanCompleteResult
import com.microtech.link.v1.V1BleException
import com.microtech.link.v1.V1ConnectionIdentity
import com.microtech.link.v1.V1Contract
import com.microtech.link.v1.V1DeviceCandidate
import com.microtech.link.v1.V1DeviceLinkClient
import com.microtech.link.v1.V1DisconnectReason
import com.microtech.link.v1.V1OperationRecord
import com.microtech.link.v1.V1PairingFailureReason
import com.microtech.link.v1.V1RemoteException
import com.microtech.link.v1.V1Status
import com.microtech.link.v1.V1SyncResult
import com.microtech.link.v1.V1TransportEvent
import com.microtech.link.v1.V1WifiStatus
import com.microtech.link.v1.V1WriteSkipped
import com.microtech.link.v1.WifiFailure
import com.microtech.link.v1.WifiSecurity
import com.microtech.link.v1.WifiState
import com.microtech.storage.PreferredDevice
import com.microtech.storage.PreferredDeviceStore
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private data class TerminalKey(
    val connection: V1ConnectionIdentity,
    val operationId: Long,
)

internal class DeviceLinkSessionEngine(
    private val client: V1DeviceLinkClient,
    private val preferredDeviceStore: PreferredDeviceStore,
    private val weather: WeatherLocationAccess,
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val canPostNotifications: () -> Boolean,
    private val elapsedMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) : DeviceLinkSessionActions, AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val mutableState = MutableStateFlow(DeviceLinkSessionState())
    override val state: StateFlow<DeviceLinkSessionState> = mutableState.asStateFlow()
    private val stateLock = Any()
    private val pairing = V1PairingStateMachine()
    private val connectionMutex = Mutex()
    private val sessionWorkMutex = Mutex()
    private val sessionJobs = LinkedHashSet<Job>()
    private val deviceStates = mutableMapOf<String, DeviceOperationState>()
    private var recoveryTimer: Job? = null
    private var recoveryWork: Job? = null
    private var recoveryDeadline = 0L
    private var pollAttempt = 0
    private var lastAcknowledged: TerminalKey? = null
    private var terminalRevision = 0L
    private val retiredConnections = LinkedHashSet<V1ConnectionIdentity>()
    private val latestGenerationByAddress = mutableMapOf<String, Long>()
    private var connectionJob: Job? = null
    private var reconnectJob: Job? = null
    private var teardownJob: Job? = null
    private var activeConnection: V1ConnectionIdentity? = null
    private var authenticatedRevision = 0L
    private var pendingWeather: Job? = null
    private var streamTest: Job? = null
    private var weatherRevision = 0L
    // A transport failure must not replay the same write on each automatic reconnection.
    private var interruptedWeatherWrite: WeatherSharing? = null
    private var foreground = false
    private var foregroundSession = 0L
    private var manuallyDisconnected = false
    private var backgroundDisconnectPending = false
    private var sessionSynced = false
    private val activeWork = mutableMapOf<Job, Int>()
    private var hostPermissionGranted = true
    private var hostBluetoothEnabled = true

    init {
        preferredDeviceStore.device?.let { showDevice(it.address) }
        scope.launch {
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
        val changed = host.bluetoothPermissionGranted != hostPermissionGranted ||
            host.bluetoothEnabled != hostBluetoothEnabled || ready != state.value.hostReady
        hostPermissionGranted = host.bluetoothPermissionGranted
        hostBluetoothEnabled = host.bluetoothEnabled
        if (!scope.isActive || !changed) return
        when {
            !host.bluetoothPermissionGranted -> {
                backgroundDisconnectPending = false
                resetSession(hostReadyOverride = false)
            }
            !host.bluetoothEnabled -> {
                backgroundDisconnectPending = false
                resetSession(preserveKeepAlive = state.value.keepConnected, hostReadyOverride = false)
            }
            else -> restoreConnection(hostReadyOverride = true)
        }
    }

    override fun onAppForegrounded(host: DeviceLinkHostState) {
        val returning = !foreground
        if (returning) {
            manuallyDisconnected = false
            interruptedWeatherWrite = null
        }
        val wasReady = state.value.hostReady
        foreground = true
        backgroundDisconnectPending = false
        onHostStateChanged(host)
        revalidateNotificationPermission()
        if (!weather.permissionGranted) {
            weather.revokeAll()
            if (state.value.weatherSharing == WeatherSharing.ON) {
                cancelWeatherLookup()
                update { copy(weatherSharing = WeatherSharing.CLEAR_PENDING, weatherUpdate = WeatherUpdate.IDLE) }
            }
        }
        if (state.value.weatherUpdate == WeatherUpdate.NO_FIX) retryWeather() else syncWeather()
        if (returning && sessionSynced && state.value.hostReady && slotOccupied()) {
            startRecovery(query = state.value.operationPhase != DeviceOperationPhase.TERMINAL_PENDING_ACK)
        }
        // A transition to ready already started restoration in onHostStateChanged.
        if (returning && (wasReady || !state.value.hostReady)) restoreConnection()
    }

    private fun restoreConnection(hostReadyOverride: Boolean? = null) {
        val current = state.value
        val ready = hostReadyOverride ?: current.hostReady
        fun publishReady() {
            if (ready != current.hostReady) update { copy(hostReady = ready) }
        }
        if ((!foreground && !current.keepConnected) || manuallyDisconnected || current.connected || current.busy ||
            current.bondReplacementInProgress || current.sessionUnavailable || connectionJob?.isActive == true ||
            reconnectJob?.isActive == true || current.pairing.phase == V1PairingPhase.FAILED ||
            current.pairing.phase == V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION
        ) {
            publishReady()
            return
        }
        val saved = preferredDeviceStore.device
        if (saved == null || !isSelectedAddress(saved.address)) {
            if (current.keepConnected || ready != current.hostReady) {
                update { copy(hostReady = ready, keepConnected = false) }
            }
            return
        }
        val keepAlive = hostPermissionGranted && canPostNotifications() &&
            keepConnectedPreferred(saved.address) && !client.pairingInProgress
        if (!ready) {
            update { copy(hostReady = false, keepConnected = keepAlive) }
            return
        }
        val reconnect = foreground || keepAlive
        update { copy(hostReady = true, keepConnected = keepAlive, reconnecting = reconnect) }
        if (reconnect) {
            scheduleReconnect(saved.address, "恢复上次连接", immediate = true, keepAlive = keepAlive)
        }
    }

    override fun onAppBackgrounded() {
        foreground = false
        foregroundSession++
        cancelWeatherLookup()
        interruptProvision()
        stopPolling()
        // A reconnect can itself be waiting for Android's pairing dialog.
        // resetSession cancels the backoff when no lease applies.
        backgroundDisconnectPending = false
        when {
            client.pairingInProgress || pairing.state.value.retainService ->
                backgroundDisconnectPending = !state.value.keepConnected
            state.value.keepConnected -> Unit
            else -> resetSession()
        }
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
                discovered.forEach { if (!it.bonded) invalidatePairingPreferences(it.address) }
                val preferredAddress = preferredDeviceStore.device?.address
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
        val candidate = state.value.knownDevices[deviceKey(address)]?.candidate
        val saved = preferredDeviceStore.device?.takeIf { it.address.equals(address, ignoreCase = true) }
        val target = candidate?.address ?: saved?.address ?: run {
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
        // Other pages can offer a manual retry while the keep-connected timer is running.
        if (isSelectedAddress(target) && state.value.keepConnected && state.value.reconnecting) return
        if (mutableState.value.busy || connectionJob?.isActive == true) {
            update { copy(error = "当前正在连接或配对，请稍候") }
            return
        }
        if (mutableState.value.connected &&
            activeConnection?.address.equals(target, ignoreCase = true)
        ) {
            update { copy(connectionPhase = DeviceConnectionPhase.CONNECTED, error = null) }
            return
        }
        val current = mutableState.value.selectedDeviceAddress
        if (current != null && !current.equals(target, ignoreCase = true)) {
            resetSession()
        }
        manuallyDisconnected = false
        interruptedWeatherWrite = null
        pairing.reset()
        update {
            copy(
                bondReplacementInProgress = false,
                pairing = this@DeviceLinkSessionEngine.pairing.state.value,
                recoveryError = null,
            )
        }
        showDevice(target)
        update { copy(connectionPhase = DeviceConnectionPhase.DEVICE_SELECTED, error = null) }
        connectAddress(target, requireBond = saved != null)
    }

    override fun connectSelected() {
        val address = mutableState.value.selectedDeviceAddress ?: run {
            update { copy(error = "请先选择一台 Device Link v1 设备") }
            return
        }
        connect(address)
    }

    override fun disconnect() {
        manuallyDisconnected = true
        backgroundDisconnectPending = false
        update { copy(keepConnected = false) }
        resetSession()
    }

    override fun setKeepConnected(enabled: Boolean) {
        if (enabled && !hasCurrentPairing()) {
            update { copy(error = "设备连接并完成同步后才能开启后台保持连接") }
            return
        }
        val address = state.value.selectedDeviceAddress ?: return
        if (enabled && !canPostNotifications()) return
        preferredDeviceStore.setKeepConnected(retentionKey(address), enabled)
        update { copy(keepConnected = enabled, recoveryError = if (enabled) recoveryError else null) }
        if (!enabled) {
            cancelReconnect()
            if (!foreground) resetSession()
        }
    }

    private fun liveBindingId(): String? =
        client.streamEndpoint?.network?.snapshots?.value?.binding?.toString()

    private fun savedDevice(address: String): PreferredDevice? =
        preferredDeviceStore.device?.takeIf { it.address.equals(address, ignoreCase = true) }

    // The live endpoint may already be gone when the disconnect event arrives.
    private fun retentionKey(address: String): String =
        savedDevice(address)?.bindingId ?: deviceKey(address)

    private fun keepConnectedPreferred(address: String): Boolean =
        preferredDeviceStore.keepConnected(retentionKey(address))

    private fun clearRetention(address: String) {
        preferredDeviceStore.setKeepConnected(retentionKey(address), false)
    }

    private fun restoreKeepConnected(address: String): Boolean =
        !client.pairingInProgress && authenticatedRevision == client.pairingRevision &&
            canPostNotifications() && keepConnectedPreferred(address)

    private fun saveSynchronizedDevice(address: String, binding: String?) {
        val key = deviceKey(address)
        if (binding != null && preferredDeviceStore.keepConnected(key)) {
            preferredDeviceStore.setKeepConnected(binding, true)
            preferredDeviceStore.setKeepConnected(key, false)
        }
        preferredDeviceStore.device = PreferredDevice(address, state.value.selectedDeviceName, binding)
    }

    fun onRetentionDenied() {
        backgroundDisconnectPending = false
        update { copy(keepConnected = false) }
        if (!foreground || pairing.state.value.retainService) {
            resetSession()
        } else {
            cancelReconnect()
        }
    }

    fun revalidateNotificationPermission() {
        if (state.value.keepConnected && !canPostNotifications()) onRetentionDenied()
    }

    private fun hasCurrentPairing(): Boolean = sessionSynced && state.value.canControlDevice &&
        !client.pairingInProgress && authenticatedRevision == client.pairingRevision

    override fun setWeatherSharing(address: String, enabled: Boolean) {
        if (!isSelectedAddress(address) || enabled && (!foreground || !hasCurrentPairing())) return
        val previous = state.value.weatherSharing
        val choice = when {
            enabled && weather.permissionGranted -> WeatherSharing.ON
            previous == WeatherSharing.OFF -> return
            // The device can retain coordinates across an App data reset.
            else -> WeatherSharing.CLEAR_PENDING
        }
        if (choice == previous) return
        cancelWeatherLookup()
        weather.save(deviceKey(address), choice)
        update { copy(weatherSharing = choice, weatherUpdate = WeatherUpdate.IDLE) }
        syncWeather()
    }

    override fun retryWeather() {
        if (!foreground || !state.value.connected || state.value.weatherUpdate == WeatherUpdate.SYNCING) return
        update { copy(weatherUpdate = WeatherUpdate.IDLE) }
        syncWeather()
    }

    private fun invalidatePairingPreferences(address: String) {
        clearRetention(address)
        val key = deviceKey(address)
        if (weather.sharing(key) != WeatherSharing.ON) return
        weather.save(key, WeatherSharing.ASK)
        if (isSelectedAddress(address)) {
            cancelWeatherLookup()
            update { copy(weatherSharing = WeatherSharing.ASK, weatherUpdate = WeatherUpdate.IDLE) }
        }
    }

    private fun cancelWeatherLookup() {
        pendingWeather?.cancel() ?: return
        pendingWeather = null
        update { copy(weatherUpdate = WeatherUpdate.IDLE) }
    }

    private fun syncWeather() {
        val identity = activeConnection ?: return
        val snapshot = state.value
        if (!foreground || !hasCurrentPairing() || snapshot.weatherUpdate != WeatherUpdate.IDLE) return
        val choice = snapshot.weatherSharing
        if (choice != WeatherSharing.ON && choice != WeatherSharing.CLEAR_PENDING) return
        val revision = ++weatherRevision
        update { copy(weatherUpdate = WeatherUpdate.SYNCING) }
        pendingWeather = scope.launch(start = CoroutineStart.LAZY) {
            val fix = if (choice == WeatherSharing.ON) weather.current() else null
            // A fix can take seconds. Only serialize the actual command with Wi-Fi work.
            sessionWorkMutex.withLock {
                connectionMutex.withLock {
                    // Let a write already on the air finish before applying another choice.
                    pendingWeather = null
                    sendWeather(identity, choice, fix, revision)
                }
            }
        }
        pendingWeather?.start()
    }

    private suspend fun sendWeather(
        identity: V1ConnectionIdentity,
        choice: WeatherSharing,
        fix: WeatherCoordinates?,
        revision: Long,
    ) {
        val session = foregroundSession
        fun current() = identity == activeConnection && choice == state.value.weatherSharing && revision == weatherRevision
        if (!foreground || !sessionSynced || !current()) return
        if (choice == WeatherSharing.ON && !weather.permissionGranted) {
            setWeatherSharing(identity.address, false)
            return
        }
        if (choice == WeatherSharing.ON && fix == null) {
            update { copy(weatherUpdate = WeatherUpdate.NO_FIX) }
            return
        }
        fun beforeWrite() {
            if (!current() || !foreground || session != foregroundSession || !hasCurrentPairing()) throw V1WriteSkipped()
            if (choice == WeatherSharing.ON && !weather.permissionGranted) {
                setWeatherSharing(identity.address, false)
                throw V1WriteSkipped()
            }
        }
        try {
            if (fix == null) client.clearWeatherLocation(::beforeWrite)
            else client.setWeatherLocation(fix.latitudeE2, fix.longitudeE2, ::beforeWrite)
        } catch (_: V1WriteSkipped) {
            if (current()) {
                update { copy(weatherUpdate = WeatherUpdate.IDLE) }
                if (session != foregroundSession || choice == WeatherSharing.CLEAR_PENDING) syncWeather()
            }
            return
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: V1RemoteException) {
            if (current()) update { copy(weatherUpdate = WeatherUpdate.FAILED) }
            return
        } catch (missing: MissingBondException) {
            if (identity == activeConnection) {
                recordMissingBond(identity.address, missing)
                retireConnection(identity)
                invalidateConnection(missing.message.orEmpty(), retry = false)
            }
            return
        } catch (_: Exception) {
            if (identity == activeConnection) {
                interruptedWeatherWrite = choice
                retireConnection(identity)
                val keepAlive = keepAliveActive(identity.address)
                val retry = canReconnectNow(identity.address) && (foreground || keepAlive)
                invalidateConnection(
                    "天气位置同步时连接中断",
                    retry = retry,
                    recovering = retry && reconnectJob?.isActive != true,
                )
                if (retry) {
                    scheduleReconnect(identity.address, "天气位置同步中断", immediate = keepAlive, keepAlive = keepAlive)
                }
            }
            return
        }
        if (!current()) return
        if (choice == WeatherSharing.CLEAR_PENDING) {
            weather.save(deviceKey(identity.address), WeatherSharing.OFF)
            update { copy(weatherSharing = WeatherSharing.OFF, weatherUpdate = WeatherUpdate.IDLE) }
        } else {
            update { copy(weatherUpdate = WeatherUpdate.SYNCED) }
        }
    }

    override fun selectDevice(address: String) {
        val candidate = mutableState.value.devices.firstOrNull {
            it.address.equals(address, ignoreCase = true)
        } ?: mutableState.value.knownDevices[deviceKey(address)]?.candidate ?: return
        val current = mutableState.value.selectedDeviceAddress
        if (current != null && !current.equals(candidate.address, ignoreCase = true)) {
            resetSession()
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
        state.value.selectedDeviceAddress?.let { clearRetention(it) }
        pairing.reset()
        if (preferredDeviceStore.device?.address?.let(::isSelectedAddress) == true) {
            preferredDeviceStore.device = null
        }
        if (state.value.weatherSharing == WeatherSharing.ON) {
            state.value.selectedDeviceAddress?.let { weather.save(deviceKey(it), WeatherSharing.CLEAR_PENDING) }
        }
        val replacingDeviceKey = mutableState.value.selectedDeviceAddress?.let(::deviceKey)
        if (replacingDeviceKey != null) deviceStates.remove(replacingDeviceKey)
        update {
            copy(
                bondReplacementInProgress = true,
                keepConnected = false,
                selectedDeviceAddress = null,
                selectedDeviceName = null,
                weatherSharing = WeatherSharing.OFF,
                weatherUpdate = WeatherUpdate.IDLE,
                recoveryError = null,
                scanPhase = DeviceScanPhase.IDLE,
                devices = emptyList(),
                knownDevices = replacingDeviceKey?.let { knownDevices - it } ?: knownDevices,
                connected = false,
                connectionPhase = DeviceConnectionPhase.IDLE,
                info = null,
                wifi = null,
                operation = null,
                pendingOperationId = null,
                recoveryRequired = false,
                lastScan = null,
                lastOperation = null,
                wifiSelection = WifiNetworkSelectionState(),
                pairing = this@DeviceLinkSessionEngine.pairing.state.value,
                error = null,
            )
        }
        resetSession()
    }

    override fun refresh() = runCommand("GET_STATUS") { client.getStatus() }
    override fun startWifiScan() {
        val address = mutableState.value.selectedDeviceAddress
        if (address == null || !hasCurrentPairing()) {
            update { copy(error = "请先选择并连接一台 Device Link v1 设备") }
            return
        }
        if (mutableState.value.busy || slotOccupied() || mutableState.value.wifiSelection.phase == WifiScanPhase.SCANNING) {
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
        ) { client.scan(it) }
    }

    override fun selectWifiNetwork(ssid: String, security: WifiSecurity) {
        val snapshot = state.value
        val address = snapshot.selectedDeviceAddress ?: return
        if (!hasCurrentPairing() || !snapshot.canStartWifi || snapshot.wifiSelection.phase != WifiScanPhase.COMPLETE) return
        val network = snapshot.wifiSelection.networks.firstOrNull {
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

    override fun connectWifi() = runCommand("CONNECT", block = client::connectWifi)
    override fun disconnectWifi() = runCommand("DISCONNECT", block = client::disconnectWifi)
    override fun forget() = runCommand("FORGET", block = client::forget)
    override fun getOperation() = startRecovery(query = true)

    override fun ackOperation(operationId: Long) {
        val record = state.value.operation ?: return
        if (record.operationId == operationId && record.phase != OperationPhase.ACTIVE) {
            startRecovery(query = false)
        }
    }

    override fun dismissProvision() {
        if (state.value.provisioning?.running != true) update { copy(provisioning = null) }
    }

    private fun interruptProvision() {
        val progress = state.value.provisioning ?: return
        if (progress.running) update { copy(provisioning = progress.copy(stage = ProvisionStage.INTERRUPTED)) }
    }

    override fun provisionWifi(ssid: String, password: String, security: WifiSecurity, allowDisconnect: Boolean): Boolean {
        val snapshot = state.value
        if (!foreground || !hasCurrentPairing() || !snapshot.hostReady || !snapshot.canStartWifi) return false
        if (snapshot.wifi?.state == WifiState.CONNECTED && !allowDisconnect) return false
        val validation = validateWifiCredentials(ssid, password, security)
        if (!validation.valid) {
            update {
                copy(error = validation.ssidError ?: validation.passwordError)
            }
            return false
        }
        val progress = WifiProvision(ssid, ProvisionStage.SAVING, switching = allowDisconnect, security = security)
        update { copy(provisioning = progress) }
        val ssidBytes = ssid.encodeToByteArray()
        val passwordBytes = if (security == WifiSecurity.OPEN) ByteArray(0) else password.encodeToByteArray()
        runCommand(
            name = "SET_CREDENTIALS",
            progress = progress,
            cleanup = {
                ssidBytes.fill(0)
                passwordBytes.fill(0)
            },
        ) { client.setCredentials(ssidBytes, passwordBytes, security, it) }
        return true
    }

    override fun clearError() = update { copy(error = null, wifiProblem = null) }

    override fun testStream() {
        if (!BuildConfig.DEBUG || !state.value.canControlDevice) return
        val endpoint = client.streamEndpoint ?: return
        if (!endpoint.info.supports(StreamPurpose.DIAGNOSTICS)) return
        if (streamTest?.isActive == true) {
            streamTest?.cancel()
            return
        }
        streamTest = scope.launch {
            val results = mutableListOf<String>()
            fun report(line: String) {
                if (client.streamEndpoint === endpoint) {
                    update { copy(streamReport = (results + line).joinToString("\n")) }
                }
            }
            update { copy(streamTestRunning = true, streamReport = "正在打开数据通道") }
            try {
                for (probe in Probe.entries) {
                    val size = if (probe == Probe.ECHO) 4097 else BENCHMARK_BYTES
                    val result = endpoint.measure(probe, size, progress = ::report)
                    results += result.summary()
                    report("可用内部 RAM ${result.freeInternal} B · 最低 ${result.minimumInternal} B")
                    delay(300)
                }
            } catch (cancelled: CancellationException) {
                report("已停止")
                throw cancelled
            } catch (error: Exception) {
                report("检测失败 · ${error.javaClass.simpleName}")
            } finally {
                if (client.streamEndpoint === endpoint) update { copy(streamTestRunning = false) }
            }
        }
    }

    // Service destruction and terminal stream failure share this main-thread cleanup.
    override fun close() {
        if (!scope.isActive) return
        scope.cancel()
        cancelSessionJobs()
        client.close()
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
                    // GATT readiness precedes the initial protocol snapshot.
                    if (!sessionSynced) update { copy(connectionPhase = DeviceConnectionPhase.CONNECTING) }
                }
            }
            is V1TransportEvent.Disconnected -> handleDisconnected(event)
            is V1TransportEvent.Authenticated -> {
                if (isCurrentOrSelected(event.connection)) {
                    authenticatedRevision = event.revision
                    val finishedPairing = pairing.state.value.phase == V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION
                    // Keep the system pairing lease until the initial snapshot is confirmed.
                    pairing.authenticated(retainUntilSync = !sessionSynced && pairing.state.value.retainService)
                    update {
                        copy(
                            pairing = this@DeviceLinkSessionEngine.pairing.state.value,
                            keepConnected = keepConnected || (finishedPairing && connected && sessionSynced &&
                                foreground && restoreKeepConnected(event.connection.address)),
                            streamInfo = if (sessionSynced) client.streamEndpoint?.info else null,
                            connectionPhase = if (sessionSynced) DeviceConnectionPhase.CONNECTED
                                else DeviceConnectionPhase.CONNECTING,
                        )
                    }
                    if (backgroundDisconnectPending && !foreground && sessionSynced && activeConnection == event.connection) {
                        backgroundDisconnectPending = false
                        resetSession()
                    } else if (sessionSynced) syncWeather()
                }
            }
            is V1TransportEvent.PairingRequired -> {
                if (acceptGeneration(event.connection)) invalidatePairingPreferences(event.connection.address)
                if (isCurrentOrSelected(event.connection)) {
                    if (!foreground && (state.value.keepConnected || reconnectJob?.isActive == true)) {
                        resetSession()
                        return
                    }
                    if (pairing.state.value.phase != V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION) {
                        pairing.systemPairingStarted()
                        interruptProvision()
                        updateDeviceState(event.connection.address) { resetSelection() }
                    }
                    update {
                        copy(
                            pairing = this@DeviceLinkSessionEngine.pairing.state.value,
                            connectionPhase = DeviceConnectionPhase.WAITING_FOR_SYSTEM_CONFIRMATION,
                        )
                    }
                }
            }
            is V1TransportEvent.PairingFailed -> {
                if (acceptGeneration(event.connection) &&
                    (event.reason == V1PairingFailureReason.STALE_BOND || event.reason == V1PairingFailureReason.SYSTEM_REJECTED)
                ) invalidatePairingPreferences(event.connection.address)
                if (isCurrentOrSelected(event.connection)) {
                    pairing.failed(event.reason, event.message)
                    interruptProvision()
                    updateDeviceState(event.connection.address) { resetSelection() }
                    update {
                        copy(
                            keepConnected = false,
                            pairing = this@DeviceLinkSessionEngine.pairing.state.value,
                            connectionPhase = DeviceConnectionPhase.FAILED,
                            error = event.message,
                        )
                    }
                    if (backgroundDisconnectPending && !foreground) {
                        backgroundDisconnectPending = false
                        resetSession()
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
        // A disconnect notification may arrive before the exchange throws.
        val lostWrite = state.value.weatherUpdate == WeatherUpdate.SYNCING && pendingWeather == null
        if (lostWrite) interruptedWeatherWrite = state.value.weatherSharing
        cancelWeatherLookup()
        interruptProvision()
        activeConnection = null
        sessionSynced = false
        stopPolling()
        // A reconnect attempt tears its own connection down through the client; a requested
        // disconnect for that attempt must keep the retry loop alive.
        val attemptTeardown = event.reason == V1DisconnectReason.REQUESTED &&
            reconnectJob?.isActive == true && state.value.keepConnected && !manuallyDisconnected
        val allowed = event.reason in AUTO_RECONNECT_REASONS ||
            (event.reason == V1DisconnectReason.REQUESTED && (lostWrite || attemptTeardown))
        val keepAlive = keepAliveActive(address)
        val retry = !pairingHadFailed && !pairingActive && allowed &&
            (keepAlive || foregroundRecoveryEligible(address))
        val startReconnect = retry && reconnectJob?.isActive != true
        val reason = disconnectReasonText(event.reason)
        updateDeviceState(address) { endConnection() }
        if (pairing.state.value.phase != V1PairingPhase.FAILED) pairing.reset()
        // Keep the retry decision and the recovering flag in one emission so observers never see
        // a failed keep-connected session between disconnect and recovery.
        update {
            copy(
                connected = false,
                reconnecting = reconnecting || startReconnect,
                keepConnected = retry && keepAlive,
                connectionPhase = if (event.reason == V1DisconnectReason.REQUESTED) {
                    DeviceConnectionPhase.IDLE
                } else DeviceConnectionPhase.FAILED,
                pairing = this@DeviceLinkSessionEngine.pairing.state.value,
                info = null,
                wifi = null,
                operation = null,
                error = if (retry && !keepAlive) "BLE 连接已断开（$reason）" else error,
            )
        }
        if (retry) scheduleReconnect(address, reason, immediate = keepAlive, keepAlive = keepAlive)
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
            is ScanCompleteResult -> receiveTerminal(event.connection, V1OperationRecord(
                decoded.operationId, Operation.SCAN, terminalPhase(decoded.failure), decoded.failure, decoded.networks,
            ))
            is OperationCompleteResult -> receiveTerminal(event.connection, V1OperationRecord(
                decoded.operationId, decoded.operation, terminalPhase(decoded.failure), decoded.failure, emptyList(),
            ))
        }
    }

    private fun terminalPhase(failure: WifiFailure) =
        if (failure == WifiFailure.NONE) OperationPhase.SUCCEEDED else OperationPhase.FAILED

    private fun canReconnectNow(address: String): Boolean =
        isSelectedAddress(address) && state.value.hostReady && !state.value.bondReplacementInProgress &&
            !manuallyDisconnected && !state.value.sessionUnavailable && !client.pairingInProgress &&
            pairing.state.value.phase != V1PairingPhase.FAILED &&
            pairing.state.value.phase != V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION

    private fun keepAliveActive(address: String): Boolean =
        state.value.keepConnected && canPostNotifications() && keepConnectedPreferred(address)

    private fun keepAliveEligible(address: String): Boolean =
        canReconnectNow(address) && keepAliveActive(address)

    private fun foregroundRecoveryEligible(address: String): Boolean =
        foreground && canReconnectNow(address)

    private fun invalidateConnection(message: String, retry: Boolean, recovering: Boolean = false) {
        backgroundDisconnectPending = false
        if (pairing.state.value.phase != V1PairingPhase.FAILED) pairing.reset()
        cancelWeatherLookup()
        stopPolling()
        interruptProvision()
        sessionSynced = false
        activeConnection = null
        state.value.selectedDeviceAddress?.let { address -> updateDeviceState(address) { endConnection() } }
        update {
            copy(
                connected = false,
                connectionPhase = DeviceConnectionPhase.FAILED,
                pairing = this@DeviceLinkSessionEngine.pairing.state.value,
                info = null,
                wifi = null,
                keepConnected = keepConnected && retry,
                reconnecting = this.reconnecting || recovering,
                error = message,
            )
        }
    }

    private fun invalidateAndReconnect(connection: V1ConnectionIdentity, message: String) {
        val keepAlive = keepAliveActive(connection.address)
        val retry = canReconnectNow(connection.address) && (foreground || keepAlive)
        val startReconnect = retry && reconnectJob?.isActive != true
        retireConnection(connection)
        invalidateConnection(message, retry, recovering = startReconnect)
        scheduleTeardown("Device Link 断开清理失败")
        if (retry) scheduleReconnect(connection.address, message, immediate = keepAlive, keepAlive = keepAlive)
    }

    private fun scheduleTeardown(errorMessage: String) {
        val previousTeardown = teardownJob
        teardownJob = scope.launch {
            previousTeardown?.join()
            try {
                connectionMutex.withLock { client.disconnect() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                update {
                    copy(error = this.error ?: "$errorMessage：${error.message ?: "未知错误"}")
                }
            }
        }
    }

    private fun connectAddress(address: String, requireBond: Boolean) {
        if (!foreground || !mutableState.value.hostReady || connectionJob?.isActive == true) return
        cancelReconnect()
        val job = launchSession {
            beginWork("CONNECT_DEVICE")
            update { copy(connectionPhase = DeviceConnectionPhase.CONNECTING, error = null) }
            try {
                sessionWorkMutex.withLock {
                    teardownJob?.join()
                    connectAndSynchronize(address, requireBond)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                update {
                    copy(
                        keepConnected = false,
                        connectionPhase = DeviceConnectionPhase.FAILED,
                        error = error.message ?: "Device Link 连接失败",
                    )
                }
            } finally {
                endWork()
                if (connectionJob === currentCoroutineContext()[Job]) connectionJob = null
            }
        }
        if (job.isActive) connectionJob = job
    }

    private suspend fun connectAndSynchronize(address: String, requireBond: Boolean): Boolean =
        connectionMutex.withLock {
            showDevice(address)
            update { copy(error = null, wifiProblem = null) }
            try {
                synchronizeLink(address, requireBond)
            } finally {
                if (!sessionSynced && pairing.state.value.retainService) {
                    pairing.reset()
                    update { copy(pairing = this@DeviceLinkSessionEngine.pairing.state.value) }
                }
            }
        }

    private fun recordMissingBond(address: String, missing: MissingBondException) {
        invalidatePairingPreferences(address)
        pairing.failed(V1PairingFailureReason.STALE_BOND, missing.message.orEmpty())
        update { copy(pairing = this@DeviceLinkSessionEngine.pairing.state.value, error = missing.message) }
    }

    private suspend fun synchronizeLink(address: String, requireBond: Boolean): Boolean {
        authenticatedRevision = 0L
        val identity = try {
            client.connect(address, requireBond)
        } catch (missing: MissingBondException) {
            recordMissingBond(address, missing)
            throw missing
        }
        rememberGeneration(identity)
        if (isRetired(identity)) {
            client.disconnect()
            throw V1BleException("BLE 连接在初始化完成前已断开")
        }
        activeConnection = identity
        try {
            val savedBinding = savedDevice(address)?.bindingId
            val currentBinding = liveBindingId()
            if (state.value.reconnecting && savedBinding != null && savedBinding != currentBinding) {
                if (currentBinding == null) throw V1BleException("暂时无法确认设备绑定")
                update { copy(keepConnected = false, error = "设备绑定已变化，请重新连接设备") }
                clearFailedConnection(identity)
                return false
            }
            var revision = terminalRevision
            val result = client.syncAfterConnect { record ->
                if (activeConnection == identity && terminalRevision == revision) applyOperation(identity, record)
                revision = terminalRevision
            }
            when (result) {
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
                    return false
                }
                is V1SyncResult.Ready -> {
                    if (activeConnection != identity || isRetired(identity)) {
                        throw V1BleException("同步期间连接已断开")
                    }
                    val snapshot = result.snapshot
                    update { copy(info = snapshot.info, wifi = snapshot.wifi) }
                    sessionSynced = true
                    if (state.value.operationPhase == DeviceOperationPhase.ACTIVE) scheduleQuery(identity)
                    confirmTerminal(identity, refresh = terminalRevision != revision)
                    if (activeConnection != identity || isRetired(identity)) {
                        throw V1BleException("同步期间连接已断开")
                    }
                    saveSynchronizedDevice(address, currentBinding)
                    val confirming = pairing.state.value.phase == V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION
                    if (!confirming) pairing.authenticated()
                    if (!confirming && backgroundDisconnectPending && !foreground) {
                        backgroundDisconnectPending = false
                        resetSession()
                        return false
                    }
                    update {
                        copy(
                            connected = true,
                            keepConnected = !confirming && restoreKeepConnected(address),
                            streamInfo = client.streamEndpoint?.info,
                            streamTestRunning = false,
                            streamReport = null,
                            pairing = this@DeviceLinkSessionEngine.pairing.state.value,
                            connectionPhase = if (confirming) DeviceConnectionPhase.WAITING_FOR_SYSTEM_CONFIRMATION
                                else DeviceConnectionPhase.CONNECTED,
                            weatherUpdate = if (weatherSharing == interruptedWeatherWrite) WeatherUpdate.FAILED
                                else WeatherUpdate.IDLE,
                        )
                    }
                    interruptedWeatherWrite = null
                    syncWeather()
                }
            }
            return true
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
        if (activeConnection != identity) return
        interruptProvision()
        activeConnection = null
        sessionSynced = false
        stopPolling()
        updateDeviceState(identity.address) { endConnection() }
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

    private fun runCommand(
        name: String,
        progress: WifiProvision? = null,
        cleanup: () -> Unit = {},
        failure: (Throwable) -> Unit = {},
        cancelled: () -> Unit = {},
        rejected: () -> Unit = {},
        block: suspend (beforeWrite: () -> Unit) -> Any?,
    ) {
        if (name != "GET_STATUS" && (!hasCurrentPairing() || progress == null && state.value.provisioning?.running == true)) {
            cleanup()
            rejected()
            return
        }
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
            update { copy(error = "请先在设备页连接设备，再执行 $name") }
            return
        }
        val identity = activeConnection ?: return cleanup()
        val session = foregroundSession
        val authorization = state.value.pairing.authorizationId
        fun beforeWrite() {
            if (activeConnection != identity || !foreground || session != foregroundSession ||
                !hasCurrentPairing() || authorization != state.value.pairing.authorizationId
            ) {
                throw V1WriteSkipped()
            }
            if (progress != null) {
                val snapshot = state.value
                if (snapshot.provisioning !== progress) throw V1WriteSkipped()
                if (!progress.canSend(snapshot.wifi)) {
                    if (progress.stage == ProvisionStage.SAVING && snapshot.wifi?.state == WifiState.CONNECTED) {
                        update { copy(provisioning = progress.copy(stage = ProvisionStage.CONFIRM_SWITCH)) }
                    }
                    throw V1WriteSkipped()
                }
            }
            if (slotOccupied()) {
                update { copy(error = "请先查询并完成上一项操作") }
                throw V1WriteSkipped()
            }
        }
        launchSession {
            val recovery = recoveryWork
            if (!tryBeginWork(name, allowBusy = recovery?.isActive == true)) {
                cleanup()
                rejected()
                if (progress != null) interruptProvision()
                update { copy(error = "当前已有操作正在执行，请稍候") }
                return@launchSession
            }
            try {
                recovery?.join()
                sessionWorkMutex.withLock {
                    connectionMutex.withLock {
                        if (activeConnection != identity || !sessionSynced || !foreground) {
                            rejected()
                            return@launchSession
                        }
                        val revision = terminalRevision
                        val result = block(::beforeWrite)
                        if (activeConnection != identity) return@launchSession
                        if (result is Long && progress != null && state.value.provisioning == progress) {
                            update { copy(provisioning = progress.copy(operationId = result)) }
                        }
                        when (result) {
                            is V1WifiStatus -> update { copy(wifi = result) }
                            is Long -> if (revision == terminalRevision) {
                                updateDeviceState(identity.address) { copy(pendingOperationId = result) }
                                scheduleQuery(identity, accepted = true)
                            }
                        }
                    }
                }
            } catch (_: V1WriteSkipped) {
                if (activeConnection == identity) rejected()
            } catch (error: CancellationException) {
                cancelled()
                throw error
            } catch (error: V1RemoteException) {
                if (name != "GET_STATUS" && error.status == V1Status.BUSY && activeConnection == identity) {
                    rejected()
                    updateDeviceState(identity.address) { copy(recoveryRequired = true) }
                    startRecovery(query = true)
                    return@launchSession
                }
                failure(error)
                update {
                    val failed = if (progress != null && provisioning == progress) {
                        progress.copy(stage = ProvisionStage.FAILED, rejection = error.status)
                    } else provisioning
                    copy(error = "$name：${statusText(error.status)}", provisioning = failed,
                        wifiProblem = WifiProblem.Rejected(Operation.entries.find { it.wireValue == error.opcode }, error.status))
                }
            } catch (error: Throwable) {
                failure(error)
                update { copy(error = "$name：${error.message ?: "执行失败"}", wifiProblem = WifiProblem.Interrupted) }
            } finally {
                if (progress != null && state.value.provisioning == progress) interruptProvision()
                cleanup()
                endWork()
            }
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
            copy(wifiSelection = wifiSelection.interruptScan())
        }
    }

    private fun slotOccupied() = state.value.operationPhase != DeviceOperationPhase.IDLE

    private fun stopPolling() {
        recoveryTimer?.cancel()
        recoveryTimer = null
        recoveryDeadline = 0L
        pollAttempt = 0
    }

    // Only the delay is cancelled on backgrounding. Cancelling an exchange retires GATT.
    private fun scheduleQuery(identity: V1ConnectionIdentity, accepted: Boolean = false) {
        if (!foreground || activeConnection != identity || !sessionSynced) return
        recoveryTimer?.cancel()
        val now = elapsedMillis()
        if (recoveryDeadline == 0L) recoveryDeadline = now + RECOVERY_WINDOW_MILLIS
        val wait = if (accepted) 5_000L else when (pollAttempt++) {
            0 -> 1_000L
            1 -> 2_000L
            else -> 5_000L
        }
        recoveryTimer = launchSession {
            delay(minOf(wait, recoveryDeadline - now))
            recoveryTimer = null
            if (activeConnection != identity || !foreground) return@launchSession
            if (elapsedMillis() >= recoveryDeadline) {
                requireRecovery(identity, "设备操作尚未确认，请重新查询操作")
            } else {
                startRecovery(query = true, automatic = true)
            }
        }
    }

    private fun requireRecovery(identity: V1ConnectionIdentity, message: String) {
        if (activeConnection != identity) return
        stopPolling()
        updateDeviceState(identity.address) { copy(recoveryRequired = true) }
        update { copy(error = message) }
    }

    /** Merge manual queries, timeout queries and indications for this connection. */
    private fun startRecovery(query: Boolean, automatic: Boolean = false) {
        val identity = activeConnection ?: return
        if (!foreground || !sessionSynced || !state.value.hostReady || recoveryWork?.isActive == true) return
        if (!automatic && query) stopPolling()
        val work = scope.launch(start = CoroutineStart.LAZY) {
            beginWork(if (query) "GET_OPERATION" else "GET_STATUS")
            try {
                sessionWorkMutex.withLock {
                    connectionMutex.withLock {
                        if (!foreground || activeConnection != identity || !sessionSynced) return@launch
                        if (query && state.value.operationPhase != DeviceOperationPhase.TERMINAL_PENDING_ACK) {
                            val revision = terminalRevision
                            val record = client.getOperation()
                            if (activeConnection != identity) return@launch
                            if (revision == terminalRevision) {
                                val missing = record == null && slotOccupied()
                                // Resume the query on return so a stale SCANNING status cannot block new work.
                                if (missing && !foreground) return@launch
                                applyOperation(identity, record)
                                if (missing) refreshStatus(identity)
                            }
                        }
                        confirmTerminal(identity, refresh = true)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                requireRecovery(identity, "操作记录同步失败：${error.message ?: "未知错误"}")
            } finally {
                endWork()
            }
        }
        recoveryWork = work
        sessionJobs += work
        work.invokeOnCompletion {
            sessionJobs -= work
            if (recoveryWork === work) recoveryWork = null
        }
        work.start()
    }

    private fun applyOperation(identity: V1ConnectionIdentity, record: V1OperationRecord?) {
        when {
            record == null -> {
                stopPolling()
                interruptProvision()
                updateDeviceState(identity.address) { clearSlot() }
            }
            record.phase == OperationPhase.ACTIVE -> {
                updateDeviceState(identity.address) { active(record) }
                scheduleQuery(identity)
            }
            else -> saveTerminal(identity, record, current = true)
        }
    }

    private fun receiveTerminal(identity: V1ConnectionIdentity, record: V1OperationRecord) {
        val current = identity == activeConnection && !isRetired(identity)
        if (!current) {
            val key = deviceKey(identity.address)
            if (key !in deviceStates || latestGenerationByAddress[key] != identity.generation) return
        } else {
            if (lastAcknowledged == TerminalKey(identity, record.operationId)) return
            val expected = state.value.operation?.operationId ?: state.value.pendingOperationId
            if (expected != null && expected != record.operationId) return
            if (state.value.operation == record) return
        }
        saveTerminal(identity, record, current)
        if (current) startRecovery(query = false)
    }

    private fun saveTerminal(identity: V1ConnectionIdentity, record: V1OperationRecord, current: Boolean) {
        if (current) {
            // BUSY on ACK must still count against the original recovery window.
            recoveryTimer?.cancel()
            recoveryTimer = null
            terminalRevision++
        }
        updateDeviceState(identity.address) {
            terminal(record, identity.generation, current, System.currentTimeMillis())
        }
    }

    private suspend fun refreshStatus(identity: V1ConnectionIdentity) {
        val status = client.getStatus()
        if (activeConnection == identity) update { copy(wifi = status) }
    }

    private suspend fun confirmTerminal(identity: V1ConnectionIdentity, refresh: Boolean) {
        val record = state.value.operation ?: return
        if (!foreground || record.phase == OperationPhase.ACTIVE || activeConnection != identity) return
        try {
            if (refresh) refreshStatus(identity)
            if (!foreground || activeConnection != identity || state.value.operation != record) return
            update { copy(lastCommand = "ACK_OPERATION") }
            val acknowledged = client.ackOperation(record.operationId) {
                if (!foreground || activeConnection != identity || state.value.operation != record) throw V1WriteSkipped()
            }
            if (activeConnection != identity || state.value.operation != record) return
            stopPolling()
            updateDeviceState(identity.address) { clearSlot() }
            if (!acknowledged) {
                interruptProvision()
                return
            }
            lastAcknowledged = TerminalKey(identity, record.operationId)
            if (record.phase == OperationPhase.FAILED && state.value.provisioning == null) {
                update { copy(wifiProblem = WifiProblem.Failed(record.operation, record.failure)) }
            }
            val current = state.value.provisioning ?: return
            if (!current.running || !foreground) return
            if (!hasCurrentPairing()) {
                interruptProvision()
                return
            }
            val next = current.acknowledged(record, state.value.wifi)
            update { copy(provisioning = next) }
            // The next command waits for this recovery job to release both locks.
            when (next.stage) {
                ProvisionStage.DISCONNECTING -> runCommand("DISCONNECT", next, block = client::disconnectWifi)
                ProvisionStage.CONNECTING -> runCommand("CONNECT", next, block = client::connectWifi)
                else -> Unit
            }
        } catch (_: V1WriteSkipped) {
            return
        } catch (error: V1RemoteException) {
            if (activeConnection != identity) return
            if (error.opcode == V1Contract.ACK_OPERATION && error.status == V1Status.BUSY) {
                updateDeviceState(identity.address) { copy(operation = null, pendingOperationId = record.operationId) }
                scheduleQuery(identity)
            } else {
                requireRecovery(identity, "终态操作 ${record.operationId} 同步失败：${error.message ?: "未知错误"}")
            }
        }
    }

    private fun stopKeepAlive(address: String) {
        if (!isSelectedAddress(address)) return
        val current = state.value
        if (current.bondReplacementInProgress || manuallyDisconnected || current.sessionUnavailable) return
        if (!current.hostReady && hostPermissionGranted && current.keepConnected) return
        // A path that already cleared keepConnected may have left the phase in CONNECTING;
        // finalize it here so the UI never stays stuck on a connecting state.
        val phase = if (!current.connected && current.connectionPhase == DeviceConnectionPhase.CONNECTING) {
            DeviceConnectionPhase.FAILED
        } else {
            current.connectionPhase
        }
        update {
            copy(
                keepConnected = false,
                reconnecting = false,
                connectionPhase = phase,
                recoveryError = null,
            )
        }
    }

    /**
     * Starts one reconnect task when none is active and the session still qualifies.
     * Callers that just transitioned state set `reconnecting` in that same emission;
     * if eligibility was lost in the meantime the flag is cleared here.
     */
    private fun scheduleReconnect(
        address: String,
        trigger: String,
        immediate: Boolean = false,
        keepAlive: Boolean = false,
    ) {
        if (reconnectJob?.isActive == true) return
        val eligible = if (keepAlive) keepAliveEligible(address) else foregroundRecoveryEligible(address)
        if (!eligible) {
            if (state.value.reconnecting) update { copy(reconnecting = false) }
            return
        }
        val currentConnectionJob = connectionJob
        if (!state.value.reconnecting) update { copy(reconnecting = true) }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            currentConnectionJob?.join()
            if (keepAlive) {
                keepAliveReconnectLoop(address)
            } else {
                foregroundReconnectLoop(address, trigger, immediate)
            }
        }
        reconnectJob = job
        sessionJobs += job
        job.invokeOnCompletion {
            sessionJobs -= job
            if (reconnectJob === job) {
                reconnectJob = null
                update { copy(reconnecting = false) }
            }
        }
        job.start()
    }

    private suspend fun foregroundReconnectLoop(address: String, trigger: String, immediate: Boolean) {
        var lastError: Throwable? = null
        for ((attempt, backoff) in ReconnectSchedule.FOREGROUND_DELAY_MILLIS.withIndex()) {
            if (!immediate || attempt > 0) delay(backoff)
            if (!foregroundRecoveryEligible(address)) {
                update { copy(keepConnected = false, connectionPhase = DeviceConnectionPhase.FAILED) }
                return
            }
            update { copy(connectionPhase = DeviceConnectionPhase.CONNECTING) }
            beginWork("RECONNECT ${attempt + 1}")
            try {
                val connected = sessionWorkMutex.withLock {
                    teardownJob?.join()
                    connectAndSynchronize(address, requireBond = true)
                }
                if (connected && state.value.connected) return
                if (!connected || !foregroundRecoveryEligible(address) || pairing.state.value.phase == V1PairingPhase.FAILED) {
                    update { copy(keepConnected = false, connectionPhase = DeviceConnectionPhase.FAILED) }
                    return
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                lastError = error
                if (!foregroundRecoveryEligible(address) || pairing.state.value.phase == V1PairingPhase.FAILED) {
                    update { copy(keepConnected = false, connectionPhase = DeviceConnectionPhase.FAILED) }
                    return
                }
            } finally {
                endWork()
            }
        }
        update {
            copy(
                keepConnected = false,
                connectionPhase = DeviceConnectionPhase.FAILED,
                error = "自动重连 3 次后仍失败（$trigger）：" + (lastError?.message ?: "未知错误"),
            )
        }
    }

    private suspend fun keepAliveReconnectLoop(address: String) {
        var attempt = 1
        while (true) {
            val wait = ReconnectSchedule.keepAliveDelayMillis(attempt)
            if (wait > 0) delay(wait)
            if (!keepAliveEligible(address)) {
                stopKeepAlive(address)
                return
            }
            update { copy(connectionPhase = DeviceConnectionPhase.CONNECTING) }
            beginWork("RECONNECT $attempt")
            try {
                val connected = sessionWorkMutex.withLock {
                    teardownJob?.join()
                    connectAndSynchronize(address, requireBond = true)
                }
                if (connected && state.value.connected) {
                    update { copy(recoveryError = null) }
                    return
                }
                if (!connected || !keepAliveEligible(address)) {
                    stopKeepAlive(address)
                    return
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                if (!keepAliveEligible(address)) {
                    stopKeepAlive(address)
                    return
                }
                update { copy(recoveryError = error.message ?: error.javaClass.simpleName) }
            } finally {
                endWork()
            }
            attempt++
        }
    }

    private fun cancelReconnect() {
        val job = reconnectJob
        reconnectJob = null
        job?.cancel()
        update {
            copy(
                reconnecting = false,
                connectionPhase = if (!connected && connectionPhase == DeviceConnectionPhase.CONNECTING) {
                    DeviceConnectionPhase.FAILED
                } else {
                    connectionPhase
                },
            )
        }
    }

    private fun resetSession(preserveKeepAlive: Boolean = false, hostReadyOverride: Boolean? = null) {
        val keptKeepAlive = preserveKeepAlive && state.value.keepConnected
        cancelWeatherLookup()
        update { copy(provisioning = null, wifiProblem = null) }
        mutableState.value.selectedDeviceAddress?.let { address ->
            updateDeviceState(address) { endConnection() }
        }
        cancelSessionJobs()
        sessionSynced = false
        activeConnection?.let(::retireConnection)
        activeConnection = null
        if (pairing.state.value.phase != V1PairingPhase.FAILED) pairing.reset()
        scheduleTeardown("断开 Device Link 连接失败")
        update {
            copy(
                hostReady = hostReadyOverride ?: hostReady,
                connected = false,
                reconnecting = false,
                connectionPhase = DeviceConnectionPhase.IDLE,
                keepConnected = keptKeepAlive,
                pairing = this@DeviceLinkSessionEngine.pairing.state.value,
                info = null,
                wifi = null,
                operation = null,
                recoveryError = null,
            )
        }
    }

    private fun handleTransportStreamFailure(message: String) {
        backgroundDisconnectPending = false
        resetSession()
        close()
        update {
            copy(
                sessionUnavailable = true,
                connected = false,
                reconnecting = false,
                busy = false,
                info = null,
                wifi = null,
                operation = null,
                keepConnected = false,
                error = message,
            )
        }
    }

    private fun handleTransportEventFailure(event: V1TransportEvent, error: Throwable) {
        backgroundDisconnectPending = false
        resetSession()
        update {
            copy(
                busy = false,
                reconnecting = false,
                error = "Device Link 事件 ${event::class.java.simpleName} 处理失败：" +
                    (error.message ?: "未知错误"),
            )
        }
    }

    private fun launchSession(block: suspend () -> Unit): Job {
        val job = scope.launch { block() }
        sessionJobs += job
        job.invokeOnCompletion { sessionJobs -= job }
        return job
    }

    private fun cancelSessionJobs() {
        val cancelled = sessionJobs.toList()
        synchronized(stateLock) {
            cancelled.forEach(activeWork::remove)
            update { copy(busy = activeWork.isNotEmpty(), reconnecting = false) }
        }
        cancelled.forEach(Job::cancel)
        sessionJobs.clear()
        connectionJob = null
        reconnectJob = null
        stopPolling()
        recoveryWork = null
    }

    private fun showDevice(address: String) {
        synchronized(stateLock) {
            val deviceState = deviceStates[deviceKey(address)] ?: DeviceOperationState()
            update {
                copy(
                    selectedDeviceAddress = address,
                    selectedDeviceName = knownDevices[deviceKey(address)]?.candidate?.name
                        ?: preferredDeviceStore.device?.takeIf { it.address.equals(address, true) }?.name,
                    weatherSharing = weather.sharing(deviceKey(address)),
                    weatherUpdate = if (isSelectedAddress(address)) weatherUpdate else WeatherUpdate.IDLE,
                    provisioning = if (address == selectedDeviceAddress) provisioning else null,
                    operation = deviceState.operation,
                    pendingOperationId = deviceState.pendingOperationId,
                    recoveryRequired = deviceState.recoveryRequired,
                    lastScan = deviceState.lastScan,
                    lastOperation = deviceState.lastOperation,
                    wifiSelection = deviceState.wifiSelection,
                )
            }
        }
    }

    private fun updateDeviceState(
        address: String,
        transform: DeviceOperationState.() -> DeviceOperationState,
    ) {
        synchronized(stateLock) {
            val key = deviceKey(address)
            val next = (deviceStates[key] ?: DeviceOperationState()).transform()
            deviceStates[key] = next
            if (isSelectedAddress(address)) {
                update {
                    copy(
                        operation = next.operation,
                        pendingOperationId = next.pendingOperationId,
                        recoveryRequired = next.recoveryRequired,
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
        if (connection == activeConnection) cancelWeatherLookup()
        synchronized(stateLock) {
            retiredConnections += connection
            while (retiredConnections.size > MAX_RETIRED_CONNECTIONS) {
                retiredConnections.remove(retiredConnections.first())
            }
        }
    }

    private fun isRetired(connection: V1ConnectionIdentity): Boolean =
        synchronized(stateLock) { connection in retiredConnections }

    private suspend fun beginWork(command: String? = null) {
        val owner = currentCoroutineContext()[Job] ?: return
        synchronized(stateLock) {
            activeWork[owner] = (activeWork[owner] ?: 0) + 1
            update { copy(busy = true, error = null, lastCommand = command ?: lastCommand) }
        }
    }

    private suspend fun tryBeginWork(command: String? = null, allowBusy: Boolean = false): Boolean {
        val owner = currentCoroutineContext()[Job] ?: return false
        synchronized(stateLock) {
            if (activeWork.isNotEmpty() && !allowBusy) return false
            activeWork[owner] = (activeWork[owner] ?: 0) + 1
            update { copy(busy = true, error = null, wifiProblem = null, lastCommand = command ?: lastCommand) }
            return true
        }
    }

    private suspend fun endWork() {
        val owner = currentCoroutineContext()[Job] ?: return
        synchronized(stateLock) {
            val remaining = (activeWork[owner] ?: 1) - 1
            if (remaining > 0) activeWork[owner] = remaining else activeWork.remove(owner)
            update { copy(busy = activeWork.isNotEmpty()) }
        }
    }

    private fun update(transform: DeviceLinkSessionState.() -> DeviceLinkSessionState) {
        synchronized(stateLock) {
            val next = mutableState.value.transform()
            mutableState.value = if (!next.canControlDevice && next.streamInfo != null) {
                next.copy(streamInfo = null, streamTestRunning = false, streamReport = null)
            } else next
        }
    }

    private companion object {
        val AUTO_RECONNECT_REASONS = setOf(
            V1DisconnectReason.LINK_LOSS,
            V1DisconnectReason.PROTOCOL_ERROR,
            V1DisconnectReason.TRANSPORT_FAILURE,
            V1DisconnectReason.EVENT_OVERFLOW,
        )
        const val RECOVERY_WINDOW_MILLIS = 420_000L
        const val MAX_RETIRED_CONNECTIONS = 128
        const val MAX_TRACKED_DEVICE_ADDRESSES = 128
    }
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

internal fun statusText(status: V1Status): String = when (status) {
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
