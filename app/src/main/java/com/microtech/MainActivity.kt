package com.microtech

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import com.microtech.session.DeviceLinkHostState
import com.microtech.session.DeviceLinkSessionRepository
import com.microtech.session.DeviceLinkSessionService
import com.microtech.ui.devicelink.DeviceLinkApp
import com.microtech.ui.theme.MicroTechTheme

class MainActivity : ComponentActivity() {
    private var hostState by mutableStateOf(DeviceLinkHostState())
    private var bluetoothPermissionRequestInFlight = false
    private var bluetoothEnableRequestInFlight = false
    private var bluetoothPermissionPrompted = false
    private var bluetoothEnablePrompted = false
    private var pendingKeepConnected = false
    private var pendingWeatherAddress: String? = null
    private var weatherPermissionResult: Boolean? = null

    private var sessionRepository by mutableStateOf<DeviceLinkSessionRepository?>(null)
    private var sessionUnavailableMessage by mutableStateOf<String?>(null)
    private var sessionBinder: DeviceLinkSessionService.LocalBinder? = null
    private var serviceBound = false
    private val sessionConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: android.os.IBinder?) {
            val binder = service as? DeviceLinkSessionService.LocalBinder ?: return
            serviceBound = true
            sessionBinder = binder
            binder.onUiBound()
            sessionRepository = binder.repository()
            sessionUnavailableMessage = null
            sessionRepository?.onHostStateChanged(hostState)
            sessionRepository?.onAppForegrounded(hostState)
            applyWeatherPermission()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            sessionRepository = null
            sessionBinder = null
            sessionUnavailableMessage = "Device Link 会话服务连接已中断，系统正在恢复"
        }

        override fun onNullBinding(name: ComponentName?) {
            sessionRepository = null
            sessionBinder = null
            sessionUnavailableMessage = "Device Link 会话服务未提供可用连接"
        }

        override fun onBindingDied(name: ComponentName?) {
            sessionRepository = null
            sessionBinder = null
            sessionUnavailableMessage = "Device Link 会话服务需要重新启动"
            rebindSessionService()
        }
    }

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val reportedState = intent.getIntExtra(
                BluetoothAdapter.EXTRA_STATE,
                BluetoothAdapter.ERROR,
            )
            if (reportedState == BluetoothAdapter.ERROR) return
            // The receiver is exported for compatibility with vendor Bluetooth
            // processes; never trust the broadcast as the source of truth.
            val actualEnabled = runCatching { isBluetoothEnabled() }.getOrDefault(false)
            val reportedEnabled = reportedState == BluetoothAdapter.STATE_ON
            if (actualEnabled == reportedEnabled ||
                reportedState == BluetoothAdapter.STATE_TURNING_ON ||
                reportedState == BluetoothAdapter.STATE_TURNING_OFF
            ) {
                updateHostEnvironment()
            }
        }
    }

    private val bluetoothPermissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        bluetoothPermissionRequestInFlight = false
        val permissions = listOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
        )
        val granted = permissions.all { result[it] == true || hasPermission(it) }
        if (granted) updateHostEnvironment(allowInitialPrompt = true)
        else updateHostEnvironment()
    }

    private val enableBluetoothLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult(),
    ) {
        bluetoothEnableRequestInFlight = false
        updateHostEnvironment()
    }

    private val locationPermissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { granted ->
        weatherPermissionResult = granted
        applyWeatherPermission()
        if (!granted) {
            Toast.makeText(this, R.string.weather_permission_denied, Toast.LENGTH_LONG).show()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted && pendingKeepConnected) sessionRepository?.setKeepConnected(true)
        pendingKeepConnected = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        pendingWeatherAddress = savedInstanceState?.getString(KEY_WEATHER_ADDRESS)
        weatherPermissionResult = savedInstanceState?.takeIf { it.containsKey(KEY_WEATHER_RESULT) }
            ?.getBoolean(KEY_WEATHER_RESULT)
        val preferences = getPreferences(MODE_PRIVATE)
        bluetoothPermissionPrompted = savedInstanceState?.getBoolean(KEY_PERMISSION_PROMPTED)
            ?: preferences.getBoolean(KEY_PERMISSION_PROMPTED, false)
        bluetoothEnablePrompted = savedInstanceState?.getBoolean(KEY_ENABLE_PROMPTED) ?: false
        updateHostEnvironment()
        setContent {
            MicroTechTheme {
                DeviceLinkApp(
                    session = sessionRepository,
                    hostState = hostState,
                    onOpenHostSettings = ::openHostSettings,
                    onOpenBondSettings = ::openBondSettings,
                    onOpenPairingSettings = ::openPairingSettings,
                    onSetKeepConnected = ::setKeepConnected,
                    onSetWeatherSharing = ::setWeatherSharing,
                    sessionUnavailableMessage = sessionUnavailableMessage,
                    onRetrySession = ::rebindSessionService,
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateHostEnvironment()
        sessionRepository?.onAppForegrounded(hostState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(KEY_WEATHER_ADDRESS, pendingWeatherAddress)
        weatherPermissionResult?.let { outState.putBoolean(KEY_WEATHER_RESULT, it) }
        outState.putBoolean(KEY_PERMISSION_PROMPTED, bluetoothPermissionPrompted)
        outState.putBoolean(KEY_ENABLE_PROMPTED, bluetoothEnablePrompted)
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this,
            bluetoothStateReceiver,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED,
        )
        bindSessionService()
    }

    override fun onStop() {
        if (isChangingConfigurations) {
            sessionBinder?.let { binder ->
                binder.retainForConfigurationChange()
                startService(
                    Intent(this, DeviceLinkSessionService::class.java)
                        .setAction(DeviceLinkSessionService.ACTION_RETAIN_CONFIGURATION),
                )
            }
        } else {
            sessionRepository?.onAppBackgrounded()
        }
        unregisterReceiver(bluetoothStateReceiver)
        if (serviceBound) {
            unbindService(sessionConnection)
            serviceBound = false
            sessionRepository = null
            sessionBinder = null
        }
        super.onStop()
    }

    private fun updateHostEnvironment(allowInitialPrompt: Boolean = false) {
        val bluetoothGranted = hasPermission(Manifest.permission.BLUETOOTH_SCAN) &&
            hasPermission(Manifest.permission.BLUETOOTH_CONNECT)
        if (!bluetoothGranted) {
            hostState = DeviceLinkHostState(
                bluetoothPermissionGranted = false,
                bluetoothEnabled = false,
                shouldOpenPermissionSettings = !bluetoothPermissionRequestInFlight &&
                    bluetoothPermissionPrompted,
            )
            if (allowInitialPrompt && !bluetoothPermissionPrompted &&
                !bluetoothPermissionRequestInFlight
            ) {
                bluetoothPermissionPrompted = true
                getPreferences(MODE_PRIVATE).edit {
                    putBoolean(KEY_PERMISSION_PROMPTED, true)
                }
                bluetoothPermissionRequestInFlight = true
                bluetoothPermissionLauncher.launch(
                    arrayOf(
                        Manifest.permission.BLUETOOTH_SCAN,
                        Manifest.permission.BLUETOOTH_CONNECT,
                    ),
                )
            }
            return
        }

        val bluetoothEnabled = isBluetoothEnabled()
        hostState = DeviceLinkHostState(
            bluetoothPermissionGranted = true,
            bluetoothEnabled = bluetoothEnabled,
        )
        if (!bluetoothEnabled && allowInitialPrompt && !bluetoothEnablePrompted &&
            !bluetoothEnableRequestInFlight
        ) {
            bluetoothEnablePrompted = true
            bluetoothEnableRequestInFlight = true
            enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        }
    }

    private fun openHostSettings() {
        if ((!hostState.bluetoothPermissionGranted && !bluetoothPermissionPrompted) ||
            (hostState.bluetoothPermissionGranted && !hostState.bluetoothEnabled && !bluetoothEnablePrompted)
        ) {
            updateHostEnvironment(allowInitialPrompt = true)
            return
        }
        val intent = if (!hostState.bluetoothPermissionGranted) {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = "package:$packageName".toUri()
            }
        } else {
            Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
        }
        startActivity(intent)
    }

    private fun openBondSettings() {
        startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
    }

    private fun openPairingSettings() {
        startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
    }

    private fun applyWeatherPermission() {
        val address = pendingWeatherAddress ?: return
        val granted = weatherPermissionResult ?: return
        val session = sessionRepository ?: return
        pendingWeatherAddress = null
        weatherPermissionResult = null
        session.setWeatherSharing(address, granted)
    }

    private fun setWeatherSharing(address: String, enabled: Boolean) {
        val session = sessionRepository ?: return
        if (pendingWeatherAddress != null) return
        if (!enabled || hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            session.setWeatherSharing(address, enabled)
            return
        }
        pendingWeatherAddress = address
        locationPermissionLauncher.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
    }

    private fun setKeepConnected(enabled: Boolean) {
        if (!enabled || hasPermission(Manifest.permission.POST_NOTIFICATIONS)) {
            sessionRepository?.setKeepConnected(enabled)
            return
        }
        pendingKeepConnected = true
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun bindSessionService() {
        if (serviceBound) return
        sessionUnavailableMessage = null
        serviceBound = try {
            bindService(
                Intent(this, DeviceLinkSessionService::class.java),
                sessionConnection,
                BIND_AUTO_CREATE,
            )
        } catch (error: RuntimeException) {
            sessionUnavailableMessage = "无法启动 Device Link 会话：${error.message ?: "未知错误"}"
            false
        }
        if (!serviceBound && sessionUnavailableMessage == null) {
            sessionUnavailableMessage = "无法绑定 Device Link 会话服务"
        }
    }

    private fun rebindSessionService() {
        if (serviceBound) {
            runCatching { unbindService(sessionConnection) }
            serviceBound = false
        }
        sessionRepository = null
        sessionBinder = null
        bindSessionService()
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun isBluetoothEnabled(): Boolean {
        val manager = getSystemService(BluetoothManager::class.java)
        val canReadAdapter = hasPermission(Manifest.permission.BLUETOOTH_CONNECT)
        return if (canReadAdapter) manager.adapter?.isEnabled == true else false
    }

    private companion object {
        const val KEY_WEATHER_ADDRESS = "weather_permission_address"
        const val KEY_WEATHER_RESULT = "weather_permission_result"
        const val KEY_PERMISSION_PROMPTED = "bluetooth_permission_prompted"
        const val KEY_ENABLE_PROMPTED = "bluetooth_enable_prompted"
    }
}
