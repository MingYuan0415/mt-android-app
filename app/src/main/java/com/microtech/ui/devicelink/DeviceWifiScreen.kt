package com.microtech.ui.devicelink

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.microtech.R
import com.microtech.link.v1.V1ScanNetwork
import com.microtech.link.v1.WifiFailure
import com.microtech.link.v1.WifiSecurity
import com.microtech.link.v1.WifiState
import com.microtech.session.*

@Composable
internal fun Recovery(state: DeviceLinkSessionState, query: () -> Unit) {
    Hint(stringResource(R.string.unconfirmed), centered = true)
    Primary(stringResource(R.string.query), "wifi-recover", !state.busy, query)
}

@Composable
private fun Disconnected(state: DeviceLinkSessionState, retry: () -> Unit) {
    Page("offline", Scene.TROUBLE, stringResource(R.string.offline), stringResource(R.string.offline_hint)) {
        Primary(stringResource(R.string.reconnect), "reconnect", !state.busy, retry)
        val history = state.wifiSelection.networks.ifEmpty { state.lastScan?.networks.orEmpty() }
        if (history.isNotEmpty()) {
            GroupTitle(stringResource(R.string.previous))
            Panel { history.forEach { Item(ssidLabel(it.ssid.decodeToString()), Icons.Rounded.Wifi, wifiSecurityLabel(it.security)) } }
        }
    }
}

@Composable
internal fun WifiDetails(state: DeviceLinkSessionState, retry: () -> Unit, refresh: () -> Unit,
    connect: () -> Unit, disconnect: () -> Unit, forget: () -> Unit, query: () -> Unit, choose: () -> Unit) {
    if (!state.connected) return Disconnected(state, retry)
    var confirm by remember(state.pairing.authorizationId) { mutableStateOf(false) }
    val wifi = wifiPresentation(state.wifi)
    Page("wifi-screen", Scene.NETWORK, wifi.title, wifi.ssid?.let { stringResource(R.string.saved, it) }) {
        when {
            state.recoveryRequired -> Recovery(state, query)
            state.operationPhase != DeviceOperationPhase.IDLE || state.busy -> {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Hint(stringResource(R.string.updating))
            }
            else -> {
                wifi.detail?.let { Hint(it, centered = true) }
                if (wifi.action == WifiStatusAction.CONNECT_SAVED || wifi.action == WifiStatusAction.RETRY_CONNECTION) {
                    Primary(stringResource(R.string.connect_saved), "connect-saved", state.canStartWifi, connect)
                }
                if (state.canStartWifi) {
                    if (wifi.canDisconnect || wifi.ssid == null) {
                        Primary(if (wifi.canDisconnect) stringResource(R.string.change) else stringResource(R.string.setup_wifi), "wifi-change", onClick = choose)
                    } else Link(stringResource(R.string.change), "wifi-change", onClick = choose)
                }
                Panel {
                    Item(stringResource(R.string.refresh), Icons.Rounded.Refresh, tag = "refresh", onClick = refresh)
                    if (wifi.canDisconnect && state.canControlDevice) Item(stringResource(R.string.disconnect_wifi), Icons.Rounded.LinkOff,
                        tag = "disconnect-wifi", onClick = disconnect)
                    if (wifi.canForget && state.canControlDevice) Item(stringResource(R.string.clear_wifi), Icons.Rounded.DeleteOutline,
                        tag = "forget", danger = true) { confirm = true }
                }
            }
        }
    }
    if (confirm) ConfirmDialog(stringResource(R.string.clear_wifi), stringResource(R.string.clear_warning),
        stringResource(R.string.clear_all), { confirm = false }, onConfirm = forget)
}

