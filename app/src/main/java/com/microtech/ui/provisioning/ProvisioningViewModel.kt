package com.microtech.ui.provisioning

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.microtech.provisioning.ClientEvent
import com.microtech.provisioning.ClientState
import com.microtech.provisioning.ProvisioningBootstrap
import com.microtech.provisioning.ProvisioningClient
import com.microtech.provisioning.ProvisioningSessionMode
import com.microtech.provisioning.StressSessionController
import com.microtech.provisioning.StressSessionPhase
import com.microtech.provisioning.StressSessionState
import com.microtech.provisioning.contract.v1.OperationState
import com.microtech.provisioning.contract.v1.OperationStatus
import com.microtech.provisioning.contract.v1.OperationType
import com.microtech.provisioning.contract.v1.WifiSecurity
import com.microtech.provisioning.contract.v1.WifiSnapshot
import com.microtech.provisioning.contract.v1.WifiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.TimeoutException

class ProvisioningViewModel(
    private val clientFactory: ProvisioningClientFactory,
) : ViewModel() {
    private val mutableState = MutableStateFlow(ProvisioningUiState())
    private val effectsChannel = Channel<UiEffect>(Channel.BUFFERED)
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val state: StateFlow<ProvisioningUiState> = mutableState.asStateFlow()
    val effects = effectsChannel.receiveAsFlow()

    private var client: ProvisioningClient? = null
    private var bootstrap: ProvisioningBootstrap? = null
    private var clientStateJob: Job? = null
    private var clientEventJob: Job? = null
    private var connectJob: Job? = null
    private var commandJob: Job? = null
    private var stressStateJob: Job? = null
    private var stressController: StressSessionController? = null
    private var latestSnapshot = WifiSnapshot.getDefaultInstance()
    private var activeOperationId: Long? = null
    private var activeOperationType = OperationType.OPERATION_TYPE_UNSPECIFIED
    private val handledOperationIds = mutableSetOf<Long>()
    private var initialScanStarted = false
    private var resumeRoute: ProvisioningRoute? = null
    private var cameraPermissionRequested = false
    private var activeDemoScenario: DemoScenario? = null

    fun initializePermissions(
        cameraGranted: Boolean,
        bluetoothGranted: Boolean,
        bluetoothEnabled: Boolean,
    ) {
        mutableState.update {
            it.copy(
                cameraPermission = refreshPermissionStatus(it.cameraPermission, cameraGranted),
                bluetoothPermission = refreshPermissionStatus(
                    it.bluetoothPermission,
                    bluetoothGranted,
                ),
                bluetoothEnabled = bluetoothEnabled,
                error = it.error?.takeUnless { error ->
                    (error.code == ProvisioningErrorCode.CAMERA_PERMISSION && cameraGranted) ||
                        (error.code == ProvisioningErrorCode.BLUETOOTH_PERMISSION &&
                            bluetoothGranted) ||
                        (error.code == ProvisioningErrorCode.BLUETOOTH_DISABLED &&
                            bluetoothEnabled)
                },
            )
        }
        val realSessionActive = client != null && !mutableState.value.demoMode
        if (realSessionActive && !bluetoothGranted && mutableState.value.stressMode) {
            stressController?.failForBluetoothPermission()
            return
        }
        if (realSessionActive && !bluetoothEnabled && mutableState.value.stressMode) {
            stressController?.failForBluetoothDisabled()
            return
        }
        if (realSessionActive && !bluetoothGranted) {
            finishSession(error = UiError(ProvisioningErrorCode.BLUETOOTH_PERMISSION))
            return
        }
        if (realSessionActive && !bluetoothEnabled) {
            finishSession(error = UiError(ProvisioningErrorCode.BLUETOOTH_DISABLED))
            return
        }
        if (bootstrap != null && mutableState.value.route == ProvisioningRoute.SCANNER &&
            bluetoothGranted && bluetoothEnabled
        ) {
            startSession(activeDemoScenario)
        }
    }

    fun onScannerVisible() {
        if (mutableState.value.cameraPermission != PermissionStatus.GRANTED &&
            !cameraPermissionRequested
        ) {
            cameraPermissionRequested = true
            emitEffect(UiEffect.RequestCameraPermission)
        }
    }

    fun requestCameraPermission() {
        if (mutableState.value.cameraPermission == PermissionStatus.PERMANENTLY_DENIED) {
            emitEffect(UiEffect.OpenAppSettings)
        } else {
            cameraPermissionRequested = true
            emitEffect(UiEffect.RequestCameraPermission)
        }
    }

    fun onCameraPermissionResult(granted: Boolean, permanentlyDenied: Boolean) {
        mutableState.update {
            it.copy(
                cameraPermission = when {
                    granted -> PermissionStatus.GRANTED
                    permanentlyDenied -> PermissionStatus.PERMANENTLY_DENIED
                    else -> PermissionStatus.DENIED
                },
                error = if (granted) null else UiError(ProvisioningErrorCode.CAMERA_PERMISSION),
            )
        }
    }

    fun onBluetoothPermissionResult(
        granted: Boolean,
        permanentlyDenied: Boolean,
        bluetoothEnabled: Boolean,
    ) {
        mutableState.update {
            it.copy(
                bluetoothPermission = when {
                    granted -> PermissionStatus.GRANTED
                    permanentlyDenied -> PermissionStatus.PERMANENTLY_DENIED
                    else -> PermissionStatus.DENIED
                },
                bluetoothEnabled = bluetoothEnabled,
                error = if (granted) null else UiError(ProvisioningErrorCode.BLUETOOTH_PERMISSION),
            )
        }
        if (granted && bootstrap != null) continueAfterBluetoothPermission()
    }

    fun requestBluetoothPermission() {
        if (mutableState.value.bluetoothPermission == PermissionStatus.PERMANENTLY_DENIED) {
            emitEffect(UiEffect.OpenAppSettings)
        } else {
            emitEffect(UiEffect.RequestBluetoothPermissions)
        }
    }

    fun requestEnableBluetooth() = emitEffect(UiEffect.RequestEnableBluetooth)

    fun onBluetoothEnabledResult(enabled: Boolean) {
        mutableState.update {
            it.copy(
                bluetoothEnabled = enabled,
                error = if (enabled) null else UiError(ProvisioningErrorCode.BLUETOOTH_DISABLED),
            )
        }
        if (enabled && bootstrap != null) startSession(null)
    }

    fun openAppSettings() = emitEffect(UiEffect.OpenAppSettings)

    fun onBootstrapDetected(value: ProvisioningBootstrap) {
        if (mutableState.value.route != ProvisioningRoute.SCANNER ||
            connectJob?.isActive == true || bootstrap != null
        ) {
            value.close()
            return
        }
        bootstrap = value
        mutableState.update { it.copy(deviceName = value.deviceName, error = null) }
        continueAfterBluetoothPermission()
    }

    fun onInvalidQr() {
        if (mutableState.value.route == ProvisioningRoute.SCANNER) {
            mutableState.update { it.copy(error = UiError(ProvisioningErrorCode.INVALID_QR)) }
        }
    }

    fun dismissError() = mutableState.update { it.copy(error = null) }

    fun showDemoDialog() = mutableState.update { it.copy(showDemoDialog = true) }

    fun dismissDemoDialog() = mutableState.update { it.copy(showDemoDialog = false) }

    fun startDemo(scenario: DemoScenario) {
        dismissDemoDialog()
        bootstrap?.close()
        bootstrap = clientFactory.createDemoBootstrap()
        mutableState.update {
            it.copy(
                demoMode = true,
                stressMode = false,
                deviceName = bootstrap?.deviceName,
                cameraPermission = PermissionStatus.GRANTED,
                bluetoothPermission = PermissionStatus.GRANTED,
                bluetoothEnabled = true,
                error = null,
            )
        }
        startSession(scenario)
    }

    fun enableStressMode() {
        mutableState.update {
            it.copy(
                stressMode = true,
                demoMode = false,
                error = null,
            )
        }
    }

    fun disableStressMode() {
        if (client != null) return
        mutableState.update { it.copy(stressMode = false, stress = null) }
    }

    fun refreshNetworks() {
        val currentSession = mutableState.value.session ?: return
        if (!currentSession.supportsScan || commandJob?.isActive == true) return
        startScan()
    }

    fun selectNetwork(networkId: String) {
        val network = mutableState.value.networks.firstOrNull { it.id == networkId } ?: return
        if (!network.selectable) {
            mutableState.update {
                it.copy(error = UiError(ProvisioningErrorCode.INVALID_CREDENTIALS))
            }
            return
        }
        mutableState.update {
            it.copy(
                credentialEditor = CredentialEditorUi(
                    knownNetworkId = network.id,
                    ssid = network.ssid,
                    displayName = network.displayName,
                    security = network.security,
                ),
                error = null,
            )
        }
    }

    fun enterHiddenNetwork() {
        if (mutableState.value.session?.supportsHiddenNetwork != true) return
        mutableState.update {
            it.copy(
                credentialEditor = CredentialEditorUi(manualSsid = true),
                error = null,
            )
        }
    }

    fun dismissCredentialEditor() = mutableState.update { it.copy(credentialEditor = null) }

    fun submitCredentials(
        manualSsid: String,
        security: NetworkSecurityUi,
        password: ByteArray,
    ) {
        val editor = mutableState.value.credentialEditor ?: run {
            password.fill(0)
            return
        }
        val requestPassword = password.copyOf()
        password.fill(0)
        val ssid = if (editor.manualSsid) {
            manualSsid.toByteArray(Charsets.UTF_8)
        } else {
            editor.ssid.toByteArray()
        }
        val maxSsidBytes = mutableState.value.session?.maxSsidBytes ?: 32
        val maxPasswordBytes = mutableState.value.session?.maxPasswordBytes ?: 63
        val valid = ssid.size in 1..maxSsidBytes && ssid.none { it == 0.toByte() } &&
            when (security) {
                NetworkSecurityUi.OPEN -> requestPassword.isEmpty()
                NetworkSecurityUi.PERSONAL ->
                    requestPassword.size in 8..maxPasswordBytes &&
                        requestPassword.none { it == 0.toByte() }
                NetworkSecurityUi.UNSUPPORTED -> false
            }
        if (!valid) {
            requestPassword.fill(0)
            mutableState.update {
                it.copy(error = UiError(ProvisioningErrorCode.INVALID_CREDENTIALS))
            }
            return
        }
        mutableState.update { it.copy(credentialEditor = null, error = null) }
        launchOperation(
            type = OperationType.OPERATION_TYPE_SET_CREDENTIALS,
            onCompletion = { requestPassword.fill(0) },
        ) {
            requireNotNull(client).setCredentials(
                ssid,
                when (security) {
                    NetworkSecurityUi.OPEN -> WifiSecurity.WIFI_SECURITY_OPEN
                    NetworkSecurityUi.PERSONAL -> WifiSecurity.WIFI_SECURITY_PERSONAL
                    NetworkSecurityUi.UNSUPPORTED -> WifiSecurity.WIFI_SECURITY_UNSUPPORTED
                },
                requestPassword,
            )
        }
    }

    fun cancelActiveOperation() {
        val operationId = activeOperationId ?: return
        commandJob?.cancel()
        commandJob = viewModelScope.launch {
            runCatching { requireNotNull(client).cancelOperation(operationId) }
                .onSuccess { handleOperationUpdate(it) }
                .onFailure(::handleCommandFailure)
        }
    }

    fun disconnectWifi() = launchOperation(OperationType.OPERATION_TYPE_DISCONNECT) {
        requireNotNull(client).disconnectWifi()
    }

    fun reconnectSaved() = launchOperation(OperationType.OPERATION_TYPE_RECONNECT_SAVED) {
        requireNotNull(client).reconnectSaved()
    }

    fun requestForgetSaved() = mutableState.update { it.copy(showForgetConfirmation = true) }

    fun dismissForgetConfirmation() = mutableState.update {
        it.copy(showForgetConfirmation = false)
    }

    fun confirmForgetSaved() {
        dismissForgetConfirmation()
        launchOperation(OperationType.OPERATION_TYPE_FORGET_SAVED) {
            requireNotNull(client).forgetSaved()
        }
    }

    fun setAutoConnect(enabled: Boolean) =
        launchOperation(OperationType.OPERATION_TYPE_SET_AUTO_CONNECT) {
            requireNotNull(client).setAutoConnect(enabled)
        }

    fun changeNetwork() {
        mutableState.update { it.copy(route = ProvisioningRoute.NETWORKS, error = null) }
        if (mutableState.value.networks.isEmpty()) refreshNetworks()
    }

    fun retryConnection() {
        val activeBootstrap = bootstrap ?: return
        val activeClient = client ?: run {
            startSession(activeDemoScenario)
            return
        }
        connectJob?.cancel()
        mutableState.update {
            it.copy(
                route = ProvisioningRoute.CONNECTING,
                connectionStage = com.microtech.provisioning.ConnectionStage.PREPARING,
                reconnectAttempt = 0,
                error = null,
            )
        }
        connectJob = viewModelScope.launch {
            try {
                activeClient.connect(activeBootstrap)
            } catch (error: Throwable) {
                if (error is CancellationException &&
                    error !is kotlinx.coroutines.TimeoutCancellationException
                ) {
                    throw error
                }
                handleConnectionFailure(error)
            }
        }
    }

    fun returnToScanner() = finishSession()

    fun retryFailedOperation() {
        val kind = mutableState.value.operation?.kind ?: return
        when (kind) {
            OperationKindUi.SET_CREDENTIALS -> {
                mutableState.update { it.copy(route = ProvisioningRoute.NETWORKS, error = null) }
            }
            OperationKindUi.DISCONNECT -> disconnectWifi()
            OperationKindUi.RECONNECT -> reconnectSaved()
            OperationKindUi.FORGET -> requestForgetSaved()
            OperationKindUi.SET_AUTO_CONNECT -> Unit
            OperationKindUi.SCAN -> refreshNetworks()
            OperationKindUi.UNKNOWN -> Unit
        }
    }

    fun requestFinishSession() = mutableState.update {
        if (it.stressMode) it.copy(showStressAbortConfirmation = true)
        else it.copy(showFinishConfirmation = true)
    }

    fun handleBack() {
        val stressPhase = mutableState.value.stress?.phase
        if (mutableState.value.stressMode && stressPhase != null &&
            stressPhase in setOf(
                StressSessionPhase.COMPLETED,
                StressSessionPhase.FAILED,
                StressSessionPhase.ABORTED,
            )
        ) {
            returnToScanner()
        } else {
            requestFinishSession()
        }
    }

    fun dismissFinishConfirmation() = mutableState.update {
        it.copy(showFinishConfirmation = false)
    }

    fun confirmFinishSession() {
        dismissFinishConfirmation()
        finishSession()
    }

    fun requestStressCleanup() = mutableState.update {
        it.copy(showStressCleanupConfirmation = true)
    }

    fun dismissStressCleanupConfirmation() = mutableState.update {
        it.copy(showStressCleanupConfirmation = false)
    }

    fun confirmStressCleanup() {
        dismissStressCleanupConfirmation()
        stressController?.markCleanupStarted()
    }

    fun requestStressAbort() = mutableState.update {
        it.copy(showStressAbortConfirmation = true)
    }

    fun dismissStressAbortConfirmation() = mutableState.update {
        it.copy(showStressAbortConfirmation = false)
    }

    fun confirmStressAbort() {
        dismissStressAbortConfirmation()
        stressController?.abort()
    }

    fun continueStressSession() = stressController?.continueAfterFailure()

    fun onHostStopped(changingConfigurations: Boolean) {
        if (!changingConfigurations && mutableState.value.stressMode) {
            stressController?.failForBackground()
        }
    }

    fun consumeMessage() = mutableState.update { it.copy(message = null) }

    private fun continueAfterBluetoothPermission() {
        val state = mutableState.value
        when {
            state.bluetoothPermission == PermissionStatus.PERMANENTLY_DENIED ->
                emitEffect(UiEffect.OpenAppSettings)
            state.bluetoothPermission != PermissionStatus.GRANTED ->
                emitEffect(UiEffect.RequestBluetoothPermissions)
            !state.bluetoothEnabled -> emitEffect(UiEffect.RequestEnableBluetooth)
            else -> startSession(null)
        }
    }

    private fun startSession(demoScenario: DemoScenario?) {
        val activeBootstrap = bootstrap ?: return
        activeDemoScenario = demoScenario
        connectJob?.cancel()
        commandJob?.cancel()
        clientStateJob?.cancel()
        clientEventJob?.cancel()
        stressStateJob?.cancel()
        stressController?.shutdown()
        val stressMode = mutableState.value.stressMode
        val sessionMode = if (stressMode) {
            ProvisioningSessionMode.STRESS
        } else {
            ProvisioningSessionMode.NORMAL
        }
        client = clientFactory.create(viewModelScope, demoScenario, sessionMode)
        stressController = if (stressMode) {
            StressSessionController(requireNotNull(client), viewModelScope)
        } else {
            null
        }
        handledOperationIds.clear()
        activeOperationId = null
        activeOperationType = OperationType.OPERATION_TYPE_UNSPECIFIED
        initialScanStarted = false
        resumeRoute = null
        latestSnapshot = WifiSnapshot.getDefaultInstance()
        observeClient(requireNotNull(client))
        stressController?.let { controller ->
            stressStateJob = viewModelScope.launch {
                controller.state.collect(::handleStressState)
            }
        }
        mutableState.update {
            it.copy(
                route = ProvisioningRoute.CONNECTING,
                connectionStage = com.microtech.provisioning.ConnectionStage.PREPARING,
                reconnectAttempt = 0,
                error = null,
                operation = null,
                scan = ScanUiState(),
                networks = emptyList(),
            )
        }
        connectJob = viewModelScope.launch {
            try {
                val controller = stressController
                if (controller != null) controller.start(activeBootstrap)
                else requireNotNull(client).connect(activeBootstrap)
            } catch (error: Throwable) {
                if (error is CancellationException && error !is kotlinx.coroutines.TimeoutCancellationException) {
                    throw error
                }
                handleConnectionFailure(error)
            }
        }
    }

    private fun observeClient(activeClient: ProvisioningClient) {
        clientStateJob = viewModelScope.launch {
            activeClient.state.collect(::handleClientState)
        }
        clientEventJob = viewModelScope.launch {
            activeClient.events.collect(::handleClientEvent)
        }
    }

    private suspend fun handleClientState(value: ClientState) {
        when (value) {
            ClientState.Disconnected -> Unit
            is ClientState.Connecting -> {
                val currentRoute = mutableState.value.route
                if (value.reconnectAttempt > 0 && currentRoute != ProvisioningRoute.CONNECTING) {
                    resumeRoute = currentRoute
                }
                mutableState.update {
                    it.copy(
                        route = ProvisioningRoute.CONNECTING,
                        connectionStage = value.stage,
                        reconnectAttempt = value.reconnectAttempt,
                        error = null,
                    )
                }
            }
            is ClientState.Ready -> {
                latestSnapshot = value.snapshot
                val session = value.session.toUi(value.snapshot)
                mutableState.update { it.copy(session = session) }
                if (mutableState.value.stressMode) return
                val lastOperation = value.snapshot.lastOperation
                if (lastOperation.operationId != 0L && isTerminal(lastOperation) &&
                    lastOperation.operationId == activeOperationId
                ) {
                    handleTerminalOperation(lastOperation)
                } else if (resumeRoute != null) {
                    val destination = resumeRoute ?: ProvisioningRoute.SESSION
                    resumeRoute = null
                    mutableState.update { it.copy(route = destination) }
                } else if (mutableState.value.route == ProvisioningRoute.CONNECTING) {
                    routeInitialSession(session)
                }
            }
            is ClientState.OperationActive -> {
                latestSnapshot = value.snapshot
                val session = value.session.toUi(value.snapshot)
                if (mutableState.value.stressMode) {
                    mutableState.update { it.copy(session = session) }
                    return
                }
                activeOperationId = value.operation.operationId
                activeOperationType = value.operation.type
                mutableState.update {
                    it.copy(
                        session = session,
                        route = if (value.operation.type == OperationType.OPERATION_TYPE_SCAN) {
                            ProvisioningRoute.NETWORKS
                        } else {
                            ProvisioningRoute.OPERATION
                        },
                        scan = it.scan.copy(
                            scanning = value.operation.type == OperationType.OPERATION_TYPE_SCAN,
                        ),
                        operation = value.operation.toUi(value.snapshot),
                    )
                }
            }
            is ClientState.Failed -> {
                if (!mutableState.value.stressMode) handleConnectionFailure(value.cause)
            }
        }
    }

    private suspend fun handleClientEvent(event: ClientEvent) {
        when (event) {
            is ClientEvent.ScanChanged -> loadScanResults(event.generation)
            ClientEvent.SessionClosing -> {
                finishSession(UiMessage.SESSION_CLOSED_BY_DEVICE)
            }
            ClientEvent.TransportDisconnected -> Unit
            is ClientEvent.ProtocolError -> {
                mutableState.update { it.copy(error = event.cause.toUiError()) }
            }
            is ClientEvent.SequenceGap -> {
                mutableState.update { it.copy(message = UiMessage.STATE_RESYNCHRONIZED) }
            }
            is ClientEvent.OperationChanged -> handleOperationUpdate(event.operation)
            is ClientEvent.SnapshotChanged -> Unit
        }
    }

    private fun handleStressState(value: StressSessionState) {
        mutableState.update {
            it.copy(
                route = if (value.phase == StressSessionPhase.CONNECTING) {
                    ProvisioningRoute.CONNECTING
                } else {
                    ProvisioningRoute.STRESS
                },
                stress = value,
            )
        }
    }

    private fun routeInitialSession(session: DeviceSessionUi) {
        if (session.savedProfile || session.wifiState == WifiConnectionUi.CONNECTED) {
            mutableState.update { it.copy(route = ProvisioningRoute.SESSION) }
        } else {
            mutableState.update { it.copy(route = ProvisioningRoute.NETWORKS) }
            if (session.supportsScan && !initialScanStarted) {
                initialScanStarted = true
                startScan()
            }
        }
    }

    private fun startScan() {
        mutableState.update {
            it.copy(route = ProvisioningRoute.NETWORKS, scan = ScanUiState(scanning = true), error = null)
        }
        launchOperation(OperationType.OPERATION_TYPE_SCAN) {
            requireNotNull(client).startScan()
        }
    }

    private fun launchOperation(
        type: OperationType,
        onCompletion: () -> Unit = {},
        command: suspend () -> OperationStatus,
    ) {
        if (commandJob?.isActive == true) {
            onCompletion()
            return
        }
        activeOperationType = type
        mutableState.update {
            it.copy(
                route = if (type == OperationType.OPERATION_TYPE_SCAN) {
                    ProvisioningRoute.NETWORKS
                } else {
                    ProvisioningRoute.OPERATION
                },
                error = null,
            )
        }
        commandJob = viewModelScope.launch {
            try {
                val operation = command()
                activeOperationId = operation.operationId
                handleOperationUpdate(operation)
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                handleCommandFailure(error)
            }
        }
        commandJob?.invokeOnCompletion { onCompletion() }
    }

    private suspend fun handleOperationUpdate(operation: OperationStatus) {
        activeOperationId = operation.operationId
        activeOperationType = operation.type
        mutableState.update {
            it.copy(
                operation = operation.toUi(latestSnapshot),
                scan = it.scan.copy(
                    scanning = operation.type == OperationType.OPERATION_TYPE_SCAN &&
                        !isTerminal(operation),
                ),
            )
        }
        if (isTerminal(operation)) handleTerminalOperation(operation)
    }

    private suspend fun handleTerminalOperation(operation: OperationStatus) {
        if (!handledOperationIds.add(operation.operationId)) return
        val refreshed = runCatching { client?.getSnapshot() }.getOrNull()
        if (refreshed != null) latestSnapshot = refreshed
        mutableState.value.session?.let { current ->
            val currentClientState = client?.state?.value
            val info = when (currentClientState) {
                is ClientState.Ready -> currentClientState.session
                is ClientState.OperationActive -> currentClientState.session
                else -> null
            }
            if (info != null) {
                mutableState.update { it.copy(session = info.toUi(latestSnapshot)) }
            } else {
                mutableState.update { it.copy(session = current) }
            }
        }
        val uiOperation = operation.toUi(latestSnapshot)
        mutableState.update { it.copy(operation = uiOperation) }
        when (operation.type) {
            OperationType.OPERATION_TYPE_SCAN -> {
                if (operation.state == OperationState.OPERATION_STATE_SUCCEEDED) {
                    loadScanResults(0)
                } else {
                    mutableState.update {
                        it.copy(
                            route = ProvisioningRoute.NETWORKS,
                            scan = ScanUiState(error = uiOperation.error),
                        )
                    }
                }
            }
            else -> {
                if (operation.state == OperationState.OPERATION_STATE_SUCCEEDED) {
                    mutableState.update {
                        it.copy(
                            route = ProvisioningRoute.SESSION,
                            message = operation.type.successMessage(),
                            error = null,
                        )
                    }
                } else if (operation.state == OperationState.OPERATION_STATE_CANCELED) {
                    mutableState.update {
                        it.copy(
                            route = ProvisioningRoute.NETWORKS,
                            message = UiMessage.OPERATION_CANCELED,
                        )
                    }
                } else {
                    mutableState.update {
                        it.copy(route = ProvisioningRoute.OPERATION, error = uiOperation.error)
                    }
                }
            }
        }
        activeOperationId = null
    }

    private suspend fun loadScanResults(generation: Long) {
        val result = runCatching { requireNotNull(client).getScanResults(generation) }
        result.onSuccess { scanSnapshot ->
            val networks = scanSnapshot.networksList
                .map { it.toUi() }
                .sortedWith(
                    compareByDescending<WifiNetworkUi> { it.saved }
                        .thenByDescending { it.rssi },
                )
            mutableState.update {
                it.copy(
                    route = ProvisioningRoute.NETWORKS,
                    networks = networks,
                    scan = ScanUiState(truncated = scanSnapshot.truncated),
                    message = UiMessage.SCAN_COMPLETE,
                    error = null,
                )
            }
        }.onFailure { error ->
            mutableState.update {
                it.copy(
                    route = ProvisioningRoute.NETWORKS,
                    scan = ScanUiState(error = error.toUiError()),
                )
            }
        }
    }

    private fun handleConnectionFailure(error: Throwable) {
        if (error is CancellationException && error !is kotlinx.coroutines.TimeoutCancellationException) return
        val uiError = if (error is TimeoutException) {
            UiError(ProvisioningErrorCode.CONNECTION_TIMEOUT)
        } else {
            error.toUiError()
        }
        mutableState.update {
            it.copy(route = ProvisioningRoute.CONNECTING, error = uiError)
        }
    }

    private fun handleCommandFailure(error: Throwable) {
        if (error is CancellationException) return
        val uiError = error.toUiError()
        mutableState.update {
            it.copy(
                route = if (activeOperationType == OperationType.OPERATION_TYPE_SCAN) {
                    ProvisioningRoute.NETWORKS
                } else {
                    ProvisioningRoute.OPERATION
                },
                error = uiError,
                scan = it.scan.copy(scanning = false, error = uiError),
            )
        }
    }

    private fun finishSession(
        message: UiMessage? = null,
        error: UiError? = null,
    ) {
        val activeClient = client
        val activeBootstrap = bootstrap
        val activeStressController = stressController
        clientStateJob?.cancel()
        clientEventJob?.cancel()
        connectJob?.cancel()
        commandJob?.cancel()
        stressStateJob?.cancel()
        activeStressController?.shutdown()
        client = null
        bootstrap = null
        activeOperationId = null
        activeOperationType = OperationType.OPERATION_TYPE_UNSPECIFIED
        activeDemoScenario = null
        stressController = null
        handledOperationIds.clear()
        val permissionState = mutableState.value
        mutableState.value = ProvisioningUiState(
            cameraPermission = permissionState.cameraPermission,
            bluetoothPermission = permissionState.bluetoothPermission,
            bluetoothEnabled = permissionState.bluetoothEnabled,
            message = message,
            error = error,
        )
        viewModelScope.launch {
            if (activeStressController == null) {
                runCatching { activeClient?.closeSession() }
            }
            activeBootstrap?.close()
        }
    }

    private fun emitEffect(effect: UiEffect) {
        effectsChannel.trySend(effect)
    }

    override fun onCleared() {
        val activeClient = client
        val activeBootstrap = bootstrap
        val activeStressController = stressController
        client = null
        bootstrap = null
        stressController = null
        stressStateJob?.cancel()
        cleanupScope.launch {
            activeStressController?.shutdown(closeClient = false)
            runCatching { activeClient?.closeSession() }
            activeBootstrap?.close()
        }
    }

    private fun isTerminal(operation: OperationStatus): Boolean = when (operation.state) {
        OperationState.OPERATION_STATE_PENDING,
        OperationState.OPERATION_STATE_RUNNING,
        -> false
        OperationState.OPERATION_STATE_SUCCEEDED,
        OperationState.OPERATION_STATE_FAILED,
        OperationState.OPERATION_STATE_CANCELED,
        -> true
        else -> throw com.microtech.provisioning.ProvisioningCompatibilityException
            .UnsupportedProtocol()
    }

    private fun refreshPermissionStatus(
        current: PermissionStatus,
        granted: Boolean,
    ): PermissionStatus = when {
        granted -> PermissionStatus.GRANTED
        current == PermissionStatus.PERMANENTLY_DENIED -> PermissionStatus.PERMANENTLY_DENIED
        else -> PermissionStatus.DENIED
    }

    private fun OperationType.successMessage(): UiMessage? = when (this) {
        OperationType.OPERATION_TYPE_DISCONNECT -> UiMessage.WIFI_DISCONNECTED
        OperationType.OPERATION_TYPE_RECONNECT_SAVED -> UiMessage.WIFI_RECONNECTED
        OperationType.OPERATION_TYPE_FORGET_SAVED -> UiMessage.NETWORK_FORGOTTEN
        OperationType.OPERATION_TYPE_SET_AUTO_CONNECT -> UiMessage.AUTO_CONNECT_UPDATED
        else -> null
    }
}

private fun List<Byte>.toByteArray(): ByteArray = ByteArray(size) { index -> this[index] }
