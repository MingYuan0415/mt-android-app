package com.microtech.ui.devicelink

import com.microtech.link.v1.Operation
import com.microtech.link.v1.OperationPhase
import com.microtech.link.v1.V1DeviceCandidate
import com.microtech.link.v1.V1Info
import com.microtech.link.v1.V1PairingFailureReason
import com.microtech.link.v1.V1WifiStatus
import com.microtech.link.v1.WifiFailure
import com.microtech.link.v1.WifiSecurity
import com.microtech.link.v1.WifiState
import com.microtech.session.DeviceConnectionPhase
import com.microtech.session.DeviceLinkSessionState
import com.microtech.session.DeviceOperationPhase
import com.microtech.session.V1PairingPhase
import com.microtech.session.V1PairingState
import com.microtech.session.WifiScanPhase
import com.microtech.ui.theme.DeviceStatusTone
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The single primary action a connection state can offer. */
enum class ConnectionPrimaryAction {
    FIND_DEVICE,
    CONNECT,
    RECONNECT,
    MANAGE_WIFI,
}

data class ConnectionPresentation(
    val phaseLabel: String,
    val tone: DeviceStatusTone,
    val primaryAction: ConnectionPrimaryAction,
    val primaryLabel: String,
    val canCancel: Boolean,
    val showPairingGuidance: Boolean,
)

/**
 * Resolves the connection surface from persisted session state.
 * Kept pure so the state-to-copy matrix can be unit tested without Compose.
 */
fun connectionPresentation(
    state: DeviceLinkSessionState,
    hostReady: Boolean,
): ConnectionPresentation {
    val pairingVisible = state.pairing.phase != V1PairingPhase.IDLE ||
        state.connectionPhase == DeviceConnectionPhase.WAITING_FOR_SYSTEM_CONFIRMATION ||
        state.connectionPhase == DeviceConnectionPhase.WAITING_FOR_DEVICE_CONFIRMATION
    if (!hostReady) {
        return ConnectionPresentation(
            phaseLabel = "蓝牙不可用",
            tone = DeviceStatusTone.FAULT,
            primaryAction = ConnectionPrimaryAction.FIND_DEVICE,
            primaryLabel = "查找附近设备",
            canCancel = false,
            showPairingGuidance = false,
        )
    }
    if (state.bondReplacementInProgress) {
        return ConnectionPresentation(
            phaseLabel = "已清除旧设备选择",
            tone = DeviceStatusTone.ATTENTION,
            primaryAction = ConnectionPrimaryAction.FIND_DEVICE,
            primaryLabel = "扫描设备",
            canCancel = false,
            showPairingGuidance = pairingVisible,
        )
    }
    if (state.selectedDeviceAddress == null) {
        return ConnectionPresentation(
            phaseLabel = "未选择设备",
            tone = DeviceStatusTone.IDLE,
            primaryAction = ConnectionPrimaryAction.FIND_DEVICE,
            primaryLabel = "查找附近设备",
            canCancel = false,
            showPairingGuidance = pairingVisible,
        )
    }
    return when {
        state.connected -> ConnectionPresentation(
            phaseLabel = "已连接",
            tone = DeviceStatusTone.CONNECTED,
            primaryAction = ConnectionPrimaryAction.MANAGE_WIFI,
            primaryLabel = "管理 Wi-Fi",
            canCancel = false,
            showPairingGuidance = false,
        )
        state.connectionPhase == DeviceConnectionPhase.CONNECTING -> ConnectionPresentation(
            phaseLabel = when {
                state.pairing.phase == V1PairingPhase.AUTHENTICATED -> "正在同步设备"
                state.lastCommand?.startsWith("RECONNECT") == true -> "正在恢复连接"
                else -> "正在连接"
            },
            tone = DeviceStatusTone.WORKING,
            primaryAction = ConnectionPrimaryAction.CONNECT,
            primaryLabel = "正在连接…",
            canCancel = true,
            showPairingGuidance = pairingVisible,
        )
        state.connectionPhase == DeviceConnectionPhase.WAITING_FOR_SYSTEM_CONFIRMATION ->
            ConnectionPresentation(
                phaseLabel = "等待手机确认",
                tone = DeviceStatusTone.ATTENTION,
                primaryAction = ConnectionPrimaryAction.CONNECT,
                primaryLabel = "等待确认…",
                canCancel = true,
                showPairingGuidance = true,
            )
        state.connectionPhase == DeviceConnectionPhase.WAITING_FOR_DEVICE_CONFIRMATION ->
            ConnectionPresentation(
                phaseLabel = "等待设备确认",
                tone = DeviceStatusTone.ATTENTION,
                primaryAction = ConnectionPrimaryAction.CONNECT,
                primaryLabel = "等待确认…",
                canCancel = true,
                showPairingGuidance = true,
            )
        state.connectionPhase == DeviceConnectionPhase.DISCONNECTING -> ConnectionPresentation(
            phaseLabel = "正在断开",
            tone = DeviceStatusTone.WORKING,
            primaryAction = ConnectionPrimaryAction.CONNECT,
            primaryLabel = "正在断开…",
            canCancel = false,
            showPairingGuidance = false,
        )
        state.connectionPhase == DeviceConnectionPhase.FAILED -> ConnectionPresentation(
            phaseLabel = "连接失败",
            tone = DeviceStatusTone.FAULT,
            primaryAction = ConnectionPrimaryAction.RECONNECT,
            primaryLabel = "重新连接",
            canCancel = false,
            showPairingGuidance = pairingVisible,
        )
        state.connectionPhase == DeviceConnectionPhase.DEVICE_SELECTED -> ConnectionPresentation(
            phaseLabel = "已选择设备",
            tone = DeviceStatusTone.IDLE,
            primaryAction = ConnectionPrimaryAction.CONNECT,
            primaryLabel = "连接设备",
            canCancel = false,
            showPairingGuidance = pairingVisible,
        )
        else -> ConnectionPresentation(
            phaseLabel = "未连接",
            tone = DeviceStatusTone.IDLE,
            primaryAction = ConnectionPrimaryAction.CONNECT,
            primaryLabel = "连接设备",
            canCancel = false,
            showPairingGuidance = pairingVisible,
        )
    }
}

