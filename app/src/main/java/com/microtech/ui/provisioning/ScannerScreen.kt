package com.microtech.ui.provisioning

import android.content.Context
import android.util.Size
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Observer
import com.google.common.util.concurrent.ListenableFuture
import com.microtech.BuildConfig
import com.microtech.R
import com.microtech.provisioning.CameraXProvisioningQrAnalyzer
import com.microtech.provisioning.QrLuminanceSample
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

@Composable
fun ScannerScreen(
    state: ProvisioningUiState,
    onVisible: () -> Unit,
    onDetected: (com.microtech.provisioning.ProvisioningBootstrap) -> Unit,
    onInvalidQr: () -> Unit,
    onRequestPermission: () -> Unit,
    onRequestBluetoothPermission: () -> Unit,
    onEnableBluetooth: () -> Unit,
    onOpenSettings: () -> Unit,
    onShowDemo: () -> Unit,
    onEnableStress: () -> Unit,
    onDisableStress: () -> Unit,
) {
    LaunchedEffect(Unit) { onVisible() }
    if (state.cameraPermission == PermissionStatus.GRANTED) {
        CameraScanner(
            onDetected = onDetected,
            onInvalidQr = onInvalidQr,
            onShowDemo = onShowDemo,
            stressMode = state.stressMode,
            onEnableStress = onEnableStress,
            onDisableStress = onDisableStress,
            prerequisiteError = state.error?.takeIf {
                it.code == ProvisioningErrorCode.BLUETOOTH_PERMISSION ||
                    it.code == ProvisioningErrorCode.BLUETOOTH_DISABLED
            },
            bluetoothPermissionPermanentlyDenied =
                state.bluetoothPermission == PermissionStatus.PERMANENTLY_DENIED,
            onRequestBluetoothPermission = onRequestBluetoothPermission,
            onEnableBluetooth = onEnableBluetooth,
            onOpenSettings = onOpenSettings,
        )
    } else {
        CameraPermissionContent(
            permanentlyDenied = state.cameraPermission == PermissionStatus.PERMANENTLY_DENIED,
            onAction = if (state.cameraPermission == PermissionStatus.PERMANENTLY_DENIED) {
                onOpenSettings
            } else {
                onRequestPermission
            },
            onShowDemo = onShowDemo,
            stressMode = state.stressMode,
            onToggleStress = if (state.stressMode) onDisableStress else onEnableStress,
        )
    }
}

