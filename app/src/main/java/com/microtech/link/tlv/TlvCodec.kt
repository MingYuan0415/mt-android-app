package com.microtech.link.tlv

import com.microtech.link.LinkException

/**
 * Typed-TLV primitives aligned with the frozen reference codec
 * (`tooling/contractcheck/codec.py`) in the pinned contract revision:
 * one-byte field key `(field_id << 2) | wire_type`, minimal unsigned LEB128
 * varints, zigzag signed varints, two-byte little-endian length prefixes,
 * and eight-byte little-endian fixed64 values. Fields ascend by field id and
 * nesting depth is at most two.
 */
object TlvWire {
    const val UNSIGNED = 0
    const val SIGNED = 1
    const val LENGTH_DELIMITED = 2
    const val FIXED64 = 3
}

sealed class TlvValue {
    class UInt(val value: Long) : TlvValue()
    class SInt(val value: Long) : TlvValue()
    class LengthDelimited(val bytes: ByteArray) : TlvValue()
    class Fixed64(val value: Long) : TlvValue()

    fun bytes(): ByteArray = when (this) {
        is LengthDelimited -> bytes
        else -> throw LinkException.Protocol("field is not length-delimited")
    }
}

data class TlvField(val id: Int, val value: TlvValue)

internal object TlvCodec {
    private const val MAX_VARINT_BYTES = 10

    /**
     * Maximum nested message depth (profile `wire.maximum_nesting_depth`).
     * A root message is depth 0; a message field inside it is depth 1, and
     * so on. The reference codec (`tooling/contractcheck/codec.py`) rejects
     * a message field whose parent is already at depth 2, i.e. any decode at
     * depth 3 or deeper. The deepest message in the frozen schemas is the
     * manifest shape `Manifest(0) -> DomainDescriptor(1) ->
     * MethodDescriptor(2)`, which must keep decoding.
     */
    const val MAX_NESTING_DEPTH = 2

    fun fieldKey(fieldId: Int, wireType: Int): Int {
        require(fieldId in 1..63) { "field id must be 1..63" }
        require(wireType in 0..3) { "wire type must be 0..3" }
        return (fieldId shl 2) or wireType
    }

    fun encodeVarint(value: Long): ByteArray {
        var remaining = value
        val bytes = ArrayList<Byte>(MAX_VARINT_BYTES)
        while (true) {
            val low = remaining and 0x7f
            remaining = remaining ushr 7
            if (remaining == 0L) {
                bytes.add(low.toByte())
                break
            }
            bytes.add((low or 0x80).toByte())
        }
        return bytes.toByteArray()
    }

    /** Decodes a minimal unsigned varint; returns value and next offset. */
    fun decodeVarint(data: ByteArray, offset: Int): Pair<Long, Int> {
        var value = 0L
        var shift = 0
        var index = offset
        while (true) {
            if (index - offset >= MAX_VARINT_BYTES) {
                throw LinkException.Protocol("varint exceeds 10 bytes")
            }
            if (index >= data.size) {
                throw LinkException.Protocol("truncated varint")
            }
            val byte = data[index].toInt() and 0xff
            val payload = byte and 0x7f
            if (shift == 63 && payload > 1) {
                throw LinkException.Protocol("varint exceeds uint64")
            }
            value = value or (payload.toLong() shl shift)
            index++
            if (byte and 0x80 == 0) {
                break
            }
            shift += 7
        }
        val minimal = encodeVarint(value)
        val width = index - offset
        if (width != minimal.size ||
            !minimal.indices.all { data[offset + it] == minimal[it] }
        ) {
            throw LinkException.Protocol("non-minimal varint")
        }
        return value to index
    }

    fun encodeZigzag(value: Long): Long = (value shl 1) xor (value shr 63)

    fun decodeZigzag(value: Long): Long = (value ushr 1) xor -(value and 1)

