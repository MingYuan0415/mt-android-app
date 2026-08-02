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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

data class FakeProvisioningScenario(
    val deviceId: String = "A1B2C3",
    val credentialFailure: FailureReason = FailureReason.FAILURE_REASON_NONE,
    val storageFailureLeavesConnected: Boolean = true,
)

class FakeProvisioningTransport(
    private val scenario: FakeProvisioningScenario = FakeProvisioningScenario(),
) : ProvisioningTransport {
    private val mutableConnection = MutableStateFlow(TransportConnectionState.DISCONNECTED)
    private val mutableNotifications = MutableSharedFlow<ByteArray>()
    private var generation = 1L
    private var nextOperationId = 1L
    private var lastOperation = OperationStatus.getDefaultInstance()
    private var scan = ScanSnapshot.getDefaultInstance()
    private var snapshot = baseSnapshot()

    var connectionAttempts: Int = 0
        private set

    override val connectionState = mutableConnection.asStateFlow()
    override val notifications = mutableNotifications.asSharedFlow()
    override val negotiatedMtu: Int = 23

    override suspend fun connect(bootstrap: ProvisioningBootstrap) {
        require(bootstrap.deviceId == scenario.deviceId) { "Fake device ID does not match" }
        connectionAttempts++
        mutableConnection.value = TransportConnectionState.CONNECTED
    }

    override suspend fun enableNotifications(): Boolean = false

    override suspend fun exchange(request: ByteArray): ByteArray {
        val message = ProvisioningRequest.parseFrom(request)
        if (message.protocolMajor != ProvisioningConstants.PROTOCOL_MAJOR) {
            return response(message, ResponseCode.RESPONSE_CODE_UNSUPPORTED_VERSION).build().toByteArray()
        }
        val response = when (message.bodyCase) {
            ProvisioningRequest.BodyCase.GET_CAPABILITIES -> response(message)
                .setCapabilities(capabilities())
            ProvisioningRequest.BodyCase.GET_SNAPSHOT -> response(message)
                .setSnapshot(snapshot)
            ProvisioningRequest.BodyCase.GET_OPERATION -> {
                if (message.getOperation.operationId == lastOperation.operationId) {
                    response(message).setOperation(lastOperation)
                } else {
                    response(message, ResponseCode.RESPONSE_CODE_NOT_FOUND)
                }
            }
            ProvisioningRequest.BodyCase.START_SCAN -> {
                val operation = terminalOperation(OperationType.OPERATION_TYPE_SCAN)
                scan = ScanSnapshot.newBuilder()
                    .setGeneration(++generation)
                    .addNetworks(
                        WifiNetwork.newBuilder()
                            .setSsid(ByteString.copyFromUtf8("MT-Test"))
                            .setRssi(-42)
                            .setChannel(6)
                            .setSecurity(WifiSecurity.WIFI_SECURITY_PERSONAL),
                    )
                    .build()
                accepted(message, operation)
            }
            ProvisioningRequest.BodyCase.GET_SCAN_RESULTS -> response(message).setScanResults(scan)
            ProvisioningRequest.BodyCase.SET_CREDENTIALS -> {
                val failure = scenario.credentialFailure
                val succeeded = failure == FailureReason.FAILURE_REASON_NONE
                val operation = terminalOperation(
                    OperationType.OPERATION_TYPE_SET_CREDENTIALS,
                    failure,
                )
                val credentials = message.setCredentials.credentials
                snapshot = snapshot.toBuilder()
                    .setGeneration(++generation)
                    .setState(
                        if (succeeded || (failure == FailureReason.FAILURE_REASON_STORAGE &&
                                scenario.storageFailureLeavesConnected)
                        ) WifiState.WIFI_STATE_CONNECTED else WifiState.WIFI_STATE_IDLE,
                    )
                    .setFailure(failure)
                    .setSsid(credentials.ssid)
                    .setHasIpv4(succeeded || failure == FailureReason.FAILURE_REASON_STORAGE)
                    .setSavedProfile(succeeded)
                    .setProfilePersisted(succeeded)
                    .setLastOperation(operation)
                    .build()
                accepted(message, operation)
            }
            ProvisioningRequest.BodyCase.CANCEL_OPERATION -> {
                val operation = terminalOperation(
                    lastOperation.type,
                    FailureReason.FAILURE_REASON_CANCELED,
                    OperationState.OPERATION_STATE_CANCELED,
                    message.cancelOperation.operationId,
                )
                response(message).setOperation(operation)
            }
            ProvisioningRequest.BodyCase.DISCONNECT -> {
                val operation = terminalOperation(OperationType.OPERATION_TYPE_DISCONNECT)
                snapshot = snapshot.toBuilder()
                    .setGeneration(++generation)
                    .setState(WifiState.WIFI_STATE_IDLE)
                    .setHasIpv4(false)
                    .setManualHold(true)
                    .setLastOperation(operation)
                    .build()
                accepted(message, operation)
            }
            ProvisioningRequest.BodyCase.RECONNECT_SAVED -> {
                if (!snapshot.savedProfile) {
                    response(message, ResponseCode.RESPONSE_CODE_NOT_FOUND)
                } else {
                    val operation = terminalOperation(OperationType.OPERATION_TYPE_RECONNECT_SAVED)
                    snapshot = snapshot.toBuilder()
                        .setGeneration(++generation)
                        .setState(WifiState.WIFI_STATE_CONNECTED)
                        .setHasIpv4(true)
                        .setManualHold(false)
                        .setLastOperation(operation)
                        .build()
                    accepted(message, operation)
                }
            }
            ProvisioningRequest.BodyCase.FORGET_SAVED -> {
                val operation = terminalOperation(OperationType.OPERATION_TYPE_FORGET_SAVED)
                snapshot = baseSnapshot().toBuilder()
                    .setGeneration(++generation)
                    .setManualHold(true)
                    .setLastOperation(operation)
                    .build()
                accepted(message, operation)
            }
            ProvisioningRequest.BodyCase.SET_AUTO_CONNECT -> {
                val operation = terminalOperation(OperationType.OPERATION_TYPE_SET_AUTO_CONNECT)
                snapshot = snapshot.toBuilder()
                    .setGeneration(++generation)
                    .setAutoConnect(message.setAutoConnect.enabled)
                    .setLastOperation(operation)
                    .build()
                accepted(message, operation)
            }
            ProvisioningRequest.BodyCase.SUBSCRIBE_EVENTS -> response(message)
                .setEventSubscription(
                    SubscribeEventsResponse.newBuilder()
                        .setSnapshot(snapshot)
                        .setNotificationsEnabled(false),
                )
            ProvisioningRequest.BodyCase.FINISH_SESSION -> response(message)
            else -> response(message, ResponseCode.RESPONSE_CODE_INVALID_ARGUMENT)
        }
        return response.build().toByteArray()
    }

    override suspend fun disconnect() {
        mutableConnection.value = TransportConnectionState.DISCONNECTED
    }

    fun simulateUnexpectedDisconnect() {
        mutableConnection.value = TransportConnectionState.DISCONNECTED
    }

    private fun response(
        request: ProvisioningRequest,
        code: ResponseCode = ResponseCode.RESPONSE_CODE_OK,
    ): ProvisioningResponse.Builder = ProvisioningResponse.newBuilder()
        .setRequestId(request.requestId)
        .setCode(code)

    private fun accepted(
        request: ProvisioningRequest,
        operation: OperationStatus,
    ): ProvisioningResponse.Builder = response(request).setOperationAccepted(
        OperationAccepted.newBuilder().setOperation(operation),
    )

    private fun terminalOperation(
        type: OperationType,
        failure: FailureReason = FailureReason.FAILURE_REASON_NONE,
        state: OperationState = if (failure == FailureReason.FAILURE_REASON_NONE) {
            OperationState.OPERATION_STATE_SUCCEEDED
        } else {
            OperationState.OPERATION_STATE_FAILED
        },
        operationId: Long = nextOperationId++,
    ): OperationStatus = OperationStatus.newBuilder()
        .setOperationId(operationId)
        .setType(type)
        .setState(state)
        .setFailure(failure)
        .build()
        .also { lastOperation = it }

    private fun capabilities(): Capabilities = Capabilities.newBuilder()
        .setProtocolVersion(ProtocolVersion.newBuilder().setMajor(1).setMinor(0))
        .setFirmwareVersion("fake-0.1")
        .setDeviceId(scenario.deviceId)
        .addFeatures(Feature.FEATURE_WIFI_SCAN)
        .addFeatures(Feature.FEATURE_HIDDEN_NETWORK)
        .addFeatures(Feature.FEATURE_SAVED_NETWORK_MANAGEMENT)
        .addFeatures(Feature.FEATURE_AUTO_CONNECT_POLICY)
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
}
