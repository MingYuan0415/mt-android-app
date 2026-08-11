package com.microtech.link.security

import com.microtech.link.security.proto.SecSchemeVersion
import com.microtech.link.security.proto.SessionData
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Test

class Security2WireShapeTest {
    @Test
    fun step0RequestCarriesRawUsernameAndFixedWidthPublicKey() {
        val username = "microtech".toByteArray()
        val password = ByteArray(16) { it.toByte() }
        val client = Security2(username, password, 1)
        try {
            val request = client.getNextRequestInSession(null)
            assertNotNull(request)
            val sessionData = SessionData.parseFrom(request)
            assertEquals(SecSchemeVersion.SecScheme2, sessionData.secVer)
            val command0 = sessionData.sec2.sc0
            assertArrayEquals(username, command0.clientUsername.toByteArray())
            /* Espressif security2.c requires a fixed 384-byte public key. */
            assertEquals(384, command0.clientPubkey.size())
        } finally {
            client.close()
        }
    }

    @Test
    fun rejectsNullOrEmptyCredentials() {
        assertThrows(IllegalArgumentException::class.java) {
            Security2(null, ByteArray(16), 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Security2(ByteArray(0), ByteArray(16), 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Security2("microtech".toByteArray(), null, 1)
        }
    }
}
