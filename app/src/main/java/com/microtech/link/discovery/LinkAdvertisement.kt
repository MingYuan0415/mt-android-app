package com.microtech.link.discovery

import com.microtech.link.qr.LinkQr
import java.util.UUID

data class LinkAdvertisement(
    val serviceUuid: UUID,
    val advertisingVersion: Int,
    val mode: Int,
    val identifier: Int,
    val shortName: String?,
) {
    val bindable: Boolean
        get() = mode == com.microtech.link.LinkConstants.SERVICE_DATA_FLAG_BINDABLE

    val publicDiscovery: Boolean
        get() = mode == com.microtech.link.LinkConstants.SERVICE_DATA_FLAG_PUBLIC_DISCOVERY

    val discriminator: Int
        get() = identifier

    fun matches(qr: LinkQr): Boolean =
        bindable && identifier != 0 && identifier == qr.discriminatorValue
}
