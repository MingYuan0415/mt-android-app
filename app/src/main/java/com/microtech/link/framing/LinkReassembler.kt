package com.microtech.link.framing

import com.microtech.link.LinkConstants
import com.microtech.link.LinkException
import com.microtech.link.LinkTransportTimeoutKind

sealed interface LinkReassembly {
    data object InProgress : LinkReassembly
    data class Complete(val message: ByteArray) : LinkReassembly
    /** Exact duplicate of the most recently accepted fragment; not appended and no-op. */
    data object Duplicate : LinkReassembly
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

    /* Tombstone of the completed frame's final fragment: a late exact
     * duplicate is answered without delivering the message twice. */
    private var tombstoneFrameId = 0
    private var tombstoneOffset = 0
    private var tombstoneFlags = 0
    private var tombstoneTotalLength = 0
    private var tombstonePayload: ByteArray? = null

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

    /** Clears the partial state but retains the completed-frame tombstone so
     * a late duplicate of the previous response is answered as a no-op
     * instead of being accepted as the next message. */
    fun resetPartial() = synchronized(lock) {
        resetPartialLocked()
    }

    private fun resetLocked() {
        resetPartialLocked()
        clearTombstoneLocked()
    }

    private fun resetPartialLocked() {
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

    private fun clearTombstoneLocked() {
        tombstoneFrameId = 0
        tombstoneOffset = 0
        tombstoneFlags = 0
        tombstoneTotalLength = 0
        tombstonePayload?.fill(0)
        tombstonePayload = null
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
            val tombstoneHit = checkTombstoneLocked(frame)
            if (tombstoneHit) {
                /* The completed frame's final fragment is retained: a late
                 * exact duplicate is a no-op and never delivers twice. */
                return LinkReassembly.Duplicate
            }
            if (!frame.start || frame.offset != 0) {
                throw LinkException.InvalidFrame("first fragment must carry START at offset zero")
            }
            if (frame.totalLength > capacity) {
                throw LinkException.InvalidFrame("message exceeds reassembly capacity")
            }
            clearTombstoneLocked()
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
                /* An exact duplicate of the latest fragment is not appended
                 * and does not refresh the idle deadline. */
                return LinkReassembly.Duplicate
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
            /* Retain the final fragment as the completion tombstone before
             * clearing the partial state. */
            tombstoneFrameId = frame.frameId
            tombstoneOffset = frame.offset
            tombstoneFlags = frame.flags
            tombstoneTotalLength = frame.totalLength
            tombstonePayload = frame.payload.copyOf()
            resetPartialLocked()
            return LinkReassembly.Complete(message)
        }
        if (received == totalLength) {
            throw LinkException.InvalidFrame("message complete without END")
        }
        return LinkReassembly.InProgress
    }

    private fun checkTombstoneLocked(frame: LinkFrame): Boolean {
        val payload = tombstonePayload ?: return false
        if (frame.frameId != tombstoneFrameId ||
            frame.offset != tombstoneOffset ||
            frame.flags != tombstoneFlags ||
            frame.totalLength != tombstoneTotalLength ||
            frame.payload.size != payload.size
        ) {
            return false
        }
        return frame.payload.indices.all { frame.payload[it] == payload[it] }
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
