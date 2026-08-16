package com.microtech.link.security

import com.microtech.link.LinkConstants
import com.microtech.link.LinkException
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

/**
 * Public-discovery Security 2 password derivation frozen in
 * `docs/core/v2/security.md` (KAT in `fixtures/core/v2/security.json`):
 *
 * ```
 * input = UTF-8("microtech.device-link.v2.public-srp")
 *         || 0x00
 *         || UUID_BYTES("2c77e48c-c510-4230-8d05-63d036dc038b")
 *         || 0x02
 *         || instance_id[3]
 * password = BASE64URL_NO_PADDING(SHA-256(input))
 * ```
 *
 * `UUID_BYTES` is the 16-byte RFC 4122 network-order representation and the
 * three instance-identifier bytes are copied in advertisement order. The
 * result is 43 ASCII bytes. The value is public, not a POP, and must never be
 * displayed or stored as a credential.
 */
object PublicSrp {
    const val LABEL = "microtech.device-link.v2.public-srp"
    const val VERSION_BYTE = 0x02
    const val INSTANCE_ID_BYTES = 3
    const val PASSWORD_ASCII_BYTES = 43

    /** Derives the public password from the three raw advertisement-order
     * instance-identifier bytes (the same order the scanner received them). */
    fun derive(instanceIdBytes: ByteArray, serviceUuid: UUID = LinkConstants.SERVICE_UUID): ByteArray {
        if (instanceIdBytes.size != INSTANCE_ID_BYTES) {
            throw LinkException.Protocol("public instance id must be exactly $INSTANCE_ID_BYTES bytes")
        }
        if (instanceIdBytes.all { it == 0.toByte() }) {
            throw LinkException.Protocol("public instance id must be nonzero")
        }
        val input = ByteArrayOutputStream()
        input.write(LABEL.toByteArray(Charsets.UTF_8))
        input.write(0x00)
        input.write(uuidNetworkBytes(serviceUuid))
        input.write(VERSION_BYTE)
        input.write(instanceIdBytes)
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        input.fill(0)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
            .toByteArray(Charsets.US_ASCII)
    }

    /**
     * Converts the little-endian integer identifier produced by
     * [com.microtech.link.discovery.LinkServiceDataParser] back into the
     * three advertisement-order bytes. Prefer [derive] with the raw bytes
     * when the scanner already exposes them.
     */
    fun instanceIdBytes(identifier: Int): ByteArray {
        if (identifier <= 0 || identifier > 0xffffff) {
            throw LinkException.Protocol("public instance id must be a nonzero 24-bit value")
        }
        return byteArrayOf(
            (identifier and 0xff).toByte(),
            ((identifier shr 8) and 0xff).toByte(),
            ((identifier shr 16) and 0xff).toByte(),
        )
    }

    private fun uuidNetworkBytes(uuid: UUID): ByteArray {
        val bytes = ByteArray(16)
        var most = uuid.mostSignificantBits
        var least = uuid.leastSignificantBits
        for (i in 0 until 8) {
            bytes[i] = ((most ushr (56 - 8 * i)) and 0xff).toByte()
        }
        for (i in 0 until 8) {
            bytes[8 + i] = ((least ushr (56 - 8 * i)) and 0xff).toByte()
        }
        return bytes
    }

    private class ByteArrayOutputStream : java.io.ByteArrayOutputStream() {
        fun fill(value: Int) {
            java.util.Arrays.fill(buf, value.toByte())
        }
    }
}
