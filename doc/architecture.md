# Android architecture

This guide maps the single `:app` module and its runtime owners. Each package README owns its invariants. [Configuration](configuration-governance.md) covers versions and the shared contract.

## Composition and data flow

1. [DeviceLinkApplication](../app/src/main/java/com/microtech/DeviceLinkApplication.kt) supplies a client factory and the [preferred device store](../app/src/main/java/com/microtech/storage/PreferredDeviceStore.kt). SharedPreferences stores the last synchronized address, name and optional persistent binding ID. Foreground restoration requires a system bond. Changing the preference never grants authentication.
2. [MainActivity](../app/src/main/java/com/microtech/MainActivity.kt) handles Bluetooth, approximate location and notification permissions, system settings, binding and foreground transitions. It hands the bound repository to [Compose](../app/src/main/java/com/microtech/ui/devicelink/README.md).
3. The [session service](../app/src/main/java/com/microtech/session/README.md) exposes one stable repository and StateFlow across engine replacement. UI actions enter through the repository. The engine serializes session work. If its event stream ends, an explicit retry replaces the engine, client and observation while preserving the UI subscription.
4. The [v1 client](../app/src/main/java/com/microtech/link/v1/README.md) issues transactions over `V1Transport`. The [Android BLE adapter](../app/src/main/java/com/microtech/link/ble/README.md) implements this boundary and owns GATT resources. Events return through the client to the engine.
5. [Phone networking](../app/src/main/java/com/microtech/link/network/README.md) binds DNS and TCP to Android's current network. The service scopes its sharing policy to the authenticated binding and opens the relay on demand.
6. Presentation maps the snapshot to the [theme and navigation](design/README.md). Page changes have no ownership of the connection.

## Lifetime

The application supplies dependencies for the process. A bound or started service owns a session, which can span activity recreation. A connection identity is shorter lived and includes address and generation. Foreground service status is distinct from activity visibility. Engine replacement or process death clears in-memory session history. Persistent preferences and Android-managed bonds have independent lifetimes.

Use [Verification](verification.md) to select tests across all affected consumers.
