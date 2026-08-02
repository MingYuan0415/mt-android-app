package com.microtech.provisioning

import com.google.protobuf.ByteString
import com.microtech.provisioning.contract.v1.CancelOperationRequest
import com.microtech.provisioning.contract.v1.Capabilities
import com.microtech.provisioning.contract.v1.DisconnectRequest
import com.microtech.provisioning.contract.v1.FinishSessionRequest
import com.microtech.provisioning.contract.v1.ForgetSavedRequest
import com.microtech.provisioning.contract.v1.GetCapabilitiesRequest
import com.microtech.provisioning.contract.v1.GetOperationRequest
import com.microtech.provisioning.contract.v1.GetScanResultsRequest
import com.microtech.provisioning.contract.v1.GetSnapshotRequest
import com.microtech.provisioning.contract.v1.OperationState
import com.microtech.provisioning.contract.v1.OperationStatus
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
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import com.microtech.provisioning.contract.v1.ProvisioningEvent as WireProvisioningEvent

sealed interface ClientState {
    data object Disconnected : ClientState
    data class Connecting(val reconnectAttempt: Int = 0) : ClientState
    data class Ready(
        val capabilities: Capabilities,
        val snapshot: WifiSnapshot,
    ) : ClientState
    data class OperationActive(
        val capabilities: Capabilities,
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
    data class ProtocolError(val cause: Throwable) : ClientEvent
}

class ProvisioningResponseException(
    val code: ResponseCode,
    response: ProvisioningResponse,
) : Exception("Provisioning request failed: $code (${response.failure})")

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
    private var snapshot: WifiSnapshot = WifiSnapshot.getDefaultInstance()
    private var eventCipher: EventCipher? = null
    private var notificationsActive = false
    private var notificationJob: Job? = null
    private var pollingJob: Job? = null
    private var connectionJob: Job? = null
    private var closing = false
    private var sessionReady = false

