**English** | [简体中文](README_ZH.md)

# Device Link UI

[DeviceLinkApp](DeviceLinkApp.kt) collects the [session](../../session/README.md) with lifecycle awareness. [Home](DeviceLinkHomeScreen.kt) hosts navigation and device selection. [Presentation](DeviceLinkPresentation.kt) derives labels, tones and available actions from snapshots.

## State and actions

The host requests permissions when the user adds a device. [Discovery](DeviceDiscoveryScreen.kt) scans once and only connects on selection. Switching a connected device requires confirmation. Android handles pairing. The host preserves navigation across temporary unbinding. A failed session can be retried.

[Overview](DeviceOverviewScreen.kt) separates Bluetooth and device Wi-Fi. The [Wi-Fi flow](DeviceWifiScreen.kt) starts a scan on entry, labels old results, and submits credentials once to the session. Keep passwords local and clear them on submit, open security, device switch or exit. Never restore passwords. The user can return home during provisioning or query an unresolved result directly. [Settings](DeviceSettingsScreen.kt) groups background retention, device information, diagnostics and bond replacement. Clearing Wi-Fi removes all saved networks.

## Test boundary

DeviceLinkPresentationTest checks mapping. DeviceLinkHomeScreenTest exercises Compose semantics and actions. Review visible layout and accessibility separately using the [design matrix](../../../../../../../../doc/design/README.md).
