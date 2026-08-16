package com.microtech.link.wire

import com.microtech.link.LinkConstants
import com.microtech.link.LinkException
import com.microtech.link.LinkFixtures
import com.microtech.link.hexBytes
import com.microtech.link.tlv.AuthorizationResult
import com.microtech.link.tlv.AuthorizationState
import com.microtech.link.tlv.LinkError
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Consumes the pinned wire vectors (`fixtures/core/v2/wire.json`,
 * `authorization.json`, `error_responses.json`, and `methods.json`) as the
 * App parser smoke tests.
 */
class WireFixtureTest {
    @Test
    fun linkStateVectorsParseExactly() {
        val wire = LinkFixtures.jsonObject("/core/v2/wire.json")
        for (index in 0 until wire.getJSONArray("link_state").length()) {
            val case = wire.getJSONArray("link_state").getJSONObject(index)
            val bytes = case.getString("hex").hexBytes()
            if (case.getBoolean("valid")) {
                val state = LinkState.parse(bytes)
                assertEquals("${case.getString("id")} boot id", 0x0102030405060708L, state.bootId)
            } else {
                assertThrows("${case.getString("id")} must be rejected", LinkException::class.java) {
                    LinkState.parse(bytes)
                }
            }
        }
    }

    @Test
    fun applicationHeaderVectorsMatchKinds() {
        val wire = LinkFixtures.jsonObject("/core/v2/wire.json")
        for (index in 0 until wire.getJSONArray("application_headers").length()) {
            val case = wire.getJSONArray("application_headers").getJSONObject(index)
            val header = ApplicationHeader.parse(
                case.getString("hex").hexBytes(),
                when (case.getString("kind")) {
                    "request" -> ApplicationHeader.KIND_REQUEST
                    "response" -> ApplicationHeader.KIND_RESPONSE
                    else -> throw AssertionError("unhandled kind")
                },
            )
            assertEquals("${case.getString("id")} recovery", case.getBoolean("recovery"), header.recovery)
            assertTrue("${case.getString("id")} domain id", header.domainId in 0..254)
            assertTrue("${case.getString("id")} domain major", header.domainMajor in 1..255)
            if (case.getBoolean("recovery")) {
                /* The recovery bit is frozen to Core v2 methods 5 and 6. */
                assertTrue(header.methodId in ApplicationHeader.RECOVERY_METHODS)
                assertEquals(0, header.domainId)
                assertEquals(2, header.domainMajor)
            }
        }
    }

    @Test
    fun invalidApplicationHeadersAreRejected() {
        val wire = LinkFixtures.jsonObject("/core/v2/wire.json")
        for (index in 0 until wire.getJSONArray("invalid_application_headers").length()) {
            val case = wire.getJSONArray("invalid_application_headers").getJSONObject(index)
            assertThrows("${case.getString("id")} must be rejected", LinkException::class.java) {
                ApplicationHeader.parse(case.getString("hex").hexBytes(), ApplicationHeader.KIND_REQUEST)
            }
        }
    }

    @Test
    fun responseCarryingTheRecoveryBitIsRejectedForResponses() {
        val wire = LinkFixtures.jsonObject("/core/v2/wire.json")
        val case = wire.getJSONArray("invalid_application_headers")
            .case("response-recovery-bit")
        /* Parsed as a response the vector must fail on the recovery bit
         * itself, not on a direction mismatch. */
        assertThrows(LinkException.Protocol::class.java) {
            ApplicationHeader.parse(case.getString("hex").hexBytes(), ApplicationHeader.KIND_RESPONSE)
        }
    }

    @Test
    fun headerFieldRangesAndRecoveryScopeAreEnforced() {
        /* domain_id 255 is outside the frozen 0..254 range. */
        assertThrows(LinkException.Protocol::class.java) {
            ApplicationHeader.encodeRequest(
                domainId = 255,
                domainMajor = 2,
                methodId = 1,
                callId = 1,
                bootId = 42,
            )
        }
        /* domain_major 0 is outside the frozen 1..255 range. */
        assertThrows(LinkException.Protocol::class.java) {
            ApplicationHeader.encodeRequest(
                domainId = 0,
                domainMajor = 0,
                methodId = 1,
                callId = 1,
                bootId = 42,
            )
        }
        /* method_id 0 is outside the frozen 1..255 range. */
        assertThrows(LinkException.Protocol::class.java) {
            ApplicationHeader.encodeRequest(
                domainId = 0,
                domainMajor = 2,
                methodId = 0,
                callId = 1,
                bootId = 42,
            )
        }
        /* Recovery is valid only for Core v2 methods 5 and 6. */
        assertThrows(LinkException.Protocol::class.java) {
            ApplicationHeader.encodeRequest(
                domainId = 0,
                domainMajor = 2,
                methodId = 1,
                callId = 1,
                bootId = 42,
                recovery = true,
            )
        }
        assertThrows(LinkException.Protocol::class.java) {
            ApplicationHeader.encodeRequest(
                domainId = 1,
                domainMajor = 1,
                methodId = 5,
                callId = 1,
                bootId = 42,
                recovery = true,
            )
        }
        /* A parsed header with a zero boot id is rejected even for a valid
         * request kind. */
        assertThrows(LinkException.Protocol::class.java) {
            ApplicationHeader.parse(
                "14000201010000000000000000000000".hexBytes(),
                ApplicationHeader.KIND_REQUEST,
            )
        }
    }

