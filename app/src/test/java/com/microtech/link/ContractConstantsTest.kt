package com.microtech.link

import com.microtech.link.security.Security2
import com.microtech.link.tlv.LinkError
import com.microtech.link.wire.ApplicationHeader
import com.microtech.link.wire.LinkState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.yaml.snakeyaml.Yaml
import java.util.UUID

/**
 * Sources every expected value from the pinned contract checkout at test
 * runtime (`profiles/device-link/v2/profile.yaml`, `schemas/core/v2.yaml`,
 * `registry/permissions.yaml`) instead of duplicating literals, so a contract
 * drift is caught without hand-synchronizing this file.
 */
class ContractConstantsTest {

    // region contract documents

    private val profile = yaml("/device-link/v2/profile.yaml")

    private val coreSchema = yaml("/core/v2.yaml")

    private val permissionsRegistry = yaml("/permissions.yaml")

    private fun yaml(path: String): Map<String, Any?> =
        Yaml().load(checkNotNull(ContractConstantsTest::class.java.getResource(path)) {
            "contract resource missing: $path"
        }.readText()) as Map<String, Any?>

    private fun valueAt(vararg keys: String): Any? {
        var current: Any? = profile
        for (key in keys) {
            current = (current as? Map<*, *>)?.get(key)
                ?: error("profile path ${keys.joinToString(".")} missing at '$key'")
        }
        return current
    }

    private fun intAt(vararg keys: String): Int = (valueAt(*keys) as Number).toInt()

    private fun longAt(vararg keys: String): Long = (valueAt(*keys) as Number).toLong()

    private fun stringAt(vararg keys: String): String = valueAt(*keys) as String

    @Suppress("UNCHECKED_CAST")
    private fun mapAt(vararg keys: String): Map<String, Any?> =
        valueAt(*keys) as Map<String, Any?>

    // endregion

