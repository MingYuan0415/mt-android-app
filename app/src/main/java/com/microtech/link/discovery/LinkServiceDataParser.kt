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
        require(data.size == LinkConstants.SERVICE_DATA_BYTES) {
            "service data must carry five bytes"
        }
        val advertisingVersion = data[0].toInt() and 0xff
        require(advertisingVersion == LinkConstants.ADVERTISING_VERSION) {
            "unsupported advertising version"
        }
        val mode = data[1].toInt() and 0xff
        require(
            mode == LinkConstants.SERVICE_DATA_FLAG_PUBLIC_DISCOVERY ||
                mode == LinkConstants.SERVICE_DATA_FLAG_BINDABLE,
        ) {
            "unknown service data mode"
        }
        val identifier = (data[2].toInt() and 0xff) or
            ((data[3].toInt() and 0xff) shl 8) or
            ((data[4].toInt() and 0xff) shl 16)
        require(identifier != 0) { "advertisement identifier must be nonzero" }
        return LinkAdvertisement(
            serviceUuid = LinkConstants.SERVICE_UUID,
            advertisingVersion = advertisingVersion,
            mode = mode,
            identifier = identifier,
            shortName = shortName,
        )
    }
}