@Composable
internal fun NetworkList(state: DeviceLinkSessionState, retry: () -> Unit, scan: () -> Unit,
    query: () -> Unit, refresh: () -> Unit, choose: (V1ScanNetwork?) -> Unit) {
    if (!state.connected) return Disconnected(state, retry)
    val selection = state.wifiSelection
    val scanning = selection.phase == WifiScanPhase.SCANNING && !state.recoveryRequired
    var help by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(state.canStartWifi, selection.phase) {
        if (state.canStartWifi && selection.phase == WifiScanPhase.IDLE) scan()
    }
    val stale = selection.phase != WifiScanPhase.COMPLETE
    Page("networks", Scene.NETWORK, stringResource(R.string.choose_network), stringResource(R.string.networks_hint)) {
        when {
            state.recoveryRequired -> Recovery(state, query)
            scanning || state.busy || state.operationPhase != DeviceOperationPhase.IDLE -> {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Hint(if (scanning) stringResource(R.string.scanning_wifi) else stringResource(R.string.updating))
            }
            !state.canStartWifi -> {
                Hint(wifiPresentation(state.wifi).title)
                Primary(stringResource(R.string.refresh), "refresh", onClick = refresh)
            }
            selection.phase == WifiScanPhase.FAILED || selection.phase == WifiScanPhase.INTERRUPTED ->
                Hint(stringResource(R.string.scan_interrupted))
            selection.networks.isEmpty() -> Hint(stringResource(R.string.empty_networks))
        }
        if (selection.networks.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    GroupTitle(if (stale) stringResource(R.string.previous) else stringResource(R.string.available))
                }
                if (!state.recoveryRequired) Link(stringResource(R.string.network_scan_short), "wifi-scan", state.canStartWifi, scan)
            }
            Panel {
                selection.networks.forEach { network ->
                    Item(ssidLabel(network.ssid.decodeToString()),
                        if (network.security == WifiSecurity.OPEN) Icons.Rounded.Wifi else Icons.Rounded.Lock,
                        wifiSecurityLabel(network.security), "network", state.canStartWifi && !stale,
                        trailing = { Signal(network.rssiDbm) }) { choose(network) }
                }
            }
        }
        if (!state.recoveryRequired) {
            Panel {
                Item(stringResource(R.string.manual), Icons.Rounded.Add, tag = "manual", enabled = state.canStartWifi) { choose(null) }
                if (selection.networks.isEmpty()) Item(stringResource(R.string.rescan), Icons.Rounded.Refresh, tag = "wifi-scan", enabled = state.canStartWifi, onClick = scan)
            }
            Link(stringResource(R.string.network_help), "wifi-help") { help = true }
        }
    }
    if (help) MessageDialog(stringResource(R.string.network_help), stringResource(R.string.network_help_text),
        onDismiss = { help = false },
        confirmButton = { Link(stringResource(R.string.understood), "help-close") { help = false } })
}

@Composable
internal fun Credentials(state: DeviceLinkSessionState, retry: () -> Unit, previous: WifiProvision? = null,
    submit: (String, String, WifiSecurity, Boolean) -> Boolean) {
    if (!state.connected) return Disconnected(state, retry)
    val selected = state.wifiSelection.selectedSsid
    var ssid by remember(selected) { mutableStateOf(selected ?: previous?.ssid.orEmpty()) }
    val retrySecurity = previous?.takeIf { it.stage == ProvisionStage.CONFIRM_SWITCH }?.security
    var security by remember(selected) {
        mutableStateOf(state.wifiSelection.selectedSecurity ?: retrySecurity ?: WifiSecurity.PERSONAL)
    }
    var password by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    var validate by remember { mutableStateOf(false) }
    val validation = validateWifiCredentials(ssid, password, security)
    val secure = security == WifiSecurity.PERSONAL
    val switching = state.wifi?.state == WifiState.CONNECTED
    val ssidFocus = remember { FocusRequester() }
    val passwordFocus = remember { FocusRequester() }
    val manager = LocalFocusManager.current
    val send = {
        validate = true
        if (validation.valid && state.canStartWifi && submit(ssid, password, security, switching)) {
            manager.clearFocus()
            password = ""
            visible = false
        }
    }
    Page("credentials", title = selected?.let(::ssidLabel) ?: stringResource(R.string.manual)) {
        if (selected == null) {
            val issue = validation.ssidError.takeIf { validate || ssid.isNotEmpty() }
            OutlinedTextField(ssid, { ssid = it }, Modifier.fillMaxWidth().focusRequester(ssidFocus).testTag("wifi-ssid"),
                label = { Text(stringResource(R.string.ssid)) }, singleLine = true, shape = MaterialTheme.shapes.medium,
                isError = issue != null, supportingText = issue?.let { { Text(it) } },
                keyboardOptions = KeyboardOptions(imeAction = if (secure) ImeAction.Next else ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { manager.clearFocus() }))
            ToggleRow(stringResource(R.string.requires_password), secure, "secure-switch") {
                security = if (it) WifiSecurity.PERSONAL else WifiSecurity.OPEN
                password = ""
                visible = false
                validate = false
            }
        }
        if (secure) {
            val issue = if (validation.passwordError != null && (validate || password.isNotEmpty())) {
                stringResource(R.string.invalid_password)
            } else null
            OutlinedTextField(password, { password = it },
                Modifier.fillMaxWidth().focusRequester(passwordFocus).testTag("wifi-password"),
                label = { Text(stringResource(R.string.password)) }, shape = MaterialTheme.shapes.medium, singleLine = true,
                isError = issue != null, supportingText = issue?.let { { Text(it) } },
                visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (switching) manager.clearFocus() else send() }),
                trailingIcon = {
                    IconButton({ visible = !visible }) {
                        Icon(if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                            if (visible) stringResource(R.string.hide_password) else stringResource(R.string.show_password))
                    }
                })
            Hint(stringResource(R.string.private_hint))
        } else Hint(stringResource(R.string.open_warning))
        if (switching) Hint(stringResource(R.string.switch_warning))
        Primary(if (switching) stringResource(R.string.switch_wifi) else stringResource(R.string.join), "wifi-submit", state.canStartWifi, send)
    }
    LaunchedEffect(selected) {
        if (ssid.isEmpty()) ssidFocus.requestFocus()
        else if (secure) passwordFocus.requestFocus()
    }
}

