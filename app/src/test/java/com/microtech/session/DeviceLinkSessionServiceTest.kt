package com.microtech.session

import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceLinkSessionServiceTest {
    @Test
    fun notificationTextFollowsConnectionPhase() {
        assertEquals(
            "正在配对",
            deviceLinkNotificationPhaseText(
                DeviceLinkSessionState(
                    selectedDeviceAddress = "AA:BB:CC:DD:EE:FF",
                    pairing = V1PairingState(V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION),
                ),
            ),
        )
        assertEquals(
            "正在恢复连接",
            deviceLinkNotificationPhaseText(
                DeviceLinkSessionState(
                    connectionPhase = DeviceConnectionPhase.CONNECTING,
                    lastCommand = "RECONNECT 1",
                ),
            ),
        )
        assertEquals(
            "已连接设备",
            deviceLinkNotificationPhaseText(
                DeviceLinkSessionState(
                    connected = true,
                    connectionPhase = DeviceConnectionPhase.CONNECTED,
                ),
            ),
        )
        assertEquals(
            "连接失败",
            deviceLinkNotificationPhaseText(
                DeviceLinkSessionState(connectionPhase = DeviceConnectionPhase.FAILED),
            ),
        )
        assertEquals(
            "正在配对",
            deviceLinkNotificationPhaseText(
                DeviceLinkSessionState(
                    connected = true,
                    pairing = V1PairingState(V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION),
                ),
            ),
        )
    }
}
