package com.microtech.link

import com.microtech.link.contract.v1.PublicLinkState
import com.microtech.link.wire.LinkWire
import java.util.Base64
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ContractConstantsTest {
    @Test
    fun appConstantsMatchPinnedProfileAndLimits() {
        val profile = LinkFixtures.jsonObject("/profile/device-link-consistency-v1.json")
        val limits = LinkFixtures.jsonObject("/link-limits-v1.json")

        profile.getJSONObject("profile_version").also {
            assertEquals(it.getInt("major"), LinkConstants.PROFILE_MAJOR)
            assertEquals(it.getInt("minor"), LinkConstants.PROFILE_MINOR)
        }
        assertEquals(profile.getInt("preferred_att_mtu"), LinkConstants.PREFERRED_ATT_MTU)
        profile.getJSONObject("framing").also {
            assertEquals(it.getInt("version"), LinkConstants.FRAMING_VERSION)
            assertEquals(it.getInt("header_bytes"), LinkConstants.FRAMING_HEADER_BYTES)
            assertEquals(it.getInt("maximum_control_message_bytes"), LinkConstants.MAX_CONTROL_RX_REASSEMBLY_BYTES)
            assertEquals(it.getInt("maximum_session_message_bytes"), LinkConstants.MAX_SESSION_MESSAGE_BYTES)
        }
        profile.getJSONObject("session_transport").also {
            assertEquals(it.getInt("type_bytes"), java.lang.Byte.BYTES)
            assertEquals(it.getInt("handshake_type"), LinkConstants.SESSION_TRANSPORT_HANDSHAKE)
            assertEquals(it.getInt("encrypted_type"), LinkConstants.SESSION_TRANSPORT_ENCRYPTED)
        }
        profile.getJSONObject("qr").also {
            assertEquals(it.getString("version"), LinkConstants.QR_VERSION)
            assertEquals(it.getString("short_name"), LinkConstants.SHORT_NAME)
            assertEquals(it.getInt("pop_bytes"), LinkConstants.QR_POP_BYTES)
            assertEquals(it.getInt("discriminator_bytes"), LinkConstants.QR_DISCRIMINATOR_BYTES)
            assertEquals(it.getLong("expires_in_ms_max"), LinkConstants.QR_EXPIRES_IN_MS_MAX)
        }
        profile.getJSONObject("security").also {
            assertEquals(it.getInt("encryption_key_bytes"), LinkConstants.SECURITY_ENCRYPTION_KEY_BYTES)
            assertEquals(it.getInt("maximum_bonds"), LinkConstants.MAXIMUM_BONDS)
            assertEquals(it.getInt("protocomm_security_version"), LinkConstants.PROTOCOMM_SECURITY_VERSION)
            assertEquals(
                it.getInt("protocomm_security_patch_version"),
                LinkConstants.PROTOCOMM_SECURITY_PATCH_VERSION,
            )
        }
        profile.getJSONObject("timeouts").also {
            assertEquals(it.getLong("reassembly_idle_ms"), LinkConstants.REASSEMBLY_IDLE_MS)
            assertEquals(it.getLong("indication_confirm_ms"), LinkConstants.INDICATION_CONFIRM_MS)
        }
        profile.getJSONObject("advertising").also {
            assertEquals(it.getInt("version"), LinkConstants.ADVERTISING_VERSION)
            assertEquals(it.getString("short_name"), LinkConstants.SHORT_NAME)
            assertEquals(
                it.getJSONObject("flags").getInt("bindable"),
                LinkConstants.PUBLIC_LINK_FLAG_BINDABLE,
            )
            it.getJSONObject("service_data").also { serviceData ->
                assertEquals(
                    UUID.fromString(serviceData.getString("uuid")),
                    LinkConstants.SERVICE_UUID,
                )
                assertEquals(
                    serviceData.getInt("discriminator_bytes"),
                    LinkConstants.DISCRIMINATOR_BYTES,
                )
            }
        }

        val services = profile.getJSONArray("services")
        assertService(
            services.service("device_link"),
            LinkConstants.SERVICE_UUID,
            mapOf(
                "link_state" to LinkConstants.LINK_STATE_UUID,
                "session_rx" to LinkConstants.SESSION_RX_UUID,
                "session_tx" to LinkConstants.SESSION_TX_UUID,
                "control_rx" to LinkConstants.CONTROL_RX_UUID,
                "control_tx" to LinkConstants.CONTROL_TX_UUID,
            ),
        )
        assertService(
            services.service("transfer"),
            LinkConstants.TRANSFER_SERVICE_UUID,
            mapOf(
                "transfer_rx" to LinkConstants.TRANSFER_RX_UUID,
                "transfer_tx" to LinkConstants.TRANSFER_TX_UUID,
                "transfer_state" to LinkConstants.TRANSFER_STATE_UUID,
            ),
        )

        assertEquals(limits.getLong("reassembly_idle_timeout_ms"), LinkConstants.REASSEMBLY_IDLE_MS)
        assertEquals(limits.getLong("indication_confirm_timeout_ms"), LinkConstants.INDICATION_CONFIRM_MS)
        assertEquals(limits.getInt("public_link_state_max_bytes"), LinkConstants.PUBLIC_LINK_STATE_MAX_BYTES)
        assertPublicLinkStateLimits(limits)
        limits.getJSONObject("advertising").also { advertising ->
            assertEquals(advertising.getInt("version"), LinkConstants.ADVERTISING_VERSION)
            assertEquals(advertising.getInt("max_payload_bytes"), LinkConstants.PRIMARY_PACKET_MAX_BYTES)
            assertEquals(advertising.getInt("service_data_ad_type"), LinkConstants.SERVICE_DATA_AD_TYPE)
            assertEquals(advertising.getInt("service_uuid_bytes"), java.lang.Long.BYTES * 2)
            assertEquals(advertising.getInt("discriminator_bytes"), LinkConstants.DISCRIMINATOR_BYTES)
            assertEquals(
                1 + 1 + advertising.getInt("discriminator_bytes"),
                LinkConstants.SERVICE_DATA_PAYLOAD_BYTES,
            )
        }
        limits.getJSONObject("session_transport").also { transport ->
            assertEquals(transport.getInt("type_bytes"), java.lang.Byte.BYTES)
            assertEquals(transport.getInt("handshake_type"), LinkConstants.SESSION_TRANSPORT_HANDSHAKE)
            assertEquals(transport.getInt("encrypted_type"), LinkConstants.SESSION_TRANSPORT_ENCRYPTED)
        }
        assertEquals(
            limits.getJSONObject("framing").getInt("maximum_control_message_bytes"),
            LinkConstants.MAX_CONTROL_RX_REASSEMBLY_BYTES,
        )
        assertEquals(
            limits.getJSONObject("framing").getInt("maximum_session_message_bytes"),
            LinkConstants.MAX_SESSION_MESSAGE_BYTES,
        )
        limits.getJSONObject("qr").also { qr ->
            assertEquals(qr.getString("version"), LinkConstants.QR_VERSION)
            assertEquals(qr.getString("short_name"), LinkConstants.SHORT_NAME)
            assertEquals(qr.getInt("pop_bytes"), LinkConstants.QR_POP_BYTES)
            assertEquals(qr.getInt("pop_chars"), unpaddedBase64UrlChars(LinkConstants.QR_POP_BYTES))
            assertEquals(qr.getInt("discriminator_bytes"), LinkConstants.QR_DISCRIMINATOR_BYTES)
            assertEquals(
                qr.getInt("discriminator_chars"),
                unpaddedBase64UrlChars(LinkConstants.QR_DISCRIMINATOR_BYTES),
            )
            assertEquals(qr.getLong("expires_in_ms_max"), LinkConstants.QR_EXPIRES_IN_MS_MAX)
        }
    }

    private fun assertPublicLinkStateLimits(limits: JSONObject) {
        val maxVersion = limits.getInt("public_link_state_max_version")
        val maxState = basePublicLinkState()
            .setProtocolMajor(maxVersion)
            .setProtocolMinor(maxVersion)
            .setProfileMajor(maxVersion)
            .setProfileMinor(maxVersion)
            .build()
        LinkWire.validatePublicLinkState(maxState)

        val overflow = maxVersion + 1
        listOf(
            basePublicLinkState().setProtocolMajor(overflow).build(),
            basePublicLinkState().setProtocolMinor(overflow).build(),
            basePublicLinkState().setProfileMajor(overflow).build(),
            basePublicLinkState().setProfileMinor(overflow).build(),
        ).forEach { state ->
            assertThrows(LinkException.Protocol::class.java) {
                LinkWire.validatePublicLinkState(state)
            }
        }

        val documentedFlags = limits.getJSONArray("public_link_state_valid_flags").intValues()
        val implementedFlags = (0..LinkConstants.PUBLIC_LINK_FLAG_MASK)
            .filterTo(linkedSetOf()) { it and LinkConstants.PUBLIC_LINK_FLAG_MASK.inv() == 0 }
        assertEquals(documentedFlags, implementedFlags)
        documentedFlags.forEach { flags ->
            LinkWire.validatePublicLinkState(basePublicLinkState().setStateFlags(flags).build())
        }
        val firstInvalidFlag = generateSequence(0) { it + 1 }.first { it !in documentedFlags }
        assertThrows(LinkException.Protocol::class.java) {
            LinkWire.validatePublicLinkState(
                basePublicLinkState().setStateFlags(firstInvalidFlag).build(),
            )
        }
    }

    private fun basePublicLinkState(): PublicLinkState.Builder =
        PublicLinkState.newBuilder().setBootId(1)

    private fun unpaddedBase64UrlChars(bytes: Int): Int =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(bytes)).length

    private fun assertService(
        service: JSONObject,
        expectedUuid: UUID,
        expectedCharacteristics: Map<String, UUID>,
    ) {
        assertEquals(expectedUuid, UUID.fromString(service.getString("uuid")))
        val characteristics = service.getJSONArray("characteristics")
        assertEquals(expectedCharacteristics.keys, characteristics.names())
        expectedCharacteristics.forEach { (name, uuid) ->
            assertEquals(uuid, UUID.fromString(characteristics.named(name).getString("uuid")))
        }
    }

    private fun JSONArray.service(name: String): JSONObject = named(name)

    private fun JSONArray.named(name: String): JSONObject =
        (0 until length()).map(::getJSONObject).single { it.getString("name") == name }

    private fun JSONArray.names(): Set<String> =
        (0 until length()).mapTo(linkedSetOf()) { getJSONObject(it).getString("name") }

    private fun JSONArray.intValues(): Set<Int> =
        (0 until length()).mapTo(linkedSetOf()) { getInt(it) }
}
