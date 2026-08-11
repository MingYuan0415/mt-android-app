package com.microtech.link.framing

import com.microtech.link.LinkConstants
import com.microtech.link.LinkException
import com.microtech.link.LinkTransportTimeoutKind

sealed interface LinkReassembly {
    data object InProgress : LinkReassembly
    data class Complete(val message: ByteArray) : LinkReassembly
}

class LinkReassembler(
    private val capacity: Int,
    private val idleTimeoutMs: Long = LinkConstants.REASSEMBLY_IDLE_MS,
) {
    private val lock = Any()
    private var buffer = ByteArray(capacity)
    private var frameId = 0
    private var totalLength = 0
    private var received = 0
    private var lastOffset = 0
    private var lastLength = 0
    private var lastFlags = 0
    private var started = false
    private var lastActivityMillis = 0L

    val isStarted: Boolean get() = synchronized(lock) { started }

    fun checkIdle(nowMillis: Long): Boolean = synchronized(lock) {
        checkIdleLocked(nowMillis)
    }

    fun deadlineMillis(): Long? = synchronized(lock) {
        if (started) lastActivityMillis + idleTimeoutMs else null
    }

    private fun checkIdleLocked(nowMillis: Long): Boolean {
        if (!started) return false
        if (nowMillis - lastActivityMillis < idleTimeoutMs) return false
        resetLocked()
        return true
    }

    fun reset() = synchronized(lock) {
        resetLocked()
    }

    private fun resetLocked() {
        started = false
        frameId = 0
        totalLength = 0
        received = 0
        lastOffset = 0
        lastLength = 0
        lastFlags = 0
        /* Wipe the partially reassembled bytes (ciphertext or plaintext) so
         * session material does not linger after disconnect, timeout, or
         * protocol errors. */
        buffer.fill(0)
    }

    fun accept(value: ByteArray, nowMillis: Long): LinkReassembly = synchronized(lock) {
        try {
            acceptLocked(value, nowMillis)
        } catch (error: LinkException) {
            resetLocked()
            throw error
        }
    }

    private fun acceptLocked(value: ByteArray, nowMillis: Long): LinkReassembly {
        if (started && nowMillis - lastActivityMillis >= idleTimeoutMs) {
            resetLocked()
            throw LinkException.TransportTimeout(
                LinkTransportTimeoutKind.REASSEMBLY_IDLE,
                "reassembly idle timeout",
            )
        }
        val frame = LinkFrameCodec.parse(value)
        return try {
            acceptFrameLocked(frame, nowMillis)
        } finally {
            frame.payload.fill(0)
        }
    }

    private fun acceptFrameLocked(frame: LinkFrame, nowMillis: Long): LinkReassembly {
        if (frame.version != LinkConstants.FRAMING_VERSION) {
            throw LinkException.InvalidFrame("unsupported framing version")
        }
        if (frame.flags and LinkConstants.FLAG_MASK.inv() != 0) {
            throw LinkException.InvalidFrame("unknown framing flag bits")
        }
        if (frame.frameId == 0) {
            throw LinkException.InvalidFrame("zero frame id")
        }
        if (frame.totalLength == 0) {
            throw LinkException.InvalidFrame("zero total length")
        }
        if (frame.payload.isEmpty()) {
            throw LinkException.InvalidFrame("empty fragment payload")
        }
        val wasStarted = started
        if (!started) {
            if (!frame.start || frame.offset != 0) {
                throw LinkException.InvalidFrame("first fragment must carry START at offset zero")
            }
            if (frame.totalLength > capacity) {
                throw LinkException.InvalidFrame("message exceeds reassembly capacity")
            }
            frameId = frame.frameId
            totalLength = frame.totalLength
            received = 0
            started = true
        } else {
            if (frame.frameId != frameId) {
                throw LinkException.InvalidFrame("frame id changed mid-message")
            }
            if (frame.totalLength != totalLength) {
                throw LinkException.InvalidFrame("total length changed mid-message")
            }
        }
        if (frame.offset > frame.totalLength ||
            frame.payload.size > frame.totalLength - frame.offset
        ) {
            throw LinkException.InvalidFrame("fragment exceeds total length")
        }
        if (wasStarted) {
            val duplicate = isExactDuplicate(frame)
            if (frame.offset < received && !duplicate) {
                throw LinkException.InvalidFrame("overlapping fragment")
            }
            if (frame.offset > received) {
                throw LinkException.InvalidFrame("fragment gap")
            }
            if (frame.start && !duplicate) {
                throw LinkException.InvalidFrame("unexpected START fragment")
            }
            if (duplicate) {
                if (frame.end) {
                    throw LinkException.InvalidFrame("duplicate final fragment")
                }
                lastActivityMillis = nowMillis
                return LinkReassembly.InProgress
            }
        }
        if (frame.offset == received) {
            frame.payload.copyInto(buffer, received)
            received += frame.payload.size
            lastOffset = frame.offset
            lastLength = frame.payload.size
            lastFlags = frame.flags
        } else {
            throw LinkException.InvalidFrame("overlapping fragment")
        }
        lastActivityMillis = nowMillis
        if (frame.end) {
            if (received != totalLength) {
                throw LinkException.InvalidFrame("message ended before total length")
            }
            val message = buffer.copyOf(received)
            resetLocked()
            return LinkReassembly.Complete(message)
        }
        if (received == totalLength) {
            throw LinkException.InvalidFrame("message complete without END")
        }
        return LinkReassembly.InProgress
    }

    private fun isExactDuplicate(frame: LinkFrame): Boolean {
        if (frame.frameId != frameId || frame.offset != lastOffset ||
            frame.payload.size != lastLength || frame.flags != lastFlags
        ) {
            return false
        }
        for (index in frame.payload.indices) {
            if (buffer[frame.offset + index] != frame.payload[index]) return false
        }
        return true
    }
}
