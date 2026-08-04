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
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.microtech.ui.provisioning.ProvisioningApp
import com.microtech.ui.provisioning.ProvisioningViewModel
import com.microtech.ui.provisioning.ProvisioningViewModelFactory
import com.microtech.ui.provisioning.UiEffect
import com.microtech.ui.theme.MicroTechTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val provisioningViewModel by viewModels<ProvisioningViewModel> {
        ProvisioningViewModelFactory(this)
    }

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                updateHostEnvironment()
            }
        }
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        provisioningViewModel.onCameraPermissionResult(
            granted = granted,
            permanentlyDenied = !granted && !ActivityCompat.shouldShowRequestPermissionRationale(
                this,
                Manifest.permission.CAMERA,
            ),
        )
    }

    private val bluetoothPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        val permissions = listOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
        )
        val granted = permissions.all { result[it] == true || hasPermission(it) }
        val permanentlyDenied = !granted && permissions
            .filterNot(::hasPermission)
            .all { !ActivityCompat.shouldShowRequestPermissionRationale(this, it) }
        provisioningViewModel.onBluetoothPermissionResult(
            granted,
            permanentlyDenied,
            bluetoothEnabled = granted && isBluetoothEnabled(),
        )
    }

    private val enableBluetoothLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        provisioningViewModel.onBluetoothEnabledResult(isBluetoothEnabled())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        updateHostEnvironment()
        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                provisioningViewModel.effects.collect(::handleEffect)
            }
        }
        setContent {
            MicroTechTheme {
                ProvisioningApp(provisioningViewModel)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateHostEnvironment()
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this,
            bluetoothStateReceiver,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onStop() {
        provisioningViewModel.onHostStopped(isChangingConfigurations)
        unregisterReceiver(bluetoothStateReceiver)
        super.onStop()
    }

    private fun updateHostEnvironment() {
        provisioningViewModel.initializePermissions(
            cameraGranted = hasPermission(Manifest.permission.CAMERA),
            bluetoothGranted = hasPermission(Manifest.permission.BLUETOOTH_SCAN) &&
                hasPermission(Manifest.permission.BLUETOOTH_CONNECT),
            bluetoothEnabled = isBluetoothEnabled(),
        )
    }

    private fun handleEffect(effect: UiEffect) {
        when (effect) {
            UiEffect.RequestCameraPermission -> cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            UiEffect.RequestBluetoothPermissions -> bluetoothPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT,
                ),
            )
            UiEffect.RequestEnableBluetooth -> enableBluetoothLauncher.launch(
                Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE),
            )
            UiEffect.OpenAppSettings -> startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null),
                ),
            )
        }
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun isBluetoothEnabled(): Boolean {
        val manager = getSystemService(BluetoothManager::class.java)
        val canReadAdapter = hasPermission(Manifest.permission.BLUETOOTH_CONNECT)
        return if (canReadAdapter) manager.adapter?.isEnabled == true else false
    }
}
