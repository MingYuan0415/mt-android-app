package com.microtech.link.framing

import com.microtech.link.LinkConstants
import com.microtech.link.LinkException

data class LinkFrame(
    val version: Int,
    val flags: Int,
    val frameId: Int,
    val totalLength: Int,
    val offset: Int,
    val payload: ByteArray,
) {
    val start: Boolean get() = flags and LinkConstants.FLAG_START != 0
    val end: Boolean get() = flags and LinkConstants.FLAG_END != 0
}

object LinkFrameCodec {
    fun parse(value: ByteArray): LinkFrame {
        if (value.size < LinkConstants.FRAMING_HEADER_BYTES) {
            throw LinkException.InvalidFrame("truncated fragment header")
        }
        return LinkFrame(
            version = value[0].toInt() and 0xff,
            flags = value[1].toInt() and 0xff,
            frameId = u16le(value, 2),
            totalLength = u16le(value, 4),
            offset = u16le(value, 6),
            payload = value.copyOfRange(LinkConstants.FRAMING_HEADER_BYTES, value.size),
        )
    }

    fun encode(frame: LinkFrame): ByteArray {
        require(frame.frameId in 1..0xffff) { "frame id must be a nonzero 16-bit value" }
        require(frame.totalLength in 1..0xffff) { "total length must be a nonzero 16-bit value" }
        require(frame.offset in 0..0xffff) { "offset must be a 16-bit value" }
        require(frame.offset + frame.payload.size <= 0xffff) { "frame exceeds total length" }
        val value = ByteArray(LinkConstants.FRAMING_HEADER_BYTES + frame.payload.size)
        value[0] = frame.version.toByte()
        value[1] = frame.flags.toByte()
        value[2] = (frame.frameId and 0xff).toByte()
        value[3] = ((frame.frameId shr 8) and 0xff).toByte()
        value[4] = (frame.totalLength and 0xff).toByte()
        value[5] = ((frame.totalLength shr 8) and 0xff).toByte()
        value[6] = (frame.offset and 0xff).toByte()
        value[7] = ((frame.offset shr 8) and 0xff).toByte()
        frame.payload.copyInto(value, LinkConstants.FRAMING_HEADER_BYTES)
        return value
    }

    private fun u16le(value: ByteArray, offset: Int): Int =
        (value[offset].toInt() and 0xff) or ((value[offset + 1].toInt() and 0xff) shl 8)
}
