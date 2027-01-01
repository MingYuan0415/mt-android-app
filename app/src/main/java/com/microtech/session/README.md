**English** | [简体中文](README_ZH.md)

# Device Link session

[DeviceLinkSessionService](DeviceLinkSessionService.kt) exposes a local [repository](DeviceLinkSessionRepository.kt) to the [UI](../ui/devicelink/README.md). The service exposes one StateFlow and owns one [engine](DeviceLinkSessionEngine.kt), which owns the [client](../link/v1/README.md) and publishes [state](DeviceLinkSessionState.kt). The service manages Android notifications and retention. The engine owns session decisions.

## Actions and lifetime

The user selects a device for the first connection. After synchronization, the [store](../storage/PreferredDeviceStore.kt) saves the address, name and available binding ID. Scans prioritize the saved address. Foreground entry and Bluetooth recovery try the bonded address directly. Without **Keep connected**, foreground recovery stops after three attempts.

With **Keep connected**, the engine tries immediately after link loss. Attempts 2–5 start one second after the previous failure. Each later attempt starts ten seconds after the previous failure. The engine runs one attempt at a time with the existing BLE timeout and retries until synchronization succeeds. Screen lock, app visibility changes and duplicate disconnect events reuse the same task. CPU sleep can delay retries until wake.

The notification and connection screens show recovery throughout retry waits. Diagnostics show the latest failure. The switch stays accessible while disconnected. Disabling it cancels recovery and removes the saved choice. Manual disconnect stops the current round and preserves the choice for the next foreground session.

| Transition | Behavior |
| --- | --- |
| Ordinary background | Cancel work and disconnect. An active keep-connected session retains its connection and reconnect task |
| System pairing | Defer background disconnect during the [pairing deadline](../link/ble/README.md). Keep the service through initial synchronization. Returning to foreground cancels the deferred disconnect. Retiring the connection releases temporary retention even if the disconnect event arrives later. Background pairing requirements stop continuous recovery |
| Keep connected | A foreground service and notification retain the session across unbind. Backgrounding pauses polling. Notification permission loss or denied foreground service startup ends background retention and preserves the saved choice |
| Configuration change | Retain the service for up to five seconds for UI rebind. An active foreground service can outlive that window |
| Bluetooth off | Pause continuous recovery, release the link and keep the foreground service, notification and saved preference. The notification reports waiting for Bluetooth, including after reopening the app while Bluetooth is off. Bluetooth restoration starts a new reconnect round immediately |
| Bluetooth permission loss | End background keep, release the active link and preserve the preference |
| Pairing invalid or binding changed | A lost bond clears the device preference. A different binding stops automatic recovery before synchronization. A manual connection uses the new binding's own preferences |
| App process terminated | Reopening the app restores continuous recovery from the saved device and preference, or waits for Bluetooth when the adapter is off |
| Event stream ends | Close the client and offer retry. Replace the engine and its in-memory history while keeping the repository and StateFlow. Restore the saved device when available |
| Service destruction | Cancel service work and close the engine and client once |

The Network snapshot supplies the persistent binding ID. The engine uses the saved binding to resolve the preference while disconnected. Control-only devices use the Bluetooth address. For older records without a binding ID, the engine looks up the address preference until a successful synchronization identifies the binding. It then restores that binding's choice and moves any preference for this address to the binding. Other devices keep their own choices.

## Phone network sharing

[NetworkSharingSession](NetworkSharingSession.kt) keys sharing, metered access and traffic totals by the synchronized device's persistent binding. Each new binding starts with sharing off and metered access allowed. Each reconnect publishes the effective policy for the new connection generation. A failed policy write retries once after one second. A new policy, network change or disconnect supersedes the retry. The endpoint reads state after subscription and opens the [relay](../link/network/README.md) on demand. Selecting the phone route prompts the session to send Android network time. If Android has no network time yet, the session checks again each minute while that route is selected.

Revoking sharing or network eligibility and replacing the default network retire the old relay. Background retention follows the device session. On a single channel, files reclaim idle capacity and report busy during playback. Peers advertising simultaneous file and network support can open both. While a logical network connection is active, the file client spaces upload frames by 15 ms and limits each frame to two SDUs. It resumes normal writes when the network becomes idle. NetworkSharingSessionTest and DeviceFileClientTest cover policy changes, binding isolation and file scheduling.

Recovery follows the device session's keep-connected policy, including playback and network sharing; link recovery does not depend on playback state, sharing state or a fixed deadline. The service attaches a new relay only after synchronization. The device decides whether the interrupted media can resume. If the synchronized binding differs from the saved binding, recovery stops and the user must reconnect.

## File transfers

