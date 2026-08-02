package com.microtech.provisioning

import com.microtech.provisioning.contract.v1.EncryptedEventFrame
import com.microtech.provisioning.contract.v1.ProvisioningEvent
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class DecryptedProvisioningEvent(
    val event: ProvisioningEvent,
    val sequence: Long,
    val sequenceGap: Boolean,
)

sealed class EventFrameException(message: String, cause: Throwable? = null) :
    Exception(message, cause) {
    class Invalid(message: String, cause: Throwable? = null) : EventFrameException(message, cause)
    class Replay : EventFrameException("Event sequence is stale or replayed")
    class Authentication(cause: Throwable) : EventFrameException("Event authentication failed", cause)
}

class EventCipher(
    eventKey: ByteArray,
    noncePrefix: ByteArray,
    private val subscriptionId: Int,
    sequenceBaseline: Long,
    private val serviceUuid: UUID = ProvisioningConstants.SERVICE_UUID,
) : AutoCloseable {
    private val key = eventKey.copyOf()
    private val prefix = noncePrefix.copyOf()
    private var lastSequence = sequenceBaseline

    init {
        require(key.size == 32) { "Event key must be 32 bytes" }
        require(prefix.size == 4) { "Nonce prefix must be 4 bytes" }
        require(subscriptionId != 0) { "Subscription ID must be nonzero" }
        require(sequenceBaseline >= 0) { "Sequence baseline must be nonnegative" }
    }

    @Synchronized
    fun decrypt(serializedFrame: ByteArray): DecryptedProvisioningEvent {
        if (serializedFrame.size > ProvisioningConstants.MAXIMUM_EVENT_FRAME_BYTES) {
            throw EventFrameException.Invalid("Event frame exceeds the contract limit")
        }
        val frame = try {
            EncryptedEventFrame.parseFrom(serializedFrame)
        } catch (error: Exception) {
            throw EventFrameException.Invalid("Event frame is not valid protobuf", error)
        }
        if (frame.subscriptionId != subscriptionId) {
            throw EventFrameException.Invalid("Event subscription does not match")
        }
        if (frame.sequence <= lastSequence) {
            throw EventFrameException.Replay()
        }
        if (frame.tag.size() != 16 || frame.ciphertext.isEmpty) {
            throw EventFrameException.Invalid("Event ciphertext or tag length is invalid")
        }

        val sequenceGap = frame.sequence != lastSequence + 1
        val plaintext = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, nonce(frame.sequence)),
            )
            cipher.updateAAD(aad(frame.sequence))
            cipher.doFinal(frame.ciphertext.toByteArray() + frame.tag.toByteArray())
        } catch (error: AEADBadTagException) {
            throw EventFrameException.Authentication(error)
        } catch (error: Exception) {
            throw EventFrameException.Invalid("Unable to decrypt event frame", error)
        }

        val event = try {
            ProvisioningEvent.parseFrom(plaintext)
        } catch (error: Exception) {
            throw EventFrameException.Invalid("Event plaintext is not valid protobuf", error)
        } finally {
            plaintext.fill(0)
        }
        lastSequence = frame.sequence
        return DecryptedProvisioningEvent(event, frame.sequence, sequenceGap)
    }

    private fun nonce(sequence: Long): ByteArray = ByteBuffer.allocate(12)
        .order(ByteOrder.BIG_ENDIAN)
        .put(prefix)
        .putLong(sequence)
        .array()

    private fun aad(sequence: Long): ByteArray = ByteBuffer.allocate(AAD_PREFIX.size + 16 + 4 + 8)
        .order(ByteOrder.BIG_ENDIAN)
        .put(AAD_PREFIX)
        .put(uuidBytes())
        .putInt(subscriptionId)
        .putLong(sequence)
        .array()

    private fun uuidBytes(): ByteArray = ByteBuffer.allocate(16)
        .order(ByteOrder.BIG_ENDIAN)
        .putLong(serviceUuid.mostSignificantBits)
        .putLong(serviceUuid.leastSignificantBits)
        .array()

    override fun close() {
        key.fill(0)
        prefix.fill(0)
        lastSequence = Long.MAX_VALUE
    }

    private companion object {
        val AAD_PREFIX = "MT-PROV-EVENT-V1".toByteArray(Charsets.US_ASCII)
    }
}
