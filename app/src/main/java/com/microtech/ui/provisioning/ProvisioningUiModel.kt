package com.microtech.ui.provisioning

import com.microtech.provisioning.ConnectionStage
import com.microtech.provisioning.StressSessionState

enum class ProvisioningRoute {
    SCANNER,
    CONNECTING,
    NETWORKS,
    OPERATION,
    SESSION,
    STRESS,
}

enum class PermissionStatus {
    UNKNOWN,
    GRANTED,
    DENIED,
    PERMANENTLY_DENIED,
}

enum class DemoScenario {
    SUCCESS,
    AUTHENTICATION_FAILURE,
    STORAGE_FAILURE,
    CONNECTION_TIMEOUT,
    RECONNECT,
}

enum class NetworkSecurityUi {
    OPEN,
    PERSONAL,
    UNSUPPORTED,
}

enum class WifiConnectionUi {
    UNAVAILABLE,
    IDLE,
    SCANNING,
    CONNECTING,
    OBTAINING_IP,
    CONNECTED,
    RETRY_WAIT,
    SUSPENDED,
    UNKNOWN,
}

enum class OperationKindUi {
    SCAN,
    SET_CREDENTIALS,
    DISCONNECT,
    RECONNECT,
    FORGET,
    SET_AUTO_CONNECT,
    UNKNOWN,
}

enum class OperationStateUi {
    RUNNING,
    SUCCEEDED,
    FAILED,
    CANCELED,
}

enum class EventModeUi {
    ENCRYPTED_NOTIFICATIONS,
    POLLING,
}

enum class ProvisioningErrorCode {
    CAMERA_PERMISSION,
    BLUETOOTH_PERMISSION,
    BLUETOOTH_DISABLED,
    INVALID_QR,
    DEVICE_NOT_FOUND,
    CONNECTION_TIMEOUT,
    SECURITY_AUTHENTICATION,
    DEVICE_MISMATCH,
    UNSUPPORTED_PROTOCOL,
    BUSY,
    NOT_FOUND,
    RADIO_UNAVAILABLE,
    INVALID_CREDENTIALS,
    WIFI_AUTHENTICATION,
    AP_NOT_FOUND,
    ASSOCIATION_TIMEOUT,
    DHCP_TIMEOUT,
    LINK_LOST,
    STORAGE,
    CANCELED,
    INTERNAL,
}

enum class UiMessage {
    SCAN_COMPLETE,
    OPERATION_CANCELED,
    WIFI_DISCONNECTED,
    WIFI_RECONNECTED,
    NETWORK_FORGOTTEN,
    AUTO_CONNECT_UPDATED,
    SESSION_CLOSED_BY_DEVICE,
    STATE_RESYNCHRONIZED,
}

data class UiError(
    val code: ProvisioningErrorCode,
    val recoverable: Boolean = true,
)

data class DeviceSessionUi(
    val deviceName: String,
    val deviceId: String,
    val firmwareVersion: String,
    val protocolVersion: String,
    val negotiatedMtu: Int,
    val eventMode: EventModeUi,
    val wifiState: WifiConnectionUi,
    val ssid: String?,
    val hasIpv4: Boolean,
    val savedProfile: Boolean,
    val profilePersisted: Boolean,
    val autoConnect: Boolean,
    val manualHold: Boolean,
    val supportsScan: Boolean,
    val supportsHiddenNetwork: Boolean,
    val supportsSavedNetworkManagement: Boolean,
    val supportsAutoConnectPolicy: Boolean,
    val maxSsidBytes: Int,
    val maxPasswordBytes: Int,
)

data class WifiNetworkUi(
    val id: String,
    val ssid: List<Byte>,
    val displayName: String,
    val rssi: Int,
    val channel: Int,
    val security: NetworkSecurityUi,
    val saved: Boolean,
) {
    val selectable: Boolean
        get() = security != NetworkSecurityUi.UNSUPPORTED
}

data class CredentialEditorUi(
    val knownNetworkId: String? = null,
    val ssid: List<Byte> = emptyList(),
    val displayName: String = "",
    val security: NetworkSecurityUi = NetworkSecurityUi.PERSONAL,
    val manualSsid: Boolean = false,
)

data class OperationUi(
    val id: Long,
    val kind: OperationKindUi,
    val state: OperationStateUi,
    val wifiState: WifiConnectionUi,
    val error: UiError? = null,
)

data class ScanUiState(
    val scanning: Boolean = false,
    val truncated: Boolean = false,
    val error: UiError? = null,
)

data class ProvisioningUiState(
    val route: ProvisioningRoute = ProvisioningRoute.SCANNER,
    val cameraPermission: PermissionStatus = PermissionStatus.UNKNOWN,
    val bluetoothPermission: PermissionStatus = PermissionStatus.UNKNOWN,
    val bluetoothEnabled: Boolean = false,
    val connectionStage: ConnectionStage = ConnectionStage.PREPARING,
    val reconnectAttempt: Int = 0,
    val deviceName: String? = null,
    val session: DeviceSessionUi? = null,
    val networks: List<WifiNetworkUi> = emptyList(),
    val scan: ScanUiState = ScanUiState(),
    val credentialEditor: CredentialEditorUi? = null,
    val operation: OperationUi? = null,
    val error: UiError? = null,
    val message: UiMessage? = null,
    val showDemoDialog: Boolean = false,
    val showForgetConfirmation: Boolean = false,
    val showFinishConfirmation: Boolean = false,
    val showStressCleanupConfirmation: Boolean = false,
    val showStressAbortConfirmation: Boolean = false,
    val demoMode: Boolean = false,
    val stressMode: Boolean = false,
    val stress: StressSessionState? = null,
)

sealed interface UiEffect {
    data object RequestCameraPermission : UiEffect
    data object RequestBluetoothPermissions : UiEffect
    data object RequestEnableBluetooth : UiEffect
    data object OpenAppSettings : UiEffect
}
