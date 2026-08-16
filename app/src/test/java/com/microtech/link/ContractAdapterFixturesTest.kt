package com.microtech.link

import com.microtech.link.tlv.LinkError
import com.microtech.link.tlv.OperationAccepted
import com.microtech.link.tlv.OperationState
import com.microtech.link.tlv.OperationStatus
import com.microtech.link.tlv.GetScanResultsRequest
import com.microtech.link.tlv.ScanResults
import com.microtech.link.tlv.SetAutoConnectRequest
import com.microtech.link.tlv.SetCredentialsRequest
import com.microtech.link.tlv.StartScanRequest
import com.microtech.link.tlv.WifiState
import com.microtech.link.tlv.WifiStatus
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Consumes the remaining App-facing contract fixtures that were not yet
 * driven behaviorally: the ESP-IDF Security 2 adapter boundary, the Wi-Fi v1
 * method/operation-result vectors, and the replay identity semantics.
 */
class ContractAdapterFixturesTest {

    private fun hex(value: String): ByteArray =
        value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun String.hexBytes(): ByteArray = hex(this)

    private fun org.json.JSONArray.case(id: String): JSONObject =
        (0 until length())
            .asSequence()
            .map(::getJSONObject)
            .first { it.getString("id") == id }

    @Test
    fun securityAdapterBoundaryMatchesThePinnedConstants() {
        val adapter = LinkFixtures.jsonObject("/core/v2/security_adapter.json")
        assertEquals("esp-idf-v6.0.2-protocomm-security2", adapter.getString("adapter"))
        assertEquals(LinkConstants.PROTOCOMM_SECURITY_VERSION, adapter.getInt("security_version"))
        assertEquals(LinkConstants.PROTOCOMM_SECURITY_PATCH_VERSION, adapter.getInt("security_patch_version"))

        val transport = adapter.getJSONObject("transport")
        assertEquals(LinkConstants.TRANSPORT_HANDSHAKE, transport.getInt("handshake"))
        assertEquals(LinkConstants.TRANSPORT_ENCRYPTED, transport.getInt("protected"))

        val timeouts = adapter.getJSONObject("timeouts_ms")
        assertEquals(
            LinkConstants.AUTHORIZATION_TXN_EXPIRES_IN_MS_MAX,
            timeouts.getLong("authorization_transaction"),
        )
        assertEquals(LinkConstants.REASSEMBLY_IDLE_MS, timeouts.getLong("fragment_idle"))
        assertEquals(LinkConstants.INDICATION_CONFIRM_MS, timeouts.getLong("indication_confirmation"))
    }

    @Test
    fun securityQrBootstrapUsesTheRawPopAsPassword() {
        val security = LinkFixtures.jsonObject("/core/v2/security.json")
        val qr = security.getJSONObject("qr_bootstrap")
        val pop = qr.getString("pop_hex").hexBytes()
        assertEquals(LinkConstants.QR_POP_BYTES, pop.size)
        assertArrayEquals(qr.getString("password_hex").hexBytes(), pop)
    }

    @Test
    fun wifiMethodVectorsRoundTripThroughTheCodec() {
        val methods = LinkFixtures.jsonArray("/domains/wifi/v1/methods.json")
        for (index in 0 until methods.length()) {
            val method = methods.getJSONObject(index)
            val request = method.getJSONObject("request")
            val response = method.getJSONObject("response")
            when (method.getInt("method_id")) {
                1 -> assertArrayEquals(
                    response.getString("body_hex").hexBytes(),
                    WifiStatus.encode(WifiStatus.decode(response.getString("body_hex").hexBytes())),
                )
                2 -> {
                    assertArrayEquals(
                        request.getString("body_hex").hexBytes(),
                        StartScanRequest.encode(StartScanRequest.decode(request.getString("body_hex").hexBytes())),
                    )
                    assertArrayEquals(
                        response.getString("body_hex").hexBytes(),
                        OperationAccepted.encode(OperationAccepted.decode(response.getString("body_hex").hexBytes())),
                    )
                }
                3 -> {
                    assertArrayEquals(
                        request.getString("body_hex").hexBytes(),
                        GetScanResultsRequest.encode(
                            GetScanResultsRequest.decode(request.getString("body_hex").hexBytes()),
                        ),
                    )
                    assertArrayEquals(
                        response.getString("body_hex").hexBytes(),
                        ScanResults.encode(ScanResults.decode(response.getString("body_hex").hexBytes())),
                    )
                }
                4 -> {
                    assertArrayEquals(
                        request.getString("body_hex").hexBytes(),
                        SetCredentialsRequest.encode(
                            SetCredentialsRequest.decode(request.getString("body_hex").hexBytes()),
                        ),
                    )
                    assertArrayEquals(
                        response.getString("body_hex").hexBytes(),
                        OperationAccepted.encode(OperationAccepted.decode(response.getString("body_hex").hexBytes())),
                    )
                }
                8 -> assertArrayEquals(
                    request.getString("body_hex").hexBytes(),
                    SetAutoConnectRequest.encode(
                        SetAutoConnectRequest.decode(request.getString("body_hex").hexBytes()),
                    ),
                )
                else -> assertArrayEquals(
                    response.getString("body_hex").hexBytes(),
                    OperationAccepted.encode(OperationAccepted.decode(response.getString("body_hex").hexBytes())),
                )
            }
        }
    }

