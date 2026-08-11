package com.microtech.link.ble

import com.microtech.link.LinkConstants
import org.junit.Assert.assertEquals
import org.junit.Test

class AdvertisementMetadataPolicyTest {
    @Test
    fun structuredMetadataAcceptsTheContractValues() {
        assertEquals(
            emptyList<AdvertisementMetadataAdvisory>(),
            assessAdvertisementMetadata(
                advertiseFlags = 0x06,
                deviceName = LinkConstants.SHORT_NAME,
            ),
        )
    }

    @Test
    fun structuredMetadataReportsOnlyObservableDeviations() {
        assertEquals(
            listOf("advertisement_flags", "advertisement_short_name"),
            assessAdvertisementMetadata(advertiseFlags = -1, deviceName = null)
                .map(AdvertisementMetadataAdvisory::code),
        )
    }
}
