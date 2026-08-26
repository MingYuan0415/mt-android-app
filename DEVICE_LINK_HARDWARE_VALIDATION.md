# Device Link v1 hardware validation

Status: pending. Do not publish contract `1.0.0` until an immutable Android
commit and firmware commit complete this checklist.

## Discovery and GATT

- Confirm the v1 service UUID and exactly two characteristics from
  `contracts/device_link/protocol.yaml`: `command_rx` write and `server_tx`
  indicate. No v2 or v3 UUIDs or transfer services may appear.
- Confirm the service UUID is advertised (AD type `0x07`), the local name
  starts with `MT`, and the negotiated ATT MTU reaches the required 498.
  `GET_INFO` must be the only command usable below MTU 498; every other
  command returns `MTU_TOO_SMALL`.
- Exercise connect, disconnect, reconnect, CCCD indication setup, malformed
  packets, and the 495/496-byte ATT value boundary.

## Security and lifecycle

- Open a short physical pairing window and complete LE Secure Connections
  Numeric Comparison with MITM. Confirm unauthenticated or unencrypted
  characteristic access is rejected with ATT `0x05`/`0x0f`.
- Confirm the device retains one persistent bond and accepts the bonded peer
  outside the pairing window. Record the local bond-clear + re-pair path for
  replacement; do not ship two runtime security paths.
- Exercise every v1 command, the single-operation-slot `BUSY` rule, event
  delivery, one-outstanding-indication behavior, disconnect query recovery
  (`GET_OPERATION`/`GET_STATUS`/`ACK_OPERATION`), unknown opcode/status, and
  storage/error responses.
- Confirm credentials are never written to logs, backups, device transfer, or
  crash reports.

## Evidence

- The App-side JVM tests consume the pinned v1 golden vectors directly; a
  green JVM test is not device evidence.
- Record Android, firmware, and contract commits plus device/OS identifiers.
- Attach one pass/fail result per v1 command and security scenario. Record the
  negotiated MTU, GATT endpoint, request bytes, result, and post-condition.
- Keep the new contract at `1.0.0` freeze candidate until firmware
  interoperability passes; only then publish the profile.