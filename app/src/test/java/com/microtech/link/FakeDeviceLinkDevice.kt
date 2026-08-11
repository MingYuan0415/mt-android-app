package com.microtech.link

import com.google.protobuf.ByteString
import com.microtech.link.security.proto.S2SessionResp0
import com.microtech.link.security.proto.S2SessionResp1
import com.microtech.link.security.proto.Sec2Payload
import com.microtech.link.security.proto.SecSchemeVersion
import com.microtech.link.security.proto.SessionData
import com.microtech.link.security.proto.Status
import com.microtech.link.security.srp6a.BigIntegerUtils
import com.microtech.link.security.srp6a.SRP6CryptoParams
import com.microtech.link.security.srp6a.SRP6Routines
import com.microtech.link.security.srp6a.XRoutineWithUserIdentity
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class FakeDeviceLinkDevice(
    initialPassword: ByteArray,
    private val onRequest: (channel: LinkChannel, plaintext: ByteArray) -> ByteArray,
) {
    private val config: SRP6CryptoParams = SRP6CryptoParams.getInstance(3072, "SHA-512")
    private val srp = SRP6Routines()
    private val digest: MessageDigest = config.getMessageDigestInstance()
    private val nonce: ByteArray = ByteArray(12) { (0x40 + it).toByte() }
        .also { n ->
            n[8] = 0
            n[9] = 0
            n[10] = 0
            n[11] = 1
        }
    private var activePassword: ByteArray = initialPassword.copyOf()
    private var sessionKey: ByteArray = ByteArray(0)
    private var counter: Int = be32(nonce, 8)
    private var clientPublic: BigInteger = BigInteger.ZERO
    private var authenticated = false

    fun switchToLongTerm(password: ByteArray) {
        activePassword = password.copyOf()
        val verifierDigest = config.getMessageDigestInstance()
        val nextX = XRoutineWithUserIdentity().computeX(
            verifierDigest,
            SALT,
            LinkConstants.SECURITY_USERNAME.toByteArray(Charsets.US_ASCII),
            activePassword,
        )
        verifier = config.g.modPow(nextX, config.N)
    }

    private var verifier: BigInteger = config.g.modPow(
        XRoutineWithUserIdentity().computeX(
            config.getMessageDigestInstance(),
            SALT,
            LinkConstants.SECURITY_USERNAME.toByteArray(Charsets.US_ASCII),
            initialPassword,
        ),
        config.N,
    )

    private val serverPrivate: BigInteger = srp.generatePrivateValue(config.N, SecureRandom())
    private val k: BigInteger = srp.computeK(digest, config.N, config.g)

    fun exchange(channel: LinkChannel, wire: ByteArray): ByteArray {
        if (wire.isEmpty()) throw LinkException.InvalidWire("empty device message")
        val type = wire[0].toInt() and 0xff
        val payload = wire.copyOfRange(1, wire.size)
        if (type == LinkConstants.SESSION_TRANSPORT_HANDSHAKE) {
            return framed(LinkConstants.SESSION_TRANSPORT_HANDSHAKE, handshake(payload))
        }
        require(type == LinkConstants.SESSION_TRANSPORT_ENCRYPTED) { "unknown device transport type" }
        check(authenticated) { "device is not authenticated" }
        val plaintext = decrypt(payload)
        val response = try {
            onRequest(channel, plaintext).copyOf()
        } finally {
            plaintext.fill(0)
        }
        val ciphertext = try {
            encrypt(response)
        } finally {
            response.fill(0)
        }
        return framed(LinkConstants.SESSION_TRANSPORT_ENCRYPTED, ciphertext)
    }

    private fun handshake(payload: ByteArray): ByteArray {
        val sessionData = SessionData.parseFrom(payload)
        if (sessionData.secVer != SecSchemeVersion.SecScheme2) {
            throw LinkException.InvalidWire("wrong security version")
        }
        val sec2 = sessionData.sec2
        return when {
            sec2.hasSc0() -> {
                authenticated = false
                counter = be32(nonce, 8)
                clientPublic = BigIntegerUtils.bigIntegerFromBytes(sec2.sc0.clientPubkey.toByteArray())
                response0()
            }
            sec2.hasSc1() -> {
                val clientM1 = BigIntegerUtils.bigIntegerFromBytes(sec2.sc1.clientProof.toByteArray())
                val m2 = try {
                    verifyClient(clientM1)
                } catch (_: IllegalStateException) {
                    return response1(Status.InvalidSession, null)
                }
                authenticated = true
                response1(Status.Success, m2)
            }
            else -> throw LinkException.InvalidWire("unexpected handshake payload")
        }
    }

    private val serverPublic: BigInteger
        get() = (k.multiply(verifier).add(config.g.modPow(serverPrivate, config.N))).mod(config.N)

    private fun response0(): ByteArray = SessionData.newBuilder()
        .setSecVer(SecSchemeVersion.SecScheme2)
        .setSec2(
            Sec2Payload.newBuilder()
                .setMsg(com.microtech.link.security.proto.Sec2MsgType.S2Session_Response0)
                .setSr0(
                    S2SessionResp0.newBuilder()
                        .setStatus(Status.Success)
                        .setDevicePubkey(ByteString.copyFrom(BigIntegerUtils.bigIntegerToBytes(serverPublic)))
                        .setDeviceSalt(ByteString.copyFrom(SALT)),
                ),
        )
        .build()
        .toByteArray()

    private fun verifyClient(clientM1: BigInteger): BigInteger {
        val u = srp.computeU(digest, config.N, clientPublic, serverPublic)
        val shared = srp.computeSessionKey(config.N, verifier, u, clientPublic, serverPrivate)
        val sharedKey = srp.computeSharedSessionKey(digest, shared)
        sessionKey = BigIntegerUtils.unsignedFixed(sharedKey, 64).copyOf(32)
        val expected = clientEvidenceM1(clientPublic, sharedKey)
        check(expected == clientM1) {
            "bad client credentials: expected=${expected.toString(16)} actual=${clientM1.toString(16)}"
        }
        digest.update(BigIntegerUtils.unsignedFixed(clientPublic, 384))
        digest.update(BigIntegerUtils.unsignedFixed(clientM1, 64))
        digest.update(BigIntegerUtils.unsignedFixed(sharedKey, 64))
        return BigIntegerUtils.bigIntegerFromBytes(digest.digest())
    }

    private fun response1(status: Status, m2: BigInteger?): ByteArray {
        val response = S2SessionResp1.newBuilder()
            .setStatus(status)
            .setDeviceNonce(ByteString.copyFrom(nonce))
        if (status == Status.Success) {
            response.setDeviceProof(ByteString.copyFrom(BigIntegerUtils.unsignedFixed(requireNotNull(m2), 64)))
        }
        return SessionData.newBuilder()
        .setSecVer(SecSchemeVersion.SecScheme2)
        .setSec2(
            Sec2Payload.newBuilder()
                .setMsg(com.microtech.link.security.proto.Sec2MsgType.S2Session_Response1)
                .setSr1(response),
        )
        .build()
        .toByteArray()
    }

    private fun clientEvidenceM1(clientPublic: BigInteger, sharedKey: BigInteger): BigInteger {
        val n = BigIntegerUtils.bigIntegerToBytes(config.N)
        val rawG = BigIntegerUtils.bigIntegerToBytes(config.g)
        digest.update(n)
        val hn = digest.digest()
        val g = if (rawG.size < n.size) {
            ByteArray(n.size).also { System.arraycopy(rawG, 0, it, n.size - rawG.size, rawG.size) }
        } else {
            rawG
        }
        digest.update(g)
        val hg = digest.digest()
        val xored = ByteArray(hn.size) { (hn[it].toInt() xor hg[it].toInt()).toByte() }
        digest.update(LinkConstants.SECURITY_USERNAME.toByteArray(Charsets.US_ASCII))
        val hi = digest.digest()
        digest.update(xored)
        digest.update(hi)
            digest.update(SALT)
        digest.update(BigIntegerUtils.unsignedFixed(clientPublic, 384))
        digest.update(BigIntegerUtils.bigIntegerToBytes(serverPublic))
        digest.update(BigIntegerUtils.unsignedFixed(sharedKey, 64))
        return BigIntegerUtils.bigIntegerFromBytes(digest.digest())
    }

    private fun encrypt(plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(sessionKey, "AES"), GCMParameterSpec(128, nonce(counter++)))
        return cipher.doFinal(plaintext)
    }

    private fun decrypt(ciphertext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(sessionKey, "AES"), GCMParameterSpec(128, nonce(counter++)))
        return cipher.doFinal(ciphertext)
    }

    private fun nonce(counterValue: Int): ByteArray {
        val iv = nonce.copyOf(12)
        System.arraycopy(
            byteArrayOf(
                (counterValue shr 24).toByte(),
                (counterValue shr 16).toByte(),
                (counterValue shr 8).toByte(),
                counterValue.toByte(),
            ),
            0,
            iv,
            8,
            4,
        )
        return iv
    }

    private fun framed(type: Int, payload: ByteArray): ByteArray =
        byteArrayOf(type.toByte()) + payload

    companion object {
        val SALT: ByteArray = (0x10..0x1f).map { it.toByte() }.toByteArray()

        private fun be32(data: ByteArray, offset: Int): Int =
            ((data[offset].toInt() and 0xff) shl 24) or
                ((data[offset + 1].toInt() and 0xff) shl 16) or
                ((data[offset + 2].toInt() and 0xff) shl 8) or
                (data[offset + 3].toInt() and 0xff)
    }
}
