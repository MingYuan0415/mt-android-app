package com.microtech.link.tlv

import com.microtech.link.LinkConstants
import com.microtech.link.LinkException
import com.microtech.link.LinkFixtures
import com.microtech.link.hexBytes
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Consumes the contract's canonical and invalid Typed-TLV vectors
 * (`fixtures/core/v2/golden.json`, `fixtures/core/v2/invalid.json`, and the
 * domain invalid vectors) directly as the codec smoke tests.
 */
class TlvCodecTest {
    @Test
    fun goldenVectorsRoundTripCanonically() {
        val golden = LinkFixtures.jsonArray("/core/v2/golden.json")
        for (index in 0 until golden.length()) {
            val case = golden.getJSONObject(index)
            val id = case.getString("id")
            val canonical = case.getString("canonical_hex").hexBytes()
            when (case.getString("type")) {
                "core.v2.OperationRequest" -> {
                    val decoded = OperationRequest.decode(canonical)
                    assertEquals(
                        case.getJSONObject("value").getLong("operation_id"),
                        decoded.operationId,
                    )
                    assertArrayEquals("$id encode", canonical, OperationRequest.encode(decoded))
                }
                "core.v2.Snapshot" -> {
                    val decoded = Snapshot.decode(canonical)
                    assertEquals(
                        case.getJSONObject("value").getLong("event_sequence"),
                        decoded.eventSequence,
                    )
                    assertEquals(
                        case.getJSONObject("value").getString("link_state").hexBytes().toList(),
                        decoded.linkState.toList(),
                    )
                    assertArrayEquals("$id encode", canonical, Snapshot.encode(decoded))
                }
                "core.v2.OperationSummary" -> {
                    val decoded = OperationSummary.decode(canonical)
                    assertEquals(
                        case.getJSONObject("value").getLong("operation_id"),
                        decoded.operationId,
                    )
                    assertArrayEquals("$id encode", canonical, OperationSummary.encode(decoded))
                }
                "core.v2.OperationStatus" -> {
                    val decoded = OperationStatus.decode(canonical)
                    assertEquals(
                        case.getJSONObject("value").getLong("operation_id"),
                        decoded.operationId,
                    )
                    assertArrayEquals("$id encode", canonical, OperationStatus.encode(decoded))
                }
                else -> throw AssertionError("unhandled golden type ${case.getString("type")}")
            }
        }
    }

    @Test
    fun invalidVectorsAreRejected() {
        val invalid = LinkFixtures.jsonArray("/core/v2/invalid.json")
        for (index in 0 until invalid.length()) {
            val case = invalid.getJSONObject(index)
            assertRejected(
                id = case.getString("id"),
                type = case.getString("type"),
                wire = case.getString("wire_hex").hexBytes(),
            )
        }
    }

    @Test
    fun wifiInvalidVectorsAreRejected() {
        val invalid = LinkFixtures.jsonArray("/domains/wifi/v1/invalid.json")
        for (index in 0 until invalid.length()) {
            val case = invalid.getJSONObject(index)
            assertRejected(
                id = case.getString("id"),
                type = case.getString("type"),
                wire = case.getString("wire_hex").hexBytes(),
            )
        }
    }

    @Test
    fun wifiGoldenSetCredentialsRoundTrips() {
        val golden = LinkFixtures.jsonArray("/domains/wifi/v1/golden.json")
        val setCredentials = golden.case("wifi-set-credentials")
        val canonical = setCredentials.getString("canonical_hex").hexBytes()
        val decoded = SetCredentialsRequest.decode(canonical)
        assertEquals("MT", decoded.credentials.ssid.toString(Charsets.UTF_8))
        assertEquals("secret", decoded.credentials.password.toString(Charsets.UTF_8))
        assertEquals(WifiSecurity.PERSONAL, decoded.credentials.security)
        assertEquals(1L, decoded.clientSyncId)
        assertEquals(true, decoded.autoConnect)
        assertArrayEquals(canonical, SetCredentialsRequest.encode(decoded))
    }

