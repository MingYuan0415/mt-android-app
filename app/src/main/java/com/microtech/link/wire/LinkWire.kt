package com.microtech.link.wire

import com.microtech.link.LinkException
import com.microtech.link.tlv.LinkError

/**
 * Device Link v2 application protocol layer: fixed 16-byte application
 * header, LE16 response status, and Typed-TLV bodies. The protected payload
 * is `header[16] || body` for requests and `header[16] || status[2] || body`
 * for responses; the Security 2 transport byte is handled by `LinkSession`.
 */
object LinkWire {

    data class Response(
        val header: ApplicationHeader.Header,
        val status: LinkError,
        val body: ByteArray,
    )

    fun buildRequest(
        domainId: Int,
        domainMajor: Int,
        methodId: Int,
        callId: Long,
        bootId: Long,
        body: ByteArray,
        recovery: Boolean = false,
    ): ByteArray {
        val header = ApplicationHeader.encodeRequest(
            domainId = domainId,
            domainMajor = domainMajor,
            methodId = methodId,
            callId = callId,
            bootId = bootId,
            recovery = recovery,
        )
        return header + body
    }

    /**
     * Parses a protected response and validates the full echo identity
     * (domain, major, method, call id, boot id) and the status byte rules.
     * A body is present only for a status listed in [bodyStatuses]; every
     * other status must carry an empty body.
     */
    fun parseResponse(
        payload: ByteArray,
        expectedDomainId: Int,
        expectedMajor: Int,
        expectedMethodId: Int,
        expectedCallId: Long,
        expectedBootId: Long,
        bodyStatuses: Set<LinkError>,
    ): Response {
        if (payload.size < ApplicationHeader.BYTES + 2) {
            throw LinkException.Protocol("response is shorter than header plus status")
        }
        val header = ApplicationHeader.parse(
            payload.copyOfRange(0, ApplicationHeader.BYTES),
            ApplicationHeader.KIND_RESPONSE,
        )
        if (header.domainId != expectedDomainId ||
            header.domainMajor != expectedMajor ||
            header.methodId != expectedMethodId ||
            header.callId != expectedCallId ||
            header.bootId != expectedBootId
        ) {
            throw LinkException.Protocol("response header does not echo the request identity")
        }
        val statusLow = payload[ApplicationHeader.BYTES].toInt() and 0xff
        val statusHigh = payload[ApplicationHeader.BYTES + 1].toInt() and 0xff
        if (statusHigh != 0) {
            throw LinkException.Protocol("response status high byte must be zero")
        }
        val status = LinkError.fromValue(statusLow.toLong())
        val body = payload.copyOfRange(ApplicationHeader.BYTES + 2, payload.size)
        try {
            if (status !in bodyStatuses) {
                if (body.isNotEmpty()) {
                    throw LinkException.Protocol(
                        "status $status must carry an empty body",
                    )
                }
            }
        } catch (error: LinkException) {
            body.fill(0)
            throw error
        }
        return Response(header, status, body)
    }
}