    @Test
    fun directionCasesAreEnforced() {
        val wire = LinkFixtures.jsonObject("/core/v2/wire.json")
        for (index in 0 until wire.getJSONArray("direction_cases").length()) {
            val case = wire.getJSONArray("direction_cases").getJSONObject(index)
            val expectedKind = when (case.getString("receiver")) {
                "device" -> ApplicationHeader.KIND_REQUEST
                "app" -> ApplicationHeader.KIND_RESPONSE
                else -> throw AssertionError("unhandled receiver")
            }
            if (case.getBoolean("valid")) {
                ApplicationHeader.parse(case.getString("header_hex").hexBytes(), expectedKind)
            } else {
                assertThrows("${case.getString("id")} must be rejected", LinkException::class.java) {
                    ApplicationHeader.parse(case.getString("header_hex").hexBytes(), expectedKind)
                }
            }
        }
    }

    @Test
    fun responseStatusVectorsAreParsed() {
        val wire = LinkFixtures.jsonObject("/core/v2/wire.json")
        for (index in 0 until wire.getJSONArray("responses").length()) {
            val case = wire.getJSONArray("responses").getJSONObject(index)
            val header = case.getString("header_hex").hexBytes()
            val payload = header + case.getString("status_hex").hexBytes()
            val response = LinkWire.parseResponse(
                payload = payload,
                expectedDomainId = header[1].toInt() and 0xff,
                expectedMajor = header[2].toInt() and 0xff,
                expectedMethodId = header[3].toInt() and 0xff,
                expectedCallId = readCallId(header),
                expectedBootId = readBootId(header),
                bodyStatuses = setOf(LinkError.OK, LinkError.CONFIRMATION_REQUIRED),
            )
            assertEquals(LinkError.valueOf(case.getString("status")), response.status)
        }
    }

    @Test
    fun invalidResponsesAreRejected() {
        val wire = LinkFixtures.jsonObject("/core/v2/wire.json")
        for (index in 0 until wire.getJSONArray("invalid_responses").length()) {
            val case = wire.getJSONArray("invalid_responses").getJSONObject(index)
            assertThrows("${case.getString("id")} must be rejected", LinkException::class.java) {
                val header = case.getString("header_hex").hexBytes()
                LinkWire.parseResponse(
                    payload = header + case.getString("status_hex").hexBytes(),
                    expectedDomainId = header[1].toInt() and 0xff,
                    expectedMajor = header[2].toInt() and 0xff,
                    expectedMethodId = header[3].toInt() and 0xff,
                    expectedCallId = readCallId(header),
                    expectedBootId = readBootId(header),
                    bodyStatuses = setOf(LinkError.OK),
                )
            }
        }
    }

    @Test
    fun nonOkErrorResponsesHaveEmptyBodies() {
        val errors = LinkFixtures.jsonObject("/core/v2/error_responses.json")
        for (index in 0 until errors.getJSONArray("cases").length()) {
            val case = errors.getJSONArray("cases").getJSONObject(index)
            val header = case.getString("header_hex").hexBytes()
            val status = case.getString("status_hex").hexBytes()
            val body = case.getString("body_hex").hexBytes()
            val payload = header + status + body
            val response = LinkWire.parseResponse(
                payload = payload,
                expectedDomainId = header[1].toInt() and 0xff,
                expectedMajor = header[2].toInt() and 0xff,
                expectedMethodId = header[3].toInt() and 0xff,
                expectedCallId = readCallId(header),
                expectedBootId = readBootId(header),
                bodyStatuses = setOf(LinkError.OK, LinkError.CONFIRMATION_REQUIRED),
            )
            assertEquals(LinkError.valueOf(case.getString("status")), response.status)
            assertEquals("${case.getString("id")} body", 0, response.body.size)
        }
    }

