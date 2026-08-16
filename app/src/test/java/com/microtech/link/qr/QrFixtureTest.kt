package com.microtech.link.qr

import com.microtech.link.LinkException
import com.microtech.link.LinkFixtures
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Consumes `fixtures/core/v2/qr.json`: the canonical link-v2 payload and all
 * negative vectors.
 */
class QrFixtureTest {
    @Test
    fun canonicalPayloadParsesToTheDocumentedValues() {
        val qr = LinkFixtures.jsonObject("/core/v2/qr.json")
        val decoded = qr.getJSONObject("canonical_decoded")
        val parsed = LinkQrParser.parse(qr.getString("canonical"))
        try {
            assertEquals(decoded.getString("name"), parsed.name)
            assertEquals(0xccbbaa, parsed.discriminatorValue)
            assertEquals(decoded.getLong("expires_in_ms"), parsed.expiresInMs)
            assertArrayEquals("aabbcc".hexBytes(), parsed.discriminatorCopy())
            assertArrayEquals("000102030405060708090a0b0c0d0e0f".hexBytes(), parsed.popCopy())
        } finally {
            parsed.close()
        }
    }

    @Test
    fun invalidVectorsAreRejected() {
        val qr = LinkFixtures.jsonObject("/core/v2/qr.json")
        val invalid = qr.getJSONArray("invalid")
        for (index in 0 until invalid.length()) {
            val case = invalid.getJSONObject(index)
            assertThrows("${case.getString("id")} must be rejected", LinkException.InvalidQr::class.java) {
                LinkQrParser.parse(case.getString("text"))
            }
        }
    }

    @Test
    fun outOfOrderKeysAreRejected() {
        val qr = LinkFixtures.jsonObject("/core/v2/qr.json")
        val canonical = qr.getString("canonical")
        val reordered = reorderKeys(canonical)
        assertThrows(LinkException.InvalidQr::class.java) {
            LinkQrParser.parse(reordered)
        }
    }

    private fun reorderKeys(canonical: String): String {
        val fields = canonical.removeSurrounding("{", "}").split(",")
        val ver = fields.single { it.startsWith("\"ver\"") }
        val rest = fields.filterNot { it.startsWith("\"ver\"") }
        return "{" + (rest + ver).joinToString(",") + "}"
    }

    private fun String.hexBytes(): ByteArray =
        chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