    @Test
    fun appConstantsMatchPinnedProfile() {
        assertEquals(intAt("profile_version", "major"), LinkConstants.PROFILE_MAJOR)
        assertEquals(intAt("profile_version", "minor"), LinkConstants.PROFILE_MINOR)

        assertEquals(intAt("qr", "discriminator_bytes"), LinkConstants.QR_DISCRIMINATOR_BYTES)
        assertEquals(intAt("qr", "discriminator_base64url_chars"), LinkConstants.QR_DISCRIMINATOR_BASE64URL_CHARS)
        assertEquals(intAt("qr", "pop_bytes"), LinkConstants.QR_POP_BYTES)
        assertEquals(intAt("qr", "pop_base64url_chars"), LinkConstants.QR_POP_BASE64URL_CHARS)
        assertEquals(longAt("qr", "expires_in_ms"), LinkConstants.QR_EXPIRES_IN_MS)
        assertEquals(stringAt("qr_version"), LinkConstants.QR_VERSION)

        assertEquals(intAt("advertising", "version"), LinkConstants.ADVERTISING_VERSION)
        assertEquals(stringAt("advertising", "short_name"), LinkConstants.SHORT_NAME)
        assertEquals(intAt("advertising", "service_data_bytes"), LinkConstants.SERVICE_DATA_BYTES)
        assertEquals(intAt("advertising", "identifier_bytes"), LinkConstants.IDENTIFIER_BYTES)
        assertEquals(
            intAt("advertising", "identifier_modes", "public_discovery"),
            LinkConstants.SERVICE_DATA_FLAG_PUBLIC_DISCOVERY,
        )
        assertEquals(
            intAt("advertising", "identifier_modes", "bindable_qr"),
            LinkConstants.SERVICE_DATA_FLAG_BINDABLE,
        )
        assertEquals(UUID.fromString(stringAt("advertising", "service_uuid")), LinkConstants.SERVICE_UUID)

        assertEquals(intAt("wire", "framing", "version"), LinkConstants.FRAMING_VERSION)
        assertEquals(intAt("wire", "framing", "header_bytes"), LinkConstants.FRAMING_HEADER_BYTES)
        assertEquals(intAt("wire", "framing", "flags", "START"), LinkConstants.FLAG_START)
        assertEquals(intAt("wire", "framing", "flags", "END"), LinkConstants.FLAG_END)
        assertEquals(
            intAt("wire", "framing", "flags", "START") or intAt("wire", "framing", "flags", "END"),
            LinkConstants.FLAG_MASK,
        )

        assertEquals(intAt("wire", "application_header_bytes"), LinkConstants.APPLICATION_HEADER_BYTES)
        assertEquals(intAt("wire", "response_status_bytes"), LinkConstants.RESPONSE_STATUS_BYTES)
        assertEquals(
            intAt("wire", "transport_types", "handshake"),
            LinkConstants.TRANSPORT_HANDSHAKE,
        )
        assertEquals(
            intAt("wire", "transport_types", "protected"),
            LinkConstants.TRANSPORT_ENCRYPTED,
        )
        assertEquals(
            listOf(5, 6),
            (valueAt("wire", "recovery_methods") as List<*>).map { (it as Number).toInt() },
        )
        assertEquals(
            listOf(
                ApplicationHeader.RECOVERY_METHOD_GET_AUTHORIZATION,
                ApplicationHeader.RECOVERY_METHOD_GET_OPERATION,
            ),
            ApplicationHeader.RECOVERY_METHODS.toList().sorted(),
        )
        assertEquals(
            intAt("wire", "application_header_layout", "reserved_meta_mask"),
            ApplicationHeader.META_RESERVED_BIT,
        )

        assertEquals(intAt("gatt", "preferred_att_mtu"), LinkConstants.PREFERRED_ATT_MTU)
        assertEquals(intAt("gatt", "public_link_state_bytes"), LinkConstants.PUBLIC_LINK_STATE_BYTES)
        val characteristics = (valueAt("gatt", "services") as List<Map<String, Any?>>)
            .single { it["name"] == "device_link" }["characteristics"] as List<Map<String, Any?>>
        fun characteristicUuid(name: String): UUID =
            UUID.fromString(characteristics.single { it["name"] == name }["uuid"] as String)
        assertEquals(characteristicUuid("link_state"), LinkConstants.LINK_STATE_UUID)
        assertEquals(characteristicUuid("session_rx"), LinkConstants.SESSION_RX_UUID)
        assertEquals(characteristicUuid("session_tx"), LinkConstants.SESSION_TX_UUID)
        assertEquals(characteristicUuid("control_rx"), LinkConstants.CONTROL_RX_UUID)
        assertEquals(characteristicUuid("control_tx"), LinkConstants.CONTROL_TX_UUID)

        assertEquals(intAt("limits", "fixed_message_slot_bytes"), LinkConstants.FIXED_MESSAGE_SLOT_BYTES)
        assertEquals(intAt("limits", "maximum_session_message_bytes"), LinkConstants.MAX_SESSION_MESSAGE_BYTES)
        assertEquals(intAt("limits", "maximum_control_message_bytes"), LinkConstants.MAX_CONTROL_MESSAGE_BYTES)
        assertEquals(intAt("limits", "maximum_domain_payload_bytes"), LinkConstants.MAX_DOMAIN_PAYLOAD_BYTES)
        assertEquals(intAt("limits", "maximum_operations"), LinkConstants.OPERATION_SLOTS)
        assertEquals(intAt("limits", "maximum_permissions"), LinkConstants.MAX_PERMISSIONS)
        assertEquals(longAt("limits", "reassembly_idle_ms"), LinkConstants.REASSEMBLY_IDLE_MS)
        assertEquals(longAt("limits", "indication_confirmation_ms"), LinkConstants.INDICATION_CONFIRM_MS)
        assertEquals(longAt("limits", "operation_terminal_retention_ms"), LinkConstants.OPERATION_TERMINAL_RETENTION_MS)

        assertEquals(stringAt("security", "srp", "username"), LinkConstants.SECURITY_USERNAME)
        assertEquals(intAt("security", "protocomm_security_version"), LinkConstants.PROTOCOMM_SECURITY_VERSION)
        assertEquals(intAt("security", "protocomm_security_patch_version"), LinkConstants.PROTOCOMM_SECURITY_PATCH_VERSION)
        assertEquals(intAt("security", "maximum_bonds"), LinkConstants.MAXIMUM_BONDS)

        val channels = mapAt("channels")
        assertEquals(
            (channels.getValue("session") as Map<String, Any?>)["core_methods"],
            (listOf(
                LinkConstants.METHOD_GET_MANIFEST,
                LinkConstants.METHOD_GET_LINK_SNAPSHOT,
                LinkConstants.METHOD_AUTHORIZE_PREPARE,
                LinkConstants.METHOD_AUTHORIZE_COMMIT,
                LinkConstants.METHOD_GET_AUTHORIZATION,
            )),
        )
        assertEquals(
            (channels.getValue("control") as Map<String, Any?>)["core_methods"],
            listOf(LinkConstants.METHOD_GET_OPERATION, LinkConstants.METHOD_CANCEL_OPERATION),
        )
    }