/** Action offered by the current Wi-Fi status card. */
enum class WifiStatusAction {
    SCAN_NETWORKS,
    CONNECT_SAVED,
    MANAGE_NETWORK,
    RETRY_CONNECTION,
    CONFIGURE_NETWORK,
}

data class WifiPresentation(
    val title: String,
    val ssid: String?,
    val failure: WifiFailure,
    val detail: String?,
    val tone: DeviceStatusTone,
    val action: WifiStatusAction?,
    val canDisconnect: Boolean,
    val canForget: Boolean,
    val isWorkingState: Boolean,
)

fun wifiPresentation(wifi: V1WifiStatus?): WifiPresentation {
    if (wifi == null) {
        return WifiPresentation(
            title = "正在读取网络状态",
            ssid = null,
            failure = WifiFailure.NONE,
            detail = "正在从设备读取 Wi-Fi 状态",
            tone = DeviceStatusTone.IDLE,
            action = null,
            canDisconnect = false,
            canForget = false,
            isWorkingState = false,
        )
    }
    val ssid = wifi.profileSsid.decodeToString().ifBlank { null }
    val failureText = wifiFailureLabel(wifi.failure).takeIf { wifi.failure != WifiFailure.NONE }
    return when (wifi.state) {
        WifiState.UNAVAILABLE -> WifiPresentation(
            title = "设备 Wi-Fi 不可用",
            ssid = null,
            failure = wifi.failure,
            detail = failureText,
            tone = DeviceStatusTone.FAULT,
            action = null,
            canDisconnect = false,
            canForget = false,
            isWorkingState = false,
        )
        WifiState.IDLE -> WifiPresentation(
            title = if (ssid == null) "未配置网络" else "已保存网络",
            ssid = ssid,
            failure = WifiFailure.NONE,
            detail = if (ssid == null) "扫描设备附近网络，或手动输入隐藏网络" else null,
            tone = DeviceStatusTone.IDLE,
            action = if (ssid == null) WifiStatusAction.SCAN_NETWORKS else WifiStatusAction.CONNECT_SAVED,
            canDisconnect = false,
            canForget = ssid != null,
            isWorkingState = false,
        )
        WifiState.SCANNING -> WifiPresentation(
            title = "正在扫描网络",
            ssid = ssid,
            failure = WifiFailure.NONE,
            detail = "设备正在查找附近的 Wi-Fi 网络",
            tone = DeviceStatusTone.WORKING,
            action = null,
            canDisconnect = false,
            canForget = false,
            isWorkingState = true,
        )
        WifiState.CONNECTING -> WifiPresentation(
            title = "正在连接",
            ssid = ssid,
            failure = WifiFailure.NONE,
            detail = "正在连接设备已保存的网络",
            tone = DeviceStatusTone.WORKING,
            action = null,
            canDisconnect = false,
            canForget = false,
            isWorkingState = true,
        )
        WifiState.CONNECTED -> WifiPresentation(
            title = "已连接",
            ssid = ssid,
            failure = WifiFailure.NONE,
            detail = null,
            tone = DeviceStatusTone.CONNECTED,
            action = WifiStatusAction.MANAGE_NETWORK,
            canDisconnect = true,
            canForget = true,
            isWorkingState = false,
        )
        WifiState.ERROR -> WifiPresentation(
            title = "连接异常",
            ssid = ssid,
            failure = wifi.failure,
            detail = failureText,
            tone = DeviceStatusTone.FAULT,
            action = if (ssid == null) WifiStatusAction.CONFIGURE_NETWORK else WifiStatusAction.RETRY_CONNECTION,
            canDisconnect = false,
            canForget = ssid != null,
            isWorkingState = false,
        )
    }
}

