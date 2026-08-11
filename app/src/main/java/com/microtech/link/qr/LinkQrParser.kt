package com.microtech.link.qr

import com.squareup.moshi.JsonReader
import com.microtech.link.LinkConstants
import com.microtech.link.LinkException
import okio.Buffer
import java.io.IOException
import java.util.Base64

object LinkQrParser {
    private const val BASE64_URL_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    fun parse(rawValue: String): LinkQr = try {
        parseValidated(rawValue)
    } catch (error: IllegalArgumentException) {
        throw LinkException.InvalidQr(error.message ?: "Invalid QR payload", error)
    }

    private fun parseValidated(rawValue: String): LinkQr {
        require(rawValue.toByteArray(Charsets.UTF_8).size <= LinkConstants.QR_MAX_PAYLOAD_BYTES) {
            "QR payload is too large"
        }
        var version: String? = null
        var name: String? = null
        var service: String? = null
        var discriminatorText: String? = null
        var popText: String? = null
        var expiresInMs: Long? = null
        val seenNames = mutableSetOf<String>()
        val reader = JsonReader.of(Buffer().writeUtf8(rawValue)).apply { isLenient = false }
        try {
            require(reader.peek() == JsonReader.Token.BEGIN_OBJECT) { "QR payload must be an object" }
            reader.beginObject()
            while (reader.hasNext()) {
                val field = reader.nextName()
                require(seenNames.add(field)) { "Duplicate QR field: $field" }
                when (field) {
                    "ver" -> version = reader.nextStrictString(field)
                    "name" -> name = reader.nextStrictString(field)
                    "service" -> service = reader.nextStrictString(field)
                    "discriminator" -> discriminatorText = reader.nextStrictString(field)
                    "pop" -> popText = reader.nextStrictString(field)
                    "expires_in_ms" -> {
                        require(reader.peek() == JsonReader.Token.NUMBER) {
                            "expires_in_ms must be an integer"
                        }
                        val encoded = reader.nextString()
                        require(encoded.matches(STRICT_INTEGER)) {
                            "expires_in_ms must be an integer"
                        }
                        expiresInMs = encoded.toLongOrNull()
                            ?: throw IllegalArgumentException("expires_in_ms is out of range")
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            require(reader.peek() == JsonReader.Token.END_DOCUMENT) {
                "QR payload has trailing data"
            }
        } catch (error: IOException) {
            throw LinkException.InvalidQr("Invalid QR payload", error)
        } finally {
            reader.close()
        }

        val requiredVersion = version ?: throw IllegalArgumentException("Missing or invalid QR field: ver")
        val requiredName = name ?: throw IllegalArgumentException("Missing or invalid QR field: name")
        val requiredService = service ?: throw IllegalArgumentException("Missing or invalid QR field: service")
        val requiredDiscriminator = discriminatorText
            ?: throw IllegalArgumentException("Missing or invalid QR field: discriminator")
        val requiredPop = popText ?: throw IllegalArgumentException("Missing or invalid QR field: pop")
        val requiredExpiry = expiresInMs
            ?: throw IllegalArgumentException("Missing or invalid QR field: expires_in_ms")

        require(requiredVersion == LinkConstants.QR_VERSION) { "Unsupported QR version" }
        require(requiredName == LinkConstants.SHORT_NAME) { "Unexpected QR device name" }
        require(requiredService == LinkConstants.SERVICE_UUID.toString()) {
            "Unexpected Device Link service"
        }
        require(requiredExpiry in 1..LinkConstants.QR_EXPIRES_IN_MS_MAX) {
            "expires_in_ms is out of range"
        }
        val discriminator = decodeBase64Url(
            requiredDiscriminator,
            LinkConstants.QR_DISCRIMINATOR_BYTES,
            "discriminator",
        )
        require(discriminator.any { it != 0.toByte() }) {
            "discriminator must be nonzero"
        }
        val pop = decodeBase64Url(requiredPop, LinkConstants.QR_POP_BYTES, "pop")
        require(pop.any { it != 0.toByte() }) { "pop must be nonzero" }
        return LinkQr(requiredName, LinkConstants.SERVICE_UUID, discriminator, pop, requiredExpiry)
    }

    private fun JsonReader.nextStrictString(name: String): String {
        require(peek() == JsonReader.Token.STRING) { "Missing or invalid QR field: $name" }
        return nextString()
    }

    private fun decodeBase64Url(value: String, expectedBytes: Int, name: String): ByteArray {
        require(value.length >= 2) { "$name is too short" }
        require(value.all { it in BASE64_URL_ALPHABET }) { "$name is not strict Base64URL" }
        require(value.length % 4 != 1) { "$name has an invalid Base64URL length" }
        val padding = "=".repeat((4 - value.length % 4) % 4)
        val decoded = try {
            Base64.getUrlDecoder().decode(value + padding)
        } catch (error: IllegalArgumentException) {
            throw LinkException.InvalidQr("$name is not strict Base64URL", error)
        }
        require(decoded.size == expectedBytes) {
            "$name must decode to $expectedBytes bytes"
        }
        require(base64UrlEncode(decoded) == value) { "$name is not canonical Base64URL" }
        return decoded
    }

    private fun base64UrlEncode(data: ByteArray): String {
        val output = StringBuilder()
        var index = 0
        while (index + 2 < data.size) {
            val value = ((data[index].toInt() and 0xff) shl 16) or
                ((data[index + 1].toInt() and 0xff) shl 8) or
                (data[index + 2].toInt() and 0xff)
            output.append(BASE64_URL_ALPHABET[(value shr 18) and 0x3f])
            output.append(BASE64_URL_ALPHABET[(value shr 12) and 0x3f])
            output.append(BASE64_URL_ALPHABET[(value shr 6) and 0x3f])
            output.append(BASE64_URL_ALPHABET[value and 0x3f])
            index += 3
        }
        val remainder = data.size - index
        if (remainder == 1) {
            val value = (data[index].toInt() and 0xff) shl 16
            output.append(BASE64_URL_ALPHABET[(value shr 18) and 0x3f])
            output.append(BASE64_URL_ALPHABET[(value shr 12) and 0x3f])
        } else if (remainder == 2) {
            val value = ((data[index].toInt() and 0xff) shl 16) or
                ((data[index + 1].toInt() and 0xff) shl 8)
            output.append(BASE64_URL_ALPHABET[(value shr 18) and 0x3f])
            output.append(BASE64_URL_ALPHABET[(value shr 12) and 0x3f])
            output.append(BASE64_URL_ALPHABET[(value shr 6) and 0x3f])
        }
        return output.toString()
    }

    private val STRICT_INTEGER = Regex("-?(0|[1-9][0-9]*)")
}
