package com.microtech.provisioning

import com.google.protobuf.ByteString
import com.microtech.provisioning.contract.v1.CancelOperationRequest
import com.microtech.provisioning.contract.v1.Capabilities
import com.microtech.provisioning.contract.v1.DisconnectRequest
import com.microtech.provisioning.contract.v1.FinishSessionRequest
import com.microtech.provisioning.contract.v1.Feature
import com.microtech.provisioning.contract.v1.FailureReason
import com.microtech.provisioning.contract.v1.ForgetSavedRequest
import com.microtech.provisioning.contract.v1.GetCapabilitiesRequest
import com.microtech.provisioning.contract.v1.GetOperationRequest
import com.microtech.provisioning.contract.v1.GetScanResultsRequest
import com.microtech.provisioning.contract.v1.GetSnapshotRequest
import com.microtech.provisioning.contract.v1.OperationState
import com.microtech.provisioning.contract.v1.OperationStatus
import com.microtech.provisioning.contract.v1.OperationType
import com.microtech.provisioning.contract.v1.ProvisioningRequest
import com.microtech.provisioning.contract.v1.ProvisioningResponse
import com.microtech.provisioning.contract.v1.ReconnectSavedRequest
import com.microtech.provisioning.contract.v1.ResponseCode
import com.microtech.provisioning.contract.v1.ScanSnapshot
import com.microtech.provisioning.contract.v1.SetAutoConnectRequest
import com.microtech.provisioning.contract.v1.SetCredentialsRequest
import com.microtech.provisioning.contract.v1.StartScanRequest
import com.microtech.provisioning.contract.v1.SubscribeEventsRequest
import com.microtech.provisioning.contract.v1.WifiCredentials
import com.microtech.provisioning.contract.v1.WifiSecurity
import com.microtech.provisioning.contract.v1.WifiSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import com.microtech.provisioning.contract.v1.ProvisioningEvent as WireProvisioningEvent

enum class ConnectionStage {
    PREPARING,
    SCANNING,
    CONNECTING,
    NEGOTIATING,
    AUTHENTICATING,
    SYNCING,
}

enum class EventDeliveryMode {
    ENCRYPTED_NOTIFICATIONS,
    POLLING,
}

enum class ProvisioningSessionMode {
    NORMAL,
    STRESS,
}

data class SessionInfo(
    val capabilities: Capabilities,
    val negotiatedMtu: Int,
    val eventDeliveryMode: EventDeliveryMode,
)

sealed interface ClientState {
    data object Disconnected : ClientState
    data class Connecting(
        val stage: ConnectionStage,
        val reconnectAttempt: Int = 0,
    ) : ClientState
    data class Ready(
        val session: SessionInfo,
        val snapshot: WifiSnapshot,
    ) : ClientState
    data class OperationActive(
        val session: SessionInfo,
        val snapshot: WifiSnapshot,
        val operation: OperationStatus,
    ) : ClientState
    data class Failed(val cause: Throwable, val recoverable: Boolean) : ClientState
}

sealed interface ClientEvent {
    data class SnapshotChanged(val snapshot: WifiSnapshot) : ClientEvent
    data class OperationChanged(val operation: OperationStatus) : ClientEvent
    data class ScanChanged(val generation: Long) : ClientEvent
    data class SequenceGap(val receivedSequence: Long) : ClientEvent
    data object SessionClosing : ClientEvent
    data object TransportDisconnected : ClientEvent
    data class ProtocolError(val cause: Throwable) : ClientEvent
}

class ProvisioningResponseException(
    val code: ResponseCode,
    response: ProvisioningResponse,
) : Exception("Provisioning request failed: $code (${response.failure})") {
    val failure = response.failure
}

sealed class ProvisioningCompatibilityException(message: String) : IllegalStateException(message) {
    class UnsupportedProtocol : ProvisioningCompatibilityException("Unsupported protocol version")
    class DeviceMismatch : ProvisioningCompatibilityException("Device identity does not match")
}

