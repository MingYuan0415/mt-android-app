package com.microtech.link

import com.microtech.link.LinkFixtures
import com.microtech.link.security.PublicSrp
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Consumes `fixtures/core/v2/security.json`: the public SRP known-answer
 * vector and the invalid derivation inputs.
 */
class PublicSrpTest {
    @Test
    fun derivesTheDocumentedKnownAnswer() {
        val security = LinkFixtures.jsonObject("/core/v2/security.json")
        val vector = security.getJSONObject("public_bootstrap")

        val input = vector.getString("input_hex").hexBytes()
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(input)
        assertArrayEquals(vector.getString("sha256_hex").hexBytes(), digest)

        val password = PublicSrp.derive(0x563412)
        assertEquals(vector.getString("password_ascii"), String(password, Charsets.US_ASCII))
        assertEquals(PublicSrp.PASSWORD_ASCII_BYTES, password.size)
    }

    @Test
    fun rejectsInvalidInstanceIds() {
        assertThrows(LinkException.Protocol::class.java) {
            PublicSrp.derive(0)
        }
        assertThrows(LinkException.Protocol::class.java) {
            PublicSrp.derive(0x1000000)
        }
        assertThrows(LinkException.Protocol::class.java) {
            PublicSrp.derive(-1)
        }
    }

    private fun String.hexBytes(): ByteArray =
        chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
