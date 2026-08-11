package com.microtech.link.discovery

import com.microtech.link.LinkConstants
import com.microtech.link.LinkException

object LinkServiceDataParser {
    fun parse(data: ByteArray, shortName: String? = null): LinkAdvertisement = try {
        parseValidated(data, shortName)
    } catch (error: IllegalArgumentException) {
        throw LinkException.InvalidAdvertisement(
            error.message ?: "Invalid Device Link service data",
            error,
        )
    }

    internal fun parseValidated(data: ByteArray, shortName: String? = null): LinkAdvertisement {
        require(data.size == LinkConstants.SERVICE_DATA_PAYLOAD_BYTES) {
            "service data payload must carry five bytes"
        }
        val advertisingVersion = data[0].toInt() and 0xff
        require(advertisingVersion == LinkConstants.ADVERTISING_VERSION) {
            "unsupported advertising version"
        }
        val flags = data[1].toInt() and 0xff
        require(flags and LinkConstants.PUBLIC_LINK_FLAG_BINDABLE.inv() == 0) {
            "unknown advertising flag bits"
        }
        val bindable = flags and LinkConstants.PUBLIC_LINK_FLAG_BINDABLE != 0
        val discriminator = (data[2].toInt() and 0xff) or
            ((data[3].toInt() and 0xff) shl 8) or
            ((data[4].toInt() and 0xff) shl 16)
        if (bindable) {
            require(discriminator != 0) { "bindable advertisement needs a nonzero discriminator" }
        } else {
            require(discriminator == 0) { "non-bindable advertisement must carry no discriminator" }
        }
        return LinkAdvertisement(
            serviceUuid = LinkConstants.SERVICE_UUID,
            advertisingVersion = advertisingVersion,
            bindable = bindable,
            discriminator = discriminator,
            shortName = shortName,
        )
    }
}