internal fun resolveEncryptedEventsSupport(
    featureAdvertised: Boolean,
    discovery: TransportDiscovery,
): Boolean {
    if (featureAdvertised != discovery.encryptedEventsAdvertised ||
        featureAdvertised != discovery.eventCharacteristicPresent
    ) {
        throw ProvisioningCompatibilityException.UnsupportedProtocol()
    }
    return featureAdvertised
}

interface ProvisioningClient {
    val state: StateFlow<ClientState>
    val events: SharedFlow<ClientEvent>

    suspend fun connect(bootstrap: ProvisioningBootstrap)
    suspend fun getCapabilities(): Capabilities
    suspend fun getSnapshot(): WifiSnapshot
    suspend fun getOperation(operationId: Long): OperationStatus
    suspend fun startScan(): OperationStatus
    suspend fun getScanResults(generation: Long = 0): ScanSnapshot
    suspend fun setCredentials(
        ssid: ByteArray,
        security: WifiSecurity,
        password: ByteArray,
    ): OperationStatus
    suspend fun cancelOperation(operationId: Long): OperationStatus
    suspend fun disconnectWifi(): OperationStatus
    suspend fun reconnectSaved(): OperationStatus
    suspend fun forgetSaved(): OperationStatus
    suspend fun setAutoConnect(enabled: Boolean): OperationStatus
    suspend fun closeSession()
}

