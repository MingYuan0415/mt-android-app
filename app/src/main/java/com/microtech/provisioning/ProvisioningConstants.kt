package com.microtech.provisioning

import java.util.UUID

object ProvisioningConstants {
    const val PROTOCOL_MAJOR = 1
    const val SECURITY_USERNAME = "microtech"
    const val PROTO_VERSION_ENDPOINT = "proto-ver"
    const val SESSION_ENDPOINT = "prov-session"
    const val BUSINESS_ENDPOINT = "mt-prov"
    const val EVENTS_ENDPOINT = "mt-events"
    const val MINIMUM_EVENT_MTU = 185
    const val MAXIMUM_EVENT_FRAME_BYTES = 160

    val SERVICE_UUID: UUID = UUID.fromString("d8f1c836-b47e-409f-8c21-73979e390e6b")
    val PROTO_VERSION_UUID: UUID = UUID.fromString("d8f1ff50-b47e-409f-8c21-73979e390e6b")
    val SESSION_UUID: UUID = UUID.fromString("d8f1ff51-b47e-409f-8c21-73979e390e6b")
    val BUSINESS_UUID: UUID = UUID.fromString("d8f1ff52-b47e-409f-8c21-73979e390e6b")
    val EVENTS_UUID: UUID = UUID.fromString("d8f1ff53-b47e-409f-8c21-73979e390e6b")
    val CLIENT_CONFIGURATION_UUID: UUID =
        UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
}
