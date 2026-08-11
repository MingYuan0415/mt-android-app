package com.microtech.link.qr

import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class NoQrCodeFoundException : IllegalArgumentException("No QR code found")
class InvalidLinkQrException(cause: Throwable) :
    IllegalArgumentException("Invalid Device Link QR code", cause)

class LinkQrDecoder(
    private val scanner: BarcodeScanner = BarcodeScanning.getClient(),
) : AutoCloseable {
    suspend fun decode(image: InputImage): LinkQr =
        suspendCancellableCoroutine { continuation ->
            scanner.process(image)
                .addOnSuccessListener { barcodes ->
                    val value = barcodes.firstOrNull {
                        it.format == Barcode.FORMAT_QR_CODE && it.rawValue != null
                    }?.rawValue
                    if (!continuation.isActive) return@addOnSuccessListener
                    if (value == null) {
                        continuation.resumeWithException(NoQrCodeFoundException())
                    } else {
                        runCatching { LinkQrParser.parse(value) }
                            .onSuccess { qr ->
                                if (continuation.isActive) {
                                    continuation.resume(qr) { _, cancelledQr, _ ->
                                        cancelledQr.close()
                                    }
                                } else {
                                    qr.close()
                                }
                            }
                            .onFailure {
                                if (continuation.isActive) {
                                    continuation.resumeWithException(InvalidLinkQrException(it))
                                }
                            }
                    }
                }
                .addOnFailureListener {
                    if (continuation.isActive) continuation.resumeWithException(it)
                }
        }

    override fun close() {
        scanner.close()
    }
}
