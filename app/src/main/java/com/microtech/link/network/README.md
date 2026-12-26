**English** | [简体中文](README_ZH.md)

# Phone network relay

[NetworkRelay](NetworkRelay.kt) forwards TCP streams for one authenticated NETWORK channel. [Session](../../session/README.md) owns permission, counters and lifetime. [NetworkProtocol](NetworkProtocol.kt) encodes the control messages and logical connection frames.

## Destinations

[NetworkMonitor](NetworkMonitor.kt) follows the validated, unblocked Android default network. DNS and socket binding use the same Network. Only public DNS names on TCP 443 are accepted. The connector checks each resolved address before connecting directly to that address. The device performs TLS, authenticates the origin and processes HTTP. The Android app counts TCP payload in each direction, including TLS overhead.

## Concurrency

The reader dispatches to a bounded receive window per ID. Each connection drains to its socket independently and returns credit after writing. One writer prioritizes control frames and queues at most one outbound DATA per producer. Closing the channel releases its sockets, and an idle channel closes after ten seconds. Half-closed connections get a bounded drain interval.

## Verification

NetworkProtocolTest checks shared vectors and destination policy. NetworkRelayTest exercises forwarding, windows, error paths and cancellation. The opt-in NetworkHardwareTest pairs the diagnostic firmware with a test-only TLS origin. Generate the matching test certificates using [generate_fixture.py](../../../../../../../../tests/network/generate_fixture.py) and the audio assets using [silent_fixture.py](../../../../../../../../tests/network/silent_fixture.py) before building the paired test images.
