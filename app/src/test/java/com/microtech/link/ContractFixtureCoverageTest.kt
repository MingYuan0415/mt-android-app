package com.microtech.link

import com.microtech.link.ble.GattOperationCoordinatorTest
import com.microtech.link.ble.ResponseChannelRoutingTest
import com.microtech.link.contract.v1.Envelope
import com.microtech.link.contract.v1.PublicLinkState
import com.microtech.link.contract.v1.Request
import com.microtech.link.contract.v1.Response
import com.microtech.link.contract.v1.Snapshot
import com.microtech.link.wire.LinkWire
import java.lang.reflect.InvocationTargetException
import java.util.Base64
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ContractFixtureCoverageTest {
    @Test
    fun everyGoldenVectorMatchesDocumentedFieldsAndCanonicalBytes() {
        val cases = LinkFixtures.jsonArray("/protobuf/link-golden-v1.json")
        assertEquals(EXPECTED_GOLDEN_IDS, cases.ids())
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val id = case.getString("id")
            assertJsonKeys(
                case,
                if (id == "unknown-field-roundtrip") {
                    setOf("id", "type", "hex", "json", "preserve_unknown")
                } else {
                    setOf("id", "type", "hex", "json")
                },
            )
            val bytes = case.getString("hex").hexBytes()
            val documented = case.getJSONObject("json")
            val canonical = when (case.getString("type")) {
                "microtech.link.v1.Envelope" -> Envelope.parseFrom(bytes).also {
                    assertEnvelopeGolden(id, it, documented, case)
                }.toByteArray()
                "microtech.link.v1.Response" -> Response.parseFrom(bytes).also {
                    assertResponseGolden(id, it, documented)
                }.toByteArray()
                "microtech.link.v1.Snapshot" -> Snapshot.parseFrom(bytes).also {
                    assertSnapshotGolden(id, it, documented)
                }.toByteArray()
                "microtech.link.v1.PublicLinkState" -> LinkWire.parsePublicLinkState(bytes).also {
                    assertPublicLinkStateGolden(id, it, documented)
                }.toByteArray()
                else -> throw AssertionError("unhandled golden type ${case.getString("type")}")
            }
            assertArrayEquals(id, bytes, canonical)
        }
    }

    @Test
    fun everyMalformedLinkVectorIsRejectedByItsConsumerParser() {
        val cases = LinkFixtures.jsonArray("/protobuf/link-invalid-v1.json")
        assertEquals(EXPECTED_INVALID_IDS, cases.ids())
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val type = case.getString("type")
            assertTrue(
                "malformed fixture ${case.getString("id")} has no consumer parser for $type",
                type in SUPPORTED_MALFORMED_TYPES,
            )
            val bytes = case.getString("hex").hexBytes()
            val failure = runCatching {
                when (type) {
                    "microtech.link.v1.Envelope" -> Envelope.parseFrom(bytes)
                    "microtech.link.v1.Response" -> Response.parseFrom(bytes)
                    "microtech.link.v1.Snapshot" -> Snapshot.parseFrom(bytes)
                    "microtech.link.v1.PublicLinkState" -> LinkWire.parsePublicLinkState(bytes)
                    else -> throw AssertionError("parser dispatch was not validated for $type")
                }
            }.exceptionOrNull()
            assertNotNull("malformed fixture ${case.getString("id")} was accepted", failure)
        }
    }

    @Test
    fun everySecuritySemanticCaseHasExecutedJvmEvidenceOrIsHardwarePending() {
        assertSemanticCoverage(
            path = "/semantic/device-link-security-v1.json",
            jvmEvidence = SECURITY_JVM_EVIDENCE,
            hardwareRequired = SECURITY_HARDWARE_REQUIRED,
        )
    }

    @Test
    fun everySessionTransportCaseHasExecutedJvmEvidenceOrIsHardwarePending() {
        assertSemanticCoverage(
            path = "/semantic/device-link-session-transport-v1.json",
            jvmEvidence = SESSION_JVM_EVIDENCE,
            hardwareRequired = SESSION_HARDWARE_REQUIRED,
        )
    }

    @Test
    fun shortCiphertextResponseClosesProtectedSession() = runTest {
        assertProtectedResponseRejected { response ->
            byteArrayOf(response.first()) + ByteArray(8)
        }
    }

    @Test
    fun failedAuthenticationTagClosesProtectedSession() = runTest {
        assertProtectedResponseRejected { response ->
            response.copyOf().also { mutated ->
                mutated[mutated.lastIndex] = (mutated.last().toInt() xor 0x01).toByte()
            }
        }
    }

    private fun assertSemanticCoverage(
        path: String,
        jvmEvidence: Map<String, JvmEvidence>,
        hardwareRequired: Set<String>,
    ) {
        val fixtureIds = LinkFixtures.jsonArray(path).ids()
        assertTrue("semantic evidence sets overlap", jvmEvidence.keys.intersect(hardwareRequired).isEmpty())
        assertEquals(fixtureIds, jvmEvidence.keys + hardwareRequired)
        jvmEvidence.forEach { (fixtureId, evidence) ->
            assertTrue("semantic fixture $fixtureId has no executable evidence", evidence.tests.isNotEmpty())
            evidence.tests.forEach { executeEvidence(fixtureId, it) }
        }
    }

    private fun executeEvidence(fixtureId: String, reference: TestReference) {
        val methods = reference.testClass.declaredMethods.filter { it.name == reference.methodName }
        assertEquals("semantic fixture $fixtureId has ambiguous evidence ${reference.label}", 1, methods.size)
        val method = methods.single()
        assertNotNull("semantic fixture $fixtureId evidence is not a JUnit test", method.getAnnotation(Test::class.java))
        try {
            method.invoke(reference.testClass.getDeclaredConstructor().newInstance())
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }
    }

    private suspend fun assertProtectedResponseRejected(mutate: (ByteArray) -> ByteArray) {
        val password = (0x20..0x2f).map { it.toByte() }.toByteArray()
        val device = FakeDeviceLinkDevice(password) { _, plaintext -> plaintext }
        val transport = FakeLinkTransport(device)
        val session = LinkSession(transport)
        try {
            session.bootstrap(password)
            transport.mutateNextResponse = mutate
            assertNotNull(
                "malformed protected response was accepted",
                runCatching { session.request(LinkChannel.SESSION, byteArrayOf(0x41)) }.exceptionOrNull(),
            )
            assertTrue(
                "failed protected response did not close the session",
                runCatching { session.request(LinkChannel.SESSION, byteArrayOf(0x42)) }
                    .exceptionOrNull() is LinkException.InvalidWire,
            )
        } finally {
            session.close()
            password.fill(0)
        }
    }

    private fun assertEnvelopeGolden(
        id: String,
        envelope: Envelope,
        documented: JSONObject,
        fixture: JSONObject,
    ) {
        when (id) {
            "capabilities-request", "unknown-field-roundtrip" -> {
                assertJsonKeys(documented, setOf("protocol_major", "boot_id", "request"))
                assertEquals(documented.getInt("protocol_major"), envelope.protocolMajor)
                assertEquals(documented.getString("boot_id").toLong(), envelope.bootId)
                assertEquals(Envelope.BodyCase.REQUEST, envelope.bodyCase)
                val requestJson = documented.getJSONObject("request")
                assertJsonKeys(requestJson, setOf("request_id", "get_capabilities"))
                assertJsonKeys(requestJson.getJSONObject("get_capabilities"), emptySet())
                assertEquals(requestJson.getString("request_id").toLong(), envelope.request.requestId)
                assertEquals(Request.BodyCase.GET_CAPABILITIES, envelope.request.bodyCase)
                if (id == "unknown-field-roundtrip") {
                    assertTrue("unknown-field fixture must require preservation", fixture.getBoolean("preserve_unknown"))
                }
            }
            "authorize-commit-request" -> {
                assertJsonKeys(documented, setOf("protocol_major", "boot_id", "request"))
                assertEquals(documented.getInt("protocol_major"), envelope.protocolMajor)
                assertEquals(documented.getString("boot_id").toLong(), envelope.bootId)
                assertEquals(Envelope.BodyCase.REQUEST, envelope.bodyCase)
                val requestJson = documented.getJSONObject("request")
                assertJsonKeys(requestJson, setOf("request_id", "authorize_commit"))
                assertEquals(requestJson.getString("request_id").toLong(), envelope.request.requestId)
                assertEquals(Request.BodyCase.AUTHORIZE_COMMIT, envelope.request.bodyCase)
                val commitJson = requestJson.getJSONObject("authorize_commit")
                assertJsonKeys(commitJson, setOf("authorization_txn_id", "credential_id"))
                assertEquals(
                    commitJson.getString("authorization_txn_id").toLong(),
                    envelope.request.authorizeCommit.authorizationTxnId,
                )
                assertArrayEquals(
                    decodeBase64(commitJson.getString("credential_id")),
                    envelope.request.authorizeCommit.credentialId.toByteArray(),
                )
            }
            "get-authorization-request" -> {
                assertJsonKeys(documented, setOf("protocol_major", "boot_id", "flags", "request"))
                assertEquals(documented.getInt("protocol_major"), envelope.protocolMajor)
                assertEquals(documented.getString("boot_id").toLong(), envelope.bootId)
                assertEquals(documented.getJSONArray("flags").strings(), envelope.flagsList.map { it.name })
                assertEquals(Envelope.BodyCase.REQUEST, envelope.bodyCase)
                val requestJson = documented.getJSONObject("request")
                assertJsonKeys(requestJson, setOf("request_id", "get_authorization"))
                assertEquals(requestJson.getString("request_id").toLong(), envelope.request.requestId)
                assertEquals(Request.BodyCase.GET_AUTHORIZATION, envelope.request.bodyCase)
                val authorizationJson = requestJson.getJSONObject("get_authorization")
                assertJsonKeys(authorizationJson, setOf("credential_id"))
                assertArrayEquals(
                    decodeBase64(authorizationJson.getString("credential_id")),
                    envelope.request.getAuthorization.credentialId.toByteArray(),
                )
            }
            "transfer-start-control" -> {
                assertJsonKeys(documented, setOf("protocol_major", "boot_id", "transfer_control"))
                assertEquals(documented.getInt("protocol_major"), envelope.protocolMajor)
                assertEquals(documented.getString("boot_id").toLong(), envelope.bootId)
                assertEquals(Envelope.BodyCase.TRANSFER_CONTROL, envelope.bodyCase)
                val controlJson = documented.getJSONObject("transfer_control")
                assertJsonKeys(controlJson, setOf("transfer_id", "start"))
                assertEquals(controlJson.getString("transfer_id").toLong(), envelope.transferControl.transferId)
                val startJson = controlJson.getJSONObject("start")
                assertJsonKeys(startJson, setOf("type", "total_length", "sha256"))
                assertTrue(envelope.transferControl.hasStart())
                assertEquals(startJson.getString("type"), envelope.transferControl.start.type.name)
                assertEquals(startJson.getString("total_length").toLong(), envelope.transferControl.start.totalLength)
                assertArrayEquals(
                    decodeBase64(startJson.getString("sha256")),
                    envelope.transferControl.start.sha256.toByteArray(),
                )
            }
            else -> throw AssertionError("unhandled Envelope golden $id")
        }
    }

    private fun assertResponseGolden(id: String, response: Response, documented: JSONObject) {
        when (id) {
            "authorize-prepare-response" -> {
                assertJsonKeys(documented, setOf("request_id", "error", "authorization_prepare"))
                assertEquals(documented.getString("request_id").toLong(), response.requestId)
                assertEquals(documented.getString("error"), response.error.name)
                assertEquals(Response.BodyCase.AUTHORIZATION_PREPARE, response.bodyCase)
                val prepareJson = documented.getJSONObject("authorization_prepare")
                assertJsonKeys(
                    prepareJson,
                    setOf("authorization_txn_id", "credential_id", "application_password", "expires_in_ms"),
                )
                assertEquals(
                    prepareJson.getString("authorization_txn_id").toLong(),
                    response.authorizationPrepare.authorizationTxnId,
                )
                assertArrayEquals(
                    decodeBase64(prepareJson.getString("credential_id")),
                    response.authorizationPrepare.credentialId.toByteArray(),
                )
                assertArrayEquals(
                    decodeBase64(prepareJson.getString("application_password")),
                    response.authorizationPrepare.applicationPassword.toByteArray(),
                )
                assertEquals(prepareJson.getInt("expires_in_ms"), response.authorizationPrepare.expiresInMs)
            }
            "get-authorization-response" -> {
                assertJsonKeys(documented, setOf("request_id", "error", "authorization_result"))
                assertEquals(documented.getString("request_id").toLong(), response.requestId)
                assertEquals(documented.getString("error"), response.error.name)
                assertEquals(Response.BodyCase.AUTHORIZATION_RESULT, response.bodyCase)
                val resultJson = documented.getJSONObject("authorization_result")
                assertJsonKeys(resultJson, setOf("credential_id", "device_authorization_id", "state"))
                assertArrayEquals(
                    decodeBase64(resultJson.getString("credential_id")),
                    response.authorizationResult.credentialId.toByteArray(),
                )
                assertArrayEquals(
                    decodeBase64(resultJson.getString("device_authorization_id")),
                    response.authorizationResult.deviceAuthorizationId.toByteArray(),
                )
                assertEquals(resultJson.getString("state"), response.authorizationResult.state.name)
            }
            "unknown-enum-response" -> {
                assertJsonKeys(documented, setOf("request_id", "error"))
                assertEquals(documented.getString("request_id").toLong(), response.requestId)
                assertEquals(documented.getInt("error"), response.errorValue)
            }
            else -> throw AssertionError("unhandled Response golden $id")
        }
    }

    private fun assertSnapshotGolden(id: String, snapshot: Snapshot, documented: JSONObject) {
        if (id != "link-snapshot") throw AssertionError("unhandled Snapshot golden $id")
        assertJsonKeys(documented, setOf("event_sequence", "link_state"))
        assertEquals(documented.getString("event_sequence").toLong(), snapshot.eventSequence)
        val stateJson = documented.getJSONObject("link_state")
        assertJsonKeys(
            stateJson,
            setOf(
                "boot_id",
                "binding_state",
                "authorization_state",
                "encrypted",
                "secure_connections_bond_verified",
                "identity_known",
            ),
        )
        assertEquals(stateJson.getString("boot_id").toLong(), snapshot.linkState.bootId)
        assertEquals(stateJson.getString("binding_state"), snapshot.linkState.bindingState.name)
        assertEquals(stateJson.getString("authorization_state"), snapshot.linkState.authorizationState.name)
        assertEquals(stateJson.getBoolean("encrypted"), snapshot.linkState.encrypted)
        assertEquals(
            stateJson.getBoolean("secure_connections_bond_verified"),
            snapshot.linkState.secureConnectionsBondVerified,
        )
        assertEquals(stateJson.getBoolean("identity_known"), snapshot.linkState.identityKnown)
    }

    private fun assertPublicLinkStateGolden(id: String, state: PublicLinkState, documented: JSONObject) {
        if (id != "public-link-state") throw AssertionError("unhandled PublicLinkState golden $id")
        assertJsonKeys(documented, setOf("protocol_major", "profile_major", "boot_id", "state_flags"))
        assertEquals(documented.getInt("protocol_major"), state.protocolMajor)
        assertEquals(documented.getInt("profile_major"), state.profileMajor)
        assertEquals(documented.getString("boot_id").toLong(), state.bootId)
        assertEquals(documented.getInt("state_flags"), state.stateFlags)
    }

    private fun assertJsonKeys(json: JSONObject, expected: Set<String>) {
        val actual = buildSet {
            val keys = json.keys()
            while (keys.hasNext()) add(keys.next())
        }
        assertEquals(expected, actual)
    }

    private fun JSONArray.ids(): Set<String> =
        (0 until length()).mapTo(linkedSetOf()) { getJSONObject(it).getString("id") }

    private fun JSONArray.strings(): List<String> =
        (0 until length()).map { getString(it) }

    private fun decodeBase64(value: String): ByteArray = Base64.getDecoder().decode(value)

    private companion object {
        val EXPECTED_GOLDEN_IDS = setOf(
            "capabilities-request",
            "authorize-prepare-response",
            "authorize-commit-request",
            "link-snapshot",
            "get-authorization-request",
            "get-authorization-response",
            "transfer-start-control",
            "unknown-field-roundtrip",
            "unknown-enum-response",
            "public-link-state",
        )
        val EXPECTED_INVALID_IDS = setOf(
            "truncated-fixed64",
            "truncated-submessage",
            "invalid-wire-type",
            "truncated-transfer-control",
        )
        val SUPPORTED_MALFORMED_TYPES = setOf(
            "microtech.link.v1.Envelope",
            "microtech.link.v1.Response",
            "microtech.link.v1.Snapshot",
            "microtech.link.v1.PublicLinkState",
        )
        val SECURITY_JVM_EVIDENCE = mapOf(
            "commit-response-lost-authenticated" to evidence(
                DeviceLinkRepositoryTest::class.java,
                "recoversLostCommitResponseViaLongTermHandshakeAndGetAuthorization",
            ),
            "lost-commit-response-query-recovers" to evidence(
                DeviceLinkRepositoryTest::class.java,
                "recoversLostCommitResponseViaLongTermHandshakeAndGetAuthorization",
            ),
            "get-authorization-wrong-credential-rejected" to evidence(
                DeviceLinkRepositoryTest::class.java,
                "recoveryWithReplacedCredentialClearsJournal",
            ),
            "wrong-app-credential-rejected" to evidence(
                DeviceLinkRepositoryTest::class.java,
                "recoveryWithWrongLongTermCredentialKeepsCommitUnknownForRetry",
            ),
            "late-callback-ignored" to evidence(
                GattOperationCoordinatorTest::class.java,
                "cancellationQuarantinesAndRejectsLateCallback",
            ),
            "indication-timeout-closes-session" to evidence(
                LinkSessionDiagnosticTest::class.java,
                "indicationFailureClosesProtectedSession",
            ),
            "ambiguous-mutation-queries-first" to evidence(
                DeviceLinkRepositoryTest::class.java,
                "recoversLostCommitResponseViaLongTermHandshakeAndGetAuthorization",
            ),
            "boot-id-resets-sequence" to evidence(
                DeviceLinkRepositoryTest::class.java,
                "snapshotEventSequenceResetOnBootChange",
            ),
        )
        val SECURITY_HARDWARE_REQUIRED = setOf(
            "prepare-without-commit-clears",
            "commit-nvs-failure-keeps-unbound",
            "prepare-refetch-same-transaction",
            "idempotent-authorize-commit",
            "bond-without-authorization-deleted",
            "authorization-without-bond-invalidated",
            "app-credential-lost-requires-rebind",
            "replacement-crash-unbound-not-dual",
            "local-revoke-journal-recoverable",
            "factory-reset-journal-recoverable",
            "unknown-peer-outside-window-rejected",
            "second-acl-rejected",
            "factory-reset-clears-all",
            "restored-cccd-not-authorizing",
            "sc-only-no-legacy",
            "identity-key-not-rpa",
            "event-gap-snapshot-recovery",
            "duplicate-request-id-conflict",
            "event-sequence-no-wrap",
            "snapshot-atomic-baseline",
        )
        val SESSION_JVM_EVIDENCE = mapOf(
            "handshake-before-ciphertext" to evidence(
                LinkSessionDiagnosticTest::class.java,
                "bootstrapCompletesAgainstFakeDevice",
            ),
            "short-ciphertext" to evidence(
                ContractFixtureCoverageTest::class.java,
                "shortCiphertextResponseClosesProtectedSession",
            ),
            "failed-tag-closes" to evidence(
                ContractFixtureCoverageTest::class.java,
                "failedAuthenticationTagClosesProtectedSession",
            ),
            "wrong-credential-rejected" to evidence(
                DeviceLinkRepositoryTest::class.java,
                "recoveryWithWrongLongTermCredentialKeepsCommitUnknownForRetry",
            ),
            "bound-verifier" to evidence(
                DeviceLinkRepositoryTest::class.java,
                "recoveryOfCommittedJournalBecomesReady",
            ),
            "bootstrap-verifier" to evidence(
                LinkSessionDiagnosticTest::class.java,
                "bootstrapWithQrPopPassword",
            ),
            "protected-response-routing" to evidence(
                test(LinkSessionDiagnosticTest::class.java, "protectedRequestRoundTripsAgainstFakeDevice"),
                test(ResponseChannelRoutingTest::class.java, "routesSessionByCharacteristicIdentity"),
            ),
            "get-capabilities-on-session-channel" to evidence(
                DeviceLinkRepositoryTest::class.java,
                "bindsWithConfirmationRetryAndBecomesReady",
            ),
            "get-authorization-recovery-query" to evidence(
                DeviceLinkRepositoryTest::class.java,
                "recoversLostCommitResponseViaLongTermHandshakeAndGetAuthorization",
            ),
        )
        val SESSION_HARDWARE_REQUIRED = setOf(
            "ciphertext-before-handshake",
            "handshake-on-control",
            "protected-on-control",
            "protected-on-control-unauthenticated",
            "unknown-type",
            "re-handshake-replaces",
            "malformed-handshake",
            "wrong-sec-version",
            "window-closed-no-verifier",
            "replacement-window-bound-peer",
            "authorize-prepare-on-control-rejected",
            "subscribe-events-unadvertised",
        )
    }
}

private data class TestReference(
    val testClass: Class<*>,
    val methodName: String,
) {
    val label: String = "${testClass.simpleName}.$methodName"
}

private data class JvmEvidence(val tests: List<TestReference>)

private fun test(testClass: Class<*>, methodName: String): TestReference =
    TestReference(testClass, methodName)

private fun evidence(testClass: Class<*>, methodName: String): JvmEvidence =
    JvmEvidence(listOf(test(testClass, methodName)))

private fun evidence(vararg tests: TestReference): JvmEvidence =
    JvmEvidence(tests.toList())
