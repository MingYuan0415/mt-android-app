package com.microtech.provisioning

import com.google.protobuf.ByteString
import com.microtech.provisioning.contract.v1.Capabilities
import com.microtech.provisioning.contract.v1.FailureReason
import com.microtech.provisioning.contract.v1.Feature
import com.microtech.provisioning.contract.v1.OperationAccepted
import com.microtech.provisioning.contract.v1.OperationState
import com.microtech.provisioning.contract.v1.OperationStatus
import com.microtech.provisioning.contract.v1.OperationType
import com.microtech.provisioning.contract.v1.ProtocolVersion
import com.microtech.provisioning.contract.v1.ProvisioningRequest
import com.microtech.provisioning.contract.v1.ProvisioningResponse
import com.microtech.provisioning.contract.v1.ResponseCode
import com.microtech.provisioning.contract.v1.ScanSnapshot
import com.microtech.provisioning.contract.v1.SubscribeEventsResponse
import com.microtech.provisioning.contract.v1.WifiNetwork
import com.microtech.provisioning.contract.v1.WifiSecurity
import com.microtech.provisioning.contract.v1.WifiSnapshot
import com.microtech.provisioning.contract.v1.WifiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class FakeConnectionFailure {
    NONE,
    SCAN_TIMEOUT,
    SECURITY,
}

data class FakeProvisioningScenario(
    val deviceId: String = "A1B2C3",
    val features: Set<Feature> = setOf(
        Feature.FEATURE_WIFI_SCAN,
        Feature.FEATURE_HIDDEN_NETWORK,
        Feature.FEATURE_SAVED_NETWORK_MANAGEMENT,
        Feature.FEATURE_AUTO_CONNECT_POLICY,
    ),
    val credentialFailure: FailureReason = FailureReason.FAILURE_REASON_NONE,
    val storageFailureLeavesConnected: Boolean = true,
    val connectionFailure: FakeConnectionFailure = FakeConnectionFailure.NONE,
    val disconnectOnceDuringOperation: Boolean = false,
    val emptyScan: Boolean = false,
    val truncatedScan: Boolean = true,
    val connectionStepDelayMs: Long = 0,
    val operationStepDelayMs: Long = 0,
    val snapshotResponseDelayMs: Long = 0,
    val snapshotFailureAtCount: Int? = null,
    val negotiatedMtu: Int = 23,
    val encryptedEventsAdvertised: Boolean =
        Feature.FEATURE_ENCRYPTED_EVENTS in features,
    val eventCharacteristicPresent: Boolean = encryptedEventsAdvertised,
    val cccdEnableSucceeds: Boolean = true,
    val subscriptionNotificationsEnabled: Boolean? = null,
)