@Composable
internal fun ProvisionResult(state: DeviceLinkSessionState, retry: () -> Unit, query: () -> Unit,
    choose: () -> Unit, done: () -> Unit, edit: () -> Unit, review: () -> Unit = done) {
    if (!state.connected) return Disconnected(state, retry)
    val result = state.provisioning
    val recovery = state.recoveryRequired
    val running = !recovery && (result?.running == true || state.operationPhase != DeviceOperationPhase.IDLE)
    val success = result?.stage == ProvisionStage.CONNECTED && !recovery &&
        state.wifi?.state == WifiState.CONNECTED && state.wifi.profileSsid.decodeToString() == result.ssid
    val title = when {
        recovery -> stringResource(R.string.pending)
        success -> stringResource(R.string.success)
        result?.stage == ProvisionStage.SAVING -> stringResource(R.string.saving)
        result?.stage == ProvisionStage.DISCONNECTING -> stringResource(R.string.switching)
        running -> stringResource(R.string.joining)
        result?.stage == ProvisionStage.CONFIRM_SWITCH -> stringResource(R.string.confirm_switch)
        result?.stage == ProvisionStage.OTHER_NETWORK -> stringResource(R.string.fallback)
        result?.rejection != null -> stringResource(R.string.wifi_rejected,
            stringResource(R.string.setup_wifi), statusText(result.rejection))
        result?.failure == WifiFailure.STORAGE -> stringResource(R.string.saved_failure)
        result?.stage == ProvisionStage.FAILED -> wifiFailureLabel(result.failure)
        else -> stringResource(R.string.interrupted)
    }
    val detail = when {
        result == null || result.stage == ProvisionStage.INTERRUPTED -> stringResource(R.string.interrupted_hint)
        result.stage == ProvisionStage.CONFIRM_SWITCH -> stringResource(R.string.confirm_switch_hint)
        result.stage == ProvisionStage.OTHER_NETWORK -> stringResource(R.string.not_target, ssidLabel(result.ssid))
        success -> stringResource(R.string.success_detail, ssidLabel(result.ssid))
        else -> ssidLabel(result.ssid)
    }
    Page("result", if (success) Scene.SUCCESS else if (running) Scene.WORKING else Scene.TROUBLE, title, detail, hero = true) {
        when {
            recovery -> Recovery(state, query)
            running -> {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Hint(stringResource(R.string.stay_near))
            }
            success -> Primary(stringResource(R.string.done), "done", onClick = done)
            else -> {
                if (result == null || result.stage == ProvisionStage.INTERRUPTED || result.stage == ProvisionStage.CONNECTED) {
                    Primary(stringResource(R.string.review_status), "review-status", onClick = review)
                } else if (result.stage == ProvisionStage.CONFIRM_SWITCH) {
                    Primary(stringResource(R.string.review_switch), "review-switch", onClick = edit)
                } else if (result.failure == WifiFailure.AUTHENTICATION) {
                    Primary(stringResource(R.string.edit_password), "edit-password", onClick = edit)
                    Link(stringResource(R.string.choose_another), "choose-again", onClick = choose)
                } else Primary(stringResource(R.string.choose_another), "choose-again", onClick = choose)
                Link(stringResource(R.string.return_home), "done", onClick = done)
            }
        }
    }
}