@Composable
private fun CameraScanner(
    onDetected: (com.microtech.provisioning.ProvisioningBootstrap) -> Unit,
    onInvalidQr: () -> Unit,
    onShowDemo: () -> Unit,
    stressMode: Boolean,
    onEnableStress: () -> Unit,
    onDisableStress: () -> Unit,
    prerequisiteError: UiError?,
    bluetoothPermissionPermanentlyDenied: Boolean,
    onRequestBluetoothPermission: () -> Unit,
    onEnableBluetooth: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    var camera by remember { mutableStateOf<Camera?>(null) }
    var torchEnabled by remember { mutableStateOf(false) }
    var menuExpanded by remember { mutableStateOf(false) }

    Box(modifier = Modifier.fillMaxSize()) {
        CameraPreview(
            modifier = Modifier.fillMaxSize(),
            onDetected = onDetected,
            onInvalidQr = onInvalidQr,
            onCameraReady = { camera = it },
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.62f))
                .statusBarsPadding()
                .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BrandMark(
                modifier = Modifier.weight(1f),
                contentColor = Color.White,
            )
            if (camera?.cameraInfo?.hasFlashUnit() == true) {
                IconButton(
                    onClick = {
                        torchEnabled = !torchEnabled
                        camera?.cameraControl?.enableTorch(torchEnabled)
                    },
                ) {
                    Icon(
                        imageVector = if (torchEnabled) Icons.Rounded.FlashOff else Icons.Rounded.FlashOn,
                        contentDescription = stringResource(
                            if (torchEnabled) R.string.torch_off else R.string.torch_on,
                        ),
                        tint = Color.White,
                    )
                }
            }
            if (BuildConfig.DEBUG) {
                Box {
                    IconButton(onClick = { menuExpanded = true }) {
                        Icon(
                            Icons.Rounded.MoreVert,
                            contentDescription = stringResource(R.string.more_options),
                            tint = Color.White,
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.demo_device)) },
                            onClick = {
                                menuExpanded = false
                                onShowDemo()
                            },
                        )
                        DropdownMenuItem(
                            leadingIcon = { Icon(Icons.Rounded.Speed, contentDescription = null) },
                            text = {
                                Text(
                                    stringResource(
                                        if (stressMode) R.string.stress_mode_disable
                                        else R.string.stress_mode_enable,
                                    ),
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                if (stressMode) onDisableStress() else onEnableStress()
                            },
                        )
                    }
                }
            }
        }

        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .widthIn(max = 286.dp)
                .fillMaxWidth(0.72f)
                .height(210.dp)
                .border(2.dp, Color(0xFF70F1D7), MaterialTheme.shapes.small),
        )

        if (prerequisiteError == null) {
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth(),
                color = Color.Black.copy(alpha = 0.72f),
            ) {
                Row(
                    modifier = Modifier
                        .navigationBarsPadding()
                        .padding(horizontal = 20.dp, vertical = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.Rounded.QrCodeScanner,
                        contentDescription = null,
                        tint = Color(0xFF70F1D7),
                        modifier = Modifier.size(28.dp),
                    )
                    Spacer(Modifier.size(14.dp))
                    Column {
                        Text(
                            stringResource(
                                if (stressMode) R.string.stress_scanner_title else R.string.scanner_title,
                            ),
                            color = Color.White,
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            stringResource(
                                if (stressMode) R.string.stress_scanner_status else R.string.scanner_status,
                            ),
                            color = Color.White.copy(alpha = 0.76f),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        } else {
            ErrorPanel(
                error = prerequisiteError,
                primaryLabel = stringResource(
                    when {
                        prerequisiteError.code == ProvisioningErrorCode.BLUETOOTH_DISABLED ->
                            R.string.confirm
                        bluetoothPermissionPermanentlyDenied -> R.string.open_settings
                        else -> R.string.confirm
                    },
                ),
                onPrimary = when {
                    prerequisiteError.code == ProvisioningErrorCode.BLUETOOTH_DISABLED ->
                        onEnableBluetooth
                    bluetoothPermissionPermanentlyDenied -> onOpenSettings
                    else -> onRequestBluetoothPermission
                },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(16.dp),
            )
        }
    }
}

@Composable
private fun CameraPermissionContent(
    permanentlyDenied: Boolean,
    onAction: () -> Unit,
    onShowDemo: () -> Unit,
    stressMode: Boolean,
    onToggleStress: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(24.dp),
    ) {
        BrandMark()
        Spacer(Modifier.weight(1f))
        Icon(
            Icons.Rounded.CameraAlt,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(44.dp),
        )
        Spacer(Modifier.height(18.dp))
        Text(
            stringResource(R.string.camera_permission_title),
            style = MaterialTheme.typography.headlineSmall,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.camera_permission_body),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyLarge,
        )
        Spacer(Modifier.height(24.dp))
        Button(onClick = onAction, modifier = Modifier.fillMaxWidth()) {
            Text(
                stringResource(
                    if (permanentlyDenied) R.string.open_settings else R.string.camera_permission_action,
                ),
            )
        }
        if (BuildConfig.DEBUG) {
            Spacer(Modifier.height(8.dp))
            Button(onClick = onShowDemo, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.demo_device))
            }
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onToggleStress, modifier = Modifier.fillMaxWidth()) {
                Text(
                    stringResource(
                        if (stressMode) R.string.stress_mode_disable else R.string.stress_mode_enable,
                    ),
                )
            }
        }
        Spacer(Modifier.weight(1.2f))
    }
}

