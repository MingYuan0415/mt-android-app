package com.microtech.link.discovery

import com.microtech.link.LinkConstants
import com.microtech.link.LinkException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkServiceDataParserTest {
    @Test
    fun parsesPublicDiscoveryServiceData() {
        val advertisement = LinkServiceDataParser.parse(
            byteArrayOf(0x02, 0x00, 0x12, 0x34, 0x56),
            shortName = "MT",
        )

        assertEquals(LinkConstants.SERVICE_UUID, advertisement.serviceUuid)
        assertTrue(advertisement.publicDiscovery)
        assertFalse(advertisement.bindable)
        assertEquals(0x563412, advertisement.identifier)
        assertEquals("MT", advertisement.shortName)
    }

    @Test
    fun parsesBindableServiceData() {
        val advertisement = LinkServiceDataParser.parse(
            byteArrayOf(0x02, 0x01, 0xa1.toByte(), 0xb2.toByte(), 0xc3.toByte()),
        )

        assertTrue(advertisement.bindable)
        assertFalse(advertisement.publicDiscovery)
        assertEquals(0xc3b2a1, advertisement.discriminator)
    }

    @Test
    fun rejectsWrongLengthVersionFlagsAndIdentifierSemantics() {
        val invalid = listOf(
            byteArrayOf(0x02, 0x00, 0x12, 0x34),
            byteArrayOf(0x01, 0x00, 0x12, 0x34, 0x56),
            byteArrayOf(0x02, 0x02, 0x12, 0x34, 0x56),
            byteArrayOf(0x02, 0x00, 0x00, 0x00, 0x00),
            byteArrayOf(0x02, 0x01, 0x00, 0x00, 0x00),
        )

        invalid.forEach { serviceData ->
            assertThrows(LinkException.InvalidAdvertisement::class.java) {
                LinkServiceDataParser.parse(serviceData)
            }
        }
    }
}