class DefaultProvisioningClient(
    private val transport: ProvisioningTransport,
    parentScope: CoroutineScope = CoroutineScope(Dispatchers.IO),
    private val sessionMode: ProvisioningSessionMode = ProvisioningSessionMode.NORMAL,
) : ProvisioningClient {
    private val lifecycleJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + lifecycleJob)
    private val mutableState = MutableStateFlow<ClientState>(ClientState.Disconnected)
    private val mutableEvents = MutableSharedFlow<ClientEvent>(extraBufferCapacity = 32)
    private val requestIds = AtomicLong(SecureRandom().nextLong().and(Long.MAX_VALUE).coerceAtLeast(1))
    private val sessionMutex = Mutex()
    private val reconnecting = AtomicBoolean(false)

    override val state = mutableState.asStateFlow()
    override val events = mutableEvents.asSharedFlow()

    private var bootstrap: ProvisioningBootstrap? = null
    private var capabilities: Capabilities? = null
    private var sessionInfo: SessionInfo? = null
    private var snapshot: WifiSnapshot = WifiSnapshot.getDefaultInstance()
    private var eventCipher: EventCipher? = null
    private var notificationsActive = false
    private var notificationJob: Job? = null
    private var pollingJob: Job? = null
    private var transportStateJob: Job? = null
    private var reconnectJob: Job? = null
    private var closing = false
    private var sessionReady = false
    private var reconnectAttempt = 0
    private var activeOperationId: Long? = null

    init {
        startTransportObserver()
    }

    override suspend fun connect(bootstrap: ProvisioningBootstrap) = sessionMutex.withLock {
        closing = false
        sessionReady = false
        reconnectAttempt = 0
        this.bootstrap?.takeIf { it !== bootstrap }?.close()
        this.bootstrap = bootstrap
        sessionInfo = null
        capabilities = null
        activeOperationId = null
        mutableState.value = ClientState.Connecting(ConnectionStage.PREPARING)
        try {
            establishSession(bootstrap)
        } catch (error: Throwable) {
            clearEventSubscription()
            runCatching { transport.disconnect() }
            mutableState.value = ClientState.Failed(
                error,
                recoverable = error !is ProvisioningCompatibilityException,
            )
            throw error
        }
    }

    override suspend fun getCapabilities(): Capabilities {
        val response = request {
            getCapabilities = GetCapabilitiesRequest.getDefaultInstance()
        }
        return response.requireBody(ProvisioningResponse.BodyCase.CAPABILITIES).capabilities.also {
            capabilities = it
        }
    }

    override suspend fun getSnapshot(): WifiSnapshot {
        val response = request {
            getSnapshot = GetSnapshotRequest.getDefaultInstance()
        }
        return response.requireBody(ProvisioningResponse.BodyCase.SNAPSHOT).snapshot.also {
            publishSnapshot(it)
        }
    }

    override suspend fun getOperation(operationId: Long): OperationStatus {
        require(operationId != 0L) { "Operation ID must be nonzero" }
        val response = request {
            getOperation = GetOperationRequest.newBuilder().setOperationId(operationId).build()
        }
        return response.requireBody(ProvisioningResponse.BodyCase.OPERATION).operation.also {
            publishOperation(it)
        }
    }

    override suspend fun startScan(): OperationStatus = acceptedOperation(
        OperationType.OPERATION_TYPE_SCAN,
    ) {
        startScan = StartScanRequest.getDefaultInstance()
    }

    override suspend fun getScanResults(generation: Long): ScanSnapshot {
        require(generation >= 0) { "Scan generation must be nonnegative" }
        val response = request {
            getScanResults = GetScanResultsRequest.newBuilder().setGeneration(generation).build()
        }
        return response.requireBody(ProvisioningResponse.BodyCase.SCAN_RESULTS).scanResults
    }

    override suspend fun setCredentials(
        ssid: ByteArray,
        security: WifiSecurity,
        password: ByteArray,
    ): OperationStatus {
        return try {
            validateCredentials(ssid, security, password)
            acceptedOperation(OperationType.OPERATION_TYPE_SET_CREDENTIALS) {
                setCredentials = SetCredentialsRequest.newBuilder()
                    .setCredentials(
                        WifiCredentials.newBuilder()
                            .setSsid(ByteString.copyFrom(ssid))
                            .setPassword(ByteString.copyFrom(password))
                            .setSecurity(security),
                    )
                    .build()
            }
        } finally {
            password.fill(0)
        }
    }

    override suspend fun cancelOperation(operationId: Long): OperationStatus {
        require(operationId != 0L) { "Operation ID must be nonzero" }
        val response = request {
            cancelOperation = CancelOperationRequest.newBuilder()
                .setOperationId(operationId)
                .build()
        }
        return response.requireBody(ProvisioningResponse.BodyCase.OPERATION).operation.also {
            publishOperation(it)
        }
    }

    override suspend fun disconnectWifi(): OperationStatus = acceptedOperation(
        OperationType.OPERATION_TYPE_DISCONNECT,
    ) {
        disconnect = DisconnectRequest.getDefaultInstance()
    }

    override suspend fun reconnectSaved(): OperationStatus = acceptedOperation(
        OperationType.OPERATION_TYPE_RECONNECT_SAVED,
    ) {
        reconnectSaved = ReconnectSavedRequest.getDefaultInstance()
    }

    override suspend fun forgetSaved(): OperationStatus = acceptedOperation(
        OperationType.OPERATION_TYPE_FORGET_SAVED,
    ) {
        forgetSaved = ForgetSavedRequest.getDefaultInstance()
    }

    override suspend fun setAutoConnect(enabled: Boolean): OperationStatus = acceptedOperation(
        OperationType.OPERATION_TYPE_SET_AUTO_CONNECT,
    ) {
        setAutoConnect = SetAutoConnectRequest.newBuilder().setEnabled(enabled).build()
    }

    override suspend fun closeSession() {
        closing = true
        sessionReady = false
        pollingJob?.cancel()
        notificationJob?.cancel()
        reconnectJob?.cancel()
        if (sessionMode == ProvisioningSessionMode.NORMAL &&
            transport.connectionState.value == TransportConnectionState.CONNECTED
        ) {
            runCatching {
                request { finishSession = FinishSessionRequest.getDefaultInstance() }
            }
        }
        clearEventSubscription()
        transport.disconnect()
        bootstrap?.close()
        bootstrap = null
        capabilities = null
        sessionInfo = null
        snapshot = WifiSnapshot.getDefaultInstance()
        activeOperationId = null
        mutableState.value = ClientState.Disconnected
        lifecycleJob.cancel()
    }

    private suspend fun establishSession(bootstrap: ProvisioningBootstrap) {
        val discovery = transport.connect(bootstrap)
        mutableState.value = ClientState.Connecting(
            ConnectionStage.SYNCING,
            reconnectAttempt,
        )
        val discovered = getCapabilities()
        if (discovered.protocolVersion.major != ProvisioningConstants.PROTOCOL_MAJOR ||
            discovered.protocolVersion.minor != 0
        ) {
            throw ProvisioningCompatibilityException.UnsupportedProtocol()
        }
        if (discovered.deviceId != bootstrap.deviceId) {
            throw ProvisioningCompatibilityException.DeviceMismatch()
        }

        capabilities = discovered
        eventCipher?.close()
        eventCipher = null
        notificationsActive = false

        val eventFeature = discovered.featuresList.contains(Feature.FEATURE_ENCRYPTED_EVENTS)
        val eventsSupported = resolveEncryptedEventsSupport(eventFeature, discovery)
        val minimumEventMtu = maxOf(
            ProvisioningConstants.MINIMUM_EVENT_MTU,
            discovered.minimumEventMtu.toInt(),
        )
        var initialSnapshot: WifiSnapshot? = null
        if (sessionMode == ProvisioningSessionMode.NORMAL && eventsSupported) {
            val cccdEnabled = discovery.negotiatedMtu >= minimumEventMtu &&
                runCatching { transport.enableNotifications() }.getOrDefault(false)
            val subscriptionResponse = try {
                request {
                    subscribeEvents = SubscribeEventsRequest.newBuilder()
                        .setNegotiatedMtu(discovery.negotiatedMtu)
                        .build()
                }
            } catch (error: ProvisioningResponseException) {
                if (error.code == ResponseCode.RESPONSE_CODE_UNSUPPORTED_VERSION ||
                    error.code == ResponseCode.RESPONSE_CODE_UNSUPPORTED_OPERATION
                ) {
                    throw ProvisioningCompatibilityException.UnsupportedProtocol()
                }
                null
            }
            if (subscriptionResponse != null) {
                if (subscriptionResponse.bodyCase != ProvisioningResponse.BodyCase.EVENT_SUBSCRIPTION) {
                    throw ProvisioningCompatibilityException.UnsupportedProtocol()
                }
                val subscription = subscriptionResponse.eventSubscription
                validateEventSubscription(subscription, cccdEnabled, discovery.negotiatedMtu, minimumEventMtu)
                notificationsActive = subscription.notificationsEnabled
                initialSnapshot = subscription.snapshot
                if (notificationsActive) {
                    val key = subscription.eventKey.toByteArray()
                    val prefix = subscription.noncePrefix.toByteArray()
                    try {
                        eventCipher = EventCipher(
                            key,
                            prefix,
                            subscription.subscriptionId,
                            subscription.sequenceBaseline,
                        )
                    } finally {
                        key.fill(0)
                        prefix.fill(0)
                    }
                }
            }
        }

        val deliveryMode = if (notificationsActive) {
            EventDeliveryMode.ENCRYPTED_NOTIFICATIONS
        } else {
            EventDeliveryMode.POLLING
        }
        sessionInfo = SessionInfo(discovered, discovery.negotiatedMtu, deliveryMode)
        if (sessionMode == ProvisioningSessionMode.STRESS || initialSnapshot == null) {
            initialSnapshot = request {
                getSnapshot = GetSnapshotRequest.getDefaultInstance()
            }.requireBody(ProvisioningResponse.BodyCase.SNAPSHOT).snapshot
        }
        val operationIdBeforeSync = activeOperationId
        publishSnapshot(initialSnapshot)
        sessionReady = true
        if (sessionMode == ProvisioningSessionMode.STRESS) return

        startNotificationCollector()
        val operationId = operationIdBeforeSync ?: activeOperationId
        if (operationId != null) {
            val resumed = try {
                getOperation(operationId)
            } catch (error: ProvisioningResponseException) {
                if (error.code == ResponseCode.RESPONSE_CODE_NOT_FOUND) {
                    activeOperationId = null
                    null
                } else {
                    throw error
                }
            }
            if (resumed != null && !isTerminal(resumed)) {
                startPolling(operationId)
            }
        }
    }

    private fun startNotificationCollector() {
        notificationJob?.cancel()
        val cipher = eventCipher ?: return
        notificationJob = scope.launch {
            transport.notifications.collect { frame ->
                runCatching {
                    cipher.decrypt(frame).also { decrypted ->
                        handleEvent(decrypted.event)
                        if (decrypted.sequenceGap) {
                            mutableEvents.emit(ClientEvent.SequenceGap(decrypted.sequence))
                            runCatching { getSnapshot() }
                                .onFailure { mutableEvents.emit(ClientEvent.ProtocolError(it)) }
                        }
                    }
                }.onFailure { mutableEvents.emit(ClientEvent.ProtocolError(it)) }
            }
        }
    }

    private suspend fun handleEvent(event: WireProvisioningEvent) {
        when (event.bodyCase) {
            WireProvisioningEvent.BodyCase.SNAPSHOT -> publishSnapshot(event.snapshot)
            WireProvisioningEvent.BodyCase.OPERATION -> {
                publishOperation(event.operation)
                if (isTerminal(event.operation)) runCatching { getSnapshot() }
            }
            WireProvisioningEvent.BodyCase.SCAN_CHANGED ->
                mutableEvents.emit(ClientEvent.ScanChanged(event.scanChanged.generation))
            WireProvisioningEvent.BodyCase.SESSION ->
                mutableEvents.emit(ClientEvent.SessionClosing)
            else -> mutableEvents.emit(
                ClientEvent.ProtocolError(IllegalArgumentException("Event body is missing")),
            )
        }
    }

    private fun startTransportObserver() {
        transportStateJob?.cancel()
        transportStateJob = scope.launch {
            transport.connectionState.collect { connection ->
                if (connection == TransportConnectionState.DISCONNECTED) {
                    if (sessionReady && !closing && sessionMode == ProvisioningSessionMode.STRESS) {
                        sessionReady = false
                        clearEventSubscription()
                        mutableEvents.emit(ClientEvent.TransportDisconnected)
                    } else if (sessionReady && !closing && reconnecting.compareAndSet(false, true)) {
                        sessionReady = false
                        clearEventSubscription()
                        reconnectJob?.cancel()
                        reconnectJob = scope.launch { reconnect() }
                    }
                } else if (!sessionReady && !closing) {
                    mutableState.value = ClientState.Connecting(
                        connection.toConnectionStage(),
                        reconnectAttempt,
                    )
                }
            }
        }
    }

    private fun clearEventSubscription() {
        pollingJob?.cancel()
        notificationJob?.cancel()
        eventCipher?.close()
        eventCipher = null
        notificationsActive = false
    }

    private suspend fun reconnect() {
        val activeBootstrap = bootstrap
        if (activeBootstrap == null) {
            reconnecting.set(false)
            return
        }
        var lastError: Throwable? = null
        for ((index, waitMs) in RECONNECT_DELAYS.withIndex()) {
            delay(waitMs)
            reconnectAttempt = index + 1
            mutableState.value = ClientState.Connecting(
                ConnectionStage.PREPARING,
                reconnectAttempt,
            )
            val result = runCatching { sessionMutex.withLock { establishSession(activeBootstrap) } }
            if (result.isSuccess) {
                reconnectAttempt = 0
                reconnecting.set(false)
                return
            }
            lastError = result.exceptionOrNull()
        }
        reconnecting.set(false)
        reconnectAttempt = 0
        mutableState.value = ClientState.Failed(
            lastError ?: IllegalStateException("Unable to reconnect"),
            recoverable = true,
        )
    }

    private suspend fun acceptedOperation(
        expectedType: OperationType,
        configure: ProvisioningRequest.Builder.() -> Unit,
    ): OperationStatus {
        val response = request(configure)
        val operation = response
            .requireBody(ProvisioningResponse.BodyCase.OPERATION_ACCEPTED)
            .operationAccepted.operation
            .requireContractValid()
        if (operation.type != expectedType ||
            operation.state != OperationState.OPERATION_STATE_PENDING ||
            operation.failure != FailureReason.FAILURE_REASON_NONE
        ) {
            throw ProvisioningCompatibilityException.UnsupportedProtocol()
        }
        publishOperation(operation)
        startPolling(operation.operationId)
        return operation
    }

    private fun startPolling(operationId: Long) {
        pollingJob?.cancel()
        pollingJob = scope.launch {
            while (true) {
                delay(POLL_INTERVAL_MS)
                val currentSnapshot = runCatching { getSnapshot() }
                    .getOrElse {
                        mutableEvents.emit(ClientEvent.ProtocolError(it))
                        return@launch
                    }
                val snapshotOperation = currentSnapshot.lastOperation
                val operation = if (snapshotOperation.operationId == operationId) {
                    snapshotOperation
                } else {
                    runCatching { getOperation(operationId) }
                        .getOrElse {
                            mutableEvents.emit(ClientEvent.ProtocolError(it))
                            return@launch
                        }
                }
                if (isTerminal(operation)) {
                    runCatching { getSnapshot() }
                    return@launch
                }
            }
        }
    }

    private suspend fun request(
        configure: ProvisioningRequest.Builder.() -> Unit,
    ): ProvisioningResponse {
        val requestId = nextRequestId()
        val message = ProvisioningRequest.newBuilder()
            .setRequestId(requestId)
            .setProtocolMajor(ProvisioningConstants.PROTOCOL_MAJOR)
            .apply(configure)
            .build()
        val serialized = message.toByteArray()
        val responseBytes = try {
            transport.exchange(serialized)
        } finally {
            serialized.fill(0)
        }
        val response = try {
            ProvisioningResponse.parseFrom(responseBytes)
        } finally {
            responseBytes.fill(0)
        }
        check(response.requestId == requestId) { "Provisioning response ID does not match" }
        if (response.code != ResponseCode.RESPONSE_CODE_OK) {
            throw ProvisioningResponseException(response.code, response)
        }
        return response
    }

    private fun ProvisioningResponse.requireBody(
        expected: ProvisioningResponse.BodyCase,
    ): ProvisioningResponse {
        check(bodyCase == expected) { "Expected $expected response, received $bodyCase" }
        return this
    }

    private suspend fun publishSnapshot(value: WifiSnapshot) {
        val operation = value.lastOperation.requireContractValid(allowEmpty = true)
        snapshot = value
        val currentSession = sessionInfo
        trackOperation(operation)
        mutableState.value = if (
            currentSession != null && operation.operationId != 0L && !isTerminal(operation)
        ) {
            ClientState.OperationActive(currentSession, value, operation)
        } else if (currentSession != null) {
            ClientState.Ready(currentSession, value)
        } else {
            mutableState.value
        }
        mutableEvents.emit(ClientEvent.SnapshotChanged(value))
    }

    private suspend fun publishOperation(operation: OperationStatus) {
        operation.requireContractValid()
        trackOperation(operation)
        val currentSession = sessionInfo
        if (currentSession != null && !isTerminal(operation)) {
            mutableState.value = ClientState.OperationActive(
                currentSession,
                snapshot,
                operation,
            )
        } else if (currentSession != null && isTerminal(operation)) {
            mutableState.value = ClientState.Ready(currentSession, snapshot)
        }
        mutableEvents.emit(ClientEvent.OperationChanged(operation))
    }

    private fun trackOperation(operation: OperationStatus) {
        if (operation.operationId == 0L) return
        if (!isTerminal(operation)) {
            activeOperationId = operation.operationId
        } else if (activeOperationId == operation.operationId) {
            activeOperationId = null
        }
    }

    private fun validateEventSubscription(
        subscription: com.microtech.provisioning.contract.v1.SubscribeEventsResponse,
        cccdEnabled: Boolean,
        negotiatedMtu: Int,
        minimumEventMtu: Int,
    ) {
        val valid = if (subscription.notificationsEnabled) {
            cccdEnabled && negotiatedMtu >= minimumEventMtu &&
                subscription.eventKey.size() == 32 &&
                subscription.noncePrefix.size() == 4 &&
                subscription.subscriptionId != 0
        } else {
            subscription.eventKey.isEmpty &&
                subscription.noncePrefix.isEmpty &&
                subscription.subscriptionId == 0 &&
                subscription.sequenceBaseline == 0L
        }
        if (!valid) throw ProvisioningCompatibilityException.UnsupportedProtocol()
    }

    private fun validateCredentials(
        ssid: ByteArray,
        security: WifiSecurity,
        password: ByteArray,
    ) {
        require(ssid.size in 1..32 && ssid.none { it == 0.toByte() }) { "Invalid SSID" }
        when (security) {
            WifiSecurity.WIFI_SECURITY_OPEN -> require(password.isEmpty()) {
                "Open networks require an empty password"
            }
            WifiSecurity.WIFI_SECURITY_PERSONAL -> require(
                password.size in 8..63 && password.none { it == 0.toByte() },
            ) { "Personal network password must be 8-63 non-NUL bytes" }
            else -> throw IllegalArgumentException("Unsupported Wi-Fi security")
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
        else -> throw ProvisioningCompatibilityException.UnsupportedProtocol()
    }

    private fun nextRequestId(): Long {
        val value = requestIds.getAndUpdate { current ->
            if (current == Long.MAX_VALUE) 1 else current + 1
        }
        return if (value == 0L) 1 else value
    }

    private fun TransportConnectionState.toConnectionStage(): ConnectionStage = when (this) {
        TransportConnectionState.SCANNING -> ConnectionStage.SCANNING
        TransportConnectionState.CONNECTING -> ConnectionStage.CONNECTING
        TransportConnectionState.NEGOTIATING -> ConnectionStage.NEGOTIATING
        TransportConnectionState.AUTHENTICATING -> ConnectionStage.AUTHENTICATING
        TransportConnectionState.CONNECTED -> ConnectionStage.SYNCING
        TransportConnectionState.DISCONNECTED -> ConnectionStage.PREPARING
    }

    private companion object {
        const val POLL_INTERVAL_MS = 500L
        val RECONNECT_DELAYS = longArrayOf(1_000L, 2_000L)
    }
}

