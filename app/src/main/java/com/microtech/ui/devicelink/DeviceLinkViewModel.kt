package com.microtech.ui.devicelink

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.microtech.DeviceLinkApplication
import com.microtech.link.v3.V3DeviceLinkClient
import com.microtech.link.v3.V3Info
import com.microtech.link.v3.V3PairingPhase
import com.microtech.link.v3.V3PairingState
import com.microtech.link.v3.V3PairingStateMachine
import com.microtech.link.v3.V3RemoteException
import com.microtech.link.v3.V3TransportEvent
import com.microtech.link.v3.V3WifiStatus
import com.microtech.link.v3.WifiSecurity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

data class DeviceLinkHostState(
    val bluetoothPermissionGranted: Boolean = true,
    val bluetoothEnabled: Boolean = true,
    val shouldOpenPermissionSettings: Boolean = false,
)

data class DeviceLinkUiState(
    val hostReady: Boolean = false,
    val connected: Boolean = false,
    val busy: Boolean = false,
    val info: V3Info? = null,
    val wifi: V3WifiStatus? = null,
    val pairing: V3PairingState = V3PairingState(),
    val error: String? = null,
    val lastCommand: String? = null,
)

class DeviceLinkViewModel(
    private val client: V3DeviceLinkClient,
) : ViewModel() {
    private val mutableState = MutableStateFlow(DeviceLinkUiState())
    val state: StateFlow<DeviceLinkUiState> = mutableState.asStateFlow()
    private val pairing = V3PairingStateMachine()
    private var foreground = false
    private var commandGeneration = 0L
    private var connectionJob: Job? = null

    init {
        viewModelScope.launch {
            client.events.collect { event ->
                when (event) {
                    V3TransportEvent.Connected -> {
                        pairing.authenticated()
                        update { copy(connected = true, pairing = this@DeviceLinkViewModel.pairing.state.value) }
                    }
                    V3TransportEvent.Disconnected -> {
                        pairing.reset()
                        update { copy(connected = false, pairing = this@DeviceLinkViewModel.pairing.state.value) }
                    }
                    is V3TransportEvent.PairingRequired -> {
                        if (event.passkey != null) pairing.passkeyShown(event.passkey)
                        else pairing.systemPairingStarted()
                        update { copy(pairing = this@DeviceLinkViewModel.pairing.state.value) }
                    }
                    is V3TransportEvent.PacketReceived -> {
                        if (event.packet.event) {
                            runCatching {
                                com.microtech.link.v3.V3Codec.decodeWifiStatus(event.packet)
                            }.onSuccess { status -> update { copy(wifi = status) } }
                        }
                    }
                }
            }
        }
    }

    fun onHostStateChanged(host: DeviceLinkHostState) {
        val ready = host.bluetoothPermissionGranted && host.bluetoothEnabled
        val wasReady = mutableState.value.hostReady
        val wasConnected = mutableState.value.connected
        update { copy(hostReady = ready) }
        if (!ready) {
            foreground = false
            connectionJob?.cancel()
            viewModelScope.launch { client.disconnect() }
        } else if (foreground && (!wasReady || !wasConnected)) {
            ensureConnected()
        }
    }

    fun onAppForegrounded(host: DeviceLinkHostState) {
        foreground = true
        onHostStateChanged(host)
    }

    fun onAppBackgrounded() {
        foreground = false
        connectionJob?.cancel()
        viewModelScope.launch { client.disconnect() }
    }

    fun connect() = ensureConnected()

    fun refresh() {
        runCommand("GET_STATUS") { client.getStatus() }
    }

    fun startScan(forceRefresh: Boolean = false) {
        runCommand("START_SCAN") { client.startScan(forceRefresh) }
    }

    fun connectWifi() {
        runCommand("CONNECT") { client.connectWifi() }
    }

    fun disconnectWifi() {
        runCommand("DISCONNECT") { client.disconnectWifi() }
    }

    fun forget() {
        runCommand("FORGET") { client.forget() }
    }

    fun setAutoConnect(enabled: Boolean) {
        runCommand("SET_AUTO_CONNECT") { client.setAutoConnect(enabled) }
    }

    fun setCredentials(
        ssid: String,
        password: String,
        autoConnect: Boolean,
        security: WifiSecurity = WifiSecurity.PERSONAL,
    ) {
        val ssidBytes = ssid.encodeToByteArray()
        val passwordBytes = password.encodeToByteArray()
        runCommand(
            name = "SET_CREDENTIALS",
            cleanup = {
                ssidBytes.fill(0)
                passwordBytes.fill(0)
            },
        ) {
            client.setCredentials(ssidBytes, passwordBytes, security, autoConnect)
        }
    }

    fun getScanPage(generation: Long, page: Int) {
        runCommand("GET_SCAN_PAGE") { client.getScanPage(generation, page) }
    }

    fun acknowledgePasskey() {
        if (pairing.state.value.phase == V3PairingPhase.VERIFYING_PASSKEY) {
            pairing.authenticated()
            update { copy(pairing = this@DeviceLinkViewModel.pairing.state.value) }
        }
    }

    fun clearError() = update { copy(error = null) }

    override fun onCleared() {
        client.close()
        super.onCleared()
    }

    private fun ensureConnected() {
        if (!mutableState.value.hostReady || connectionJob?.isActive == true) return
        val generation = ++commandGeneration
        connectionJob = viewModelScope.launch {
            try {
                update { copy(busy = true, error = null) }
                ensureTransportReady()
                val wifi = client.getStatus()
                update { copy(wifi = wifi) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                update { copy(error = error.message ?: "Device Link connection failed") }
            } finally {
                if (generation == commandGeneration) update { copy(busy = false) }
                connectionJob = null
            }
        }
    }

    private fun runCommand(
        name: String,
        cleanup: () -> Unit = {},
        block: suspend () -> Any?,
    ) {
        if (!mutableState.value.hostReady) {
            cleanup()
            return
        }
        val generation = ++commandGeneration
        viewModelScope.launch {
            try {
                update { copy(busy = true, error = null, lastCommand = name) }
                ensureTransportReady()
                val result = block()
                if (result is V3WifiStatus) update { copy(wifi = result) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: V3RemoteException) {
                update { copy(error = "$name: ${error.status}") }
            } catch (error: Throwable) {
                update { copy(error = "$name: ${error.message ?: "failed"}") }
            } finally {
                cleanup()
                if (generation == commandGeneration) update { copy(busy = false) }
            }
        }
    }

    private suspend fun ensureTransportReady() {
        client.connect()
        if (mutableState.value.info == null) {
            val info = client.getInfo()
            update { copy(info = info) }
        }
    }

    private fun update(transform: DeviceLinkUiState.() -> DeviceLinkUiState) {
        mutableState.value = mutableState.value.transform()
    }

    class Factory(private val application: DeviceLinkApplication) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(DeviceLinkViewModel::class.java))
            return DeviceLinkViewModel(application.deviceLinkClient) as T
        }
    }
}
