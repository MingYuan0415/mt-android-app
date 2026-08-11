package com.microtech.link

import java.util.UUID

object LinkConstants {
    const val PROTOCOL_MAJOR = 1
    const val PROTOCOL_MINOR = 0
    const val PROFILE_MAJOR = 1
    const val PROFILE_MINOR = 0

    const val ADVERTISING_VERSION = 1
    const val SHORT_NAME = "MT"
    const val DISCRIMINATOR_BYTES = 3
    const val SERVICE_DATA_AD_TYPE = 0x21
    const val SHORT_NAME_AD_TYPE = 0x08
    const val FLAGS_AD_TYPE = 0x01
    const val PRIMARY_PACKET_MAX_BYTES = 31
    const val SERVICE_DATA_PAYLOAD_BYTES = 5

    const val FRAMING_VERSION = 1
    const val FRAMING_HEADER_BYTES = 8
    const val FLAG_START = 0x01
    const val FLAG_END = 0x02
    const val FLAG_MASK = FLAG_START or FLAG_END

    const val SESSION_TRANSPORT_HANDSHAKE = 0x00
    const val SESSION_TRANSPORT_ENCRYPTED = 0x01

    const val PUBLIC_LINK_FLAG_BINDABLE = 0x01
    const val PUBLIC_LINK_FLAG_BOUND = 0x02
    const val PUBLIC_LINK_FLAG_MASK = PUBLIC_LINK_FLAG_BINDABLE or PUBLIC_LINK_FLAG_BOUND
    const val PUBLIC_LINK_STATE_MAX_BYTES = 20

    const val PREFERRED_ATT_MTU = 498
    const val DEFAULT_ATT_MTU = 23
    const val REASSEMBLY_IDLE_MS = 5_000L
    const val INDICATION_CONFIRM_MS = 2_000L
    const val MAX_SESSION_MESSAGE_BYTES = 1_024
    const val MAX_CONTROL_RX_REASSEMBLY_BYTES = 4_096

    const val QR_VERSION = "link-v1"
    const val QR_POP_BYTES = 16
    const val QR_DISCRIMINATOR_BYTES = 3
    const val QR_MAX_PAYLOAD_BYTES = 1_024
    const val QR_EXPIRES_IN_MS_MAX = 3_600_000L

    const val SECURITY_USERNAME = "microtech"
    const val PROTOCOMM_SECURITY_VERSION = 2
    const val PROTOCOMM_SECURITY_PATCH_VERSION = 1
    const val SECURITY_ENCRYPTION_KEY_BYTES = 16
    const val MAXIMUM_BONDS = 1

    val SERVICE_UUID: UUID = UUID.fromString("3e203192-b4bb-4e59-a28a-3d1157854ea3")
    val LINK_STATE_UUID: UUID = UUID.fromString("a4781f24-dc6b-44eb-864f-23a8a4ef82b5")
    val SESSION_RX_UUID: UUID = UUID.fromString("4801e643-cb4c-4dd8-b85c-e6e0fccdf0a2")
    val SESSION_TX_UUID: UUID = UUID.fromString("2be85710-beac-402c-83a1-ec5fd2af052a")
    val CONTROL_RX_UUID: UUID = UUID.fromString("81a14662-669d-4772-8e0c-fb3d403d13c8")
    val CONTROL_TX_UUID: UUID = UUID.fromString("11735ac7-1e40-4a9c-b562-b8f64c03883a")
    val TRANSFER_SERVICE_UUID: UUID = UUID.fromString("2b837278-c4ef-426e-9fa0-4e32880ac31c")
    val TRANSFER_RX_UUID: UUID = UUID.fromString("f3598d4d-e9ff-471e-97ac-76728628f0a1")
    val TRANSFER_TX_UUID: UUID = UUID.fromString("a99aa0f1-7dd0-46de-a17d-a619efb2c595")
    val TRANSFER_STATE_UUID: UUID = UUID.fromString("ec4125f1-16d5-4a02-96ba-b7efb894d49b")
    val CLIENT_CONFIGURATION_UUID: UUID =
        UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    fun writeValueBytes(attMtu: Int): Int = attMtu - 3

    fun framingPayloadBytes(attMtu: Int): Int =
        (writeValueBytes(attMtu) - FRAMING_HEADER_BYTES).coerceAtLeast(0)
}
