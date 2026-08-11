# Device Link v1 hardware validation

Status: pending. Do not mark the contract `known-good` entry as verified until
an immutable Android commit and firmware commit complete this checklist.

## Discovery and GATT

- Confirm Flags `0x06`, Device Link service data, and short name `MT` are all
  present in the primary legacy advertisement rather than the scan response.
- Confirm `link_state` and `control_tx` notification properties and the static
  Transfer service with all three contract characteristics.
- Exercise scan, connect, cancellation, indication timeout, disconnect, and
  reconnect recovery on at least the minimum MTU and preferred MTU.

## Security and lifecycle

- Complete the positive binding path on a real device: QR POP Security 2,
  Secure Connections bonding, Prepare, local confirmation, Commit, and the
  first authorized snapshot.
- Disconnect after Commit, establish a new Security 2 session with the stored
  long-term credential, and recover authorization with `GetAuthorization`.
- Poll `GetLinkSnapshot` on the authorized control channel and confirm Android
  never sends `SubscribeEvents` in v1. Exercise the device's unsupported
  optional-event response without losing the authenticated session.
- Exercise the security semantic cases classified as hardware-required by
  `ContractFixtureCoverageTest`. Record a separate result for every fixture ID,
  including NVS failure, orphan-bond cleanup, replacement crashes,
  revoke/reset recovery, ACL limits, SC-only pairing, identity keys, CCCD
  restoration, request/event sequence rules, and atomic snapshot baselines.
- Exercise the session-transport hardware cases for pre-handshake ciphertext,
  unknown and malformed message types, re-handshake replacement,
  wrong-channel traffic, verifier selection, recovery-query routing, and
  control-channel rejection.
- Verify POP, discriminator, application credentials, and authorization IDs do
  not appear in logs, backups, device transfer, or crash reports.

## Evidence

- Record Android, firmware, and contract commits plus device/OS identifiers.
- Attach one pass/fail result per shared semantic fixture ID. A fixture marked
  hardware-required is pending until its device trace and state assertions are
  recorded; a green JVM inventory test is not evidence for that fixture.
- Attach the shared fixture results and BLE traces for the positive flow and
  every failure. Record the negotiated MTU, GATT channel, request type, result,
  and post-condition needed by each case.
- Update `contracts/provisioning/compatibility/known-good.yaml` only in a later
  contract commit after every required scenario passes.
