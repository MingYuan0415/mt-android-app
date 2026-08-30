package com.microtech

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import com.microtech.ui.devicelink.DeviceLinkApp
import com.microtech.ui.devicelink.DeviceLinkHostState
import com.microtech.ui.devicelink.DeviceLinkViewModel
import com.microtech.ui.theme.MicroTechTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

class MainActivity : ComponentActivity() {
    private var hostState by mutableStateOf(DeviceLinkHostState())
    private var bluetoothPermissionRequestInFlight = false
    private var bluetoothEnableRequestInFlight = false
    private var bluetoothPermissionPrompted = false
    private var bluetoothEnablePrompted = false

    private val deviceLinkViewModel by viewModels<DeviceLinkViewModel> {
        DeviceLinkViewModel.Factory(application as DeviceLinkApplication)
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

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val preferences = getPreferences(MODE_PRIVATE)
        bluetoothPermissionPrompted = savedInstanceState?.getBoolean(KEY_PERMISSION_PROMPTED)
            ?: preferences.getBoolean(KEY_PERMISSION_PROMPTED, false)
        bluetoothEnablePrompted = savedInstanceState?.getBoolean(KEY_ENABLE_PROMPTED) ?: false
        updateHostEnvironment(allowInitialPrompt = true)
        setContent {
            MicroTechTheme {
                DeviceLinkApp(
                    viewModel = deviceLinkViewModel,
                    hostState = hostState,
                    onOpenHostSettings = ::openHostSettings,
                    onOpenBondSettings = ::openBondSettings,
                    onOpenPairingSettings = ::openPairingSettings,
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateHostEnvironment()
        deviceLinkViewModel.onAppForegrounded(hostState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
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
    }

    override fun onStop() {
        deviceLinkViewModel.onAppBackgrounded()
        unregisterReceiver(bluetoothStateReceiver)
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
                    (bluetoothPermissionPrompted || !allowInitialPrompt),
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

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun isBluetoothEnabled(): Boolean {
        val manager = getSystemService(BluetoothManager::class.java)
        val canReadAdapter = hasPermission(Manifest.permission.BLUETOOTH_CONNECT)
        return if (canReadAdapter) manager.adapter?.isEnabled == true else false
    }

    private companion object {
        const val KEY_PERMISSION_PROMPTED = "bluetooth_permission_prompted"
        const val KEY_ENABLE_PROMPTED = "bluetooth_enable_prompted"
    }
}
