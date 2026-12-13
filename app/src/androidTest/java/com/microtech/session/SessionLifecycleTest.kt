package com.microtech.session

import android.Manifest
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
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.microtech.FailureScreenshot
import com.microtech.MainActivity
import com.microtech.SessionTestApplication
import com.microtech.TestTransport
import com.microtech.link.v1.V1Codec
import com.microtech.link.v1.V1DisconnectReason
import com.microtech.link.v1.V1TransportEvent
import com.microtech.storage.PreferredDevice
import com.microtech.storage.SharedPreferencesDeviceStore
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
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
    fun lostBackgroundLinkRemovesNotificationAndStopsService() {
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
                peer.channel.trySend(V1TransportEvent.Disconnected(peer.identity, V1DisconnectReason.LINK_LOSS))
                assertTrue(peer.closed.await(8, TimeUnit.SECONDS))
                awaitNotification(notifications, visible = false)
            } finally {
                app.stopService(intent)
                app.preferredDeviceStore.device = null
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
    fun preferredDeviceSurvivesStoreRecreationAndCanBeReplacedAndCleared() {
        val preferences = app.getSharedPreferences("test_device_store", Context.MODE_PRIVATE)
        val store = SharedPreferencesDeviceStore(preferences)
        store.device = PreferredDevice("00:11:22:33:44:55", "Office")
        val reopened = SharedPreferencesDeviceStore(preferences)
        assertEquals(store.device, reopened.device)
        reopened.device = PreferredDevice("00:11:22:33:44:66", null)
        assertEquals(PreferredDevice("00:11:22:33:44:66", null), store.device)
        store.device = null
        assertNull(reopened.device)
        assertTrue(preferences.all.isEmpty())
    }
}
