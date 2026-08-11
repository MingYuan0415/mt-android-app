package com.microtech.link.discovery

import com.microtech.link.LinkConstants
import com.microtech.link.LinkException
import com.microtech.link.LinkFixtures.jsonObject
import com.microtech.link.hexBytes
import com.microtech.link.qr.LinkQrParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkAdParserTest {
    @Test
    fun parsesPairingWindowAdvertisement() {
        val advertisement = LinkAdParser.parse(PAIRING_WINDOW_HEX.hexBytes())
        assertEquals(LinkConstants.SERVICE_UUID, advertisement.serviceUuid)
        assertEquals(LinkConstants.ADVERTISING_VERSION, advertisement.advertisingVersion)
        assertTrue(advertisement.bindable)
        assertEquals(0xABCDEF, advertisement.discriminator)
        assertEquals(LinkConstants.SHORT_NAME, advertisement.shortName)
    }

    @Test
    fun parsesBoundAdvertisementWithoutDiscriminator() {
        val advertisement = LinkAdParser.parse(BOUND_HEX.hexBytes())
        assertFalse(advertisement.bindable)
        assertEquals(0, advertisement.discriminator)
    }

    @Test
    fun rejectsEveryInvalidPayloadFixture() {
        val fixtures = jsonObject("/discovery/advertising-v1.json")
        val cases = fixtures.getJSONArray("invalid_payloads")
        for (index in 0 until cases.length()) {
            val fixture = cases.getJSONObject(index)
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
        val qr = LinkQrParser.parse(VALID_QR)
        try {
            val window = LinkAdParser.parse(PAIRING_WINDOW_HEX.hexBytes())
            val bound = LinkAdParser.parse(BOUND_HEX.hexBytes())
            assertTrue(window.matches(qr))
            assertFalse(bound.matches(qr))
        } finally {
            qr.close()
        }
    }

    companion object {
        const val PAIRING_WINDOW_HEX =
            "0201061621a34e8557113d8aa2594ebbb49231203e0101efcdab03084d54"
        const val BOUND_HEX =
            "0201061621a34e8557113d8aa2594ebbb49231203e010000000003084d54"
        const val VALID_QR =
            "{\"ver\":\"link-v1\",\"name\":\"MT\"," +
                "\"service\":\"3e203192-b4bb-4e59-a28a-3d1157854ea3\"," +
                "\"discriminator\":\"782r\",\"pop\":\"AAECAwQFBgcICQoLDA0ODw\"," +
                "\"expires_in_ms\":600000}"
    }
}
