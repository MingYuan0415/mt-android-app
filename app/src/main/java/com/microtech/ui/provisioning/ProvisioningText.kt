package com.microtech.ui.provisioning

import androidx.annotation.StringRes
import com.microtech.R
import com.microtech.provisioning.ConnectionStage

@StringRes
internal fun ConnectionStage.labelRes(): Int = when (this) {
    ConnectionStage.PREPARING -> R.string.connection_preparing
    ConnectionStage.SCANNING -> R.string.connection_scanning
    ConnectionStage.CONNECTING -> R.string.connection_connecting
    ConnectionStage.NEGOTIATING -> R.string.connection_negotiating
    ConnectionStage.AUTHENTICATING -> R.string.connection_authenticating
    ConnectionStage.SYNCING -> R.string.connection_syncing
}

@StringRes
internal fun OperationKindUi.titleRes(): Int = when (this) {
    OperationKindUi.SCAN -> R.string.operation_title_scan
    OperationKindUi.SET_CREDENTIALS -> R.string.operation_title_credentials
    OperationKindUi.DISCONNECT -> R.string.operation_title_disconnect
    OperationKindUi.RECONNECT -> R.string.operation_title_reconnect
    OperationKindUi.FORGET -> R.string.operation_title_forget
    OperationKindUi.SET_AUTO_CONNECT -> R.string.operation_title_auto_connect
    OperationKindUi.UNKNOWN -> R.string.operation_running
}

@StringRes
internal fun WifiConnectionUi.labelRes(): Int = when (this) {
    WifiConnectionUi.CONNECTED -> R.string.wifi_connected
    WifiConnectionUi.CONNECTING -> R.string.wifi_connecting
    WifiConnectionUi.OBTAINING_IP -> R.string.wifi_obtaining_ip
    WifiConnectionUi.RETRY_WAIT -> R.string.wifi_retry_wait
    WifiConnectionUi.SUSPENDED -> R.string.wifi_suspended
    WifiConnectionUi.UNAVAILABLE -> R.string.wifi_unavailable
    else -> R.string.wifi_disconnected
}

@StringRes
internal fun UiMessage.labelRes(): Int = when (this) {
    UiMessage.SCAN_COMPLETE -> R.string.message_scan_complete
    UiMessage.OPERATION_CANCELED -> R.string.message_operation_canceled
    UiMessage.WIFI_DISCONNECTED -> R.string.message_wifi_disconnected
    UiMessage.WIFI_RECONNECTED -> R.string.message_wifi_reconnected
    UiMessage.NETWORK_FORGOTTEN -> R.string.message_network_forgotten
    UiMessage.AUTO_CONNECT_UPDATED -> R.string.message_auto_connect_updated
    UiMessage.SESSION_CLOSED_BY_DEVICE -> R.string.message_session_closed
    UiMessage.STATE_RESYNCHRONIZED -> R.string.message_state_resynchronized
}

@StringRes
internal fun ProvisioningErrorCode.titleRes(): Int = when (this) {
    ProvisioningErrorCode.CAMERA_PERMISSION -> R.string.error_camera_permission_title
    ProvisioningErrorCode.BLUETOOTH_PERMISSION -> R.string.error_bluetooth_permission_title
    ProvisioningErrorCode.BLUETOOTH_DISABLED -> R.string.error_bluetooth_disabled_title
    ProvisioningErrorCode.INVALID_QR -> R.string.error_invalid_qr_title
    ProvisioningErrorCode.DEVICE_NOT_FOUND -> R.string.error_device_not_found_title
    ProvisioningErrorCode.CONNECTION_TIMEOUT -> R.string.error_timeout_title
    ProvisioningErrorCode.SECURITY_AUTHENTICATION -> R.string.error_security_title
    ProvisioningErrorCode.DEVICE_MISMATCH -> R.string.error_device_mismatch_title
    ProvisioningErrorCode.UNSUPPORTED_PROTOCOL -> R.string.error_protocol_title
    ProvisioningErrorCode.BUSY -> R.string.error_busy_title
    ProvisioningErrorCode.NOT_FOUND -> R.string.error_not_found_title
    ProvisioningErrorCode.RADIO_UNAVAILABLE -> R.string.error_radio_title
    ProvisioningErrorCode.INVALID_CREDENTIALS -> R.string.error_credentials_title
    ProvisioningErrorCode.WIFI_AUTHENTICATION -> R.string.error_wifi_auth_title
    ProvisioningErrorCode.AP_NOT_FOUND -> R.string.error_ap_not_found_title
    ProvisioningErrorCode.ASSOCIATION_TIMEOUT -> R.string.error_association_title
    ProvisioningErrorCode.DHCP_TIMEOUT -> R.string.error_dhcp_title
    ProvisioningErrorCode.LINK_LOST -> R.string.error_link_lost_title
    ProvisioningErrorCode.STORAGE -> R.string.error_storage_title
    ProvisioningErrorCode.CANCELED -> R.string.error_canceled_title
    ProvisioningErrorCode.INTERNAL -> R.string.error_internal_title
}

@StringRes
internal fun ProvisioningErrorCode.bodyRes(): Int = when (this) {
    ProvisioningErrorCode.CAMERA_PERMISSION -> R.string.error_camera_permission_body
    ProvisioningErrorCode.BLUETOOTH_PERMISSION -> R.string.error_bluetooth_permission_body
    ProvisioningErrorCode.BLUETOOTH_DISABLED -> R.string.error_bluetooth_disabled_body
    ProvisioningErrorCode.INVALID_QR -> R.string.error_invalid_qr_body
    ProvisioningErrorCode.DEVICE_NOT_FOUND -> R.string.error_device_not_found_body
    ProvisioningErrorCode.CONNECTION_TIMEOUT -> R.string.error_timeout_body
    ProvisioningErrorCode.SECURITY_AUTHENTICATION -> R.string.error_security_body
    ProvisioningErrorCode.DEVICE_MISMATCH -> R.string.error_device_mismatch_body
    ProvisioningErrorCode.UNSUPPORTED_PROTOCOL -> R.string.error_protocol_body
    ProvisioningErrorCode.BUSY -> R.string.error_busy_body
    ProvisioningErrorCode.NOT_FOUND -> R.string.error_not_found_body
    ProvisioningErrorCode.RADIO_UNAVAILABLE -> R.string.error_radio_body
    ProvisioningErrorCode.INVALID_CREDENTIALS -> R.string.error_credentials_body
    ProvisioningErrorCode.WIFI_AUTHENTICATION -> R.string.error_wifi_auth_body
    ProvisioningErrorCode.AP_NOT_FOUND -> R.string.error_ap_not_found_body
    ProvisioningErrorCode.ASSOCIATION_TIMEOUT -> R.string.error_association_body
    ProvisioningErrorCode.DHCP_TIMEOUT -> R.string.error_dhcp_body
    ProvisioningErrorCode.LINK_LOST -> R.string.error_link_lost_body
    ProvisioningErrorCode.STORAGE -> R.string.error_storage_body
    ProvisioningErrorCode.CANCELED -> R.string.error_canceled_body
    ProvisioningErrorCode.INTERNAL -> R.string.error_internal_body
}
