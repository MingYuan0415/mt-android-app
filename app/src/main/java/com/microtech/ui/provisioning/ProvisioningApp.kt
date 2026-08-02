package com.microtech.ui.provisioning

import androidx.activity.compose.BackHandler
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController

@Composable
fun ProvisioningApp(viewModel: ProvisioningViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(state.route, backStackEntry?.destination?.route) {
        if (backStackEntry?.destination?.route != state.route.path) {
            navController.navigate(state.route.path) {
                launchSingleTop = true
                if (state.route == ProvisioningRoute.SCANNER) {
                    popUpTo(ProvisioningRoute.SCANNER.path) { inclusive = false }
                }
            }
        }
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

    BackHandler(enabled = state.route != ProvisioningRoute.SCANNER) {
        viewModel.requestFinishSession()
    }

    Box(modifier = Modifier.fillMaxSize()) {
        NavHost(
            navController = navController,
            startDestination = ProvisioningRoute.SCANNER.path,
            modifier = Modifier.fillMaxSize(),
            enterTransition = { fadeIn(animationSpec = tween(220)) },
            exitTransition = { fadeOut(animationSpec = tween(180)) },
            popEnterTransition = { fadeIn(animationSpec = tween(220)) },
            popExitTransition = { fadeOut(animationSpec = tween(180)) },
        ) {
            composable(ProvisioningRoute.SCANNER.path) {
                ScannerScreen(
                    state = state,
                    onVisible = viewModel::onScannerVisible,
                    onDetected = viewModel::onBootstrapDetected,
                    onInvalidQr = viewModel::onInvalidQr,
                    onRequestPermission = viewModel::requestCameraPermission,
                    onRequestBluetoothPermission = viewModel::requestBluetoothPermission,
                    onEnableBluetooth = viewModel::requestEnableBluetooth,
                    onOpenSettings = viewModel::openAppSettings,
                    onShowDemo = viewModel::showDemoDialog,
                )
            }
            composable(ProvisioningRoute.CONNECTING.path) {
                ConnectingScreen(
                    state = state,
                    onRetry = viewModel::retryConnection,
                    onRescan = viewModel::returnToScanner,
                    onBack = viewModel::requestFinishSession,
                )
            }
            composable(ProvisioningRoute.NETWORKS.path) {
                NetworksScreen(
                    state = state,
                    onRefresh = viewModel::refreshNetworks,
                    onSelectNetwork = viewModel::selectNetwork,
                    onHiddenNetwork = viewModel::enterHiddenNetwork,
                    onBack = viewModel::requestFinishSession,
                )
            }
            composable(ProvisioningRoute.OPERATION.path) {
                OperationScreen(
                    state = state,
                    onCancel = viewModel::cancelActiveOperation,
                    onRetry = viewModel::retryFailedOperation,
                    onBackToNetworks = viewModel::changeNetwork,
                    onBack = viewModel::requestFinishSession,
                )
            }
            composable(ProvisioningRoute.SESSION.path) {
                SessionScreen(
                    state = state,
                    onDisconnect = viewModel::disconnectWifi,
                    onReconnect = viewModel::reconnectSaved,
                    onChangeNetwork = viewModel::changeNetwork,
                    onForget = viewModel::requestForgetSaved,
                    onAutoConnect = viewModel::setAutoConnect,
                    onFinish = viewModel::requestFinishSession,
                )
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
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
}
