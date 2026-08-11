package com.microtech.link.discovery

import com.microtech.link.qr.LinkQr
import java.util.UUID

data class LinkAdvertisement(
    val serviceUuid: UUID,
    val advertisingVersion: Int,
    val bindable: Boolean,
    val discriminator: Int,
    val shortName: String?,
) {
    fun matches(qr: LinkQr): Boolean =
        bindable && discriminator != 0 && discriminator == qr.discriminatorValue
}
