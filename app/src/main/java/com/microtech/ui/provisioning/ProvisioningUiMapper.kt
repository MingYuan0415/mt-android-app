package com.microtech.ui.provisioning

import com.microtech.provisioning.EventDeliveryMode
import com.microtech.provisioning.ProvisioningCompatibilityException
import com.microtech.provisioning.ProvisioningConnectionException
import com.microtech.provisioning.ProvisioningResponseException
import com.microtech.provisioning.SessionInfo
import com.microtech.provisioning.contract.v1.FailureReason
import com.microtech.provisioning.contract.v1.Feature
import com.microtech.provisioning.contract.v1.OperationState
import com.microtech.provisioning.contract.v1.OperationStatus
import com.microtech.provisioning.contract.v1.OperationType
import com.microtech.provisioning.contract.v1.ResponseCode
import com.microtech.provisioning.contract.v1.WifiNetwork
import com.microtech.provisioning.contract.v1.WifiSecurity
import com.microtech.provisioning.contract.v1.WifiSnapshot
import com.microtech.provisioning.contract.v1.WifiState
import kotlinx.coroutines.TimeoutCancellationException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeoutException

internal fun SessionInfo.toUi(snapshot: WifiSnapshot): DeviceSessionUi {
    val features = capabilities.featuresList.toSet()
    return DeviceSessionUi(
        deviceName = "MT-${capabilities.deviceId}",
        deviceId = capabilities.deviceId,
        firmwareVersion = capabilities.firmwareVersion.ifBlank { "-" },
        protocolVersion = "${capabilities.protocolVersion.major}.${capabilities.protocolVersion.minor}",
        negotiatedMtu = negotiatedMtu,
        eventMode = when (eventDeliveryMode) {
            EventDeliveryMode.ENCRYPTED_NOTIFICATIONS -> EventModeUi.ENCRYPTED_NOTIFICATIONS
            EventDeliveryMode.POLLING -> EventModeUi.POLLING
        },
        wifiState = snapshot.state.toUi(),
        ssid = snapshot.ssid.takeUnless { it.isEmpty }?.toByteArray()?.displaySsid(),
        hasIpv4 = snapshot.hasIpv4,
        savedProfile = snapshot.savedProfile,
        profilePersisted = snapshot.profilePersisted,
        autoConnect = snapshot.autoConnect,
        manualHold = snapshot.manualHold,
        supportsScan = Feature.FEATURE_WIFI_SCAN in features,
        supportsHiddenNetwork = Feature.FEATURE_HIDDEN_NETWORK in features,
        supportsSavedNetworkManagement = Feature.FEATURE_SAVED_NETWORK_MANAGEMENT in features,
        supportsAutoConnectPolicy = Feature.FEATURE_AUTO_CONNECT_POLICY in features,
        maxSsidBytes = capabilities.maxSsidBytes.toInt().coerceIn(1, 32),
        maxPasswordBytes = capabilities.maxPasswordBytes.toInt().coerceIn(8, 63),
    )
}

internal fun WifiNetwork.toUi(): WifiNetworkUi {
    val bytes = ssid.toByteArray()
    return WifiNetworkUi(
        id = bytes.toHex() + ":${security.number}:$channel",
        ssid = bytes.toList(),
        displayName = bytes.displaySsid(),
        rssi = rssi,
        channel = channel,
        security = security.toUi(),
        saved = saved,
    )
}

internal fun OperationStatus.toUi(snapshot: WifiSnapshot): OperationUi = OperationUi(
    id = operationId,
    kind = type.toUi(),
    state = state.toUi(),
    wifiState = snapshot.state.toUi(),
    error = failure.takeUnless { it == FailureReason.FAILURE_REASON_NONE }?.toUiError(),
)

internal fun Throwable.toUiError(): UiError = when (this) {
    is ProvisioningConnectionException.PermissionDenied ->
        UiError(ProvisioningErrorCode.BLUETOOTH_PERMISSION)
    is ProvisioningConnectionException.BluetoothDisabled ->
        UiError(ProvisioningErrorCode.BLUETOOTH_DISABLED)
    is ProvisioningConnectionException.DeviceNotFound ->
        UiError(ProvisioningErrorCode.DEVICE_NOT_FOUND)
    is ProvisioningConnectionException.SecurityAuthentication ->
        UiError(ProvisioningErrorCode.SECURITY_AUTHENTICATION)
    is ProvisioningCompatibilityException.UnsupportedProtocol ->
        UiError(ProvisioningErrorCode.UNSUPPORTED_PROTOCOL, recoverable = false)
    is ProvisioningCompatibilityException.DeviceMismatch ->
        UiError(ProvisioningErrorCode.DEVICE_MISMATCH, recoverable = false)
    is ProvisioningResponseException -> when {
        failure != FailureReason.FAILURE_REASON_UNSPECIFIED &&
            failure != FailureReason.FAILURE_REASON_NONE -> failure.toUiError()
        code == ResponseCode.RESPONSE_CODE_BUSY -> UiError(ProvisioningErrorCode.BUSY)
        code == ResponseCode.RESPONSE_CODE_NOT_FOUND -> UiError(ProvisioningErrorCode.NOT_FOUND)
        code == ResponseCode.RESPONSE_CODE_RADIO_UNAVAILABLE ->
            UiError(ProvisioningErrorCode.RADIO_UNAVAILABLE)
        code == ResponseCode.RESPONSE_CODE_INVALID_ARGUMENT ->
            UiError(ProvisioningErrorCode.INVALID_CREDENTIALS)
        code == ResponseCode.RESPONSE_CODE_UNSUPPORTED_VERSION ->
            UiError(ProvisioningErrorCode.UNSUPPORTED_PROTOCOL, recoverable = false)
        code == ResponseCode.RESPONSE_CODE_UNAUTHENTICATED ->
            UiError(ProvisioningErrorCode.SECURITY_AUTHENTICATION)
        else -> UiError(ProvisioningErrorCode.INTERNAL)
    }
    is TimeoutCancellationException -> UiError(ProvisioningErrorCode.CONNECTION_TIMEOUT)
    is TimeoutException -> UiError(ProvisioningErrorCode.CONNECTION_TIMEOUT)
    is SecurityException -> UiError(ProvisioningErrorCode.BLUETOOTH_PERMISSION)
    is IllegalArgumentException -> UiError(ProvisioningErrorCode.INVALID_CREDENTIALS)
    else -> UiError(ProvisioningErrorCode.INTERNAL)
}

