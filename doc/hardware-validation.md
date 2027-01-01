# Device Link v1 hardware validation

The contract awaits hardware acceptance. Publishing it requires completing
the full device checklist with immutable Android and firmware commits.

## Scope

[Session](../app/src/main/java/com/microtech/session/README.md) owns background
behavior. [BLE](../app/src/main/java/com/microtech/link/ble/README.md) owns
Android transport. For host coverage see [Verification](verification.md).

For development or debugging on [assigned devices](../AGENTS.md#default-working-mode),
use the current builds and record the result of each relevant scenario.
When the user assigns both the phone and the board, use the firmware
repository's device workflow for flashing, reboot checks and retries.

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
- Enable weather sharing and check that the first authenticated foreground
  connection and a reconnect each send one fresh fix. Confirm that a temporary
  location outage preserves the saved city across a device restart. Switch
  cities and check location, current, hourly, daily and alerts together.
  Disable sharing online and offline, revoke permission and reconnect. Verify
  a successful clear restores IP inference and that a new bond cannot inherit
  coordinates. Use synthetic locations and redact coordinates in evidence.
- Confirm credentials are never written to logs, backups, device transfer, or
  crash reports.
- Compare ordinary background disconnect, configuration recreation, temporary
  system pairing and opt-in keep-connected. Check the ongoing notification,
  explicit disconnect, Bluetooth off, permission loss and process death. Check
  the stored address, name and binding ID separately from in-memory operation history.
- Boot with device Bluetooth off, open both phone pairing entry points and cancel one attempt.
  Check the pairing window, system confirmation, service recreation and automatic reconnection.
  With a saved profile exercise scan, save, connect, disconnect and forget. Without a profile
  check that an idle radio permits scanning. Check the location name after a delayed lookup.
- With keep-connected enabled, finish an operation in the background and verify
  ACK on return. Drop the link in the foreground, in the background and with the
  screen locked, and turn Bluetooth off while connected. Verify the ongoing
  notification and service stay alive, the notification and the connection
  screens (home and settings) all report recovering during retry waits with no
  "connection failed" flash, and recovery continues with the first attempt
  immediate, attempts 2–5 after one second and attempt 6 onward after ten
  seconds. Reconnect succeeds only after protocol synchronization and resets
  the retry count. Verify Bluetooth restoration starts a new round immediately,
  process death restores recovery from the saved device and preference, and
  reopening with Bluetooth off restores the waiting-for-Bluetooth notification
  and starts recovery once Bluetooth turns on. Verify a legacy record without a
  binding ID receives it after the first successful sync. Check that a saved
  binding preference for another device stays independent. Switch back to
  that device and verify its choice survives. Confirm the keep-connected
  switch stays visible while disconnected, disabling it stops
  recovery and clears the saved preference, and diagnostics show the latest
  reconnect failure without adding a global error banner. Check manual
  disconnect ends the round, keeps the preference and restores recovery on the
  next foreground entry. Switching devices cancels the old device's recovery.
  Missing bond or changed binding stops recovery and guides the user to
  reconnect or pair. Revoke notification permission while connected in the
  background and while waiting to reconnect, then confirm background keep ends,
  the foreground service releases retention, and the preference remains. Deny
  foreground service startup and verify the same preference retention. With
  keep-connected disabled, verify foreground losses still stop after three
  attempts. Check that the ongoing notification hides device details on a
  secure lock screen (private visibility) and that Bluetooth state changes
  still reach the session receiver while the app is in the background and the
  activity is stopped. Leave a keep-connected session idle while the device
  sleeps/enters Doze and record whether retries pause until wake; document the
  observed delay.
- During playback over phone sharing, drop the link in the foreground, in the
  background and with the screen locked. With keep-connected enabled, verify
  recovery is independent of playback and sharing state, the ongoing
  notification survives the retry schedule, the binding matches and a fresh
  generation receives the sharing policy. Repeat after disabling keep-connected,
  revoking notification permission, denying foreground service startup and
  changing the device binding. Confirm the expected stop or pause behavior and
  that the foreground service releases retention when background keep ends.

## Stream and file profiles

Install both debug APKs, open the app and synchronize a paired test device.
Select the phone explicitly with the ADB serial in `$serial`. The runner uses
the app's saved peer. Echo and stress require the diagnostic firmware with
`CONFIG_BLE_RUNTIME_STREAM_DIAGNOSTICS` enabled. File probes use the file
capability on the normal firmware.

~~~powershell
$runner = "com.microtech.test/com.microtech.SessionTestRunner"
$stream = "com.microtech.link.StreamHardwareTest"
$file = "com.microtech.link.FileHardwareTest"
$tag = [guid]::NewGuid().ToString("N").Substring(0, 12)
adb -s $serial shell am instrument -w -r -e class $stream -e hardware stream -e probe echo $runner
adb -s $serial shell am instrument -w -r -e class $stream -e hardware stream -e probe stress -e runs 3 $runner
adb -s $serial shell am instrument -w -r -e class $file -e hardware file -e probe browse $runner
adb -s $serial shell am instrument -w -r -e class $file -e hardware file -e probe large -e tag $tag $runner
~~~

`browse` reads the root and sample subdirectories. `large` commits a synthetic
10 MiB file on the test card, replays the receipt, downloads and hashes the
published copy, then removes the phone copy. The card retains the upload and
receipt. With the same tag, `FileSessionHardwareTest` accepts `-e hardware file-ui`
and `-e probe buttons` to exercise pause, resume, navigation, recreation and
cancellation. Use `resume` on the file probe for interruptions at 25%, 50%
and 90%. Record byte counts, elapsed time, checksums, concurrent status queries
and memory samples for each direction.

For the photo clock, run `com.microtech.link.FileSessionHardwareTest` with
`-e hardware file-ui` and one of these `-e probe` values.

- `wallpaper-info` reads the native dimensions, SD availability, selection
  and pending transfer state. When a local preview exists, it also checks
  that the photo appears after leaving and reopening the editor.
- `wallpaper` supplies a synthetic image as the picker result, uses the
  editor to apply it, then downloads the JPEG and compares its bytes and
  dimensions. The phone removes the picker and download fixtures and keeps
  the cropped JPEG as the current private preview. The card retains the JPEG
  under `DCIM/` and the receipt, and the photo clock stays active.
- `wallpaper-retry` retries application of a completed upload after reconnect.
- `wallpaper-reset` activates the built-in lighthouse and clears the private
  preview for that binding, even without an SD card.

## Evidence

- Record Android, firmware, and contract commits plus device/OS identifiers.
- Attach one pass/fail result per v1 command and security scenario. Record the
  negotiated MTU, GATT endpoint, opcode and redacted payload length, result, and post-condition.
- Keep the contract at freeze candidate until firmware interoperability
  passes; only then publish the profile.
