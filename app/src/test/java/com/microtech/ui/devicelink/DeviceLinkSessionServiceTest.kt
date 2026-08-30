package com.microtech.ui.devicelink

import com.microtech.link.v1.V1PairingPhase
import com.microtech.link.v1.V1PairingState
import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceLinkSessionServiceTest {
    @Test
    fun notificationTextFollowsConnectionPhase() {
        assertEquals(
            "正在配对",
            deviceLinkNotificationPhaseText(
                DeviceLinkUiState(
                    selectedDeviceAddress = "AA:BB:CC:DD:EE:FF",
                    pairing = V1PairingState(V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION),
                ),
            ),
        )
        assertEquals(
            "正在恢复连接",
            deviceLinkNotificationPhaseText(
                DeviceLinkUiState(
                    connectionPhase = DeviceConnectionPhase.CONNECTING,
                    lastCommand = "RECONNECT 1",
                ),
            ),
        )
        assertEquals(
            "已连接设备",
            deviceLinkNotificationPhaseText(
                DeviceLinkUiState(
                    connected = true,
                    connectionPhase = DeviceConnectionPhase.CONNECTED,
                ),
            ),
        )
        assertEquals(
            "连接失败",
            deviceLinkNotificationPhaseText(
                DeviceLinkUiState(connectionPhase = DeviceConnectionPhase.FAILED),
            ),
        )
        assertEquals(
            "正在配对",
            deviceLinkNotificationPhaseText(
                DeviceLinkUiState(
                    connected = true,
                    pairing = V1PairingState(V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION),
                ),
            ),
        )
    }
}
