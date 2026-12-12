# Device Link v1 hardware validation

Status: pending. Do not publish contract `1.0.0` until an immutable Android
commit and firmware commit complete the **device** checklist below. A green
JVM test is not device evidence.

## Scope

[Session](../app/src/main/java/com/microtech/session/README.md) owns background
behavior. [BLE](../app/src/main/java/com/microtech/link/ble/README.md) owns
Android transport. For host coverage see [Verification](verification.md).
Record an observed result for each applicable scenario below.

## Must pass on a device

- Confirm advertising AD type `0x07`, local name prefix `MT`, and negotiated
  ATT MTU 498 on air. Confirm `GET_INFO` is the only command the firmware
  accepts below 498 (`MTU_TOO_SMALL` otherwise).
- Exercise connect, disconnect, reconnect, CCCD setup, malformed packets, and
  the 495/496-byte ATT value boundary against firmware.
- Open a short physical pairing window and complete Numeric Comparison with
  MITM. Confirm unauthenticated or unencrypted access is rejected with ATT
  `0x05`/`0x0f`.
- Delay either side's Numeric Comparison confirmation beyond 20 seconds but
  complete it before 120 seconds; pairing and the subsequent CCCD enable must
  still succeed, with `Authenticated` emitted only after both bond and CCCD.
- Enter the pairing screen from both MIUI's notification shade and the App's
  Bluetooth-settings action. Confirm neither path produces a local-host GATT
  disconnect, and confirm the session closes once the 120-second deadline is
  exceeded.
- Confirm the device retains one persistent bond and accepts the bonded peer
  outside the pairing window. Record the local bond-clear + re-pair path.
- Exercise every v1 command, the single-operation-slot `BUSY` rule, event
  delivery, one-outstanding-indication behavior, disconnect query recovery,
  unknown opcode/status, and storage/error responses.
- Exercise two advertising devices, preferred-device ordering and reconnect, explicit
  device switching, identical operation IDs on both devices, delayed events
  from the old connection, and old-bond replacement through system settings.
- Disconnect before and after ACCEPTED, terminal indication, status refresh,
  and ACK confirmation. Verify recovery when GET_OPERATION first returns ACTIVE
  and no terminal indication arrives. Reboot during a scan and verify that a
  missing record permits a new scan while past results remain marked as old.
- Verify first provisioning and switching with one confirmation. Check successful
  save before disconnect, the new connection after ACK, and fallback to another
  saved profile. Confirm a storage failure leaves the current connection alone.
  Check the all-networks warning before any authorized FORGET test.
- Confirm credentials are never written to logs, backups, device transfer, or
  crash reports.
- Compare ordinary background disconnect, configuration recreation, temporary
  system pairing and opt-in keep-connected. Check the ongoing notification,
  explicit disconnect, Bluetooth off, permission loss and process death. Check
  the stored preferred address separately from in-memory operation history.
  With keep-connected enabled, finish an operation in the background and verify
  ACK on return. Drop the link in the background and verify notification removal
  and manual reconnect.

## Evidence

- Record Android, firmware, and contract commits plus device/OS identifiers.
- Attach one pass/fail result per v1 command and security scenario. Record the
  negotiated MTU, GATT endpoint, opcode and redacted payload length, result, and post-condition.
- Keep the contract at `1.0.0` freeze candidate until firmware interoperability
  passes; only then publish the profile.
