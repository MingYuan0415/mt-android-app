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
- Discovery accepts only AD type `0x07` containing the complete 128-bit
  service UUID (not the local name), deduplicates by address, and keeps the
  strongest RSSI. Multiple devices require an explicit selection unless the
  previously authenticated address is present.
- ATT MTU 498 is requested; intermediate MTU 23 is ignored until the value
  settles. `GET_INFO` is the only command the client sends below 498.
- Android system LE Secure Connections Numeric Comparison UI plus the device's
  local physical confirmation. On the first ATT authentication failure the app
  invokes public `createBond()` at most once per connection generation, then
  observes bond state. It never intercepts `ACTION_PAIRING_REQUEST`, calls
  `setPairingConfirmation`, or requests `BLUETOOTH_PRIVILEGED`. MIUI may show
  the system request only in the notification shade; a foreground dialog is
  not controllable by a normal third-party app. Bonded reconnect does not
  require a new window.
- The normal connection deadline is 20 seconds. Either ATT `0x05`/`0x0f` or
  `BOND_BONDING` switches the connection to the independent 120-second pairing
  deadline, so Android-managed pairing is not cut off by the connection timer.
- During that pairing deadline, opening MIUI's notification request, Bluetooth
  settings, or another system surface does not make `onStop` cancel GATT.
  Success, failure, link loss, or the 120-second deadline ends this exception;
  all non-pairing background sessions still disconnect immediately.
- ATT `0x05`/`0x0f` request pairing instead of tearing the link down.
  `0xfe` retries at 50/100 ms; `0xfd` re-enables CCCD and retries once.
- Android discovery metadata does not prove remote encrypted/authenticated
  permissions. The firmware ATT security gate plus the on-air SMP/bond trace
  are the source of truth for SC-only and MITM validation.
- Reconnect procedure: `GET_INFO`, `GET_OPERATION`, `GET_STATUS`, then ACK
  a terminal record after the UI has stored it. Live terminal events follow
  the same store, `GET_STATUS`, ACK order.
- Every event carries the device address and connection generation. Terminal
  history is isolated by device, and an event from an old connection cannot
  query or ACK the currently selected peer. Foreground link loss retries the
  selected address after 500/1000/2000 ms and then requires manual retry.
- Backgrounding, Bluetooth shutdown, or permission loss cancels the active
  connection and commands immediately, except for the bounded pairing session
  above. Terminal history remains in memory only and is cleared when the App
  process exits. A stale Android Bond that still fails authenticated CCCD is
  not auto-retried and instead directs the user to clear the system Bond.
- Critical event queues fail closed at their fixed bound. Overflow closes the
  current generation with an explicit `EVENT_OVERFLOW`, then reconnect recovery
  uses `GET_INFO`, `GET_OPERATION`, and `GET_STATUS`; it never silently drops a
  terminal event while leaving the connection usable.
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
- Exercise two advertising devices, preferred-device reconnect, explicit
  device switching, identical operation IDs on both devices, delayed events
  from the old connection, and old-bond replacement through system settings.
- Disconnect before and after ACCEPTED, terminal indication, status refresh,
  and ACK confirmation; confirm recovery converges through `GET_OPERATION`.
- Confirm credentials are never written to logs, backups, device transfer, or
  crash reports.

## Evidence

- Record Android, firmware, and contract commits plus device/OS identifiers.
- Attach one pass/fail result per v1 command and security scenario. Record the
  negotiated MTU, GATT endpoint, request bytes, result, and post-condition.
- Keep the contract at `1.0.0` freeze candidate until firmware interoperability
  passes; only then publish the profile.
