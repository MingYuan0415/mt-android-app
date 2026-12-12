**English** | [简体中文](README_ZH.md)

# Device Link session

[DeviceLinkSessionService](DeviceLinkSessionService.kt) exposes a local [repository](DeviceLinkSessionRepository.kt) to the [UI](../ui/devicelink/README.md). The service exposes one StateFlow and owns one [engine](DeviceLinkSessionEngine.kt), which owns the [client](../link/v1/README.md) and publishes [state](DeviceLinkSessionState.kt). The service manages Android notifications and retention. The engine owns session decisions.

## Actions and lifetime

Production requires explicit device selection. Scans prioritize the preferred address. Only successful synchronization saves it. The [store](../storage/PreferredDeviceStore.kt) persists no operation history or Wi-Fi credentials. The engine reports failures through state.

| Transition | Behavior |
| --- | --- |
| Ordinary background | Cancel work and disconnect |
| System pairing | Defer background disconnect during the [pairing deadline](../link/ble/README.md). Returning to foreground cancels the deferred disconnect |
| Keep connected | Available after synchronization. A foreground service and notification retain the session across unbind. Backgrounding pauses polling and stops reconnection. Background link loss or exhausted foreground retries end retention |
| Configuration change | Retain the service for up to five seconds for UI rebind. An active foreground service can outlive that window |
| Bluetooth off or permission loss | Clear keep-connected and tear down the link |
| Event stream ends | Close the client and offer retry. Replace the engine and its in-memory history while keeping the repository and StateFlow. Wait for explicit selection |
| Service destruction | Cancel service work and close the engine and client once |

## Concurrency and recovery

The engine serializes work. When both mutexes are needed, session work precedes the connection lock. Only the current address and connection generation can change the live [operation slot](DeviceOperationState.kt). Late results can update history for their device. Reconnection reads info, operation and status before enabling commands. Eligible foreground losses retry after 500, 1,000 and 2,000 ms.

- After ACCEPTED, wait five seconds for an indication before querying. After ACTIVE or a busy ACK, query after one second, then two, then five seconds repeatedly. Delays leave the command channel free for read-only queries. Concurrent queries share one exchange.
- Stop automatic queries after 420 seconds of foreground recovery or on a query error. Keep the slot occupied and offer a manual query. Elapsed time alone cannot determine the device outcome. A busy submission queries the existing slot without resubmitting.
- Save a terminal result in memory, refresh status and ACK the matching ID in the foreground. With keep-connected enabled, save a background result and defer confirmation until foreground return. A missing record clears the slot. Interrupted scans preserve older networks.

## Wi-Fi provisioning

One user confirmation starts [provisioning](WifiProvision.kt). If the device came online before submission, require the switch warning and confirmation before saving. Save the profile first. If the user agreed to switch and the device is still connected, disconnect Wi-Fi before connecting. Each step waits for a matching successful operation, refreshed status and an OK response to ACK_OPERATION. NOT_FOUND on a query or ACK clears the local slot and stops the sequence.

The reported profile can differ from a live link after saving. Only a successful CONNECT with a matching connected snapshot completes setup. A different profile reports fallback. Backgrounding or link loss stops automatic advancement. A query can recover an outstanding operation without repeating the write.

## Test boundary

DeviceLinkSessionEngineTest uses a fake transport and virtual time. SessionLifecycleTest exercises Android binding, retention, notification and storage with a test client. Real pairing and RF recovery need [hardware validation](../../../../../../../doc/hardware-validation.md).