    fun encodeLengthPrefix(size: Int): ByteArray {
        if (size > 0xffff) {
            throw LinkException.Protocol("length-delimited value exceeds 65535 bytes")
        }
        return byteArrayOf((size and 0xff).toByte(), ((size ushr 8) and 0xff).toByte())
    }

    /** Parses a TLV body into validated fields, skipping unknown fields.
     * [depth] counts nested message levels: the root message is 0 and every
     * message field is decoded at `parent + 1`. */
    fun parseFields(data: ByteArray, maxBytes: Int, depth: Int): List<TlvField> {
        if (data.size > maxBytes) {
            throw LinkException.Protocol("message exceeds max_encoded_bytes")
        }
        if (depth > MAX_NESTING_DEPTH) {
            throw LinkException.Protocol("message nesting exceeds maximum depth")
        }
        val fields = ArrayList<TlvField>()
        try {
            parseFieldsInto(data, maxBytes, depth, fields)
            return fields
        } catch (error: Throwable) {
            /* A structural failure must not leave sensitive length-delimited
             * payload copies alive (docs/core/v2/security.md). */
            for (field in fields) {
                (field.value as? TlvValue.LengthDelimited)?.bytes?.fill(0)
            }
            throw error
        }
    }

    private fun parseFieldsInto(
        data: ByteArray,
        maxBytes: Int,
        depth: Int,
        fields: ArrayList<TlvField>,
    ) {
        var offset = 0
        var lastId = 0
        while (offset < data.size) {
            val key = data[offset].toInt() and 0xff
            offset++
            val id = key shr 2
            val wire = key and 0x03
            if (id == 0) {
                throw LinkException.Protocol("field id zero is invalid")
            }
            if (id < lastId) {
                throw LinkException.Protocol("fields are not ascending")
            }
            lastId = id
            when (wire) {
                TlvWire.UNSIGNED, TlvWire.SIGNED -> {
                    val (raw, next) = decodeVarint(data, offset)
                    offset = next
                    if (wire == TlvWire.UNSIGNED) {
                        fields.add(TlvField(id, TlvValue.UInt(raw)))
                    } else {
                        fields.add(TlvField(id, TlvValue.SInt(decodeZigzag(raw))))
                    }
                }

                TlvWire.LENGTH_DELIMITED -> {
                    if (offset + 2 > data.size) {
                        throw LinkException.Protocol("truncated length prefix")
                    }
                    val length = (data[offset].toInt() and 0xff) or
                        ((data[offset + 1].toInt() and 0xff) shl 8)
                    offset += 2
                    if (offset + length > data.size) {
                        throw LinkException.Protocol("truncated length-delimited value")
                    }
                    val payload = data.copyOfRange(offset, offset + length)
                    offset += length
                    fields.add(TlvField(id, TlvValue.LengthDelimited(payload)))
                }

                TlvWire.FIXED64 -> {
                    if (offset + 8 > data.size) {
                        throw LinkException.Protocol("truncated fixed64 value")
                    }
                    val value = readFixed64(data, offset)
                    offset += 8
                    fields.add(TlvField(id, TlvValue.Fixed64(value)))
                }

                else -> throw LinkException.Protocol("unknown wire type")
            }
        }
    }

    fun readFixed64(data: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = value or ((data[offset + i].toLong() and 0xff) shl (8 * i))
        }
        return value
    }

    fun writeFixed64(value: Long): ByteArray {
        val bytes = ByteArray(8)
        var remaining = value
        for (i in 0 until 8) {
            bytes[i] = (remaining and 0xff).toByte()
            remaining = remaining ushr 8
        }
        return bytes
    }

    fun requireNonzero(value: Long, what: String) {
        if (value == 0L) {
            throw LinkException.Protocol("$what must be nonzero")
        }
    }

    fun requireNonzero(bytes: ByteArray, what: String) {
        if (bytes.none { it != 0.toByte() }) {
            throw LinkException.Protocol("$what must be nonzero")
        }
    }

    fun requireRange(value: Long, min: Long, max: Long, what: String) {
        if (value < min || value > max) {
            throw LinkException.Protocol("$what out of range [$min, $max]: $value")
        }
    }

    fun requireLength(bytes: ByteArray, min: Int, max: Int, what: String) {
        if (bytes.size < min || bytes.size > max) {
            throw LinkException.Protocol("$what length must be in [$min, $max]")
        }
    }
}

