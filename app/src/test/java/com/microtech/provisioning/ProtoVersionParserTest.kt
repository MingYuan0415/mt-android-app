package com.microtech.provisioning

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtoVersionParserTest {
    @Test
    fun parsesBothSharedValidAdvertisements() {
        val fixtures = JSONObject(resourceText("/version/valid-v1.json"))

        val withoutEvents = ProtoVersionParser.parse(
            fixtures.getJSONObject("without_events").getJSONObject("payload").toString(),
        )
        val withEvents = ProtoVersionParser.parse(
            fixtures.getJSONObject("with_events").getJSONObject("payload").toString(),
        )

        assertEquals(false, withoutEvents.encryptedEvents)
        assertEquals(true, withEvents.encryptedEvents)
    }

    @Test
    fun rejectsEverySharedInvalidAdvertisementOrSignalCombination() {
        val fixtures = JSONArray(resourceText("/version/invalid-v1.json"))
        for (index in 0 until fixtures.length()) {
            val fixture = fixtures.getJSONObject(index)
            val rejected = runCatching {
                val advertisement = ProtoVersionParser.parse(
                    fixture.getJSONObject("payload").toString(),
                )
                val features = fixture.getJSONArray("features")
                val featureAdvertised = (0 until features.length())
                    .any { features.getString(it) == "FEATURE_ENCRYPTED_EVENTS" }
                resolveEncryptedEventsSupport(
                    featureAdvertised,
                    TransportDiscovery(
                        negotiatedMtu = 185,
                        encryptedEventsAdvertised = advertisement.encryptedEvents,
                        eventCharacteristicPresent = fixture.getBoolean("event_characteristic"),
                    ),
                )
            }.isFailure
            assertTrue(fixture.getString("id"), rejected)
        }
    }

    private fun resourceText(path: String): String =
        requireNotNull(javaClass.getResource(path)).readText(Charsets.UTF_8)
}