    override suspend fun connect(bootstrap: ProvisioningBootstrap) = sessionMutex.withLock {
        closing = false
        sessionReady = false
        this.bootstrap?.takeIf { it !== bootstrap }?.close()
        this.bootstrap = bootstrap
        mutableState.value = ClientState.Connecting()
        try {
            establishSession(bootstrap)
            startConnectionMonitor()
        } catch (error: Throwable) {
            clearEventSubscription()
            runCatching { transport.disconnect() }
            mutableState.value = ClientState.Failed(error, recoverable = true)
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

    override suspend fun startScan(): OperationStatus = acceptedOperation {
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
            acceptedOperation {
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

    override suspend fun disconnectWifi(): OperationStatus = acceptedOperation {
        disconnect = DisconnectRequest.getDefaultInstance()
    }

    override suspend fun reconnectSaved(): OperationStatus = acceptedOperation {
        reconnectSaved = ReconnectSavedRequest.getDefaultInstance()
    }

    override suspend fun forgetSaved(): OperationStatus = acceptedOperation {
        forgetSaved = ForgetSavedRequest.getDefaultInstance()
    }

    override suspend fun setAutoConnect(enabled: Boolean): OperationStatus = acceptedOperation {
        setAutoConnect = SetAutoConnectRequest.newBuilder().setEnabled(enabled).build()
    }

    override suspend fun closeSession() {
        closing = true
        sessionReady = false
        pollingJob?.cancel()
        notificationJob?.cancel()
        connectionJob?.cancel()
        if (transport.connectionState.value == TransportConnectionState.CONNECTED) {
            runCatching {
                request { finishSession = FinishSessionRequest.getDefaultInstance() }
            }
        }
        clearEventSubscription()
        transport.disconnect()
        bootstrap?.close()
        bootstrap = null
        capabilities = null
        snapshot = WifiSnapshot.getDefaultInstance()
        mutableState.value = ClientState.Disconnected
        lifecycleJob.cancel()
    }

    private suspend fun establishSession(bootstrap: ProvisioningBootstrap) {
        transport.connect(bootstrap)
        val discovered = getCapabilities()
        check(discovered.protocolVersion.major == ProvisioningConstants.PROTOCOL_MAJOR) {
            "Device protocol major is not supported"
        }
        check(discovered.deviceId == bootstrap.deviceId) {
            "Connected device does not match the QR code"
        }

        capabilities = discovered
        val cccdEnabled = transport.enableNotifications()
        val subscription = request {
            subscribeEvents = SubscribeEventsRequest.newBuilder()
                .setNegotiatedMtu(transport.negotiatedMtu)
                .build()
        }.requireBody(ProvisioningResponse.BodyCase.EVENT_SUBSCRIPTION).eventSubscription

        eventCipher?.close()
        notificationsActive = cccdEnabled && subscription.notificationsEnabled
        eventCipher = if (notificationsActive) {
            val key = subscription.eventKey.toByteArray()
            val prefix = subscription.noncePrefix.toByteArray()
            try {
                EventCipher(
                    key,
                    prefix,
                    subscription.subscriptionId,
                    subscription.sequenceBaseline,
                )
            } finally {
                key.fill(0)
                prefix.fill(0)
            }
        } else {
            null
        }
        publishSnapshot(subscription.snapshot)
        sessionReady = true
        startNotificationCollector()
    }

    private fun startNotificationCollector() {
        notificationJob?.cancel()
        val cipher = eventCipher ?: return
        notificationJob = scope.launch {
            transport.notifications.collect { frame ->
                runCatching { cipher.decrypt(frame) }
                    .onSuccess { decrypted ->
                        handleEvent(decrypted.event)
                        if (decrypted.sequenceGap) {
                            mutableEvents.emit(ClientEvent.SequenceGap(decrypted.sequence))
                            runCatching { getSnapshot() }
                                .onFailure { mutableEvents.emit(ClientEvent.ProtocolError(it)) }
                        }
                    }
                    .onFailure { mutableEvents.emit(ClientEvent.ProtocolError(it)) }
            }
        }
    }

    private suspend fun handleEvent(event: WireProvisioningEvent) {
        when (event.bodyCase) {
            WireProvisioningEvent.BodyCase.SNAPSHOT -> publishSnapshot(event.snapshot)
            WireProvisioningEvent.BodyCase.OPERATION -> publishOperation(event.operation)
            WireProvisioningEvent.BodyCase.SCAN_CHANGED ->
                mutableEvents.emit(ClientEvent.ScanChanged(event.scanChanged.generation))
            WireProvisioningEvent.BodyCase.SESSION ->
                mutableEvents.emit(ClientEvent.SessionClosing)
            else -> mutableEvents.emit(
                ClientEvent.ProtocolError(IllegalArgumentException("Event body is missing")),
            )
        }
    }

    private fun startConnectionMonitor() {
        connectionJob?.cancel()
        connectionJob = scope.launch {
            transport.connectionState.drop(1).collect { connection ->
                if (
                    connection == TransportConnectionState.DISCONNECTED &&
                    sessionReady && !closing && reconnecting.compareAndSet(false, true)
                ) {
                    sessionReady = false
                    clearEventSubscription()
                    reconnect()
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
            mutableState.value = ClientState.Connecting(index + 1)
            val result = runCatching { sessionMutex.withLock { establishSession(activeBootstrap) } }
            if (result.isSuccess) {
                reconnecting.set(false)
                return
            }
            lastError = result.exceptionOrNull()
        }
        reconnecting.set(false)
        mutableState.value = ClientState.Failed(
            lastError ?: IllegalStateException("Unable to reconnect"),
            recoverable = true,
        )
    }

    private suspend fun acceptedOperation(
        configure: ProvisioningRequest.Builder.() -> Unit,
    ): OperationStatus {
        val response = request(configure)
        val operation = response
            .requireBody(ProvisioningResponse.BodyCase.OPERATION_ACCEPTED)
            .operationAccepted.operation
        publishOperation(operation)
        if (!notificationsActive && !isTerminal(operation)) startPolling(operation.operationId)
        return operation
    }

    private fun startPolling(operationId: Long) {
        pollingJob?.cancel()
        pollingJob = scope.launch {
            while (true) {
                delay(POLL_INTERVAL_MS)
                val operation = runCatching { getOperation(operationId) }
                    .getOrElse {
                        mutableEvents.emit(ClientEvent.ProtocolError(it))
                        return@launch
                    }
                if (isTerminal(operation)) return@launch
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
        snapshot = value
        val currentCapabilities = capabilities
        val operation = value.lastOperation
        mutableState.value = if (
            currentCapabilities != null && operation.operationId != 0L && !isTerminal(operation)
        ) {
            ClientState.OperationActive(currentCapabilities, value, operation)
        } else if (currentCapabilities != null) {
            ClientState.Ready(currentCapabilities, value)
        } else {
            mutableState.value
        }
        mutableEvents.emit(ClientEvent.SnapshotChanged(value))
    }

    private suspend fun publishOperation(operation: OperationStatus) {
        val currentCapabilities = capabilities
        if (currentCapabilities != null && !isTerminal(operation)) {
            mutableState.value = ClientState.OperationActive(
                currentCapabilities,
                snapshot,
                operation,
            )
        } else if (currentCapabilities != null && isTerminal(operation)) {
            mutableState.value = ClientState.Ready(currentCapabilities, snapshot)
        }
        mutableEvents.emit(ClientEvent.OperationChanged(operation))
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
        OperationState.OPERATION_STATE_SUCCEEDED,
        OperationState.OPERATION_STATE_FAILED,
        OperationState.OPERATION_STATE_CANCELED,
        -> true
        else -> false
    }

    private fun nextRequestId(): Long {
        val value = requestIds.getAndUpdate { current ->
            if (current == Long.MAX_VALUE) 1 else current + 1
        }
        return if (value == 0L) 1 else value
    }

    private companion object {
        const val POLL_INTERVAL_MS = 500L
        val RECONNECT_DELAYS = longArrayOf(1_000L, 2_000L)
    }
}
