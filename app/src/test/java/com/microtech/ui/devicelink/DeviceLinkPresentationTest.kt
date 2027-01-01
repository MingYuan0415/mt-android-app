package com.microtech.ui.devicelink

import com.microtech.link.v1.Operation
import com.microtech.link.v1.OperationPhase
import com.microtech.link.v1.V1DeviceCandidate
import com.microtech.link.v1.V1OperationRecord
import com.microtech.link.v1.V1PairingFailureReason
import com.microtech.link.v1.V1WifiStatus
import com.microtech.link.v1.WifiFailure
import com.microtech.link.v1.WifiSecurity
import com.microtech.link.v1.WifiState
import com.microtech.session.DeviceConnectionPhase
import com.microtech.session.DeviceLinkSessionState
import com.microtech.session.SessionPhase
import com.microtech.session.V1PairingPhase
import com.microtech.session.V1PairingState
import com.microtech.session.WifiNetworkSelectionState
import com.microtech.session.WifiScanPhase
import com.microtech.session.sessionPhase
import com.microtech.ui.theme.DeviceStatusTone
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceLinkPresentationTest {
    private val candidate = V1DeviceCandidate("AA:BB:CC:DD:EE:FF", "Kitchen", -42, true)

    @Test
    fun connectionPresentationOffersFindDeviceWhenNothingSelected() {
        val presentation = connectionPresentation(DeviceLinkSessionState(), hostReady = true)
        assertEquals(ConnectionPrimaryAction.FIND_DEVICE, presentation.primaryAction)
        assertEquals("查找附近设备", presentation.primaryLabel)
        assertEquals(DeviceStatusTone.IDLE, presentation.tone)
    }

    @Test
    fun connectionPresentationOffersConnectForSelectedDevice() {
        val state = DeviceLinkSessionState(
            selectedDeviceAddress = candidate.address,
            connectionPhase = DeviceConnectionPhase.DEVICE_SELECTED,
        )
        val presentation = connectionPresentation(state, hostReady = true)
        assertEquals(ConnectionPrimaryAction.CONNECT, presentation.primaryAction)
        assertEquals(DeviceConnectionPhase.DEVICE_SELECTED, state.connectionPhase)
    }

    @Test
    fun connectingAndPairingAreWorkingAndAttentionStates() {
        val connecting = connectionPresentation(
            DeviceLinkSessionState(
                selectedDeviceAddress = candidate.address,
                connectionPhase = DeviceConnectionPhase.CONNECTING,
            ),
            hostReady = true,
        )
        assertEquals(DeviceStatusTone.WORKING, connecting.tone)
        assertTrue(connecting.canCancel)

        val pairing = connectionPresentation(
            DeviceLinkSessionState(
                selectedDeviceAddress = candidate.address,
                connectionPhase = DeviceConnectionPhase.WAITING_FOR_SYSTEM_CONFIRMATION,
            ),
            hostReady = true,
        )
        assertEquals(DeviceStatusTone.ATTENTION, pairing.tone)
        assertTrue(pairing.canCancel)
        assertTrue(pairing.showPairingGuidance)
    }

    @Test
    fun connectedOffersWifiManagementAndFailedOffersRetry() {
        val connected = connectionPresentation(
            DeviceLinkSessionState(selectedDeviceAddress = candidate.address, connected = true,
                pairing = V1PairingState(V1PairingPhase.AUTHENTICATED)),
            hostReady = true,
        )
        assertEquals(ConnectionPrimaryAction.MANAGE_WIFI, connected.primaryAction)
        assertEquals(DeviceStatusTone.CONNECTED, connected.tone)

        val failed = connectionPresentation(
            DeviceLinkSessionState(
                selectedDeviceAddress = candidate.address,
                connectionPhase = DeviceConnectionPhase.FAILED,
            ),
            hostReady = true,
        )
        assertEquals(ConnectionPrimaryAction.RECONNECT, failed.primaryAction)
        assertEquals(DeviceStatusTone.FAULT, failed.tone)
        assertEquals("重新连接", failed.primaryLabel)
    }

    @Test
    fun bondReplacementIsAttentionStateWithFindDeviceAction() {
        val state = DeviceLinkSessionState(bondReplacementInProgress = true)
        val presentation = connectionPresentation(state, hostReady = true)
        assertEquals(DeviceStatusTone.ATTENTION, presentation.tone)
        assertEquals(ConnectionPrimaryAction.FIND_DEVICE, presentation.primaryAction)
        assertEquals("扫描设备", presentation.primaryLabel)
    }

    @Test
    fun wifiPresentationCoversIdleConfiguredAndConnected() {
        assertNull(wifiPresentation(null).action)
        assertEquals("正在读取网络状态", wifiPresentation(null).title)

        val idle = wifiPresentation(wifi(WifiState.IDLE, WifiFailure.NONE, ""))
        assertEquals(WifiStatusAction.SCAN_NETWORKS, idle.action)
        assertFalse(idle.canForget)

        val saved = wifiPresentation(wifi(WifiState.IDLE, WifiFailure.NONE, "Home"))
        assertEquals(WifiStatusAction.CONNECT_SAVED, saved.action)
        assertEquals("Home", saved.ssid)
        assertTrue(saved.canForget)

        val spaces = wifiPresentation(wifi(WifiState.IDLE, WifiFailure.NONE, "  "))
        assertEquals(WifiStatusAction.CONNECT_SAVED, spaces.action)
        assertEquals("空白网络名（2 个字符）", spaces.ssid)
        assertTrue(spaces.canForget)
        assertEquals(" Home ", wifiPresentation(wifi(WifiState.IDLE, WifiFailure.NONE, " Home ")).ssid)

        val connected = wifiPresentation(wifi(WifiState.CONNECTED, WifiFailure.NONE, "Home"))
        assertEquals(WifiStatusAction.MANAGE_NETWORK, connected.action)
        assertTrue(connected.canDisconnect)
        assertTrue(connected.canForget)
        assertEquals(DeviceStatusTone.CONNECTED, connected.tone)
    }

    @Test
    fun wifiPresentationCoversWorkingAndErrorStates() {
        val scanning = wifiPresentation(wifi(WifiState.SCANNING, WifiFailure.NONE, "Home"))
        assertTrue(scanning.isWorkingState)
        assertNull(scanning.action)

        val unavailable = wifiPresentation(wifi(WifiState.UNAVAILABLE, WifiFailure.RADIO, ""))
        assertEquals(DeviceStatusTone.FAULT, unavailable.tone)
        assertNull(unavailable.action)

        val failed = wifiPresentation(wifi(WifiState.ERROR, WifiFailure.AUTHENTICATION, "Home"))
        assertEquals(WifiStatusAction.RETRY_CONNECTION, failed.action)
        assertEquals(DeviceStatusTone.FAULT, failed.tone)
        assertTrue(failed.detail?.contains("密码") == true)
    }

    @Test
    fun networkActionsRequireAnIdleSessionAndUsableWifi() {
        val state = DeviceLinkSessionState(connected = true, pairing = V1PairingState(V1PairingPhase.AUTHENTICATED),
            wifi = wifi(WifiState.IDLE, WifiFailure.NONE, "Home"))
        assertTrue(state.canStartWifi)
        assertFalse(state.copy(pairing = V1PairingState(V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION)).canStartWifi)
        assertFalse(state.copy(pairing = V1PairingState(V1PairingPhase.FAILED)).canStartWifi)
        assertFalse(state.copy(wifi = null).canStartWifi)
        assertFalse(state.copy(busy = true).canStartWifi)
        assertFalse(state.copy(recoveryRequired = true).canStartWifi)
        assertFalse(state.copy(pendingOperationId = 9).canStartWifi)
        assertFalse(state.copy(wifi = wifi(WifiState.CONNECTING, WifiFailure.NONE, "Home")).canStartWifi)
    }

    @Test
    fun operationActivityPrioritizesCommandThenDeviceThenScan() {
        val busy = DeviceLinkSessionState(busy = true, lastCommand = "RECONNECT 2")
        assertEquals("正在恢复连接…", operationActivity(busy)?.label)

        val active = DeviceLinkSessionState(
            operation = V1OperationRecord(
                operationId = 7L,
                operation = Operation.CONNECT,
                phase = OperationPhase.ACTIVE,
                failure = WifiFailure.NONE,
                networks = emptyList(),
            ),
        )
        assertEquals("设备正在连接 Wi-Fi…", operationActivity(active)?.label)
        val recovery = active.copy(recoveryRequired = true)
        assertEquals(OperationActivity("操作结果待查询", false), operationActivity(recovery))
        val terminal = active.copy(operation = active.operation!!.copy(phase = OperationPhase.SUCCEEDED))
        assertEquals(OperationActivity("操作已完成，等待确认", false), operationActivity(terminal))

        val pending = DeviceLinkSessionState(pendingOperationId = 7L)
        assertEquals("设备正在处理操作…", operationActivity(pending)?.label)

        val scanning = DeviceLinkSessionState(
            wifiSelection = WifiNetworkSelectionState(phase = WifiScanPhase.SCANNING),
        )
        assertEquals("设备正在扫描 Wi-Fi 网络…", operationActivity(scanning)?.label)

        assertNull(operationActivity(DeviceLinkSessionState()))
    }

    @Test
    fun commandLabelsCoverAllCommandsShownInTheUi() {
        assertEquals("正在连接设备…", commandLabel("CONNECT_DEVICE"))
        assertEquals("正在扫描设备…", commandLabel("BLE_SCAN"))
        assertEquals("正在扫描 Wi-Fi 网络…", commandLabel("SCAN"))
        assertEquals("正在保存网络凭据…", commandLabel("SET_CREDENTIALS"))
        assertEquals("正在连接 Wi-Fi…", commandLabel("CONNECT"))
        assertEquals("正在断开 Wi-Fi…", commandLabel("DISCONNECT"))
        assertEquals("正在删除网络配置…", commandLabel("FORGET"))
        assertEquals("正在刷新状态…", commandLabel("GET_STATUS"))
        assertEquals("正在查询操作记录…", commandLabel("GET_OPERATION"))
        assertEquals("正在同步操作结果…", commandLabel("ACK_OPERATION"))
    }

    @Test
    fun pairingGuidanceNeverOffersAppConfirmationAndHandlesStaleBond() {
        val waiting = pairingPresentation(
            V1PairingState(V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION),
            DeviceConnectionPhase.WAITING_FOR_SYSTEM_CONFIRMATION,
        )
        assertEquals("等待手机确认配对", waiting?.title)
        assertEquals(DeviceStatusTone.ATTENTION, waiting?.tone)
        assertEquals(PairingSettingsAction.OPEN_SETTINGS, waiting?.settingsAction)

        val stale = pairingPresentation(
            V1PairingState(
                phase = V1PairingPhase.FAILED,
                failureReason = V1PairingFailureReason.STALE_BOND,
                error = "现有 Bluetooth 绑定无法通过认证",
            ),
            DeviceConnectionPhase.FAILED,
        )
        assertEquals("旧绑定已失效", stale?.title)
        assertEquals(PairingSettingsAction.RECOVER_BOND, stale?.settingsAction)
        assertTrue(stale?.body?.contains("现有 Bluetooth 绑定无法通过认证") == true)

        assertNull(
            pairingPresentation(
                V1PairingState(V1PairingPhase.AUTHENTICATED),
                DeviceConnectionPhase.CONNECTED,
            ),
        )
        assertEquals(
            DeviceStatusTone.CONNECTED,
            pairingPresentation(
                V1PairingState(V1PairingPhase.AUTHENTICATED),
                DeviceConnectionPhase.CONNECTING,
            )?.tone,
        )
    }

    @Test
    fun errorBannerIsSuppressedOnlyForThePairingFailureItShows() {
        val pairingError = "现有 Bluetooth 绑定无法通过认证"
        val state = DeviceLinkSessionState(
            pairing = V1PairingState(
                phase = V1PairingPhase.FAILED,
                failureReason = V1PairingFailureReason.STALE_BOND,
                error = pairingError,
            ),
            error = pairingError,
        )
        assertFalse(shouldShowErrorBanner(state))
        assertTrue(shouldShowErrorBanner(state.copy(error = "另一个错误")))
        assertFalse(shouldShowErrorBanner(state.copy(error = "")))
        assertFalse(shouldShowErrorBanner(state.copy(error = null)))
    }

    @Test
    fun rssiBarsUseFourStableBoundaries() {
        assertEquals(4, rssiBars(-40))
        assertEquals(4, rssiBars(-55))
        assertEquals(3, rssiBars(-56))
        assertEquals(3, rssiBars(-65))
        assertEquals(2, rssiBars(-66))
        assertEquals(2, rssiBars(-75))
        assertEquals(1, rssiBars(-76))
    }

    @Test
    fun deviceDisplayNameFallsBackWithoutLosingAddress() {
        assertEquals("MicroTech 设备", deviceDisplayName(null))
        assertEquals("MicroTech 设备", deviceDisplayName(candidate.copy(name = " ")))
        assertEquals("Kitchen", deviceDisplayName(candidate))
        assertEquals("AA:BB:CC:DD:EE:FF", deviceKey(candidate.address))
        assertEquals("Bedroom", selectedDeviceLabel(DeviceLinkSessionState(selectedDeviceName = "Bedroom")))
    }

    @Test
    fun seenTimeUsesLocalTodayYesterdayAndAbsoluteDates() {
        val zone = ZoneId.of("Asia/Shanghai")
        val now = ZonedDateTime.of(2026, 10, 18, 17, 0, 0, 0, zone).toInstant().toEpochMilli()
        val today = ZonedDateTime.of(2026, 10, 18, 10, 30, 0, 0, zone).toInstant().toEpochMilli()
        val yesterday = ZonedDateTime.of(2026, 10, 17, 23, 5, 0, 0, zone).toInstant().toEpochMilli()
        val earlier = ZonedDateTime.of(2026, 3, 5, 9, 0, 0, 0, zone).toInstant().toEpochMilli()
        val pastYear = ZonedDateTime.of(2025, 12, 31, 23, 0, 0, 0, zone).toInstant().toEpochMilli()

        assertEquals("今天 10:30", formatSeenTime(today, now, zone, Locale.CHINA))
        assertEquals("昨天 23:05", formatSeenTime(yesterday, now, zone, Locale.CHINA))
        assertEquals("3月5日 09:00", formatSeenTime(earlier, now, zone, Locale.CHINA))
        assertEquals("2025年12月31日 23:00", formatSeenTime(pastYear, now, zone, Locale.CHINA))
    }

    @Test
    fun wifiLabelsStayHumanReadable() {
        assertEquals("已连接", wifiStateLabel(WifiState.CONNECTED))
        assertEquals("认证失败，请检查密码", wifiFailureLabel(WifiFailure.AUTHENTICATION))
        assertEquals("开放网络", wifiSecurityLabel(WifiSecurity.OPEN))
        assertEquals("保存网络凭据", operationLabel(Operation.SET_CREDENTIALS))
        assertEquals("连接失败", connectionPhaseLabel(DeviceConnectionPhase.FAILED))
    }

    @Test
    fun reconnectingStateStaysRecoveringInPresentationLabelsAndPhase() {
        for (phase in listOf(DeviceConnectionPhase.FAILED, DeviceConnectionPhase.CONNECTING)) {
            val state = DeviceLinkSessionState(
                selectedDeviceAddress = candidate.address,
                hostReady = true,
                keepConnected = true,
                reconnecting = true,
                connectionPhase = phase,
            )
            val presentation = connectionPresentation(state, hostReady = true)
            assertEquals("正在恢复连接", presentation.phaseLabel)
            assertEquals(DeviceStatusTone.WORKING, presentation.tone)
            assertTrue(presentation.canCancel)
            assertEquals("正在恢复连接", connectionPhaseLabel(state))
            assertEquals(SessionPhase.RECOVERING, sessionPhase(state))
        }
    }

    @Test
    fun waitingForBluetoothAndPendingPairingTakePriorityOverRecoveryCopy() {
        val waiting = DeviceLinkSessionState(
            selectedDeviceAddress = candidate.address,
            hostReady = false,
            keepConnected = true,
            connectionPhase = DeviceConnectionPhase.IDLE,
        )
        assertEquals(SessionPhase.WAITING_BLUETOOTH, sessionPhase(waiting))
        assertEquals("等待蓝牙开启", connectionPhaseLabel(waiting))
        assertEquals("蓝牙不可用", connectionPresentation(waiting, hostReady = false).phaseLabel)

        val pairing = DeviceLinkSessionState(
            selectedDeviceAddress = candidate.address,
            keepConnected = true,
            reconnecting = true,
            connectionPhase = DeviceConnectionPhase.WAITING_FOR_SYSTEM_CONFIRMATION,
            pairing = V1PairingState(V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION),
        )
        assertEquals(SessionPhase.PAIRING, sessionPhase(pairing))
        assertEquals("等待手机确认", connectionPresentation(pairing, hostReady = true).phaseLabel)
    }

    private fun wifi(state: WifiState, failure: WifiFailure, ssid: String): V1WifiStatus =
        V1WifiStatus(state, failure, ssid.encodeToByteArray())
}
