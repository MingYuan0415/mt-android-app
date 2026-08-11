package com.microtech.link.wire

import com.microtech.link.LinkConstants
import com.microtech.link.LinkException
import com.microtech.link.contract.v1.Envelope
import com.microtech.link.contract.v1.EnvelopeFlag
import com.microtech.link.contract.v1.GetAuthorizationRequest
import com.microtech.link.contract.v1.PublicLinkState
import com.microtech.link.contract.v1.Request

object LinkWire {
    fun parsePublicLinkState(value: ByteArray): PublicLinkState {
        if (value.size > PUBLIC_LINK_STATE_MAX_BYTES) {
            throw LinkException.InvalidWire("public link state exceeds 20 bytes")
        }
        val state = runCatching { PublicLinkState.parseFrom(value) }.getOrElse {
            throw LinkException.InvalidWire("malformed public link state", it)
        }
        validatePublicLinkState(state)
        return state
    }

    fun validateEnvelope(envelope: Envelope) {
        if (envelope.protocolMajor != LinkConstants.PROTOCOL_MAJOR) {
            throw LinkException.InvalidWire("unsupported protocol major")
        }
        if (envelope.bootId == 0L) {
            throw LinkException.InvalidWire("zero boot id")
        }
        val flags = envelope.flagsValueList
        if (flags.size > 1) {
            throw LinkException.InvalidWire("envelope flag must appear at most once")
        }
        if (flags.any { it != EnvelopeFlag.ENVELOPE_FLAG_RECOVERY_QUERY_VALUE }) {
            throw LinkException.InvalidWire("unknown envelope flag")
        }
    }

    fun validatePublicLinkState(state: PublicLinkState) {
        if (state.protocolMajor !in 0..127 || state.protocolMinor !in 0..127 ||
            state.profileMajor !in 0..127 || state.profileMinor !in 0..127
        ) {
            throw LinkException.InvalidWire("version field exceeds single-byte varint")
        }
        if (state.bootId == 0L) {
            throw LinkException.InvalidWire("zero boot id")
        }
        if (state.stateFlags and PUBLIC_LINK_STATE_FLAG_MASK.inv() != 0) {
            throw LinkException.InvalidWire("unknown public link state flag")
        }
        if (state.serializedSize > 20) {
            throw LinkException.InvalidWire("public link state exceeds 20 bytes")
        }
    }

    fun buildEnvelope(request: Request, bootId: Long): Envelope =
        Envelope.newBuilder()
            .setProtocolMajor(LinkConstants.PROTOCOL_MAJOR)
            .setBootId(bootId)
            .setRequest(request)
            .build()

    fun buildGetAuthorizationRequest(
        credentialId: ByteArray,
        requestId: Long,
        bootId: Long,
    ): Envelope {
        if (credentialId.size != LinkConstants.QR_POP_BYTES ||
            credentialId.none { it != 0.toByte() }
        ) {
            throw LinkException.InvalidWire("credential id must be 16 nonzero bytes")
        }
        if (requestId == 0L) {
            throw LinkException.InvalidWire("zero request id")
        }
        val request = Request.newBuilder()
            .setRequestId(requestId)
            .setGetAuthorization(
                GetAuthorizationRequest.newBuilder()
                    .setCredentialId(com.google.protobuf.ByteString.copyFrom(credentialId)),
            )
            .build()
        return Envelope.newBuilder()
            .setProtocolMajor(LinkConstants.PROTOCOL_MAJOR)
            .setBootId(bootId)
            .addFlags(EnvelopeFlag.ENVELOPE_FLAG_RECOVERY_QUERY)
            .setRequest(request)
            .build()
    }

    private const val PUBLIC_LINK_STATE_FLAG_MASK = 0x03
    private const val PUBLIC_LINK_STATE_MAX_BYTES = 20
}