internal fun FailureReason.toUiError(): UiError = when (this) {
    FailureReason.FAILURE_REASON_AUTHENTICATION ->
        UiError(ProvisioningErrorCode.WIFI_AUTHENTICATION)
    FailureReason.FAILURE_REASON_AP_NOT_FOUND -> UiError(ProvisioningErrorCode.AP_NOT_FOUND)
    FailureReason.FAILURE_REASON_ASSOCIATION_TIMEOUT ->
        UiError(ProvisioningErrorCode.ASSOCIATION_TIMEOUT)
    FailureReason.FAILURE_REASON_DHCP_TIMEOUT -> UiError(ProvisioningErrorCode.DHCP_TIMEOUT)
    FailureReason.FAILURE_REASON_LINK_LOST -> UiError(ProvisioningErrorCode.LINK_LOST)
    FailureReason.FAILURE_REASON_RADIO_UNAVAILABLE ->
        UiError(ProvisioningErrorCode.RADIO_UNAVAILABLE)
    FailureReason.FAILURE_REASON_STORAGE -> UiError(ProvisioningErrorCode.STORAGE)
    FailureReason.FAILURE_REASON_CANCELED -> UiError(ProvisioningErrorCode.CANCELED)
    else -> UiError(ProvisioningErrorCode.INTERNAL)
}

internal fun ByteArray.displaySsid(): String {
    val decoder = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    return runCatching { decoder.decode(ByteBuffer.wrap(this)).toString() }
        .getOrElse { "SSID ${toHex()}" }
}

private fun ByteArray.toHex(): String = joinToString("") { "%02X".format(it) }

private fun WifiSecurity.toUi(): NetworkSecurityUi = when (this) {
    WifiSecurity.WIFI_SECURITY_OPEN -> NetworkSecurityUi.OPEN
    WifiSecurity.WIFI_SECURITY_PERSONAL -> NetworkSecurityUi.PERSONAL
    else -> NetworkSecurityUi.UNSUPPORTED
}

private fun WifiState.toUi(): WifiConnectionUi = when (this) {
    WifiState.WIFI_STATE_UNAVAILABLE -> WifiConnectionUi.UNAVAILABLE
    WifiState.WIFI_STATE_IDLE -> WifiConnectionUi.IDLE
    WifiState.WIFI_STATE_SCANNING -> WifiConnectionUi.SCANNING
    WifiState.WIFI_STATE_CONNECTING -> WifiConnectionUi.CONNECTING
    WifiState.WIFI_STATE_OBTAINING_IP -> WifiConnectionUi.OBTAINING_IP
    WifiState.WIFI_STATE_CONNECTED -> WifiConnectionUi.CONNECTED
    WifiState.WIFI_STATE_RETRY_WAIT -> WifiConnectionUi.RETRY_WAIT
    WifiState.WIFI_STATE_SUSPENDED -> WifiConnectionUi.SUSPENDED
    else -> WifiConnectionUi.UNKNOWN
}

private fun OperationType.toUi(): OperationKindUi = when (this) {
    OperationType.OPERATION_TYPE_SCAN -> OperationKindUi.SCAN
    OperationType.OPERATION_TYPE_SET_CREDENTIALS -> OperationKindUi.SET_CREDENTIALS
    OperationType.OPERATION_TYPE_DISCONNECT -> OperationKindUi.DISCONNECT
    OperationType.OPERATION_TYPE_RECONNECT_SAVED -> OperationKindUi.RECONNECT
    OperationType.OPERATION_TYPE_FORGET_SAVED -> OperationKindUi.FORGET
    OperationType.OPERATION_TYPE_SET_AUTO_CONNECT -> OperationKindUi.SET_AUTO_CONNECT
    else -> OperationKindUi.UNKNOWN
}

private fun OperationState.toUi(): OperationStateUi = when (this) {
    OperationState.OPERATION_STATE_PENDING,
    OperationState.OPERATION_STATE_RUNNING,
    -> OperationStateUi.RUNNING
    OperationState.OPERATION_STATE_SUCCEEDED -> OperationStateUi.SUCCEEDED
    OperationState.OPERATION_STATE_FAILED -> OperationStateUi.FAILED
    OperationState.OPERATION_STATE_CANCELED -> OperationStateUi.CANCELED
    else -> throw ProvisioningCompatibilityException.UnsupportedProtocol()
}
