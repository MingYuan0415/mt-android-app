**English** | [简体中文](README_ZH.md)

# Android BLE transport

[V1BleTransport](V1BleTransport.kt) implements the [v1 transport interface](../v1/V1Transport.kt) over Android BLE. The [session](../../session/README.md) decides which device to use.

## Interface and ownership

Discovery matches the complete advertised service UUID. Connect owns GATT discovery, MTU negotiation, CCCD setup and bond observation. An early MTU callback records the value; initial subscription starts once the current profile is ready. Android handles Numeric Comparison. The app can initiate public bonding once per connection generation. Vendor systems may expose pairing through a notification. A stale bond requires user action in system settings.

## Concurrency and failure

A mutex serializes operations. Callback handling checks the active GATT and identity. Connection and resubscription normally have 20 seconds and commands have 12 seconds. Initial subscription, resubscription, authentication retries, command writes and responses use the same remaining 120-second budget during pairing. Each command attempt checks the current system bond. A delayed broadcast still records a pairing change. Only a connection without a prior bond can initiate bonding. Confirmed removal requires user action; a failed state read stops the write without claiming removal. [TransportEventHub](TransportEventHub.kt) coalesces Wi-Fi status per connection and reports bounded queue overflow through disconnection. Disconnect retires the connection. Close releases transport resources.

## Test boundary

DeviceLinkV1Test covers profile validation, event delivery, pairing deadlines and overflow. Actual GATT timing, bond security and vendor UI require [hardware evidence](../../../../../../../../doc/hardware-validation.md).
