package com.microtech.ui.devicelink

import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.common.InputImage
import com.microtech.link.qr.LinkQr
import com.microtech.link.qr.LinkQrDecoder
import com.microtech.link.qr.NoQrCodeFoundException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class QrLuminanceSample(
    val shadow: Int,
    val highlight: Int,
)

class CameraXLinkQrAnalyzer(
    private val onDetected: (LinkQr) -> Unit,
    private val onInvalid: (Throwable) -> Unit = {},
    private val onLuminanceSample: (QrLuminanceSample) -> Unit = {},
    private val decoder: LinkQrDecoder = LinkQrDecoder(),
) : ImageAnalysis.Analyzer, AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val analyzing = AtomicBoolean(false)
    private val detected = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val decoderClosed = AtomicBoolean(false)
    private val inFlight = AtomicReference<Job?>(null)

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
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val qr = decoder.decode(image)
                if (closed.get()) {
                    qr.close()
                } else if (detected.compareAndSet(false, true)) {
                    try {
                        onDetected(qr)
                    } catch (error: Throwable) {
                        qr.close()
                        detected.set(false)
                        throw error
                    }
                } else {
                    qr.close()
                }
            } catch (error: Throwable) {
                if (!closed.get() && error !is NoQrCodeFoundException) {
                    onInvalid(error)
                }
            } finally {
                analyzing.set(false)
                imageProxy.close()
            }
        }
        inFlight.set(job)
        job.invokeOnCompletion {
            inFlight.compareAndSet(job, null)
            if (closed.get()) closeResources()
        }
        /* close() may have run while the frame was being prepared: a lazy
         * job started on an already-cancelled scope never executes its
         * finally, leaking the image proxy. Release it explicitly. */
        if (closed.get()) {
            job.cancel()
            analyzing.set(false)
            imageProxy.close()
            return
        }
        job.start()
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            val active = inFlight.get()
            if (active == null) {
                closeResources()
            } else {
                active.invokeOnCompletion { closeResources() }
            }
        }
    }

    private fun closeResources() {
        if (decoderClosed.compareAndSet(false, true)) {
            decoder.close()
            scope.cancel()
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
                histogram[buffer.get(offset).toInt() and 0xff]++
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
