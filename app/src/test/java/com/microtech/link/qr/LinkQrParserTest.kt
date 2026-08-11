package com.microtech.link.qr

import com.microtech.link.LinkConstants
import com.microtech.link.LinkException
import com.microtech.link.LinkFixtures.jsonArray
import com.microtech.link.LinkFixtures.jsonObject
import java.util.Base64
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkQrParserTest {
    @Test
    fun parsesValidQr() {
        val documented = validQrFixture()
        val qr = LinkQrParser.parse(documented.toString())
        try {
            assertEquals(documented.getString("ver"), LinkConstants.QR_VERSION)
            assertEquals(documented.getString("name"), qr.name)
            assertEquals(UUID.fromString(documented.getString("service")), qr.serviceUuid)
            val discriminator = Base64.getUrlDecoder().decode(documented.getString("discriminator"))
            assertEquals(littleEndianU24(discriminator), qr.discriminatorValue)
            assertTrue(qr.discriminatorCopy().contentEquals(discriminator))
            val pop = qr.popCopy()
            try {
                assertTrue(
                    pop.contentEquals(Base64.getUrlDecoder().decode(documented.getString("pop"))),
                )
            } finally {
                pop.fill(0)
            }
            assertEquals(documented.getLong("expires_in_ms"), qr.expiresInMs)
        } finally {
            qr.close()
        }
    }

    @Test
    fun ignoresUnknownFields() {
        val documented = validQrFixture()
        val expectedDiscriminator = littleEndianU24(
            Base64.getUrlDecoder().decode(documented.getString("discriminator")),
        )
        val withUnknown = documented
            .put("future", JSONObject().put("ignored", true))
        val qr = LinkQrParser.parse(withUnknown.toString())
        try {
            assertEquals(expectedDiscriminator, qr.discriminatorValue)
        } finally {
            qr.close()
        }
    }

    @Test
    fun rejectsLenientJsonAndDuplicateFields() {
        val validQr = validQrFixture().toString()
        listOf(
            "{'ver':'link-v1'}",
            "{ver:\"link-v1\"}",
            validQr.dropLast(1) + ",}",
            validQr.dropLast(1) + ",\"ver\":\"link-v1\"}",
        ).forEach { candidate ->
            assertThrows(LinkException.InvalidQr::class.java) {
                LinkQrParser.parse(candidate)
            }
        }
    }

    @Test
    fun closeZeroizesEphemeralSecrets() {
        val qr = LinkQrParser.parse(validQrFixture().toString())
        qr.close()
        assertTrue(qr.popCopy().all { it == 0.toByte() })
        assertTrue(qr.discriminatorCopy().all { it == 0.toByte() })
    }

    @Test
    fun rejectsEveryInvalidFixtureMutation() {
        val cases = jsonArray("/qr/device-link-invalid-v1.json")
        assertEquals(EXPECTED_INVALID_IDS, cases.ids())
        for (index in 0 until cases.length()) {
            val fixture = cases.getJSONObject(index)
            val mutationField = when {
                fixture.has("remove") && !fixture.has("replace") -> "remove"
                fixture.has("replace") && !fixture.has("remove") -> "replace"
                else -> throw AssertionError("fixture ${fixture.getString("id")} must have one mutation")
            }
            assertJsonKeys(fixture, setOf("id", mutationField))
            val candidate = validQrFixture().apply {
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

    private fun validQrFixture(): JSONObject =
        jsonObject("/qr/device-link-valid-v1.json").also { fixture ->
            assertJsonKeys(
                fixture,
                setOf("ver", "name", "service", "discriminator", "pop", "expires_in_ms"),
            )
        }

    private fun assertJsonKeys(json: JSONObject, expected: Set<String>) {
        assertEquals(expected, json.keysSet())
    }

    private fun JSONObject.keysSet(): Set<String> = buildSet {
        val names = keys()
        while (names.hasNext()) add(names.next())
    }

    private fun JSONArray.ids(): Set<String> =
        (0 until length()).mapTo(linkedSetOf()) { getJSONObject(it).getString("id") }

    private fun littleEndianU24(value: ByteArray): Int {
        assertEquals(LinkConstants.QR_DISCRIMINATOR_BYTES, value.size)
        return (value[0].toInt() and 0xff) or
            ((value[1].toInt() and 0xff) shl 8) or
            ((value[2].toInt() and 0xff) shl 16)
    }

    private companion object {
        val EXPECTED_INVALID_IDS = setOf(
            "missing-discriminator",
            "padded-discriminator",
            "short-discriminator",
            "bad-discriminator-character",
            "zero-discriminator",
            "missing-pop",
            "padded-pop",
            "short-pop",
            "invalid-pop-character",
            "zero-pop",
            "non-canonical-pop",
            "wrong-ver",
            "wrong-service",
            "wrong-name",
            "missing-expires",
            "zero-expires",
            "negative-expires",
            "oversized-expires",
            "string-expires",
        )
    }
}
