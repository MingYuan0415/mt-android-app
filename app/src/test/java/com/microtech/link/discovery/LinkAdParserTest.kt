package com.microtech.link.discovery

import com.microtech.link.LinkConstants
import com.microtech.link.LinkException
import com.microtech.link.LinkFixtures.jsonObject
import com.microtech.link.hexBytes
import com.microtech.link.qr.LinkQrParser
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkAdParserTest {
    @Test
    fun parsesEveryDocumentedValidPayload() {
        val fixtures = advertisingFixtures()
        assertJsonKeys(
            fixtures,
            setOf(
                "schema",
                "advertising_version",
                "short_name",
                "service_uuid",
                "flags",
                "discriminator_bytes",
                "max_payload_bytes",
                "valid_payloads",
                "invalid_payloads",
            ),
        )
        assertJsonKeys(fixtures.getJSONObject("flags"), setOf("bindable"))
        assertEquals(1, fixtures.getInt("schema"))
        assertEquals(LinkConstants.ADVERTISING_VERSION, fixtures.getInt("advertising_version"))
        assertEquals(LinkConstants.SHORT_NAME, fixtures.getString("short_name"))
        assertEquals(LinkConstants.SERVICE_UUID, UUID.fromString(fixtures.getString("service_uuid")))
        assertEquals(
            LinkConstants.PUBLIC_LINK_FLAG_BINDABLE,
            fixtures.getJSONObject("flags").getInt("bindable"),
        )
        assertEquals(LinkConstants.DISCRIMINATOR_BYTES, fixtures.getInt("discriminator_bytes"))
        assertEquals(LinkConstants.PRIMARY_PACKET_MAX_BYTES, fixtures.getInt("max_payload_bytes"))
        val cases = fixtures.getJSONArray("valid_payloads")
        assertEquals(EXPECTED_VALID_IDS, cases.ids())
        for (index in 0 until cases.length()) {
            val fixture = cases.getJSONObject(index)
            assertJsonKeys(fixture, setOf("id", "bindable", "discriminator", "hex"))
            val bytes = fixture.getString("hex").hexBytes()
            assertTrue(bytes.size <= fixtures.getInt("max_payload_bytes"))
            val advertisement = LinkAdParser.parse(bytes)

            assertEquals(UUID.fromString(fixtures.getString("service_uuid")), advertisement.serviceUuid)
            assertEquals(fixtures.getInt("advertising_version"), advertisement.advertisingVersion)
            assertEquals(fixture.getBoolean("bindable"), advertisement.bindable)
            assertEquals(fixture.getInt("discriminator"), advertisement.discriminator)
            assertEquals(fixtures.getString("short_name"), advertisement.shortName)
        }
    }

    @Test
    fun rejectsEveryInvalidPayloadFixture() {
        val fixtures = advertisingFixtures()
        val cases = fixtures.getJSONArray("invalid_payloads")
        assertEquals(EXPECTED_INVALID_IDS, cases.ids())
        for (index in 0 until cases.length()) {
            val fixture = cases.getJSONObject(index)
            assertJsonKeys(fixture, setOf("id", "hex"))
            assertThrows(
                "fixture ${fixture.getString("id")}",
                LinkException.InvalidAdvertisement::class.java,
            ) {
                LinkAdParser.parse(fixture.getString("hex").hexBytes())
            }
        }
    }

    @Test
    fun qrMatchesOnlyTheConcurrentWindowAdvertisement() {
        val qr = LinkQrParser.parse(
            jsonObject("/qr/device-link-valid-v1.json").toString(),
        )
        try {
            val cases = advertisingFixtures().getJSONArray("valid_payloads")
            val window = LinkAdParser.parse(cases.named("pairing-window").getString("hex").hexBytes())
            val bound = LinkAdParser.parse(cases.named("bound-no-discriminator").getString("hex").hexBytes())
            assertTrue(window.matches(qr))
            assertFalse(bound.matches(qr))
        } finally {
            qr.close()
        }
    }

    private fun advertisingFixtures(): JSONObject =
        jsonObject("/discovery/advertising-v1.json")

    private fun assertJsonKeys(json: JSONObject, expected: Set<String>) {
        assertEquals(expected, json.keysSet())
    }

    private fun JSONObject.keysSet(): Set<String> = buildSet {
        val names = keys()
        while (names.hasNext()) add(names.next())
    }

    private fun JSONArray.ids(): Set<String> =
        (0 until length()).mapTo(linkedSetOf()) { getJSONObject(it).getString("id") }

    private fun JSONArray.named(id: String): JSONObject =
        (0 until length()).map(::getJSONObject).single { it.getString("id") == id }

    private companion object {
        val EXPECTED_VALID_IDS = setOf("pairing-window", "bound-no-discriminator")
        val EXPECTED_INVALID_IDS = setOf(
            "oversize",
            "truncated-service-data",
            "unknown-ad-version",
            "unknown-flag-bit",
            "wrong-uuid",
            "wrong-ad-type",
            "non-bindable-discriminator",
            "bindable-zero-discriminator",
        )
    }
}
