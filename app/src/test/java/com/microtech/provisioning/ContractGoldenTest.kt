package com.microtech.provisioning

import com.microtech.provisioning.contract.v1.ProvisioningRequest
import com.microtech.provisioning.contract.v1.ProvisioningEvent
import com.microtech.provisioning.contract.v1.WifiCredentials
import com.microtech.provisioning.contract.v1.WifiSecurity
import com.microtech.provisioning.contract.v1.WifiState
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Test

class ContractGoldenTest {
    @Test
    fun parsesCanonicalRequestAndCredentialBytes() {
        val fixtures = JSONArray(
            requireNotNull(javaClass.getResource("/protobuf/golden-v1.json"))
                .readText(Charsets.UTF_8),
        )
        val request = ProvisioningRequest.parseFrom(fixtures.getJSONObject(0).getString("hex").hexBytes())
        assertEquals(1, request.requestId)
        assertEquals(1, request.protocolMajor)
        assertEquals(ProvisioningRequest.BodyCase.GET_CAPABILITIES, request.bodyCase)

        val credentials = WifiCredentials.parseFrom(
            fixtures.getJSONObject(1).getString("hex").hexBytes(),
        )
        assertEquals("MT-Test", credentials.ssid.toStringUtf8())
        assertEquals("password1", credentials.password.toStringUtf8())
        assertEquals(WifiSecurity.WIFI_SECURITY_PERSONAL, credentials.security)

        val event = ProvisioningEvent.parseFrom(
            fixtures.getJSONObject(2).getString("hex").hexBytes(),
        )
        assertEquals(1, event.generation)
        assertEquals(WifiState.WIFI_STATE_CONNECTED, event.snapshot.state)
    }

    private fun String.hexBytes(): ByteArray = chunked(2)
        .map { it.toInt(16).toByte() }
        .toByteArray()
}
