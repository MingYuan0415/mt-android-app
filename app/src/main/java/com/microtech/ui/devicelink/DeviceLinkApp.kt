package com.microtech.ui.devicelink

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle

data class DeviceLinkHostState(
    val bluetoothPermissionGranted: Boolean = true,
    val bluetoothEnabled: Boolean = true,
    val shouldOpenPermissionSettings: Boolean = false,
)

@Composable
fun DeviceLinkApp(
    viewModel: DeviceLinkViewModel,
    hostState: DeviceLinkHostState = DeviceLinkHostState(),
    onOpenHostSettings: () -> Unit = {},
) {
    LaunchedEffect(hostState.bluetoothPermissionGranted, hostState.bluetoothEnabled) {
        viewModel.onHostStateChanged(hostState)
    }
    val state by viewModel.state.collectAsStateWithLifecycle(
        initialValue = DeviceLinkUiState(initializing = true),
    )
    BackHandler(enabled = state.route == DeviceLinkRoute.SCANNER) {
        viewModel.backToHome()
    }
    AnimatedContent(
        targetState = state.route,
        transitionSpec = {
            fadeIn(animationSpec = tween(220)) togetherWith
                fadeOut(animationSpec = tween(180))
        },
        label = "device-link-route",
    ) { route ->
        when (route) {
            DeviceLinkRoute.HOME -> DeviceLinkHomeScreen(
                state = state,
                hostState = hostState,
                onOpenHostSettings = onOpenHostSettings,
                onRetryInitialization = viewModel::retryInitialization,
                onScan = viewModel::showScanner,
                onRecover = viewModel::recover,
                onRefresh = viewModel::refresh,
                onClear = viewModel::clearBinding,
                onCancel = viewModel::cancelBinding,
                onBindFirstPublicDevice = viewModel::onBindFirstPublicDevice,
            )
            DeviceLinkRoute.SCANNER -> LinkScannerScreen(
                onQrDetected = viewModel::onQrDetected,
                onBack = viewModel::backToHome,
            )
        }
    }
}