class FakeProvisioningTransport(
    private val scenario: FakeProvisioningScenario = FakeProvisioningScenario(),
    parentScope: CoroutineScope = CoroutineScope(Dispatchers.Default),
) : ProvisioningTransport {
    private val lock = Any()
    private val lifecycleJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + lifecycleJob)
    private val mutableConnection = MutableStateFlow(TransportConnectionState.DISCONNECTED)
    private val mutableNotifications = MutableSharedFlow<ByteArray>()
    private var generation = 1L
    private var scanGeneration = 0L
    private var nextOperationId = 1L
    private var activeOperation = OperationStatus.getDefaultInstance()
    private var terminalOperation = OperationStatus.getDefaultInstance()
    private var scan = ScanSnapshot.getDefaultInstance()
    private var snapshot = baseSnapshot()
    private var activeOperationJob: Job? = null
    private var disconnectedOnce = false
    private var cccdEnabled = false

    var connectionAttempts: Int = 0
        private set
    var snapshotRequestCount: Int = 0
        private set
    var scanResultsRequestCount: Int = 0
        private set
    var lastScanResultsGeneration: Long? = null
        private set
    var finishSessionRequestCount: Int = 0
        private set
    var setCredentialsRequestCount: Int = 0
        private set
    var subscribeEventsRequestCount: Int = 0
        private set
    var getOperationRequestCount: Int = 0
        private set
    var enableNotificationsRequestCount: Int = 0
        private set
    val receivedRequestIds = mutableListOf<Long>()
    val receivedRequestBodies = mutableListOf<ProvisioningRequest.BodyCase>()

    override val connectionState = mutableConnection.asStateFlow()
    override val notifications = mutableNotifications.asSharedFlow()
    override suspend fun connect(bootstrap: ProvisioningBootstrap): TransportDiscovery {
        require(bootstrap.deviceId == scenario.deviceId) { "Fake device ID does not match" }
        connectionAttempts++
        mutableConnection.value = TransportConnectionState.SCANNING
        delay(scenario.connectionStepDelayMs)
        if (scenario.connectionFailure == FakeConnectionFailure.SCAN_TIMEOUT) {
            mutableConnection.value = TransportConnectionState.DISCONNECTED
            throw ProvisioningConnectionException.DeviceNotFound()
        }
        mutableConnection.value = TransportConnectionState.CONNECTING
        delay(scenario.connectionStepDelayMs)
        mutableConnection.value = TransportConnectionState.NEGOTIATING
        delay(scenario.connectionStepDelayMs)
        mutableConnection.value = TransportConnectionState.AUTHENTICATING
        delay(scenario.connectionStepDelayMs)
        if (scenario.connectionFailure == FakeConnectionFailure.SECURITY) {
            mutableConnection.value = TransportConnectionState.DISCONNECTED
            throw ProvisioningConnectionException.SecurityAuthentication()
        }
        mutableConnection.value = TransportConnectionState.CONNECTED
        cccdEnabled = false
        return TransportDiscovery(
            negotiatedMtu = scenario.negotiatedMtu,
            encryptedEventsAdvertised = scenario.encryptedEventsAdvertised,
            eventCharacteristicPresent = scenario.eventCharacteristicPresent,
        )
    }

    override suspend fun enableNotifications(): Boolean {
        enableNotificationsRequestCount++
        cccdEnabled = scenario.eventCharacteristicPresent && scenario.cccdEnableSucceeds
        return cccdEnabled
    }

    override suspend fun exchange(request: ByteArray): ByteArray {
        check(mutableConnection.value == TransportConnectionState.CONNECTED) {
            "Fake transport is disconnected"
        }
        val message = ProvisioningRequest.parseFrom(request)
        if (message.bodyCase == ProvisioningRequest.BodyCase.GET_SNAPSHOT) {
            delay(scenario.snapshotResponseDelayMs)
        }
        if (message.protocolMajor != ProvisioningConstants.PROTOCOL_MAJOR) {
            return response(message, ResponseCode.RESPONSE_CODE_UNSUPPORTED_VERSION)
                .build()
                .toByteArray()
        }
        val result = synchronized(lock) {
            receivedRequestIds += message.requestId
            receivedRequestBodies += message.bodyCase
            when (message.bodyCase) {
                ProvisioningRequest.BodyCase.GET_CAPABILITIES -> response(message)
                    .setCapabilities(capabilities())
                ProvisioningRequest.BodyCase.GET_SNAPSHOT -> {
                    snapshotRequestCount++
                    if (snapshotRequestCount == scenario.snapshotFailureAtCount) {
                        response(message, ResponseCode.RESPONSE_CODE_INTERNAL)
                    } else {
                        response(message).setSnapshot(snapshot)
                    }
                }
                ProvisioningRequest.BodyCase.GET_OPERATION -> {
                    getOperationRequestCount++
                    getOperation(message)
                }
                ProvisioningRequest.BodyCase.START_SCAN -> startScan(message)
                ProvisioningRequest.BodyCase.GET_SCAN_RESULTS -> getScanResults(message)
                ProvisioningRequest.BodyCase.SET_CREDENTIALS -> {
                    setCredentialsRequestCount++
                    setCredentials(message)
                }
                ProvisioningRequest.BodyCase.CANCEL_OPERATION -> cancelOperation(message)
                ProvisioningRequest.BodyCase.DISCONNECT -> disconnectWifi(message)
                ProvisioningRequest.BodyCase.RECONNECT_SAVED -> reconnectSaved(message)
                ProvisioningRequest.BodyCase.FORGET_SAVED -> forgetSaved(message)
                ProvisioningRequest.BodyCase.SET_AUTO_CONNECT -> setAutoConnect(message)
                ProvisioningRequest.BodyCase.SUBSCRIBE_EVENTS -> {
                    subscribeEventsRequestCount++
                    subscribeEvents(message)
                }
                ProvisioningRequest.BodyCase.FINISH_SESSION -> {
                    finishSessionRequestCount++
                    response(message)
                }
                else -> response(message, ResponseCode.RESPONSE_CODE_INVALID_ARGUMENT)
            }
        }
        return result.build().toByteArray()
    }

    override suspend fun disconnect() {
        mutableConnection.value = TransportConnectionState.DISCONNECTED
    }

    fun simulateUnexpectedDisconnect() {
        mutableConnection.value = TransportConnectionState.DISCONNECTED
    }

    fun simulateDeviceReboot() {
        synchronized(lock) {
            activeOperationJob?.cancel()
            activeOperationJob = null
            activeOperation = OperationStatus.getDefaultInstance()
            terminalOperation = OperationStatus.getDefaultInstance()
            snapshot = snapshot.toBuilder()
                .clearLastOperation()
                .setGeneration(++generation)
                .build()
        }
        mutableConnection.value = TransportConnectionState.DISCONNECTED
    }

    private fun getOperation(request: ProvisioningRequest): ProvisioningResponse.Builder =
        when (request.getOperation.operationId) {
            activeOperation.operationId -> response(request).setOperation(activeOperation)
            terminalOperation.operationId -> response(request).setOperation(terminalOperation)
            else -> response(request, ResponseCode.RESPONSE_CODE_NOT_FOUND)
        }

    private fun subscribeEvents(request: ProvisioningRequest): ProvisioningResponse.Builder {
        val enabled = scenario.subscriptionNotificationsEnabled ?: (
            scenario.encryptedEventsAdvertised &&
                scenario.eventCharacteristicPresent &&
                cccdEnabled &&
                request.subscribeEvents.negotiatedMtu >= 185
            )
        val subscription = SubscribeEventsResponse.newBuilder()
            .setSnapshot(snapshot)
            .setNotificationsEnabled(enabled)
        if (enabled) {
            subscription
                .setEventKey(ByteString.copyFrom(ByteArray(32) { (it + 1).toByte() }))
                .setNoncePrefix(ByteString.copyFrom(byteArrayOf(1, 2, 3, 4)))
                .setSubscriptionId(1)
        }
        return response(request).setEventSubscription(subscription)
    }

    private fun getScanResults(request: ProvisioningRequest): ProvisioningResponse.Builder {
        val requested = request.getScanResults.generation
        scanResultsRequestCount++
        lastScanResultsGeneration = requested
        return if (scan.generation != 0L && (requested == 0L || requested == scan.generation)) {
            response(request).setScanResults(scan)
        } else {
            response(request, ResponseCode.RESPONSE_CODE_NOT_FOUND)
        }
    }

    private fun startScan(request: ProvisioningRequest): ProvisioningResponse.Builder {
        busyResponse(request)?.let { return it }
        val previousState = snapshot.state
        val operation = pendingOperation(OperationType.OPERATION_TYPE_SCAN)
        snapshot = snapshot.toBuilder()
            .setGeneration(++generation)
            .setState(WifiState.WIFI_STATE_SCANNING)
            .setFailure(FailureReason.FAILURE_REASON_NONE)
            .setLastOperation(operation)
            .build()
        activeOperationJob = scope.launch {
            synchronized(lock) { transitionToRunning(operation.operationId) }
            delay(scenario.operationStepDelayMs)
            synchronized(lock) {
                scan = scanResult(++scanGeneration)
                completeOperation(operation, FailureReason.FAILURE_REASON_NONE)
                snapshot = snapshot.toBuilder()
                    .setGeneration(++generation)
                    .setState(previousState)
                    .setLastOperation(terminalOperation)
                    .build()
            }
        }
        return accepted(request, operation)
    }

    private fun setCredentials(request: ProvisioningRequest): ProvisioningResponse.Builder {
        busyResponse(request)?.let { return it }
        val credentials = request.setCredentials.credentials
        val candidateSsid = credentials.ssid
        val oldSsid = snapshot.ssid
        val oldSaved = snapshot.savedProfile
        val oldPersisted = snapshot.profilePersisted
        val operation = pendingOperation(OperationType.OPERATION_TYPE_SET_CREDENTIALS)
        snapshot = snapshot.toBuilder()
            .setGeneration(++generation)
            .setFailure(FailureReason.FAILURE_REASON_NONE)
            .setLastOperation(operation)
            .build()
        activeOperationJob = scope.launch {
            synchronized(lock) {
                transitionToRunning(operation.operationId)
                snapshot = snapshot.toBuilder()
                    .setGeneration(++generation)
                    .setState(WifiState.WIFI_STATE_CONNECTING)
                    .setSsid(candidateSsid)
                    .setHasIpv4(false)
                    .setLastOperation(activeOperation)
                    .build()
            }
            delay(scenario.operationStepDelayMs)
            if (scenario.disconnectOnceDuringOperation && !disconnectedOnce) {
                disconnectedOnce = true
                mutableConnection.value = TransportConnectionState.DISCONNECTED
            }
            synchronized(lock) {
                snapshot = snapshot.toBuilder()
                    .setGeneration(++generation)
                    .setState(WifiState.WIFI_STATE_OBTAINING_IP)
                    .build()
            }
            delay(scenario.operationStepDelayMs)
            val failure = scenario.credentialFailure
            val reachesIpv4 = failure == FailureReason.FAILURE_REASON_NONE ||
                (failure == FailureReason.FAILURE_REASON_STORAGE &&
                    scenario.storageFailureLeavesConnected)
            if (!reachesIpv4) {
                synchronized(lock) {
                    completeCredentialsOperation(
                        operation,
                        failure,
                        candidateSsid,
                        oldSsid,
                        oldSaved,
                        oldPersisted,
                    )
                }
                return@launch
            }
            synchronized(lock) {
                snapshot = snapshot.toBuilder()
                    .setGeneration(++generation)
                    .setState(WifiState.WIFI_STATE_CONNECTED)
                    .setFailure(FailureReason.FAILURE_REASON_NONE)
                    .setSsid(candidateSsid)
                    .setHasIpv4(true)
                    .setSavedProfile(oldSaved)
                    .setProfilePersisted(oldPersisted)
                    .build()
            }
            delay(scenario.operationStepDelayMs)
            synchronized(lock) {
                completeCredentialsOperation(
                    operation,
                    failure,
                    candidateSsid,
                    oldSsid,
                    oldSaved,
                    oldPersisted,
                )
            }
        }
        return accepted(request, operation)
    }

    private fun completeCredentialsOperation(
        operation: OperationStatus,
        failure: FailureReason,
        candidateSsid: ByteString,
        oldSsid: ByteString,
        oldSaved: Boolean,
        oldPersisted: Boolean,
    ) {
        completeOperation(operation, failure)
        val connected = failure == FailureReason.FAILURE_REASON_NONE ||
            (failure == FailureReason.FAILURE_REASON_STORAGE &&
                scenario.storageFailureLeavesConnected)
        snapshot = snapshot.toBuilder()
            .setGeneration(++generation)
            .setState(if (connected) WifiState.WIFI_STATE_CONNECTED else WifiState.WIFI_STATE_IDLE)
            .setFailure(failure)
            .setSsid(if (connected) candidateSsid else oldSsid)
            .setHasIpv4(connected)
            .setSavedProfile(if (failure == FailureReason.FAILURE_REASON_NONE) true else oldSaved)
            .setProfilePersisted(
                if (failure == FailureReason.FAILURE_REASON_NONE) true else oldPersisted,
            )
            .setManualHold(false)
            .setLastOperation(terminalOperation)
            .build()
    }

    private fun cancelOperation(request: ProvisioningRequest): ProvisioningResponse.Builder {
        val operationId = request.cancelOperation.operationId
        if (terminalOperation.operationId == operationId) {
            return response(request).setOperation(terminalOperation)
        }
        if (activeOperation.operationId != operationId) {
            return response(request, ResponseCode.RESPONSE_CODE_NOT_FOUND)
        }

        activeOperationJob?.cancel()
        terminalOperation = activeOperation.toBuilder()
            .setState(OperationState.OPERATION_STATE_CANCELED)
            .setFailure(FailureReason.FAILURE_REASON_CANCELED)
            .build()
        activeOperation = OperationStatus.getDefaultInstance()
        activeOperationJob = null
        snapshot = snapshot.toBuilder()
            .setGeneration(++generation)
            .setState(WifiState.WIFI_STATE_IDLE)
            .setFailure(FailureReason.FAILURE_REASON_NONE)
            .setLastOperation(terminalOperation)
            .build()
        return response(request).setOperation(terminalOperation)
    }

    private fun disconnectWifi(request: ProvisioningRequest): ProvisioningResponse.Builder =
        scheduleManagement(request, OperationType.OPERATION_TYPE_DISCONNECT) {
            setState(WifiState.WIFI_STATE_IDLE)
            setHasIpv4(false)
            setManualHold(true)
        }

    private fun reconnectSaved(request: ProvisioningRequest): ProvisioningResponse.Builder {
        if (!snapshot.savedProfile) return response(request, ResponseCode.RESPONSE_CODE_NOT_FOUND)
        return scheduleManagement(request, OperationType.OPERATION_TYPE_RECONNECT_SAVED) {
            setState(WifiState.WIFI_STATE_CONNECTED)
            setHasIpv4(true)
            setManualHold(false)
        }
    }

    private fun forgetSaved(request: ProvisioningRequest): ProvisioningResponse.Builder =
        scheduleManagement(request, OperationType.OPERATION_TYPE_FORGET_SAVED) {
            setState(WifiState.WIFI_STATE_IDLE)
            setHasIpv4(false)
            setSavedProfile(false)
            setProfilePersisted(false)
            setSsid(ByteString.EMPTY)
            setManualHold(true)
        }

    private fun setAutoConnect(request: ProvisioningRequest): ProvisioningResponse.Builder =
        scheduleManagement(request, OperationType.OPERATION_TYPE_SET_AUTO_CONNECT) {
            setAutoConnect(request.setAutoConnect.enabled)
        }

    private fun scheduleManagement(
        request: ProvisioningRequest,
        type: OperationType,
        update: WifiSnapshot.Builder.() -> Unit,
    ): ProvisioningResponse.Builder {
        busyResponse(request)?.let { return it }
        val operation = pendingOperation(type)
        snapshot = snapshot.toBuilder()
            .setGeneration(++generation)
            .setLastOperation(operation)
            .build()
        activeOperationJob = scope.launch {
            synchronized(lock) { transitionToRunning(operation.operationId) }
            delay(scenario.operationStepDelayMs)
            synchronized(lock) {
                completeOperation(operation, FailureReason.FAILURE_REASON_NONE)
                snapshot = snapshot.toBuilder()
                    .apply(update)
                    .setGeneration(++generation)
                    .setFailure(FailureReason.FAILURE_REASON_NONE)
                    .setLastOperation(terminalOperation)
                    .build()
            }
        }
        return accepted(request, operation)
    }

    private fun busyResponse(request: ProvisioningRequest): ProvisioningResponse.Builder? =
        if (activeOperation.operationId != 0L) {
            response(request, ResponseCode.RESPONSE_CODE_BUSY)
        } else {
            null
        }

    private fun pendingOperation(type: OperationType): OperationStatus =
        OperationStatus.newBuilder()
            .setOperationId(nextOperationId++)
            .setType(type)
            .setState(OperationState.OPERATION_STATE_PENDING)
            .setFailure(FailureReason.FAILURE_REASON_NONE)
            .build()
            .also { activeOperation = it }

    private fun transitionToRunning(operationId: Long) {
        if (activeOperation.operationId != operationId || isTerminal(activeOperation)) return
        activeOperation = activeOperation.toBuilder()
            .setState(OperationState.OPERATION_STATE_RUNNING)
            .build()
        if (snapshot.lastOperation.operationId == operationId) {
            snapshot = snapshot.toBuilder().setLastOperation(activeOperation).build()
        }
    }

    private fun completeOperation(operation: OperationStatus, failure: FailureReason) {
        val current = activeOperation.takeIf { it.operationId == operation.operationId } ?: operation
        terminalOperation = current.toBuilder()
            .setState(
                if (failure == FailureReason.FAILURE_REASON_NONE) {
                    OperationState.OPERATION_STATE_SUCCEEDED
                } else {
                    OperationState.OPERATION_STATE_FAILED
                },
            )
            .setFailure(failure)
            .build()
        activeOperation = OperationStatus.getDefaultInstance()
        activeOperationJob = null
    }

    private fun response(
        request: ProvisioningRequest,
        code: ResponseCode = ResponseCode.RESPONSE_CODE_OK,
    ): ProvisioningResponse.Builder = ProvisioningResponse.newBuilder()
        .setRequestId(request.requestId)
        .setCode(code)
        .setFailure(
            if (code == ResponseCode.RESPONSE_CODE_RADIO_UNAVAILABLE) {
                FailureReason.FAILURE_REASON_RADIO_UNAVAILABLE
            } else {
                FailureReason.FAILURE_REASON_NONE
            },
        )

    private fun accepted(
        request: ProvisioningRequest,
        operation: OperationStatus,
    ): ProvisioningResponse.Builder = response(request).setOperationAccepted(
        OperationAccepted.newBuilder().setOperation(operation),
    )

    private fun scanResult(value: Long): ScanSnapshot {
        val builder = ScanSnapshot.newBuilder().setGeneration(value)
        if (!scenario.emptyScan) {
            builder.addNetworks(network("Studio-5G", -38, 36, WifiSecurity.WIFI_SECURITY_PERSONAL, true))
            builder.addNetworks(network("MicroTech Lab", -51, 6, WifiSecurity.WIFI_SECURITY_PERSONAL))
            builder.addNetworks(network("Guest", -65, 11, WifiSecurity.WIFI_SECURITY_OPEN))
            builder.addNetworks(network("Office-IoT", -76, 1, WifiSecurity.WIFI_SECURITY_PERSONAL))
            builder.addNetworks(network("Legacy AP", -84, 3, WifiSecurity.WIFI_SECURITY_UNSUPPORTED))
            builder.setTruncated(scenario.truncatedScan)
        }
        return builder.build()
    }

    private fun network(
        ssid: String,
        rssi: Int,
        channel: Int,
        security: WifiSecurity,
        saved: Boolean = false,
    ): WifiNetwork = WifiNetwork.newBuilder()
        .setSsid(ByteString.copyFromUtf8(ssid))
        .setRssi(rssi)
        .setChannel(channel)
        .setSecurity(security)
        .setSaved(saved)
        .build()

    private fun capabilities(): Capabilities = Capabilities.newBuilder()
        .setProtocolVersion(ProtocolVersion.newBuilder().setMajor(1).setMinor(0))
        .setFirmwareVersion("demo-0.1.0")
        .setDeviceId(scenario.deviceId)
        .addAllFeatures(scenario.features)
        .setMaxSsidBytes(32)
        .setMaxPasswordBytes(63)
        .setMaxScanRecords(5)
        .setMinimumEventMtu(185)
        .setMaximumEventFrameBytes(160)
        .build()

    private fun baseSnapshot(): WifiSnapshot = WifiSnapshot.newBuilder()
        .setGeneration(generation)
        .setState(WifiState.WIFI_STATE_IDLE)
        .setFailure(FailureReason.FAILURE_REASON_NONE)
        .setAutoConnect(true)
        .build()

    private fun isTerminal(operation: OperationStatus): Boolean = when (operation.state) {
        OperationState.OPERATION_STATE_SUCCEEDED,
        OperationState.OPERATION_STATE_FAILED,
        OperationState.OPERATION_STATE_CANCELED,
        -> true
        else -> false
    }
}
