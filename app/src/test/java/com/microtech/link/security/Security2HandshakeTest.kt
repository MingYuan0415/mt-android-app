package com.microtech.link.security

import com.google.protobuf.ByteString
import com.microtech.link.security.proto.S2SessionResp0
import com.microtech.link.security.proto.S2SessionResp1
import com.microtech.link.security.proto.Sec2Payload
import com.microtech.link.security.proto.SecSchemeVersion
import com.microtech.link.security.proto.SessionData
import com.microtech.link.security.proto.Status
import com.microtech.link.security.srp6a.BigIntegerUtils
import com.microtech.link.security.srp6a.SRP6CryptoParams
import com.microtech.link.security.srp6a.SRP6Exception
import com.microtech.link.security.srp6a.SRP6Routines
import com.microtech.link.security.srp6a.XRoutineWithUserIdentity
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Security 2 client handshake and AES-GCM session tests against an
 * in-repository SRP server fake.
 *
 * The counter convention under test (a single shared counter incremented
 * after both encrypt and decrypt, starting at 1 from the Resp1 nonce) is
 * NOT frozen by the pinned contract: `fixtures/core/v2/security_adapter.json`
 * is descriptive and the contract repository contains no counter vectors.
 * Real-device verification is tracked in DEVICE_LINK_HARDWARE_VALIDATION.md.
 */
class Security2HandshakeTest {
    private val config: SRP6CryptoParams = SRP6CryptoParams.getInstance(3072, "SHA-512")
    private val username = "microtech".toByteArray()

    @Test
    fun completesHandshakeAndRoundTripsCiphertext() {
        val salt = ByteArray(16) { (0x10 + it).toByte() }
        val password = ByteArray(16) { (0x20 + it).toByte() }
        val device = FakeDevice(config, salt, username, password)

        val client = Security2(username, password, 1)
        try {
            val step0 = requireNotNull(client.getNextRequestInSession(null))
            val command0 = SessionData.parseFrom(step0).sec2.sc0
            val clientA = BigIntegerUtils.bigIntegerFromBytes(command0.clientPubkey.toByteArray())

            val response0 = resp0(device.serverPublic, salt)
            val step1 = requireNotNull(client.getNextRequestInSession(response0))
            val command1 = SessionData.parseFrom(step1).sec2.sc1
            /* Espressif security2.c requires a fixed 64-byte client proof. */
            assertEquals(64, command1.clientProof.size())
            val clientM1 = BigIntegerUtils.bigIntegerFromBytes(command1.clientProof.toByteArray())

            val deviceM2 = device.verifyAndAnswer(clientA, clientM1)
            val deviceNonce = deviceNonce()
            assertNull(client.getNextRequestInSession(resp1(deviceM2, deviceNonce)))
            assertNull(secretField(client, "client"))
            assertNull(secretField(client, "userName"))
            assertNull(secretField(client, "clientProof"))
            assertNull(secretField(client, "sharedKey"))

            val plaintext = "device-link-handshake".toByteArray()
            val sessionKey = secretField(client, "key") as ByteArray
            val sessionNonce = secretField(client, "deviceNonce") as ByteArray
            val initialCounter = be32(sessionNonce, 8)

            val first = client.encrypt(plaintext)
            val afterFirstEncrypt = secretField(client, "counter") as Long
            assertEquals(initialCounter + 1, afterFirstEncrypt)
            val response1 = deviceResponse(sessionKey, sessionNonce, afterFirstEncrypt, plaintext)
            assertArrayEquals(plaintext, client.decrypt(response1))

            val second = client.encrypt(plaintext)
            assertNotNull(first)
            assertNotNull(second)
            assertTrue(first!!.size > plaintext.size)
            assertFalse(first.contentEquals(second))
            val afterSecondEncrypt = secretField(client, "counter") as Long
            assertEquals(initialCounter + 3, afterSecondEncrypt)
            val response2 = deviceResponse(sessionKey, sessionNonce, afterSecondEncrypt, plaintext)
            assertArrayEquals(plaintext, client.decrypt(response2))
        } finally {
            client.close()
        }
    }

