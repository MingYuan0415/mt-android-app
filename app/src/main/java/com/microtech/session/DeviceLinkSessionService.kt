package com.microtech.session

import android.Manifest
import android.app.AppOpsManager
import android.app.ForegroundServiceStartNotAllowedException
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.microtech.DeviceLinkApplication
import com.microtech.MainActivity
import com.microtech.R
import com.microtech.link.network.networkUtcMillis
import com.microtech.link.network.phoneNetworkChanges
import com.microtech.link.v1.WifiSecurity
import com.microtech.storage.AndroidTransferStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Owns the single BLE client independently from Activity recreation. */
class DeviceLinkSessionService : Service(), DeviceLinkSessionRepository {
    private lateinit var engine: DeviceLinkSessionEngine
    private val binder = LocalBinder()
    private val sessionState = MutableStateFlow(DeviceLinkSessionState())
    override val state = sessionState.asStateFlow()
    private var observation: Job? = null
    private var uiForeground = false
    private var foregroundRequested = false
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var fileSession: FileTransferSession
    override val files: FileActions get() = fileSession
    private lateinit var sharing: NetworkSharingSession
    override val network: NetworkSharingActions get() = sharing
    private var notificationText: String? = null
    private val foregroundStarted get() = notificationText != null
    private var configurationRetentionJob: Job? = null
    private var notificationPermissionWatched = false
    private val notificationPermissionListener = AppOpsManager.OnOpChangedListener { _, _ ->
        if (::engine.isInitialized) {
            serviceScope.launch { engine.revalidateNotificationPermission() }
        }
    }
    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            engine.onHostStateChanged(readHostState())
        }
    }

    inner class LocalBinder : Binder() {
        fun repository(): DeviceLinkSessionRepository = this@DeviceLinkSessionService
        fun retainForConfigurationChange() = this@DeviceLinkSessionService.retainForConfigurationChange()
        fun onUiBound() = releaseConfigurationRetention()
    }

    override fun onCreate() {
        super.onCreate()
        sharing = NetworkSharingSession(serviceScope, AndroidSharingStore(this),
            phoneNetworkChanges(this), ::networkUtcMillis, { fileSession.state.value.busy })
        fileSession = FileTransferSession(serviceScope, AndroidTransferStore(this),
            (application as DeviceLinkApplication).fileOperationLock,
            beforeFile = { endpoint -> withContext(Dispatchers.Main.immediate) { sharing.beforeFile(endpoint) } })
        ContextCompat.registerReceiver(
            this,
            bluetoothStateReceiver,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED,
        )
        createEngine()
        getSystemService(AppOpsManager::class.java).startWatchingMode(
            POST_NOTIFICATION_OP,
            packageName,
            notificationPermissionListener,
        )
        notificationPermissionWatched = true
    }

    private fun createEngine() {
        val app = application as DeviceLinkApplication
        val client = app.deviceLinkClientFactory.create()
        engine = DeviceLinkSessionEngine(
            client, app.preferredDeviceStore, AndroidWeatherLocation(app),
            canPostNotifications = {
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
            },
        )
        val host = readHostState()
        if (uiForeground) engine.onAppForegrounded(host) else engine.onHostStateChanged(host)
        observation = serviceScope.launch {
            engine.state.collect { snapshot ->
                val sessionReady = snapshot.canControlDevice && snapshot.hostReady
                val endpoint = if (sessionReady) client.streamEndpoint else null
                // GATT can retire the endpoint before the engine processes its disconnect.
                // Keep the attached sharing session through intervening state updates.
                if (!sessionReady || endpoint != null) sharing.attach(endpoint)
                fileSession.attach(endpoint)
                sessionState.value = snapshot
                reconcileNotification(snapshot)
            }
        }
    }

    override fun retrySession() {
        if (!engine.state.value.sessionUnavailable) return
        observation?.cancel()
        sharing.attach(null)
        engine.close()
        createEngine()
    }

    private fun reconcileNotification(snapshot: DeviceLinkSessionState) {
        val pairing = snapshot.pairing.retainService
        when {
            !snapshot.keepConnected && !pairing -> {
                if (!foregroundStarted) return
                stopForeground(STOP_FOREGROUND_REMOVE)
                notificationText = null
                if (configurationRetentionJob == null) stopSelf()
            }
            foregroundStarted -> runForegroundOperation { updatePersistentNotification(snapshot) }
            !foregroundRequested -> {
                foregroundRequested = true
                runForegroundOperation {
                    ContextCompat.startForegroundService(
                        this,
                        Intent(this, DeviceLinkSessionService::class.java)
                            .setAction(if (pairing) ACTION_PAIRING_ACTIVE else ACTION_KEEP_CONNECTED),
                    )
                }
            }
        }
    }

    internal fun runForegroundOperation(action: () -> Unit): Boolean = try {
        action()
        true
    } catch (_: ForegroundServiceStartNotAllowedException) {
        retentionDenied()
    } catch (_: SecurityException) {
        retentionDenied()
    }

    private fun retentionDenied(): Boolean {
        foregroundRequested = false
        if (foregroundStarted) stopForeground(STOP_FOREGROUND_REMOVE)
        notificationText = null
        val current = engine.state.value
        if (current.keepConnected || current.pairing.retainService) {
            engine.onRetentionDenied()
            (application as DeviceLinkApplication).retentionNoticePending = true
            showRetentionNotice()
        }
        if (configurationRetentionJob == null) stopSelf()
        return false
    }

    private fun showRetentionNotice() {
        val app = application as DeviceLinkApplication
        if (!uiForeground || !app.retentionNoticePending) return
        app.retentionNoticePending = false
        Toast.makeText(this, R.string.keep_unavailable, Toast.LENGTH_LONG).show()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_KEEP_CONNECTED, ACTION_PAIRING_ACTIVE -> {
                // Satisfy Android's promotion deadline even for a late start. The intent
                // never changes user preference or resurrects a finished pairing lease.
                foregroundRequested = false
                if (runForegroundOperation(::startPersistentNotification)) reconcileNotification(engine.state.value)
            }
            ACTION_RETAIN_CONFIGURATION -> {
                if (configurationRetentionJob == null && !foregroundStarted) {
                    stopSelfResult(startId)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        configurationRetentionJob?.cancel()
        if (notificationPermissionWatched) {
            runCatching {
                getSystemService(AppOpsManager::class.java).stopWatchingMode(notificationPermissionListener)
            }
            notificationPermissionWatched = false
        }
        fileSession.attach(null)
        sharing.attach(null)
        runCatching { unregisterReceiver(bluetoothStateReceiver) }
        serviceScope.cancel()
        engine.close()
        super.onDestroy()
    }

    private fun startPersistentNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "MicroTech 设备连接",
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        val text = notificationContent(engine.state.value)
        startForeground(NOTIFICATION_ID, buildNotification(text))
        notificationText = text
    }

    private fun retainForConfigurationChange() {
        configurationRetentionJob?.cancel()
        configurationRetentionJob = serviceScope.launch {
            delay(CONFIGURATION_RETENTION_MILLIS)
            configurationRetentionJob = null
            onAppBackgrounded()
            if (!foregroundStarted) stopSelf()
        }
    }

    private fun releaseConfigurationRetention() {
        val retained = configurationRetentionJob != null
        configurationRetentionJob?.cancel()
        configurationRetentionJob = null
        if (retained && !foregroundStarted) stopSelf()
    }

    private fun updatePersistentNotification(state: DeviceLinkSessionState) {
        val text = notificationContent(state)
        if (text == notificationText) return
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
        notificationText = text
    }

    private fun notificationContent(state: DeviceLinkSessionState): String {
        val suffix = state.selectedDeviceAddress?.takeLast(5)?.replace(":", "")
        return listOfNotNull(deviceLinkNotificationPhaseText(state), state.selectedDeviceName, suffix).joinToString(" · ")
    }

    private fun buildNotification(text: String): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(com.microtech.R.drawable.ic_launcher_foreground)
            .setContentTitle("MicroTech · 设备连接")
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
    }

    @SuppressLint("MissingPermission")
    private fun readHostState(): DeviceLinkHostState {
        val permissionGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.BLUETOOTH_CONNECT,
        ) == PackageManager.PERMISSION_GRANTED && ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.BLUETOOTH_SCAN,
        ) == PackageManager.PERMISSION_GRANTED
        val enabled = if (permissionGranted) {
            getSystemService(BluetoothManager::class.java).adapter?.isEnabled == true
        } else {
            false
        }
        return DeviceLinkHostState(permissionGranted, enabled)
    }

    companion object {
        const val ACTION_KEEP_CONNECTED = "com.microtech.action.KEEP_CONNECTED"
        const val ACTION_PAIRING_ACTIVE = "com.microtech.action.PAIRING_ACTIVE"
        const val ACTION_RETAIN_CONFIGURATION = "com.microtech.action.RETAIN_CONFIGURATION"
        private const val CHANNEL_ID = "device_link_connection"
        // Matches AppOpsManager.OPSTR_POST_NOTIFICATION; the compiled SDK stub omits the constant.
        private const val POST_NOTIFICATION_OP = "android:post_notification"
        private const val NOTIFICATION_ID = 1001
        private const val CONFIGURATION_RETENTION_MILLIS = 5_000L
    }

    override fun onHostStateChanged(host: DeviceLinkHostState) = engine.onHostStateChanged(host)
    override fun onAppForegrounded(host: DeviceLinkHostState) {
        uiForeground = true
        engine.onAppForegrounded(host)
        showRetentionNotice()
    }

    override fun onAppBackgrounded() {
        uiForeground = false
        engine.onAppBackgrounded()
    }

    override fun startDeviceScan() = engine.startDeviceScan()
    override fun selectDevice(address: String) = engine.selectDevice(address)
    override fun connect(address: String) = engine.connect(address)
    override fun connectSelected() = engine.connectSelected()
    override fun disconnect() = engine.disconnect()
    override fun setKeepConnected(enabled: Boolean) = engine.setKeepConnected(enabled)
    override fun retryWeather() = engine.retryWeather()
    override fun setWeatherSharing(address: String, enabled: Boolean) = engine.setWeatherSharing(address, enabled)
    override fun beginBondReplacement() = engine.beginBondReplacement()
    override fun refresh() = engine.refresh()
    override fun testStream() = engine.testStream()
    override fun startWifiScan() = engine.startWifiScan()
    override fun selectWifiNetwork(ssid: String, security: WifiSecurity) =
        engine.selectWifiNetwork(ssid, security)
    override fun clearWifiNetworkSelection() = engine.clearWifiNetworkSelection()
    override fun connectWifi() = engine.connectWifi()
    override fun disconnectWifi() = engine.disconnectWifi()
    override fun forget() = engine.forget()
    override fun getOperation() = engine.getOperation()
    override fun ackOperation(operationId: Long) = engine.ackOperation(operationId)
    override fun provisionWifi(ssid: String, password: String, security: WifiSecurity, allowDisconnect: Boolean) =
        engine.provisionWifi(ssid, password, security, allowDisconnect)
    override fun dismissProvision() = engine.dismissProvision()
    override fun clearError() = engine.clearError()
}

internal fun deviceLinkNotificationPhaseText(state: DeviceLinkSessionState): String = when (sessionPhase(state)) {
    SessionPhase.PAIRING -> "正在配对"
    SessionPhase.WAITING_BLUETOOTH -> "等待蓝牙开启"
    SessionPhase.CONNECTED -> "已连接设备"
    SessionPhase.RECOVERING -> "正在恢复连接"
    SessionPhase.CONNECTING -> "正在连接"
    SessionPhase.FAILED -> "连接失败"
    SessionPhase.IDLE -> "Device Link 会话"
}
