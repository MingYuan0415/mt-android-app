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

data class QrLuminanceSample(
    val shadow: Int,
    val highlight: Int,
)

class CameraXProvisioningQrAnalyzer(
    private val onDetected: (ProvisioningBootstrap) -> Unit,
    private val onError: (Throwable) -> Unit = {},
    private val onLuminanceSample: (QrLuminanceSample) -> Unit = {},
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
        luminanceSample(imageProxy)?.let { sample ->
            runCatching { onLuminanceSample(sample) }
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

    private fun luminanceSample(imageProxy: ImageProxy): QrLuminanceSample? {
        val plane = imageProxy.planes.firstOrNull() ?: return null
        val crop = imageProxy.cropRect
        val width = crop.width()
        val height = crop.height()
        if (width <= 0 || height <= 0) return null

        val sensorRotated = imageProxy.imageInfo.rotationDegrees % 180 != 0
        val horizontalMargin = if (sensorRotated) width * 41 / 100 else width * 32 / 100
        val verticalMargin = if (sensorRotated) height * 32 / 100 else height * 41 / 100
        val left = crop.left + horizontalMargin
        val right = crop.right - horizontalMargin
        val top = crop.top + verticalMargin
        val bottom = crop.bottom - verticalMargin
        val sampleStep = maxOf(2, minOf(width, height) / 100)
        val histogram = IntArray(256)
        val buffer = plane.buffer
        var samples = 0

        for (y in top until bottom step sampleStep) {
            val rowOffset = y * plane.rowStride
            for (x in left until right step sampleStep) {
                val offset = rowOffset + x * plane.pixelStride
                if (offset >= buffer.limit()) continue
                histogram[buffer.get(offset).toInt() and 0xFF]++
                samples++
            }
        }
        if (samples == 0) return null

        return QrLuminanceSample(
            shadow = histogram.percentile(samples, SHADOW_PERCENTILE),
            highlight = histogram.percentile(samples, HIGHLIGHT_PERCENTILE),
        )
    }

    private fun IntArray.percentile(samples: Int, percentile: Int): Int {
        val target = (samples * percentile + 99) / 100
        var cumulative = 0
        for (luminance in indices) {
            cumulative += this[luminance]
            if (cumulative >= target) return luminance
        }
        return lastIndex
    }

    private companion object {
        const val SHADOW_PERCENTILE = 20
        const val HIGHLIGHT_PERCENTILE = 80
    }
}
