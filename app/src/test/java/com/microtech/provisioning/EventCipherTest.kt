package com.microtech.provisioning

import com.google.protobuf.ByteString
import com.microtech.provisioning.contract.v1.EncryptedEventFrame
import com.microtech.provisioning.contract.v1.WifiState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class EventCipherTest {
    @Test
    fun decryptsSharedContractVector() {
        val vector = loadVector()
        EventCipher(
            vector.getString("key_hex").hexBytes(),
            vector.getString("nonce_prefix_hex").hexBytes(),
            vector.getInt("subscription_id"),
            0,
        ).use { cipher ->
            val result = cipher.decrypt(vector.frame())
            assertFalse(result.sequenceGap)
            assertEquals(1, result.event.generation)
            assertEquals(WifiState.WIFI_STATE_CONNECTED, result.event.snapshot.state)
            assertEquals("MT-Test", result.event.snapshot.ssid.toStringUtf8())
        }
    }

    @Test
    fun rejectsReplayAndAuthenticationFailure() {
        val vector = loadVector()
        EventCipher(
            vector.getString("key_hex").hexBytes(),
            vector.getString("nonce_prefix_hex").hexBytes(),
            vector.getInt("subscription_id"),
            0,
        ).use { cipher ->
            val frame = vector.frame()
            cipher.decrypt(frame)
            assertThrows(EventFrameException.Replay::class.java) { cipher.decrypt(frame) }
        }

        val badTag = vector.getString("tag_hex").hexBytes().also { it[0] = (it[0].toInt() xor 1).toByte() }
        val frame = EncryptedEventFrame.newBuilder()
            .setSubscriptionId(vector.getInt("subscription_id"))
            .setSequence(1)
            .setCiphertext(ByteString.copyFrom(vector.getString("ciphertext_hex").hexBytes()))
            .setTag(ByteString.copyFrom(badTag))
            .build()
            .toByteArray()
        EventCipher(
            vector.getString("key_hex").hexBytes(),
            vector.getString("nonce_prefix_hex").hexBytes(),
            vector.getInt("subscription_id"),
            0,
        ).use { cipher ->
            assertThrows(EventFrameException.Authentication::class.java) { cipher.decrypt(frame) }
        }
    }

    @Test
    fun marksForwardSequenceGap() {
        val vector = loadVector()
        val secondFrame = encryptedFrame(vector, 2)
        EventCipher(
            vector.getString("key_hex").hexBytes(),
            vector.getString("nonce_prefix_hex").hexBytes(),
            vector.getInt("subscription_id"),
            0,
        ).use { cipher ->
            assertTrue(cipher.decrypt(secondFrame).sequenceGap)
        }
    }

    @Test
    fun rejectsEverySharedCryptoMutation() {
        val vector = loadVector()
        val fixtures = JSONArray(
            requireNotNull(javaClass.getResource("/crypto/invalid-v1.json"))
                .readText(Charsets.UTF_8),
        )
        for (index in 0 until fixtures.length()) {
            val mutation = fixtures.getJSONObject(index).getString("mutation")
            val prefix = vector.getString("nonce_prefix_hex").hexBytes()
            var subscriptionId = vector.getInt("subscription_id")
            var serviceUuid = ProvisioningConstants.SERVICE_UUID
            val frame = EncryptedEventFrame.parseFrom(vector.frame()).toBuilder()
            when (mutation) {
                "nonce_prefix" -> prefix[0] = (prefix[0].toInt() xor 1).toByte()
                "sequence" -> frame.sequence = frame.sequence + 1
                "subscription_id" -> frame.subscriptionId = frame.subscriptionId + 1
                "service_uuid" -> serviceUuid = UUID.fromString(
                    "00000000-0000-0000-0000-000000000000",
                )
                "ciphertext" -> frame.ciphertext = ByteString.copyFrom(
                    frame.ciphertext.toByteArray().also {
                        it[0] = (it[0].toInt() xor 1).toByte()
                    },
                )
                "tag" -> frame.tag = ByteString.copyFrom(
                    frame.tag.toByteArray().also {
                        it[0] = (it[0].toInt() xor 1).toByte()
                    },
                )
                else -> error("Unsupported crypto fixture mutation: $mutation")
            }
            EventCipher(
                vector.getString("key_hex").hexBytes(),
                prefix,
                subscriptionId,
                0,
                serviceUuid,
            ).use { cipher ->
                assertThrows(EventFrameException::class.java) {
                    cipher.decrypt(frame.build().toByteArray())
                }
            }
        }
    }

    private fun loadVector(): JSONObject {
        val text = requireNotNull(javaClass.getResource("/crypto/aes-gcm-v1.json"))
            .readText(Charsets.UTF_8)
        return JSONObject(text)
    }

    private fun JSONObject.frame(): ByteArray = EncryptedEventFrame.newBuilder()
        .setSubscriptionId(getInt("subscription_id"))
        .setSequence(getLong("sequence"))
        .setCiphertext(ByteString.copyFrom(getString("ciphertext_hex").hexBytes()))
        .setTag(ByteString.copyFrom(getString("tag_hex").hexBytes()))
        .build()
        .toByteArray()

    private fun encryptedFrame(vector: JSONObject, sequence: Long): ByteArray {
        val prefix = vector.getString("nonce_prefix_hex").hexBytes()
        val subscriptionId = vector.getInt("subscription_id")
        val service = ProvisioningConstants.SERVICE_UUID
        val nonce = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
            .put(prefix).putLong(sequence).array()
        val aadPrefix = "MT-PROV-EVENT-V1".toByteArray(Charsets.US_ASCII)
        val aad = ByteBuffer.allocate(aadPrefix.size + 16 + 4 + 8).order(ByteOrder.BIG_ENDIAN)
            .put(aadPrefix)
            .putLong(service.mostSignificantBits)
            .putLong(service.leastSignificantBits)
            .putInt(subscriptionId)
            .putLong(sequence)
            .array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(vector.getString("key_hex").hexBytes(), "AES"),
            GCMParameterSpec(128, nonce),
        )
        cipher.updateAAD(aad)
        val encrypted = cipher.doFinal(vector.getString("plaintext_hex").hexBytes())
        return EncryptedEventFrame.newBuilder()
            .setSubscriptionId(subscriptionId)
            .setSequence(sequence)
            .setCiphertext(ByteString.copyFrom(encrypted.copyOfRange(0, encrypted.size - 16)))
            .setTag(ByteString.copyFrom(encrypted.copyOfRange(encrypted.size - 16, encrypted.size)))
            .build()
            .toByteArray()
    }

    private fun String.hexBytes(): ByteArray = chunked(2)
        .map { it.toInt(16).toByte() }
        .toByteArray()
}
