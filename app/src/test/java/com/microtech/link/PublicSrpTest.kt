package com.microtech.link

import com.microtech.link.LinkFixtures
import com.microtech.link.security.PublicSrp
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Consumes `fixtures/core/v2/security.json`: the public SRP known-answer
 * vector and the invalid derivation inputs. The instance identifier is
 * passed as the raw advertisement-order bytes the fixture documents.
 */
class PublicSrpTest {
    @Test
    fun derivesTheDocumentedKnownAnswer() {
        val security = LinkFixtures.jsonObject("/core/v2/security.json")
        val vector = security.getJSONObject("public_bootstrap")

        val input = vector.getString("input_hex").hexBytes()
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(input)
        assertArrayEquals(vector.getString("sha256_hex").hexBytes(), digest)

        /* Advertisement-order bytes 12 34 56, exactly as documented. */
        val password = PublicSrp.derive(vector.getString("instance_id_hex").hexBytes())
        assertEquals(vector.getString("password_ascii"), String(password, Charsets.US_ASCII))
        assertEquals(PublicSrp.PASSWORD_ASCII_BYTES, password.size)
    }

    @Test
    fun littleEndianIdentifierRoundTripsToAdvertisementOrder() {
        /* The scanner packs ad bytes id0 id1 id2 into a little-endian int;
         * instanceIdBytes must reconstruct the original advertisement order. */
        assertArrayEquals(
            hexBytes("123456"),
            PublicSrp.instanceIdBytes(0x563412),
        )
    }

    @Test
    fun rejectsInvalidInstanceIds() {
        assertThrows(LinkException.Protocol::class.java) {
            PublicSrp.derive(ByteArray(0))
        }
        assertThrows(LinkException.Protocol::class.java) {
            PublicSrp.derive(ByteArray(2) { 1 })
        }
        assertThrows(LinkException.Protocol::class.java) {
            PublicSrp.derive(ByteArray(4) { 1 })
        }
        assertThrows(LinkException.Protocol::class.java) {
            PublicSrp.derive(ByteArray(3))
        }
        assertThrows(LinkException.Protocol::class.java) {
            PublicSrp.instanceIdBytes(0)
        }
        assertThrows(LinkException.Protocol::class.java) {
            PublicSrp.instanceIdBytes(0x1000000)
        }
        assertThrows(LinkException.Protocol::class.java) {
            PublicSrp.instanceIdBytes(-1)
        }
    }

    private fun hexBytes(hex: String): ByteArray =
        hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun String.hexBytes(): ByteArray = hexBytes(this)
}
