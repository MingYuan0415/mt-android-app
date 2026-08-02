package com.microtech.provisioning

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ProvisioningBootstrapParserTest {
    @Test
    fun parsesValidBootstrap() {
        val bootstrap = ProvisioningBootstrapParser.parse(VALID_QR)
        assertEquals("MT-A1B2C3", bootstrap.deviceName)
        assertEquals("A1B2C3", bootstrap.deviceId)
        assertEquals("microtech", bootstrap.username)
        val proof = bootstrap.proofCopy()
        assertEquals("AAECAwQFBgcICQoLDA0ODw", proof.toString(Charsets.US_ASCII))
        proof.fill(0)
        bootstrap.close()
    }

    @Test
    fun rejectsMismatchedNameAndPaddedSecret() {
        assertThrows(IllegalArgumentException::class.java) {
            ProvisioningBootstrapParser.parse(VALID_QR.replace("MT-A1B2C3", "MT-FFFFFF"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ProvisioningBootstrapParser.parse(VALID_QR.replace("DA0ODw\"", "DA0ODw==\""))
        }
    }

    @Test
    fun rejectsEverySharedInvalidFixture() {
        val cases = JSONArray(
            requireNotNull(javaClass.getResource("/qr/invalid-v1.json"))
                .readText(Charsets.UTF_8),
        )
        for (index in 0 until cases.length()) {
            val fixture = cases.getJSONObject(index)
            val candidate = if (fixture.has("payload")) {
                fixture.get("payload")
            } else {
                JSONObject(VALID_QR).apply {
                    fixture.optJSONArray("remove")?.let { removals ->
                        for (removalIndex in 0 until removals.length()) {
                            remove(removals.getString(removalIndex))
                        }
                    }
                    fixture.optJSONObject("replace")?.let { replacements ->
                        for (key in replacements.keys()) put(key, replacements.get(key))
                    }
                }
            }
            assertThrows(IllegalArgumentException::class.java) {
                ProvisioningBootstrapParser.parse(candidate.toString())
            }
        }
    }

    companion object {
        const val VALID_QR =
            "{\"ver\":\"v1\",\"name\":\"MT-A1B2C3\",\"transport\":\"ble\"," +
                "\"security\":2,\"username\":\"microtech\"," +
                "\"pop\":\"AAECAwQFBgcICQoLDA0ODw\"," +
                "\"service\":\"d8f1c836-b47e-409f-8c21-73979e390e6b\"," +
                "\"device_id\":\"A1B2C3\"}"
    }
}
