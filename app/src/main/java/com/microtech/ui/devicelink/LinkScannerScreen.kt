package com.microtech.ui.devicelink

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.common.util.concurrent.ListenableFuture
import com.microtech.R
import com.microtech.link.qr.LinkQr
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

@Composable
fun LinkScannerScreen(
    onQrDetected: (LinkQr) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var cameraGranted by remember {
        mutableStateOf(context.hasPermission(Manifest.permission.CAMERA))
    }
    var permissionRequested by rememberSaveable { mutableStateOf(false) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> cameraGranted = granted }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                cameraGranted = context.hasPermission(Manifest.permission.CAMERA)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(cameraGranted, permissionRequested) {
        if (!cameraGranted && !permissionRequested) {
            permissionRequested = true
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    if (cameraGranted) {
        CameraScanner(onQrDetected = onQrDetected, onBack = onBack)
    } else {
        CameraPermissionContent(
            onBack = onBack,
            onRequestPermission = { permissionLauncher.launch(Manifest.permission.CAMERA) },
            onOpenSettings = {
                context.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null),
                    ),
                )
            },
        )
    }
}

@Composable
private fun CameraScanner(
    onQrDetected: (LinkQr) -> Unit,
    onBack: () -> Unit,
) {
    var camera by remember { mutableStateOf<Camera?>(null) }
    var torchEnabled by remember { mutableStateOf(false) }
    var invalidCount by remember { mutableIntStateOf(0) }
    var cameraFailed by remember { mutableStateOf(false) }
    val accent = Color(0xFF70F1D7)

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        CameraPreview(
            modifier = Modifier.fillMaxSize(),
            onDetected = onQrDetected,
            onInvalidQr = { invalidCount++ },
            onCameraReady = {
                camera = it
                cameraFailed = false
            },
            onCameraError = { cameraFailed = true },
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.68f))
                .statusBarsPadding()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = stringResource(R.string.device_link_back),
                    tint = Color.White,
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.device_link_scanner_title),
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = stringResource(R.string.device_link_scanner_mode),
                    color = Color.White.copy(alpha = 0.68f),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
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
                            if (torchEnabled) R.string.device_link_torch_off else R.string.device_link_torch_on,
                        ),
                        tint = if (torchEnabled) accent else Color.White,
                    )
                }
            }
        }

        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val availableHeight = (maxHeight - 220.dp).coerceAtLeast(120.dp)
            val frameSize = minOf(maxWidth * 0.74f, availableHeight, 292.dp)
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(frameSize)
                    .border(2.dp, accent, MaterialTheme.shapes.small),
            )
        }

        Surface(
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
            color = Color.Black.copy(alpha = 0.76f),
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
                    tint = if (cameraFailed || invalidCount > 0) MaterialTheme.colorScheme.tertiary else accent,
                    modifier = Modifier.size(28.dp),
                )
                Spacer(Modifier.size(14.dp))
                Column {
                    Text(
                        text = when {
                            cameraFailed -> stringResource(R.string.device_link_camera_failed)
                            invalidCount > 0 -> stringResource(R.string.device_link_invalid_qr)
                            else -> stringResource(R.string.device_link_scanner_ready)
                        },
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = stringResource(R.string.device_link_scan_privacy),
                        color = Color.White.copy(alpha = 0.66f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}

@Composable
private fun CameraPermissionContent(
    onBack: () -> Unit,
    onRequestPermission: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        IconButton(onClick = onBack, modifier = Modifier.align(Alignment.Start)) {
            Icon(
                Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = stringResource(R.string.device_link_back),
            )
        }
        Spacer(Modifier.weight(1f))
        Icon(
            Icons.Rounded.CameraAlt,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(44.dp),
        )
        Spacer(Modifier.height(18.dp))
        Text(
            stringResource(R.string.device_link_camera_permission_title),
            style = MaterialTheme.typography.headlineSmall,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.device_link_camera_permission_body),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyLarge,
        )
        Spacer(Modifier.height(24.dp))
        Button(onClick = onRequestPermission, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.device_link_camera_permission_action))
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.device_link_open_settings))
        }
        Spacer(Modifier.weight(1.2f))
    }
}