internal fun OperationStatus.requireContractValid(
    allowEmpty: Boolean = false,
): OperationStatus {
    if (operationId == 0L) {
        if (allowEmpty && this == OperationStatus.getDefaultInstance()) return this
        throw ProvisioningCompatibilityException.UnsupportedProtocol()
    }

    val knownType = when (type) {
        OperationType.OPERATION_TYPE_SCAN,
        OperationType.OPERATION_TYPE_SET_CREDENTIALS,
        OperationType.OPERATION_TYPE_DISCONNECT,
        OperationType.OPERATION_TYPE_RECONNECT_SAVED,
        OperationType.OPERATION_TYPE_FORGET_SAVED,
        OperationType.OPERATION_TYPE_SET_AUTO_CONNECT,
        -> true
        else -> false
    }
    val validFailure = when (state) {
        OperationState.OPERATION_STATE_PENDING,
        OperationState.OPERATION_STATE_RUNNING,
        OperationState.OPERATION_STATE_SUCCEEDED,
        -> failure == FailureReason.FAILURE_REASON_NONE
        OperationState.OPERATION_STATE_CANCELED ->
            failure == FailureReason.FAILURE_REASON_CANCELED
        OperationState.OPERATION_STATE_FAILED -> failure in FAILED_OPERATION_REASONS
        else -> false
    }
    if (!knownType || !validFailure) {
        throw ProvisioningCompatibilityException.UnsupportedProtocol()
    }
    return this
}

private val FAILED_OPERATION_REASONS = setOf(
    FailureReason.FAILURE_REASON_AUTHENTICATION,
    FailureReason.FAILURE_REASON_AP_NOT_FOUND,
    FailureReason.FAILURE_REASON_ASSOCIATION_TIMEOUT,
    FailureReason.FAILURE_REASON_DHCP_TIMEOUT,
    FailureReason.FAILURE_REASON_LINK_LOST,
    FailureReason.FAILURE_REASON_RADIO_UNAVAILABLE,
    FailureReason.FAILURE_REASON_STORAGE,
    FailureReason.FAILURE_REASON_INTERNAL,
)
