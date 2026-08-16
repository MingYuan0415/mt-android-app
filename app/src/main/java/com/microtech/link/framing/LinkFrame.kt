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
        val version = value[0].toInt() and 0xff
        val flags = value[1].toInt() and 0xff
        val frameId = u16le(value, 2)
        val totalLength = u16le(value, 4)
        val offset = u16le(value, 6)
        val payload = value.copyOfRange(LinkConstants.FRAMING_HEADER_BYTES, value.size)
        /* Common header invariants are enforced by the codec itself; the
         * reassembler applies the stateful sequence rules. */
        if (version != LinkConstants.FRAMING_VERSION) {
            throw LinkException.InvalidFrame("unsupported framing version")
        }
        if (flags and LinkConstants.FLAG_MASK.inv() != 0) {
            throw LinkException.InvalidFrame("unknown framing flag bits")
        }
        if (frameId == 0) {
            throw LinkException.InvalidFrame("zero frame id")
        }
        if (totalLength == 0) {
            throw LinkException.InvalidFrame("zero total length")
        }
        if (offset >= totalLength) {
            throw LinkException.InvalidFrame("offset must be below total length")
        }
        if (payload.isEmpty()) {
            throw LinkException.InvalidFrame("empty fragment payload")
        }
        return LinkFrame(version, flags, frameId, totalLength, offset, payload)
    }

    fun encode(frame: LinkFrame): ByteArray {
        if (frame.version != LinkConstants.FRAMING_VERSION) {
            throw LinkException.InvalidFrame("unsupported framing version")
        }
        if (frame.flags and LinkConstants.FLAG_MASK.inv() != 0) {
            throw LinkException.InvalidFrame("unknown framing flag bits")
        }
        require(frame.frameId in 1..0xffff) { "frame id must be a nonzero 16-bit value" }
        require(frame.totalLength in 1..0xffff) { "total length must be a nonzero 16-bit value" }
        require(frame.offset in 0..0xffff) { "offset must be a 16-bit value" }
        require(frame.offset < frame.totalLength) { "offset must be below total length" }
        require(frame.payload.isNotEmpty()) { "fragment payload must not be empty" }
        require(frame.offset + frame.payload.size <= frame.totalLength) {
            "fragment exceeds total length"
        }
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
