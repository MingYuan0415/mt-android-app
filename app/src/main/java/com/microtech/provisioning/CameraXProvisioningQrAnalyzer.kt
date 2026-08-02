package com.microtech.provisioning

import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

class CameraXProvisioningQrAnalyzer(
    private val onDetected: (ProvisioningBootstrap) -> Unit,
    private val onError: (Throwable) -> Unit = {},
    private val decoder: QrCodeDecoder = QrCodeDecoder(),
) : ImageAnalysis.Analyzer, AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val analyzing = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    @ExperimentalGetImage
    override fun analyze(imageProxy: ImageProxy) {
        if (closed.get() || !analyzing.compareAndSet(false, true)) {
            imageProxy.close()
            return
        }
        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            analyzing.set(false)
            imageProxy.close()
            return
        }
        val image = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
        scope.launch {
            try {
                onDetected(decoder.decode(image))
            } catch (error: Throwable) {
                if (!closed.get() && error !is NoQrCodeFoundException) onError(error)
            } finally {
                analyzing.set(false)
                imageProxy.close()
            }
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            scope.cancel()
            decoder.close()
        }
    }
}