    @Test
    fun wireLayoutMatchesPinnedProfile() {
        assertEquals(stringAt("wire", "field_key"), "(field_id << 2) | wire_type")
        assertEquals(intAt("wire", "wire_types", "unsigned"), com.microtech.link.tlv.TlvWire.UNSIGNED)
        assertEquals(intAt("wire", "wire_types", "signed"), com.microtech.link.tlv.TlvWire.SIGNED)
        assertEquals(
            intAt("wire", "wire_types", "length_delimited"),
            com.microtech.link.tlv.TlvWire.LENGTH_DELIMITED,
        )
        assertEquals(intAt("wire", "wire_types", "fixed64"), com.microtech.link.tlv.TlvWire.FIXED64)
        assertEquals(intAt("wire", "maximum_nesting_depth"), com.microtech.link.tlv.TlvCodec.MAX_NESTING_DEPTH)
        assertEquals("skip", stringAt("wire", "unknown_fields"))
        assertEquals("ascending", stringAt("wire", "field_order"))

        /* ATT budget chain: MTU 498 -> write value 495 -> fragment payload 487. */
        assertEquals(intAt("gatt", "preferred_att_mtu") - 3, LinkConstants.writeValueBytes(LinkConstants.PREFERRED_ATT_MTU))
        assertEquals(
            intAt("wire", "att_payload_bytes"),
            LinkConstants.writeValueBytes(LinkConstants.PREFERRED_ATT_MTU),
        )
        assertEquals(
            LinkConstants.writeValueBytes(LinkConstants.PREFERRED_ATT_MTU) -
                LinkConstants.FRAMING_HEADER_BYTES,
            LinkConstants.framingPayloadBytes(LinkConstants.PREFERRED_ATT_MTU),
        )

        /* Session/control body budgets (docs/core/v2/framing.md). */
        assertEquals(
            LinkConstants.MAX_SESSION_MESSAGE_BYTES - 1 - LinkConstants.APPLICATION_HEADER_BYTES -
                LinkConstants.RESPONSE_STATUS_BYTES,
            LinkConstants.MAX_SESSION_BODY_BYTES,
        )
        assertEquals(
            LinkConstants.MAX_CONTROL_MESSAGE_BYTES - 1 - LinkConstants.APPLICATION_HEADER_BYTES -
                LinkConstants.RESPONSE_STATUS_BYTES,
            LinkConstants.MAX_CONTROL_BODY_BYTES,
        )
    }

    @Test
    fun appConstantsMatchPinnedLinkState() {
        assertEquals(intAt("link_state", "bytes"), LinkState.BYTES)
        assertEquals(intAt("link_state", "protocol_major"), LinkState.PROTOCOL_MAJOR)
        assertEquals(intAt("link_state", "fields", "protocol_minor", "value"), LinkState.PROTOCOL_MINOR)
        assertEquals(intAt("link_state", "profile_major"), LinkState.PROFILE_MAJOR)
        assertEquals(intAt("link_state", "fields", "profile_minor", "value"), LinkState.PROFILE_MINOR)
        val flags = mapAt("link_state", "flags")
        assertEquals(flags["BINDABLE"], LinkState.FLAG_BINDABLE)
        assertEquals(flags["BOUND"], LinkState.FLAG_BOUND)
        assertEquals(flags["PUBLIC_DISCOVERY"], LinkState.FLAG_PUBLIC_DISCOVERY)
        assertEquals(flags["BLUETOOTH_ENABLED"], LinkState.FLAG_BLUETOOTH_ENABLED)
        assertEquals(flags["TRANSITIONING"], LinkState.FLAG_TRANSITIONING)
        assertEquals(flags["AUTHENTICATED"], LinkState.FLAG_AUTHENTICATED)
        assertEquals(flags["AUTHORIZED"], LinkState.FLAG_AUTHORIZED)
        assertEquals(flags["ERROR"], LinkState.FLAG_ERROR)
        assertEquals(intAt("link_state", "reserved_flags_mask"), LinkState.FLAG_RESERVED_MASK)
        assertEquals(intAt("link_state", "boot_id", "bytes"), LinkState.BOOT_ID_BYTES)
        assertEquals(intAt("link_state", "boot_id", "offset"), LinkState.BOOT_ID_OFFSET)
    }