data class WifiConnectionGuard(
    val enabled: Boolean,
    val hint: String,
)

/**
 * CONNECT has no SSID parameter: the device always joins the profile it has stored.
 * Refuse to offer it when the visible form describes a different, unsaved network.
 */
fun wifiConnectionGuard(wifi: V1WifiStatus?, formSsid: String): WifiConnectionGuard {
    val savedSsid = wifi?.profileSsid?.decodeToString()?.ifBlank { null }
    if (savedSsid == null) {
        return WifiConnectionGuard(false, "先保存网络凭据，再连接 Wi-Fi")
    }
    if (wifi.state in setOf(WifiState.SCANNING, WifiState.CONNECTING)) {
        return WifiConnectionGuard(false, "设备正在处理网络操作")
    }
    if (formSsid.isNotBlank() && formSsid != savedSsid) {
        return WifiConnectionGuard(false, "请先保存当前网络，或清空表单后连接已保存的网络")
    }
    return WifiConnectionGuard(true, "将连接设备已保存的网络：$savedSsid")
}

data class OperationActivity(
    val label: String,
    val waitingForDevice: Boolean,
)

/** A single operation surface shared by the device, Wi-Fi and settings screens. */
fun operationActivity(state: DeviceLinkSessionState): OperationActivity? {
    if (state.busy) {
        return OperationActivity(
            label = commandLabel(state.lastCommand),
            waitingForDevice = false,
        )
    }
    if (state.recoveryRequired) return OperationActivity("操作结果待查询", waitingForDevice = false)
    if (state.operationPhase == DeviceOperationPhase.TERMINAL_PENDING_ACK) {
        return OperationActivity("操作已完成，等待确认", waitingForDevice = false)
    }
    val operation = state.operation
    if (operation != null && operation.phase == OperationPhase.ACTIVE) {
        return OperationActivity(
            label = "设备正在${operationLabel(operation.operation)}…",
            waitingForDevice = true,
        )
    }
    if (state.pendingOperationId != null) {
        return OperationActivity(label = "设备正在处理操作…", waitingForDevice = true)
    }
    if (state.wifiSelection.phase == WifiScanPhase.SCANNING) {
        return OperationActivity(label = "设备正在扫描 Wi-Fi 网络…", waitingForDevice = true)
    }
    return null
}

fun commandLabel(command: String?): String = when {
    command == null -> "正在处理…"
    command.startsWith("RECONNECT") -> "正在恢复连接…"
    command == "CONNECT_DEVICE" -> "正在连接设备…"
    command == "BLE_SCAN" -> "正在扫描设备…"
    command == "SCAN" -> "正在扫描 Wi-Fi 网络…"
    command == "SET_CREDENTIALS" -> "正在保存网络凭据…"
    command == "CONNECT" -> "正在连接 Wi-Fi…"
    command == "DISCONNECT" -> "正在断开 Wi-Fi…"
    command == "FORGET" -> "正在删除网络配置…"
    command == "GET_STATUS" -> "正在刷新状态…"
    command == "GET_OPERATION" -> "正在查询操作记录…"
    command == "ACK_OPERATION" -> "正在同步操作结果…"
    else -> "正在处理 $command…"
}

enum class PairingSettingsAction {
    OPEN_SETTINGS,
    RECOVER_BOND,
}

data class PairingPresentation(
    val title: String,
    val body: String,
    val tone: DeviceStatusTone,
    val settingsAction: PairingSettingsAction?,
    val showRetry: Boolean,
)

