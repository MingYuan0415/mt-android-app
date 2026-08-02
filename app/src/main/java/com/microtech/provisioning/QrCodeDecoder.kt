package com.microtech.provisioning

import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class NoQrCodeFoundException : IllegalArgumentException("No QR code found")
class InvalidProvisioningQrException(cause: Throwable) :
    IllegalArgumentException("Invalid provisioning QR code", cause)

class QrCodeDecoder(
    private val scanner: BarcodeScanner = BarcodeScanning.getClient(),
) : AutoCloseable {
    suspend fun decode(image: InputImage): ProvisioningBootstrap =
        suspendCancellableCoroutine { continuation ->
            scanner.process(image)
                .addOnSuccessListener { barcodes ->
                    val value = barcodes.firstOrNull {
                        it.format == Barcode.FORMAT_QR_CODE && it.rawValue != null
                    }?.rawValue
                    if (value == null) {
                        continuation.resumeWithException(NoQrCodeFoundException())
                    } else {
                        runCatching { ProvisioningBootstrapParser.parse(value) }
                            .onSuccess(continuation::resume)
                            .onFailure {
                                continuation.resumeWithException(InvalidProvisioningQrException(it))
                            }
                    }
                }
                .addOnFailureListener(continuation::resumeWithException)
        }

    override fun close() {
        scanner.close()
    }
}
