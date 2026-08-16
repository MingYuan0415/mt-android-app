package com.microtech.link

import java.util.UUID

object LinkConstants {
    const val PROTOCOL_MAJOR = 2
    const val PROTOCOL_MINOR = 0
    const val PROFILE_MAJOR = 2
    const val PROFILE_MINOR = 0

    const val ADVERTISING_VERSION = 2
    const val SHORT_NAME = "MT"
    const val SERVICE_DATA_BYTES = 5
    const val IDENTIFIER_BYTES = 3
    const val SERVICE_DATA_FLAG_PUBLIC_DISCOVERY = 0x00
    const val SERVICE_DATA_FLAG_BINDABLE = 0x01

    const val FRAMING_VERSION = 1
    const val FRAMING_HEADER_BYTES = 8
    const val FLAG_START = 0x01
    const val FLAG_END = 0x02
    const val FLAG_MASK = FLAG_START or FLAG_END

    const val TRANSPORT_HANDSHAKE = 0x00
    const val TRANSPORT_ENCRYPTED = 0x01

    const val APPLICATION_HEADER_BYTES = 16
    const val RESPONSE_STATUS_BYTES = 2

    const val PREFERRED_ATT_MTU = 498
    const val DEFAULT_ATT_MTU = 23
    const val REASSEMBLY_IDLE_MS = 5_000L
    const val INDICATION_CONFIRM_MS = 2_000L
    const val MAX_SESSION_MESSAGE_BYTES = 1_024
    const val MAX_CONTROL_MESSAGE_BYTES = 4_096
    const val MAX_SESSION_BODY_BYTES = MAX_SESSION_MESSAGE_BYTES - 1 - APPLICATION_HEADER_BYTES - RESPONSE_STATUS_BYTES
    const val MAX_CONTROL_BODY_BYTES = MAX_CONTROL_MESSAGE_BYTES - 1 - APPLICATION_HEADER_BYTES - RESPONSE_STATUS_BYTES
    const val MAX_DOMAIN_PAYLOAD_BYTES = 3_072

    /** Internal per-message memory budget (profile `limits.fixed_message_slot_bytes`). */
    const val FIXED_MESSAGE_SLOT_BYTES = 512

    /** Fixed 16-byte public link state (profile `gatt.public_link_state_bytes`). */
    const val PUBLIC_LINK_STATE_BYTES = 16

    const val QR_VERSION = "link-v2"
    const val QR_DISCRIMINATOR_BYTES = 3
    const val QR_DISCRIMINATOR_BASE64URL_CHARS = 4
    const val QR_POP_BYTES = 16
    const val QR_POP_BASE64URL_CHARS = 22
    /** Frozen QR `expires_in_ms` (profile `qr.expires_in_ms`); any other
     * value is rejected as non-canonical. */
    const val QR_EXPIRES_IN_MS = 120_000L
    const val QR_MAX_PAYLOAD_BYTES = 1_024

    const val SECURITY_USERNAME = "microtech"
    const val PROTOCOMM_SECURITY_VERSION = 2
    const val PROTOCOMM_SECURITY_PATCH_VERSION = 1
    /**
     * Protected session cipher key size in bytes (docs/core/v2/security.md):
     * AES-256-GCM with the first 32 bytes of the 64-byte SRP session-key
     * digest. This is also the frozen `SecurityRequirements.encryption_key_bytes`
     * manifest value; `Security2.AES_KEY_BYTES` must stay equal to it.
     */
    const val SECURITY_ENCRYPTION_KEY_BYTES = 32
    const val MAXIMUM_BONDS = 1

    const val AUTHORIZATION_TXN_EXPIRES_IN_MS_MAX = 120_000L

    const val OPERATION_SLOTS = 4
    const val OPERATION_TERMINAL_RETENTION_MS = 60_000L
    const val MAX_PERMISSIONS = 16

    const val CORE_DOMAIN_ID = 0
    const val CORE_DOMAIN_MAJOR = 2
    const val WIFI_DOMAIN_ID = 1
    const val WIFI_DOMAIN_MAJOR = 1

    const val METHOD_GET_MANIFEST = 1
    const val METHOD_GET_LINK_SNAPSHOT = 2
    const val METHOD_AUTHORIZE_PREPARE = 3
    const val METHOD_AUTHORIZE_COMMIT = 4
    const val METHOD_GET_AUTHORIZATION = 5
    const val METHOD_GET_OPERATION = 6
    const val METHOD_CANCEL_OPERATION = 7

    const val PERMISSION_CORE_READ = 0x0001
    const val PERMISSION_CORE_BIND = 0x0002
    const val PERMISSION_CORE_OPERATE = 0x0003
    const val PERMISSION_WIFI_READ = 0x0101
    const val PERMISSION_WIFI_SCAN = 0x0102
    const val PERMISSION_WIFI_WRITE = 0x0103

    val SERVICE_UUID: UUID = UUID.fromString("2c77e48c-c510-4230-8d05-63d036dc038b")
    val LINK_STATE_UUID: UUID = UUID.fromString("f91f51f0-b202-4f98-9114-a2003688cc35")
    val SESSION_RX_UUID: UUID = UUID.fromString("1bbfaedb-60f5-48fe-8319-ee48508febf4")
    val SESSION_TX_UUID: UUID = UUID.fromString("2cc65d38-571b-4f5a-83a2-c1a558693dec")
    val CONTROL_RX_UUID: UUID = UUID.fromString("29dfcc56-cd1d-4113-85db-5e26a3b46748")
    val CONTROL_TX_UUID: UUID = UUID.fromString("7c6ec06a-4f47-47a8-be90-b86431c84b79")
    val CLIENT_CONFIGURATION_UUID: UUID =
        UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    fun writeValueBytes(attMtu: Int): Int = attMtu - 3

    fun framingPayloadBytes(attMtu: Int): Int =
        (writeValueBytes(attMtu) - FRAMING_HEADER_BYTES).coerceAtLeast(0)
}
