**English** | [简体中文](README_ZH.md)

# Android BLE transport

[V1BleTransport](V1BleTransport.kt) implements the [v1 transport interface](../v1/V1Transport.kt) over Android BLE. The [session](../../session/README.md) decides which device to use.

## Interface and ownership

Discovery matches the complete advertised service UUID. Connect owns GATT discovery, MTU negotiation, CCCD setup and bond observation. Android handles Numeric Comparison. The app can initiate public bonding once per connection generation. Vendor systems may expose pairing through a notification. A stale bond requires user action in system settings.

## Concurrency and failure

A mutex serializes operations. Callback handling checks the active GATT and identity. The normal connection budget is 20 seconds. Pairing has a separate 120-second deadline. [TransportEventHub](TransportEventHub.kt) coalesces Wi-Fi status per connection and reports bounded queue overflow through disconnection. Disconnect retires the connection. Close releases transport resources.

## Test boundary

DeviceLinkV1Test covers profile validation, event delivery, pairing deadlines and overflow. Actual GATT timing, bond security and vendor UI require [hardware evidence](../../../../../../../../doc/hardware-validation.md).