/**
 * Builds a TLV body, enforcing ascending field ids (equal ids repeat) and
 * the message's `max_encoded_bytes`.
 */
class TlvBuilder(private val maxBytes: Int) {
    private val fields = ArrayList<TlvField>()
    private var lastId = 0

    fun uint(id: Int, value: Long): TlvBuilder = apply { add(id, TlvWire.UNSIGNED, TlvValue.UInt(value)) }
    fun bool(id: Int, value: Boolean): TlvBuilder = uint(id, if (value) 1L else 0L)
    fun enum(id: Int, value: Int): TlvBuilder = uint(id, value.toLong())
    fun sint(id: Int, value: Long): TlvBuilder = apply { add(id, TlvWire.SIGNED, TlvValue.SInt(value)) }
    fun bytes(id: Int, value: ByteArray): TlvBuilder =
        apply { add(id, TlvWire.LENGTH_DELIMITED, TlvValue.LengthDelimited(value)) }
    fun string(id: Int, value: String): TlvBuilder =
        apply { add(id, TlvWire.LENGTH_DELIMITED, TlvValue.LengthDelimited(value.toByteArray(Charsets.UTF_8))) }
    fun message(id: Int, encoded: ByteArray): TlvBuilder =
        apply { add(id, TlvWire.LENGTH_DELIMITED, TlvValue.LengthDelimited(encoded)) }
    fun fixed64(id: Int, value: Long): TlvBuilder = apply { add(id, TlvWire.FIXED64, TlvValue.Fixed64(value)) }

    private fun add(id: Int, wire: Int, value: TlvValue) {
        if (id < lastId) {
            throw LinkException.Protocol("fields must be encoded in ascending order")
        }
        lastId = id
        fields.add(TlvField(id, value))
    }

    fun build(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        for (field in fields) {
            val key = TlvCodec.fieldKey(field.id, when (field.value) {
                is TlvValue.UInt -> TlvWire.UNSIGNED
                is TlvValue.SInt -> TlvWire.SIGNED
                is TlvValue.LengthDelimited -> TlvWire.LENGTH_DELIMITED
                is TlvValue.Fixed64 -> TlvWire.FIXED64
            })
            out.write(key)
            when (val value = field.value) {
                is TlvValue.UInt -> out.write(TlvCodec.encodeVarint(value.value))
                is TlvValue.SInt -> out.write(TlvCodec.encodeVarint(TlvCodec.encodeZigzag(value.value)))
                is TlvValue.LengthDelimited -> {
                    out.write(TlvCodec.encodeLengthPrefix(value.bytes.size))
                    out.write(value.bytes)
                }

                is TlvValue.Fixed64 -> out.write(TlvCodec.writeFixed64(value.value))
            }
        }
        val result = out.toByteArray()
        if (result.size > maxBytes) {
            throw LinkException.Protocol("encoded message exceeds $maxBytes bytes")
        }
        return result
    }
}

/** Decodes a root message body field list with structural validation. */
fun decodeTlv(data: ByteArray, maxBytes: Int): List<TlvField> =
    TlvCodec.parseFields(data, maxBytes, depth = 0)

/** Parses a nested message payload at an explicit [depth] (root is 0); the
 * caller must pass `parentDepth + 1` so nesting is counted cumulatively. */
fun decodeTlvAt(data: ByteArray, maxBytes: Int, depth: Int): List<TlvField> =
    TlvCodec.parseFields(data, maxBytes, depth)