    @Test
    fun coreMethodDescriptorsMatchPinnedSchema() {
        val methods = coreSchema["methods"] as List<Map<String, Any?>>
        val coreNames = listOf(
            "get_manifest" to LinkConstants.METHOD_GET_MANIFEST,
            "get_link_snapshot" to LinkConstants.METHOD_GET_LINK_SNAPSHOT,
            "authorize_prepare" to LinkConstants.METHOD_AUTHORIZE_PREPARE,
            "authorize_commit" to LinkConstants.METHOD_AUTHORIZE_COMMIT,
            "get_authorization" to LinkConstants.METHOD_GET_AUTHORIZATION,
            "get_operation" to LinkConstants.METHOD_GET_OPERATION,
            "cancel_operation" to LinkConstants.METHOD_CANCEL_OPERATION,
        )
        for ((name, expectedId) in coreNames) {
            val method = methods.single { it["name"] == name }
            assertEquals(expectedId, (method["id"] as Number).toInt())
        }
        val linkErrorValues = ((coreSchema["enums"] as Map<String, Any?>)
            .getValue("LinkError") as Map<String, Any?>)["values"] as Map<String, Any?>
        assertEquals(LinkError.values().map { it.name }.sorted(), linkErrorValues.keys.sorted())
        assertEquals(16, linkErrorValues.size)
        for (error in LinkError.values()) {
            assertEquals(
                "${error.name} value",
                error.value.toLong(),
                (linkErrorValues[error.name] as Number).toLong(),
            )
        }
    }

    @Test
    fun sessionCipherKeySizeIsUnified() {
        /* The manifest field, the shared constant, and the Security 2 session
         * cipher must all agree (docs/core/v2/security.md). */
        val securityFields = ((coreSchema["messages"] as Map<String, Any?>)
            .getValue("SecurityRequirements") as Map<String, Any?>)["fields"] as List<Map<String, Any?>>
        val keyField = securityFields.single { it["name"] == "encryption_key_bytes" }
        assertEquals(32, keyField["max_value"])
        assertEquals(32, LinkConstants.SECURITY_ENCRYPTION_KEY_BYTES)
        assertEquals(LinkConstants.SECURITY_ENCRYPTION_KEY_BYTES, Security2.AES_KEY_BYTES)
    }

    @Test
    fun permissionConstantsMatchPinnedRegistry() {
        val permissions = permissionsRegistry["permissions"] as List<Map<String, Any?>>
        val registered = permissions.associate { it["name"] as String to (it["id"] as Number).toInt() }
        assertEquals(registered["core.read"], LinkConstants.PERMISSION_CORE_READ)
        assertEquals(registered["core.bind"], LinkConstants.PERMISSION_CORE_BIND)
        assertEquals(registered["core.operate"], LinkConstants.PERMISSION_CORE_OPERATE)
        assertEquals(registered["wifi.read"], LinkConstants.PERMISSION_WIFI_READ)
        assertEquals(registered["wifi.scan"], LinkConstants.PERMISSION_WIFI_SCAN)
        assertEquals(registered["wifi.write"], LinkConstants.PERMISSION_WIFI_WRITE)

        /* Requested baseline is a strict subset of the registry and sorted. */
        val requested = com.microtech.link.DeviceLinkRepository.REQUESTED_PERMISSIONS
        assertTrue(requested.all { it in registered.values })
        assertEquals(requested.sorted(), requested)
    }

    @Test
    fun statusMatricesMatchPinnedSchemas() {
        /* The method-specific allowed_statuses maps must equal the pinned
         * schemas exactly. The INTERNAL escape hatch (operations.md) is
         * handled separately by the callers and is deliberately NOT part of
         * these maps. The Core map keeps OK (it is only consulted for non-OK
         * responses, mirroring the schema); the Wi-Fi map stores the non-OK
         * statuses only. */
        assertEquals(
            statusMatrix(coreSchema["methods"] as List<Map<String, Any?>>),
            com.microtech.link.DeviceLinkRepository.CORE_ALLOWED_STATUSES,
        )
        assertEquals(
            statusMatrix(
                yaml("/domains/wifi/v1.yaml")["methods"] as List<Map<String, Any?>>,
                dropOk = true,
            ),
            com.microtech.link.wifi.WifiClient.WIFI_ALLOWED_STATUSES,
        )
    }

    private fun statusMatrix(
        methods: List<Map<String, Any?>>,
        dropOk: Boolean = false,
    ): Map<Int, Set<LinkError>> =
        methods.associate { method ->
            (method["id"] as Number).toInt() to
                (method["allowed_statuses"] as List<*>)
                    .map { LinkError.valueOf(it as String) }
                    .filter { !dropOk || it != LinkError.OK }
                    .toSet()
        }
}
