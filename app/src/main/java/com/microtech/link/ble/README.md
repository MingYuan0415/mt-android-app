**English** | [简体中文](README_ZH.md)

# Android BLE transport

[V1BleTransport](V1BleTransport.kt) implements the [v1 transport interface](../v1/V1Transport.kt) over Android BLE. The [session](../../session/README.md) decides which device to use.

## Interface and ownership

Discovery matches the complete advertised service UUID. Connect owns GATT discovery, MTU negotiation, CCCD setup and bond observation. An early MTU callback records the value; initial subscription starts once the current profile is ready. Android handles Numeric Comparison. The app can initiate public bonding once per connection generation. Vendor systems may expose pairing through a notification. A stale bond requires user action in system settings.

## Concurrency and failure

A mutex serializes operations. Callback handling checks the active GATT and identity. Connection and resubscription normally have 20 seconds and commands have 12 seconds. Initial subscription, resubscription, authentication retries, command writes and responses use the same remaining 120-second budget during pairing. Each command attempt checks the current system bond. A delayed broadcast still records a pairing change. Only a connection without a prior bond can initiate bonding. Confirmed removal requires user action; a failed state read stops the write without claiming removal. [TransportEventHub](TransportEventHub.kt) coalesces Wi-Fi status per connection and reports bounded queue overflow through disconnection. Disconnect retires the connection. Close releases transport resources.

## Optional data channel

After authenticated subscription the GATT queue reads Stream Info when available.
The [socket adapter](BleStream.kt) creates a secure LE L2CAP socket using the advertised
PSM. A cached legacy table or incomplete Stream service can trigger one best-effort
Android cache refresh per connection to a bonded peer. Platform support varies.

[StreamConnection](../stream/StreamConnection.kt) owns each full-duplex channel and the binding returned by OPEN. The dual-channel capability permits one file and one network stream at the same time. Retries of explicit resource refusals share one 20-second opening deadline.
The first channel on a GATT generation requests the 2M PHY once. The adapter requests high priority when a first channel opens and returns to balanced priority after the last closes. Concurrent channels and resource-refusal retries share that priority request.
Closing the socket interrupts blocking calls. GATT disconnect and pairing changes
retire the endpoint. File I/O runs outside the GATT operation queue. Android reports
cumulative reads at 64 KiB boundaries through the authenticated Stream Consumed
characteristic. The device limits unconsumed data to 128 KiB even when Android
continues issuing native CoC credits. Each report identifies its open channel.

[Network Control](BleNetworkControl.kt) subscribes, reads and writes policy on the same GATT queue. Callbacks match the connection generation, characteristic and CCCD. A read after subscription recovers pending requests.

## Test boundary

DeviceLinkV1Test covers profile validation, event delivery, pairing deadlines and overflow. Actual GATT timing, bond security and vendor UI require [hardware evidence](../../../../../../../../doc/hardware-validation.md).
