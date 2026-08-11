package com.microtech.link.discovery

import com.microtech.link.LinkConstants
import com.microtech.link.LinkException
import java.nio.ByteBuffer
import java.util.UUID

object LinkAdParser {
    private val SERVICE_UUID_LE_BYTES: ByteArray = uuidToLeBytes(LinkConstants.SERVICE_UUID)
    private val SHORT_NAME_BYTES = LinkConstants.SHORT_NAME.toByteArray(Charsets.US_ASCII)

    fun parse(packet: ByteArray): LinkAdvertisement = try {
        parseValidated(packet)
    } catch (error: IllegalArgumentException) {
        throw LinkException.InvalidAdvertisement(
            error.message ?: "Invalid advertisement",
            error,
        )
    }

    private fun parseValidated(packet: ByteArray): LinkAdvertisement {
        require(packet.size in 3..LinkConstants.PRIMARY_PACKET_MAX_BYTES) {
            "advertisement packet size is out of range"
        }
        val structures = walkAdStructures(packet)
        require(structures.size == 3) { "advertisement must carry exactly three AD structures" }
        val flagsAd = structures[0]
        val serviceDataAd = structures[1]
        val shortNameAd = structures[2]
        require(flagsAd.type == LinkConstants.FLAGS_AD_TYPE &&
            flagsAd.data.contentEquals(byteArrayOf(0x06))
        ) { "invalid flags AD structure" }
        require(shortNameAd.type == LinkConstants.SHORT_NAME_AD_TYPE &&
            shortNameAd.data.contentEquals(SHORT_NAME_BYTES)
        ) { "invalid short name AD structure" }
        require(serviceDataAd.type == LinkConstants.SERVICE_DATA_AD_TYPE) {
            "missing Device Link service data"
        }
        return parseServiceData(serviceDataAd.data)
    }

    private fun parseServiceData(data: ByteArray): LinkAdvertisement {
        require(data.size == 21) { "service data must carry 21 bytes" }
        val uuidBytes = data.copyOfRange(0, 16)
        require(uuidBytes.contentEquals(SERVICE_UUID_LE_BYTES)) {
            "service data UUID does not match Device Link"
        }
        return LinkServiceDataParser.parseValidated(
            data = data.copyOfRange(16, data.size),
            shortName = LinkConstants.SHORT_NAME,
        )
    }

    private data class AdStructure(val type: Int, val data: ByteArray)

    private fun walkAdStructures(packet: ByteArray): List<AdStructure> {
        val structures = mutableListOf<AdStructure>()
        var index = 0
        while (index < packet.size) {
            val length = packet[index].toInt() and 0xff
            require(length >= 2) { "invalid AD structure length" }
            val start = index + 1
            val end = start + length
            require(end <= packet.size) { "truncated AD structure" }
            structures += AdStructure(
                type = packet[start].toInt() and 0xff,
                data = packet.copyOfRange(start + 1, end),
            )
            index = end
        }
        return structures
    }

    private fun uuidToLeBytes(uuid: UUID): ByteArray {
        val buffer = ByteBuffer.allocate(16)
        buffer.putLong(uuid.mostSignificantBits)
        buffer.putLong(uuid.leastSignificantBits)
        return buffer.array().reversedArray()
    }
}