    @Test
    fun resultPayloadIsAllowedOnlyForSucceededOperations() {        val payload = WifiStatus.encode(
            WifiStatus(
                generation = 1,
                state = WifiState.IDLE,
                failure = WifiFailure.NONE,
                ssid = null,
                hasIpv4 = false,
                savedProfile = false,
                profilePersisted = false,
                autoConnect = false,
                manualHold = false,
                profileRevision = 1,
                appliedClientSyncId = null,
            ),
        )
        for (state in listOf(OperationState.PENDING, OperationState.RUNNING, OperationState.FAILED, OperationState.CANCELED)) {
            assertThrows("$state must not carry a result payload", LinkException.Protocol::class.java) {
                OperationStatus.encode(
                    OperationStatus(
                        operationId = 1,
                        domainId = LinkConstants.WIFI_DOMAIN_ID,
                        methodId = 4,
                        state = state,
                        error = if (state == OperationState.FAILED) LinkError.STORAGE else LinkError.OK,
                        resultPayload = payload,
                    ),
                )
            }
        }
        /* A FAILED record with a payload must also be rejected on decode. */
        val failedWithPayload = TlvBuilder(OperationStatus.MAX_BYTES)
            .fixed64(1, 1)
            .uint(2, LinkConstants.WIFI_DOMAIN_ID.toLong())
            .uint(3, 4)
            .enum(4, OperationState.FAILED.value)
            .enum(5, LinkError.STORAGE.value)
            .bytes(6, payload)
            .build()
        assertThrows(LinkException.Protocol::class.java) {
            OperationStatus.decode(failedWithPayload)
        }
    }

    @Test
    fun nestingDeeperThanTwoLevelsIsRejected() {
        /* The deepest frozen shape is the manifest: Manifest(0) ->
         * DomainDescriptor(1) -> MethodDescriptor(2). Build it and confirm
         * it still decodes with the depth guard active. */
        val methodPayload = TlvBuilder(MethodDescriptor.MAX_BYTES)
            .uint(1, 1)
            .uint(2, 1)
            .bool(3, false)
            .uint(4, 0)
            .uint(5, 1005)
            .build()
        val domainPayload = TlvBuilder(DomainDescriptor.MAX_BYTES)
            .uint(1, 0)
            .uint(2, 2)
            .uint(3, 0)
            .message(4, methodPayload)
            .build()
        val manifestPayload = TlvBuilder(Manifest.MAX_BYTES)
            .message(1, ProtocolVersion.encode(ProtocolVersion(2, 0)))
            .message(2, ProtocolVersion.encode(ProtocolVersion(2, 0)))
            .message(3, FramingLimits.encode(FramingLimits(1, 8, 498, 4096, 1024, 3072)))
            .message(
                4,
                SecurityRequirements.encode(
                    SecurityRequirements(
                        leSecureConnectionsOnly = true,
                        encryptionKeyBytes = 32,
                        maximumBonds = 1,
                        protocommSecurityVersion = 2,
                        protocommSecurityPatchVersion = 1,
                        localConfirmationForGrants = true,
                        qrBootstrapUsesPop = true,
                        publicBootstrapUsesScLocalConfirmation = true,
                    ),
                ),
            )
            .message(5, domainPayload)
            .build()
        Manifest.decode(manifestPayload)

        /* The typed decoders never build a third level, so the parser
         * boundary is exercised directly: depth 2 is legal, depth 3 is not
         * (profile `maximum_nesting_depth: 2`). */
        decodeTlvAt(methodPayload, MethodDescriptor.MAX_BYTES, depth = 2)
        assertThrows(LinkException.Protocol::class.java) {
            decodeTlvAt(methodPayload, MethodDescriptor.MAX_BYTES, depth = 3)
        }
    }

    @Test
    fun manifestMustPublishAtLeastOneDomain() {
        val base = com.microtech.link.tlv.Manifest(
            protocolVersion = ProtocolVersion(2, 0),
            profileVersion = ProtocolVersion(2, 0),
            framing = FramingLimits(1, 8, 498, 4096, 1024, 3072),
            security = SecurityRequirements(
                leSecureConnectionsOnly = true,
                encryptionKeyBytes = 32,
                maximumBonds = 1,
                protocommSecurityVersion = 2,
                protocommSecurityPatchVersion = 1,
                localConfirmationForGrants = true,
                qrBootstrapUsesPop = true,
                publicBootstrapUsesScLocalConfirmation = true,
            ),
            domains = emptyList(),
        )
        assertThrows(LinkException.Protocol::class.java) {
            Manifest.encode(base)
        }
    }