    @Test
    fun shortCiphertextClosesAuthenticatedSession() {
        val salt = ByteArray(16) { (0x10 + it).toByte() }
        val password = ByteArray(16) { (0x20 + it).toByte() }
        val device = FakeDevice(config, salt, username, password)
        val client = Security2(username, password, 1)
        try {
            runHandshake(client, device, salt)

            val error = assertThrows(Security2Exception::class.java) {
                client.decrypt(ByteArray(8))
            }

            assertEquals(Security2Exception.Kind.PROTOCOL, error.kind)
            assertEquals(true, secretField(client, "closed"))
        } finally {
            client.close()
        }
    }

    @Test
    fun failedAuthenticationTagClosesAuthenticatedSession() {
        val salt = ByteArray(16) { (0x10 + it).toByte() }
        val password = ByteArray(16) { (0x20 + it).toByte() }
        val device = FakeDevice(config, salt, username, password)
        val client = Security2(username, password, 1)
        try {
            runHandshake(client, device, salt)
            val sessionKey = secretField(client, "key") as ByteArray
            val sessionNonce = secretField(client, "deviceNonce") as ByteArray
            val counter = be32(sessionNonce, 8).toLong() and 0xffff_ffffL
            val ciphertext = deviceResponse(
                sessionKey,
                sessionNonce,
                counter,
                "response".toByteArray(),
            )
            ciphertext[ciphertext.lastIndex] = (ciphertext.last().toInt() xor 1).toByte()

            val error = assertThrows(Security2Exception::class.java) {
                client.decrypt(ciphertext)
            }

            assertEquals(Security2Exception.Kind.PROTOCOL, error.kind)
            assertEquals(true, secretField(client, "closed"))
        } finally {
            client.close()
        }
    }

    @Test
    fun closeZeroizesEveryRetainedSecret() {
        val salt = ByteArray(16) { (0x10 + it).toByte() }
        val device = FakeDevice(config, salt, username, ByteArray(16) { (0x20 + it).toByte() })
        val client = Security2(username, ByteArray(16) { (0x20 + it).toByte() }, 1)
        runHandshake(client, device, salt)
        val keyReference = secretField(client, "key") as ByteArray
        val nonceReference = secretField(client, "deviceNonce") as ByteArray

        client.close()

        assertTrue(keyReference.all { it == 0.toByte() })
        assertTrue(nonceReference.all { it == 0.toByte() })
        assertNull(secretField(client, "key"))
        assertNull(secretField(client, "sharedKey"))
        assertNull(secretField(client, "deviceNonce"))
        assertNull(secretField(client, "clientProof"))
        assertNull(secretField(client, "userName"))
        assertNull(secretField(client, "client"))
        assertNull(secretField(client, "cipher"))
        assertEquals(true, secretField(client, "closed"))
    }

    @Test
    fun successfulProofWipesHandshakeArraysBeforeReturning() {
        val salt = ByteArray(16) { (0x10 + it).toByte() }
        val password = ByteArray(16) { (0x20 + it).toByte() }
        val device = FakeDevice(config, salt, username, password)
        val client = Security2(username, password, 1)
        try {
            val step0 = requireNotNull(client.getNextRequestInSession(null))
            val command0 = SessionData.parseFrom(step0).sec2.sc0
            val clientA = BigIntegerUtils.bigIntegerFromBytes(command0.clientPubkey.toByteArray())
            val step1 = requireNotNull(client.getNextRequestInSession(resp0(device.serverPublic, salt)))
            val command1 = SessionData.parseFrom(step1).sec2.sc1
            val clientProofReference = secretField(client, "clientProof") as ByteArray
            val usernameReference = secretField(client, "userName") as ByteArray
            val srpClient = requireNotNull(secretField(client, "client"))
            val passwordReference = privateField(srpClient, "passwordBytes") as ByteArray
            val deviceM2 = device.verifyAndAnswer(
                clientA,
                BigIntegerUtils.bigIntegerFromBytes(command1.clientProof.toByteArray()),
            )

            client.getNextRequestInSession(resp1(deviceM2, deviceNonce()))

            assertTrue(clientProofReference.all { it == 0.toByte() })
            assertTrue(usernameReference.all { it == 0.toByte() })
            assertTrue(passwordReference.all { it == 0.toByte() })
            assertNull(secretField(client, "client"))
        } finally {
            client.close()
        }
    }

