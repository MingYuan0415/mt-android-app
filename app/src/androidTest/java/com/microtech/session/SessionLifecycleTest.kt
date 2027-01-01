package com.microtech.session

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.microtech.FailureScreenshot
import com.microtech.MainActivity
import com.microtech.SessionTestApplication
import com.microtech.TestTransport
import com.microtech.link.network.NetworkControl
import com.microtech.link.network.NetworkRoute
import com.microtech.link.network.NetworkSnapshot
import com.microtech.link.stream.DeviceStream
import com.microtech.link.stream.StreamEndpoint
import com.microtech.link.stream.StreamInfo
import com.microtech.link.stream.StreamPurpose
import com.microtech.link.v1.V1Codec
import com.microtech.link.v1.V1DisconnectReason
import com.microtech.link.v1.V1TransportEvent
import com.microtech.storage.PreferredDevice
import com.microtech.storage.SharedPreferencesDeviceStore
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SessionLifecycleTest {
    @get:Rule
    val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.POST_NOTIFICATIONS,
    )

    @get:Rule
    val compose = createEmptyComposeRule()

    @get:Rule
    val screenshots = FailureScreenshot()

    private val app = ApplicationProvider.getApplicationContext<SessionTestApplication>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val intent = Intent(app, DeviceLinkSessionService::class.java)

    @After
    fun clearTestRetention() {
        app.preferredDeviceStore.setKeepConnected("00:11:22:33:44:55", false)
    }

    private fun nextClient(): TestTransport = checkNotNull(app.clients.poll(8, TimeUnit.SECONDS))

    private fun withBinding(block: (DeviceLinkSessionService.LocalBinder) -> Unit) {
        val binders = LinkedBlockingQueue<DeviceLinkSessionService.LocalBinder>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                binders.add(service as DeviceLinkSessionService.LocalBinder)
            }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        assertTrue(app.bindService(intent, connection, Context.BIND_AUTO_CREATE))
        try {
            block(checkNotNull(binders.poll(8, TimeUnit.SECONDS)))
        } finally {
            app.unbindService(connection)
        }
    }

    @Test
    fun foregroundStartRestrictionsAndPermissionLossAreRecoverable() {
        ActivityScenario.launch(ComponentActivity::class.java).use {
            val notifications = app.getSystemService(NotificationManager::class.java)
            try {
                withBinding { binder ->
                    val service = binder.repository() as DeviceLinkSessionService
                    instrumentation.runOnMainSync { service.connectTestDevice() }
                    for (denial in listOf(ForegroundServiceStartNotAllowedException("rejected"), SecurityException())) {
                        instrumentation.runOnMainSync { service.setKeepConnected(true) }
                        awaitNotification(notifications, visible = true)
                        instrumentation.runOnMainSync {
                            assertFalse(service.runForegroundOperation { throw denial })
                        }
                        awaitNotification(notifications, visible = false)
                        assertTrue(service.state.value.connected)
                        assertFalse(service.state.value.keepConnected)
                    }
                    instrumentation.runOnMainSync { service.setKeepConnected(true) }
                    awaitNotification(notifications, visible = true)
                    instrumentation.runOnMainSync { service.setKeepConnected(false) }
                    awaitNotification(notifications, visible = false)
                }
                assertTrue(nextClient().closed.await(8, TimeUnit.SECONDS))
            } finally {
                app.stopService(intent)
                app.preferredDeviceStore.device = null
            }
        }
    }

    @Test
    fun discoveryScansAgainOnlyAfterServiceRecreation() {
        app.preferredDeviceStore.device = null
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            val original = nextClient()
            compose.waitUntil(8000) { compose.onAllNodesWithTag("add-device").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("add-device").performScrollTo().performClick()
            compose.waitUntil(8000) { compose.onAllNodesWithTag("candidate").fetchSemanticsNodes().size == 1 }
            activity.recreate()
            compose.waitUntil(8000) { compose.onAllNodesWithTag("candidate").fetchSemanticsNodes().size == 1 }
            assertEquals(1, original.discoveryCount)
            activity.moveToState(Lifecycle.State.CREATED)
            assertTrue(original.closed.await(8, TimeUnit.SECONDS))
            activity.moveToState(Lifecycle.State.RESUMED)
            val restored = nextClient()
            compose.waitUntil(8000) { compose.onAllNodesWithTag("candidate").fetchSemanticsNodes().size == 1 }
            assertEquals(1, restored.discoveryCount)
        }
    }

    @Test
    fun activityRecreationKeepsClientUntilFinalUnbind() {
        val client = ActivityScenario.launch(MainActivity::class.java).use { activity ->
            val original = nextClient()
            instrumentation.waitForIdleSync()
            activity.recreate()
            instrumentation.waitForIdleSync()
            assertTrue(app.clients.isEmpty())
            assertEquals(1L, original.closed.count)
            original
        }
        assertTrue(client.closed.await(8, TimeUnit.SECONDS))
    }

    @Test
    fun configurationRetentionExpiresWithoutRebinding() {
        ActivityScenario.launch(ComponentActivity::class.java).use {
            withBinding { binder ->
                instrumentation.runOnMainSync {
                    binder.retainForConfigurationChange()
                    app.startService(intent.setAction(DeviceLinkSessionService.ACTION_RETAIN_CONFIGURATION))
                }
            }
            val client = nextClient()
            assertFalse(client.closed.await(500, TimeUnit.MILLISECONDS))
            assertTrue(client.closed.await(8, TimeUnit.SECONDS))
        }
    }

    @Test
    fun foregroundNotificationAndClientSurviveUnbindUntilKeepConnectedIsDisabled() {
        ActivityScenario.launch(ComponentActivity::class.java).use {
            val notifications = app.getSystemService(NotificationManager::class.java)
            try {
                withBinding { binder ->
                    val session = binder.repository()
                    instrumentation.runOnMainSync {
                        session.onAppForegrounded(DeviceLinkHostState())
                        session.startDeviceScan()
                        session.connect(session.state.value.devices.single().address)
                        check(session.state.value.connected) { session.state.value.error.orEmpty() }
                        session.setKeepConnected(true)
                        session.onAppBackgrounded()
                    }
                    awaitNotification(notifications, visible = true)
                }
                val client = nextClient()
                instrumentation.waitForIdleSync()
                assertEquals(1L, client.closed.count)
                withBinding { binder ->
                    val session = binder.repository()
                    assertTrue(session.state.value.connected && session.state.value.keepConnected)
                    instrumentation.runOnMainSync { session.setKeepConnected(false) }
                }
                assertTrue(client.closed.await(8, TimeUnit.SECONDS))
                awaitNotification(notifications, visible = false)
            } finally {
                app.stopService(intent)
                app.preferredDeviceStore.device = null
            }
        }
    }

    private fun DeviceLinkSessionRepository.connectTestDevice() {
        onAppForegrounded(DeviceLinkHostState())
        startDeviceScan()
        connect(state.value.devices.single().address)
        check(state.value.connected) { state.value.error.orEmpty() }
    }

    @Test
    fun streamFailureCanReplaceEngineWithoutReplacingRepositoryState() {
        ActivityScenario.launch(ComponentActivity::class.java).use {
            withBinding { binder ->
                val session = binder.repository()
                val state = session.state
                val old = nextClient()
                instrumentation.runOnMainSync { session.connectTestDevice() }
                old.channel.close()
                assertTrue(old.closed.await(8, TimeUnit.SECONDS))
                instrumentation.waitForIdleSync()
                assertTrue(state.value.sessionUnavailable)
                instrumentation.runOnMainSync {
                    session.retrySession()
                    session.retrySession()
                }
                val fresh = nextClient()
                assertTrue(app.clients.isEmpty())
                assertFalse(state.value.sessionUnavailable)
                assertEquals(fresh.identity.address, state.value.selectedDeviceAddress)
                assertEquals("Test", state.value.selectedDeviceName)
                assertTrue(state.value.devices.isEmpty())
                assertTrue(state.value.connected)
                assertEquals(listOf(1, 8, 2), fresh.commands.toList())
            }
        }
        app.preferredDeviceStore.device = null
    }

    @Test
    fun retryButtonRestoresHomeAfterTransportStreamEnds() {
        val replacement = ActivityScenario.launch(MainActivity::class.java).use {
            val original = nextClient()
            original.channel.close()
            assertTrue(original.closed.await(8, TimeUnit.SECONDS))
            compose.onNodeWithTag("session-retry").assertIsDisplayed().performClick()
            val fresh = nextClient()
            compose.onNodeWithTag("add-device").assertIsDisplayed()
            assertTrue(fresh.commands.isEmpty())
            fresh
        }
        assertTrue(replacement.closed.await(8, TimeUnit.SECONDS))
    }

    @Test
    fun completedRePairingReleasesTemporaryNotificationAndBackgroundLink() {
        ActivityScenario.launch(ComponentActivity::class.java).use {
            val notifications = app.getSystemService(NotificationManager::class.java)
            try {
                withBinding { binder ->
                    val session = binder.repository()
                    val peer = nextClient()
                    instrumentation.runOnMainSync { session.connectTestDevice() }
                    peer.channel.trySend(V1TransportEvent.PairingRequired(peer.identity))
                    awaitNotification(notifications, true)
                    instrumentation.runOnMainSync { session.onAppBackgrounded() }
                    peer.channel.trySend(V1TransportEvent.Authenticated(peer.identity))
                    awaitNotification(notifications, false)
                    assertFalse(session.state.value.connected)
                    assertFalse(session.state.value.pairing.retainService)
                }
            } finally {
                app.stopService(intent)
                app.preferredDeviceStore.device = null
            }
        }
    }

    @Test
    fun protocolErrorDuringPairingEndsUnboundForegroundService() {
        ActivityScenario.launch(ComponentActivity::class.java).use {
            val notifications = app.getSystemService(NotificationManager::class.java)
            try {
                val peer = withBoundPairing(notifications)
                peer.channel.trySend(V1TransportEvent.ProtocolError(peer.identity, "test"))
                peer.channel.trySend(V1TransportEvent.Disconnected(peer.identity, V1DisconnectReason.PROTOCOL_ERROR))
                assertTrue(peer.closed.await(8, TimeUnit.SECONDS))
                awaitNotification(notifications, false)
            } finally {
                app.stopService(intent)
                app.preferredDeviceStore.device = null
            }
        }
    }

    private fun withBoundPairing(notifications: NotificationManager): TestTransport {
        lateinit var peer: TestTransport
        withBinding { binder ->
            val session = binder.repository()
            peer = nextClient()
            instrumentation.runOnMainSync { session.connectTestDevice() }
            peer.channel.trySend(V1TransportEvent.PairingRequired(peer.identity))
            awaitNotification(notifications, true)
            instrumentation.runOnMainSync { session.onAppBackgrounded() }
        }
        return peer
    }

    @Test
    fun backgroundLinkLossKeepsNotificationAndServiceDuringContinuousReconnect() {
        ActivityScenario.launch(ComponentActivity::class.java).use {
            val notifications = app.getSystemService(NotificationManager::class.java)
            try {
                withBinding { binder ->
                    instrumentation.runOnMainSync {
                        val session = binder.repository()
                        session.connectTestDevice()
                        session.setKeepConnected(true)
                        session.onAppBackgrounded()
                    }
                    awaitNotification(notifications, visible = true)
                }
                val peer = nextClient()
                peer.connectFailuresRemaining = 4
                peer.channel.trySend(V1TransportEvent.Disconnected(peer.currentIdentity, V1DisconnectReason.LINK_LOSS))
                awaitNotificationText(notifications, "正在恢复连接")
                awaitNotificationStable(notifications, "正在恢复连接", 1_200)
                withBinding { binder ->
                    val state = binder.repository().state.value
                    assertFalse(state.connected)
                    assertTrue(state.keepConnected)
                    assertTrue(state.reconnecting)
                }
                peer.connectFailuresRemaining = 0
                awaitNotificationText(notifications, "已连接设备")
                withBinding { binder ->
                    val state = binder.repository().state.value
                    assertTrue(state.connected)
                    assertTrue(state.keepConnected)
                    assertFalse(state.reconnecting)
                }
            } finally {
                app.stopService(intent)
                app.preferredDeviceStore.device = null
                app.preferredDeviceStore.setKeepConnected("00:11:22:33:44:55", false)
            }
        }
    }

    @Test
    fun bluetoothOffKeepsNotificationAndRestartsReconnectOnRestore() {
        ActivityScenario.launch(ComponentActivity::class.java).use {
            val notifications = app.getSystemService(NotificationManager::class.java)
            try {
                withBinding { binder ->
                    instrumentation.runOnMainSync {
                        val session = binder.repository()
                        session.connectTestDevice()
                        session.setKeepConnected(true)
                        session.onAppBackgrounded()
                    }
                    awaitNotification(notifications, visible = true)
                }
                val peer = nextClient()
                withBinding { binder ->
                    instrumentation.runOnMainSync {
                        binder.repository().onHostStateChanged(DeviceLinkHostState(bluetoothEnabled = false))
                    }
                }
                awaitNotificationText(notifications, "等待蓝牙开启")
                withBinding { binder ->
                    assertTrue(binder.repository().state.value.keepConnected)
                    assertFalse(binder.repository().state.value.connected)
                }
                peer.connectFailuresRemaining = 2
                withBinding { binder ->
                    instrumentation.runOnMainSync {
                        binder.repository().onHostStateChanged(DeviceLinkHostState())
                    }
                }
                awaitNotificationText(notifications, "正在恢复连接")
                awaitNotificationText(notifications, "已连接设备")
                withBinding { binder ->
                    val state = binder.repository().state.value
                    assertTrue(state.connected)
                    assertTrue(state.keepConnected)
                    assertFalse(state.reconnecting)
                }
            } finally {
                app.stopService(intent)
                app.preferredDeviceStore.device = null
                app.preferredDeviceStore.setKeepConnected("00:11:22:33:44:55", false)
            }
        }
    }

    @Test
    fun lateStartIntentCannotRestoreDisabledKeepConnected() {
        ActivityScenario.launch(ComponentActivity::class.java).use {
            val notifications = app.getSystemService(NotificationManager::class.java)
            withBinding { binder ->
                val session = binder.repository()
                instrumentation.runOnMainSync {
                    session.connectTestDevice()
                    session.setKeepConnected(true)
                    session.setKeepConnected(false)
                    app.startService(intent.setAction(DeviceLinkSessionService.ACTION_KEEP_CONNECTED))
                }
                instrumentation.waitForIdleSync()
                assertFalse(session.state.value.keepConnected)
            }
            assertTrue(nextClient().closed.await(8, TimeUnit.SECONDS))
            awaitNotification(notifications, visible = false)
            app.preferredDeviceStore.device = null
        }
    }

    @Test
    fun retainedBackgroundResultIsConfirmedOnForeground() {
        ActivityScenario.launch(ComponentActivity::class.java).use {
            withBinding { binder ->
                val session = binder.repository()
                val peer = nextClient()
                instrumentation.runOnMainSync {
                    session.connectTestDevice()
                    session.setKeepConnected(true)
                    session.startWifiScan()
                    session.onAppBackgrounded()
                }
                peer.channel.trySend(V1TransportEvent.PacketReceived(
                    peer.identity,
                    V1Codec.decodeResponse(byteArrayOf(0xf0.toByte(), 2, 7, 0, 0, 0, 0, 0)),
                ))
                instrumentation.waitForIdleSync()
                assertEquals(listOf(1, 8, 2, 3), peer.commands.toList())
                assertEquals(DeviceOperationPhase.TERMINAL_PENDING_ACK, session.state.value.operationPhase)
                instrumentation.runOnMainSync {
                    session.onAppForegrounded(DeviceLinkHostState())
                    session.setKeepConnected(false)
                }
                assertEquals(listOf(1, 8, 2, 3, 2, 9), peer.commands.toList())
            }
            app.preferredDeviceStore.device = null
        }
    }

    private fun awaitNotification(manager: NotificationManager, visible: Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (manager.activeNotifications.isNotEmpty() != visible) {
            check(SystemClock.elapsedRealtime() < deadline) { "Expected notification visibility $visible" }
            SystemClock.sleep(100)
        }
    }

    private fun awaitNotificationText(manager: NotificationManager, text: String) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (true) {
            val visible = manager.activeNotifications.any {
                it.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.contains(text) == true
            }
            if (visible) return
            check(SystemClock.elapsedRealtime() < deadline) { "Expected notification text containing $text" }
            SystemClock.sleep(100)
        }
    }

    private fun awaitNotificationStable(manager: NotificationManager, text: String, durationMillis: Long) {
        val deadline = SystemClock.elapsedRealtime() + durationMillis
        while (SystemClock.elapsedRealtime() < deadline) {
            val visible = manager.activeNotifications.any {
                it.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.contains(text) == true
            }
            check(visible) { "Expected notification text to stay on $text" }
            SystemClock.sleep(100)
        }
    }

    @Test
    fun freshServiceRestoresPairedDeviceWithoutScanning() {
        ActivityScenario.launch(ComponentActivity::class.java).use {
            try {
                withBinding { binder ->
                    instrumentation.runOnMainSync { binder.repository().connectTestDevice() }
                }
                assertTrue(nextClient().closed.await(8, TimeUnit.SECONDS))
                withBinding { binder ->
                    val session = binder.repository()
                    instrumentation.runOnMainSync { repeat(2) { session.onAppForegrounded(DeviceLinkHostState()) } }
                    assertEquals("Test", session.state.value.selectedDeviceName)
                    assertTrue(session.state.value.connected)
                    assertTrue(session.state.value.devices.isEmpty())
                    assertEquals(listOf(1, 8, 2), nextClient().commands.toList())
                }
            } finally {
                app.preferredDeviceStore.device = null
            }
        }
    }

    @Test
    fun reconnectRestoresTogglesAndNotificationOnlyForTheSameBinding() {
        val original = UUID.randomUUID()
        val other = UUID.randomUUID()
        val notifications = app.getSystemService(NotificationManager::class.java)
        var generation = 0
        fun connect(binding: UUID, expected: Boolean, changeTo: Boolean? = null) {
            lateinit var peer: TestTransport
            withBinding { binder ->
                val session = binder.repository()
                peer = nextClient()
                instrumentation.runOnMainSync {
                    peer.streamEndpoint = SharingEndpoint(binding, ++generation)
                    val previous = app.preferredDeviceStore.device?.bindingId
                    if (generation == 1) session.connectTestDevice() else session.onAppForegrounded(DeviceLinkHostState())
                    if (previous != null && previous != binding.toString()) {
                        assertFalse(session.state.value.connected)
                        assertFalse(session.state.value.keepConnected)
                        assertFalse(session.state.value.reconnecting)
                        assertNull(session.network.state.value.binding)
                        assertTrue(peer.commands.isEmpty())
                        session.connectSelected()
                    }
                    val sharing = session.network.state.value
                    assertEquals(binding, sharing.binding)
                    assertEquals(expected, session.state.value.keepConnected)
                    assertEquals(expected, sharing.enabled)
                    assertEquals(!expected, sharing.allowMetered)
                    if (changeTo != null) {
                        session.setKeepConnected(changeTo)
                        session.network.setEnabled(binding, changeTo)
                        session.network.setAllowMetered(binding, !changeTo)
                    }
                }
                awaitNotification(notifications, visible = changeTo ?: expected)
                instrumentation.runOnMainSync { session.disconnect() }
                awaitNotification(notifications, visible = false)
                assertNull(session.network.state.value.binding)
            }
            assertTrue(peer.closed.await(8, TimeUnit.SECONDS))
        }
        ActivityScenario.launch(ComponentActivity::class.java).use {
            try {
                connect(original, expected = false, changeTo = true)
                connect(original, expected = true)
                connect(other, expected = false)
                connect(original, expected = true, changeTo = false)
                connect(original, expected = false)
            } finally {
                app.stopService(intent)
                app.preferredDeviceStore.device = null
                app.preferredDeviceStore.setKeepConnected(original.toString(), false)
                app.getSharedPreferences("network_sharing", Context.MODE_PRIVATE).edit()
                    .remove("$original.enabled").remove("$original.metered").apply()
            }
        }
    }

    private class SharingEndpoint(binding: UUID, generation: Int) : StreamEndpoint, NetworkControl {
        override val info = StreamInfo(239, 5)
        override val network: NetworkControl get() = this
        override val snapshots = MutableStateFlow(NetworkSnapshot(binding, generation, 0, NetworkRoute.WIFI, false, false))
        override suspend fun write(value: ByteArray) = Unit
        override suspend fun <T> withStream(purpose: StreamPurpose, use: suspend (DeviceStream) -> T): T =
            error("No stream requested")
    }

    @Test
    fun preferredDeviceSurvivesStoreRecreationAndCanBeReplacedAndCleared() {
        val preferences = app.getSharedPreferences("test_device_store", Context.MODE_PRIVATE)
        val store = SharedPreferencesDeviceStore(preferences)
        store.device = PreferredDevice("00:11:22:33:44:55", "Office", "binding-1")
        val reopened = SharedPreferencesDeviceStore(preferences)
        assertEquals(store.device, reopened.device)
        assertEquals("binding-1", reopened.device?.bindingId)
        reopened.device = PreferredDevice("00:11:22:33:44:66", null)
        assertEquals(PreferredDevice("00:11:22:33:44:66", null), store.device)
        assertNull(store.device?.bindingId)
        preferences.edit()
            .putString("preferred_device_address", "00:11:22:33:44:77")
            .putString("preferred_device_name", "Legacy")
            .commit()
        assertEquals(PreferredDevice("00:11:22:33:44:77", "Legacy", null), store.device)
        store.device = null
        assertNull(reopened.device)
        assertTrue(preferences.all.isEmpty())
    }
}
