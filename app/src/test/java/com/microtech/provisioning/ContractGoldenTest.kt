package com.microtech.provisioning

import com.google.protobuf.InvalidProtocolBufferException
import com.microtech.provisioning.contract.v1.Capabilities
import com.microtech.provisioning.contract.v1.Feature
import com.microtech.provisioning.contract.v1.ProvisioningRequest
import com.microtech.provisioning.contract.v1.ProvisioningEvent
import com.microtech.provisioning.contract.v1.WifiCredentials
import com.microtech.provisioning.contract.v1.WifiSecurity
import com.microtech.provisioning.contract.v1.WifiState
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ContractGoldenTest {
    @Test
    fun parsesCanonicalRequestAndCredentialBytes() {
        val fixtures = JSONArray(
            requireNotNull(javaClass.getResource("/protobuf/golden-v1.json"))
                .readText(Charsets.UTF_8),
        )
        val request = ProvisioningRequest.parseFrom(fixtures.fixture("get-capabilities-request").bytes())
        assertEquals(1, request.requestId)
        assertEquals(1, request.protocolMajor)
        assertEquals(ProvisioningRequest.BodyCase.GET_CAPABILITIES, request.bodyCase)

        val credentials = WifiCredentials.parseFrom(
            fixtures.fixture("personal-credentials").bytes(),
        )
        assertEquals("MT-Test", credentials.ssid.toStringUtf8())
        assertEquals("password1", credentials.password.toStringUtf8())
        assertEquals(WifiSecurity.WIFI_SECURITY_PERSONAL, credentials.security)

        val event = ProvisioningEvent.parseFrom(
            fixtures.fixture("connected-event").bytes(),
        )
        assertEquals(1, event.generation)
        assertEquals(WifiState.WIFI_STATE_CONNECTED, event.snapshot.state)
    }

    @Test
    fun coversCapabilitiesAndUnknownWireValues() {
        val fixtures = goldenFixtures()
        val capabilities = Capabilities.parseFrom(
            fixtures.fixture("capabilities-v1-no-events").bytes(),
        )
        assertEquals(1, capabilities.protocolVersion.major)
        assertEquals("A1B2C3", capabilities.deviceId)
        assertEquals(false, capabilities.featuresList.contains(Feature.FEATURE_ENCRYPTED_EVENTS))

        val unknownField = fixtures.fixture("unknown-field-roundtrip").bytes()
        assertArrayEquals(unknownField, ProvisioningRequest.parseFrom(unknownField).toByteArray())

        val unknownEnum = WifiCredentials.parseFrom(
            fixtures.fixture("unknown-enum-roundtrip").bytes(),
        )
        assertEquals(99, unknownEnum.securityValue)
        assertEquals(WifiSecurity.UNRECOGNIZED, unknownEnum.security)
    }

    @Test
    fun rejectsEveryMalformedSharedProtobufFixture() {
        val fixtures = JSONArray(
            requireNotNull(javaClass.getResource("/protobuf/invalid-v1.json"))
                .readText(Charsets.UTF_8),
        )
        for (index in 0 until fixtures.length()) {
            val fixture = fixtures.getJSONObject(index)
            assertThrows(InvalidProtocolBufferException::class.java) {
                when (fixture.getString("type")) {
                    "microtech.provisioning.v1.ProvisioningRequest" ->
                        ProvisioningRequest.parseFrom(fixture.bytes())
                    else -> error("Unsupported invalid fixture type")
                }
            }
        }
    }

    private fun goldenFixtures(): JSONArray = JSONArray(
        requireNotNull(javaClass.getResource("/protobuf/golden-v1.json"))
            .readText(Charsets.UTF_8),
    )

    private fun JSONArray.fixture(id: String) = (0 until length())
        .asSequence()
        .map(::getJSONObject)
        .first { it.getString("id") == id }

    private fun org.json.JSONObject.bytes(): ByteArray = getString("hex").hexBytes()

    private fun String.hexBytes(): ByteArray = chunked(2)
        .map { it.toInt(16).toByte() }
        .toByteArray()
}
