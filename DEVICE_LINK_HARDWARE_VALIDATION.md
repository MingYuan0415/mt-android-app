# Device Link v1 hardware validation

Status: pending. Do not publish contract `1.0.0` until an immutable Android
commit and firmware commit complete the **device** checklist below. A green
JVM test is not device evidence.

## App implemented (code / JVM)

These items are encoded in the pinned Android client. They still need an
on-air pass against firmware.

- v1 service UUID, write `command_rx`, indicate `server_tx`, CCCD `0x0200`.
  The client rejects a v1 service that does not contain exactly those two
  characteristics.
- Discovery uses the complete 128-bit service UUID (not the local name).
- ATT MTU 498 is requested; intermediate MTU 23 is ignored until the value
  settles. `GET_INFO` is the only command the client sends below 498.
- In-app LE Secure Connections Numeric Comparison (`ACTION_PAIRING_REQUEST`,
  `setPairingConfirmation`). Bonded reconnect does not require a new window.
- ATT `0x05`/`0x0f` request pairing instead of tearing the link down.
  `0xfe` retries the write; `0xfd` re-enables CCCD.
- Reconnect procedure: `GET_INFO`, `GET_OPERATION`, `GET_STATUS`, then ACK
  a terminal record after the UI has stored it.
- JVM tests consume `contracts/device_link/vectors/golden.json` message
  vectors plus App-side Unicode SSID, snapshot, recover, and ATT-retry cases.

## Must pass on a device

- Confirm advertising AD type `0x07`, local name prefix `MT`, and negotiated
  ATT MTU 498 on air. Confirm `GET_INFO` is the only command the firmware
  accepts below 498 (`MTU_TOO_SMALL` otherwise).
- Exercise connect, disconnect, reconnect, CCCD setup, malformed packets, and
  the 495/496-byte ATT value boundary against firmware.
- Open a short physical pairing window and complete Numeric Comparison with
  MITM. Confirm unauthenticated or unencrypted access is rejected with ATT
  `0x05`/`0x0f`.
- Confirm the device retains one persistent bond and accepts the bonded peer
  outside the pairing window. Record the local bond-clear + re-pair path.
- Exercise every v1 command, the single-operation-slot `BUSY` rule, event
  delivery, one-outstanding-indication behavior, disconnect query recovery,
  unknown opcode/status, and storage/error responses.
- Confirm credentials are never written to logs, backups, device transfer, or
  crash reports.

## Evidence

- Record Android, firmware, and contract commits plus device/OS identifiers.
- Attach one pass/fail result per v1 command and security scenario. Record the
  negotiated MTU, GATT endpoint, request bytes, result, and post-condition.
- Keep the contract at `1.0.0` freeze candidate until firmware interoperability
  passes; only then publish the profile.
