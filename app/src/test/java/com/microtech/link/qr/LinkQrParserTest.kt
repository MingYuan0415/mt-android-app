package com.microtech.link.qr

import com.microtech.link.LinkConstants
import com.microtech.link.LinkException
import com.microtech.link.LinkFixtures
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkQrParserTest {
    @Test
    fun parsesTheCanonicalPayload() {
        val fixture = LinkFixtures.jsonObject("/core/v2/qr.json")
        val qr = LinkQrParser.parse(fixture.getString("canonical"))
        try {
            assertEquals("link-v2", LinkConstants.QR_VERSION)
            assertEquals("MT", qr.name)
            assertEquals(UUID.fromString("2c77e48c-c510-4230-8d05-63d036dc038b"), qr.serviceUuid)
            assertEquals(0xccbbaa, qr.discriminatorValue)
            assertTrue(qr.discriminatorCopy().contentEquals("aabbcc".hexBytes()))
            val pop = qr.popCopy()
            try {
                assertTrue(pop.contentEquals("000102030405060708090a0b0c0d0e0f".hexBytes()))
            } finally {
                pop.fill(0)
            }
            assertEquals(120_000L, qr.expiresInMs)
        } finally {
            qr.close()
        }
    }

    @Test
    fun closeZeroizesEphemeralSecrets() {
        val fixture = LinkFixtures.jsonObject("/core/v2/qr.json")
        val qr = LinkQrParser.parse(fixture.getString("canonical"))
        qr.close()
        assertTrue(qr.popCopy().all { it == 0.toByte() })
        assertTrue(qr.discriminatorCopy().all { it == 0.toByte() })
    }

    @Test
    fun rejectsEveryDocumentedInvalidVector() {
        val fixture = LinkFixtures.jsonObject("/core/v2/qr.json")
        val cases = fixture.getJSONArray("invalid")
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            assertThrows("fixture ${case.getString("id")}", LinkException.InvalidQr::class.java) {
                LinkQrParser.parse(case.getString("text"))
            }
        }
    }

    @Test
    fun rejectsUnknownFieldsAndOutOfOrderKeys() {
        val fixture = LinkFixtures.jsonObject("/core/v2/qr.json")
        val canonical = fixture.getString("canonical")
        val withUnknown = canonical.dropLast(1) + ",\"extra\":1}"
        assertThrows(LinkException.InvalidQr::class.java) {
            LinkQrParser.parse(withUnknown)
        }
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
