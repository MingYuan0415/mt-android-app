# Device Link v3 hardware validation

Status: pending. Do not publish contract `1.0.0` until an immutable Android
commit and firmware commit complete this checklist.

## Discovery and GATT

- Confirm the v3 service UUID and exactly two characteristics from
  `contracts/device_link/protocol.yaml`: command write and event notify. No
  v2 UUIDs or transfer service may appear.
- Confirm the service UUID is advertised, the local name starts with `MT`, and
  the negotiated ATT MTU is at least 247. The first release has no generic
  fragmentation path.
- Exercise connect, disconnect, reconnect, notification setup, malformed
  packets, and scan paging at the minimum MTU.

## Security and lifecycle

- Open a short physical pairing window and complete LE Secure Connections with
  MITM/passkey. Confirm unauthenticated or unencrypted characteristic access
  is rejected.
- Confirm the preferred mode clears temporary pairing material after
  disconnect and rejects new pairing after the window closes. If Android or
  ESP-IDF cannot provide this reliably, record the single-Bond LESC fallback;
  do not ship two runtime security paths.
- Exercise every v3 command, the single-active-task `BUSY` rule, event delivery,
  duplicate sequence rejection, malformed lengths, unknown opcode/status, and
  storage/error responses.
- Confirm credentials are never written to logs, backups, device transfer, or
  crash reports.

## Evidence

- The App-side JVM tests consume the pinned v3 golden vectors directly; a
  green JVM test is not device evidence.
- Record Android, firmware, and contract commits plus device/OS identifiers.
- Attach one pass/fail result per v3 command and security scenario. Record the
  negotiated MTU, GATT endpoint, request bytes, result, and post-condition.
- Keep the new contract at `0.1.0` until firmware interoperability and the
  firmware-size gate pass; only then publish `1.0.0`.