@Composable
private fun CameraPreview(
    modifier: Modifier,
    onDetected: (com.microtech.provisioning.ProvisioningBootstrap) -> Unit,
    onInvalidQr: () -> Unit,
    onCameraReady: (Camera) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val cameraExecutor = remember(context) { ContextCompat.getMainExecutor(context) }
    val exposureController = remember(cameraExecutor) {
        QrExposureBiasController(cameraExecutor)
    }
    var previewLaidOut by remember { mutableStateOf(false) }
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
                previewLaidOut = right > left && bottom > top
            }
        }
    }
    val analyzer = remember(exposureController) {
        CameraXProvisioningQrAnalyzer(
            onDetected = onDetected,
            onError = { onInvalidQr() },
            onLuminanceSample = exposureController::onSample,
        )
    }
    val provider by produceState<ProcessCameraProvider?>(initialValue = null, context) {
        value = ProcessCameraProvider.getInstance(context).await(context)
    }

    AndroidView(factory = { previewView }, modifier = modifier)
    DisposableEffect(analyzer) {
        onDispose { analyzer.close() }
    }

    DisposableEffect(provider, lifecycleOwner, analyzer, previewLaidOut) {
        val cameraProvider = provider
        val viewPort = previewView.viewPort
        if (cameraProvider == null || !previewLaidOut || viewPort == null) {
            onDispose {}
        } else {
            val preview = Preview.Builder().build().also {
                it.surfaceProvider = previewView.surfaceProvider
            }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setTargetResolution(Size(1280, 720))
                .build()
                .also {
                    it.setAnalyzer(ContextCompat.getMainExecutor(context), analyzer)
                }
            val useCaseGroup = UseCaseGroup.Builder()
                .addUseCase(preview)
                .addUseCase(analysis)
                .setViewPort(viewPort)
                .build()
            val boundCamera = cameraProvider.bindToLifecycle(
                lifecycleOwner,
                CameraSelector.DEFAULT_BACK_CAMERA,
                useCaseGroup,
            )
            exposureController.attach(boundCamera)
            var meteringStarted = false
            val streamObserver = Observer<PreviewView.StreamState> { streamState ->
                if (streamState == PreviewView.StreamState.STREAMING && !meteringStarted) {
                    meteringStarted = true
                    startCenterAutoExposure(
                        camera = boundCamera,
                        previewView = previewView,
                    )
                }
            }
            previewView.previewStreamState.observe(lifecycleOwner, streamObserver)
            onCameraReady(boundCamera)
            onDispose {
                exposureController.detach(boundCamera)
                previewView.previewStreamState.removeObserver(streamObserver)
                analysis.clearAnalyzer()
                cameraProvider.unbind(preview, analysis)
            }
        }
    }
}

private fun startCenterAutoExposure(
    camera: Camera,
    previewView: PreviewView,
) {
    val center = previewView.meteringPointFactory.createPoint(
        previewView.width / 2f,
        previewView.height / 2f,
        AE_METERING_REGION_SIZE,
    )
    val action = FocusMeteringAction.Builder(center, FocusMeteringAction.FLAG_AE)
        .disableAutoCancel()
        .build()
    if (camera.cameraInfo.isFocusMeteringSupported(action)) {
        runCatching { camera.cameraControl.startFocusAndMetering(action) }
    }
}

