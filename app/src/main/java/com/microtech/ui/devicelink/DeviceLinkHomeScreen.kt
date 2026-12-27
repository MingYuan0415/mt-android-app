package com.microtech.ui.devicelink

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.microtech.R
import com.microtech.link.stream.StreamPurpose
import com.microtech.link.v1.WifiSecurity
import com.microtech.link.v1.WifiState
import com.microtech.session.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeviceLinkHomeScreen(
    state: DeviceLinkSessionState,
    hostState: DeviceLinkHostState,
    onOpenHostSettings: () -> Unit,
    onOpenBondSettings: () -> Unit,
    onOpenPairingSettings: () -> Unit = {},
    onConnect: () -> Unit,
    onConnectDevice: (String) -> Unit,
    onStartDeviceScan: () -> Unit = {},
    onRefresh: () -> Unit,
    onTestStream: () -> Unit = {},
    files: FileActions? = null,
    sharing: NetworkSharingActions? = null,
    onChooseUpload: () -> Unit = {},
    onWallpaperPicker: (String?) -> Unit = {},
    onStartScan: () -> Unit,
    onRetryWeather: () -> Unit = {},
    onWeatherSharing: (String, Boolean) -> Unit = { _, _ -> },
    onKeepConnected: (Boolean) -> Unit = {},
    onDisconnectSession: () -> Unit = {},
    onConnectWifi: () -> Unit,
    onDisconnectWifi: () -> Unit,
    onForget: () -> Unit,
    onGetOperation: () -> Unit,
    onAckOperation: (Long) -> Unit,
    onProvisionWifi: (String, String, WifiSecurity, Boolean) -> Boolean,
    onDismissProvision: () -> Unit = {},
    onSelectWifiNetwork: (String, WifiSecurity) -> Unit = { _, _ -> },
    onClearWifiNetworkSelection: () -> Unit = {},
    onClearError: () -> Unit,
) {
    val nav = rememberNavController()
    val entry by nav.currentBackStackEntryAsState()
    val route = entry?.destination?.route ?: "home"
    val ready = hostState.bluetoothPermissionGranted && hostState.bluetoothEnabled
    var configureAfterPairing by rememberSaveable { mutableStateOf<String?>(null) }
    val authorization = state.pairing.authorizationId
    var retryNetwork by remember(state.selectedDeviceAddress, authorization) { mutableStateOf<WifiProvision?>(null) }
    val go: (String) -> Unit = { target -> nav.navigate(target) { launchSingleTop = true } }
    val home: () -> Unit = { nav.popBackStack("home", false) }
    val discover: () -> Unit = {
        go("discover")
        if (!ready && !hostState.shouldOpenPermissionSettings) onOpenHostSettings()
    }
    val retry: () -> Unit = {
        home()
        when {
            state.selectedDeviceAddress == null -> discover()
            ready -> onConnect()
            else -> onOpenHostSettings()
        }
    }
    val networks: () -> Unit = {
        onDismissProvision()
        nav.navigate("networks") { popUpTo("home") }
    }
    val exitResult: () -> Unit = {
        home()
        if (state.provisioning?.running == false) onDismissProvision()
    }
    val back: () -> Unit = {
        val parent = if (route == "files") files?.state?.value?.parentPath else null
        when {
            route == "result" -> exitResult()
            parent != null -> files?.list(parent)
            else -> nav.navigateUp()
        }
    }
    val openWifi: () -> Unit = {
        when {
            state.provisioning != null -> go("result")
            state.connected && state.wifi?.profileSsid?.isEmpty() == true && state.wifi.state == WifiState.IDLE &&
                !state.recoveryRequired -> go("networks")
            else -> go("wifi")
        }
    }
    LaunchedEffect(state.selectedDeviceAddress, state.connected, state.wifi, configureAfterPairing, route) {
        if (configureAfterPairing?.equals(state.selectedDeviceAddress, true) == true &&
            state.connected && route == "home" && state.wifi != null
        ) {
            configureAfterPairing = null
            if (state.streamInfo?.supports(StreamPurpose.NETWORK) != true &&
                state.wifi.profileSsid.isEmpty() && state.wifi.state == WifiState.IDLE
            ) openWifi()
        }
    }
    val address = state.selectedDeviceAddress
    var askWeather by rememberSaveable(address, authorization) { mutableStateOf(false) }
    if (address != null && state.canControlDevice &&
        (askWeather || state.weatherSharing == WeatherSharing.ASK)
    ) {
        WeatherConsentDialog { enabled ->
            askWeather = false
            onWeatherSharing(address, enabled)
        }
    }
    val title = when (route) {
        "discover" -> stringResource(R.string.add_device)
        "settings" -> stringResource(R.string.settings)
        "info" -> stringResource(R.string.info)
        "diagnostics" -> stringResource(R.string.diagnostics)
        "about" -> stringResource(R.string.about)
        "wifi" -> stringResource(R.string.wifi)
        "files" -> stringResource(R.string.file_transfer)
        "wallpaper" -> stringResource(R.string.wallpaper)
        "sharing" -> stringResource(R.string.share_internet)
        "networks" -> stringResource(R.string.setup_wifi)
        "credentials" -> stringResource(R.string.join)
        "result" -> stringResource(R.string.wifi)
        else -> stringResource(R.string.app_name)
    }
    Scaffold(
        modifier = Modifier.imePadding(),
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                title = { Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    if (route == "home") Icon(androidx.compose.ui.res.painterResource(R.drawable.ic_brand_mark), null,
                        Modifier.padding(start = 12.dp).size(36.dp), tint = MaterialTheme.colorScheme.primary)
                    else IconButton(back, Modifier.testTag("back")) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.back))
                    }
                },
                actions = {
                    if (route == "home") IconButton({ go("settings") }, Modifier.testTag("nav-settings")) {
                        Icon(Icons.Rounded.Settings, stringResource(R.string.settings))
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            if (!state.recoveryRequired && state.provisioning == null &&
                route !in setOf("discover", "diagnostics") && (state.wifiProblem != null || shouldShowErrorBanner(state))
            ) {
                Surface(Modifier.fillMaxWidth().padding(horizontal = 16.dp), shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.errorContainer) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val message = when (val problem = state.wifiProblem) {
                            is WifiProblem.Rejected -> {
                                val action = problem.operation?.let(::operationLabel)
                                    ?: stringResource(R.string.refresh)
                                stringResource(R.string.wifi_rejected, action, statusText(problem.status))
                            }
                            is WifiProblem.Failed -> stringResource(R.string.wifi_failed,
                                operationLabel(problem.operation), wifiFailureLabel(problem.failure))
                            WifiProblem.Interrupted -> stringResource(R.string.wifi_link_lost)
                            null -> stringResource(R.string.action_failed)
                        }
                        Text(message, Modifier.weight(1f).padding(12.dp))
                        IconButton(onClearError, Modifier.testTag("dismiss-error")) { Icon(Icons.Rounded.Close, stringResource(R.string.dismiss)) }
                    }
                }
            }
            NavHost(nav, startDestination = "home", modifier = Modifier.weight(1f),
                enterTransition = { fadeIn(tween(240)) + slideInHorizontally(tween(240)) { it / 14 } },
                popEnterTransition = { fadeIn(tween(220)) + slideInHorizontally(tween(220)) { -it / 14 } },
                exitTransition = { fadeOut(tween(150)) }) {
                composable("home") {
                    DeviceOverviewScreen(state, ready, discover, retry, {
                        configureAfterPairing = null
                        onDisconnectSession()
                    }, onOpenPairingSettings, onOpenBondSettings, openWifi, onConnectWifi, onGetOperation,
                        { go("files") }, { go("wallpaper") }, sharing, { go("sharing") }) { go("info") }
                }
                composable("discover") {
                    DeviceDiscoveryScreen(state, hostState, onOpenHostSettings, onStartDeviceScan) { address ->
                        home()
                        if (!state.connected || !address.equals(state.selectedDeviceAddress, true)) {
                            configureAfterPairing = address
                            onConnectDevice(address)
                        }
                    }
                }
                composable("wallpaper") {
                    WallpaperScreen(files, state, onWallpaperPicker, retry)
                }
                composable("files") {
                    FileTransferScreen(files, state, onChooseUpload, retry)
                }
                composable("sharing") {
                    NetworkSharingScreen(sharing, state, retry)
                }
                composable("wifi") {
                    WifiDetails(state, retry, onRefresh, onConnectWifi, onDisconnectWifi, onForget, onGetOperation, networks)
                }
                composable("networks") {
                    NetworkList(state, retry, onStartScan, onGetOperation, onRefresh) { network ->
                        retryNetwork = null
                        if (network == null) onClearWifiNetworkSelection()
                        else onSelectWifiNetwork(network.ssid.decodeToString(), network.security)
                        go("credentials")
                    }
                }
                composable("credentials") {
                    key(state.selectedDeviceAddress, authorization) {
                        Credentials(state, retry, retryNetwork) { ssid, password, security, switching ->
                            val started = onProvisionWifi(ssid, password, security, switching)
                            if (started) nav.navigate("result") { popUpTo("home") }
                            started
                        }
                    }
                }
                composable("result") {
                    BackHandler(onBack = exitResult)
                    ProvisionResult(state, retry, onGetOperation, networks, exitResult, {
                        retryNetwork = state.provisioning
                        if (state.provisioning?.stage != ProvisionStage.CONFIRM_SWITCH &&
                            state.wifiSelection.selectedSecurity == WifiSecurity.OPEN
                        ) onClearWifiNetworkSelection()
                        onDismissProvision()
                        nav.navigate("credentials") { popUpTo("home") }
                    }, review = {
                        onDismissProvision()
                        nav.navigate("wifi") { popUpTo("home") }
                    })
                }
                composable("settings") {
                    DeviceSettingsScreen(state, go, onKeepConnected, onOpenPairingSettings, retryWeather = onRetryWeather, weather = { enabled ->
                        if (enabled) askWeather = true else if (address != null) onWeatherSharing(address, false)
                    }) {
                        home()
                        onOpenBondSettings()
                    }
                }
                composable("info") { DeviceInfo(state, onDisconnectSession) }
                composable("diagnostics") { Diagnostics(state, onRefresh, onGetOperation, onAckOperation, onTestStream) }
                composable("about") { About() }
            }
        }
    }
}
