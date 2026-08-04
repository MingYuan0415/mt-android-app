package com.microtech.ui.provisioning

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun ProvisioningApp(viewModel: ProvisioningViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val hostView = LocalView.current
    SideEffect {
        hostView.keepScreenOn = state.stressMode && state.route != ProvisioningRoute.SCANNER
    }
    DisposableEffect(hostView) {
        onDispose { hostView.keepScreenOn = false }
    }

    val messageText = state.message?.let { stringResource(it.labelRes()) }
    LaunchedEffect(messageText) {
        if (messageText != null) {
            snackbarHostState.showSnackbar(messageText)
            viewModel.consumeMessage()
        }
    }

    val transientError = state.error?.takeIf {
        it.code == ProvisioningErrorCode.INVALID_QR ||
            (state.credentialEditor != null && it.code == ProvisioningErrorCode.INVALID_CREDENTIALS)
    }
    val transientErrorText = transientError?.let { stringResource(it.code.bodyRes()) }
    LaunchedEffect(transientErrorText) {
        if (transientErrorText != null) {
            snackbarHostState.showSnackbar(transientErrorText)
            viewModel.dismissError()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        AnimatedContent(
            targetState = state.route,
            modifier = Modifier.fillMaxSize(),
            transitionSpec = {
                fadeIn(animationSpec = tween(220)) togetherWith
                    fadeOut(animationSpec = tween(180))
            },
            label = "provisioning-route",
        ) { route ->
            when (route) {
                ProvisioningRoute.SCANNER -> ScannerScreen(
                    state = state,
                    onVisible = viewModel::onScannerVisible,
                    onDetected = viewModel::onBootstrapDetected,
                    onInvalidQr = viewModel::onInvalidQr,
                    onRequestPermission = viewModel::requestCameraPermission,
                    onRequestBluetoothPermission = viewModel::requestBluetoothPermission,
                    onEnableBluetooth = viewModel::requestEnableBluetooth,
                    onOpenSettings = viewModel::openAppSettings,
                    onShowDemo = viewModel::showDemoDialog,
                    onEnableStress = viewModel::enableStressMode,
                    onDisableStress = viewModel::disableStressMode,
                )
                ProvisioningRoute.CONNECTING -> ConnectingScreen(
                    state = state,
                    onRetry = viewModel::retryConnection,
                    onRescan = viewModel::returnToScanner,
                    onBack = viewModel::requestFinishSession,
                )
                ProvisioningRoute.NETWORKS -> NetworksScreen(
                    state = state,
                    onRefresh = viewModel::refreshNetworks,
                    onSelectNetwork = viewModel::selectNetwork,
                    onHiddenNetwork = viewModel::enterHiddenNetwork,
                    onBack = viewModel::requestFinishSession,
                )
                ProvisioningRoute.OPERATION -> OperationScreen(
                    state = state,
                    onCancel = viewModel::cancelActiveOperation,
                    onRetry = viewModel::retryFailedOperation,
                    onBackToNetworks = viewModel::changeNetwork,
                    onBack = viewModel::requestFinishSession,
                )
                ProvisioningRoute.SESSION -> SessionScreen(
                    state = state,
                    onDisconnect = viewModel::disconnectWifi,
                    onReconnect = viewModel::reconnectSaved,
                    onChangeNetwork = viewModel::changeNetwork,
                    onForget = viewModel::requestForgetSaved,
                    onAutoConnect = viewModel::setAutoConnect,
                    onFinish = viewModel::requestFinishSession,
                )
                ProvisioningRoute.STRESS -> StressSessionScreen(
                    state = state,
                    onContinue = viewModel::continueStressSession,
                    onCleanup = viewModel::requestStressCleanup,
                    onAbort = viewModel::requestStressAbort,
                    onReturnToScanner = viewModel::returnToScanner,
                )
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }

    val handlesBack = state.route != ProvisioningRoute.SCANNER ||
        state.credentialEditor != null ||
        state.showDemoDialog ||
        state.showForgetConfirmation ||
        state.showFinishConfirmation ||
        state.showStressCleanupConfirmation ||
        state.showStressAbortConfirmation
    BackHandler(enabled = handlesBack) {
        when {
            state.showFinishConfirmation -> viewModel.dismissFinishConfirmation()
            state.showStressCleanupConfirmation -> viewModel.dismissStressCleanupConfirmation()
            state.showStressAbortConfirmation -> viewModel.dismissStressAbortConfirmation()
            state.showForgetConfirmation -> viewModel.dismissForgetConfirmation()
            state.showDemoDialog -> viewModel.dismissDemoDialog()
            state.credentialEditor != null -> viewModel.dismissCredentialEditor()
            else -> viewModel.handleBack()
        }
    }

    state.credentialEditor?.let { editor ->
        CredentialSheet(
            editor = editor,
            session = state.session,
            onDismiss = viewModel::dismissCredentialEditor,
            onSubmit = viewModel::submitCredentials,
        )
    }
    if (state.showDemoDialog) {
        DemoScenarioDialog(
            onDismiss = viewModel::dismissDemoDialog,
            onSelect = viewModel::startDemo,
        )
    }
    if (state.showForgetConfirmation) {
        ForgetConfirmationDialog(
            onDismiss = viewModel::dismissForgetConfirmation,
            onConfirm = viewModel::confirmForgetSaved,
        )
    }
    if (state.showFinishConfirmation) {
        FinishConfirmationDialog(
            onDismiss = viewModel::dismissFinishConfirmation,
            onConfirm = viewModel::confirmFinishSession,
        )
    }
    if (state.showStressCleanupConfirmation) {
        StressCleanupConfirmationDialog(
            onDismiss = viewModel::dismissStressCleanupConfirmation,
            onConfirm = viewModel::confirmStressCleanup,
        )
    }
    if (state.showStressAbortConfirmation) {
        StressAbortConfirmationDialog(
            onDismiss = viewModel::dismissStressAbortConfirmation,
            onConfirm = viewModel::confirmStressAbort,
        )
    }
}
