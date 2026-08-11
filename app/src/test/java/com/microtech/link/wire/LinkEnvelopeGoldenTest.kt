package com.microtech.link.wire

import com.microtech.link.LinkConstants
import com.microtech.link.LinkException
import com.microtech.link.LinkFixtures.jsonArray
import com.microtech.link.case
import com.microtech.link.hexBytes
import com.microtech.link.contract.v1.Envelope
import com.microtech.link.contract.v1.EnvelopeFlag
import com.microtech.link.contract.v1.GetCapabilitiesRequest
import com.microtech.link.contract.v1.LinkError
import com.microtech.link.contract.v1.PublicLinkState
import com.microtech.link.contract.v1.Request
import com.microtech.link.contract.v1.Response
import com.microtech.link.contract.v1.Snapshot
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkEnvelopeGoldenTest {
    @Test
    fun decodesCapabilitiesRequestGolden() {
        val envelope = Envelope.parseFrom(fixture("capabilities-request").hexBytes())
        assertEquals(1, envelope.protocolMajor)
        assertEquals(72623859790382856L, envelope.bootId)
        assertEquals(Envelope.BodyCase.REQUEST, envelope.bodyCase)
        val request = envelope.request
        assertEquals(1L, request.requestId)
        assertEquals(Request.BodyCase.GET_CAPABILITIES, request.bodyCase)
        LinkWire.validateEnvelope(envelope)
        assertArrayEquals(fixture("capabilities-request").hexBytes(), envelope.toByteArray())
    }

    @Test
    fun decodesAuthorizePrepareResponseGolden() {
        val response = Response.parseFrom(fixture("authorize-prepare-response").hexBytes())
        assertEquals(1L, response.requestId)
        assertEquals(LinkError.LINK_ERROR_OK, response.error)
        assertEquals(Response.BodyCase.AUTHORIZATION_PREPARE, response.bodyCase)
        val prepare = response.authorizationPrepare
        assertEquals(723685415333072913L, prepare.authorizationTxnId)
        assertArrayEquals((1..16).map { it.toByte() }.toByteArray(), prepare.credentialId.toByteArray())
        assertArrayEquals(ByteArray(16) { 0x46 }, prepare.applicationPassword.toByteArray())
        assertEquals(600_000, prepare.expiresInMs)
        assertArrayEquals(fixture("authorize-prepare-response").hexBytes(), response.toByteArray())
    }

    @Test
    fun decodesAuthorizeCommitRequestGolden() {
        val envelope = Envelope.parseFrom(fixture("authorize-commit-request").hexBytes())
        assertEquals(Request.BodyCase.AUTHORIZE_COMMIT, envelope.request.bodyCase)
        val commit = envelope.request.authorizeCommit
        assertEquals(723685415333072913L, commit.authorizationTxnId)
        assertArrayEquals((1..16).map { it.toByte() }.toByteArray(), commit.credentialId.toByteArray())
    }

    @Test
    fun decodesLinkSnapshotGolden() {
        val snapshot = Snapshot.parseFrom(fixture("link-snapshot").hexBytes())
        assertEquals(7L, snapshot.eventSequence)
        val linkState = snapshot.linkState
        assertEquals(72623859790382856L, linkState.bootId)
        assertEquals(com.microtech.link.contract.v1.BindingState.BINDING_STATE_BOUND, linkState.bindingState)
        assertEquals(
            com.microtech.link.contract.v1.AuthorizationState.AUTHORIZATION_STATE_AUTHORIZED,
            linkState.authorizationState,
        )
        assertTrue(linkState.encrypted)
        assertTrue(linkState.secureConnectionsBondVerified)
        assertTrue(linkState.identityKnown)
    }

    @Test
    fun decodesAndValidatesTransferControlGolden() {
        val bytes = fixture("transfer-start-control").hexBytes()
        val envelope = Envelope.parseFrom(bytes)
        assertEquals(1, envelope.protocolMajor)
        assertEquals(72623859790382856L, envelope.bootId)
        assertEquals(Envelope.BodyCase.TRANSFER_CONTROL, envelope.bodyCase)
        assertEquals(1234605616436508552L, envelope.transferControl.transferId)
        assertTrue(envelope.transferControl.hasStart())
        assertEquals("TRANSFER_TYPE_TEST_FILE", envelope.transferControl.start.type.name)
        assertEquals(65_536L, envelope.transferControl.start.totalLength)
        assertArrayEquals(ByteArray(32) { 0xab.toByte() }, envelope.transferControl.start.sha256.toByteArray())
        assertArrayEquals(bytes, envelope.toByteArray())
    }

    @Test
    fun preservesUnknownFieldsOnRoundTrip() {
        val bytes = fixture("unknown-field-roundtrip").hexBytes()
        assertArrayEquals(bytes, Envelope.parseFrom(bytes).toByteArray())
    }

    @Test
    fun preservesUnknownErrorEnumValue() {
        val response = Response.parseFrom(fixture("unknown-enum-response").hexBytes())
        assertEquals(99, response.errorValue)
        assertEquals(LinkError.UNRECOGNIZED, response.error)
    }

    @Test
    fun decodesAndValidatesPublicLinkStateGolden() {
        val bytes = fixture("public-link-state").hexBytes()
        val state = LinkWire.parsePublicLinkState(bytes)
        assertEquals(1, state.protocolMajor)
        assertEquals(1, state.profileMajor)
        assertEquals(72623859790382856L, state.bootId)
        assertEquals(1, state.stateFlags)
        assertTrue(state.serializedSize <= 20)
        LinkWire.validatePublicLinkState(state)
    }

    @Test
    fun validatesPublicLinkStateRawLengthBeforeCanonicalization() {
        val canonical = fixture("public-link-state").hexBytes()
        val exactlyTwenty = canonical + byteArrayOf(0x08, 0x01, 0x08, 0x81.toByte(), 0x00)
        assertEquals(20, exactlyTwenty.size)
        assertEquals(1, LinkWire.parsePublicLinkState(exactlyTwenty).protocolMajor)

        val exactlyTwentyOne = canonical + byteArrayOf(
            0x08, 0x01,
            0x08, 0x01,
            0x08, 0x01,
        )
        assertEquals(21, exactlyTwentyOne.size)
        assertEquals(1, PublicLinkState.parseFrom(exactlyTwentyOne).protocolMajor)
        val failure = assertThrows(LinkException.Protocol::class.java) {
            LinkWire.parsePublicLinkState(exactlyTwentyOne)
        }
        assertEquals("public link state exceeds 20 bytes", failure.message)
    }

    @Test
    fun rejectsUnknownPublicStateFlagBitsAcrossTheFullInteger() {
        for (flags in listOf(0x04, 0x100, Int.MIN_VALUE)) {
            val state = PublicLinkState.newBuilder()
                .setProtocolMajor(1)
                .setProfileMajor(1)
                .setBootId(1)
                .setStateFlags(flags)
                .build()
            assertThrows(LinkException.Protocol::class.java) {
                LinkWire.validatePublicLinkState(state)
            }
        }
    }

    @Test
    fun rejectsUnknownEnvelopeFlags() {
        val unknown = Envelope.newBuilder()
            .setProtocolMajor(1)
            .setBootId(1)
            .addFlagsValue(2)
            .build()
        assertThrows(LinkException.Protocol::class.java) {
            LinkWire.validateEnvelope(unknown)
        }
    }

    @Test
    fun rejectsRepeatedEnvelopeFlags() {
        val repeated = Envelope.newBuilder()
            .setProtocolMajor(1)
            .setBootId(1)
            .addFlags(EnvelopeFlag.ENVELOPE_FLAG_RECOVERY_QUERY)
            .addFlags(EnvelopeFlag.ENVELOPE_FLAG_RECOVERY_QUERY)
            .build()
        assertThrows(LinkException.Protocol::class.java) {
            LinkWire.validateEnvelope(repeated)
        }
    }

    @Test
    fun rejectsZeroBootIdEnvelope() {
        val envelope = LinkWire.buildEnvelope(
            Request.newBuilder()
                .setRequestId(1)
                .setGetCapabilities(GetCapabilitiesRequest.getDefaultInstance())
                .build(),
            bootId = 0,
        )
        assertThrows(LinkException.Protocol::class.java) {
            LinkWire.validateEnvelope(envelope)
        }
    }

    @Test
    fun buildEnvelopeProducesValidWireShape() {
        val request = Request.newBuilder()
            .setRequestId(1)
            .setGetCapabilities(GetCapabilitiesRequest.getDefaultInstance())
            .build()
        val envelope = LinkWire.buildEnvelope(request, bootId = 42)
        LinkWire.validateEnvelope(envelope)
        assertEquals(LinkConstants.PROTOCOL_MAJOR, envelope.protocolMajor)
        assertEquals(42L, envelope.bootId)
        assertEquals(Request.BodyCase.GET_CAPABILITIES, envelope.request.bodyCase)
    }

    @Test
    fun decodesGetAuthorizationRequestGolden() {
        val envelope = Envelope.parseFrom(fixture("get-authorization-request").hexBytes())
        LinkWire.validateEnvelope(envelope)
        assertEquals(
            listOf(EnvelopeFlag.ENVELOPE_FLAG_RECOVERY_QUERY),
            envelope.flagsList,
        )
        assertEquals(Request.BodyCase.GET_AUTHORIZATION, envelope.request.bodyCase)
        assertArrayEquals(
            (1..16).map { it.toByte() }.toByteArray(),
            envelope.request.getAuthorization.credentialId.toByteArray(),
        )
        assertArrayEquals(fixture("get-authorization-request").hexBytes(), envelope.toByteArray())
    }

    @Test
    fun decodesGetAuthorizationResponseGolden() {
        val response = Response.parseFrom(fixture("get-authorization-response").hexBytes())
        assertEquals(3L, response.requestId)
        assertEquals(LinkError.LINK_ERROR_OK, response.error)
        assertEquals(Response.BodyCase.AUTHORIZATION_RESULT, response.bodyCase)
        assertArrayEquals(
            (1..16).map { it.toByte() }.toByteArray(),
            response.authorizationResult.credentialId.toByteArray(),
        )
        assertArrayEquals(
            (0x40..0x4f).map { it.toByte() }.toByteArray(),
            response.authorizationResult.deviceAuthorizationId.toByteArray(),
        )
        assertEquals(
            com.microtech.link.contract.v1.AuthorizationState.AUTHORIZATION_STATE_AUTHORIZED,
            response.authorizationResult.state,
        )
    }

    @Test
    fun buildGetAuthorizationRequestCarriesRecoveryFlagOnce() {
        val envelope = LinkWire.buildGetAuthorizationRequest(
            credentialId = (1..16).map { it.toByte() }.toByteArray(),
            requestId = 3,
            bootId = 42,
        )
        LinkWire.validateEnvelope(envelope)
        assertEquals(listOf(1), envelope.flagsValueList)
        assertEquals(Request.BodyCase.GET_AUTHORIZATION, envelope.request.bodyCase)
        assertEquals(3L, envelope.request.requestId)
    }

    @Test
    fun buildGetAuthorizationRequestRejectsInvalidCredentialId() {
        assertThrows(LinkException.Protocol::class.java) {
            LinkWire.buildGetAuthorizationRequest(
                credentialId = ByteArray(16),
                requestId = 1,
                bootId = 1,
            )
        }
        assertThrows(LinkException.Protocol::class.java) {
            LinkWire.buildGetAuthorizationRequest(
                credentialId = ByteArray(8) { 1 },
                requestId = 1,
                bootId = 1,
            )
        }
        assertThrows(LinkException.Protocol::class.java) {
            LinkWire.buildGetAuthorizationRequest(
                credentialId = ByteArray(16) { 1 },
                requestId = 0,
                bootId = 1,
            )
        }
    }

    private fun fixture(id: String): String = jsonArray("/protobuf/link-golden-v1.json")
        .case(id)
        .getString("hex")
}