    @Test
    fun finalUnsignedCounterCompletesTheResponseThenCloses() {
        val salt = ByteArray(16) { (0x10 + it).toByte() }
        val password = ByteArray(16) { (0x20 + it).toByte() }
        val device = FakeDevice(config, salt, username, password)
        val client = Security2(username, password, 1)
        try {
            runHandshake(client, device, salt)
            val sessionKey = secretField(client, "key") as ByteArray
            val sessionNonce = secretField(client, "deviceNonce") as ByteArray
            setLongField(client, "counter", 0xFFFF_FFFEL)

            assertNotNull(client.encrypt("last-request".toByteArray()))
            assertEquals(0xFFFF_FFFFL, secretField(client, "counter"))
            assertEquals(false, secretField(client, "closed"))
            val finalResponse = deviceResponse(
                sessionKey,
                sessionNonce,
                0xFFFF_FFFFL,
                "last-response".toByteArray(),
            )
            assertArrayEquals("last-response".toByteArray(), client.decrypt(finalResponse))
            assertEquals(true, secretField(client, "closed"))
            assertThrows(Security2Exception::class.java) {
                client.encrypt("after-exhaustion".toByteArray())
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun encryptAfterCloseFailsDeterministically() {
        val salt = ByteArray(16) { (0x10 + it).toByte() }
        val password = ByteArray(16) { (0x20 + it).toByte() }
        val device = FakeDevice(config, salt, username, password)
        val client = Security2(username, password, 1)
        runHandshake(client, device, salt)
        client.close()

        assertThrows(Security2Exception::class.java) {
            client.encrypt("closed".toByteArray())
        }
        assertThrows(Security2Exception::class.java) {
            client.decrypt(ByteArray(16))
        }
    }

    @Test
    fun wrongPasswordFailsTheServerProof() {
        val salt = ByteArray(16) { (0x10 + it).toByte() }
        val device = FakeDevice(config, salt, username, ByteArray(16) { 0x11 })
        val client = Security2(username, ByteArray(16) { 0x22 }, 1)
        try {
            val step0 = requireNotNull(client.getNextRequestInSession(null))
            val command0 = SessionData.parseFrom(step0).sec2.sc0
            val clientA = BigIntegerUtils.bigIntegerFromBytes(command0.clientPubkey.toByteArray())
            val step1 = requireNotNull(client.getNextRequestInSession(resp0(device.serverPublic, salt)))
            val command1 = SessionData.parseFrom(step1).sec2.sc1
            val clientM1 = BigIntegerUtils.bigIntegerFromBytes(command1.clientProof.toByteArray())
            assertThrows(SRP6Exception::class.java) {
                device.verifyAndAnswer(clientA, clientM1)
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun step0DeviceStatusesPreserveTheirFailureDomains() {
        val expected = listOf(
            Status.InvalidSecScheme to Security2Exception.Kind.PROTOCOL,
            Status.InvalidProto to Security2Exception.Kind.PROTOCOL,
            Status.InvalidArgument to Security2Exception.Kind.PROTOCOL,
            Status.TooManySessions to Security2Exception.Kind.SESSION,
            Status.InternalError to Security2Exception.Kind.SESSION,
            Status.CryptoError to Security2Exception.Kind.SESSION,
            Status.InvalidSession to Security2Exception.Kind.SESSION,
        )
        for ((status, kind) in expected) {
            val client = Security2(username, ByteArray(16) { 0x20 }, 1)
            try {
                requireNotNull(client.getNextRequestInSession(null))
                val error = assertThrows(Security2Exception::class.java) {
                    client.getNextRequestInSession(failedResp0(status.number))
                }
                assertEquals("status=$status", kind, error.kind)
            } finally {
                client.close()
            }
        }

        val client = Security2(username, ByteArray(16) { 0x20 }, 1)
        try {
            requireNotNull(client.getNextRequestInSession(null))
            val error = assertThrows(Security2Exception::class.java) {
                client.getNextRequestInSession(failedResp0(99))
            }
            assertEquals(Security2Exception.Kind.PROTOCOL, error.kind)
        } finally {
            client.close()
        }
    }

    @Test
    fun step1InvalidSessionIsTheOnlyDeviceAuthenticationStatus() {
        val expected = listOf(
            Status.InvalidSession to Security2Exception.Kind.AUTHENTICATION,
            Status.InvalidArgument to Security2Exception.Kind.PROTOCOL,
            Status.InternalError to Security2Exception.Kind.SESSION,
        )
        for ((status, kind) in expected) {
            val salt = ByteArray(16) { (0x10 + it).toByte() }
            val password = ByteArray(16) { (0x20 + it).toByte() }
            val device = FakeDevice(config, salt, username, password)
            val client = Security2(username, password, 1)
            try {
                advanceToStep1(client, device, salt)
                val error = assertThrows(Security2Exception::class.java) {
                    client.getNextRequestInSession(failedResp1(status.number))
                }
                assertEquals("status=$status", kind, error.kind)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun handshakeSurvivesLeadingZeroSaltByte() {
        val salt = ByteArray(16) { it.toByte() }
        val password = ByteArray(16) { (0x20 + it).toByte() }
        val device = FakeDevice(config, salt, username, password)
        val client = Security2(username, password, 1)
        try {
            runHandshake(client, device, salt)
        } finally {
            client.close()
        }
    }

    @Test
    fun rejectsShortDeviceSalt() {
        val salt = ByteArray(15) { (0x10 + it).toByte() }
        val device = FakeDevice(config, ByteArray(16) { (0x10 + it).toByte() }, username, ByteArray(16) { 0x20 })
        val client = Security2(username, ByteArray(16) { 0x20 }, 1)
        try {
            requireNotNull(client.getNextRequestInSession(null))
            assertThrows(RuntimeException::class.java) {
                client.getNextRequestInSession(resp0(device.serverPublic, salt))
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun rejectsSixteenByteNonce() {
        val salt = ByteArray(16) { (0x10 + it).toByte() }
        val device = FakeDevice(config, salt, username, ByteArray(16) { 0x20 })
        val client = Security2(username, ByteArray(16) { 0x20 }, 1)
        try {
            val (step1, clientA) = advanceToStep1(client, device, salt)
            val sixteenByteNonce = ByteArray(16) { (0x40 + it).toByte() }
            val deviceM2 = verifyStep1(client, step1, clientA, device)
            assertThrows(RuntimeException::class.java) {
                client.getNextRequestInSession(resp1(deviceM2, sixteenByteNonce))
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun rejectsNonUnitInitialCounter() {
        val salt = ByteArray(16) { (0x10 + it).toByte() }
        val device = FakeDevice(config, salt, username, ByteArray(16) { 0x20 })
        val client = Security2(username, ByteArray(16) { 0x20 }, 1)
        try {
            val (step1, clientA) = advanceToStep1(client, device, salt)
            val deviceM2 = verifyStep1(client, step1, clientA, device)
            val nonce = deviceNonce()
            nonce[11] = 0
            assertThrows(RuntimeException::class.java) {
                client.getNextRequestInSession(resp1(deviceM2, nonce))
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun rejectsShortDeviceProof() {
        val salt = ByteArray(16) { (0x10 + it).toByte() }
        val device = FakeDevice(config, salt, username, ByteArray(16) { 0x20 })
        val client = Security2(username, ByteArray(16) { 0x20 }, 1)
        try {
            val (step1, clientA) = advanceToStep1(client, device, salt)
            val deviceM2 = verifyStep1(client, step1, clientA, device)
            val truncated = BigIntegerUtils.unsignedFixed(deviceM2, 64).copyOfRange(0, 63)
            assertThrows(RuntimeException::class.java) {
                client.getNextRequestInSession(
                    resp1(BigIntegerUtils.bigIntegerFromBytes(truncated), deviceNonce()),
                )
            }
        } finally {
            client.close()
        }
    }

    private fun advanceToStep1(client: Security2, device: FakeDevice, salt: ByteArray): Pair<ByteArray, BigInteger> {
        val step0 = requireNotNull(client.getNextRequestInSession(null))
        val command0 = SessionData.parseFrom(step0).sec2.sc0
        val clientA = BigIntegerUtils.bigIntegerFromBytes(command0.clientPubkey.toByteArray())
        val step1 = requireNotNull(client.getNextRequestInSession(resp0(device.serverPublic, salt)))
        return step1 to clientA
    }

    private fun verifyStep1(
        client: Security2,
        step1: ByteArray,
        clientA: BigInteger,
        device: FakeDevice,
    ): BigInteger {
        val command1 = SessionData.parseFrom(step1).sec2.sc1
        val clientM1 = BigIntegerUtils.bigIntegerFromBytes(command1.clientProof.toByteArray())
        return device.verifyAndAnswer(clientA, clientM1)
    }

    private fun runHandshake(client: Security2, device: FakeDevice, salt: ByteArray) {
        val step0 = requireNotNull(client.getNextRequestInSession(null))
        val command0 = SessionData.parseFrom(step0).sec2.sc0
        val clientA = BigIntegerUtils.bigIntegerFromBytes(command0.clientPubkey.toByteArray())
        val step1 = requireNotNull(client.getNextRequestInSession(resp0(device.serverPublic, salt)))
        val command1 = SessionData.parseFrom(step1).sec2.sc1
        val clientM1 = BigIntegerUtils.bigIntegerFromBytes(command1.clientProof.toByteArray())
        val deviceM2 = device.verifyAndAnswer(clientA, clientM1)
        val deviceNonce = deviceNonce()
        assertNull(client.getNextRequestInSession(resp1(deviceM2, deviceNonce)))
    }

    private fun resp0(serverPublic: BigInteger, salt: ByteArray): ByteArray =
        SessionData.newBuilder()
            .setSecVer(SecSchemeVersion.SecScheme2)
            .setSec2(
                Sec2Payload.newBuilder().setMsg(com.microtech.link.security.proto.Sec2MsgType.S2Session_Response0).setSr0(
                    S2SessionResp0.newBuilder()
                        .setStatus(Status.Success)
                        .setDevicePubkey(ByteString.copyFrom(BigIntegerUtils.bigIntegerToBytes(serverPublic)))
                        .setDeviceSalt(ByteString.copyFrom(salt)),
                ),
            )
            .build()
            .toByteArray()

    private fun resp1(deviceM2: BigInteger, deviceNonce: ByteArray): ByteArray =
        SessionData.newBuilder()
            .setSecVer(SecSchemeVersion.SecScheme2)
            .setSec2(
                Sec2Payload.newBuilder().setMsg(com.microtech.link.security.proto.Sec2MsgType.S2Session_Response1).setSr1(
                    S2SessionResp1.newBuilder()
                        .setStatus(Status.Success)
                        .setDeviceProof(ByteString.copyFrom(BigIntegerUtils.unsignedFixed(deviceM2, 64)))
                        .setDeviceNonce(ByteString.copyFrom(deviceNonce)),
                ),
            )
            .build()
            .toByteArray()

    private fun failedResp0(statusValue: Int): ByteArray = SessionData.newBuilder()
        .setSecVer(SecSchemeVersion.SecScheme2)
        .setSec2(
            Sec2Payload.newBuilder()
                .setMsg(com.microtech.link.security.proto.Sec2MsgType.S2Session_Response0)
                .setSr0(S2SessionResp0.newBuilder().setStatusValue(statusValue)),
        )
        .build()
        .toByteArray()

    private fun failedResp1(statusValue: Int): ByteArray = SessionData.newBuilder()
        .setSecVer(SecSchemeVersion.SecScheme2)
        .setSec2(
            Sec2Payload.newBuilder()
                .setMsg(com.microtech.link.security.proto.Sec2MsgType.S2Session_Response1)
                .setSr1(S2SessionResp1.newBuilder().setStatusValue(statusValue)),
        )
        .build()
        .toByteArray()

    private fun deviceNonce(): ByteArray =
        ByteArray(12) { (0x40 + it).toByte() }.also {
            it[8] = 0
            it[9] = 0
            it[10] = 0
            it[11] = 1
        }

    private fun secretField(instance: Any, name: String): Any? {
        val field = Security2::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.get(instance)
    }

    private fun privateField(instance: Any, name: String): Any? {
        val field = instance.javaClass.getDeclaredField(name)
        field.isAccessible = true
        return field.get(instance)
    }

    private fun be32(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xff) shl 24) or
            ((data[offset + 1].toLong() and 0xff) shl 16) or
            ((data[offset + 2].toLong() and 0xff) shl 8) or
            (data[offset + 3].toLong() and 0xff)

    private fun setLongField(instance: Any, name: String, value: Long) {
        val field = Security2::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.setLong(instance, value)
    }

    private fun deviceResponse(
        sessionKey: ByteArray,
        deviceNonce: ByteArray,
        counter: Long,
        plaintext: ByteArray,
    ): ByteArray {
        val nonce = ByteArray(12)
        System.arraycopy(deviceNonce, 0, nonce, 0, 8)
        System.arraycopy(
            byteArrayOf(
                (counter shr 24).toByte(),
                (counter shr 16).toByte(),
                (counter shr 8).toByte(),
                counter.toByte(),
            ),
            0,
            nonce,
            8,
            4,
        )
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(sessionKey, "AES"),
            GCMParameterSpec(128, nonce),
        )
        return cipher.doFinal(plaintext)
    }

    private class FakeDevice(
        private val config: SRP6CryptoParams,
        private val salt: ByteArray,
        private val username: ByteArray,
        password: ByteArray,
    ) {
        private val srp = SRP6Routines()
        private val digest: MessageDigest = config.getMessageDigestInstance()
        private val x = XRoutineWithUserIdentity().computeX(digest, salt, username, password)
        private val verifier = config.g.modPow(x, config.N)
        private val serverPrivate = srp.generatePrivateValue(config.N, SecureRandom())
        private val k = srp.computeK(digest, config.N, config.g)

        val serverPublic: BigInteger =
            (k.multiply(verifier).add(config.g.modPow(serverPrivate, config.N))).mod(config.N)

        fun verifyAndAnswer(clientPublic: BigInteger, clientEvidence: BigInteger): BigInteger {
            val u = srp.computeU(digest, config.N, clientPublic, serverPublic)
            val shared = srp.computeSessionKey(config.N, verifier, u, clientPublic, serverPrivate)
            val sessionKey = srp.computeSharedSessionKey(digest, shared)
            val expected = clientEvidenceM1(clientPublic, sessionKey)
            if (expected != clientEvidence) {
                throw SRP6Exception("Bad client credentials", SRP6Exception.CauseType.BAD_CREDENTIALS)
            }
            digest.update(BigIntegerUtils.unsignedFixed(clientPublic, 384))
            digest.update(BigIntegerUtils.unsignedFixed(clientEvidence, 64))
            digest.update(BigIntegerUtils.unsignedFixed(sessionKey, 64))
            return BigIntegerUtils.bigIntegerFromBytes(digest.digest())
        }

        private fun clientEvidenceM1(clientPublic: BigInteger, sessionKey: BigInteger): BigInteger {
            val n = BigIntegerUtils.bigIntegerToBytes(config.N)
            val rawG = BigIntegerUtils.bigIntegerToBytes(config.g)
            digest.update(n)
            val hn = digest.digest()
            val g = if (rawG.size < n.size) {
                ByteArray(n.size).also {
                    System.arraycopy(rawG, 0, it, n.size - rawG.size, rawG.size)
                }
            } else {
                rawG
            }
            digest.update(g)
            val hg = digest.digest()
            val xored = ByteArray(hn.size) { (hn[it].toInt() xor hg[it].toInt()).toByte() }
            digest.update(username)
            val hi = digest.digest()
            digest.update(xored)
            digest.update(hi)
            digest.update(salt)
            digest.update(BigIntegerUtils.unsignedFixed(clientPublic, 384))
            digest.update(BigIntegerUtils.bigIntegerToBytes(serverPublic))
            digest.update(BigIntegerUtils.unsignedFixed(sessionKey, 64))
            return BigIntegerUtils.bigIntegerFromBytes(digest.digest())
        }
    }
}
