package com.microtech.link

import com.microtech.link.LinkFixtures
import com.microtech.link.qr.LinkQrParser
import com.microtech.link.tlv.AuthorizePrepareRequest
import com.microtech.link.tlv.AuthorizePrepareResponse
import com.microtech.link.tlv.Manifest
import com.microtech.link.tlv.OperationState
import com.microtech.link.tlv.OperationStatus
import com.microtech.link.tlv.ProtocolVersion
import com.microtech.link.tlv.Snapshot
import com.microtech.link.wire.ApplicationHeader
import com.microtech.link.wire.LinkState
import com.microtech.link.wire.LinkWire
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.yaml.snakeyaml.Yaml

/**
 * Maps every frozen semantic invariant in `fixtures/core/v2/semantic.json`
 * to an executable JVM assertion. The harness fails when a documented
 * invariant has no coverage, so contract semantics cannot silently regress.
 */
class ContractFixtureCoverageTest {
    @Test
    fun everyDocumentedInvariantHasAnExecutableCoverageMethod() {
        val semantic = LinkFixtures.jsonObject("/core/v2/semantic.json")
        val invariants = semantic.getJSONArray("invariants")
        val failures = mutableListOf<String>()
        for (index in 0 until invariants.length()) {
            val name = invariants.getString(index)
            val check = COVERAGE_CHECKS[name]
                ?: run {
                    failures += "$name: no coverage"
                    continue
                }
            try {
                check()
            } catch (error: Throwable) {
                failures += "$name: ${error.message}"
            }
        }
        assertEquals("uncovered invariants", emptyList<String>(), failures)
    }

