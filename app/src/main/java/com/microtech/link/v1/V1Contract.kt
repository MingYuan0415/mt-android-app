package com.microtech.link.v1

/** Constants frozen by contracts/device_link/protocol.yaml (device-link/v1). */
object V1Contract {
    const val PROTOCOL_MAJOR = 1
    const val PROTOCOL_MINOR = 1

    const val MIN_ATT_MTU = 23
    const val REQUIRED_ATT_MTU = 498
    const val MAX_ATT_VALUE_BYTES = 495
    const val REQUEST_HEADER_BYTES = 2
    const val RESPONSE_HEADER_BYTES = 3
    const val EVENT_HEADER_BYTES = 2
    const val EVENT_MARKER = 0xf0
    const val RESPONSE_OPCODE_MASK = 0x80
    const val APPLICATION_ERROR_OPCODE = 0x80
    const val RESERVED_OPCODE = 0x70
    const val REQUEST_ID_MIN = 1
    const val REQUEST_ID_MAX = 255

    const val MAX_SSID_BYTES = 32
    const val MIN_PERSONAL_PASSWORD_BYTES = 8
    const val MAX_PERSONAL_PASSWORD_BYTES = 63
    const val MAX_SCAN_NETWORKS = 5
    const val MAX_SCAN_EVENT_BYTES = 183
    const val MAX_GET_OPERATION_RESPONSE_BYTES = 186
    const val MAX_GET_INFO_RESPONSE_BYTES = 11

    const val SERVICE_UUID = "8f2a8c10-65f6-4f44-9c04-9c4c2f7b6a31"
    const val COMMAND_RX_UUID = "8f2a8c11-65f6-4f44-9c04-9c4c2f7b6a31"
    const val SERVER_TX_UUID = "8f2a8c12-65f6-4f44-9c04-9c4c2f7b6a31"

    const val ATT_INSUFFICIENT_AUTHENTICATION = 0x05
    const val ATT_INSUFFICIENT_ENCRYPTION = 0x0f
    const val ATT_CCCD_NOT_ENABLED = 0xfd
    const val ATT_TX_INDICATION_PENDING = 0xfe

    const val GET_INFO = 1
    const val GET_STATUS = 2
    const val SCAN = 3
    const val SET_CREDENTIALS = 4
    const val CONNECT = 5
    const val DISCONNECT = 6
    const val FORGET = 7
    const val GET_OPERATION = 8
    const val ACK_OPERATION = 9
    const val SET_WEATHER_LOCATION = 10
    const val CLEAR_WEATHER_LOCATION = 11

    const val WIFI_STATUS = 1
    const val SCAN_COMPLETE = 2
    const val OPERATION_COMPLETE = 3

    val ASYNC_COMMANDS = setOf(SCAN, SET_CREDENTIALS, CONNECT, DISCONNECT, FORGET)
}