@Composable
private fun CameraPreview(
    modifier: Modifier,
    onDetected: (LinkQr) -> Unit,
    onInvalidQr: () -> Unit,
    onCameraReady: (Camera) -> Unit,
    onCameraError: (Throwable) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val cameraExecutor = remember(context) { ContextCompat.getMainExecutor(context) }
    val exposureController = remember(cameraExecutor) { QrExposureBiasController(cameraExecutor) }
    var previewSize by remember { mutableStateOf(IntSize.Zero) }
    val previewView = remember(context) {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.PERFORMANCE
            addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
                previewSize = IntSize(
                    width = (right - left).coerceAtLeast(0),
                    height = (bottom - top).coerceAtLeast(0),
                )
            }
        }
    }
    val analyzer = remember(exposureController) {
        CameraXLinkQrAnalyzer(
            onDetected = onDetected,
            onInvalid = { onInvalidQr() },
            onLuminanceSample = exposureController::onSample,
        )
    }
    val provider by produceState<ProcessCameraProvider?>(initialValue = null, context) {
        value = runCatching { ProcessCameraProvider.getInstance(context).await(context) }
            .onFailure(onCameraError)
            .getOrNull()
    }

    AndroidView(factory = { previewView }, modifier = modifier)
    DisposableEffect(analyzer) {
        onDispose { analyzer.close() }
    }
    DisposableEffect(provider, lifecycleOwner, analyzer, previewSize) {
        val cameraProvider = provider
        val viewPort = previewView.viewPort
        if (cameraProvider == null || previewSize == IntSize.Zero || viewPort == null) {
            onDispose {}
        } else {
            val preview = Preview.Builder().build().also {
                it.surfaceProvider = previewView.surfaceProvider
            }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setTargetResolution(Size(1280, 720))
                .build()
                .also { it.setAnalyzer(cameraExecutor, analyzer) }
            val useCaseGroup = UseCaseGroup.Builder()
                .addUseCase(preview)
                .addUseCase(analysis)
                .setViewPort(viewPort)
                .build()
            val boundCamera = runCatching {
                cameraProvider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    useCaseGroup,
                )
            }.onFailure(onCameraError).getOrNull()

            if (boundCamera == null) {
                analysis.clearAnalyzer()
                onDispose { cameraProvider.unbind(preview, analysis) }
            } else {
                var meteringStarted = false
                val streamObserver = Observer<PreviewView.StreamState> { streamState ->
                    if (streamState == PreviewView.StreamState.STREAMING && !meteringStarted) {
                        meteringStarted = true
                        exposureController.attach(boundCamera)
                        startCenterAutoExposure(boundCamera, previewView)
                    } else if (streamState != PreviewView.StreamState.STREAMING) {
                        meteringStarted = false
                        exposureController.detach(boundCamera)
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
}

private fun startCenterAutoExposure(camera: Camera, previewView: PreviewView) {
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

private class QrExposureBiasController(private val executor: Executor) {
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
            smoothedShadow > SHADOW_TOO_BRIGHT && smoothedHighlight >= HIGHLIGHT_BRIGHT_ENOUGH ->
                current - halfEv
            smoothedHighlight < HIGHLIGHT_TOO_DARK -> current + halfEv
            else -> current
        }.coerceIn(minimum, maximum)

        if (target != current) {
            resetSamples()
            submit(activeCamera, target)
        }
    }

    private fun exposureIndex(camera: Camera, exposureEv: Float): Int? {
        val exposureState = camera.cameraInfo.exposureState
        if (!exposureState.isExposureCompensationSupported) return null
        val stepEv = exposureState.exposureCompensationStep.toFloat()
        if (stepEv <= 0f) return null
        return (exposureEv / stepEv)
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

private fun Context.hasPermission(permission: String): Boolean =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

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

private const val AE_METERING_REGION_SIZE = 0.35f
private const val HALF_EV = 0.5f
private const val INITIAL_EXPOSURE_EV = -1.5f
private const val MAX_NEGATIVE_EXPOSURE_EV = -2.5f
private const val REQUIRED_STABLE_SAMPLES = 3
private const val SHADOW_TOO_BRIGHT = 90f
private const val HIGHLIGHT_BRIGHT_ENOUGH = 180f
private const val HIGHLIGHT_TOO_DARK = 155f
