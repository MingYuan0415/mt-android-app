package com.microtech.link.framing

import com.microtech.link.LinkConstants

object LinkFragmenter {
    fun fragment(message: ByteArray, frameId: Int, attMtu: Int): List<ByteArray> {
        require(frameId in 1..0xffff) { "frame id must be a nonzero 16-bit value" }
        require(message.isNotEmpty()) { "message must not be empty" }
        val payloadLimit = LinkConstants.framingPayloadBytes(attMtu)
        require(payloadLimit > 0) { "ATT MTU is too small for framing" }
        require(message.size <= 0xffff) { "message exceeds the framing total length field" }
        val values = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < message.size) {
            val chunk = minOf(payloadLimit, message.size - offset)
            val flags = (if (offset == 0) LinkConstants.FLAG_START else 0) or
                (if (offset + chunk == message.size) LinkConstants.FLAG_END else 0)
            val payload = message.copyOfRange(offset, offset + chunk)
            try {
                values += LinkFrameCodec.encode(
                    LinkFrame(
                        version = LinkConstants.FRAMING_VERSION,
                        flags = flags,
                        frameId = frameId,
                        totalLength = message.size,
                        offset = offset,
                        payload = payload,
                    ),
                )
            } finally {
                payload.fill(0)
            }
            offset += chunk
        }
        return values
    }
}