    @Test
    fun authorizationFlowMatchesTheCanonicalByteSequence() {
        val flow = LinkFixtures.jsonObject("/core/v2/authorization.json")
        val bootId = 0x0102030405060708L

        val prepareHeader = flow.getJSONObject("prepare").getString("header_hex").hexBytes()
        val prepareBody = flow.getJSONObject("prepare").getString("body_hex").hexBytes()
        val preparedRequest = LinkWire.buildRequest(
            domainId = 0,
            domainMajor = 2,
            methodId = LinkConstants.METHOD_AUTHORIZE_PREPARE,
            callId = 1,
            bootId = bootId,
            body = prepareBody,
        )
        assertArrayEquals(prepareHeader + prepareBody, preparedRequest)

        val prepareResponse = flow.getJSONObject("prepare_response")
        val parsedPrepare = LinkWire.parseResponse(
            payload = prepareResponse.getString("header_hex").hexBytes() +
                prepareResponse.getString("status_hex").hexBytes() +
                prepareResponse.getString("body_hex").hexBytes(),
            expectedDomainId = 0,
            expectedMajor = 2,
            expectedMethodId = LinkConstants.METHOD_AUTHORIZE_PREPARE,
            expectedCallId = 1,
            expectedBootId = bootId,
            bodyStatuses = setOf(LinkError.OK),
        )
        assertEquals(LinkError.OK, parsedPrepare.status)

        val commitProbe = flow.getJSONObject("commit_probe")
        val commitProbeBytes = commitProbe.getString("header_hex").hexBytes()
        val commitProbeRequest = LinkWire.buildRequest(
            domainId = 0,
            domainMajor = 2,
            methodId = LinkConstants.METHOD_AUTHORIZE_COMMIT,
            callId = readCallId(commitProbeBytes),
            bootId = bootId,
            body = commitProbe.getString("body_hex").hexBytes(),
        )
        assertArrayEquals(
            commitProbe.getString("header_hex").hexBytes() +
                commitProbe.getString("body_hex").hexBytes(),
            commitProbeRequest,
        )

        val confirmationRequired = flow.getJSONObject("confirmation_required")
        val parsedProbe = LinkWire.parseResponse(
            payload = confirmationRequired.getString("header_hex").hexBytes() +
                confirmationRequired.getString("status_hex").hexBytes() +
                confirmationRequired.getString("body_hex").hexBytes(),
            expectedDomainId = 0,
            expectedMajor = 2,
            expectedMethodId = LinkConstants.METHOD_AUTHORIZE_COMMIT,
            expectedCallId = 2,
            expectedBootId = bootId,
            bodyStatuses = setOf(LinkError.OK, LinkError.CONFIRMATION_REQUIRED),
        )
        assertEquals(LinkError.CONFIRMATION_REQUIRED, parsedProbe.status)
        val confirmation = AuthorizationResult.decode(parsedProbe.body)
        assertEquals(AuthorizationState.CONFIRMATION_PENDING, confirmation.state)
        assertTrue(confirmation.confirmationToken != null)

        val commitSuccess = flow.getJSONObject("commit_success")
        val parsedSuccess = LinkWire.parseResponse(
            payload = commitSuccess.getString("header_hex").hexBytes() +
                commitSuccess.getString("status_hex").hexBytes() +
                commitSuccess.getString("body_hex").hexBytes(),
            expectedDomainId = 0,
            expectedMajor = 2,
            expectedMethodId = LinkConstants.METHOD_AUTHORIZE_COMMIT,
            expectedCallId = 3,
            expectedBootId = bootId,
            bodyStatuses = setOf(LinkError.OK, LinkError.CONFIRMATION_REQUIRED),
        )
        assertEquals(LinkError.OK, parsedSuccess.status)
        assertEquals(AuthorizationState.AUTHORIZED, AuthorizationResult.decode(parsedSuccess.body).state)
    }

    @Test
    fun methodProtectedBytesRoundTripThroughTheWireLayer() {
        val methods = LinkFixtures.jsonArray("/core/v2/methods.json")
        for (index in 0 until methods.length()) {
            val method = methods.getJSONObject(index)
            val request = method.getJSONObject("request")
            val response = method.getJSONObject("response")
            val bootId = 0x0102030405060708L
            val callId = readCallId(request.getString("header_hex").hexBytes())
            val requestPayload = LinkWire.buildRequest(
                domainId = 0,
                domainMajor = 2,
                methodId = method.getInt("method_id"),
                callId = callId,
                bootId = bootId,
                body = request.getString("body_hex").hexBytes(),
            )
            assertArrayEquals(
                "${method.getString("id")} request",
                request.getString("header_hex").hexBytes() +
                    request.getString("body_hex").hexBytes(),
                requestPayload,
            )
            val parsed = LinkWire.parseResponse(
                payload = response.getString("header_hex").hexBytes() +
                    response.getString("status_hex").hexBytes() +
                    response.getString("body_hex").hexBytes(),
                expectedDomainId = 0,
                expectedMajor = 2,
                expectedMethodId = method.getInt("method_id"),
                expectedCallId = callId,
                expectedBootId = bootId,
                bodyStatuses = setOf(LinkError.OK, LinkError.CONFIRMATION_REQUIRED),
            )
            assertEquals("${method.getString("id")} status", LinkError.OK, parsed.status)
            assertArrayEquals(
                "${method.getString("id")} body",
                response.getString("body_hex").hexBytes(),
                parsed.body,
            )
        }
    }

    private fun readCallId(header: ByteArray): Long {
        var value = 0L
        for (i in 0 until 4) {
            value = value or ((header[4 + i].toLong() and 0xff) shl (8 * i))
        }
        return value
    }

    private fun readBootId(header: ByteArray): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = value or ((header[8 + i].toLong() and 0xff) shl (8 * i))
        }
        return value
    }

    private fun org.json.JSONArray.case(id: String): JSONObject =
        (0 until length())
            .asSequence()
            .map(::getJSONObject)
            .first { it.getString("id") == id }
}
