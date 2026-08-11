package com.microtech.link.qr

import com.microtech.link.LinkConstants
import com.microtech.link.LinkException
import com.microtech.link.LinkFixtures.jsonArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkQrParserTest {
    @Test
    fun parsesValidQr() {
        val qr = LinkQrParser.parse(VALID_QR)
        try {
            assertEquals(LinkConstants.SHORT_NAME, qr.name)
            assertEquals(LinkConstants.SERVICE_UUID, qr.serviceUuid)
            assertEquals(0xABCDEF, qr.discriminatorValue)
            assertTrue(qr.discriminatorCopy().contentEquals(byteArrayOf(0xEF.toByte(), 0xCD.toByte(), 0xAB.toByte())))
            val pop = qr.popCopy()
            try {
                assertEquals(LinkConstants.QR_POP_BYTES, pop.size)
                assertTrue(pop.any { it != 0.toByte() })
            } finally {
                pop.fill(0)
            }
            assertEquals(600_000L, qr.expiresInMs)
        } finally {
            qr.close()
        }
    }

    @Test
    fun ignoresUnknownFields() {
        val withUnknown = JSONObject(VALID_QR)
            .put("future", JSONObject().put("ignored", true))
        val qr = LinkQrParser.parse(withUnknown.toString())
        try {
            assertEquals(0xABCDEF, qr.discriminatorValue)
        } finally {
            qr.close()
        }
    }

    @Test
    fun rejectsLenientJsonAndDuplicateFields() {
        listOf(
            "{'ver':'link-v1'}",
            "{ver:\"link-v1\"}",
            VALID_QR.dropLast(1) + ",}",
            VALID_QR.dropLast(1) + ",\"ver\":\"link-v1\"}",
        ).forEach { candidate ->
            assertThrows(LinkException.InvalidQr::class.java) {
                LinkQrParser.parse(candidate)
            }
        }
    }

    @Test
    fun closeZeroizesEphemeralSecrets() {
        val qr = LinkQrParser.parse(VALID_QR)
        qr.close()
        assertTrue(qr.popCopy().all { it == 0.toByte() })
        assertTrue(qr.discriminatorCopy().all { it == 0.toByte() })
    }

    @Test
    fun rejectsEveryInvalidFixtureMutation() {
        val cases = jsonArray("/qr/device-link-invalid-v1.json")
        for (index in 0 until cases.length()) {
            val fixture = cases.getJSONObject(index)
            val candidate = JSONObject(VALID_QR).apply {
                fixture.optJSONArray("remove")?.let { removals ->
                    for (removalIndex in 0 until removals.length()) {
                        remove(removals.getString(removalIndex))
                    }
                }
                fixture.optJSONObject("replace")?.let { replacements ->
                    for (key in replacements.keys()) put(key, replacements.get(key))
                }
            }
            assertThrows("fixture ${fixture.getString("id")}", LinkException.InvalidQr::class.java) {
                LinkQrParser.parse(candidate.toString())
            }
        }
    }

    companion object {
        const val VALID_QR =
            "{\"ver\":\"link-v1\",\"name\":\"MT\"," +
                "\"service\":\"3e203192-b4bb-4e59-a28a-3d1157854ea3\"," +
                "\"discriminator\":\"782r\",\"pop\":\"AAECAwQFBgcICQoLDA0ODw\"," +
                "\"expires_in_ms\":600000}"
    }
}
