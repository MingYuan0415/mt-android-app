**English** | [简体中文](README_ZH.md)

# Device Link v1

This package owns Kotlin wire types, codec and command transactions. [BLE](../ble/README.md) owns Android transport and [Session](../../session/README.md) owns product policy.

## Interface and dependencies

[V1Codec](V1Codec.kt) validates complete packets against [v1 constants](V1Contract.kt) and returns [typed values](V1Models.kt) or a codec error. [V1DeviceLinkClient](V1DeviceLinkClient.kt) works through [V1Transport](V1Transport.kt) using Kotlin coroutines without Android dependencies. Remote status errors and transport failures remain distinguishable.

## State and invariants

Call connect(address) before issuing commands and again after a link is retired. Commands never discover or connect to a device implicitly. The transport runs the caller’s check before every write attempt, including retries after an ATT rejection. The authentication event identifies the pairing revision, which callers can compare against the transport before writing. A locally skipped write leaves the connection usable. The client serializes exchanges with a mutex and correlates the command and request ID (1–255). The fixed UNSUPPORTED envelope must identify the requested unknown or reserved opcode. A negotiated MTU below the required size allows only GET_INFO. Reconnect synchronization returns a snapshot or a limited-MTU result. The caller stores outcomes and decides when to acknowledge. Closing the client closes its transport.

Weather commands are independent of the Wi-Fi operation slot. SET encodes signed latitude then longitude in hundredths of a degree. An empty OK response to SET or CLEAR confirms persistence on the device.

## Test boundary

DeviceLinkV1Test consumes the shared golden vectors and exercises request ordering, malformed values and recovery. See [verification](../../../../../../../../doc/verification.md) for on-air limits.