    @Test
    fun wifiOperationResultVectorsCarryTheDeclaredPayloads() {
        val fixture = LinkFixtures.jsonObject("/domains/wifi/v1/operation_results.json")
        val cases = fixture.getJSONArray("cases")
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val status = OperationStatus.decode(case.getString("body_hex").hexBytes())
            assertEquals(case.getLong("operation_id"), status.operationId)
            assertEquals(LinkConstants.WIFI_DOMAIN_ID, status.domainId)
            assertEquals(case.getInt("method_id"), status.methodId)
            assertEquals(OperationState.SUCCEEDED, status.state)
            assertEquals(LinkError.OK, status.error)
            if (case.getInt("method_id") == 2) {
                /* start_scan declares core.v2.Empty: no result payload. */
                assertNull(status.resultPayload)
            } else {
                val payload = status.resultPayload ?: error("result payload missing")
                assertArrayEquals(case.getString("result_payload_hex").hexBytes(), payload)
                val wifi = WifiStatus.decode(payload)
                val expected = case.getJSONObject("result_value")
                assertEquals(expected.getLong("generation"), wifi.generation)
                assertEquals(WifiState.valueOf(expected.getString("state")), wifi.state)
            }
        }
        val errorCases = fixture.getJSONArray("error_cases")
        for (index in 0 until errorCases.length()) {
            val case = errorCases.getJSONObject(index)
            val status = OperationStatus.decode(case.getString("body_hex").hexBytes())
            assertEquals(OperationState.FAILED, status.state)
            assertEquals(LinkError.STORAGE, status.error)
            assertNull(status.resultPayload)
        }
    }

    @Test
    fun replayIdentityAllocatesContiguousCallIdsAndRestartsPerEpoch() {
        val replay = LinkFixtures.jsonObject("/core/v2/replay.json")
        val ids = SessionRequestIds()
        ids.reset()
        /* The fixture's dispatchable requests are call ids 1 and 2; the
         * app-side allocator must produce them contiguously. */
        assertEquals(1L, ids.nextOrNull())
        assertEquals(2L, ids.nextOrNull())
        assertEquals(replay.getJSONObject("identity").getLong("boot_id"), 72623859790382856L)

        /* A new Security 2 epoch restarts at 1. */
        ids.reset()
        assertEquals(
            replay.getJSONObject("epoch_restart").getLong("new_epoch_first_call_id"),
            ids.nextOrNull(),
        )
    }

    @Test
    fun wifiCredentialsSemanticRulesRejectInvalidVectors() {
        val invalid = LinkFixtures.jsonArray("/domains/wifi/v1/invalid.json")
        for (index in 0 until invalid.length()) {
            val case = invalid.getJSONObject(index)
            when (case.getString("type")) {
                "wifi.v1.WifiCredentials" -> assertTrue(
                    "case=${case.getString("id")}",
                    kotlin.runCatching {
                        com.microtech.link.tlv.WifiCredentials.decode(case.getString("wire_hex").hexBytes())
                    }.isFailure,
                )
                "wifi.v1.SetAutoConnectRequest" -> assertTrue(
                    "case=${case.getString("id")}",
                    kotlin.runCatching {
                        SetAutoConnectRequest.decode(case.getString("wire_hex").hexBytes())
                    }.isFailure,
                )
                else -> error("unhandled invalid vector type ${case.getString("type")}")
            }
        }
    }
}