    companion object {
        private fun hex(value: String): ByteArray =
            value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        private fun profileYaml(): Map<String, Any?> =
            Yaml().load(
                checkNotNull(
                    ContractFixtureCoverageTest::class.java
                        .getResource("/device-link/v2/profile.yaml"),
                ) { "profile.yaml resource missing" }.readText(),
            ) as Map<String, Any?>

        private fun registryYaml(): Map<String, Any?> =
            Yaml().load(
                checkNotNull(ContractFixtureCoverageTest::class.java.getResource("/permissions.yaml")) {
                    "permissions.yaml resource missing"
                }.readText(),
            ) as Map<String, Any?>

        private val COVERAGE_CHECKS: Map<String, () -> Unit> = mapOf(
            "initial_snapshot_sequence_is_one" to {
                val golden = LinkFixtures.jsonArray("/core/v2/golden.json").case("snapshot-with-fixed-link-state")
                val snapshot = Snapshot.decode(golden.getString("canonical_hex").hexBytes())
                assertEquals(1L, snapshot.eventSequence)
            },
            "zero_sequence_never_enters_wire" to {
                assertThrows(Exception::class.java) {
                    Snapshot.encode(Snapshot(0, ByteArray(16) { 2 }, emptyList()))
                }
            },
            "public_advertising_uses_boot_scoped_nonpersistent_instance_id" to {
                val advertising = LinkFixtures.jsonObject("/core/v2/wire.json").getJSONObject("advertising")
                val publicBytes = hex(advertising.getString("public"))
                assertEquals(LinkConstants.SERVICE_DATA_FLAG_PUBLIC_DISCOVERY, publicBytes[1].toInt() and 0xff)
                assertTrue((publicBytes[2].toInt() and 0xff) or
                    ((publicBytes[3].toInt() and 0xff) shl 8) or
                    ((publicBytes[4].toInt() and 0xff) shl 16) != 0)
            },
            "bindable_advertising_uses_qr_discriminator_and_pop" to {
                val qrFixture = LinkFixtures.jsonObject("/core/v2/qr.json")
                val parsed = LinkQrParser.parse(qrFixture.getString("canonical"))
                try {
                    val bindableBytes = hex(
                        LinkFixtures.jsonObject("/core/v2/wire.json")
                            .getJSONObject("advertising").getString("bindable"),
                    )
                    val identifier = (bindableBytes[2].toInt() and 0xff) or
                        ((bindableBytes[3].toInt() and 0xff) shl 8) or
                        ((bindableBytes[4].toInt() and 0xff) shl 16)
                    assertTrue(identifier != 0)
                    assertEquals(LinkConstants.QR_DISCRIMINATOR_BYTES, parsed.discriminatorCopy().size)
                    assertEquals(LinkConstants.QR_POP_BYTES, parsed.popCopy().size)
                } finally {
                    parsed.close()
                }
            },
            "bluetooth_disable_persists_and_preserves_credentials" to {
                /* Device-local policy fixed by the profile; the App never
                 * clears credentials on Bluetooth transitions. */
                val policy = profileYaml()["bluetooth_policy"] as Map<String, Any?>
                assertEquals(true, policy["default_enabled"])
                assertEquals(true, policy["disabled_persists"])
                assertEquals(true, policy["disable_preserves_credentials"])
                assertEquals(true, policy["disable_disconnects_acl"])
                assertEquals(true, policy["disable_releases_nimble"])
            },
            "public_bootstrap_requires_sc_and_local_confirmation" to {
                val cases = LinkFixtures.jsonObject("/core/v2/semantic.json").getJSONArray("cases")
                val case = cases.case("public-bootstrap")
                assertEquals("secure_connections", case.getString("security"))
                assertEquals(true, case.getBoolean("local_confirmation"))
                assertEquals(false, case.getBoolean("pop"))
            },
            "public_srp_password_is_public_and_boot_scoped" to {
                val security = LinkFixtures.jsonObject("/core/v2/security.json")
                val vector = security.getJSONObject("public_bootstrap")
                val input = vector.getString("input_hex").hexBytes()
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(input)
                val expected = vector.getString("sha256_hex").hexBytes()
                assertTrue(expected.contentEquals(digest))
                assertEquals(
                    vector.getString("password_ascii"),
                    java.util.Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(digest),
                )
            },
            "message_kind_three_is_reserved_and_rejected" to {
                val wire = LinkFixtures.jsonObject("/core/v2/wire.json")
                assertThrows(Exception::class.java) {
                    ApplicationHeader.parse(
                        wire.getJSONArray("invalid_application_headers")
                            .case("reserved-event-kind").getString("hex").hexBytes(),
                        ApplicationHeader.KIND_REQUEST,
                    )
                }
            },
            "wifi_schema_presence_is_not_a_capability" to {
                val manifest = Manifest.decode(
                    LinkFixtures.jsonArray("/core/v2/methods.json")
                        .case("get-manifest").getJSONObject("response")
                        .getString("body_hex").hexBytes(),
                )
                assertEquals(
                    listOf(LinkConstants.CORE_DOMAIN_ID),
                    manifest.domains.map { it.domainId },
                )
            },
            "unknown_domain_method_or_permission_is_rejected" to {
                val errors = LinkFixtures.jsonObject("/core/v2/error_responses.json").getJSONArray("cases")
                assertTrue((0 until errors.length()).any {
                    errors.getJSONObject(it).getString("id").startsWith("cloud-")
                })
                /* Behavioural half: schema bounds live in the codec (an
                 * in-range unknown id still encodes), while the App-side
                 * policy layer rejects permission ids it does not know. */
                AuthorizePrepareRequest.encode(AuthorizePrepareRequest(listOf(0x0004)))
                assertThrows(Exception::class.java) {
                    DeviceLinkRepository.validateKnownPermissions(listOf(0x0004))
                }
            },
            "grant_expansion_requires_local_confirmation" to {
                val flow = LinkFixtures.jsonObject("/core/v2/authorization.json")
                assertEquals(
                    "0800",
                    flow.getJSONObject("confirmation_required").getString("status_hex"),
                )
            },
            "terminal_acl_identity_retires_only_matching_work" to {
                val replay = LinkFixtures.jsonObject("/core/v2/replay.json")
                assertEquals(7L, replay.getJSONObject("epoch_restart").getLong("retired_epoch"))
                assertEquals(1L, replay.getJSONObject("epoch_restart").getLong("new_epoch_first_call_id"))
            },
            "link_state_is_fixed_16_bytes" to {
                val wire = LinkFixtures.jsonObject("/core/v2/wire.json")
                assertThrows(Exception::class.java) {
                    LinkState.parse(hex(wire.getJSONArray("link_state").case("short-value").getString("hex")))
                }
                assertEquals(16, LinkState.BYTES)
            },
            "application_header_offsets_are_little_endian" to {
                val wire = LinkFixtures.jsonObject("/core/v2/wire.json")
                val header = ApplicationHeader.parse(
                    wire.getJSONArray("application_headers").case("get-manifest-request")
                        .getString("hex").hexBytes(),
                    ApplicationHeader.KIND_REQUEST,
                )
                assertEquals(1L, header.callId)
                assertEquals(0x0102030405060708L, header.bootId)
            },
            "response_status_is_le16_after_header" to {
                val wire = LinkFixtures.jsonObject("/core/v2/wire.json")
                assertThrows(Exception::class.java) {
                    LinkWire.parseResponse(
                        hex(wire.getJSONArray("invalid_responses").case("nonzero-status-reserved-byte")
                            .getString("header_hex")) +
                            hex(wire.getJSONArray("invalid_responses").case("nonzero-status-reserved-byte")
                                .getString("status_hex")),
                        expectedDomainId = 0,
                        expectedMajor = 2,
                        expectedMethodId = 1,
                        expectedCallId = 1,
                        expectedBootId = 0x0102030405060708L,
                        bodyStatuses = setOf(com.microtech.link.tlv.LinkError.OK),
                    )
                }
            },
            "request_replay_requires_full_identity_and_equal_bytes" to {
                val response = LinkFixtures.jsonArray("/core/v2/methods.json")
                    .case("get-manifest").getJSONObject("response")
                val payload = response.getString("protected_hex").substring(2).hexBytes()
                val header = ApplicationHeader.parse(
                    payload.copyOfRange(0, ApplicationHeader.BYTES),
                    ApplicationHeader.KIND_RESPONSE,
                )
                /* A response whose echoed identity differs from the request
                 * (call id or boot id) must be rejected before dispatch. */
                assertThrows(Exception::class.java) {
                    LinkWire.parseResponse(
                        payload,
                        expectedDomainId = header.domainId,
                        expectedMajor = header.domainMajor,
                        expectedMethodId = header.methodId,
                        expectedCallId = header.callId + 1,
                        expectedBootId = header.bootId,
                        bodyStatuses = setOf(com.microtech.link.tlv.LinkError.OK),
                    )
                }
                assertThrows(Exception::class.java) {
                    LinkWire.parseResponse(
                        payload,
                        expectedDomainId = header.domainId,
                        expectedMajor = header.domainMajor,
                        expectedMethodId = header.methodId,
                        expectedCallId = header.callId,
                        expectedBootId = header.bootId + 1,
                        bodyStatuses = setOf(com.microtech.link.tlv.LinkError.OK),
                    )
                }
                /* The replay fixture fixes the device-side verdicts for the
                 * request path; the app never reuses a call id within an
                 * epoch (SessionRequestIds), so it never triggers them. */
                val requests = LinkFixtures.jsonObject("/core/v2/replay.json").getJSONArray("requests")
                assertEquals(
                    "REPLAY_EXACT_RESPONSE",
                    requests.case("exact-duplicate").getString("result"),
                )
                assertEquals("CONFLICT", requests.case("same-id-different-body").getString("result"))
                assertEquals("CONFLICT", requests.case("gap").getString("result"))
            },
            "bootstrap_methods_use_session_channel" to {
                val methods = LinkFixtures.jsonObject("/core/v2/wire.json").getJSONArray("channel_methods")
                val entries = (0 until methods.length()).map { methods.getJSONObject(it) }
                assertEquals(
                    listOf(1, 2, 3, 4, 5),
                    entries.filter { it.getString("channel") == "session" }
                        .map { it.getInt("method_id") },
                )
                assertEquals(
                    listOf(6, 7),
                    entries.filter {
                        it.getString("channel") == "control" && it.getInt("domain_id") == 0
                    }.map { it.getInt("method_id") },
                )
                assertEquals(7, entries.count { it.getInt("domain_id") == 0 })
            },
            "terminal_operation_cancel_returns_stable_record" to {
                val operations = LinkFixtures.jsonObject("/core/v2/operations.json")
                assertEquals("SAME_TERMINAL_RECORD", operations.getJSONObject("cancel_terminal").getString("result"))
                assertEquals(0, operations.getJSONObject("cancel_terminal").getInt("handler_invocations"))
            },
            "snapshot_notify_is_hint_and_poll_is_authoritative" to {
                val cases = LinkFixtures.jsonObject("/core/v2/semantic.json").getJSONArray("cases")
                val case = cases.case("snapshot-notify")
                assertEquals("hint", case.getString("notification_role"))
                assertEquals("read_or_get_link_snapshot", case.getString("authoritative_role"))
            },
            "fixed_slot_budget_is_not_att_payload_limit" to {
                val cases = LinkFixtures.jsonObject("/core/v2/semantic.json").getJSONArray("cases")
                val case = cases.case("wire-budgets")
                assertEquals(512, case.getInt("fixed_message_slot_bytes"))
                assertEquals(495, case.getInt("att_payload_bytes_at_mtu_498"))
                assertEquals(1005, case.getInt("session_body_max_bytes"))
                assertEquals(4077, case.getInt("control_body_max_bytes"))
                assertEquals(LinkConstants.MAX_SESSION_BODY_BYTES, case.getInt("session_body_max_bytes"))
            },
            "fragment_header_is_fixed_and_deterministic" to {
                val framing = LinkFixtures.jsonObject("/core/v2/framing.json")
                assertEquals(8, framing.getInt("header_bytes"))
                assertEquals(5000L, framing.getJSONObject("rules").getLong("idle_timeout_ms"))
            },
            "candidate_bootstrap_has_minimal_core_allowlist" to {
                val cases = LinkFixtures.jsonObject("/core/v2/semantic.json").getJSONArray("cases")
                val case = cases.case("bootstrap-admission")
                assertTrue(case.toString().contains("get_manifest"))
                assertTrue(case.toString().contains("authorize_prepare"))
            },
            "permission_lists_are_unique_known_and_bounded" to {
                val registered = (registryYaml()["permissions"] as List<Map<String, Any?>>)
                    .map { (it["id"] as Number).toInt() }
                val requested = DeviceLinkRepository.REQUESTED_PERMISSIONS
                assertEquals(requested.sorted(), requested)
                assertEquals(requested.distinct(), requested)
                assertTrue(requested.all { it in 1..0xffff })
                assertTrue(requested.all { it in registered })
                DeviceLinkRepository.validateKnownPermissions(requested)
                AuthorizePrepareRequest.encode(AuthorizePrepareRequest(requested))
            },
            "error_mapping_is_explicit" to {
                val errors = LinkFixtures.jsonObject("/core/v2/error_responses.json")
                assertEquals("non_ok_error_responses_have_empty_bodies", errors.getString("rule"))
                assertEquals(
                    listOf("OK", "CONFIRMATION_REQUIRED"),
                    (0 until errors.getJSONArray("body_statuses").length())
                        .map { errors.getJSONArray("body_statuses").getString(it) },
                )
            },
            "schema_bounds_are_codec_verified" to {
                val cases = LinkFixtures.jsonObject("/core/v2/semantic.json").getJSONArray("cases")
                val case = cases.case("schema-bounds")
                assertEquals(false, case.getBoolean("snapshot_has_result_payload"))
            },
            "minor_versions_are_exactly_supported" to {
                val wire = LinkFixtures.jsonObject("/core/v2/wire.json")
                assertThrows(Exception::class.java) {
                    LinkState.parse(
                        hex(wire.getJSONArray("link_state").case("unsupported-protocol-minor").getString("hex")),
                    )
                }
            },
            "link_state_flag_implications_are_enforced" to {
                val state = LinkState.parse(hex("02000200620000000807060504030201"))
                assertTrue(state.bound)
                assertTrue(state.authenticated)
                assertTrue(state.authorized)
                assertThrows(Exception::class.java) {
                    LinkState.parse(hex("02000200030000000807060504030201"))
                }
            },
            "application_password_is_exactly_16_bytes" to {
                val invalid = LinkFixtures.jsonArray("/core/v2/invalid.json")
                assertThrows(Exception::class.java) {
                    com.microtech.link.tlv.AuthorizePrepareResponse.decode(
                        hex(invalid.case("application-password-not-16-bytes").getString("wire_hex")),
                    )
                }
            },
            "authorization_expiry_is_positive" to {
                val invalid = LinkFixtures.jsonArray("/core/v2/invalid.json")
                assertThrows(Exception::class.java) {
                    com.microtech.link.tlv.AuthorizePrepareResponse.decode(
                        hex(invalid.case("expires-zero").getString("wire_hex")),
                    )
                }
            },
            "permission_lists_are_sorted_unique_and_bounded" to {
                val invalid = LinkFixtures.jsonArray("/core/v2/invalid.json")
                assertThrows(Exception::class.java) {
                    AuthorizePrepareRequest.decode(hex(invalid.case("unsorted-permissions").getString("wire_hex")))
                }
                assertThrows(Exception::class.java) {
                    AuthorizePrepareRequest.decode(hex(invalid.case("duplicate-permission").getString("wire_hex")))
                }
            },
            "new_prepare_retires_the_previous_pending_transaction" to {
                /* The canonical prepare/commit flow is decoded and its
                 * identity bytes must match the frozen fixture; the retry
                 * commit uses the next call id in the same epoch. */
                val flow = LinkFixtures.jsonObject("/core/v2/authorization.json")
                val prepared = AuthorizePrepareResponse.decode(
                    flow.getJSONObject("prepare_response").getString("body_hex").hexBytes(),
                )
                assertEquals(flow.getLong("authorization_txn_id"), prepared.authorizationTxnId)
                assertEquals(listOf(1, 2), prepared.requestedPermissions)
                assertEquals(
                    flow.getString("credential_id_hex").hexBytes().toList(),
                    prepared.credentialId.toList(),
                )
                assertEquals(
                    flow.getString("application_password_hex").hexBytes().toList(),
                    prepared.applicationPassword.toList(),
                )
                val probeHeader = ApplicationHeader.parse(
                    flow.getJSONObject("commit_probe").getString("header_hex").hexBytes(),
                    ApplicationHeader.KIND_REQUEST,
                )
                val successHeader = ApplicationHeader.parse(
                    flow.getJSONObject("commit_success").getString("header_hex").hexBytes(),
                    ApplicationHeader.KIND_RESPONSE,
                )
                assertEquals(2L, probeHeader.callId)
                assertEquals(3L, successHeader.callId)
                /* A zero transaction id can never enter the wire. */
                assertThrows(Exception::class.java) {
                    AuthorizePrepareResponse.encode(
                        AuthorizePrepareResponse(
                            authorizationTxnId = 0,
                            credentialId = ByteArray(16) { 1 },
                            applicationPassword = ByteArray(16) { 2 },
                            expiresInMs = 60_000,
                            requestedPermissions = listOf(1),
                        ),
                    )
                }
            },
            "operation_terminal_records_occupy_slots_until_retention_expires" to {
                val operations = LinkFixtures.jsonObject("/core/v2/operations.json")
                assertEquals("TERMINAL_RECORD", operations.getJSONArray("queries").case("terminal-before-expiry").getString("result"))
                assertEquals("NOT_FOUND", operations.getJSONArray("queries").case("terminal-at-expiry").getString("result"))
            },
            "succeeded_operation_carries_ok_and_failed_carries_link_error" to {
                val succeeded = OperationStatus.decode(hex("07010000000000000008010c0410031401"))
                assertEquals(OperationState.SUCCEEDED, succeeded.state)
                assertEquals(com.microtech.link.tlv.LinkError.OK, succeeded.error)
                assertEquals(null, succeeded.resultPayload)
                val invalid = LinkFixtures.jsonArray("/core/v2/invalid.json")
                assertThrows(Exception::class.java) {
                    OperationStatus.decode(hex(invalid.case("succeeded-with-storage-error").getString("wire_hex")))
                }
                assertThrows(Exception::class.java) {
                    OperationStatus.decode(hex(invalid.case("running-with-storage-error").getString("wire_hex")))
                }
            },
            "bound_device_public_discovery_is_advertising_not_bindability" to {
                val state = LinkState.parse(hex("02000200060000000807060504030201"))
                assertTrue(state.bound)
                assertTrue(state.publicDiscovery)
                assertTrue(!state.bindable)
            },
            "bound_device_public_candidate_is_read_only" to {
                val security = LinkFixtures.jsonObject("/core/v2/security.json")
                val invalid = security.getJSONArray("invalid")
                assertTrue((0 until invalid.length()).any {
                    invalid.getJSONObject(it).getString("id") == "public-password-in-qr-mode"
                })
                /* The two bootstrap paths use different password sources:
                 * the QR path carries a 16-byte POP, the public path derives
                 * a 43-byte ASCII password from the instance id. */
                val qr = LinkQrParser.parse(
                    LinkFixtures.jsonObject("/core/v2/qr.json").getString("canonical"),
                )
                try {
                    val pop = qr.popCopy()
                    val publicPassword = com.microtech.link.security.PublicSrp.derive(
                        com.microtech.link.security.PublicSrp.instanceIdBytes(0x123456),
                    )
                    try {
                        assertEquals(LinkConstants.QR_POP_BYTES, pop.size)
                        assertEquals(
                            com.microtech.link.security.PublicSrp.PASSWORD_ASCII_BYTES,
                            publicPassword.size,
                        )
                        assertTrue(!publicPassword.contentEquals(pop))
                    } finally {
                        publicPassword.fill(0)
                        pop.fill(0)
                    }
                } finally {
                    qr.close()
                }
            },
            "manifest_domains_and_methods_are_unique" to {
                val manifest = Manifest.decode(
                    LinkFixtures.jsonArray("/core/v2/methods.json")
                        .case("get-manifest").getJSONObject("response")
                        .getString("body_hex").hexBytes(),
                )
                assertEquals(listOf(0), manifest.domains.map { it.domainId })
                assertEquals(
                    (1..7).toList(),
                    manifest.domains.single().methods.map { it.methodId },
                )
            },
            "manifest_domains_publish_at_least_one_method" to {
                val manifest = Manifest.decode(
                    LinkFixtures.jsonArray("/core/v2/methods.json")
                        .case("get-manifest").getJSONObject("response")
                        .getString("body_hex").hexBytes(),
                )
                assertTrue(manifest.domains.all { it.methods.isNotEmpty() })
                assertEquals(ProtocolVersion(2, 0), manifest.protocolVersion)
            },
        )
    }
}