[FileTransferSession](FileTransferSession.kt) owns the active transfer and the current SD directory.
The activity keeps the idle session bound while the Android document or photo picker is open.
Ordinary backgrounding pauses the transfer unless keep-connected is active.
The [file client](../link/file/DeviceFileClient.kt) checks the persistent binding on each
transaction and verifies the source and prefix on resume. The [Android store](../storage/AndroidTransferStore.kt)
uses a retained document grant or a private copy for uploads and a pending MediaStore
download until verification. Reopen the file page on the same binding to resume manually.

Photo clock uploads use the same exclusive file job and per-binding journal.
The phone stages the cropped JPEG in private storage and requests the device's
`DCIM` directory. When the device confirms the upload, the journal retains its
final path until the device accepts the wallpaper. Retrying this step reuses
the saved path, size and digest. Cancelling after upload keeps the photo on
the card.

Once the device confirms application, the store moves the staged JPEG into
private, backup-excluded storage. It keeps one preview per binding under the
device's final filename. Applying another photo replaces that copy. Restoring
the built-in wallpaper from the app clears it.

## Concurrency and recovery

The engine serializes work. When both mutexes are needed, session work precedes the connection lock. Only the current address and connection generation can change the live [operation slot](DeviceOperationState.kt). Late results can update history only for the last generation of a known device. Only scans submitted under the current pairing on this connection can produce selectable networks. Recovered results are acknowledged but remain read-only. After a rejected scan, retry is manual. Explicit bond replacement discards the device’s history and selection; re-pairing on the same link makes earlier scans read-only. Reconnection reads info, operation and status before enabling commands. Eligible foreground losses without keep-connected retry after 500, 1,000 and 2,000 ms. Keep-connected recovery runs continuously until synchronization succeeds or a stop condition applies, reusing one reconnect task across lifecycle changes and duplicate disconnect events.

- After ACCEPTED, wait five seconds for an indication before querying. After ACTIVE or a busy ACK, query after one second, then two, then five seconds repeatedly. Delays leave the command channel free for read-only queries. Concurrent queries share one exchange.
- Stop automatic queries after 420 seconds of foreground recovery or on a query error. Keep the slot occupied and offer a manual query. Elapsed time alone cannot determine the device outcome. A busy submission queries the existing slot without resubmitting.
- Save a terminal result in memory, refresh status and ACK the matching ID in the foreground. With keep-connected enabled, save a background result and defer confirmation until foreground return. A missing record clears the slot. Interrupted scans preserve older networks.

## Weather location

[Weather location](WeatherLocation.kt) stores the sharing choice and pending clear per device. After consent and synchronization, a foreground connection uses the newest valid approximate location from the system cache. If none qualifies, it requests fused and network locations concurrently and takes the first valid result within 15 seconds. It requests GPS only when neither provider is enabled. Both cached and live fixes must be at most two minutes old. The app does not persist coordinates.

Wi-Fi commands remain available during lookup. A permission result applies only to the synchronized pairing that requested it. The engine checks connection, pairing revision, foreground state, permission and consent before each position write. Backgrounding or switching devices cancels the lookup. A missing, rejected or stale bond and a new pairing invalidate previous sharing consent, preserving any pending clear.

A temporary location failure leaves the device location intact. Resume retries a missing fix. Settings can request a new fix or retry a pending clear. Declining sharing or location permission, disabling sharing or losing permission queues a clear even if Android has no saved choice for the device. Opening the permission prompt leaves the device location intact. Only a successful response completes the clear. An offline or failed clear is retried on reconnection. If a location write breaks the transport, the immediate recovery restores Wi-Fi controls and leaves the interrupted write for a manual retry or the next connection.

## Wi-Fi provisioning

One user confirmation starts [provisioning](WifiProvision.kt). Recheck Wi-Fi state under the command lock before each write. If the device came online while waiting, require switch confirmation before saving. Save the profile first. If the user agreed to switch and the device is still connected, disconnect Wi-Fi before connecting. Each step waits for a matching successful operation, refreshed status and an OK response to ACK_OPERATION. NOT_FOUND on a query or ACK clears the local slot and stops the sequence.

The reported profile can differ from a live link after saving. Only a successful CONNECT with a matching connected snapshot completes setup. A different profile reports fallback. Backgrounding, link loss or re-pairing stops automatic advancement. After re-pairing, a new submission requires user confirmation. A query can recover an outstanding operation without repeating the write.

## Test boundary

DeviceLinkSessionEngineTest uses a fake transport and virtual time to cover keep-connected retry intervals, long-running retry, slow-attempt serialization, count reset, lifecycle changes, Bluetooth pause and restore, preference persistence and binding isolation. SessionLifecycleTest exercises Android binding, retention, notification states, continuous background recovery and storage with a test client. Real pairing and RF recovery need [hardware validation](../../../../../../../doc/hardware-validation.md).