    @Test
    fun manifestMissingRequiredFieldsIsAProtocolError() {
        val core = DomainDescriptor(
            domainId = 0,
            major = 2,
            minor = 0,
            methods = listOf(
                MethodDescriptor(1, 1, false, 0, 1005),
                MethodDescriptor(2, 1, false, 0, 1005),
                MethodDescriptor(3, 2, false, 80, 256),
                MethodDescriptor(4, 2, false, 64, 256),
                MethodDescriptor(5, 1, false, 20, 256),
                MethodDescriptor(6, 1, false, 32, 3072),
                MethodDescriptor(7, 3, false, 32, 3072),
            ),
        )
        val full = TlvBuilder(Manifest.MAX_BYTES)
            .message(1, ProtocolVersion.encode(ProtocolVersion(2, 0)))
            .message(2, ProtocolVersion.encode(ProtocolVersion(2, 0)))
            .message(4, SecurityRequirements.encode(
                SecurityRequirements(
                    leSecureConnectionsOnly = true,
                    encryptionKeyBytes = 32,
                    maximumBonds = 1,
                    protocommSecurityVersion = 2,
                    protocommSecurityPatchVersion = 1,
                    localConfirmationForGrants = true,
                    qrBootstrapUsesPop = true,
                    publicBootstrapUsesScLocalConfirmation = true,
                ),
            ))
            .message(5, DomainDescriptor.encode(core))
            .build()
        /* field 3 (framing) is missing: must fail as a protocol error, not
         * a NullPointerException. */
        assertThrows(LinkException.Protocol::class.java) {
            Manifest.decode(full)
        }
    }

    @Test
    fun oversizedWireValuesCannotWrapPastSchemaBounds() {
        /* A permission value of 0x1_0000_0001 would wrap to 1 via toInt();
         * the raw schema range must be enforced before narrowing. */
        assertThrows(LinkException.Protocol::class.java) {
            AuthorizePrepareRequest.decode("048180808010".hexBytes())
        }
        /* An oversized signed rssi value (field 2, wire type 1, zigzag
         * 0x1_0000_0001) must be rejected against the raw decoded long. */
        assertThrows(LinkException.Protocol::class.java) {
            WifiNetwork.decode("060100410981808080100c0110011400".hexBytes())
        }
    }

    @Test
    fun missingRequiredWifiCredentialsIsAProtocolError() {
        /* SetCredentialsRequest without the credentials field. */
        assertThrows(LinkException.Protocol::class.java) {
            SetCredentialsRequest.decode("0b0100000000000000".hexBytes())
        }
    }

    private fun assertRejected(id: String, type: String, wire: ByteArray) {
        val decoder: (ByteArray) -> Any = when (type) {
            "core.v2.OperationRequest" -> OperationRequest::decode
            "core.v2.OperationStatus" -> OperationStatus::decode
            "core.v2.AuthorizePrepareRequest" -> AuthorizePrepareRequest::decode
            "core.v2.AuthorizePrepareResponse" -> AuthorizePrepareResponse::decode
            "core.v2.AuthorizeCommitRequest" -> AuthorizeCommitRequest::decode
            "core.v2.GetAuthorizationRequest" -> GetAuthorizationRequest::decode
            "core.v2.AuthorizationResult" -> AuthorizationResult::decode
            "wifi.v1.SetCredentialsRequest" -> SetCredentialsRequest::decode
            "wifi.v1.WifiCredentials" -> WifiCredentials::decode
            "wifi.v1.SetAutoConnectRequest" -> SetAutoConnectRequest::decode
            else -> throw AssertionError("unhandled invalid type $type")
        }
        assertThrows("$id must be rejected", LinkException::class.java) {
            decoder(wire)
        }
    }

    private fun org.json.JSONArray.case(id: String): JSONObject =
        (0 until length())
            .asSequence()
            .map(::getJSONObject)
            .first { it.getString("id") == id }
}
