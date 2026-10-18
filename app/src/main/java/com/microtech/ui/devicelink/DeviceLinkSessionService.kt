package com.microtech.ui.devicelink

import android.Manifest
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
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.microtech.DeviceLinkApplication
import com.microtech.MainActivity
import com.microtech.link.v1.WifiSecurity
import com.microtech.link.v1.V1PairingPhase
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Owns the single BLE client independently from Activity recreation. */
class DeviceLinkSessionService : Service(), DeviceLinkSessionRepository {
    private lateinit var engine: DeviceLinkViewModel
    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var foregroundStarted = false
    private var configurationRetentionJob: Job? = null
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
        val application = application as DeviceLinkApplication
        engine = DeviceLinkViewModel(
            application.deviceLinkClientFactory.create(),
            application.preferredDeviceStore,
            manualSelectionRequired = true,
        )
        ContextCompat.registerReceiver(
            this,
            bluetoothStateReceiver,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED,
        )
        engine.onHostStateChanged(readHostState())
        serviceScope.launch {
            engine.state.collectLatest { state ->
                if (state.pairing.phase == V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION &&
                    !foregroundStarted
                ) {
                    ContextCompat.startForegroundService(
                        this@DeviceLinkSessionService,
                        Intent(this@DeviceLinkSessionService, DeviceLinkSessionService::class.java)
                            .setAction(ACTION_PAIRING_ACTIVE),
                    )
                } else if (foregroundStarted && !state.keepConnected &&
                    state.pairing.phase != V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION
                ) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    foregroundStarted = false
                    if (configurationRetentionJob == null) stopSelf()
                } else if (foregroundStarted) {
                    updatePersistentNotification(state)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_KEEP_CONNECTED -> {
                startPersistentNotification()
                engine.setKeepConnected(true)
            }
            ACTION_PAIRING_ACTIVE -> startPersistentNotification()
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
        runCatching { unregisterReceiver(bluetoothStateReceiver) }
        serviceScope.cancel()
        engine.closeSession()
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
        startForeground(NOTIFICATION_ID, buildNotification(engine.state.value))
        foregroundStarted = true
    }

    private fun retainForConfigurationChange() {
        configurationRetentionJob?.cancel()
        configurationRetentionJob = serviceScope.launch {
            delay(CONFIGURATION_RETENTION_MILLIS)
            configurationRetentionJob = null
            if (!foregroundStarted) {
                engine.onAppBackgrounded()
                stopSelf()
            }
        }
    }

    private fun releaseConfigurationRetention() {
        val retained = configurationRetentionJob != null
        configurationRetentionJob?.cancel()
        configurationRetentionJob = null
        if (retained && !foregroundStarted) stopSelf()
    }

    private fun updatePersistentNotification(state: DeviceLinkUiState) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(state))
    }

    private fun buildNotification(state: DeviceLinkUiState): Notification {
        val address = state.selectedDeviceAddress
        val suffix = address?.takeLast(5)?.replace(":", "")
        val deviceName = address?.let {
            state.knownDevices[it.uppercase(Locale.US)]?.candidate?.name
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(com.microtech.R.drawable.ic_launcher_foreground)
            .setContentTitle("MicroTech · 设备连接")
            .setContentText(
                listOfNotNull(deviceLinkNotificationPhaseText(state), deviceName, suffix)
                    .joinToString(" · "),
            )
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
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
        private const val NOTIFICATION_ID = 1001
        private const val CONFIGURATION_RETENTION_MILLIS = 5_000L
    }

    override val state get() = engine.state

    override fun onHostStateChanged(host: DeviceLinkHostState) = engine.onHostStateChanged(host)
    override fun onAppForegrounded(host: DeviceLinkHostState) = engine.onAppForegrounded(host)
    override fun onAppBackgrounded() = engine.onAppBackgrounded()
    override fun startDeviceScan() = engine.startDeviceScan()
    override fun selectDevice(address: String) = engine.selectDevice(address)
    override fun connect(address: String) = engine.connect(address)
    override fun connectSelected() = engine.connectSelected()
    override fun connect() = engine.connect()
    override fun disconnect() = engine.disconnect()
    override fun setKeepConnected(enabled: Boolean) {
        engine.setKeepConnected(enabled)
        if (engine.state.value.keepConnected) {
            ContextCompat.startForegroundService(
                this,
                Intent(this, DeviceLinkSessionService::class.java)
                    .setAction(ACTION_KEEP_CONNECTED),
            )
        } else {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
            stopSelf()
        }
    }
    override fun beginBondReplacement() = engine.beginBondReplacement()
    override fun refresh() = engine.refresh()
    override fun startWifiScan() = engine.startWifiScan()
    @Deprecated("Use startWifiScan")
    override fun startScan() = engine.startWifiScan()
    override fun selectWifiNetwork(ssid: String, security: WifiSecurity) =
        engine.selectWifiNetwork(ssid, security)
    override fun clearWifiNetworkSelection() = engine.clearWifiNetworkSelection()
    override fun connectWifi() = engine.connectWifi()
    override fun disconnectWifi() = engine.disconnectWifi()
    override fun forget() = engine.forget()
    override fun getOperation() = engine.getOperation()
    override fun ackOperation(operationId: Long) = engine.ackOperation(operationId)
    override fun setCredentials(ssid: String, password: String, security: WifiSecurity) =
        engine.setCredentials(ssid, password, security)
    override fun clearError() = engine.clearError()
}

internal fun deviceLinkNotificationPhaseText(state: DeviceLinkUiState): String = when {
    state.pairing.phase == V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION -> "正在配对"
    state.connectionPhase == DeviceConnectionPhase.CONNECTING &&
        state.lastCommand?.startsWith("RECONNECT") == true -> "正在恢复连接"
    state.connectionPhase == DeviceConnectionPhase.CONNECTING -> "正在连接"
    state.connectionPhase == DeviceConnectionPhase.FAILED -> "连接失败"
    state.connected -> "已连接设备"
    else -> "Device Link 会话"
}
