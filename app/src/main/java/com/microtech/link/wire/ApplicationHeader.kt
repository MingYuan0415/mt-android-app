package com.microtech.link.wire

import com.microtech.link.LinkException

/**
 * The fixed 16-byte little-endian application header inside protected data
 * (profile `application_header_layout`). Message kinds are frozen as
 * `0=INVALID`, `1=REQUEST`, `2=RESPONSE`, `3=EVENT_RESERVED`; an App sends
 * request and accepts response only. The recovery bit is valid only for
 * `GetAuthorization` (5) and `GetOperation` (6) requests.
 */
object ApplicationHeader {
    const val BYTES = 16
    const val HEADER_VERSION = 1
    const val KIND_INVALID = 0
    const val KIND_REQUEST = 1
    const val KIND_RESPONSE = 2
    const val KIND_EVENT_RESERVED = 3
    const val META_RESERVED_BIT = 0x02

    const val RECOVERY_METHOD_GET_AUTHORIZATION = 5
    const val RECOVERY_METHOD_GET_OPERATION = 6

    val RECOVERY_METHODS = setOf(
        RECOVERY_METHOD_GET_AUTHORIZATION,
        RECOVERY_METHOD_GET_OPERATION,
    )

    data class Header(
        val kind: Int,
        val domainId: Int,
        val domainMajor: Int,
        val methodId: Int,
        val callId: Long,
        val bootId: Long,
        val recovery: Boolean,
    )

    fun encodeRequest(
        domainId: Int,
        domainMajor: Int,
        methodId: Int,
        callId: Long,
        bootId: Long,
        recovery: Boolean = false,
    ): ByteArray {
        validateFields(domainId, domainMajor, methodId, callId, bootId)
        if (recovery) {
            validateRecovery(domainId, domainMajor, methodId)
        }
        val meta = (HEADER_VERSION shl 4) or (KIND_REQUEST shl 2) or
            (if (recovery) 1 else 0)
        return build(meta, domainId, domainMajor, methodId, callId, bootId)
    }

    /** Encodes a response header echoing the request identity (server side). */
    fun encodeResponse(
        domainId: Int,
        domainMajor: Int,
        methodId: Int,
        callId: Long,
        bootId: Long,
    ): ByteArray {
        validateFields(domainId, domainMajor, methodId, callId, bootId)
        val meta = (HEADER_VERSION shl 4) or (KIND_RESPONSE shl 2)
        return build(meta, domainId, domainMajor, methodId, callId, bootId)
    }

    /** Frozen header field ranges (tooling/contractcheck/wire.py). */
    private fun validateFields(
        domainId: Int,
        domainMajor: Int,
        methodId: Int,
        callId: Long,
        bootId: Long,
    ) {
        if (domainId < 0 || domainId > 254) {
            throw LinkException.Protocol("domain id must be in [0, 254]")
        }
        if (domainMajor < 1 || domainMajor > 255) {
            throw LinkException.Protocol("domain major must be in [1, 255]")
        }
        if (methodId < 1 || methodId > 255) {
            throw LinkException.Protocol("method id must be in [1, 255]")
        }
        if (callId <= 0 || callId > 0xffffffffL) {
            throw LinkException.Protocol("call id must be a nonzero uint32")
        }
        if (bootId == 0L) {
            throw LinkException.Protocol("boot id must be nonzero")
        }
    }

    /** The recovery bit is valid only for Core v2 methods 5 and 6. */
    private fun validateRecovery(domainId: Int, domainMajor: Int, methodId: Int) {
        if (domainId != 0 || domainMajor != 2 || methodId !in RECOVERY_METHODS) {
            throw LinkException.Protocol("recovery bit is not valid for this request")
        }
    }

    fun parse(value: ByteArray, expectedKind: Int): Header {
        if (value.size != BYTES) {
            throw LinkException.Protocol("application header must be 16 bytes")
        }
        val meta = value[0].toInt() and 0xff
        val version = (meta shr 4) and 0x0f
        if (version != HEADER_VERSION) {
            throw LinkException.Protocol("unsupported application header version $version")
        }
        val kind = (meta shr 2) and 0x03
        if (kind == KIND_INVALID || kind == KIND_EVENT_RESERVED) {
            throw LinkException.Protocol("reserved application message kind $kind")
        }
        if (kind != expectedKind) {
            throw LinkException.Protocol("unexpected message direction: kind $kind")
        }
        if (meta and META_RESERVED_BIT != 0) {
            throw LinkException.Protocol("reserved meta bit set")
        }
        val recovery = meta and 0x01 != 0
        val domainId = value[1].toInt() and 0xff
        val domainMajor = value[2].toInt() and 0xff
        val methodId = value[3].toInt() and 0xff
        val callId = readLe32(value, 4)
        val bootId = readLe64(value, 8)
        validateFields(domainId, domainMajor, methodId, callId, bootId)
        if (kind == KIND_RESPONSE && recovery) {
            throw LinkException.Protocol("response carries the recovery bit")
        }
        if (recovery) {
            validateRecovery(domainId, domainMajor, methodId)
        }
        return Header(kind, domainId, domainMajor, methodId, callId, bootId, recovery)
    }

    private fun build(
        meta: Int,
        domainId: Int,
        domainMajor: Int,
        methodId: Int,
        callId: Long,
        bootId: Long,
    ): ByteArray {
        val bytes = ByteArray(BYTES)
        bytes[0] = meta.toByte()
        bytes[1] = domainId.toByte()
        bytes[2] = domainMajor.toByte()
        bytes[3] = methodId.toByte()
        writeLe32(bytes, 4, callId)
        writeLe64(bytes, 8, bootId)
        return bytes
    }

    fun writeLe32(bytes: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 4) {
            bytes[offset + i] = ((value ushr (8 * i)) and 0xff).toByte()
        }
    }

    fun writeLe64(bytes: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) {
            bytes[offset + i] = ((value ushr (8 * i)) and 0xff).toByte()
        }
    }

    fun readLe32(bytes: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 4) {
            value = value or ((bytes[offset + i].toLong() and 0xff) shl (8 * i))
        }
        return value
    }

    fun readLe64(bytes: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = value or ((bytes[offset + i].toLong() and 0xff) shl (8 * i))
        }
        return value
    }
}