private class QrExposureBiasController(
    private val executor: Executor,
) {
    private var camera: Camera? = null
    private var requestInFlight = false
    private var generation = 0
    private var samplesSinceAdjustment = 0
    private var smoothedShadow = Float.NaN
    private var smoothedHighlight = Float.NaN

    fun attach(camera: Camera) {
        generation++
        this.camera = camera
        requestInFlight = false
        resetSamples()
        exposureIndex(camera, INITIAL_EXPOSURE_EV)?.let { submit(camera, it) }
    }

    fun detach(camera: Camera) {
        if (this.camera !== camera) return
        generation++
        this.camera = null
        requestInFlight = false
    }

    fun onSample(sample: QrLuminanceSample) {
        val activeCamera = camera ?: return
        if (requestInFlight) return
        smoothedShadow = smooth(smoothedShadow, sample.shadow.toFloat())
        smoothedHighlight = smooth(smoothedHighlight, sample.highlight.toFloat())
        samplesSinceAdjustment++
        if (samplesSinceAdjustment < REQUIRED_STABLE_SAMPLES) return

        val exposureState = activeCamera.cameraInfo.exposureState
        if (!exposureState.isExposureCompensationSupported) return
        val stepEv = exposureState.exposureCompensationStep.toFloat()
        if (stepEv <= 0f) return

        val halfEv = (HALF_EV / stepEv).roundToInt().coerceAtLeast(1)
        val minimum = exposureIndex(activeCamera, MAX_NEGATIVE_EXPOSURE_EV) ?: return
        val maximum = minOf(0, exposureState.exposureCompensationRange.upper)
        val current = exposureState.exposureCompensationIndex
        val target = when {
            smoothedShadow > SHADOW_TOO_BRIGHT &&
                smoothedHighlight >= HIGHLIGHT_BRIGHT_ENOUGH ->
                current - halfEv
            smoothedHighlight < HIGHLIGHT_TOO_DARK -> current + halfEv
            else -> current
        }.coerceIn(minimum, maximum)

        if (target != current) {
            resetSamples()
            submit(activeCamera, target)
        }
    }

    private fun exposureIndex(camera: Camera, negativeEv: Float): Int? {
        val exposureState = camera.cameraInfo.exposureState
        if (!exposureState.isExposureCompensationSupported) return null
        val stepEv = exposureState.exposureCompensationStep.toFloat()
        if (stepEv <= 0f) return null
        return (-negativeEv / stepEv)
            .roundToInt()
            .coerceIn(
                exposureState.exposureCompensationRange.lower,
                minOf(0, exposureState.exposureCompensationRange.upper),
            )
    }

    private fun submit(camera: Camera, target: Int) {
        val requestGeneration = generation
        requestInFlight = true
        val request = runCatching {
            camera.cameraControl.setExposureCompensationIndex(target)
        }.getOrElse {
            requestInFlight = false
            return
        }
        request.addListener(
            {
                runCatching { request.get() }
                if (generation == requestGeneration && this.camera === camera) {
                    requestInFlight = false
                }
            },
            executor,
        )
    }

    private fun resetSamples() {
        samplesSinceAdjustment = 0
        smoothedShadow = Float.NaN
        smoothedHighlight = Float.NaN
    }

    private fun smooth(previous: Float, current: Float): Float =
        if (previous.isNaN()) current else previous * 0.75f + current * 0.25f
}

private const val AE_METERING_REGION_SIZE = 0.35f
private const val HALF_EV = 0.5f
private const val INITIAL_EXPOSURE_EV = 1.5f
private const val MAX_NEGATIVE_EXPOSURE_EV = 2.5f
private const val REQUIRED_STABLE_SAMPLES = 3
private const val SHADOW_TOO_BRIGHT = 90f
private const val HIGHLIGHT_BRIGHT_ENOUGH = 180f
private const val HIGHLIGHT_TOO_DARK = 155f

private suspend fun <T> ListenableFuture<T>.await(context: Context): T =
    suspendCancellableCoroutine { continuation ->
        addListener(
            {
                runCatching { get() }
                    .onSuccess { if (continuation.isActive) continuation.resume(it) }
                    .onFailure { if (continuation.isActive) continuation.resumeWithException(it) }
            },
            ContextCompat.getMainExecutor(context),
        )
        continuation.invokeOnCancellation { cancel(true) }
    }