/** Never offers confirm/reject: Android owns the pairing UI. */
fun pairingPresentation(
    pairing: V1PairingState,
    connectionPhase: DeviceConnectionPhase,
): PairingPresentation? {
    val waitingForSystem = pairing.phase == V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION ||
        connectionPhase == DeviceConnectionPhase.WAITING_FOR_SYSTEM_CONFIRMATION
    val waitingForDevice = connectionPhase == DeviceConnectionPhase.WAITING_FOR_DEVICE_CONFIRMATION
    return when {
        pairing.phase == V1PairingPhase.AUTHENTICATED &&
            connectionPhase == DeviceConnectionPhase.CONNECTING -> PairingPresentation(
            title = "配对完成",
            body = "安全配对已完成，正在同步设备状态。",
            tone = DeviceStatusTone.CONNECTED,
            settingsAction = null,
            showRetry = false,
        )
        waitingForSystem -> PairingPresentation(
            title = "等待手机确认配对",
            body = "Android 系统会显示配对请求，MIUI 可能只在通知栏显示。请核对数字一致并确认。" +
                "切换到系统设置不会中断本次配对（最长 120 秒）。",
            tone = DeviceStatusTone.ATTENTION,
            settingsAction = PairingSettingsAction.OPEN_SETTINGS,
            showRetry = false,
        )
        waitingForDevice -> PairingPresentation(
            title = "等待设备确认配对",
            body = "请在设备上确认与手机相同的数字。",
            tone = DeviceStatusTone.ATTENTION,
            settingsAction = PairingSettingsAction.OPEN_SETTINGS,
            showRetry = false,
        )
        pairing.phase == V1PairingPhase.OPENING_WINDOW -> PairingPresentation(
            title = "准备配对",
            body = "请在设备上打开配对窗口。",
            tone = DeviceStatusTone.ATTENTION,
            settingsAction = null,
            showRetry = false,
        )
        pairing.phase == V1PairingPhase.FAILED -> when (pairing.failureReason) {
            V1PairingFailureReason.STALE_BOND -> PairingPresentation(
                title = "旧绑定已失效",
                body = (pairing.error ?: "手机里保存的旧绑定无法通过认证。") +
                    " 请在系统蓝牙设置中取消该设备的配对，然后返回重新扫描。",
                tone = DeviceStatusTone.FAULT,
                settingsAction = PairingSettingsAction.RECOVER_BOND,
                showRetry = false,
            )
            V1PairingFailureReason.BOND_START_FAILED -> PairingPresentation(
                title = "无法启动系统配对",
                body = pairing.error ?: "请在系统蓝牙设置中完成配对后重试。",
                tone = DeviceStatusTone.FAULT,
                settingsAction = PairingSettingsAction.OPEN_SETTINGS,
                showRetry = true,
            )
            else -> PairingPresentation(
                title = "配对失败",
                body = pairing.error ?: "请重试，或打开系统蓝牙设置检查配对状态。",
                tone = DeviceStatusTone.FAULT,
                settingsAction = PairingSettingsAction.OPEN_SETTINGS,
                showRetry = true,
            )
        }
        else -> null
    }
}

/** Suppress the global banner when the pairing card already carries the same message. */
fun shouldShowErrorBanner(state: DeviceLinkSessionState): Boolean {
    val error = state.error ?: return false
    if (error.isBlank()) return false
    return !(state.pairing.phase == V1PairingPhase.FAILED && error == state.pairing.error)
}

fun shouldShowPairingNotice(state: DeviceLinkSessionState): Boolean =
    state.pairing.phase == V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION ||
        state.pairing.phase == V1PairingPhase.FAILED ||
        state.connectionPhase == DeviceConnectionPhase.WAITING_FOR_SYSTEM_CONFIRMATION ||
        state.connectionPhase == DeviceConnectionPhase.WAITING_FOR_DEVICE_CONFIRMATION

fun selectedCandidate(state: DeviceLinkSessionState): V1DeviceCandidate? {
    val address = state.selectedDeviceAddress ?: return null
    return state.knownDevices[deviceKey(address)]?.candidate
        ?: state.devices.firstOrNull { it.address.equals(address, ignoreCase = true) }
}

fun deviceDisplayName(candidate: V1DeviceCandidate?): String =
    candidate?.name?.takeIf { it.isNotBlank() } ?: "MicroTech 设备"

fun deviceKey(address: String): String = address.uppercase(Locale.US)

