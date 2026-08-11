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
    fun parsesFrameworkServiceDataWithoutUuidPrefix() {
        val advertisement = LinkServiceDataParser.parse(
            byteArrayOf(0x01, 0x01, 0xef.toByte(), 0xcd.toByte(), 0xab.toByte()),
            shortName = "MT",
        )

        assertEquals(LinkConstants.SERVICE_UUID, advertisement.serviceUuid)
        assertTrue(advertisement.bindable)
        assertEquals(0xABCDEF, advertisement.discriminator)
        assertEquals("MT", advertisement.shortName)
    }

    @Test
    fun parsesBoundServiceData() {
        val advertisement = LinkServiceDataParser.parse(byteArrayOf(0x01, 0x00, 0x00, 0x00, 0x00))

        assertFalse(advertisement.bindable)
        assertEquals(0, advertisement.discriminator)
    }

    @Test
    fun rejectsWrongLengthVersionFlagsAndDiscriminatorSemantics() {
        val invalid = listOf(
            byteArrayOf(0x01, 0x01, 0xef.toByte(), 0xcd.toByte()),
            byteArrayOf(0x02, 0x01, 0xef.toByte(), 0xcd.toByte(), 0xab.toByte()),
            byteArrayOf(0x01, 0x02, 0xef.toByte(), 0xcd.toByte(), 0xab.toByte()),
            byteArrayOf(0x01, 0x01, 0x00, 0x00, 0x00),
            byteArrayOf(0x01, 0x00, 0xef.toByte(), 0xcd.toByte(), 0xab.toByte()),
        )

        invalid.forEach { serviceData ->
            assertThrows(LinkException.InvalidAdvertisement::class.java) {
                LinkServiceDataParser.parse(serviceData)
            }
        }
    }
}
