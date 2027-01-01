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

    @Test
    fun notificationTextFollowsKeepAliveRecoveryAndBluetoothStates() {
        assertEquals(
            "等待蓝牙开启",
            deviceLinkNotificationPhaseText(
                DeviceLinkSessionState(
                    hostReady = false,
                    keepConnected = true,
                    connectionPhase = DeviceConnectionPhase.IDLE,
                ),
            ),
        )
        assertEquals(
            "正在恢复连接",
            deviceLinkNotificationPhaseText(
                DeviceLinkSessionState(
                    hostReady = true,
                    keepConnected = true,
                    reconnecting = true,
                    connectionPhase = DeviceConnectionPhase.FAILED,
                ),
            ),
        )
        assertEquals(
            "正在恢复连接",
            deviceLinkNotificationPhaseText(
                DeviceLinkSessionState(
                    hostReady = true,
                    keepConnected = true,
                    reconnecting = true,
                    connectionPhase = DeviceConnectionPhase.CONNECTING,
                ),
            ),
        )
        assertEquals(
            "已连接设备",
            deviceLinkNotificationPhaseText(
                DeviceLinkSessionState(
                    hostReady = true,
                    connected = true,
                    keepConnected = true,
                    connectionPhase = DeviceConnectionPhase.CONNECTED,
                ),
            ),
        )
        assertEquals(
            "连接失败",
            deviceLinkNotificationPhaseText(
                DeviceLinkSessionState(
                    hostReady = true,
                    reconnecting = false,
                    connectionPhase = DeviceConnectionPhase.FAILED,
                ),
            ),
        )
    }
}