fun shortAddress(address: String?): String {
    if (address.isNullOrBlank()) return "未选择设备"
    val compact = address.replace(":", "")
    return if (compact.length <= 6) address else "…:${compact.takeLast(6).chunked(2).joinToString(":")}"
}

fun rssiBars(rssiDbm: Int): Int = when {
    rssiDbm >= -55 -> 4
    rssiDbm >= -65 -> 3
    rssiDbm >= -75 -> 2
    else -> 1
}

fun operationLabel(operation: Operation): String = when (operation) {
    Operation.SCAN -> "扫描网络"
    Operation.SET_CREDENTIALS -> "保存网络凭据"
    Operation.CONNECT -> "连接 Wi-Fi"
    Operation.DISCONNECT -> "断开 Wi-Fi"
    Operation.FORGET -> "忘记网络"
}

fun operationPhaseLabel(phase: OperationPhase): String = when (phase) {
    OperationPhase.ACTIVE -> "执行中"
    OperationPhase.SUCCEEDED -> "成功"
    OperationPhase.FAILED -> "失败"
}

fun wifiStateLabel(state: WifiState): String = when (state) {
    WifiState.UNAVAILABLE -> "不可用"
    WifiState.IDLE -> "空闲"
    WifiState.SCANNING -> "正在扫描"
    WifiState.CONNECTING -> "正在连接"
    WifiState.CONNECTED -> "已连接"
    WifiState.ERROR -> "异常"
}

fun wifiFailureLabel(failure: WifiFailure): String = when (failure) {
    WifiFailure.NONE -> "无"
    WifiFailure.AUTHENTICATION -> "认证失败，请检查密码"
    WifiFailure.AP_NOT_FOUND -> "未找到该 Wi-Fi 网络"
    WifiFailure.TIMEOUT -> "操作超时"
    WifiFailure.LINK_LOST -> "网络连接已断开"
    WifiFailure.RADIO -> "设备无线模块异常"
    WifiFailure.STORAGE -> "设备存储异常"
    WifiFailure.INTERNAL -> "设备内部错误"
}

fun wifiSecurityLabel(security: WifiSecurity): String = when (security) {
    WifiSecurity.OPEN -> "开放网络"
    WifiSecurity.PERSONAL -> "个人网络"
}

fun pairingPhaseLabel(phase: V1PairingPhase): String = when (phase) {
    V1PairingPhase.IDLE -> "空闲"
    V1PairingPhase.OPENING_WINDOW -> "准备配对"
    V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION -> "等待系统确认"
    V1PairingPhase.AUTHENTICATED -> "已认证"
    V1PairingPhase.FAILED -> "配对失败"
}

fun connectionPhaseLabel(phase: DeviceConnectionPhase): String = when (phase) {
    DeviceConnectionPhase.IDLE -> "空闲"
    DeviceConnectionPhase.DEVICE_SELECTED -> "已选择设备"
    DeviceConnectionPhase.CONNECTING -> "正在连接"
    DeviceConnectionPhase.WAITING_FOR_SYSTEM_CONFIRMATION -> "等待手机确认"
    DeviceConnectionPhase.WAITING_FOR_DEVICE_CONFIRMATION -> "等待设备确认"
    DeviceConnectionPhase.CONNECTED -> "已连接"
    DeviceConnectionPhase.DISCONNECTING -> "正在断开"
    DeviceConnectionPhase.FAILED -> "连接失败"
}

fun firmwareLabel(info: V1Info?): String? = info?.let {
    "固件 ${it.firmwareMajor}.${it.firmwareMinor}.${it.firmwarePatch}"
}

/**
 * Local clock for scan/seen timestamps. Uses today/yesterday for recent values so
 * the device picker stays readable without adding a relative-time dependency.
 */
fun formatSeenTime(
    epochMillis: Long,
    nowMillis: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): String {
    val instant = Instant.ofEpochMilli(epochMillis)
    val dateTime = ZonedDateTime.ofInstant(instant, zone)
    val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
    val date = dateTime.toLocalDate()
    val time = dateTime.format(DateTimeFormatter.ofPattern("HH:mm", locale))
    return when {
        date == today -> "今天 $time"
        date == today.minusDays(1) -> "昨天 $time"
        date.year == today.year -> dateTime.format(DateTimeFormatter.ofPattern("M月d日 HH:mm", locale))
        else -> dateTime.format(DateTimeFormatter.ofPattern("yyyy年M月d日 HH:mm", locale))
    }
}
