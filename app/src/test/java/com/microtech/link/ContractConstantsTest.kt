package com.microtech.link

import com.microtech.link.wire.LinkState
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
class ContractConstantsTest {
    @Test
    fun appConstantsMatchPinnedWireFixture() {
        val wire = LinkFixtures.jsonObject("/core/v2/wire.json")

        wire.getJSONArray("link_state").let { cases ->
            val valid = (0 until cases.length()).map { cases.getJSONObject(it) }
                .single { it.getBoolean("valid") && it.getString("id") == "public-bound" }
            assertEquals(16, valid.getString("hex").length / 2)
        }

        wire.getJSONObject("qr").also { qr ->
            assertEquals(LinkConstants.QR_VERSION, qr.getString("ver"))
            assertEquals(LinkConstants.SHORT_NAME, qr.getString("name"))
            assertEquals(LinkConstants.SERVICE_UUID.toString(), qr.getString("service"))
            assertEquals(
                LinkConstants.QR_DISCRIMINATOR_BASE64URL_CHARS,
                qr.getString("discriminator").length,
            )
            assertEquals(
                LinkConstants.QR_POP_BASE64URL_CHARS,
                qr.getString("pop").length,
            )
            assertEquals(LinkConstants.QR_EXPIRES_IN_MS_MAX, qr.getLong("expires_in_ms"))
            assertEquals(LinkConstants.QR_DISCRIMINATOR_BYTES, qr.getString("discriminator_hex").length / 2)
            assertEquals(LinkConstants.QR_POP_BYTES, qr.getString("pop_hex").length / 2)
        }

        wire.getJSONObject("advertising").also { advertising ->
            val publicBytes = hexBytes(advertising.getString("public"))
            val bindableBytes = hexBytes(advertising.getString("bindable"))
            assertEquals(LinkConstants.SERVICE_DATA_BYTES, publicBytes.size)
            assertEquals(LinkConstants.SERVICE_DATA_BYTES, bindableBytes.size)
            assertEquals(LinkConstants.ADVERTISING_VERSION, publicBytes[0].toInt() and 0xff)
            assertEquals(LinkConstants.ADVERTISING_VERSION, bindableBytes[0].toInt() and 0xff)
            assertEquals(
                LinkConstants.SERVICE_DATA_FLAG_PUBLIC_DISCOVERY,
                publicBytes[1].toInt() and 0xff,
            )
            assertEquals(
                LinkConstants.SERVICE_DATA_FLAG_BINDABLE,
                bindableBytes[1].toInt() and 0xff,
            )
        }

        val linkErrors = wire.getJSONArray("link_errors")
        assertEquals(16, linkErrors.length())
        for (index in 0 until linkErrors.length()) {
            val entry = linkErrors.getJSONObject(index)
            assertEquals(
                com.microtech.link.tlv.LinkError.valueOf(entry.getString("name")).value,
                entry.getInt("value"),
            )
        }
    }

    @Test
    fun appConstantsMatchPinnedProfile() {
        assertEquals(2, LinkConstants.PROTOCOL_MAJOR)
        assertEquals(0, LinkConstants.PROTOCOL_MINOR)
        assertEquals(2, LinkConstants.PROFILE_MAJOR)
        assertEquals(0, LinkConstants.PROFILE_MINOR)
        assertEquals(2, LinkConstants.ADVERTISING_VERSION)
        assertEquals("link-v2", LinkConstants.QR_VERSION)
        assertEquals("MT", LinkConstants.SHORT_NAME)
        assertEquals(3, LinkConstants.QR_DISCRIMINATOR_BYTES)
        assertEquals(4, LinkConstants.QR_DISCRIMINATOR_BASE64URL_CHARS)
        assertEquals(16, LinkConstants.QR_POP_BYTES)
        assertEquals(22, LinkConstants.QR_POP_BASE64URL_CHARS)
        assertEquals(120_000L, LinkConstants.QR_EXPIRES_IN_MS_MAX)

        assertEquals(1, LinkConstants.FRAMING_VERSION)
        assertEquals(8, LinkConstants.FRAMING_HEADER_BYTES)
        assertEquals(0x01, LinkConstants.FLAG_START)
        assertEquals(0x02, LinkConstants.FLAG_END)
        assertEquals(0x00, LinkConstants.TRANSPORT_HANDSHAKE)
        assertEquals(0x01, LinkConstants.TRANSPORT_ENCRYPTED)
        assertEquals(16, LinkConstants.APPLICATION_HEADER_BYTES)
        assertEquals(2, LinkConstants.RESPONSE_STATUS_BYTES)

        assertEquals(498, LinkConstants.PREFERRED_ATT_MTU)
        assertEquals(1_024, LinkConstants.MAX_SESSION_MESSAGE_BYTES)
        assertEquals(4_096, LinkConstants.MAX_CONTROL_MESSAGE_BYTES)
        assertEquals(3_072, LinkConstants.MAX_DOMAIN_PAYLOAD_BYTES)
        assertEquals(5_000L, LinkConstants.REASSEMBLY_IDLE_MS)
        assertEquals(2_000L, LinkConstants.INDICATION_CONFIRM_MS)

        assertEquals("microtech", LinkConstants.SECURITY_USERNAME)
        assertEquals(2, LinkConstants.PROTOCOMM_SECURITY_VERSION)
        assertEquals(1, LinkConstants.PROTOCOMM_SECURITY_PATCH_VERSION)
        assertEquals(16, LinkConstants.SECURITY_ENCRYPTION_KEY_BYTES)
        assertEquals(1, LinkConstants.MAXIMUM_BONDS)

        assertEquals(4, LinkConstants.OPERATION_SLOTS)
        assertEquals(60_000L, LinkConstants.OPERATION_TERMINAL_RETENTION_MS)

        assertEquals(0, LinkConstants.CORE_DOMAIN_ID)
        assertEquals(2, LinkConstants.CORE_DOMAIN_MAJOR)
        assertEquals(1, LinkConstants.WIFI_DOMAIN_ID)
        assertEquals(1, LinkConstants.WIFI_DOMAIN_MAJOR)

        assertEquals(UUID.fromString("2c77e48c-c510-4230-8d05-63d036dc038b"), LinkConstants.SERVICE_UUID)
        assertEquals(UUID.fromString("f91f51f0-b202-4f98-9114-a2003688cc35"), LinkConstants.LINK_STATE_UUID)
        assertEquals(UUID.fromString("1bbfaedb-60f5-48fe-8319-ee48508febf4"), LinkConstants.SESSION_RX_UUID)
        assertEquals(UUID.fromString("2cc65d38-571b-4f5a-83a2-c1a558693dec"), LinkConstants.SESSION_TX_UUID)
        assertEquals(UUID.fromString("29dfcc56-cd1d-4113-85db-5e26a3b46748"), LinkConstants.CONTROL_RX_UUID)
        assertEquals(UUID.fromString("7c6ec06a-4f47-47a8-be90-b86431c84b79"), LinkConstants.CONTROL_TX_UUID)

        assertEquals(1, LinkConstants.METHOD_GET_MANIFEST)
        assertEquals(2, LinkConstants.METHOD_GET_LINK_SNAPSHOT)
        assertEquals(3, LinkConstants.METHOD_AUTHORIZE_PREPARE)
        assertEquals(4, LinkConstants.METHOD_AUTHORIZE_COMMIT)
        assertEquals(5, LinkConstants.METHOD_GET_AUTHORIZATION)
        assertEquals(6, LinkConstants.METHOD_GET_OPERATION)
        assertEquals(7, LinkConstants.METHOD_CANCEL_OPERATION)
    }

    @Test
    fun appConstantsMatchPinnedLinkState() {
        assertEquals(16, LinkState.BYTES)
        assertEquals(2, LinkState.PROTOCOL_MAJOR)
        assertEquals(0, LinkState.PROTOCOL_MINOR)
        assertEquals(2, LinkState.PROFILE_MAJOR)
        assertEquals(0, LinkState.PROFILE_MINOR)
        assertEquals(0x01, LinkState.FLAG_BINDABLE)
        assertEquals(0x02, LinkState.FLAG_BOUND)
        assertEquals(0x04, LinkState.FLAG_PUBLIC_DISCOVERY)
        assertEquals(0x08, LinkState.FLAG_BLUETOOTH_ENABLED)
        assertEquals(0x10, LinkState.FLAG_TRANSITIONING)
        assertEquals(0x20, LinkState.FLAG_AUTHENTICATED)
        assertEquals(0x40, LinkState.FLAG_AUTHORIZED)
        assertEquals(0x80, LinkState.FLAG_ERROR)
    }

    private fun hexBytes(hex: String): ByteArray =
        hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
